package com.airhybrid.app.core

import android.util.Log
import com.airhybrid.app.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.PeerConnection
import java.net.HttpURLConnection
import java.net.URL

/**
 * Dynamic Cloudflare Realtime TURN (`turn.cloudflare.com`) credential fetcher with 45-minute memory cache
 * and seamless Google STUN + public TURN fallback so calls always start immediately.
 */
object CloudflareTurnProvider {

    private const val TAG = "CloudflareTurn"
    private const val CACHE_TTL_MS = 45L * 60L * 1000L // 45 minutes
    private const val CREDENTIAL_TTL_SEC = 3600
    private const val HTTP_TIMEOUT_MS = 3000

    private val mutex = Mutex()

    @Volatile
    private var cachedServers: List<PeerConnection.IceServer> = emptyList()

    @Volatile
    private var cachedAtMs: Long = 0L

    fun prefetchAsync(scope: CoroutineScope) {
        if (hasValidCache()) return
        if (BuildConfig.CLOUDFLARE_TURN_KEY_ID.isBlank() || BuildConfig.CLOUDFLARE_TURN_API_TOKEN.isBlank()) {
            return
        }
        scope.launch(Dispatchers.IO) {
            runCatching { getIceServers() }
        }
    }

    suspend fun getIceServers(): List<PeerConnection.IceServer> {
        if (hasValidCache()) return cachedServers

        return mutex.withLock {
            if (hasValidCache()) return@withLock cachedServers
            val keyId = BuildConfig.CLOUDFLARE_TURN_KEY_ID.trim()
            val token = BuildConfig.CLOUDFLARE_TURN_API_TOKEN.trim()
            val fetched = if (keyId.isNotEmpty() && token.isNotEmpty()) {
                withContext(Dispatchers.IO) { fetchCloudflareIceServers(keyId, token) }
            } else {
                emptyList()
            }

            if (fetched.isNotEmpty()) {
                val merged = (buildStunFallbackServers() + fetched).distinctBy { it.urls to it.username }
                cachedServers = merged
                cachedAtMs = System.currentTimeMillis()
                merged
            } else {
                getFallbackIceServers()
            }
        }
    }

    fun getFallbackIceServers(): List<PeerConnection.IceServer> {
        val cfg = StunHelper.currentIceConfig()
        val list = mutableListOf<PeerConnection.IceServer>()
        list.addAll(buildStunFallbackServers())
        cfg.turnUrls.forEach { url ->
            list.add(PeerConnection.IceServer.builder(url).createIceServer())
        }
        if (cfg.turnUrl.isNotBlank()) {
            val builder = PeerConnection.IceServer.builder(cfg.turnUrl)
            if (cfg.turnUsername.isNotBlank()) builder.setUsername(cfg.turnUsername)
            if (cfg.turnCredential.isNotBlank()) builder.setPassword(cfg.turnCredential)
            list.add(builder.createIceServer())
        }
        return list
    }

    private fun buildStunFallbackServers(): List<PeerConnection.IceServer> =
        StunHelper.currentIceConfig().urls.map { url ->
            PeerConnection.IceServer.builder(url).createIceServer()
        }

    private fun hasValidCache(): Boolean =
        cachedServers.isNotEmpty() && (System.currentTimeMillis() - cachedAtMs) < CACHE_TTL_MS

    private fun fetchCloudflareIceServers(keyId: String, token: String): List<PeerConnection.IceServer> {
        var conn: HttpURLConnection? = null
        return try {
            val endpoint =
                "https://rtc.live.cloudflare.com/v1/turn/keys/$keyId/credentials/generate-ice-servers"
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                useCaches = false
                connectTimeout = HTTP_TIMEOUT_MS
                readTimeout = HTTP_TIMEOUT_MS
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("User-Agent", "AM-Air-sms-Android")
            }
            val body = """{"ttl":$CREDENTIAL_TTL_SEC}""".toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(body) }

            val code = conn.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "Cloudflare TURN HTTP $code; using fallback STUN/TURN")
                return emptyList()
            }
            val raw = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            parseIceServersResponse(raw)
        } catch (e: Exception) {
            Log.w(TAG, "Cloudflare TURN fetch skipped/failed (${e.message}); using fallback STUN/TURN")
            emptyList()
        } finally {
            conn?.disconnect()
        }
    }

    private fun parseIceServersResponse(rawJson: String): List<PeerConnection.IceServer> {
        val root = JSONObject(rawJson)
        val rawIce = root.opt("iceServers") ?: return emptyList()
        val array = when (rawIce) {
            is JSONArray -> rawIce
            is JSONObject -> JSONArray().apply { put(rawIce) }
            else -> return emptyList()
        }
        val out = mutableListOf<PeerConnection.IceServer>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val urls = extractUrls(obj)
            if (urls.isEmpty()) continue
            val username = obj.optString("username", "").trim()
            val credential = obj.optString("credential", "").trim()
            val builder = PeerConnection.IceServer.builder(urls)
            if (username.isNotEmpty()) builder.setUsername(username)
            if (credential.isNotEmpty()) builder.setPassword(credential)
            out.add(builder.createIceServer())
        }
        return out
    }

    private fun extractUrls(obj: JSONObject): List<String> {
        val urlsField = obj.opt("urls") ?: return emptyList()
        return when (urlsField) {
            is String -> listOf(urlsField.trim()).filter { it.isNotEmpty() }
            is JSONArray -> buildList {
                for (j in 0 until urlsField.length()) {
                    val u = urlsField.optString(j, "").trim()
                    if (u.isNotEmpty()) add(u)
                }
            }
            else -> emptyList()
        }
    }
}
