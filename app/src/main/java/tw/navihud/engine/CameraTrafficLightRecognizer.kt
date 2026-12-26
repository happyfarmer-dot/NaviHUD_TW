package tw.navihud.engine

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import androidx.core.content.ContextCompat
import tw.navihud.data.model.CameraLensMode

/**
 * 方案 1：Android Camera2 後鏡頭即時紅綠燈辨識控制器 (`CameraTrafficLightRecognizer`)
 *
 * 支援功能：
 * 1. **鏡頭焦段切換（0.6x 超廣角 / 1.0x 主鏡頭）**：
 *    - Android 11+ (API 30+) 透過 `CaptureRequest.CONTROL_ZOOM_RATIO` 原生無縫切換至 0.6x 超廣角（適用 Samsung / Pixel / 小米多鏡頭邏輯相機）。
 *    - 舊機型或非邏輯多鏡頭裝置自動回退搜尋最短焦距 (`LENS_INFO_AVAILABLE_FOCAL_LENGTHS`) 之實體後置超廣角鏡頭 ID。
 * 2. **溫控省電設計**：
 *    - 採低解析度 `320x240` YUV_420_888 取樣，節流至每 `450ms` (~2.2 FPS) 分析一幀。
 *    - 支援由 `HudOverlayService` 依距離路口與車速動態啟動/休眠（高速巡航無號誌時自動關閉鏡頭省電降溫）。
 */
class CameraTrafficLightRecognizer(
    private val context: Context,
    private val onResult: (TrafficLightVisionAnalyzer.FrameVisionResult) -> Unit
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
    private val visionAnalyzer = TrafficLightVisionAnalyzer()

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null

    @Volatile
    private var isStarted: Boolean = false

    @Volatile
    private var currentLensMode: CameraLensMode = CameraLensMode.MAIN_WIDE_1_0X

    @Volatile
    private var lastAnalyzedFrameMs: Long = 0L

    private val frameRgbBuffer = IntArray(640 * 480)
    private var rotatedBuffer = IntArray(640 * 480)
    private var sensorOrientationDeg = 90

    fun isRunning(): Boolean = isStarted

    fun start(lensMode: CameraLensMode) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        if (isStarted && currentLensMode == lensMode) return
        if (isStarted && currentLensMode != lensMode) {
            stop()
        }

        currentLensMode = lensMode
        isStarted = true
        visionAnalyzer.reset()

        val thread = HandlerThread("NaviHudCameraVision").apply { start() }
        cameraThread = thread
        cameraHandler = Handler(thread.looper)

        openCameraForLens(lensMode)
    }

    fun stop() {
        isStarted = false
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
        cameraThread?.quitSafely()
        cameraThread = null
        cameraHandler = null
        visionAnalyzer.reset()
    }

    @SuppressLint("MissingPermission")
    private fun openCameraForLens(lensMode: CameraLensMode) {
        val manager = cameraManager ?: return
        val handler = cameraHandler ?: return

        val (cameraId, zoomRatioToApply) = resolveBackCameraAndZoom(manager, lensMode) ?: run {
            isStarted = false
            return
        }

        sensorOrientationDeg = runCatching {
            manager.getCameraCharacteristics(cameraId)
                .get(android.hardware.camera2.CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        }.getOrDefault(90)
        val reader = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 2)
        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                if (now - lastAnalyzedFrameMs >= 450L) {
                    lastAnalyzedFrameMs = now
                    val w = image.width
                    val h = image.height
                    val rgb = if (w * h == frameRgbBuffer.size) frameRgbBuffer else IntArray(w * h)
                    convertYuv420ToArgb(image, rgb)
                    val rot = ((sensorOrientationDeg % 360) + 360) % 360
                    val result = if (rot == 90 || rot == 270) {
                        if (rotatedBuffer.size != w * h) rotatedBuffer = IntArray(w * h)
                        rotateArgb(rgb, w, h, rot, rotatedBuffer)
                        visionAnalyzer.analyzeArgbFrame(rotatedBuffer, h, w, now)
                    } else {
                        visionAnalyzer.analyzeArgbFrame(rgb, w, h, now)
                    }
                    onResult(result)
                }
            } catch (_: Exception) {
                // 單幀異常直接略過，確保不影響導航服務
            } finally {
                image.close()
            }
        }, handler)
        imageReader = reader

        runCatching {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!isStarted) {
                        camera.close()
                        return
                    }
                    cameraDevice = camera
                    startCaptureSession(camera, reader, zoomRatioToApply)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                    isStarted = false
                }
            }, handler)
        }.onFailure {
            isStarted = false
        }
    }

    @Suppress("DEPRECATION")
    private fun startCaptureSession(
        camera: CameraDevice,
        reader: ImageReader,
        zoomRatioToApply: Float?
    ) {
        val handler = cameraHandler ?: return
        runCatching {
            val surface = reader.surface
            camera.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (!isStarted) {
                        session.close()
                        return
                    }
                    captureSession = session
                    runCatching {
                        val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(surface)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && zoomRatioToApply != null) {
                                set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatioToApply)
                            }
                        }
                        session.setRepeatingRequest(reqBuilder.build(), null, handler)
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    isStarted = false
                }
            }, handler)
        }
    }

    /**
     * 解析最適合的後置鏡頭 ID 與縮放倍率（精準支援 0.6x 超廣角與 1.0x 主鏡頭）
     */
    private fun resolveBackCameraAndZoom(
        manager: CameraManager,
        lensMode: CameraLensMode
    ): Pair<String, Float?>? {
        val backCameras = manager.cameraIdList.mapNotNull { id ->
            runCatching {
                val chars = manager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing == CameraCharacteristics.LENS_FACING_BACK) Pair(id, chars) else null
            }.getOrNull()
        }
        if (backCameras.isEmpty()) return null

        val primary = backCameras.first()

        // 1. Android 11+ (API 30+) 優先檢查主邏輯鏡頭是否原生支援 0.6x ~ 1.0x CONTROL_ZOOM_RATIO
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val range = primary.second.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (range != null) {
                val desired = lensMode.targetZoomRatio
                if (lensMode == CameraLensMode.MAIN_WIDE_1_0X) {
                    return Pair(primary.first, desired.coerceIn(range.lower, range.upper))
                }
                if (lensMode == CameraLensMode.ULTRA_WIDE_0_6X && range.lower <= 0.75f) {
                    return Pair(primary.first, desired.coerceIn(range.lower, range.upper))
                }
            }
        }

        // 2. 若需 0.6x 超廣角但邏輯鏡頭未開放 <1.0x，改挑選焦距最短 (Focal Length 最小) 之實體後置鏡頭
        if (lensMode == CameraLensMode.ULTRA_WIDE_0_6X) {
            val ultraWide = backCameras.minByOrNull { (_, chars) ->
                chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: Float.MAX_VALUE
            }
            if (ultraWide != null) {
                return Pair(ultraWide.first, null)
            }
        }

        return Pair(primary.first, if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) 1.0f else null)
    }

    private fun convertYuv420ToArgb(image: Image, outArgb: IntArray) {
        val width = image.width
        val height = image.height
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val uvRowStride = uPlane.rowStride
        val uvPixelStride = uPlane.pixelStride

        // v5.1.0：感光元件為橫向，需轉換全幅後再依 SENSOR_ORIENTATION 旋轉
        val scanH = height
        for (y in 0 until scanH) {
            val yRow = y * yRowStride
            val uvRow = (y shr 1) * uvRowStride
            val outRow = y * width
            for (x in 0 until width) {
                val yVal = (yBuf.get(yRow + x).toInt() and 0xFF) - 16
                val uvIdx = uvRow + (x shr 1) * uvPixelStride
                val uVal = (uBuf.get(uvIdx).toInt() and 0xFF) - 128
                val vVal = (vBuf.get(uvIdx).toInt() and 0xFF) - 128

                val y1192 = 1192 * (if (yVal < 0) 0 else yVal)
                var r = (y1192 + 1634 * vVal) shr 10
                var g = (y1192 - 833 * vVal - 400 * uVal) shr 10
                var b = (y1192 + 2066 * uVal) shr 10

                if (r < 0) r = 0 else if (r > 255) r = 255
                if (g < 0) g = 0 else if (g > 255) g = 255
                if (b < 0) b = 0 else if (b > 255) b = 255

                outArgb[outRow + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    /** 將橫向感光元件影像旋轉為直立（90 = 順時針）。輸出尺寸為 h x w。 */
    private fun rotateArgb(src: IntArray, w: Int, h: Int, rot: Int, dst: IntArray) {
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val nx: Int
                val ny: Int
                if (rot == 90) { nx = h - 1 - y; ny = x } else { nx = y; ny = w - 1 - x }
                dst[ny * h + nx] = src[row + x]
            }
        }
    }
}
