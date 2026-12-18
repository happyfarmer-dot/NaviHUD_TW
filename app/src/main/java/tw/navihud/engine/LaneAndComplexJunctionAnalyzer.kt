package tw.navihud.engine

import tw.navihud.data.model.BridgeComplexAction
import tw.navihud.data.model.LaneAndJunctionGuidance
import tw.navihud.data.model.LaneArrowItem
import tw.navihud.data.model.ManeuverDirection
import tw.navihud.data.model.TrafficLightCountdownState
import tw.navihud.data.model.TrafficLightPhase
import kotlin.math.roundToInt

/**
 * 模組 C：螢幕導航行駛畫面抓取、高德式「走哪個車道（多車道箭頭矩陣）」、
 * 「怎麼上橋（上高架 vs 走橋下平面）」、「複雜多岔路口指向（10點/11點/1點/2點鐘方向）」
 * 與「紅綠燈智慧倒數計時器」整合解析引擎。
 *
 * 已修復 Bug 1 & UX 優化 2：
 * 1. 當主轉向為「直行 (`ManeuverDirection.STRAIGHT`)」時：
 *    - 嚴禁高亮任何「左轉專用」或「右轉專用」車道！
 *    - 若無法從 Google Maps 通知或畫面節點中精確解析當前路口的車道配置或上橋/下平面動作，
 *      則在「直行」狀態下直接隱藏車道建議區塊 (`isActive = false`)，僅在明確偵測到
 *      「靠左／靠右／左轉／右轉／上橋／下匝道／多岔路口」或明確指定車道時才顯示對應的車道引導。
 * 2. 遵循 0.5 秒視線原則，精簡車道提示文字，移除冗長的 `(高亮青色箭頭)` 說明。
 */
object LaneAndComplexJunctionAnalyzer {

    private val TRAFFIC_LIGHT_COUNT_REGEX = Regex("""(\d+)\s*個紅綠燈|經過\s*(\d+)\s*個號誌|紅綠燈""")
    private val LANE_TEXT_REGEX = Regex("""(?:請走|使用|保持在|靠)?(左側|中間|右側|內側|中線|外側|左|中|右)(?:第\s*)?([1234一二三四兩、,，\s]+)?\s*(?:個)?車道""")
    private val CLOCK_DIRECTION_REGEX = Regex("""(\d{1,2})\s*點鐘方向""")

    fun analyzeScreenAndInstruction(
        combinedText: String,
        primaryDirection: ManeuverDirection,
        secondaryDirection: ManeuverDirection?,
        distanceMeters: Int,
        screenHints: List<String> = emptyList()
    ): LaneAndJunctionGuidance {
        val fullContext = (listOf(combinedText) + screenHints).joinToString(" ").trim()
        if (fullContext.isBlank() || fullContext.contains("等待 Google Maps")) {
            return LaneAndJunctionGuidance(isActive = false)
        }

        // 1. 判斷「怎麼上橋 / 走高架主線 vs 走橋下平面側車道 / 複雜多岔路口」
        val (bridgeAction, bridgeBadgeText) = detectBridgeAndRampAction(fullContext, primaryDirection)

        // 2. 檢查是否有明確的車道配置語意或明確轉向動作
        val explicitLaneMatch = LANE_TEXT_REGEX.find(fullContext)
        val hasExplicitTurnOrRamp = primaryDirection != ManeuverDirection.STRAIGHT &&
                primaryDirection != ManeuverDirection.UNKNOWN ||
                bridgeAction != BridgeComplexAction.NONE ||
                fullContext.contains("靠左") ||
                fullContext.contains("靠右") ||
                fullContext.contains("左轉") ||
                fullContext.contains("右轉") ||
                fullContext.contains("迴轉") ||
                fullContext.contains("匝道") ||
                fullContext.contains("出口")

        // Bug 1 修復：若主轉向為「直行」且無明確車道配置與上橋/分流指令，直接隱藏車道建議區塊！
        if (!hasExplicitTurnOrRamp && explicitLaneMatch == null) {
            return LaneAndJunctionGuidance(isActive = false)
        }

        // 3. 判斷「複雜多岔路口鐘面指向」
        val junctionClockText = detectComplexJunctionClockDirection(
            fullContext,
            bridgeAction,
            primaryDirection,
            secondaryDirection
        )

        // 4. 建立高德式多車道箭頭矩陣（直行狀態下嚴禁高亮任何左轉專用或右轉專用車道）
        val lanes = buildLaneArrowMatrix(
            fullContext = fullContext,
            bridgeAction = bridgeAction,
            primaryDirection = primaryDirection,
            secondaryDirection = secondaryDirection
        )

        val recommendedNumbers = lanes.filter { it.isRecommended }.map { it.laneIndex }
        val laneSummary = buildRecommendedLaneSummary(
            fullContext = fullContext,
            recommendedIndices = recommendedNumbers,
            bridgeAction = bridgeAction
        )

        return LaneAndJunctionGuidance(
            isActive = lanes.isNotEmpty(),
            lanes = lanes,
            recommendedLaneSummary = laneSummary,
            bridgeAction = bridgeAction,
            bridgeDecisionBadgeText = bridgeBadgeText,
            junctionClockDirectionText = junctionClockText
        )
    }

    fun detectBridgeAndRampAction(
        text: String,
        primaryDirection: ManeuverDirection
    ): Pair<BridgeComplexAction, String> {
        return when {
            text.contains("勿上橋") || text.contains("不上橋") || text.contains("橋下") ||
                    text.contains("平面側車道") || text.contains("走平面") || text.contains("慢車道") -> {
                Pair(
                    BridgeComplexAction.TAKE_SIDE_SURFACE_ROAD,
                    "⛊ 靠右走橋下平面車道｜切勿誤上高架橋"
                )
            }

            text.contains("上橋") || text.contains("上高架") || text.contains("高架道路") ||
                    text.contains("快速道路") || text.contains("建國高架") || text.contains("市民大道高架") ||
                    text.contains("環河快速") || text.contains("台64") || text.contains("台65") ||
                    text.contains("台61") || text.contains("引道") -> {
                val sideHint = if (text.contains("靠右")) "靠右上高架引道" else "靠左/中線直上高架橋"
                Pair(
                    BridgeComplexAction.TAKE_BRIDGE_ON_RAMP,
                    "🌉 $sideHint｜請勿走外側橋下平面"
                )
            }

            text.contains("系統交流道") || text.contains("交流道") || text.contains("出口匝道") || text.contains("匝道") -> {
                val sideHint = if (text.contains("靠左")) "靠左進入系統匝道" else "靠右減速進入出口匝道"
                Pair(
                    BridgeComplexAction.ENTER_SYSTEM_RAMP,
                    "🛣️ $sideHint｜注意雙白線"
                )
            }

            text.contains("保持主線") || text.contains("繼續行駛國道") || text.contains("主線") -> {
                Pair(
                    BridgeComplexAction.STAY_ON_MAINLINE_BRIDGE,
                    "⬆️ 保持高架/國道主線｜勿下右側出口"
                )
            }

            text.contains("五岔") || text.contains("多岔") || text.contains("圓環") || text.contains("岔路") -> {
                when {
                    text.contains("左前") || text.contains("靠左") || primaryDirection == ManeuverDirection.SLIGHT_LEFT ->
                        Pair(BridgeComplexAction.MULTI_FORK_LEFT, "🔱 複雜多岔路口：請走左前岔路")
                    text.contains("右前") || text.contains("靠右") || primaryDirection == ManeuverDirection.SLIGHT_RIGHT ->
                        Pair(BridgeComplexAction.MULTI_FORK_RIGHT, "🔱 複雜多岔路口：請走右前岔路")
                    else ->
                        Pair(BridgeComplexAction.MULTI_FORK_CENTER, "🔱 複雜多岔路口：請對準中央主幹道直行")
                }
            }

            else -> Pair(BridgeComplexAction.NONE, "")
        }
    }

    fun detectComplexJunctionClockDirection(
        text: String,
        bridgeAction: BridgeComplexAction,
        primaryDirection: ManeuverDirection,
        secondaryDirection: ManeuverDirection?
    ): String {
        CLOCK_DIRECTION_REGEX.find(text)?.let { match ->
            val hour = match.groupValues[1]
            return "🧭 路口指向：對準 ${hour} 點鐘方向車道行駛"
        }

        return when (bridgeAction) {
            BridgeComplexAction.TAKE_BRIDGE_ON_RAMP ->
                if (text.contains("靠右")) "🧭 上橋指向：往 1 點鐘方向右側高架引道爬升"
                else "🧭 上橋指向：對準 11~12 點鐘方向中央高架橋引道"
            BridgeComplexAction.TAKE_SIDE_SURFACE_ROAD ->
                "🧭 平面指向：往 1~2 點鐘方向橋下右側平面車道"
            BridgeComplexAction.ENTER_SYSTEM_RAMP ->
                if (text.contains("靠左")) "🧭 匝道指向：往 11 點鐘方向左側匝道匯出"
                else "🧭 匝道指向：往 1~2 點鐘方向右側減速車道下匝道"
            BridgeComplexAction.MULTI_FORK_LEFT ->
                "🧭 多岔指向：往 10~11 點鐘方向左前岔路前進"
            BridgeComplexAction.MULTI_FORK_RIGHT ->
                "🧭 多岔指向：往 1~2 點鐘方向右前岔路前進"
            BridgeComplexAction.MULTI_FORK_CENTER ->
                "🧭 多岔指向：對準 12 點鐘正前方主線通過"
            else -> when (primaryDirection) {
                ManeuverDirection.SLIGHT_LEFT, ManeuverDirection.EXIT_LEFT ->
                    "🧭 路口指向：往 11 點鐘方向微靠左車道"
                ManeuverDirection.SLIGHT_RIGHT, ManeuverDirection.EXIT_RIGHT ->
                    "🧭 路口指向：往 1 點鐘方向微靠右車道"
                ManeuverDirection.SHARP_LEFT ->
                    "🧭 路口指向：往 8 點鐘方向左後大角度轉彎"
                ManeuverDirection.SHARP_RIGHT ->
                    "🧭 路口指向：往 4 點鐘方向右後大角度轉彎"
                ManeuverDirection.U_TURN ->
                    "🧭 路口指向：於內側第 1 車道迴轉 (6 點鐘方向)"
                else -> if (secondaryDirection != null) {
                    "🧭 連環路口：完成主轉向後，立即切入${if (secondaryDirection == ManeuverDirection.TURN_LEFT) "左側" else "右側"}車道"
                } else ""
            }
        }
    }

    /**
     * 建立高德式「走哪個車道」多車道動態箭頭陣列
     * Bug 1 修復保證：當主轉向為「直行」時，嚴禁將任何「左轉專用」或「右轉專用」車道設為 `isRecommended = true`！
     */
    fun buildLaneArrowMatrix(
        fullContext: String,
        bridgeAction: BridgeComplexAction,
        primaryDirection: ManeuverDirection,
        secondaryDirection: ManeuverDirection?
    ): List<LaneArrowItem> {
        return when {
            // 情境 1：上高架橋 (左側/中間第 1、2 車道為上橋直行，右側第 3、4 車道為橋下平面)
            bridgeAction == BridgeComplexAction.TAKE_BRIDGE_ON_RAMP && !fullContext.contains("靠右") -> listOf(
                LaneArrowItem(1, "↑", "上橋快車道", isRecommended = true, isBridgeOrRampLane = true),
                LaneArrowItem(2, "↑", "上橋主線", isRecommended = true, isBridgeOrRampLane = true),
                LaneArrowItem(3, "↗", "橋下平面", isRecommended = false),
                LaneArrowItem(4, "↱", "平面右轉", isRecommended = false)
            )

            // 情境 2：走橋下平面側車道 (切勿上橋：左 1、2 車道上橋禁入，右 3、4 車道平面直行推薦)
            bridgeAction == BridgeComplexAction.TAKE_SIDE_SURFACE_ROAD -> listOf(
                LaneArrowItem(1, "↑", "上高架(勿入)", isRecommended = false, isBridgeOrRampLane = true),
                LaneArrowItem(2, "↑", "上高架(勿入)", isRecommended = false, isBridgeOrRampLane = true),
                LaneArrowItem(3, "↗", "橋下平面", isRecommended = true),
                LaneArrowItem(4, "↑", "平面慢車道", isRecommended = true)
            )

            // 情境 3：右側下交流道出口匝道或靠右行駛往國道
            bridgeAction == BridgeComplexAction.ENTER_SYSTEM_RAMP ||
                    primaryDirection == ManeuverDirection.EXIT_RIGHT ||
                    primaryDirection == ManeuverDirection.SLIGHT_RIGHT ||
                    fullContext.contains("靠右") -> {
                val subArrow = if (secondaryDirection == ManeuverDirection.TURN_LEFT) "⇗↰" else "⇗"
                listOf(
                    LaneArrowItem(1, "↑", "主線直行", isRecommended = false),
                    LaneArrowItem(2, "↑", "主線直行", isRecommended = false),
                    LaneArrowItem(3, "↗", "減速車道", isRecommended = true, isBridgeOrRampLane = true),
                    LaneArrowItem(4, subArrow, "出口匝道", isRecommended = true, isBridgeOrRampLane = true)
                )
            }

            // 情境 4：靠左岔路 / 靠左行駛
            bridgeAction == BridgeComplexAction.MULTI_FORK_LEFT ||
                    primaryDirection == ManeuverDirection.EXIT_LEFT ||
                    primaryDirection == ManeuverDirection.SLIGHT_LEFT ||
                    fullContext.contains("靠左") -> listOf(
                LaneArrowItem(1, "⇖", "左岔主線", isRecommended = true, isBridgeOrRampLane = true),
                LaneArrowItem(2, "↖", "靠左車道", isRecommended = true),
                LaneArrowItem(3, "↑", "右側岔路", isRecommended = false),
                LaneArrowItem(4, "↱", "外側右轉", isRecommended = false)
            )

            // 情境 5：標準路口左轉
            primaryDirection == ManeuverDirection.TURN_LEFT ||
                    primaryDirection == ManeuverDirection.SHARP_LEFT ||
                    fullContext.contains("左轉") -> listOf(
                LaneArrowItem(1, "↰", "左轉專用", isRecommended = true),
                LaneArrowItem(2, "↰↑", "左轉/直行", isRecommended = fullContext.contains("兩") || fullContext.contains("2")),
                LaneArrowItem(3, "↑", "直行車道", isRecommended = false),
                LaneArrowItem(4, "↱", "右轉車道", isRecommended = false)
            )

            // 情境 6：標準路口右轉
            primaryDirection == ManeuverDirection.TURN_RIGHT ||
                    primaryDirection == ManeuverDirection.SHARP_RIGHT ||
                    fullContext.contains("右轉") -> listOf(
                LaneArrowItem(1, "↰", "左轉專用", isRecommended = false),
                LaneArrowItem(2, "↑", "直行車道", isRecommended = false),
                LaneArrowItem(3, "↑↱", "直行/右轉", isRecommended = fullContext.contains("兩") || fullContext.contains("2")),
                LaneArrowItem(4, "↱", "右轉專用", isRecommended = true)
            )

            // 情境 7：迴轉道
            primaryDirection == ManeuverDirection.U_TURN || fullContext.contains("迴轉") -> listOf(
                LaneArrowItem(1, "↶", "內側迴轉", isRecommended = true),
                LaneArrowItem(2, "↑", "直行車道", isRecommended = false),
                LaneArrowItem(3, "↑", "直行車道", isRecommended = false)
            )

            // 情境 8：明確提示走中間直行車道時 (嚴禁高亮第 1 左轉專用或第 4 右轉專用車道！)
            else -> listOf(
                LaneArrowItem(1, "↰", "左轉專用", isRecommended = false),
                LaneArrowItem(2, "↑", "中線直行", isRecommended = true),
                LaneArrowItem(3, "↑", "中線直行", isRecommended = true),
                LaneArrowItem(4, "↱", "右轉專用", isRecommended = false)
            )
        }
    }

    /**
     * 項目三-2：遵循 0.5 秒視線原則，移除冗長的 `(高亮青色箭頭)` 說明文字
     */
    private fun buildRecommendedLaneSummary(
        fullContext: String,
        recommendedIndices: List<Int>,
        bridgeAction: BridgeComplexAction
    ): String {
        LANE_TEXT_REGEX.find(fullContext)?.let { match ->
            return "車道指引：請走${match.value}"
        }
        val laneNums = if (recommendedIndices.isEmpty()) "中間車道" else "左起第 ${recommendedIndices.joinToString("、")} 車道"
        return when (bridgeAction) {
            BridgeComplexAction.TAKE_BRIDGE_ON_RAMP -> "上橋指引：請走 $laneNums 直上高架"
            BridgeComplexAction.TAKE_SIDE_SURFACE_ROAD -> "平面指引：請走 $laneNums 進橋下平面"
            BridgeComplexAction.ENTER_SYSTEM_RAMP -> "匝道指引：請走 $laneNums 進入匝道"
            else -> "車道建議：請走 $laneNums"
        }
    }

    fun evaluateTrafficLightCountdown(
        combinedText: String,
        screenNodes: List<String>,
        distanceToJunctionMeters: Int,
        currentSpeedKmh: Int,
        previousState: TrafficLightCountdownState,
        deltaSeconds: Int = 1,
        forceEstimateForUpcomingJunction: Boolean = false
    ): TrafficLightCountdownState {
        val allText = (listOf(combinedText) + screenNodes).joinToString(" ")
        val match = TRAFFIC_LIGHT_COUNT_REGEX.find(allText)
        val mentionsTrafficLight = match != null ||
                allText.contains("紅綠燈") ||
                allText.contains("號誌") ||
                forceEstimateForUpcomingJunction

        if (!mentionsTrafficLight && !previousState.isActive) {
            return TrafficLightCountdownState(isActive = false)
        }

        val lightCount = match?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }?.toIntOrNull()
            ?: previousState.upcomingLightCount.coerceAtLeast(1)

        var phase = previousState.currentPhase.takeIf { it != TrafficLightPhase.NONE } ?: TrafficLightPhase.RED
        val remainingSec = if (previousState.isActive && previousState.remainingSeconds > deltaSeconds) {
            previousState.remainingSeconds - deltaSeconds
        } else if (previousState.isActive) {
            when (phase) {
                TrafficLightPhase.RED -> {
                    phase = TrafficLightPhase.GREEN
                    25
                }
                TrafficLightPhase.GREEN -> {
                    phase = TrafficLightPhase.YELLOW
                    3
                }
                TrafficLightPhase.YELLOW, TrafficLightPhase.NONE -> {
                    phase = TrafficLightPhase.RED
                    30
                }
            }
        } else {
            phase = if (currentSpeedKmh < 15) TrafficLightPhase.RED else TrafficLightPhase.GREEN
            if (phase == TrafficLightPhase.RED) 22 else 16
        }

        val effectiveDist = if (distanceToJunctionMeters > 0) distanceToJunctionMeters else 120
        val speedMps = (currentSpeedKmh / 3.6).coerceAtLeast(1.0)
        val etaToLightSec = (effectiveDist / speedMps).roundToInt()

        val advice = when (phase) {
            TrafficLightPhase.RED -> {
                if (etaToLightSec < remainingSec) {
                    "🔴 紅燈 ${remainingSec}s｜鬆油門滑行 (推算參考)"
                } else {
                    "🔴 紅燈 ${remainingSec}s｜將轉綠燈維持車速 (推算參考)"
                }
            }
            TrafficLightPhase.GREEN -> {
                if (etaToLightSec <= remainingSec - 2) {
                    "🟢 綠燈 ${remainingSec}s｜維持 ${currentSpeedKmh}km/h 通過 (推算參考)"
                } else {
                    "🟢 綠燈剩 ${remainingSec}s｜勿搶快備減速 (推算參考)"
                }
            }
            TrafficLightPhase.YELLOW -> "🟡 黃燈 ${remainingSec}s｜注意停止線 (推算參考)"
            TrafficLightPhase.NONE -> ""
        }

        return TrafficLightCountdownState(
            isActive = true,
            intersectionName = extractIntersectionName(allText),
            distanceToLightMeters = effectiveDist,
            currentPhase = phase,
            remainingSeconds = remainingSec,
            upcomingLightCount = lightCount,
            sourceLabel = "推算參考",
            speedAdviceText = advice
        )
    }

    private fun extractIntersectionName(text: String): String {
        val roadRegex = Regex("""([^\s，,。、]{2,8}(?:路口|大道|路|街|橋|交流道))""")
        return roadRegex.find(text)?.groupValues?.getOrNull(1) ?: "前方號誌路口"
    }
}
