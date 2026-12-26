package com.airhybrid.app.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class ReleaseInfo(
    val versionName: String,
    val tagName: String,
    val releaseNotes: String,
    val apkDownloadUrl: String,
    val apkFileName: String,
    val apkSizeBytes: Long
)

sealed class UpdateCheckResult {
    data class UpdateAvailable(val release: ReleaseInfo, val currentVersion: String) : UpdateCheckResult()
    data class UpToDate(val currentVersion: String, val latestVersion: String) : UpdateCheckResult()
    data class Error(val message: String, val currentVersion: String) : UpdateCheckResult()
}

/**
 * Cache-bypassing GitHub Releases auto-updater (pure JDK HttpURLConnection, zero extra libraries).
 * Checks: https://api.github.com/repos/mamavagne082-wq/air-sms/releases/latest
 */
object AppUpdater {

    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/mamavagne082-wq/air-sms/releases/latest"
    private const val CONNECT_TIMEOUT_MS = 7000
    private const val READ_TIMEOUT_MS = 12000
    private const val DOWNLOAD_TIMEOUT_MS = 60000

    suspend fun checkForUpdate(currentVersion: String): ReleaseInfo? {
        return (checkForUpdateDetailed(currentVersion) as? UpdateCheckResult.UpdateAvailable)?.release
    }

    suspend fun checkForUpdateDetailed(currentVersion: String): UpdateCheckResult =
        withContext(Dispatchers.IO) {
            var conn: HttpURLConnection? = null
            try {
                val urlStr = "$LATEST_RELEASE_API?t=${System.currentTimeMillis()}"
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    useCaches = false
                    defaultUseCaches = false
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("Cache-Control", "no-cache, no-store, must-revalidate")
                    setRequestProperty("Pragma", "no-cache")
                    setRequestProperty("Expires", "0")
                    setRequestProperty("User-Agent", "AM-Air-sms-Android/$currentVersion")
                }

                val code = conn.responseCode
                if (code == 403 || code == 429) {
                    return@withContext UpdateCheckResult.Error(
                        "GitHub API rate limit reached (HTTP $code). Try again shortly.",
                        currentVersion
                    )
                }
                if (code !in 200..299) {
                    return@withContext UpdateCheckResult.Error(
                        "Update server returned HTTP $code",
                        currentVersion
                    )
                }

                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val json = JSONObject(body)
                val tag = json.optString("tag_name", "").trim()
                if (tag.isEmpty()) {
                    return@withContext UpdateCheckResult.Error(
                        "Latest release tag missing on GitHub",
                        currentVersion
                    )
                }

                val remoteVersion = normalizeVersion(tag)
                val localVersion = normalizeVersion(currentVersion)
                if (compareVersions(remoteVersion, localVersion) <= 0) {
                    return@withContext UpdateCheckResult.UpToDate(localVersion, remoteVersion)
                }

                val assets = json.optJSONArray("assets")
                if (assets == null || assets.length() == 0) {
                    return@withContext UpdateCheckResult.Error(
                        "Release v$remoteVersion has no APK attached yet",
                        currentVersion
                    )
                }

                val preferredAbi = if (Build.SUPPORTED_ABIS.any { it.contains("arm64") }) {
                    "arm64-v8a"
                } else {
                    "armeabi-v7a"
                }

                var exactUrl = ""
                var exactName = ""
                var exactSize = 0L
                var fallbackUrl = ""
                var fallbackName = ""
                var fallbackSize = 0L

                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    val name = asset.optString("name", "")
                    val url = asset.optString("browser_download_url", "")
                    val size = asset.optLong("size", 0L)
                    if (name.endsWith(".apk", ignoreCase = true) && url.isNotEmpty()) {
                        if (name.contains(preferredAbi, ignoreCase = true)) {
                            exactUrl = url
                            exactName = name
                            exactSize = size
                            break
                        } else if (fallbackUrl.isEmpty()) {
                            fallbackUrl = url
                            fallbackName = name
                            fallbackSize = size
                        }
                    }
                }

                val bestUrl = exactUrl.ifEmpty { fallbackUrl }
                val bestName = exactName.ifEmpty { fallbackName }
                val bestSize = if (exactUrl.isNotEmpty()) exactSize else fallbackSize

                if (bestUrl.isEmpty()) {
                    return@withContext UpdateCheckResult.Error(
                        "No compatible APK found in v$remoteVersion",
                        currentVersion
                    )
                }

                UpdateCheckResult.UpdateAvailable(
                    release = ReleaseInfo(
                        versionName = remoteVersion,
                        tagName = tag,
                        releaseNotes = json.optString("body", "").trim(),
                        apkDownloadUrl = bestUrl,
                        apkFileName = bestName,
                        apkSizeBytes = bestSize
                    ),
                    currentVersion = localVersion
                )
            } catch (e: Exception) {
                UpdateCheckResult.Error(
                    e.localizedMessage?.takeIf { it.isNotBlank() } ?: "Unable to check for updates",
                    currentVersion
                )
            } finally {
                conn?.disconnect()
            }
        }

    suspend fun downloadApk(
        context: Context,
        release: ReleaseInfo,
        onProgress: (percent: Int) -> Unit
    ): File? = withContext(Dispatchers.IO) {
        val dlDir = context.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS)
            ?: File(context.cacheDir, "updates")
        dlDir.mkdirs()
        val targetFile = File(dlDir, "am-air-sms-update.apk")
        if (targetFile.exists()) runCatching { targetFile.delete() }

        var conn: HttpURLConnection? = null
        try {
            var currentUrl = release.apkDownloadUrl
            var redirects = 0
            while (redirects < 5) {
                conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    useCaches = false
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = DOWNLOAD_TIMEOUT_MS
                    setRequestProperty("Cache-Control", "no-cache")
                    setRequestProperty("User-Agent", "AM-Air-sms-Android")
                }
                val code = conn.responseCode
                if (code in 301..308) {
                    val loc = conn.getHeaderField("Location") ?: break
                    conn.disconnect()
                    currentUrl = loc
                    redirects++
                    continue
                }
                break
            }

            val activeConn = conn ?: return@withContext null
            if (activeConn.responseCode !in 200..299) return@withContext null

            val totalBytes = if (activeConn.contentLengthLong > 0) {
                activeConn.contentLengthLong
            } else {
                release.apkSizeBytes
            }

            activeConn.inputStream.use { input ->
                FileOutputStream(targetFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    var downloaded = 0L
                    var lastPercent = -1
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (totalBytes > 0) {
                            val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            if (pct != lastPercent) {
                                lastPercent = pct
                                withContext(Dispatchers.Main) { onProgress(pct) }
                            }
                        }
                    }
                    output.flush()
                }
            }

            if (targetFile.exists() && targetFile.length() > 1024) targetFile else null
        } catch (_: Exception) {
            runCatching { targetFile.delete() }
            null
        } finally {
            conn?.disconnect()
        }
    }

    fun canInstallPackages(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun openInstallPermissionSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }
    }

    fun launchApkInstaller(context: Context, apkFile: File): Boolean {
        return runCatching {
            val apkUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun normalizeVersion(raw: String): String =
        raw.trim().removePrefix("v").removePrefix("V").substringBefore("-").substringBefore("+")

    fun compareVersions(a: String, b: String): Int {
        val partsA = normalizeVersion(a).split(".").map { it.toIntOrNull() ?: 0 }
        val partsB = normalizeVersion(b).split(".").map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(partsA.size, partsB.size)
        for (i in 0 until maxLen) {
            val va = partsA.getOrElse(i) { 0 }
            val vb = partsB.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }
}
