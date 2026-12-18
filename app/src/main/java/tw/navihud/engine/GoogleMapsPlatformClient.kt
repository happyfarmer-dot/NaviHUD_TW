package tw.navihud.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.google.gson.JsonParser
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.roundToInt

/**
 * Google Maps Platform 官方 API 整合客戶端 (`GoogleMapsPlatformClient`)
 *
 * 1. **Street View Static API** (`street-view-static-api-web-api`):
 *    - 先呼叫免費 `/streetview/metadata` 確認 `status == "OK"`（零費用防呆），
 *      有戶外街景圖時才請求實景圖片（`source=outdoor`, `fov=95`, `pitch=0`, `return_error_code=true`），
 *      讓路口放大視窗直接顯示前方路口真實街景照片＋高亮轉彎大箭頭！
 * 2. **Roads API Speed Limits** (`roads-api-web-api`):
 *    - 透過 `https://roads.googleapis.com/v1/speedLimits?path=lat,lon` 取得 Google 官方道路速限（自動支援 KPH / MPH 換算）。
 * 3. 無 API Key 或網路異常時回傳 null，系統自動無縫降級回 100% 免費的 OSM/OSRM 現地實景路網。
 */
object GoogleMapsPlatformClient {

    private const val STREET_VIEW_METADATA_URL = "https://maps.googleapis.com/maps/api/streetview/metadata"
    private const val STREET_VIEW_IMAGE_URL = "https://maps.googleapis.com/maps/api/streetview"
    private const val ROADS_SPEED_LIMITS_URL = "https://roads.googleapis.com/v1/speedLimits"

    fun buildStreetViewMetadataUrl(latitude: Double, longitude: Double, apiKey: String): String {
        val loc = URLEncoder.encode("$latitude,$longitude", "UTF-8")
        val key = URLEncoder.encode(apiKey.trim(), "UTF-8")
        return "$STREET_VIEW_METADATA_URL?location=$loc&source=outdoor&key=$key"
    }

    fun buildStreetViewImageUrl(
        latitude: Double,
        longitude: Double,
        headingDeg: Float,
        apiKey: String,
        width: Int = 640,
        height: Int = 360,
        fov: Int = 95,
        pitch: Int = 0
    ): String {
        val normHeading = (((headingDeg.roundToInt()) % 360) + 360) % 360
        val clampedFov = fov.coerceIn(10, 120)
        val clampedPitch = pitch.coerceIn(-90, 90)
        val loc = URLEncoder.encode("$latitude,$longitude", "UTF-8")
        val key = URLEncoder.encode(apiKey.trim(), "UTF-8")
        return "$STREET_VIEW_IMAGE_URL?size=${width}x${height}&location=$loc&heading=$normHeading&fov=$clampedFov&pitch=$clampedPitch&source=outdoor&return_error_code=true&key=$key"
    }

    fun buildRoadsSpeedLimitsUrl(latitude: Double, longitude: Double, apiKey: String): String {
        val path = URLEncoder.encode("$latitude,$longitude", "UTF-8")
        val key = URLEncoder.encode(apiKey.trim(), "UTF-8")
        return "$ROADS_SPEED_LIMITS_URL?path=$path&key=$key"
    }

    /**
     * 先透過免費 Metadata API 驗證前方是否有戶外街景，再抓取實景 Bitmap
     */
    fun fetchStreetViewJunctionBitmapSync(
        latitude: Double,
        longitude: Double,
        headingDeg: Float,
        apiKey: String
    ): Bitmap? {
        if (apiKey.isBlank()) return null

        // Step 1: 免費 metadata 預檢，避免為無街景的隧道/偏鄉產生無效圖片計費
        if (!hasOutdoorStreetViewMetadataSync(latitude, longitude, apiKey)) {
            return null
        }

        // Step 2: 抓取 640x360 戶外街景圖（車頭朝向 headingDeg）
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(buildStreetViewImageUrl(latitude, longitude, headingDeg, apiKey))
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 3500
                readTimeout = 4500
            }
            if (conn.responseCode in 200..299) {
                conn.inputStream.use { BitmapFactory.decodeStream(it) }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    fun hasOutdoorStreetViewMetadataSync(latitude: Double, longitude: Double, apiKey: String): Boolean {
        if (apiKey.isBlank()) return false
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(buildStreetViewMetadataUrl(latitude, longitude, apiKey))
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2500
                readTimeout = 3000
            }
            if (conn.responseCode !in 200..299) {
                false
            } else {
                val jsonText = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                parseStreetViewMetadataStatus(jsonText) == "OK"
            }
        } catch (_: Exception) {
            false
        } finally {
            conn?.disconnect()
        }
    }

    fun parseStreetViewMetadataStatus(jsonText: String): String {
        if (jsonText.isBlank()) return ""
        return try {
            JsonParser.parseString(jsonText).asJsonObject.get("status")?.asString.orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * 查詢 Google Roads API 官方道路速限（回傳 km/h 整數；無權限或失敗時回傳 null）
     */
    fun fetchPostedSpeedLimitKmhSync(latitude: Double, longitude: Double, apiKey: String): Int? {
        if (apiKey.isBlank()) return null
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(buildRoadsSpeedLimitsUrl(latitude, longitude, apiKey))
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 3000
                readTimeout = 3500
            }
            if (conn.responseCode !in 200..299) {
                null
            } else {
                val jsonText = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                parseRoadsSpeedLimitJson(jsonText)
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * 解析 Google Roads API `speedLimits` 回傳 JSON，自動將 MPH 換算為 KPH
     */
    fun parseRoadsSpeedLimitJson(jsonText: String): Int? {
        if (jsonText.isBlank()) return null
        return try {
            val root = JsonParser.parseString(jsonText).asJsonObject
            val limits = root.getAsJsonArray("speedLimits") ?: return null
            if (limits.size() == 0) return null
            val first = limits[0].asJsonObject
            val rawVal = first.get("speedLimit")?.asDouble ?: return null
            val units = first.get("units")?.asString?.uppercase().orEmpty()
            val kmh = if (units == "MPH") rawVal * 1.60934 else rawVal
            kmh.roundToInt().coerceIn(20, 130)
        } catch (_: Exception) {
            null
        }
    }
}
