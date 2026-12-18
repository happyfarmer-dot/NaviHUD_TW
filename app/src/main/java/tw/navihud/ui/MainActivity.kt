package tw.navihud.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import tw.navihud.R
import tw.navihud.data.model.CameraType
import tw.navihud.data.model.DistanceColorTier
import tw.navihud.data.model.HudUiState
import tw.navihud.data.model.IntervalZoneState
import tw.navihud.data.model.ManeuverDirection
import tw.navihud.data.repository.HudStateRepository
import tw.navihud.databinding.ActivityMainBinding
import tw.navihud.databinding.OverlayHudBinding
import tw.navihud.databinding.OverlaySpeedPodBinding
import tw.navihud.service.HudOverlayService
import tw.navihud.service.MapsAccessibilityService
import tw.navihud.service.MapsNotificationListenerService
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 主設定與模擬測試控制台 (`MainActivity`)
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshPermissionStatusLights()
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshPermissionStatusLights()
        if (granted) {
            HudStateRepository.setCameraTrafficLightEnabled(true)
            binding.switchCameraTrafficLight.isChecked = true
            Toast.makeText(this, "相機已授權！後鏡頭紅綠燈辨識就緒", Toast.LENGTH_SHORT).show()
        } else {
            HudStateRepository.setCameraTrafficLightEnabled(false)
            binding.switchCameraTrafficLight.isChecked = false
            Toast.makeText(this, "未授權相機，將僅使用 OSM 號誌與週期學習", Toast.LENGTH_SHORT).show()
        }
    }

    private val csvFilePickerLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            importCsvFromUri(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HudStateRepository.initialize(this)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupPermissionButtons()
        setupOverlayControlButtons()
        setupDebugSimulatorButtons()
        setupSlidersAndDatabaseButtons()
        observeRepositoryState()
        observeShutdownEvent()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatusLights()
    }

    private fun setupPermissionButtons() {
        binding.btnOpenAppDetailsSettings.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")
            )
            runCatching { startActivity(intent) }
        }

        binding.btnGrantOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            runCatching { startActivity(intent) }
        }

        binding.btnGrantNotificationListener.setOnClickListener {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            runCatching { startActivity(intent) }
        }

        binding.btnGrantLocation.setOnClickListener {
            val perms = mutableListOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            locationPermissionLauncher.launch(perms.toTypedArray())
        }

        binding.btnGrantCamera.setOnClickListener {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }

        binding.btnGrantAccessibility.setOnClickListener {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            runCatching { startActivity(intent) }
        }
    }

    private fun setupOverlayControlButtons() {
        binding.btnToggleOverlayService.setOnClickListener {
            val currentlyRunning = HudStateRepository.uiState.value.isOverlayRunning
            if (currentlyRunning) {
                val stopIntent = Intent(this, HudOverlayService::class.java).apply {
                    action = HudOverlayService.ACTION_STOP
                }
                startService(stopIntent)
            } else {
                if (!Settings.canDrawOverlays(this)) {
                    Toast.makeText(
                        this,
                        "請先開啟「懸浮窗權限」以在 Google Maps 上層顯示 HUD（您仍可於下方監視器直接測試模擬情境）",
                        Toast.LENGTH_LONG
                    ).show()
                }
                val startIntent = Intent(this, HudOverlayService::class.java).apply {
                    action = HudOverlayService.ACTION_START
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(startIntent)
                } else {
                    startService(startIntent)
                }
            }
        }

        binding.btnToggleMirrorModeMain.setOnClickListener {
            HudStateRepository.toggleHudMirrorMode()
        }

        binding.btnExitAndCloseApp.setOnClickListener {
            performCompleteShutdownAndRemoveTask()
        }
    }

    private fun observeShutdownEvent() {
        lifecycleScope.launch {
            HudStateRepository.appShutdownEvents.collectLatest {
                stopService(Intent(this@MainActivity, HudOverlayService::class.java))
                finishAndRemoveTask()
            }
        }
    }

    private fun performCompleteShutdownAndRemoveTask() {
        HudStateRepository.cancelActiveSimulation()
        stopService(Intent(this, HudOverlayService::class.java))
        HudStateRepository.requestFullAppShutdown()
        finishAndRemoveTask()
    }

    private fun setupDebugSimulatorButtons() {
        binding.btnSimScenarioA.setOnClickListener {
            HudStateRepository.simulateScenarioA_ComplexHighwayNotification()
            Toast.makeText(this, "已啟動模擬 (a)：高架出口匝道 3D 放大視窗 + 翡翠綠出口方塊", Toast.LENGTH_SHORT).show()
        }

        binding.btnSimScenarioB.setOnClickListener {
            HudStateRepository.simulateScenarioB_IntervalSpeedZone75In60()
            Toast.makeText(this, "已啟動模擬 (b)：75 km/h 區間測速動態展開膠囊", Toast.LENGTH_SHORT).show()
        }

        binding.btnSimScenarioC.setOnClickListener {
            HudStateRepository.simulateScenarioC_TunnelDeadReckoning()
            Toast.makeText(this, "已啟動模擬 (c)：雪山隧道斷訊 >5s「無 GPS・推算中」", Toast.LENGTH_SHORT).show()
        }

        binding.btnSimScenarioD.setOnClickListener {
            HudStateRepository.simulateScenarioD_LaneBridgeJunctionAndTrafficLight()
            Toast.makeText(this, "已啟動模擬 (d)：台灣新生高架綠底看板 + 平面十字路口大彎箭頭放大圖", Toast.LENGTH_SHORT).show()
        }

        val selectMainMode: (tw.navihud.data.model.CrossViewMode) -> Unit = { mode ->
            HudStateRepository.setCrossViewMode(mode)
            if (!HudStateRepository.uiState.value.junctionViewState.isVisible && mode != tw.navihud.data.model.CrossViewMode.NONE) {
                HudStateRepository.applyInteractiveAmapDemoPreset("cross_left", 140)
            }
            binding.tvAmap5ModeLabel.text = "高德對標 5 模式（目前：${mode.displayLabel}）"
        }

        binding.btnMainModeNone.setOnClickListener { selectMainMode(tw.navihud.data.model.CrossViewMode.NONE) }
        binding.btnMainModeVector.setOnClickListener { selectMainMode(tw.navihud.data.model.CrossViewMode.VECTOR_MODEL) }
        binding.btnMainMode3d.setOnClickListener { selectMainMode(tw.navihud.data.model.CrossViewMode.LANE_3D) }
        binding.btnMainModeHud.setOnClickListener { selectMainMode(tw.navihud.data.model.CrossViewMode.HUD) }
        binding.btnMainModeAr.setOnClickListener { selectMainMode(tw.navihud.data.model.CrossViewMode.AR) }

        binding.btnMainToggleMinimal3d.setOnClickListener {
            val next = !HudStateRepository.uiState.value.isMinimal3dMode
            HudStateRepository.setMinimal3dMode(next)
            binding.btnMainToggleMinimal3d.text = if (next) "3D極簡:開" else "3D極簡:關"
        }

        binding.btnOpenFullScreenAmapModes.setOnClickListener {
            startActivity(Intent(this, AmapModeActivity::class.java))
        }
    }

    private fun setupSlidersAndDatabaseButtons() {
        val initialState = HudStateRepository.uiState.value

        binding.sliderOverlayOpacity.value = initialState.overlayOpacityPct.coerceIn(30, 100).toFloat()
        binding.sliderOverlayOpacity.addOnChangeListener { _, value, _ ->
            val opacityPct = value.roundToInt().coerceIn(30, 100)
            HudStateRepository.setOverlayOpacityPct(opacityPct)
        }

        binding.switchJunctionViewEnabled.isChecked = initialState.isJunctionViewEnabled
        binding.switchJunctionViewEnabled.setOnCheckedChangeListener { _, isChecked ->
            HudStateRepository.setJunctionViewEnabled(isChecked)
        }

        binding.switchOsmJunctionQuery.isChecked = initialState.isOsmJunctionQueryEnabled
        binding.switchOsmJunctionQuery.setOnCheckedChangeListener { _, isChecked ->
            HudStateRepository.setOsmJunctionQueryEnabled(isChecked)
        }

        binding.etGoogleMapsApiKey.setText(initialState.googleMapsApiKey)
        binding.btnSaveGoogleApiKey.setOnClickListener {
            val key = binding.etGoogleMapsApiKey.text?.toString()?.trim().orEmpty()
            HudStateRepository.setGoogleMapsApiKey(key)
            val msg = if (key.isNotBlank()) {
                "已儲存 Google Maps API Key！接近路口將自動啟用實景街景與官方速限"
            } else {
                "已清除 API Key，將使用 100% 免費 OSM 現地實景路網"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }

        binding.switchGoogleStreetView.isChecked = initialState.isGoogleStreetViewEnabled
        binding.switchGoogleStreetView.setOnCheckedChangeListener { _, isChecked ->
            HudStateRepository.setGoogleStreetViewEnabled(isChecked)
        }

        binding.switchHeavyAmapMode.isChecked = initialState.isHeavyAmapMode
        binding.switchHeavyAmapMode.setOnCheckedChangeListener { _, isChecked ->
            HudStateRepository.setHeavyAmapMode(isChecked)
        }

        binding.switchTtsVoiceTakeover.isChecked = initialState.isTtsVoiceTakeoverEnabled
        binding.switchTtsVoiceTakeover.setOnCheckedChangeListener { _, isChecked ->
            HudStateRepository.setTtsVoiceTakeoverEnabled(isChecked)
        }

        binding.switchCameraTrafficLight.isChecked = initialState.isCameraTrafficLightEnabled
        binding.switchCameraTrafficLight.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                val hasCam = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                if (hasCam) {
                    HudStateRepository.setCameraTrafficLightEnabled(true)
                } else {
                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                }
            } else {
                HudStateRepository.setCameraTrafficLightEnabled(false)
            }
        }

        updateCameraLensButtonsUi(initialState.cameraLensMode)
        binding.btnCameraLens06x.setOnClickListener {
            val mode = tw.navihud.data.model.CameraLensMode.ULTRA_WIDE_0_6X
            HudStateRepository.setCameraLensMode(mode)
            updateCameraLensButtonsUi(mode)
            Toast.makeText(this, "已切換後鏡頭為 0.6x 超廣角（適合高掛號誌／近停止線）", Toast.LENGTH_SHORT).show()
        }
        binding.btnCameraLens10x.setOnClickListener {
            val mode = tw.navihud.data.model.CameraLensMode.MAIN_WIDE_1_0X
            HudStateRepository.setCameraLensMode(mode)
            updateCameraLensButtonsUi(mode)
            Toast.makeText(this, "已切換後鏡頭為 1.0x 主鏡頭（適合遠距倒數數字辨識）", Toast.LENGTH_SHORT).show()
        }

        binding.sliderSpeedCompensation.value = initialState.speedometerCompensationPct.coerceIn(0, 12).toFloat()
        binding.sliderSpeedCompensation.addOnChangeListener { _, value, _ ->
            val pct = value.roundToInt()
            HudStateRepository.setSpeedometerCompensationPct(pct)
        }

        binding.sliderCameraAlertDistance.value = initialState.cameraAlertDistanceM.coerceIn(150, 500).toFloat()
        binding.tvCameraAlertDistanceLabel.text =
            "測速照相預警距離：${initialState.cameraAlertDistanceM} 公尺（每支僅提醒一次，通過即靜音）"
        binding.sliderCameraAlertDistance.addOnChangeListener { _, value, _ ->
            val distM = value.roundToInt().coerceIn(150, 500)
            HudStateRepository.setCameraAlertDistanceM(distM)
            binding.tvCameraAlertDistanceLabel.text =
                "測速照相預警距離：${distM} 公尺（每支僅提醒一次，通過即靜音）"
        }

        updateCameraAlertModeButtonsUi(initialState.cameraAlertMode)
        binding.btnAlertModeVoiceOnly.setOnClickListener {
            val m = tw.navihud.data.model.CameraAlertMode.VOICE_ONLY
            HudStateRepository.setCameraAlertMode(m)
            updateCameraAlertModeButtonsUi(m)
        }
        binding.btnAlertModeOverspeedOnly.setOnClickListener {
            val m = tw.navihud.data.model.CameraAlertMode.OVERSPEED_ONLY
            HudStateRepository.setCameraAlertMode(m)
            updateCameraAlertModeButtonsUi(m)
        }
        binding.btnAlertModeChimeVoice.setOnClickListener {
            val m = tw.navihud.data.model.CameraAlertMode.CHIME_AND_VOICE
            HudStateRepository.setCameraAlertMode(m)
            updateCameraAlertModeButtonsUi(m)
        }
        binding.btnAlertModeSilent.setOnClickListener {
            val m = tw.navihud.data.model.CameraAlertMode.SILENT
            HudStateRepository.setCameraAlertMode(m)
            updateCameraAlertModeButtonsUi(m)
        }

        binding.sliderOverspeedTolerance.value = initialState.overspeedToleranceKmh.coerceIn(0, 15).toFloat()
        binding.tvOverspeedToleranceLabel.text =
            "神盾超速寬容值：+${initialState.overspeedToleranceKmh} km/h（超過 速限+${initialState.overspeedToleranceKmh} 才觸發超速提醒）"
        binding.sliderOverspeedTolerance.addOnChangeListener { _, value, _ ->
            val tol = value.roundToInt().coerceIn(0, 15)
            HudStateRepository.setOverspeedToleranceKmh(tol)
            binding.tvOverspeedToleranceLabel.text =
                "神盾超速寬容值：+${tol} km/h（超過 速限+${tol} 才觸發超速提醒）"
        }

        updateCooldownButtonsUi(initialState.alertCooldownSeconds)
        binding.btnCooldown15s.setOnClickListener {
            HudStateRepository.setAlertCooldownSeconds(15)
            updateCooldownButtonsUi(15)
        }
        binding.btnCooldown30s.setOnClickListener {
            HudStateRepository.setAlertCooldownSeconds(30)
            updateCooldownButtonsUi(30)
        }
        binding.btnCooldown60s.setOnClickListener {
            HudStateRepository.setAlertCooldownSeconds(60)
            updateCooldownButtonsUi(60)
        }
        binding.btnCooldownOnce.setOnClickListener {
            HudStateRepository.setAlertCooldownSeconds(999)
            updateCooldownButtonsUi(999)
        }

        binding.switchAlertFixed.isChecked = initialState.alertFixedCamerasEnabled
        binding.switchAlertFixed.setOnCheckedChangeListener { _, isChecked ->
            HudStateRepository.setAlertFixedCamerasEnabled(isChecked)
        }
        binding.switchAlertInterval.isChecked = initialState.alertIntervalCamerasEnabled
        binding.switchAlertInterval.setOnCheckedChangeListener { _, isChecked ->
            HudStateRepository.setAlertIntervalCamerasEnabled(isChecked)
        }
        binding.switchAlertTech.isChecked = initialState.alertTechEnforcementEnabled
        binding.switchAlertTech.setOnCheckedChangeListener { _, isChecked ->
            HudStateRepository.setAlertTechEnforcementEnabled(isChecked)
        }

        binding.btnSyncGovOpenData.setOnClickListener {
            binding.btnSyncGovOpenData.isEnabled = false
            binding.btnSyncGovOpenData.text = "正在從政府資料開放平台下載全台測速點位..."
            lifecycleScope.launch {
                runCatching {
                    HudStateRepository.syncGovOpenDataCameras(this@MainActivity)
                }.onSuccess { count ->
                    val msg = if (count > 0) {
                        "同步完成！已更新全台警政署 + 特規點位共 $count 筆 (Geohash 索引就緒)"
                    } else {
                        "政府開放平台暫時無回傳點位，維持本地圖資"
                    }
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                }.onFailure { e ->
                    Toast.makeText(
                        this@MainActivity,
                        "雲端同步失敗（維持本地離線圖資）：${e.localizedMessage}",
                        Toast.LENGTH_LONG
                    ).show()
                }
                binding.btnSyncGovOpenData.isEnabled = true
                binding.btnSyncGovOpenData.text = "一鍵雲端同步內政部警政署最新測速照相圖資 (data.gov.tw)"
            }
        }

        binding.btnImportCsvCameras.setOnClickListener {
            runCatching {
                csvFilePickerLauncher.launch("text/*")
            }.onFailure {
                Toast.makeText(this, "無法開啟檔案選擇器: ${it.message}", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnReloadBuiltInJson.setOnClickListener {
            lifecycleScope.launch {
                val count = HudStateRepository.reloadBuiltInCameras(this@MainActivity)
                Toast.makeText(
                    this@MainActivity,
                    "已重置並載入內建 speed_cameras_tw.json 共 $count 筆台灣測速點位 (含 Geohash 索引)",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun importCsvFromUri(uri: Uri) {
        lifecycleScope.launch {
            runCatching {
                contentResolver.openInputStream(uri)?.use { stream ->
                    val importedCount = HudStateRepository.importCsvCameras(this@MainActivity, stream)
                    Toast.makeText(
                        this@MainActivity,
                        "成功從 CSV 匯入 $importedCount 筆台灣測速點位並建立 Geohash 空間索引！",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }.onFailure { e ->
                Toast.makeText(
                    this@MainActivity,
                    "CSV 匯入失敗：${e.localizedMessage}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun refreshPermissionStatusLights() {
        val greenGranted = Color.parseColor("#FF00E676")
        val redDenied = Color.parseColor("#FFFF5252")
        val amberOptional = Color.parseColor("#FFFFCA28")

        val hasOverlay = Settings.canDrawOverlays(this)
        binding.tvPermOverlayLight.text = if (hasOverlay) {
            "● 懸浮窗權限：已授權 (Android 12+ 穿透就緒)"
        } else {
            "● 懸浮窗權限：未授權 (點擊右側前往開啟)"
        }
        binding.tvPermOverlayLight.setTextColor(if (hasOverlay) greenGranted else redDenied)

        val hasNotifListener = isNotificationListenerEnabled(this)
        binding.tvPermNotificationLight.text = if (hasNotifListener) {
            "● 通知存取權限：已授權 (監聽 Google Maps 導航中)"
        } else {
            "● 通知存取權限：未授權 (點擊右側開啟通知存取)"
        }
        binding.tvPermNotificationLight.setTextColor(if (hasNotifListener) greenGranted else redDenied)

        val hasFineLocation = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        binding.tvPermLocationLight.text = if (hasFineLocation) {
            "● 精確定位權限：已授權 (1Hz Geohash 空間引擎)"
        } else {
            "● 精確定位權限：未授權 (點擊右側授予 GPS 權限)"
        }
        binding.tvPermLocationLight.setTextColor(if (hasFineLocation) greenGranted else redDenied)

        val hasAccessibility = isAccessibilityServiceEnabled(this, MapsAccessibilityService::class.java)
        HudStateRepository.onAccessibilityTripSummaryUpdated(isEnabled = hasAccessibility)
        binding.tvPermAccessibilityLight.text = if (hasAccessibility) {
            "● 無障礙服務 [選配]：已啟用 (動態抓取剩餘時間/里程/車道)"
        } else {
            "● 無障礙服務 [選配]：未開啟 (開啟後可同步底部剩餘時間與里程)"
        }
        binding.tvPermAccessibilityLight.setTextColor(if (hasAccessibility) greenGranted else amberOptional)

        val hasCamera = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        binding.tvPermCameraLight.text = if (hasCamera) {
            "● 相機權限 [選配]：已授權 (後鏡頭 0.6x / 1.0x 紅綠燈辨識就緒)"
        } else {
            "● 相機權限 [選配]：未授權 (開啟鏡頭辨識時再授權即可)"
        }
        binding.tvPermCameraLight.setTextColor(if (hasCamera) greenGranted else amberOptional)
    }

    private fun updateCameraLensButtonsUi(mode: tw.navihud.data.model.CameraLensMode) {
        val activeBg = android.content.res.ColorStateList.valueOf(Color.parseColor("#FF0284C7"))
        val inactiveBg = android.content.res.ColorStateList.valueOf(Color.parseColor("#FF1E293B"))
        if (mode == tw.navihud.data.model.CameraLensMode.ULTRA_WIDE_0_6X) {
            binding.btnCameraLens06x.backgroundTintList = activeBg
            binding.btnCameraLens06x.setTextColor(Color.WHITE)
            binding.btnCameraLens10x.backgroundTintList = inactiveBg
            binding.btnCameraLens10x.setTextColor(Color.parseColor("#FFCBD5E1"))
        } else {
            binding.btnCameraLens10x.backgroundTintList = activeBg
            binding.btnCameraLens10x.setTextColor(Color.WHITE)
            binding.btnCameraLens06x.backgroundTintList = inactiveBg
            binding.btnCameraLens06x.setTextColor(Color.parseColor("#FFCBD5E1"))
        }
    }

    private fun updateCameraAlertModeButtonsUi(mode: tw.navihud.data.model.CameraAlertMode) {
        val activeBg = android.content.res.ColorStateList.valueOf(Color.parseColor("#FF0284C7"))
        val inactiveBg = android.content.res.ColorStateList.valueOf(Color.parseColor("#FF1E293B"))
        val buttons = listOf(
            binding.btnAlertModeVoiceOnly to tw.navihud.data.model.CameraAlertMode.VOICE_ONLY,
            binding.btnAlertModeOverspeedOnly to tw.navihud.data.model.CameraAlertMode.OVERSPEED_ONLY,
            binding.btnAlertModeChimeVoice to tw.navihud.data.model.CameraAlertMode.CHIME_AND_VOICE,
            binding.btnAlertModeSilent to tw.navihud.data.model.CameraAlertMode.SILENT
        )
        for ((btn, btnMode) in buttons) {
            val isActive = btnMode == mode
            btn.backgroundTintList = if (isActive) activeBg else inactiveBg
            btn.setTextColor(if (isActive) Color.WHITE else Color.parseColor("#FFCBD5E1"))
        }
    }

    private fun updateCooldownButtonsUi(cooldownSec: Int) {
        val activeBg = android.content.res.ColorStateList.valueOf(Color.parseColor("#FF0284C7"))
        val inactiveBg = android.content.res.ColorStateList.valueOf(Color.parseColor("#FF1E293B"))
        val buttons = listOf(
            binding.btnCooldown15s to 15,
            binding.btnCooldown30s to 30,
            binding.btnCooldown60s to 60,
            binding.btnCooldownOnce to 999
        )
        for ((btn, sec) in buttons) {
            val isActive = if (sec == 999) cooldownSec >= 900 else cooldownSec == sec
            btn.backgroundTintList = if (isActive) activeBg else inactiveBg
            btn.setTextColor(if (isActive) Color.WHITE else Color.parseColor("#FFCBD5E1"))
        }
    }

    private fun observeRepositoryState() {
        lifecycleScope.launch {
            HudStateRepository.uiState.collectLatest { state ->
                binding.btnToggleOverlayService.text = if (state.isOverlayRunning) {
                    "停止 HUD 懸浮窗服務"
                } else {
                    "啟動 HUD 懸浮窗服務"
                }

                binding.tvOverlayOpacityLabel.text = String.format(
                    Locale.TAIWAN,
                    "懸浮窗背景透明度：%d%% (α = %.2f｜觸控穿透安全上限 0.78)",
                    state.overlayOpacityPct,
                    state.overlayAlpha
                )

                binding.tvSpeedometerCompensationLabel.text = String.format(
                    Locale.TAIWAN,
                    "儀表板快樂錶補償係數：+%d%% (GPS %d km/h → 錶速 %d km/h)",
                    state.speedometerCompensationPct,
                    state.gpsSpeedKmh,
                    state.dashboardSpeedKmh
                )

                renderLiveAmapHudPreview(
                    card = binding.includedLiveHudPreview,
                    pod = binding.includedSpeedPodPreview,
                    state = state
                )
            }
        }

        lifecycleScope.launch {
            HudStateRepository.cameraCount.collectLatest { count ->
                binding.tvDatabaseCameraCount.text =
                    "本地 Room Geohash 圖資：已索引 $count 筆台灣測速與科技執法點位 (九宮格毫秒級檢索)"
            }
        }
    }

    private fun renderLiveAmapHudPreview(
        card: OverlayHudBinding,
        pod: OverlaySpeedPodBinding,
        state: HudUiState
    ) {
        val previewAlpha = state.overlayAlpha.coerceIn(0.30f, 1.0f)
        card.rootHudContainer.alpha = previewAlpha
        pod.rootSpeedPodContainer.alpha = previewAlpha

        if (state.isHudMirrorMode) {
            card.rootHudContainer.scaleX = -1f
            card.rootHudContainer.setBackgroundResource(R.drawable.bg_hud_panel_mirror)
            pod.rootSpeedPodContainer.scaleX = -1f
        } else {
            card.rootHudContainer.scaleX = 1f
            card.rootHudContainer.setBackgroundResource(R.drawable.bg_amap_top_card)
            pod.rootSpeedPodContainer.scaleX = 1f
        }

        val nav = state.navInstruction
        card.ivManeuverVectorArrow.setImageResource(
            when (nav.primaryDirection) {
                ManeuverDirection.TURN_LEFT, ManeuverDirection.SHARP_LEFT -> R.drawable.ic_maneuver_left
                ManeuverDirection.TURN_RIGHT, ManeuverDirection.SHARP_RIGHT -> R.drawable.ic_maneuver_right
                ManeuverDirection.SLIGHT_LEFT, ManeuverDirection.EXIT_LEFT, ManeuverDirection.MERGE_LEFT -> R.drawable.ic_maneuver_slight_left
                ManeuverDirection.SLIGHT_RIGHT, ManeuverDirection.EXIT_RIGHT, ManeuverDirection.MERGE_RIGHT -> R.drawable.ic_maneuver_slight_right
                ManeuverDirection.U_TURN -> R.drawable.ic_maneuver_uturn
                ManeuverDirection.STRAIGHT, ManeuverDirection.UNKNOWN -> R.drawable.ic_maneuver_straight
            }
        )

        if (nav.isExitOrHighway) {
            card.layoutManeuverBadgeBox.setBackgroundResource(R.drawable.bg_amap_exit_badge)
            card.tvExitBadgeLabel.visibility = View.VISIBLE
        } else {
            card.layoutManeuverBadgeBox.setBackgroundResource(R.drawable.bg_amap_normal_maneuver)
            card.tvExitBadgeLabel.visibility = View.GONE
        }

        val hasDistance = nav.distanceMeters > 0 && nav.distanceNumberText.isNotBlank()
        if (hasDistance) {
            card.layoutDistanceRow.visibility = View.VISIBLE
            card.tvDistanceNumber.text = nav.distanceNumberText
            card.tvDistanceUnit.text = nav.distanceUnitText
            card.tvCruiseSecondaryHint.visibility = View.GONE

            val tierColor = when (nav.colorTier) {
                DistanceColorTier.CALM_BLUE -> Color.parseColor("#FF29B6F6")
                DistanceColorTier.AMBER_YELLOW -> Color.parseColor("#FFFFCA28")
                DistanceColorTier.ALERT_RED -> Color.parseColor("#FFFF1744")
            }
            card.tvDistanceNumber.setTextColor(
                if (nav.colorTier == DistanceColorTier.ALERT_RED) tierColor else Color.WHITE
            )

            if (nav.secondaryDirection != null) {
                card.tvSecondaryPill.text = "接著 ${getSmallArrow(nav.secondaryDirection)}"
                card.tvSecondaryPill.visibility = View.VISIBLE
            } else {
                card.tvSecondaryPill.visibility = View.GONE
            }

            card.flDistanceProgressTrack.visibility = View.VISIBLE
            card.viewDistanceProgressFill.setBackgroundColor(tierColor)
            card.flDistanceProgressTrack.post {
                val trackW = card.flDistanceProgressTrack.width
                if (trackW > 0) {
                    val lp = card.viewDistanceProgressFill.layoutParams
                    lp.width = (trackW * nav.progressRatio).roundToInt().coerceAtLeast(24)
                    card.viewDistanceProgressFill.layoutParams = lp
                }
            }
        } else {
            card.layoutDistanceRow.visibility = View.GONE
            card.flDistanceProgressTrack.visibility = View.GONE
            if (nav.secondaryDirection != null) {
                card.tvCruiseSecondaryHint.text = "接著 ${getSmallArrow(nav.secondaryDirection)}"
                card.tvCruiseSecondaryHint.visibility = View.VISIBLE
            } else {
                card.tvCruiseSecondaryHint.visibility = View.GONE
            }
        }

        card.tvRoadNameSingleLine.text = if (nav.roadPrefix.isNotBlank()) {
            val full = "${nav.roadPrefix} ${nav.roadDestination}"
            SpannableString(full).apply {
                setSpan(
                    ForegroundColorSpan(Color.parseColor("#FF94A3B8")),
                    0,
                    nav.roadPrefix.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        } else {
            nav.roadDestination
        }

        val laneGuidance = state.laneAndJunctionGuidance
        val density = resources.displayMetrics.density
        if (laneGuidance.isActive && laneGuidance.lanes.isNotEmpty()) {
            card.containerZeroTextLaneStrip.visibility = View.VISIBLE
            card.containerZeroTextLaneStrip.removeAllViews()
            for ((idx, lane) in laneGuidance.lanes.withIndex()) {
                val iv = ImageView(this).apply {
                    setImageResource(
                        when {
                            lane.arrowSymbol.contains("↶") -> R.drawable.ic_maneuver_uturn
                            lane.arrowSymbol.contains("⇖") || lane.arrowSymbol.contains("↖") -> R.drawable.ic_maneuver_slight_left
                            lane.arrowSymbol.contains("⇗") || lane.arrowSymbol.contains("↗") -> R.drawable.ic_maneuver_slight_right
                            lane.arrowSymbol.contains("↰") -> R.drawable.ic_maneuver_left
                            lane.arrowSymbol.contains("↱") -> R.drawable.ic_maneuver_right
                            else -> R.drawable.ic_maneuver_straight
                        }
                    )
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    val pad = (4 * density).roundToInt()
                    setPadding(pad, pad, pad, pad)
                    if (lane.isRecommended) {
                        setColorFilter(Color.WHITE)
                        alpha = 1.0f
                    } else {
                        setColorFilter(Color.parseColor("#FF64748B"))
                        alpha = 0.35f
                    }
                }
                card.containerZeroTextLaneStrip.addView(
                    iv,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                )
                if (idx < laneGuidance.lanes.lastIndex) {
                    val div = View(this).apply {
                        setBackgroundColor(Color.parseColor("#FF334155"))
                    }
                    card.containerZeroTextLaneStrip.addView(
                        div,
                        LinearLayout.LayoutParams(
                            (1 * density).roundToInt().coerceAtLeast(1),
                            (22 * density).roundToInt()
                        ).apply { gravity = Gravity.CENTER_VERTICAL }
                    )
                }
            }
        } else {
            card.containerZeroTextLaneStrip.visibility = View.GONE
        }

        val trip = state.tripSummary
        card.tvBottomTripBar.text = if (trip.isServiceEnabled) {
            "剩餘 ${trip.remainingDurationText} • ${trip.remainingDistanceText} • ${trip.etaText} 抵達"
        } else {
            "剩餘 -- 分鐘 • -- 公里 • --:-- 抵達"
        }

        // 左上角圓形時速＋測速預警膠囊預覽
        if (state.isOverspeed) {
            pod.layoutSpeedCameraPill.setBackgroundResource(R.drawable.bg_amap_speed_pod_overspeed)
            pod.tvPodGpsSpeed.setTextColor(Color.parseColor("#FFFF1744"))
        } else {
            pod.layoutSpeedCameraPill.setBackgroundResource(R.drawable.bg_amap_speed_pod_normal)
            pod.tvPodGpsSpeed.setTextColor(Color.WHITE)
        }
        pod.tvPodGpsSpeed.text = state.gpsSpeedKmh.toString()
        pod.tvPodSpeedSub.text = String.format(Locale.TAIWAN, "km/h 錶%d", state.dashboardSpeedKmh)
        pod.tvPodNoGpsDrBadge.visibility = if (state.deadReckoningStatus.showNoGpsBadge) View.VISIBLE else View.GONE

        val interval = state.intervalZoneStatus
        val alert = state.activeAlert
        when {
            interval.state == IntervalZoneState.IN_ZONE -> {
                pod.layoutPodCameraAlertExpand.visibility = View.VISIBLE
                pod.tvPodLimitSign.text = interval.speedLimitKmh.toString()
                pod.tvPodCameraDistance.text = String.format(Locale.TAIWAN, "%.1fkm", interval.remainingDistanceMeters / 1000.0)
                pod.tvPodCameraTypeTag.text = String.format(
                    Locale.TAIWAN,
                    "區間測速｜均%d 建議≤%d",
                    interval.currentAverageSpeedKmh.roundToInt(),
                    interval.recommendedSafeSpeedKmh.roundToInt()
                )
            }
            alert != null -> {
                pod.layoutPodCameraAlertExpand.visibility = View.VISIBLE
                pod.tvPodLimitSign.text = alert.speedLimitKmh.toString()
                pod.tvPodCameraDistance.text = "${alert.distanceMeters.roundToInt()}m"
                pod.tvPodCameraTypeTag.text = when (alert.cameraType) {
                    CameraType.TECH_ENFORCEMENT -> {
                        val firstTag = alert.violationTags.firstOrNull { it != "超速取締" } ?: "違規取締"
                        "科技執法：$firstTag"
                    }
                    CameraType.INTERVAL -> "區間測速"
                    CameraType.TUNNEL -> "隧道測速"
                    CameraType.FIXED -> "固定測速"
                }
            }
            else -> {
                pod.layoutPodCameraAlertExpand.visibility = View.GONE
            }
        }

        val tl = state.trafficLightCountdown
        if (state.isHeavyAmapMode && tl.isActive && tl.remainingSeconds > 0) {
            pod.layoutPodTrafficLight.visibility = View.VISIBLE
            val (emoji, colorHex) = when (tl.currentPhase) {
                tw.navihud.data.model.TrafficLightPhase.RED -> "🔴" to "#FFFF5252"
                tw.navihud.data.model.TrafficLightPhase.GREEN -> "🟢" to "#FF4ADE80"
                tw.navihud.data.model.TrafficLightPhase.YELLOW -> "🟡" to "#FFFFCA28"
                tw.navihud.data.model.TrafficLightPhase.NONE -> "⚪" to "#FFCBD5E1"
            }
            pod.tvPodTrafficLightTimer.text = "$emoji ${tl.remainingSeconds}s"
            pod.tvPodTrafficLightTimer.setTextColor(Color.parseColor(colorHex))
            pod.tvPodTrafficLightRefBadge.text = tl.sourceLabel.ifBlank { "推算參考" }
            val shortAdvice = tl.speedAdviceText.substringAfter("｜", tl.speedAdviceText).ifBlank { "配速建議" }
            pod.tvPodTrafficLightAdvice.text = shortAdvice
        } else {
            pod.layoutPodTrafficLight.visibility = View.GONE
        }

        val geoLabel = state.currentGeohash.ifBlank { "---" }
        binding.tvLiveTelemetryDebug.text = String.format(
            Locale.TAIWAN,
            "航向 %.0f°｜穿透 α=%.2f｜Geohash:%s",
            state.currentBearing,
            state.overlayAlpha,
            geoLabel
        )

        val jv = state.junctionViewState
        if (jv.isVisible && state.isJunctionViewEnabled) {
            binding.previewJunctionView.visibility = View.VISIBLE
            binding.previewJunctionView.updateState(jv)
        } else {
            binding.previewJunctionView.visibility = View.GONE
        }
    }

    private fun getSmallArrow(direction: ManeuverDirection): String {
        return when (direction) {
            ManeuverDirection.TURN_LEFT, ManeuverDirection.SHARP_LEFT -> "↰"
            ManeuverDirection.TURN_RIGHT, ManeuverDirection.SHARP_RIGHT -> "↱"
            ManeuverDirection.SLIGHT_LEFT, ManeuverDirection.EXIT_LEFT -> "↖"
            ManeuverDirection.SLIGHT_RIGHT, ManeuverDirection.EXIT_RIGHT -> "↗"
            ManeuverDirection.U_TURN -> "↶"
            else -> "↑"
        }
    }

    private fun isNotificationListenerEnabled(context: Context): Boolean {
        val flat = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners"
        ) ?: return MapsNotificationListenerService.isConnected
        val cn = ComponentName(context, MapsNotificationListenerService::class.java)
        return flat.contains(cn.flattenToString()) || MapsNotificationListenerService.isConnected
    }

    private fun isAccessibilityServiceEnabled(context: Context, serviceClass: Class<*>): Boolean {
        val expectedComponentName = ComponentName(context, serviceClass)
        val enabledServicesSetting = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabledServicesSetting.contains(expectedComponentName.flattenToString()) ||
                enabledServicesSetting.contains(expectedComponentName.flattenToShortString())
    }
}
