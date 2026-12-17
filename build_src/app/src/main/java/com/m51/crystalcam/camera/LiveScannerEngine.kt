package com.m51.crystalcam.camera

import android.media.Image
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.atomic.AtomicBoolean

enum class LiveScanType {
    QR_URL,
    QR_WIFI,
    QR_TEXT,
    DOCUMENT
}

data class LiveScanResult(
    val type: LiveScanType,
    val label: String,
    val payload: String,
    val detectedAtMs: Long = System.currentTimeMillis()
)

/**
 * Lightweight, throttled QR Code & Document Contour Scanner for PHOTO mode.
 * Runs off the camera callback thread using ML Kit Barcode Scanning on NV21 frames
 * + fast bright-sheet contrast heuristic for document detection, never blocking preview.
 */
object LiveScannerEngine {

    private val scanner by lazy { BarcodeScanning.getClient() }
    private val busy = AtomicBoolean(false)
    @Volatile private var lastScanMs = 0L

    fun analyzePreviewFrameAsync(
        image: Image,
        rotationDegrees: Int,
        onResult: (LiveScanResult?) -> Unit
    ) {
        val now = System.currentTimeMillis()
        if (now - lastScanMs < 480L) return
        if (!busy.compareAndSet(false, true)) return
        lastScanMs = now

        val w = image.width
        val h = image.height
        val nv21 = extractNv21Copy(image)
        if (nv21 == null) {
            busy.set(false)
            return
        }

        // Fast document sheet heuristic on Y plane (bright central rectangle framed by darker border)
        val docDetected = detectDocumentHeuristic(nv21, w, h)

        val inputImage = InputImage.fromByteArray(
            nv21, w, h, rotationDegrees, InputImage.IMAGE_FORMAT_NV21
        )
        scanner.process(inputImage)
            .addOnSuccessListener { barcodes ->
                val best = barcodes.firstOrNull { !it.rawValue.isNullOrBlank() }
                if (best != null) {
                    val raw = best.rawValue.orEmpty()
                    val result = when (best.valueType) {
                        Barcode.TYPE_URL -> LiveScanResult(
                            type = LiveScanType.QR_URL,
                            label = raw.removePrefix("https://").removePrefix("http://").take(28),
                            payload = raw
                        )
                        Barcode.TYPE_WIFI -> LiveScanResult(
                            type = LiveScanType.QR_WIFI,
                            label = "Wi-Fi: ${best.wifi?.ssid ?: "Network"}",
                            payload = best.wifi?.password ?: raw
                        )
                        else -> LiveScanResult(
                            type = LiveScanType.QR_TEXT,
                            label = "QR: ${raw.take(26)}",
                            payload = raw
                        )
                    }
                    onResult(result)
                } else if (docDetected) {
                    onResult(
                        LiveScanResult(
                            type = LiveScanType.DOCUMENT,
                            label = "Scan Document",
                            payload = "DOC_CAPTURE"
                        )
                    )
                } else {
                    onResult(null)
                }
            }
            .addOnFailureListener {
                onResult(if (docDetected) LiveScanResult(LiveScanType.DOCUMENT, "Scan Document", "DOC_CAPTURE") else null)
            }
            .addOnCompleteListener {
                busy.set(false)
            }
    }

    private fun extractNv21Copy(image: Image): ByteArray? {
        return runCatching {
            val w = image.width
            val h = image.height
            val yPlane = image.planes[0]
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]
            val nv21 = ByteArray(w * h * 3 / 2)

            val yBuf = yPlane.buffer.duplicate()
            val yRowStride = yPlane.rowStride
            var dst = 0
            for (row in 0 until h) {
                yBuf.position(row * yRowStride)
                yBuf.get(nv21, dst, w)
                dst += w
            }

            val vBuf = vPlane.buffer.duplicate()
            val uBuf = uPlane.buffer.duplicate()
            val uvRowStride = vPlane.rowStride
            val uvPixelStride = vPlane.pixelStride
            val uvH = h / 2
            val uvW = w / 2
            for (row in 0 until uvH) {
                val rOff = row * uvRowStride
                for (col in 0 until uvW) {
                    val idx = rOff + col * uvPixelStride
                    nv21[dst++] = vBuf.get(idx)
                    nv21[dst++] = uBuf.get(idx)
                }
            }
            nv21
        }.getOrNull()
    }

    /**
     * Detects a bright rectangular paper/document filling the center region against a darker desk border.
     */
    private fun detectDocumentHeuristic(nv21: ByteArray, w: Int, h: Int): Boolean {
        if (w < 64 || h < 64) return false
        var centerSum = 0L
        var centerCount = 0
        var borderSum = 0L
        var borderCount = 0

        val step = 6
        var y = 0
        while (y < h) {
            val row = y * w
            val inCenterY = y in (h / 5)..(h * 4 / 5)
            var x = 0
            while (x < w) {
                val luma = nv21[row + x].toInt() and 0xFF
                val inCenterX = x in (w / 5)..(w * 4 / 5)
                if (inCenterX && inCenterY) {
                    centerSum += luma
                    centerCount++
                } else if (x < w / 10 || x > w * 9 / 10 || y < h / 10 || y > h * 9 / 10) {
                    borderSum += luma
                    borderCount++
                }
                x += step
            }
            y += step
        }
        if (centerCount == 0 || borderCount == 0) return false
        val cAvg = centerSum / centerCount
        val bAvg = borderSum / borderCount
        return cAvg > 178 && (cAvg - bAvg) > 58
    }
}
