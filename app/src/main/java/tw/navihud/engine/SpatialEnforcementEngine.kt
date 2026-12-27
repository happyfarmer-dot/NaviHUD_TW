package tw.navihud.engine

import tw.navihud.data.local.SpeedCameraEntity
import tw.navihud.data.model.ActiveCameraAlert
import tw.navihud.data.model.RoadLevel
import kotlin.math.*

/**
 * 模組 A-2, A-4 & 項目四-2：
 * 空間幾何、航向角（Bearing <= 35°）過濾、高架/平面 3D 空間減權演算法
 * （整合「進入點位前 15 秒平均速度剖面 Speed Profile」+ 氣壓計/GPS 海拔變化率）
 */
object SpatialEnforcementEngine {

    private const val EARTH_RADIUS_METERS = 6371000.0
    const val DEFAULT_ALERT_RADIUS_METERS = 650.0
    const val MAX_BEARING_ANGLE_DIFF_DEG = 35.0
    const val MAX_CARDINAL_FIXED_BEARING_DIFF_DEG = 50.0
    const val MAX_TECH_ENFORCEMENT_BEARING_DIFF_DEG = 65.0

    fun calculateDistanceMeters(
        lat1: Double,
        lon1: Double,
        lat2: Double,
        lon2: Double
    ): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val rLat1 = Math.toRadians(lat1)
        val rLat2 = Math.toRadians(lat2)

        val a = sin(dLat / 2).pow(2.0) +
                cos(rLat1) * cos(rLat2) * sin(dLon / 2).pow(2.0)
        val c = 2 * atan2(sqrt(a), sqrt(1 - a))
        return EARTH_RADIUS_METERS * c
    }

    fun projectCoordinate(
        lat: Double,
        lon: Double,
        distanceMeters: Double,
        bearingDeg: Float
    ): Pair<Double, Double> {
        val angularDistance = distanceMeters / EARTH_RADIUS_METERS
        val bearingRad = Math.toRadians(bearingDeg.toDouble())
        val lat1 = Math.toRadians(lat)
        val lon1 = Math.toRadians(lon)

        val lat2 = asin(
            sin(lat1) * cos(angularDistance) +
                    cos(lat1) * sin(angularDistance) * cos(bearingRad)
        )
        val lon2 = lon1 + atan2(
            sin(bearingRad) * sin(angularDistance) * cos(lat1),
            cos(angularDistance) - sin(lat1) * sin(lat2)
        )
        return Pair(Math.toDegrees(lat2), Math.toDegrees(lon2))
    }

    fun calculateMinimumBearingDifference(vehicleBearing: Float, cameraBearing: Float): Double {
        val normVehicle = ((vehicleBearing % 360f) + 360f) % 360f
        val normCamera = ((cameraBearing % 360f) + 360f) % 360f
        val diff = abs(normVehicle - normCamera).toDouble()
        return if (diff > 180.0) 360.0 - diff else diff
    }

    fun isWithinBearingCone(
        vehicleBearing: Float,
        cameraBearing: Float,
        maxAngleDeg: Double = MAX_BEARING_ANGLE_DIFF_DEG
    ): Boolean {
        return calculateMinimumBearingDifference(vehicleBearing, cameraBearing) <= maxAngleDeg
    }

    /**
     * 項目四-2：高架與平面道路 3D 空間減權演算法強化
     *
     * 綜合判斷因子：
     * 1. `rolling15sAvgSpeedKmh`：進入點位前 15 秒的平均速度剖面（Speed Profile）。
     *    若車輛連續 15 秒維持平均 > 70 km/h，或當前時速 >= 72 km/h 且高度顯著，判定處於高架/快速道路的權重極高，
     *    自動抑制重疊路段下方限速 50~60 km/h 平面測速點的誤報（權重降至 0.20f）。
     * 2. `altitudeDeltaPerSec` (GPS 海拔變化率) 與 `barometerAltitudeDeltaPerSec` (氣壓計高度變化率)：
     *    偵測上下高架匝道之爬升或下降斜率。
     */
    fun evaluateRoadLevelAndWeight(
        speedKmh: Double,
        altitudeMeters: Double,
        altitudeDeltaPerSec: Double,
        cameraRoadLevel: RoadLevel,
        rolling15sAvgSpeedKmh: Double = speedKmh,
        barometerAltitudeDeltaPerSec: Double = 0.0,
        explicitElevatedHint: Boolean? = null
    ): Pair<RoadLevel, Float> {
        // 修正：使用帶正負號的垂直速度區分「上坡爬升」與「下坡下降」，避免山路下坡或下匝道被誤判為高架橋上！
        val isPositiveBarometerClimb = speedKmh >= 35.0 && barometerAltitudeDeltaPerSec >= 0.65
        val isPositiveGpsClimb = speedKmh >= 45.0 && altitudeDeltaPerSec >= 1.8
        val isSustainedDescent = barometerAltitudeDeltaPerSec <= -0.65 || altitudeDeltaPerSec <= -1.8
        val isRapidClimb = isPositiveBarometerClimb || isPositiveGpsClimb
        val isSustainedHighSpeed15s = rolling15sAvgSpeedKmh > 70.0
        val isHighSpeedElevatedProfile = !isSustainedDescent && (
                isSustainedHighSpeed15s ||
                (speedKmh >= 72.0 && altitudeMeters >= 18.0) ||
                isRapidClimb
            )

        val inferredVehicleLevel = when {
            explicitElevatedHint == true -> RoadLevel.ELEVATED
            explicitElevatedHint == false && !isRapidClimb -> RoadLevel.SURFACE
            isSustainedDescent -> RoadLevel.SURFACE
            isHighSpeedElevatedProfile -> RoadLevel.ELEVATED
            else -> RoadLevel.SURFACE
        }

        val weight = when {
            (inferredVehicleLevel == RoadLevel.ELEVATED || isRapidClimb) &&
                    cameraRoadLevel == RoadLevel.SURFACE -> 0.20f

            inferredVehicleLevel == RoadLevel.SURFACE &&
                    rolling15sAvgSpeedKmh < 52.0 &&
                    speedKmh < 55.0 &&
                    cameraRoadLevel == RoadLevel.ELEVATED -> 0.30f

            else -> 1.0f
        }

        return Pair(inferredVehicleLevel, weight)
    }

    /**
     * 從 Geohash 九宮格篩選出的候選測速點清單中找出最優先預警點位（僅預警正前方點位，已通過點位立即靜音）
     */
    fun findBestCameraAlert(
        lat: Double,
        lon: Double,
        speedKmh: Double,
        vehicleBearing: Float,
        altitudeMeters: Double,
        altitudeDeltaPerSec: Double,
        candidates: List<SpeedCameraEntity>,
        rolling15sAvgSpeedKmh: Double = speedKmh,
        barometerAltitudeDeltaPerSec: Double = 0.0,
        alertRadiusMeters: Double = DEFAULT_ALERT_RADIUS_METERS,
        explicitElevatedHint: Boolean? = null
    ): ActiveCameraAlert? {
        var bestCandidate: ActiveCameraAlert? = null
        var bestScore = Double.MAX_VALUE

        for (camera in candidates) {
            val distance = calculateDistanceMeters(lat, lon, camera.latitude, camera.longitude)
            if (distance > alertRadiusMeters) continue

            val isTech = camera.cameraType == tw.navihud.data.model.CameraType.TECH_ENFORCEMENT
            // 參考 SpeedLauncher CameraAlerter$nearestAhead：確認相機位於車輛正前方範圍內，
            // 一旦通過相機（變成在車尾後方）立即停止警報；路口科技執法容許 ±75° 彎道進場且 25m 內不誤消
            val aheadMinDist = if (isTech) 25.0 else 12.0
            val aheadMaxAngle = if (isTech) 75.0 else 60.0
            if (distance >= aheadMinDist) {
                val bearingToCamera = OsmTrafficSignalClient.initialBearingDegrees(lat, lon, camera.latitude, camera.longitude)
                val aheadAngleDiff = calculateMinimumBearingDifference(vehicleBearing, bearingToCamera.toFloat())
                if (aheadAngleDiff > aheadMaxAngle) continue
            }

            val bearingDiff = when {
                camera.bearing < 0f -> 0.0
                camera.isBidirectional || (isTech && distance <= 150.0) -> minOf(
                    calculateMinimumBearingDifference(vehicleBearing, camera.bearing),
                    calculateMinimumBearingDifference(vehicleBearing, (camera.bearing + 180f) % 360f)
                )
                else -> calculateMinimumBearingDifference(vehicleBearing, camera.bearing)
            }
            val isCardinalQuantized = camera.bearing >= 0f && (camera.bearing % 90f == 0f)
            val maxBearingDiff = when {
                isTech -> MAX_TECH_ENFORCEMENT_BEARING_DIFF_DEG
                isCardinalQuantized -> MAX_CARDINAL_FIXED_BEARING_DIFF_DEG
                else -> MAX_BEARING_ANGLE_DIFF_DEG
            }
            if (bearingDiff > maxBearingDiff) continue

            val (_, rawWeight) = evaluateRoadLevelAndWeight(
                speedKmh = speedKmh,
                altitudeMeters = altitudeMeters,
                altitudeDeltaPerSec = altitudeDeltaPerSec,
                cameraRoadLevel = camera.roadLevel,
                rolling15sAvgSpeedKmh = rolling15sAvgSpeedKmh,
                barometerAltitudeDeltaPerSec = barometerAltitudeDeltaPerSec,
                explicitElevatedHint = explicitElevatedHint
            )

            // 切勿僅因高速 (>70 km/h) 就靜音平面道路測速點；僅在同走廊確有高架路況或顯式高架提示時才減權
            val hasCoLocatedElevated = explicitElevatedHint == true || candidates.any { it.roadLevel == RoadLevel.ELEVATED }
            val weight = if (camera.roadLevel == RoadLevel.SURFACE && !hasCoLocatedElevated) 1.0f else rawWeight

            if (weight < 0.5f) continue

            val effectiveScore = distance / weight.toDouble()
            if (effectiveScore < bestScore) {
                bestScore = effectiveScore
                bestCandidate = ActiveCameraAlert(
                    cameraId = camera.id,
                    name = camera.name,
                    distanceMeters = distance,
                    speedLimitKmh = camera.speedLimit,
                    cameraType = camera.cameraType,
                    roadLevel = camera.roadLevel,
                    bearingDiffDegrees = bearingDiff,
                    confidenceWeight = weight,
                    violationTags = camera.violationTags,
                    inTunnel = camera.inTunnel
                )
            }
        }
        return bestCandidate
    }

    fun calculateDashboardSpeedKmh(gpsSpeedKmh: Double, compensationPct: Int): Int {
        val clampedPct = compensationPct.coerceIn(0, 12)
        val factor = 1.0 + (clampedPct / 100.0)
        return (gpsSpeedKmh * factor).roundToInt()
    }
}
