package tw.navihud.engine

import tw.navihud.data.model.IntervalZoneState
import tw.navihud.data.model.IntervalZoneStatus
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 模組 A-1：區間測速「動態平均時速」與「剩餘安全配速額度」狀態機引擎
 *
 * 狀態機轉換：`IDLE` -> `IN_ZONE` -> `EXITED`
 * 核心公式：
 * V_safe = D_remaining / ((D_total / V_limit) - T_elapsed)
 */
class IntervalSpeedCalculator {

    private var currentState: IntervalZoneState = IntervalZoneState.IDLE
    private var zoneName: String = ""
    private var startCameraId: String = ""
    private var endCameraId: String = ""
    private var speedLimitKmh: Int = 60
    private var totalDistanceMeters: Double = 0.0
    private var traveledDistanceMeters: Double = 0.0
    private var elapsedTimeSeconds: Double = 0.0

    /**
     * 當車輛通過區間測速起點（START）時啟動 `IN_ZONE` 狀態
     */
    fun enterZone(
        zoneName: String,
        startCameraId: String,
        endCameraId: String,
        speedLimitKmh: Int,
        totalDistanceMeters: Double
    ): IntervalZoneStatus {
        this.currentState = IntervalZoneState.IN_ZONE
        this.zoneName = zoneName
        this.startCameraId = startCameraId
        this.endCameraId = endCameraId
        this.speedLimitKmh = speedLimitKmh.coerceAtLeast(10)
        this.totalDistanceMeters = totalDistanceMeters.coerceAtLeast(100.0)
        this.traveledDistanceMeters = 0.0
        this.elapsedTimeSeconds = 0.0
        return buildStatusSnapshot()
    }

    /**
     * 在 `IN_ZONE` 期間以 1Hz (或任意時間步長 deltaSeconds) 積分更新已行駛距離與時間
     * @param currentSpeedMps 當前車速 (公尺/秒)
     * @param deltaSeconds 經過時間步長 (秒)
     */
    fun updateProgress(currentSpeedMps: Double, deltaSeconds: Double): IntervalZoneStatus {
        if (currentState != IntervalZoneState.IN_ZONE) {
            return buildStatusSnapshot()
        }
        if (deltaSeconds <= 0.0) {
            return buildStatusSnapshot()
        }

        val stepDistance = max(0.0, currentSpeedMps) * deltaSeconds
        traveledDistanceMeters = (traveledDistanceMeters + stepDistance).coerceAtMost(totalDistanceMeters)
        elapsedTimeSeconds += deltaSeconds

        if (traveledDistanceMeters >= totalDistanceMeters) {
            currentState = IntervalZoneState.EXITED
        }

        return buildStatusSnapshot()
    }

    /**
     * 手動或通過終點相機時切換至 `EXITED`
     */
    fun exitZone(): IntervalZoneStatus {
        if (currentState == IntervalZoneState.IN_ZONE) {
            currentState = IntervalZoneState.EXITED
        }
        return buildStatusSnapshot()
    }

    /**
     * 重置回 `IDLE` 狀態
     */
    fun reset(): IntervalZoneStatus {
        currentState = IntervalZoneState.IDLE
        zoneName = ""
        startCameraId = ""
        endCameraId = ""
        traveledDistanceMeters = 0.0
        elapsedTimeSeconds = 0.0
        return buildStatusSnapshot()
    }

    fun getCurrentStatus(): IntervalZoneStatus = buildStatusSnapshot()

    private fun buildStatusSnapshot(): IntervalZoneStatus {
        if (currentState == IntervalZoneState.IDLE) {
            return IntervalZoneStatus(state = IntervalZoneState.IDLE)
        }

        val remainingMeters = max(0.0, totalDistanceMeters - traveledDistanceMeters)
        val avgSpeedKmh = if (elapsedTimeSeconds > 0.1) {
            (traveledDistanceMeters / elapsedTimeSeconds) * 3.6
        } else {
            0.0
        }

        val safeSpeedKmh = computeSafeSpeedKmh(
            totalDistanceMeters = totalDistanceMeters,
            remainingDistanceMeters = remainingMeters,
            speedLimitKmh = speedLimitKmh.toDouble(),
            elapsedTimeSeconds = elapsedTimeSeconds
        )

        val remainingKm = remainingMeters / 1000.0
        val avgInt = avgSpeedKmh.roundToInt()
        val safeInt = safeSpeedKmh.roundToInt()

        val bannerText = when (currentState) {
            IntervalZoneState.IN_ZONE -> String.format(
                Locale.TAIWAN,
                "均速 %d km/h｜剩餘 %.1f km 建議上限 %d",
                avgInt,
                remainingKm,
                safeInt
            )
            IntervalZoneState.EXITED -> String.format(
                Locale.TAIWAN,
                "已離開區間測速｜最終均速 %d km/h (速限 %d)",
                avgInt,
                speedLimitKmh
            )
            IntervalZoneState.IDLE -> ""
        }

        return IntervalZoneStatus(
            state = currentState,
            zoneName = zoneName,
            startCameraId = startCameraId,
            endCameraId = endCameraId,
            speedLimitKmh = speedLimitKmh,
            totalDistanceMeters = totalDistanceMeters,
            traveledDistanceMeters = traveledDistanceMeters,
            remainingDistanceMeters = remainingMeters,
            elapsedTimeSeconds = elapsedTimeSeconds,
            currentAverageSpeedKmh = avgSpeedKmh,
            recommendedSafeSpeedKmh = safeSpeedKmh,
            isOverAverageSpeed = avgSpeedKmh > speedLimitKmh + 0.5,
            formattedBannerText = bannerText
        )
    }

    companion object {
        /**
         * 依據公式計算剩餘安全配速額度 (km/h)：
         * V_safe = D_remaining / ((D_total / V_limit) - T_elapsed)
         *
         * 單位一致性：
         * - 將距離轉為公里 (km) 或將速度轉為 m/s 再換回 km/h 皆等價：
         *   T_min_allowed_sec = D_total_m / (V_limit_kmh / 3.6)
         *   T_remaining_budget_sec = T_min_allowed_sec - T_elapsed_sec
         *   V_safe_kmh = (D_remaining_m / T_remaining_budget_sec) * 3.6
         */
        fun computeSafeSpeedKmh(
            totalDistanceMeters: Double,
            remainingDistanceMeters: Double,
            speedLimitKmh: Double,
            elapsedTimeSeconds: Double
        ): Double {
            if (remainingDistanceMeters <= 0.0) return speedLimitKmh
            val limitMps = (speedLimitKmh / 3.6).coerceAtLeast(1.0)
            val totalAllowedTimeSeconds = totalDistanceMeters / limitMps
            val remainingTimeBudgetSeconds = totalAllowedTimeSeconds - elapsedTimeSeconds

            // 若剩餘時間預算已過低（代表前段嚴重超速），設定最低安全可行駛底限 (例如 20 km/h)
            if (remainingTimeBudgetSeconds <= 1.0) {
                return 20.0
            }

            val rawSafeMps = remainingDistanceMeters / remainingTimeBudgetSeconds
            val rawSafeKmh = rawSafeMps * 3.6
            // 為確保行車安全，建議上限最高不超過法定速限 + 15 km/h，最低不低於 20 km/h
            return rawSafeKmh.coerceIn(20.0, speedLimitKmh + 15.0)
        }
    }
}
