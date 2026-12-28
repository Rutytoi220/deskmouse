package com.cammouse.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Typeface
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : Activity() {

    companion object {
        private const val TAG = "CamMouse"
        private const val REQ_CAMERA = 1001
        private const val PREFS = "cam_mouse_prefs"
        private const val KEY_HOST = "host_ip"
        private const val KEY_PORT = "udp_port"
        private const val DEFAULT_PORT = 9000

        private const val SHUTTER_MIN_US = 250L
        private const val SHUTTER_MAX_US = 33000L
        private const val DEFAULT_SHUTTER_US = 2000L

        const val EXTRA_MODE_INDEX = "mode_index"
        const val EXTRA_DIRECT_CAM2 = "direct_cam2"

        private val ROTATION_OPTIONS = listOf("Rot: Auto", "Rot: 0°", "Rot: 90°", "Rot: 180°", "Rot: 270°")
    }

    private lateinit var cameraManager: CameraManager
    private var captureModes: List<CaptureModeOption> = emptyList()
    private var selectedModeIndex = 0
    private var currentMode: CaptureModeOption? = null
    private var activeYuvOption: YuvSizeOption? = null

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null

    private val tracker = OpticalTracker(64)
    private val motionCompensator: MotionCompensator = NoOpMotionCompensator()
    private val udpSender = UdpMouseSender()

    // Runtime controls
    @Volatile private var torchOn = false
    @Volatile private var aeTorchFallback = false
    @Volatile private var trackingPaused = false
    @Volatile private var cropWideDownsample = false // false = 1:1 center crop (default)
    @Volatile private var rotationOverrideDeg: Int? = null // null = Auto from SENSOR_ORIENTATION
    @Volatile private var shutterUs = DEFAULT_SHUTTER_US
    @Volatile private var isoValue = 800
    @Volatile private var focusDistanceDiopters = 0f
    @Volatile private var sensitivity = 8.0f
    @Volatile private var confThreshold = OpticalTracker.MIN_CONF_DEFAULT
    @Volatile private var minSharpness = 2.0f
    @Volatile private var minRPeak = OpticalTracker.MIN_RPEAK_DEFAULT
    @Volatile private var invertX = false
    @Volatile private var invertY = false
    @Volatile private var swapXY = false

    private var activeIsoMin = 50
    private var activeIsoMax = 800
    private var activeMinFocusMax = 0f

    private val frameCountWindow = AtomicInteger(0)
    private var lastFpsTimeMs = SystemClock.elapsedRealtime()
    private var lastLogTimeMs = SystemClock.elapsedRealtime()
    private var lastUiTimeMs = 0L
    @Volatile private var measuredFps = 0f
    private val isClosingCamera = AtomicBoolean(false)

    private var lastScrollY = 0f
    private var scrollAccum = 0f

    // UI references
    private lateinit var torchBanner: TextView
    private lateinit var roiPreview: RoiPreviewView
    private lateinit var hudText: TextView
    private lateinit var statusText: TextView
    private lateinit var camSpinner: Spinner
    private lateinit var resSpinner: Spinner
    private lateinit var rotSpinner: Spinner
    private lateinit var torchBtn: Button
    private lateinit var cropBtn: Button
    private lateinit var aeFallbackCheck: CheckBox
    private lateinit var shutterLabel: TextView
    private lateinit var shutterSeek: SeekBar
    private lateinit var isoLabel: TextView
    private lateinit var isoSeek: SeekBar
    private lateinit var focusLabel: TextView
    private lateinit var focusSeek: SeekBar
    private lateinit var sensLabel: TextView
    private lateinit var sensSeek: SeekBar
    private lateinit var confLabel: TextView
    private lateinit var confSeek: SeekBar
    private lateinit var rPeakLabel: TextView
    private lateinit var rPeakSeek: SeekBar
    private lateinit var sharpLabel: TextView
    private lateinit var sharpSeek: SeekBar
    private lateinit var roiSizeBtn: Button
    private lateinit var pauseBtn: Button
    private lateinit var hostInput: EditText
    private lateinit var portInput: EditText
    private lateinit var streamBtn: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        captureModes = CameraInfoHelper.probeAllAndBuildModes(cameraManager)

        selectedModeIndex = when {
            intent?.getBooleanExtra(EXTRA_DIRECT_CAM2, false) == true -> {
                captureModes.indexOfFirst { it.kind == CaptureModeKind.DIRECT_EXPERIMENTAL }.coerceAtLeast(0)
            }
            intent?.hasExtra(EXTRA_MODE_INDEX) == true -> {
                intent.getIntExtra(EXTRA_MODE_INDEX, 0).coerceIn(0, (captureModes.size - 1).coerceAtLeast(0))
            }
            else -> {
                captureModes.indexOfFirst { it.kind == CaptureModeKind.PHYSICAL_SUBCAM && it.effectiveInfo.isFixedFocus }
                    .takeIf { it >= 0 }
                    ?: captureModes.indexOfFirst { it.kind == CaptureModeKind.STANDARD }
                        .coerceAtLeast(0)
            }
        }

        buildUi()
        loadPrefs()

        if (captureModes.isEmpty()) {
            statusText.text = "No rear cameras found!"
            Log.e(TAG, "No rear cameras found")
        }
    }

    override fun onResume() {
        super.onResume()
        startCameraThread()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        } else {
            openSelectedMode()
        }
    }

    override fun onPause() {
        if (torchOn) {
            torchOn = false
            updateTorchUi()
        }
        closeCamera()
        stopCameraThread()
        super.onPause()
    }

    override fun onDestroy() {
        torchOn = false
        closeCamera()
        stopCameraThread()
        udpSender.shutdown()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            openSelectedMode()
        } else {
            statusText.text = "Camera permission denied"
            Log.w(TAG, "Camera permission denied")
        }
    }

    private fun startCameraThread() {
        if (cameraThread != null) return
        val t = HandlerThread("CamMouse-Camera").apply { start() }
        cameraThread = t
        cameraHandler = Handler(t.looper)
    }

    private fun stopCameraThread() {
        cameraThread?.quitSafely()
        try {
            cameraThread?.join(500)
        } catch (_: InterruptedException) {
        }
        cameraThread = null
        cameraHandler = null
    }

    private fun syncControlsToCamera(info: RearCameraInfo) {
        val r = info.isoRange
        activeIsoMin = r?.lower ?: 50
        activeIsoMax = (r?.upper ?: 3200).coerceAtLeast(activeIsoMin + 1)
        isoValue = isoValue.coerceIn(activeIsoMin, activeIsoMax)

        activeMinFocusMax = if (!info.isFixedFocus && info.minFocusDistance > 0f) info.minFocusDistance else 0f
        if (activeMinFocusMax > 0f && focusDistanceDiopters == 0f) {
            // Default to ~15 cm (6.67 diopters) clamped to camera range for AF hovering
            focusDistanceDiopters = (100f / 15f).coerceIn(0f, activeMinFocusMax)
        } else {
            focusDistanceDiopters = focusDistanceDiopters.coerceIn(0f, activeMinFocusMax)
        }

        val yuvOpts = info.availableYuvSizes
        val keepSize = activeYuvOption?.size
        val selectedOpt = yuvOpts.firstOrNull { keepSize != null && it.size.width == keepSize.width && it.size.height == keepSize.height }
            ?: yuvOpts.firstOrNull { it.size.width == 640 && it.size.height == 480 }
            ?: yuvOpts.firstOrNull()
        activeYuvOption = selectedOpt

        runOnUiThread {
            isoSeek.max = activeIsoMax - activeIsoMin
            isoSeek.progress = isoValue - activeIsoMin
            isoLabel.text = "ISO: $isoValue (range $activeIsoMin–$activeIsoMax)"

            focusSeek.isEnabled = activeMinFocusMax > 0f
            focusSeek.max = (activeMinFocusMax * 10f).toInt().coerceAtLeast(1)
            focusSeek.progress = (focusDistanceDiopters * 10f).toInt().coerceIn(0, focusSeek.max)
            focusLabel.text = formatFocusLabel(info)

            val resLabels = yuvOpts.map { it.label() }
            resSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, resLabels)
            val idx = yuvOpts.indexOfFirst { selectedOpt != null && it.size == selectedOpt.size }.coerceAtLeast(0)
            resSpinner.setSelection(idx, false)
        }
    }

    private fun formatFocusLabel(info: RearCameraInfo): String {
        if (info.isFixedFocus || activeMinFocusMax <= 0f) {
            return "Focus: FIXED (${info.minFocusDistance} D)"
        }
        val dist = if (focusDistanceDiopters < 0.05f) "∞" else String.format("%.0f cm", 100f / focusDistanceDiopters)
        return String.format("Focus: %.1f D (~%s) [max %.1f D]", focusDistanceDiopters, dist, activeMinFocusMax)
    }

    private fun activeRotationDeg(info: RearCameraInfo): Int =
        rotationOverrideDeg ?: info.sensorOrientationDeg

    @SuppressLint("MissingPermission")
    private fun openSelectedMode(overrideSize: Size? = null) {
        if (captureModes.isEmpty()) return
        val mode = captureModes[selectedModeIndex]
        val info = mode.effectiveInfo
        currentMode = mode
        if (overrideSize == null) {
            syncControlsToCamera(info)
        }
        closeCamera()
        isClosingCamera.set(false)

        val handler = cameraHandler ?: return
        val opt = if (overrideSize != null) {
            info.availableYuvSizes.firstOrNull { it.size.width == overrideSize.width && it.size.height == overrideSize.height }
                ?: activeYuvOption
        } else {
            activeYuvOption
        }
        val size = opt?.size ?: info.captureSize
        activeYuvOption = opt

        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3)
        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                handleFrame(image, mode, size)
            } catch (e: Exception) {
                Log.e(TAG, "Frame processing error: ${e.message}", e)
            } finally {
                image.close()
            }
        }, handler)
        imageReader = reader

        tracker.reset()
        motionCompensator.reset()
        Log.i(
            TAG,
            "Opening mode=${mode.label} openId=${mode.openCameraId} physId=${mode.physicalCameraId} " +
                "sensorOrient=${info.sensorOrientationDeg}deg rot=${activeRotationDeg(info)}deg " +
                "size=${size.width}x${size.height} crop=${if (cropWideDownsample) "wide" else "1:1"}"
        )
        runOnUiThread {
            statusText.text = "Opening: ${mode.label} ${size.width}x${size.height}..."
        }

        try {
            cameraManager.openCamera(mode.openCameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (isClosingCamera.get()) {
                        device.close()
                        return
                    }
                    cameraDevice = device
                    createCaptureSession(device, reader, mode, size)
                }

                override fun onDisconnected(device: CameraDevice) {
                    Log.w(TAG, "Camera ${mode.openCameraId} disconnected")
                    device.close()
                    if (cameraDevice === device) cameraDevice = null
                }

                override fun onError(device: CameraDevice, error: Int) {
                    Log.e(TAG, "Camera ${mode.openCameraId} onError code=$error")
                    device.close()
                    if (cameraDevice === device) cameraDevice = null
                    runOnUiThread { statusText.text = "Camera error $error on ${mode.openCameraId}" }
                }
            }, handler)
        } catch (e: CameraAccessException) {
            Log.e(TAG, "openCamera(${mode.openCameraId}) CameraAccessException reason=${e.reason}: ${e.message}")
            runOnUiThread { statusText.text = "HAL rejected ${mode.openCameraId}: reason=${e.reason}" }
        } catch (e: Exception) {
            Log.e(TAG, "openCamera(${mode.openCameraId}) failed: ${e.javaClass.simpleName}: ${e.message}")
            runOnUiThread { statusText.text = "openCamera failed: ${e.javaClass.simpleName}" }
        }
    }

    private fun createCaptureSession(
        device: CameraDevice,
        reader: ImageReader,
        mode: CaptureModeOption,
        size: Size,
    ) {
        val handler = cameraHandler ?: return
        val executor = Executor { cmd -> handler.post(cmd) }
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (cameraDevice == null || isClosingCamera.get()) {
                    session.close()
                    return
                }
                captureSession = session
                applyCaptureRequest(mode)
                runOnUiThread {
                    statusText.text = "Live: ${mode.label} ${size.width}x${size.height} rot=${activeRotationDeg(mode.effectiveInfo)}°"
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                Log.e(TAG, "Session configure failed for mode=${mode.label} ${size.width}x${size.height}")
                runOnUiThread { statusText.text = "Session configure failed" }
            }
        }

        try {
            val outCfg = OutputConfiguration(reader.surface)
            if (mode.physicalCameraId != null) {
                outCfg.setPhysicalCameraId(mode.physicalCameraId)
            }
            val sessionCfg = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(outCfg),
                executor,
                callback,
            )
            device.createCaptureSession(sessionCfg)
        } catch (e: Exception) {
            Log.e(TAG, "createCaptureSession failed: ${e.javaClass.simpleName}: ${e.message}")
            runOnUiThread { statusText.text = "Session error: ${e.javaClass.simpleName}" }
        }
    }

    private fun applyCaptureRequest(mode: CaptureModeOption? = currentMode) {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val reader = imageReader ?: return
        val activeMode = mode ?: return
        val cam = activeMode.effectiveInfo
        val handler = cameraHandler ?: return

        try {
            val physId = activeMode.physicalCameraId
            val req = if (physId != null) {
                device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD, setOf(physId))
            } else {
                device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            }

            req.addTarget(reader.surface)

            req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            if (!cam.isFixedFocus && cam.minFocusDistance > 0f) {
                req.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDistanceDiopters.coerceIn(0f, cam.minFocusDistance))
            }

            if (cam.hasOis) {
                req.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
                if (physId != null && cam.physicalRequestKeys.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE)) {
                    req.setPhysicalCameraKey(
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF,
                        physId,
                    )
                }
            }
            req.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            if (physId != null && cam.physicalRequestKeys.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE)) {
                req.setPhysicalCameraKey(
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
                    physId,
                )
            }

            if (cam.hasNrOff) {
                req.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
            } else if (cam.hasNrFast) {
                req.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
            }

            if (cam.hasEdgeOff) {
                req.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
            } else if (cam.hasEdgeFast) {
                req.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST)
            }

            if (activeMode.zoomRatio != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                req.set(CaptureRequest.CONTROL_ZOOM_RATIO, activeMode.zoomRatio)
            }

            cam.bestFpsRange?.let {
                req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
            }

            val useAeOff = cam.hasAeOff && !(torchOn && aeTorchFallback)
            if (useAeOff) {
                req.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                val expNs = clampExposureNs(shutterUs * 1000L, cam)
                val iso = clampIso(isoValue, cam)
                req.set(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs)
                req.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                val minDur = activeYuvOption?.minFrameDurationNs ?: cam.minFrameDurationNs
                if (minDur in 1 until 33_333_333L) {
                    req.set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(minDur, expNs))
                }
            } else {
                req.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }

            if (cam.hasFlash && torchOn) {
                req.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
            } else {
                req.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            }

            session.setRepeatingRequest(req.build(), null, handler)
        } catch (e: Exception) {
            Log.e(TAG, "applyCaptureRequest failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun closeCamera() {
        isClosingCamera.set(true)
        try { captureSession?.stopRepeating() } catch (_: Exception) {}
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
    }

    private fun handleFrame(image: android.media.Image, mode: CaptureModeOption, size: Size) {
        val nowMs = SystemClock.elapsedRealtime()
        val frames = frameCountWindow.incrementAndGet()
        val fpsElapsed = nowMs - lastFpsTimeMs
        if (fpsElapsed >= 1000L) {
            measuredFps = frames * 1000f / fpsElapsed.toFloat()
            frameCountWindow.set(0)
            lastFpsTimeMs = nowMs
        }

        val res = tracker.process(
            image = image,
            cropWideDownsample = cropWideDownsample,
            minSharpness = minSharpness,
            minStddev = OpticalTracker.MIN_STDDEV_DEFAULT,
            confThreshold = confThreshold,
            minRPeak = minRPeak,
        )

        // Auto-rotate from sensor orientation into natural portrait axes
        val rotDeg = activeRotationDeg(mode.effectiveInfo)
        val (rotDx, rotDy) = OpticalTracker.rotateDelta(res.dx, res.dy, rotDeg)

        var dx = if (swapXY) rotDy else rotDx
        var dy = if (swapXY) rotDx else rotDy
        if (invertX) dx = -dx
        if (invertY) dy = -dy

        val tsNs = image.timestamp
        val compensated = motionCompensator.compensate(
            MotionSample(dx * sensitivity, dy * sensitivity, res.confidence, tsNs)
        )

        val gated = trackingPaused || res.gateReason != "ok"
        val outDx = if (gated) 0f else compensated.dx
        val outDy = if (gated) 0f else compensated.dy

        if (!gated && (outDx != 0f || outDy != 0f)) {
            udpSender.sendMotion(outDx, outDy, res.confidence, tsNs)
        }

        if (nowMs - lastLogTimeMs >= 500L) {
            lastLogTimeMs = nowMs
            Log.i(
                TAG,
                String.format(
                    "fps=%.1f camId=%s res=%dx%d crop=%d/%d rot=%d sharp=%.1f std=%.1f psr=%.1f rPeak=%.2f " +
                        "conf=%.3f gate=%s dx=%.2f dy=%.2f latencyMs=%.2f torch=%s pkts=%d",
                    measuredFps,
                    mode.effectiveInfo.id,
                    size.width,
                    size.height,
                    res.roiSize,
                    res.cropSidePx,
                    rotDeg,
                    res.sharpness,
                    res.stddev,
                    res.psr,
                    res.rPeak,
                    res.confidence,
                    if (trackingPaused) "paused" else res.gateReason,
                    dx,
                    dy,
                    res.latencyMs,
                    if (torchOn) "ON" else "OFF",
                    udpSender.getPacketCount(),
                ),
            )
        }

        if (nowMs - lastUiTimeMs >= 50L) {
            lastUiTimeMs = nowMs
            val roiCopy = res.roiGray.copyOf()
            val roiSz = res.roiSize
            runOnUiThread {
                roiPreview.updateGray(roiCopy, roiSz)
                hudText.text = String.format(
                    "FPS:%.1f %dx%d rot:%d° crop:%d/%d\n" +
                        "Sharp:%.1f(>=%.1f) Std:%.1f\n" +
                        "Conf:%.2f Rp:%.2f [%s]\n" +
                        "d:%+.2f,%+.2f Lat:%.2fms Pkt:%d",
                    measuredFps,
                    size.width,
                    size.height,
                    rotDeg,
                    roiSz,
                    res.cropSidePx,
                    res.sharpness,
                    minSharpness,
                    res.stddev,
                    res.confidence,
                    res.rPeak,
                    if (trackingPaused) "paused" else res.gateReason,
                    dx,
                    dy,
                    res.latencyMs,
                    udpSender.getPacketCount(),
                )
            }
        }
    }

    private fun clampExposureNs(desiredNs: Long, cam: RearCameraInfo): Long {
        val r = cam.exposureRangeNs ?: return desiredNs
        return desiredNs.coerceIn(r.lower, r.upper)
    }

    private fun clampIso(desired: Int, cam: RearCameraInfo): Int {
        val r = cam.isoRange ?: return desired
        return desired.coerceIn(r.lower, r.upper)
    }

    private fun updateTorchUi() {
        runOnUiThread {
            torchBanner.visibility = if (torchOn) View.VISIBLE else View.GONE
            torchBtn.text = if (torchOn) "Torch: ON" else "Torch: OFF"
            torchBtn.setBackgroundColor(if (torchOn) Color.parseColor("#B71C1C") else Color.parseColor("#37474F"))
        }
    }

    private fun loadPrefs() {
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        hostInput.setText(prefs.getString(KEY_HOST, ""))
        portInput.setText(prefs.getInt(KEY_PORT, DEFAULT_PORT).toString())
    }

    private fun savePrefs(host: String, port: Int) {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_HOST, host)
            .putInt(KEY_PORT, port)
            .apply()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#111317"))
        }

        torchBanner = TextView(this).apply {
            text = "TORCH ON - HEAT SAFETY: MONITOR PHONE TEMP"
            setBackgroundColor(Color.parseColor("#D32F2F"))
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(16, 10, 16, 10)
            visibility = View.GONE
        }
        root.addView(torchBanner, matchWrap())

        val scroll = ScrollView(this)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18, 8, 18, 8)
        }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val topRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        roiPreview = RoiPreviewView(this)
        topRow.addView(roiPreview, LinearLayout.LayoutParams(dp(96), dp(96)))

        val hudCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), 0, 0, 0)
        }
        hudText = makeText("Waiting for frames...", 11f, "#E3F2FD").apply {
            typeface = Typeface.MONOSPACE
        }
        statusText = makeText("Initializing...", 10f, "#90CAF9")
        hudCol.addView(hudText)
        hudCol.addView(statusText)
        topRow.addView(hudCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        body.addView(topRow)

        camSpinner = Spinner(this).apply {
            setBackgroundColor(Color.parseColor("#263238"))
            val labels = if (captureModes.isEmpty()) listOf("No rear camera") else captureModes.map { it.label }
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, labels)
            setSelection(selectedModeIndex)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    if (captureModes.isNotEmpty() && pos != selectedModeIndex) {
                        selectedModeIndex = pos
                        openSelectedMode()
                    }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        body.addView(camSpinner, matchWrap(topMargin = dp(6)))

        // Resolution + Rotation selector row
        val rrRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        resSpinner = Spinner(this).apply {
            setBackgroundColor(Color.parseColor("#263238"))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    val mode = currentMode ?: return
                    val opts = mode.effectiveInfo.availableYuvSizes
                    val chosen = opts.getOrNull(pos) ?: return
                    if (chosen.size != activeYuvOption?.size) {
                        openSelectedMode(overrideSize = chosen.size)
                    }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        rotSpinner = Spinner(this).apply {
            setBackgroundColor(Color.parseColor("#263238"))
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, ROTATION_OPTIONS)
            setSelection(0)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    rotationOverrideDeg = when (pos) {
                        1 -> 0
                        2 -> 90
                        3 -> 180
                        4 -> 270
                        else -> null
                    }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        rrRow.addView(resSpinner, weightParam())
        rrRow.addView(rotSpinner, weightParam(leftMargin = dp(6)))
        body.addView(rrRow, matchWrap(topMargin = dp(6)))

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        torchBtn = makeButton("Torch: OFF", "#37474F") {
            torchOn = !torchOn
            updateTorchUi()
            applyCaptureRequest()
        }
        cropBtn = makeButton("Crop: 1:1", "#00695C") {
            cropWideDownsample = !cropWideDownsample
            cropBtn.text = if (cropWideDownsample) "Crop: Wide" else "Crop: 1:1"
            cropBtn.setBackgroundColor(
                if (cropWideDownsample) Color.parseColor("#37474F") else Color.parseColor("#00695C")
            )
            tracker.reset()
        }
        roiSizeBtn = makeButton("ROI: 64", "#37474F") {
            val next = if (tracker.getRoiSize() == 64) 96 else 64
            tracker.setRoiSize(next)
            roiSizeBtn.text = "ROI: $next"
        }
        pauseBtn = makeButton("Pause", "#37474F") {
            trackingPaused = !trackingPaused
            pauseBtn.text = if (trackingPaused) "Resume" else "Pause"
            pauseBtn.setBackgroundColor(
                if (trackingPaused) Color.parseColor("#E65100") else Color.parseColor("#37474F")
            )
        }
        btnRow.addView(torchBtn, weightParam())
        btnRow.addView(cropBtn, weightParam(leftMargin = dp(4)))
        btnRow.addView(roiSizeBtn, weightParam(leftMargin = dp(4)))
        btnRow.addView(pauseBtn, weightParam(leftMargin = dp(4)))
        body.addView(btnRow, matchWrap(topMargin = dp(6)))

        aeFallbackCheck = CheckBox(this).apply {
            text = "AE_MODE_ON + TORCH fallback"
            setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, checked ->
                aeTorchFallback = checked
                applyCaptureRequest()
            }
        }
        body.addView(aeFallbackCheck)

        shutterLabel = makeText(String.format("Shutter: %.2f ms", shutterUs / 1000f), 11f, "#ECEFF1")
        shutterSeek = SeekBar(this).apply {
            max = (SHUTTER_MAX_US - SHUTTER_MIN_US).toInt()
            progress = (shutterUs - SHUTTER_MIN_US).toInt()
            setOnSeekBarChangeListener(simpleSeek { p ->
                shutterUs = SHUTTER_MIN_US + p
                shutterLabel.text = String.format("Shutter: %.2f ms", shutterUs / 1000f)
                applyCaptureRequest()
            })
        }
        body.addView(shutterLabel)
        body.addView(shutterSeek)

        isoLabel = makeText("ISO: $isoValue", 11f, "#ECEFF1")
        isoSeek = SeekBar(this).apply {
            max = activeIsoMax - activeIsoMin
            progress = (isoValue - activeIsoMin).coerceIn(0, max)
            setOnSeekBarChangeListener(simpleSeek { p ->
                isoValue = activeIsoMin + p
                isoLabel.text = "ISO: $isoValue (range $activeIsoMin–$activeIsoMax)"
                applyCaptureRequest()
            })
        }
        body.addView(isoLabel)
        body.addView(isoSeek)

        focusLabel = makeText("Focus: -", 11f, "#ECEFF1")
        focusSeek = SeekBar(this).apply {
            max = 100
            progress = 0
            setOnSeekBarChangeListener(simpleSeek { p ->
                if (activeMinFocusMax > 0f) {
                    focusDistanceDiopters = (p / 10f).coerceIn(0f, activeMinFocusMax)
                    currentMode?.effectiveInfo?.let { focusLabel.text = formatFocusLabel(it) }
                    applyCaptureRequest()
                }
            })
        }
        body.addView(focusLabel)
        body.addView(focusSeek)

        // Sensitivity slider (1.0x to 80.0x)
        sensLabel = makeText(String.format("Sensitivity: %.1fx", sensitivity), 11f, "#ECEFF1")
        sensSeek = SeekBar(this).apply {
            max = 790
            progress = ((sensitivity - 1.0f) * 10f).toInt().coerceIn(0, 790)
            setOnSeekBarChangeListener(simpleSeek { p ->
                sensitivity = 1.0f + p / 10f
                sensLabel.text = String.format("Sensitivity: %.1fx", sensitivity)
            })
        }
        body.addView(sensLabel)
        body.addView(sensSeek)

        confLabel = makeText(String.format("Confidence Gate: %.2f", confThreshold), 11f, "#ECEFF1")
        confSeek = SeekBar(this).apply {
            max = 90
            progress = (confThreshold * 100f).toInt().coerceIn(0, 90)
            setOnSeekBarChangeListener(simpleSeek { p ->
                confThreshold = p / 100f
                confLabel.text = String.format("Confidence Gate: %.2f", confThreshold)
            })
        }
        body.addView(confLabel)
        body.addView(confSeek)

        rPeakLabel = makeText(String.format("rPeak Gate: %.2f", minRPeak), 11f, "#ECEFF1")
        rPeakSeek = SeekBar(this).apply {
            max = 150 // 1.00 .. 2.50
            progress = ((minRPeak - 1.0f) * 100f).toInt().coerceIn(0, 150)
            setOnSeekBarChangeListener(simpleSeek { p ->
                minRPeak = 1.0f + p / 100f
                rPeakLabel.text = String.format("rPeak Gate: %.2f", minRPeak)
            })
        }
        body.addView(rPeakLabel)
        body.addView(rPeakSeek)

        sharpLabel = makeText(String.format("Min Sharpness Floor: %.1f", minSharpness), 11f, "#ECEFF1")
        sharpSeek = SeekBar(this).apply {
            max = 200
            progress = (minSharpness * 10f).toInt().coerceIn(0, 200)
            setOnSeekBarChangeListener(simpleSeek { p ->
                minSharpness = p / 10f
                sharpLabel.text = String.format("Min Sharpness Floor: %.1f", minSharpness)
            })
        }
        body.addView(sharpLabel)
        body.addView(sharpSeek)

        val axisRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        axisRow.addView(CheckBox(this).apply {
            text = "Inv X"; setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, c -> invertX = c }
        }, weightParam())
        axisRow.addView(CheckBox(this).apply {
            text = "Inv Y"; setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, c -> invertY = c }
        }, weightParam())
        axisRow.addView(CheckBox(this).apply {
            text = "Swap XY"; setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, c -> swapXY = c }
        }, weightParam())
        body.addView(axisRow)

        val netRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        hostInput = EditText(this).apply {
            hint = "PC IP"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            setSingleLine(true)
        }
        portInput = EditText(this).apply {
            hint = "9000"
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            setSingleLine(true)
        }
        streamBtn = makeButton("Start UDP", "#1565C0") {
            if (udpSender.isRunning()) {
                udpSender.stop()
                streamBtn.text = "Start UDP"
                streamBtn.setBackgroundColor(Color.parseColor("#1565C0"))
            } else {
                val host = hostInput.text.toString().trim()
                val port = portInput.text.toString().toIntOrNull() ?: DEFAULT_PORT
                if (host.isEmpty()) {
                    statusText.text = "Enter host IP first"
                    return@makeButton
                }
                savePrefs(host, port)
                udpSender.start(host, port) { ok, msg ->
                    runOnUiThread {
                        statusText.text = msg
                        if (ok) {
                            streamBtn.text = "Stop UDP"
                            streamBtn.setBackgroundColor(Color.parseColor("#2E7D32"))
                        }
                    }
                }
            }
        }
        netRow.addView(hostInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f))
        netRow.addView(portInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        netRow.addView(streamBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f))
        body.addView(netRow, matchWrap(topMargin = dp(6)))

        val padRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(6), dp(8), dp(8))
        }
        val lmbZone = makeTouchButton("LEFT CLICK", "#1E293B", "#2563EB", UdpMouseSender.BTN_LMB)
        val rmbZone = makeTouchButton("RIGHT CLICK", "#1E293B", "#2563EB", UdpMouseSender.BTN_RMB)
        val scrollZone = TextView(this).apply {
            text = "S\nC\nR\nO\nL\nL"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#B0BEC5"))
            setBackgroundColor(Color.parseColor("#1A237E"))
            textSize = 11f
            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        lastScrollY = ev.y
                        scrollAccum = 0f
                        v.setBackgroundColor(Color.parseColor("#3949AB"))
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = lastScrollY - ev.y
                        lastScrollY = ev.y
                        scrollAccum += dy / dp(18).toFloat()
                        if (kotlin.math.abs(scrollAccum) >= 0.25f) {
                            udpSender.sendScroll(scrollAccum)
                            scrollAccum = 0f
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.setBackgroundColor(Color.parseColor("#1A237E"))
                        true
                    }
                    else -> false
                }
            }
        }
        padRow.addView(lmbZone, LinearLayout.LayoutParams(0, dp(104), 2f))
        padRow.addView(rmbZone, LinearLayout.LayoutParams(0, dp(104), 2f).apply { leftMargin = dp(6) })
        padRow.addView(scrollZone, LinearLayout.LayoutParams(dp(56), dp(104)).apply { leftMargin = dp(6) })
        root.addView(padRow, matchWrap())

        setContentView(root)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun makeTouchButton(label: String, idleHex: String, activeHex: String, mask: Int): TextView {
        val idle = Color.parseColor(idleHex)
        val active = Color.parseColor(activeHex)
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            setBackgroundColor(idle)
            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.setBackgroundColor(active)
                        udpSender.setButton(mask, true)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.setBackgroundColor(idle)
                        udpSender.setButton(mask, false)
                        true
                    }
                    else -> false
                }
            }
        }
    }

    private fun makeText(text: String, sp: Float, hexColor: String): TextView =
        TextView(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            setTextColor(Color.parseColor(hexColor))
        }

    private fun makeButton(text: String, hexBg: String, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            isAllCaps = false
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor(hexBg))
            setOnClickListener { onClick() }
        }

    private fun simpleSeek(onChange: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
            if (fromUser) onChange(progress)
        }
        override fun onStartTrackingTouch(seekBar: SeekBar?) {}
        override fun onStopTrackingTouch(seekBar: SeekBar?) {}
    }

    private fun matchWrap(topMargin: Int = 0) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            this.topMargin = topMargin
        }

    private fun weightParam(leftMargin: Int = 0) =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            this.leftMargin = leftMargin
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
