package com.m51.crystalcam.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.BrandingWatermark
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.VolumeOff
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.GridOff
import androidx.compose.material.icons.rounded.GridOn
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.ScreenRotationAlt
import androidx.compose.material.icons.rounded.DocumentScanner
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.m51.crystalcam.camera.CameraFormatters
import com.m51.crystalcam.camera.ColorEngineMode
import com.m51.crystalcam.camera.CameraHardwareProfile
import com.m51.crystalcam.camera.FocusIndicatorState
import com.m51.crystalcam.camera.FocusPeakingMode
import com.m51.crystalcam.camera.GridOverlayMode
import com.m51.crystalcam.camera.LiveScanResult
import com.m51.crystalcam.camera.LiveScanType
import com.m51.crystalcam.camera.PhotographicStyleState
import com.m51.crystalcam.camera.PortraitLightingMode
import com.m51.crystalcam.camera.ProFeedbackEngine
import com.m51.crystalcam.camera.ManualControls
import com.m51.crystalcam.camera.ProCameraMode
import com.m51.crystalcam.camera.ProCameraUiState
import com.m51.crystalcam.camera.ProDialTab
import com.m51.crystalcam.camera.ResolutionTier
import com.m51.crystalcam.camera.RgbHistogramData
import com.m51.crystalcam.camera.WhiteBalancePreset
import com.m51.crystalcam.config.GcamXmlProfile
import com.m51.crystalcam.lut.CubeLut3D
import com.m51.crystalcam.lut.LutGLSurfaceView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

private val AccentGold = Color(0xFFFFC107)
private val NeonGreen = Color(0xFF2EFF7B)
private val HudScrim = Color(0xC2090B10)
private val ChipActiveBg = Color(0x33FFC107)
private val ChipInactiveBg = Color(0x70161A22)

@Composable
fun ProCameraScreen(
    viewModel: CameraViewModel,
    hasCameraPermission: Boolean,
    onRequestPermission: () -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val lutPickerLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importCubeLut(uri)
    }
    val xmlPickerLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importXmlProfile(uri)
    }

    if (!hasCameraPermission) {
        PermissionGate(onRequestPermission = onRequestPermission)
        return
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        // 1. OpenGL ES 3.0 Viewfinder (16-Bit Linear FBO + 3D LUT + Focus Peaking + Front Mirror)
        AndroidView(
            factory = { ctx ->
                LutGLSurfaceView(ctx) { st -> viewModel.attachSurfaceTexture(st) }
            },
            onRelease = { glView ->
                glView.releaseSurface()
            },
            update = { glView ->
                val livePortraitBlur = if (state.cameraMode == ProCameraMode.PORTRAIT) {
                    ((16.0f - state.portraitAperture.coerceIn(1.4f, 16.0f)) / (16.0f - 1.4f)).coerceIn(0.08f, 1.0f)
                } else 0f
                val useGlZoom = state.cameraMode == ProCameraMode.PHOTO && state.activeLens?.isFront != true && state.zoomFactor >= 2.0f
                val lightingCode = when {
                    state.cameraMode != ProCameraMode.PORTRAIT -> 0
                    state.portraitLighting == PortraitLightingMode.STUDIO_LIGHT -> 1
                    state.portraitLighting == PortraitLightingMode.STAGE_MONO -> 2
                    else -> 0
                }
                glView.updateRenderConfig(
                    previewSize = state.activeLens?.previewSize,
                    lut = state.activeLut,
                    intensity = state.lutIntensity,
                    peakingMode = state.focusPeaking,
                    mirrorHorizontal = state.activeLens?.isFront == true,
                    portraitBlurStrength = livePortraitBlur,
                    portraitLightingCode = lightingCode,
                    zoomFactor = if (useGlZoom) state.zoomFactor else 1.0f,
                    colorEngine = state.colorEngine,
                    zebraEnabled = state.zebraEnabled,
                    loupeZoom = if (state.activeDial == ProDialTab.FOCUS && !state.controls.focusAuto) state.focusLoupeZoom else 0f,
                    styleWarmth = state.photoStyle.warmth,
                    styleTone = state.photoStyle.tone,
                    falseColorEnabled = state.falseColorEnabled
                )
            },
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { offset ->
                            if (size.width > 0 && size.height > 0) {
                                viewModel.onTapFocus(
                                    (offset.x / size.width).coerceIn(0f, 1f),
                                    (offset.y / size.height).coerceIn(0f, 1f)
                                )
                            }
                        },
                        onDoubleTap = {
                            viewModel.toggleDoubleTapZoom()
                        },
                        onLongPress = { offset ->
                            if (size.width > 0 && size.height > 0) {
                                viewModel.onLongPressAeAfLock(
                                    (offset.x / size.width).coerceIn(0f, 1f),
                                    (offset.y / size.height).coerceIn(0f, 1f)
                                )
                            }
                        }
                    )
                }
                .pointerInput(Unit) {
                    var accum = 0f
                    detectVerticalDragGestures { _, dragAmount ->
                        accum -= dragAmount
                        if (abs(accum) >= 28f) {
                            val steps = (accum / 28f).toInt()
                            accum -= steps * 28f
                            ProFeedbackEngine.tickDial(context)
                            viewModel.adjustEvByDrag(steps)
                        }
                    }
                }
        )

        // 2. Draw-phase Overlays: 4-Mode Composition Grid, Spirit Level & Sony/Leica Focus+Sun EV Reticle
        ViewfinderOverlays(
            gridMode = state.gridMode,
            showSpiritLevel = state.showSpiritLevel,
            tiltDegrees = state.tiltDegrees,
            focusIndicator = state.focusIndicator,
            evNormalized = run {
                val hw = state.activeLens
                if (hw == null) 0.5f else {
                    val span = (hw.aeCompRange.upper - hw.aeCompRange.lower).coerceAtLeast(1)
                    (state.controls.evIndex - hw.aeCompRange.lower).toFloat() / span
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        // 3. Top Pro HUD Bar
        TopHudBar(
            state = state,
            onToggleRes = viewModel::toggleResolutionTier,
            onToggleRaw = viewModel::toggleRaw,
            onToggleStylePad = viewModel::toggleStylePad,
            onToggleLutDrawer = viewModel::toggleLutConfigDrawer,
            onCyclePeaking = viewModel::cycleFocusPeaking,
            onToggleZebra = viewModel::toggleZebra,
            onToggleWatermark = viewModel::toggleWatermark,
            onToggleShutterSound = viewModel::toggleShutterSound,
            onToggleHistogram = viewModel::toggleHistogram,
            onToggleLevel = viewModel::toggleSpiritLevel,
            onCycleGrid = viewModel::cycleGridMode,
            onRunDiagnostics = viewModel::runDiagnosticsSelfTest,
            onOtaUpdate = viewModel::checkOrInstallOtaUpdate,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 8.dp, vertical = 8.dp)
        )

        // 3b. Golden AE/AF LOCK Badge (tap to unlock)
        if (state.isAeAfLocked) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 52.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(AccentGold)
                    .clickable(onClick = viewModel::unlockAeAf)
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Icon(Icons.Rounded.Lock, "Unlock AE/AF", tint = Color.Black, modifier = Modifier.size(12.dp))
                Text("AE/AF LOCK", color = Color.Black, fontSize = 10.sp, fontWeight = FontWeight.ExtraBold)
            }
        }

        // 4. Live RGB Histogram (top-right below HUD)
        if (state.showHistogram) {
            RgbHistogramGraph(
                histogram = state.histogram,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(top = 56.dp, end = 10.dp)
                    .size(width = 112.dp, height = 52.dp)
            )
        }


        // 5b. Warm-Tone Soft Studio Screen Flash (#FFF3E0) for Front Low-Light / Night Selfies
        AnimatedVisibility(
            visible = state.frontScreenFlashActive,
            enter = fadeIn(tween(80)),
            exit = fadeOut(tween(180)),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xE8FFF3E0))
            )
        }

        // 6. Floating Status Toast
        AnimatedVisibility(
            visible = state.statusMessage != null,
            enter = fadeIn(tween(140)),
            exit = fadeOut(tween(240)),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = when {
                    state.showHistogram -> 114.dp
                    state.isAeAfLocked -> 84.dp
                    else -> 62.dp
                })
        ) {
            state.statusMessage?.let { msg ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(HudScrim)
                        .border(1.dp, AccentGold.copy(alpha = 0.6f), RoundedCornerShape(20.dp))
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Text(msg, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    if (state.isCapturing) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Cancel Processing",
                            tint = AccentGold,
                            modifier = Modifier
                                .size(15.dp)
                                .clickable(onClick = viewModel::cancelCapture)
                        )
                    }
                }
            }
        }

        // 7. Bottom Dock: Multi-Lens Pill + Mode Selector + Portrait Aperture / LUT Drawer / Pro Dials + Shutter + Flip
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(HudScrim)
                .navigationBarsPadding()
                .padding(top = 6.dp, bottom = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Tri-Engine Color Pill (TRUE Sony | VIVID Samsung | HDR+ GCam) + Hybrid Zoom Pills (0.5x..10x)
            val haptic = LocalHapticFeedback.current
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0x8810141C))
                        .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(16.dp))
                        .padding(2.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    ColorEngineMode.entries.forEach { engine ->
                        val active = state.colorEngine == engine
                        Text(
                            text = engine.label,
                            color = if (active) Color.Black else Color.White.copy(alpha = 0.85f),
                            fontSize = 9.sp,
                            fontWeight = FontWeight.ExtraBold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (active) AccentGold else Color.Transparent)
                                .clickable {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    viewModel.selectColorEngine(engine)
                                }
                                .padding(horizontal = 7.dp, vertical = 3.dp)
                        )
                    }
                }

                if (state.activeLens?.isFront != true) {
                    val isUw = state.activeLens?.label?.contains("0.5") == true
                    val isMacro = state.activeLens?.label?.contains("Macro") == true
                    val macroLens = state.rearLenses.firstOrNull { it.label.contains("Macro") }
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color(0x8810141C))
                            .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(16.dp))
                            .padding(2.dp)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        val zoomStops = listOf(0.5f to "0.5x", 1f to "1x", 2f to "2x", 3f to "3x", 5f to "5x", 10f to "10x")
                        zoomStops.forEach { (z, lbl) ->
                            val selected = if (z < 1f) isUw else (!isUw && !isMacro && kotlin.math.abs(state.zoomFactor - z) < 0.25f)
                            Text(
                                text = lbl,
                                color = if (selected) Color.Black else Color.White,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(if (selected) AccentGold else Color.Transparent)
                                    .clickable {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        viewModel.setZoomFactor(z)
                                    }
                                    .padding(horizontal = 6.dp, vertical = 3.dp)
                            )
                        }
                        if (macroLens != null) {
                            Text(
                                text = "Macro",
                                color = if (isMacro) Color.Black else Color.White,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(if (isMacro) AccentGold else Color.Transparent)
                                    .clickable {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        viewModel.switchLens(macroLens.cameraId)
                                    }
                                    .padding(horizontal = 6.dp, vertical = 3.dp)
                            )
                        }
                    }
                }
            }

            // Sony-Style Smooth Haptic Zoom Rocker Slider (when zoomed on rear main lens)
            if (state.activeLens?.isFront != true && state.zoomFactor > 1.01f && state.cameraMode != ProCameraMode.PORTRAIT) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${String.format("%.1f", state.zoomFactor)}x",
                        color = AccentGold,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.width(36.dp)
                    )
                    Slider(
                        value = state.zoomFactor,
                        onValueChange = { viewModel.setZoomFactor(it) },
                        valueRange = 1.0f..10.0f,
                        colors = SliderDefaults.colors(
                            thumbColor = AccentGold,
                            activeTrackColor = AccentGold,
                            inactiveTrackColor = Color.White.copy(alpha = 0.25f)
                        ),
                        modifier = Modifier.weight(1f).height(24.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(3.dp))

            // Live QR Code & Document Contour Scanner Pill (Samsung Stock Daily-Driver Essential)
            val scanRes = state.liveScanResult
            if (scanRes != null && state.cameraMode == ProCameraMode.PHOTO) {
                val ctx = LocalContext.current
                LiveScanActionPill(
                    result = scanRes,
                    onAction = {
                        when (scanRes.type) {
                            LiveScanType.QR_URL -> {
                                runCatching {
                                    ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(scanRes.payload)))
                                }
                            }
                            LiveScanType.QR_WIFI, LiveScanType.QR_TEXT -> {
                                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("QR Scan", scanRes.payload))
                                Toast.makeText(ctx, "Copied: ${scanRes.payload.take(40)}", Toast.LENGTH_SHORT).show()
                            }
                            LiveScanType.DOCUMENT -> {
                                viewModel.onShutterPressed()
                            }
                        }
                        viewModel.dismissLiveScan()
                    },
                    onDismiss = viewModel::dismissLiveScan
                )
                Spacer(modifier = Modifier.height(4.dp))
            }

            // Portrait Studio Lighting Pills + Optical Aperture Slider (f/1.4 - f/16.0)
            if (state.cameraMode == ProCameraMode.PORTRAIT) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PortraitLightingMode.entries.forEach { mode ->
                            HudChip(
                                text = mode.label,
                                active = state.portraitLighting == mode,
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    viewModel.setPortraitLighting(mode)
                                }
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "f/${String.format("%.1f", state.portraitAperture)}",
                        color = AccentGold,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.width(46.dp)
                    )
                    Slider(
                        value = state.portraitAperture,
                        onValueChange = viewModel::setPortraitAperture,
                        valueRange = 1.4f..16.0f,
                        colors = proSliderColors(),
                        modifier = Modifier.weight(1f)
                    )
                    Text("Bokeh", color = Color.White.copy(alpha = 0.7f), fontSize = 10.sp)
                }
            }

            // iPhone 16 Pro 2D Photographic Styles Control Pad
            AnimatedVisibility(visible = state.showStylePad) {
                PhotographicStyle2DPad(
                    style = state.photoStyle,
                    onStyleChanged = viewModel::setPhotographicStyle
                )
            }

            // LUT / XML Drawer
            AnimatedVisibility(visible = state.showLutConfigDrawer) {
                LutAndXmlDrawer(
                    availableLuts = state.availableLuts,
                    activeLut = state.activeLut,
                    lutIntensity = state.lutIntensity,
                    bakeLut = state.bakeLutIntoCapture,
                    availableXmlProfiles = state.availableXmlProfiles,
                    activeXml = state.xmlProfile,
                    onSelectLut = viewModel::selectLut,
                    onSetIntensity = viewModel::setLutIntensity,
                    onToggleBake = viewModel::setBakeLut,
                    onImportCube = { lutPickerLauncher.launch(arrayOf("*/*")) },
                    onSelectXmlPreset = viewModel::applyXmlProfile,
                    onImportXml = { xmlPickerLauncher.launch(arrayOf("text/xml", "application/xml", "*/*")) },
                    onSaveXml = viewModel::saveCurrentXmlProfile,
                    onRunDiagnostics = viewModel::runDiagnosticsSelfTest,
                    otaUpdateAvailable = state.otaUpdateAvailable,
                    otaDownloading = state.otaDownloading,
                    onOtaUpdate = viewModel::checkOrInstallOtaUpdate
                )
            }

            // Swipeable Pro Mode Selector Bar (PHOTO | PORTRAIT | NIGHT)
            var modeDragAccum by remember { mutableStateOf(0f) }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .pointerInput(state.cameraMode) {
                        detectHorizontalDragGestures(
                            onDragEnd = { modeDragAccum = 0f },
                            onHorizontalDrag = { _, dragAmount ->
                                modeDragAccum += dragAmount
                                if (kotlin.math.abs(modeDragAccum) > 65f) {
                                    val modes = ProCameraMode.entries
                                    val curIdx = modes.indexOf(state.cameraMode)
                                    val nextIdx = if (modeDragAccum < 0f) {
                                        (curIdx + 1).coerceAtMost(modes.lastIndex)
                                    } else {
                                        (curIdx - 1).coerceAtLeast(0)
                                    }
                                    if (nextIdx != curIdx) viewModel.selectMode(modes[nextIdx])
                                    modeDragAccum = 0f
                                }
                            }
                        )
                    }
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                ProCameraMode.entries.forEach { mode ->
                    val selected = state.cameraMode == mode
                    Text(
                        text = mode.label,
                        color = if (selected) AccentGold else Color.White.copy(alpha = 0.65f),
                        fontSize = 11.sp,
                        fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.Medium,
                        letterSpacing = 0.8.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { viewModel.selectMode(mode) }
                            .padding(horizontal = 14.dp, vertical = 4.dp)
                    )
                }
            }

            // Active Manual Scrubber
            val hw = state.activeLens
            val activeDial = state.activeDial
            if (activeDial != null && hw != null) {
                ActiveProScrubber(
                    tab = activeDial,
                    controls = state.controls,
                    hardware = hw,
                    focusLoupeZoom = state.focusLoupeZoom,
                    onToggleLoupeZoom = viewModel::toggleFocusLoupeZoom,
                    onSetHyperfocal = viewModel::setHyperfocalFocus,
                    onSetIso = viewModel::setIso,
                    onSetShutter = viewModel::setShutter,
                    onSetFocus = viewModel::setFocus,
                    onSetWb = viewModel::setWhiteBalance,
                    onSetEv = viewModel::setEvIndex
                )
            }

            // Manual Pro Dial Pills
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                val isoTxt = if (state.controls.isoAuto) "A ${state.readout.iso}" else "${state.controls.isoValue}"
                val sTxt = CameraFormatters.formatShutter(
                    if (state.controls.shutterAuto) state.readout.shutterNs else state.controls.shutterNs
                )
                val mfTxt = if (state.controls.focusAuto) "AF" else CameraFormatters.formatFocus(
                    state.controls.focusDistance, hw?.minFocusDistance ?: 10f
                )
                val wbTxt = if (state.controls.wbPreset == WhiteBalancePreset.MANUAL_KELVIN) "${state.controls.wbKelvin}K" else state.controls.wbPreset.label
                val evTxt = CameraFormatters.formatEv(state.controls.evIndex, hw?.aeCompStep ?: 0.1f)

                ProDialPill("ISO", isoTxt, state.activeDial == ProDialTab.ISO, !state.controls.isoAuto) { viewModel.selectDial(ProDialTab.ISO) }
                ProDialPill("S", sTxt, state.activeDial == ProDialTab.SHUTTER, !state.controls.shutterAuto) { viewModel.selectDial(ProDialTab.SHUTTER) }
                ProDialPill("MF", mfTxt, state.activeDial == ProDialTab.FOCUS, !state.controls.focusAuto) { viewModel.selectDial(ProDialTab.FOCUS) }
                ProDialPill("WB", wbTxt, state.activeDial == ProDialTab.WB, state.controls.wbPreset != WhiteBalancePreset.AUTO) { viewModel.selectDial(ProDialTab.WB) }
                ProDialPill("EV", evTxt, state.activeDial == ProDialTab.EV, state.controls.evIndex != 0) { viewModel.selectDial(ProDialTab.EV) }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Shutter Row: Gallery Thumbnail | Shutter Button | Front/Rear Flip Button
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 30.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                GalleryThumbnailButton(lastUri = state.lastCapturedUri, onOpenGallery = viewModel::openGalleryViewer)

                ShutterButtonWithProgress(
                    isCapturing = state.isCapturing,
                    progress = state.captureProgress,
                    onClick = viewModel::onShutterPressed
                )

                var flipSpin by remember { mutableStateOf(0f) }
                val flipAngle by animateFloatAsState(
                    targetValue = flipSpin,
                    animationSpec = tween(320),
                    label = "cameraFlip"
                )
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .clip(CircleShape)
                        .background(ChipInactiveBg)
                        .border(1.5.dp, Color.White.copy(alpha = 0.4f), CircleShape)
                        .clickable(enabled = !state.isCapturing) {
                            flipSpin += 180f
                            viewModel.flipFrontRear()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Cameraswitch,
                        contentDescription = "Switch Front/Rear Camera",
                        tint = Color.White,
                        modifier = Modifier.size(24.dp).graphicsLayer { rotationZ = flipAngle }
                    )
                }
            }
        }

        // 8. Instant In-App Filmstrip & Quick Review Gallery Overlay
        if (state.showGalleryViewer) {
            ProGalleryViewerOverlay(
                initialUri = state.lastCapturedUri,
                onDismiss = viewModel::closeGalleryViewer,
                onLatestUriChanged = viewModel::updateLastCapturedUri
            )
        }
    }
}

@Composable
private fun ViewfinderOverlays(
    gridMode: GridOverlayMode,
    showSpiritLevel: Boolean,
    tiltDegrees: Float,
    focusIndicator: FocusIndicatorState?,
    evNormalized: Float,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier.drawBehind {
            val lineColor = Color.White.copy(alpha = 0.24f)
            val stroke = 1.dp.toPx()
            when (gridMode) {
                GridOverlayMode.OFF -> Unit
                GridOverlayMode.THIRDS -> {
                    val tw = size.width / 3f
                    val th = size.height / 3f
                    drawLine(lineColor, Offset(tw, 0f), Offset(tw, size.height), stroke)
                    drawLine(lineColor, Offset(tw * 2f, 0f), Offset(tw * 2f, size.height), stroke)
                    drawLine(lineColor, Offset(0f, th), Offset(size.width, th), stroke)
                    drawLine(lineColor, Offset(0f, th * 2f), Offset(size.width, th * 2f), stroke)
                }
                GridOverlayMode.GOLDEN_RATIO -> {
                    val x1 = size.width * 0.382f
                    val x2 = size.width * 0.618f
                    val y1 = size.height * 0.382f
                    val y2 = size.height * 0.618f
                    drawLine(AccentGold.copy(alpha = 0.28f), Offset(x1, 0f), Offset(x1, size.height), stroke)
                    drawLine(AccentGold.copy(alpha = 0.28f), Offset(x2, 0f), Offset(x2, size.height), stroke)
                    drawLine(AccentGold.copy(alpha = 0.28f), Offset(0f, y1), Offset(size.width, y1), stroke)
                    drawLine(AccentGold.copy(alpha = 0.28f), Offset(0f, y2), Offset(size.width, y2), stroke)
                }
                GridOverlayMode.DIAGONAL -> {
                    drawLine(lineColor, Offset(0f, 0f), Offset(size.width, size.height), stroke)
                    drawLine(lineColor, Offset(size.width, 0f), Offset(0f, size.height), stroke)
                    drawLine(lineColor.copy(alpha = 0.16f), Offset(size.width * 0.5f, 0f), Offset(size.width * 0.5f, size.height), stroke)
                    drawLine(lineColor.copy(alpha = 0.16f), Offset(0f, size.height * 0.5f), Offset(size.width, size.height * 0.5f), stroke)
                }
            }

            // Electronic Spirit Level in center of viewfinder
            if (showSpiritLevel) {
                val cx = size.width / 2f
                val cy = size.height * 0.42f
                val isLevel = abs(tiltDegrees) <= 1.5f
                val levelColor = if (isLevel) NeonGreen else Color.White.copy(alpha = 0.65f)
                val refHalf = 48.dp.toPx()
                val barHalf = 34.dp.toPx()
                val stroke = 2.dp.toPx()

                // Fixed horizontal reference ticks
                drawLine(Color.White.copy(alpha = 0.35f), Offset(cx - refHalf, cy), Offset(cx - barHalf - 6.dp.toPx(), cy), stroke)
                drawLine(Color.White.copy(alpha = 0.35f), Offset(cx + barHalf + 6.dp.toPx(), cy), Offset(cx + refHalf, cy), stroke)

                // Rotating horizon bar
                rotate(degrees = -tiltDegrees.coerceIn(-45f, 45f), pivot = Offset(cx, cy)) {
                    drawLine(levelColor, Offset(cx - barHalf, cy), Offset(cx + barHalf, cy), stroke * 1.2f, cap = StrokeCap.Round)
                }
            }

            // Sony/Leica Precision Reticle + Adjacent Vertical Sun Exposure (EV) Slider
            if (focusIndicator != null) {
                val cx = focusIndicator.normX * size.width
                val cy = focusIndicator.normY * size.height
                val half = 30.dp.toPx()
                val corner = 11.dp.toPx()
                val retColor = if (focusIndicator.isLocked) AccentGold else Color.White
                val retStroke = if (focusIndicator.isLocked) 2.4.dp.toPx() else 1.8.dp.toPx()

                // 4 Precision Corner Brackets
                drawLine(retColor, Offset(cx - half, cy - half), Offset(cx - half + corner, cy - half), retStroke)
                drawLine(retColor, Offset(cx - half, cy - half), Offset(cx - half, cy - half + corner), retStroke)
                drawLine(retColor, Offset(cx + half, cy - half), Offset(cx + half - corner, cy - half), retStroke)
                drawLine(retColor, Offset(cx + half, cy - half), Offset(cx + half, cy - half + corner), retStroke)
                drawLine(retColor, Offset(cx - half, cy + half), Offset(cx - half + corner, cy + half), retStroke)
                drawLine(retColor, Offset(cx - half, cy + half), Offset(cx - half, cy + half - corner), retStroke)
                drawLine(retColor, Offset(cx + half, cy + half), Offset(cx + half - corner, cy + half), retStroke)
                drawLine(retColor, Offset(cx + half, cy + half), Offset(cx + half, cy + half - corner), retStroke)
                drawCircle(AccentGold, if (focusIndicator.isLocked) 4.dp.toPx() else 2.5.dp.toPx(), Offset(cx, cy))

                // Adjacent Vertical Sun EV Slider
                val barX = (cx + half + 18.dp.toPx()).coerceAtMost(size.width - 18.dp.toPx())
                val barHalfH = 42.dp.toPx()
                drawLine(AccentGold.copy(alpha = 0.45f), Offset(barX, cy - barHalfH), Offset(barX, cy + barHalfH), 1.8.dp.toPx())
                val knobY = (cy + barHalfH) - (evNormalized.coerceIn(0f, 1f) * barHalfH * 2f)
                val sunR = 5.dp.toPx()
                val rayR1 = 7.dp.toPx()
                val rayR2 = 9.5.dp.toPx()
                drawCircle(AccentGold, sunR, Offset(barX, knobY))
                for (a in 0 until 8) {
                    val rad = a * (kotlin.math.PI / 4.0)
                    val dx = kotlin.math.cos(rad).toFloat()
                    val dy = kotlin.math.sin(rad).toFloat()
                    drawLine(
                        AccentGold,
                        Offset(barX + dx * rayR1, knobY + dy * rayR1),
                        Offset(barX + dx * rayR2, knobY + dy * rayR2),
                        1.4.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }
            }
        }
    )
}

@Composable
private fun RgbHistogramGraph(
    histogram: RgbHistogramData,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0x990A0C10))
            .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(8.dp))
            .drawWithCache {
                val pathR = Path()
                val pathG = Path()
                val pathB = Path()
                onDrawBehind {
                    drawChannel(pathR, histogram.red, Color(0xAAFF4D4D), size)
                    drawChannel(pathG, histogram.green, Color(0xAA4DFF88), size)
                    drawChannel(pathB, histogram.blue, Color(0xAA4DA6FF), size)
                }
            }
    )
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawChannel(
    path: Path,
    bins: FloatArray,
    color: Color,
    size: Size
) {
    if (bins.isEmpty()) return
    path.rewind()
    val stepX = size.width / (bins.size - 1).coerceAtLeast(1)
    path.moveTo(0f, size.height)
    for (i in bins.indices) {
        val x = i * stepX
        val y = size.height * (1f - bins[i].coerceIn(0f, 1f))
        path.lineTo(x, y)
    }
    path.lineTo(size.width, size.height)
    path.close()
    drawPath(path, color = color)
}

@Composable
private fun TopHudBar(
    state: ProCameraUiState,
    onToggleRes: () -> Unit,
    onToggleRaw: () -> Unit,
    onToggleStylePad: () -> Unit,
    onToggleLutDrawer: () -> Unit,
    onCyclePeaking: () -> Unit,
    onToggleZebra: () -> Unit,
    onToggleWatermark: () -> Unit,
    onToggleShutterSound: () -> Unit,
    onToggleHistogram: () -> Unit,
    onToggleLevel: () -> Unit,
    onCycleGrid: () -> Unit,
    onRunDiagnostics: () -> Unit,
    onOtaUpdate: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        HudChip(state.activeLens?.resolutionLabel(state.resolutionTier) ?: state.resolutionTier.label, state.resolutionTier == ResolutionTier.NATIVE_64MP, onClick = onToggleRes)
        HudChip(if (state.rawEnabled) "RAW+JPG" else "JPG", state.rawEnabled, onClick = onToggleRaw)
        TopIconButton(
            icon = Icons.Rounded.Tune,
            contentDescription = "Photographic Styles 2D Pad",
            active = state.showStylePad || state.photoStyle.presetName != "Standard",
            onClick = onToggleStylePad
        )
        TopIconButton(
            icon = Icons.Rounded.Palette,
            contentDescription = "Color & XML Lab",
            active = state.showLutConfigDrawer || state.activeLut != null,
            onClick = onToggleLutDrawer
        )
        HudChip(state.focusPeaking.label, state.focusPeaking != FocusPeakingMode.OFF, onClick = onCyclePeaking)
        HudChip("Zebra", state.zebraEnabled, onClick = onToggleZebra)
        HudChip(state.gridMode.label, state.gridMode != GridOverlayMode.OFF, onClick = onCycleGrid)
        TopIconButton(Icons.Rounded.BrandingWatermark, "Leica Gallery Watermark", state.watermarkEnabled, onToggleWatermark)
        TopIconButton(
            icon = if (state.shutterSoundEnabled) Icons.Rounded.VolumeUp else Icons.Rounded.VolumeOff,
            contentDescription = "Mechanical Shutter Sound",
            active = state.shutterSoundEnabled,
            onClick = onToggleShutterSound
        )
        TopIconButton(Icons.Rounded.BarChart, "Histogram", state.showHistogram, onToggleHistogram)
        TopIconButton(Icons.Rounded.ScreenRotationAlt, "Level", state.showSpiritLevel, onToggleLevel)
        TopIconButton(Icons.Rounded.Verified, "Diagnostics Self-Test", false, onRunDiagnostics)
        if (state.otaUpdateAvailable) {
            HudChip(
                text = if (state.otaDownloading) "Updating..." else "Update Ready!",
                active = true,
                leadingIcon = { Icon(Icons.Rounded.SystemUpdate, null, tint = AccentGold, modifier = Modifier.size(12.dp)) },
                onClick = onOtaUpdate
            )
        }
    }
}

@Composable
private fun TopIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    active: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(30.dp)
            .clip(CircleShape)
            .background(if (active) ChipActiveBg else ChipInactiveBg)
            .border(1.dp, if (active) AccentGold else Color.White.copy(alpha = 0.25f), CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription, tint = if (active) AccentGold else Color.White, modifier = Modifier.size(15.dp))
    }
}

@Composable
private fun HudChip(
    text: String,
    active: Boolean,
    leadingIcon: (@Composable () -> Unit)? = null,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .semantics(mergeDescendants = true) {}
            .clip(RoundedCornerShape(16.dp))
            .background(if (active) ChipActiveBg else ChipInactiveBg)
            .border(1.dp, if (active) AccentGold else Color.White.copy(alpha = 0.25f), RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (leadingIcon != null) leadingIcon()
        Text(text, color = if (active) AccentGold else Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun LutAndXmlDrawer(
    availableLuts: List<CubeLut3D>,
    activeLut: CubeLut3D?,
    lutIntensity: Float,
    bakeLut: Boolean,
    availableXmlProfiles: List<GcamXmlProfile>,
    activeXml: GcamXmlProfile,
    onSelectLut: (CubeLut3D?) -> Unit,
    onSetIntensity: (Float) -> Unit,
    onToggleBake: (Boolean) -> Unit,
    onImportCube: () -> Unit,
    onSelectXmlPreset: (GcamXmlProfile) -> Unit,
    onImportXml: () -> Unit,
    onSaveXml: () -> Unit,
    onRunDiagnostics: () -> Unit,
    otaUpdateAvailable: Boolean,
    otaDownloading: Boolean,
    onOtaUpdate: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xDD12161F))
            .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(14.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("3D LUT Grading", color = AccentGold, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                HudChip("Self-Test", false, { Icon(Icons.Rounded.Verified, null, tint = NeonGreen, modifier = Modifier.size(12.dp)) }, onRunDiagnostics)
                HudChip(if (otaDownloading) "Updating..." else "Update", otaUpdateAvailable, { Icon(Icons.Rounded.SystemUpdate, null, tint = AccentGold, modifier = Modifier.size(12.dp)) }, onOtaUpdate)
                HudChip("Import .cube", false, { Icon(Icons.Rounded.FileOpen, null, tint = Color.White, modifier = Modifier.size(12.dp)) }, onImportCube)
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            HudChip("Neutral", activeLut == null) { onSelectLut(null) }
            availableLuts.filterNot { it.isNeutralIdentity }.forEach { lut ->
                HudChip(lut.name, activeLut?.id == lut.id) { onSelectLut(lut) }
            }
        }

        if (activeLut != null) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Mix ${(lutIntensity * 100).roundToInt()}%", color = Color.White, fontSize = 11.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.width(60.dp))
                Slider(value = lutIntensity, onValueChange = onSetIntensity, valueRange = 0f..1f, colors = proSliderColors(), modifier = Modifier.weight(1f))
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Bake LUT into saved JPEG", color = Color.White.copy(alpha = 0.85f), fontSize = 11.sp)
                Switch(checked = bakeLut, onCheckedChange = onToggleBake, colors = SwitchDefaults.colors(checkedThumbColor = Color.Black, checkedTrackColor = AccentGold))
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("XML Profile", color = AccentGold, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                HudChip("Load XML", false, { Icon(Icons.Rounded.FileOpen, null, tint = Color.White, modifier = Modifier.size(12.dp)) }, onImportXml)
                HudChip("Save XML", false, { Icon(Icons.Rounded.Save, null, tint = Color.White, modifier = Modifier.size(12.dp)) }, onSaveXml)
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            availableXmlProfiles.forEach { preset ->
                HudChip(preset.profileName, activeXml.profileName == preset.profileName) { onSelectXmlPreset(preset) }
            }
        }

        Text(
            text = "Sharp ${String.format("%.2f", activeXml.sharpness)}  •  Luma ${String.format("%.2f", activeXml.lumaDenoise)}  •  Chroma ${String.format("%.2f", activeXml.chromaDenoise)}  •  SRZ ${activeXml.superResFrames}F" +
                if (activeXml.prefer64Mp) "  •  64MP" else "",
            color = Color.White.copy(alpha = 0.65f),
            fontSize = 9.sp,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun ProDialPill(label: String, value: String, selected: Boolean, isManual: Boolean, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .semantics(mergeDescendants = true) {}
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) ChipActiveBg else Color.Transparent)
            .border(1.dp, if (selected) AccentGold else Color.White.copy(alpha = 0.14f), RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(label, color = if (selected || isManual) AccentGold else Color.White.copy(alpha = 0.65f), fontSize = 9.sp, fontWeight = FontWeight.Bold)
        Text(value, color = Color.White, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun ActiveProScrubber(
    tab: ProDialTab,
    controls: ManualControls,
    hardware: CameraHardwareProfile,
    focusLoupeZoom: Float,
    onToggleLoupeZoom: () -> Unit,
    onSetHyperfocal: () -> Unit,
    onSetIso: (Boolean, Int?) -> Unit,
    onSetShutter: (Boolean, Long?) -> Unit,
    onSetFocus: (Boolean, Float?) -> Unit,
    onSetWb: (WhiteBalancePreset, Int?) -> Unit,
    onSetEv: (Int) -> Unit
) {
    val ctx = LocalContext.current
    val haptic = LocalHapticFeedback.current
    var lastHapticTick by remember(tab) { mutableStateOf(0L) }
    val fireDialTick: () -> Unit = {
        val now = System.currentTimeMillis()
        if (now - lastHapticTick >= 42L) {
            lastHapticTick = now
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            ProFeedbackEngine.tickDial(ctx)
        }
    }
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp)) {
        when (tab) {
            ProDialTab.ISO -> {
                val minIso = hardware.isoRange.lower.toFloat()
                val maxIso = hardware.isoRange.upper.coerceAtMost(6400).toFloat()
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    HudChip("AUTO", controls.isoAuto) { onSetIso(!controls.isoAuto, null) }
                    Spacer(modifier = Modifier.width(8.dp))
                    Slider(controls.isoValue.toFloat().coerceIn(minIso, maxIso), { fireDialTick(); onSetIso(false, it.roundToInt()) }, valueRange = minIso..maxIso, colors = proSliderColors(), modifier = Modifier.weight(1f))
                }
            }
            ProDialTab.SHUTTER -> {
                val minNs = hardware.exposureTimeRangeNs.lower.coerceAtLeast(100_000L).toDouble()
                val maxNs = hardware.exposureTimeRangeNs.upper.coerceAtMost(4_000_000_000L).toDouble()
                val logMin = ln(minNs).toFloat()
                val logMax = ln(maxNs).toFloat()
                val curLog = ln(controls.shutterNs.toDouble().coerceIn(minNs, maxNs)).toFloat()
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    HudChip("AUTO", controls.shutterAuto) { onSetShutter(!controls.shutterAuto, null) }
                    Spacer(modifier = Modifier.width(8.dp))
                    Slider(curLog, { fireDialTick(); onSetShutter(false, kotlin.math.E.pow(it.toDouble()).toLong()) }, valueRange = logMin..logMax, colors = proSliderColors(), modifier = Modifier.weight(1f))
                }
            }
            ProDialTab.FOCUS -> {
                val maxDist = hardware.minFocusDistance.coerceAtLeast(0.1f)
                val distLabel = if (controls.focusAuto) "AF" else CameraFormatters.formatFocus(controls.focusDistance, hardware.minFocusDistance)
                val hypMeters = CameraFormatters.hyperfocalMeters(hardware.focalLengthMm, hardware.aperture)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            HudChip("AF", controls.focusAuto) { onSetFocus(!controls.focusAuto, null) }
                            HudChip("Hyp ${String.format("%.1fm", hypMeters)}", false) { onSetHyperfocal() }
                            if (!controls.focusAuto) {
                                HudChip("Loupe ${String.format("%.1fx", focusLoupeZoom)}", true) { onToggleLoupeZoom() }
                            }
                        }
                        Text(
                            text = if (distLabel == "∞") "∞ Infinity" else distLabel,
                            color = AccentGold,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("∞", color = Color.White, fontSize = 12.sp)
                        Slider(controls.focusDistance.coerceIn(0f, maxDist), { fireDialTick(); onSetFocus(false, it) }, valueRange = 0f..maxDist, colors = proSliderColors(), modifier = Modifier.weight(1f).padding(horizontal = 6.dp))
                        Text("0.10m", color = Color.White, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                    }
                }
            }
            ProDialTab.WB -> {
                Row(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    WhiteBalancePreset.entries.forEach { preset ->
                        HudChip(preset.label, controls.wbPreset == preset) { onSetWb(preset, null) }
                    }
                }
                if (controls.wbPreset == WhiteBalancePreset.MANUAL_KELVIN) {
                    Slider(controls.wbKelvin.toFloat().coerceIn(2500f, 9000f), { fireDialTick(); onSetWb(WhiteBalancePreset.MANUAL_KELVIN, (it / 100f).roundToInt() * 100) }, valueRange = 2500f..9000f, colors = proSliderColors(), modifier = Modifier.fillMaxWidth())
                }
            }
            ProDialTab.EV -> {
                val minEv = hardware.aeCompRange.lower.toFloat()
                val maxEv = hardware.aeCompRange.upper.toFloat()
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    HudChip("0.0", controls.evIndex == 0) { onSetEv(0) }
                    Spacer(modifier = Modifier.width(8.dp))
                    Slider(controls.evIndex.toFloat().coerceIn(minEv, maxEv), { fireDialTick(); onSetEv(it.roundToInt()) }, valueRange = minEv..maxEv, colors = proSliderColors(), modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun ShutterButtonWithProgress(
    isCapturing: Boolean,
    progress: Float,
    onClick: () -> Unit
) {
    val animatedProgress by animateFloatAsState(
        targetValue = if (isCapturing) progress.coerceIn(0.05f, 1f) else 0f,
        animationSpec = tween(140),
        label = "shutter_progress"
    )

    Box(
        modifier = Modifier
            .size(74.dp)
            .drawBehind {
                val stroke = 4.dp.toPx()
                drawCircle(Color.White.copy(alpha = 0.35f), style = Stroke(stroke))
                if (isCapturing) {
                    drawArc(
                        color = AccentGold,
                        startAngle = -90f,
                        sweepAngle = animatedProgress * 360f,
                        useCenter = false,
                        topLeft = Offset(stroke / 2f, stroke / 2f),
                        size = Size(size.width - stroke, size.height - stroke),
                        style = Stroke(stroke, cap = StrokeCap.Round)
                    )
                }
            }
            .padding(8.dp)
            .clip(CircleShape)
            .background(
                when {
                    isCapturing -> AccentGold
                    else -> Color.White
                }
            )
            .clickable(enabled = !isCapturing, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
    }
}

@Composable
private fun GalleryThumbnailButton(lastUri: Uri?, onOpenGallery: () -> Unit) {
    val context = LocalContext.current
    var thumbBitmap by remember { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(lastUri) {
        if (lastUri == null) {
            thumbBitmap = null
            return@LaunchedEffect
        }
        thumbBitmap = withContext(Dispatchers.IO) {
            runCatching {
                context.contentResolver.openInputStream(lastUri)?.use { stream ->
                    val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
                    BitmapFactory.decodeStream(stream, null, opts)?.asImageBitmap()
                }
            }.getOrNull()
        }
    }

    Box(
        modifier = Modifier
            .size(52.dp)
            .clip(CircleShape)
            .background(ChipInactiveBg)
            .border(1.5.dp, Color.White.copy(alpha = 0.45f), CircleShape)
            .clickable(onClick = onOpenGallery),
        contentAlignment = Alignment.Center
    ) {
        val bmp = thumbBitmap
        if (bmp != null) {
            Image(bmp, "Last Capture", contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            Icon(Icons.Rounded.PhotoLibrary, "Gallery", tint = Color.White.copy(alpha = 0.75f), modifier = Modifier.size(22.dp))
        }
    }
}

@Composable
private fun PermissionGate(onRequestPermission: () -> Unit) {
    Box(modifier = Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Camera & Mic Permission Required", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            Spacer(modifier = Modifier.height(12.dp))
            HudChip("Grant Access", true, onClick = onRequestPermission)
        }
    }
}

@Composable
private fun proSliderColors() = SliderDefaults.colors(
    thumbColor = AccentGold,
    activeTrackColor = AccentGold,
    inactiveTrackColor = Color.White.copy(alpha = 0.28f)
)


@Composable
private fun LiveScanActionPill(
    result: LiveScanResult,
    onAction: () -> Unit,
    onDismiss: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .clip(RoundedCornerShape(20.dp))
            .background(Color(0xE6141923))
            .border(1.dp, AccentGold, RoundedCornerShape(20.dp))
            .clickable(onClick = onAction)
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Icon(
            imageVector = if (result.type == LiveScanType.DOCUMENT) Icons.Rounded.DocumentScanner else Icons.Rounded.QrCodeScanner,
            contentDescription = "Live Scan",
            tint = AccentGold,
            modifier = Modifier.size(16.dp)
        )
        Text(
            text = result.label,
            color = Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold
        )
        Icon(
            imageVector = Icons.Rounded.Close,
            contentDescription = "Dismiss",
            tint = Color.White.copy(alpha = 0.7f),
            modifier = Modifier
                .size(15.dp)
                .clickable(onClick = onDismiss)
        )
    }
}

@Composable
private fun PhotographicStyle2DPad(
    style: PhotographicStyleState,
    onStyleChanged: (PhotographicStyleState) -> Unit
) {
    val haptic = LocalHapticFeedback.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xDD12161F))
            .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(14.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Photographic Styles (16-Bit Linear)", color = AccentGold, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            Text(
                text = "Tone ${String.format("%+.2f", style.tone)}  ·  Warmth ${String.format("%+.2f", style.warmth)}",
                color = Color.White.copy(alpha = 0.75f),
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            PhotographicStyleState.PRESETS.forEach { preset ->
                HudChip(preset.presetName, style.presetName == preset.presetName) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onStyleChanged(preset)
                }
            }
        }

        // Interactive 2D Touch Control Pad (X = Warmth -1..+1, Y = Tone +1..-1)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(104.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF0C1018))
                .border(1.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(10.dp))
                .pointerInput(style) {
                    detectDragGestures { change, _ ->
                        change.consume()
                        val w = size.width.toFloat().coerceAtLeast(1f)
                        val h = size.height.toFloat().coerceAtLeast(1f)
                        val newWarmth = ((change.position.x / w) * 2f - 1f).coerceIn(-1f, 1f)
                        val newTone = (1f - (change.position.y / h) * 2f).coerceIn(-1f, 1f)
                        onStyleChanged(PhotographicStyleState(newWarmth, newTone, "Custom"))
                    }
                }
                .pointerInput(style) {
                    detectTapGestures { offset ->
                        val w = size.width.toFloat().coerceAtLeast(1f)
                        val h = size.height.toFloat().coerceAtLeast(1f)
                        val newWarmth = ((offset.x / w) * 2f - 1f).coerceIn(-1f, 1f)
                        val newTone = (1f - (offset.y / h) * 2f).coerceIn(-1f, 1f)
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onStyleChanged(PhotographicStyleState(newWarmth, newTone, "Custom"))
                    }
                }
                .drawBehind {
                    val gridColor = Color.White.copy(alpha = 0.12f)
                    for (i in 1..3) {
                        val x = size.width * (i / 4f)
                        val y = size.height * (i / 4f)
                        drawLine(gridColor, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                        drawLine(gridColor, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
                    }
                    drawLine(Color.White.copy(alpha = 0.25f), Offset(size.width * 0.5f, 0f), Offset(size.width * 0.5f, size.height), 1.2.dp.toPx())
                    drawLine(Color.White.copy(alpha = 0.25f), Offset(0f, size.height * 0.5f), Offset(size.width, size.height * 0.5f), 1.2.dp.toPx())

                    val px = ((style.warmth + 1f) * 0.5f).coerceIn(0f, 1f) * size.width
                    val py = ((1f - style.tone) * 0.5f).coerceIn(0f, 1f) * size.height
                    drawCircle(AccentGold.copy(alpha = 0.28f), 14.dp.toPx(), Offset(px, py))
                    drawCircle(AccentGold, 6.dp.toPx(), Offset(px, py))
                    drawCircle(Color.White, 2.5.dp.toPx(), Offset(px, py))
                }
        ) {
            Text("Cool", color = Color(0xFF7CC4FF), fontSize = 9.sp, modifier = Modifier.align(Alignment.CenterStart).padding(start = 6.dp))
            Text("Warm", color = AccentGold, fontSize = 9.sp, modifier = Modifier.align(Alignment.CenterEnd).padding(end = 6.dp))
            Text("Bright", color = Color.White.copy(alpha = 0.7f), fontSize = 9.sp, modifier = Modifier.align(Alignment.TopCenter).padding(top = 3.dp))
            Text("Deep", color = Color.White.copy(alpha = 0.7f), fontSize = 9.sp, modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 3.dp))
        }
    }
}
