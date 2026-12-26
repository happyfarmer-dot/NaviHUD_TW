package tw.navihud.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import tw.navihud.data.repository.HudStateRepository
import tw.navihud.engine.GoogleMapsLaneBarDetector
import java.util.concurrent.Executors

/**
 * 模組 B-9 & 雙輔助抓取引擎 (`MapsAccessibilityService`)
 *
 * 1. 動態遍歷 Google Maps 畫面節點（500ms 防抖），精準萃取底部「剩餘時間」、「剩餘距離」與「預計抵達時間」，
 *    並判斷是否處於「實際導航行駛中」（排除「探索」、「個人中心」、「開始」預覽畫面）。
 * 2. 在 Android 11+ (API 30+) 且距離轉彎 `<= 450m` 時，輕量掃描 Google Maps 頂部導航列下方
 *    自帶的白色車道輔助小圖示 (`GoogleMapsLaneBarDetector`)，在記憶體內偵測車道數與高亮車道位置
 *    (絕不渲染截圖本身，零殘影)，供 `JunctionViewEngine` 作為 OSM 圖資之外的第二道防線。
 */
private const val ENABLE_SCREENSHOT_LANE_SCAN = false

class MapsAccessibilityService : AccessibilityService() {

    companion object {
        private const val DEBOUNCE_INTERVAL_MS = 500L
        private const val LANE_SCAN_INTERVAL_MS = 1200L

        val DURATION_REGEX = Regex(
            """(\d+\s*小時\s*\d+\s*分(?:鐘)?|\d+\s*小時|\d+\s*分(?:鐘)?)"""
        )

        val TRIP_DISTANCE_REGEX = Regex(
            """(\d+(?:\.\d+)?\s*(?:公里|km|公尺))(?!\s*後)""",
            RegexOption.IGNORE_CASE
        )

        val ETA_REGEX = Regex(
            """((?:上午|下午|清晨|凌晨|中午|傍晚|晚上)\s*\d{1,2}:\d{2}|\d{1,2}:\d{2}\s*(?:到達|抵達)|\b\d{1,2}:\d{2}\b)"""
        )

        private val DRIVING_GUIDANCE_KEYWORDS = listOf(
            "車道", "靠左", "靠右", "中間", "內側", "外側",
            "上橋", "高架", "平面", "慢車道", "側車道", "引道", "主線",
            "交流道", "出口", "匝道", "系統",
            "岔路", "點鐘方向", "圓環", "迴轉",
            "紅綠燈", "號誌", "左轉", "右轉"
        )

        fun isActivelyNavigatingScreen(
            nodes: List<Pair<String, Boolean>>,
            foundDuration: String?,
            foundDistance: String?
        ): Boolean {
            if (foundDuration == null || foundDistance == null) return false
            val hasNonNavTab = nodes.any { (txt, isBottom) ->
                isBottom && (txt == "探索" || txt == "個人中心" || txt == "開始" || txt == "當地氛圍")
            }
            return !hasNonNavTab
        }

        fun extractTripSummaryFromNodes(
            nodes: List<Pair<String, Boolean>>
        ): Triple<String?, String?, String?> {
            var foundDuration: String? = null
            var foundDistance: String? = null
            var foundEta: String? = null

            val sortedNodes = nodes.sortedByDescending { it.second }

            for ((rawText, isBottom) in sortedNodes) {
                val text = rawText.trim()
                if (text.isEmpty()) continue

                if (text.contains("•") || text.contains("·") || text.contains("・")) {
                    val parts = text.split(Regex("""[•·・]""")).map { it.trim() }
                    for (part in parts) {
                        if (foundDistance == null) {
                            TRIP_DISTANCE_REGEX.find(part)?.let {
                                foundDistance = it.groupValues[1].replace("\\s+".toRegex(), " ").trim()
                            }
                        }
                        if (foundEta == null) {
                            ETA_REGEX.find(part)?.let {
                                foundEta = it.groupValues[1]
                                    .replace("到達", "")
                                    .replace("抵達", "")
                                    .trim()
                            }
                        }
                    }
                }

                if (foundDuration == null) {
                    DURATION_REGEX.find(text)?.let { match ->
                        val prefixIdx = match.range.first
                        val prefix = if (prefixIdx > 0) text.substring(0, prefixIdx) else ""
                        if (!prefix.contains("慢") && !prefix.contains("快") && !prefix.contains("省")) {
                            foundDuration = match.groupValues[1].replace("\\s+".toRegex(), " ").trim()
                        }
                    }
                }

                if (foundDistance == null && (isBottom || text.contains("公里"))) {
                    TRIP_DISTANCE_REGEX.find(text)?.let { match ->
                        foundDistance = match.groupValues[1].replace("\\s+".toRegex(), " ").trim()
                    }
                }

                if (foundEta == null && (isBottom || text.contains("上午") || text.contains("下午") || text.contains("到達"))) {
                    ETA_REGEX.find(text)?.let { match ->
                        val rawEta = match.groupValues[1]
                            .replace("到達", "")
                            .replace("抵達", "")
                            .trim()
                        if (rawEta.isNotEmpty()) {
                            foundEta = rawEta
                        }
                    }
                }
            }

            return Triple(foundDuration, foundDistance, foundEta)
        }
    }

    private val laneScanExecutor = Executors.newSingleThreadExecutor()
    private var lastProcessedTimestampMs: Long = 0L
    private var lastLaneScanTimestampMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        HudStateRepository.onAccessibilityTripSummaryUpdated(isEnabled = true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val eventType = event.eventType
        if (eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) {
            return
        }

        val pkg = event.packageName?.toString() ?: return
        if (pkg != MapsNotificationListenerService.GOOGLE_MAPS_PACKAGE) return

        val now = System.currentTimeMillis()
        if (now - lastProcessedTimestampMs < DEBOUNCE_INTERVAL_MS) return
        lastProcessedTimestampMs = now

        val rootNode = rootInActiveWindow ?: return
        val screenHeight = resources.displayMetrics.heightPixels.coerceAtLeast(800)

        val collectedNodes = mutableListOf<Pair<String, Boolean>>()
        val topGuidanceNodes = mutableListOf<String>()

        traverseNodeTree(
            node = rootNode,
            screenHeight = screenHeight,
            collectedNodes = collectedNodes,
            topGuidanceNodes = topGuidanceNodes,
            depth = 0
        )

        val (foundDuration, foundDistance, foundEta) = extractTripSummaryFromNodes(collectedNodes)
        val isNavigating = isActivelyNavigatingScreen(collectedNodes, foundDuration, foundDistance)

        if (foundDuration != null || foundDistance != null || foundEta != null) {
            HudStateRepository.onAccessibilityTripSummaryUpdated(
                isEnabled = true,
                remainingDuration = foundDuration,
                remainingDistance = foundDistance,
                eta = foundEta
            )
        } else {
            HudStateRepository.onAccessibilityTripSummaryUpdated(isEnabled = true)
        }

        if (topGuidanceNodes.isNotEmpty()) {
            HudStateRepository.onDrivingScreenNodesCaptured(
                screenGuidanceNodes = topGuidanceNodes.distinct()
            )
        }

        if (!isNavigating) {
            HudStateRepository.onGoogleMapsLaneBarDetected(isActivelyNavigating = false, laneBar = null)
            return
        }

        val currentState = HudStateRepository.uiState.value
        val dist = currentState.navInstruction.distanceMeters
        // v5.1.0：停用截圖車道掃描（截圖會包含本 HUD 自身文字，造成自我回授誤判）
        if (ENABLE_SCREENSHOT_LANE_SCAN && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            currentState.isJunctionViewEnabled &&
            dist in 1..450 &&
            now - lastLaneScanTimestampMs >= LANE_SCAN_INTERVAL_MS
        ) {
            lastLaneScanTimestampMs = now
            scanMapsNativeLaneBar(currentState.navInstruction.primaryDirection)
        } else {
            HudStateRepository.onGoogleMapsLaneBarDetected(isActivelyNavigating = true, laneBar = null)
        }
    }

    private fun scanMapsNativeLaneBar(primaryDirection: tw.navihud.data.model.ManeuverDirection) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        runCatching {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                laneScanExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        runCatching {
                            val hwBuffer = screenshot.hardwareBuffer
                            val fullBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, screenshot.colorSpace)
                            if (fullBitmap != null) {
                                val swBitmap = fullBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                hwBuffer.close()
                                val detectedBar = GoogleMapsLaneBarDetector.detectFromScreenBitmap(
                                    fullBitmap = swBitmap,
                                    primaryDirection = primaryDirection
                                )
                                swBitmap.recycle()
                                HudStateRepository.onGoogleMapsLaneBarDetected(
                                    isActivelyNavigating = true,
                                    laneBar = detectedBar
                                )
                            } else {
                                hwBuffer.close()
                            }
                        }
                    }

                    override fun onFailure(errorCode: Int) = Unit
                }
            )
        }
    }

    private fun traverseNodeTree(
        node: AccessibilityNodeInfo?,
        screenHeight: Int,
        collectedNodes: MutableList<Pair<String, Boolean>>,
        topGuidanceNodes: MutableList<String>,
        depth: Int
    ) {
        if (node == null || depth > 18 || collectedNodes.size > 160) return

        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val isBottomHalf = bounds.centerY() >= (screenHeight * 0.55f)
        val isTopBanner = bounds.centerY() in 1..(screenHeight * 0.40f).toInt()

        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()

        if (text.isNotEmpty()) {
            collectedNodes.add(Pair(text, isBottomHalf))
            if (isTopBanner && DRIVING_GUIDANCE_KEYWORDS.any { text.contains(it) }) {
                topGuidanceNodes.add(text)
            }
        }
        if (desc.isNotEmpty() && desc != text) {
            collectedNodes.add(Pair(desc, isBottomHalf))
            if (isTopBanner && DRIVING_GUIDANCE_KEYWORDS.any { desc.contains(it) }) {
                topGuidanceNodes.add(desc)
            }
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            traverseNodeTree(
                node = node.getChild(i),
                screenHeight = screenHeight,
                collectedNodes = collectedNodes,
                topGuidanceNodes = topGuidanceNodes,
                depth = depth + 1
            )
        }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        laneScanExecutor.shutdownNow()
        HudStateRepository.onGoogleMapsLaneBarDetected(false, null)
        HudStateRepository.onAccessibilityTripSummaryUpdated(isEnabled = false)
        super.onDestroy()
    }
}
