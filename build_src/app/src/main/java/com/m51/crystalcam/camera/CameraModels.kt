package com.m51.crystalcam.camera

import android.graphics.Rect
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.RggbChannelVector
import android.net.Uri
import android.util.Range
import android.util.Size
import com.m51.crystalcam.config.BuiltInXmlProfiles
import com.m51.crystalcam.config.GcamXmlProfile
import com.m51.crystalcam.lut.CubeLut3D
import kotlin.math.ln
import kotlin.math.pow

enum class ProCameraMode(val label: String) {
    PHOTO("PHOTO"),
    PORTRAIT("PORTRAIT"),
    NIGHT("NIGHT")
}

enum class ResolutionTier(val label: String) {
    BINNED_16MP("16MP"),
    NATIVE_64MP("64MP")
}

enum class ColorEngineMode(val label: String, val shaderCode: Int) {
    TRUE("TRUE", 0),
    VIVID("VIVID", 1),
    HDR_PLUS("HDR+", 2)
}

enum class GridOverlayMode(val label: String) {
    OFF("Grid Off"),
    THIRDS("3x3"),
    GOLDEN_RATIO("Phi"),
    DIAGONAL("Cross");

    fun next(): GridOverlayMode = when (this) {
        OFF -> THIRDS
        THIRDS -> GOLDEN_RATIO
        GOLDEN_RATIO -> DIAGONAL
        DIAGONAL -> OFF
    }
}

enum class FocusPeakingMode(val label: String, val shaderCode: Int) {
    OFF("Peak Off", 0),
    GREEN("Peak G", 1),
    RED("Peak R", 2),
    YELLOW("Peak Y", 3);

    fun next(): FocusPeakingMode = when (this) {
        OFF -> GREEN
        GREEN -> RED
        RED -> YELLOW
        YELLOW -> OFF
    }
}

enum class PortraitLightingMode(val label: String) {
    NATURAL("Natural"),
    STUDIO_LIGHT("Studio"),
    STAGE_MONO("Stage Mono")
}

data class PhotographicStyleState(
    val warmth: Float = 0f,   // -1f (Cool) .. +1f (Warm)
    val tone: Float = 0f,     // -1f (Deep Shadows) .. +1f (Bright Lift)
    val presetName: String = "Standard"
) {
    companion object {
        val STANDARD = PhotographicStyleState(0f, 0f, "Standard")
        val RICH_CONTRAST = PhotographicStyleState(0.05f, -0.55f, "Rich Contrast")
        val VIBRANT = PhotographicStyleState(0.20f, 0.25f, "Vibrant")
        val WARM_GOLD = PhotographicStyleState(0.65f, 0.10f, "Warm Gold")
        val COOL_MIST = PhotographicStyleState(-0.60f, 0.15f, "Cool Mist")
        val PRESETS = listOf(STANDARD, RICH_CONTRAST, VIBRANT, WARM_GOLD, COOL_MIST)
    }
}

enum class ProDialTab(val label: String) {
    ISO("ISO"),
    SHUTTER("S"),
    FOCUS("MF"),
    WB("WB"),
    EV("EV")
}

enum class WhiteBalancePreset(
    val label: String,
    val awbMode: Int,
    val defaultKelvin: Int
) {
    AUTO("Auto", CaptureRequest.CONTROL_AWB_MODE_AUTO, 5200),
    DAYLIGHT("Day", CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT, 5500),
    CLOUDY("Cloudy", CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT, 6500),
    TUNGSTEN("Tungsten", CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT, 3200),
    FLUORESCENT("Fluor", CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT, 4200),
    SHADE("Shade", CaptureRequest.CONTROL_AWB_MODE_SHADE, 7500),
    MANUAL_KELVIN("Kelvin", CaptureRequest.CONTROL_AWB_MODE_OFF, 5200);

    companion object {
        fun kelvinToRggb(kelvin: Int): RggbChannelVector {
            val temp = kelvin.coerceIn(2500, 9000) / 100.0
            val red = if (temp <= 66.0) 255.0 else (329.698727446 * (temp - 60.0).pow(-0.1332047592)).coerceIn(0.0, 255.0)
            val green = if (temp <= 66.0) (99.4708025861 * ln(temp) - 161.1195681661).coerceIn(0.0, 255.0) else (288.1221695283 * (temp - 60.0).pow(-0.0755148492)).coerceIn(0.0, 255.0)
            val blue = when {
                temp >= 66.0 -> 255.0
                temp <= 19.0 -> 0.0
                else -> (138.5177312231 * ln(temp - 10.0) - 305.0447927307).coerceIn(0.0, 255.0)
            }
            val rGain = ((green / red.coerceAtLeast(30.0)) * 1.85).toFloat().coerceIn(1.1f, 3.4f)
            val bGain = ((green / blue.coerceAtLeast(30.0)) * 1.65).toFloat().coerceIn(1.0f, 3.2f)
            return RggbChannelVector(rGain, 1.0f, 1.0f, bGain)
        }
    }
}

data class CameraHardwareProfile(
    val cameraId: String,
    val label: String,
    val isFront: Boolean,
    val sensorOrientation: Int,
    val activeArraySize: Rect,
    val previewSize: Size,
    val binnedJpegSize: Size,
    val portraitJpegSize: Size,
    val full64MpJpegSize: Size,
    val hasTrue64Mp: Boolean,
    val hasTrue32MpFront: Boolean = false,
    val yuvBurstSize: Size,
    val rawSize: Size?,
    val supportsRaw: Boolean,
    val isoRange: Range<Int>,
    val exposureTimeRangeNs: Range<Long>,
    val minFocusDistance: Float,
    val aeCompRange: Range<Int>,
    val aeCompStep: Float,
    val maxAfRegions: Int,
    val maxAeRegions: Int,
    val focalLengthMm: Float,
    val aperture: Float
) {
    fun resolutionLabel(tier: ResolutionTier): String = when {
        isFront -> if (tier == ResolutionTier.NATIVE_64MP) "32MP" else "8MP"
        label.contains("UW", ignoreCase = true) -> "12MP"
        label.contains("Macro", ignoreCase = true) -> "5MP"
        else -> if (tier == ResolutionTier.NATIVE_64MP) "64MP" else "16MP"
    }
}

data class ManualControls(
    val isoAuto: Boolean = true,
    val isoValue: Int = 200,
    val shutterAuto: Boolean = true,
    val shutterNs: Long = 16_666_666L,
    val focusAuto: Boolean = true,
    val focusDistance: Float = 0.0f,
    val wbPreset: WhiteBalancePreset = WhiteBalancePreset.AUTO,
    val wbKelvin: Int = 5200,
    val evIndex: Int = 0
) {
    val isManualExposure: Boolean
        get() = !isoAuto || !shutterAuto
}

data class LiveReadout(
    val iso: Int = 100,
    val shutterNs: Long = 16_666_666L,
    val focusDistance: Float = 0.0f
)

data class RgbHistogramData(
    val red: FloatArray = FloatArray(64),
    val green: FloatArray = FloatArray(64),
    val blue: FloatArray = FloatArray(64)
)


data class FocusIndicatorState(
    val normX: Float,
    val normY: Float,
    val timestampMs: Long,
    val isLocked: Boolean = false
)

data class ProCameraUiState(
    val isCameraReady: Boolean = false,
    val rearLenses: List<CameraHardwareProfile> = emptyList(),
    val frontLens: CameraHardwareProfile? = null,
    val activeLens: CameraHardwareProfile? = null,
    val cameraMode: ProCameraMode = ProCameraMode.PHOTO,
    val colorEngine: ColorEngineMode = ColorEngineMode.TRUE,
    val zoomFactor: Float = 1.0f,
    val resolutionTier: ResolutionTier = ResolutionTier.BINNED_16MP,
    val rawEnabled: Boolean = false,
    val gridMode: GridOverlayMode = GridOverlayMode.THIRDS,
    val zebraEnabled: Boolean = false,
    val watermarkEnabled: Boolean = false,
    val shutterSoundEnabled: Boolean = true,
    val isAeAfLocked: Boolean = false,
    val showGalleryViewer: Boolean = false,
    val focusLoupeZoom: Float = 2.5f,
    val portraitLighting: PortraitLightingMode = PortraitLightingMode.NATURAL,
    val photoStyle: PhotographicStyleState = PhotographicStyleState.STANDARD,
    val showStylePad: Boolean = false,
    val falseColorEnabled: Boolean = false,
    val liveScanResult: LiveScanResult? = null,
    val showHistogram: Boolean = true,
    val showSpiritLevel: Boolean = true,
    val focusPeaking: FocusPeakingMode = FocusPeakingMode.OFF,
    val tiltDegrees: Float = 0f,
    val histogram: RgbHistogramData = RgbHistogramData(),
    val portraitAperture: Float = 2.0f,
    val activeDial: ProDialTab? = null,
    val controls: ManualControls = ManualControls(),
    val readout: LiveReadout = LiveReadout(),
    val availableLuts: List<CubeLut3D> = emptyList(),
    val activeLut: CubeLut3D? = null,
    val lutIntensity: Float = 0.85f,
    val bakeLutIntoCapture: Boolean = true,
    val availableXmlProfiles: List<GcamXmlProfile> = BuiltInXmlProfiles.ALL_PROFILES,
    val xmlProfile: GcamXmlProfile = BuiltInXmlProfiles.M51_ULTRA_HYBRID,
    val showLutConfigDrawer: Boolean = false,
    val isCapturing: Boolean = false,
    val captureProgress: Float = 0f,
    val statusMessage: String? = null,
    val focusIndicator: FocusIndicatorState? = null,
    val lastCapturedUri: Uri? = null,
    val otaUpdateAvailable: Boolean = false,
    val otaUpdateLabel: String? = null,
    val otaDownloading: Boolean = false,
    val frontScreenFlashActive: Boolean = false
)

object CameraFormatters {
    fun formatShutter(ns: Long): String {
        if (ns <= 0L) return "AUTO"
        val sec = ns / 1_000_000_000.0
        return if (sec >= 0.5) String.format("%.1fs", sec)
        else "1/${(1.0 / sec).toInt().coerceAtLeast(1)}s"
    }

    fun formatEv(evIndex: Int, step: Float): String {
        val ev = evIndex * step
        return if (ev > 0f) String.format("+%.1f", ev) else String.format("%.1f", ev)
    }

    fun formatFocus(diopters: Float, minFocusDistance: Float): String {
        if (minFocusDistance <= 0f || diopters <= 0.05f) return "∞"
        val meters = 1.0f / diopters
        return when {
            meters >= 10.0f -> "∞"
            meters >= 1.0f -> String.format("%.1fm", meters)
            else -> String.format("%.2fm", meters)
        }
    }

    /**
     * Computes Hyperfocal Distance H = f^2 / (N * c) in meters for Sony IMX682 (1/1.73", CoC ~ 0.0062mm).
     */
    fun hyperfocalMeters(focalLengthMm: Float, aperture: Float): Float {
        val cocMm = 0.0062f
        val hMm = (focalLengthMm * focalLengthMm) / (aperture.coerceAtLeast(1.4f) * cocMm)
        return (hMm / 1000f).coerceIn(0.4f, 15.0f)
    }

    fun formatTimer(seconds: Int): String {
        val mins = seconds / 60
        val secs = seconds % 60
        return String.format("%02d:%02d", mins, secs)
    }
}
