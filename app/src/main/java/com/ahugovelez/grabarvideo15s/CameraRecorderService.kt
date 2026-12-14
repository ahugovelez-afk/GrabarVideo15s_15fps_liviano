package com.ahugovelez.grabarvideo15s

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.ImageReader
import android.os.Build
import android.util.Range
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.io.File
import java.util.concurrent.atomic.AtomicReference

@Suppress("DEPRECATION")
class CameraRecorderService : Service(), Camera.PreviewCallback {

    companion object {
        const val OUTPUT_DIR_PATH = "/storage/emulated/0/GrabarVideo15s"
        const val HTTP_PORT = 8080
        private const val CHANNEL_ID = "grabar_video_15s_channel"
        private const val NOTIFICATION_ID = 202
        private const val MS_TO_NS = 1_000_000L

        val isRunning = AtomicReference(false)
        val currentStatusText = AtomicReference("Detenido")
        val currentIpUrl = AtomicReference("http://0.0.0.0:$HTTP_PORT/shot.jpg")
        val supportedSizesCache = AtomicReference<List<Pair<Int, Int>>>(emptyList())
        val supportedIsoCache = AtomicReference<List<String>>(listOf("auto", "100", "200", "400", "800", "1600"))
        val exposureRangeCache = AtomicReference(Pair(-12, 12))

        val manualSensorSupportedCache = AtomicReference(false)
        val isoRangeCache = AtomicReference(Pair(100, 1600))
        val exposureMsRangeCache = AtomicReference(Pair(0.1f, 200.0f))
        val frameDurationMsRangeCache = AtomicReference(Pair(16.6f, 500.0f))
        val activeApiLabel = AtomicReference("Camera2")

        fun startService(context: Context) {
            PrefsManager.setServiceEnabled(context, true)
            val intent = Intent(context, CameraRecorderService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopService(context: Context) {
            PrefsManager.setServiceEnabled(context, false)
            context.stopService(Intent(context, CameraRecorderService::class.java))
        }

        fun restartCameraPipeline(context: Context) {
            if (isRunning.get() == true) {
                val intent = Intent(context, CameraRecorderService::class.java).apply {
                    action = "ACTION_RECONFIGURE"
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }
    }

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null

    private var minIsoHw = 100
    private var maxIsoHw = 1600
    private var minExposureNs = 100_000L
    private var maxExposureNs = 200_000_000L
    private var maxFrameDurationNs = 500_000_000L

    private var camera1: Camera? = null
    private var dummySurfaceTexture: SurfaceTexture? = null

    private var segmenter: SeamlessMp4Segmenter? = null
    private var httpServer: MjpegHttpServer? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val latestJpegBytes = AtomicReference<ByteArray?>(null)
    private var actualWidth = 1280
    private var actualHeight = 720
    private var segmentsRecorded = 0

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Iniciando cámara..."))
        acquireWakeLock()
        startHttpServer()
        startCameraAndRecording()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification(currentStatusText.get() ?: "Activo"))
        if (intent?.action == "ACTION_RECONFIGURE") {
            stopCameraAndRecording()
            startCameraAndRecording()
        } else if (!isCameraActive()) {
            startCameraAndRecording()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning.set(false)
        currentStatusText.set("Detenido")
        stopCameraAndRecording()
        httpServer?.stop()
        httpServer = null
        releaseWakeLock()
        super.onDestroy()
    }

    private fun isCameraActive(): Boolean = cameraDevice != null || camera1 != null

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GrabarVideo15s::CameraLock").apply {
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun startHttpServer() {
        val ip = NetworkUtils.getLocalIpAddress()
        currentIpUrl.set("http://$ip:$HTTP_PORT/shot.jpg")
        httpServer = MjpegHttpServer(HTTP_PORT) {
            latestJpegBytes.get()
        }.apply { start() }
    }

    private fun startCameraAndRecording() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && tryStartCamera2()) {
            return
        }
        startCamera1Fallback()
    }

    @SuppressLint("MissingPermission")
    private fun tryStartCamera2(): Boolean {
        try {
            val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = manager.cameraIdList.firstOrNull { id ->
                val chars = manager.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: return false

            val chars = manager.getCameraCharacteristics(cameraId)
            val hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                ?: CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY

            if (hwLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY) {
                return false
            }

            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val hasManualSensor = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
            manualSensorSupportedCache.set(hasManualSensor)

            val map: StreamConfigurationMap? = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888)
                ?.map { Pair(it.width, it.height) }
                ?: emptyList()
            if (sizes.isNotEmpty()) {
                supportedSizesCache.set(sizes)
            }

            val reqW = PrefsManager.getWidth(this)
            val reqH = PrefsManager.getHeight(this)
            val chosen = chooseBestSize(sizes, reqW, reqH)
            actualWidth = chosen.first
            actualHeight = chosen.second

            val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            if (isoRange != null) {
                minIsoHw = isoRange.lower
                maxIsoHw = isoRange.upper
                isoRangeCache.set(Pair(minIsoHw, maxIsoHw))
            }

            val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            if (expRange != null) {
                minExposureNs = expRange.lower
                maxExposureNs = expRange.upper
                exposureMsRangeCache.set(
                    Pair(
                        (minExposureNs / 1_000_000.0).toFloat(),
                        (maxExposureNs / 1_000_000.0).toFloat()
                    )
                )
            }

            val maxFd = chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION)
            if (maxFd != null && maxFd > 0L) {
                maxFrameDurationNs = maxFd
                val minFdMs = (1000.0 / PrefsManager.getFps(this).coerceAtLeast(1)).toFloat()
                val maxFdMs = (maxFrameDurationNs / 1_000_000.0).toFloat()
                frameDurationMsRangeCache.set(Pair(minFdMs, maxFdMs))
            }

            val aeCompRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            if (aeCompRange != null) {
                exposureRangeCache.set(Pair(aeCompRange.lower, aeCompRange.upper))
            }

            startSegmenter()

            val thread = HandlerThread("Camera2BgThread").apply { start() }
            cameraThread = thread
            val handler = Handler(thread.looper)
            cameraHandler = handler

            val reader = ImageReader.newInstance(actualWidth, actualHeight, ImageFormat.YUV_420_888, 2)
            reader.setOnImageAvailableListener({ ir ->
                val image = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    segmenter?.submitYuv420Image(image)
                    val jpeg = segmenter?.getLatestJpegBytes()
                    if (jpeg != null) {
                        latestJpegBytes.set(jpeg)
                    }
                } catch (_: Exception) {
                } finally {
                    image.close()
                }
            }, handler)
            imageReader = reader

            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    cameraDevice = device
                    activeApiLabel.set(if (hasManualSensor) "Camera2 (Manual)" else "Camera2 (Auto/EV)")
                    createCaptureSession(device, reader, chars)
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    cameraDevice = null
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    cameraDevice = null
                    currentStatusText.set("Error Camera2 código $error")
                }
            }, handler)

            return true
        } catch (_: Exception) {
            stopCamera2Only()
            return false
        }
    }

    private fun createCaptureSession(
        device: CameraDevice,
        reader: ImageReader,
        chars: CameraCharacteristics
    ) {
        try {
            val targetFps = PrefsManager.getFps(this).coerceIn(5, 30)
            val fpsRange = Range(targetFps, targetFps)

            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
            }

            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val supportsManual = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)

            val manualIsoOn = PrefsManager.isManualIsoEnabled(this)
            val manualExpOn = PrefsManager.isManualExposureEnabled(this)
            val manualFdOn = PrefsManager.isManualFrameDurationEnabled(this)

            var requestedExposureNs = (PrefsManager.getManualExposureMs(this) * MS_TO_NS)
                .toLong()
                .coerceIn(minExposureNs, maxExposureNs)

            var requestedFrameDurationNs = (PrefsManager.getManualFrameDurationMs(this) * MS_TO_NS)
                .toLong()
                .coerceIn(1_000_000L, maxFrameDurationNs)

            if (manualExpOn && manualFdOn) {
                if (requestedFrameDurationNs < requestedExposureNs + 500_000L) {
                    requestedFrameDurationNs = (requestedExposureNs + 500_000L).coerceAtMost(maxFrameDurationNs)
                    if (requestedExposureNs > requestedFrameDurationNs) {
                        requestedExposureNs = requestedFrameDurationNs
                    }
                }
            }

            if (supportsManual && (manualIsoOn || manualExpOn)) {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)

                val targetIso = if (manualIsoOn) {
                    PrefsManager.getManualIsoValue(this).coerceIn(minIsoHw, maxIsoHw)
                } else {
                    minIsoHw.coerceIn(minIsoHw, maxIsoHw)
                }
                builder.set(CaptureRequest.SENSOR_SENSITIVITY, targetIso)

                val targetExpNs = if (manualExpOn) {
                    requestedExposureNs
                } else {
                    33_333_333L.coerceIn(minExposureNs, maxExposureNs)
                }
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, targetExpNs)
            } else {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                val evStep = PrefsManager.getExposureStep(this)
                val compRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
                if (compRange != null) {
                    builder.set(
                        CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                        evStep.coerceIn(compRange.lower, compRange.upper)
                    )
                }
            }

            if (supportsManual && manualFdOn) {
                builder.set(CaptureRequest.SENSOR_FRAME_DURATION, requestedFrameDurationNs)
            }

            device.createCaptureSession(
                listOf(reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        try {
                            session.setRepeatingRequest(builder.build(), null, cameraHandler)
                            isRunning.set(true)
                            val ip = NetworkUtils.getLocalIpAddress()
                            currentIpUrl.set("http://$ip:$HTTP_PORT/shot.jpg")
                            val status = "Grabando ${actualWidth}x${actualHeight} (${activeApiLabel.get()}) | http://$ip:$HTTP_PORT/shot.jpg"
                            currentStatusText.set(status)
                            updateNotification(status)
                        } catch (e: Exception) {
                            currentStatusText.set("Error al iniciar captura: ${e.message}")
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        currentStatusText.set("Falló configuración de sesión Camera2")
                    }
                },
                cameraHandler
            )
        } catch (e: Exception) {
            currentStatusText.set("Error sesión Camera2: ${e.message}")
        }
    }

    private fun startCamera1Fallback() {
        try {
            manualSensorSupportedCache.set(false)
            activeApiLabel.set("Camera1 Fallback")

            val cam = Camera.open(Camera.CameraInfo.CAMERA_FACING_BACK)
            val params = cam.parameters

            val sizes = params.supportedPreviewSizes?.map { Pair(it.width, it.height) } ?: emptyList()
            if (sizes.isNotEmpty()) {
                supportedSizesCache.set(sizes)
            }

            val reqW = PrefsManager.getWidth(this)
            val reqH = PrefsManager.getHeight(this)
            val chosen = chooseBestSize(sizes, reqW, reqH)
            actualWidth = chosen.first
            actualHeight = chosen.second
            params.setPreviewSize(actualWidth, actualHeight)
            params.previewFormat = ImageFormat.NV21

            val reqFps = if (PrefsManager.isManualFrameDurationEnabled(this)) {
                val fdMs = PrefsManager.getManualFrameDurationMs(this).coerceAtLeast(10f)
                ((1000f / fdMs).toInt().coerceIn(5, 30)) * 1000
            } else {
                PrefsManager.getFps(this) * 1000
            }

            val fpsRanges = params.supportedPreviewFpsRange
            if (!fpsRanges.isNullOrEmpty()) {
                var bestRange = fpsRanges[0]
                var minDiff = Int.MAX_VALUE
                for (r in fpsRanges) {
                    val diff = kotlin.math.abs(r[Camera.Parameters.PREVIEW_FPS_MAX_INDEX] - reqFps)
                    if (diff < minDiff) {
                        minDiff = diff
                        bestRange = r
                    }
                }
                params.setPreviewFpsRange(
                    bestRange[Camera.Parameters.PREVIEW_FPS_MIN_INDEX],
                    bestRange[Camera.Parameters.PREVIEW_FPS_MAX_INDEX]
                )
            }

            val isoValuesRaw = params.get("iso-values") ?: params.get("iso-mode-values")
            if (!isoValuesRaw.isNullOrBlank()) {
                val parsed = isoValuesRaw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                if (parsed.isNotEmpty()) {
                    supportedIsoCache.set(parsed)
                }
            }
            val desiredIso = if (PrefsManager.isManualIsoEnabled(this)) {
                PrefsManager.getManualIsoValue(this).toString()
            } else {
                PrefsManager.getIso(this)
            }
            if (params.get("iso") != null) {
                params.set("iso", desiredIso)
            } else if (params.get("iso-speed") != null) {
                params.set("iso-speed", desiredIso)
            }

            val minExp = params.minExposureCompensation
            val maxExp = params.maxExposureCompensation
            exposureRangeCache.set(Pair(minExp, maxExp))
            val desiredExp = PrefsManager.getExposureStep(this).coerceIn(minExp, maxExp)
            params.exposureCompensation = desiredExp

            val focusModes = params.supportedFocusModes
            if (focusModes != null && focusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) {
                params.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO
            }

            cam.parameters = params
            startSegmenter()

            val bufSize = actualWidth * actualHeight * ImageFormat.getBitsPerPixel(ImageFormat.NV21) / 8
            cam.addCallbackBuffer(ByteArray(bufSize))
            cam.addCallbackBuffer(ByteArray(bufSize))
            cam.setPreviewCallbackWithBuffer(this)

            val st = SurfaceTexture(10)
            dummySurfaceTexture = st
            cam.setPreviewTexture(st)
            cam.startPreview()

            camera1 = cam
            isRunning.set(true)
            val ip = NetworkUtils.getLocalIpAddress()
            currentIpUrl.set("http://$ip:$HTTP_PORT/shot.jpg")
            val initStatus = "Grabando ${actualWidth}x${actualHeight} (${activeApiLabel.get()}) | http://$ip:$HTTP_PORT/shot.jpg"
            currentStatusText.set(initStatus)
            updateNotification(initStatus)
        } catch (e: Exception) {
            val err = "Error cámara: ${e.message}"
            currentStatusText.set(err)
            updateNotification(err)
        }
    }

    private fun startSegmenter() {
        segmenter?.stop()
        val qualityPct = PrefsManager.getQualityPercent(this)
        val bitrate = PrefsManager.computeSafeVideoBitrate(qualityPct)
        val outDir = File(OUTPUT_DIR_PATH)

        segmenter = SeamlessMp4Segmenter(
            outputDir = outDir,
            width = actualWidth,
            height = actualHeight,
            fps = PrefsManager.getFps(this),
            videoBitrate = bitrate,
            onSegmentCompleted = { _ -> },
            onStatsUpdated = { count, info ->
                segmentsRecorded = count
                val ip = NetworkUtils.getLocalIpAddress()
                currentIpUrl.set("http://$ip:$HTTP_PORT/shot.jpg")
                val status = "Grabando ${actualWidth}x${actualHeight} @ ${PrefsManager.getFps(this)}fps | Videos: $count | $info"
                currentStatusText.set(status)
                updateNotification(status)
            }
        ).apply { start() }
    }

    override fun onPreviewFrame(data: ByteArray?, camera: Camera?) {
        if (data == null || camera == null) return
        try {
            segmenter?.submitNv21Frame(data, actualWidth, actualHeight)
            val jpeg = segmenter?.getLatestJpegBytes()
            if (jpeg != null) {
                latestJpegBytes.set(jpeg)
            }
        } catch (_: Exception) {
        } finally {
            camera.addCallbackBuffer(data)
        }
    }

    private fun stopCamera2Only() {
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null

        try {
            cameraDevice?.close()
        } catch (_: Exception) {
        }
        cameraDevice = null

        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        try {
            cameraThread?.quitSafely()
            cameraThread?.join(500)
        } catch (_: Exception) {
        }
        cameraThread = null
        cameraHandler = null
    }

    private fun stopCameraAndRecording() {
        stopCamera2Only()

        try {
            camera1?.setPreviewCallbackWithBuffer(null)
            camera1?.stopPreview()
            camera1?.release()
        } catch (_: Exception) {
        }
        camera1 = null

        try {
            dummySurfaceTexture?.release()
        } catch (_: Exception) {
        }
        dummySurfaceTexture = null

        segmenter?.stop()
        segmenter = null
    }

    private fun chooseBestSize(sizes: List<Pair<Int, Int>>, reqW: Int, reqH: Int): Pair<Int, Int> {
        if (sizes.isEmpty()) return Pair(reqW, reqH)
        sizes.firstOrNull { it.first == reqW && it.second == reqH }?.let { return it }
        return sizes.minByOrNull {
            kotlin.math.abs(it.first - reqW) + kotlin.math.abs(it.second - reqH)
        } ?: Pair(1280, 720)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Grabar Video 15s",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Grabar Video 15s")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSound(null)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }
}
