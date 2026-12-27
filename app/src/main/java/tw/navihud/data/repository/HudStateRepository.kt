package tw.navihud.data.repository

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import tw.navihud.data.importer.CameraDataImporter
import tw.navihud.data.local.AppDatabase
import tw.navihud.data.local.OsmJunctionEntity
import tw.navihud.data.local.SpeedCameraEntity
import tw.navihud.data.model.AccessibilityTripSummary
import tw.navihud.data.model.ActiveCameraAlert
import tw.navihud.data.model.CameraType
import tw.navihud.data.model.HudUiState
import tw.navihud.data.model.IntervalZoneState
import tw.navihud.data.model.IntervalZoneStatus
import tw.navihud.data.model.RoadLevel
import tw.navihud.data.model.TrafficLightCountdownState
import tw.navihud.data.model.TrafficLightPhase
import tw.navihud.engine.GeohashUtil
import tw.navihud.engine.GoogleMapsLaneBarDetector
import tw.navihud.engine.IntervalSpeedCalculator
import tw.navihud.engine.JunctionViewEngine
import tw.navihud.engine.LaneAndComplexJunctionAnalyzer
import tw.navihud.engine.NavigationInstructionParser
import tw.navihud.engine.OsmJunctionClient
import tw.navihud.engine.SpatialEnforcementEngine
import tw.navihud.engine.TunnelDeadReckoningEngine
import java.io.InputStream
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * 雙源數據融合管線、Geohash 九宮格測速索引、OpenStreetMap (OSM) 台灣車道拓撲與條件式路口放大視窗中心
 */
object HudStateRepository {

    private const val PREFS_NAME = "navihud_tw_prefs"
    private const val KEY_COMPENSATION_PCT = "speedometer_compensation_pct"
    private const val KEY_OVERLAY_OPACITY_PCT = "overlay_opacity_pct"
    private const val KEY_JUNCTION_VIEW_ENABLED = "junction_view_enabled"
    private const val KEY_OSM_QUERY_ENABLED = "osm_query_enabled"
    private const val KEY_HEAVY_AMAP_MODE = "heavy_amap_mode"
    private const val KEY_TTS_VOICE_ENABLED = "tts_voice_takeover_enabled"
    private const val KEY_CAMERA_TL_ENABLED = "camera_traffic_light_enabled"
    private const val KEY_CAMERA_LENS_MODE = "camera_lens_mode"
    private const val KEY_CAMERA_ALERT_DISTANCE_M = "camera_alert_distance_m"
    private const val KEY_CAMERA_ALERT_MODE = "camera_alert_mode"
    private const val KEY_OVERSPEED_TOLERANCE_KMH = "overspeed_tolerance_kmh"
    private const val KEY_ALERT_COOLDOWN_SEC = "alert_cooldown_sec"
    private const val KEY_ALERT_FIXED_ENABLED = "alert_fixed_enabled"
    private const val KEY_ALERT_INTERVAL_ENABLED = "alert_interval_enabled"
    private const val KEY_ALERT_TECH_ENABLED = "alert_tech_enabled"
    private const val KEY_CROSS_VIEW_MODE = "cross_view_mode"
    private const val KEY_MINIMAL_3D_MODE = "minimal_3d_mode"
    private const val KEY_GOOGLE_MAPS_API_KEY = "google_maps_api_key"
    private const val KEY_GOOGLE_STREET_VIEW_ENABLED = "google_street_view_enabled"

    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _uiState = MutableStateFlow(HudUiState())
    val uiState: StateFlow<HudUiState> = _uiState.asStateFlow()

    private val _cameraCount = MutableStateFlow(0)
    val cameraCount: StateFlow<Int> = _cameraCount.asStateFlow()

    private val _appShutdownEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val appShutdownEvents: SharedFlow<Unit> = _appShutdownEvents.asSharedFlow()

    private val _greenLightVoiceEvents = MutableSharedFlow<String>(extraBufferCapacity = 2)
    val greenLightVoiceEvents: SharedFlow<String> = _greenLightVoiceEvents.asSharedFlow()

    private val intervalCalculator = IntervalSpeedCalculator()
    private val deadReckoningEngine = TunnelDeadReckoningEngine()
    private val trafficLightCycleLearner = tw.navihud.engine.TrafficLightCycleLearner()
    private val learnedTrafficLightCycles = ConcurrentHashMap<String, tw.navihud.data.local.TrafficLightCycleEntity>()

    private var appContextRef: Context? = null
    private var cachedCameras: List<SpeedCameraEntity> = emptyList()
    private var geohashIndexMap: Map<String, List<SpeedCameraEntity>> = emptyMap()

    // 台灣重點路口與 OSM 快取字典 (Geohash -> List<OsmJunctionEntity>)
    private var cachedJunctions: List<OsmJunctionEntity> = emptyList()
    private var junctionGeohashMap: Map<String, List<OsmJunctionEntity>> = emptyMap()
    private val queriedOsmGeohashes = ConcurrentHashMap.newKeySet<String>()
    private val queriedOsrmGeohashes = ConcurrentHashMap.newKeySet<String>()
    private val queriedStreetViewKeys = ConcurrentHashMap.newKeySet<String>()
    private val queriedRoadsLimitGeohashes = ConcurrentHashMap.newKeySet<String>()
    @Volatile
    private var latestOsrmGeometry: tw.navihud.engine.OsrmIntersectionClient.OsrmIntersectionGeometry? = null
    @Volatile
    private var latestRawOsmPolylines: List<OsmJunctionClient.RawOsmWayGeometry> = emptyList()
    @Volatile
    private var latestProjectedPolylines: List<tw.navihud.data.model.OsmRoadPolyline> = emptyList()
    @Volatile
    private var latestStreetViewBitmap: Bitmap? = null
    @Volatile
    private var latestGoogleRoadsSpeedLimitKmh: Int? = null

    // 方案 2：OSM 真實紅綠燈座標快取 (Geohash -> List<OsmTrafficSignalEntity>)
    private var cachedOsmSignals: List<tw.navihud.data.local.OsmTrafficSignalEntity> = emptyList()
    private var signalGeohashMap: Map<String, List<tw.navihud.data.local.OsmTrafficSignalEntity>> = emptyMap()
    private val queriedSignalGeohashes = ConcurrentHashMap.newKeySet<String>()
    private var latestMatchedOsmSignal: tw.navihud.engine.OsmTrafficSignalClient.MatchedTrafficSignal? = null

    // 方案 1：最新後鏡頭即時視覺辨識快照
    @Volatile
    private var latestCameraVisionResult: tw.navihud.engine.TrafficLightVisionAnalyzer.FrameVisionResult? = null
    @Volatile
    private var latestCameraVisionEpochMs: Long = 0L

    private val rolling15sSpeedSamples = ArrayDeque<Pair<Long, Double>>()
    private var latestBarometerAltitudeDeltaPerSec: Double = 0.0

    private var lastAltitudeMeters: Double? = null
    private var lastLocationTimestampMs: Long = 0L

    private var latestScreenGuidanceNodes: List<String> = emptyList()
    private var latestDetectedMapsLaneBar: GoogleMapsLaneBarDetector.DetectedMapsLaneBar? = null
    private var latestDetectedMapsLaneBarEpochMs: Long = 0L
    private var latestNearbyOsmJunction: OsmJunctionEntity? = null

    private var simulationJob: Job? = null
    private var prefs: SharedPreferences? = null

    fun initialize(context: Context) {
        val appContext = context.applicationContext
        appContextRef = appContext
        prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedPct = prefs?.getInt(KEY_COMPENSATION_PCT, 6) ?: 6
        val savedOpacity = prefs?.getInt(KEY_OVERLAY_OPACITY_PCT, 78) ?: 78
        val savedJunctionView = prefs?.getBoolean(KEY_JUNCTION_VIEW_ENABLED, true) ?: true
        val savedOsmQuery = prefs?.getBoolean(KEY_OSM_QUERY_ENABLED, true) ?: true
        val savedHeavyAmap = prefs?.getBoolean(KEY_HEAVY_AMAP_MODE, true) ?: true
        val savedTtsEnabled = prefs?.getBoolean(KEY_TTS_VOICE_ENABLED, true) ?: true
        val savedCameraTl = prefs?.getBoolean(KEY_CAMERA_TL_ENABLED, false) ?: false
        val savedLensMode = tw.navihud.data.model.CameraLensMode.fromPref(
            prefs?.getString(KEY_CAMERA_LENS_MODE, tw.navihud.data.model.CameraLensMode.MAIN_WIDE_1_0X.prefValue)
        )
        val savedAlertDistM = prefs?.getInt(KEY_CAMERA_ALERT_DISTANCE_M, 250) ?: 250
        val savedAlertMode = tw.navihud.data.model.CameraAlertMode.fromPref(
            prefs?.getString(KEY_CAMERA_ALERT_MODE, tw.navihud.data.model.CameraAlertMode.VOICE_ONLY.prefValue)
        )
        val savedTolerance = prefs?.getInt(KEY_OVERSPEED_TOLERANCE_KMH, 5) ?: 5
        val savedCooldown = prefs?.getInt(KEY_ALERT_COOLDOWN_SEC, 30) ?: 30
        val savedFixedEnabled = prefs?.getBoolean(KEY_ALERT_FIXED_ENABLED, true) ?: true
        val savedIntervalEnabled = prefs?.getBoolean(KEY_ALERT_INTERVAL_ENABLED, true) ?: true
        val savedTechEnabled = prefs?.getBoolean(KEY_ALERT_TECH_ENABLED, true) ?: true
        val savedCrossViewMode = tw.navihud.data.model.CrossViewMode.fromPref(
            prefs?.getString(KEY_CROSS_VIEW_MODE, tw.navihud.data.model.CrossViewMode.VECTOR_MODEL.prefValue)
        )
        val savedMinimal3d = prefs?.getBoolean(KEY_MINIMAL_3D_MODE, false) ?: false
        val savedGoogleApiKey = prefs?.getString(KEY_GOOGLE_MAPS_API_KEY, "")?.trim().orEmpty()
        val savedGoogleSvEnabled = prefs?.getBoolean(KEY_GOOGLE_STREET_VIEW_ENABLED, true) ?: true

        _uiState.update {
            it.copy(
                speedometerCompensationPct = savedPct.coerceIn(0, 12),
                overlayOpacityPct = savedOpacity.coerceIn(30, 100),
                crossViewMode = savedCrossViewMode,
                isMinimal3dMode = savedMinimal3d,
                isJunctionViewEnabled = savedJunctionView,
                isOsmJunctionQueryEnabled = savedOsmQuery,
                googleMapsApiKey = savedGoogleApiKey,
                isGoogleStreetViewEnabled = savedGoogleSvEnabled,
                isHeavyAmapMode = savedHeavyAmap,
                isTtsVoiceTakeoverEnabled = savedTtsEnabled,
                isCameraTrafficLightEnabled = savedCameraTl,
                cameraLensMode = savedLensMode,
                cameraAlertDistanceM = savedAlertDistM.coerceIn(150, 500),
                cameraAlertMode = savedAlertMode,
                overspeedToleranceKmh = savedTolerance.coerceIn(0, 15),
                alertCooldownSeconds = savedCooldown.coerceIn(15, 999),
                alertFixedCamerasEnabled = savedFixedEnabled,
                alertIntervalCamerasEnabled = savedIntervalEnabled,
                alertTechEnforcementEnabled = savedTechEnabled
            )
        }

        repoScope.launch {
            val db = AppDatabase.getInstance(appContext)
            val camDao = db.speedCameraDao()
            val builtInCamVer = prefs?.getInt("builtin_camera_asset_ver", 0) ?: 0
            if (camDao.getCount() == 0 || builtInCamVer < 2) {
                val builtIn = CameraDataImporter.loadBuiltInCamerasFromAssets(appContext)
                camDao.insertAll(builtIn)
                prefs?.edit()?.putInt("builtin_camera_asset_ver", 2)?.apply()
            }
            refreshMemoryCacheFromDao(camDao.getAllCameras())

            // v5.4.0：距離上次政府最新測速圖資同步超過 7 天時，背景靜默更新（保留 1,868 筆科技執法合併）
            val nowMs = System.currentTimeMillis()
            val lastCloudSyncMs = prefs?.getLong("last_camera_cloud_sync_ms", 0L) ?: 0L
            val sevenDaysMs = 7L * 24L * 60L * 60L * 1000L
            if (nowMs - lastCloudSyncMs >= sevenDaysMs) {
                repoScope.launch {
                    runCatching {
                        val syncedCount = syncGovOpenDataCameras(appContext)
                        if (syncedCount > 0) {
                            prefs?.edit()?.putLong("last_camera_cloud_sync_ms", System.currentTimeMillis())?.apply()
                        }
                    }
                }
            }

            val jctDao = db.osmJunctionDao()
            if (jctDao.getCount() == 0) {
                val builtInJunctions = OsmJunctionClient.loadBuiltInJunctionsFromAssets(appContext)
                if (builtInJunctions.isNotEmpty()) {
                    jctDao.insertAll(builtInJunctions)
                }
            }
            refreshJunctionMemoryCache(jctDao.getAllJunctions())

            val sigDao = db.osmTrafficSignalDao()
            val sigNameVer = prefs?.getInt("osm_signal_name_ver", 0) ?: 0
            if (sigNameVer < 2) {
                sigDao.deleteAll()
                prefs?.edit()?.putInt("osm_signal_name_ver", 2)?.apply()
            }
            refreshSignalMemoryCache(sigDao.getAllSignals())

            val cycles = db.trafficLightCycleDao().getAllCycles()
            learnedTrafficLightCycles.clear()
            cycles.forEach { learnedTrafficLightCycles[it.intersectionKey] = it }
        }
    }

    fun setCameraTrafficLightEnabled(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_CAMERA_TL_ENABLED, enabled)?.apply()
        if (!enabled) {
            latestCameraVisionResult = null
            latestCameraVisionEpochMs = 0L
        }
        _uiState.update { it.copy(isCameraTrafficLightEnabled = enabled, isCameraVisionActive = if (!enabled) false else it.isCameraVisionActive) }
    }

    fun setCameraLensMode(mode: tw.navihud.data.model.CameraLensMode) {
        prefs?.edit()?.putString(KEY_CAMERA_LENS_MODE, mode.prefValue)?.apply()
        _uiState.update { it.copy(cameraLensMode = mode) }
    }

    fun setCameraVisionActive(active: Boolean) {
        _uiState.update { it.copy(isCameraVisionActive = active) }
    }

    fun setCameraAlertDistanceM(distanceM: Int) {
        val clamped = distanceM.coerceIn(150, 500)
        prefs?.edit()?.putInt(KEY_CAMERA_ALERT_DISTANCE_M, clamped)?.apply()
        _uiState.update { it.copy(cameraAlertDistanceM = clamped) }
    }

    fun setCameraAlertMode(mode: tw.navihud.data.model.CameraAlertMode) {
        prefs?.edit()?.putString(KEY_CAMERA_ALERT_MODE, mode.prefValue)?.apply()
        _uiState.update { it.copy(cameraAlertMode = mode) }
    }

    fun setOverspeedToleranceKmh(toleranceKmh: Int) {
        val clamped = toleranceKmh.coerceIn(0, 15)
        prefs?.edit()?.putInt(KEY_OVERSPEED_TOLERANCE_KMH, clamped)?.apply()
        _uiState.update { it.copy(overspeedToleranceKmh = clamped) }
    }

    fun setAlertCooldownSeconds(seconds: Int) {
        val clamped = seconds.coerceIn(15, 999)
        prefs?.edit()?.putInt(KEY_ALERT_COOLDOWN_SEC, clamped)?.apply()
        _uiState.update { it.copy(alertCooldownSeconds = clamped) }
    }

    fun setAlertFixedCamerasEnabled(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_ALERT_FIXED_ENABLED, enabled)?.apply()
        _uiState.update { it.copy(alertFixedCamerasEnabled = enabled) }
    }

    fun setAlertIntervalCamerasEnabled(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_ALERT_INTERVAL_ENABLED, enabled)?.apply()
        _uiState.update { it.copy(alertIntervalCamerasEnabled = enabled) }
    }

    fun setAlertTechEnforcementEnabled(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_ALERT_TECH_ENABLED, enabled)?.apply()
        _uiState.update { it.copy(alertTechEnforcementEnabled = enabled) }
    }

    /**
     * 方案 1：接收後鏡頭 AI 即時辨識結果，並於紅轉綠瞬間自動校準週期＋播報語音！
     */
    fun onCameraTrafficLightVisionResult(result: tw.navihud.engine.TrafficLightVisionAnalyzer.FrameVisionResult) {
        val now = System.currentTimeMillis()
        latestCameraVisionResult = result
        latestCameraVisionEpochMs = now

        val current = _uiState.value
        val matchedSig = latestMatchedOsmSignal
        val signalOrGeoId = matchedSig?.signal?.id ?: current.currentGeohash.ifBlank { "default" }
        val roadName = matchedSig?.signal?.name?.takeIf { it.isNotBlank() }
            ?: current.navInstruction.roadDestination.takeIf { it.isNotBlank() && !it.contains("等待") }
            ?: "前方號誌路口"
        val distMeters = matchedSig?.distanceMeters ?: current.navInstruction.distanceMeters

        // 紅燈轉綠燈瞬間：自動零誤差校準該路口方向與時段 + 觸發語音提醒
        if (result.justTurnedGreen) {
            val key = trafficLightCycleLearner.buildIntersectionKey(signalOrGeoId, roadName, current.currentBearing, now)
            val existing = learnedTrafficLightCycles[key]
            val calibrated = trafficLightCycleLearner.onCameraGreenTransition(
                signalOrGeoId = signalOrGeoId,
                intersectionName = roadName,
                bearingDeg = current.currentBearing,
                observedRedWaitSec = result.observedRedDurationSec,
                existingCycle = existing,
                nowEpochMs = now
            )
            learnedTrafficLightCycles[calibrated.intersectionKey] = calibrated
            appContextRef?.let { ctx ->
                repoScope.launch {
                    runCatching { AppDatabase.getInstance(ctx).trafficLightCycleDao().upsert(calibrated) }
                }
            }
            if (current.gpsSpeedKmh <= 12) {
                _greenLightVoiceEvents.tryEmit("綠燈亮了，請起步")
            }
        }

        val fusedTl = resolveHonestTrafficLightState(
            current = current,
            gpsSpeedKmh = current.gpsSpeedKmh,
            bearing = current.currentBearing,
            currentGeohash = current.currentGeohash,
            nowEpochMs = now
        )
        _uiState.update { state ->
            state.copy(
                trafficLightCountdown = fusedTl,
                junctionViewState = state.junctionViewState.copy(trafficLight = fusedTl)
            )
        }
    }

    /**
     * 一鍵手動校準：「剛轉綠燈」，以「路口 + 行駛方位象限 + 台灣時段桶」寫入 Room
     */
    fun calibrateTrafficLightGreenNow(): String {
        val current = _uiState.value
        val matchedSig = latestMatchedOsmSignal
        val signalOrGeoId = matchedSig?.signal?.id ?: current.currentGeohash.ifBlank { "default" }
        val road = matchedSig?.signal?.name?.takeIf { it.isNotBlank() }
            ?: current.navInstruction.roadDestination.takeIf { it.isNotBlank() && !it.contains("等待") }
            ?: current.trafficLightCountdown.intersectionName.ifBlank { "前方號誌路口" }
        val key = trafficLightCycleLearner.buildIntersectionKey(signalOrGeoId, road, current.currentBearing)
        val existing = learnedTrafficLightCycles[key]
        val calibrated = trafficLightCycleLearner.calibrateGreenNow(
            signalOrGeoId = signalOrGeoId,
            intersectionName = road,
            bearingDeg = current.currentBearing,
            existingCycle = existing
        )
        learnedTrafficLightCycles[calibrated.intersectionKey] = calibrated

        appContextRef?.let { ctx ->
            repoScope.launch {
                runCatching { AppDatabase.getInstance(ctx).trafficLightCycleDao().upsert(calibrated) }
            }
        }

        val updatedTl = trafficLightCycleLearner.evaluateFromLearnedCycle(
            cycle = calibrated,
            distanceToLightMeters = matchedSig?.distanceMeters ?: current.navInstruction.distanceMeters,
            currentSpeedKmh = current.gpsSpeedKmh,
            osmSignalId = matchedSig?.signal?.id.orEmpty()
        )
        _uiState.update { state ->
            state.copy(
                trafficLightCountdown = updatedTl,
                junctionViewState = state.junctionViewState.copy(trafficLight = updatedTl)
            )
        }
        return road
    }

    private fun refreshMemoryCacheFromDao(all: List<SpeedCameraEntity>) {
        cachedCameras = all
        geohashIndexMap = all.groupBy { it.geohash }
        _cameraCount.value = all.size
    }

    private fun refreshJunctionMemoryCache(all: List<OsmJunctionEntity>) {
        cachedJunctions = all
        junctionGeohashMap = all.groupBy { it.geohash }
    }

    private fun refreshSignalMemoryCache(all: List<tw.navihud.data.local.OsmTrafficSignalEntity>) {
        cachedOsmSignals = all
        signalGeohashMap = all.groupBy { it.geohash }
    }

    suspend fun reloadBuiltInCameras(context: Context): Int {
        val appContext = context.applicationContext
        val dao = AppDatabase.getInstance(appContext).speedCameraDao()
        val builtIn = CameraDataImporter.loadBuiltInCamerasFromAssets(appContext)
        dao.deleteAll()
        dao.insertAll(builtIn)
        refreshMemoryCacheFromDao(dao.getAllCameras())
        return cachedCameras.size
    }

    suspend fun syncGovOpenDataCameras(context: Context): Int = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val cloudCameras = CameraDataImporter.fetchLatestTaiwanGovOpenDataCameras()
        if (cloudCameras.isEmpty()) return@withContext 0

        val curatedBuiltIn = CameraDataImporter.loadBuiltInCamerasFromAssets(appContext)
            .filter { !it.id.startsWith("NPA-") }

        val mergedMap = LinkedHashMap<String, SpeedCameraEntity>()
        curatedBuiltIn.forEach { mergedMap[it.id] = it }
        cloudCameras.forEach { mergedMap[it.id] = it }
        val mergedList = mergedMap.values.toList()

        val dao = AppDatabase.getInstance(appContext).speedCameraDao()
        dao.deleteAll()
        dao.insertAll(mergedList)
        refreshMemoryCacheFromDao(dao.getAllCameras())
        mergedList.size
    }

    suspend fun importCsvCameras(context: Context, inputStream: InputStream): Int {
        val appContext = context.applicationContext
        val dao = AppDatabase.getInstance(appContext).speedCameraDao()
        val parsed = CameraDataImporter.parseCsvStream(inputStream)
        if (parsed.isNotEmpty()) {
            dao.insertAll(parsed)
            refreshMemoryCacheFromDao(dao.getAllCameras())
        }
        return parsed.size
    }

    fun setOverlayOpacityPct(opacityPct: Int) {
        val clamped = opacityPct.coerceIn(30, 100)
        prefs?.edit()?.putInt(KEY_OVERLAY_OPACITY_PCT, clamped)?.apply()
        _uiState.update { it.copy(overlayOpacityPct = clamped) }
    }

    fun setJunctionViewEnabled(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_JUNCTION_VIEW_ENABLED, enabled)?.apply()
        _uiState.update { current ->
            val jv = JunctionViewEngine.buildJunctionViewState(
                isEnabled = enabled,
                nav = current.navInstruction,
                laneGuidance = current.laneAndJunctionGuidance,
                nearbyOsmJunction = latestNearbyOsmJunction,
                detectedMapsLaneBar = latestDetectedMapsLaneBar,
                trafficLight = current.trafficLightCountdown,
                realRoadPolylines = latestProjectedPolylines,
                streetViewBitmap = latestStreetViewBitmap?.takeIf { !it.isRecycled && _uiState.value.isGoogleStreetViewEnabled && _uiState.value.googleMapsApiKey.isNotBlank() }
            )
            current.copy(isJunctionViewEnabled = enabled, junctionViewState = jv)
        }
    }

    fun setOsmJunctionQueryEnabled(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_OSM_QUERY_ENABLED, enabled)?.apply()
        _uiState.update { it.copy(isOsmJunctionQueryEnabled = enabled) }
    }

    fun setGoogleMapsApiKey(apiKey: String) {
        val trimmed = apiKey.trim()
        prefs?.edit()?.putString(KEY_GOOGLE_MAPS_API_KEY, trimmed)?.apply()
        queriedStreetViewKeys.clear()
        queriedRoadsLimitGeohashes.clear()
        if (trimmed.isBlank()) {
            latestStreetViewBitmap = null
            latestGoogleRoadsSpeedLimitKmh = null
        }
        _uiState.update { it.copy(googleMapsApiKey = trimmed) }
    }

    fun setGoogleStreetViewEnabled(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_GOOGLE_STREET_VIEW_ENABLED, enabled)?.apply()
        if (!enabled) {
            latestStreetViewBitmap = null
        }
        _uiState.update { it.copy(isGoogleStreetViewEnabled = enabled) }
    }

    fun setHeavyAmapMode(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_HEAVY_AMAP_MODE, enabled)?.apply()
        _uiState.update { it.copy(isHeavyAmapMode = enabled) }
    }

    fun setTtsVoiceTakeoverEnabled(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_TTS_VOICE_ENABLED, enabled)?.apply()
        _uiState.update { it.copy(isTtsVoiceTakeoverEnabled = enabled) }
    }

    fun requestFullAppShutdown() {
        cancelActiveSimulation()
        synchronized(rolling15sSpeedSamples) {
            rolling15sSpeedSamples.clear()
        }
        _uiState.update { it.copy(isOverlayRunning = false) }
        _appShutdownEvents.tryEmit(Unit)
    }

    fun setSpeedometerCompensationPct(pct: Int) {
        val clamped = pct.coerceIn(0, 12)
        prefs?.edit()?.putInt(KEY_COMPENSATION_PCT, clamped)?.apply()
        _uiState.update { current ->
            val newDash = SpatialEnforcementEngine.calculateDashboardSpeedKmh(
                gpsSpeedKmh = current.gpsSpeedKmh.toDouble(),
                compensationPct = clamped
            )
            current.copy(
                speedometerCompensationPct = clamped,
                dashboardSpeedKmh = newDash
            )
        }
    }

    fun setCrossViewMode(mode: tw.navihud.data.model.CrossViewMode) {
        prefs?.edit()?.putString(KEY_CROSS_VIEW_MODE, mode.prefValue)?.apply()
        _uiState.update { current ->
            val updatedJv = JunctionViewEngine.buildJunctionViewState(
                isEnabled = current.isJunctionViewEnabled,
                nav = current.navInstruction,
                laneGuidance = current.laneAndJunctionGuidance,
                nearbyOsmJunction = latestNearbyOsmJunction,
                detectedMapsLaneBar = latestDetectedMapsLaneBar,
                trafficLight = current.trafficLightCountdown,
                gpsSpeedKmh = current.gpsSpeedKmh,
                isElevatedRoad = current.inferredRoadLevel == RoadLevel.ELEVATED,
                crossViewMode = mode,
                vehicleBearingDeg = current.currentBearing,
                osrmGeometry = latestOsrmGeometry,
                isMinimal3dMode = current.isMinimal3dMode,
                isHudMirrored = current.isHudMirrorMode,
                speedLimitKmh = current.effectiveSpeedLimitKmh,
                realRoadPolylines = latestProjectedPolylines,
                streetViewBitmap = latestStreetViewBitmap?.takeIf { !it.isRecycled && _uiState.value.isGoogleStreetViewEnabled && _uiState.value.googleMapsApiKey.isNotBlank() }
            )
            current.copy(
                crossViewMode = mode,
                junctionViewState = if (updatedJv.isVisible) {
                    updatedJv
                } else {
                    current.junctionViewState.copy(
                        isVisible = mode == tw.navihud.data.model.CrossViewMode.HUD || mode == tw.navihud.data.model.CrossViewMode.AR,
                        crossViewMode = mode,
                        isMinimal3dMode = current.isMinimal3dMode,
                        isHudMirrored = current.isHudMirrorMode,
                        currentSpeedKmh = current.gpsSpeedKmh,
                        speedLimitKmh = current.effectiveSpeedLimitKmh
                    )
                }
            )
        }
    }

    fun cycleCrossViewMode(): tw.navihud.data.model.CrossViewMode {
        val next = tw.navihud.data.model.CrossViewMode.nextMode(_uiState.value.crossViewMode)
        setCrossViewMode(next)
        return next
    }

    fun setMinimal3dMode(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_MINIMAL_3D_MODE, enabled)?.apply()
        _uiState.update { current ->
            current.copy(
                isMinimal3dMode = enabled,
                junctionViewState = current.junctionViewState.copy(isMinimal3dMode = enabled)
            )
        }
    }

    fun toggleHudMirrorMode() {
        _uiState.update { current ->
            val nextMirror = !current.isHudMirrorMode
            current.copy(
                isHudMirrorMode = nextMirror,
                junctionViewState = current.junctionViewState.copy(isHudMirrored = nextMirror)
            )
        }
    }

    fun toggleOverlayCollapsed() {
        _uiState.update { it.copy(isCollapsed = !it.isCollapsed) }
    }

    fun setOverlayRunning(running: Boolean) {
        _uiState.update { it.copy(isOverlayRunning = running) }
    }

    fun onLinearAccelerationSensorChanged(ax: Float, ay: Float, az: Float) {
        deadReckoningEngine.onLinearAccelerationSample(ax, ay, az)
    }

    fun onBarometerAltitudeRateUpdated(verticalRateMps: Double) {
        latestBarometerAltitudeDeltaPerSec = verticalRateMps
    }

    /**
     * 接收來自 `GoogleMapsLaneBarDetector` 偵測到的 Google Maps 頂部原生白色車道箭頭列
     */
    fun onGoogleMapsLaneBarDetected(
        isActivelyNavigating: Boolean,
        laneBar: GoogleMapsLaneBarDetector.DetectedMapsLaneBar?
    ) {
        val now = System.currentTimeMillis()
        if (laneBar != null) {
            latestDetectedMapsLaneBar = laneBar
            latestDetectedMapsLaneBarEpochMs = now
        } else if (now - latestDetectedMapsLaneBarEpochMs > 6_000L) {
            latestDetectedMapsLaneBar = null
        }
        val effectiveLaneBar = latestDetectedMapsLaneBar
        _uiState.update { current ->
            val rawJv = JunctionViewEngine.buildJunctionViewState(
                isEnabled = current.isJunctionViewEnabled,
                nav = current.navInstruction,
                laneGuidance = current.laneAndJunctionGuidance,
                nearbyOsmJunction = latestNearbyOsmJunction,
                detectedMapsLaneBar = effectiveLaneBar,
                trafficLight = current.trafficLightCountdown,
                gpsSpeedKmh = current.gpsSpeedKmh,
                isElevatedRoad = current.inferredRoadLevel == RoadLevel.ELEVATED,
                crossViewMode = current.crossViewMode,
                vehicleBearingDeg = current.currentBearing,
                osrmGeometry = latestOsrmGeometry,
                isMinimal3dMode = current.isMinimal3dMode,
                isHudMirrored = current.isHudMirrorMode,
                speedLimitKmh = current.effectiveSpeedLimitKmh,
                realRoadPolylines = latestProjectedPolylines,
                streetViewBitmap = latestStreetViewBitmap?.takeIf { !it.isRecycled && _uiState.value.isGoogleStreetViewEnabled && _uiState.value.googleMapsApiKey.isNotBlank() }
            )
            val stabilizedJv = JunctionViewEngine.stabilizeJunctionView(current.junctionViewState, rawJv)
            current.copy(
                isMapsActivelyNavigating = isActivelyNavigating,
                junctionViewState = stabilizedJv
            )
        }
    }

    fun onNavigationNotificationReceived(
        title: String,
        text: String,
        subText: String = "",
        iconBitmap: Bitmap? = null,
        explicitDistanceMeters: Int? = null
    ) {
        val parsed = NavigationInstructionParser.parseNotification(
            title = title,
            text = text,
            subText = subText,
            iconBitmap = iconBitmap,
            explicitDistanceMeters = explicitDistanceMeters
        )
        val combinedText = "$title $text $subText".trim()

        val laneGuidance = LaneAndComplexJunctionAnalyzer.analyzeScreenAndInstruction(
            combinedText = combinedText,
            primaryDirection = parsed.primaryDirection,
            secondaryDirection = parsed.secondaryDirection,
            distanceMeters = parsed.distanceMeters,
            screenHints = latestScreenGuidanceNodes
        )

        val currentState = _uiState.value
        val trafficLightState = resolveHonestTrafficLightState(
            current = currentState.copy(navInstruction = parsed),
            gpsSpeedKmh = currentState.gpsSpeedKmh,
            bearing = currentState.currentBearing,
            currentGeohash = currentState.currentGeohash
        )

        val rawJv = JunctionViewEngine.buildJunctionViewState(
            isEnabled = currentState.isJunctionViewEnabled,
            nav = parsed,
            laneGuidance = laneGuidance,
            nearbyOsmJunction = latestNearbyOsmJunction,
            detectedMapsLaneBar = latestDetectedMapsLaneBar,
            trafficLight = trafficLightState,
            gpsSpeedKmh = currentState.gpsSpeedKmh,
            isElevatedRoad = currentState.inferredRoadLevel == RoadLevel.ELEVATED,
            crossViewMode = currentState.crossViewMode,
            vehicleBearingDeg = currentState.currentBearing,
            osrmGeometry = latestOsrmGeometry,
            isMinimal3dMode = currentState.isMinimal3dMode,
            isHudMirrored = currentState.isHudMirrorMode,
            speedLimitKmh = currentState.effectiveSpeedLimitKmh,
                realRoadPolylines = latestProjectedPolylines,
                streetViewBitmap = latestStreetViewBitmap?.takeIf { !it.isRecycled && _uiState.value.isGoogleStreetViewEnabled && _uiState.value.googleMapsApiKey.isNotBlank() }
            )
        val junctionView = JunctionViewEngine.stabilizeJunctionView(currentState.junctionViewState, rawJv)

        _uiState.update {
            it.copy(
                navInstruction = parsed,
                laneAndJunctionGuidance = laneGuidance,
                junctionViewState = junctionView,
                trafficLightCountdown = trafficLightState
            )
        }
    }

    fun onDrivingScreenNodesCaptured(screenGuidanceNodes: List<String>) {
        latestScreenGuidanceNodes = screenGuidanceNodes
        _uiState.update { current ->
            val nav = current.navInstruction
            val combined = "${nav.rawTitle} ${nav.rawText}".trim()
            val updatedLaneGuidance = LaneAndComplexJunctionAnalyzer.analyzeScreenAndInstruction(
                combinedText = combined.ifBlank { screenGuidanceNodes.joinToString(" ") },
                primaryDirection = nav.primaryDirection,
                secondaryDirection = nav.secondaryDirection,
                distanceMeters = nav.distanceMeters,
                screenHints = screenGuidanceNodes
            )
            val updatedTrafficLight = resolveHonestTrafficLightState(
                current = current,
                gpsSpeedKmh = current.gpsSpeedKmh,
                bearing = current.currentBearing,
                currentGeohash = current.currentGeohash
            )
            val updatedJunctionView = JunctionViewEngine.buildJunctionViewState(
                isEnabled = current.isJunctionViewEnabled,
                nav = nav,
                laneGuidance = updatedLaneGuidance,
                nearbyOsmJunction = latestNearbyOsmJunction,
                detectedMapsLaneBar = latestDetectedMapsLaneBar,
                trafficLight = updatedTrafficLight,
                gpsSpeedKmh = current.gpsSpeedKmh,
                isElevatedRoad = current.inferredRoadLevel == RoadLevel.ELEVATED,
                crossViewMode = current.crossViewMode,
                vehicleBearingDeg = current.currentBearing,
                osrmGeometry = latestOsrmGeometry,
                isMinimal3dMode = current.isMinimal3dMode,
                isHudMirrored = current.isHudMirrorMode,
                speedLimitKmh = current.effectiveSpeedLimitKmh,
                realRoadPolylines = latestProjectedPolylines,
                streetViewBitmap = latestStreetViewBitmap?.takeIf { !it.isRecycled && _uiState.value.isGoogleStreetViewEnabled && _uiState.value.googleMapsApiKey.isNotBlank() }
            )
            current.copy(
                laneAndJunctionGuidance = updatedLaneGuidance,
                junctionViewState = updatedJunctionView,
                trafficLightCountdown = updatedTrafficLight
            )
        }
    }

    fun onAccessibilityTripSummaryUpdated(
        isEnabled: Boolean,
        remainingDuration: String? = null,
        remainingDistance: String? = null,
        eta: String? = null
    ) {
        _uiState.update { current ->
            val prev = current.tripSummary
            current.copy(
                tripSummary = AccessibilityTripSummary(
                    isServiceEnabled = isEnabled,
                    remainingDurationText = remainingDuration ?: prev.remainingDurationText,
                    remainingDistanceText = remainingDistance ?: prev.remainingDistanceText,
                    etaText = eta ?: prev.etaText,
                    lastUpdatedMs = System.currentTimeMillis()
                )
            )
        }
    }

    private suspend fun queryCandidateCamerasByGeohash9Grid(
        latitude: Double,
        longitude: Double
    ): Pair<String, List<SpeedCameraEntity>> {
        val currentHash = GeohashUtil.encode(latitude, longitude)
        val nineHashes = GeohashUtil.getNineGridNeighbors(latitude, longitude)

        val ctx = appContextRef
        if (ctx != null) {
            val dbMatches = runCatching {
                AppDatabase.getInstance(ctx).speedCameraDao().getCamerasByGeohashes(nineHashes)
            }.getOrNull()
            if (dbMatches != null) {
                return Pair(currentHash, dbMatches)
            }
        }

        val memMatches = nineHashes.flatMap { geohashIndexMap[it].orEmpty() }
        return Pair(currentHash, memMatches)
    }

    /**
     * 從本地快取（`tw_junctions.json` + 已快取的 OSM 資料）找出最吻合前方路口的車道拓撲；
     * 若目前網格尚未向 OSM / OSRM 查詢且接近轉向（<= 480m），背景同時抓取：
     * 1. Overpass 真實 `turn:lanes` + `geom` 岔路角度並快取至 Room。
     * 2. OSRM 免費公開引擎前方路口 `intersections[].bearings` / `entry` / `lanes`。
     */
    private suspend fun resolveNearestJunctionTopology(
        latitude: Double,
        longitude: Double,
        bearing: Float,
        currentGeohash: String
    ): OsmJunctionEntity? {
        val nineHashes = GeohashUtil.getNineGridNeighbors(latitude, longitude)
        val ctx = appContextRef

        val localCandidates = if (ctx != null) {
            runCatching {
                AppDatabase.getInstance(ctx).osmJunctionDao().getJunctionsByGeohashes(nineHashes)
            }.getOrNull() ?: nineHashes.flatMap { junctionGeohashMap[it].orEmpty() }
        } else {
            nineHashes.flatMap { junctionGeohashMap[it].orEmpty() }
        }

        val bestMatch = localCandidates
            .filter { jct ->
                val dist = SpatialEnforcementEngine.calculateDistanceMeters(latitude, longitude, jct.latitude, jct.longitude)
                val bearingOk = jct.bearing < 0f || SpatialEnforcementEngine.isWithinBearingCone(bearing, jct.bearing, 50.0)
                dist <= 450.0 && bearingOk
            }
            .minByOrNull { jct ->
                SpatialEnforcementEngine.calculateDistanceMeters(latitude, longitude, jct.latitude, jct.longitude)
            }

        val navDist = _uiState.value.navInstruction.distanceMeters
        if (_uiState.value.isOsmJunctionQueryEnabled && navDist in 1..600) {
            if (ctx != null && queriedOsmGeohashes.add(currentGeohash)) {
                repoScope.launch {
                    val (fetched, rawPolylines) = OsmJunctionClient.queryOverpassWithPolylinesSync(latitude, longitude)
                    if (rawPolylines.isNotEmpty()) {
                        latestRawOsmPolylines = rawPolylines
                        latestProjectedPolylines = OsmJunctionClient.projectPolylinesToHeadingUpMeters(
                            rawWays = rawPolylines,
                            originLat = latitude,
                            originLon = longitude,
                            vehicleHeadingDeg = bearing
                        )
                    }
                    if (fetched.isNotEmpty()) {
                        AppDatabase.getInstance(ctx).osmJunctionDao().insertAll(fetched)
                        refreshJunctionMemoryCache(AppDatabase.getInstance(ctx).osmJunctionDao().getAllJunctions())
                    }
                }
            }
            val osrmKey = "$currentGeohash-${(bearing / 45f).roundToInt()}"
            if (queriedOsrmGeohashes.add(osrmKey)) {
                repoScope.launch {
                    val osrm = tw.navihud.engine.OsrmIntersectionClient.queryForwardIntersectionSync(
                        latitude = latitude,
                        longitude = longitude,
                        bearingDeg = bearing
                    )
                    if (osrm != null) {
                        latestOsrmGeometry = osrm
                    }
                }
            }
        }

        // Google Maps Platform（選配）：若使用者已填入 API Key，背景抓取前方路口實景街景圖＋Google 官方道路速限
        val gmpKey = _uiState.value.googleMapsApiKey
        if (gmpKey.isNotBlank()) {
            val navNow = _uiState.value.navInstruction
            val isTurnOrComplex = navNow.primaryDirection != tw.navihud.data.model.ManeuverDirection.STRAIGHT ||
                navNow.isExitOrHighway ||
                _uiState.value.laneAndJunctionGuidance.bridgeAction != tw.navihud.data.model.BridgeComplexAction.NONE
            val hasValidHeading = _uiState.value.gpsSpeedKmh >= 5 || bearing > 0.5f
            if (_uiState.value.isGoogleStreetViewEnabled && isTurnOrComplex && hasValidHeading && navDist in 10..220) {
                // v5.4.1：優先以 OSRM 精準路口節點往回退 22m 作為街景擷取點，確保鏡頭正對真實待轉路口車道
                val rad = Math.toRadians(bearing.toDouble())
                val cosLat = kotlin.math.cos(Math.toRadians(latitude)).coerceAtLeast(0.1)
                val osrmNode = latestOsrmGeometry
                val osrmDist = osrmNode?.let {
                    SpatialEnforcementEngine.calculateDistanceMeters(latitude, longitude, it.latitude, it.longitude)
                } ?: Double.MAX_VALUE
                val (targetLat, targetLon) = if (osrmNode != null && osrmDist in 18.0..260.0) {
                    val backOffM = 22.0
                    val bLat = osrmNode.latitude - (backOffM * kotlin.math.cos(rad)) / 111_320.0
                    val bLon = osrmNode.longitude - (backOffM * kotlin.math.sin(rad)) / (111_320.0 * cosLat)
                    Pair(bLat, bLon)
                } else {
                    val lookahead = (navDist - 22).coerceIn(8, 200).toDouble()
                    val tLat = latitude + (lookahead * kotlin.math.cos(rad)) / 111_320.0
                    val tLon = longitude + (lookahead * kotlin.math.sin(rad)) / (111_320.0 * cosLat)
                    Pair(tLat, tLon)
                }
                val svKey = "${(targetLat * 2500).roundToInt()}_${(targetLon * 2500).roundToInt()}_${(bearing / 30f).roundToInt()}"
                if (queriedStreetViewKeys.add(svKey)) {
                    repoScope.launch {
                        val bmp = tw.navihud.engine.GoogleMapsPlatformClient.fetchStreetViewJunctionBitmapSync(
                            latitude = targetLat,
                            longitude = targetLon,
                            headingDeg = bearing,
                            apiKey = gmpKey
                        )
                        if (bmp != null) {
                            latestStreetViewBitmap = bmp
                            _uiState.update { cur ->
                                if (cur.isGoogleStreetViewEnabled && cur.googleMapsApiKey.isNotBlank()) {
                                    cur.copy(junctionViewState = cur.junctionViewState.copy(streetViewBitmap = bmp))
                                } else cur
                            }
                        }
                    }
                }
            } else if (navDist > 260 || navDist <= 0) {
                latestStreetViewBitmap = null
            }
            if (queriedRoadsLimitGeohashes.add(currentGeohash)) {
                repoScope.launch {
                    val limitKmh = tw.navihud.engine.GoogleMapsPlatformClient.fetchPostedSpeedLimitKmhSync(
                        latitude = latitude,
                        longitude = longitude,
                        apiKey = gmpKey
                    )
                    if (limitKmh != null) {
                        latestGoogleRoadsSpeedLimitKmh = limitKmh
                    }
                }
            }
        }

        // 每個 1Hz 定位點即時依最新經緯度與車頭航向重新投影快取中的 OSM 現地折線路網
        if (latestRawOsmPolylines.isNotEmpty()) {
            latestProjectedPolylines = OsmJunctionClient.projectPolylinesToHeadingUpMeters(
                rawWays = latestRawOsmPolylines,
                originLat = latitude,
                originLon = longitude,
                vehicleHeadingDeg = bearing
            )
        }

        return bestMatch
    }

    private fun updateAndGetRolling15sAvgSpeedKmh(nowMs: Long, currentSpeedKmh: Double): Double {
        synchronized(rolling15sSpeedSamples) {
            rolling15sSpeedSamples.addLast(Pair(nowMs, currentSpeedKmh))
            val cutoffMs = nowMs - 15_000L
            while (rolling15sSpeedSamples.isNotEmpty() && rolling15sSpeedSamples.first().first < cutoffMs) {
                rolling15sSpeedSamples.removeFirst()
            }
            if (rolling15sSpeedSamples.isEmpty()) return currentSpeedKmh
            return rolling15sSpeedSamples.sumOf { it.second } / rolling15sSpeedSamples.size.toDouble()
        }
    }

    fun onGpsLocationUpdate(
        latitude: Double,
        longitude: Double,
        speedMps: Float,
        bearing: Float,
        altitudeMeters: Double,
        timestampMs: Long = System.currentTimeMillis(),
        explicitElevatedHint: Boolean? = null
    ) {
        val dtSec = if (lastLocationTimestampMs > 0L) {
            ((timestampMs - lastLocationTimestampMs) / 1000.0).coerceIn(0.2, 5.0)
        } else {
            1.0
        }
        val altitudeDeltaRate = lastAltitudeMeters?.let { prevAlt ->
            (altitudeMeters - prevAlt) / dtSec
        } ?: 0.0

        lastAltitudeMeters = altitudeMeters
        lastLocationTimestampMs = timestampMs

        val gpsSpeedKmhDouble = (speedMps * 3.6).coerceAtLeast(0.0)
        val gpsSpeedKmhInt = gpsSpeedKmhDouble.roundToInt()
        val rolling15sAvgKmh = updateAndGetRolling15sAvgSpeedKmh(timestampMs, gpsSpeedKmhDouble)

        val drStatus = deadReckoningEngine.onRealGpsFixReceived(
            latitude = latitude,
            longitude = longitude,
            speedMps = speedMps.toDouble(),
            bearing = bearing
        )

        repoScope.launch {
            val (currentGeohash, gridCandidates) = queryCandidateCamerasByGeohash9Grid(latitude, longitude)
            latestNearbyOsmJunction = resolveNearestJunctionTopology(latitude, longitude, bearing, currentGeohash)
            latestMatchedOsmSignal = resolveNearestOsmTrafficSignal(latitude, longitude, bearing, currentGeohash)

            val alertRadiusM = _uiState.value.cameraAlertDistanceM.toDouble().coerceIn(150.0, 500.0)
            val bestAlert = SpatialEnforcementEngine.findBestCameraAlert(
                lat = latitude,
                lon = longitude,
                speedKmh = gpsSpeedKmhDouble,
                vehicleBearing = bearing,
                altitudeMeters = altitudeMeters,
                altitudeDeltaPerSec = altitudeDeltaRate,
                candidates = gridCandidates,
                rolling15sAvgSpeedKmh = rolling15sAvgKmh,
                barometerAltitudeDeltaPerSec = latestBarometerAltitudeDeltaPerSec,
                alertRadiusMeters = alertRadiusM,
                explicitElevatedHint = explicitElevatedHint
            )

            val (inferredLevel, _) = SpatialEnforcementEngine.evaluateRoadLevelAndWeight(
                speedKmh = gpsSpeedKmhDouble,
                altitudeMeters = altitudeMeters,
                altitudeDeltaPerSec = altitudeDeltaRate,
                cameraRoadLevel = bestAlert?.roadLevel ?: RoadLevel.SURFACE,
                rolling15sAvgSpeedKmh = rolling15sAvgKmh,
                barometerAltitudeDeltaPerSec = latestBarometerAltitudeDeltaPerSec,
                explicitElevatedHint = explicitElevatedHint
            )

            // v5.0.0: 實際 GPS 駕駛時自動偵測進入／離開區間測速起終點地理圍欄
            val currentInterval = intervalCalculator.getCurrentStatus()
            val intervalStatus = when (currentInterval.state) {
                IntervalZoneState.IN_ZONE -> {
                    val endCamera = gridCandidates.firstOrNull { cam ->
                        cam.cameraType == CameraType.INTERVAL &&
                            ((currentInterval.endCameraId.isNotBlank() && cam.id == currentInterval.endCameraId) ||
                                cam.zoneRole == tw.navihud.data.model.ZoneRole.END) &&
                            SpatialEnforcementEngine.calculateDistanceMeters(latitude, longitude, cam.latitude, cam.longitude) <= 40.0
                    }
                    if (endCamera != null) {
                        intervalCalculator.exitZone()
                    } else {
                        intervalCalculator.updateProgress(speedMps.toDouble(), dtSec)
                    }
                }
                else -> {
                    val startCamera = gridCandidates.firstOrNull { cam ->
                        cam.cameraType == CameraType.INTERVAL &&
                            cam.zoneRole == tw.navihud.data.model.ZoneRole.START &&
                            SpatialEnforcementEngine.calculateDistanceMeters(latitude, longitude, cam.latitude, cam.longitude) <= 35.0 &&
                            (cam.isBidirectional || SpatialEnforcementEngine.calculateMinimumBearingDifference(bearing, cam.bearing) <= 60.0)
                    }
                    if (startCamera != null) {
                        intervalCalculator.enterZone(
                            zoneName = startCamera.name.ifBlank { "區間測速路段" },
                            startCameraId = startCamera.id,
                            endCameraId = startCamera.zonePartnerId ?: "",
                            speedLimitKmh = startCamera.speedLimit,
                            totalDistanceMeters = (startCamera.zoneDistanceMeters ?: 1000.0).coerceAtLeast(100.0)
                        )
                    } else {
                        currentInterval
                    }
                }
            }

            updateFusedSpeedAndAlertState(
                gpsSpeedKmh = gpsSpeedKmhInt,
                bearing = bearing,
                altitudeMeters = altitudeMeters,
                altitudeDeltaPerSec = altitudeDeltaRate,
                rolling15sAvgSpeedKmh = rolling15sAvgKmh,
                currentGeohash = currentGeohash,
                inferredLevel = inferredLevel,
                activeAlert = bestAlert,
                intervalStatus = intervalStatus,
                deadReckoningStatus = drStatus
            )
        }
    }

    fun onGpsWatchdogTickWithoutSignal(deltaSeconds: Double = 1.0) {
        val drStatus = deadReckoningEngine.onGpsSignalTickWithoutFix(deltaSeconds)
        if (drStatus.isActive) {
            val (estLat, estLon) = deadReckoningEngine.getEstimatedPosition()
            val lockedSpeedMps = deadReckoningEngine.getLockedSpeedMps()
            val lockedSpeedKmh = (lockedSpeedMps * 3.6).roundToInt()
            val lockedBearing = deadReckoningEngine.getLockedBearing()

            repoScope.launch {
                val (currentGeohash, gridCandidates) = queryCandidateCamerasByGeohash9Grid(estLat, estLon)
                val bestAlert = SpatialEnforcementEngine.findBestCameraAlert(
                    lat = estLat,
                    lon = estLon,
                    speedKmh = lockedSpeedMps * 3.6,
                    vehicleBearing = lockedBearing,
                    altitudeMeters = _uiState.value.currentAltitudeMeters,
                    altitudeDeltaPerSec = 0.0,
                    candidates = gridCandidates,
                    rolling15sAvgSpeedKmh = _uiState.value.rolling15sAvgSpeedKmh
                )

                _uiState.update { current ->
                    val dashSpeed = SpatialEnforcementEngine.calculateDashboardSpeedKmh(
                        gpsSpeedKmh = lockedSpeedKmh.toDouble(),
                        compensationPct = current.speedometerCompensationPct
                    )
                    current.copy(
                        gpsSpeedKmh = lockedSpeedKmh,
                        dashboardSpeedKmh = dashSpeed,
                        currentGeohash = currentGeohash,
                        deadReckoningStatus = drStatus,
                        activeAlert = bestAlert ?: current.activeAlert?.let { prev ->
                            val stepMeters = lockedSpeedMps * deltaSeconds
                            prev.copy(distanceMeters = (prev.distanceMeters - stepMeters).coerceAtLeast(0.0))
                        }
                    )
                }
            }
        } else {
            _uiState.update { current ->
                // v5.0.0: 移除舊版假倒數，全面改走 resolveHonestTrafficLightState
                val nextTl = resolveHonestTrafficLightState(
                    current = current,
                    gpsSpeedKmh = current.gpsSpeedKmh,
                    bearing = current.currentBearing,
                    currentGeohash = current.currentGeohash
                )
                current.copy(
                    deadReckoningStatus = drStatus,
                    trafficLightCountdown = nextTl
                )
            }
        }
    }

    private fun updateFusedSpeedAndAlertState(
        gpsSpeedKmh: Int,
        bearing: Float,
        altitudeMeters: Double,
        altitudeDeltaPerSec: Double,
        rolling15sAvgSpeedKmh: Double,
        currentGeohash: String,
        inferredLevel: RoadLevel,
        activeAlert: ActiveCameraAlert?,
        intervalStatus: IntervalZoneStatus,
        deadReckoningStatus: tw.navihud.data.model.DeadReckoningStatus
    ) {
        _uiState.update { current ->
            // v5.0.0: 離開原 Geohash 網格時自動失效過期街景圖與 Google Roads 速限
            if (current.currentGeohash.isNotBlank() && current.currentGeohash != currentGeohash) {
                latestStreetViewBitmap = null
                latestGoogleRoadsSpeedLimitKmh = null
            }
            val dashSpeed = SpatialEnforcementEngine.calculateDashboardSpeedKmh(
                gpsSpeedKmh = gpsSpeedKmh.toDouble(),
                compensationPct = current.speedometerCompensationPct
            )
            val activeLimit = when {
                intervalStatus.state == IntervalZoneState.IN_ZONE -> intervalStatus.speedLimitKmh
                activeAlert != null -> activeAlert.speedLimitKmh
                latestGoogleRoadsSpeedLimitKmh != null -> latestGoogleRoadsSpeedLimitKmh!!
                else -> current.currentSpeedLimitKmh
            }
            // v5.0.0: 超速判定與語音引擎一致，計入 overspeedToleranceKmh
            val isOverspeed = gpsSpeedKmh > (activeLimit + current.overspeedToleranceKmh)

            val matchedSig = latestMatchedOsmSignal
            val signalOrGeoId = matchedSig?.signal?.id ?: currentGeohash.ifBlank { "default" }
            val targetRoad = matchedSig?.signal?.name?.takeIf { it.isNotBlank() }
                ?: current.navInstruction.roadDestination.takeIf { it.isNotBlank() && !it.contains("等待") }
                ?: current.trafficLightCountdown.intersectionName.ifBlank { "前方號誌路口" }
            val nowMs = System.currentTimeMillis()
            val cycleKey = trafficLightCycleLearner.buildIntersectionKey(signalOrGeoId, targetRoad, bearing, nowMs)
            val existingCycle = learnedTrafficLightCycles[cycleKey]
            val newlyLearned = trafficLightCycleLearner.onSpeedSample(
                gpsSpeedKmh = gpsSpeedKmh,
                signalOrGeoId = signalOrGeoId,
                intersectionName = targetRoad,
                bearingDeg = bearing,
                existingCycle = existingCycle,
                nowEpochMs = nowMs
            )
            if (newlyLearned != null) {
                learnedTrafficLightCycles[newlyLearned.intersectionKey] = newlyLearned
                appContextRef?.let { ctx ->
                    repoScope.launch {
                        runCatching { AppDatabase.getInstance(ctx).trafficLightCycleDao().upsert(newlyLearned) }
                    }
                }
            }

            val nextTl = resolveHonestTrafficLightState(
                current = current,
                gpsSpeedKmh = gpsSpeedKmh,
                bearing = bearing,
                currentGeohash = currentGeohash,
                nowEpochMs = nowMs
            )

            val rawJv = JunctionViewEngine.buildJunctionViewState(
                isEnabled = current.isJunctionViewEnabled,
                nav = current.navInstruction,
                laneGuidance = current.laneAndJunctionGuidance,
                nearbyOsmJunction = latestNearbyOsmJunction,
                detectedMapsLaneBar = latestDetectedMapsLaneBar,
                trafficLight = nextTl,
                gpsSpeedKmh = gpsSpeedKmh,
                isElevatedRoad = inferredLevel == RoadLevel.ELEVATED,
                crossViewMode = current.crossViewMode,
                vehicleBearingDeg = bearing,
                osrmGeometry = latestOsrmGeometry,
                isMinimal3dMode = current.isMinimal3dMode,
                isHudMirrored = current.isHudMirrorMode,
                speedLimitKmh = activeLimit,
                realRoadPolylines = latestProjectedPolylines,
                streetViewBitmap = latestStreetViewBitmap?.takeIf { !it.isRecycled && _uiState.value.isGoogleStreetViewEnabled && _uiState.value.googleMapsApiKey.isNotBlank() }
            )
            val stabilizedJv = JunctionViewEngine.stabilizeJunctionView(current.junctionViewState, rawJv)
            val svBmp = if (current.isGoogleStreetViewEnabled && current.googleMapsApiKey.isNotBlank()) latestStreetViewBitmap else null
            val nextJv = if (svBmp != null && stabilizedJv.isVisible) {
                stabilizedJv.copy(
                    streetViewBitmap = svBmp,
                    dataSourceBadge = "Google 實景街景"
                )
            } else {
                stabilizedJv
            }

            current.copy(
                gpsSpeedKmh = gpsSpeedKmh,
                dashboardSpeedKmh = dashSpeed,
                currentSpeedLimitKmh = activeLimit,
                isOverspeed = isOverspeed,
                currentBearing = bearing,
                currentAltitudeMeters = altitudeMeters,
                altitudeDeltaPerSec = altitudeDeltaPerSec,
                rolling15sAvgSpeedKmh = rolling15sAvgSpeedKmh,
                currentGeohash = currentGeohash,
                inferredRoadLevel = inferredLevel,
                activeAlert = activeAlert,
                intervalZoneStatus = intervalStatus,
                deadReckoningStatus = deadReckoningStatus,
                junctionViewState = nextJv,
                trafficLightCountdown = nextTl
            )
        }
    }

    /**
     * 方案 2：從本地 Room / Geohash 九宮格搜尋正前方真實 OSM 紅綠燈，若該區域尚未查詢則背景呼叫 Overpass 快取
     */
    private fun resolveNearestOsmTrafficSignal(
        latitude: Double,
        longitude: Double,
        bearing: Float,
        currentGeohash: String
    ): tw.navihud.engine.OsmTrafficSignalClient.MatchedTrafficSignal? {
        val searchKeys = GeohashUtil.getNineGridNeighbors(latitude, longitude)
        val candidates = ArrayList<tw.navihud.data.local.OsmTrafficSignalEntity>()
        for (k in searchKeys) {
            signalGeohashMap[k]?.let { candidates.addAll(it) }
        }
        val matched = tw.navihud.engine.OsmTrafficSignalClient.findNearestAheadSignal(
            vehicleLat = latitude,
            vehicleLon = longitude,
            vehicleBearing = bearing,
            candidates = candidates
        )

        val ctx = appContextRef
        if (ctx != null &&
            _uiState.value.isOsmJunctionQueryEnabled &&
            currentGeohash.isNotBlank() &&
            queriedSignalGeohashes.add(currentGeohash)
        ) {
            repoScope.launch {
                val fetched = tw.navihud.engine.OsmTrafficSignalClient.queryOverpassSignalsSync(latitude, longitude)
                if (fetched.isNotEmpty()) {
                    AppDatabase.getInstance(ctx).osmTrafficSignalDao().insertAll(fetched)
                    refreshSignalMemoryCache(AppDatabase.getInstance(ctx).osmTrafficSignalDao().getAllSignals())
                }
            }
        }
        return matched
    }

    /**
     * 方案 1 + 2 + 3 融合決策引擎（誠實分級，絕不亂猜假秒數）：
     * Priority 1: 後鏡頭即時視覺辨識 (CAMERA_OCR_EXACT / CAMERA_COLOR_LIVE)
     * Priority 2: 該路口+方向象限+台灣時段桶 已校準/已學習週期 (MANUAL_CALIBRATED / LEARNED_CYCLE)
     * Priority 3: OSM 真實紅綠燈座標確認前方有號誌 (OSM_SIGNAL_AHEAD_ONLY，不顯示假秒數)
     * Priority 4: 無號誌或未命中 -> 隱藏 (NONE)
     */
    private fun resolveHonestTrafficLightState(
        current: HudUiState,
        gpsSpeedKmh: Int,
        bearing: Float,
        currentGeohash: String,
        nowEpochMs: Long = System.currentTimeMillis()
    ): tw.navihud.data.model.TrafficLightCountdownState {
        if (!current.isHeavyAmapMode) return tw.navihud.data.model.TrafficLightCountdownState(isActive = false)
        if (current.inferredRoadLevel == tw.navihud.data.model.RoadLevel.ELEVATED ||
            (current.navInstruction.isExitOrHighway && gpsSpeedKmh >= 75)
        ) return tw.navihud.data.model.TrafficLightCountdownState(isActive = false)

        val matchedSig = latestMatchedOsmSignal
        val signalOrGeoId = matchedSig?.signal?.id ?: currentGeohash.ifBlank { "default" }
        val cleanedNavRoad = current.navInstruction.roadDestination
            .takeIf { it.isNotBlank() && !it.contains("等待") }
            ?.replace(Regex("^(走[左右中]側\\s*\\d*\\s*條?車道)?(向[左右]微?轉|靠[左右]行駛|直行|迴轉|沿著|往|進入|下匝道)+"), "")
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?.let { if (it.endsWith("口")) it else "${it}口" }
        val roadName = matchedSig?.signal?.name?.takeIf { it.isNotBlank() }
            ?: cleanedNavRoad
            ?: "前方號誌路口"
        val distMeters = matchedSig?.distanceMeters ?: current.navInstruction.distanceMeters
        val osmId = matchedSig?.signal?.id.orEmpty()

        val cycleKey = trafficLightCycleLearner.buildIntersectionKey(signalOrGeoId, roadName, bearing, nowEpochMs)
        val learnedCycle = learnedTrafficLightCycles[cycleKey]
        val learnedState = learnedCycle?.let {
            trafficLightCycleLearner.evaluateFromLearnedCycle(
                cycle = it,
                distanceToLightMeters = distMeters,
                currentSpeedKmh = gpsSpeedKmh,
                osmSignalId = osmId,
                nowEpochMs = nowEpochMs
            )
        }

        // Priority 1: 4 秒內有效的後鏡頭視覺辨識快照
        val camResult = latestCameraVisionResult
        val isCamFresh = current.isCameraTrafficLightEnabled &&
            camResult != null &&
            (nowEpochMs - latestCameraVisionEpochMs) <= 4_000L &&
            camResult.detectedPhase != tw.navihud.data.model.TrafficLightPhase.NONE

        if (isCamFresh && camResult != null) {
            val ocrSec = camResult.ocrCountdownSeconds
            val lensTag = current.cameraLensMode.prefValue
            if (ocrSec != null && ocrSec > 0) {
                val advice = when (camResult.detectedPhase) {
                    tw.navihud.data.model.TrafficLightPhase.RED -> if (ocrSec <= 5) "紅燈將結束，準備起步" else "紅燈剩 ${ocrSec}s"
                    tw.navihud.data.model.TrafficLightPhase.GREEN -> "綠燈剩 ${ocrSec}s"
                    tw.navihud.data.model.TrafficLightPhase.YELLOW -> "黃燈注意停止線"
                    tw.navihud.data.model.TrafficLightPhase.NONE -> ""
                }
                return tw.navihud.data.model.TrafficLightCountdownState(
                    isActive = true,
                    intersectionName = roadName,
                    distanceToLightMeters = distMeters,
                    currentPhase = camResult.detectedPhase,
                    remainingSeconds = ocrSec,
                    hasReliableCountdown = true,
                    upcomingLightCount = 1,
                    sourceType = tw.navihud.data.model.TrafficLightSourceType.CAMERA_OCR_EXACT,
                    sourceLabel = "📷$lensTag 鏡頭實測",
                    speedAdviceText = advice,
                    osmSignalId = osmId
                )
            } else {
                // 鏡頭看到真實燈色，但尚未讀到倒數數字：若同相位有學習週期則輔以秒數，否則只顯示精準燈色（不猜假秒）
                val samePhaseLearnedSec = if (learnedState != null && learnedState.currentPhase == camResult.detectedPhase) {
                    learnedState.remainingSeconds
                } else 0
                val phaseText = when (camResult.detectedPhase) {
                    tw.navihud.data.model.TrafficLightPhase.RED -> "鏡頭實測紅燈"
                    tw.navihud.data.model.TrafficLightPhase.GREEN -> "鏡頭實測綠燈"
                    tw.navihud.data.model.TrafficLightPhase.YELLOW -> "鏡頭實測黃燈"
                    tw.navihud.data.model.TrafficLightPhase.NONE -> ""
                }
                return tw.navihud.data.model.TrafficLightCountdownState(
                    isActive = true,
                    intersectionName = roadName,
                    distanceToLightMeters = distMeters,
                    currentPhase = camResult.detectedPhase,
                    remainingSeconds = samePhaseLearnedSec,
                    hasReliableCountdown = samePhaseLearnedSec > 0,
                    upcomingLightCount = 1,
                    sourceType = tw.navihud.data.model.TrafficLightSourceType.CAMERA_COLOR_LIVE,
                    sourceLabel = "📷$lensTag 鏡頭即時",
                    speedAdviceText = phaseText,
                    osmSignalId = osmId
                )
            }
        }

        // Priority 2: 該路口+方向象限+時段桶 已有手動校準或自動學習週期
        if (learnedState != null && (matchedSig != null || current.navInstruction.distanceMeters in 1..450)) {
            return learnedState
        }

        // Priority 3: OSM 確認前方 12m~450m 確有真實紅綠燈 -> 以同路口 osmSignalId 平滑推算紅/綠燈倒數秒數（標註「推算參考」）
        if (matchedSig != null) {
            val prevForSameSignal = if (current.trafficLightCountdown.isActive &&
                current.trafficLightCountdown.osmSignalId == osmId &&
                current.trafficLightCountdown.remainingSeconds > 0
            ) {
                current.trafficLightCountdown
            } else {
                tw.navihud.data.model.TrafficLightCountdownState(isActive = false)
            }
            val estimated = LaneAndComplexJunctionAnalyzer.evaluateTrafficLightCountdown(
                combinedText = roadName,
                screenNodes = listOf(roadName),
                distanceToJunctionMeters = matchedSig.distanceMeters,
                currentSpeedKmh = gpsSpeedKmh,
                previousState = prevForSameSignal,
                deltaSeconds = 1,
                forceEstimateForUpcomingJunction = true
            )
            return estimated.copy(
                isActive = true,
                intersectionName = roadName,
                distanceToLightMeters = matchedSig.distanceMeters,
                hasReliableCountdown = estimated.remainingSeconds > 0,
                sourceType = tw.navihud.data.model.TrafficLightSourceType.OSM_SIGNAL_AHEAD_ONLY,
                sourceLabel = "推算參考",
                osmSignalId = osmId
            )
        }

        // Priority 4: 無 OSM 真實號誌、無鏡頭畫面、無已學習記錄 -> 保持隱藏，不亂報假紅綠燈
        return tw.navihud.data.model.TrafficLightCountdownState(isActive = false)
    }

    // =========================================================================
    // 室內模擬駕駛模式 (Debug Simulator) - 完整預覽三種路口放大視窗模板
    // =========================================================================

    fun cancelActiveSimulation() {
        simulationJob?.cancel()
        simulationJob = null
    }

    /**
     * 情境 (a)：模擬高架出口匝道 3D 路口放大視窗 (Template B: HIGHWAY_EXIT_3D, 對應 images_21)
     */
    fun simulateScenarioA_ComplexHighwayNotification() {
        cancelActiveSimulation()
        simulationJob = repoScope.launch {
            val steps = listOf(446, 380, 300, 220, 140, 85)
            val exitJunction = cachedJunctions.firstOrNull { it.id == "TW-JCT-DINGJIN-03" }
            latestNearbyOsmJunction = exitJunction

            val techAlert = ActiveCameraAlert(
                cameraId = "TW-TECH-203",
                name = "國道1號鼎金系統交流道匝道 科技執法",
                distanceMeters = 300.0,
                speedLimitKmh = 80,
                cameraType = CameraType.TECH_ENFORCEMENT,
                roadLevel = RoadLevel.ELEVATED,
                bearingDiffDegrees = 4.0,
                confidenceWeight = 1.0f,
                violationTags = listOf("未依標線行駛", "跨越雙白線"),
                inTunnel = false
            )
            onAccessibilityTripSummaryUpdated(
                isEnabled = true,
                remainingDuration = "18 分鐘",
                remainingDistance = "7.8 公里",
                eta = "下午9:39"
            )

            for (dist in steps) {
                if (!isActive) break
                val rawNotificationTitle = "${dist}公尺後靠右行駛往國道一號出口，隨後左轉"
                val rawNotificationText = "鼎金系統交流道"
                onNavigationNotificationReceived(
                    title = rawNotificationTitle,
                    text = rawNotificationText,
                    explicitDistanceMeters = dist
                )
                _uiState.update { current ->
                    val simGps = 78
                    val simDash = SpatialEnforcementEngine.calculateDashboardSpeedKmh(
                        simGps.toDouble(),
                        current.speedometerCompensationPct
                    )
                    current.copy(
                        gpsSpeedKmh = simGps,
                        dashboardSpeedKmh = simDash,
                        currentSpeedLimitKmh = 80,
                        isOverspeed = false,
                        rolling15sAvgSpeedKmh = 77.5,
                        currentGeohash = GeohashUtil.encode(22.6710, 120.3285),
                        inferredRoadLevel = RoadLevel.ELEVATED,
                        activeAlert = techAlert.copy(distanceMeters = dist.toDouble()),
                        trafficLightCountdown = TrafficLightCountdownState(isActive = false)
                    )
                }
                delay(1400L)
            }
        }
    }

    fun simulateScenarioB_IntervalSpeedZone75In60() {
        cancelActiveSimulation()
        latestNearbyOsmJunction = null
        simulationJob = repoScope.launch {
            val totalZoneMeters = 1800.0
            val speedLimit = 60
            val simulatedSpeedKmh = 75.0
            val simulatedSpeedMps = simulatedSpeedKmh / 3.6

            intervalCalculator.enterZone(
                zoneName = "台9線北宜公路 區間測速 (速限 60)",
                startCameraId = "TW-INT-101-S",
                endCameraId = "TW-INT-101-E",
                speedLimitKmh = speedLimit,
                totalDistanceMeters = totalZoneMeters
            )
            intervalCalculator.updateProgress(currentSpeedMps = 68.0 / 3.6, deltaSeconds = 29.1)

            val intervalAlert = ActiveCameraAlert(
                cameraId = "TW-INT-101-S",
                name = "北宜公路區間測速",
                distanceMeters = 1250.0,
                speedLimitKmh = speedLimit,
                cameraType = CameraType.INTERVAL,
                roadLevel = RoadLevel.SURFACE,
                bearingDiffDegrees = 5.0,
                confidenceWeight = 1.0f,
                violationTags = listOf("區間平均速率", "跨越雙白線"),
                inTunnel = false
            )

            onNavigationNotificationReceived(
                title = "250公尺後靠左行駛台9線",
                text = "區間測速執法路段",
                explicitDistanceMeters = 250
            )

            repeat(12) {
                if (!isActive) return@launch
                val status = intervalCalculator.updateProgress(
                    currentSpeedMps = simulatedSpeedMps,
                    deltaSeconds = 1.0
                )
                val gpsInt = simulatedSpeedKmh.roundToInt()
                _uiState.update { current ->
                    val dashInt = SpatialEnforcementEngine.calculateDashboardSpeedKmh(
                        simulatedSpeedKmh,
                        current.speedometerCompensationPct
                    )
                    current.copy(
                        gpsSpeedKmh = gpsInt,
                        dashboardSpeedKmh = dashInt,
                        currentSpeedLimitKmh = speedLimit,
                        isOverspeed = gpsInt > speedLimit,
                        rolling15sAvgSpeedKmh = status.currentAverageSpeedKmh,
                        currentGeohash = GeohashUtil.encode(24.9560, 121.5840),
                        intervalZoneStatus = status,
                        activeAlert = intervalAlert.copy(
                            distanceMeters = status.remainingDistanceMeters
                        ),
                        deadReckoningStatus = current.deadReckoningStatus.copy(isActive = false)
                    )
                }
                delay(1000L)
            }
        }
    }

    fun simulateScenarioC_TunnelDeadReckoning() {
        cancelActiveSimulation()
        latestNearbyOsmJunction = null
        simulationJob = repoScope.launch {
            val tunnelSpeedKmh = 86.0
            val tunnelSpeedMps = tunnelSpeedKmh / 3.6
            val tunnelBearing = 140f

            deadReckoningEngine.onRealGpsFixReceived(
                latitude = 24.9215,
                longitude = 121.7310,
                speedMps = tunnelSpeedMps,
                bearing = tunnelBearing,
                tunnelNameIfKnown = "國道5號雪山隧道",
                initialTunnelRemainingMeters = 3200.0,
                initialCameraDistanceMeters = 450.0
            )

            val tunnelAlert = ActiveCameraAlert(
                cameraId = "TW-TUN-301",
                name = "國道5號雪山隧道南下 18.7K",
                distanceMeters = 450.0,
                speedLimitKmh = 90,
                cameraType = CameraType.TUNNEL,
                roadLevel = RoadLevel.SURFACE,
                bearingDiffDegrees = 0.0,
                confidenceWeight = 1.0f,
                violationTags = listOf("隧道內超速", "跨越雙白線"),
                inTunnel = true
            )

            onNavigationNotificationReceived(
                title = "3.2公里後靠右出口往頭城交流道",
                text = "國道5號雪山隧道",
                explicitDistanceMeters = 3200
            )

            for (sec in 1..12) {
                if (!isActive) break
                if (sec >= 7) {
                    deadReckoningEngine.onLinearAccelerationSample(0f, -0.6f, 0f)
                }
                val drStatus = deadReckoningEngine.onGpsSignalTickWithoutFix(1.0)
                val remainingCamDist = drStatus.estimatedDistanceToTunnelCameraMeters ?: 0.0
                val gpsInt = drStatus.lockedSpeedKmh.roundToInt()

                _uiState.update { current ->
                    val dashInt = SpatialEnforcementEngine.calculateDashboardSpeedKmh(
                        drStatus.lockedSpeedKmh,
                        current.speedometerCompensationPct
                    )
                    current.copy(
                        gpsSpeedKmh = gpsInt,
                        dashboardSpeedKmh = dashInt,
                        currentSpeedLimitKmh = 90,
                        isOverspeed = false,
                        currentBearing = tunnelBearing,
                        currentGeohash = GeohashUtil.encode(24.9185, 121.7340),
                        deadReckoningStatus = drStatus,
                        activeAlert = tunnelAlert.copy(distanceMeters = remainingCamDist)
                    )
                }
                delay(1000L)
            }
        }
    }

    /**
     * 情境 (d)：輪流展示 台灣上橋綠底看板放大圖 (Template C: images_26 新生高架) 與 平面十字路口左轉放大圖 (Template A: images_22)
     */
    fun simulateScenarioD_LaneBridgeJunctionAndTrafficLight() {
        cancelActiveSimulation()
        simulationJob = repoScope.launch {
            onAccessibilityTripSummaryUpdated(
                isEnabled = true,
                remainingDuration = "12 分鐘",
                remainingDistance = "4.5 公里",
                eta = "上午10:55"
            )

            val xinshengBridge = cachedJunctions.firstOrNull { it.id == "TW-JCT-XINSHENG-01" }
            val crossroad = cachedJunctions.firstOrNull { it.id == "TW-JCT-CHONGDE-06" }

            for (step in 1..12) {
                if (!isActive) break
                val isBridgeStage = step <= 6
                val dist = if (isBridgeStage) (240 - (step - 1) * 30) else (190 - (step - 7) * 28)

                latestNearbyOsmJunction = if (isBridgeStage) xinshengBridge else crossroad
                val titleText = if (isBridgeStage) {
                    "${dist}公尺後靠左行駛上新生高架道路"
                } else {
                    "${dist}公尺後向左轉進入環中路"
                }

                val parsedNav = NavigationInstructionParser.parseNotification(
                    title = titleText,
                    text = if (isBridgeStage) "往中山北路四段 / 新生高架" else "崇德路三段路口",
                    explicitDistanceMeters = dist
                )
                val laneGuidance = LaneAndComplexJunctionAnalyzer.analyzeScreenAndInstruction(
                    combinedText = titleText,
                    primaryDirection = parsedNav.primaryDirection,
                    secondaryDirection = parsedNav.secondaryDirection,
                    distanceMeters = dist
                )
                val jvState = JunctionViewEngine.buildJunctionViewState(
                    isEnabled = _uiState.value.isJunctionViewEnabled,
                    nav = parsedNav,
                    laneGuidance = laneGuidance,
                    nearbyOsmJunction = latestNearbyOsmJunction,
                    detectedMapsLaneBar = null,
                    realRoadPolylines = emptyList(),
                    streetViewBitmap = null
                )

                val simSpeed = if (isBridgeStage) 48 else 34
                val tlState = LaneAndComplexJunctionAnalyzer.evaluateTrafficLightCountdown(
                    combinedText = titleText,
                    screenNodes = listOf("崇德路三段口"),
                    distanceToJunctionMeters = dist,
                    currentSpeedKmh = simSpeed,
                    previousState = _uiState.value.trafficLightCountdown,
                    deltaSeconds = 1,
                    forceEstimateForUpcomingJunction = !isBridgeStage
                )
                _uiState.update { current ->
                    val dash = SpatialEnforcementEngine.calculateDashboardSpeedKmh(
                        simSpeed.toDouble(),
                        current.speedometerCompensationPct
                    )
                    current.copy(
                        gpsSpeedKmh = simSpeed,
                        dashboardSpeedKmh = dash,
                        currentSpeedLimitKmh = 50,
                        isOverspeed = false,
                        currentGeohash = GeohashUtil.encode(25.0725, 121.5256),
                        navInstruction = parsedNav,
                        laneAndJunctionGuidance = laneGuidance,
                        junctionViewState = jvState,
                        trafficLightCountdown = tlState,
                        activeAlert = null,
                        intervalZoneStatus = IntervalZoneStatus(state = IntervalZoneState.IDLE),
                        deadReckoningStatus = current.deadReckoningStatus.copy(isActive = false)
                    )
                }
                delay(1400L)
            }
        }
    }

    /**
     * 高德對標 5 模式 + 真實 OSRM/OSM 幾何即時展示預設 (供 MainActivity / AmapModeActivity 人工驗收)
     * 支援切換：
     * - "cross_left": 十字路口左轉（78m，4車道 OSRM 真實幾何）
     * - "skew_ramp": 35° 斜岔國道出口匝道（240m，3車道，單行禁入標記）
     * - "five_way": 五岔星狀複雜路口（140m，10點鐘左前方向）
     * - "roundabout": 圓環第 3 出口（180m）
     * - "elevated_split": 內外高架／平面快慢分離雙層分流（260m）
     * - "no_lanes": 無 turn:lanes 車道資料降級測試（驗證藍色車道板自動隱藏、絕不顯示空白框）
     */
    fun applyInteractiveAmapDemoPreset(presetKey: String, distanceMeters: Int = 140) {
        cancelActiveSimulation()
        val current = _uiState.value

        val (title, text, simSpeed, speedLimit, osrmMock) = when (presetKey) {
            "skew_ramp" -> Tuple5(
                "${distanceMeters}公尺後靠右行駛往國道一號出口",
                "中清交流道匝道",
                88,
                90,
                tw.navihud.engine.OsrmIntersectionClient.OsrmIntersectionGeometry(
                    latitude = 24.198,
                    longitude = 120.654,
                    compassBearings = listOf(0, 35, 180),
                    relativeBearings = listOf(0, 35, 180),
                    entries = listOf(true, true, false),
                    enterBearingRelative = 180,
                    exitBearingRelative = 35,
                    lanes = listOf(
                        tw.navihud.engine.OsrmIntersectionClient.OsrmLaneItem(listOf(tw.navihud.data.model.ManeuverDirection.STRAIGHT), false, false),
                        tw.navihud.engine.OsrmIntersectionClient.OsrmLaneItem(listOf(tw.navihud.data.model.ManeuverDirection.STRAIGHT), false, false),
                        tw.navihud.engine.OsrmIntersectionClient.OsrmLaneItem(listOf(tw.navihud.data.model.ManeuverDirection.SLIGHT_RIGHT), true, true)
                    ),
                    nextRoadName = "國道一號出口匝道",
                    distanceMeters = distanceMeters
                )
            )
            "five_way" -> Tuple5(
                "${distanceMeters}公尺後於五岔路口往 10 點鐘方向斜左行駛",
                "民權西路五岔圓環口",
                42,
                50,
                tw.navihud.engine.OsrmIntersectionClient.OsrmIntersectionGeometry(
                    latitude = 25.062,
                    longitude = 121.519,
                    compassBearings = listOf(0, 48, 95, 180, 268, 312),
                    relativeBearings = listOf(0, 48, 95, 180, 268, 312),
                    entries = listOf(true, true, true, false, true, true),
                    enterBearingRelative = 180,
                    exitBearingRelative = 312,
                    lanes = listOf(
                        tw.navihud.engine.OsrmIntersectionClient.OsrmLaneItem(listOf(tw.navihud.data.model.ManeuverDirection.SLIGHT_LEFT), true, true),
                        tw.navihud.engine.OsrmIntersectionClient.OsrmLaneItem(listOf(tw.navihud.data.model.ManeuverDirection.STRAIGHT), false, false),
                        tw.navihud.engine.OsrmIntersectionClient.OsrmLaneItem(listOf(tw.navihud.data.model.ManeuverDirection.STRAIGHT), false, false),
                        tw.navihud.engine.OsrmIntersectionClient.OsrmLaneItem(listOf(tw.navihud.data.model.ManeuverDirection.TURN_RIGHT), false, false)
                    ),
                    nextRoadName = "承德路三段",
                    distanceMeters = distanceMeters
                )
            )
            "roundabout" -> Tuple5(
                "${distanceMeters}公尺後進入圓環並於第 3 個出口駛出",
                "仁愛圓環",
                36,
                50,
                null
            )
            "elevated_split" -> Tuple5(
                "${distanceMeters}公尺後靠左走內側高架橋往建國高架",
                "內側高架 / 外側平面",
                68,
                70,
                null
            )
            "no_lanes" -> Tuple5(
                "${distanceMeters}公尺後向右轉進入中正路",
                "鄉道無車道標線路口",
                46,
                50,
                tw.navihud.engine.OsrmIntersectionClient.OsrmIntersectionGeometry(
                    latitude = 24.150,
                    longitude = 120.680,
                    compassBearings = listOf(0, 82, 180, 275),
                    relativeBearings = listOf(0, 82, 180, 275),
                    entries = listOf(true, true, false, true),
                    enterBearingRelative = 180,
                    exitBearingRelative = 82,
                    lanes = emptyList(), // 刻意無 lanes，驗證藍色車道引導板自動隱藏！
                    nextRoadName = "中正路",
                    distanceMeters = distanceMeters
                )
            )
            else -> Tuple5(
                "${distanceMeters}公尺後向左轉進入崇德路三段，隨後右轉",
                "環中路口",
                54,
                50,
                tw.navihud.engine.OsrmIntersectionClient.OsrmIntersectionGeometry(
                    latitude = 24.191,
                    longitude = 120.685,
                    compassBearings = listOf(0, 90, 180, 270),
                    relativeBearings = listOf(0, 90, 180, 270),
                    entries = listOf(true, false, false, true),
                    enterBearingRelative = 180,
                    exitBearingRelative = 270,
                    lanes = listOf(
                        tw.navihud.engine.OsrmIntersectionClient.OsrmLaneItem(listOf(tw.navihud.data.model.ManeuverDirection.TURN_LEFT), true, true),
                        tw.navihud.engine.OsrmIntersectionClient.OsrmLaneItem(listOf(tw.navihud.data.model.ManeuverDirection.STRAIGHT), false, false),
                        tw.navihud.engine.OsrmIntersectionClient.OsrmLaneItem(listOf(tw.navihud.data.model.ManeuverDirection.STRAIGHT), false, false),
                        tw.navihud.engine.OsrmIntersectionClient.OsrmLaneItem(listOf(tw.navihud.data.model.ManeuverDirection.TURN_RIGHT), false, false)
                    ),
                    nextRoadName = "崇德路三段",
                    distanceMeters = distanceMeters
                )
            )
        }

        latestNearbyOsmJunction = null
        latestOsrmGeometry = osrmMock

        val parsedNav = NavigationInstructionParser.parseNotification(
            title = title,
            text = text,
            explicitDistanceMeters = distanceMeters
        )
        val laneGuidance = LaneAndComplexJunctionAnalyzer.analyzeScreenAndInstruction(
            combinedText = "$title $text",
            primaryDirection = parsedNav.primaryDirection,
            secondaryDirection = parsedNav.secondaryDirection,
            distanceMeters = distanceMeters
        )
        val jvState = JunctionViewEngine.buildJunctionViewState(
            isEnabled = true,
            nav = parsedNav,
            laneGuidance = laneGuidance,
            nearbyOsmJunction = null,
            detectedMapsLaneBar = null,
            trafficLight = tw.navihud.data.model.TrafficLightCountdownState(isActive = false),
            gpsSpeedKmh = simSpeed,
            isElevatedRoad = presetKey == "skew_ramp" || presetKey == "elevated_split",
            crossViewMode = current.crossViewMode,
            vehicleBearingDeg = 0f,
            osrmGeometry = osrmMock,
            isMinimal3dMode = current.isMinimal3dMode,
            isHudMirrored = current.isHudMirrorMode,
            speedLimitKmh = speedLimit,
            realRoadPolylines = emptyList(),
            streetViewBitmap = null
        )

        _uiState.update { state ->
            val dash = SpatialEnforcementEngine.calculateDashboardSpeedKmh(
                simSpeed.toDouble(),
                state.speedometerCompensationPct
            )
            state.copy(
                gpsSpeedKmh = simSpeed,
                dashboardSpeedKmh = dash,
                currentSpeedLimitKmh = speedLimit,
                isOverspeed = simSpeed > speedLimit,
                inferredRoadLevel = if (presetKey == "skew_ramp" || presetKey == "elevated_split") RoadLevel.ELEVATED else RoadLevel.SURFACE,
                navInstruction = parsedNav,
                laneAndJunctionGuidance = if (presetKey == "no_lanes") tw.navihud.data.model.LaneAndJunctionGuidance(isActive = false) else laneGuidance,
                junctionViewState = jvState,
                trafficLightCountdown = tw.navihud.data.model.TrafficLightCountdownState(isActive = false)
            )
        }
    }

    private data class Tuple5<A, B, C, D, E>(val a: A, val b: B, val c: C, val d: D, val e: E)
}
