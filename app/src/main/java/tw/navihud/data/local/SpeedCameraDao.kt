package tw.navihud.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface SpeedCameraDao {

    @Query("SELECT * FROM speed_cameras")
    suspend fun getAllCameras(): List<SpeedCameraEntity>

    @Query("SELECT * FROM speed_cameras")
    fun observeAllCameras(): Flow<List<SpeedCameraEntity>>

    /**
     * 項目四-3：透過 Geohash 網格索引僅查詢車輛所在網格與周圍 8 個相鄰網格內的測速點位
     */
    @Query("SELECT * FROM speed_cameras WHERE geohash IN (:geohashes)")
    suspend fun getCamerasByGeohashes(geohashes: List<String>): List<SpeedCameraEntity>

    @Query(
        """
        SELECT * FROM speed_cameras 
        WHERE latitude BETWEEN :minLat AND :maxLat 
          AND longitude BETWEEN :minLng AND :maxLng
        """
    )
    suspend fun getCamerasInBoundingBox(
        minLat: Double,
        maxLat: Double,
        minLng: Double,
        maxLng: Double
    ): List<SpeedCameraEntity>

    @Query("SELECT * FROM speed_cameras WHERE id = :id LIMIT 1")
    suspend fun getCameraById(id: String): SpeedCameraEntity?

    @Query("SELECT COUNT(*) FROM speed_cameras")
    suspend fun getCount(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(cameras: List<SpeedCameraEntity>)

    @Query("DELETE FROM speed_cameras")
    suspend fun deleteAll()
}
