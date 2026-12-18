package tw.navihud.data.local

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.TypeConverters

/**
 * 本地快取的台灣複雜路口與 OpenStreetMap (`turn:lanes` / `destination:lanes`) 拓撲索引
 */
@Entity(
    tableName = "osm_junctions",
    indices = [Index(value = ["geohash"])]
)
@TypeConverters(CameraTypeConverters::class)
data class OsmJunctionEntity(
    @PrimaryKey
    val id: String,
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val geohash: String,
    val bearing: Float,
    val templateType: String,               // CROSSROAD_TOP_DOWN / HIGHWAY_EXIT_3D / TW_BRIDGE_SIGNBOARD_3D
    val laneCount: Int,
    val turnLanes: List<String>,            // e.g. ["through", "through", "slight_left", "right"]
    val laneDestinations: List<String>,     // e.g. ["中山北路三段", "中山北路三段", "新生高架", "士林"]
    val leftSignText: String = "",
    val rightSignText: String = "",
    val recommendedLaneIndicesCsv: String = "",
    val bridgeLaneLabel: String = "",
    val branchBearingsCsv: String = "",     // 真實路口各岔路方位角 (0..359, 以逗號分隔)
    val branchEntriesCsv: String = "",      // 對應各岔路是否可駛入 (1/0, 對標 OSRM entry[])
    val updatedAtMs: Long = System.currentTimeMillis()
)

@Dao
interface OsmJunctionDao {
    @Query("SELECT * FROM osm_junctions WHERE geohash IN (:geohashes)")
    suspend fun getJunctionsByGeohashes(geohashes: List<String>): List<OsmJunctionEntity>

    @Query("SELECT * FROM osm_junctions")
    suspend fun getAllJunctions(): List<OsmJunctionEntity>

    @Query("SELECT COUNT(*) FROM osm_junctions")
    suspend fun getCount(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(junctions: List<OsmJunctionEntity>)
}
