package tw.navihud.engine

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import tw.navihud.data.model.ActiveCameraAlert
import tw.navihud.data.model.CameraType
import tw.navihud.data.model.HudUiState
import tw.navihud.data.model.IntervalZoneState
import tw.navihud.data.model.JunctionViewState
import tw.navihud.data.model.ManeuverDirection
import tw.navihud.data.model.TrafficLightPhase
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * 高德風格台灣國語 TTS 全語音接管引擎 (`AmapVoiceEngine`)
 *
 * 支援藍牙車機音訊焦點 (`AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`) 與三級優先權播報防抖：
 * - Priority 1（最高）：超速 / 區間均速超標警示音 (`ToneGenerator`) ＋ 測速/科技執法具體違規項目播報
 * - Priority 2（次高）：複雜路口放大視窗與車道上橋引導（如「請走第3車道，靠左行駛上新生高架道路」）
 * - Priority 3（一般）：一般轉向倒數與紅綠燈推算參考提醒
 */
class AmapVoiceEngine(context: Context) : TextToSpeech.OnInitListener {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var tts: TextToSpeech? = null
    private var toneGenerator: ToneGenerator? = null

    @Volatile
    private var isTtsReady: Boolean = false

    @Volatile
    private var isEnabled: Boolean = true

    private var focusRequest: AudioFocusRequest? = null
    private val cooldownMap = ConcurrentHashMap<String, Long>()
    private var lastOverspeedBeepMs: Long = 0L

    init {
        runCatching {
            tts = TextToSpeech(appContext, this)
            toneGenerator = ToneGenerator(AudioManager.STREAM_MUSIC, 85)
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val engine = tts ?: return
            val res = engine.setLanguage(Locale.TAIWAN)
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                engine.setLanguage(Locale.TRADITIONAL_CHINESE)
            }
            engine.setSpeechRate(1.12f)
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) {
                    abandonNavigationAudioFocus()
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    abandonNavigationAudioFocus()
                }
            })
            isTtsReady = true
        }
    }

    fun setEnabled(enabled: Boolean) {
        isEnabled = enabled
        if (!enabled) {
            runCatching { tts?.stop() }
            abandonNavigationAudioFocus()
        }
    }

    private val announcedCameraIds = ConcurrentHashMap.newKeySet<String>()
    private var lastActiveCameraId: String? = null
    private var overspeedAlertedThisEpisode: Boolean = false

    /**
     * 依據最新融合後的 `HudUiState` 評估是否觸發分級語音播報（參考神盾降噪設定）
     */
    fun processHudState(state: HudUiState) {
        if (!isEnabled || !state.isOverlayRunning) return

        val now = System.currentTimeMillis()
        val effectiveLimit = state.effectiveSpeedLimitKmh
        val alertMode = state.cameraAlertMode
        val tolerance = state.overspeedToleranceKmh.coerceIn(0, 15)
        val cooldownSec = state.alertCooldownSeconds.coerceAtLeast(10)
        val isSingleShotMode = cooldownSec >= 900
        val cooldownMs = cooldownSec * 1000L

        // 1. Priority 1：超速提醒（神盾緩衝寬容值：超過 速限 + 寬容值 才觸發，避免 61/62 km/h 就狂叫）
        val isActuallyOverspeed = state.gpsSpeedKmh > (effectiveLimit + tolerance) && state.gpsSpeedKmh >= 15
        if (!isActuallyOverspeed) {
            overspeedAlertedThisEpisode = false
        } else if (alertMode != tw.navihud.data.model.CameraAlertMode.SILENT) {
            val allowRepeat = !isSingleShotMode || !overspeedAlertedThisEpisode
            if (allowRepeat) {
                val shouldBeep = (alertMode == tw.navihud.data.model.CameraAlertMode.CHIME_AND_VOICE ||
                        alertMode == tw.navihud.data.model.CameraAlertMode.OVERSPEED_ONLY) &&
                        (now - lastOverspeedBeepMs >= cooldownMs)
                if (shouldBeep) {
                    lastOverspeedBeepMs = now
                    playWarningChime()
                }
                if (canSpeak("OVERSPEED_$effectiveLimit", now, cooldownMs)) {
                    overspeedAlertedThisEpisode = true
                    speakImmediate(
                        "您已超速，目前時速${state.gpsSpeedKmh}公里，路段速限${effectiveLimit}公里",
                        flushQueue = true
                    )
                    return
                }
            }
        }

        val interval = state.intervalZoneStatus
        if (interval.state == IntervalZoneState.IN_ZONE &&
            state.alertIntervalCamerasEnabled &&
            interval.currentAverageSpeedKmh > (effectiveLimit + tolerance) &&
            alertMode != tw.navihud.data.model.CameraAlertMode.SILENT
        ) {
            if (canSpeak("INTERVAL_OVER_${interval.startCameraId}", now, cooldownMs.coerceAtLeast(20_000L))) {
                if (alertMode == tw.navihud.data.model.CameraAlertMode.CHIME_AND_VOICE ||
                    alertMode == tw.navihud.data.model.CameraAlertMode.OVERSPEED_ONLY
                ) {
                    playWarningChime()
                }
                speakImmediate(
                    "注意區間均速超標，目前均速${interval.currentAverageSpeedKmh.roundToInt()}公里，速限${effectiveLimit}公里",
                    flushQueue = true
                )
                return
            }
        }

        // 2. Priority 1：前方測速照相 / 科技執法（v5.0.0: 改用 45 秒 TTL 冷卻，避免 GPS 1 秒抖動重複播報）
        val alert = state.activeAlert
        if (alert == null) {
            lastActiveCameraId = null
        } else {
            lastActiveCameraId = alert.cameraId
            val camTtlKey = "CAM_TTL_${alert.cameraId}"
            val lastCamAnnouncedMs = cooldownMap[camTtlKey] ?: 0L
            val recentlyAnnounced = (now - lastCamAnnouncedMs) < 45_000L

            val decision = evaluateCameraAlertAudio(
                alert = alert,
                effectiveSpeedLimitKmh = effectiveLimit,
                gpsSpeedKmh = state.gpsSpeedKmh,
                alertDistanceM = state.cameraAlertDistanceM,
                alertMode = alertMode,
                inIntervalZone = interval.state == IntervalZoneState.IN_ZONE,
                alreadyAnnounced = recentlyAnnounced,
                overspeedToleranceKmh = tolerance,
                alertFixedEnabled = state.alertFixedCamerasEnabled,
                alertIntervalEnabled = state.alertIntervalCamerasEnabled,
                alertTechEnabled = state.alertTechEnforcementEnabled
            )
            if (decision.shouldSpeak || decision.shouldPlayChime) {
                cooldownMap[camTtlKey] = now
                announcedCameraIds.add(alert.cameraId)
                if (decision.shouldPlayChime) {
                    playWarningChime()
                }
                if (decision.shouldSpeak && decision.announcementText.isNotBlank()) {
                    speakImmediate(decision.announcementText, flushQueue = true)
                }
                return
            }
        }

        // 3. Priority 2：路口放大視窗與車道／上橋引導
        val jv = state.junctionViewState
        val nav = state.navInstruction
        val dest = nav.roadDestination
        if (nav.primaryDirection != ManeuverDirection.STRAIGHT && dest.isNotBlank() && !dest.contains("等待")) {
            val turnStage = decideTurnVoiceStage(nav.distanceMeters, nav.isExitOrHighway)
            if (turnStage != TurnVoiceStage.NONE) {
                val key = "TURN_${dest}_${nav.primaryDirection}_$turnStage"
                if (canSpeak(key, now, 90_000L)) {
                    val actionSpeak = directionToChinese(nav.primaryDirection)
                    when (turnStage) {
                        TurnVoiceStage.PRE -> {
                            val distSpeak = if (nav.distanceMeters >= 1000) {
                                String.format(Locale.TAIWAN, "%.1f公里", nav.distanceMeters / 1000.0)
                            } else "${(nav.distanceMeters / 50) * 50}公尺"
                            val exitTag = if (nav.isExitOrHighway) "出口" else ""
                            speakImmediate("前方${distSpeak}${actionSpeak}${exitTag}，前往$dest", flushQueue = false)
                        }
                        TurnVoiceStage.LANE -> {
                            val lanePrompt = if (jv.isVisible) buildLanePromptText(jv) else ""
                            speakImmediate("${lanePrompt}準備${actionSpeak}", flushQueue = false)
                        }
                        TurnVoiceStage.EXEC -> {
                            playDingDong()
                            speakImmediate("請$actionSpeak", flushQueue = true)
                        }
                        TurnVoiceStage.NONE -> Unit
                    }
                    return
                }
            }
        }

        // 4. Priority 3：高信心度紅綠燈語音倒數與起步提醒（僅在鏡頭實測/手動校準/已學習週期時播報，絕不對假秒數亂叫）
        val tl = state.trafficLightCountdown
        if (tl.isActive) {
            val prevPhase = lastSpokenTrafficLightPhase
            val isStoppedOrSlow = state.gpsSpeedKmh <= 12

            // (A) 紅轉綠瞬間：若車輛停等中，立刻播報「綠燈亮了，請起步」
            if (prevPhase == TrafficLightPhase.RED && tl.currentPhase == TrafficLightPhase.GREEN && isStoppedOrSlow) {
                if (canSpeak("TL_GREEN_GO", now, 8_000L)) {
                    playDingDong()
                    speakImmediate("綠燈請起步", flushQueue = true)
                }
            }

            // (B) 紅燈倒數語音：剩 5 秒提醒準備起步，3、2、1 逐秒語音倒數
            if (tl.currentPhase == TrafficLightPhase.RED && tl.hasReliableCountdown && tl.remainingSeconds > 0) {
                val sec = tl.remainingSeconds
                if (isStoppedOrSlow && sec in 1..5 && sec != lastSpokenRedCountdownSec) {
                    lastSpokenRedCountdownSec = sec
                    when (sec) {
                        5 -> speakImmediate("紅燈即將結束，準備起步", flushQueue = true)
                        3, 2, 1 -> playTick()
                    }
                } else if (!isStoppedOrSlow && sec >= 8 && state.gpsSpeedKmh >= 20) {
                    if (canSpeak("TL_APPROACH_${tl.intersectionName}", now, 18_000L)) {
                        speakImmediate(
                            "前方紅燈剩${sec}秒，請提前鬆油門減速",
                            flushQueue = false
                        )
                    }
                }
            } else {
                lastSpokenRedCountdownSec = -1
            }

            if (tl.currentPhase != TrafficLightPhase.NONE) {
                lastSpokenTrafficLightPhase = tl.currentPhase
            }
        } else {
            lastSpokenRedCountdownSec = -1
            lastSpokenTrafficLightPhase = TrafficLightPhase.NONE
        }
    }

    private var lastSpokenRedCountdownSec: Int = -1
    private var lastSpokenTrafficLightPhase: TrafficLightPhase = TrafficLightPhase.NONE

    data class CameraAudioDecision(
        val shouldSpeak: Boolean,
        val shouldPlayChime: Boolean,
        val announcementText: String = ""
    )

    enum class TurnVoiceStage { NONE, PRE, LANE, EXEC }

    companion object {
        /** 高德式四段鎖定播報：遠距預告 / 車道準備 / 執行（叮咚＋短指令）。 */
        fun decideTurnVoiceStage(distanceMeters: Int, isHighway: Boolean): TurnVoiceStage = if (isHighway) {
            when (distanceMeters) {
                in 1000..1300 -> TurnVoiceStage.PRE
                in 400..600 -> TurnVoiceStage.LANE
                in 80..130 -> TurnVoiceStage.EXEC
                else -> TurnVoiceStage.NONE
            }
        } else {
            when (distanceMeters) {
                in 450..650 -> TurnVoiceStage.PRE
                in 160..300 -> TurnVoiceStage.LANE
                in 25..65 -> TurnVoiceStage.EXEC
                else -> TurnVoiceStage.NONE
            }
        }

        /**
         * 純函式紅燈倒數語音文案決策器（供單元測試直接驗證 5 秒準備起步與 3-2-1 倒數行為）
         */
        fun buildRedLightCountdownPhrase(
            phase: TrafficLightPhase,
            hasReliableCountdown: Boolean,
            remainingSeconds: Int,
            gpsSpeedKmh: Int
        ): String? {
            if (phase != TrafficLightPhase.RED || !hasReliableCountdown || gpsSpeedKmh > 12) return null
            return when (remainingSeconds) {
                5 -> "紅燈剩5秒，準備起步"
                3 -> "3"
                2 -> "2"
                1 -> "1"
                else -> null
            }
        }

        /**
         * 參考 SpeedLauncher 設計的純函式測速警報決策器：
         * - 停等/低速 (<10 km/h) 不吵鬧
         * - 單支相機單次通過僅提醒一次 (`alreadyAnnounced == true` 時靜音)
         * - 超過使用者設定的預警距離 (`alertDistanceM`) 不提前吵鬧
         * - 語音播報速限強制對齊 `effectiveSpeedLimitKmh`（與畫面限速圓標 100% 同步）
         */
        fun evaluateCameraAlertAudio(
            alert: ActiveCameraAlert,
            effectiveSpeedLimitKmh: Int,
            gpsSpeedKmh: Int,
            alertDistanceM: Int,
            alertMode: tw.navihud.data.model.CameraAlertMode,
            inIntervalZone: Boolean,
            alreadyAnnounced: Boolean,
            overspeedToleranceKmh: Int = 5,
            alertFixedEnabled: Boolean = true,
            alertIntervalEnabled: Boolean = true,
            alertTechEnabled: Boolean = false
        ): CameraAudioDecision {
            if (alreadyAnnounced) return CameraAudioDecision(false, false)
            if (alertMode == tw.navihud.data.model.CameraAlertMode.SILENT) return CameraAudioDecision(false, false)
            if (gpsSpeedKmh < 10) return CameraAudioDecision(false, false)
            if (alert.distanceMeters > alertDistanceM.toDouble()) return CameraAudioDecision(false, false)

            // 神盾點位類型獨立過濾（例如關閉市區密集科技執法語音，只保留固定與區間測速）
            val typeAllowed = when (alert.cameraType) {
                CameraType.FIXED, CameraType.TUNNEL -> alertFixedEnabled
                CameraType.INTERVAL -> alertIntervalEnabled
                CameraType.TECH_ENFORCEMENT -> alertTechEnabled
            }
            if (!typeAllowed) return CameraAudioDecision(false, false)

            // 處於區間測速路段中，避免旁邊其他不同速限的固定點搶話造成「畫面 60、語音報 50」矛盾
            if (inIntervalZone && alert.cameraType == CameraType.FIXED && alert.speedLimitKmh != effectiveSpeedLimitKmh) {
                return CameraAudioDecision(false, false)
            }

            val isOverspeed = gpsSpeedKmh > (effectiveSpeedLimitKmh + overspeedToleranceKmh.coerceIn(0, 15))
            if (alertMode == tw.navihud.data.model.CameraAlertMode.OVERSPEED_ONLY && !isOverspeed) {
                return CameraAudioDecision(false, false)
            }

            val distRounded = ((alert.distanceMeters / 50.0).roundToInt() * 50).coerceAtLeast(50)
            val text = buildCameraAnnouncement(alert, distRounded, effectiveSpeedLimitKmh)
            val playChime = when (alertMode) {
                tw.navihud.data.model.CameraAlertMode.CHIME_AND_VOICE -> true
                tw.navihud.data.model.CameraAlertMode.OVERSPEED_ONLY -> isOverspeed
                tw.navihud.data.model.CameraAlertMode.VOICE_ONLY -> false
                tw.navihud.data.model.CameraAlertMode.SILENT -> false
            }
            return CameraAudioDecision(shouldSpeak = true, shouldPlayChime = playChime, announcementText = text)
        }

        fun buildCameraAnnouncement(
            alert: ActiveCameraAlert,
            distMeters: Int,
            effectiveSpeedLimitKmh: Int = alert.speedLimitKmh
        ): String {
            return when (alert.cameraType) {
                CameraType.TECH_ENFORCEMENT -> {
                    val tags = alert.violationTags.take(2).joinToString("與")
                    "前方${distMeters}公尺有科技執法，取締${tags}，速限${effectiveSpeedLimitKmh}公里"
                }
                CameraType.INTERVAL ->
                    "前方${distMeters}公尺進入區間測速，速限${effectiveSpeedLimitKmh}公里"
                CameraType.TUNNEL ->
                    "注意隧道內測速，距離${distMeters}公尺，速限${effectiveSpeedLimitKmh}公里"
                CameraType.FIXED ->
                    "前方${distMeters}公尺有固定測速照相，速限${effectiveSpeedLimitKmh}公里"
            }
        }
    }

    private fun buildLanePromptText(jv: JunctionViewState): String {
        if (jv.recommendedLaneIndices.isEmpty()) return ""
        val laneNum = jv.recommendedLaneIndices.first() + 1
        val bridgeHint = if (jv.bridgeLaneLabel.isNotBlank()) "往${jv.bridgeLaneLabel}，" else "，"
        return "請走左起第${laneNum}車道${bridgeHint}"
    }

    private fun directionToChinese(dir: ManeuverDirection): String {
        return when (dir) {
            ManeuverDirection.TURN_LEFT -> "左轉"
            ManeuverDirection.SHARP_LEFT -> "向左急轉"
            ManeuverDirection.SLIGHT_LEFT, ManeuverDirection.EXIT_LEFT, ManeuverDirection.MERGE_LEFT -> "靠左行駛"
            ManeuverDirection.TURN_RIGHT -> "右轉"
            ManeuverDirection.SHARP_RIGHT -> "向右急轉"
            ManeuverDirection.SLIGHT_RIGHT, ManeuverDirection.EXIT_RIGHT, ManeuverDirection.MERGE_RIGHT -> "靠右行駛"
            ManeuverDirection.U_TURN -> "迴轉"
            ManeuverDirection.STRAIGHT, ManeuverDirection.UNKNOWN -> "直行"
        }
    }

    private fun canSpeak(key: String, nowMs: Long, cooldownMs: Long): Boolean {
        val last = cooldownMap[key] ?: 0L
        if (nowMs - last < cooldownMs) return false
        cooldownMap[key] = nowMs
        return true
    }

    private fun playTick() {
        runCatching { toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP, 90) }
    }

    private fun playDingDong() {
        runCatching {
            toneGenerator?.startTone(ToneGenerator.TONE_PROP_ACK, 260)
        }
    }

    fun playWarningChime() {
        runCatching {
            toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP2, 220)
        }
    }

    fun speakImmediate(text: String, flushQueue: Boolean) {
        if (!isTtsReady || !isEnabled || text.isBlank()) return
        requestNavigationAudioFocus()
        val queueMode = if (flushQueue) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val utteranceId = "navihud_${System.currentTimeMillis()}"
        runCatching {
            tts?.speak(text, queueMode, null, utteranceId)
        }
    }

    private fun requestNavigationAudioFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (focusRequest == null) {
                focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .build()
            }
            focusRequest?.let { am.requestAudioFocus(it) }
        }
    }

    private fun abandonNavigationAudioFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
        }
    }

    fun shutdown() {
        isTtsReady = false
        isEnabled = false
        abandonNavigationAudioFocus()
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        runCatching { toneGenerator?.release() }
        tts = null
        toneGenerator = null
        cooldownMap.clear()
    }
}
