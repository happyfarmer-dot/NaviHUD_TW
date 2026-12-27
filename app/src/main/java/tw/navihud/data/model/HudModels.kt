package tw.navihud.data.model

import android.graphics.Bitmap

/**
 * 測速點與科技執法類型
 */
enum class CameraType {
    FIXED,             // 固定式測速照相
    INTERVAL,          // 區間平均速率執法
    TECH_ENFORCEMENT,  // 路口/匝道多功能科技執法
    TUNNEL             // 長隧道內測速照相
}

/**
 * 道路層級標籤（高架 / 平面）
 */
enum class RoadLevel {
    SURFACE,   // 平面道路
    ELEVATED   // 高架道路 / 快速道路 / 國道高架段
}

/**
 * 區間測速起終點角色
 */
enum class ZoneRole {
    START,
    END
}

/**
 * 區間測速狀態機 (Module 1)
 */
enum class IntervalZoneState {
    IDLE,
    IN_ZONE,
    EXITED
}

/**
 * 區間測速即時動態運算快照 (Module 1)
 */
data class IntervalZoneStatus(
    val state: IntervalZoneState = IntervalZoneState.IDLE,
    val zoneName: String = "",
    val startCameraId: String = "",
    val endCameraId: String = "",
    val speedLimitKmh: Int = 60,
    val totalDistanceMeters: Double = 0.0,
    val traveledDistanceMeters: Double = 0.0,
    val remainingDistanceMeters: Double = 0.0,
    val elapsedTimeSeconds: Double = 0.0,
    val currentAverageSpeedKmh: Double = 0.0,
    val recommendedSafeSpeedKmh: Double = 0.0,
    val isOverAverageSpeed: Boolean = false,
    val formattedBannerText: String = ""
)

/**
 * 接近中之測速或科技執法預警狀態 (Module 2 & 3)
 */
data class ActiveCameraAlert(
    val cameraId: String,
    val name: String,
    val distanceMeters: Double,
    val speedLimitKmh: Int,
    val cameraType: CameraType,
    val roadLevel: RoadLevel,
    val bearingDiffDegrees: Double,
    val confidenceWeight: Float, // 高架/平面與高度變化率綜合權重 (0.0 ~ 1.0)
    val violationTags: List<String>,
    val inTunnel: Boolean
)

/**
 * 長隧道慣性推算 (Dead Reckoning) 狀態 (Module 5 & 項目四-1)
 */
data class DeadReckoningStatus(
    val isActive: Boolean = false,
    val tunnelName: String = "",
    val lockedSpeedKmh: Double = 0.0,
    val lockedBearing: Float = 0f,
    val signalLostDurationSeconds: Double = 0.0,
    val estimatedRemainingTunnelMeters: Double = 0.0,
    val estimatedDistanceToTunnelCameraMeters: Double? = null
) {
    /**
     * 項目四-1：當 GPS 斷訊超過 5 秒進入推算模式時，顯示明確的「無 GPS・慣性推算中」狀態徽章
     */
    val showNoGpsBadge: Boolean
        get() = isActive && signalLostDurationSeconds >= 5.0
}

/**
 * 轉向動作方向類型 (Module 6 & 8)
 */
enum class ManeuverDirection {
    STRAIGHT,
    TURN_LEFT,
    TURN_RIGHT,
    SLIGHT_LEFT,
    SLIGHT_RIGHT,
    SHARP_LEFT,
    SHARP_RIGHT,
    U_TURN,
    MERGE_LEFT,
    MERGE_RIGHT,
    EXIT_LEFT,
    EXIT_RIGHT,
    UNKNOWN
}

/**
 * 轉向距離漸變進度條色階 (Module 6)
 */
enum class DistanceColorTier {
    CALM_BLUE,     // > 300m
    AMBER_YELLOW,  // 100m ~ 300m
    ALERT_RED      // < 100m
}

/**
 * 單一車道方向與是否推薦行駛 (高德式多車道動態引導陣列)
 */
data class LaneArrowItem(
    val laneIndex: Int,
    val arrowSymbol: String,        // 例如 "↰", "↑", "↱", "⇖", "⇗"
    val directionLabel: String,     // 例如 "左轉", "直行上橋", "右轉慢車道"
    val isRecommended: Boolean,     // 是否為導航推薦應走車道 (高亮青色/綠底)
    val isBridgeOrRampLane: Boolean = false // 是否為上橋/下匝道專用車道
)

/**
 * 上橋 / 走主線 / 下平面側車道 / 複雜多岔路口指向決策類型
 */
enum class BridgeComplexAction {
    NONE,
    TAKE_BRIDGE_ON_RAMP,       // 走中間/左側上高架橋 (⛉ 上高架橋)
    STAY_ON_MAINLINE_BRIDGE,   // 保持橋上主線行駛
    TAKE_SIDE_SURFACE_ROAD,    // 走右側平面側車道 / 橋下慢車道 (⛊ 走橋下平面)
    ENTER_SYSTEM_RAMP,         // 進入系統交流道匝道
    MULTI_FORK_LEFT,           // 複雜多岔路口靠左岔路 (↖ 左岔路)
    MULTI_FORK_CENTER,         // 複雜多岔路口走中間主線 (↑ 中間主線)
    MULTI_FORK_RIGHT           // 複雜多岔路口靠右岔路 (↗ 右岔路)
}

/**
 * 複雜路口指向、怎麼上橋與多車道視覺引導快照
 */
data class LaneAndJunctionGuidance(
    val isActive: Boolean = false,
    val lanes: List<LaneArrowItem> = emptyList(),
    val recommendedLaneSummary: String = "",       // 例如："車道建議：請走 左起第 1、2 車道"
    val bridgeAction: BridgeComplexAction = BridgeComplexAction.NONE,
    val bridgeDecisionBadgeText: String = "",      // 例如："🌉 靠左走高架橋主線 (勿進右側平面)"
    val junctionClockDirectionText: String = ""    // 例如："🧭 上橋指向：對準 11~12 點鐘方向中央高架橋引道"
)

/**
 * 紅綠燈號誌狀態與智慧倒數計時器
 */
enum class TrafficLightPhase {
    NONE,
    RED,
    GREEN,
    YELLOW
}

/**
 * 紅綠燈資料來源與可信度分級（方案 1+2+3 誠實顯示機制：未確認絕不顯示假秒數）
 */
enum class TrafficLightSourceType {
    NONE,
    OSM_SIGNAL_AHEAD_ONLY,  // 僅由 OSM 確認前方確有真實紅綠燈路口，尚未取得秒數（不亂猜秒數）
    LEARNED_CYCLE,          // 分方向＋分時段自動學習週期
    MANUAL_CALIBRATED,      // 駕駛手動一鍵校準
    CAMERA_COLOR_LIVE,      // 後鏡頭 AI 即時辨識燈色（紅/黃/綠）
    CAMERA_OCR_EXACT        // 後鏡頭 AI 即時辨識燈色＋倒數 LED 數字
}

/**
 * 後鏡頭焦段模式（0.6x 超廣角 vs 1.0x 主鏡頭）
 */
enum class CameraLensMode(val prefValue: String, val displayLabel: String, val targetZoomRatio: Float) {
    ULTRA_WIDE_0_6X("0.6x", "0.6x 超廣角", 0.6f),
    MAIN_WIDE_1_0X("1.0x", "1.0x 主鏡頭", 1.0f);

    companion object {
        fun fromPref(value: String?): CameraLensMode {
            return entries.firstOrNull { it.prefValue == value } ?: MAIN_WIDE_1_0X
        }
    }
}

data class TrafficLightCountdownState(
    val isActive: Boolean = false,
    val intersectionName: String = "",
    val distanceToLightMeters: Int = 0,
    val currentPhase: TrafficLightPhase = TrafficLightPhase.NONE,
    val remainingSeconds: Int = 0,
    val hasReliableCountdown: Boolean = false,
    val upcomingLightCount: Int = 1,
    val sourceType: TrafficLightSourceType = TrafficLightSourceType.NONE,
    val sourceLabel: String = "",
    val speedAdviceText: String = "",
    val osmSignalId: String = ""
)

/**
 * 高德式解析後導航指令資料 (Module 6, 7, 8)
 */
data class NavigationInstruction(
    val rawTitle: String = "",
    val rawText: String = "",
    val distanceMeters: Int = 0,
    val distanceNumberText: String = "",
    val distanceUnitText: String = "",
    val formattedDistance: String = "",
    val roadPrefix: String = "",
    val roadDestination: String = "等待 Google Maps 導航指引...",
    val primaryRoadName: String = "等待 Google Maps 導航指引...",
    val primaryDirection: ManeuverDirection = ManeuverDirection.STRAIGHT,
    val secondaryDirection: ManeuverDirection? = null, // 連環轉向次要箭頭預告 (Module 8)
    val secondaryActionLabel: String? = null,
    val isExitOrHighway: Boolean = false,              // 出口/匝道/交流道/國道 -> 翡翠綠方塊 + 「出口」標籤
    val highlightedKeywords: List<String> = emptyList(), // 複雜交流道與匝道高亮詞 (Module 7)
    val progressRatio: Float = 0f,                       // 0.0 ~ 1.0 動態填滿比例 (Module 6)
    val colorTier: DistanceColorTier = DistanceColorTier.CALM_BLUE,
    val originalIconBitmap: Bitmap? = null,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * 無障礙服務補強讀取之全域行程資訊 (Module 9)
 */
data class AccessibilityTripSummary(
    val isServiceEnabled: Boolean = false,
    val remainingDurationText: String = "-- 分鐘",
    val remainingDistanceText: String = "-- 公里",
    val etaText: String = "--:--",
    val lastUpdatedMs: Long = 0L
)

/**
 * 對標「高德地圖」五種多模式路口顯示架構 (`CrossViewMode`)
 */
enum class CrossViewMode(val prefValue: String, val displayLabel: String) {
    NONE("none", "常駐看板"),
    VECTOR_MODEL("vector_model", "矢量模型"),
    LANE_3D("3d_lane", "3D車道級"),
    HUD("hud", "全黑HUD"),
    AR("ar", "AR實景");

    companion object {
        fun fromPref(value: String?): CrossViewMode {
            return entries.firstOrNull { it.prefValue == value } ?: VECTOR_MODEL
        }

        fun nextMode(current: CrossViewMode): CrossViewMode {
            return if (current == VECTOR_MODEL) LANE_3D else VECTOR_MODEL
        }
    }
}

/**
 * 路口放大視窗程式化向量繪製模板類型
 */
enum class JunctionTemplateType {
    NONE,
    CROSSROAD_TOP_DOWN,             // 模板 A：高德風格平面十字/T字/真實幾何角度路口俯視放大圖
    HIGHWAY_EXIT_3D,                // 模板 B：高架/國道出口分流 3D 透視圖
    TW_BRIDGE_SIGNBOARD_3D,         // 模板 C：台灣複雜上橋/多方向分岔看板放大圖
    ROUNDABOUT_TOP_DOWN,            // 模板 D：圓環多出口實景俯視圖（支援第 1~5 出口動態繞環軌跡）
    FIVE_WAY_STAR_TOP_DOWN,         // 模板 E：五岔／多岔星狀複雜路口實景圖（含 9/10-11/12/1-2/3 點鐘方向）
    INNER_OUTER_ELEVATED_SPLIT_3D   // 模板 F：內外高架／平面快慢分離雙層 3D 實景圖
}

/**
 * 現地 OpenStreetMap 真實道路折線（已轉換為車頭向上相對公尺座標：dx 右為正，dy 前為正）
 * 用於在路口放大視窗即時投影彎道、分隔島、雙層高架與任何新通車道路之真實路型。
 */
data class OsmRoadPolyline(
    val pointsMeters: List<Pair<Float, Float>>,
    val highwayType: String = "primary",
    val isBridge: Boolean = false,
    val isOneWay: Boolean = false,
    val laneCount: Int = 2,
    val roadName: String = ""
)

/**
 * 條件式彈出「路口放大視窗 (Junction View)」完整渲染資料模型
 * 對標 Amap SDK：`maneuver` + `laneInfo` + `crossView` (含 OSRM/OSM 真實 `bearings[]` / `entry[]` / 折線路網) + `trafficSignal`
 */
data class JunctionViewState(
    val isVisible: Boolean = false,
    val crossViewMode: CrossViewMode = CrossViewMode.VECTOR_MODEL,
    val templateType: JunctionTemplateType = JunctionTemplateType.NONE,
    val junctionName: String = "",
    val distanceMeters: Int = 0,
    val maxTriggerDistanceMeters: Int = 300,
    val primaryDirection: ManeuverDirection = ManeuverDirection.STRAIGHT,
    val secondaryDirection: ManeuverDirection? = null,
    val laneCount: Int = 3,
    val laneDirections: List<ManeuverDirection> = emptyList(),
    val recommendedLaneIndices: List<Int> = emptyList(), // 0-based 推薦車道索引 (經 DrivingSanityGuard 驗證)
    val trajectoryStartLaneIndex: Int = 0,               // 黃色軌跡箭頭起點車道索引 (經 DrivingSanityGuard 鎖定)
    val hasExplicitLaneData: Boolean = true,             // 無 turn:lanes / OSRM lanes 時為 false，自動隱藏藍色車道板
    val laneDestinations: List<String> = emptyList(),
    val leftSignText: String = "",                      // 綠底看板左欄（例如「中山北路三段」或「內側高架」）
    val rightSignText: String = "",                     // 綠底看板右欄（例如「新生高架道路」或「外側平面」）
    val bridgeLaneLabel: String = "",                   // 亮綠目標車道內直排路名（例如「新生高架」）
    val roundaboutExitNumber: Int = 2,                  // 圓環目標出口序號 (1..5)
    val junctionArmCount: Int = 4,                      // 路口總出口/岔路數 (4=十字, 5=五岔)
    val targetClockHour: Int = 12,                      // 複雜多岔目標鐘點方向 (9, 10, 11, 12, 1, 2, 3)
    val takeInnerElevated: Boolean = true,              // 內外高架分流：true=上內側高架，false=走外側平面
    val branchBearings: List<Int> = emptyList(),        // 車頭向上相對角度 0..359 (0=正前, 90=右, 180=來向, 270=左)
    val branchEntries: List<Boolean> = emptyList(),     // 對應每個分支是否允許駛入 (對標 OSRM intersections[].entry)
    val enterBearing: Int = 180,                        // 進入路口方向 (相對車頭通常為 180°)
    val exitBearing: Int = 0,                           // 駛出路口目標角度 (相對車頭 0..359)
    val realRoadPolylines: List<OsmRoadPolyline> = emptyList(), // OSM 真實道路折線路網 (含彎道/分隔島/立體高架)
    val streetViewBitmap: Bitmap? = null,               // Google Street View Static API 實景路口照片
    val isMinimal3dMode: Boolean = false,               // 3D 車道級極簡模式：隱藏 3D 建築與裝飾物
    val isHudMirrored: Boolean = false,                 // HUD 抬頭模式垂直鏡像投影 (scaleY = -1)
    val currentSpeedKmh: Int = 0,                       // 即時車速 (供 3D/HUD/AR 整合顯示)
    val speedLimitKmh: Int = 60,                        // 當前速限 (供 3D/HUD 速限圓標顯示)
    val isArCameraLive: Boolean = false,                // AR 模式是否正疊加於真實後置鏡頭畫面上
    val dataSourceBadge: String = "OSM 車道拓撲",         // 來源標記（Google 實景街景 / OSM 現地實景路網 / OSRM 真實幾何）
    val trafficLight: TrafficLightCountdownState = TrafficLightCountdownState() // 路口停止線同步顯示之紅綠燈
)

/**
 * 測速照相／科技執法警報模式（參考神盾 & SpeedLauncher 設計，避免頻繁刺耳警示音）
 */
enum class CameraAlertMode(val prefValue: String, val displayLabel: String) {
    VOICE_ONLY("VOICE_ONLY", "僅語音(不嗶聲)"),
    OVERSPEED_ONLY("OVERSPEED_ONLY", "僅超速警報"),
    CHIME_AND_VOICE("CHIME_AND_VOICE", "警示音+語音"),
    SILENT("SILENT", "完全靜音");

    companion object {
        fun fromPref(value: String?): CameraAlertMode {
            return entries.firstOrNull { it.prefValue == value } ?: VOICE_ONLY
        }
    }
}

/**
 * 整合雙源融合後供懸浮窗渲染的完整 HUD 狀態
 */
data class HudUiState(
    val isOverlayRunning: Boolean = false,
    val isHudMirrorMode: Boolean = false, // Module 10: 前擋風玻璃反射鏡像模式
    val isCollapsed: Boolean = false,
    val crossViewMode: CrossViewMode = CrossViewMode.VECTOR_MODEL, // 高德 5 模式路口顯示切換
    val isMinimal3dMode: Boolean = false,          // 3D 車道級極簡模式（一鍵隱藏 3D 建築與裝飾）
    val isJunctionViewEnabled: Boolean = true,     // 條件式彈出路口放大視窗 (Junction View)
    val isOsmJunctionQueryEnabled: Boolean = true, // 啟用 OpenStreetMap (OSM) + OSRM 台灣即時車道與路口幾何查詢
    val googleMapsApiKey: String = "",             // Google Maps Platform API Key（選填：啟用實景街景＋官方速限）
    val isGoogleStreetViewEnabled: Boolean = true, // 啟用 Google Street View 實景路口放大圖
    val isHeavyAmapMode: Boolean = true,           // 重度高德全功能模式 (0%-48% 視域控制 + 號誌追蹤)
    val isTtsVoiceTakeoverEnabled: Boolean = true, // 高德風格國語 TTS 語音接管播報
    val isCameraTrafficLightEnabled: Boolean = false, // 方案 1：後鏡頭紅綠燈即時視覺辨識開關
    val cameraLensMode: CameraLensMode = CameraLensMode.MAIN_WIDE_1_0X, // 鏡頭焦段：0.6x 超廣角 / 1.0x 主鏡頭
    val isCameraVisionActive: Boolean = false,     // 目前是否正開啟後鏡頭偵測路口號誌
    val cameraAlertDistanceM: Int = 250,           // 測速照相預警距離 (150m ~ 500m，預設 250m 近距提醒)
    val cameraAlertMode: CameraAlertMode = CameraAlertMode.VOICE_ONLY, // 測速提醒模式（預設僅語音，不重複嗶聲）
    val overspeedToleranceKmh: Int = 5,            // 神盾風格超速寬容緩衝值 (0 ~ +15 km/h，預設 +5 km/h)
    val alertCooldownSeconds: Int = 30,            // 神盾風格警報冷卻間隔 (15 / 30 / 60 / 999=單次)
    val alertFixedCamerasEnabled: Boolean = true,  // 固定測速語音開關
    val alertIntervalCamerasEnabled: Boolean = true, // 區間測速語音開關
    val alertTechEnforcementEnabled: Boolean = true, // 科技執法語音開關 (預設開啟，確保路口科技執法確實提醒)
    val isMapsActivelyNavigating: Boolean = false,
    val overlayOpacityPct: Int = 78,      // 懸浮窗背景不透明度 (30% ~ 100%，預設 78% / α=0.78)
    val gpsSpeedKmh: Int = 0,             // Module 4: GPS 真實時速
    val dashboardSpeedKmh: Int = 0,       // Module 4: 換算儀表快樂錶時速
    val speedometerCompensationPct: Int = 6, // 預設 +6% (範圍 0% ~ +12%)
    val currentSpeedLimitKmh: Int = 60,
    val isOverspeed: Boolean = false,
    val currentBearing: Float = 0f,
    val currentAltitudeMeters: Double = 0.0,
    val altitudeDeltaPerSec: Double = 0.0,
    val rolling15sAvgSpeedKmh: Double = 0.0, // 項目四-2：進入點位前 15 秒平均速度剖面
    val currentGeohash: String = "",         // 項目四-3：當前所在 Geohash 網格索引
    val inferredRoadLevel: RoadLevel = RoadLevel.SURFACE,
    val activeAlert: ActiveCameraAlert? = null,
    val intervalZoneStatus: IntervalZoneStatus = IntervalZoneStatus(),
    val deadReckoningStatus: DeadReckoningStatus = DeadReckoningStatus(),
    val navInstruction: NavigationInstruction = NavigationInstruction(),
    val laneAndJunctionGuidance: LaneAndJunctionGuidance = LaneAndJunctionGuidance(),
    val junctionViewState: JunctionViewState = JunctionViewState(),
    val trafficLightCountdown: TrafficLightCountdownState = TrafficLightCountdownState(),
    val tripSummary: AccessibilityTripSummary = AccessibilityTripSummary()
) {
    /**
     * 單一權威速限來源（Single Source of Truth）：
     * 畫面限速圓標與 TTS 語音播報一律讀取此屬性，保證顯示與語音 100% 一致！
     */
    val effectiveSpeedLimitKmh: Int
        get() = when {
            intervalZoneStatus.state == IntervalZoneState.IN_ZONE && intervalZoneStatus.speedLimitKmh > 0 ->
                intervalZoneStatus.speedLimitKmh
            activeAlert != null && activeAlert.speedLimitKmh > 0 ->
                activeAlert.speedLimitKmh
            else -> currentSpeedLimitKmh
        }

    /** 主卡片與路口放大視窗支援 30% ~ 100% 不透明度 */
    val overlayAlpha: Float
        get() = (overlayOpacityPct.coerceIn(30, 100) / 100.0f)

    /** 時速膠囊與道路懸浮紅綠燈標記維持 Android 12+ 觸控穿透安全上限 (30% ~ 78%) */
    val passthroughSafeAlpha: Float
        get() = (overlayOpacityPct.coerceIn(30, 78) / 100.0f)

    /**
     * Android 12+ (API 31+) 不受信任觸控穿透安全上限：alpha <= 0.78f (嚴格 <= 0.8f)
     */
    val isTouchPassthroughSafe: Boolean
        get() = overlayAlpha <= 0.80f
}
