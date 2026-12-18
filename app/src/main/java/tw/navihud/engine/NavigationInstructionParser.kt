package tw.navihud.engine

import android.graphics.Bitmap
import tw.navihud.data.model.DistanceColorTier
import tw.navihud.data.model.ManeuverDirection
import tw.navihud.data.model.NavigationInstruction
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 高德式極簡導航指令解析引擎：
 * - 支援 State A（臨近轉向：分離超大距離數值與單位，並將路名前綴詞「前往/進入/往」弱化）
 * - 支援 State B（直行巡航無距離：隱藏距離欄，絕不顯示 0m，放大路名與次要預告膠囊）
 * - 支援出口/匝道/交流道/系統/國道/快速道路動態偵測 (`isExitOrHighway`) -> 翡翠綠圓角方塊 `#00A859` + 「出口」標籤
 */
object NavigationInstructionParser {

    private val HIGHWAY_KEYWORDS_REGEX = Regex(
        """(靠左行駛|靠右行駛|靠左|靠右|往[^\s，,。、；;]{1,12}方向|往(?:國道|台\d+線)[^\s，,。、；;]{0,8}|[^\s，,。、；;]{0,6}系統交流道|[^\s，,。、；;]{0,6}交流道|[^\s，,。、；;]{0,6}出口|[^\s，,。、；;]{0,4}匝道|系統)"""
    )

    private val EXIT_OR_HIGHWAY_REGEX = Regex(
        """(出口|匝道|交流道|系統|國道|快速道路)"""
    )

    private val DISTANCE_REGEX = Regex(
        """(\d+(?:\.\d+)?)\s*(公里|km|KM|公尺|米|m|M)"""
    )

    private val CHAINED_MANEUVER_REGEX = Regex(
        """(?:隨後|接著|然後|再)(向左微轉|向右微轉|向左急轉|向右急轉|左轉|右轉|靠左|靠右|迴轉|直行)"""
    )

    private val ROAD_PREFIX_STRIP_REGEX = Regex(
        """^(?:\d+(?:\.\d+)?\s*(?:公里|km|公尺|米|m)\s*(?:後)?\s*)?(前往|進入|朝|往|沿著|走)\s*(.+)$""",
        RegexOption.IGNORE_CASE
    )

    fun parseNotification(
        title: String,
        text: String,
        subText: String = "",
        iconBitmap: Bitmap? = null,
        explicitDistanceMeters: Int? = null
    ): NavigationInstruction {
        val combinedText = listOf(title, text, subText)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .trim()

        val distanceMeters = explicitDistanceMeters ?: extractDistanceMeters(combinedText)
        val (distNum, distUnit) = splitDistanceNumberAndUnit(distanceMeters)
        val formattedDistance = if (distanceMeters > 0) "$distNum $distUnit" else ""

        val colorTier = evaluateDistanceColorTier(distanceMeters)
        val progressRatio = calculateProgressFillRatio(distanceMeters)

        val chainedMatch = CHAINED_MANEUVER_REGEX.find(combinedText)
        val primaryTextSegment = if (chainedMatch != null) {
            combinedText.substring(0, chainedMatch.range.first)
        } else {
            combinedText
        }

        val primaryDirection = detectDirection(primaryTextSegment)
        val secondaryActionToken = chainedMatch?.groupValues?.getOrNull(1)
        val secondaryDirection = secondaryActionToken?.let { detectDirection(it) }
        val secondaryLabel = chainedMatch?.value

        val isMainlineContinue = primaryTextSegment.contains("繼續走") || primaryTextSegment.contains("繼續行駛")
        val isExitOrHighway = !isMainlineContinue && EXIT_OR_HIGHWAY_REGEX.containsMatchIn(combinedText)
        val highlightedKeywords = extractHighlightedKeywords(combinedText)

        // 去冗贅化：分離路名前綴 (如「前往」、「進入」) 與核心目標路名
        val rawMainTarget = title.ifBlank { text }.trim()
        val cleanedPrimarySegment = if (chainedMatch != null && rawMainTarget.contains(chainedMatch.value)) {
            rawMainTarget.substring(0, rawMainTarget.indexOf(chainedMatch.value)).trim().trimEnd('，', ',', ' ')
        } else {
            rawMainTarget
        }

        val (prefix, destination) = splitRoadPrefixAndDestination(cleanedPrimarySegment, text)
        val displayRoadName = if (prefix.isNotBlank()) "$prefix $destination" else destination

        return NavigationInstruction(
            rawTitle = title,
            rawText = text,
            distanceMeters = distanceMeters,
            distanceNumberText = distNum,
            distanceUnitText = distUnit,
            formattedDistance = formattedDistance,
            roadPrefix = prefix,
            roadDestination = destination,
            primaryRoadName = displayRoadName,
            primaryDirection = primaryDirection,
            secondaryDirection = secondaryDirection,
            secondaryActionLabel = secondaryLabel,
            isExitOrHighway = isExitOrHighway,
            highlightedKeywords = highlightedKeywords,
            progressRatio = progressRatio,
            colorTier = colorTier,
            originalIconBitmap = iconBitmap
        )
    }

    private fun splitDistanceNumberAndUnit(distanceMeters: Int): Pair<String, String> {
        return when {
            distanceMeters <= 0 -> Pair("", "")
            distanceMeters >= 1000 -> Pair(String.format(Locale.US, "%.1f", distanceMeters / 1000.0), "km")
            else -> Pair(distanceMeters.toString(), "m")
        }
    }

    private fun splitRoadPrefixAndDestination(primaryTitle: String, fallbackText: String): Pair<String, String> {
        val candidate = primaryTitle.ifBlank { fallbackText }
            .trim()
            .trimStart('・', '•', '·', '-', '–', '—', ' ')
        if (candidate.isBlank()) return Pair("", "等待 Google Maps 導航指引...")

        val match = ROAD_PREFIX_STRIP_REGEX.find(candidate)
        if (match != null) {
            val prefix = match.groupValues[1].trim()
            val dest = match.groupValues[2].trim().removeSuffix("前進").trim().trimStart('・', '•', '·', ' ')
            return Pair(prefix, dest.ifBlank { candidate })
        }

        // 處理「朝興華一路357巷前進」這類無空白格式
        if (candidate.startsWith("朝") && candidate.endsWith("前進") && candidate.length > 3) {
            val road = candidate.removePrefix("朝").removeSuffix("前進").trim()
            return Pair("前往", road)
        }

        val withoutDist = candidate
            .replace(Regex("""^\d+(?:\.\d+)?\s*(?:公里|km|公尺|米|m)\s*(?:後)?\s*""", RegexOption.IGNORE_CASE), "")
            .trim()
            .trimStart('・', '•', '·', '-', ' ')
        return Pair("", withoutDist.ifBlank { candidate })
    }

    fun extractDistanceMeters(text: String): Int {
        val match = DISTANCE_REGEX.find(text) ?: return 0
        val value = match.groupValues[1].toDoubleOrNull() ?: return 0
        val unit = match.groupValues[2].lowercase()
        return when (unit) {
            "公里", "km" -> (value * 1000.0).roundToInt()
            else -> value.roundToInt()
        }
    }

    fun evaluateDistanceColorTier(distanceMeters: Int): DistanceColorTier {
        return when {
            distanceMeters > 300 -> DistanceColorTier.CALM_BLUE
            distanceMeters >= 100 -> DistanceColorTier.AMBER_YELLOW
            else -> DistanceColorTier.ALERT_RED
        }
    }

    fun calculateProgressFillRatio(distanceMeters: Int, maxReferenceMeters: Int = 500): Float {
        if (distanceMeters <= 0) return 0f
        if (distanceMeters >= maxReferenceMeters) return 0.18f
        val ratio = 1.0f - (distanceMeters.toFloat() / maxReferenceMeters.toFloat()) * 0.82f
        return ratio.coerceIn(0.18f, 1.0f)
    }

    fun extractHighlightedKeywords(text: String): List<String> {
        return HIGHWAY_KEYWORDS_REGEX.findAll(text)
            .map { it.value.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
    }

    fun detectDirection(textSegment: String): ManeuverDirection {
        return when {
            textSegment.contains("迴轉") || textSegment.contains("掉頭") -> ManeuverDirection.U_TURN
            textSegment.contains("向左急轉") -> ManeuverDirection.SHARP_LEFT
            textSegment.contains("向右急轉") -> ManeuverDirection.SHARP_RIGHT
            textSegment.contains("向左微轉") || textSegment.contains("微靠左") || textSegment.contains("斜左") || textSegment.contains("左前") -> ManeuverDirection.SLIGHT_LEFT
            textSegment.contains("向右微轉") || textSegment.contains("微靠右") || textSegment.contains("斜右") || textSegment.contains("右前") -> ManeuverDirection.SLIGHT_RIGHT
            textSegment.contains("靠左") && (textSegment.contains("出口") || textSegment.contains("匝道")) -> ManeuverDirection.EXIT_LEFT
            textSegment.contains("靠右") && (textSegment.contains("出口") || textSegment.contains("匝道")) -> ManeuverDirection.EXIT_RIGHT
            textSegment.contains("靠左") -> ManeuverDirection.SLIGHT_LEFT
            textSegment.contains("靠右") -> ManeuverDirection.SLIGHT_RIGHT
            textSegment.contains("左轉") || textSegment.contains("向左轉") -> ManeuverDirection.TURN_LEFT
            textSegment.contains("右轉") || textSegment.contains("向右轉") -> ManeuverDirection.TURN_RIGHT
            textSegment.contains("匯入") && textSegment.contains("左") -> ManeuverDirection.MERGE_LEFT
            textSegment.contains("匯入") -> ManeuverDirection.MERGE_RIGHT
            textSegment.contains("繼續走") || textSegment.contains("繼續行駛") || textSegment.contains("直行") -> ManeuverDirection.STRAIGHT
            textSegment.contains("下匝道") || textSegment.contains("出口") || textSegment.contains("系統交流道") -> ManeuverDirection.EXIT_RIGHT
            textSegment.contains("繼續") -> ManeuverDirection.STRAIGHT
            else -> ManeuverDirection.STRAIGHT
        }
    }
}
