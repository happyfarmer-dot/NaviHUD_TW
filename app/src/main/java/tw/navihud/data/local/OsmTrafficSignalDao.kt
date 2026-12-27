package tw.navihud.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface OsmTrafficSignalDao {
    @Query("SELECT * FROM osm_traffic_signals")
    suspend fun getAllSignals(): List<OsmTrafficSignalEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(signals: List<OsmTrafficSignalEntity>)

    @Query("SELECT COUNT(*) FROM osm_traffic_signals")
    suspend fun getCount(): Int

    @Query("DELETE FROM osm_traffic_signals")
    suspend fun deleteAll()
}
