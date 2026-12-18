package tw.navihud.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import tw.navihud.data.model.CameraType
import tw.navihud.data.model.RoadLevel
import tw.navihud.data.model.ZoneRole

/**
 * 台灣測速照相與科技執法點位 Room Entity
 * - `geohash`: Precision-6 網格索引，1Hz 定位僅查詢九宮格鄰近點位
 * - `isBidirectional`: 支援內政部警政署開放資料「南北雙向 / 東西雙向」雙向拍攝角度過濾
 */
@Entity(
    tableName = "speed_cameras",
    indices = [Index(value = ["geohash"])]
)
@TypeConverters(CameraTypeConverters::class)
data class SpeedCameraEntity(
    @PrimaryKey
    val id: String,
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val geohash: String,
    val speedLimit: Int,
    val bearing: Float,
    val isBidirectional: Boolean = false,
    val cameraType: CameraType,
    val roadLevel: RoadLevel,
    val violationTags: List<String>,
    val zonePartnerId: String? = null,
    val zoneRole: ZoneRole? = null,
    val zoneDistanceMeters: Double? = null,
    val inTunnel: Boolean = false
)

class CameraTypeConverters {
    private val gson = Gson()

    @TypeConverter
    fun fromViolationTagsList(tags: List<String>?): String {
        return gson.toJson(tags ?: emptyList<String>())
    }

    @TypeConverter
    fun toViolationTagsList(json: String?): List<String> {
        if (json.isNullOrBlank()) return emptyList()
        val type = object : TypeToken<List<String>>() {}.type
        return gson.fromJson(json, type) ?: emptyList()
    }

    @TypeConverter
    fun fromCameraType(type: CameraType): String = type.name

    @TypeConverter
    fun toCameraType(value: String): CameraType =
        runCatching { CameraType.valueOf(value) }.getOrDefault(CameraType.FIXED)

    @TypeConverter
    fun fromRoadLevel(level: RoadLevel): String = level.name

    @TypeConverter
    fun toRoadLevel(value: String): RoadLevel =
        runCatching { RoadLevel.valueOf(value) }.getOrDefault(RoadLevel.SURFACE)

    @TypeConverter
    fun fromZoneRole(role: ZoneRole?): String? = role?.name

    @TypeConverter
    fun toZoneRole(value: String?): ZoneRole? =
        value?.let { runCatching { ZoneRole.valueOf(it) }.getOrNull() }
}
