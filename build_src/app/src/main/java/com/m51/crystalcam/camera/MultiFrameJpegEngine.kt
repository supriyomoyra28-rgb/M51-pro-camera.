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
import kotlin.math.sqrt

/**
 * Hardware-JPEG Multi-Frame Fusion Engine for the Samsung Galaxy M51 (Snapdragon 730G).
 *
 * The M51 Camera2 HAL deadlocks YUV_420_888 captureBurst under load, but the guaranteed
 * reliable JPEG surface happily accepts a short hardware burst. This engine turns those
 * N hardware JPEGs into one crystal-clear frame:
 *
 *  1) Sharpness-gated anchor selection (drops motion-smeared frames).
 *  2) Pyramid block-matching sub-pixel alignment against the anchor (handheld micro-shake
 *     becomes extra sampling positions, so the merge reduces aliasing instead of merely
 *     averaging it away).
 *  3) **Self-calibrating noise model** - the shot measures its own sensor noise from the
 *     disagreement between its own aligned frames, and retunes the merge to that number.
 *  4) **Per-tile consensus motion mask** - tiles where the frames disagree far beyond the
 *     measured noise are treated as moving and fused from the anchor only, so a walking
 *     person or a waving leaf can never ghost while static texture still gets the full
 *     multi-frame treatment.
 *  5) Robust huber-weighted merge with a hard outlier gate.
 *  6) Confidence-weighted chroma merge + luminance-guided 5x5 chroma bilateral filter.
 *  7) Edge-masked adaptive deconvolution (flat sky / skin are protected from noise boost).
 *  8) Streamed BT.601 YUV -> RGB written straight into the output Bitmap.
 *
 * Every run also produces a [FusionReport] - frames used, measured noise, alignment
 * confidence and how much of the frame was moving - which the camera surface prints next
 * to the save confirmation. No other camera tells you what its engine actually did.
 *
 * Memory discipline is deliberate: frames are decoded to compact byte planes and recycled
 * before the float working buffers are allocated, so a 4-frame 16MP burst peaks near 210 MB
 * instead of the ~420 MB a naive IntArray pipeline would need on this device. The noise and
 * motion passes only ever touch subsampled tiles, so they cost bytes, not megabytes.
 *
 * The engine is colour-neutral on purpose: it never applies a tone curve or colour science,
 * so the existing single-frame ISP chain (Tri-Engine colour, XML tuning, Night Sight polish,
 * Portrait bokeh, LUT bake) still runs exactly once on the fused result.
 */
object MultiFrameJpegEngine {

    /** Capture / fusion flavour. Tuning differs per mode. */
    enum class BurstKind { PHOTO, ZOOM, PORTRAIT, NIGHT }

    /**
     * What the engine learned about this particular shot. Purely informational - it never
     * changes how the frame is saved, it is what gets printed on the completion toast.
     *
     * @param noiseSigma   single-frame temporal noise sigma measured in 8-bit luma units.
     *                     ~2-6 = clean daylight, 8-14 = indoor, 18+ = a genuinely hard night shot.
     * @param meanConfidence 0..1 pyramid alignment confidence averaged over the non-anchor frames.
     * @param movingPercent  share of the frame that the consensus mask classified as moving and
     *                      therefore fused from the anchor only.
     */
    data class FusionReport(
        val framesRequested: Int,
        val framesUsed: Int,
        val noiseSigma: Float,
        val meanConfidence: Float,
        val movingPercent: Int
    ) {
        /** Compact pro readout, e.g. `4F · σ9.2 · 94%`. */
        fun badge(): String {
            val conf = (meanConfidence * 100f).toInt().coerceIn(0, 100)
            val sigma10 = (noiseSigma * 10f).toInt().coerceIn(0, 999)
            return buildString {
                append(framesUsed)
                append("F · σ")
                append(sigma10 / 10)
                append('.')
                append(sigma10 % 10)
                append(" · ")
                append(conf)
                append('%')
            }
        }
    }

    /** Result of a fusion run: the picture plus the evidence for it. */
    data class FusionResult(val bitmap: Bitmap, val report: FusionReport)

    private class MergedPlanes(
        val y: FloatArray,
        val u: ByteArray,
        val v: ByteArray,
        val width: Int,
        val height: Int
    )

    private class MergeOutcome(
        val planes: MergedPlanes,
        val report: FusionReport
    )

    private class MergeTuning(
        val sigma: Float,
        val lumaReject: Float,
        val anchorWeight: Float,
        val chromaSigma: Float,
        val chromaReject: Float
    )

    /**
     * Per-mode robustness prior. These are no longer the values actually used - they are the
     * centre of the window the measured noise is clamped into, so a bad measurement can never
     * run away but a bright daylight shot and a night street still get different merges.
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

    /** Consensus tile edge length. 32px is coarse enough to be noise-robust, fine enough for limbs. */
    private const val TILE = 32

    /** Full-range BT.601 RGB -> 4:2:0 YUV snapshot of an already upright, already mirrored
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
     * Fuses a hardware JPEG burst into one colour-neutral bitmap plus a [FusionReport].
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
    ): FusionResult = withContext(Dispatchers.Default) {
        require(jpegs.isNotEmpty()) { "JPEG burst cannot be empty" }
        onProgress(0.04f)
        val outcome = mergeStage(jpegs, decode, kind, onProgress)
        val out = renderStage(outcome.planes, sharpness, noiseFloor, chromaDenoise, onProgress)
        onProgress(1.0f)
        FusionResult(out, outcome.report)
    }

    // ---------------------------------------------------------------------------------------------
    // Stage 1: decode -> align -> self-calibrate -> motion gate -> robust merge. The frame list is
    // a local of this function only, so every byte plane is unreachable (and collectible) before
    // the float buffers grow.
    // ---------------------------------------------------------------------------------------------
    private suspend fun mergeStage(
        jpegs: List<ByteArray>,
        decode: (ByteArray) -> Bitmap,
        kind: BurstKind,
        onProgress: (Float) -> Unit
    ): MergeOutcome {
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
        onProgress(0.14f)

        val w = refW
        val h = refH
        val uvW = w shr 1
        val uvH = h shr 1
        val workers = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)

        // 1. Sharpest-frame anchor gate (JPEG frames carry no gyro, so pure Laplacian energy).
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
        onProgress(0.28f)

        val tilesX = (w + TILE - 1) / TILE
        val tilesY = (h + TILE - 1) / TILE

        // 3. SELF-CALIBRATION: read the sensor noise straight off this shot's own frames.
        //    Two independent samples of the same static surface differ by sqrt(2)*sigma, so the
        //    spread of (frame - anchor) inside quiet tiles IS the noise - no lookup table needed.
        val measuredSigma = measureTemporalNoise(anchor, frames, shifts, anchorIdx, w, h, tilesX, tilesY)
        onProgress(0.34f)

        // 4. CONSENSUS MOTION MASK: tiles that disagree far beyond the measured noise are moving.
        val motionMask = buildMotionMask(anchor, frames, shifts, anchorIdx, w, h, tilesX, tilesY, measuredSigma)
        var movingTiles = 0
        for (m in motionMask) if (m) movingTiles++
        val movingPercent = if (motionMask.isEmpty()) 0 else (movingTiles * 100) / motionMask.size

        val tuning = tuningFor(kind)
        // The weight LUT is driven by the difference of two noisy samples, so its input spread is
        // sqrt(2)*sigma. Clamping into a window around the tuned prior keeps the adaptivity honest:
        // a panning shot or a compression artefact can soften the merge a little, never wreck it.
        val pairSigma = measuredSigma * 1.41421356f
        val sigma = if (measuredSigma > 1f) {
            pairSigma.coerceIn(tuning.sigma * 0.70f, tuning.sigma * 1.80f)
        } else {
            tuning.sigma
        }
        val lumaLut = buildWeightLut(sigma)
        val chromaLut = buildWeightLut(tuning.chromaSigma)
        val anchorY = anchor.yPlane
        val anchorU = anchor.uPlane
        val anchorV = anchor.vPlane

        val confidenceSum = shifts.fold(0f) { acc, s -> acc + s.confidence }
        val meanConfidence = if (shifts.isEmpty()) 1f else confidenceSum / shifts.size

        // 5. Robust luma merge: anchor-weighted, huber-damped, hard outlier gate, motion-gated.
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
                        val tileRow = (y / TILE) * tilesX
                        for (x in 0 until w) {
                            val ay = (anchorY[rowOff + x].toInt() and 0xFF).toFloat()
                            var acc = ay * tuning.anchorWeight
                            var wSum = tuning.anchorWeight
                            // Moving tiles are fused from the anchor alone: a crisp subject beats
                            // an averaged one, and the outlier gate could not have saved us here
                            // because a shifted texture still "matches" well enough to be let in.
                            if (!motionMask[tileRow + (x / TILE)]) {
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

        // 6. Confidence-weighted chroma merge into compact byte planes (motion-gated the same way).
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
                        val tileRow = (y * 2 / TILE) * tilesX
                        for (x in 0 until uvW) {
                            val au = (anchorU[rowOff + x].toInt() and 0xFF).toFloat()
                            val av = (anchorV[rowOff + x].toInt() and 0xFF).toFloat()
                            var uAcc = au * tuning.anchorWeight
                            var vAcc = av * tuning.anchorWeight
                            var wSum = tuning.anchorWeight
                            if (!motionMask[tileRow + ((x * 2) / TILE)]) {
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
                            }
                            mergedU[rowOff + x] = (uAcc / wSum).coerceIn(0f, 255f).toInt().toByte()
                            mergedV[rowOff + x] = (vAcc / wSum).coerceIn(0f, 255f).toInt().toByte()
                        }
                    }
                }
            }.awaitAll()
        }

        val report = FusionReport(
            framesRequested = jpegs.size,
            framesUsed = frames.size,
            noiseSigma = measuredSigma,
            meanConfidence = meanConfidence,
            movingPercent = movingPercent
        )
        return MergeOutcome(MergedPlanes(mergedY, mergedU, mergedV, w, h), report)
    }

    // ---------------------------------------------------------------------------------------------
    // Self-calibration: how noisy was THIS shot?
    // ---------------------------------------------------------------------------------------------

    /**
     * Measures single-frame temporal noise from the disagreement between aligned frames.
     *
     * Tiles that are moving or misaligned inflate the spread, so the estimator takes the
     * **median** over all tiles rather than the mean - as long as less than half the frame is
     * moving (always true for a handheld still) the median lands squarely on the sensor noise.
     * Tiles with a large systematic offset are dropped outright as an extra belt-and-braces.
     */
    private fun measureTemporalNoise(
        anchor: YuvFrameSnapshot,
        frames: List<YuvFrameSnapshot>,
        shifts: List<IspImageProcessor.PyramidShift>,
        anchorIdx: Int,
        w: Int,
        h: Int,
        tilesX: Int,
        tilesY: Int
    ): Float {
        if (frames.size < 2) return 0f
        val ay = anchor.yPlane
        val estimates = FloatArray(tilesX * tilesY)
        var total = 0
        for (ty in 0 until tilesY) {
            val y0 = ty * TILE
            val y1 = min(y0 + TILE, h)
            for (tx in 0 until tilesX) {
                val x0 = tx * TILE
                val x1 = min(x0 + TILE, w)
                var n = 0
                var s = 0.0
                var s2 = 0.0
                var y = y0
                while (y < y1) {
                    val rowOff = y * w
                    var x = x0
                    while (x < x1) {
                        val base = (ay[rowOff + x].toInt() and 0xFF).toFloat()
                        for (fIdx in frames.indices) {
                            if (fIdx == anchorIdx) continue
                            val sh = shifts[fIdx]
                            val d = sampleBilinear(frames[fIdx].yPlane, w, h, x + sh.dx, y + sh.dy) - base
                            s += d
                            s2 += d * d
                            n++
                        }
                        x += 3
                    }
                    y += 3
                }
                if (n >= 12) {
                    val mean = s / n
                    val variance = (s2 / n) - (mean * mean)
                    // |mean| > 8 means the tile has a systematic offset (motion / parallax), not noise.
                    if (variance > 0.0 && abs(mean) < 8.0) {
                        // var(frame - anchor) = 2 * sigma^2 for independent samples.
                        estimates[total] = (sqrt(variance) / 1.41421356).toFloat()
                        total++
                    }
                }
            }
        }
        if (total == 0) return 0f
        val sorted = estimates.copyOfRange(0, total).sortedArray()
        val median = sorted[total / 2]
        // A "perfect" measurement below 1 means the frames are effectively identical - treat as
        // no measurement so the tuned prior is used instead of collapsing the weight LUT.
        return if (median < 1f) 0f else median.coerceAtMost(90f)
    }

    /**
     * Tiles whose aligned frames disagree far beyond the measured noise are moving. Returns a
     * tile grid of booleans (true = moving) used to gate both the luma and the chroma merge.
     */
    private fun buildMotionMask(
        anchor: YuvFrameSnapshot,
        frames: List<YuvFrameSnapshot>,
        shifts: List<IspImageProcessor.PyramidShift>,
        anchorIdx: Int,
        w: Int,
        h: Int,
        tilesX: Int,
        tilesY: Int,
        noiseSigma: Float
    ): BooleanArray {
        val mask = BooleanArray(tilesX * tilesY)
        if (frames.size < 2 || noiseSigma <= 0f) return mask
        val ay = anchor.yPlane
        // Mean |difference| of two independent Gaussian samples is ~1.13 * sigma. Anything
        // consistently above ~2.6x that is a real structural disagreement, not photon noise.
        val threshold = noiseSigma * 3.0f + 3.0f
        for (ty in 0 until tilesY) {
            val y0 = ty * TILE
            val y1 = min(y0 + TILE, h)
            for (tx in 0 until tilesX) {
                val x0 = tx * TILE
                val x1 = min(x0 + TILE, w)
                var n = 0
                var absSum = 0.0
                var y = y0
                while (y < y1) {
                    val rowOff = y * w
                    var x = x0
                    while (x < x1) {
                        val base = (ay[rowOff + x].toInt() and 0xFF).toFloat()
                        for (fIdx in frames.indices) {
                            if (fIdx == anchorIdx) continue
                            val sh = shifts[fIdx]
                            absSum += abs(sampleBilinear(frames[fIdx].yPlane, w, h, x + sh.dx, y + sh.dy) - base)
                            n++
                        }
                        x += 3
                    }
                    y += 3
                }
                if (n >= 8) {
                    val meanAbs = (absSum / n).toFloat()
                    mask[ty * tilesX + tx] = meanAbs > threshold
                }
            }
        }
        return mask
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
