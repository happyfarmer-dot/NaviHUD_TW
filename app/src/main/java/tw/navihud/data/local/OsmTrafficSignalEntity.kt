package tw.navihud.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * OpenStreetMap (OSM) 台灣真實紅綠燈號誌座標 (`highway=traffic_signals`)
 *
 * 用於解決「無號誌巷口亂顯示紅綠燈」與「把不同路口號誌混為一談」的問題。
 */
@Entity(tableName = "osm_traffic_signals")
data class OsmTrafficSignalEntity(
    @PrimaryKey
    val id: String,              // 例如 "OSM-SIG-12345678"
    val name: String,            // 路口名稱（若 OSM 未命名則由附近道路/導航路名補強）
    val latitude: Double,
    val longitude: Double,
    val geohash: String          // 6 字元 Geohash 九宮格快速空間索引
)
