package com.m51.crystalcam.ota

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class OtaReleaseInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val changelog: String,
    val cubePresetUrls: List<Pair<String, String>> = emptyList(),
    val xmlPresetUrls: List<Pair<String, String>> = emptyList()
)

sealed class OtaCheckResult {
    data class UpdateAvailable(val info: OtaReleaseInfo) : OtaCheckResult()
    data class UpToDate(val currentVersionName: String) : OtaCheckResult()
    data class OfflineOrError(val reason: String) : OtaCheckResult()
}

/**
 * Zero-dependency, crash-proof GitHub Releases OTA Auto-Update & Cloud Preset Sync Engine.
 * Uses only standard Android SDK APIs (HttpURLConnection, JSONObject, FileProvider) so Gradle
 * dependency resolution never fails. All I/O runs strictly on Dispatchers.IO with 3500ms timeouts.
 */
object OtaUpdateManager {

    private const val TAG = "M51OtaUpdate"
    private const val DEFAULT_REPO = "supriyomoyra28-rgb/M51-pro-camera."
    private const val CONNECT_TIMEOUT_MS = 3500
    private const val READ_TIMEOUT_MS = 3500
    private const val DOWNLOAD_TIMEOUT_MS = 15000

    fun currentVersionCode(context: Context): Int = runCatching {
        val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        PackageInfoCompat.getLongVersionCode(pInfo).toInt()
    }.getOrDefault(0)

    fun currentVersionName(context: Context): String = runCatching {
        val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        pInfo.versionName ?: "4.5.0"
    }.getOrDefault("4.5.0")

    suspend fun checkForUpdate(
        context: Context,
        repo: String = DEFAULT_REPO
    ): OtaCheckResult = withContext(Dispatchers.IO) {
        try {
            val localCode = currentVersionCode(context)
            val localName = currentVersionName(context)
            val releaseJson = httpGetText("https://api.github.com/repos/$repo/releases/latest")
                ?: return@withContext OtaCheckResult.OfflineOrError("Offline or no release published yet")

            val root = JSONObject(releaseJson)
            val assets = root.optJSONArray("assets")
            var manifestUrl: String? = null
            var apkUrl: String? = null
            val cubePresets = mutableListOf<Pair<String, String>>()
            val xmlPresets = mutableListOf<Pair<String, String>>()

            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val obj = assets.optJSONObject(i) ?: continue
                    val name = obj.optString("name", "")
                    val url = obj.optString("browser_download_url", "")
                    if (url.isBlank()) continue
                    when {
                        name.equals("ota-manifest.json", ignoreCase = true) -> manifestUrl = url
                        name.endsWith(".apk", ignoreCase = true) && apkUrl == null -> apkUrl = url
                        name.endsWith(".cube", ignoreCase = true) -> cubePresets += (name to url)
                        name.endsWith(".xml", ignoreCase = true) -> xmlPresets += (name to url)
                    }
                }
            }

            var remoteCode = 0
            var remoteName = root.optString("tag_name", "").removePrefix("v")
            var changelog = root.optString("body", "").take(200)

            if (manifestUrl != null) {
                val manifestText = httpGetText(manifestUrl)
                if (!manifestText.isNullOrBlank()) {
                    runCatching {
                        val mJson = JSONObject(manifestText)
                        remoteCode = mJson.optInt("versionCode", remoteCode)
                        val mName = mJson.optString("versionName", "")
                        if (mName.isNotBlank()) remoteName = mName
                        val mApk = mJson.optString("apkUrl", "")
                        if (mApk.isNotBlank()) apkUrl = mApk
                        val mLog = mJson.optString("changelog", "")
                        if (mLog.isNotBlank()) changelog = mLog
                    }
                }
            }

            if (remoteCode <= 0) {
                remoteCode = parseVersionCodeFromTag(remoteName)
            }

            val finalApkUrl = apkUrl
            if (finalApkUrl.isNullOrBlank()) {
                return@withContext OtaCheckResult.UpToDate(localName)
            }

            val isNewer = if (remoteCode > 0 && localCode > 0) {
                remoteCode > localCode
            } else {
                remoteName.isNotBlank() && remoteName != localName
            }

            if (isNewer) {
                OtaCheckResult.UpdateAvailable(
                    OtaReleaseInfo(
                        versionCode = remoteCode,
                        versionName = remoteName.ifBlank { "latest" },
                        apkUrl = finalApkUrl,
                        changelog = changelog,
                        cubePresetUrls = cubePresets,
                        xmlPresetUrls = xmlPresets
                    )
                )
            } else {
                OtaCheckResult.UpToDate(localName)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "OTA check skipped safely: ${t.message}")
            OtaCheckResult.OfflineOrError(t.message ?: "Network unavailable")
        }
    }

    /**
     * Downloads any attached cloud .cube / .xml presets into internal app storage, downloads the
     * latest APK into cacheDir/ota/ with progress callbacks, and launches the Android package
     * installer via FileProvider.
     */
    suspend fun downloadAndInstallUpdate(
        context: Context,
        info: OtaReleaseInfo,
        onProgress: (Int, String) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            // 1. Sync any attached cloud .cube LUTs and .xml profiles first
            if (info.cubePresetUrls.isNotEmpty()) {
                val lutDir = File(context.filesDir, "imported_luts").apply { if (!exists()) mkdirs() }
                info.cubePresetUrls.forEach { (name, url) ->
                    currentCoroutineContext().ensureActive()
                    val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    runCatching { downloadFile(url, File(lutDir, safeName)) }
                }
            }
            if (info.xmlPresetUrls.isNotEmpty()) {
                val xmlDir = File(context.filesDir, "imported_xmls").apply { if (!exists()) mkdirs() }
                info.xmlPresetUrls.forEach { (name, url) ->
                    currentCoroutineContext().ensureActive()
                    val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    runCatching { downloadFile(url, File(xmlDir, safeName)) }
                }
            }

            // 2. Download APK into FileProvider-backed cacheDir/ota/
            onProgress(5, "Downloading v${info.versionName}...")
            val otaDir = File(context.cacheDir, "ota").apply { if (!exists()) mkdirs() }
            val apkFile = File(otaDir, "M51CrystalClearPro-latest.apk")
            downloadFile(info.apkUrl, apkFile) { pct ->
                onProgress(pct, "Downloading v${info.versionName} ($pct%)")
            }

            if (!apkFile.isFile || apkFile.length() < 100_000L || !hasValidApkMagicHeader(apkFile)) {
                return@withContext Result.failure(IllegalStateException("Downloaded APK failed PK header verification"))
            }

            onProgress(100, "Launching installer...")
            launchApkInstaller(context, apkFile)
            Result.success(apkFile)
        } catch (t: Throwable) {
            Log.e(TAG, "OTA download/install failed safely", t)
            Result.failure(t)
        }
    }

    private fun hasValidApkMagicHeader(file: File): Boolean = runCatching {
        val header = ByteArray(4)
        file.inputStream().use { input ->
            if (input.read(header) != 4) return false
        }
        header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            header[2] == 0x03.toByte() &&
            header[3] == 0x04.toByte()
    }.getOrDefault(false)

    private fun launchApkInstaller(context: Context, apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(permIntent)
            return
        }
        val contentUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
    }

    private fun httpGetText(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "M51CrystalClearProCam")
            }
            if (conn.responseCode in 200..299) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else null
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private suspend fun downloadFile(
        urlStr: String,
        dest: File,
        onPercent: ((Int) -> Unit)? = null
    ) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = DOWNLOAD_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "M51CrystalClearProCam")
            }
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${conn.responseCode}")
            }
            val total = conn.contentLengthLong.coerceAtLeast(1L)
            val tmp = File(dest.parentFile, "${dest.name}.part")
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { output ->
                    val buf = ByteArray(16 * 1024)
                    var copied = 0L
                    var lastPct = -1
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        copied += n
                        if (onPercent != null && total > 1L) {
                            val pct = ((copied * 100L) / total).toInt().coerceIn(0, 99)
                            if (pct != lastPct) {
                                lastPct = pct
                                onPercent(pct)
                            }
                        }
                    }
                }
            }
            if (dest.exists()) dest.delete()
            tmp.renameTo(dest)
        } finally {
            conn?.disconnect()
        }
    }

    private fun parseVersionCodeFromTag(tag: String): Int {
        val nums = Regex("\\d+").findAll(tag).mapNotNull { it.value.toIntOrNull() }.toList()
        if (nums.isEmpty()) return 0
        val major = nums.getOrElse(0) { 0 }
        val minor = nums.getOrElse(1) { 0 }
        val patch = nums.getOrElse(2) { 0 }
        return major * 100 + minor * 10 + patch
    }
}
