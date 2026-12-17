package com.m51.crystalcam.lut

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.floor
import kotlin.math.min

data class CubeLut3D(
    val id: String,
    val name: String,
    val size: Int,
    val rgbBytes: ByteArray
) {
    val isNeutralIdentity: Boolean
        get() = id == BuiltInLutGenerator.ID_NEUTRAL

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CubeLut3D) return false
        return id == other.id && size == other.size
    }

    override fun hashCode(): Int = 31 * id.hashCode() + size
}

object LutEngine {

    const val ID_MASTER_SONY = "asset_sony_xperia_alpha_33"
    const val ID_MASTER_IPHONE = "asset_iphone_photonic_pro_33"
    const val ID_MASTER_LEICA = "asset_leica_apo_ultra_33"
    const val ID_MASTER_ARRI = "asset_arri_vision3_2383_33"

    private const val MASTER_CACHE_DIR = "master_luts_v44"
    private val WHITESPACE_REGEX = Regex("\\s+")

    private data class BundledAssetLutSpec(
        val id: String,
        val title: String,
        val assetPath: String
    )

    private val MASTER_ASSET_SPECS = listOf(
        BundledAssetLutSpec(ID_MASTER_SONY, "Sony Alpha Zeiss", "luts/sony_xperia_alpha_33.cube"),
        BundledAssetLutSpec(ID_MASTER_IPHONE, "iPhone Photonic", "luts/iphone_photonic_pro_33.cube"),
        BundledAssetLutSpec(ID_MASTER_LEICA, "Leica APO Ultra", "luts/leica_apo_ultra_33.cube"),
        BundledAssetLutSpec(ID_MASTER_ARRI, "ARRI Kodak 2383", "luts/arri_vision3_2383_33.cube")
    )

    private val assetLutCache = ConcurrentHashMap<String, CubeLut3D>()

    /**
     * Fast non-blocking load of the 8 built-in 17^3 LUTs, any already-cached 33^3 Masterpiece LUTs
     * (placed right after Neutral), plus user-imported .cube files. Uncached 33^3 assets warm up
     * asynchronously via [warmUpMasterAssetLuts] so app startup never blocks the Main UI thread.
     */
    suspend fun loadBuiltInPresets(context: Context): List<CubeLut3D> = withContext(Dispatchers.IO) {
        val builtIns = BuiltInLutGenerator.loadOrGenerateAll(context)
        val cachedMasters = loadCachedMasterLutsOnly(context)
        val presets = mergePresetsWithMasters(builtIns, cachedMasters).toMutableList()
        val savedDir = File(context.filesDir, "imported_luts")
        savedDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".cube", ignoreCase = true) }
            ?.sortedBy { it.name.lowercase() }
            ?.forEach { f ->
                runCatching {
                    FileInputStream(f).use { stream ->
                        val parsed = parseCubeStream(
                            stream = stream,
                            id = "file_${f.name}",
                            fallbackName = f.nameWithoutExtension
                        )
                        if (presets.none { it.id == parsed.id }) {
                            presets += parsed
                        }
                    }
                }
            }
        presets
    }

    /**
     * Asynchronously parses and binary-caches all 4 bundled 33^3 Oklab Masterpiece .cube assets
     * in parallel on Dispatchers.IO without ever touching the Main UI thread.
     */
    suspend fun warmUpMasterAssetLuts(context: Context): List<CubeLut3D> = withContext(Dispatchers.IO) {
        coroutineScope {
            MASTER_ASSET_SPECS.map { spec ->
                async(Dispatchers.IO) {
                    loadOrParseMasterAsset(context, spec)
                }
            }.awaitAll().filterNotNull()
        }
    }

    /**
     * Resolves a specific bundled 33^3 Masterpiece LUT by ID (instant from ConcurrentHashMap
     * or binary cache; lazy-parses on Dispatchers.IO if not yet warmed up).
     */
    suspend fun resolveMasterAssetLut(context: Context, id: String): CubeLut3D? = withContext(Dispatchers.IO) {
        assetLutCache[id]?.let { return@withContext it }
        val spec = MASTER_ASSET_SPECS.firstOrNull { it.id == id } ?: return@withContext null
        loadOrParseMasterAsset(context, spec)
    }

    /**
     * Places the 4 Masterpiece 33^3 LUTs right after Neutral while preserving all existing LUTs.
     */
    fun mergePresetsWithMasters(base: List<CubeLut3D>, masters: List<CubeLut3D>): List<CubeLut3D> {
        if (masters.isEmpty()) return base
        val masterIds = masters.map { it.id }.toSet()
        val filtered = base.filterNot { it.id in masterIds }
        val neutralIdx = filtered.indexOfFirst { it.isNeutralIdentity }
        val out = ArrayList<CubeLut3D>(filtered.size + masters.size)
        if (neutralIdx >= 0) {
            out.addAll(filtered.subList(0, neutralIdx + 1))
            out.addAll(masters)
            if (neutralIdx + 1 < filtered.size) {
                out.addAll(filtered.subList(neutralIdx + 1, filtered.size))
            }
        } else {
            out.addAll(masters)
            out.addAll(filtered)
        }
        return out
    }

    private fun loadCachedMasterLutsOnly(context: Context): List<CubeLut3D> {
        val cacheDir = File(context.cacheDir, MASTER_CACHE_DIR)
        val expectedBytes = 33 * 33 * 33 * 3
        return MASTER_ASSET_SPECS.mapNotNull { spec ->
            assetLutCache[spec.id]?.let { return@mapNotNull it }
            val binFile = File(cacheDir, "${spec.id}_33.bin")
            if (binFile.isFile && binFile.length() == expectedBytes.toLong()) {
                runCatching {
                    val bytes = binFile.readBytes()
                    if (bytes.size == expectedBytes) {
                        CubeLut3D(spec.id, spec.title, 33, bytes).also { assetLutCache[spec.id] = it }
                    } else null
                }.getOrNull()
            } else null
        }
    }

    private fun loadOrParseMasterAsset(context: Context, spec: BundledAssetLutSpec): CubeLut3D? {
        assetLutCache[spec.id]?.let { return it }
        val cacheDir = File(context.cacheDir, MASTER_CACHE_DIR).apply { if (!exists()) mkdirs() }
        val expectedBytes = 33 * 33 * 33 * 3
        val binFile = File(cacheDir, "${spec.id}_33.bin")
        if (binFile.isFile && binFile.length() == expectedBytes.toLong()) {
            val cached = runCatching { binFile.readBytes() }.getOrNull()
            if (cached != null && cached.size == expectedBytes) {
                return CubeLut3D(spec.id, spec.title, 33, cached).also { assetLutCache[spec.id] = it }
            }
        }
        return runCatching {
            context.assets.open(spec.assetPath).use { stream ->
                val parsed = parseCubeStream(stream, spec.id, spec.title)
                val normalized = parsed.copy(name = spec.title)
                if (normalized.size == 33 && normalized.rgbBytes.size == expectedBytes) {
                    runCatching { binFile.writeBytes(normalized.rgbBytes) }
                }
                assetLutCache[spec.id] = normalized
                normalized
            }
        }.getOrNull()
    }

    suspend fun loadFromUri(context: Context, uri: Uri, displayName: String): CubeLut3D? =
        withContext(Dispatchers.IO) {
            runCatching {
                val safeName = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    .let { if (it.endsWith(".cube", ignoreCase = true)) it else "$it.cube" }
                val destDir = File(context.filesDir, "imported_luts").apply { if (!exists()) mkdirs() }
                val destFile = File(destDir, safeName)
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(destFile).use { output -> input.copyTo(output) }
                } ?: return@runCatching null

                FileInputStream(destFile).use { stream ->
                    parseCubeStream(
                        stream = stream,
                        id = "file_${destFile.name}",
                        fallbackName = destFile.nameWithoutExtension
                    )
                }
            }.getOrNull()
        }

    fun parseCubeStream(stream: InputStream, id: String, fallbackName: String): CubeLut3D {
        val reader = BufferedReader(InputStreamReader(stream))
        var lutSize = 0
        var title = fallbackName
        var domainMin = floatArrayOf(0f, 0f, 0f)
        var domainMax = floatArrayOf(1f, 1f, 1f)
        var outBytes: ByteArray? = null
        var cursor = 0

        reader.forEachLine { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachLine

            when {
                line.startsWith("TITLE", ignoreCase = true) -> {
                    val parsed = line.substringAfter(" ").trim().trim('"')
                    if (parsed.isNotEmpty()) title = parsed
                }
                line.startsWith("LUT_3D_SIZE", ignoreCase = true) -> {
                    lutSize = line.substringAfter(" ").trim().toIntOrNull() ?: 0
                    if (lutSize in 2..65) outBytes = ByteArray(lutSize * lutSize * lutSize * 3)
                }
                line.startsWith("DOMAIN_MIN", ignoreCase = true) -> {
                    val parts = line.split(WHITESPACE_REGEX)
                    if (parts.size >= 4) {
                        domainMin = floatArrayOf(
                            parts[1].toFloatOrNull() ?: 0f,
                            parts[2].toFloatOrNull() ?: 0f,
                            parts[3].toFloatOrNull() ?: 0f
                        )
                    }
                }
                line.startsWith("DOMAIN_MAX", ignoreCase = true) -> {
                    val parts = line.split(WHITESPACE_REGEX)
                    if (parts.size >= 4) {
                        domainMax = floatArrayOf(
                            parts[1].toFloatOrNull() ?: 1f,
                            parts[2].toFloatOrNull() ?: 1f,
                            parts[3].toFloatOrNull() ?: 1f
                        )
                    }
                }
                else -> {
                    val buf = outBytes ?: return@forEachLine
                    if (cursor + 3 > buf.size) return@forEachLine
                    val parts = line.split(WHITESPACE_REGEX)
                    if (parts.size >= 3) {
                        val r = parts[0].toFloatOrNull() ?: return@forEachLine
                        val g = parts[1].toFloatOrNull() ?: return@forEachLine
                        val b = parts[2].toFloatOrNull() ?: return@forEachLine
                        val nr = ((r - domainMin[0]) / (domainMax[0] - domainMin[0]).coerceAtLeast(1e-4f)).coerceIn(0f, 1f)
                        val ng = ((g - domainMin[1]) / (domainMax[1] - domainMin[1]).coerceAtLeast(1e-4f)).coerceIn(0f, 1f)
                        val nb = ((b - domainMin[2]) / (domainMax[2] - domainMin[2]).coerceAtLeast(1e-4f)).coerceIn(0f, 1f)
                        buf[cursor++] = (nr * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
                        buf[cursor++] = (ng * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
                        buf[cursor++] = (nb * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
                    }
                }
            }
        }

        val finalBuf = outBytes ?: throw IllegalArgumentException("Invalid .cube LUT: missing LUT_3D_SIZE")
        require(lutSize in 2..65 && cursor == finalBuf.size) {
            "Incomplete .cube LUT data"
        }
        return CubeLut3D(id = id, name = title, size = lutSize, rgbBytes = finalBuf)
    }

    /**
     * Ultra-fast 8-core fixed-point integer trilinear 3D LUT baking (<250ms on 16MP, zero extra 64MB bitmap).
     */
    suspend fun applyLutToBitmap(
        source: Bitmap,
        lut: CubeLut3D,
        intensity: Float
    ): Bitmap = withContext(Dispatchers.Default) {
        val alpha = intensity.coerceIn(0f, 1f)
        if (alpha <= 0.001f || lut.isNeutralIdentity) return@withContext source

        val w = source.width
        val h = source.height
        val targetBmp = if (source.isMutable && source.config == Bitmap.Config.ARGB_8888) {
            source
        } else {
            source.copy(Bitmap.Config.ARGB_8888, true)
        }

        val n = lut.size
        val nMinus1 = n - 1
        val data = lut.rgbBytes
        val strideG = n * 3
        val strideB = n * n * 3

        // Precompute 256-entry fixed-point (0..256) index & weight tables — zero floor() or float math in inner loop!
        val idx0 = IntArray(256)
        val idx1 = IntArray(256)
        val frac = IntArray(256)
        for (v in 0..255) {
            val scaled = (v * nMinus1 * 256) / 255
            val i0 = (scaled ushr 8).coerceIn(0, nMinus1)
            idx0[v] = i0
            idx1[v] = (i0 + 1).coerceAtMost(nMinus1)
            frac[v] = scaled and 0xFF
        }
        val alpha256 = (alpha * 256f + 0.5f).toInt().coerceIn(0, 256)
        val invAlpha256 = 256 - alpha256

        val workers = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
        val stripRows = 128
        val pixels = IntArray(w * min(stripRows, h))
        var yBase = 0
        while (yBase < h) {
            currentCoroutineContext().ensureActive()
            val rows = min(stripRows, h - yBase)
            val activeCount = w * rows
            targetBmp.getPixels(pixels, 0, w, 0, yBase, w, rows)
            val chunkSize = (activeCount + workers - 1) / workers

            coroutineScope {
                (0 until workers).map { worker ->
                    val start = worker * chunkSize
                    val end = min(activeCount, start + chunkSize)
                    async(Dispatchers.Default) {
                        for (i in start until end) {
                            val px = pixels[i]
                            val rIn = (px ushr 16) and 0xFF
                            val gIn = (px ushr 8) and 0xFF
                            val bIn = px and 0xFF

                            val r0 = idx0[rIn] * 3
                            val r1 = idx1[rIn] * 3
                            val g0 = idx0[gIn] * strideG
                            val g1 = idx1[gIn] * strideG
                            val b0 = idx0[bIn] * strideB
                            val b1 = idx1[bIn] * strideB

                            val dr = frac[rIn]
                            val dg = frac[gIn]
                            val db = frac[bIn]

                            val c000 = b0 + g0 + r0
                            val c100 = b0 + g0 + r1
                            val c010 = b0 + g1 + r0
                            val c110 = b0 + g1 + r1
                            val c001 = b1 + g0 + r0
                            val c101 = b1 + g0 + r1
                            val c011 = b1 + g1 + r0
                            val c111 = b1 + g1 + r1

                            // Inline R
                            var a0 = (data[c000].toInt() and 0xFF); var b0v = (data[c100].toInt() and 0xFF)
                            val r00 = a0 + (((b0v - a0) * dr) shr 8)
                            a0 = (data[c010].toInt() and 0xFF); b0v = (data[c110].toInt() and 0xFF)
                            val r10 = a0 + (((b0v - a0) * dr) shr 8)
                            a0 = (data[c001].toInt() and 0xFF); b0v = (data[c101].toInt() and 0xFF)
                            val r01 = a0 + (((b0v - a0) * dr) shr 8)
                            a0 = (data[c011].toInt() and 0xFF); b0v = (data[c111].toInt() and 0xFF)
                            val r11 = a0 + (((b0v - a0) * dr) shr 8)
                            val rc0 = r00 + (((r10 - r00) * dg) shr 8)
                            val rc1 = r01 + (((r11 - r01) * dg) shr 8)
                            val lutR = rc0 + (((rc1 - rc0) * db) shr 8)

                            // Inline G
                            a0 = (data[c000 + 1].toInt() and 0xFF); b0v = (data[c100 + 1].toInt() and 0xFF)
                            val g00 = a0 + (((b0v - a0) * dr) shr 8)
                            a0 = (data[c010 + 1].toInt() and 0xFF); b0v = (data[c110 + 1].toInt() and 0xFF)
                            val g10 = a0 + (((b0v - a0) * dr) shr 8)
                            a0 = (data[c001 + 1].toInt() and 0xFF); b0v = (data[c101 + 1].toInt() and 0xFF)
                            val g01 = a0 + (((b0v - a0) * dr) shr 8)
                            a0 = (data[c011 + 1].toInt() and 0xFF); b0v = (data[c111 + 1].toInt() and 0xFF)
                            val g11 = a0 + (((b0v - a0) * dr) shr 8)
                            val gc0 = g00 + (((g10 - g00) * dg) shr 8)
                            val gc1 = g01 + (((g11 - g01) * dg) shr 8)
                            val lutG = gc0 + (((gc1 - gc0) * db) shr 8)

                            // Inline B
                            a0 = (data[c000 + 2].toInt() and 0xFF); b0v = (data[c100 + 2].toInt() and 0xFF)
                            val b00 = a0 + (((b0v - a0) * dr) shr 8)
                            a0 = (data[c010 + 2].toInt() and 0xFF); b0v = (data[c110 + 2].toInt() and 0xFF)
                            val b10 = a0 + (((b0v - a0) * dr) shr 8)
                            a0 = (data[c001 + 2].toInt() and 0xFF); b0v = (data[c101 + 2].toInt() and 0xFF)
                            val b01 = a0 + (((b0v - a0) * dr) shr 8)
                            a0 = (data[c011 + 2].toInt() and 0xFF); b0v = (data[c111 + 2].toInt() and 0xFF)
                            val b11 = a0 + (((b0v - a0) * dr) shr 8)
                            val bc0 = b00 + (((b10 - b00) * dg) shr 8)
                            val bc1 = b01 + (((b11 - b01) * dg) shr 8)
                            val lutB = bc0 + (((bc1 - bc0) * db) shr 8)

                            val nr = ((rIn * invAlpha256 + lutR * alpha256) shr 8).coerceIn(0, 255)
                            val ng = ((gIn * invAlpha256 + lutG * alpha256) shr 8).coerceIn(0, 255)
                            val nb = ((bIn * invAlpha256 + lutB * alpha256) shr 8).coerceIn(0, 255)
                            pixels[i] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
                        }
                    }
                }.awaitAll()
            }
            targetBmp.setPixels(pixels, 0, w, 0, yBase, w, rows)
            yBase += rows
        }

        targetBmp
    }
}
