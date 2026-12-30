package com.airhybrid.app.core

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.util.Log
import com.google.android.gms.auth.GoogleAuthException
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.GooglePlayServicesAvailabilityException
import com.google.android.gms.auth.UserRecoverableAuthException
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.CommonStatusCodes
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
    data class NeedsConsent(val consentIntent: Intent, val isAccountPicker: Boolean = false) : DriveOpResult()
    data class Failure(val message: String) : DriveOpResult()
}

private sealed class TokenResult {
    data class Ok(val token: String, val email: String) : TokenResult()
    data class Consent(val intent: Intent, val isAccountPicker: Boolean = false) : TokenResult()
    data class Err(val message: String) : TokenResult()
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

    fun createGoogleSignInIntent(context: Context, emailHint: String = ""): Intent {
        val builder = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail()
            .requestScopes(Scope(DRIVE_APPDATA_SCOPE))
        val clean = emailHint.trim()
        if (clean.contains("@")) {
            builder.setAccountName(clean)
        }
        return GoogleSignIn.getClient(context, builder.build()).signInIntent
    }

    @Suppress("DEPRECATION")
    fun createChooseGoogleAccountIntent(emailHint: String = ""): Intent {
        val preselected = emailHint.trim().takeIf { it.contains("@") }?.let { Account(it, "com.google") }
        return AccountManager.newChooseAccountIntent(
            preselected,
            null,
            arrayOf("com.google"),
            null,
            null,
            null,
            null
        )
    }

    fun hasDriveScope(context: Context): Boolean {
        val acct = GoogleSignIn.getLastSignedInAccount(context) ?: return false
        return GoogleSignIn.hasPermissions(acct, Scope(DRIVE_APPDATA_SCOPE))
    }

    fun hasInternetConnection(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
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

    fun describeSignInStatusCode(code: Int): String = when (code) {
        10 -> "Google Cloud OAuth configuration error (ApiException 10: SHA-1 fingerprint not registered for com.airhybrid.app in Google Cloud Console). Choose a device Google account directly or use Local Backup (.ambak)."
        7 -> "Network error connecting to Google services. Check your internet connection."
        12501 -> "Google account sign-in was cancelled."
        12500 -> "Google Sign-In failed on this device (Play Services status 12500). Try picking a phone Google account or update Play Services."
        12502 -> "Sign-in is already in progress. Please wait a moment."
        CommonStatusCodes.SIGN_IN_REQUIRED -> "Please sign in with your Google account to grant Drive appDataFolder permission."
        else -> "Google Sign-In error code $code. Try selecting your device Google account or use Local Backup (.ambak)."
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

    private fun fetchAccessTokenBlocking(context: Context, preferredEmail: String): TokenResult {
        val availability = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context)
        if (availability != ConnectionResult.SUCCESS && availability != ConnectionResult.SERVICE_UPDATING) {
            return TokenResult.Err("Google Play Services unavailable (code $availability). Use Local Backup (.ambak) on this phone.")
        }
        val cleanPref = preferredEmail.trim()
        val lastSignedAcct = GoogleSignIn.getLastSignedInAccount(context)?.account
        val targetAcct = when {
            cleanPref.contains("@") && lastSignedAcct?.name.equals(cleanPref, ignoreCase = true) -> lastSignedAcct!!
            cleanPref.contains("@") -> Account(cleanPref, "com.google")
            lastSignedAcct != null -> lastSignedAcct
            else -> return TokenResult.Consent(createChooseGoogleAccountIntent(cleanPref), isAccountPicker = true)
        }

        return try {
            val token = GoogleAuthUtil.getToken(context, targetAcct, "oauth2:$DRIVE_APPDATA_SCOPE")
            TokenResult.Ok(token, targetAcct.name)
        } catch (recoverable: UserRecoverableAuthException) {
            val intent = recoverable.intent
            if (intent != null) {
                TokenResult.Consent(intent, isAccountPicker = false)
            } else {
                TokenResult.Consent(createGoogleSignInIntent(context, targetAcct.name), isAccountPicker = false)
            }
        } catch (playEx: GooglePlayServicesAvailabilityException) {
            TokenResult.Err("Google Play Services update required for Drive Backup (status ${playEx.connectionStatusCode}).")
        } catch (authEx: GoogleAuthException) {
            Log.w(TAG, "Drive GoogleAuthException for ${targetAcct.name}: ${authEx.message}")
            val msg = authEx.message.orEmpty()
            // Common when typed OTP email is not signed in as a system Android Google account
            if (msg.contains("Unknown", ignoreCase = true) ||
                msg.contains("Account", ignoreCase = true) ||
                msg.contains("UNREGISTERED", ignoreCase = true)
            ) {
                return TokenResult.Consent(createChooseGoogleAccountIntent(targetAcct.name), isAccountPicker = true)
            }
            TokenResult.Err(
                "Google Drive auth failed for ${targetAcct.name}: ${msg.ifBlank { "Consent / OAuth required" }}.\n\nTip: Ensure Google Drive API is enabled & OAuth SHA-1 matches your keystore, or use Local Backup (.ambak)."
            )
        } catch (sec: SecurityException) {
            TokenResult.Consent(createChooseGoogleAccountIntent(targetAcct.name), isAccountPicker = true)
        } catch (e: Exception) {
            Log.w(TAG, "Drive token error: ${e.message}")
            if (!hasInternetConnection(context)) {
                TokenResult.Err("No internet connection for Google Drive backup.")
            } else {
                TokenResult.Err(e.localizedMessage ?: "Failed to authenticate with Google Drive.")
            }
        }
    }

    suspend fun backupToGoogleDrive(
        context: Context,
        store: AppStore,
        onProgress: (Int) -> Unit = {}
    ): DriveOpResult = withContext(Dispatchers.IO) {
        try {
            if (!hasInternetConnection(context)) {
                return@withContext DriveOpResult.Failure("No internet connection. Connect to Wi-Fi or mobile data to back up to Google Drive.")
            }
            withContext(Dispatchers.Main) { onProgress(10) }
            val driveEmail = store.driveAccountEmail.ifBlank { store.userEmail }
            var tok = when (val r = fetchAccessTokenBlocking(context, driveEmail)) {
                is TokenResult.Consent -> return@withContext DriveOpResult.NeedsConsent(r.intent, r.isAccountPicker)
                is TokenResult.Err -> return@withContext DriveOpResult.Failure(r.message)
                is TokenResult.Ok -> r.token
            }

            withContext(Dispatchers.Main) { onProgress(30) }
            val payload = buildEncryptedBundleBytes(store)

            withContext(Dispatchers.Main) { onProgress(55) }
            var (existingId, findErr) = findBackupFileId(tok)
            if (findErr == "HTTP_401") {
                runCatching { GoogleAuthUtil.clearToken(context, tok) }
                val refreshed = fetchAccessTokenBlocking(context, driveEmail)
                if (refreshed is TokenResult.Ok) {
                    tok = refreshed.token
                    val retry = findBackupFileId(tok)
                    existingId = retry.first
                    findErr = retry.second
                }
            }
            if (findErr != null) {
                return@withContext DriveOpResult.Failure(findErr)
            }

            withContext(Dispatchers.Main) { onProgress(80) }
            val uploadErr = uploadMultipartBackup(tok, existingId, payload)
            if (uploadErr != null) {
                return@withContext DriveOpResult.Failure(uploadErr)
            }

            store.driveBackupConnected = true
            store.lastBackupAtMs = System.currentTimeMillis()
            store.lastBackupSizeBytes = payload.size.toLong()
            withContext(Dispatchers.Main) { onProgress(100) }
            DriveOpResult.Success(
                "Backed up to private Google Drive appDataFolder (${(payload.size / 1024).coerceAtLeast(1)} KB)",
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
            if (!hasInternetConnection(context)) {
                return@withContext DriveOpResult.Failure("No internet connection for Google Drive restore.")
            }
            val driveEmail = store.driveAccountEmail.ifBlank { store.userEmail }
            var tok = when (val r = fetchAccessTokenBlocking(context, driveEmail)) {
                is TokenResult.Consent -> {
                    return@withContext if (allowConsentPrompt) {
                        DriveOpResult.NeedsConsent(r.intent, r.isAccountPicker)
                    } else {
                        DriveOpResult.Failure("Drive consent needed")
                    }
                }
                is TokenResult.Err -> return@withContext DriveOpResult.Failure(r.message)
                is TokenResult.Ok -> r.token
            }

            var (fileId, findErr) = findBackupFileId(tok)
            if (findErr == "HTTP_401") {
                runCatching { GoogleAuthUtil.clearToken(context, tok) }
                val refreshed = fetchAccessTokenBlocking(context, driveEmail)
                if (refreshed is TokenResult.Ok) {
                    tok = refreshed.token
                    val retry = findBackupFileId(tok)
                    fileId = retry.first
                    findErr = retry.second
                }
            }
            if (findErr != null) return@withContext DriveOpResult.Failure(findErr)
            if (fileId == null) return@withContext DriveOpResult.Failure("NO_BACKUP_FOUND")

            val conn = (URL("https://www.googleapis.com/drive/v3/files/$fileId?alt=media").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 25_000
                setRequestProperty("Authorization", "Bearer $tok")
            }
            val bytes = try {
                if (conn.responseCode !in 200..299) {
                    val errDetail = parseDriveApiError(conn)
                    return@withContext DriveOpResult.Failure("Drive download failed (HTTP ${conn.responseCode}): $errDetail")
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

    private fun findBackupFileId(token: String): Pair<String?, String?> {
        val url = "https://www.googleapis.com/drive/v3/files?spaces=appDataFolder&q=name%3D%27$BACKUP_FILE_NAME%27&fields=files(id,name,size,modifiedTime)"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8000
            readTimeout = 10000
            setRequestProperty("Authorization", "Bearer $token")
        }
        return try {
            val code = conn.responseCode
            if (code == 401) return null to "HTTP_401"
            if (code !in 200..299) {
                val err = parseDriveApiError(conn)
                return null to "Google Drive lookup failed (HTTP $code): $err"
            }
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val files = JSONObject(text).optJSONArray("files") ?: return null to null
            val id = if (files.length() > 0) files.getJSONObject(0).optString("id").takeIf { it.isNotBlank() } else null
            id to null
        } catch (e: Exception) {
            null to (e.localizedMessage ?: "Google Drive network lookup failed")
        } finally {
            conn.disconnect()
        }
    }

    private fun uploadMultipartBackup(token: String, existingFileId: String?, data: ByteArray): String? {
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
            val code = conn.responseCode
            if (code in 200..299) null else "Upload failed (HTTP $code): ${parseDriveApiError(conn)}"
        } catch (e: Exception) {
            e.localizedMessage ?: "Google Drive upload failed"
        } finally {
            conn.disconnect()
        }
    }

    private fun parseDriveApiError(conn: HttpURLConnection): String {
        return runCatching {
            val raw = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val errObj = JSONObject(raw).optJSONObject("error")
            errObj?.optString("message").orEmpty().ifBlank { raw.take(140) }
        }.getOrDefault("Check Google Drive API access / quota")
    }
}
