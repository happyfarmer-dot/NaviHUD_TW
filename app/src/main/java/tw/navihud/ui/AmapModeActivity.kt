package tw.navihud.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import tw.navihud.data.model.CrossViewMode
import tw.navihud.data.repository.HudStateRepository
import tw.navihud.databinding.ActivityAmapModeBinding
import kotlin.math.roundToInt

/**
 * 全螢幕「高德對標 5 模式路口導航 / HUD 鏡像投影 / AR 實景鏡頭」互動展示與駕駛介面 (`AmapModeActivity`)
 *
 * 支援：
 * 1. `常駐看板 (none)` / `矢量模型 (vector_model)` / `3D車道級 (3d_lane)` / `全黑HUD (hud)` / `AR實景 (ar)` 一鍵即時切換
 * 2. AR 模式自動綁定後置鏡頭 `Camera2` 預覽並疊加 3D 透視綠黃雙箭頭；無鏡頭或未授權時優雅降級為模擬透視視圖絕不閃退
 * 3. HUD 模式支援純黑高對比畫面與 `scaleY(-1)` 前擋風玻璃垂直鏡像投影切換
 * 4. 內建 6 組真實 OSRM/OSM 路口幾何 Mock Preset 與距離滑桿 (0m ~ 450m) 供現場驗證彈出與收合
 */
class AmapModeActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAmapModeBinding
    private var activePresetKey: String = "cross_left"
    private var activeDemoDistanceM: Int = 140

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var isCameraLive: Boolean = false

    private val cameraPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            tryStartArCameraIfNeeded()
        } else {
            Toast.makeText(this, "未授權後置鏡頭，持續使用 AR 模擬透視視圖", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HudStateRepository.initialize(this)
        binding = ActivityAmapModeBinding.inflate(layoutInflater)
        setContentView(binding.root)

        if (!HudStateRepository.uiState.value.junctionViewState.isVisible) {
            HudStateRepository.applyInteractiveAmapDemoPreset(activePresetKey, activeDemoDistanceM)
        }

        setupTextureListener()
        setupControls()
        observeState()
    }

    override fun onResume() {
        super.onResume()
        if (HudStateRepository.uiState.value.crossViewMode == CrossViewMode.AR) {
            tryStartArCameraIfNeeded()
        }
    }

    override fun onPause() {
        super.onPause()
        stopArCamera()
    }

    private fun setupTextureListener() {
        binding.arCameraTextureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                if (HudStateRepository.uiState.value.crossViewMode == CrossViewMode.AR) {
                    openRearCamera(surface)
                }
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                stopArCamera()
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }
    }

    private fun setupControls() {
        binding.btnCloseModeScreen.setOnClickListener { finish() }

        binding.tvArFallbackNotice.setOnClickListener {
            cameraPermLauncher.launch(Manifest.permission.CAMERA)
        }

        binding.btnModeNone.setOnClickListener { switchMode(CrossViewMode.NONE) }
        binding.btnModeVector.setOnClickListener { switchMode(CrossViewMode.VECTOR_MODEL) }
        binding.btnMode3d.setOnClickListener { switchMode(CrossViewMode.LANE_3D) }
        binding.btnModeHud.setOnClickListener { switchMode(CrossViewMode.HUD) }
        binding.btnModeAr.setOnClickListener { switchMode(CrossViewMode.AR) }

        binding.btnToggleMinimal3d.setOnClickListener {
            val next = !HudStateRepository.uiState.value.isMinimal3dMode
            HudStateRepository.setMinimal3dMode(next)
        }

        binding.btnToggleHudMirror.setOnClickListener {
            HudStateRepository.toggleHudMirrorMode()
        }

        binding.btnPresetCross.setOnClickListener { applyPreset("cross_left") }
        binding.btnPresetRamp.setOnClickListener { applyPreset("skew_ramp") }
        binding.btnPresetFiveWay.setOnClickListener { applyPreset("five_way") }
        binding.btnPresetRoundabout.setOnClickListener { applyPreset("roundabout") }
        binding.btnPresetElevated.setOnClickListener { applyPreset("elevated_split") }
        binding.btnPresetNoLanes.setOnClickListener { applyPreset("no_lanes") }

        binding.sliderDemoDistance.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                activeDemoDistanceM = value.roundToInt()
                HudStateRepository.applyInteractiveAmapDemoPreset(activePresetKey, activeDemoDistanceM)
            }
        }
    }

    private fun switchMode(mode: CrossViewMode) {
        HudStateRepository.setCrossViewMode(mode)
        if (mode == CrossViewMode.AR) {
            tryStartArCameraIfNeeded()
        } else {
            stopArCamera()
        }
    }

    private fun applyPreset(presetKey: String) {
        activePresetKey = presetKey
        HudStateRepository.applyInteractiveAmapDemoPreset(presetKey, activeDemoDistanceM)
    }

    private fun observeState() {
        lifecycleScope.launch {
            HudStateRepository.uiState.collectLatest { state ->
                val mode = state.crossViewMode
                val jv = state.junctionViewState.copy(
                    crossViewMode = mode,
                    isMinimal3dMode = state.isMinimal3dMode,
                    isHudMirrored = state.isHudMirrorMode,
                    isArCameraLive = isCameraLive && mode == CrossViewMode.AR
                )

                val distLabel = if (jv.distanceMeters > 0) "${jv.distanceMeters}m" else "已過彎收合"
                binding.tvModeStatusTitle.text = "模式：${mode.displayLabel} • $distLabel (${jv.dataSourceBadge})"

                val showCanvas = mode != CrossViewMode.NONE && (jv.isVisible || mode == CrossViewMode.HUD || mode == CrossViewMode.AR)
                binding.fullScreenJunctionCanvas.visibility = if (showCanvas) View.VISIBLE else View.INVISIBLE
                if (showCanvas) {
                    binding.fullScreenJunctionCanvas.updateState(jv)
                }

                // AR 實景鏡頭狀態與優雅降級提示
                if (mode == CrossViewMode.AR) {
                    val hasCamPerm = ContextCompat.checkSelfPermission(
                        this@AmapModeActivity,
                        Manifest.permission.CAMERA
                    ) == PackageManager.PERMISSION_GRANTED
                    binding.arCameraTextureView.visibility = if (hasCamPerm) View.VISIBLE else View.GONE
                    binding.tvArFallbackNotice.visibility = if (hasCamPerm && isCameraLive) View.GONE else View.VISIBLE
                } else {
                    binding.arCameraTextureView.visibility = View.GONE
                    binding.tvArFallbackNotice.visibility = View.GONE
                }

                binding.btnToggleMinimal3d.text = if (state.isMinimal3dMode) "極簡:開" else "極簡模式"
                binding.btnToggleHudMirror.text = if (state.isHudMirrorMode) "鏡像:開" else "鏡像投影"

                highlightModeButton(mode)
            }
        }
    }

    private fun highlightModeButton(mode: CrossViewMode) {
        val activeColor = Color.parseColor("#FF2563EB")
        val inactiveColor = Color.parseColor("#FF1E293B")
        binding.btnModeNone.setBackgroundColor(if (mode == CrossViewMode.NONE) activeColor else inactiveColor)
        binding.btnModeVector.setBackgroundColor(if (mode == CrossViewMode.VECTOR_MODEL) activeColor else inactiveColor)
        binding.btnMode3d.setBackgroundColor(if (mode == CrossViewMode.LANE_3D) activeColor else inactiveColor)
        binding.btnModeHud.setBackgroundColor(if (mode == CrossViewMode.HUD) activeColor else inactiveColor)
        binding.btnModeAr.setBackgroundColor(if (mode == CrossViewMode.AR) activeColor else inactiveColor)
    }

    private fun tryStartArCameraIfNeeded() {
        val hasCamPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasCamPerm) {
            isCameraLive = false
            binding.arCameraTextureView.visibility = View.GONE
            binding.tvArFallbackNotice.visibility = View.VISIBLE
            return
        }
        binding.arCameraTextureView.visibility = View.VISIBLE
        if (binding.arCameraTextureView.isAvailable) {
            binding.arCameraTextureView.surfaceTexture?.let { openRearCamera(it) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openRearCamera(surfaceTexture: SurfaceTexture) {
        if (cameraDevice != null) return
        val manager = getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
        try {
            val rearCameraId = manager.cameraIdList.firstOrNull { id ->
                val chars = manager.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }
            if (rearCameraId == null) {
                isCameraLive = false
                binding.tvArFallbackNotice.visibility = View.VISIBLE
                return
            }
            manager.openCamera(rearCameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    runCatching {
                        val previewSurface = Surface(surfaceTexture)
                        val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(previewSurface)
                        }
                        @Suppress("DEPRECATION")
                        camera.createCaptureSession(
                            listOf(previewSurface),
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(session: CameraCaptureSession) {
                                    captureSession = session
                                    runCatching {
                                        session.setRepeatingRequest(request.build(), null, null)
                                        isCameraLive = true
                                        runOnUiThread {
                                            binding.tvArFallbackNotice.visibility = View.GONE
                                            val st = HudStateRepository.uiState.value
                                            binding.fullScreenJunctionCanvas.updateState(
                                                st.junctionViewState.copy(
                                                    crossViewMode = CrossViewMode.AR,
                                                    isArCameraLive = true
                                                )
                                            )
                                        }
                                    }
                                }

                                override fun onConfigureFailed(session: CameraCaptureSession) {
                                    isCameraLive = false
                                }
                            },
                            null
                        )
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    stopArCamera()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    stopArCamera()
                }
            }, null)
        } catch (_: Exception) {
            isCameraLive = false
            binding.tvArFallbackNotice.visibility = View.VISIBLE
        }
    }

    private fun stopArCamera() {
        isCameraLive = false
        runCatching { captureSession?.close() }
        runCatching { cameraDevice?.close() }
        captureSession = null
        cameraDevice = null
    }
}
