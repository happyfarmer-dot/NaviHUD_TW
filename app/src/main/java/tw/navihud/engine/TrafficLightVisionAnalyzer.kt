package tw.navihud.engine

import tw.navihud.data.model.TrafficLightPhase
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 方案 1 核心演算法：端側即時紅綠燈視覺分析器 (`TrafficLightVisionAnalyzer`)
 *
 * 專為台灣道路前擋風玻璃視角設計（純 Kotlin、零外部巨型模型相依、100% JVM 可單元測試）：
 * 1. **上方天際／龍門 ROI 掃描（畫面頂部 4%～46%）**：天然排除下方前車煞車燈、尾燈與反光地面。
 * 2. **台灣 LED 號誌 HSV 精準色域 + 黑色燈箱外框對比驗證**：
 *    - 偵測高飽和高亮度紅／黃／綠聚類（Blob），並驗證其上下左右外圍是否為深色號誌金屬燈箱，
 *      大幅降低陽光眩光、霓虹招牌與白色雲層誤判。
 * 3. **7 段式 LED 倒數數字 OCR 讀取**：
 *    - 針對偵測到的號誌燈箱鄰近區域進行二值化 7 段顯示器特徵比對，支援 0～99 秒解析，
 *      並要求跨幀呈現「單調遞減（t, t-1）」才採信為高信心度實測倒數秒數。
 * 4. **3 幀時間軸共識濾波 ＋ 紅轉綠瞬間事件偵測**：
 *    - 消除畫面抖動閃爍；偵測到 `RED -> GREEN` 瞬間立即回報 `justTurnedGreen = true`，
 *      供語音引擎即時播報「綠燈亮了，請起步」並自動校準該路口週期！
 */
class TrafficLightVisionAnalyzer {

    data class FrameVisionResult(
        val detectedPhase: TrafficLightPhase,
        val confidence: Float,
        val ocrCountdownSeconds: Int?, // 僅在跨幀遞減驗證通過時回傳精準秒數
        val justTurnedGreen: Boolean,
        val observedRedDurationSec: Int?
    )

    private val recentPhases = ArrayDeque<TrafficLightPhase>()
    private var stablePhase: TrafficLightPhase = TrafficLightPhase.NONE
    private var redStartedEpochMs: Long? = null

    private var lastRawOcrDigit: Int? = null
    private var lastRawOcrEpochMs: Long = 0L
    private var confirmedOcrDigit: Int? = null
    private var confirmedOcrEpochMs: Long = 0L

    fun reset() {
        recentPhases.clear()
        stablePhase = TrafficLightPhase.NONE
        redStartedEpochMs = null
        lastRawOcrDigit = null
        confirmedOcrDigit = null
    }

    /**
     * 分析一幀 ARGB8888 像素緩衝區（寬 `width`、高 `height`）
     */
    fun analyzeArgbFrame(
        pixels: IntArray,
        width: Int,
        height: Int,
        nowEpochMs: Long = System.currentTimeMillis()
    ): FrameVisionResult {
        if (width < 32 || height < 32 || pixels.size < width * height) {
            return FrameVisionResult(TrafficLightPhase.NONE, 0f, null, false, null)
        }

        val roiTop = (height * 0.04f).toInt().coerceAtLeast(2)
        val roiBottom = (height * 0.46f).toInt().coerceAtMost(height - 3)
        val roiLeft = (width * 0.10f).toInt().coerceAtLeast(2)
        val roiRight = (width * 0.90f).toInt().coerceAtMost(width - 3)

        var redScore = 0
        var greenScore = 0
        var yellowScore = 0

        var redSumX = 0L
        var redSumY = 0L
        var redCount = 0
        var greenSumX = 0L
        var greenSumY = 0L
        var greenCount = 0

        val step = if (width >= 320) 2 else 1

        var y = roiTop
        while (y < roiBottom) {
            val rowOffset = y * width
            var x = roiLeft
            while (x < roiRight) {
                val color = pixels[rowOffset + x]
                val r = (color ushr 16) and 0xFF
                val g = (color ushr 8) and 0xFF
                val b = color and 0xFF

                val colorClass = classifyTrafficLedPixel(r, g, b)
                if (colorClass != TrafficLightPhase.NONE) {
                    // 檢查周圍是否具有暗色燈箱背景對比（排除白天空/太陽/招牌大面積色塊）
                    val hasDarkHousing = checkDarkHousingAround(pixels, width, height, x, y, radius = max(4, width / 40))
                    val weight = if (hasDarkHousing) 3 else 1
                    when (colorClass) {
                        TrafficLightPhase.RED -> {
                            redScore += weight
                            if (hasDarkHousing) {
                                redSumX += x
                                redSumY += y
                                redCount++
                            }
                        }
                        TrafficLightPhase.GREEN -> {
                            greenScore += weight
                            if (hasDarkHousing) {
                                greenSumX += x
                                greenSumY += y
                                greenCount++
                            }
                        }
                        TrafficLightPhase.YELLOW -> {
                            yellowScore += weight
                        }
                        TrafficLightPhase.NONE -> Unit
                    }
                }
                x += step
            }
            y += step
        }

        val minThreshold = max(12, (width * height) / 16000)
        val rawPhase = when {
            redScore >= minThreshold && redScore >= greenScore * 1.25f && redScore >= yellowScore * 1.2f ->
                TrafficLightPhase.RED
            greenScore >= minThreshold && greenScore >= redScore * 1.25f && greenScore >= yellowScore * 1.2f ->
                TrafficLightPhase.GREEN
            yellowScore >= minThreshold && yellowScore >= redScore * 1.2f && yellowScore >= greenScore * 1.2f ->
                TrafficLightPhase.YELLOW
            else -> TrafficLightPhase.NONE
        }

        val maxScore = maxOf(redScore, greenScore, yellowScore)
        val confidence = if (rawPhase == TrafficLightPhase.NONE) {
            0f
        } else {
            (maxScore.toFloat() / (minThreshold * 4f)).coerceIn(0.35f, 0.99f)
        }

        // 若偵測到紅/綠燈箱中心，掃描其鄰近區域嘗試讀取 7 段倒數 LED 數字
        val rawOcrSec = if (rawPhase == TrafficLightPhase.RED && redCount > 0) {
            val cx = (redSumX / redCount).toInt()
            val cy = (redSumY / redCount).toInt()
            tryReadSevenSegmentCountdownNear(pixels, width, height, cx, cy, isRed = true)
        } else if (rawPhase == TrafficLightPhase.GREEN && greenCount > 0) {
            val cx = (greenSumX / greenCount).toInt()
            val cy = (greenSumY / greenCount).toInt()
            tryReadSevenSegmentCountdownNear(pixels, width, height, cx, cy, isRed = false)
        } else {
            null
        }

        val verifiedOcr = updateOcrMonotonicFilter(rawOcrSec, nowEpochMs)

        // 3 幀多數決時間軸平滑濾波 + 紅轉綠瞬間事件偵測
        recentPhases.addLast(rawPhase)
        while (recentPhases.size > 3) recentPhases.removeFirst()

        val consensus = recentPhases
            .filter { it != TrafficLightPhase.NONE }
            .groupingBy { it }
            .eachCount()
            .maxByOrNull { it.value }
            ?.takeIf { it.value >= 2 }
            ?.key ?: TrafficLightPhase.NONE

        var justTurnedGreen = false
        var observedRedDurationSec: Int? = null

        if (consensus == TrafficLightPhase.RED) {
            if (redStartedEpochMs == null) {
                redStartedEpochMs = nowEpochMs
            }
        } else if (consensus == TrafficLightPhase.GREEN && stablePhase == TrafficLightPhase.RED) {
            justTurnedGreen = true
            redStartedEpochMs?.let { startMs ->
                val dur = ((nowEpochMs - startMs) / 1000L).toInt()
                if (dur in 5..150) observedRedDurationSec = dur
            }
            redStartedEpochMs = null
        } else if (consensus == TrafficLightPhase.NONE && recentPhases.all { it == TrafficLightPhase.NONE }) {
            redStartedEpochMs = null
        }

        if (consensus != TrafficLightPhase.NONE) {
            stablePhase = consensus
        } else if (recentPhases.size >= 3 && recentPhases.all { it == TrafficLightPhase.NONE }) {
            stablePhase = TrafficLightPhase.NONE
        }

        return FrameVisionResult(
            detectedPhase = stablePhase,
            confidence = confidence,
            ocrCountdownSeconds = verifiedOcr,
            justTurnedGreen = justTurnedGreen,
            observedRedDurationSec = observedRedDurationSec
        )
    }

    /**
     * 純數學 HSV 轉換與台灣 LED 交通號誌色域分類（不依賴 android.graphics.Color，100% JVM 可測）
     */
    fun classifyTrafficLedPixel(r: Int, g: Int, b: Int): TrafficLightPhase {
        val rf = r / 255f
        val gf = g / 255f
        val bf = b / 255f
        val cMax = maxOf(rf, gf, bf)
        val cMin = minOf(rf, gf, bf)
        val delta = cMax - cMin

        if (cMax < 0.55f || delta < 0.25f) return TrafficLightPhase.NONE
        val sat = delta / cMax
        if (sat < 0.45f) return TrafficLightPhase.NONE

        val hue = when {
            delta == 0f -> 0f
            cMax == rf -> 60f * (((gf - bf) / delta) % 6f)
            cMax == gf -> 60f * (((bf - rf) / delta) + 2f)
            else -> 60f * (((rf - gf) / delta) + 4f)
        }.let { if (it < 0f) it + 360f else it }

        return when {
            (hue <= 16f || hue >= 344f) && sat >= 0.55f && cMax >= 0.60f -> TrafficLightPhase.RED
            hue in 105f..178f && sat >= 0.45f && cMax >= 0.55f -> TrafficLightPhase.GREEN
            hue in 28f..55f && sat >= 0.55f && cMax >= 0.65f -> TrafficLightPhase.YELLOW
            else -> TrafficLightPhase.NONE
        }
    }

    private fun checkDarkHousingAround(
        pixels: IntArray,
        width: Int,
        height: Int,
        cx: Int,
        cy: Int,
        radius: Int
    ): Boolean {
        var darkCount = 0
        val offsets = arrayOf(
            Pair(-radius, 0), Pair(radius, 0),
            Pair(0, -radius), Pair(0, radius)
        )
        for ((dx, dy) in offsets) {
            val nx = (cx + dx).coerceIn(0, width - 1)
            val ny = (cy + dy).coerceIn(0, height - 1)
            val c = pixels[ny * width + nx]
            val luma = (((c ushr 16) and 0xFF) * 299 + ((c ushr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
            if (luma < 85) darkCount++
        }
        return darkCount >= 2
    }

    /**
     * 嘗試於號誌燈箱左右兩側讀取台灣常見的 2 位數 7 段式 LED 倒數計時器
     */
    private fun tryReadSevenSegmentCountdownNear(
        pixels: IntArray,
        width: Int,
        height: Int,
        cx: Int,
        cy: Int,
        isRed: Boolean
    ): Int? {
        val boxW = max(14, width / 16)
        val boxH = max(18, height / 14)
        // 掃描右側與左側倒數顯示窗
        val candidateBoxes = listOf(
            intArrayOf(cx + boxW / 2, cy - boxH / 2, boxW, boxH),
            intArrayOf(cx - (boxW * 3) / 2, cy - boxH / 2, boxW, boxH)
        )
        for (box in candidateBoxes) {
            val left = box[0].coerceIn(0, width - 8)
            val top = box[1].coerceIn(0, height - 10)
            val bw = min(box[2], width - left)
            val bh = min(box[3], height - top)
            if (bw < 10 || bh < 12) continue

            val halfW = bw / 2
            val tens = decodeSingleSevenSegmentDigit(pixels, width, left, top, halfW, bh, isRed)
            val ones = decodeSingleSevenSegmentDigit(pixels, width, left + halfW, top, bw - halfW, bh, isRed)
            if (tens != null && ones != null) {
                val value = tens * 10 + ones
                if (value in 1..99) return value
            } else if (ones != null && ones in 1..9) {
                return ones
            }
        }
        return null
    }

    /**
     * 7 段顯示器標準位元遮罩解碼 (a=top, b=top-right, c=bot-right, d=bot, e=bot-left, f=top-left, g=mid)
     */
    fun decodeSingleSevenSegmentDigit(
        pixels: IntArray,
        stride: Int,
        left: Int,
        top: Int,
        w: Int,
        h: Int,
        isRed: Boolean
    ): Int? {
        if (w < 5 || h < 7) return null

        fun segmentLit(rx0: Float, ry0: Float, rx1: Float, ry1: Float): Boolean {
            val x0 = left + (w * rx0).toInt()
            val y0 = top + (h * ry0).toInt()
            val x1 = (left + (w * rx1).toInt()).coerceAtLeast(x0 + 1)
            val y1 = (top + (h * ry1).toInt()).coerceAtLeast(y0 + 1)
            var lit = 0
            var total = 0
            for (py in y0 until y1) {
                val row = py * stride
                for (px in x0 until x1) {
                    total++
                    val c = pixels[row + px]
                    val phase = classifyTrafficLedPixel((c ushr 16) and 0xFF, (c ushr 8) and 0xFF, c and 0xFF)
                    if ((isRed && phase == TrafficLightPhase.RED) || (!isRed && phase == TrafficLightPhase.GREEN)) {
                        lit++
                    }
                }
            }
            return total > 0 && (lit.toFloat() / total.toFloat()) >= 0.35f
        }

        var mask = 0
        if (segmentLit(0.25f, 0.02f, 0.75f, 0.18f)) mask = mask or 0b0000001 // a
        if (segmentLit(0.75f, 0.15f, 0.98f, 0.45f)) mask = mask or 0b0000010 // b
        if (segmentLit(0.75f, 0.55f, 0.98f, 0.85f)) mask = mask or 0b0000100 // c
        if (segmentLit(0.25f, 0.82f, 0.75f, 0.98f)) mask = mask or 0b0001000 // d
        if (segmentLit(0.02f, 0.55f, 0.25f, 0.85f)) mask = mask or 0b0010000 // e
        if (segmentLit(0.02f, 0.15f, 0.25f, 0.45f)) mask = mask or 0b0100000 // f
        if (segmentLit(0.25f, 0.42f, 0.75f, 0.58f)) mask = mask or 0b1000000 // g

        return when (mask) {
            0b0111111 -> 0
            0b0000110 -> 1
            0b1011011 -> 2
            0b1001111 -> 3
            0b1100110 -> 4
            0b1101101 -> 5
            0b1111101 -> 6
            0b0000111 -> 7
            0b1111111 -> 8
            0b1101111 -> 9
            else -> null
        }
    }

    /**
     * 跨幀單調遞減驗證：只有連續觀察到「t -> t-1」合理遞減才確認為真實倒數秒數，避免雜訊誤報
     */
    private fun updateOcrMonotonicFilter(rawDigit: Int?, nowEpochMs: Long): Int? {
        if (rawDigit != null) {
            val prev = lastRawOcrDigit
            val dtSec = ((nowEpochMs - lastRawOcrEpochMs) / 1000.0)
            if (prev != null && dtSec in 0.4..3.5) {
                val expectedDrop = prev - rawDigit
                if (expectedDrop in 1..4 && abs(expectedDrop - dtSec) <= 1.8) {
                    confirmedOcrDigit = rawDigit
                    confirmedOcrEpochMs = nowEpochMs
                }
            }
            lastRawOcrDigit = rawDigit
            lastRawOcrEpochMs = nowEpochMs
        }

        val confirmed = confirmedOcrDigit ?: return null
        val elapsedSinceConfirm = ((nowEpochMs - confirmedOcrEpochMs) / 1000L).toInt()
        if (elapsedSinceConfirm > 5) {
            confirmedOcrDigit = null
            return null
        }
        return (confirmed - elapsedSinceConfirm).coerceAtLeast(1)
    }
}
