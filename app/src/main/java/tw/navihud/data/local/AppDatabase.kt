package tw.navihud.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters

@Database(
    entities = [
        SpeedCameraEntity::class,
        OsmJunctionEntity::class,
        TrafficLightCycleEntity::class,
        OsmTrafficSignalEntity::class
    ],
    version = 8,
    exportSchema = false
)
@TypeConverters(CameraTypeConverters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun speedCameraDao(): SpeedCameraDao
    abstract fun osmJunctionDao(): OsmJunctionDao
    abstract fun trafficLightCycleDao(): TrafficLightCycleDao
    abstract fun osmTrafficSignalDao(): OsmTrafficSignalDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "navihud_tw_spatial.db"
                )
                    .fallbackToDestructiveMigration()
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
