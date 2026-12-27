package tw.navihud.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import tw.navihud.R
import tw.navihud.data.model.CameraType
import tw.navihud.data.model.DistanceColorTier
import tw.navihud.data.model.HudUiState
import tw.navihud.data.model.IntervalZoneState
import tw.navihud.data.model.ManeuverDirection
import tw.navihud.data.repository.HudStateRepository
import tw.navihud.databinding.OverlayHudBinding
import tw.navihud.databinding.OverlayJunctionViewBinding
import tw.navihud.databinding.OverlayMiniControlBinding
import tw.navihud.databinding.OverlaySpeedPodBinding
import tw.navihud.ui.MainActivity
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 高德 / 導航王風格 L 型極簡懸浮窗 + 條件式彈出「路口放大視窗 (Junction View)」前景服務 (`HudOverlayService`)
 *
 * 視窗架構（嚴格防呆絕不重複 addView）：
 * 1. `hudBinding` (`OverlayHudBinding`): 頂部主導航卡片，覆蓋 Google Maps 原廠頂部綠色橫幅，設定 `FLAG_NOT_TOUCHABLE` + `alpha <= 0.78f`。
 * 2. `junctionViewBinding` (`OverlayJunctionViewBinding`): 條件式彈出「路口放大視窗」，錨定於主卡片正下方 `6dp`，僅在轉彎/上橋/下出口 `<= 400m` 時顯示，通過後自動隱藏釋放地圖視野 (`FLAG_NOT_TOUCHABLE`)。
 * 3. `speedPodBinding` (`OverlaySpeedPodBinding`): 左上角 `68dp` 圓形時速＋動態測速預警展開膠囊，自然浮動於放大視窗左上角或主卡片下方 (`FLAG_NOT_TOUCHABLE`)。
 * 4. `miniControlBinding` (`OverlayMiniControlBinding`): 右上角獨立可觸控微型控制列（`[✥]`、`[鏡像]`、`[收合]`、`[✕]`）。
 */
class HudOverlayService : Service(), SensorEventListener {

    companion object {
        const val CHANNEL_ID = "navihud_tw_overlay_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "tw.navihud.action.START_OVERLAY"
        const val ACTION_STOP = "tw.navihud.action.STOP_OVERLAY"
        const val ACTION_SHUTDOWN_APP = "tw.navihud.action.SHUTDOWN_APP"
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var windowManager: WindowManager
    private var hudBinding: OverlayHudBinding? = null
    private var junctionViewBinding: OverlayJunctionViewBinding? = null
    private var speedPodBinding: OverlaySpeedPodBinding? = null
    private var trafficLightPinBinding: tw.navihud.databinding.OverlayTrafficLightPinBinding? = null
    private var miniControlBinding: OverlayMiniControlBinding? = null

    private var hudLayoutParams: WindowManager.LayoutParams? = null
    private var junctionViewLayoutParams: WindowManager.LayoutParams? = null
    private var speedPodLayoutParams: WindowManager.LayoutParams? = null
    private var trafficLightPinLayoutParams: WindowManager.LayoutParams? = null
    private var miniControlLayoutParams: WindowManager.LayoutParams? = null
    private var lastAppliedAlpha: Float = -1f
    private var isMiniControlExpanded: Boolean = false

    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private var locationCallback: LocationCallback? = null
    private var gpsWatchdogJob: Job? = null
    private var stateObserverJob: Job? = null

    private var sensorManager: SensorManager? = null
    private var linearAccelSensor: Sensor? = null
    private var pressureSensor: Sensor? = null
    private var lastBarometerAltitudeMeters: Double? = null
    private var lastBarometerTimestampMs: Long = 0L

    private var voiceEngine: tw.navihud.engine.AmapVoiceEngine? = null
    private var cameraTrafficLightRecognizer: tw.navihud.engine.CameraTrafficLightRecognizer? = null
    private var greenLightVoiceJob: Job? = null

    @Volatile
    private var lastGpsFixElapsedMs: Long = 0L
    private var lastValidBearing: Float = 0f
    private var isSensorsRegistered: Boolean = false

    override fun onCreate() {
        super.onCreate()
        HudStateRepository.initialize(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        linearAccelSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        pressureSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_PRESSURE)
        voiceEngine = tw.navihud.engine.AmapVoiceEngine(this)
        cameraTrafficLightRecognizer = tw.navihud.engine.CameraTrafficLightRecognizer(this) { visionResult ->
            HudStateRepository.onCameraTrafficLightVisionResult(visionResult)
        }
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SHUTDOWN_APP -> {
                performFullCleanupAndExitApp()
                return START_NOT_STICKY
            }
        }

        startForegroundWithLocationType()

        if (Settings.canDrawOverlays(this)) {
            attachOverlayViewsIfNeeded()
        }

        startLocationUpdates1Hz()
        registerInertialAndBarometerSensors()
        startGpsTunnelWatchdog()
        observeHudState()

        HudStateRepository.setOverlayRunning(true)
        return START_STICKY
    }

    private fun performFullCleanupAndExitApp() {
        cameraTrafficLightRecognizer?.stop()
        HudStateRepository.setCameraVisionActive(false)
        voiceEngine?.shutdown()
        HudStateRepository.requestFullAppShutdown()
        stopSelf()
    }

    private fun startForegroundWithLocationType() {
        val notification = buildForegroundNotification()
        val hasLocationPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED || ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        val hasCameraPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        val wantsCamera = HudStateRepository.uiState.value.isCameraTrafficLightEnabled && hasCameraPerm

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (!hasLocationPerm) {
                // Android 14+ 未授予定位權限時不可宣告 FOREGROUND_SERVICE_TYPE_LOCATION，避免 SecurityException 崩潰
                runCatching { startForeground(NOTIFICATION_ID, notification) }
                return
            }
            val fgsTypes = if (wantsCamera) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }
            runCatching {
                startForeground(NOTIFICATION_ID, notification, fgsTypes)
            }.onFailure {
                runCatching {
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
                }
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && hasLocationPerm) {
            runCatching {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                )
            }
        } else {
            runCatching { startForeground(NOTIFICATION_ID, notification) }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachOverlayViewsIfNeeded() {
        if (hudBinding?.root?.isAttachedToWindow == true &&
            junctionViewBinding?.root?.isAttachedToWindow == true &&
            speedPodBinding?.root?.isAttachedToWindow == true &&
            miniControlBinding?.root?.isAttachedToWindow == true
        ) {
            return
        }

        removeOverlayViewsSafely()

        val inflater = LayoutInflater.from(this)
        val displayMetrics = resources.displayMetrics
        val horizontalMarginPx = dpToPx(10)
        val panelWidth = displayMetrics.widthPixels - (horizontalMarginPx * 2)
        val initialAlpha = HudStateRepository.uiState.value.overlayAlpha.coerceIn(0.30f, 1.00f)
        val initialSafeAlpha = HudStateRepository.uiState.value.passthroughSafeAlpha.coerceIn(0.30f, 0.78f)
        lastAppliedAlpha = initialAlpha

        val mainAndJvFlags = if (initialAlpha > 0.78f) {
            // 突破 Android 12+ / Samsung 對 FLAG_NOT_TOUCHABLE 強制半透明限制，達成真正 100% 實心不透明
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        }

        // 系統狀態列安全邊距 (Safe Area)，避免頂部卡片遮擋或緊貼系統時間／訊號列
        val statusBarResId = resources.getIdentifier("status_bar_height", "dimen", "android")
        val statusBarHeight = if (statusBarResId > 0) resources.getDimensionPixelSize(statusBarResId) else dpToPx(28)
        val safeTopY = statusBarHeight + dpToPx(8)

        // 1. 頂部主導航卡片 (Main Turn Card)
        val mainBinding = OverlayHudBinding.inflate(inflater)
        val mainParams = WindowManager.LayoutParams(
            panelWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            mainAndJvFlags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = safeTopY
            alpha = initialAlpha
        }

        // 2. 條件式彈出「路口放大視窗」(Junction View, 嚴格控制於螢幕上半部 0%..48% 視域)
        val jvBinding = OverlayJunctionViewBinding.inflate(inflater)
        val jvHeightPx = (displayMetrics.heightPixels * 0.23f).roundToInt().coerceIn(dpToPx(170), dpToPx(205))
        val jvParams = WindowManager.LayoutParams(
            panelWidth,
            jvHeightPx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            mainAndJvFlags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = mainParams.y + dpToPx(116)
            alpha = initialAlpha
        }
        jvBinding.root.visibility = View.GONE

        // 3. 路口放大圖正下方的獨立深紅科技執法橫幅 ＋ 無放大圖時的單一主車速圓環
        val podBinding = OverlaySpeedPodBinding.inflate(inflater)
        val podParams = WindowManager.LayoutParams(
            panelWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = mainParams.y + dpToPx(124)
            alpha = initialSafeAlpha
        }

        // 動態追蹤主卡片高度，即時對齊 JunctionView 與獨立警示橫幅垂直位置
        mainBinding.root.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val cardHeight = v.height
            if (cardHeight > 0) {
                val targetJvY = mainParams.y + cardHeight + dpToPx(6)
                if (jvBinding.root.isAttachedToWindow && abs(jvParams.y - targetJvY) > 2) {
                    jvParams.y = targetJvY
                    runCatching { windowManager.updateViewLayout(jvBinding.root, jvParams) }
                }

                val isJvVisibleNow = jvBinding.root.visibility == View.VISIBLE
                val targetPodY = when {
                    isJvVisibleNow -> targetJvY + jvParams.height + dpToPx(8)
                    mainBinding.root.visibility == View.VISIBLE -> mainParams.y + cardHeight + dpToPx(8)
                    else -> mainParams.y + dpToPx(44)
                }
                if (podBinding.root.isAttachedToWindow && abs(podParams.y - targetPodY) > 2) {
                    podParams.y = targetPodY
                    runCatching { windowManager.updateViewLayout(podBinding.root, podParams) }
                }
            }
        }

        // 4. 道路導航線前方半透明懸浮紅綠燈標記 (永遠維持 <= 78% 觸控穿透)
        val tlPinBinding = tw.navihud.databinding.OverlayTrafficLightPinBinding.inflate(inflater)
        val tlPinParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = (displayMetrics.heightPixels * 0.50f).roundToInt()
            alpha = HudStateRepository.uiState.value.passthroughSafeAlpha
        }
        tlPinBinding.root.visibility = View.GONE

        // 5. 右上角獨立可觸控微型控制列 (Touchable Mini Control Bar)
        val controlBinding = OverlayMiniControlBinding.inflate(inflater)
        val controlParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dpToPx(14)
            y = mainParams.y + dpToPx(6)
        }

        setupMiniControlInteractions(
            controlBinding = controlBinding,
            mainBinding = mainBinding,
            jvBinding = jvBinding,
            podBinding = podBinding,
            mainParams = mainParams,
            jvParams = jvParams,
            podParams = podParams,
            controlParams = controlParams
        )

        runCatching {
            windowManager.addView(mainBinding.root, mainParams)
            windowManager.addView(jvBinding.root, jvParams)
            windowManager.addView(podBinding.root, podParams)
            windowManager.addView(tlPinBinding.root, tlPinParams)
            windowManager.addView(controlBinding.root, controlParams)
            hudBinding = mainBinding
            junctionViewBinding = jvBinding
            speedPodBinding = podBinding
            trafficLightPinBinding = tlPinBinding
            miniControlBinding = controlBinding
            hudLayoutParams = mainParams
            junctionViewLayoutParams = jvParams
            speedPodLayoutParams = podParams
            trafficLightPinLayoutParams = tlPinParams
            miniControlLayoutParams = controlParams
        }
    }

    private fun removeOverlayViewsSafely() {
        hudBinding?.root?.let { view -> runCatching { windowManager.removeViewImmediate(view) } }
        junctionViewBinding?.root?.let { view -> runCatching { windowManager.removeViewImmediate(view) } }
        speedPodBinding?.root?.let { view -> runCatching { windowManager.removeViewImmediate(view) } }
        trafficLightPinBinding?.root?.let { view -> runCatching { windowManager.removeViewImmediate(view) } }
        miniControlBinding?.root?.let { view -> runCatching { windowManager.removeViewImmediate(view) } }
        hudBinding = null
        junctionViewBinding = null
        speedPodBinding = null
        trafficLightPinBinding = null
        miniControlBinding = null
        hudLayoutParams = null
        junctionViewLayoutParams = null
        speedPodLayoutParams = null
        trafficLightPinLayoutParams = null
        miniControlLayoutParams = null
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupMiniControlInteractions(
        controlBinding: OverlayMiniControlBinding,
        mainBinding: OverlayHudBinding,
        jvBinding: OverlayJunctionViewBinding,
        podBinding: OverlaySpeedPodBinding,
        mainParams: WindowManager.LayoutParams,
        jvParams: WindowManager.LayoutParams,
        podParams: WindowManager.LayoutParams,
        controlParams: WindowManager.LayoutParams
    ) {
        var initialMainY = 0
        var initialControlY = 0
        var initialTouchY = 0f

        controlBinding.btnDragHandle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialMainY = mainParams.y
                    initialControlY = controlParams.y
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val deltaY = (event.rawY - initialTouchY).roundToInt()
                    val newMainY = (initialMainY + deltaY).coerceAtLeast(0)
                    mainParams.y = newMainY
                    controlParams.y = (initialControlY + deltaY).coerceAtLeast(0)
                    val cardH = if (mainBinding.root.visibility == View.VISIBLE && mainBinding.root.height > 0) {
                        mainBinding.root.height
                    } else {
                        dpToPx(36)
                    }
                    jvParams.y = newMainY + cardH + dpToPx(6)
                    podParams.y = newMainY + cardH + dpToPx(12)
                    runCatching {
                        if (mainBinding.root.isAttachedToWindow) windowManager.updateViewLayout(mainBinding.root, mainParams)
                        if (jvBinding.root.isAttachedToWindow) windowManager.updateViewLayout(jvBinding.root, jvParams)
                        if (podBinding.root.isAttachedToWindow) windowManager.updateViewLayout(podBinding.root, podParams)
                        windowManager.updateViewLayout(controlBinding.root, controlParams)
                    }
                    true
                }
                else -> false
            }
        }

        val applyMiniControlExpandedUi: (Boolean) -> Unit = { expanded ->
            isMiniControlExpanded = expanded
            controlBinding.layoutMiniControlExpandable.visibility = if (expanded) View.VISIBLE else View.GONE
            controlBinding.btnToggleControlMenu.text = if (expanded) "▶" else "⚙"
            controlBinding.btnToggleControlMenu.setTextColor(
                if (expanded) Color.parseColor("#FF38BDF8") else Color.WHITE
            )
            runCatching {
                if (controlBinding.root.isAttachedToWindow) {
                    windowManager.updateViewLayout(controlBinding.root, controlParams)
                }
            }
        }
        applyMiniControlExpandedUi(isMiniControlExpanded)

        controlBinding.btnToggleControlMenu.setOnClickListener {
            applyMiniControlExpandedUi(!isMiniControlExpanded)
        }

        controlBinding.btnCalibrateGreenLight.setOnClickListener {
            val road = HudStateRepository.calibrateTrafficLightGreenNow()
            android.widget.Toast.makeText(
                this,
                "已校準「$road」剛轉綠燈，下次經過將自動套用週期",
                android.widget.Toast.LENGTH_SHORT
            ).show()
            applyMiniControlExpandedUi(false)
        }

        controlBinding.btnCycleCrossMode.setOnClickListener {
            val next = HudStateRepository.cycleCrossViewMode()
            android.widget.Toast.makeText(
                this,
                "已切換高德路口模式：${next.displayLabel}（長按開啟全螢幕 AR/HUD）",
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }

        controlBinding.btnCycleCrossMode.setOnLongClickListener {
            applyMiniControlExpandedUi(false)
            val intent = Intent(this, tw.navihud.ui.AmapModeActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { startActivity(intent) }
            true
        }

        controlBinding.btnToggleMirrorHud.setOnClickListener {
            HudStateRepository.toggleHudMirrorMode()
            applyMiniControlExpandedUi(false)
        }

        controlBinding.btnToggleCollapse.setOnClickListener {
            HudStateRepository.toggleOverlayCollapsed()
            if (!HudStateRepository.uiState.value.isCollapsed) {
                applyMiniControlExpandedUi(false)
            } else {
                applyMiniControlExpandedUi(true)
            }
        }

        controlBinding.btnCloseOverlayAndExit.setOnClickListener {
            performFullCleanupAndExitApp()
        }
    }

    private fun observeHudState() {
        if (stateObserverJob == null) {
            stateObserverJob = serviceScope.launch {
                HudStateRepository.uiState.collectLatest { state ->
                    renderHudState(state)
                }
            }
        }
        if (greenLightVoiceJob == null) {
            greenLightVoiceJob = serviceScope.launch {
                HudStateRepository.greenLightVoiceEvents.collect { phrase ->
                    if (HudStateRepository.uiState.value.isTtsVoiceTakeoverEnabled) {
                        voiceEngine?.speakImmediate(phrase, flushQueue = true)
                    }
                }
            }
        }
    }

    private fun renderHudState(state: HudUiState) {
        val mainBinding = hudBinding ?: return
        val jvBinding = junctionViewBinding ?: return
        val podBinding = speedPodBinding ?: return
        val control = miniControlBinding ?: return

        control.btnCycleCrossMode.text = when (state.crossViewMode) {
            tw.navihud.data.model.CrossViewMode.NONE -> "看板"
            tw.navihud.data.model.CrossViewMode.VECTOR_MODEL -> "矢量"
            tw.navihud.data.model.CrossViewMode.LANE_3D -> "3D"
            tw.navihud.data.model.CrossViewMode.HUD -> "HUD"
            tw.navihud.data.model.CrossViewMode.AR -> "AR"
        }

        // 1. 動態更新各層懸浮窗不透明度：主卡片與路口放大圖支援 30%~100%（>78% 自動移除 FLAG_NOT_TOUCHABLE 達成真正 100% 實心）
        val targetAlpha = state.overlayAlpha.coerceIn(0.30f, 1.00f)
        val safeAlpha = state.passthroughSafeAlpha.coerceIn(0.30f, 0.78f)
        val mParams = hudLayoutParams
        val jParams = junctionViewLayoutParams
        val pParams = speedPodLayoutParams
        val tlParams = trafficLightPinLayoutParams
        if (mParams != null && pParams != null && jParams != null && abs(targetAlpha - lastAppliedAlpha) >= 0.005f) {
            lastAppliedAlpha = targetAlpha
            val solidFlags = if (targetAlpha > 0.78f) {
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            } else {
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            }
            mParams.alpha = targetAlpha
            mParams.flags = solidFlags
            jParams.alpha = targetAlpha
            jParams.flags = solidFlags
            pParams.alpha = safeAlpha
            tlParams?.alpha = safeAlpha
            runCatching {
                if (mainBinding.root.isAttachedToWindow) windowManager.updateViewLayout(mainBinding.root, mParams)
                if (jvBinding.root.isAttachedToWindow) windowManager.updateViewLayout(jvBinding.root, jParams)
                if (podBinding.root.isAttachedToWindow) windowManager.updateViewLayout(podBinding.root, pParams)
                trafficLightPinBinding?.root?.let { tlRoot ->
                    if (tlRoot.isAttachedToWindow && tlParams != null) {
                        windowManager.updateViewLayout(tlRoot, tlParams)
                    }
                }
            }
        }

        // 2. 處理收合狀態與 v5.4.0 智慧巡航／導航雙模式
        val isNavigatingMode = state.isMapsActivelyNavigating ||
                state.navInstruction.distanceMeters > 0 ||
                state.junctionViewState.isVisible
        if (state.isCollapsed) {
            mainBinding.root.visibility = View.GONE
            jvBinding.root.visibility = View.GONE
            podBinding.root.visibility = View.GONE
            trafficLightPinBinding?.root?.visibility = View.GONE
            control.btnToggleCollapse.text = "展開"
            return
        } else {
            mainBinding.root.visibility = if (isNavigatingMode) View.VISIBLE else View.GONE
            podBinding.root.visibility = View.VISIBLE
            control.btnToggleCollapse.text = "收合"
        }

        // 3. 鏡像 HUD 模式（統一於視窗外層套用物理正確的垂直翻轉 scaleY = -1f，避免與 Canvas 雙重翻轉變成 180° 旋轉）
        if (state.isHudMirrorMode) {
            mainBinding.rootHudContainer.scaleY = -1f
            mainBinding.rootHudContainer.setBackgroundResource(R.drawable.bg_hud_panel_mirror)
            jvBinding.rootJunctionViewContainer.scaleY = -1f
            podBinding.rootSpeedPodContainer.scaleY = -1f
            trafficLightPinBinding?.rootTrafficLightPinContainer?.scaleY = -1f
            control.btnToggleMirrorHud.text = "正常"
            control.btnToggleMirrorHud.setTextColor(Color.parseColor("#FF00E5FF"))
        } else {
            mainBinding.rootHudContainer.scaleY = 1f
            mainBinding.rootHudContainer.setBackgroundResource(R.drawable.bg_amap_top_card)
            jvBinding.rootJunctionViewContainer.scaleY = 1f
            podBinding.rootSpeedPodContainer.scaleY = 1f
            trafficLightPinBinding?.rootTrafficLightPinContainer?.scaleY = 1f
            control.btnToggleMirrorHud.text = "鏡像"
            control.btnToggleMirrorHud.setTextColor(Color.WHITE)
        }

        // 4. 渲染頂部主導航卡片（僅導航模式渲染）
        if (isNavigatingMode) {
            renderTopTurnCard(mainBinding, state)
        }

        // 5. 條件式渲染「路口放大視窗 (Junction View)」(僅導航模式展開)
        val jv = state.junctionViewState
        val isJvShowing = isNavigatingMode && jv.isVisible && state.isJunctionViewEnabled && state.crossViewMode != tw.navihud.data.model.CrossViewMode.NONE
        if (isJvShowing) {
            jvBinding.root.visibility = View.VISIBLE
            jvBinding.junctionViewCanvas.updateState(
                jv.copy(
                    currentSpeedKmh = state.gpsSpeedKmh,
                    speedLimitKmh = state.effectiveSpeedLimitKmh
                )
            )
        } else {
            jvBinding.root.visibility = View.GONE
        }

        // 動態位置對齊：巡航模式靠頂部 Safe Area；導航模式依序位於放大圖或主卡片正下方，徹底杜絕重疊！
        if (mParams != null && jParams != null && pParams != null && podBinding.root.isAttachedToWindow) {
            val cardH = if (mainBinding.root.height > 0) mainBinding.root.height else dpToPx(110)
            val desiredPodY = when {
                !isNavigatingMode -> mParams.y
                isJvShowing -> jParams.y + jParams.height + dpToPx(8)
                else -> mParams.y + cardH + dpToPx(8)
            }
            if (abs(pParams.y - desiredPodY) > 2) {
                pParams.y = desiredPodY
                runCatching { windowManager.updateViewLayout(podBinding.root, pParams) }
            }
        }

        // 6. 渲染路口放大圖正下方的獨立深紅科技執法橫幅（巡航或無放大圖時顯示單一主車速圓環）
        renderSpeedAndCameraPod(podBinding, state, isJvShowing)

        // 7. 渲染道路導航線前方半透明懸浮紅綠燈定位標記 (若路口放大圖已展開則隱藏此標記避免重複)
        renderRoadHorizonTrafficLightPin(state)

        // 8. 方案 1：後鏡頭紅綠燈即時辨識溫控與焦段管理 (0.6x 超廣角 / 1.0x 主鏡頭)
        syncCameraVisionState(state)

        // 9. 重度高德語音接管引擎 (Taiwan zh-TW TTS + 紅燈剩 5 秒準備起步 + 3-2-1 語音倒數)
        voiceEngine?.setEnabled(state.isTtsVoiceTakeoverEnabled)
        voiceEngine?.processHudState(state)
    }

    private fun syncCameraVisionState(state: HudUiState) {
        val recognizer = cameraTrafficLightRecognizer ?: return
        val hasCameraPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

        val isApproachingIntersection = state.gpsSpeedKmh <= 28 ||
                (state.trafficLightCountdown.isActive && state.trafficLightCountdown.distanceToLightMeters in 1..220) ||
                (!state.navInstruction.isExitOrHighway && state.navInstruction.distanceMeters in 1..220)

        val shouldRun = state.isCameraTrafficLightEnabled &&
                !state.isCollapsed &&
                hasCameraPerm &&
                isApproachingIntersection

        if (shouldRun) {
            if (!recognizer.isRunning()) {
                startForegroundWithLocationType()
                recognizer.start(state.cameraLensMode)
                HudStateRepository.setCameraVisionActive(true)
            } else {
                // 允許執行期間動態切換 0.6x / 1.0x 焦段
                recognizer.start(state.cameraLensMode)
            }
        } else if (recognizer.isRunning()) {
            recognizer.stop()
            HudStateRepository.setCameraVisionActive(false)
        }
    }

    private fun renderRoadHorizonTrafficLightPin(state: HudUiState) {
        val pin = trafficLightPinBinding ?: return
        val tl = state.trafficLightCountdown
        val isJunctionVisible = state.junctionViewState.isVisible && state.isJunctionViewEnabled

        if (state.isHeavyAmapMode && !isJunctionVisible && tl.isActive) {
            pin.root.visibility = View.VISIBLE
            val (emoji, colorHex, phaseLabel) = when (tl.currentPhase) {
                tw.navihud.data.model.TrafficLightPhase.RED -> Triple("🔴", "#FFFF5252", "紅燈")
                tw.navihud.data.model.TrafficLightPhase.GREEN -> Triple("🟢", "#FF4ADE80", "綠燈")
                tw.navihud.data.model.TrafficLightPhase.YELLOW -> Triple("🟡", "#FFFFCA28", "黃燈")
                tw.navihud.data.model.TrafficLightPhase.NONE -> Triple("🚦", "#FF38BDF8", "前方號誌")
            }
            pin.tvMapPinLightTimer.text = if (tl.hasReliableCountdown && tl.remainingSeconds > 0) {
                "$emoji ${tl.remainingSeconds}s"
            } else {
                "$emoji $phaseLabel"
            }
            pin.tvMapPinLightTimer.setTextColor(Color.parseColor(colorHex))
            val road = tl.intersectionName.ifBlank { state.navInstruction.roadDestination.ifBlank { "前方號誌路口" } }
            val dist = if (tl.distanceToLightMeters > 0) "${tl.distanceToLightMeters}m" else ""
            pin.tvMapPinIntersectionName.text = if (dist.isNotBlank()) "$road • $dist" else road
            pin.tvMapPinRefBadge.text = tl.sourceLabel.ifBlank { "OSM真實號誌" }
        } else {
            pin.root.visibility = View.GONE
        }
    }

    private fun renderTopTurnCard(binding: OverlayHudBinding, state: HudUiState) {
        val nav = state.navInstruction

        binding.ivManeuverVectorArrow.setImageResource(getManeuverVectorDrawable(nav.primaryDirection))
        if (nav.isExitOrHighway) {
            binding.layoutManeuverBadgeBox.setBackgroundResource(R.drawable.bg_amap_exit_badge)
            binding.tvExitBadgeLabel.visibility = View.VISIBLE
        } else {
            binding.layoutManeuverBadgeBox.setBackgroundResource(R.drawable.bg_amap_normal_maneuver)
            binding.tvExitBadgeLabel.visibility = View.GONE
        }

        val hasDistance = nav.distanceMeters > 0 && nav.distanceNumberText.isNotBlank()
        if (hasDistance) {
            binding.layoutDistanceRow.visibility = View.VISIBLE
            binding.tvDistanceNumber.text = nav.distanceNumberText
            binding.tvDistanceUnit.text = nav.distanceUnitText
            binding.tvCruiseSecondaryHint.visibility = View.GONE

            val tierColor = when (nav.colorTier) {
                DistanceColorTier.CALM_BLUE -> Color.parseColor("#FF29B6F6")
                DistanceColorTier.AMBER_YELLOW -> Color.parseColor("#FFFFCA28")
                DistanceColorTier.ALERT_RED -> Color.parseColor("#FFFF1744")
            }
            binding.tvDistanceNumber.setTextColor(
                if (nav.colorTier == DistanceColorTier.ALERT_RED) tierColor else Color.WHITE
            )

            if (nav.secondaryDirection != null) {
                binding.tvSecondaryPill.text = "接著 ${getSmallArrowSymbol(nav.secondaryDirection)}"
                binding.tvSecondaryPill.visibility = View.VISIBLE
            } else {
                binding.tvSecondaryPill.visibility = View.GONE
            }

            binding.flDistanceProgressTrack.visibility = View.VISIBLE
            binding.viewDistanceProgressFill.setBackgroundColor(tierColor)
            binding.flDistanceProgressTrack.post {
                val trackW = binding.flDistanceProgressTrack.width
                if (trackW > 0) {
                    val lp = binding.viewDistanceProgressFill.layoutParams
                    lp.width = (trackW * nav.progressRatio).roundToInt().coerceAtLeast(dpToPx(16))
                    binding.viewDistanceProgressFill.layoutParams = lp
                }
            }
        } else {
            binding.layoutDistanceRow.visibility = View.GONE
            binding.flDistanceProgressTrack.visibility = View.GONE

            if (nav.secondaryDirection != null) {
                binding.tvCruiseSecondaryHint.text = "接著 ${getSmallArrowSymbol(nav.secondaryDirection)}"
                binding.tvCruiseSecondaryHint.visibility = View.VISIBLE
            } else {
                binding.tvCruiseSecondaryHint.visibility = View.GONE
            }
        }

        binding.tvRoadNameSingleLine.text = buildPrefixDimmedRoadName(
            prefix = nav.roadPrefix,
            destination = nav.roadDestination
        )

        // 將車道引導列統一整合至頂部深色導航卡片下半層（對齊模擬圖，下方 3D 匝道視窗保持乾淨純粹）
        val laneGuidance = state.laneAndJunctionGuidance
        if (laneGuidance.isActive && laneGuidance.lanes.isNotEmpty()) {
            binding.containerZeroTextLaneStrip.visibility = View.VISIBLE
            populateZeroTextLaneStrip(binding.containerZeroTextLaneStrip, laneGuidance.lanes)
        } else {
            binding.containerZeroTextLaneStrip.visibility = View.GONE
        }

        val trip = state.tripSummary
        binding.tvBottomTripBar.text = if (trip.isServiceEnabled) {
            "剩餘 ${trip.remainingDurationText} • ${trip.remainingDistanceText} • ${trip.etaText} 抵達"
        } else {
            "剩餘 -- 分鐘 • -- 公里 • --:-- 抵達"
        }
    }

    private fun populateZeroTextLaneStrip(
        container: LinearLayout,
        lanes: List<tw.navihud.data.model.LaneArrowItem>
    ) {
        container.removeAllViews()
        for ((index, lane) in lanes.withIndex()) {
            val arrowView = ImageView(this).apply {
                setImageResource(getLaneArrowDrawable(lane.arrowSymbol))
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dpToPx(4), dpToPx(5), dpToPx(4), dpToPx(5))
                if (lane.isRecommended) {
                    setColorFilter(Color.WHITE)
                    alpha = 1.0f
                } else {
                    setColorFilter(Color.parseColor("#FF64748B"))
                    alpha = 0.35f
                }
            }

            container.addView(arrowView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))

            if (index < lanes.lastIndex) {
                val divider = View(this).apply { setBackgroundColor(Color.parseColor("#FF334155")) }
                container.addView(
                    divider,
                    LinearLayout.LayoutParams(dpToPx(1), dpToPx(22)).apply { gravity = Gravity.CENTER_VERTICAL }
                )
            }
        }
    }

    private fun renderSpeedAndCameraPod(pod: OverlaySpeedPodBinding, state: HudUiState, isJvShowing: Boolean) {
        // 單一主車速原則：放大圖展開時由放大圖左上角圓環顯示，此處自動隱藏，絕不出現重複車速
        if (isJvShowing) {
            pod.layoutCompactSpeedCircle.visibility = View.GONE
        } else {
            pod.layoutCompactSpeedCircle.visibility = View.VISIBLE
            if (state.isOverspeed) {
                pod.layoutCompactSpeedCircle.setBackgroundResource(R.drawable.bg_amap_speed_pod_overspeed)
                pod.tvPodGpsSpeed.setTextColor(Color.parseColor("#FFFF1744"))
            } else {
                pod.layoutCompactSpeedCircle.setBackgroundResource(R.drawable.bg_amap_speed_pod_normal)
                pod.tvPodGpsSpeed.setTextColor(Color.WHITE)
            }
            pod.tvPodGpsSpeed.text = state.gpsSpeedKmh.toString()
            pod.tvPodSpeedSub.text = "km/h"
        }

        pod.tvPodNoGpsDrBadge.visibility = if (state.deadReckoningStatus.showNoGpsBadge) View.VISIBLE else View.GONE

        val interval = state.intervalZoneStatus
        val alert = state.activeAlert
        val isRampContext = state.navInstruction.isExitOrHighway || state.junctionViewState.junctionName.contains("匝道")

        when {
            interval.state == IntervalZoneState.IN_ZONE -> {
                pod.layoutCameraAlertBanner.visibility = View.VISIBLE
                val distText = String.format(Locale.TAIWAN, "%.1fkm", interval.remainingDistanceMeters / 1000.0)
                pod.tvBannerAlertPrimary.text = "區間測速 $distText"
                pod.tvBannerAlertDetail.text = String.format(
                    Locale.TAIWAN,
                    "均速 %d 建議≤%d / 區間限速 %d",
                    interval.currentAverageSpeedKmh.roundToInt(),
                    interval.recommendedSafeSpeedKmh.roundToInt(),
                    state.effectiveSpeedLimitKmh
                )
            }
            alert != null -> {
                pod.layoutCameraAlertBanner.visibility = View.VISIBLE
                val distText = "${alert.distanceMeters.roundToInt()}m"
                val limitPrefix = when {
                    alert.cameraType == CameraType.TUNNEL -> "隧道限速"
                    isRampContext -> "匝道限速"
                    else -> "限速"
                }
                when (alert.cameraType) {
                    CameraType.TECH_ENFORCEMENT -> {
                        val firstTag = alert.violationTags.firstOrNull { it != "超速取締" } ?: "違規取締"
                        pod.tvBannerAlertPrimary.text = "科技執法 $distText"
                        pod.tvBannerAlertDetail.text = "$firstTag / $limitPrefix ${state.effectiveSpeedLimitKmh}"
                    }
                    CameraType.INTERVAL -> {
                        pod.tvBannerAlertPrimary.text = "區間測速 $distText"
                        pod.tvBannerAlertDetail.text = "進入區間測速 / 區間限速 ${state.effectiveSpeedLimitKmh}"
                    }
                    CameraType.TUNNEL -> {
                        pod.tvBannerAlertPrimary.text = "隧道測速 $distText"
                        pod.tvBannerAlertDetail.text = "隧道內測速 / $limitPrefix ${state.effectiveSpeedLimitKmh}"
                    }
                    CameraType.FIXED -> {
                        pod.tvBannerAlertPrimary.text = "固定測速 $distText"
                        pod.tvBannerAlertDetail.text = "前方測速照相 / $limitPrefix ${state.effectiveSpeedLimitKmh}"
                    }
                }
            }
            else -> {
                pod.layoutCameraAlertBanner.visibility = View.GONE
            }
        }
    }

    private fun buildPrefixDimmedRoadName(prefix: String, destination: String): CharSequence {
        if (prefix.isBlank()) return destination
        val full = "$prefix $destination"
        val spannable = SpannableString(full)
        spannable.setSpan(
            ForegroundColorSpan(Color.parseColor("#FF94A3B8")),
            0,
            prefix.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        return spannable
    }

    private fun getManeuverVectorDrawable(direction: ManeuverDirection): Int {
        return when (direction) {
            ManeuverDirection.TURN_LEFT, ManeuverDirection.SHARP_LEFT -> R.drawable.ic_maneuver_left
            ManeuverDirection.TURN_RIGHT, ManeuverDirection.SHARP_RIGHT -> R.drawable.ic_maneuver_right
            ManeuverDirection.SLIGHT_LEFT, ManeuverDirection.EXIT_LEFT, ManeuverDirection.MERGE_LEFT -> R.drawable.ic_maneuver_slight_left
            ManeuverDirection.SLIGHT_RIGHT, ManeuverDirection.EXIT_RIGHT, ManeuverDirection.MERGE_RIGHT -> R.drawable.ic_maneuver_slight_right
            ManeuverDirection.U_TURN -> R.drawable.ic_maneuver_uturn
            ManeuverDirection.STRAIGHT, ManeuverDirection.UNKNOWN -> R.drawable.ic_maneuver_straight
        }
    }

    private fun getLaneArrowDrawable(arrowSymbol: String): Int {
        return when {
            arrowSymbol.contains("↶") -> R.drawable.ic_maneuver_uturn
            arrowSymbol.contains("⇖") || arrowSymbol.contains("↖") -> R.drawable.ic_maneuver_slight_left
            arrowSymbol.contains("⇗") || arrowSymbol.contains("↗") -> R.drawable.ic_maneuver_slight_right
            arrowSymbol.contains("↰") -> R.drawable.ic_maneuver_left
            arrowSymbol.contains("↱") -> R.drawable.ic_maneuver_right
            else -> R.drawable.ic_maneuver_straight
        }
    }

    private fun getSmallArrowSymbol(direction: ManeuverDirection): String {
        return when (direction) {
            ManeuverDirection.TURN_LEFT, ManeuverDirection.SHARP_LEFT -> "↰"
            ManeuverDirection.TURN_RIGHT, ManeuverDirection.SHARP_RIGHT -> "↱"
            ManeuverDirection.SLIGHT_LEFT, ManeuverDirection.EXIT_LEFT -> "↖"
            ManeuverDirection.SLIGHT_RIGHT, ManeuverDirection.EXIT_RIGHT -> "↗"
            ManeuverDirection.U_TURN -> "↶"
            else -> "↑"
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates1Hz() {
        val hasFine = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasFine) return
        if (locationCallback != null) return

        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L)
            .setMinUpdateIntervalMillis(1000L)
            .setWaitForAccurateLocation(false)
            .build()

        val callback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val location = result.lastLocation ?: return
                lastGpsFixElapsedMs = System.currentTimeMillis()
                val speedMps = if (location.hasSpeed()) location.speed else 0f
                // 停車等紅燈時保留最後有效航向，避免重設為 0f (正北) 污染紅綠燈方向學習與 OSM 折線朝向！
                if (location.hasBearing() && speedMps >= 1.5f) {
                    lastValidBearing = location.bearing
                }
                HudStateRepository.onGpsLocationUpdate(
                    latitude = location.latitude,
                    longitude = location.longitude,
                    speedMps = speedMps,
                    bearing = lastValidBearing,
                    altitudeMeters = if (location.hasAltitude()) location.altitude else 0.0,
                    timestampMs = location.time
                )
            }
        }

        locationCallback = callback
        runCatching {
            fusedLocationClient.requestLocationUpdates(request, callback, Looper.getMainLooper())
        }
    }

    private fun registerInertialAndBarometerSensors() {
        if (isSensorsRegistered) return
        val sm = sensorManager ?: return
        linearAccelSensor?.let { sensor -> sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL) }
        pressureSensor?.let { sensor -> sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL) }
        isSensorsRegistered = true
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        val displayMetrics = resources.displayMetrics
        val horizontalMarginPx = dpToPx(10)
        val newPanelWidth = displayMetrics.widthPixels - (horizontalMarginPx * 2)
        val newJvHeight = (displayMetrics.heightPixels * 0.23f).roundToInt().coerceIn(dpToPx(160), dpToPx(205))
        hudLayoutParams?.let { mp ->
            mp.width = newPanelWidth
            hudBinding?.root?.takeIf { it.isAttachedToWindow }?.let {
                runCatching { windowManager.updateViewLayout(it, mp) }
            }
        }
        junctionViewLayoutParams?.let { jp ->
            jp.width = newPanelWidth
            jp.height = newJvHeight
            junctionViewBinding?.root?.takeIf { it.isAttachedToWindow }?.let {
                runCatching { windowManager.updateViewLayout(it, jp) }
            }
        }
        speedPodLayoutParams?.let { pp ->
            pp.width = newPanelWidth
            speedPodBinding?.root?.takeIf { it.isAttachedToWindow }?.let {
                runCatching { windowManager.updateViewLayout(it, pp) }
            }
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null) return
        when (event.sensor.type) {
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                val ax = event.values.getOrNull(0) ?: 0f
                val ay = event.values.getOrNull(1) ?: 0f
                val az = event.values.getOrNull(2) ?: 0f
                HudStateRepository.onLinearAccelerationSensorChanged(ax, ay, az)
            }
            Sensor.TYPE_PRESSURE -> {
                val pressureHpa = event.values.getOrNull(0) ?: return
                val altitudeM = SensorManager.getAltitude(
                    SensorManager.PRESSURE_STANDARD_ATMOSPHERE,
                    pressureHpa
                ).toDouble()
                val nowMs = System.currentTimeMillis()
                val prevAlt = lastBarometerAltitudeMeters
                if (prevAlt != null && nowMs - lastBarometerTimestampMs >= 500L) {
                    val dtSec = ((nowMs - lastBarometerTimestampMs) / 1000.0).coerceIn(0.5, 5.0)
                    val rateMps = (altitudeM - prevAlt) / dtSec
                    HudStateRepository.onBarometerAltitudeRateUpdated(rateMps)
                    lastBarometerAltitudeMeters = altitudeM
                    lastBarometerTimestampMs = nowMs
                } else if (prevAlt == null) {
                    lastBarometerAltitudeMeters = altitudeM
                    lastBarometerTimestampMs = nowMs
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun startGpsTunnelWatchdog() {
        if (gpsWatchdogJob != null) return
        gpsWatchdogJob = serviceScope.launch {
            while (isActive) {
                delay(1000L)
                val lastFix = lastGpsFixElapsedMs
                if (lastFix > 0L) {
                    val elapsedSinceFixSec = (System.currentTimeMillis() - lastFix) / 1000.0
                    if (elapsedSinceFixSec >= 1.2) {
                        HudStateRepository.onGpsWatchdogTickWithoutSignal(1.0)
                    }
                }
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "NaviHUD TW 導航輔助懸浮窗服務",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "維持 1Hz GPS Geohash 測速預警與高德式路口放大視窗運作"
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }

    private fun buildForegroundNotification(): Notification {
        val openActivityIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val shutdownIntent = Intent(this, HudOverlayService::class.java).apply {
            action = ACTION_SHUTDOWN_APP
        }
        val shutdownPendingIntent = PendingIntent.getService(
            this,
            1,
            shutdownIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("NaviHUD TW 路口放大 HUD 執行中")
            .setContentText("Android 12+ 觸控穿透已啟用｜1Hz Geohash + OSM 路口拓撲待命")
            .setSmallIcon(android.R.drawable.ic_dialog_map)
            .setContentIntent(openActivityIntent)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "關閉並結束 App",
                shutdownPendingIntent
            )
            .setOngoing(true)
            .build()
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).roundToInt()
    }

    override fun onDestroy() {
        HudStateRepository.setOverlayRunning(false)
        stateObserverJob?.cancel()
        stateObserverJob = null
        greenLightVoiceJob?.cancel()
        greenLightVoiceJob = null
        gpsWatchdogJob?.cancel()
        gpsWatchdogJob = null

        cameraTrafficLightRecognizer?.stop()
        cameraTrafficLightRecognizer = null
        HudStateRepository.setCameraVisionActive(false)

        locationCallback?.let { fusedLocationClient.removeLocationUpdates(it) }
        locationCallback = null

        runCatching { sensorManager?.unregisterListener(this) }

        voiceEngine?.shutdown()
        voiceEngine = null

        removeOverlayViewsSafely()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
