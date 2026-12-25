package tw.navihud.data.importer

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import tw.navihud.data.local.SpeedCameraEntity
import tw.navihud.data.model.CameraType
import tw.navihud.data.model.RoadLevel
import tw.navihud.data.model.ZoneRole
import tw.navihud.engine.GeohashUtil
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * 台灣測速圖資匯入與雲端同步引擎：
 * 1. 載入 `assets/speed_cameras_tw.json` 內建全台 1,924 筆完整公開測速圖資（警政署＋精選區間／科技執法／長隧道）
 * 2. 支援自訂 CSV 匯入解析
 * 3. 支援「一鍵從政府開放資料平台 (`data.gov.tw` dataset 7320) 下載更新全台最新測速圖資」
 */
object CameraDataImporter {

    private val gson = Gson()
    private const val GOV_DATASET_7320_API = "https://data.gov.tw/api/v2/rest/dataset/7320"

    private data class JsonCameraDto(
        val id: String,
        val name: String,
        val latitude: Double,
        val longitude: Double,
        val speedLimit: Int,
        val bearing: Float,
        val isBidirectional: Boolean?,
        val cameraType: String,
        val roadLevel: String,
        val violationTags: List<String>?,
        val zonePartnerId: String?,
        val zoneRole: String?,
        val zoneDistanceMeters: Double?,
        val inTunnel: Boolean?
    )

    fun loadBuiltInCamerasFromAssets(context: Context, assetFileName: String = "speed_cameras_tw.json"): List<SpeedCameraEntity> {
        val merged = LinkedHashMap<String, SpeedCameraEntity>()
        context.assets.open(assetFileName).use { inputStream ->
            parseJsonStream(inputStream).forEach { merged[it.id] = it }
        }
        runCatching {
            context.assets.open("tech_enforcement_tw.json").use { techStream ->
                parseJsonStream(techStream).forEach { merged[it.id] = it }
            }
        }
        return merged.values.toList()
    }

    fun parseJsonStream(inputStream: InputStream): List<SpeedCameraEntity> {
        val reader = InputStreamReader(inputStream, Charsets.UTF_8)
        val type = object : TypeToken<List<JsonCameraDto>>() {}.type
        val dtoList: List<JsonCameraDto> = gson.fromJson(reader, type) ?: emptyList()
        return dtoList.map { dto ->
            SpeedCameraEntity(
                id = dto.id.trim(),
                name = dto.name.trim(),
                latitude = dto.latitude,
                longitude = dto.longitude,
                geohash = GeohashUtil.encode(dto.latitude, dto.longitude),
                speedLimit = dto.speedLimit,
                bearing = dto.bearing,
                isBidirectional = dto.isBidirectional ?: false,
                cameraType = runCatching { CameraType.valueOf(dto.cameraType.trim().uppercase()) }
                    .getOrDefault(CameraType.FIXED),
                roadLevel = runCatching { RoadLevel.valueOf(dto.roadLevel.trim().uppercase()) }
                    .getOrDefault(RoadLevel.SURFACE),
                violationTags = dto.violationTags?.map { it.trim() }?.filter { it.isNotEmpty() }
                    ?: listOf("超速取締"),
                zonePartnerId = dto.zonePartnerId?.takeIf { it.isNotBlank() },
                zoneRole = dto.zoneRole?.takeIf { it.isNotBlank() }?.let {
                    runCatching { ZoneRole.valueOf(it.trim().uppercase()) }.getOrNull()
                },
                zoneDistanceMeters = dto.zoneDistanceMeters,
                inTunnel = dto.inTunnel ?: false
            )
        }
    }

    /**
     * 從政府開放資料平台 (`data.gov.tw` dataset 7320 內政部警政署「測速執法設置點」) 即時下載最新 CSV 並解析
     */
    fun fetchLatestTaiwanGovOpenDataCameras(): List<SpeedCameraEntity> {
        var metaConn: HttpURLConnection? = null
        var csvConn: HttpURLConnection? = null
        return try {
            metaConn = (URL(GOV_DATASET_7320_API).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 8000
                setRequestProperty("User-Agent", "NaviHUD_TW/3.1")
            }
            if (metaConn.responseCode !in 200..299) return emptyList()
            val metaJson = metaConn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val root = JsonParser.parseString(metaJson).asJsonObject
            val dists = root.getAsJsonObject("result")?.getAsJsonArray("distribution") ?: return emptyList()

            var downloadUrl: String? = null
            for (elem in dists) {
                val obj = elem.asJsonObject
                val fmt = obj.get("resourceFormat")?.asString.orEmpty()
                val url = obj.get("resourceDownloadUrl")?.asString
                if (fmt.equals("CSV", ignoreCase = true) && !url.isNullOrBlank()) {
                    downloadUrl = url
                    break
                }
            }
            if (downloadUrl.isNullOrBlank()) return emptyList()

            csvConn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 12000
                setRequestProperty("User-Agent", "NaviHUD_TW/3.1")
            }
            if (csvConn.responseCode !in 200..299) return emptyList()
            val lines = csvConn.inputStream.bufferedReader(Charsets.UTF_8).readLines()
            parseGovOpenDataCsvLines(lines)
        } catch (_: Exception) {
            emptyList()
        } finally {
            metaConn?.disconnect()
            csvConn?.disconnect()
        }
    }

    /**
     * 解析內政部警政署開放資料 CSV (9 欄: CityName,RegionName,Address,DeptNm,BranchNm,Longitude,Latitude,direct,limit)
     */
    fun parseGovOpenDataCsvLines(lines: List<String>): List<SpeedCameraEntity> {
        val results = mutableListOf<SpeedCameraEntity>()
        for ((idx, raw) in lines.withIndex()) {
            val line = raw.trim().removePrefix("\uFEFF")
            if (line.isEmpty()) continue
            val tokens = splitCsvLine(line)
            if (tokens.size < 9) continue
            if (tokens[0].contains("CityName", true) || tokens[0].contains("設置縣市")) continue

            val city = tokens[0].trim()
            val region = tokens[1].trim()
            val addr = tokens[2].trim()
            val lon = tokens[5].trim().toDoubleOrNull() ?: continue
            val lat = tokens[6].trim().toDoubleOrNull() ?: continue
            if (lat !in 21.5..26.5 || lon !in 118.0..122.5) continue

            val directRaw = tokens[7].trim()
            val limit = tokens[8].trim().toDoubleOrNull()?.toInt()?.takeIf { it in 1..130 } ?: 50
            val (bearing, isBi) = parseChineseDirection(directRaw)

            val fullName = "$city$region $addr".trim()
            val isElevated = fullName.contains("國道") || fullName.contains("快速道") ||
                    fullName.contains("快速公") || fullName.contains("高架") ||
                    fullName.contains("台61") || fullName.contains("台64") ||
                    fullName.contains("台65") || fullName.contains("台66") ||
                    fullName.contains("台68") || fullName.contains("台74") ||
                    fullName.contains("台76") || fullName.contains("台88")
            val isTunnel = fullName.contains("隧道")
            val isInterval = fullName.contains("區間")
            val camType = when {
                isTunnel -> CameraType.TUNNEL
                isInterval -> CameraType.INTERVAL
                else -> CameraType.FIXED
            }
            val tags = mutableListOf<String>()
            tags.add(
                when (camType) {
                    CameraType.INTERVAL -> "區間平均速率"
                    CameraType.TUNNEL -> "隧道內超速"
                    else -> "超速取締"
                }
            )
            if (fullName.contains("闖紅燈") || addr.contains("路口")) {
                tags.add("闖紅燈")
            }

            val deterministicHash = ("$city|$region|$addr|${String.format(java.util.Locale.US, "%.5f", lat)}|${String.format(java.util.Locale.US, "%.5f", lon)}")
                .hashCode().toUInt().toString(16).padStart(8, '0')

            results.add(
                SpeedCameraEntity(
                    id = "NPA-$deterministicHash",
                    name = fullName,
                    latitude = lat,
                    longitude = lon,
                    geohash = GeohashUtil.encode(lat, lon),
                    speedLimit = limit,
                    bearing = bearing,
                    isBidirectional = isBi,
                    cameraType = camType,
                    roadLevel = if (isElevated) RoadLevel.ELEVATED else RoadLevel.SURFACE,
                    violationTags = tags
                )
            )
        }
        return results
    }

    /**
     * 修正台灣警政署中文方向解析：
     * 必須先明確匹配單向語意（「南向北」「北向南」「東向西」「西向東」「北上」「南下」等），
     * 再檢查「雙向」，避免「南向北」同時含「南」「北」而被誤判為雙向！
     */
    internal fun parseChineseDirection(d: String): Pair<Float, Boolean> {
        val norm = d.trim()
        return when {
            norm.contains("南北雙向") || norm.contains("北南雙向") -> Pair(0f, true)
            norm.contains("東西雙向") || norm.contains("西東雙向") -> Pair(90f, true)
            norm.contains("雙向") -> Pair(-1f, true)

            // 明確單向語意（優先於單字判斷）
            norm.contains("向東北") || norm.contains("往東北") -> Pair(45f, false)
            norm.contains("向東南") || norm.contains("往東南") -> Pair(135f, false)
            norm.contains("向西南") || norm.contains("往西南") -> Pair(225f, false)
            norm.contains("向西北") || norm.contains("往西北") -> Pair(315f, false)
            norm.contains("向北") || norm.contains("往北") || norm.contains("北上") || norm.contains("北行") -> Pair(0f, false)
            norm.contains("向南") || norm.contains("往南") || norm.contains("南下") || norm.contains("南行") -> Pair(180f, false)
            norm.contains("向東") || norm.contains("往東") || norm.contains("東行") -> Pair(90f, false)
            norm.contains("向西") || norm.contains("往西") || norm.contains("西行") -> Pair(270f, false)

            // 複合方位
            norm.contains("東北") || norm.contains("北東") -> Pair(45f, false)
            norm.contains("東南") || norm.contains("南東") -> Pair(135f, false)
            norm.contains("西南") || norm.contains("南西") -> Pair(225f, false)
            norm.contains("西北") || norm.contains("北西") -> Pair(315f, false)
            norm.contains("北") -> Pair(0f, false)
            norm.contains("東") -> Pair(90f, false)
            norm.contains("南") -> Pair(180f, false)
            norm.contains("西") -> Pair(270f, false)
            else -> Pair(-1f, true)
        }
    }

    fun parseCsvStream(inputStream: InputStream): List<SpeedCameraEntity> {
        val reader = BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8))
        return parseCsvLines(reader.readLines())
    }

    fun parseCsvLines(lines: List<String>): List<SpeedCameraEntity> {
        val results = mutableListOf<SpeedCameraEntity>()
        for ((index, rawLine) in lines.withIndex()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            if (index == 0 && (line.startsWith("id,", ignoreCase = true) || line.contains("latitude", ignoreCase = true))) {
                continue
            }

            val tokens = splitCsvLine(line)
            if (tokens.size < 6) continue

            val id = tokens[0].trim().ifEmpty { "CSV-CAM-$index" }
            val name = tokens[1].trim().ifEmpty { "自訂測速點 #$index" }
            val lat = tokens[2].trim().toDoubleOrNull() ?: continue
            val lng = tokens[3].trim().toDoubleOrNull() ?: continue
            val limit = tokens[4].trim().toIntOrNull() ?: 60
            val bearing = tokens[5].trim().toFloatOrNull() ?: 0f

            val cameraType = tokens.getOrNull(6)?.trim()?.uppercase()?.let {
                runCatching { CameraType.valueOf(it) }.getOrNull()
            } ?: CameraType.FIXED

            val roadLevel = tokens.getOrNull(7)?.trim()?.uppercase()?.let {
                runCatching { RoadLevel.valueOf(it) }.getOrNull()
            } ?: RoadLevel.SURFACE

            val tagsRaw = tokens.getOrNull(8)?.trim().orEmpty()
            val violationTags = if (tagsRaw.isEmpty()) {
                listOf("超速取締")
            } else {
                tagsRaw.split("|", ";").map { it.trim() }.filter { it.isNotEmpty() }
            }

            val zonePartnerId = tokens.getOrNull(9)?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", true) }
            val zoneRole = tokens.getOrNull(10)?.trim()?.uppercase()?.let {
                runCatching { ZoneRole.valueOf(it) }.getOrNull()
            }
            val zoneDistanceMeters = tokens.getOrNull(11)?.trim()?.toDoubleOrNull()
            val inTunnel = tokens.getOrNull(12)?.trim()?.toBooleanStrictOrNull() ?: false

            results.add(
                SpeedCameraEntity(
                    id = id,
                    name = name,
                    latitude = lat,
                    longitude = lng,
                    geohash = GeohashUtil.encode(lat, lng),
                    speedLimit = limit,
                    bearing = bearing,
                    isBidirectional = bearing < 0f,
                    cameraType = cameraType,
                    roadLevel = roadLevel,
                    violationTags = violationTags,
                    zonePartnerId = zonePartnerId,
                    zoneRole = zoneRole,
                    zoneDistanceMeters = zoneDistanceMeters,
                    inTunnel = inTunnel
                )
            )
        }
        return results
    }

    private fun splitCsvLine(line: String): List<String> {
        val tokens = mutableListOf<String>()
        val sb = StringBuilder()
        var inQuotes = false
        for (ch in line) {
            when {
                ch == '"' -> inQuotes = !inQuotes
                ch == ',' && !inQuotes -> {
                    tokens.add(sb.toString())
                    sb.clear()
                }
                else -> sb.append(ch)
            }
        }
        tokens.add(sb.toString())
        return tokens
    }
}
