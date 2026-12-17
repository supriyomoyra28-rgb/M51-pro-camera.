package com.m51.crystalcam.config

import android.content.ContentValues
import android.content.Context
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.TonemapCurve
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Xml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

data class GcamXmlProfile(
    val profileName: String = "M51 Ultra Hybrid",
    val edgeMode: Int = CaptureRequest.EDGE_MODE_OFF,
    val noiseReductionMode: Int = CaptureRequest.NOISE_REDUCTION_MODE_OFF,
    val hotPixelMode: Int = CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY,
    val tonemapEnabled: Boolean = false,
    val tonemapRed: List<Float> = DEFAULT_CURVE,
    val tonemapGreen: List<Float> = DEFAULT_CURVE,
    val tonemapBlue: List<Float> = DEFAULT_CURVE,
    val awbGainsEnabled: Boolean = false,
    val awbGainR: Float = 1.85f,
    val awbGainGe: Float = 1.0f,
    val awbGainGo: Float = 1.0f,
    val awbGainB: Float = 1.65f,
    val jpegQuality: Int = 100,
    val rawEnabled: Boolean = false,
    // v3.2 Snapdragon 730G + Sony IMX682 Computational Tuning Knobs
    val sharpness: Float = 1.35f,
    val lumaDenoise: Float = 0.85f,
    val chromaDenoise: Float = 1.15f,
    val superResFrames: Int = 8,
    val evBiasSteps: Int = 0,
    val isoBiasMultiplier: Float = 1.0f,
    val prefer64Mp: Boolean = false,
    val skinSmoothing: Float = 0.0f,
    val highlightProtection: Float = 0.25f
) {
    fun toTonemapCurve(): TonemapCurve? {
        if (!tonemapEnabled || tonemapRed.size < 4 || tonemapGreen.size < 4 || tonemapBlue.size < 4) {
            return null
        }
        return TonemapCurve(
            tonemapRed.toFloatArray(),
            tonemapGreen.toFloatArray(),
            tonemapBlue.toFloatArray()
        )
    }

    fun toRggbGains(): RggbChannelVector? {
        if (!awbGainsEnabled) return null
        return RggbChannelVector(
            awbGainR.coerceIn(0.8f, 3.4f),
            awbGainGe.coerceIn(0.8f, 2.0f),
            awbGainGo.coerceIn(0.8f, 2.0f),
            awbGainB.coerceIn(0.8f, 3.4f)
        )
    }

    companion object {
        val DEFAULT_CURVE = listOf(
            0.00f, 0.00f, 0.03f, 0.19f, 0.08f, 0.32f, 0.18f, 0.46f,
            0.35f, 0.62f, 0.55f, 0.76f, 0.78f, 0.89f, 1.00f, 1.00f
        )

        val PRESET_M51_CRYSTAL: GcamXmlProfile
            get() = BuiltInXmlProfiles.M51_ULTRA_HYBRID
    }
}

object XmlConfigManager {

    private const val RELATIVE_CONFIG_DIR = "Documents/M51ProCam/Configs"
    private const val DEFAULT_FILENAME = "m51_config.xml"

    /**
     * Loads the 6 built-in Snapdragon 730G + IMX682 profiles followed by any
     * user-imported XML profiles persisted in filesDir/imported_xmls.
     */
    suspend fun loadAllProfiles(context: Context): List<GcamXmlProfile> = withContext(Dispatchers.IO) {
        val profiles = BuiltInXmlProfiles.ALL_PROFILES.toMutableList()
        val savedDir = File(context.filesDir, "imported_xmls")
        savedDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".xml", ignoreCase = true) }
            ?.sortedBy { it.lastModified() }
            ?.forEach { file ->
                runCatching {
                    FileInputStream(file).use { stream ->
                        val parsed = parse(stream)
                        val existingIdx = profiles.indexOfFirst {
                            it.profileName.equals(parsed.profileName, ignoreCase = true)
                        }
                        if (existingIdx >= 0) {
                            profiles[existingIdx] = parsed
                        } else {
                            profiles += parsed
                        }
                    }
                }
            }
        profiles
    }

    suspend fun saveProfileToDocuments(
        context: Context,
        profile: GcamXmlProfile,
        fileName: String = DEFAULT_FILENAME
    ): String? = withContext(Dispatchers.IO) {
        runCatching {
            val safeFileName = profile.profileName
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .ifBlank { fileName.removeSuffix(".xml") } + ".xml"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, safeFileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/xml")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_CONFIG_DIR)
                }
                val uri = resolver.insert(MediaStore.Files.getContentUri("external"), values)
                    ?: return@runCatching null
                resolver.openOutputStream(uri)?.use { out -> serialize(profile, out) }
                "$RELATIVE_CONFIG_DIR/$safeFileName"
            } else {
                @Suppress("DEPRECATION")
                val docs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
                val dir = File(docs, "M51ProCam/Configs").apply { if (!exists()) mkdirs() }
                val file = File(dir, safeFileName)
                FileOutputStream(file).use { out -> serialize(profile, out) }
                file.absolutePath
            }
        }.getOrNull()
    }

    suspend fun loadProfileFromUri(context: Context, uri: Uri): GcamXmlProfile? =
        withContext(Dispatchers.IO) {
            runCatching {
                val destDir = File(context.filesDir, "imported_xmls").apply { if (!exists()) mkdirs() }
                val destFile = File(destDir, "imported_${System.currentTimeMillis()}.xml")
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(destFile).use { output -> input.copyTo(output) }
                } ?: return@runCatching null
                FileInputStream(destFile).use { parse(it) }
            }.getOrNull()
        }

    fun serialize(profile: GcamXmlProfile, out: OutputStream) {
        val xml = Xml.newSerializer()
        xml.setOutput(out, "UTF-8")
        xml.startDocument("UTF-8", true)
        xml.setFeature("http://xmlpull.org/v1/doc/features.html#indent-output", true)

        xml.startTag("", "M51ProCamConfig")
        xml.attribute("", "version", "3.2")
        xml.attribute("", "name", profile.profileName)

        writeTextTag(xml, "EdgeMode", profile.edgeMode.toString())
        writeTextTag(xml, "NoiseReductionMode", profile.noiseReductionMode.toString())
        writeTextTag(xml, "HotPixelMode", profile.hotPixelMode.toString())
        writeTextTag(xml, "JpegQuality", profile.jpegQuality.coerceIn(90, 100).toString())
        writeTextTag(xml, "RawEnabled", profile.rawEnabled.toString())
        writeTextTag(xml, "Sharpness", profile.sharpness.toString())
        writeTextTag(xml, "LumaDenoise", profile.lumaDenoise.toString())
        writeTextTag(xml, "ChromaDenoise", profile.chromaDenoise.toString())
        writeTextTag(xml, "SuperResFrames", profile.superResFrames.toString())
        writeTextTag(xml, "EvBiasSteps", profile.evBiasSteps.toString())
        writeTextTag(xml, "IsoBiasMultiplier", profile.isoBiasMultiplier.toString())
        writeTextTag(xml, "Prefer64Mp", profile.prefer64Mp.toString())
        writeTextTag(xml, "SkinSmoothing", profile.skinSmoothing.toString())
        writeTextTag(xml, "HighlightProtection", profile.highlightProtection.toString())

        xml.startTag("", "Tonemap")
        xml.attribute("", "enabled", profile.tonemapEnabled.toString())
        writeTextTag(xml, "Red", profile.tonemapRed.joinToString(","))
        writeTextTag(xml, "Green", profile.tonemapGreen.joinToString(","))
        writeTextTag(xml, "Blue", profile.tonemapBlue.joinToString(","))
        xml.endTag("", "Tonemap")

        xml.startTag("", "AwbGains")
        xml.attribute("", "enabled", profile.awbGainsEnabled.toString())
        xml.attribute("", "r", profile.awbGainR.toString())
        xml.attribute("", "ge", profile.awbGainGe.toString())
        xml.attribute("", "go", profile.awbGainGo.toString())
        xml.attribute("", "b", profile.awbGainB.toString())
        xml.endTag("", "AwbGains")

        xml.endTag("", "M51ProCamConfig")
        xml.endDocument()
        xml.flush()
    }

    fun parse(input: InputStream): GcamXmlProfile {
        val parser = Xml.newPullParser()
        parser.setInput(input, "UTF-8")

        var name = "Imported XML"
        var edgeMode = CaptureRequest.EDGE_MODE_OFF
        var nrMode = CaptureRequest.NOISE_REDUCTION_MODE_OFF
        var hotPixelMode = CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY
        var jpegQuality = 100
        var rawEnabled = false
        var sharpness = 1.35f
        var lumaDenoise = 0.85f
        var chromaDenoise = 1.15f
        var superResFrames = 8
        var evBiasSteps = 0
        var isoBiasMultiplier = 1.0f
        var prefer64Mp = false
        var skinSmoothing = 0.0f
        var highlightProtection = 0.25f
        var tonemapEnabled = false
        var tmR = GcamXmlProfile.DEFAULT_CURVE
        var tmG = GcamXmlProfile.DEFAULT_CURVE
        var tmB = GcamXmlProfile.DEFAULT_CURVE
        var awbEnabled = false
        var r = 1.85f
        var ge = 1.0f
        var go = 1.0f
        var b = 1.65f

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "M51ProCamConfig" -> parser.getAttributeValue("", "name")?.let { if (it.isNotBlank()) name = it }
                    "EdgeMode" -> edgeMode = parser.nextText().trim().toIntOrNull() ?: edgeMode
                    "NoiseReductionMode" -> nrMode = parser.nextText().trim().toIntOrNull() ?: nrMode
                    "HotPixelMode" -> hotPixelMode = parser.nextText().trim().toIntOrNull() ?: hotPixelMode
                    "JpegQuality" -> jpegQuality = (parser.nextText().trim().toIntOrNull() ?: 100).coerceIn(90, 100)
                    "RawEnabled" -> rawEnabled = parser.nextText().trim().toBoolean()
                    "Sharpness" -> sharpness = (parser.nextText().trim().toFloatOrNull() ?: sharpness).coerceIn(0.5f, 2.2f)
                    "LumaDenoise" -> lumaDenoise = (parser.nextText().trim().toFloatOrNull() ?: lumaDenoise).coerceIn(0.2f, 2.0f)
                    "ChromaDenoise" -> chromaDenoise = (parser.nextText().trim().toFloatOrNull() ?: chromaDenoise).coerceIn(0.2f, 2.0f)
                    "SuperResFrames" -> superResFrames = (parser.nextText().trim().toIntOrNull() ?: superResFrames).coerceIn(4, 12)
                    "EvBiasSteps" -> evBiasSteps = (parser.nextText().trim().toIntOrNull() ?: evBiasSteps).coerceIn(-4, 4)
                    "IsoBiasMultiplier" -> isoBiasMultiplier = (parser.nextText().trim().toFloatOrNull() ?: isoBiasMultiplier).coerceIn(0.5f, 2.0f)
                    "Prefer64Mp" -> prefer64Mp = parser.nextText().trim().toBoolean()
                    "SkinSmoothing" -> skinSmoothing = (parser.nextText().trim().toFloatOrNull() ?: skinSmoothing).coerceIn(0f, 1f)
                    "HighlightProtection" -> highlightProtection = (parser.nextText().trim().toFloatOrNull() ?: highlightProtection).coerceIn(0f, 1f)
                    "Tonemap" -> tonemapEnabled = parser.getAttributeValue("", "enabled")?.toBoolean() ?: false
                    "Red" -> tmR = parseFloatCsv(parser.nextText(), tmR)
                    "Green" -> tmG = parseFloatCsv(parser.nextText(), tmG)
                    "Blue" -> tmB = parseFloatCsv(parser.nextText(), tmB)
                    "AwbGains" -> {
                        awbEnabled = parser.getAttributeValue("", "enabled")?.toBoolean() ?: false
                        r = parser.getAttributeValue("", "r")?.toFloatOrNull() ?: 1.85f
                        ge = parser.getAttributeValue("", "ge")?.toFloatOrNull() ?: 1.0f
                        go = parser.getAttributeValue("", "go")?.toFloatOrNull() ?: 1.0f
                        b = parser.getAttributeValue("", "b")?.toFloatOrNull() ?: 1.65f
                    }
                }
            }
            event = parser.next()
        }

        return GcamXmlProfile(
            profileName = name,
            edgeMode = edgeMode,
            noiseReductionMode = nrMode,
            hotPixelMode = hotPixelMode,
            tonemapEnabled = tonemapEnabled,
            tonemapRed = tmR,
            tonemapGreen = tmG,
            tonemapBlue = tmB,
            awbGainsEnabled = awbEnabled,
            awbGainR = r,
            awbGainGe = ge,
            awbGainGo = go,
            awbGainB = b,
            jpegQuality = jpegQuality,
            rawEnabled = rawEnabled,
            sharpness = sharpness,
            lumaDenoise = lumaDenoise,
            chromaDenoise = chromaDenoise,
            superResFrames = superResFrames,
            evBiasSteps = evBiasSteps,
            isoBiasMultiplier = isoBiasMultiplier,
            prefer64Mp = prefer64Mp,
            skinSmoothing = skinSmoothing,
            highlightProtection = highlightProtection
        )
    }

    private fun parseFloatCsv(raw: String, fallback: List<Float>): List<Float> {
        val list = raw.split(",").mapNotNull { it.trim().toFloatOrNull() }
        return if (list.size >= 4 && list.size % 2 == 0) list else fallback
    }

    private fun writeTextTag(xml: org.xmlpull.v1.XmlSerializer, tag: String, value: String) {
        xml.startTag("", tag)
        xml.text(value)
        xml.endTag("", tag)
    }
}
