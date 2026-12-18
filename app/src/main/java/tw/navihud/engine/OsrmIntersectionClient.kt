package tw.navihud.engine

import com.google.gson.JsonParser
import tw.navihud.data.model.ManeuverDirection
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 免費開源 OSRM (Open Source Routing Machine) 路口幾何與車道解析客戶端 (`OsrmIntersectionClient`)
 *
 * 100% 採用公開免費圖資（`router.project-osrm.org` 與 OpenStreetMap 節點幾何），絕不引入任何付費 API。
 * 解析 OSRM `routes[0].legs[0].steps[].intersections[]` 內的：
 * - `bearings[]`：各岔路真實羅盤角度 (0..359)
 * - `entry[]`：各岔路是否可合法駛入
 * - `in` / `out`：進入與駛出岔路索引
 * - `lanes[].indications` + `lanes[].valid`：精確車道箭頭與建議高亮車道
 */
object OsrmIntersectionClient {

    private const val OSRM_ROUTE_BASE = "https://router.project-osrm.org/route/v1/driving"

    data class OsrmLaneItem(
        val indications: List<ManeuverDirection>,
        val isRecommended: Boolean,
        val isActive: Boolean
    )

    data class OsrmIntersectionGeometry(
        val latitude: Double,
        val longitude: Double,
        val compassBearings: List<Int>,
        val relativeBearings: List<Int>, // 車頭向上相對角度 (0=正前, 90=右, 180=後方來向, 270=左)
        val entries: List<Boolean>,
        val enterBearingRelative: Int,
        val exitBearingRelative: Int,
        val lanes: List<OsrmLaneItem>,
        val nextRoadName: String = "",
        val distanceMeters: Int = 0
    )

    /**
     * 將絕對羅盤方位角（0..359）依據車輛行進航向轉換為車頭向上相對角度（0=正前, 90=右, 180=後方, 270=左）
     */
    fun toHeadingUpRelativeBearing(compassBearing: Int, vehicleHeadingDeg: Float): Int {
        val raw = ((compassBearing - vehicleHeadingDeg.roundToInt()) % 360 + 360) % 360
        return raw
    }

    /**
     * 計算兩組 WGS-84 經緯度間的真實羅盤方位角 (0..359)
     */
    fun calculateCompassBearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Int {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dLon = Math.toRadians(lon2 - lon1)
        val y = sin(dLon) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLon)
        val deg = Math.toDegrees(atan2(y, x))
        return ((deg.roundToInt() % 360) + 360) % 360
    }

    /**
     * 解析 OSRM 單一車道方向標籤（如 "left", "slight left", "through", "slight right", "right", "uturn"）
     */
    fun parseOsrmIndication(indication: String): ManeuverDirection {
        val norm = indication.trim().lowercase().replace("_", " ")
        return when (norm) {
            "uturn", "reverse" -> ManeuverDirection.U_TURN
            "sharp left" -> ManeuverDirection.SHARP_LEFT
            "slight left" -> ManeuverDirection.SLIGHT_LEFT
            "left" -> ManeuverDirection.TURN_LEFT
            "sharp right" -> ManeuverDirection.SHARP_RIGHT
            "slight right" -> ManeuverDirection.SLIGHT_RIGHT
            "right" -> ManeuverDirection.TURN_RIGHT
            "straight", "through", "none" -> ManeuverDirection.STRAIGHT
            else -> ManeuverDirection.STRAIGHT
        }
    }

    /**
     * 離線/即時解析 OSRM Route API JSON 中的所有路口幾何 (`bearings`, `entry`, `in`, `out`, `lanes`)
     */
    fun parseOsrmRouteIntersectionsJson(
        jsonText: String,
        fallbackHeadingDeg: Float = 0f
    ): List<OsrmIntersectionGeometry> {
        if (jsonText.isBlank()) return emptyList()
        val results = mutableListOf<OsrmIntersectionGeometry>()
        try {
            val root = JsonParser.parseString(jsonText).asJsonObject
            val routes = root.getAsJsonArray("routes") ?: return emptyList()
            if (routes.size() == 0) return emptyList()
            val legs = routes[0].asJsonObject.getAsJsonArray("legs") ?: return emptyList()
            if (legs.size() == 0) return emptyList()
            val steps = legs[0].asJsonObject.getAsJsonArray("steps") ?: return emptyList()

            for (stepElem in steps) {
                val stepObj = stepElem.asJsonObject
                val roadName = stepObj.get("name")?.asString.orEmpty()
                val stepDist = stepObj.get("distance")?.asDouble?.roundToInt() ?: 0
                val intersections = stepObj.getAsJsonArray("intersections") ?: continue

                for (intElem in intersections) {
                    val intObj = intElem.asJsonObject
                    val locArr = intObj.getAsJsonArray("location")
                    val lon = locArr?.get(0)?.asDouble ?: 0.0
                    val lat = locArr?.get(1)?.asDouble ?: 0.0

                    val bearingsArr = intObj.getAsJsonArray("bearings") ?: continue
                    val compassBearings = mutableListOf<Int>()
                    for (b in bearingsArr) {
                        compassBearings.add(((b.asInt % 360) + 360) % 360)
                    }
                    if (compassBearings.isEmpty()) continue

                    val entryArr = intObj.getAsJsonArray("entry")
                    val entries = compassBearings.indices.map { idx ->
                        if (entryArr != null && idx < entryArr.size()) entryArr[idx].asBoolean else true
                    }

                    val inIdx = intObj.get("in")?.asInt
                    val outIdx = intObj.get("out")?.asInt

                    // 若 OSRM 提供 `in` 索引，進場方位角 + 180° 即為車輛行進方向 (heading-up)
                    val headingDeg = if (inIdx != null && inIdx in compassBearings.indices) {
                        ((compassBearings[inIdx] + 180) % 360).toFloat()
                    } else {
                        fallbackHeadingDeg
                    }

                    val relativeBearings = compassBearings.map { toHeadingUpRelativeBearing(it, headingDeg) }
                    val enterRel = if (inIdx != null && inIdx in relativeBearings.indices) relativeBearings[inIdx] else 180
                    val exitRel = if (outIdx != null && outIdx in relativeBearings.indices) relativeBearings[outIdx] else 0

                    val lanesList = mutableListOf<OsrmLaneItem>()
                    val lanesArr = intObj.getAsJsonArray("lanes")
                    if (lanesArr != null) {
                        for (lElem in lanesArr) {
                            val lObj = lElem.asJsonObject
                            val valid = lObj.get("valid")?.asBoolean ?: false
                            val indArr = lObj.getAsJsonArray("indications")
                            val dirs = mutableListOf<ManeuverDirection>()
                            if (indArr != null) {
                                for (iElem in indArr) {
                                    dirs.add(parseOsrmIndication(iElem.asString))
                                }
                            }
                            if (dirs.isEmpty()) dirs.add(ManeuverDirection.STRAIGHT)
                            lanesList.add(
                                OsrmLaneItem(
                                    indications = dirs,
                                    isRecommended = valid,
                                    isActive = valid
                                )
                            )
                        }
                    }

                    results.add(
                        OsrmIntersectionGeometry(
                            latitude = lat,
                            longitude = lon,
                            compassBearings = compassBearings,
                            relativeBearings = relativeBearings,
                            entries = entries,
                            enterBearingRelative = enterRel,
                            exitBearingRelative = exitRel,
                            lanes = lanesList,
                            nextRoadName = roadName,
                            distanceMeters = stepDist
                        )
                    )
                }
            }
        } catch (_: Exception) {
            // 優雅降級回傳已解析項目
        }
        return results
    }

    /**
     * 依車輛目前位置與航向，向免費公開 OSRM 伺服器查詢前方約 280 公尺路段之真實路口分支幾何
     */
    fun queryForwardIntersectionSync(
        latitude: Double,
        longitude: Double,
        bearingDeg: Float,
        lookaheadMeters: Double = 280.0
    ): OsrmIntersectionGeometry? {
        var conn: HttpURLConnection? = null
        return try {
            val rad = Math.toRadians(bearingDeg.toDouble())
            val dLat = (lookaheadMeters * cos(rad)) / 111_320.0
            val cosLat = cos(Math.toRadians(latitude)).coerceAtLeast(0.1)
            val dLon = (lookaheadMeters * sin(rad)) / (111_320.0 * cosLat)
            val destLat = latitude + dLat
            val destLon = longitude + dLon

            val urlStr = "$OSRM_ROUTE_BASE/$longitude,$latitude;$destLon,$destLat?steps=true&overview=false&annotations=false"
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 3500
                readTimeout = 4000
                setRequestProperty("User-Agent", "NaviHUD_TW/4.0 (Android; OpenSource)")
            }
            if (conn.responseCode !in 200..299) {
                null
            } else {
                val jsonText = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val all = parseOsrmRouteIntersectionsJson(jsonText, bearingDeg)
                // 優先挑選岔路數 >= 3 或有 lanes 資訊的第一個複雜路口
                all.firstOrNull { it.compassBearings.size >= 3 || it.lanes.isNotEmpty() }
                    ?: all.firstOrNull()
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
