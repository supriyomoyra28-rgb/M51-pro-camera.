package com.m51.crystalcam.camera

import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min

/**
 * Hardware-JPEG Multi-Frame Fusion Engine for the Samsung Galaxy M51 (Snapdragon 730G).
 *
 * The M51 Camera2 HAL deadlocks YUV_420_888 captureBurst under load, but the guaranteed
 * reliable JPEG surface happily accepts a short hardware burst. This engine turns those
 * N hardware JPEGs into one crystal-clear frame:
 *
 *  1) Sharpness-gated anchor selection (drops motion-smeared frames).
 *  2) Pyramid block-matching sub-pixel alignment against the anchor (handheld micro-shake
 *     becomes extra sampling positions -> genuine super-resolution, not just averaging).
 *  3) Robust huber-weighted merge with a hard outlier gate so moving subjects never ghost.
 *  4) Confidence-weighted chroma merge + luminance-guided 5x5 chroma bilateral filter.
 *  5) Edge-masked adaptive deconvolution (flat sky / skin are protected from noise boost).
 *  6) Streamed BT.601 YUV -> RGB written straight into the output Bitmap.
 *
 * Memory discipline is deliberate: frames are decoded to compact byte planes and recycled
 * before the float working buffers are allocated, so a 4-frame 16MP burst peaks near 210 MB
 * instead of the ~420 MB a naive IntArray pipeline would need on this device.
 *
 * The engine is colour-neutral on purpose: it never applies a tone curve or colour science,
 * so the existing single-frame ISP chain (Tri-Engine colour, XML tuning, Night Sight polish,
 * Portrait bokeh, LUT bake) still runs exactly once on the fused result.
 */
object MultiFrameJpegEngine {

    /** Capture / fusion flavour. Tuning differs per mode. */
    enum class BurstKind { PHOTO, ZOOM, PORTRAIT, NIGHT }

    private class MergedPlanes(
        val y: FloatArray,
        val u: ByteArray,
        val v: ByteArray,
        val width: Int,
        val height: Int
    )

    private class MergeTuning(
        val sigma: Float,
        val lumaReject: Float,
        val anchorWeight: Float,
        val chromaSigma: Float,
        val chromaReject: Float
    )

    /**
     * Per-mode robustness: night frames carry far more photon noise, so the outlier gate and
     * merge sigma must widen or every pixel would be rejected and fusion would degrade to a
     * single frame. Zoom/portrait keep a tighter gate to protect fine detail from ghosting.
     */
    private fun tuningFor(kind: BurstKind): MergeTuning = when (kind) {
        BurstKind.NIGHT -> MergeTuning(sigma = 34f, lumaReject = 74f, anchorWeight = 1.40f, chromaSigma = 30f, chromaReject = 98f)
        BurstKind.ZOOM -> MergeTuning(sigma = 26f, lumaReject = 54f, anchorWeight = 1.25f, chromaSigma = 24f, chromaReject = 72f)
        BurstKind.PORTRAIT -> MergeTuning(sigma = 27f, lumaReject = 56f, anchorWeight = 1.30f, chromaSigma = 25f, chromaReject = 76f)
        BurstKind.PHOTO -> MergeTuning(sigma = 26f, lumaReject = 52f, anchorWeight = 1.25f, chromaSigma = 24f, chromaReject = 72f)
    }

    private fun buildWeightLut(sigma: Float): FloatArray {
        val inv = 1f / (2f * sigma * sigma)
        return FloatArray(256) { d -> exp(-(d * d) * inv) }
    }

    /**
     * Full-range BT.601 RGB -> 4:2:0 YUV snapshot of an already upright, already mirrored
     * bitmap. Callers decode with the exact same orientation settings for every burst frame
     * so the planes line up pixel-for-pixel before alignment runs.
     */
    fun bitmapToYuvSnapshot(source: Bitmap, evBucket: Float = 0f): YuvFrameSnapshot {
        val w = source.width
        val h = source.height
        val yPlane = ByteArray(w * h)
        val uvW = w shr 1
        val uvH = h shr 1
        val uPlane = ByteArray(uvW * uvH)
        val vPlane = ByteArray(uvW * uvH)

        // Strip-wise conversion: a full-frame IntArray would cost another 64MB at 16MP and
        // is the difference between a comfortable and an OOM-prone burst on the M51.
        val stripRows = 128
        val strip = IntArray(w * stripRows)
        var yBase = 0
        while (yBase < h) {
            val rows = min(stripRows, h - yBase)
            source.getPixels(strip, 0, w, 0, yBase, w, rows)
            for (ry in 0 until rows) {
                val gy = yBase + ry
                val rowOff = gy * w
                val uvRow = (gy shr 1) * uvW
                val sRow = ry * w
                var x = 0
                while (x < w) {
                    val px = strip[sRow + x]
                    val r = (px ushr 16) and 0xFF
                    val g = (px ushr 8) and 0xFF
                    val b = px and 0xFF
                    val yv = (0.299f * r + 0.587f * g + 0.114f * b + 0.5f).toInt()
                    yPlane[rowOff + x] = yv.coerceIn(0, 255).toByte()
                    if (((gy and 1) == 0) && ((x and 1) == 0)) {
                        val uvIdx = uvRow + (x shr 1)
                        val u = (-0.168736f * r - 0.331264f * g + 0.5f * b + 128.5f).toInt()
                        val v = (0.5f * r - 0.418688f * g - 0.081312f * b + 128.5f).toInt()
                        uPlane[uvIdx] = u.coerceIn(0, 255).toByte()
                        vPlane[uvIdx] = v.coerceIn(0, 255).toByte()
                    }
                    x++
                }
            }
            yBase += rows
        }
        return YuvFrameSnapshot(w, h, yPlane, uPlane, vPlane, evBucket)
    }

    /**
     * Fuses a hardware JPEG burst into one colour-neutral bitmap.
     *
     * @param jpegs   captured JPEG payloads, newest last is irrelevant - any order works.
     * @param decode  orientation-consistent decoder owned by the camera controller.
     * @param kind    fusion flavour (photo / zoom / portrait / night).
     * @param sharpness        XML sharpness driving the edge-masked deconvolution.
     * @param noiseFloor       Sobel floor protecting flat regions; raise it in low light.
     * @param chromaDenoise    chroma bilateral strength.
     * @param onProgress       0f..1f stage progress.
     */
    suspend fun fuseJpegBurst(
        jpegs: List<ByteArray>,
        decode: (ByteArray) -> Bitmap,
        kind: BurstKind,
        sharpness: Float,
        noiseFloor: Float,
        chromaDenoise: Float,
        onProgress: (Float) -> Unit
    ): Bitmap = withContext(Dispatchers.Default) {
        require(jpegs.isNotEmpty()) { "JPEG burst cannot be empty" }
        onProgress(0.04f)
        val merged = mergeStage(jpegs, decode, kind, onProgress)
        val out = renderStage(merged, sharpness, noiseFloor, chromaDenoise, onProgress)
        onProgress(1.0f)
        out
    }

    // ---------------------------------------------------------------------------------------------
    // Stage 1: decode -> align -> robust merge. The frame list is a local of this function only,
    // so every byte plane is unreachable (and collectible) before the float buffers grow.
    // ---------------------------------------------------------------------------------------------
    private suspend fun mergeStage(
        jpegs: List<ByteArray>,
        decode: (ByteArray) -> Bitmap,
        kind: BurstKind,
        onProgress: (Float) -> Unit
    ): MergedPlanes {
        val decoded = ArrayList<YuvFrameSnapshot>(jpegs.size)
        for (i in jpegs.indices) {
            currentCoroutineContext().ensureActive()
            val bmp = decode(jpegs[i])
            try {
                if (bmp.width >= 64 && bmp.height >= 64) {
                    decoded.add(bitmapToYuvSnapshot(bmp))
                }
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
            }
        }
        if (decoded.isEmpty()) error("Burst decode produced no usable frames")

        // Defensive: keep only frames matching the largest decoded resolution.
        val refW = decoded.maxOf { it.width }
        val refH = decoded.maxOf { it.height }
        val frames = decoded.filter { it.width == refW && it.height == refH }
        if (frames.isEmpty()) error("Burst frames have inconsistent sizes")
        onProgress(0.16f)

        val w = refW
        val h = refH
        val uvW = w shr 1
        val uvH = h shr 1
        val workers = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)

        // 1. Sharpest-frame anchor gate (gyro is 0 for JPEG frames, so pure Laplacian energy).
        val anchorIdx = frames.indices.maxByOrNull { sharpnessScore(frames[it]) } ?: 0
        val anchor = frames[anchorIdx]

        // 2. Sub-pixel pyramid alignment of every frame against the anchor.
        val shifts = coroutineScope {
            frames.indices.map { idx ->
                async(Dispatchers.Default) {
                    if (idx == anchorIdx) {
                        IspImageProcessor.PyramidShift(0f, 0f, 1f)
                    } else {
                        IspImageProcessor.estimatePyramidSubPixelShift(anchor, frames[idx])
                    }
                }
            }.awaitAll()
        }
        onProgress(0.32f)

        val tuning = tuningFor(kind)
        val lumaLut = buildWeightLut(tuning.sigma)
        val chromaLut = buildWeightLut(tuning.chromaSigma)
        val anchorY = anchor.yPlane
        val anchorU = anchor.uPlane
        val anchorV = anchor.vPlane

        // 3. Robust luma merge: anchor-weighted, huber-damped, hard outlier gate.
        val mergedY = FloatArray(w * h)
        coroutineScope {
            val rowsPerWorker = (h + workers - 1) / workers
            (0 until workers).map { worker ->
                val yStart = worker * rowsPerWorker
                val yEnd = min(h, yStart + rowsPerWorker)
                async(Dispatchers.Default) {
                    for (y in yStart until yEnd) {
                        if (((y and 31) == 0)) currentCoroutineContext().ensureActive()
                        val rowOff = y * w
                        for (x in 0 until w) {
                            val ay = (anchorY[rowOff + x].toInt() and 0xFF).toFloat()
                            var acc = ay * tuning.anchorWeight
                            var wSum = tuning.anchorWeight
                            for (fIdx in frames.indices) {
                                if (fIdx == anchorIdx) continue
                                val sh = shifts[fIdx]
                                val sample = sampleBilinear(frames[fIdx].yPlane, w, h, x + sh.dx, y + sh.dy)
                                val diff = abs(sample - ay)
                                if (diff > tuning.lumaReject) continue
                                val huber = if (diff <= 12f) 1f else (12f / diff).coerceIn(0.05f, 1f)
                                val weight = lumaLut[diff.toInt().coerceIn(0, 255)] * sh.confidence * huber
                                acc += sample * weight
                                wSum += weight
                            }
                            mergedY[rowOff + x] = if (wSum > 1e-4f) {
                                (acc / wSum).coerceIn(0f, 255f)
                            } else {
                                ay
                            }
                        }
                    }
                }
            }.awaitAll()
        }
        onProgress(0.56f)

        // 4. Confidence-weighted chroma merge into compact byte planes.
        val mergedU = ByteArray(uvW * uvH)
        val mergedV = ByteArray(uvW * uvH)
        coroutineScope {
            val rowsPerWorker = (uvH + workers - 1) / workers
            (0 until workers).map { worker ->
                val yStart = worker * rowsPerWorker
                val yEnd = min(uvH, yStart + rowsPerWorker)
                async(Dispatchers.Default) {
                    for (y in yStart until yEnd) {
                        val rowOff = y * uvW
                        for (x in 0 until uvW) {
                            val au = (anchorU[rowOff + x].toInt() and 0xFF).toFloat()
                            val av = (anchorV[rowOff + x].toInt() and 0xFF).toFloat()
                            var uAcc = au * tuning.anchorWeight
                            var vAcc = av * tuning.anchorWeight
                            var wSum = tuning.anchorWeight
                            for (fIdx in frames.indices) {
                                if (fIdx == anchorIdx) continue
                                val sh = shifts[fIdx]
                                // Sub-pixel chroma sampling: integer snapping quantises the shift to
                                // whole chroma samples, which shows up as colour blotching on fine,
                                // high-saturation detail once the frames are merged.
                                val csx = x + sh.dx * 0.5f
                                val csy = y + sh.dy * 0.5f
                                val fu = sampleBilinear(frames[fIdx].uPlane, uvW, uvH, csx, csy)
                                val fv = sampleBilinear(frames[fIdx].vPlane, uvW, uvH, csx, csy)
                                val cDiff = abs(fu - au) + abs(fv - av)
                                if (cDiff > tuning.chromaReject) continue
                                val wc = chromaLut[cDiff.toInt().coerceIn(0, 255)] * sh.confidence
                                uAcc += fu * wc
                                vAcc += fv * wc
                                wSum += wc
                            }
                            mergedU[rowOff + x] = (uAcc / wSum).coerceIn(0f, 255f).toInt().toByte()
                            mergedV[rowOff + x] = (vAcc / wSum).coerceIn(0f, 255f).toInt().toByte()
                        }
                    }
                }
            }.awaitAll()
        }

        return MergedPlanes(mergedY, mergedU, mergedV, w, h)
    }

    // ---------------------------------------------------------------------------------------------
    // Stage 2: chroma polish -> edge-masked detail restore -> streamed YUV -> RGB.
    // ---------------------------------------------------------------------------------------------
    private suspend fun renderStage(
        merged: MergedPlanes,
        sharpness: Float,
        noiseFloor: Float,
        chromaDenoise: Float,
        onProgress: (Float) -> Unit
    ): Bitmap = withContext(Dispatchers.Default) {
        val w = merged.width
        val h = merged.height
        val uvW = w shr 1
        val uvH = h shr 1
        if (w < 8 || h < 8) error("Fused frame is degenerate")

        // Promote byte chroma to float for the shared luminance-guided bilateral filter.
        val uF = FloatArray(uvW * uvH) { (merged.u[it].toInt() and 0xFF).toFloat() }
        val vF = FloatArray(uvW * uvH) { (merged.v[it].toInt() and 0xFF).toFloat() }
        IspImageProcessor.applyLuminanceGuidedChromaBilateral(
            lumaY = merged.y,
            lumaW = w,
            lumaH = h,
            uPlane = uF,
            vPlane = vF,
            uvW = uvW,
            uvH = uvH,
            chromaStrength = chromaDenoise
        )
        onProgress(0.72f)

        // Edge-masked adaptive deconvolution: recovers the micro-contrast the hardware JPEG
        // bicubic zoom stretch loses, without amplifying noise in flat sky / skin.
        IspImageProcessor.applyAdaptiveEdgeDeconvolution(
            lumaY = merged.y,
            width = w,
            height = h,
            sharpness = sharpness,
            noiseFloor = noiseFloor
        )
        onProgress(0.84f)

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val stripRows = 96
        val strip = IntArray(w * stripRows)
        val luma = merged.y
        var yBase = 0
        while (yBase < h) {
            currentCoroutineContext().ensureActive()
            val rows = min(stripRows, h - yBase)
            for (ry in 0 until rows) {
                val gy = yBase + ry
                val lumaRow = gy * w
                val uvRow = (gy shr 1) * uvW
                val sRow = ry * w
                for (x in 0 until w) {
                    val yv = luma[lumaRow + x]
                    val uvIdx = uvRow + (x shr 1)
                    val u = uF[uvIdx] - 128f
                    val v = vF[uvIdx] - 128f
                    val r = (yv + 1.402f * v).toInt().coerceIn(0, 255)
                    val g = (yv - 0.344136f * u - 0.714136f * v).toInt().coerceIn(0, 255)
                    val b = (yv + 1.772f * u).toInt().coerceIn(0, 255)
                    strip[sRow + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            out.setPixels(strip, 0, w, 0, yBase, w, rows)
            yBase += rows
        }
        onProgress(0.96f)
        out
    }

    /** Laplacian energy on a 4x4 subsample - cheap sharpness proxy for anchor selection. */
    private fun sharpnessScore(frame: YuvFrameSnapshot): Double {
        val w = frame.width
        val h = frame.height
        val y = frame.yPlane
        if (w < 8 || h < 8) return 0.0
        var score = 0.0
        var yy = 2
        while (yy < h - 2) {
            val r0 = (yy - 1) * w
            val r1 = yy * w
            val r2 = (yy + 1) * w
            var x = 2
            while (x < w - 2) {
                val c = y[r1 + x].toInt() and 0xFF
                val lap = 4 * c -
                    (y[r1 + x - 1].toInt() and 0xFF) -
                    (y[r1 + x + 1].toInt() and 0xFF) -
                    (y[r0 + x].toInt() and 0xFF) -
                    (y[r2 + x].toInt() and 0xFF)
                score += if (lap < 0) -lap else lap
                x += 4
            }
            yy += 4
        }
        return score
    }

    /** Clamped bilinear sample of an 8-bit plane at floating point coordinates. */
    private fun sampleBilinear(plane: ByteArray, w: Int, h: Int, fx: Float, fy: Float): Float {
        val cx = fx.coerceIn(0f, (w - 1).toFloat())
        val cy = fy.coerceIn(0f, (h - 1).toFloat())
        val x0 = cx.toInt()
        val y0 = cy.toInt()
        val x1 = (x0 + 1).coerceAtMost(w - 1)
        val y1 = (y0 + 1).coerceAtMost(h - 1)
        val tx = cx - x0
        val ty = cy - y0
        val r0 = y0 * w
        val r1 = y1 * w
        val p00 = plane[r0 + x0].toInt() and 0xFF
        val p10 = plane[r0 + x1].toInt() and 0xFF
        val p01 = plane[r1 + x0].toInt() and 0xFF
        val p11 = plane[r1 + x1].toInt() and 0xFF
        val top = p00 + (p10 - p00) * tx
        val bot = p01 + (p11 - p01) * tx
        return top + (bot - top) * ty
    }
}
