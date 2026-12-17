package com.m51.crystalcam.lut

import android.graphics.Bitmap
import android.opengl.GLES30
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow

/**
 * 16-Bit Linear Half-Float (GL_RGBA16F) OpenGL ES 3.0/3.2 Offscreen FBO Engine
 * + CPU Mirror for baking iPhone 16 Pro 2D Photographic Styles with Skin-Tone Luminance Protection
 * into saved JPEGs with zero 8-bit sky/skin banding.
 */
class GpuIspEngine {

    private var fboId = 0
    private var colorTexId = 0
    private var fboWidth = 0
    private var fboHeight = 0
    var is16BitFloatActive: Boolean = false
        private set

    fun ensureFbo(width: Int, height: Int): Boolean {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        if (fboId != 0 && colorTexId != 0 && fboWidth == w && fboHeight == h) {
            return true
        }
        release()

        val fbos = IntArray(1)
        val texs = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        GLES30.glGenTextures(1, texs, 0)
        fboId = fbos[0]
        colorTexId = texs[0]
        fboWidth = w
        fboHeight = h

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, colorTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        // Try 16-bit half-float linear FBO first (Adreno 618 supports EXT_color_buffer_float)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F,
            w, h, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null
        )
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D, colorTexId, 0
        )

        var status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        if (status == GLES30.GL_FRAMEBUFFER_COMPLETE) {
            is16BitFloatActive = true
        } else {
            // Graceful fallback to RGBA8 on drivers without half-float FBO attachment
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, colorTexId)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
                w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
            )
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D, colorTexId, 0
            )
            status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            is16BitFloatActive = false
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)

        if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            release()
            return false
        }
        return true
    }

    fun bindForWrite() {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
        GLES30.glViewport(0, 0, fboWidth, fboHeight)
    }

    fun bindForRead(textureUnit: Int) {
        GLES30.glActiveTexture(textureUnit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, colorTexId)
    }

    fun release() {
        if (fboId != 0) {
            GLES30.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
            fboId = 0
        }
        if (colorTexId != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(colorTexId), 0)
            colorTexId = 0
        }
        fboWidth = 0
        fboHeight = 0
        is16BitFloatActive = false
    }

    companion object {
        /**
         * CPU linear-light mirror of the iPhone 16 Pro 2D Photographic Styles shader
         * with Skin-Tone Luminance Protection Matrix for baking into saved photos.
         */
        suspend fun applyPhotographicStyleToBitmap(
            source: Bitmap,
            warmth: Float,
            tone: Float
        ): Bitmap = withContext(Dispatchers.Default) {
            if (abs(warmth) < 0.02f && abs(tone) < 0.02f) return@withContext source

            val w = source.width
            val h = source.height
            val target = if (source.isMutable && source.config == Bitmap.Config.ARGB_8888) {
                source
            } else {
                source.copy(Bitmap.Config.ARGB_8888, true)
            }
            val workers = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
            val stripRows = 128
            val pixels = IntArray(w * min(stripRows, h))
            var yBase = 0
            while (yBase < h) {
                currentCoroutineContext().ensureActive()
                val rows = min(stripRows, h - yBase)
                val activeCount = w * rows
                target.getPixels(pixels, 0, w, 0, yBase, w, rows)
                val chunk = (activeCount + workers - 1) / workers

                coroutineScope {
                    (0 until workers).map { worker ->
                        val start = worker * chunk
                        val end = min(activeCount, start + chunk)
                        async(Dispatchers.Default) {
                            for (i in start until end) {
                            val px = pixels[i]
                            val r0 = ((px ushr 16) and 0xFF) / 255f
                            val g0 = ((px ushr 8) and 0xFF) / 255f
                            val b0 = (px and 0xFF) / 255f

                            // Linearize (approx gamma 2.2)
                            var r = r0 * r0
                            var g = g0 * g0
                            var b = b0 * b0

                            // Skin-tone protection weight (keeps faces natural when tone/warmth shifts)
                            val skinW = if (r0 > g0 && g0 > b0) {
                                val w1 = (1f - abs((r0 - g0) - 0.16f) * 3.8f).coerceIn(0f, 1f)
                                val w2 = (1f - abs((g0 - b0) - 0.12f) * 3.8f).coerceIn(0f, 1f)
                                w1 * w2
                            } else 0f

                            // Y-axis Tone / Shadow Contrast (protected on skin)
                            val toneEff = tone * (1f - 0.55f * skinW)
                            val gammaExp = (1f - toneEff * 0.34f).coerceIn(0.62f, 1.48f)
                            r = r.coerceIn(0f, 1f).pow(gammaExp)
                            g = g.coerceIn(0f, 1f).pow(gammaExp)
                            b = b.coerceIn(0f, 1f).pow(gammaExp)

                            // X-axis Warmth / Undertone Shift (gentle on skin, full on background)
                            val warmEff = warmth * (1f - 0.42f * skinW)
                            r = (r * (1f + warmEff * 0.18f)).coerceIn(0f, 1f)
                            g = (g * (1f + warmEff * 0.03f)).coerceIn(0f, 1f)
                            b = (b * (1f - warmEff * 0.18f)).coerceIn(0f, 1f)

                            // Back to sRGB
                            val outR = (kotlin.math.sqrt(r) * 255f + 0.5f).toInt().coerceIn(0, 255)
                            val outG = (kotlin.math.sqrt(g) * 255f + 0.5f).toInt().coerceIn(0, 255)
                            val outB = (kotlin.math.sqrt(b) * 255f + 0.5f).toInt().coerceIn(0, 255)
                            pixels[i] = (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB
                        }
                    }
                    }.awaitAll()
                }
                target.setPixels(pixels, 0, w, 0, yBase, w, rows)
                yBase += rows
            }
            target
        }
    }
}
