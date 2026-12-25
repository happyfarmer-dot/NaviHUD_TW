package tw.navihud.engine

import tw.navihud.data.model.DeadReckoningStatus
import kotlin.math.abs
import kotlin.math.max

/**
 * 模組 A-5 & 項目四-1：長隧道內「慣性推算（Dead Reckoning）」動態修正引擎
 *
 * 升級特性：
 * - 除了使用斷訊前 `1Hz` 穩定車速與航向進行推算外，整合手機內建線性加速度計 (`Sensor.TYPE_LINEAR_ACCELERATION`)，
 *   偵測車輛在長隧道內減速、煞車或塞車停等趨勢，動態衰減或調整推算速度。
 * - 當 GPS 斷訊超過閾值 (支援 > 3s 預備啟動、> 5s 顯示明確「無 GPS・慣性推算中」狀態徽章) 時，
 *   持續更新隧道內測速點與出口距離倒數。
 */
class TunnelDeadReckoningEngine {

    companion object {
        const val MIN_TRIGGER_SPEED_KMH = 40.0
        const val GPS_TIMEOUT_THRESHOLD_SECONDS = 3.0
        const val BADGE_DISPLAY_THRESHOLD_SECONDS = 5.0
    }

    private var lastValidLatitude: Double = 24.9185
    private var lastValidLongitude: Double = 121.7340
    private var entrySpeedMps: Double = 0.0
    private var currentDynamicSpeedMps: Double = 0.0
    private var lastValidBearing: Float = 0f
    private var signalLostSeconds: Double = 0.0
    private var isDeadReckoningActive: Boolean = false

    // 來自 Sensor.TYPE_LINEAR_ACCELERATION 的縱向減速/加速估計值 (m/s^2)
    private var latestLongitudinalAccelMps2: Double = 0.0

    private var activeTunnelName: String = "前方隧道 / GPS 訊號中斷"
    private var remainingTunnelMeters: Double = 0.0
    private var distanceToTunnelCameraMeters: Double? = null

    private var estimatedLatitude: Double = 24.9185
    private var estimatedLongitude: Double = 121.7340

    fun onRealGpsFixReceived(
        latitude: Double,
        longitude: Double,
        speedMps: Double,
        bearing: Float,
        tunnelNameIfKnown: String? = null,
        initialTunnelRemainingMeters: Double? = null,
        initialCameraDistanceMeters: Double? = null
    ): DeadReckoningStatus {
        this.lastValidLatitude = latitude
        this.lastValidLongitude = longitude
        this.estimatedLatitude = latitude
        this.estimatedLongitude = longitude
        this.entrySpeedMps = max(0.0, speedMps)
        this.currentDynamicSpeedMps = this.entrySpeedMps
        this.lastValidBearing = bearing
        this.signalLostSeconds = 0.0
        this.isDeadReckoningActive = false
        this.latestLongitudinalAccelMps2 = 0.0

        if (tunnelNameIfKnown != null) {
            this.activeTunnelName = tunnelNameIfKnown
        }
        if (initialTunnelRemainingMeters != null) {
            this.remainingTunnelMeters = initialTunnelRemainingMeters
        }
        if (initialCameraDistanceMeters != null) {
            this.distanceToTunnelCameraMeters = initialCameraDistanceMeters
        }

        return getStatus()
    }

    /**
     * 項目四-1：接收來自 `Sensor.TYPE_LINEAR_ACCELERATION` 的 3D 線性加速度向量 (x, y, z)
     * 同時支援直立車架（縱向煞車/加速沿 Z 軸 `az`）與平放車架（沿 Y/X 軸），動態衰減隧道內推算車速。
     */
    fun onLinearAccelerationSample(ax: Float, ay: Float, az: Float) {
        // 選取能量最大的縱向候選軸（涵蓋直立車架 Z 軸與平放車架 Y/X 軸），過濾微小震動 (< 0.25 m/s^2)
        val dominantSigned = when {
            abs(az) >= abs(ay) && abs(az) >= abs(ax) -> az.toDouble()
            abs(ay) >= abs(ax) -> ay.toDouble()
            else -> ax.toDouble()
        }
        latestLongitudinalAccelMps2 = if (abs(dominantSigned) < 0.25) {
            0.0
        } else {
            // 採用低通濾波平滑化加速度，優先反映煞車減速趨勢
            (latestLongitudinalAccelMps2 * 0.7) + (dominantSigned.coerceIn(-4.5, 2.0) * 0.3)
        }
    }

    /**
     * 每秒 (或每個 tick) 當 GPS 無新訊號時呼叫
     */
    fun onGpsSignalTickWithoutFix(deltaSeconds: Double): DeadReckoningStatus {
        if (deltaSeconds <= 0.0) return getStatus()

        signalLostSeconds += deltaSeconds
        val entrySpeedKmh = entrySpeedMps * 3.6

        if (entrySpeedKmh > MIN_TRIGGER_SPEED_KMH && signalLostSeconds > GPS_TIMEOUT_THRESHOLD_SECONDS) {
            isDeadReckoningActive = true

            // 結合線性加速度計動態修正推算車速 (若偵測到減速則動態衰減，最高不超過進隧道車速 + 5 km/h)
            val maxAllowedMps = entrySpeedMps + (5.0 / 3.6)
            currentDynamicSpeedMps = (currentDynamicSpeedMps + latestLongitudinalAccelMps2 * deltaSeconds)
                .coerceIn(0.0, maxAllowedMps)

            val stepMeters = currentDynamicSpeedMps * deltaSeconds

            val (nextLat, nextLon) = SpatialEnforcementEngine.projectCoordinate(
                lat = estimatedLatitude,
                lon = estimatedLongitude,
                distanceMeters = stepMeters,
                bearingDeg = lastValidBearing
            )
            estimatedLatitude = nextLat
            estimatedLongitude = nextLon

            remainingTunnelMeters = max(0.0, remainingTunnelMeters - stepMeters)
            distanceToTunnelCameraMeters = distanceToTunnelCameraMeters?.let { currentCamDist ->
                val updated = currentCamDist - stepMeters
                if (updated >= -20.0) max(0.0, updated) else null
            }
        } else {
            isDeadReckoningActive = false
        }

        return getStatus()
    }

    fun getEstimatedPosition(): Pair<Double, Double> = Pair(estimatedLatitude, estimatedLongitude)

    fun getLockedSpeedMps(): Double = currentDynamicSpeedMps

    fun getLockedBearing(): Float = lastValidBearing

    fun getStatus(): DeadReckoningStatus {
        return DeadReckoningStatus(
            isActive = isDeadReckoningActive,
            tunnelName = activeTunnelName,
            lockedSpeedKmh = currentDynamicSpeedMps * 3.6,
            lockedBearing = lastValidBearing,
            signalLostDurationSeconds = signalLostSeconds,
            estimatedRemainingTunnelMeters = remainingTunnelMeters,
            estimatedDistanceToTunnelCameraMeters = distanceToTunnelCameraMeters
        )
    }
}
