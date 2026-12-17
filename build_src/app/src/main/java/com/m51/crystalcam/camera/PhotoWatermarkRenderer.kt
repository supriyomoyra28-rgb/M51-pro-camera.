package com.m51.crystalcam.camera

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Stamps an ultra-minimalist Leica LUX / Xiaomi 14 Ultra-style white gallery frame
 * at the bottom of saved photos with device signature, exact EXIF telemetry,
 * and active 3D LUT / XML Profile label.
 */
object PhotoWatermarkRenderer {

    fun applyLeicaGalleryFrame(
        source: Bitmap,
        exif: ExifMetadata,
        activeLookLabel: String
    ): Bitmap {
        val w = source.width
        val h = source.height
        val barHeight = (minOf(w, h) * 0.115f).roundToInt().coerceIn(110, 420)
        val out = Bitmap.createBitmap(w, h + barHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)

        // Draw original photo cleanly at top
        canvas.drawBitmap(source, 0f, 0f, null)

        // Crisp gallery white matte bar
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        canvas.drawRect(0f, h.toFloat(), w.toFloat(), (h + barHeight).toFloat(), bgPaint)

        // Subtle top hairline separator
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(230, 232, 236)
            strokeWidth = (barHeight * 0.012f).coerceAtLeast(1.5f)
        }
        canvas.drawLine(0f, h.toFloat(), w.toFloat(), h.toFloat(), linePaint)

        val padX = (w * 0.042f).coerceAtLeast(28f)
        val centerY = h + barHeight * 0.50f

        val titleSize = (barHeight * 0.23f).coerceIn(22f, 84f)
        val subSize = (barHeight * 0.145f).coerceIn(15f, 52f)

        val brandBold = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(18, 20, 24)
            textSize = titleSize
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            letterSpacing = 0.06f
        }
        val brandAccent = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(214, 152, 0) // Brushed Leica/Sony gold accent
            textSize = titleSize
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            letterSpacing = 0.05f
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(112, 118, 128)
            textSize = subSize
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            letterSpacing = 0.04f
        }

        // Left side: SAMSUNG M51 · CRYSTALCLEAR PRO + active LUT/XML profile
        val topBaseline = centerY - barHeight * 0.06f
        val botBaseline = centerY + barHeight * 0.25f

        val leftMain = "SAMSUNG M51"
        val dotSep = "  ·  "
        val leftPro = "CRYSTALCLEAR PRO"
        canvas.drawText(leftMain, padX, topBaseline, brandBold)
        val w1 = brandBold.measureText(leftMain)
        canvas.drawText(dotSep, padX + w1, topBaseline, brandAccent)
        val w2 = brandAccent.measureText(dotSep)
        canvas.drawText(leftPro, padX + w1 + w2, topBaseline, brandBold)

        val safeLook = activeLookLabel.ifBlank { "M51 Ultra Hybrid" }
        canvas.drawText(safeLook, padX, botBaseline, subPaint)

        // Right side: Live EXIF telemetry (e.g. 26mm  f/1.8  1/100s  ISO 100) + timestamp
        val eqFocalMm = estimate35mmEquiv(exif.focalLengthMm)
        val apertureStr = String.format(Locale.US, "f/%.1f", exif.aperture)
        val shutterStr = CameraFormatters.formatShutter(exif.exposureTimeNs ?: 16_666_666L)
        val isoStr = "ISO ${exif.iso ?: 100}"
        val exifLine = "${eqFocalMm}mm   $apertureStr   $shutterStr   $isoStr"
        val dateLine = SimpleDateFormat("yyyy.MM.dd  HH:mm", Locale.US).format(Date())

        val rightTelemetryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(24, 28, 34)
            textSize = (titleSize * 0.86f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textAlign = Paint.Align.RIGHT
        }
        val rightDatePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(122, 128, 138)
            textSize = subSize
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
            textAlign = Paint.Align.RIGHT
        }

        val rightX = w - padX
        canvas.drawText(exifLine, rightX, topBaseline, rightTelemetryPaint)
        canvas.drawText(dateLine, rightX, botBaseline, rightDatePaint)

        // Vertical hairline divider to the left of EXIF block
        val exifWidth = rightTelemetryPaint.measureText(exifLine)
        val divX = (rightX - exifWidth - padX * 0.55f).coerceAtLeast(w * 0.50f)
        val redDotRadius = (barHeight * 0.055f).coerceIn(5f, 16f)
        val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(212, 216, 222)
            strokeWidth = (barHeight * 0.014f).coerceAtLeast(2f)
        }
        canvas.drawLine(divX, h + barHeight * 0.24f, divX, h + barHeight * 0.76f, dividerPaint)

        // Iconic subtle gold-red Leica/Alpha optical dot beside divider
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(218, 41, 28)
            style = Paint.Style.FILL
        }
        canvas.drawCircle(divX - padX * 0.36f, centerY, redDotRadius, dotPaint)

        return out
    }

    private fun estimate35mmEquiv(physicalMm: Float): Int {
        // Galaxy M51 main IMX682 (~5.4mm -> 26mm equiv), UW (~1.8mm -> 13mm equiv), Macro (~2.2mm -> 24mm)
        return when {
            physicalMm <= 2.1f -> 13
            physicalMm <= 3.2f -> 24
            physicalMm >= 7.0f -> 52
            else -> 26
        }
    }
}
