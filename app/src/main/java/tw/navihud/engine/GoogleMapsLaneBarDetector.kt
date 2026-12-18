package tw.navihud.engine

import android.graphics.Bitmap
import tw.navihud.data.model.ManeuverDirection

/**
 * 資料來源二：Google Maps 頂部原生「車道輔助小圖示條」極輕量偵測器
 *
 * 當 Google Maps 快到複雜路口時，原廠綠色頂部導航橫幅下方有時會顯示一排白色小車道箭頭。
 * 本工具僅掃描該狹長區域（高度約佔螢幕 12%~22%），偵測是否有明顯的白色亮區分群，
 * 推估車道總數與高亮推薦車道位置，作為 OSM 圖資未覆蓋時的輔助校正依據。
 */
object GoogleMapsLaneBarDetector {

    data class DetectedMapsLaneBar(
        val laneCount: Int,
        val recommendedIndices: List<Int>
    )

    /**
     * 從全螢幕截圖中分析 Google Maps 原生頂部車道列（若有出現）
     */
    fun detectFromScreenBitmap(
        fullBitmap: Bitmap,
        primaryDirection: ManeuverDirection
    ): DetectedMapsLaneBar? {
        val w = fullBitmap.width
        val h = fullBitmap.height
        if (w < 120 || h < 240) return null

        // Google Maps 原生車道輔助列位於螢幕上方 13% ~ 22% 左右、水平置中區間
        val minY = (h * 0.13f).toInt()
        val maxY = (h * 0.22f).toInt()
        val minX = (w * 0.20f).toInt()
        val maxX = (w * 0.80f).toInt()
        val bandWidth = (maxX - minX).coerceAtLeast(1)

        val buckets = 12
        val brightHits = IntArray(buckets)
        val dimHits = IntArray(buckets)

        val stepX = (bandWidth / 60).coerceAtLeast(2)
        val stepY = ((maxY - minY) / 14).coerceAtLeast(2)

        for (y in minY..maxY step stepY) {
            for (x in minX until maxX step stepX) {
                val px = fullBitmap.getPixel(x, y)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF

                val bucket = (((x - minX).toFloat() / bandWidth) * buckets).toInt().coerceIn(0, buckets - 1)
                // 純白高亮車道箭頭
                if (r >= 225 && g >= 225 && b >= 225) {
                    brightHits[bucket]++
                } else if (g > r + 25 && g in 110..180) {
                    // 半透明暗綠/灰的未選中車道箭頭
                    dimHits[bucket]++
                }
            }
        }

        val activeBuckets = (0 until buckets).filter { brightHits[it] >= 3 || dimHits[it] >= 4 }
        if (activeBuckets.size < 2) return null

        val estimatedLanes = (activeBuckets.size / 2).coerceIn(2, 5)
        val recommended = mutableListOf<Int>()
        for (laneIdx in 0 until estimatedLanes) {
            val startB = (laneIdx * buckets) / estimatedLanes
            val endB = (((laneIdx + 1) * buckets) / estimatedLanes).coerceAtLeast(startB + 1)
            val laneBrightSum = (startB until endB).sumOf { brightHits[it] }
            if (laneBrightSum >= 4) {
                recommended.add(laneIdx)
            }
        }

        if (recommended.isEmpty()) {
            // 若無法穩定分出亮暗，依主轉向補齊合理車道
            val fallbackIdx = when (primaryDirection) {
                ManeuverDirection.TURN_LEFT, ManeuverDirection.SHARP_LEFT,
                ManeuverDirection.SLIGHT_LEFT, ManeuverDirection.EXIT_LEFT, ManeuverDirection.U_TURN -> 0
                ManeuverDirection.TURN_RIGHT, ManeuverDirection.SHARP_RIGHT,
                ManeuverDirection.SLIGHT_RIGHT, ManeuverDirection.EXIT_RIGHT -> estimatedLanes - 1
                else -> estimatedLanes / 2
            }
            recommended.add(fallbackIdx)
        }

        return DetectedMapsLaneBar(
            laneCount = estimatedLanes,
            recommendedIndices = recommended
        )
    }
}
