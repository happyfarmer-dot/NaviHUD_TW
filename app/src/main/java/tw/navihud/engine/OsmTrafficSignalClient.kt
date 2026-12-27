package tw.navihud.engine

import com.google.gson.JsonParser
import tw.navihud.data.local.OsmTrafficSignalEntity
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 方案 2：OpenStreetMap (OSM) 真實紅綠燈座標查詢與前方錐形空間匹配引擎 (`OsmTrafficSignalClient`)
 *
 * 1. 透過 Overpass API 查詢車輛周圍 650 公尺內所有真實 `highway=traffic_signals` 節點，快取至本地 Room。
 * 2. 依據車輛座標與行駛方位角，僅匹配「正前方 ±45° 錐形範圍內、距離 12m～450m」的真實紅綠燈，
 *    杜絕在無紅綠燈的小巷口虛構假紅綠燈。
 */
object OsmTrafficSignalClient {

    private const val OVERPASS_ENDPOINT = "https://overpass-api.de/api/interpreter"
    private const val EARTH_RADIUS_M = 6_371_000.0

    data class MatchedTrafficSignal(
        val signal: OsmTrafficSignalEntity,
        val distanceMeters: Int,
        val bearingDiffDegrees: Double
    )

    fun queryOverpassSignalsSync(latitude: Double, longitude: Double): List<OsmTrafficSignalEntity> {
        var conn: HttpURLConnection? = null
        return try {
            val query = """
                [out:json][timeout:5];
                node(around:650,$latitude,$longitude)["highway"="traffic_signals"]->.sigs;
                way(bn.sigs)["highway"]["name"]->.roads;
                .sigs out body;
                .roads out body;
            """.trimIndent()
            val body = "data=" + URLEncoder.encode(query, "UTF-8")

            conn = (URL(OVERPASS_ENDPOINT).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4500
                readTimeout = 5500
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                setRequestProperty("User-Agent", "NaviHUD_TW/5.4 (Android)")
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

            if (conn.responseCode !in 200..299) {
                emptyList()
            } else {
                val jsonText = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                parseOverpassSignalsJson(jsonText)
            }
        } catch (_: Exception) {
            emptyList()
        } finally {
            conn?.disconnect()
        }
    }

    fun parseOverpassSignalsJson(jsonText: String): List<OsmTrafficSignalEntity> {
        if (jsonText.isBlank()) return emptyList()
        val results = mutableListOf<OsmTrafficSignalEntity>()
        try {
            val root = JsonParser.parseString(jsonText).asJsonObject
            val elements = root.getAsJsonArray("elements") ?: return emptyList()

            // 先從回傳的 way["highway"]["name"] 建立「節點 ID -> 相交路名集合」反查表
            val nodeRoadNames = HashMap<Long, LinkedHashSet<String>>()
            for (elem in elements) {
                val obj = elem.asJsonObject
                if (obj.get("type")?.asString != "way") continue
                val wayName = obj.getAsJsonObject("tags")?.get("name")?.asString?.trim().orEmpty()
                if (wayName.isBlank()) continue
                val nodesArr = obj.getAsJsonArray("nodes") ?: continue
                for (n in nodesArr) {
                    val nid = n.asLong
                    nodeRoadNames.getOrPut(nid) { LinkedHashSet() }.add(wayName)
                }
            }

            for (elem in elements) {
                val obj = elem.asJsonObject
                val typeStr = obj.get("type")?.asString
                if (typeStr != null && typeStr != "node") continue
                val idNum = obj.get("id")?.asLong ?: continue
                val lat = obj.get("lat")?.asDouble ?: continue
                val lon = obj.get("lon")?.asDouble ?: continue
                val tags = obj.getAsJsonObject("tags")
                val explicitName = tags?.get("name")?.asString?.trim()
                    ?: tags?.get("ref")?.asString?.trim()
                    ?: ""
                val inferredIntersectionName = if (explicitName.isNotBlank()) {
                    explicitName
                } else {
                    val roads = nodeRoadNames[idNum]?.toList().orEmpty()
                    when {
                        roads.size >= 2 -> "${roads[0]}×${roads[1]}口"
                        roads.size == 1 -> if (roads[0].endsWith("口")) roads[0] else "${roads[0]}口"
                        else -> ""
                    }
                }
                results.add(
                    OsmTrafficSignalEntity(
                        id = "OSM-SIG-$idNum",
                        name = inferredIntersectionName,
                        latitude = lat,
                        longitude = lon,
                        geohash = GeohashUtil.encode(lat, lon)
                    )
                )
            }
        } catch (_: Exception) {
            return emptyList()
        }
        return results
    }

    /**
     * 從候選 OSM 紅綠燈節點中，找出車輛正前方 (±45°, 12m..450m) 最近的一座真實號誌
     */
    fun findNearestAheadSignal(
        vehicleLat: Double,
        vehicleLon: Double,
        vehicleBearing: Float,
        candidates: List<OsmTrafficSignalEntity>,
        maxDistanceMeters: Double = 450.0,
        minDistanceMeters: Double = 0.0,
        coneHalfAngleDeg: Double = 45.0
    ): MatchedTrafficSignal? {
        if (candidates.isEmpty()) return null
        var best: MatchedTrafficSignal? = null
        for (sig in candidates) {
            val dist = haversineMeters(vehicleLat, vehicleLon, sig.latitude, sig.longitude)
            if (dist < minDistanceMeters || dist > maxDistanceMeters) continue
            val bearingToSig = initialBearingDegrees(vehicleLat, vehicleLon, sig.latitude, sig.longitude)
            val diff = angularDiffDegrees(vehicleBearing.toDouble(), bearingToSig)
            // v5.1.0 停止線鎖定：距離 <= 15m（停在停止線前 / GPS 微越線）時方位角不可靠，放寬錐角
            val effectiveCone = if (dist <= 15.0) 120.0 else coneHalfAngleDeg
            if (diff > effectiveCone) continue

            if (best == null || dist < best.distanceMeters) {
                best = MatchedTrafficSignal(
                    signal = sig,
                    distanceMeters = dist.toInt(),
                    bearingDiffDegrees = diff
                )
            }
        }
        return best
    }

    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
                sin(dLon / 2) * sin(dLon / 2)
        val c = 2 * atan2(sqrt(a), sqrt(1 - a))
        return EARTH_RADIUS_M * c
    }

    fun initialBearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dLon = Math.toRadians(lon2 - lon1)
        val y = sin(dLon) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLon)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    private fun angularDiffDegrees(a: Double, b: Double): Double {
        val diff = abs(a - b) % 360.0
        return if (diff > 180.0) 360.0 - diff else diff
    }
}
