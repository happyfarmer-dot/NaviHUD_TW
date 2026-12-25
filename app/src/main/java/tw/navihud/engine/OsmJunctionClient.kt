package tw.navihud.engine

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import tw.navihud.data.local.OsmJunctionEntity
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * OpenStreetMap (OSM) 台灣路口車道拓撲與內建重點高架交流道圖資載入器
 *
 * 1. 支援載入 `assets/tw_junctions.json`（台灣都會區重點高架分流、國道出口匝道、複雜路口）。
 * 2. 支援透過 OSM Overpass API 即時查詢車輛前方道路的 `lanes`、`turn:lanes`、`destination:lanes` 與 `bridge` 標籤，
 *    解析後自動快取進本地 Room `osm_junctions` 資料庫，離線或查詢失敗時優雅降級。
 */
object OsmJunctionClient {

    private val gson = Gson()
    private const val OVERPASS_ENDPOINT = "https://overpass-api.de/api/interpreter"

    private data class BuiltInJunctionDto(
        val id: String,
        val name: String,
        val latitude: Double,
        val longitude: Double,
        val bearing: Float,
        val templateType: String,
        val laneCount: Int,
        val turnLanes: List<String>?,
        val laneDestinations: List<String>?,
        val leftSignText: String?,
        val rightSignText: String?,
        val recommendedLaneIndices: List<Int>?,
        val bridgeLaneLabel: String?
    )

    fun loadBuiltInJunctionsFromAssets(
        context: Context,
        assetFileName: String = "tw_junctions.json"
    ): List<OsmJunctionEntity> {
        return context.assets.open(assetFileName).use { parseBuiltInJsonStream(it) }
    }

    fun parseBuiltInJsonStream(inputStream: InputStream): List<OsmJunctionEntity> {
        val reader = InputStreamReader(inputStream, Charsets.UTF_8)
        val type = object : TypeToken<List<BuiltInJunctionDto>>() {}.type
        val list: List<BuiltInJunctionDto> = gson.fromJson(reader, type) ?: emptyList()
        return list.map { dto ->
            OsmJunctionEntity(
                id = dto.id.trim(),
                name = dto.name.trim(),
                latitude = dto.latitude,
                longitude = dto.longitude,
                geohash = GeohashUtil.encode(dto.latitude, dto.longitude),
                bearing = dto.bearing,
                templateType = dto.templateType.trim(),
                laneCount = dto.laneCount.coerceIn(2, 6),
                turnLanes = dto.turnLanes ?: emptyList(),
                laneDestinations = dto.laneDestinations ?: emptyList(),
                leftSignText = dto.leftSignText.orEmpty(),
                rightSignText = dto.rightSignText.orEmpty(),
                recommendedLaneIndicesCsv = (dto.recommendedLaneIndices ?: emptyList()).joinToString(","),
                bridgeLaneLabel = dto.bridgeLaneLabel.orEmpty()
            )
        }
    }

    /**
     * 安全執行 Overpass HTTP POST 並解析回傳 JSON（含真實道路幾何 `geom` 以計算各岔路實際角度 `bearings[]`）
     */
    fun queryOverpassSync(latitude: Double, longitude: Double): List<OsmJunctionEntity> {
        var conn: HttpURLConnection? = null
        return try {
            val query = """
                [out:json][timeout:4];
                (
                  way(around:240,$latitude,$longitude)["highway"]["turn:lanes"];
                  way(around:240,$latitude,$longitude)["junction"="roundabout"];
                  way(around:120,$latitude,$longitude)["highway"~"motorway|trunk|primary|secondary|tertiary|motorway_link|trunk_link|primary_link"];
                );
                out tags center geom;
            """.trimIndent()
            val body = "data=" + URLEncoder.encode(query, "UTF-8")

            conn = (URL(OVERPASS_ENDPOINT).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4000
                readTimeout = 4500
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                setRequestProperty("User-Agent", "NaviHUD_TW/4.0 (Android; OpenSource)")
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

            if (conn.responseCode !in 200..299) {
                emptyList()
            } else {
                val jsonText = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                parseOverpassResponseJson(jsonText)
            }
        } catch (_: Exception) {
            emptyList()
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * 解析 Overpass API 回傳之 JSON 字串，萃取 `turn:lanes`、`destination:lanes`、`junction=roundabout`
     * 並由 `geometry` 節點座標計算真實路口各分支羅盤方位角 (`branchBearingsCsv`) 與可駛入性 (`branchEntriesCsv`)
     */
    fun parseOverpassResponseJson(jsonText: String): List<OsmJunctionEntity> {
        if (jsonText.isBlank()) return emptyList()
        val results = mutableListOf<OsmJunctionEntity>()

        try {
            val root = JsonParser.parseString(jsonText).asJsonObject
            val elements = root.getAsJsonArray("elements") ?: return emptyList()

            // 第一階段：從所有 way 的 geometry 節點建立共享節點 -> 岔路分支角度表
            val nodeBranchMap = mutableMapOf<String, MutableList<Pair<Int, Boolean>>>()
            for (elem in elements) {
                val obj = elem.asJsonObject
                val geom = obj.getAsJsonArray("geometry") ?: continue
                val tags = obj.getAsJsonObject("tags")
                val oneway = tags?.get("oneway")?.asString == "yes"
                val pts = mutableListOf<Pair<Double, Double>>()
                for (g in geom) {
                    val gObj = g.asJsonObject
                    val gLat = gObj.get("lat")?.asDouble ?: continue
                    val gLon = gObj.get("lon")?.asDouble ?: continue
                    pts.add(Pair(gLat, gLon))
                }
                for (i in pts.indices) {
                    val key = String.format(java.util.Locale.US, "%.5f,%.5f", pts[i].first, pts[i].second)
                    val branches = nodeBranchMap.getOrPut(key) { mutableListOf() }
                    if (i + 1 < pts.size) {
                        val bFwd = OsrmIntersectionClient.calculateCompassBearing(
                            pts[i].first, pts[i].second, pts[i + 1].first, pts[i + 1].second
                        )
                        branches.add(Pair(bFwd, true))
                    }
                    if (i - 1 >= 0) {
                        val bBack = OsrmIntersectionClient.calculateCompassBearing(
                            pts[i].first, pts[i].second, pts[i - 1].first, pts[i - 1].second
                        )
                        branches.add(Pair(bBack, !oneway))
                    }
                }
            }

            // 篩選出真正具有 >= 3 條岔路臂的交會節點
            val realJunctionNodes = nodeBranchMap.mapNotNull { (key, branches) ->
                val dedup = mutableListOf<Pair<Int, Boolean>>()
                for (br in branches) {
                    if (dedup.none { angularDiffDeg(it.first, br.first) < 16 }) {
                        dedup.add(br)
                    }
                }
                if (dedup.size >= 3) {
                    val parts = key.split(",")
                    val nLat = parts[0].toDoubleOrNull() ?: return@mapNotNull null
                    val nLon = parts[1].toDoubleOrNull() ?: return@mapNotNull null
                    Triple(nLat, nLon, dedup.sortedBy { it.first })
                } else {
                    null
                }
            }

            for (elem in elements) {
                val obj = elem.asJsonObject
                val idNum = obj.get("id")?.asLong ?: continue
                val center = obj.getAsJsonObject("center")
                val geom = obj.getAsJsonArray("geometry")
                val lat = center?.get("lat")?.asDouble
                    ?: geom?.takeIf { it.size() > 0 }?.get(0)?.asJsonObject?.get("lat")?.asDouble
                    ?: continue
                val lon = center?.get("lon")?.asDouble
                    ?: geom?.takeIf { it.size() > 0 }?.get(0)?.asJsonObject?.get("lon")?.asDouble
                    ?: continue
                val tags = obj.getAsJsonObject("tags") ?: continue

                val isRoundabout = tags.get("junction")?.asString == "roundabout"
                val turnLanesRaw = tags.get("turn:lanes")?.asString
                    ?: tags.get("turn:lanes:forward")?.asString

                // 找到最近的真實多岔節點（<= 85m）
                val nearestNode = realJunctionNodes.minByOrNull { (nLat, nLon, _) ->
                    SpatialEnforcementEngine.calculateDistanceMeters(lat, lon, nLat, nLon)
                }?.takeIf { (nLat, nLon, _) ->
                    SpatialEnforcementEngine.calculateDistanceMeters(lat, lon, nLat, nLon) <= 85.0
                }

                if (!isRoundabout && turnLanesRaw.isNullOrBlank() && nearestNode == null) continue

                val turnList = turnLanesRaw?.split("|")?.map { it.trim() }?.filter { it.isNotEmpty() }
                    ?: emptyList()

                val destRaw = tags.get("destination:lanes")?.asString
                    ?: tags.get("destination")?.asString
                    ?: ""
                val destList = if (destRaw.isNotBlank()) {
                    destRaw.split("|").map { it.trim().replace(";", " ") }
                } else {
                    emptyList()
                }

                val highway = tags.get("highway")?.asString.orEmpty()
                val roadName = tags.get("name")?.asString ?: tags.get("ref")?.asString ?: if (isRoundabout) "前方圓環" else "前方路口"
                val isBridgeOrMotorway = tags.has("bridge") ||
                        highway.contains("motorway") ||
                        highway.contains("trunk") ||
                        highway.endsWith("_link")

                val armCount = nearestNode?.third?.size ?: 4
                val templateType = when {
                    isRoundabout -> "ROUNDABOUT_TOP_DOWN"
                    armCount >= 5 -> "FIVE_WAY_STAR_TOP_DOWN"
                    tags.has("bridge") && destList.size >= 2 -> "INNER_OUTER_ELEVATED_SPLIT_3D"
                    isBridgeOrMotorway && destList.size >= 2 -> "TW_BRIDGE_SIGNBOARD_3D"
                    highway.contains("motorway") || highway.contains("trunk") -> "HIGHWAY_EXIT_3D"
                    else -> "CROSSROAD_TOP_DOWN"
                }

                val distinctDests = destList.filter { it.isNotBlank() }.distinct()
                val leftSign = distinctDests.getOrNull(0) ?: roadName
                val rightSign = distinctDests.getOrNull(1) ?: ""
                val bearingsCsv = nearestNode?.third?.joinToString(",") { it.first.toString() }.orEmpty()
                val entriesCsv = nearestNode?.third?.joinToString(",") { if (it.second) "1" else "0" }.orEmpty()

                val explicitLaneCount = tags.get("lanes")?.asString?.toIntOrNull()
                val resolvedLaneCount = when {
                    turnList.isNotEmpty() -> turnList.size.coerceIn(2, 6)
                    explicitLaneCount != null -> explicitLaneCount.coerceIn(2, 6)
                    else -> 3
                }

                results.add(
                    OsmJunctionEntity(
                        id = "OSM-WAY-$idNum",
                        name = roadName,
                        latitude = nearestNode?.first ?: lat,
                        longitude = nearestNode?.second ?: lon,
                        geohash = GeohashUtil.encode(nearestNode?.first ?: lat, nearestNode?.second ?: lon),
                        bearing = -1f,
                        templateType = templateType,
                        laneCount = resolvedLaneCount,
                        turnLanes = turnList,
                        laneDestinations = destList,
                        leftSignText = leftSign,
                        rightSignText = rightSign,
                        recommendedLaneIndicesCsv = "",
                        bridgeLaneLabel = rightSign.ifBlank { roadName },
                        branchBearingsCsv = bearingsCsv,
                        branchEntriesCsv = entriesCsv
                    )
                )
            }
        } catch (_: Exception) {
            // Return partially parsed results if malformed
        }
        return results
    }

    private fun angularDiffDeg(a: Int, b: Int): Int {
        val diff = kotlin.math.abs(a - b) % 360
        return if (diff > 180) 360 - diff else diff
    }

    /**
     * 原始 OpenStreetMap 道路折線（WGS-84 經緯度序列 + 高架/單行/車道數屬性）
     */
    data class RawOsmWayGeometry(
        val pointsLatLon: List<Pair<Double, Double>>,
        val highwayType: String,
        val isBridge: Boolean,
        val isOneWay: Boolean,
        val laneCount: Int,
        val roadName: String
    )

    private val OVERPASS_MIRRORS = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter"
    )

    /**
     * 一次 Overpass 請求同時取得（支援雙免費備援節點自動切換）：
     * 1. `List<OsmJunctionEntity>`（車道拓撲與分支角度）
     * 2. `List<RawOsmWayGeometry>`（現地真實道路折線：彎道、分隔島、高架橋與新通車道路）
     */
    fun queryOverpassWithPolylinesSync(
        latitude: Double,
        longitude: Double
    ): Pair<List<OsmJunctionEntity>, List<RawOsmWayGeometry>> {
        val query = """
            [out:json][timeout:4];
            (
              way(around:200,$latitude,$longitude)["highway"]["turn:lanes"];
              way(around:200,$latitude,$longitude)["junction"="roundabout"];
              way(around:150,$latitude,$longitude)["highway"~"motorway|trunk|primary|secondary|tertiary|unclassified|residential|motorway_link|trunk_link|primary_link|secondary_link"];
            );
            out tags center geom;
        """.trimIndent()
        val body = "data=" + URLEncoder.encode(query, "UTF-8")

        for (endpoint in OVERPASS_MIRRORS) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 3500
                    readTimeout = 4000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                    setRequestProperty("User-Agent", "NaviHUD_TW/4.2 (Android; OpenSource)")
                }
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

                if (conn.responseCode in 200..299) {
                    val jsonText = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val entities = parseOverpassResponseJson(jsonText)
                    val polylines = parseOverpassRoadPolylinesJson(jsonText)
                    if (polylines.isNotEmpty() || entities.isNotEmpty()) {
                        return Pair(entities, polylines)
                    }
                }
            } catch (_: Exception) {
                // 自動切換下一個免費 Overpass 備援節點
            } finally {
                conn?.disconnect()
            }
        }
        return Pair(emptyList(), emptyList())
    }

    /**
     * 從 Overpass JSON 解析所有道路折線（`geometry[]` + `highway` + `bridge` + `oneway` + `lanes`）
     */
    fun parseOverpassRoadPolylinesJson(jsonText: String): List<RawOsmWayGeometry> {
        if (jsonText.isBlank()) return emptyList()
        val ways = mutableListOf<RawOsmWayGeometry>()
        try {
            val root = JsonParser.parseString(jsonText).asJsonObject
            val elements = root.getAsJsonArray("elements") ?: return emptyList()
            for (elem in elements) {
                val obj = elem.asJsonObject
                val geom = obj.getAsJsonArray("geometry") ?: continue
                if (geom.size() < 2) continue
                val tags = obj.getAsJsonObject("tags") ?: continue
                val highway = tags.get("highway")?.asString ?: continue

                val pts = mutableListOf<Pair<Double, Double>>()
                for (g in geom) {
                    val gObj = g.asJsonObject
                    val lat = gObj.get("lat")?.asDouble ?: continue
                    val lon = gObj.get("lon")?.asDouble ?: continue
                    pts.add(Pair(lat, lon))
                }
                if (pts.size < 2) continue

                val isBridge = tags.has("bridge") && tags.get("bridge")?.asString != "no"
                val isOneWay = tags.get("oneway")?.asString == "yes" ||
                        highway.contains("motorway") ||
                        tags.get("junction")?.asString == "roundabout"
                val lanes = tags.get("lanes")?.asString?.toIntOrNull()?.coerceIn(1, 6)
                    ?: if (highway.contains("motorway") || highway.contains("trunk")) 3 else 2
                val name = tags.get("name")?.asString ?: tags.get("ref")?.asString.orEmpty()

                ways.add(
                    RawOsmWayGeometry(
                        pointsLatLon = pts,
                        highwayType = highway,
                        isBridge = isBridge,
                        isOneWay = isOneWay,
                        laneCount = lanes,
                        roadName = name
                    )
                )
            }
        } catch (_: Exception) {
            // 優雅降級
        }
        return ways
    }

    /**
     * 將 WGS-84 道路折線投影至「車頭向上 (Heading-Up)」局部平面公尺座標系：
     * - `dxMeters`：車輛右側為正 (+X)
     * - `dyMeters`：車輛正前方為正 (+Y)
     */
    fun projectPolylinesToHeadingUpMeters(
        rawWays: List<RawOsmWayGeometry>,
        originLat: Double,
        originLon: Double,
        vehicleHeadingDeg: Float,
        maxRadiusMeters: Double = 145.0
    ): List<tw.navihud.data.model.OsmRoadPolyline> {
        if (rawWays.isEmpty()) return emptyList()
        val cosLat = kotlin.math.cos(Math.toRadians(originLat)).coerceAtLeast(0.1)
        val headingRad = Math.toRadians(vehicleHeadingDeg.toDouble())
        val cosH = kotlin.math.cos(headingRad)
        val sinH = kotlin.math.sin(headingRad)

        val projected = mutableListOf<tw.navihud.data.model.OsmRoadPolyline>()
        for (way in rawWays) {
            var hasPointInRange = false
            val ptsM = way.pointsLatLon.map { (lat, lon) ->
                val northM = (lat - originLat) * 111_320.0
                val eastM = (lon - originLon) * 111_320.0 * cosLat
                // 旋轉至車頭向上：ahead (+Y) = north*cos(H) + east*sin(H), right (+X) = east*cos(H) - north*sin(H)
                val dx = (eastM * cosH - northM * sinH).toFloat()
                val dy = (northM * cosH + eastM * sinH).toFloat()
                if (dx * dx + dy * dy <= maxRadiusMeters * maxRadiusMeters) {
                    hasPointInRange = true
                }
                Pair(dx, dy)
            }
            if (hasPointInRange && ptsM.size >= 2) {
                projected.add(
                    tw.navihud.data.model.OsmRoadPolyline(
                        pointsMeters = ptsM,
                        highwayType = way.highwayType,
                        isBridge = way.isBridge,
                        isOneWay = way.isOneWay,
                        laneCount = way.laneCount,
                        roadName = way.roadName
                    )
                )
            }
        }
        return projected
    }
}
