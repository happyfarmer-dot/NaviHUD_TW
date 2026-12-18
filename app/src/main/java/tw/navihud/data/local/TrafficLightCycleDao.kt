package tw.navihud.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface TrafficLightCycleDao {
    @Query("SELECT * FROM traffic_light_cycles")
    suspend fun getAllCycles(): List<TrafficLightCycleEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(cycle: TrafficLightCycleEntity)

    @Query("DELETE FROM traffic_light_cycles")
    suspend fun deleteAll()
}
