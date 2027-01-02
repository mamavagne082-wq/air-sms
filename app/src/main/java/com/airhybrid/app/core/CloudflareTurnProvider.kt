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
    private const val CREDENTIAL_TTL_SEC = 86400
    private const val HTTP_TIMEOUT_MS = 4500

    data class TurnFetchResult(
        val iceServers: List<PeerConnection.IceServer>,
        val hasCloudflareTurn: Boolean,
        val diagnosticLabel: String
    )

    private val mutex = Mutex()

    @Volatile
    private var cachedServers: List<PeerConnection.IceServer> = emptyList()

    @Volatile
    private var cachedHasTurn: Boolean = false

    @Volatile
    var lastDiagnostic: String = "TURN: Initializing"
        private set

    @Volatile
    private var cachedAtMs: Long = 0L

    fun prefetchAsync(scope: CoroutineScope) {
        if (hasValidCache()) return
        if (BuildConfig.CLOUDFLARE_TURN_KEY_ID.isBlank() || BuildConfig.CLOUDFLARE_TURN_API_TOKEN.isBlank()) {
            lastDiagnostic = "TURN: Missing Key"
            return
        }
        scope.launch(Dispatchers.IO) {
            runCatching { getIceServersWithDiagnostics() }
        }
    }

    suspend fun getIceServers(): List<PeerConnection.IceServer> =
        getIceServersWithDiagnostics().iceServers

    suspend fun getIceServersWithDiagnostics(): TurnFetchResult {
        if (hasValidCache()) {
            return TurnFetchResult(cachedServers, cachedHasTurn, lastDiagnostic)
        }

        return mutex.withLock {
            if (hasValidCache()) {
                return@withLock TurnFetchResult(cachedServers, cachedHasTurn, lastDiagnostic)
            }
            val keyId = BuildConfig.CLOUDFLARE_TURN_KEY_ID.trim()
            val token = BuildConfig.CLOUDFLARE_TURN_API_TOKEN.trim()
            if (keyId.isEmpty() || token.isEmpty()) {
                lastDiagnostic = "TURN: Missing Key (STUN only)"
                Log.w(TAG, lastDiagnostic)
                val fb = getFallbackIceServers()
                return@withLock TurnFetchResult(fb, false, lastDiagnostic)
            }

            var fetched: List<PeerConnection.IceServer> = emptyList()
            var statusNote = "TURN: Unavailable"
            for (attempt in 1..2) {
                val (list, note) = withContext(Dispatchers.IO) { fetchCloudflareIceServers(keyId, token) }
                statusNote = note
                if (list.isNotEmpty()) {
                    fetched = list
                    break
                }
            }

            if (fetched.isNotEmpty()) {
                val merged = (fetched + buildStunFallbackServers()).distinctBy { it.urls to it.username }
                val hasRelay = fetched.any { srv ->
                    srv.urls.any { it.startsWith("turn:", true) || it.startsWith("turns:", true) }
                }
                cachedServers = merged
                cachedHasTurn = hasRelay
                cachedAtMs = System.currentTimeMillis()
                lastDiagnostic = if (hasRelay) "TURN: OK" else "STUN: OK ($statusNote)"
                Log.d(TAG, "$lastDiagnostic servers=${merged.size}")
                TurnFetchResult(merged, hasRelay, lastDiagnostic)
            } else {
                lastDiagnostic = statusNote
                Log.w(TAG, "$lastDiagnostic — falling back to STUN")
                TurnFetchResult(getFallbackIceServers(), false, lastDiagnostic)
            }
        }
    }

    fun getFallbackIceServers(): List<PeerConnection.IceServer> {
        val cfg = StunHelper.currentIceConfig()
        val list = mutableListOf<PeerConnection.IceServer>()
        if (cfg.turnUrl.isNotBlank() && cfg.turnUsername.isNotBlank() && cfg.turnCredential.isNotBlank()) {
            val builder = PeerConnection.IceServer.builder(cfg.turnUrl)
                .setUsername(cfg.turnUsername)
                .setPassword(cfg.turnCredential)
            list.add(builder.createIceServer())
        }
        list.addAll(buildStunFallbackServers())
        return list
    }

    /**
     * Filters ICE servers down to ONLY TURN / TURNS relay entries (preserving credentials and
     * TCP/TLS 443 priority) so callers can fall back to `IceTransportsType.RELAY` cleanly.
     */
    fun relayOnlyIceServers(servers: List<PeerConnection.IceServer>): List<PeerConnection.IceServer> {
        val relay = servers.filter { srv ->
            srv.urls.any { it.startsWith("turn:", true) || it.startsWith("turns:", true) }
        }
        return relay.ifEmpty { servers }
    }

    private fun buildStunFallbackServers(): List<PeerConnection.IceServer> =
        StunHelper.currentIceConfig().urls.map { url ->
            PeerConnection.IceServer.builder(url).createIceServer()
        }

    private fun hasValidCache(): Boolean =
        cachedServers.isNotEmpty() && (System.currentTimeMillis() - cachedAtMs) < CACHE_TTL_MS

    private fun fetchCloudflareIceServers(
        keyId: String,
        token: String
    ): Pair<List<PeerConnection.IceServer>, String> {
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
                Log.w(TAG, "Cloudflare TURN HTTP $code")
                return emptyList<PeerConnection.IceServer>() to "TURN: HTTP $code"
            }
            val raw = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val parsed = parseIceServersResponse(raw)
            if (parsed.isEmpty()) {
                emptyList<PeerConnection.IceServer>() to "TURN: Empty Response"
            } else {
                parsed to "TURN: OK"
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cloudflare TURN fetch failed (${e.message})")
            emptyList<PeerConnection.IceServer>() to "TURN: ${e.javaClass.simpleName}"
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

            // Keep STUN URLs separate from TURN/TURNS URLs with credentials so WebRTC parser
            // never rejects mixed schemes, and guarantee 443 TLS / 80 TCP cellular fallbacks.
            val stunUrls = urls.filter { it.startsWith("stun:", ignoreCase = true) }
            val turnUrls = urls.filter {
                it.startsWith("turn:", ignoreCase = true) || it.startsWith("turns:", ignoreCase = true)
            }.toMutableList()

            if (turnUrls.isNotEmpty() && username.isNotEmpty() && credential.isNotEmpty()) {
                val hasCloudflareHost = turnUrls.any { it.contains("turn.cloudflare.com", ignoreCase = true) }
                if (hasCloudflareHost) {
                    val extras = listOf(
                        "turns:turn.cloudflare.com:443?transport=tcp",
                        "turns:turn.cloudflare.com:5349?transport=tcp",
                        "turn:turn.cloudflare.com:3478?transport=tcp",
                        "turn:turn.cloudflare.com:80?transport=tcp",
                        "turn:turn.cloudflare.com:3478?transport=udp"
                    )
                    extras.forEach { extra ->
                        if (turnUrls.none { it.equals(extra, ignoreCase = true) }) {
                            turnUrls.add(extra)
                        }
                    }
                }
                // Keep EVERY returned turns:/turn: URL, prioritizing TCP/TLS (443, 5349, 3478 TCP)
                // ahead of UDP 3478 so Bangladesh mobile carrier CGNAT connects without stalling.
                val prioritizedTurnUrls = turnUrls.distinct().sortedBy { url ->
                    val low = url.lowercase()
                    when {
                        low.startsWith("turns:") && low.contains(":443") -> 0
                        low.startsWith("turns:") && low.contains(":5349") -> 1
                        low.startsWith("turns:") && low.contains("transport=tcp") -> 2
                        low.startsWith("turn:") && low.contains("transport=tcp") && low.contains(":3478") -> 3
                        low.startsWith("turn:") && low.contains("transport=tcp") && low.contains(":80") -> 4
                        low.startsWith("turn:") && low.contains("transport=tcp") -> 5
                        low.startsWith("turn:") && low.contains("transport=udp") -> 6
                        else -> 7
                    }
                }
                // Pass prioritized TURN/TURNS URLs first so libwebrtc allocates TCP/TLS 443/5349 relays immediately.
                out.add(
                    PeerConnection.IceServer.builder(prioritizedTurnUrls)
                        .setUsername(username)
                        .setPassword(credential)
                        .createIceServer()
                )
            }
            if (stunUrls.isNotEmpty()) {
                out.add(PeerConnection.IceServer.builder(stunUrls).createIceServer())
            }
            if (turnUrls.isEmpty() && stunUrls.isEmpty()) {
                val builder = PeerConnection.IceServer.builder(urls)
                if (username.isNotEmpty()) builder.setUsername(username)
                if (credential.isNotEmpty()) builder.setPassword(credential)
                out.add(builder.createIceServer())
            }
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
