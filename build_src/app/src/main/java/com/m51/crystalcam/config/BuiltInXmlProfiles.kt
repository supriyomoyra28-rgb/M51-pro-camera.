package com.m51.crystalcam.config

import android.hardware.camera2.CaptureRequest
import com.m51.crystalcam.lut.LutEngine

/**
 * 6 Hardware-Tuned XML Camera Profiles specifically calibrated for the
 * Samsung Galaxy M51 (Snapdragon 730G ISP + Sony IMX682 64MP Quad-Bayer sensor).
 *
 * Each profile controls both Camera2 hardware ISP keys (EdgeMode, NoiseReductionMode,
 * HotPixelMode, TonemapCurve, EV bias) and computational pipeline knobs (Sharpness,
 * LumaDenoise, ChromaDenoise, Super-Res frame count, Skin Smoothing, Highlight Protection,
 * and 64MP readout preference).
 */
object BuiltInXmlProfiles {

    // Neutral filmic reference tone curve (Sony-inspired clean roll-off)
    private val HYBRID_CURVE = listOf(
        0.00f, 0.00f, 0.03f, 0.18f, 0.08f, 0.31f, 0.18f, 0.46f,
        0.35f, 0.62f, 0.55f, 0.76f, 0.78f, 0.90f, 1.00f, 1.00f
    )

    // Telephoto crisp micro-contrast curve
    private val TELEPHOTO_CURVE = listOf(
        0.00f, 0.00f, 0.03f, 0.16f, 0.08f, 0.30f, 0.18f, 0.47f,
        0.35f, 0.65f, 0.55f, 0.79f, 0.78f, 0.92f, 1.00f, 1.00f
    )

    // Leica warm portrait R/G/B channel curves
    private val LEICA_SKIN_R = listOf(
        0.00f, 0.00f, 0.03f, 0.19f, 0.08f, 0.34f, 0.18f, 0.50f,
        0.35f, 0.66f, 0.55f, 0.80f, 0.78f, 0.92f, 1.00f, 1.00f
    )
    private val LEICA_SKIN_G = listOf(
        0.00f, 0.00f, 0.03f, 0.18f, 0.08f, 0.32f, 0.18f, 0.48f,
        0.35f, 0.63f, 0.55f, 0.77f, 0.78f, 0.90f, 1.00f, 1.00f
    )
    private val LEICA_SKIN_B = listOf(
        0.00f, 0.00f, 0.03f, 0.16f, 0.08f, 0.29f, 0.18f, 0.44f,
        0.35f, 0.59f, 0.55f, 0.73f, 0.78f, 0.87f, 1.00f, 1.00f
    )

    // Night Sight Astro shadow-lift + star highlight protection curve
    private val NIGHT_ASTRO_CURVE = listOf(
        0.00f, 0.00f, 0.02f, 0.16f, 0.07f, 0.33f, 0.16f, 0.49f,
        0.34f, 0.65f, 0.55f, 0.78f, 0.78f, 0.89f, 1.00f, 0.98f
    )

    // 64MP Daylight Pro high-resolution foliage & sky clarity curve
    private val DAYLIGHT_64MP_B = listOf(
        0.00f, 0.00f, 0.03f, 0.19f, 0.08f, 0.33f, 0.18f, 0.48f,
        0.35f, 0.64f, 0.55f, 0.78f, 0.78f, 0.91f, 1.00f, 1.00f
    )

    /**
     * 1. M51 Ultra Hybrid — Balanced GCam Super-Res (8 frames) + Sony color + crisp edge detail
     */
    val M51_ULTRA_HYBRID = GcamXmlProfile(
        profileName = "M51 Ultra Hybrid",
        edgeMode = CaptureRequest.EDGE_MODE_OFF,
        noiseReductionMode = CaptureRequest.NOISE_REDUCTION_MODE_OFF,
        hotPixelMode = CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY,
        tonemapEnabled = false,
        tonemapRed = HYBRID_CURVE,
        tonemapGreen = HYBRID_CURVE,
        tonemapBlue = HYBRID_CURVE,
        awbGainsEnabled = false,
        jpegQuality = 100,
        rawEnabled = false,
        sharpness = 1.35f,
        lumaDenoise = 0.85f,
        chromaDenoise = 1.15f,
        superResFrames = 8,
        evBiasSteps = 0,
        isoBiasMultiplier = 1.0f,
        prefer64Mp = false,
        skinSmoothing = 0.0f,
        highlightProtection = 0.25f
    )

    /**
     * 2. Xperia Master True — Zero artificial oversharpening, natural grain preservation, authentic DR
     */
    val XPERIA_MASTER_TRUE = GcamXmlProfile(
        profileName = "Xperia Master True",
        edgeMode = CaptureRequest.EDGE_MODE_OFF,
        noiseReductionMode = CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL,
        hotPixelMode = CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY,
        tonemapEnabled = false,
        tonemapRed = HYBRID_CURVE,
        tonemapGreen = HYBRID_CURVE,
        tonemapBlue = HYBRID_CURVE,
        awbGainsEnabled = false,
        jpegQuality = 100,
        rawEnabled = false,
        sharpness = 1.05f,
        lumaDenoise = 0.60f,
        chromaDenoise = 0.85f,
        superResFrames = 6,
        evBiasSteps = 0,
        isoBiasMultiplier = 1.0f,
        prefer64Mp = false,
        skinSmoothing = 0.0f,
        highlightProtection = 0.30f
    )

    /**
     * 3. 2x-5x Telephoto Max — Aggressive 10-frame sub-pixel alignment + high-frequency micro-contrast
     */
    val TELEPHOTO_MAX = GcamXmlProfile(
        profileName = "2x-5x Telephoto Max",
        edgeMode = CaptureRequest.EDGE_MODE_OFF,
        noiseReductionMode = CaptureRequest.NOISE_REDUCTION_MODE_OFF,
        hotPixelMode = CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY,
        tonemapEnabled = true,
        tonemapRed = TELEPHOTO_CURVE,
        tonemapGreen = TELEPHOTO_CURVE,
        tonemapBlue = TELEPHOTO_CURVE,
        awbGainsEnabled = false,
        jpegQuality = 100,
        rawEnabled = false,
        sharpness = 1.55f,
        lumaDenoise = 0.90f,
        chromaDenoise = 1.25f,
        superResFrames = 10,
        evBiasSteps = 0,
        isoBiasMultiplier = 0.90f,
        prefer64Mp = false,
        skinSmoothing = 0.0f,
        highlightProtection = 0.20f
    )

    /**
     * 4. Leica Portrait Skin — Soft skin smoothing with razor-sharp eye/eyelash retention & warm bias
     */
    val LEICA_PORTRAIT_SKIN = GcamXmlProfile(
        profileName = "Leica Portrait Skin",
        edgeMode = CaptureRequest.EDGE_MODE_FAST,
        noiseReductionMode = CaptureRequest.NOISE_REDUCTION_MODE_FAST,
        hotPixelMode = CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY,
        tonemapEnabled = true,
        tonemapRed = LEICA_SKIN_R,
        tonemapGreen = LEICA_SKIN_G,
        tonemapBlue = LEICA_SKIN_B,
        awbGainsEnabled = false,
        jpegQuality = 100,
        rawEnabled = false,
        sharpness = 1.22f,
        lumaDenoise = 1.05f,
        chromaDenoise = 1.25f,
        superResFrames = 6,
        evBiasSteps = 0,
        isoBiasMultiplier = 1.0f,
        prefer64Mp = false,
        skinSmoothing = 0.45f,
        highlightProtection = 0.35f
    )

    /**
     * 5. Night Sight Astro — 12-frame temporal stacking, deep shadow denoise & star highlight protection
     */
    val NIGHT_SIGHT_ASTRO = GcamXmlProfile(
        profileName = "Night Sight Astro",
        edgeMode = CaptureRequest.EDGE_MODE_OFF,
        noiseReductionMode = CaptureRequest.NOISE_REDUCTION_MODE_OFF,
        hotPixelMode = CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY,
        tonemapEnabled = true,
        tonemapRed = NIGHT_ASTRO_CURVE,
        tonemapGreen = NIGHT_ASTRO_CURVE,
        tonemapBlue = NIGHT_ASTRO_CURVE,
        awbGainsEnabled = false,
        jpegQuality = 100,
        rawEnabled = false,
        sharpness = 1.18f,
        lumaDenoise = 1.45f,
        chromaDenoise = 1.60f,
        superResFrames = 12,
        evBiasSteps = -1,
        isoBiasMultiplier = 1.15f,
        prefer64Mp = false,
        skinSmoothing = 0.0f,
        highlightProtection = 0.65f
    )

    /**
     * 6. 64MP Daylight Pro — Full unbinned 64MP sensor readout for maximum texture & foliage resolution
     */
    val DAYLIGHT_64MP_PRO = GcamXmlProfile(
        profileName = "64MP Daylight Pro",
        edgeMode = CaptureRequest.EDGE_MODE_HIGH_QUALITY,
        noiseReductionMode = CaptureRequest.NOISE_REDUCTION_MODE_ZERO_SHUTTER_LAG,
        hotPixelMode = CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY,
        tonemapEnabled = true,
        tonemapRed = HYBRID_CURVE,
        tonemapGreen = HYBRID_CURVE,
        tonemapBlue = DAYLIGHT_64MP_B,
        awbGainsEnabled = false,
        jpegQuality = 100,
        rawEnabled = false,
        sharpness = 1.40f,
        lumaDenoise = 0.55f,
        chromaDenoise = 0.90f,
        superResFrames = 6,
        evBiasSteps = 0,
        isoBiasMultiplier = 0.85f,
        prefer64Mp = true,
        skinSmoothing = 0.0f,
        highlightProtection = 0.40f
    )

    /**
     * 7. Sony Alpha Zeiss T* - Paired with 33^3 Sony Alpha Zeiss Oklab LUT
     */
    val SONY_ALPHA_ZEISS_T = GcamXmlProfile(
        profileName = "Sony Alpha Zeiss T*",
        edgeMode = CaptureRequest.EDGE_MODE_OFF,
        noiseReductionMode = CaptureRequest.NOISE_REDUCTION_MODE_OFF,
        hotPixelMode = CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY,
        tonemapEnabled = true,
        tonemapRed = HYBRID_CURVE,
        tonemapGreen = HYBRID_CURVE,
        tonemapBlue = HYBRID_CURVE,
        awbGainsEnabled = false,
        jpegQuality = 100,
        rawEnabled = false,
        sharpness = 1.20f,
        lumaDenoise = 1.04f,
        chromaDenoise = 1.06f,
        superResFrames = 10,
        evBiasSteps = -1,
        isoBiasMultiplier = 0.92f,
        prefer64Mp = true,
        skinSmoothing = 0.0f,
        highlightProtection = 0.45f
    )

    /**
     * 8. iPhone Photonic Pro - Paired with 33^3 iPhone Photonic Oklab LUT
     */
    val IPHONE_PHOTONIC_PRO = GcamXmlProfile(
        profileName = "iPhone Photonic Pro",
        edgeMode = CaptureRequest.EDGE_MODE_OFF,
        noiseReductionMode = CaptureRequest.NOISE_REDUCTION_MODE_OFF,
        hotPixelMode = CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY,
        tonemapEnabled = true,
        tonemapRed = HYBRID_CURVE,
        tonemapGreen = HYBRID_CURVE,
        tonemapBlue = HYBRID_CURVE,
        awbGainsEnabled = false,
        jpegQuality = 100,
        rawEnabled = false,
        sharpness = 1.25f,
        lumaDenoise = 1.12f,
        chromaDenoise = 1.08f,
        superResFrames = 10,
        evBiasSteps = -1,
        isoBiasMultiplier = 0.95f,
        prefer64Mp = false,
        skinSmoothing = 0.0f,
        highlightProtection = 0.50f
    )

    /**
     * 9. Leica APO Ultra DSLR - Paired with 33^3 Leica APO Ultra Oklab LUT
     */
    val LEICA_APO_ULTRA_DSLR = GcamXmlProfile(
        profileName = "Leica APO Ultra DSLR",
        edgeMode = CaptureRequest.EDGE_MODE_OFF,
        noiseReductionMode = CaptureRequest.NOISE_REDUCTION_MODE_OFF,
        hotPixelMode = CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY,
        tonemapEnabled = true,
        tonemapRed = HYBRID_CURVE,
        tonemapGreen = HYBRID_CURVE,
        tonemapBlue = HYBRID_CURVE,
        awbGainsEnabled = false,
        jpegQuality = 100,
        rawEnabled = false,
        sharpness = 1.24f,
        lumaDenoise = 1.06f,
        chromaDenoise = 1.05f,
        superResFrames = 10,
        evBiasSteps = -1,
        isoBiasMultiplier = 0.90f,
        prefer64Mp = true,
        skinSmoothing = 0.0f,
        highlightProtection = 0.45f
    )

    /**
     * 10. ARRI Vision3 Cinema - Paired with 33^3 ARRI Kodak 2383 Oklab LUT
     */
    val ARRI_VISION3_CINEMA = GcamXmlProfile(
        profileName = "ARRI Vision3 Cinema",
        edgeMode = CaptureRequest.EDGE_MODE_OFF,
        noiseReductionMode = CaptureRequest.NOISE_REDUCTION_MODE_OFF,
        hotPixelMode = CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY,
        tonemapEnabled = true,
        tonemapRed = HYBRID_CURVE,
        tonemapGreen = HYBRID_CURVE,
        tonemapBlue = HYBRID_CURVE,
        awbGainsEnabled = false,
        jpegQuality = 100,
        rawEnabled = false,
        sharpness = 1.16f,
        lumaDenoise = 1.18f,
        chromaDenoise = 1.12f,
        superResFrames = 12,
        evBiasSteps = -2,
        isoBiasMultiplier = 0.88f,
        prefer64Mp = false,
        skinSmoothing = 0.0f,
        highlightProtection = 0.60f
    )

    val ALL_PROFILES: List<GcamXmlProfile> = listOf(
        SONY_ALPHA_ZEISS_T,
        IPHONE_PHOTONIC_PRO,
        LEICA_APO_ULTRA_DSLR,
        ARRI_VISION3_CINEMA,
        M51_ULTRA_HYBRID,
        XPERIA_MASTER_TRUE,
        TELEPHOTO_MAX,
        LEICA_PORTRAIT_SKIN,
        NIGHT_SIGHT_ASTRO,
        DAYLIGHT_64MP_PRO
    )

    fun pairedMasterLutId(profileName: String?): String? = when {
        profileName.equals(SONY_ALPHA_ZEISS_T.profileName, ignoreCase = true) -> LutEngine.ID_MASTER_SONY
        profileName.equals(IPHONE_PHOTONIC_PRO.profileName, ignoreCase = true) -> LutEngine.ID_MASTER_IPHONE
        profileName.equals(LEICA_APO_ULTRA_DSLR.profileName, ignoreCase = true) -> LutEngine.ID_MASTER_LEICA
        profileName.equals(ARRI_VISION3_CINEMA.profileName, ignoreCase = true) -> LutEngine.ID_MASTER_ARRI
        else -> null
    }

    fun findByName(name: String?): GcamXmlProfile? {
        if (name.isNullOrBlank()) return null
        return ALL_PROFILES.firstOrNull { it.profileName.equals(name, ignoreCase = true) }
    }
}
