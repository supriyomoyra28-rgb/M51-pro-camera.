package com.m51.crystalcam.camera

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Flagship tactile haptic feedback & synthesized mechanical leaf-shutter acoustic engine.
 * Never blocks the main thread and strictly respects Android ringer mode (silent/vibrate).
 */
object ProFeedbackEngine {

    private const val SAMPLE_RATE = 44100

    private val leafShutterPcm: ShortArray by lazy { synthesizeLeafShutterPcm() }

    /**
     * Ultra-crisp Sony/Leica mechanical dial click haptic.
     */
    fun tickDial(context: Context) {
        runCatching {
            val vibrator = resolveVibrator(context) ?: return
            if (!vibrator.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(8L, 72))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(8L)
            }
        }
    }

    /**
     * Firm confirmation haptic for AE/AF lock and shutter actuation.
     */
    fun confirmClick(context: Context) {
        runCatching {
            val vibrator = resolveVibrator(context) ?: return
            if (!vibrator.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(14L, 128))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(14L)
            }
        }
    }

    /**
     * Plays a crisp synthesized mechanical leaf-shutter click asynchronously on Dispatchers.IO
     * ONLY when shutter sound is enabled and the device ringer mode is NORMAL.
     */
    fun playMechanicalShutter(context: Context, enabled: Boolean, scope: CoroutineScope) {
        confirmClick(context)
        if (!enabled) return
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (am.ringerMode != AudioManager.RINGER_MODE_NORMAL) return

        scope.launch(Dispatchers.IO) {
            runCatching {
                val pcm = leafShutterPcm
                val minBuf = AudioTrack.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val bufBytes = maxOf(minBuf, pcm.size * 2)
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(bufBytes)
                    .build()

                try {
                    track.write(pcm, 0, pcm.size)
                    track.play()
                    Thread.sleep(65L)
                } finally {
                    runCatching { track.stop() }
                    runCatching { track.release() }
                }
            }
        }
    }

    /**
     * Synthesizes a 42ms two-stage Leica-style leaf shutter click:
     *   Stage 1 (0..12ms): sharp metallic blade release impulse (2.4 kHz + 5.1 kHz damped)
     *   Stage 2 (18..40ms): subtle damped closing latch click (1.6 kHz)
     */
    private fun synthesizeLeafShutterPcm(): ShortArray {
        val durationMs = 42
        val totalSamples = (SAMPLE_RATE * durationMs) / 1000
        val out = ShortArray(totalSamples)
        var noiseSeed = 0x5A3C19

        for (i in 0 until totalSamples) {
            val t = i.toDouble() / SAMPLE_RATE
            // Deterministic micro-transient noise burst
            noiseSeed = (noiseSeed * 1664525 + 1013904223)
            val white = ((noiseSeed ushr 16) and 0xFFFF) / 32768.0 - 1.0

            // Stage 1: Primary leaf opening snap
            val env1 = exp(-t * 360.0)
            val tone1 = sin(2.0 * PI * 2450.0 * t) * 0.55 +
                sin(2.0 * PI * 5100.0 * t) * 0.30 +
                white * 0.38

            // Stage 2: Secondary leaf closing damped thud at t = 18ms
            val t2 = t - 0.018
            val stage2 = if (t2 > 0.0) {
                val env2 = exp(-t2 * 260.0)
                (sin(2.0 * PI * 1580.0 * t2) * 0.45 + white * 0.22) * env2 * 0.52
            } else {
                0.0
            }

            val sample = (tone1 * env1 * 0.85 + stage2).coerceIn(-1.0, 1.0)
            out[i] = (sample * Short.MAX_VALUE * 0.72).toInt().toShort()
        }
        return out
    }

    private fun resolveVibrator(context: Context): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }
}
