package com.airhybrid.app.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class OtpResult(
    val success: Boolean,
    val message: String
)

/**
 * 2-step Gmail OTP login & sign-up client backed by Google Apps Script Web App.
 *
 * Replace OTP_SCRIPT_URL with your deployed Apps Script Web App URL:
 *   https://script.google.com/macros/s/<DEPLOYMENT_ID>/exec
 *
 * Expected POST JSON contract:
 *   1) Send code:   { "action": "send", "email": "user@gmail.com" }
 *      Response:    { "success": true, "message": "OTP sent" }
 *   2) Verify code: { "action": "verify", "email": "user@gmail.com", "otp": "123456" }
 *      Response:    { "success": true, "message": "Verified" }
 */
object OtpAuthManager {

    const val OTP_SCRIPT_URL =
        "https://script.google.com/macros/s/AKfycbyGoTTfQTyX999_8Mbz3XCr4hKOilepzuo_wNIdk9nz1-j3T2LNiqqFYP_YnOhLLqVs/exec"
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000

    fun isConfigured(): Boolean =
        OTP_SCRIPT_URL.startsWith("https://") && !OTP_SCRIPT_URL.contains("YOUR_APPS_SCRIPT")

    suspend fun sendOtp(email: String): OtpResult = withContext(Dispatchers.IO) {
        if (!isConfigured()) {
            return@withContext OtpResult(
                false,
                "Apps Script URL not configured yet. Set OTP_SCRIPT_URL in OtpAuthManager.kt."
            )
        }
        val payload = JSONObject().apply {
            put("action", "send")
            put("email", email.trim().lowercase())
        }
        postToAppsScript(payload)
    }

    suspend fun verifyOtp(email: String, otp: String): OtpResult = withContext(Dispatchers.IO) {
        if (!isConfigured()) {
            return@withContext OtpResult(
                false,
                "Apps Script URL not configured yet. Set OTP_SCRIPT_URL in OtpAuthManager.kt."
            )
        }
        val payload = JSONObject().apply {
            put("action", "verify")
            put("email", email.trim().lowercase())
            put("otp", otp.trim())
        }
        postToAppsScript(payload)
    }

    private fun postToAppsScript(payload: JSONObject): OtpResult {
        var conn: HttpURLConnection? = null
        return try {
            val bodyBytes = payload.toString().toByteArray(Charsets.UTF_8)
            conn = (URL(OTP_SCRIPT_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                instanceFollowRedirects = false // Apps Script POST redirects to GET on googleusercontent
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                setFixedLengthStreamingMode(bodyBytes.size)
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Accept", "application/json")
            }

            conn.outputStream.use { out ->
                out.write(bodyBytes)
                out.flush()
            }

            var code = conn.responseCode
            val responseBody: String

            // Follow Google Apps Script 302/303 redirect via GET to read JSON body
            if (code in 301..303 || code == 307 || code == 308) {
                val redirectUrl = conn.getHeaderField("Location")
                conn.disconnect()
                if (!redirectUrl.isNullOrBlank()) {
                    conn = (URL(redirectUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        instanceFollowRedirects = true
                        connectTimeout = CONNECT_TIMEOUT_MS
                        readTimeout = READ_TIMEOUT_MS
                        setRequestProperty("Accept", "application/json")
                    }
                    code = conn.responseCode
                }
            }

            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            responseBody = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()

            if (code !in 200..299) {
                return OtpResult(false, "Server error ($code). Please try again.")
            }

            val trimmed = responseBody.trimStart()
            if (!trimmed.startsWith("{")) {
                return OtpResult(
                    false,
                    "OTP server did not return JSON. Please verify the Apps Script deployment."
                )
            }

            val json = JSONObject(trimmed)
            val ok = json.optBoolean("success", false)
            val msg = json.optString("message", if (ok) "Done" else "Verification failed")
            OtpResult(ok, msg)
        } catch (e: Exception) {
            OtpResult(false, "Network error: ${e.localizedMessage ?: "check internet connection"}")
        } finally {
            conn?.disconnect()
        }
    }
}
