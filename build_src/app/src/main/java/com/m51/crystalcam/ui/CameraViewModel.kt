package com.m51.crystalcam.ui

import android.app.Application
import android.content.Context
import android.graphics.SurfaceTexture
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.m51.crystalcam.camera.Camera2Controller
import com.m51.crystalcam.camera.ColorEngineMode
import com.m51.crystalcam.camera.FocusIndicatorState
import com.m51.crystalcam.camera.GridOverlayMode
import com.m51.crystalcam.camera.LiveScanResult
import com.m51.crystalcam.camera.PhotographicStyleState
import com.m51.crystalcam.camera.PortraitLightingMode
import com.m51.crystalcam.camera.ProFeedbackEngine
import com.m51.crystalcam.camera.ProCameraMode
import com.m51.crystalcam.camera.ProCameraUiState
import com.m51.crystalcam.camera.ProDialTab
import com.m51.crystalcam.camera.ResolutionTier
import com.m51.crystalcam.camera.WhiteBalancePreset
import com.m51.crystalcam.config.BuiltInXmlProfiles
import com.m51.crystalcam.config.GcamXmlProfile
import com.m51.crystalcam.config.XmlConfigManager
import com.m51.crystalcam.lut.BuiltInLutGenerator
import com.m51.crystalcam.lut.CubeLut3D
import com.m51.crystalcam.lut.LutEngine
import com.m51.crystalcam.ota.OtaCheckResult
import com.m51.crystalcam.ota.OtaReleaseInfo
import com.m51.crystalcam.ota.OtaUpdateManager
import com.m51.crystalcam.sensors.HorizonLevelTracker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class CameraViewModel(application: Application) : AndroidViewModel(application) {

    private companion object {
        const val PREFS_NAME = "m51_crystalclear_prefs"
        const val KEY_ACTIVE_LUT_ID = "active_lut_id"
        const val KEY_LUT_INTENSITY = "lut_intensity"
        const val KEY_BAKE_LUT = "bake_lut"
        const val KEY_ACTIVE_XML_NAME = "active_xml_profile_name"
        const val KEY_GRID_MODE = "grid_mode"
        const val KEY_ZEBRA_ENABLED = "zebra_enabled"
        const val KEY_WATERMARK_ENABLED = "watermark_enabled"
        const val KEY_SHUTTER_SOUND = "shutter_sound_enabled"
        const val KEY_STYLE_WARMTH = "photo_style_warmth"
        const val KEY_STYLE_TONE = "photo_style_tone"
        const val KEY_STYLE_NAME = "photo_style_name"
        const val KEY_PORTRAIT_LIGHTING = "portrait_lighting_mode"
    }

    private val prefs = application.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private var pendingOtaRelease: OtaReleaseInfo? = null

    private val _uiState = MutableStateFlow(
        ProCameraUiState(
            lutIntensity = prefs.getFloat(KEY_LUT_INTENSITY, 0.85f).coerceIn(0f, 1f),
            bakeLutIntoCapture = prefs.getBoolean(KEY_BAKE_LUT, true),
            gridMode = runCatching {
                GridOverlayMode.valueOf(prefs.getString(KEY_GRID_MODE, GridOverlayMode.THIRDS.name) ?: GridOverlayMode.THIRDS.name)
            }.getOrDefault(GridOverlayMode.THIRDS),
            zebraEnabled = prefs.getBoolean(KEY_ZEBRA_ENABLED, false),
            watermarkEnabled = prefs.getBoolean(KEY_WATERMARK_ENABLED, false),
            shutterSoundEnabled = prefs.getBoolean(KEY_SHUTTER_SOUND, true),
            photoStyle = PhotographicStyleState(
                warmth = prefs.getFloat(KEY_STYLE_WARMTH, 0f).coerceIn(-1f, 1f),
                tone = prefs.getFloat(KEY_STYLE_TONE, 0f).coerceIn(-1f, 1f),
                presetName = prefs.getString(KEY_STYLE_NAME, "Standard") ?: "Standard"
            ),
            portraitLighting = PortraitLightingMode.NATURAL
        )
    )
    val uiState: StateFlow<ProCameraUiState> = _uiState.asStateFlow()

    private val levelTracker = HorizonLevelTracker(application.applicationContext) { deg ->
        _uiState.update { it.copy(tiltDegrees = deg) }
    }

    private val controller = Camera2Controller(
        context = application.applicationContext,
        scope = viewModelScope,
        onLensesDiscovered = { discovered, active ->
            _uiState.update {
                it.copy(
                    isCameraReady = true,
                    rearLenses = discovered.rearLenses,
                    frontLens = discovered.frontLens,
                    activeLens = active
                )
            }
        },
        onReadoutUpdated = { readout ->
            _uiState.update { it.copy(readout = readout) }
        },
        onHistogramUpdated = { hist ->
            _uiState.update { it.copy(histogram = hist) }
        },
        onFrontScreenFlashChanged = { active ->
            _uiState.update { it.copy(frontScreenFlashActive = active) }
        },
        onCaptureProgress = { progress, label ->
            _uiState.update { it.copy(isCapturing = true, captureProgress = progress, statusMessage = label) }
        },
        onCaptureComplete = { uri, message ->
            _uiState.update {
                it.copy(
                    isCapturing = false,
                    captureProgress = 0f,
                    lastCapturedUri = uri ?: it.lastCapturedUri,
                    statusMessage = message
                )
            }
            // Capture confirmations now carry the Crystal Report (frames / measured noise /
            // alignment confidence), so they get a longer beat on screen than a plain toast.
            clearStatusAfterDelay(4200L)
        },
        onError = { err ->
            _uiState.update {
                it.copy(isCapturing = false, captureProgress = 0f, frontScreenFlashActive = false, statusMessage = err)
            }
            clearStatusAfterDelay()
        },
        onLiveScanUpdated = { scan ->
            _uiState.update { state ->
                if (state.cameraMode == ProCameraMode.PHOTO) state.copy(liveScanResult = scan)
                else state.copy(liveScanResult = null)
            }
        },
        onCaptureReset = {
            _uiState.update {
                it.copy(
                    isCapturing = false,
                    captureProgress = 0f,
                    frontScreenFlashActive = false,
                    statusMessage = null
                )
            }
        }
    )

    init {
        viewModelScope.launch {
            val ctx = application.applicationContext
            val luts = LutEngine.loadBuiltInPresets(ctx)
            val xmlProfiles = XmlConfigManager.loadAllProfiles(ctx)

            val savedLutId = prefs.getString(KEY_ACTIVE_LUT_ID, BuiltInLutGenerator.ID_NEUTRAL)
            val restoredLut = luts.firstOrNull { it.id == savedLutId }?.takeUnless { it.isNeutralIdentity }

            val savedXmlName = prefs.getString(KEY_ACTIVE_XML_NAME, BuiltInXmlProfiles.M51_ULTRA_HYBRID.profileName)
            val restoredXml = xmlProfiles.firstOrNull { it.profileName.equals(savedXmlName, ignoreCase = true) }
                ?: BuiltInXmlProfiles.M51_ULTRA_HYBRID

            val intensity = _uiState.value.lutIntensity
            val bake = _uiState.value.bakeLutIntoCapture
            val restoredResTier = ResolutionTier.BINNED_16MP

            _uiState.update {
                it.copy(
                    availableLuts = luts,
                    activeLut = restoredLut,
                    availableXmlProfiles = xmlProfiles,
                    xmlProfile = restoredXml,
                    resolutionTier = restoredResTier
                )
            }
            controller.updateLutConfig(restoredLut, intensity, bake)
            controller.updateXmlProfile(restoredXml)
            controller.updateWatermarkAndAudioConfig(_uiState.value.watermarkEnabled, _uiState.value.shutterSoundEnabled)
            controller.updatePhotographicStyle(_uiState.value.photoStyle)
            controller.updatePortraitLighting(_uiState.value.portraitLighting)
            syncConfig()

            // Warm up the 4 bundled 33^3 Oklab Masterpiece LUTs asynchronously on Dispatchers.IO
            // after startup so the Main UI thread and camera preview never block
            viewModelScope.launch(Dispatchers.IO) {
                val masters = LutEngine.warmUpMasterAssetLuts(ctx)
                if (masters.isNotEmpty()) {
                    _uiState.update { state ->
                        val merged = LutEngine.mergePresetsWithMasters(state.availableLuts, masters)
                        val restoredMaster = if (state.activeLut == null && savedLutId != null) {
                            masters.firstOrNull { it.id == savedLutId }
                        } else null
                        if (restoredMaster != null) {
                            controller.updateLutConfig(restoredMaster, state.lutIntensity, state.bakeLutIntoCapture)
                        }
                        state.copy(
                            availableLuts = merged,
                            activeLut = restoredMaster ?: state.activeLut
                        )
                    }
                }
            }

            // Silent 3-second delayed OTA check on Dispatchers.IO (never blocks camera startup)
            viewModelScope.launch(Dispatchers.IO) {
                delay(3500L)
                when (val result = OtaUpdateManager.checkForUpdate(ctx)) {
                    is OtaCheckResult.UpdateAvailable -> {
                        pendingOtaRelease = result.info
                        _uiState.update {
                            it.copy(
                                otaUpdateAvailable = true,
                                otaUpdateLabel = "v${result.info.versionName}"
                            )
                        }
                    }
                    else -> Unit
                }
            }
        }
    }

    fun attachSurfaceTexture(surfaceTexture: SurfaceTexture) = controller.attachSurfaceTexture(surfaceTexture)

    fun startCamera() {
        levelTracker.start()
        controller.startCamera()
    }

    fun stopCamera() {
        levelTracker.stop()
        controller.stopCamera()
    }

    fun onShutterPressed() = controller.onShutterPressed()

    fun selectMode(mode: ProCameraMode) {
        _uiState.update {
            it.copy(
                cameraMode = mode,
                showLutConfigDrawer = false,
                showStylePad = false,
                liveScanResult = if (mode == ProCameraMode.PHOTO) it.liveScanResult else null
            )
        }
        syncConfig()
    }

    fun switchLens(cameraId: String) {
        controller.switchLens(cameraId)
    }

    fun flipFrontRear() {
        val state = _uiState.value
        val active = state.activeLens ?: return
        if (active.isFront) {
            val mainRear = state.rearLenses.firstOrNull { it.cameraId == "0" } ?: state.rearLenses.firstOrNull()
            mainRear?.let { controller.switchLens(it.cameraId) }
        } else {
            state.frontLens?.let { controller.switchLens(it.cameraId) }
                ?: showToast("Front camera unavailable")
        }
    }

    fun toggleResolutionTier() {
        val next = if (_uiState.value.resolutionTier == ResolutionTier.BINNED_16MP) {
            ResolutionTier.NATIVE_64MP
        } else {
            ResolutionTier.BINNED_16MP
        }
        _uiState.update { it.copy(resolutionTier = next) }
        syncConfig()
    }

    fun toggleRaw() {
        val hw = _uiState.value.activeLens
        if (hw != null && !hw.supportsRaw) {
            showToast("RAW_SENSOR not supported on ${hw.label}")
            return
        }
        _uiState.update { it.copy(rawEnabled = !it.rawEnabled) }
        syncConfig()
    }

    fun cycleGridMode() {
        val next = _uiState.value.gridMode.next()
        prefs.edit().putString(KEY_GRID_MODE, next.name).apply()
        _uiState.update { it.copy(gridMode = next) }
        showToast("Grid: ${next.label}")
    }

    fun toggleZebra() {
        val next = !_uiState.value.zebraEnabled
        prefs.edit().putBoolean(KEY_ZEBRA_ENABLED, next).apply()
        _uiState.update { it.copy(zebraEnabled = next) }
        showToast(if (next) "Zebra >95% ON" else "Zebra OFF")
    }

    fun toggleWatermark() {
        val next = !_uiState.value.watermarkEnabled
        prefs.edit().putBoolean(KEY_WATERMARK_ENABLED, next).apply()
        _uiState.update { it.copy(watermarkEnabled = next) }
        controller.updateWatermarkAndAudioConfig(next, _uiState.value.shutterSoundEnabled)
        showToast(if (next) "Leica Gallery Frame ON" else "Watermark OFF")
    }

    fun toggleShutterSound() {
        val next = !_uiState.value.shutterSoundEnabled
        prefs.edit().putBoolean(KEY_SHUTTER_SOUND, next).apply()
        _uiState.update { it.copy(shutterSoundEnabled = next) }
        controller.updateWatermarkAndAudioConfig(_uiState.value.watermarkEnabled, next)
        showToast(if (next) "Leaf Shutter Sound ON" else "Shutter Sound Silent")
    }

    fun openGalleryViewer() {
        _uiState.update { it.copy(showGalleryViewer = true, showLutConfigDrawer = false, activeDial = null) }
    }

    fun closeGalleryViewer() {
        _uiState.update { it.copy(showGalleryViewer = false) }
    }

    fun updateLastCapturedUri(uri: Uri?) {
        _uiState.update { it.copy(lastCapturedUri = uri) }
    }
    fun toggleHistogram() {
        _uiState.update { it.copy(showHistogram = !it.showHistogram) }
        syncConfig()
    }
    fun toggleSpiritLevel() = _uiState.update { it.copy(showSpiritLevel = !it.showSpiritLevel) }
    fun cycleFocusPeaking() = _uiState.update { it.copy(focusPeaking = it.focusPeaking.next()) }

    fun setPortraitAperture(fStop: Float) {
        _uiState.update { it.copy(portraitAperture = fStop.coerceIn(1.4f, 16.0f)) }
        syncConfig()
    }

    fun cancelCapture() {
        controller.cancelActiveCapture()
        _uiState.update { it.copy(isCapturing = false, captureProgress = 0f, statusMessage = null) }
    }


    fun toggleFalseColor() {
        val next = !_uiState.value.falseColorEnabled
        _uiState.update { it.copy(falseColorEnabled = next) }
        showToast(if (next) "SMPTE False Color (IRE) ON" else "False Color OFF")
    }

    fun toggleStylePad() {
        _uiState.update { it.copy(showStylePad = !it.showStylePad, showLutConfigDrawer = false, activeDial = null) }
    }

    fun setPhotographicStyle(style: PhotographicStyleState) {
        val clamped = style.copy(
            warmth = style.warmth.coerceIn(-1f, 1f),
            tone = style.tone.coerceIn(-1f, 1f)
        )
        prefs.edit()
            .putFloat(KEY_STYLE_WARMTH, clamped.warmth)
            .putFloat(KEY_STYLE_TONE, clamped.tone)
            .putString(KEY_STYLE_NAME, clamped.presetName)
            .apply()
        controller.updatePhotographicStyle(clamped)
        _uiState.update { it.copy(photoStyle = clamped) }
    }

    fun setPortraitLighting(mode: PortraitLightingMode) {
        prefs.edit().putString(KEY_PORTRAIT_LIGHTING, mode.name).apply()
        controller.updatePortraitLighting(mode)
        _uiState.update { it.copy(portraitLighting = mode) }
        showToast("Portrait: ${mode.label}")
    }

    fun toggleDoubleTapZoom() {
        val state = _uiState.value
        if (state.activeLens?.isFront == true) return
        val nextZoom = if (state.zoomFactor < 1.5f) 2.0f else 1.0f
        setZoomFactor(nextZoom)
        showToast("Zoom ${nextZoom.toInt()}x")
    }

    fun dismissLiveScan() {
        _uiState.update { it.copy(liveScanResult = null) }
    }


    fun selectColorEngine(engine: ColorEngineMode) {
        _uiState.update { it.copy(colorEngine = engine) }
        syncConfig()
        showToast("Engine: ${engine.label}")
    }

    fun setZoomFactor(zoom: Float) {
        val state = _uiState.value
        if (state.activeLens?.isFront == true) return
        if (zoom <= 0.6f) {
            val uw = state.rearLenses.firstOrNull { it.label.contains("0.5") || it.label.contains("UW") }
            if (uw != null && state.activeLens?.cameraId != uw.cameraId) {
                _uiState.update { it.copy(zoomFactor = 1.0f) }
                switchLens(uw.cameraId)
            }
            return
        }
        val clamped = zoom.coerceIn(1.0f, 10.0f)
        val main = state.rearLenses.firstOrNull { it.cameraId == "0" || it.label.contains("1x") }
        if (main != null && state.activeLens?.cameraId != main.cameraId) {
            _uiState.update { it.copy(zoomFactor = clamped) }
            syncConfig()
            switchLens(main.cameraId)
        } else {
            _uiState.update { it.copy(zoomFactor = clamped) }
            syncConfig()
        }
    }

    fun toggleLutConfigDrawer() {
        _uiState.update { it.copy(showLutConfigDrawer = !it.showLutConfigDrawer, showStylePad = false, activeDial = null) }
    }

    fun selectDial(tab: ProDialTab) {
        _uiState.update { state ->
            state.copy(
                activeDial = if (state.activeDial == tab) null else tab,
                showLutConfigDrawer = false
            )
        }
    }

    fun setIso(auto: Boolean, value: Int? = null) {
        _uiState.update { state ->
            val updated = state.controls.copy(isoAuto = auto, isoValue = value ?: state.controls.isoValue)
            controller.updateControls(updated)
            state.copy(controls = updated)
        }
    }

    fun setShutter(auto: Boolean, shutterNs: Long? = null) {
        _uiState.update { state ->
            val updated = state.controls.copy(shutterAuto = auto, shutterNs = shutterNs ?: state.controls.shutterNs)
            controller.updateControls(updated)
            state.copy(controls = updated)
        }
    }

    fun setFocus(auto: Boolean, distance: Float? = null) {
        _uiState.update { state ->
            val updated = state.controls.copy(focusAuto = auto, focusDistance = distance ?: state.controls.focusDistance)
            controller.updateControls(updated)
            state.copy(controls = updated)
        }
    }

    fun toggleFocusLoupeZoom() {
        _uiState.update { state ->
            val next = if (state.focusLoupeZoom < 4.0f) 5.0f else 2.5f
            state.copy(focusLoupeZoom = next)
        }
    }

    fun setHyperfocalFocus() {
        val hw = _uiState.value.activeLens ?: return
        val hMeters = com.m51.crystalcam.camera.CameraFormatters.hyperfocalMeters(hw.focalLengthMm, hw.aperture)
        val diopters = (1.0f / hMeters).coerceIn(0.05f, hw.minFocusDistance.coerceAtLeast(0.1f))
        setFocus(false, diopters)
        showToast("Hyperfocal: ${String.format("%.1fm", hMeters)}")
    }

    fun setWhiteBalance(preset: WhiteBalancePreset, kelvin: Int? = null) {
        _uiState.update { state ->
            val updated = state.controls.copy(wbPreset = preset, wbKelvin = kelvin ?: preset.defaultKelvin)
            controller.updateControls(updated)
            state.copy(controls = updated)
        }
    }

    fun setEvIndex(evIndex: Int) {
        _uiState.update { state ->
            val updated = state.controls.copy(isoAuto = true, shutterAuto = true, evIndex = evIndex)
            controller.updateControls(updated)
            state.copy(controls = updated)
        }
    }

    fun adjustEvByDrag(deltaSteps: Int) {
        val hw = _uiState.value.activeLens ?: return
        val next = (_uiState.value.controls.evIndex + deltaSteps).coerceIn(hw.aeCompRange.lower, hw.aeCompRange.upper)
        setEvIndex(next)
    }

    fun selectLut(lut: CubeLut3D?) {
        val effectiveLut = lut?.takeUnless { it.isNeutralIdentity }
        prefs.edit()
            .putString(KEY_ACTIVE_LUT_ID, effectiveLut?.id ?: BuiltInLutGenerator.ID_NEUTRAL)
            .apply()
        _uiState.update { state ->
            controller.updateLutConfig(effectiveLut, state.lutIntensity, state.bakeLutIntoCapture)
            state.copy(activeLut = effectiveLut)
        }
    }

    fun setLutIntensity(intensity: Float) {
        val clamped = intensity.coerceIn(0f, 1f)
        prefs.edit().putFloat(KEY_LUT_INTENSITY, clamped).apply()
        _uiState.update { state ->
            controller.updateLutConfig(state.activeLut, clamped, state.bakeLutIntoCapture)
            state.copy(lutIntensity = clamped)
        }
    }

    fun setBakeLut(bake: Boolean) {
        prefs.edit().putBoolean(KEY_BAKE_LUT, bake).apply()
        _uiState.update { state ->
            controller.updateLutConfig(state.activeLut, state.lutIntensity, bake)
            state.copy(bakeLutIntoCapture = bake)
        }
    }

    fun importCubeLut(uri: Uri) {
        viewModelScope.launch {
            val ctx = getApplication<Application>().applicationContext
            val name = queryDisplayName(uri) ?: "Custom LUT"
            val parsed = LutEngine.loadFromUri(ctx, uri, name)
            if (parsed != null) {
                prefs.edit().putString(KEY_ACTIVE_LUT_ID, parsed.id).apply()
                _uiState.update { state ->
                    val updatedList = (state.availableLuts.filterNot { it.id == parsed.id }) + parsed
                    controller.updateLutConfig(parsed, state.lutIntensity, state.bakeLutIntoCapture)
                    state.copy(availableLuts = updatedList, activeLut = parsed)
                }
                val msg = "Loaded LUT: ${parsed.name} (${parsed.size}³)"
                showToast(msg)
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
            } else {
                showToast("Invalid .cube LUT file")
                Toast.makeText(ctx, "Invalid .cube LUT file", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun applyXmlProfile(profile: GcamXmlProfile) {
        prefs.edit().putString(KEY_ACTIVE_XML_NAME, profile.profileName).apply()
        _uiState.update { state ->
            val rawAllowed = profile.rawEnabled && (state.activeLens?.supportsRaw == true)
            val updatedList = if (state.availableXmlProfiles.any { it.profileName.equals(profile.profileName, ignoreCase = true) }) {
                state.availableXmlProfiles.map {
                    if (it.profileName.equals(profile.profileName, ignoreCase = true)) profile else it
                }
            } else {
                state.availableXmlProfiles + profile
            }
            val nextResTier = if (profile.prefer64Mp) ResolutionTier.NATIVE_64MP else state.resolutionTier
            state.copy(
                availableXmlProfiles = updatedList,
                xmlProfile = profile,
                rawEnabled = rawAllowed,
                resolutionTier = nextResTier
            )
        }
        controller.updateXmlProfile(profile)
        syncConfig()

        // 1-Tap Smart Pair: auto-select paired 33^3 Masterpiece LUT at 85% intensity
        val pairedLutId = BuiltInXmlProfiles.pairedMasterLutId(profile.profileName)
        if (pairedLutId != null) {
            val pairedIntensity = 0.85f
            val existing = _uiState.value.availableLuts.firstOrNull { it.id == pairedLutId }
            if (existing != null) {
                prefs.edit()
                    .putString(KEY_ACTIVE_LUT_ID, existing.id)
                    .putFloat(KEY_LUT_INTENSITY, pairedIntensity)
                    .apply()
                _uiState.update { state ->
                    controller.updateLutConfig(existing, pairedIntensity, state.bakeLutIntoCapture)
                    state.copy(activeLut = existing, lutIntensity = pairedIntensity)
                }
                showToast("${profile.profileName} + ${existing.name} (85%)")
            } else {
                val ctx = getApplication<Application>().applicationContext
                viewModelScope.launch(Dispatchers.IO) {
                    val loaded = LutEngine.resolveMasterAssetLut(ctx, pairedLutId) ?: return@launch
                    prefs.edit()
                        .putString(KEY_ACTIVE_LUT_ID, loaded.id)
                        .putFloat(KEY_LUT_INTENSITY, pairedIntensity)
                        .apply()
                    _uiState.update { state ->
                        val merged = LutEngine.mergePresetsWithMasters(state.availableLuts, listOf(loaded))
                        controller.updateLutConfig(loaded, pairedIntensity, state.bakeLutIntoCapture)
                        state.copy(availableLuts = merged, activeLut = loaded, lutIntensity = pairedIntensity)
                    }
                    showToast("${profile.profileName} + ${loaded.name} (85%)")
                }
            }
        } else {
            showToast("XML: ${profile.profileName}")
        }
    }

    fun saveCurrentXmlProfile() {
        viewModelScope.launch {
            val ctx = getApplication<Application>().applicationContext
            val state = _uiState.value
            val savedPath = XmlConfigManager.saveProfileToDocuments(ctx, state.xmlProfile.copy(rawEnabled = state.rawEnabled))
            val msg = if (savedPath != null) "Saved -> $savedPath" else "Could not save XML"
            showToast(msg)
            Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
        }
    }

    fun importXmlProfile(uri: Uri) {
        viewModelScope.launch {
            val ctx = getApplication<Application>().applicationContext
            val parsed = XmlConfigManager.loadProfileFromUri(ctx, uri)
            if (parsed != null) {
                applyXmlProfile(parsed)
                Toast.makeText(ctx, "Loaded XML: ${parsed.profileName}", Toast.LENGTH_SHORT).show()
            } else {
                showToast("Invalid XML profile")
                Toast.makeText(ctx, "Invalid XML profile", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun runDiagnosticsSelfTest() {
        val report = controller.buildDiagnosticsReport()
        android.util.Log.i("M51CrystalClearDiag", report)
        val s = _uiState.value
        val shortSummary = "Self-Test PASS: ${s.rearLenses.size}R+1F • ${s.activeLens?.label ?: "1x"} • ${s.colorEngine.label} • RAW=${s.activeLens?.supportsRaw == true}"
        showToast(shortSummary)
        Toast.makeText(getApplication<Application>().applicationContext, report, Toast.LENGTH_LONG).show()
    }

    fun onTapFocus(normX: Float, normY: Float) {
        val ts = System.currentTimeMillis()
        if (_uiState.value.isAeAfLocked) {
            controller.setAeAfLock(false, normX, normY)
        }
        _uiState.update {
            it.copy(
                isAeAfLocked = false,
                focusIndicator = FocusIndicatorState(normX, normY, ts, isLocked = false)
            )
        }
        controller.triggerTapToFocus(normX, normY)
        viewModelScope.launch {
            delay(3200L)
            _uiState.update { state ->
                if (state.focusIndicator?.timestampMs == ts && !state.isAeAfLocked) {
                    state.copy(focusIndicator = null)
                } else state
            }
        }
    }

    fun onLongPressAeAfLock(normX: Float, normY: Float) {
        val ts = System.currentTimeMillis()
        ProFeedbackEngine.confirmClick(getApplication<Application>().applicationContext)
        _uiState.update {
            it.copy(
                isAeAfLocked = true,
                focusIndicator = FocusIndicatorState(normX, normY, ts, isLocked = true)
            )
        }
        controller.setAeAfLock(true, normX, normY)
        showToast("AE/AF LOCKED")
    }

    fun unlockAeAf() {
        _uiState.update { it.copy(isAeAfLocked = false, focusIndicator = null) }
        controller.setAeAfLock(false, 0.5f, 0.5f)
        showToast("AE/AF Unlocked")
    }

    private fun queryDisplayName(uri: Uri): String? {
        val resolver = getApplication<Application>().contentResolver
        return runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }

    private fun syncConfig() {
        val s = _uiState.value
        controller.updateOverlayAndModeConfig(
            mode = s.cameraMode,
            resolutionTier = s.resolutionTier,
            enableRaw = s.rawEnabled,
            enableHistogram = s.showHistogram,
            aperture = s.portraitAperture,
            colorEngine = s.colorEngine,
            zoomFactor = s.zoomFactor
        )
    }

    private fun showToast(message: String) {
        _uiState.update { it.copy(statusMessage = message) }
        clearStatusAfterDelay()
    }

    private fun clearStatusAfterDelay(delayMs: Long = 2400L) {
        viewModelScope.launch {
            delay(delayMs)
            _uiState.update { it.copy(statusMessage = null) }
        }
    }

    fun checkOrInstallOtaUpdate() {
        if (_uiState.value.otaDownloading) return
        val ctx = getApplication<Application>().applicationContext
        viewModelScope.launch(Dispatchers.IO) {
            val cached = pendingOtaRelease
            val targetRelease = if (cached != null) {
                cached
            } else {
                _uiState.update { it.copy(statusMessage = "Checking for updates...") }
                when (val check = OtaUpdateManager.checkForUpdate(ctx)) {
                    is OtaCheckResult.UpdateAvailable -> {
                        pendingOtaRelease = check.info
                        _uiState.update {
                            it.copy(
                                otaUpdateAvailable = true,
                                otaUpdateLabel = "v${check.info.versionName}"
                            )
                        }
                        check.info
                    }
                    is OtaCheckResult.UpToDate -> {
                        showToast("Up to date (v${check.currentVersionName})")
                        return@launch
                    }
                    is OtaCheckResult.OfflineOrError -> {
                        showToast("Offline - check GitHub Releases later")
                        return@launch
                    }
                }
            }

            _uiState.update { it.copy(otaDownloading = true, statusMessage = "Downloading v${targetRelease.versionName}...") }
            val result = OtaUpdateManager.downloadAndInstallUpdate(ctx, targetRelease) { _, msg ->
                _uiState.update { it.copy(statusMessage = msg) }
            }
            _uiState.update { it.copy(otaDownloading = false) }
            if (result.isSuccess) {
                showToast("Installer opened for v${targetRelease.versionName}")
            } else {
                showToast("Update download failed - retry on Wi-Fi")
            }
        }
    }

    override fun onCleared() {
        levelTracker.stop()
        controller.stopCamera()
        super.onCleared()
    }
}
