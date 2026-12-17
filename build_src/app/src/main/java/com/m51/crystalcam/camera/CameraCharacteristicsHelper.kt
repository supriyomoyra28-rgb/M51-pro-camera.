package com.m51.crystalcam.camera

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Build
import android.util.Range
import android.util.Size
import kotlin.math.abs

data class DiscoveredCameras(
    val rearLenses: List<CameraHardwareProfile>,
    val frontLens: CameraHardwareProfile?
)

object CameraCharacteristicsHelper {

    fun discoverAllLenses(cameraManager: CameraManager): DiscoveredCameras {
        val candidateIds = LinkedHashSet<String>()
        candidateIds.addAll(cameraManager.cameraIdList)
        // Probe Samsung auxiliary & physical rear lens IDs (0=Main 64MP, 1=Front 32MP, 2=UW 12MP, 3/4/5=Macro)
        val initialIds = candidateIds.toList()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            initialIds.forEach { id ->
                runCatching {
                    val chars = cameraManager.getCameraCharacteristics(id)
                    candidateIds.addAll(chars.physicalCameraIds)
                }
            }
        }
        listOf("0", "1", "2", "3", "4", "5").forEach { id ->
            runCatching {
                cameraManager.getCameraCharacteristics(id)
                candidateIds.add(id)
            }
        }

        val rearRaw = mutableListOf<CameraHardwareProfile>()
        var front: CameraHardwareProfile? = null

        for (id in candidateIds) {
            val profile = runCatching { buildProfile(cameraManager, id) }.getOrNull() ?: continue
            if (profile.isFront) {
                if (front == null) front = profile.copy(label = "32MP Front")
            } else {
                rearRaw.add(profile)
            }
        }

        // Deduplicate & label Galaxy M51 rear cameras cleanly: 0.5x UW, 1x 64MP, Macro
        val labeledRear = mutableListOf<CameraHardwareProfile>()
        val mainLens = rearRaw.firstOrNull { it.cameraId == "0" }
            ?: rearRaw.maxByOrNull { it.full64MpJpegSize.width.toLong() * it.full64MpJpegSize.height.toLong() }

        val others = rearRaw.filter { it.cameraId != mainLens?.cameraId }
        val uwLens = others.minByOrNull { it.focalLengthMm }?.takeIf {
            mainLens == null || it.focalLengthMm < mainLens.focalLengthMm * 0.85f || it.cameraId == "2"
        }
        val macroLens = others.firstOrNull { it.cameraId != uwLens?.cameraId }

        uwLens?.let { labeledRear.add(it.copy(label = "0.5x UW")) }
        mainLens?.let { labeledRear.add(it.copy(label = if (it.hasTrue64Mp) "1x 64MP" else "1x Main")) }
        macroLens?.let { labeledRear.add(it.copy(label = "Macro")) }

        return DiscoveredCameras(
            rearLenses = labeledRear,
            frontLens = front
        )
    }

    private fun buildProfile(cameraManager: CameraManager, cameraId: String): CameraHardwareProfile? {
        val chars = cameraManager.getCameraCharacteristics(cameraId)
        val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: return null
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null

        val jpegSizes = (map.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty() +
            map.getHighResolutionOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()).distinct()
        val yuvSizes = (map.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty() +
            map.getHighResolutionOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()).distinct()
        val rawSizes = (map.getOutputSizes(ImageFormat.RAW_SENSOR)?.toList().orEmpty() +
            map.getHighResolutionOutputSizes(ImageFormat.RAW_SENSOR)?.toList().orEmpty()).distinct()
        val previewSizes = map.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()

        val fullSize = jpegSizes.maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: Size(4000, 3000)
        val fullMp = (fullSize.width.toLong() * fullSize.height.toLong()) / 1_000_000.0
        val isFrontFacing = facing == CameraCharacteristics.LENS_FACING_FRONT
        val hasTrue64Mp = !isFrontFacing && fullMp >= 48.0
        val hasTrue32MpFront = isFrontFacing && fullMp >= 24.0

        val target16Mp = if (isFrontFacing) 8_000_000L else 16_000_000L
        val fourByThreeJpegs = jpegSizes.filter {
            isFourByThree(it) && (it.width.toLong() * it.height.toLong()) <= 20_000_000L
        }
        val binnedSize = fourByThreeJpegs.minByOrNull {
            abs((it.width.toLong() * it.height.toLong()) - target16Mp)
        } ?: jpegSizes.filter { (it.width.toLong() * it.height.toLong()) <= 20_000_000L }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: fullSize

        // Clean 12.2MP (4032x3024 / 4000x3000) hardware JPEG stream for ultra-fast, zero-tint Portrait bokeh
        val target12Mp = 12_200_000L
        val portraitSize = fourByThreeJpegs
            .filter { it.width <= 4096 && it.height <= 3072 }
            .minByOrNull { abs((it.width.toLong() * it.height.toLong()) - target12Mp) }
            ?: binnedSize

        // Allow full 16.0MP (4624x3468) 4:3 sensor YUV readout for GCam Sabre Super-Res Zoom & Night
        val yuvBurstSize = yuvSizes
            .filter { isFourByThree(it) && it.width <= 4032 && it.height <= 3024 }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: yuvSizes.filter { it.width <= 3264 }
                .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: Size(1920, 1440)

        val previewSize = previewSizes
            .filter { isFourByThree(it) && it.width <= 1920 && it.height <= 1440 }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: previewSizes.filter { it.width <= 1920 }
                .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: Size(1440, 1080)

        val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val supportsRaw = capabilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW) &&
            rawSizes.isNotEmpty()
        val rawSize = if (supportsRaw) rawSizes.maxByOrNull { it.width.toLong() * it.height.toLong() } else null

        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(50, 3200)
        val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(100_000L, 1_000_000_000L)
        val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 10.0f
        val aeRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(-20, 20)
        val aeStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0.1f
        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            ?: Rect(0, 0, fullSize.width, fullSize.height)
        val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val maxAf = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 1
        val maxAe = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 1
        val rawFocal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 5.23f
        val physSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        // Store focal length normalized cleanly using physical sensor size when available
        val focal = if (physSize != null && physSize.width > 0.5f) {
            rawFocal * (7.2f / physSize.width).coerceIn(0.4f, 2.5f)
        } else {
            rawFocal
        }
        val aperture = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 1.8f

        return CameraHardwareProfile(
            cameraId = cameraId,
            label = if (isFrontFacing) (if (hasTrue32MpFront) "Front 32MP" else "Front") else "Lens $cameraId",
            isFront = facing == CameraCharacteristics.LENS_FACING_FRONT,
            sensorOrientation = orientation,
            activeArraySize = activeArray,
            previewSize = previewSize,
            binnedJpegSize = binnedSize,
            portraitJpegSize = portraitSize,
            full64MpJpegSize = fullSize,
            hasTrue64Mp = hasTrue64Mp,
            hasTrue32MpFront = hasTrue32MpFront,
            yuvBurstSize = yuvBurstSize,
            rawSize = rawSize,
            supportsRaw = supportsRaw,
            isoRange = isoRange,
            exposureTimeRangeNs = expRange,
            minFocusDistance = minFocus,
            aeCompRange = aeRange,
            aeCompStep = aeStep,
            maxAfRegions = maxAf,
            maxAeRegions = maxAe,
            focalLengthMm = focal,
            aperture = aperture
        )
    }

    private fun isFourByThree(size: Size): Boolean {
        if (size.height == 0) return false
        return abs((size.width.toFloat() / size.height.toFloat()) - (4f / 3f)) < 0.08f
    }
}
