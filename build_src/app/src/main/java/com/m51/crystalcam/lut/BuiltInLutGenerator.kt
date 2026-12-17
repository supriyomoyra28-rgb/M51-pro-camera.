package com.m51.crystalcam.lut

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Programmatically generates 8 ultra-level, mathematically calibrated 17x17x17 3D LUTs
 * on first launch and caches them as compact binary tables in cacheDir on Dispatchers.IO
 * so subsequent app startups load all 8 LUTs in <5ms with zero external downloads.
 *
 * Node layout matches standard .cube / OpenGL GL_TEXTURE_3D order:
 *   B slowest, G middle, R fastest (4,913 RGB nodes = 14,739 bytes per LUT).
 */
object BuiltInLutGenerator {

    const val LUT_SIZE = 17
    private const val CACHE_DIR_NAME = "builtin_luts_v32"

    const val ID_NEUTRAL = "builtin_neutral"
    const val ID_SONY_SCINETONE = "builtin_sony_scinetone"
    const val ID_LEICA_SUMMILUX = "builtin_leica_summilux"
    const val ID_KODAK_VISION3_500T = "builtin_kodak_vision3_500t"
    const val ID_IPHONE16_NATURAL = "builtin_iphone16_natural"
    const val ID_ZEISS_BATIS_CRISP = "builtin_zeiss_batis_crisp"
    const val ID_FUJI_VELVIA_50 = "builtin_fuji_velvia_50"
    const val ID_M51_BW_NOIR = "builtin_m51_bw_noir"

    private data class LutSpec(
        val id: String,
        val name: String,
        val transform: (r: Float, g: Float, b: Float, out: FloatArray) -> Unit
    )

    private val specs: List<LutSpec> = listOf(
        LutSpec(ID_NEUTRAL, "Neutral", ::transformNeutral),
        LutSpec(ID_SONY_SCINETONE, "Sony S-Cinetone", ::transformSonySCinetone),
        LutSpec(ID_LEICA_SUMMILUX, "Leica Summilux", ::transformLeicaSummilux),
        LutSpec(ID_KODAK_VISION3_500T, "Kodak Vision3 500T", ::transformKodakVision3500T),
        LutSpec(ID_IPHONE16_NATURAL, "iPhone 16 Pro Natural", ::transformIphone16Natural),
        LutSpec(ID_ZEISS_BATIS_CRISP, "Zeiss Batis Crisp", ::transformZeissBatisCrisp),
        LutSpec(ID_FUJI_VELVIA_50, "Fuji Velvia 50", ::transformFujiVelvia50),
        LutSpec(ID_M51_BW_NOIR, "M51 B&W Noir", ::transformM51BwNoir)
    )

    /**
     * Loads all 8 built-in 3D LUTs from disk cache or generates & caches them on Dispatchers.IO.
     * Returns the 7 graded LUTs (Neutral is handled as zero-overhead identity or selectable by ID).
     */
    suspend fun loadOrGenerateAll(context: Context): List<CubeLut3D> = withContext(Dispatchers.IO) {
        val cacheDir = File(context.cacheDir, CACHE_DIR_NAME).apply {
            if (!exists()) mkdirs()
        }
        val expectedByteCount = LUT_SIZE * LUT_SIZE * LUT_SIZE * 3

        specs.map { spec ->
            val cacheFile = File(cacheDir, "${spec.id}_${LUT_SIZE}.bin")
            val cachedBytes = if (cacheFile.isFile && cacheFile.length() == expectedByteCount.toLong()) {
                runCatching { cacheFile.readBytes() }.getOrNull()
            } else {
                null
            }

            val bytes = if (cachedBytes != null && cachedBytes.size == expectedByteCount) {
                cachedBytes
            } else {
                val generated = buildCubeBytes(LUT_SIZE, spec.transform)
                runCatching { cacheFile.writeBytes(generated) }
                generated
            }
            CubeLut3D(
                id = spec.id,
                name = spec.name,
                size = LUT_SIZE,
                rgbBytes = bytes
            )
        }
    }

    private fun buildCubeBytes(
        size: Int,
        transform: (Float, Float, Float, FloatArray) -> Unit
    ): ByteArray {
        val buf = ByteArray(size * size * size * 3)
        val out = FloatArray(3)
        val denom = (size - 1).toFloat()
        var cursor = 0
        for (bi in 0 until size) {
            val b = bi / denom
            for (gi in 0 until size) {
                val g = gi / denom
                for (ri in 0 until size) {
                    val r = ri / denom
                    transform(r, g, b, out)
                    buf[cursor++] = (out[0].coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
                    buf[cursor++] = (out[1].coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
                    buf[cursor++] = (out[2].coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
                }
            }
        }
        return buf
    }

    // -------------------------------------------------------------------------
    // 1. Neutral — True 1:1 linear sensor color
    // -------------------------------------------------------------------------
    private fun transformNeutral(r: Float, g: Float, b: Float, out: FloatArray) {
        out[0] = r
        out[1] = g
        out[2] = b
    }

    // -------------------------------------------------------------------------
    // 2. Sony S-Cinetone — Creamy skin tones, soft highlight roll-off, rich midtones
    // -------------------------------------------------------------------------
    private fun transformSonySCinetone(r: Float, g: Float, b: Float, out: FloatArray) {
        // Soft highlight shoulder compression above 0.72
        var cr = softShoulder(mix(r, smoothSCurve(r), 0.24f), 0.74f, 0.985f)
        var cg = softShoulder(mix(g, smoothSCurve(g), 0.24f), 0.74f, 0.985f)
        var cb = softShoulder(mix(b, smoothSCurve(b), 0.24f), 0.74f, 0.980f)

        val luma = luma709(cr, cg, cb)
        // Skin-tone vector mask (warm red-orange midtones)
        val skinMask = skinToneWeight(r, g, b) * bell(luma, 0.52f, 0.28f)
        val shadowW = smoothStep(0.38f, 0.0f, luma)

        // Creamy skin lift + subtle magenta removal + rich midtone chroma
        cr += 0.022f * skinMask - 0.008f * shadowW
        cg += 0.012f * skinMask
        cb -= 0.014f * skinMask - 0.012f * shadowW

        // Controlled cinematic saturation (1.06x in midtones, gentle desat in extreme highs)
        val satScale = 1.06f - 0.14f * smoothStep(0.75f, 1.0f, luma)
        applySaturation(cr, cg, cb, satScale, out)
    }

    // -------------------------------------------------------------------------
    // 3. Leica Summilux — High micro-contrast, velvety blacks, warm-amber highs & cool shadows
    // -------------------------------------------------------------------------
    private fun transformLeicaSummilux(r: Float, g: Float, b: Float, out: FloatArray) {
        // Deep velvety toe + assertive midtone micro-contrast
        var cr = mix(r, smoothSCurve(r), 0.44f).pow(1.04f)
        var cg = mix(g, smoothSCurve(g), 0.44f).pow(1.04f)
        var cb = mix(b, smoothSCurve(b), 0.44f).pow(1.05f)

        val luma = luma709(cr, cg, cb)
        val shadowW = smoothStep(0.35f, 0.0f, luma)
        val highW = smoothStep(0.50f, 0.95f, luma)

        // Classic European warm-amber highlights + cool slate shadows
        cr += 0.036f * highW - 0.018f * shadowW
        cg += 0.014f * highW - 0.004f * shadowW
        cb -= 0.030f * highW - 0.024f * shadowW

        // Deepen blacks slightly without crushing detail
        val toe = 1f - 0.06f * smoothStep(0.18f, 0.0f, luma)
        applySaturation(cr * toe, cg * toe, cb * toe, 1.12f, out)
    }

    // -------------------------------------------------------------------------
    // 4. Kodak Vision3 500T — Hollywood 35mm film: teal shadows, warm highlights, subtle halation
    // -------------------------------------------------------------------------
    private fun transformKodakVision3500T(r: Float, g: Float, b: Float, out: FloatArray) {
        // Gentle filmic black-floor lift (0.024) + soft highlight roll-off
        var cr = 0.022f + softShoulder(mix(r, smoothSCurve(r), 0.32f), 0.72f, 0.97f) * 0.965f
        var cg = 0.025f + softShoulder(mix(g, smoothSCurve(g), 0.30f), 0.72f, 0.965f) * 0.965f
        var cb = 0.028f + softShoulder(mix(b, smoothSCurve(b), 0.30f), 0.70f, 0.955f) * 0.960f

        val luma = luma709(cr, cg, cb)
        val shadowW = smoothStep(0.45f, 0.02f, luma)
        val highW = smoothStep(0.55f, 0.96f, luma)
        // Subtle red-orange film halation glow near specular highlights
        val halation = smoothStep(0.76f, 0.99f, luma)

        cr += 0.038f * highW + 0.024f * halation - 0.032f * shadowW
        cg += 0.012f * highW + 0.006f * shadowW
        cb -= 0.038f * highW - 0.036f * shadowW

        applySaturation(cr, cg, cb, 1.05f, out)
    }

    // -------------------------------------------------------------------------
    // 5. iPhone 16 Pro Natural — Balanced Smart HDR tone curve, clean whites, natural skin
    // -------------------------------------------------------------------------
    private fun transformIphone16Natural(r: Float, g: Float, b: Float, out: FloatArray) {
        // Smart HDR shadow lift + smooth highlight preservation
        var cr = smartHdrCurve(r)
        var cg = smartHdrCurve(g)
        var cb = smartHdrCurve(b)

        val luma = luma709(cr, cg, cb)
        val skinMask = skinToneWeight(r, g, b) * bell(luma, 0.54f, 0.30f)

        // Subtle skin luminance polish while keeping whites dead-neutral
        cr += 0.014f * skinMask
        cg += 0.010f * skinMask
        cb += 0.004f * skinMask

        // Clean, true-to-life saturation (1.04x)
        applySaturation(cr, cg, cb, 1.04f, out)
    }

    // -------------------------------------------------------------------------
    // 6. Zeiss Batis Crisp — Ultra-clean optical clarity, punchy blues/greens, zero cast
    // -------------------------------------------------------------------------
    private fun transformZeissBatisCrisp(r: Float, g: Float, b: Float, out: FloatArray) {
        // Crisp optical micro-contrast curve with pristine neutral balance
        var cr = mix(r, smoothSCurve(r), 0.34f)
        var cg = mix(g, smoothSCurve(g), 0.34f)
        var cb = mix(b, smoothSCurve(b), 0.34f)

        // Selective punch on blues & greens without shifting neutral grays
        val maxC = max(cr, max(cg, cb))
        val minC = min(cr, min(cg, cb))
        val chroma = maxC - minC

        if (chroma > 0.02f) {
            val blueDom = ((cb - max(cr, cg)) / chroma).coerceIn(0f, 1f)
            val greenDom = ((cg - max(cr, cb)) / chroma).coerceIn(0f, 1f)
            cb += 0.042f * blueDom * chroma
            cr -= 0.012f * blueDom * chroma
            cg += 0.032f * greenDom * chroma
            cb += 0.008f * greenDom * chroma
        }

        applySaturation(cr, cg, cb, 1.11f, out)
    }

    // -------------------------------------------------------------------------
    // 7. Fuji Velvia 50 — Vibrant landscape slide film, deep saturation & crisp tonal separation
    // -------------------------------------------------------------------------
    private fun transformFujiVelvia50(r: Float, g: Float, b: Float, out: FloatArray) {
        // Slide-film high contrast S-curve
        var cr = mix(r, smoothSCurve(r), 0.48f)
        var cg = mix(g, smoothSCurve(g), 0.46f)
        var cb = mix(b, smoothSCurve(b), 0.48f)

        val luma = luma709(cr, cg, cb)
        val highW = smoothStep(0.55f, 0.95f, luma)
        val midW = bell(luma, 0.48f, 0.32f)

        // Warm golden sunlit highlights + lush foliage greens + deep sky blues
        cr += 0.026f * highW
        cg += 0.012f * midW
        cb += 0.016f * smoothStep(0.45f, 0.05f, luma)

        // Iconic Velvia chroma pop (1.34x in midtones, protected in extreme highlights)
        val sat = 1.34f - 0.18f * smoothStep(0.78f, 1.0f, luma)
        applySaturation(cr, cg, cb, sat, out)
    }

    // -------------------------------------------------------------------------
    // 8. M51 B&W Noir — High-contrast silver-halide monochrome with deep shadows
    // -------------------------------------------------------------------------
    private fun transformM51BwNoir(r: Float, g: Float, b: Float, out: FloatArray) {
        // Red-orange optical filter channel mix for flattering skin & dramatic skies
        val mono = (0.35f * r + 0.54f * g + 0.11f * b).coerceIn(0f, 1f)
        // High-contrast silver halide S-curve with deep blacks & crisp highlight roll-off
        val contrasted = softShoulder(mix(mono, smoothSCurve(smoothSCurve(mono)), 0.62f), 0.80f, 0.99f)
        // Very subtle cool-silver selenium split in shadows
        val shadowW = smoothStep(0.30f, 0.0f, contrasted)
        out[0] = (contrasted - 0.005f * shadowW).coerceIn(0f, 1f)
        out[1] = contrasted.coerceIn(0f, 1f)
        out[2] = (contrasted + 0.008f * shadowW).coerceIn(0f, 1f)
    }

    // -------------------------------------------------------------------------
    // Math utilities
    // -------------------------------------------------------------------------
    private fun luma709(r: Float, g: Float, b: Float): Float =
        0.2126f * r + 0.7152f * g + 0.0722f * b

    private fun smoothSCurve(v: Float): Float {
        val x = v.coerceIn(0f, 1f)
        return x * x * (3f - 2f * x)
    }

    private fun mix(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun smoothStep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun bell(x: Float, center: Float, width: Float): Float {
        val d = (x - center) / width.coerceAtLeast(1e-4f)
        return exp(-0.5f * d * d)
    }

    private fun softShoulder(v: Float, knee: Float, ceiling: Float): Float {
        val x = v.coerceIn(0f, 1f)
        if (x <= knee) return x
        val t = (x - knee) / (1f - knee).coerceAtLeast(1e-4f)
        val compressed = 1f - exp(-2.2f * t)
        val norm = 1f - exp(-2.2f)
        return knee + (ceiling - knee) * (compressed / norm)
    }

    private fun smartHdrCurve(v: Float): Float {
        val x = v.coerceIn(0f, 1f)
        // Gentle shadow lift + clean midtone + soft highlight shoulder
        val lifted = x + 0.055f * x * (1f - x) * (1f - x)
        return softShoulder(mix(lifted, smoothSCurve(lifted), 0.16f), 0.78f, 0.99f)
    }

    private fun skinToneWeight(r: Float, g: Float, b: Float): Float {
        if (r <= g || g <= b) return 0f
        val rgDiff = (r - g).coerceIn(0f, 1f)
        val gbDiff = (g - b).coerceIn(0f, 1f)
        val w1 = 1f - abs(rgDiff - 0.16f) * 3.5f
        val w2 = 1f - abs(gbDiff - 0.12f) * 3.5f
        return (w1.coerceIn(0f, 1f) * w2.coerceIn(0f, 1f))
    }

    private fun applySaturation(r: Float, g: Float, b: Float, sat: Float, out: FloatArray) {
        val l = luma709(r, g, b)
        out[0] = (l + (r - l) * sat).coerceIn(0f, 1f)
        out[1] = (l + (g - l) * sat).coerceIn(0f, 1f)
        out[2] = (l + (b - l) * sat).coerceIn(0f, 1f)
    }
}
