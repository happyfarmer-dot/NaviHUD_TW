package tw.navihud.engine

/**
 * 項目四-3：全台測速圖資空間索引（Geohash 網格索引）工具
 *
 * 將台灣經緯度座標編碼為 Precision 6 (約 1.2km x 0.6km 網格) 的 Base32 Geohash 字串，
 * 並支援即時算出當前車輛所在網格及周圍 8 個相鄰網格 (九宮格)，
 * 供 Room SQLite 透過 B-Tree Index `WHERE geohash IN (:neighborHashes)` 毫秒級撈取候選測速點，
 * 即使匯入全台數千筆 CSV 測速圖資仍維持極低 CPU 佔用與省電表現。
 */
object GeohashUtil {

    private const val BASE32 = "0123456789bcdefghjkmnpqrstuvwxyz"
    const val DEFAULT_PRECISION = 6

    // Precision 6 的經緯度網格步長 (約 ΔLat ≈ 0.005493°, ΔLon ≈ 0.010986°)
    private const val LAT_STEP_P6 = 0.0054931640625
    private const val LON_STEP_P6 = 0.010986328125

    /**
     * 將經緯度編碼為指定精度的 Geohash
     */
    fun encode(latitude: Double, longitude: Double, precision: Int = DEFAULT_PRECISION): String {
        val clampedLat = latitude.coerceIn(-90.0, 90.0)
        val clampedLon = longitude.coerceIn(-180.0, 180.0)

        var minLat = -90.0
        var maxLat = 90.0
        var minLon = -180.0
        var maxLon = 180.0

        val result = StringBuilder(precision)
        var isEvenBit = true
        var bit = 0
        var chIndex = 0

        while (result.length < precision) {
            if (isEvenBit) {
                val mid = (minLon + maxLon) / 2.0
                if (clampedLon >= mid) {
                    chIndex = (chIndex shl 1) or 1
                    minLon = mid
                } else {
                    chIndex = chIndex shl 1
                    maxLon = mid
                }
            } else {
                val mid = (minLat + maxLat) / 2.0
                if (clampedLat >= mid) {
                    chIndex = (chIndex shl 1) or 1
                    minLat = mid
                } else {
                    chIndex = chIndex shl 1
                    maxLat = mid
                }
            }

            isEvenBit = !isEvenBit
            bit++
            if (bit == 5) {
                result.append(BASE32[chIndex])
                bit = 0
                chIndex = 0
            }
        }
        return result.toString()
    }

    /**
     * 取得當前座標所在網格與周圍 8 個相鄰網格 (共 9 個 Geohash 網格，涵蓋約 3.6km x 1.8km 範圍)
     */
    fun getNineGridNeighbors(
        latitude: Double,
        longitude: Double,
        precision: Int = DEFAULT_PRECISION
    ): List<String> {
        val totalBits = precision.coerceIn(1, 12) * 5
        val lonBits = (totalBits + 1) / 2
        val latBits = totalBits / 2
        val latStep = 180.0 / (1L shl latBits).toDouble()
        val lonStep = 360.0 / (1L shl lonBits).toDouble()

        val hashes = LinkedHashSet<String>(9)
        for (dLat in -1..1) {
            for (dLon in -1..1) {
                val lat = (latitude + dLat * latStep).coerceIn(-89.999, 89.999)
                val lon = (longitude + dLon * lonStep).coerceIn(-179.999, 179.999)
                hashes.add(encode(lat, lon, precision))
            }
        }
        return hashes.toList()
    }
}
