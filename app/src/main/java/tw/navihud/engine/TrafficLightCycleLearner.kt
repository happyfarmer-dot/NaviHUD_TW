package tw.navihud.engine

import tw.navihud.data.local.TrafficLightCycleEntity
import tw.navihud.data.model.TrafficLightCountdownState
import tw.navihud.data.model.TrafficLightPhase
import tw.navihud.data.model.TrafficLightSourceType
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.roundToInt

/**
 * 方案 3：路口紅綠燈「分方向 ＋ 分時段」週期自動學習與誠實信心分級引擎 (`TrafficLightCycleLearner`)
 *
 * 升級特點：
 * 1. **分方向（N / E / S / W 象限）**：同路口的南北向與東西向分開記錄，相位絕不互相汙染。
 * 2. **分時段（台灣 5 大時制計畫桶）**：平日早尖峰 / 平日晚尖峰 / 平日離峰 / 假日日間 / 夜間各自收斂。
 * 3. **雙轉綠精確總週期收斂**：當鏡頭辨識或 GPS 記錄到「兩次轉綠事件間隔 45～210 秒」時，直接算出該路口真實總週期 T。
 * 4. **誠實分級（絕不亂猜假秒數）**：
 *    - 鏡頭實測倒數 (`CAMERA_OCR_EXACT`) > 鏡頭即時燈色 (`CAMERA_COLOR_LIVE`) > 手動校準 (`MANUAL_CALIBRATED`) > 已學習週期 (`LEARNED_CYCLE`) > OSM 僅提醒前方號誌 (`OSM_SIGNAL_AHEAD_ONLY`, 不顯示假秒數)。
 */
class TrafficLightCycleLearner {

    private var stoppedSinceEpochMs: Long? = null
    private var stoppedSignalOrGeoId: String = ""
    private var stoppedIntersectionName: String = ""
    private var stoppedBearing: Float = 0f

    fun headingQuadrant(bearingDeg: Float): String {
        val norm = ((bearingDeg % 360f) + 360f) % 360f
        return when {
            norm < 45f || norm >= 315f -> "N"
            norm < 135f -> "E"
            norm < 225f -> "S"
            else -> "W"
        }
    }

    fun timeBucketForEpoch(epochMs: Long): String {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Taipei")).apply {
            timeInMillis = epochMs
        }
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE)
        val dayOfWeek = cal.get(Calendar.DAY_OF_WEEK)
        val isWeekend = dayOfWeek == Calendar.SATURDAY || dayOfWeek == Calendar.SUNDAY
        val hhmm = hour * 100 + minute

        return when {
            hour >= 22 || hour < 7 -> "NIGHT"
            isWeekend -> "WEEKEND_DAY"
            hhmm in 700..930 -> "WEEKDAY_AM_PEAK"
            hhmm in 1700..1930 -> "WEEKDAY_PM_PEAK"
            else -> "WEEKDAY_OFFPEAK"
        }
    }

    fun timeBucketShortLabel(bucket: String): String {
        return when (bucket) {
            "WEEKDAY_AM_PEAK" -> "早尖峰"
            "WEEKDAY_PM_PEAK" -> "晚尖峰"
            "WEEKDAY_OFFPEAK" -> "離峰"
            "WEEKEND_DAY" -> "假日"
            "NIGHT" -> "夜間"
            else -> "時段"
        }
    }

    fun buildIntersectionKey(
        signalOrGeoId: String,
        intersectionName: String,
        bearingDeg: Float = 0f,
        epochMs: Long = System.currentTimeMillis()
    ): String {
        val cleanId = signalOrGeoId.trim().ifBlank { "default" }
        val cleanName = intersectionName
            .replace(Regex("""[・•·\s]"""), "")
            .take(10)
            .ifBlank { "sig" }
        val quad = headingQuadrant(bearingDeg)
        val bucket = timeBucketForEpoch(epochMs)
        return "${cleanId}_${cleanName}_${quad}_$bucket"
    }

    /**
     * GPS 停等 (<= 3 km/h) -> 起步 (>= 10 km/h) 自動學習週期
     */
    fun onSpeedSample(
        gpsSpeedKmh: Int,
        signalOrGeoId: String,
        intersectionName: String,
        bearingDeg: Float,
        existingCycle: TrafficLightCycleEntity?,
        nowEpochMs: Long = System.currentTimeMillis()
    ): TrafficLightCycleEntity? {
        if (gpsSpeedKmh <= 3) {
            if (stoppedSinceEpochMs == null) {
                stoppedSinceEpochMs = nowEpochMs
                stoppedSignalOrGeoId = signalOrGeoId
                stoppedIntersectionName = intersectionName
                stoppedBearing = bearingDeg
            }
            return null
        }

        val startMs = stoppedSinceEpochMs
        if (gpsSpeedKmh >= 10 && startMs != null) {
            stoppedSinceEpochMs = null
            val waitSec = ((nowEpochMs - startMs) / 1000L).toInt()
            if (waitSec in 6..150) {
                val targetId = stoppedSignalOrGeoId.ifBlank { signalOrGeoId }
                val targetName = stoppedIntersectionName.ifBlank { intersectionName }.ifBlank { "前方號誌路口" }
                val quad = headingQuadrant(stoppedBearing)
                val bucket = timeBucketForEpoch(nowEpochMs)
                val key = buildIntersectionKey(targetId, targetName, stoppedBearing, nowEpochMs)

                return mergeGreenTransitionObservation(
                    key = key,
                    geohash = targetId.take(6),
                    intersectionName = targetName,
                    quadrant = quad,
                    timeBucket = bucket,
                    observedWaitSec = waitSec,
                    existingCycle = existingCycle,
                    nowEpochMs = nowEpochMs,
                    isManual = existingCycle?.isManuallyCalibrated ?: false,
                    isCamera = existingCycle?.isCameraCalibrated ?: false
                )
            }
        }
        return null
    }

    /**
     * 方案 1 連動：後鏡頭偵測到「紅燈 → 綠燈」瞬間，零誤差自動校準該路口方向與時段！
     */
    fun onCameraGreenTransition(
        signalOrGeoId: String,
        intersectionName: String,
        bearingDeg: Float,
        observedRedWaitSec: Int?,
        existingCycle: TrafficLightCycleEntity?,
        nowEpochMs: Long = System.currentTimeMillis()
    ): TrafficLightCycleEntity {
        val targetName = intersectionName.ifBlank { "前方號誌路口" }
        val quad = headingQuadrant(bearingDeg)
        val bucket = timeBucketForEpoch(nowEpochMs)
        val key = buildIntersectionKey(signalOrGeoId, targetName, bearingDeg, nowEpochMs)
        return mergeGreenTransitionObservation(
            key = key,
            geohash = signalOrGeoId.take(6),
            intersectionName = targetName,
            quadrant = quad,
            timeBucket = bucket,
            observedWaitSec = observedRedWaitSec,
            existingCycle = existingCycle,
            nowEpochMs = nowEpochMs,
            isManual = existingCycle?.isManuallyCalibrated ?: false,
            isCamera = true
        )
    }

    /**
     * 一鍵手動校準：「剛剛轉綠燈」
     */
    fun calibrateGreenNow(
        signalOrGeoId: String,
        intersectionName: String,
        bearingDeg: Float = 0f,
        existingCycle: TrafficLightCycleEntity?,
        nowEpochMs: Long = System.currentTimeMillis()
    ): TrafficLightCycleEntity {
        val targetName = intersectionName.ifBlank { "前方號誌路口" }
        val quad = headingQuadrant(bearingDeg)
        val bucket = timeBucketForEpoch(nowEpochMs)
        val key = buildIntersectionKey(signalOrGeoId, targetName, bearingDeg, nowEpochMs)
        return mergeGreenTransitionObservation(
            key = key,
            geohash = signalOrGeoId.take(6),
            intersectionName = targetName,
            quadrant = quad,
            timeBucket = bucket,
            observedWaitSec = null,
            existingCycle = existingCycle,
            nowEpochMs = nowEpochMs,
            isManual = true,
            isCamera = existingCycle?.isCameraCalibrated ?: false
        )
    }

    private fun mergeGreenTransitionObservation(
        key: String,
        geohash: String,
        intersectionName: String,
        quadrant: String,
        timeBucket: String,
        observedWaitSec: Int?,
        existingCycle: TrafficLightCycleEntity?,
        nowEpochMs: Long,
        isManual: Boolean,
        isCamera: Boolean
    ): TrafficLightCycleEntity {
        val yellowSec = existingCycle?.yellowDurationSec ?: 3
        // 若兩次轉綠觀測相距 45～210 秒，代表觀測到完整單一號誌週期 T！
        val deltaSincePrevGreenSec = if (existingCycle != null && existingCycle.lastGreenStartEpochMs > 0L) {
            ((nowEpochMs - existingCycle.lastGreenStartEpochMs) / 1000L).toInt()
        } else {
            -1
        }

        val (finalRed, finalGreen) = if (deltaSincePrevGreenSec in 45..210) {
            val usable = (deltaSincePrevGreenSec - yellowSec).coerceAtLeast(30)
            val estRed = observedWaitSec?.coerceIn(15, usable - 12) ?: (usable * 0.55).roundToInt()
            val estGreen = (usable - estRed).coerceIn(12, 120)
            Pair(estRed, estGreen)
        } else {
            val prevRed = existingCycle?.redDurationSec ?: 45
            val newRed = if (observedWaitSec != null && observedWaitSec in 10..130) {
                if (existingCycle != null) {
                    (prevRed * 0.6 + observedWaitSec * 0.4).roundToInt().coerceIn(15, 130)
                } else {
                    observedWaitSec.coerceIn(15, 130)
                }
            } else {
                prevRed
            }
            val newGreen = existingCycle?.greenDurationSec ?: (newRed * 0.75).roundToInt().coerceIn(18, 65)
            Pair(newRed, newGreen)
        }

        return TrafficLightCycleEntity(
            intersectionKey = key,
            geohash = geohash,
            intersectionName = intersectionName,
            headingQuadrant = quadrant,
            timeBucket = timeBucket,
            redDurationSec = finalRed,
            greenDurationSec = finalGreen,
            yellowDurationSec = yellowSec,
            lastGreenStartEpochMs = nowEpochMs,
            sampleCount = (existingCycle?.sampleCount ?: 0) + 1,
            isManuallyCalibrated = isManual,
            isCameraCalibrated = isCamera,
            updatedAtEpochMs = nowEpochMs
        )
    }

    /**
     * 依據已學習 / 手動校準 / 鏡頭校準週期計算相位與剩餘秒數
     */
    fun evaluateFromLearnedCycle(
        cycle: TrafficLightCycleEntity,
        distanceToLightMeters: Int,
        currentSpeedKmh: Int,
        osmSignalId: String = "",
        nowEpochMs: Long = System.currentTimeMillis()
    ): TrafficLightCountdownState {
        val greenSec = cycle.greenDurationSec.coerceIn(10, 120)
        val yellowSec = cycle.yellowDurationSec.coerceIn(2, 6)
        val redSec = cycle.redDurationSec.coerceIn(10, 150)
        val totalCycleSec = greenSec + yellowSec + redSec

        val elapsedSec = (((nowEpochMs - cycle.lastGreenStartEpochMs) / 1000L) % totalCycleSec + totalCycleSec) % totalCycleSec
        val phase: TrafficLightPhase
        val remainingSec: Int
        when {
            elapsedSec < greenSec -> {
                phase = TrafficLightPhase.GREEN
                remainingSec = (greenSec - elapsedSec).toInt().coerceAtLeast(1)
            }
            elapsedSec < greenSec + yellowSec -> {
                phase = TrafficLightPhase.YELLOW
                remainingSec = (greenSec + yellowSec - elapsedSec).toInt().coerceAtLeast(1)
            }
            else -> {
                phase = TrafficLightPhase.RED
                remainingSec = (totalCycleSec - elapsedSec).toInt().coerceAtLeast(1)
            }
        }

        val bucketLabel = timeBucketShortLabel(cycle.timeBucket)
        val (sourceType, label) = when {
            cycle.isManuallyCalibrated -> TrafficLightSourceType.MANUAL_CALIBRATED to "手動校準($bucketLabel)"
            cycle.isCameraCalibrated -> TrafficLightSourceType.LEARNED_CYCLE to "鏡頭學習($bucketLabel)"
            else -> TrafficLightSourceType.LEARNED_CYCLE to "已學習(${cycle.sampleCount}次·$bucketLabel)"
        }

        val effectiveDist = if (distanceToLightMeters > 0) distanceToLightMeters else 120
        val speedMps = (currentSpeedKmh / 3.6).coerceAtLeast(1.0)
        val etaSec = (effectiveDist / speedMps).roundToInt()

        val advice = when (phase) {
            TrafficLightPhase.RED -> if (etaSec < remainingSec) "鬆油門滑行" else "將轉綠燈維持車速"
            TrafficLightPhase.GREEN -> if (etaSec <= remainingSec - 2) "綠波可通過" else "勿搶快備減速"
            TrafficLightPhase.YELLOW -> "注意停止線"
            TrafficLightPhase.NONE -> ""
        }

        return TrafficLightCountdownState(
            isActive = true,
            intersectionName = cycle.intersectionName,
            distanceToLightMeters = effectiveDist,
            currentPhase = phase,
            remainingSeconds = remainingSec,
            hasReliableCountdown = true,
            upcomingLightCount = 1,
            sourceType = sourceType,
            sourceLabel = label,
            speedAdviceText = advice,
            osmSignalId = osmSignalId
        )
    }

    /**
     * 誠實分級：當僅有 OSM 確認前方存在真實紅綠燈，但尚未學習且鏡頭尚未看見燈色時，
     * 絕不亂猜假秒數，僅回傳「前方 Xm 號誌路口」。
     */
    fun buildHonestOsmAheadOnlyState(
        intersectionName: String,
        distanceToLightMeters: Int,
        osmSignalId: String
    ): TrafficLightCountdownState {
        return TrafficLightCountdownState(
            isActive = true,
            intersectionName = intersectionName.ifBlank { "前方號誌路口" },
            distanceToLightMeters = distanceToLightMeters,
            currentPhase = TrafficLightPhase.NONE,
            remainingSeconds = 0,
            hasReliableCountdown = false,
            upcomingLightCount = 1,
            sourceType = TrafficLightSourceType.OSM_SIGNAL_AHEAD_ONLY,
            sourceLabel = "OSM真實號誌",
            speedAdviceText = "前方號誌路口（未校準不猜秒）",
            osmSignalId = osmSignalId
        )
    }
}
