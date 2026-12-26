package com.airhybrid.app.core

import android.accounts.Account
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.util.Log
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.UserRecoverableAuthException
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

sealed class DriveOpResult {
    data class Success(val message: String, val sizeBytes: Long = 0L, val chats: Int = 0, val messages: Int = 0) : DriveOpResult()
    data class NeedsConsent(val consentIntent: Intent) : DriveOpResult()
    data class Failure(val message: String) : DriveOpResult()
}

/**
 * WhatsApp-style personal Google Drive `appDataFolder` encrypted backup & auto-restore +
 * offline `.ambak` local file export/import.
 *
 * Scope used strictly: https://www.googleapis.com/auth/drive.appdata
 * Encrypted bundle filename in private appDataFolder: am_air_backup.enc
 */
object DriveBackupManager {

    private const val TAG = "DriveBackupManager"
    const val DRIVE_APPDATA_SCOPE = "https://www.googleapis.com/auth/drive.appdata"
    private const val BACKUP_FILE_NAME = "am_air_backup.enc"
    private val MAGIC_HEADER = "AMBK1".toByteArray(Charsets.US_ASCII)

    fun createGoogleSignInIntent(context: Context): Intent {
        val gso = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail()
            .requestScopes(Scope(DRIVE_APPDATA_SCOPE))
            .build()
        return GoogleSignIn.getClient(context, gso).signInIntent
    }

    fun hasDriveScope(context: Context): Boolean {
        val acct = GoogleSignIn.getLastSignedInAccount(context) ?: return false
        return GoogleSignIn.hasPermissions(acct, Scope(DRIVE_APPDATA_SCOPE))
    }

    fun isWifiConnected(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    fun shouldRunAutoBackup(context: Context, store: AppStore): Boolean {
        if (!store.driveBackupConnected && !hasDriveScope(context)) return false
        val freq = store.autoBackupFrequency
        if (freq == "manual") return false
        if (store.backupWifiOnly && !isWifiConnected(context)) return false
        val intervalMs = when (freq) {
            "daily" -> 24L * 60L * 60L * 1000L
            "weekly" -> 7L * 24L * 60L * 60L * 1000L
            else -> return false
        }
        return System.currentTimeMillis() - store.lastBackupAtMs >= intervalMs
    }

    private fun deriveAccountBackupKey(email: String): ByteArray {
        val clean = email.trim().lowercase()
        return CryptoManager.sha256("AM-Air-sms-Backup-AES256-v1|$clean".toByteArray(Charsets.UTF_8))
    }

    fun buildEncryptedBundleBytes(store: AppStore): ByteArray {
        val jsonBytes = store.exportBackupJson().toString().toByteArray(Charsets.UTF_8)
        val gzOut = ByteArrayOutputStream()
        GZIPOutputStream(gzOut).use { it.write(jsonBytes) }
        val compressed = gzOut.toByteArray()
        val encrypted = CryptoManager.encryptBytes(compressed, deriveAccountBackupKey(store.userEmail))
        val out = ByteArrayOutputStream(MAGIC_HEADER.size + encrypted.size)
        out.write(MAGIC_HEADER)
        out.write(encrypted)
        return out.toByteArray()
    }

    fun decryptAndRestoreBundle(bytes: ByteArray, store: AppStore): Pair<Int, Int> {
        require(bytes.size > MAGIC_HEADER.size + 16) { "Invalid backup file" }
        val prefix = bytes.copyOfRange(0, MAGIC_HEADER.size)
        require(prefix.contentEquals(MAGIC_HEADER)) { "Unsupported backup format" }
        val cipherBytes = bytes.copyOfRange(MAGIC_HEADER.size, bytes.size)
        val decryptedGz = CryptoManager.decryptBytes(cipherBytes, deriveAccountBackupKey(store.userEmail))
        val rawJson = GZIPInputStream(ByteArrayInputStream(decryptedGz)).use { it.readBytes() }
        val jsonObj = JSONObject(String(rawJson, Charsets.UTF_8))
        return store.importBackupJson(jsonObj)
    }

    suspend fun exportLocalBackupToUri(context: Context, store: AppStore, uri: Uri): DriveOpResult =
        withContext(Dispatchers.IO) {
            try {
                val bundle = buildEncryptedBundleBytes(store)
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(bundle)
                    out.flush()
                } ?: return@withContext DriveOpResult.Failure("Unable to open destination file.")
                store.lastBackupAtMs = System.currentTimeMillis()
                store.lastBackupSizeBytes = bundle.size.toLong()
                DriveOpResult.Success("Local backup saved (${bundle.size / 1024} KB)", sizeBytes = bundle.size.toLong())
            } catch (e: Exception) {
                DriveOpResult.Failure(e.localizedMessage ?: "Local export failed")
            }
        }

    suspend fun importLocalBackupFromUri(context: Context, store: AppStore, uri: Uri): DriveOpResult =
        withContext(Dispatchers.IO) {
            try {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: return@withContext DriveOpResult.Failure("Unable to read backup file.")
                val (chats, msgs) = decryptAndRestoreBundle(bytes, store)
                DriveOpResult.Success(
                    "Restored $chats chats ($msgs messages) from local backup.",
                    sizeBytes = bytes.size.toLong(),
                    chats = chats,
                    messages = msgs
                )
            } catch (e: Exception) {
                DriveOpResult.Failure(e.localizedMessage ?: "Could not decrypt backup for ${store.userEmail}")
            }
        }

    private fun fetchAccessTokenBlocking(context: Context, email: String): Pair<String?, Intent?> {
        val lastAcct = GoogleSignIn.getLastSignedInAccount(context)?.account
        val targetAcct = lastAcct ?: email.trim().takeIf { it.isNotEmpty() }?.let { Account(it, "com.google") }
            ?: return null to createGoogleSignInIntent(context)
        return try {
            val token = GoogleAuthUtil.getToken(context, targetAcct, "oauth2:$DRIVE_APPDATA_SCOPE")
            token to null
        } catch (recoverable: UserRecoverableAuthException) {
            null to recoverable.intent
        } catch (e: Exception) {
            Log.w(TAG, "Drive token error: ${e.message}")
            null to null
        }
    }

    suspend fun backupToGoogleDrive(
        context: Context,
        store: AppStore,
        onProgress: (Int) -> Unit = {}
    ): DriveOpResult = withContext(Dispatchers.IO) {
        try {
            withContext(Dispatchers.Main) { onProgress(10) }
            val (token, consentIntent) = fetchAccessTokenBlocking(context, store.userEmail)
            if (consentIntent != null) return@withContext DriveOpResult.NeedsConsent(consentIntent)
            if (token.isNullOrBlank()) {
                return@withContext DriveOpResult.Failure("Google Drive authorization unavailable. Link your Google account first or use Local Backup (.ambak).")
            }

            withContext(Dispatchers.Main) { onProgress(30) }
            val payload = buildEncryptedBundleBytes(store)

            withContext(Dispatchers.Main) { onProgress(50) }
            val existingId = findBackupFileId(token)

            withContext(Dispatchers.Main) { onProgress(70) }
            val uploaded = uploadMultipartBackup(token, existingId, payload)
            if (!uploaded) {
                return@withContext DriveOpResult.Failure("Google Drive upload failed. Check internet connection.")
            }

            store.driveBackupConnected = true
            store.lastBackupAtMs = System.currentTimeMillis()
            store.lastBackupSizeBytes = payload.size.toLong()
            withContext(Dispatchers.Main) { onProgress(100) }
            DriveOpResult.Success(
                "Backed up to private Google Drive appDataFolder (${payload.size / 1024} KB)",
                sizeBytes = payload.size.toLong()
            )
        } catch (e: Exception) {
            DriveOpResult.Failure(e.localizedMessage ?: "Google Drive backup error")
        }
    }

    suspend fun restoreFromGoogleDrive(
        context: Context,
        store: AppStore,
        allowConsentPrompt: Boolean = true
    ): DriveOpResult = withContext(Dispatchers.IO) {
        try {
            val (token, consentIntent) = fetchAccessTokenBlocking(context, store.userEmail)
            if (consentIntent != null) {
                return@withContext if (allowConsentPrompt) {
                    DriveOpResult.NeedsConsent(consentIntent)
                } else {
                    DriveOpResult.Failure("Drive consent needed")
                }
            }
            if (token.isNullOrBlank()) {
                return@withContext DriveOpResult.Failure("No Google Drive token available yet.")
            }
            val fileId = findBackupFileId(token)
                ?: return@withContext DriveOpResult.Failure("NO_BACKUP_FOUND")

            val conn = (URL("https://www.googleapis.com/drive/v3/files/$fileId?alt=media").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 25_000
                setRequestProperty("Authorization", "Bearer $token")
            }
            val bytes = try {
                if (conn.responseCode !in 200..299) {
                    return@withContext DriveOpResult.Failure("Drive download HTTP ${conn.responseCode}")
                }
                conn.inputStream.use { it.readBytes() }
            } finally {
                conn.disconnect()
            }

            val (chats, msgs) = decryptAndRestoreBundle(bytes, store)
            store.driveBackupConnected = true
            store.lastBackupSizeBytes = bytes.size.toLong()
            DriveOpResult.Success(
                "Restored $chats chats & $msgs messages from Google Drive!",
                sizeBytes = bytes.size.toLong(),
                chats = chats,
                messages = msgs
            )
        } catch (e: Exception) {
            DriveOpResult.Failure(e.localizedMessage ?: "Restore failed")
        }
    }

    private fun findBackupFileId(token: String): String? {
        val url = "https://www.googleapis.com/drive/v3/files?spaces=appDataFolder&q=name%3D%27$BACKUP_FILE_NAME%27&fields=files(id,name,size,modifiedTime)"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8000
            readTimeout = 10000
            setRequestProperty("Authorization", "Bearer $token")
        }
        return try {
            if (conn.responseCode !in 200..299) return null
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val files = JSONObject(text).optJSONArray("files") ?: return null
            if (files.length() > 0) files.getJSONObject(0).optString("id").takeIf { it.isNotBlank() } else null
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun uploadMultipartBackup(token: String, existingFileId: String?, data: ByteArray): Boolean {
        val boundary = "AMAirSmsBoundary${System.currentTimeMillis()}"
        val endpoint = if (existingFileId != null) {
            "https://www.googleapis.com/upload/drive/v3/files/$existingFileId?uploadType=multipart"
        } else {
            "https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart"
        }
        val method = if (existingFileId != null) "PATCH" else "POST"
        val metadataJson = if (existingFileId != null) {
            """{"name":"$BACKUP_FILE_NAME"}"""
        } else {
            """{"name":"$BACKUP_FILE_NAME","parents":["appDataFolder"]}"""
        }

        val bodyOut = ByteArrayOutputStream()
        bodyOut.write("--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$metadataJson\r\n".toByteArray(Charsets.UTF_8))
        bodyOut.write("--$boundary\r\nContent-Type: application/octet-stream\r\n\r\n".toByteArray(Charsets.UTF_8))
        bodyOut.write(data)
        bodyOut.write("\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8))
        val fullBody = bodyOut.toByteArray()

        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            doOutput = true
            connectTimeout = 10_000
            readTimeout = 30_000
            setFixedLengthStreamingMode(fullBody.size)
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Content-Type", "multipart/related; boundary=$boundary")
        }
        return try {
            conn.outputStream.use { it.write(fullBody); it.flush() }
            conn.responseCode in 200..299
        } catch (_: Exception) {
            false
        } finally {
            conn.disconnect()
        }
    }
}
