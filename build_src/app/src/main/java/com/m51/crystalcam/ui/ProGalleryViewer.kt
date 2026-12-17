package com.m51.crystalcam.ui

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.exifinterface.media.ExifInterface
import com.m51.crystalcam.camera.RgbHistogramData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

data class GalleryPhotoItem(
    val uri: Uri,
    val displayName: String,
    val dateAddedSec: Long
)

data class PhotoExifSummary(
    val resolution: String = "--",
    val iso: String = "--",
    val shutter: String = "--",
    val aperture: String = "--",
    val focalLength: String = "--",
    val software: String = "M51 CrystalClear Pro"
)

@Composable
fun ProGalleryViewerOverlay(
    initialUri: Uri?,
    onDismiss: () -> Unit,
    onLatestUriChanged: (Uri?) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var filmstrip by remember { mutableStateOf<List<GalleryPhotoItem>>(emptyList()) }
    var selectedUri by remember { mutableStateOf(initialUri) }
    var fullBitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    var exifSummary by remember { mutableStateOf(PhotoExifSummary()) }
    var photoHistogram by remember { mutableStateOf(RgbHistogramData()) }
    var showMetadataSheet by remember { mutableStateOf(false) }

    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }

    // Load recent filmstrip from DCIM/M51CrystalCam on Dispatchers.IO
    LaunchedEffect(initialUri) {
        val loaded = loadRecentGalleryPhotos(context)
        filmstrip = loaded
        if (selectedUri == null && loaded.isNotEmpty()) {
            selectedUri = loaded.first().uri
        }
    }

    // Load full preview bitmap, EXIF metadata & RGB histogram whenever selectedUri changes
    LaunchedEffect(selectedUri) {
        scale = 1f
        offset = Offset.Zero
        val uri = selectedUri ?: return@LaunchedEffect
        val loaded = withContext(Dispatchers.IO) {
            loadPhotoAndMetadata(context, uri)
        }
        fullBitmap = loaded.bitmap?.asImageBitmap()
        exifSummary = loaded.exif
        photoHistogram = loaded.histogram
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xF806080B))
    ) {
        // Pinch-to-Zoom (1x to 10x) & Pan Canvas
        val bmp = fullBitmap
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = "Captured Photo Review",
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(selectedUri) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (scale > 1.5f) {
                                    scale = 1f
                                    offset = Offset.Zero
                                } else {
                                    scale = 3.0f
                                }
                            }
                        )
                    }
                    .pointerInput(selectedUri) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val newScale = (scale * zoom).coerceIn(1f, 10f)
                            scale = newScale
                            if (newScale <= 1.01f) {
                                offset = Offset.Zero
                            } else {
                                val maxX = (size.width * (newScale - 1f)) * 0.5f
                                val maxY = (size.height * (newScale - 1f)) * 0.5f
                                offset = Offset(
                                    x = (offset.x + pan.x).coerceIn(-maxX, maxX),
                                    y = (offset.y + pan.y).coerceIn(-maxY, maxY)
                                )
                            }
                        }
                    }
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y
                    }
            )
        } else {
            Text(
                text = if (selectedUri == null) "No photos captured yet" else "Loading photo...",
                color = Color.White.copy(alpha = 0.7f),
                fontSize = 14.sp,
                modifier = Modifier.align(Alignment.Center)
            )
        }

        // Top Bar: Close | Zoom Badge | Info, Share, Delete
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .background(Color(0xAA0A0D12))
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            GalleryActionIcon(Icons.Rounded.Close, "Close Gallery", false, onDismiss)

            Text(
                text = if (scale > 1.05f) "ZOOM ${String.format("%.1fx", scale)}" else "PRO REVIEW",
                color = Color(0xFFF5B800),
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GalleryActionIcon(Icons.Rounded.Info, "EXIF & Histogram", showMetadataSheet) {
                    showMetadataSheet = !showMetadataSheet
                }
                GalleryActionIcon(Icons.Rounded.Share, "Share Photo", false) {
                    val uri = selectedUri ?: return@GalleryActionIcon
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "image/jpeg"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    runCatching {
                        context.startActivity(Intent.createChooser(shareIntent, "Share Photo"))
                    }
                }
                GalleryActionIcon(Icons.Rounded.Delete, "Delete Photo", false) {
                    val uri = selectedUri ?: return@GalleryActionIcon
                    scope.launch {
                        val deleted = withContext(Dispatchers.IO) {
                            runCatching { context.contentResolver.delete(uri, null, null) > 0 }.getOrDefault(false)
                        }
                        if (deleted) {
                            Toast.makeText(context, "Photo deleted", Toast.LENGTH_SHORT).show()
                            val remaining = filmstrip.filterNot { it.uri == uri }
                            filmstrip = remaining
                            val next = remaining.firstOrNull()?.uri
                            selectedUri = next
                            onLatestUriChanged(next)
                            if (next == null) onDismiss()
                        } else {
                            Toast.makeText(context, "Could not delete photo", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }

        // Bottom Area: Optional EXIF + RGB Histogram Metadata Sheet & Filmstrip
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .background(Color(0xCC0A0D12))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (showMetadataSheet) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xE612161F))
                        .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(12.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text("EXIF TELEMETRY", color = Color(0xFFF5B800), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            Text("Res: ${exifSummary.resolution}", color = Color.White, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                            Text(
                                "${exifSummary.focalLength}  ${exifSummary.aperture}  ${exifSummary.shutter}  ${exifSummary.iso}",
                                color = Color.White.copy(alpha = 0.9f),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace
                            )
                            Text(exifSummary.software, color = Color.White.copy(alpha = 0.65f), fontSize = 10.sp)
                        }

                        // Embedded RGB Histogram of the selected photo
                        Box(
                            modifier = Modifier
                                .width(112.dp)
                                .height(54.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xAA06080C))
                                .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(8.dp))
                                .drawWithCache {
                                    val pR = Path()
                                    val pG = Path()
                                    val pB = Path()
                                    onDrawBehind {
                                        drawHistPath(pR, photoHistogram.red, Color(0xAAFF4D4D), size)
                                        drawHistPath(pG, photoHistogram.green, Color(0xAA4DFF88), size)
                                        drawHistPath(pB, photoHistogram.blue, Color(0xAA4DA6FF), size)
                                    }
                                }
                        )
                    }
                }
            }

            if (filmstrip.isNotEmpty()) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    items(filmstrip, key = { it.uri.toString() }) { item ->
                        FilmstripThumbnail(
                            uri = item.uri,
                            selected = item.uri == selectedUri,
                            onClick = { selectedUri = item.uri }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GalleryActionIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    desc: String,
    active: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(if (active) Color(0x55F5B800) else Color(0x661C222D))
            .border(1.dp, if (active) Color(0xFFF5B800) else Color.White.copy(alpha = 0.28f), CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, desc, tint = if (active) Color(0xFFF5B800) else Color.White, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun FilmstripThumbnail(
    uri: Uri,
    selected: Boolean,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    var thumb by remember(uri) { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(uri) {
        thumb = withContext(Dispatchers.IO) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    val opts = BitmapFactory.Options().apply { inSampleSize = 12 }
                    BitmapFactory.decodeStream(stream, null, opts)?.asImageBitmap()
                }
            }.getOrNull()
        }
    }

    Box(
        modifier = Modifier
            .size(54.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF151922))
            .border(
                width = if (selected) 2.dp else 1.dp,
                color = if (selected) Color(0xFFF5B800) else Color.White.copy(alpha = 0.22f),
                shape = RoundedCornerShape(8.dp)
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        val t = thumb
        if (t != null) {
            Image(t, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
    }
}

private data class LoadedPhotoBundle(
    val bitmap: Bitmap?,
    val exif: PhotoExifSummary,
    val histogram: RgbHistogramData
)

private suspend fun loadRecentGalleryPhotos(context: Context): List<GalleryPhotoItem> = withContext(Dispatchers.IO) {
    val list = mutableListOf<GalleryPhotoItem>()
    val projection = arrayOf(
        MediaStore.Images.Media._ID,
        MediaStore.Images.Media.DISPLAY_NAME,
        MediaStore.Images.Media.DATE_ADDED
    )
    runCatching {
        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            null,
            null,
            "${MediaStore.Images.Media.DATE_ADDED} DESC"
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
            val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
            var count = 0
            while (cursor.moveToNext() && count < 24) {
                val id = cursor.getLong(idCol)
                val name = cursor.getString(nameCol) ?: "Photo"
                val date = cursor.getLong(dateCol)
                val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                list += GalleryPhotoItem(uri, name, date)
                count++
            }
        }
    }
    list
}

private fun loadPhotoAndMetadata(context: Context, uri: Uri): LoadedPhotoBundle {
    var orientation = ExifInterface.ORIENTATION_NORMAL
    var exifSummary = PhotoExifSummary()

    // 1. Read EXIF tags
    runCatching {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            val exif = ExifInterface(stream)
            orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            val iso = exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)?.let { "ISO $it" } ?: "ISO --"
            val expSec = exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)
            val shutter = if (expSec > 0.0) {
                if (expSec >= 0.5) String.format("%.1fs", expSec) else "1/${(1.0 / expSec).roundToInt().coerceAtLeast(1)}s"
            } else "--"
            val fNum = exif.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0)
            val aperture = if (fNum > 0.0) String.format("f/%.1f", fNum) else "f/1.8"
            val focal = exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0.0)
            val focalStr = if (focal > 0.0) String.format("%.1fmm", focal) else "26mm"
            val sw = exif.getAttribute(ExifInterface.TAG_SOFTWARE) ?: "M51 CrystalClear Pro"
            exifSummary = exifSummary.copy(iso = iso, shutter = shutter, aperture = aperture, focalLength = focalStr, software = sw)
        }
    }

    // 2. Decode bounds for resolution + display-safe bitmap (max 2400px for crisp 10x zoom without OOM)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    runCatching {
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    }
    val rawW = bounds.outWidth
    val rawH = bounds.outHeight
    if (rawW > 0 && rawH > 0) {
        val mp = (rawW.toLong() * rawH.toLong()) / 1_000_000.0
        exifSummary = exifSummary.copy(resolution = "${rawW}×${rawH} (${String.format("%.1f", mp)}MP)")
    }

    val maxDim = max(rawW, rawH)
    var sampleSize = 1
    while (maxDim / sampleSize > 2400) sampleSize *= 2

    val decoded = runCatching {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            BitmapFactory.decodeStream(stream, null, opts)
        }
    }.getOrNull()

    val rotated = if (decoded != null) rotateByExif(decoded, orientation) else null
    val hist = if (rotated != null) computeBitmapHistogram(rotated) else RgbHistogramData()
    return LoadedPhotoBundle(rotated, exifSummary, hist)
}

private fun rotateByExif(src: Bitmap, orientation: Int): Bitmap {
    val deg = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> return src
    }
    val m = Matrix().apply { postRotate(deg) }
    val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    if (out !== src) src.recycle()
    return out
}

private fun computeBitmapHistogram(bmp: Bitmap): RgbHistogramData {
    val rBins = IntArray(64)
    val gBins = IntArray(64)
    val bBins = IntArray(64)
    val stepX = (bmp.width / 96).coerceAtLeast(1)
    val stepY = (bmp.height / 96).coerceAtLeast(1)
    var maxCount = 1
    var y = 0
    while (y < bmp.height) {
        var x = 0
        while (x < bmp.width) {
            val px = bmp.getPixel(x, y)
            val r = ((px ushr 16) and 0xFF) ushr 2
            val g = ((px ushr 8) and 0xFF) ushr 2
            val b = (px and 0xFF) ushr 2
            rBins[r]++
            gBins[g]++
            bBins[b]++
            if (rBins[r] > maxCount) maxCount = rBins[r]
            if (gBins[g] > maxCount) maxCount = gBins[g]
            if (bBins[b] > maxCount) maxCount = bBins[b]
            x += stepX
        }
        y += stepY
    }
    val norm = maxCount.toFloat()
    return RgbHistogramData(
        red = FloatArray(64) { rBins[it] / norm },
        green = FloatArray(64) { gBins[it] / norm },
        blue = FloatArray(64) { bBins[it] / norm }
    )
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawHistPath(
    path: Path,
    bins: FloatArray,
    color: Color,
    size: androidx.compose.ui.geometry.Size
) {
    if (bins.isEmpty()) return
    path.rewind()
    val stepX = size.width / (bins.size - 1).coerceAtLeast(1)
    path.moveTo(0f, size.height)
    for (i in bins.indices) {
        path.lineTo(i * stepX, size.height * (1f - bins[i].coerceIn(0f, 1f)))
    }
    path.lineTo(size.width, size.height)
    path.close()
    drawPath(path, color = color)
}
