package tw.navihud.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 路口紅綠燈「分方向 ＋ 分時段」週期自動學習與手動/鏡頭校準資料表 (`TrafficLightCycleEntity`)
 *
 * PrimaryKey 格式：`${signalOrGeoId}_${headingQuadrant}_${timeBucket}`
 * - 區分南北向 vs 東西向相位（headingQuadrant: N/E/S/W）
 * - 區分台灣路口時制計畫時段（WEEKDAY_AM_PEAK / WEEKDAY_PM_PEAK / WEEKDAY_OFFPEAK / WEEKEND_DAY / NIGHT）
 * - 支援由「後鏡頭紅轉綠實測」、「兩次轉綠實測總週期」、「GPS 停等起步」與「一鍵手動校準」寫入。
 */
@Entity(tableName = "traffic_light_cycles")
data class TrafficLightCycleEntity(
    @PrimaryKey
    val intersectionKey: String,        // signalId/geohash + "_" + quadrant + "_" + timeBucket
    val geohash: String,
    val intersectionName: String,
    val headingQuadrant: String = "N",  // N / E / S / W
    val timeBucket: String = "WEEKDAY_OFFPEAK",
    val redDurationSec: Int = 45,
    val greenDurationSec: Int = 35,
    val yellowDurationSec: Int = 3,
    val lastGreenStartEpochMs: Long = 0L,
    val sampleCount: Int = 1,
    val isManuallyCalibrated: Boolean = false,
    val isCameraCalibrated: Boolean = false,
    val updatedAtEpochMs: Long = 0L
)
