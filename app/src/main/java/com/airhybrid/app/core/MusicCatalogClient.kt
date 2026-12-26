package com.airhybrid.app.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

data class OnlineTrack(
    val trackId: Long,
    val title: String,
    val artist: String,
    val artworkUrl: String,
    val previewUrl: String
)

data class MusicClipSelection(
    val title: String,
    val artist: String,
    val artworkUrl: String,
    val previewUrl: String,
    val clipStartMs: Int,
    val clipDurationMs: Int
)

/**
 * Keyless copyright-safe 30-second audio preview search powered by the public iTunes Search API.
 * Never bundles heavy MP3 files inside the APK.
 */
object MusicCatalogClient {

    private val artCache = ConcurrentHashMap<String, Bitmap>()

    suspend fun searchTracks(query: String): List<OnlineTrack> = withContext(Dispatchers.IO) {
        val clean = query.trim().ifBlank { "top hits 2025" }
        var conn: HttpURLConnection? = null
        try {
            val encoded = URLEncoder.encode(clean, "UTF-8")
            val url = "https://itunes.apple.com/search?term=$encoded&media=music&entity=song&limit=25"
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 7000
                readTimeout = 10000
                setRequestProperty("User-Agent", "AM-Air-sms-Android")
            }
            if (conn.responseCode !in 200..299) return@withContext emptyList()
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val results = JSONObject(body).optJSONArray("results") ?: return@withContext emptyList()
            buildList {
                for (i in 0 until results.length()) {
                    val o = results.optJSONObject(i) ?: continue
                    val title = o.optString("trackName", "").trim()
                    val artist = o.optString("artistName", "").trim()
                    val preview = o.optString("previewUrl", "").trim()
                    val art = o.optString("artworkUrl100", "").ifBlank { o.optString("artworkUrl60", "") }
                    val id = o.optLong("trackId", i.toLong())
                    if (title.isNotEmpty() && preview.startsWith("https://")) {
                        add(OnlineTrack(id, title, artist, art, preview))
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        } finally {
            conn?.disconnect()
        }
    }

    suspend fun loadArtwork(url: String): Bitmap? = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext null
        artCache[url]?.let { return@withContext it }
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 7000
            }
            if (conn.responseCode !in 200..299) return@withContext null
            val bmp = conn.inputStream.use { BitmapFactory.decodeStream(it) } ?: return@withContext null
            if (artCache.size > 60) artCache.clear()
            artCache[url] = bmp
            bmp
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
