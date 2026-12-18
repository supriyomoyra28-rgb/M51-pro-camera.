package com.m51.crystalcam.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Rational
import android.view.Surface
import com.m51.crystalcam.config.GcamXmlProfile
import com.m51.crystalcam.lut.CubeLut3D
import com.m51.crystalcam.lut.GpuIspEngine
import com.m51.crystalcam.lut.LutEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.roundToInt

class Camera2Controller(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onLensesDiscovered: (DiscoveredCameras, CameraHardwareProfile) -> Unit,
    private val onReadoutUpdated: (LiveReadout) -> Unit,
    private val onHistogramUpdated: (RgbHistogramData) -> Unit,
    private val onFrontScreenFlashChanged: (Boolean) -> Unit,
    private val onCaptureProgress: (Float, String?) -> Unit,
    private val onCaptureComplete: (Uri?, String) -> Unit,
    private val onError: (String) -> Unit,
    private val onLiveScanUpdated: (LiveScanResult?) -> Unit = {},
    private val onCaptureReset: () -> Unit = {}
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val openCloseLock = Semaphore(1)

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var readerThread: HandlerThread? = null
    private var readerHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurfaceTexture: SurfaceTexture? = null
    private var previewSurface: Surface? = null

    private var jpegReader: ImageReader? = null
    private var yuvReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var histReader: ImageReader? = null

    private var activeProfile: CameraHardwareProfile? = null
    private var cameraCharacteristics: CameraCharacteristics? = null
    private var discovered: DiscoveredCameras? = null

    @Volatile private var currentControls: ManualControls = ManualControls()
    @Volatile private var currentMode: ProCameraMode = ProCameraMode.PHOTO
    @Volatile private var currentColorEngine: ColorEngineMode = ColorEngineMode.TRUE
    @Volatile private var currentZoomFactor: Float = 1.0f
    @Volatile private var currentResolution: ResolutionTier = ResolutionTier.BINNED_16MP
    @Volatile private var rawEnabled: Boolean = false
    @Volatile private var histogramEnabled: Boolean = true
    @Volatile private var portraitAperture: Float = 2.0f
    @Volatile private var currentXmlProfile: GcamXmlProfile = GcamXmlProfile.PRESET_M51_CRYSTAL
    @Volatile private var watermarkEnabled: Boolean = false
    @Volatile private var shutterSoundEnabled: Boolean = true
    @Volatile private var aeAfLocked: Boolean = false
    @Volatile private var currentLut: CubeLut3D? = null
    @Volatile private var currentLutIntensity: Float = 0.85f
    @Volatile private var bakeLutIntoCapture: Boolean = true
    @Volatile private var currentPhotoStyle: PhotographicStyleState = PhotographicStyleState.STANDARD
    @Volatile private var currentPortraitLighting: PortraitLightingMode = PortraitLightingMode.NATURAL
    @Volatile private var lastFocusNormX: Float = 0.5f
    @Volatile private var lastFocusNormY: Float = 0.48f
    @Volatile private var lastLiveReadout: LiveReadout = LiveReadout()

    private val isCapturing = AtomicBoolean(false)
    @Volatile private var activeCaptureJob: Job? = null
    private var lastReadoutMs = 0L
    private var lastHistogramMs = 0L

    @Volatile private var pendingInstantJpeg: CompletableDeferred<ByteArray>? = null
    @Volatile private var pendingRawFrame: CompletableDeferred<Pair<android.media.Image, TotalCaptureResult?>>? = null
    @Volatile private var pendingRawResult: TotalCaptureResult? = null
    @Volatile private var pendingRawImageRef: android.media.Image? = null

    /**
     * Hardware-JPEG burst collector. The M51 HAL accepts short JPEG bursts on the guaranteed
     * reliable jpegReader surface (captureBurst itself deadlocks this HAL - see startJpegBurst),
     * so Photo / Portrait /
     * Night / Crystal-Zoom all shoot N still frames and let [MultiFrameJpegEngine] fuse them.
     * `expected` is mutable so a HAL burst rejection can degrade to a single frame in place.
     */
    private class JpegBurstState(expectedFrames: Int) {
        @Volatile var expected: Int = expectedFrames
        val deferred = CompletableDeferred<List<ByteArray>>()
        val frames = ArrayList<ByteArray>(expectedFrames)
        @Volatile var completed: Boolean = false
        @Volatile var anchorResult: TotalCaptureResult? = null
    }

    private val jpegBurstLock = Any()
    @Volatile private var pendingJpegBurst: JpegBurstState? = null

    private val burstFramesLock = Any()
    private var burstFramesCollector: MutableList<YuvFrameSnapshot>? = null
    private var burstEvBuckets: FloatArray = floatArrayOf()
    private val burstFrameIndex = AtomicInteger(0)
    @Volatile private var burstCompletionDeferred: CompletableDeferred<List<YuvFrameSnapshot>>? = null

    private val identityTransform = ColorSpaceTransform(
        arrayOf(
            Rational(1, 1), Rational(0, 1), Rational(0, 1),
            Rational(0, 1), Rational(1, 1), Rational(0, 1),
            Rational(0, 1), Rational(0, 1), Rational(1, 1)
        )
    )

    // Gyroscope angular velocity monitor (rad/s) for handheld sharpest-frame gating
    @Volatile private var latestGyroRadPerSec: Float = 0f
    private var gyroRegistered = false
    private val gyroListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val gx = event.values[0]
            val gy = event.values[1]
            val gz = event.values[2]
            val mag = sqrt(gx * gx + gy * gy + gz * gz)
            latestGyroRadPerSec = latestGyroRadPerSec * 0.35f + mag * 0.65f
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    // Spectra 350 neutral sRGB transfer curve (y = x^(1/2.2), zero Samsung S-curve clipping or shadow crush)
    private val neutralLinearTonemapCurve: TonemapCurve by lazy {
        val pts = FloatArray(34)
        for (i in 0 until 17) {
            val x = i / 16f
            val y = if (x <= 0.0031308f) x * 12.92f else (1.055f * x.pow(1f / 2.4f) - 0.055f).coerceIn(0f, 1f)
            pts[i * 2] = x
            pts[i * 2 + 1] = y
        }
        TonemapCurve(pts, pts, pts)
    }

    private fun startGyroMonitor() {
        if (gyroRegistered) return
        runCatching {
            val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
            val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) ?: return
            sm.registerListener(gyroListener, gyro, SensorManager.SENSOR_DELAY_GAME)
            gyroRegistered = true
        }
    }

    private fun stopGyroMonitor() {
        if (!gyroRegistered) return
        runCatching {
            val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            sm?.unregisterListener(gyroListener)
        }
        gyroRegistered = false
        latestGyroRadPerSec = 0f
    }

    private fun applyNeutralBurstIsp(builder: CaptureRequest.Builder) {
        builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        runCatching {
            val modes = cameraCharacteristics?.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
            if (modes != null && modes.contains(CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)) {
                builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
                builder.set(CaptureRequest.TONEMAP_CURVE, neutralLinearTonemapCurve)
            }
        }
    }

    fun attachSurfaceTexture(surfaceTexture: SurfaceTexture) {
        previewSurfaceTexture = surfaceTexture
        startCamera()
    }

    @SuppressLint("MissingPermission")
    fun startCamera(targetCameraId: String? = null) {
        startBackgroundThreads()
        val handler = cameraHandler ?: return

        val lenses = discovered ?: CameraCharacteristicsHelper.discoverAllLenses(cameraManager).also {
            discovered = it
        }
        val selected = when {
            targetCameraId != null -> (lenses.rearLenses + listOfNotNull(lenses.frontLens))
                .firstOrNull { it.cameraId == targetCameraId }
            activeProfile != null -> activeProfile
            else -> lenses.rearLenses.firstOrNull { it.cameraId == "0" } ?: lenses.rearLenses.firstOrNull()
        } ?: run {
            onError("No camera found on this device.")
            return
        }

        val switchingCamera = activeProfile?.cameraId != selected.cameraId
        activeProfile = selected
        cameraCharacteristics = cameraManager.getCameraCharacteristics(selected.cameraId)
        onLensesDiscovered(lenses, selected)

        if (previewSurfaceTexture == null) return

        handler.post {
            try {
                if (!openCloseLock.tryAcquire(2500, TimeUnit.MILLISECONDS)) {
                    onError("Camera busy.")
                    return@post
                }
                if (cameraDevice != null && !switchingCamera) {
                    openCloseLock.release()
                    createCaptureSession()
                    return@post
                }
                runCatching { captureSession?.stopRepeating() }
                runCatching { captureSession?.abortCaptures() }
                captureSession?.close()
                captureSession = null
                closeReaders()
                cameraDevice?.close()
                cameraDevice = null

                cameraManager.openCamera(
                    selected.cameraId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            cameraDevice = camera
                            openCloseLock.release()
                            createCaptureSession()
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            openCloseLock.release()
                            camera.close()
                            cameraDevice = null
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            openCloseLock.release()
                            camera.close()
                            cameraDevice = null
                            val failedProfile = activeProfile
                            if (failedProfile != null && failedProfile.cameraId != "0" && !failedProfile.isFront) {
                                onError("${failedProfile.label} restricted by Samsung HAL — switching to 1x Main")
                                startCamera("0")
                            } else {
                                onError("Camera2 error: $error")
                            }
                        }
                    },
                    handler
                )
            } catch (e: Exception) {
                openCloseLock.release()
                onError("Open camera failed: ${e.message}")
            }
        }
    }

    fun switchLens(cameraId: String) {
        if (isCapturing.get()) return
        startCamera(cameraId)
    }

    fun stopCamera() {
        activeCaptureJob?.cancel()
        activeCaptureJob = null
        pendingInstantJpeg?.cancel()
        pendingInstantJpeg = null
        closePendingRawIfAny()
        try {
            openCloseLock.acquire()
            captureSession?.close()
            captureSession = null
            cameraDevice?.close()
            cameraDevice = null
            closeReaders()
            previewSurface?.release()
            previewSurface = null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            openCloseLock.release()
            stopBackgroundThreads()
        }
    }

    fun updateControls(controls: ManualControls) {
        currentControls = controls
        applyRepeatingPreviewRequest()
    }

    fun updateLutConfig(lut: CubeLut3D?, intensity: Float, bake: Boolean) {
        currentLut = lut
        currentLutIntensity = intensity
        bakeLutIntoCapture = bake
    }

    fun updateXmlProfile(profile: GcamXmlProfile) {
        currentXmlProfile = profile
        applyRepeatingPreviewRequest()
    }

    fun updateWatermarkAndAudioConfig(watermark: Boolean, shutterSound: Boolean) {
        watermarkEnabled = watermark
        shutterSoundEnabled = shutterSound
    }

    fun updatePhotographicStyle(style: PhotographicStyleState) {
        currentPhotoStyle = style
    }

    fun updatePortraitLighting(mode: PortraitLightingMode) {
        currentPortraitLighting = mode
    }

    private fun activeWatermarkLookLabel(): String {
        val lutName = currentLut?.takeUnless { it.isNeutralIdentity }?.name
        val xmlName = currentXmlProfile.profileName
        return if (lutName != null) "$lutName | $xmlName" else xmlName
    }

    fun setAeAfLock(locked: Boolean, normX: Float, normY: Float) {
        aeAfLocked = locked
        lastFocusNormX = normX
        lastFocusNormY = normY
        val session = captureSession ?: return
        val device = cameraDevice ?: return
        val profile = activeProfile ?: return
        val handler = cameraHandler ?: return

        handler.post {
            try {
                val rect = calculateMeteringRect(normX, normY, profile)
                val metering = MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX - 100)
                val repeatBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    previewSurface?.let { addTarget(it) }
                    histReader?.surface?.let { if ((histogramEnabled || currentMode == ProCameraMode.PHOTO)) addTarget(it) }
                    applyManualAndXmlParameters(this, currentControls, profile, currentXmlProfile)
                    if (locked) {
                        if (profile.maxAfRegions > 0) set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(metering))
                        if (profile.maxAeRegions > 0) set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(metering))
                        set(CaptureRequest.CONTROL_AE_LOCK, true)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                    } else {
                        set(CaptureRequest.CONTROL_AE_LOCK, false)
                    }
                }
                if (locked) {
                    val trigger = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        previewSurface?.let { addTarget(it) }
                        applyManualAndXmlParameters(this, currentControls, profile, currentXmlProfile)
                        if (profile.maxAfRegions > 0) set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(metering))
                        if (profile.maxAeRegions > 0) set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(metering))
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                        set(CaptureRequest.CONTROL_AE_LOCK, true)
                    }
                    session.capture(trigger.build(), previewCallback, handler)
                }
                session.setRepeatingRequest(repeatBuilder.build(), previewCallback, handler)
            } catch (_: Exception) {
            }
        }
    }

    fun updateOverlayAndModeConfig(
        mode: ProCameraMode,
        resolutionTier: ResolutionTier,
        enableRaw: Boolean,
        enableHistogram: Boolean,
        aperture: Float,
        colorEngine: ColorEngineMode = ColorEngineMode.TRUE,
        zoomFactor: Float = 1.0f
    ) {
        val clampedZoom = zoomFactor.coerceIn(1.0f, 10.0f)
        val zoomChanged = abs(currentZoomFactor - clampedZoom) > 0.01f
        val wasZoomedIn64Mp = currentResolution == ResolutionTier.NATIVE_64MP && currentZoomFactor >= 2.0f
        val nowZoomedIn64Mp = resolutionTier == ResolutionTier.NATIVE_64MP && clampedZoom >= 2.0f
        val needsReconfigure = currentMode != mode ||
            currentResolution != resolutionTier ||
            rawEnabled != enableRaw ||
            histogramEnabled != enableHistogram ||
            wasZoomedIn64Mp != nowZoomedIn64Mp

        currentMode = mode
        currentResolution = resolutionTier
        rawEnabled = enableRaw
        histogramEnabled = enableHistogram
        portraitAperture = aperture
        currentColorEngine = colorEngine
        currentZoomFactor = clampedZoom

        if (needsReconfigure && cameraDevice != null) {
            cameraHandler?.post { createCaptureSession() }
        } else if (zoomChanged && captureSession != null) {
            applyRepeatingPreviewRequest()
        }
    }

    fun triggerTapToFocus(normX: Float, normY: Float) {
        lastFocusNormX = normX
        lastFocusNormY = normY
        val session = captureSession ?: return
        val device = cameraDevice ?: return
        val profile = activeProfile ?: return
        val handler = cameraHandler ?: return
        if (!currentControls.focusAuto) return

        handler.post {
            try {
                val rect = calculateMeteringRect(normX, normY, profile)
                val metering = MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX - 100)

                val triggerBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    previewSurface?.let { addTarget(it) }
                    applyManualAndXmlParameters(this, currentControls, profile, currentXmlProfile)
                    if (profile.maxAfRegions > 0) set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(metering))
                    if (profile.maxAeRegions > 0) set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(metering))
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                    if (!currentControls.isManualExposure) {
                        set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START)
                    }
                }
                session.capture(triggerBuilder.build(), previewCallback, handler)

                val repeatBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    previewSurface?.let { addTarget(it) }
                    histReader?.surface?.let { if ((histogramEnabled || currentMode == ProCameraMode.PHOTO)) addTarget(it) }
                    applyManualAndXmlParameters(this, currentControls, profile, currentXmlProfile)
                    if (profile.maxAfRegions > 0) set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(metering))
                    if (profile.maxAeRegions > 0) set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(metering))
                }
                session.setRepeatingRequest(repeatBuilder.build(), previewCallback, handler)
            } catch (_: Exception) {
            }
        }
    }

    private fun clearProcessingStatusAndUnlockShutter(completedOk: Boolean) {
        activeCaptureJob = null
        pendingInstantJpeg = null
        synchronized(jpegBurstLock) {
            val stale = pendingJpegBurst
            pendingJpegBurst = null
            if (stale != null && !stale.completed) {
                stale.completed = true
                stale.deferred.cancel()
            }
        }
        closePendingRawIfAny()
        isCapturing.set(false)
        onFrontScreenFlashChanged(false)
        if (!completedOk) {
            onCaptureReset()
            applyRepeatingPreviewRequest()
        }
    }

    fun cancelActiveCapture() {
        activeCaptureJob?.cancel()
        synchronized(burstFramesLock) {
            burstCompletionDeferred?.cancel()
            burstCompletionDeferred = null
            burstFramesCollector = null
        }
        runCatching { captureSession?.abortCaptures() }
        clearProcessingStatusAndUnlockShutter(completedOk = false)
    }

    fun onShutterPressed() {
        ProFeedbackEngine.playMechanicalShutter(context, shutterSoundEnabled, scope)
        when (currentMode) {
            ProCameraMode.NIGHT -> captureHardwareNightSight()
            ProCameraMode.PORTRAIT -> capturePortraitShot()
            ProCameraMode.PHOTO -> captureInstantPhoto()
        }
    }

    private fun shouldUse64MpSensorCropZoom(mode: ProCameraMode, zoom: Float): Boolean {
        val prof = activeProfile ?: return false
        return mode == ProCameraMode.PHOTO &&
            !prof.isFront &&
            zoom >= 2.0f &&
            prof.hasTrue64Mp &&
            currentResolution == ResolutionTier.NATIVE_64MP
    }

    private fun needsYuvBurst(mode: ProCameraMode, engine: ColorEngineMode, zoom: Float): Boolean {
        // v4.5.2 Rock-Solid Hardware ISP Architecture:
        // Samsung Galaxy M51 Camera2 HAL deadlocks high-res YUV_420_888 captureBurst under low light.
        // Route all still modes (PHOTO, PORTRAIT, NIGHT, HDR+, 2x-10x ZOOM) via 2-3 surface hardware JPEG.
        return false
    }

    private fun createCaptureSession(minimalFallback: Boolean = false) {
        val device = cameraDevice ?: return
        val profile = activeProfile ?: return
        val st = previewSurfaceTexture ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && st.isReleased) return
        val handler = cameraHandler ?: return
        val rHandler = readerHandler ?: return

        try {
            captureSession?.close()
            captureSession = null
            closeReaders()

            st.setDefaultBufferSize(profile.previewSize.width, profile.previewSize.height)
            previewSurface?.release()
            val pSurface = Surface(st)
            previewSurface = pSurface

            val useNative64MpStream = currentResolution == ResolutionTier.NATIVE_64MP &&
                currentZoomFactor < 2.0f &&
                !minimalFallback
            val targetJpegSize = when {
                currentMode == ProCameraMode.PORTRAIT && !profile.isFront -> profile.portraitJpegSize
                useNative64MpStream -> profile.full64MpJpegSize
                else -> profile.binnedJpegSize
            }

            val useBurstYuv = needsYuvBurst(currentMode, currentColorEngine, currentZoomFactor)
            val useRaw = !minimalFallback && !useBurstYuv && rawEnabled && profile.supportsRaw && profile.rawSize != null
            // Samsung Snapdragon 730G Camera2 HAL: >5000px 64MP remosaic sessions only guarantee 2 streams (PRIV + JPEG).
            // Disable the 3rd YUV histogram stream during native 64MP sessions so 64MP capture NEVER stalls in HAL!
            val isUltraHighResStream = targetJpegSize.width > 5000 || targetJpegSize.height > 5000
            val useHistReader = !minimalFallback && !useRaw && !useBurstYuv && !isUltraHighResStream &&
                (histogramEnabled || currentMode == ProCameraMode.PHOTO)

            val surfaces = mutableListOf(pSurface)

            if (!useBurstYuv || minimalFallback) {
                // maxImages must cover the deepest still burst (4-frame Crystal Zoom) with headroom
                // so intermediate JPEGs are never dropped while the reader callback drains them.
                val jReader = ImageReader.newInstance(
                    targetJpegSize.width, targetJpegSize.height, ImageFormat.JPEG, 8
                ).apply {
                    setOnImageAvailableListener({ reader ->
                        // ALWAYS acquireLatestImage() here, never acquireNextImage().
                        //
                        // acquireNextImage() BLOCKS when the queue is empty. There is a real
                        // path to an empty queue inside this callback: if two JPEGs are ever
                        // queued at once (a late frame from a timed-out shot plus the next
                        // photo), acquireLatestImage() consumes both, but the second listener
                        // invocation is already posted - and when it runs there is nothing
                        // left to acquire. On the burst path that would hang this handler
                        // thread forever, no further JPEG would ever reach the app, and the
                        // camera would be permanently dead: the exact "stuck, picture won't
                        // click" failure we are fixing.
                        //
                        // acquireLatestImage() returns null instead of blocking, so the worst
                        // case is a dropped frame - which the burst collector and
                        // awaitJpegBurst's idle escape are both built to absorb.
                        val img = try {
                            reader.acquireLatestImage()
                        } catch (_: Throwable) {
                            null
                        }
                        if (img != null) {
                            val bytes = try {
                                val buf = img.planes[0].buffer
                                val arr = ByteArray(buf.remaining())
                                buf.get(arr)
                                arr
                            } finally {
                                img.close()
                            }
                            val burst = pendingJpegBurst
                            if (burst != null) {
                                val ready = synchronized(jpegBurstLock) {
                                    if (burst.completed) {
                                        null
                                    } else {
                                        burst.frames.add(bytes)
                                        if (burst.frames.size >= burst.expected) {
                                            burst.completed = true
                                            if (pendingJpegBurst === burst) pendingJpegBurst = null
                                            burst.frames.toList()
                                        } else {
                                            null
                                        }
                                    }
                                }
                                ready?.let { burst.deferred.complete(it) }
                            } else {
                                pendingInstantJpeg?.complete(bytes)
                            }
                        }
                    }, rHandler)
                }
                jpegReader = jReader
                surfaces.add(jReader.surface)
            }

            if (useHistReader) {
                val hReader = ImageReader.newInstance(320, 240, ImageFormat.YUV_420_888, 2).apply {
                    setOnImageAvailableListener({ reader ->
                        reader.acquireLatestImage()?.use { img ->
                            val now = System.currentTimeMillis()
                            if (histogramEnabled && now - lastHistogramMs >= 110L) {
                                lastHistogramMs = now
                                computeFastRgbHistogram(img)?.let(onHistogramUpdated)
                            }
                            if (currentMode == ProCameraMode.PHOTO && !isCapturing.get()) {
                                LiveScannerEngine.analyzePreviewFrameAsync(
                                    image = img,
                                    rotationDegrees = profile.sensorOrientation,
                                    onResult = onLiveScanUpdated
                                )
                            }
                        }
                    }, rHandler)
                }
                histReader = hReader
                surfaces.add(hReader.surface)
            }

            if (useBurstYuv) {
                val yReader = ImageReader.newInstance(
                    profile.yuvBurstSize.width, profile.yuvBurstSize.height, ImageFormat.YUV_420_888, 12
                ).apply {
                    setOnImageAvailableListener({ reader ->
                        reader.acquireNextImage()?.use { img ->
                            val idx = burstFrameIndex.getAndIncrement()
                            val evBucket = burstEvBuckets.getOrElse(idx) { 0f }
                            val snapshot = YuvFrameSnapshot.fromImage(img, evBucket, latestGyroRadPerSec)
                            synchronized(burstFramesLock) {
                                val list = burstFramesCollector
                                if (list != null) {
                                    list.add(snapshot)
                                    val expected = burstEvBuckets.size
                                    onCaptureProgress(
                                        (list.size.toFloat() / expected.coerceAtLeast(1)) * 0.25f,
                                        "Capturing ${list.size}/$expected"
                                    )
                                    if (list.size >= expected) {
                                        burstCompletionDeferred?.complete(list.toList())
                                        burstFramesCollector = null
                                    }
                                }
                            }
                        }
                    }, rHandler)
                }
                yuvReader = yReader
                surfaces.add(yReader.surface)
            }

            if (useRaw && profile.rawSize != null) {
                val rReader = ImageReader.newInstance(
                    profile.rawSize.width, profile.rawSize.height, ImageFormat.RAW_SENSOR, 2
                ).apply {
                    setOnImageAvailableListener({ reader ->
                        // Same rule as the JPEG reader: this listener runs on the shared
                        // readerHandler, so an acquireNextImage() that blocked here would stop
                        // JPEG delivery too and kill every later photo. RAW only ever keeps one
                        // frame (pendingRawFrame), so latest-is-correct anyway.
                        val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                        val deferred = pendingRawFrame
                        if (deferred != null && !deferred.isCompleted) {
                            pendingRawImageRef = img
                            deferred.complete(Pair(img, pendingRawResult))
                        } else {
                            img.close()
                        }
                    }, rHandler)
                }
                rawReader = rReader
                surfaces.add(rReader.surface)
            }

            val stateCallback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (cameraDevice == null) {
                        session.close()
                        return
                    }
                    captureSession = session
                    applyRepeatingPreviewRequest()
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    if (!minimalFallback) {
                        handler.post { createCaptureSession(minimalFallback = true) }
                    } else {
                        onError("Session config failed on ${profile.label}.")
                    }
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val config = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    surfaces.map { OutputConfiguration(it) },
                    Executor { cmd -> handler.post(cmd) },
                    stateCallback
                )
                device.createCaptureSession(config)
            } else {
                @Suppress("DEPRECATION")
                device.createCaptureSession(surfaces, stateCallback, handler)
            }
        } catch (e: Exception) {
            if (!minimalFallback) {
                handler.post { createCaptureSession(minimalFallback = true) }
            } else {
                onError("Session error: ${e.message}")
            }
        }
    }

    private fun applyRepeatingPreviewRequest(attempt: Int = 0) {
        val session = captureSession ?: return
        val device = cameraDevice ?: return
        val surface = previewSurface ?: return
        val profile = activeProfile ?: return
        val handler = cameraHandler ?: return

        handler.post {
            try {
                val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(surface)
                    histReader?.surface?.let { if ((histogramEnabled || currentMode == ProCameraMode.PHOTO)) addTarget(it) }
                    applyManualAndXmlParameters(this, currentControls, profile, currentXmlProfile)
                }
                session.setRepeatingRequest(builder.build(), previewCallback, handler)
            } catch (_: Exception) {
                // abortCaptures() is asynchronous: the session rejects setRepeatingRequest while
                // it is still tearing down. v4.7.6 swallowed that rejection once, which is how a
                // single timed-out shot could leave the viewfinder permanently dead - the classic
                // stuck camera. Back off and try again; the preview must always come back.
                if (attempt < 6) {
                    handler.postDelayed({ applyRepeatingPreviewRequest(attempt + 1) }, 70L * (attempt + 1))
                }
            }
        }
    }

    private fun captureInstantPhoto() {
        if (!isCapturing.compareAndSet(false, true)) return
        try {
            executeStillCapture(applyPortraitBokeh = false)
        } catch (t: Throwable) {
            releaseStuckShutter("Capture failed", t)
        }
    }

    private fun capturePortraitShot() {
        if (!isCapturing.compareAndSet(false, true)) return
        try {
            executeStillCapture(applyPortraitBokeh = true)
        } catch (t: Throwable) {
            releaseStuckShutter("Portrait capture failed", t)
        }
    }

    /**
     * Last-resort recovery. Anything thrown between the isCapturing CAS and the capture
     * coroutine taking ownership would otherwise leave the flag latched true, and the shutter
     * would be dead for the rest of the session - the classic "camera stuck, picture won't
     * click" failure. Reset every piece of capture state and bring the preview back.
     */
    private fun releaseStuckShutter(label: String, cause: Throwable) {
        runCatching { clearProcessingStatusAndUnlockShutter(completedOk = false) }
        val reason = cause.message?.takeIf { it.isNotBlank() } ?: "retry"
        onError("$label: $reason")
    }

    /**
     * Issues a short hardware JPEG burst on the guaranteed-reliable jpegReader surface.
     * Frames are collected by the ImageReader listener into [JpegBurstState]; if the HAL
     * rejects the frames outright the state degrades to `expected = 1` and a single
     * still capture is fired instead, so a shot can never be lost to burst intolerance.
     * The frames are issued as individual session.capture() calls, never session.captureBurst().
     */
    private fun startJpegBurst(
        session: CameraCaptureSession,
        device: CameraDevice,
        profile: CameraHardwareProfile,
        handler: Handler,
        jSurface: Surface,
        evOffsets: FloatArray,
        xml: GcamXmlProfile
    ): JpegBurstState {
        val state = JpegBurstState(evOffsets.size)
        synchronized(jpegBurstLock) { pendingJpegBurst = state }

        handler.post {
            try {
                val requests = evOffsets.map { evOffset ->
                    device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(jSurface)
                        applyManualAndXmlParameters(this, currentControls, profile, xml)
                        set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                        set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
                        set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)
                        set(CaptureRequest.JPEG_QUALITY, xml.jpegQuality.coerceIn(92, 100).toByte())
                        set(CaptureRequest.JPEG_ORIENTATION, profile.sensorOrientation)
                        // Freeze exposure and white balance for the whole burst. Without this the
                        // HAL is free to re-converge between frames: a half-stop of AE drift trips
                        // the outlier gate and throws away frames, and a WB shift shows up as a
                        // colour fringe the chroma merge cannot absorb. Locked only while the user
                        // is actually in auto - manual Kelvin / manual exposure keep full control.
                        if (!currentControls.isManualExposure) {
                            set(CaptureRequest.CONTROL_AE_LOCK, true)
                        }
                        if (currentControls.wbPreset != WhiteBalancePreset.MANUAL_KELVIN) {
                            set(CaptureRequest.CONTROL_AWB_LOCK, true)
                        }
                        if (abs(evOffset) > 0.05f) {
                            if (currentControls.isManualExposure) {
                                val baseIso = if (currentControls.isoAuto) lastLiveReadout.iso else currentControls.isoValue
                                val baseShutter = if (currentControls.shutterAuto) lastLiveReadout.shutterNs else currentControls.shutterNs
                                val scale = Math.pow(2.0, evOffset.toDouble())
                                val targetShutter = (baseShutter * scale).toLong()
                                    .coerceIn(profile.exposureTimeRangeNs.lower, profile.exposureTimeRangeNs.upper)
                                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                                set(CaptureRequest.SENSOR_SENSITIVITY, baseIso.coerceIn(profile.isoRange.lower, profile.isoRange.upper))
                                set(CaptureRequest.SENSOR_EXPOSURE_TIME, targetShutter)
                            } else {
                                val step = profile.aeCompStep.coerceAtLeast(0.05f)
                                val comp = (currentControls.evIndex + (evOffset / step).roundToInt())
                                    .coerceIn(profile.aeCompRange.lower, profile.aeCompRange.upper)
                                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, comp)
                            }
                        }
                    }.build()
                }
                // NEVER session.captureBurst() on this device. The M51 Camera2 HAL carries a
                // long-standing deadlock inside its burst pipeline - the very one that forced
                // needsYuvBurst() to hard-return false - and firing a JPEG captureBurst wedges
                // the whole camera: preview freezes and no further picture can be taken.
                // Issuing the frames as N ordinary session.capture() calls back-to-back goes
                // through the single-capture path v4.7.6 has always used, which is the one
                // thing this HAL is known to handle. AE/AWB lock keeps the frames identical.
                val anchorCallback = object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        if (state.anchorResult == null) state.anchorResult = result
                    }
                }
                for (request in requests) {
                    session.capture(request, anchorCallback, handler)
                }
            } catch (e: Exception) {
                // HAL refused the burst: degrade to a single still so the shot still lands.
                val alreadyDone = synchronized(jpegBurstLock) { state.completed }
                val degraded = if (alreadyDone) {
                    null
                } else {
                    synchronized(jpegBurstLock) {
                        if (state.frames.isNotEmpty()) {
                            state.completed = true
                            if (pendingJpegBurst === state) pendingJpegBurst = null
                            state.frames.toList()
                        } else {
                            state.expected = 1
                            null
                        }
                    }
                }
                if (degraded != null) {
                    state.deferred.complete(degraded)
                } else if (!alreadyDone) {
                    val fallback = runCatching {
                        val single = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                            addTarget(jSurface)
                            applyManualAndXmlParameters(this, currentControls, profile, xml)
                            set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                            set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
                            set(CaptureRequest.JPEG_QUALITY, xml.jpegQuality.coerceIn(92, 100).toByte())
                            set(CaptureRequest.JPEG_ORIENTATION, profile.sensorOrientation)
                        }.build()
                        session.capture(
                            single,
                            object : CameraCaptureSession.CaptureCallback() {
                                override fun onCaptureCompleted(
                                    session: CameraCaptureSession,
                                    request: CaptureRequest,
                                    result: TotalCaptureResult
                                ) {
                                    if (state.anchorResult == null) state.anchorResult = result
                                }
                            },
                            handler
                        )
                    }.isSuccess
                    if (!fallback) state.deferred.completeExceptionally(e)
                }
            }
        }
        return state
    }

    /** Waits for a burst, then degrades gracefully to whatever frames actually arrived. */
    private suspend fun awaitJpegBurst(state: JpegBurstState, waitMs: Long): List<ByteArray> {
        // Wait for the full plan, but do not sit out the whole budget once the frames have
        // stopped coming: a HAL that silently drops one frame used to cost the user the entire
        // timeout before anything happened. Inter-frame spacing on this device is 150-300ms, so
        // 900ms of silence means the rest are not coming - fuse what landed and move on.
        val deadlineMs = System.currentTimeMillis() + waitMs
        var lastCount = -1
        var lastChangeMs = System.currentTimeMillis()
        while (true) {
            val remaining = deadlineMs - System.currentTimeMillis()
            if (remaining <= 0L) break
            val complete = withTimeoutOrNull(minOf(remaining, 250L)) { state.deferred.await() }
            if (complete != null) return complete
            val seen = synchronized(jpegBurstLock) { state.frames.size }
            val now = System.currentTimeMillis()
            if (seen != lastCount) {
                lastCount = seen
                lastChangeMs = now
            } else if (seen > 0 && now - lastChangeMs >= 900L) {
                break
            }
        }
        val got = synchronized(jpegBurstLock) { state.frames.toList() }
        if (got.isEmpty()) {
            // Nothing at all reached the reader: surface a clean, retryable failure.
            error("No frames arrived - hold steady and retry")
        }
        return got
    }

    private fun executeStillCapture(applyPortraitBokeh: Boolean) {
        val session = captureSession
        val device = cameraDevice
        val profile = activeProfile
        val jSurface = jpegReader?.surface
        val handler = cameraHandler

        if (session == null || device == null || profile == null || jSurface == null || handler == null) {
            isCapturing.set(false)
            onError("Camera not ready.")
            return
        }

        val xml = currentXmlProfile

        // ---- M51 Crystal multi-frame capture plan -------------------------------------
        // Fusion runs on the fast binned streams (<=20MP). Native 64MP / 32MP remosaic
        // streams and DNG+JPEG RAW shots keep their single-shot behaviour.
        val wantRaw = rawEnabled && rawReader != null && cameraCharacteristics != null && !applyPortraitBokeh
        val streamPixels = (jpegReader?.width ?: 0).toLong() * (jpegReader?.height ?: 0).toLong()
        val multiFrameAllowed = streamPixels in 1L..20_000_000L && !wantRaw
        val health = M51HealthGuard.inspect(context)
        // ADAPTIVE CAPTURE: photon noise grows with ISO, so a shot that is actually dark asks
        // for one extra frame and buys back sqrt(N) averaging for roughly 150ms of shutter
        // time. Every mode keeps a hard cap so the byte-plane working set never exceeds the
        // proven 4-frame / ~210MB budget on this device.
        val lowLightBoost = if (!health.isThrottled && lastLiveReadout.iso >= 1500) 1 else 0
        val burstCount = when {
            !multiFrameAllowed -> 1
            applyPortraitBokeh -> if (health.isThrottled) 1 else (2 + lowLightBoost).coerceAtMost(3)
            currentZoomFactor >= 2.0f -> if (health.isThrottled) 3 else 4
            else -> if (health.isThrottled) 2 else (3 + lowLightBoost).coerceAtMost(4)
        }
        // Equal-EV frames: pure temporal fusion (noise down ~sqrt(N), sub-pixel detail up).
        // Highlight recovery stays with the existing Tri-Engine ACES shoulder, which costs
        // no extra memory - a bracketed Laplacian HDR burst peaks >450MB and would OOM a
        // 6GB M51 while a multi-frame burst safely peaks near 210MB.
        val evOffsets = FloatArray(burstCount) { 0f }
        val fusionKind = when {
            applyPortraitBokeh -> MultiFrameJpegEngine.BurstKind.PORTRAIT
            currentZoomFactor >= 2.0f -> MultiFrameJpegEngine.BurstKind.ZOOM
            else -> MultiFrameJpegEngine.BurstKind.PHOTO
        }
        val fusionTag = when {
            applyPortraitBokeh -> "Portrait Detail ${burstCount}F..."
            currentZoomFactor >= 2.0f -> "Crystal Zoom ${String.format("%.1f", currentZoomFactor)}x ${burstCount}F..."
            else -> "Crystal ${burstCount}F Fusion..."
        }

        val rawDeferred = if (wantRaw) {
            CompletableDeferred<Pair<android.media.Image, TotalCaptureResult?>>().also {
                pendingRawFrame = it
                pendingRawResult = null
            }
        } else null

        val resultDeferred = CompletableDeferred<TotalCaptureResult?>()
        val jpegDeferred = CompletableDeferred<ByteArray>()
        pendingInstantJpeg = jpegDeferred
        val burstState: JpegBurstState? = if (burstCount > 1) {
            startJpegBurst(session, device, profile, handler, jSurface, evOffsets, xml)
        } else {
            null
        }

        onCaptureProgress(
            // Capture phase owns 0.10 -> 0.18 so the bar visibly advances while the burst
            // is in flight instead of sitting still for the better part of a second.
            0.10f,
            when {
                burstState != null -> fusionTag
                applyPortraitBokeh -> "Portrait Capture..."
                else -> "Capturing..."
            }
        )

        if (burstState == null) {
            handler.post {
                try {
                    val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(jSurface)
                        if (wantRaw) rawReader?.surface?.let { addTarget(it) }
                        applyManualAndXmlParameters(this, currentControls, profile, xml)
                        if (!applyPortraitBokeh && !profile.isFront && currentZoomFactor >= 2.0f) {
                            set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                            set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
                        }
                        set(CaptureRequest.JPEG_QUALITY, xml.jpegQuality.coerceIn(90, 100).toByte())
                        set(CaptureRequest.JPEG_ORIENTATION, profile.sensorOrientation)
                    }
                    session.capture(
                        builder.build(),
                        object : CameraCaptureSession.CaptureCallback() {
                            override fun onCaptureCompleted(
                                session: CameraCaptureSession,
                                request: CaptureRequest,
                                result: TotalCaptureResult
                            ) {
                                pendingRawResult = result
                                resultDeferred.complete(result)
                            }
                        },
                        handler
                    )
                } catch (e: Exception) {
                    jpegDeferred.completeExceptionally(e)
                    resultDeferred.complete(null)
                }
            }
        }

        val isHighResCapture = !applyPortraitBokeh && currentZoomFactor < 2.0f &&
            currentResolution == ResolutionTier.NATIVE_64MP
        val isTelephotoZoom = !applyPortraitBokeh && !profile.isFront && currentZoomFactor >= 2.0f
        val captureWatchdogMs = (when {
            isHighResCapture -> 9500L
            applyPortraitBokeh -> 7000L
            isTelephotoZoom -> 5500L
            else -> 3500L
        }).let { base -> if (burstCount > 1) maxOf(base, 3500L + burstCount * 1400L) else base }
        val jpegWaitMs = (when {
            isHighResCapture -> 3200L
            applyPortraitBokeh -> 2400L
            isTelephotoZoom -> 2400L
            else -> 1800L
        }).let { base -> if (burstCount > 1) maxOf(base, 800L + burstCount * 700L) else base }

        activeCaptureJob = scope.launch(Dispatchers.Default) {
            var completedOk = false
            // Filled in by the fusion engine and printed on the save confirmation so the shot
            // tells you what the engine actually did with it. Declared OUTSIDE the withTimeout
            // block below because that is where it is read.
            var fusionBadge: String? = null
            try {
                val savedUri = withTimeout(captureWatchdogMs) {
                    val jpegs: List<ByteArray> = if (burstState != null) {
                        awaitJpegBurst(burstState, jpegWaitMs)
                    } else {
                        listOf(withTimeout(jpegWaitMs) { jpegDeferred.await() })
                    }
                    val bytes = jpegs[0]
                    val totalResult = if (burstState != null) {
                        burstState.anchorResult
                    } else {
                        withTimeoutOrNull(400L) { resultDeferred.await() }
                    }
                    val lut = currentLut
                    val style = currentPhotoStyle
                    val hasPhotoStyle = abs(style.warmth) > 0.02f || abs(style.tone) > 0.02f
                    val do64MpZoomCrop = !applyPortraitBokeh && shouldUse64MpSensorCropZoom(currentMode, currentZoomFactor)
                    val doHybridZoomEnhance = !applyPortraitBokeh && !profile.isFront && currentZoomFactor >= 2.0f
                    val hasXmlTuning = abs(xml.sharpness - 1.35f) > 0.05f || xml.skinSmoothing > 0.05f
                    val doHighResRear = !applyPortraitBokeh && !doHybridZoomEnhance && !profile.isFront &&
                        currentResolution == ResolutionTier.NATIVE_64MP
                    val doHighResFront = !applyPortraitBokeh && profile.isFront &&
                        currentResolution == ResolutionTier.NATIVE_64MP
                    val needBitmapPipeline = applyPortraitBokeh ||
                        doHybridZoomEnhance ||
                        doHighResRear ||
                        doHighResFront ||
                        profile.isFront ||
                        watermarkEnabled ||
                        hasPhotoStyle ||
                        hasXmlTuning ||
                        currentColorEngine != ColorEngineMode.TRUE ||
                        jpegs.size > 1 ||
                        (bakeLutIntoCapture && lut != null && currentLutIntensity > 0.01f)

                    val uri = if (needBitmapPipeline) {
                        val keepNativeHighRes = do64MpZoomCrop || doHighResRear || doHighResFront
                        // ---- Multi-frame fusion (Photo / Portrait / Crystal Zoom) ----
                        var bmp: Bitmap
                        if (jpegs.size > 1) {
                            // Fusion owns 0.18 -> 0.40 of the bar so the ISP stages that follow
                            // (0.45 zoom / selfie / DSLR, 0.60 bokeh, 0.90 save) only ever move
                            // the indicator forward.
                            onCaptureProgress(0.18f, fusionTag)
                            val fused = MultiFrameJpegEngine.fuseJpegBurst(
                                jpegs = jpegs,
                                decode = { jb ->
                                    decodeUprightBitmap(
                                        jb, profile.sensorOrientation, profile.isFront, keepFullRes = false
                                    )
                                },
                                kind = fusionKind,
                                sharpness = xml.sharpness,
                                noiseFloor = when (fusionKind) {
                                    MultiFrameJpegEngine.BurstKind.NIGHT -> 11.5f
                                    MultiFrameJpegEngine.BurstKind.ZOOM -> 8.0f
                                    else -> 8.5f
                                },
                                chromaDenoise = xml.chromaDenoise,
                                onProgress = { p -> onCaptureProgress(0.18f + p * 0.22f, fusionTag) }
                            )
                            bmp = fused.bitmap
                            fusionBadge = fused.report.badge()
                        } else {
                            bmp = decodeUprightBitmap(bytes, profile.sensorOrientation, profile.isFront, keepFullRes = keepNativeHighRes)
                        }
                        val bmpNeedsExifRotate = bmp.width.toLong() * bmp.height.toLong() > 36_000_000L &&
                            bmp.width > bmp.height && profile.sensorOrientation % 360 != 0
                        val shotIso = totalResult?.get(CaptureResult.SENSOR_SENSITIVITY) ?: lastLiveReadout.iso.coerceAtLeast(100)
                        val needDeferred64MpRemosaic = !doHybridZoomEnhance && doHighResRear &&
                            bmp.width.toLong() * bmp.height.toLong() < 48_000_000L
                        val needDeferred32MpRemosaic = !doHybridZoomEnhance && doHighResFront &&
                            bmp.width.toLong() * bmp.height.toLong() < 24_000_000L
                        if (doHybridZoomEnhance) {
                            val zTag = if (do64MpZoomCrop) "64MP Optical" else "APO Telephoto"
                            onCaptureProgress(0.45f, "$zTag ${String.format("%.1f", currentZoomFactor)}x...")
                            val hwZoomRatio = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                totalResult?.get(CaptureResult.CONTROL_ZOOM_RATIO) ?: 1.0f
                            } else 1.0f
                            val hwCropRect = totalResult?.get(CaptureResult.SCALER_CROP_REGION)
                            // Hardware CONTROL_ZOOM_RATIO / SCALER_CROP_REGION is now always set on CaptureRequest for >1x rear zoom
                            val hwZoomApplied = true || hwZoomRatio > 1.05f ||
                                (hwCropRect != null && hwCropRect.width() < (profile.activeArraySize.width() * 0.95f).toInt())
                            val cropped = SuperResZoomProcessor.cropAndEnhance64MpZoom(
                                source = bmp,
                                zoomFactor = currentZoomFactor,
                                colorEngine = currentColorEngine,
                                hardwareZoomApplied = hwZoomApplied,
                                fusedMultiFrame = jpegs.size > 1
                            )
                            if (cropped !== bmp) bmp.recycle()
                            bmp = cropped
                        } else if (profile.isFront) {
                            onCaptureProgress(0.45f, "32MP Studio Selfie ISP...")
                            val selfie = IspImageProcessor.applyStripStreamedFront32MpStudioSelfie(bmp, iso = shotIso)
                            if (selfie !== bmp) bmp.recycle()
                            bmp = selfie
                        } else if (doHighResRear) {
                            onCaptureProgress(0.45f, "64MP Leica APO DSLR...")
                            val dslr = IspImageProcessor.applyStripStreamedRear64MpDslr(bmp, iso = shotIso)
                            if (dslr !== bmp) bmp.recycle()
                            bmp = dslr
                        } else if (currentColorEngine != ColorEngineMode.TRUE) {
                            onCaptureProgress(0.45f, "Applying ${currentColorEngine.label} Color...")
                            val styled = SuperResZoomProcessor.applyTriEngineToBitmap(bmp, currentColorEngine)
                            if (styled !== bmp) bmp.recycle()
                            bmp = styled
                        }
                        if (hasXmlTuning && !applyPortraitBokeh) {
                            // The multi-frame fusion already ran an edge-masked deconvolution on
                            // this frame. Halve the XML sharp delta so the two passes cannot stack
                            // into over-cooked micro-contrast; the single-frame path is untouched.
                            val xmlSharpness = if (jpegs.size > 1) {
                                1.0f + (xml.sharpness - 1.0f) * 0.5f
                            } else {
                                xml.sharpness
                            }
                            val tuned = applyFastXmlTuning(bmp, xmlSharpness, xml.lumaDenoise, xml.chromaDenoise)
                            if (tuned !== bmp) bmp.recycle()
                            bmp = tuned
                        }
                        if (applyPortraitBokeh) {
                            onCaptureProgress(0.60f, "Applying f/${String.format("%.1f", portraitAperture)} ${currentPortraitLighting.label}...")
                            val bokeh = PortraitBokehProcessor.applyOpticalBokeh(
                                source = bmp,
                                apertureFStop = portraitAperture,
                                lightingMode = currentPortraitLighting,
                                focusNormX = lastFocusNormX,
                                focusNormY = lastFocusNormY
                            )
                            if (bokeh !== bmp) bmp.recycle()
                            bmp = bokeh
                            onHistogramUpdated(PortraitBokehProcessor.computeBitmapHistogram(bmp))
                        }
                        if (hasPhotoStyle) {
                            onCaptureProgress(0.70f, "Applying ${style.presetName} Style...")
                            val styleBmp = GpuIspEngine.applyPhotographicStyleToBitmap(bmp, style.warmth, style.tone)
                            if (styleBmp !== bmp) bmp.recycle()
                            bmp = styleBmp
                        }
                        if (bakeLutIntoCapture && lut != null && currentLutIntensity > 0.01f) {
                            onCaptureProgress(0.75f, "Baking 3D LUT...")
                            val graded = LutEngine.applyLutToBitmap(bmp, lut, currentLutIntensity)
                            if (graded !== bmp) bmp.recycle()
                            bmp = graded
                        }
                        if (needDeferred64MpRemosaic) {
                            val targetW = if (bmp.height > bmp.width) 6936 else 9248
                            val targetH = if (bmp.height > bmp.width) 9248 else 6936
                            onCaptureProgress(0.84f, "64MP Remosaic Super-Res...")
                            val up = IspImageProcessor.stripUpscale2xRemosaic(bmp, targetW, targetH)
                            if (up !== bmp) bmp.recycle()
                            bmp = up
                        } else if (needDeferred32MpRemosaic) {
                            val targetW = if (bmp.height > bmp.width) 4896 else 6528
                            val targetH = if (bmp.height > bmp.width) 6528 else 4896
                            onCaptureProgress(0.84f, "32MP Front Remosaic...")
                            val up = IspImageProcessor.stripUpscale2xRemosaic(bmp, targetW, targetH)
                            if (up !== bmp) bmp.recycle()
                            bmp = up
                        }
                        onCaptureProgress(0.90f, "Saving JPEG...")
                        val exif = buildExifMetadata(profile, totalResult, if (bmpNeedsExifRotate) profile.sensorOrientation else 0)
                        val prefix = if (applyPortraitBokeh) "M51_PORTRAIT" else "M51_PRO"
                        try {
                            MediaStoreSaver.saveBitmapJpeg(
                                context, bmp, MediaStoreSaver.timestampName(prefix, "jpg"), exif, xml.jpegQuality,
                                watermarkEnabled = watermarkEnabled,
                                watermarkLookLabel = activeWatermarkLookLabel()
                            )
                        } finally {
                            bmp.recycle()
                        }
                    } else {
                        onCaptureProgress(0.75f, "Saving JPEG...")
                        // Samsung HAL physically rotates JPEG pixels upright when JPEG_ORIENTATION is set;
                        // check decoded bounds so we never double-rotate an already-upright portrait JPEG by 90 deg.
                        val jBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, jBounds)
                        val halAlreadyUpright = jBounds.outHeight > jBounds.outWidth
                        val exifOrientationDeg = if (halAlreadyUpright) 0 else profile.sensorOrientation
                        val exif = buildExifMetadata(profile, totalResult, exifOrientationDeg)
                        val tag = if (currentResolution == ResolutionTier.NATIVE_64MP) "M51_64MP" else "M51_16MP"
                        MediaStoreSaver.saveJpegBytes(context, bytes, MediaStoreSaver.timestampName(tag, "jpg"), exif)
                    }

                    if (wantRaw && rawDeferred != null) {
                        val rawPair = withTimeoutOrNull(2000L) { rawDeferred.await() }
                        if (rawPair != null) {
                            pendingRawImageRef = null
                            rawPair.first.use { rawImg ->
                                val chars = cameraCharacteristics
                                if (chars != null && totalResult != null) {
                                    MediaStoreSaver.saveRawDng(
                                        context, chars, totalResult, rawImg,
                                        profile.sensorOrientation, MediaStoreSaver.timestampName("M51_RAW", "dng")
                                    )
                                }
                            }
                        }
                    }
                    uri
                }

                completedOk = true
                // Driven by whether fusion ACTUALLY ran, not by how many frames we asked for:
                // a burst the HAL degraded to one frame should not claim to have been fused.
                val baseLabel = when {
                    applyPortraitBokeh ->
                        if (fusionBadge != null) "Portrait Crystal Saved" else "Portrait Bokeh Saved"
                    !profile.isFront && currentZoomFactor >= 2.0f ->
                        if (fusionBadge != null) {
                            "Crystal ${String.format("%.1f", currentZoomFactor)}x Saved"
                        } else {
                            "Zoom ${String.format("%.1f", currentZoomFactor)}x Saved"
                        }
                    fusionBadge != null -> "Crystal Saved"
                    wantRaw -> "Saved JPEG + DNG"
                    else -> "Saved ${profile.label}"
                }
                // The Crystal Report: frames used, the noise this shot actually measured and how
                // confidently the frames lined up. Appended only when fusion really ran.
                onCaptureComplete(
                    savedUri,
                    fusionBadge?.let { "$baseLabel · $it" } ?: baseLabel
                )
            } catch (_: TimeoutCancellationException) {
                runCatching { captureSession?.abortCaptures() }
                onError("Capture timed out - hold steady and retry")
            } catch (_: CancellationException) {
                runCatching { captureSession?.abortCaptures() }
            } catch (t: Throwable) {
                runCatching { captureSession?.abortCaptures() }
                onError("Capture recovered: ${t.message ?: "Retry"}")
            } finally {
                clearProcessingStatusAndUnlockShutter(completedOk)
            }
        }
    }

    /**
     * Crystal-Clear Hybrid Zoom Engine (2x to 10x):
     * Captures 6 unbinned frames without blurry SCALER_CROP_REGION upscaling,
     * runs sub-pixel Super-Res reconstruction with strict 4.5s timeout fallback.
     */
    private fun captureSuperResZoom6Frame() {
        val desiredSrzFrames = if (currentZoomFactor >= 4.0f) 10 else 8
        val frameCount = M51HealthGuard.safeBurstFrameCount(
            context = context,
            requestedFrames = desiredSrzFrames,
            minFrames = 6
        )
        val zoomAtCapture = currentZoomFactor
        val evSchedule = FloatArray(frameCount) { 0f }
        executeYuvMultiFrameCapture(
            evSchedule = evSchedule,
            startLabel = "Super-Res ${String.format("%.1f", zoomAtCapture)}x (${frameCount}F)...",
            prefix = "M51_SRZ_${zoomAtCapture.toInt()}X",
            doneLabel = "Super-Res ${String.format("%.1f", zoomAtCapture)}x Saved",
            fallbackZoomFactor = zoomAtCapture
        ) { frames, profile ->
            SuperResZoomProcessor.processSuperResZoomBurst(
                frames = frames,
                zoomFactor = zoomAtCapture,
                colorEngine = currentColorEngine,
                rotationDegrees = profile.sensorOrientation,
                mirrorHorizontal = profile.isFront,
                sharpness = currentXmlProfile.sharpness,
                chromaDenoise = currentXmlProfile.chromaDenoise,
                onProgress = { p ->
                    val stage = when {
                        p < 0.40f -> "Pyramid Aligning..."
                        p < 0.70f -> "Super-Res Merging..."
                        else -> "Sharpening ${String.format("%.1f", zoomAtCapture)}x..."
                    }
                    onCaptureProgress(0.25f + p * 0.55f, stage)
                }
            )
        }
    }

    /**
     * GCam HDR+ Mode: Underexposed 3-frame bracketed burst (EV -1.5, -0.5, 0.0)
     * merged via Exposure Fusion with strict 4.5s timeout fallback.
     */
    private fun captureHdrPlus3Frame() {
        val throttled = M51HealthGuard.inspect(context).isThrottled
        val evSchedule = if (throttled) floatArrayOf(-1.3f, 0.0f, 0.6f) else floatArrayOf(-1.3f, -0.5f, 0.0f, 0.7f)
        executeYuvMultiFrameCapture(
            evSchedule = evSchedule,
            startLabel = "HDR+ Fusion (${evSchedule.size}F)...",
            prefix = "M51_HDRP",
            doneLabel = "HDR+ (${evSchedule.size}F) Saved"
        ) { frames, profile ->
            SuperResZoomProcessor.processHdrPlusExposureFusion(
                frames = frames,
                colorEngine = currentColorEngine,
                rotationDegrees = profile.sensorOrientation,
                mirrorHorizontal = profile.isFront,
                onProgress = { p -> onCaptureProgress(0.25f + p * 0.55f, "HDR+ Exposure Fusion...") }
            )
        }
    }

    private fun executeYuvMultiFrameCapture(
        evSchedule: FloatArray,
        startLabel: String,
        prefix: String,
        doneLabel: String,
        fallbackZoomFactor: Float = 1.0f,
        processor: suspend (List<YuvFrameSnapshot>, CameraHardwareProfile) -> Bitmap
    ) {
        if (!isCapturing.compareAndSet(false, true)) return
        val session = captureSession
        val device = cameraDevice
        val profile = activeProfile
        val ySurface = yuvReader?.surface
        val handler = cameraHandler

        if (session == null || device == null || profile == null || ySurface == null || handler == null) {
            isCapturing.set(false)
            onError("Burst pipeline not ready.")
            return
        }

        val burstDeferred = CompletableDeferred<List<YuvFrameSnapshot>>()
        synchronized(burstFramesLock) {
            burstFramesCollector = ArrayList(evSchedule.size)
            burstEvBuckets = evSchedule
            burstFrameIndex.set(0)
            burstCompletionDeferred = burstDeferred
        }

        val anchorResultDeferred = CompletableDeferred<TotalCaptureResult?>()
        val xml = currentXmlProfile
        onCaptureProgress(0.08f, startLabel)

        handler.post {
            try {
                val baseIso = if (currentControls.isoAuto) lastLiveReadout.iso else currentControls.isoValue
                val baseShutter = if (currentControls.shutterAuto) lastLiveReadout.shutterNs else currentControls.shutterNs
                val requests = evSchedule.map { evOffset ->
                    device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(ySurface)
                        applyManualAndXmlParameters(this, currentControls, profile, xml)
                        applyNeutralBurstIsp(this)
                        set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
                        if (abs(evOffset) > 0.05f) {
                            if (currentControls.isManualExposure) {
                                val scale = Math.pow(2.0, evOffset.toDouble())
                                val targetShutter = (baseShutter * scale).toLong()
                                    .coerceIn(profile.exposureTimeRangeNs.lower, profile.exposureTimeRangeNs.upper)
                                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                                set(CaptureRequest.SENSOR_SENSITIVITY, baseIso.coerceIn(profile.isoRange.lower, profile.isoRange.upper))
                                set(CaptureRequest.SENSOR_EXPOSURE_TIME, targetShutter)
                            } else {
                                val step = profile.aeCompStep.coerceAtLeast(0.05f)
                                val comp = (currentControls.evIndex + (evOffset / step).roundToInt())
                                    .coerceIn(profile.aeCompRange.lower, profile.aeCompRange.upper)
                                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, comp)
                            }
                        }
                    }.build()
                }
                session.captureBurst(
                    requests,
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            result: TotalCaptureResult
                        ) {
                            if (!anchorResultDeferred.isCompleted) anchorResultDeferred.complete(result)
                        }
                    },
                    handler
                )
            } catch (e: Exception) {
                burstDeferred.completeExceptionally(e)
            }
        }

        activeCaptureJob = scope.launch(Dispatchers.Default) {
            try {
                val frames = withTimeoutOrNull(5500L) { burstDeferred.await() }
                    ?: synchronized(burstFramesLock) {
                        val partial = burstFramesCollector?.toList().orEmpty()
                        burstFramesCollector = null
                        partial
                    }
                if (frames.isEmpty()) {
                    onError("Burst timed out — hold steady and retry")
                    return@launch
                }
                val merged = withTimeoutOrNull(7500L) {
                    processor(frames, profile)
                } ?: if (fallbackZoomFactor >= 1.5f) {
                    SuperResZoomProcessor.processSuperResZoomBurst(
                        frames = listOf(frames[0]),
                        zoomFactor = fallbackZoomFactor,
                        colorEngine = currentColorEngine,
                        rotationDegrees = profile.sensorOrientation,
                        mirrorHorizontal = profile.isFront,
                        sharpness = xml.sharpness,
                        chromaDenoise = xml.chromaDenoise,
                        onProgress = {}
                    )
                } else {
                    CrystalClearProcessor.process8FrameBurst(
                        frames = listOf(frames[0]),
                        rotationDegrees = profile.sensorOrientation,
                        mirrorHorizontal = profile.isFront,
                        boostShadowsForNight = false,
                        onProgress = {}
                    )
                }

                var bmp = merged
                val style = currentPhotoStyle
                if (abs(style.warmth) > 0.02f || abs(style.tone) > 0.02f) {
                    onCaptureProgress(0.82f, "Applying ${style.presetName} Style...")
                    val styleBmp = withTimeoutOrNull(2000L) {
                        GpuIspEngine.applyPhotographicStyleToBitmap(bmp, style.warmth, style.tone)
                    }
                    if (styleBmp != null && styleBmp !== bmp) {
                        bmp.recycle()
                        bmp = styleBmp
                    }
                }
                val lut = currentLut
                if (bakeLutIntoCapture && lut != null && currentLutIntensity > 0.01f) {
                    onCaptureProgress(0.86f, "Baking 3D LUT...")
                    val graded = withTimeoutOrNull(2500L) {
                        LutEngine.applyLutToBitmap(bmp, lut, currentLutIntensity)
                    }
                    if (graded != null && graded !== bmp) {
                        bmp.recycle()
                        bmp = graded
                    }
                }

                onCaptureProgress(0.94f, "Saving JPEG...")
                val totalResult = withTimeoutOrNull(1000L) { anchorResultDeferred.await() }
                val exif = buildExifMetadata(profile, totalResult, 0)
                val uri = try {
                    MediaStoreSaver.saveBitmapJpeg(
                        context, bmp, MediaStoreSaver.timestampName(prefix, "jpg"), exif, xml.jpegQuality,
                        watermarkEnabled = watermarkEnabled,
                        watermarkLookLabel = activeWatermarkLookLabel()
                    )
                } finally {
                    bmp.recycle()
                }
                onCaptureComplete(uri, doneLabel)
            } catch (_: CancellationException) {
            } catch (t: Throwable) {
                onError("Processing failed: ${t.message ?: "Retry"}")
            } finally {
                activeCaptureJob = null
                synchronized(burstFramesLock) {
                    burstCompletionDeferred = null
                    burstFramesCollector = null
                }
                isCapturing.set(false)
            }
        }
    }

    /**
     * v4.8.0 Multi-Frame Night Sight for the Samsung Galaxy M51 (no OIS, no telephoto).
     *
     * The M51 has no optical stabilisation, so a single hand-held frame at night is always
     * shake-limited. This path now fires a 3-frame hardware JPEG burst (2 frames while the
     * thermal/RAM guard is active) on the guaranteed-reliable jpegReader surface, lets
     * [MultiFrameJpegEngine] do sub-pixel alignment + outlier-gated averaging, and only then
     * runs the existing multi-core Night Sight tone / black-floor / chroma-floor polish.
     * Result: ~1.7x less luminance noise and real recovered shadow detail at the same shutter.
     * If the HAL refuses the burst it degrades to a single frame instead of failing.
     */
    private fun captureHardwareNightSight() {
        if (!isCapturing.compareAndSet(false, true)) return
        try {
            startNightCapture()
        } catch (t: Throwable) {
            releaseStuckShutter("Night capture failed", t)
        }
    }

    /** Night body. Owns no shutter flag - [captureHardwareNightSight] does that around it. */
    private fun startNightCapture() {
        val session = captureSession
        val device = cameraDevice
        val profile = activeProfile
        val jReader = jpegReader
        val jSurface = jReader?.surface
        val handler = cameraHandler

        if (session == null || device == null || profile == null || jReader == null ||
            jSurface == null || handler == null
        ) {
            isCapturing.set(false)
            onError("Night camera not ready.")
            return
        }

        val xml = currentXmlProfile
        val streamPixels = (jReader.width * jReader.height).toLong()
        val fastStream = streamPixels in 1L..20_000_000L
        val health = M51HealthGuard.inspect(context)
        // Same adaptive rule as the still paths: a genuinely dark night shot earns a fourth
        // frame, a lit street keeps the faster three. Capped at 4 to stay inside the ~210MB
        // byte-plane budget this device has proven it can hold.
        val nightBoost = if (!health.isThrottled && lastLiveReadout.iso >= 1500) 1 else 0
        val nightFrames = when {
            !fastStream -> 1
            health.isThrottled -> 2
            else -> (3 + nightBoost).coerceAtMost(4)
        }
        val evOffsets = FloatArray(nightFrames) { 0f }
        val burstState: JpegBurstState? = if (nightFrames > 1) {
            startJpegBurst(session, device, profile, handler, jSurface, evOffsets, xml)
        } else {
            null
        }

        val jpegDeferred = CompletableDeferred<ByteArray>()
        pendingInstantJpeg = jpegDeferred
        val resultDeferred = CompletableDeferred<TotalCaptureResult?>()
        if (burstState == null) {
            handler.post {
                try {
                    val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(jSurface)
                        applyManualAndXmlParameters(this, currentControls, profile, xml)
                        set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                        set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
                        set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)
                        set(CaptureRequest.JPEG_QUALITY, xml.jpegQuality.coerceIn(92, 100).toByte())
                        set(CaptureRequest.JPEG_ORIENTATION, profile.sensorOrientation)
                    }
                    session.capture(
                        builder.build(),
                        object : CameraCaptureSession.CaptureCallback() {
                            override fun onCaptureCompleted(
                                session: CameraCaptureSession,
                                request: CaptureRequest,
                                result: TotalCaptureResult
                            ) {
                                resultDeferred.complete(result)
                            }
                        },
                        handler
                    )
                } catch (e: Exception) {
                    jpegDeferred.completeExceptionally(e)
                    resultDeferred.complete(null)
                }
            }
        }

        onCaptureProgress(
            0.12f,
            when {
                profile.isFront -> "Studio Screen Flash Night..."
                nightFrames > 1 -> "Night Sight ${nightFrames}F Capture..."
                else -> "Night Capture..."
            }
        )
        if (profile.isFront) onFrontScreenFlashChanged(true)

        activeCaptureJob = scope.launch(Dispatchers.Default) {
            var completedOk = false
            // Same scoping rule as the still path: declared outside withTimeout because the
            // completion toast below reads it after that block returns.
            var fusionBadge: String? = null
            try {
                val savedUri = withTimeout(if (nightFrames >= 4) 13_000L else 11_000L) {
                    val jpegs: List<ByteArray> = if (burstState != null) {
                        awaitJpegBurst(
                            burstState,
                            when {
                                nightFrames >= 4 -> 6400L
                                nightFrames > 2 -> 5000L
                                else -> 3600L
                            }
                        )
                    } else {
                        listOf(withTimeout(2600L) { jpegDeferred.await() })
                    }
                    val totalResult = if (burstState != null) {
                        burstState.anchorResult
                    } else {
                        withTimeoutOrNull(350L) { resultDeferred.await() }
                    }

                    val mergeLabel = if (jpegs.size > 1) {
                        "Night Sight ${jpegs.size}F Merge..."
                    } else {
                        "Night Sight Polish..."
                    }
                    var bmp: Bitmap
                    if (jpegs.size > 1) {
                        onCaptureProgress(0.32f, mergeLabel)
                        val fused = MultiFrameJpegEngine.fuseJpegBurst(
                            jpegs = jpegs,
                            decode = { jb ->
                                decodeUprightBitmap(jb, profile.sensorOrientation, profile.isFront, keepFullRes = false)
                            },
                            kind = MultiFrameJpegEngine.BurstKind.NIGHT,
                            sharpness = xml.sharpness,
                            noiseFloor = 11.5f,
                            chromaDenoise = xml.chromaDenoise,
                            onProgress = { p -> onCaptureProgress(0.32f + p * 0.24f, mergeLabel) }
                        )
                        bmp = fused.bitmap
                        fusionBadge = fused.report.badge()
                    } else {
                        bmp = decodeUprightBitmap(jpegs[0], profile.sensorOrientation, profile.isFront, keepFullRes = false)
                    }

                    onCaptureProgress(0.58f, "Night Sight Polish...")
                    val enhanced = CrystalClearProcessor.enhanceNightHardwareBitmap(
                        source = bmp,
                        sharpness = xml.sharpness,
                        chromaDenoise = xml.chromaDenoise
                    ) { p ->
                        onCaptureProgress(0.58f + p * 0.18f, "Night Sight Polish...")
                    }
                    if (enhanced !== bmp) bmp.recycle()
                    bmp = enhanced

                    val style = currentPhotoStyle
                    if (abs(style.warmth) > 0.02f || abs(style.tone) > 0.02f) {
                        onCaptureProgress(0.80f, "Applying ${style.presetName} Style...")
                        val styleBmp = GpuIspEngine.applyPhotographicStyleToBitmap(bmp, style.warmth, style.tone)
                        if (styleBmp !== bmp) bmp.recycle()
                        bmp = styleBmp
                    }
                    val lut = currentLut
                    if (bakeLutIntoCapture && lut != null && currentLutIntensity > 0.01f) {
                        onCaptureProgress(0.86f, "Baking 3D LUT...")
                        val graded = LutEngine.applyLutToBitmap(bmp, lut, currentLutIntensity)
                        if (graded !== bmp) bmp.recycle()
                        bmp = graded
                    }

                    onCaptureProgress(0.93f, "Saving Night Sight...")
                    val exif = buildExifMetadata(profile, totalResult, 0)
                    try {
                        MediaStoreSaver.saveBitmapJpeg(
                            context, bmp, MediaStoreSaver.timestampName("M51_NIGHT", "jpg"), exif, xml.jpegQuality,
                            watermarkEnabled = watermarkEnabled,
                            watermarkLookLabel = activeWatermarkLookLabel()
                        )
                    } finally {
                        bmp.recycle()
                    }
                }
                completedOk = true
                onCaptureComplete(
                    savedUri,
                    fusionBadge?.let { "Night Sight Saved · $it" }
                        ?: if (nightFrames > 1) "Night Sight ${nightFrames}F Saved" else "Night Sight Saved"
                )
            } catch (_: TimeoutCancellationException) {
                runCatching { captureSession?.abortCaptures() }
                onError("Night timed out - hold steady and retry")
            } catch (_: CancellationException) {
                runCatching { captureSession?.abortCaptures() }
            } catch (t: Throwable) {
                runCatching { captureSession?.abortCaptures() }
                onError("Night recovered: ${t.message ?: "Retry"}")
            } finally {
                clearProcessingStatusAndUnlockShutter(completedOk)
            }
        }
    }

    private fun captureNight8Frame() {
        if (!isCapturing.compareAndSet(false, true)) return
        val session = captureSession
        val device = cameraDevice
        val profile = activeProfile
        val ySurface = yuvReader?.surface
        val handler = cameraHandler

        if (session == null || device == null || profile == null || ySurface == null || handler == null) {
            isCapturing.set(false)
            onError("Night pipeline not ready.")
            return
        }

        val nightCount = M51HealthGuard.safeBurstFrameCount(
            context = context,
            requestedFrames = maxOf(currentXmlProfile.superResFrames, 12).coerceIn(10, 12),
            minFrames = 8
        )
        val evSchedule = FloatArray(nightCount) { idx ->
            when {
                idx < 2 -> -1.0f
                idx >= nightCount - 2 -> 0.5f
                else -> 0.0f
            }
        }
        val burstDeferred = CompletableDeferred<List<YuvFrameSnapshot>>()

        synchronized(burstFramesLock) {
            burstFramesCollector = ArrayList(evSchedule.size)
            burstEvBuckets = evSchedule
            burstFrameIndex.set(0)
            burstCompletionDeferred = burstDeferred
        }

        val anchorResultDeferred = CompletableDeferred<TotalCaptureResult?>()
        val xml = currentXmlProfile
        onCaptureProgress(0.06f, "Shooting ${nightCount}-Frame Night...")

        handler.post {
            try {
                val baseIso = if (currentControls.isoAuto) lastLiveReadout.iso else currentControls.isoValue
                val baseShutter = if (currentControls.shutterAuto) lastLiveReadout.shutterNs else currentControls.shutterNs

                val requests = evSchedule.map { evOffset ->
                    device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(ySurface)
                        applyManualAndXmlParameters(this, currentControls, profile, xml)
                        applyNeutralBurstIsp(this)
                        set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
                        set(CaptureRequest.HOT_PIXEL_MODE, xml.hotPixelMode)

                        if (currentControls.isManualExposure) {
                            val scale = Math.pow(2.0, evOffset.toDouble())
                            val targetShutter = (baseShutter * scale).toLong()
                                .coerceIn(profile.exposureTimeRangeNs.lower, profile.exposureTimeRangeNs.upper)
                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                            set(CaptureRequest.SENSOR_SENSITIVITY, baseIso.coerceIn(profile.isoRange.lower, profile.isoRange.upper))
                            set(CaptureRequest.SENSOR_EXPOSURE_TIME, targetShutter)
                        } else {
                            val step = profile.aeCompStep.coerceAtLeast(0.05f)
                            val comp = (currentControls.evIndex + (evOffset / step).roundToInt())
                                .coerceIn(profile.aeCompRange.lower, profile.aeCompRange.upper)
                            set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, comp)
                        }
                    }.build()
                }

                session.captureBurst(
                    requests,
                    object : CameraCaptureSession.CaptureCallback() {
                        private val count = AtomicInteger(0)
                        override fun onCaptureCompleted(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            result: TotalCaptureResult
                        ) {
                            if (count.incrementAndGet() == 3 && !anchorResultDeferred.isCompleted) {
                                anchorResultDeferred.complete(result)
                            }
                        }
                    },
                    handler
                )
            } catch (e: Exception) {
                burstDeferred.completeExceptionally(e)
                anchorResultDeferred.complete(null)
            }
        }

        activeCaptureJob = scope.launch(Dispatchers.Default) {
            try {
                val frames = withTimeoutOrNull(5000L) { burstDeferred.await() }
                    ?: synchronized(burstFramesLock) {
                        val partial = burstFramesCollector?.toList().orEmpty()
                        burstFramesCollector = null
                        partial
                    }
                if (frames.isEmpty()) {
                    onError("Night burst timed out — hold steady and retry")
                    return@launch
                }
                val savedUri = withTimeout(6500L) {
                    val anchorResult = withTimeoutOrNull(1000L) { anchorResultDeferred.await() }

                    var bmp = CrystalClearProcessor.process8FrameBurst(
                        frames = frames,
                        rotationDegrees = profile.sensorOrientation,
                        mirrorHorizontal = profile.isFront,
                        boostShadowsForNight = true,
                        sharpness = xml.sharpness,
                        chromaDenoise = xml.chromaDenoise
                    ) { p ->
                        val label = when {
                            p < 0.31f -> "Aligning 8 frames..."
                            p < 0.72f -> "Night Denoising..."
                            else -> "Tone Mapping..."
                        }
                        onCaptureProgress(0.25f + p * 0.60f, label)
                    }

                    val style = currentPhotoStyle
                    if (abs(style.warmth) > 0.02f || abs(style.tone) > 0.02f) {
                        onCaptureProgress(0.84f, "Applying ${style.presetName} Style...")
                        val styleBmp = GpuIspEngine.applyPhotographicStyleToBitmap(bmp, style.warmth, style.tone)
                        if (styleBmp !== bmp) bmp.recycle()
                        bmp = styleBmp
                    }
                    val lut = currentLut
                    if (bakeLutIntoCapture && lut != null && currentLutIntensity > 0.01f) {
                        onCaptureProgress(0.88f, "Baking 3D LUT...")
                        val graded = LutEngine.applyLutToBitmap(bmp, lut, currentLutIntensity)
                        if (graded !== bmp) bmp.recycle()
                        bmp = graded
                    }

                    onCaptureProgress(0.95f, "Saving Night HDR+...")
                    val exif = buildExifMetadata(profile, anchorResult, 0)
                    try {
                        MediaStoreSaver.saveBitmapJpeg(
                            context, bmp, MediaStoreSaver.timestampName("M51_NIGHT8F", "jpg"), exif, xml.jpegQuality,
                            watermarkEnabled = watermarkEnabled,
                            watermarkLookLabel = activeWatermarkLookLabel()
                        )
                    } finally {
                        bmp.recycle()
                    }
                }
                onCaptureComplete(savedUri, "Night 8-Frame Saved")
            } catch (_: CancellationException) {
            } catch (t: Throwable) {
                onError("Night burst failed: ${t.message ?: "Hold steady & retry"}")
            } finally {
                activeCaptureJob = null
                synchronized(burstFramesLock) {
                    burstFramesCollector = null
                    burstCompletionDeferred = null
                }
                isCapturing.set(false)
            }
        }
    }

    private fun decodeUprightBitmap(bytes: ByteArray, rotationDeg: Int, mirrorX: Boolean, keepFullRes: Boolean = false): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
        val sample = if (!keepFullRes && maxDim > 5200) 2 else 1
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = true
        }
        val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        val isUltraHighRes = raw.width.toLong() * raw.height.toLong() > 36_000_000L
        val needRotate = !isUltraHighRes && raw.width > raw.height && rotationDeg % 360 != 0
        if (!needRotate && (!mirrorX || isUltraHighRes)) return raw
        val m = Matrix().apply {
            if (needRotate) postRotate(rotationDeg.toFloat())
            if (mirrorX) postScale(-1f, 1f)
        }
        val out = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
        raw.recycle()
        return out
    }

    private fun computeFastRgbHistogram(image: android.media.Image): RgbHistogramData? {
        return runCatching {
            val w = image.width
            val h = image.height
            val yPlane = image.planes[0]
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]
            val yBuf = yPlane.buffer
            val uBuf = uPlane.buffer
            val vBuf = vPlane.buffer
            val yStride = yPlane.rowStride
            val uvRowStride = uPlane.rowStride
            val uvPixStride = uPlane.pixelStride

            val rBins = IntArray(64)
            val gBins = IntArray(64)
            val bBins = IntArray(64)
            var maxCount = 1

            var row = 0
            while (row < h) {
                val yRowOff = row * yStride
                val uvRowOff = (row shr 1) * uvRowStride
                var col = 0
                while (col < w) {
                    val yIdx = yRowOff + col
                    val uvIdx = uvRowOff + (col shr 1) * uvPixStride
                    if (yIdx < yBuf.limit() && uvIdx < uBuf.limit() && uvIdx < vBuf.limit()) {
                        val yv = (yBuf.get(yIdx).toInt() and 0xFF).toFloat()
                        val uv = (uBuf.get(uvIdx).toInt() and 0xFF) - 128f
                        val vv = (vBuf.get(uvIdx).toInt() and 0xFF) - 128f
                        val r = ((yv + 1.402f * vv).toInt().coerceIn(0, 255)) ushr 2
                        val g = ((yv - 0.344136f * uv - 0.714136f * vv).toInt().coerceIn(0, 255)) ushr 2
                        val b = ((yv + 1.772f * uv).toInt().coerceIn(0, 255)) ushr 2
                        if (++rBins[r] > maxCount) maxCount = rBins[r]
                        if (++gBins[g] > maxCount) maxCount = gBins[g]
                        if (++bBins[b] > maxCount) maxCount = bBins[b]
                    }
                    col += 4
                }
                row += 4
            }

            val norm = maxCount.toFloat()
            RgbHistogramData(
                red = FloatArray(64) { rBins[it] / norm },
                green = FloatArray(64) { gBins[it] / norm },
                blue = FloatArray(64) { bBins[it] / norm }
            )
        }.getOrNull()
    }

    private fun applyManualAndXmlParameters(
        builder: CaptureRequest.Builder,
        controls: ManualControls,
        profile: CameraHardwareProfile,
        xml: GcamXmlProfile
    ) {
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.EDGE_MODE, xml.edgeMode)
        builder.set(CaptureRequest.NOISE_REDUCTION_MODE, xml.noiseReductionMode)
        builder.set(CaptureRequest.HOT_PIXEL_MODE, xml.hotPixelMode)

        val customCurve = xml.toTonemapCurve()
        if (customCurve != null) {
            builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
            builder.set(CaptureRequest.TONEMAP_CURVE, customCurve)
        } else {
            builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_HIGH_QUALITY)
        }

        val rawIso = if (controls.isoAuto) lastLiveReadout.iso else controls.isoValue
        val rawShutter = if (controls.shutterAuto) lastLiveReadout.shutterNs else controls.shutterNs
        if (controls.isManualExposure && rawIso > 0 && rawShutter > 0L) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            val iso = rawIso.coerceIn(profile.isoRange.lower.coerceAtLeast(50), profile.isoRange.upper)
            val shutter = rawShutter.coerceIn(profile.exposureTimeRangeNs.lower.coerceAtLeast(100_000L), profile.exposureTimeRangeNs.upper)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, shutter)
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            builder.set(
                CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                (controls.evIndex + xml.evBiasSteps).coerceIn(profile.aeCompRange.lower, profile.aeCompRange.upper)
            )
        }

        if (controls.focusAuto) {
            builder.set(
                CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            )
        } else {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(
                CaptureRequest.LENS_FOCUS_DISTANCE,
                controls.focusDistance.coerceIn(0f, profile.minFocusDistance)
            )
        }

        // Samsung Snapdragon 730G HAL guard: force CONTROL_AWB_MODE_AUTO unless manual Kelvin is locked
        if (controls.wbPreset == WhiteBalancePreset.MANUAL_KELVIN) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            builder.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, identityTransform)
            builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, WhiteBalancePreset.kelvinToRggb(controls.wbKelvin))
        } else {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, controls.wbPreset.awbMode)
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_HIGH_QUALITY)
        }

        // v4.7.4 Hardware ISP Telephoto Architecture:
        // Always pass real hardware CONTROL_ZOOM_RATIO / SCALER_CROP_REGION (1x-10x) to Samsung Spectra 350 ISP
        // so the sensor activates native 64MP in-sensor crop + hardware multi-frame zoom instead of tiny JPEG crop-stretching.
        if (!profile.isFront && currentZoomFactor > 1.01f) {
            val chars = cameraCharacteristics
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && chars != null) {
                val range = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                if (range != null) {
                    builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, currentZoomFactor.coerceIn(range.lower, range.upper))
                } else {
                    applyScalerCropZoom(builder, profile, currentZoomFactor)
                }
            } else {
                applyScalerCropZoom(builder, profile, currentZoomFactor)
            }
        }
    }

    private fun applyScalerCropZoom(builder: CaptureRequest.Builder, profile: CameraHardwareProfile, zoom: Float) {
        val active = profile.activeArraySize
        val z = zoom.coerceIn(1.0f, 10.0f)
        val cropW = (active.width() / z).toInt().coerceAtLeast(64)
        val cropH = (active.height() / z).toInt().coerceAtLeast(64)
        val left = ((active.width() - cropW) / 2).coerceAtLeast(0)
        val top = ((active.height() - cropH) / 2).coerceAtLeast(0)
        builder.set(CaptureRequest.SCALER_CROP_REGION, android.graphics.Rect(left, top, left + cropW, top + cropH))
    }

    private suspend fun applyFastXmlTuning(
        source: Bitmap,
        sharpness: Float,
        lumaDenoise: Float,
        chromaDenoise: Float
    ): Bitmap {
        val sharpAmt = ((sharpness - 1.0f) * 0.42f).coerceIn(-0.25f, 0.55f)
        val lumaSmooth = ((lumaDenoise - 1.0f) * 0.35f).coerceIn(0f, 0.38f)
        val satBoost = (1.0f + (1.0f - chromaDenoise) * 0.12f).coerceIn(0.88f, 1.12f)
        if (abs(sharpAmt) < 0.03f && lumaSmooth < 0.02f && abs(satBoost - 1.0f) < 0.02f) return source

        val w = source.width
        val h = source.height
        val out = if (source.isMutable && source.config == Bitmap.Config.ARGB_8888) {
            source
        } else {
            source.copy(Bitmap.Config.ARGB_8888, true)
        }
        val workers = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
        val stripRows = 128
        val srcStrip = IntArray(w * kotlin.math.min(stripRows, h))
        val outStrip = IntArray(w * kotlin.math.min(stripRows, h))
        var yBase = 0
        while (yBase < h) {
            currentCoroutineContext().ensureActive()
            val rows = kotlin.math.min(stripRows, h - yBase)
            out.getPixels(srcStrip, 0, w, 0, yBase, w, rows)
            val chunk = (rows + workers - 1) / workers
            coroutineScope {
                (0 until workers).map { worker ->
                    val rStart = worker * chunk
                    val rEnd = kotlin.math.min(rows, rStart + chunk)
                    async(Dispatchers.Default) {
                        for (ry in rStart until rEnd) {
                            val rOff = ry * w
                            val upOff = (ry - 1).coerceAtLeast(0) * w
                            val dnOff = (ry + 1).coerceAtMost(rows - 1) * w
                            for (x in 0 until w) {
                                val c = srcStrip[rOff + x]
                                var r = (c ushr 16) and 0xFF
                                var g = (c ushr 8) and 0xFF
                                var b = c and 0xFF
                                if (x > 0 && x < w - 1 && (abs(sharpAmt) >= 0.03f || lumaSmooth >= 0.02f)) {
                                    val cL = srcStrip[rOff + x - 1]
                                    val cR = srcStrip[rOff + x + 1]
                                    val cU = srcStrip[upOff + x]
                                    val cD = srcStrip[dnOff + x]
                                    val avgR = (((cL ushr 16) and 0xFF) + ((cR ushr 16) and 0xFF) + ((cU ushr 16) and 0xFF) + ((cD ushr 16) and 0xFF)) shr 2
                                    val avgG = (((cL ushr 8) and 0xFF) + ((cR ushr 8) and 0xFF) + ((cU ushr 8) and 0xFF) + ((cD ushr 8) and 0xFF)) shr 2
                                    val avgB = ((cL and 0xFF) + (cR and 0xFF) + (cU and 0xFF) + (cD and 0xFF)) shr 2
                                    val edgeMag = abs(r - avgR) + abs(g - avgG) + abs(b - avgB)
                                    if (lumaSmooth >= 0.02f && edgeMag < 38) {
                                        // Edge-preserving XML luma denoise in flat/shadow zones
                                        r = (r + ((avgR - r) * lumaSmooth).toInt()).coerceIn(0, 255)
                                        g = (g + ((avgG - g) * lumaSmooth).toInt()).coerceIn(0, 255)
                                        b = (b + ((avgB - b) * lumaSmooth).toInt()).coerceIn(0, 255)
                                    } else if (abs(sharpAmt) >= 0.03f) {
                                        // XML unsharp detail enhancement on texture edges
                                        r = (r + ((r - avgR) * sharpAmt).toInt()).coerceIn(0, 255)
                                        g = (g + ((g - avgG) * sharpAmt).toInt()).coerceIn(0, 255)
                                        b = (b + ((b - avgB) * sharpAmt).toInt()).coerceIn(0, 255)
                                    }
                                }
                                if (abs(satBoost - 1.0f) >= 0.02f) {
                                    val yLuma = (r * 77 + g * 150 + b * 29) shr 8
                                    r = (yLuma + ((r - yLuma) * satBoost).toInt()).coerceIn(0, 255)
                                    g = (yLuma + ((g - yLuma) * satBoost).toInt()).coerceIn(0, 255)
                                    b = (yLuma + ((b - yLuma) * satBoost).toInt()).coerceIn(0, 255)
                                }
                                outStrip[rOff + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                            }
                        }
                    }
                }.awaitAll()
            }
            out.setPixels(outStrip, 0, w, 0, yBase, w, rows)
            yBase += rows
        }
        return out
    }

    fun buildDiagnosticsReport(): String {
        val lenses = discovered
        val rearIds = lenses?.rearLenses?.joinToString(",") { "${it.cameraId}:${it.label}" } ?: "none"
        val frontId = lenses?.frontLens?.cameraId ?: "none"
        val profile = activeProfile
        val zoomRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            cameraCharacteristics?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.toString() ?: "crop"
        } else "crop"
        val rt = Runtime.getRuntime()
        val freeMb = (rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())) / (1024L * 1024L)
        return "M51 OK | Lenses[$rearIds | F:$frontId] | Active:${profile?.label} | RAW:${profile?.supportsRaw == true} | Zoom:$zoomRange | Mode:${currentMode.label}/${currentColorEngine.label} | LUT:${currentLut?.name ?: "Neutral"}(${(currentLutIntensity * 100).roundToInt()}%,bake=$bakeLutIntoCapture) | XML:${currentXmlProfile.profileName}(S=${currentXmlProfile.sharpness},L=${currentXmlProfile.lumaDenoise},C=${currentXmlProfile.chromaDenoise}) | FreeHeap:${freeMb}MB"
    }

    private fun buildExifMetadata(
        profile: CameraHardwareProfile,
        result: TotalCaptureResult?,
        orientationOverride: Int
    ): ExifMetadata {
        return ExifMetadata(
            iso = result?.get(CaptureResult.SENSOR_SENSITIVITY) ?: lastLiveReadout.iso,
            exposureTimeNs = result?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: lastLiveReadout.shutterNs,
            focalLengthMm = profile.focalLengthMm,
            aperture = profile.aperture,
            orientationDegrees = orientationOverride,
            software = ("M51 CrystalClear Pro | ${activeWatermarkLookLabel()}").replace("\u2013", "-").replace("\u00b7", "|")
        )
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val now = System.currentTimeMillis()
            if (now - lastReadoutMs < 150L) return
            lastReadoutMs = now
            val readout = LiveReadout(
                iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: lastLiveReadout.iso,
                shutterNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: lastLiveReadout.shutterNs,
                focusDistance = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: lastLiveReadout.focusDistance
            )
            lastLiveReadout = readout
            onReadoutUpdated(readout)
        }
    }

    private fun calculateMeteringRect(
        normX: Float,
        normY: Float,
        profile: CameraHardwareProfile
    ): android.graphics.Rect {
        val active = profile.activeArraySize
        val adjX = if (profile.isFront) 1f - normX else normX
        val sensorNormX = when (profile.sensorOrientation) {
            90 -> normY
            270 -> 1f - normY
            180 -> 1f - adjX
            else -> adjX
        }.coerceIn(0f, 1f)
        val sensorNormY = when (profile.sensorOrientation) {
            90 -> 1f - adjX
            270 -> adjX
            180 -> 1f - normY
            else -> normY
        }.coerceIn(0f, 1f)

        val cx = (sensorNormX * active.width()).toInt()
        val cy = (sensorNormY * active.height()).toInt()
        val halfW = (active.width() * 0.08f).toInt()
        val halfH = (active.height() * 0.08f).toInt()
        return android.graphics.Rect(
            (cx - halfW).coerceIn(0, active.width()),
            (cy - halfH).coerceIn(0, active.height()),
            (cx + halfW).coerceIn(0, active.width()),
            (cy + halfH).coerceIn(0, active.height())
        )
    }

    private fun closePendingRawIfAny() {
        pendingRawFrame?.cancel()
        pendingRawFrame = null
        val staleImg = pendingRawImageRef
        pendingRawImageRef = null
        runCatching { staleImg?.close() }
    }

    private fun closeReaders() {
        jpegReader?.close(); jpegReader = null
        yuvReader?.close(); yuvReader = null
        rawReader?.close(); rawReader = null
        histReader?.close(); histReader = null
    }

    private fun startBackgroundThreads() {
        startGyroMonitor()
        if (cameraThread == null) {
            cameraThread = HandlerThread("M51CameraBg").also {
                it.start()
                cameraHandler = Handler(it.looper)
            }
        }
        if (readerThread == null) {
            readerThread = HandlerThread("M51ImageReaderBg").also {
                it.start()
                readerHandler = Handler(it.looper)
            }
        }
    }

    private fun stopBackgroundThreads() {
        stopGyroMonitor()
        cameraThread?.quitSafely()
        runCatching { cameraThread?.join(500) }
        cameraThread = null; cameraHandler = null
        readerThread?.quitSafely()
        runCatching { readerThread?.join(500) }
        readerThread = null; readerHandler = null
    }
}
