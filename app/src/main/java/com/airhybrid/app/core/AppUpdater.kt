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
    val versionCode: Int = 0,
    val versionName: String,
    val tagName: String,
    val releaseNotes: String,
    val apkDownloadUrl: String,
    val apkFileName: String,
    val apkSizeBytes: Long = 0L
)

sealed class UpdateCheckResult {
    data class UpdateAvailable(val release: ReleaseInfo, val currentVersion: String) : UpdateCheckResult()
    data class UpToDate(val currentVersion: String, val latestVersion: String) : UpdateCheckResult()
    data class Error(val message: String, val currentVersion: String) : UpdateCheckResult()
}

/**
 * Rate-limit-free GitHub auto-updater (zero api.github.com calls, zero HTTP 403!).
 * Primary: https://raw.githubusercontent.com/mamavagne082-wq/air-sms/main/version.json
 * Fallback: non-API redirect header of https://github.com/mamavagne082-wq/air-sms/releases/latest
 */
object AppUpdater {

    private const val REPO_OWNER = "mamavagne082-wq"
    private const val REPO_NAME = "air-sms"
    private const val VERSION_JSON_URL =
        "https://raw.githubusercontent.com/$REPO_OWNER/$REPO_NAME/main/version.json"
    private const val LATEST_REDIRECT_URL =
        "https://github.com/$REPO_OWNER/$REPO_NAME/releases/latest"
    private const val CONNECT_TIMEOUT_MS = 7000
    private const val READ_TIMEOUT_MS = 12000
    private const val DOWNLOAD_TIMEOUT_MS = 60000

    const val AUTO_CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L // 6 hours

    private fun preferredAbi(): String =
        if (Build.SUPPORTED_ABIS.any { it.contains("arm64") }) "arm64-v8a" else "armeabi-v7a"

    suspend fun checkForUpdate(currentVersion: String, currentVersionCode: Int = 0): ReleaseInfo? {
        return (checkForUpdateDetailed(currentVersion, currentVersionCode) as? UpdateCheckResult.UpdateAvailable)?.release
    }

    suspend fun checkForUpdateDetailed(
        currentVersion: String,
        currentVersionCode: Int = 0
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        val localVersion = normalizeVersion(currentVersion)

        // 1. Primary: Rate-limit-free raw version.json
        val jsonResult = fetchFromVersionJson(localVersion, currentVersionCode)
        if (jsonResult != null) return@withContext jsonResult

        // 2. Fallback: Non-API redirect header on /releases/latest
        fetchFromLatestRedirect(localVersion)
    }

    private fun fetchFromVersionJson(
        localVersion: String,
        localVersionCode: Int
    ): UpdateCheckResult? {
        var conn: HttpURLConnection? = null
        return try {
            val urlStr = "$VERSION_JSON_URL?t=${System.currentTimeMillis()}"
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                useCaches = false
                defaultUseCaches = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Cache-Control", "no-cache, no-store, must-revalidate")
                setRequestProperty("Pragma", "no-cache")
                setRequestProperty("Expires", "0")
                setRequestProperty("User-Agent", "AM-Air-sms-Android/$localVersion")
            }
            if (conn.responseCode !in 200..299) return null

            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(body)
            val remoteCode = json.optInt("versionCode", 0)
            val remoteNameRaw = json.optString("versionName", "").trim()
            if (remoteNameRaw.isEmpty()) return null

            val remoteVersion = normalizeVersion(remoteNameRaw)
            val tag = if (remoteNameRaw.startsWith("v", ignoreCase = true)) remoteNameRaw else "v$remoteVersion"

            val isNewer = when {
                localVersionCode > 0 && remoteCode > 0 ->
                    remoteCode > localVersionCode || compareVersions(remoteVersion, localVersion) > 0
                else ->
                    compareVersions(remoteVersion, localVersion) > 0
            }

            if (!isNewer) {
                return UpdateCheckResult.UpToDate(localVersion, remoteVersion)
            }

            val abi = preferredAbi()
            val arm64Url = json.optString("arm64Url", "").trim()
            val arm32Url = json.optString("arm32Url", "").trim()
            val defaultUrl = "https://github.com/$REPO_OWNER/$REPO_NAME/releases/download/$tag/app-$abi-release.apk"
            val bestUrl = when {
                abi == "arm64-v8a" && arm64Url.isNotEmpty() -> arm64Url
                abi != "arm64-v8a" && arm32Url.isNotEmpty() -> arm32Url
                arm64Url.isNotEmpty() -> arm64Url
                arm32Url.isNotEmpty() -> arm32Url
                else -> defaultUrl
            }
            val fileName = bestUrl.substringAfterLast("/").ifBlank { "app-$abi-release.apk" }
            val changelog = json.optString("changelog", "").trim()

            UpdateCheckResult.UpdateAvailable(
                release = ReleaseInfo(
                    versionCode = remoteCode,
                    versionName = remoteVersion,
                    tagName = tag,
                    releaseNotes = changelog,
                    apkDownloadUrl = bestUrl,
                    apkFileName = fileName,
                    apkSizeBytes = json.optLong("apkSizeBytes", 0L)
                ),
                currentVersion = localVersion
            )
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun fetchFromLatestRedirect(localVersion: String): UpdateCheckResult {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(LATEST_REDIRECT_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                instanceFollowRedirects = false
                useCaches = false
                defaultUseCaches = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("User-Agent", "AM-Air-sms-Android/$localVersion")
            }
            val code = conn.responseCode
            val location = conn.getHeaderField("Location").orEmpty()
            if (code !in 301..308 || location.isBlank()) {
                return UpdateCheckResult.Error(
                    "Unable to reach update manifest (HTTP $code). Check your internet connection.",
                    localVersion
                )
            }
            val tag = location.substringAfterLast("/tag/").substringBefore("?").substringBefore("#").trim()
            if (tag.isEmpty() || tag.contains("/")) {
                return UpdateCheckResult.Error(
                    "Latest release tag not found from redirect.",
                    localVersion
                )
            }
            val remoteVersion = normalizeVersion(tag)
            if (compareVersions(remoteVersion, localVersion) <= 0) {
                return UpdateCheckResult.UpToDate(localVersion, remoteVersion)
            }
            val abi = preferredAbi()
            val apkName = "app-$abi-release.apk"
            val dlUrl = "https://github.com/$REPO_OWNER/$REPO_NAME/releases/download/$tag/$apkName"
            UpdateCheckResult.UpdateAvailable(
                release = ReleaseInfo(
                    versionName = remoteVersion,
                    tagName = tag,
                    releaseNotes = "New release $tag available for download.",
                    apkDownloadUrl = dlUrl,
                    apkFileName = apkName
                ),
                currentVersion = localVersion
            )
        } catch (e: Exception) {
            UpdateCheckResult.Error(
                e.localizedMessage?.takeIf { it.isNotBlank() } ?: "Unable to check for updates",
                localVersion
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
