package com.airhybrid.app.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.view.View
import android.widget.ImageView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Lightweight, zero-bloat Memory + Disk Bitmap Cache with automatic power-of-2 downsampling.
 * - Eliminates main-thread BitmapFactory.decodeFile lag during RecyclerView scrolling.
 * - Caps RAM footprint (~8-16 MB) so low-RAM 32-bit (`armeabi-v7a`, Android 7+) devices never OOM.
 */
object ImageCacheHelper {

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val memoryCache: LruCache<String, Bitmap> by lazy {
        val maxKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt()
        val cacheKb = (maxKb / 10).coerceIn(4 * 1024, 16 * 1024)
        object : LruCache<String, Bitmap>(cacheKb) {
            override fun sizeOf(key: String, value: Bitmap): Int =
                (value.byteCount / 1024).coerceAtLeast(1)
        }
    }

    fun getCached(key: String): Bitmap? = memoryCache.get(key)

    fun invalidatePath(path: String) {
        if (path.isBlank()) return
        val snapshot = memoryCache.snapshot().keys.toList()
        snapshot.filter { it.startsWith("file:$path#") }.forEach { memoryCache.remove(it) }
    }

    /**
     * Loads a local image file into [imageView] with LruCache hit fast-path and off-UI-thread
     * downsampling on miss. Guarantees recycled ViewHolders never show stale images via tag match.
     */
    fun loadFileAsync(
        imageView: ImageView,
        fallbackView: View? = null,
        filePath: String,
        reqW: Int = 160,
        reqH: Int = 160
    ) {
        val clean = filePath.trim()
        if (clean.isEmpty()) {
            imageView.tag = null
            imageView.setImageDrawable(null)
            imageView.visibility = View.GONE
            fallbackView?.visibility = View.VISIBLE
            return
        }

        val cacheKey = "file:$clean#${reqW}x$reqH"
        val cached = memoryCache.get(cacheKey)
        if (cached != null && !cached.isRecycled) {
            imageView.tag = cacheKey
            imageView.setImageBitmap(cached)
            imageView.visibility = View.VISIBLE
            fallbackView?.visibility = View.GONE
            return
        }

        imageView.tag = cacheKey
        imageView.visibility = View.GONE
        fallbackView?.visibility = View.VISIBLE

        ioScope.launch {
            val bmp = decodeSampledFile(clean, reqW, reqH)
            if (bmp != null) {
                memoryCache.put(cacheKey, bmp)
            }
            withContext(Dispatchers.Main) {
                if (imageView.tag == cacheKey && bmp != null && !bmp.isRecycled) {
                    imageView.setImageBitmap(bmp)
                    imageView.visibility = View.VISIBLE
                    fallbackView?.visibility = View.GONE
                }
            }
        }
    }

    fun decodeSampledFile(path: String, reqW: Int, reqH: Int): Bitmap? {
        val f = File(path)
        if (!f.exists() || f.length() <= 0L) return null
        return runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, opts)
            var inSample = 1
            if (opts.outHeight > reqH || opts.outWidth > reqW) {
                val halfH = opts.outHeight / 2
                val halfW = opts.outWidth / 2
                while (halfH / inSample >= reqH && halfW / inSample >= reqW) {
                    inSample *= 2
                }
            }
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply {
                inSampleSize = inSample
                inPreferredConfig = Bitmap.Config.RGB_565
            })
        }.getOrNull()
    }

    suspend fun loadUrlBitmap(
        url: String,
        context: Context? = null,
        reqW: Int = 256,
        reqH: Int = 256
    ): Bitmap? = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext null
        val key = "url:$url#${reqW}x$reqH"
        memoryCache.get(key)?.takeIf { !it.isRecycled }?.let { return@withContext it }

        val cacheDir = context?.applicationContext?.cacheDir?.let { File(it, "img_cache").apply { mkdirs() } }
        val fileHash = CryptoManager.sha256(url.toByteArray(Charsets.UTF_8))
            .take(12).joinToString("") { "%02x".format(it) }
        val diskFile = cacheDir?.let { File(it, "$fileHash.jpg") }

        if (diskFile != null && diskFile.exists() && diskFile.length() > 0L) {
            val diskBmp = decodeSampledFile(diskFile.absolutePath, reqW, reqH)
            if (diskBmp != null) {
                memoryCache.put(key, diskBmp)
                return@withContext diskBmp
            }
        }

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 7000
            }
            if (conn.responseCode !in 200..299) return@withContext null
            val bytes = conn.inputStream.use { it.readBytes() }
            if (bytes.isEmpty()) return@withContext null

            if (diskFile != null) {
                runCatching {
                    FileOutputStream(diskFile).use { out -> out.write(bytes) }
                }
                pruneDiskCache(cacheDir)
            }

            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            var inSample = 1
            if (opts.outHeight > reqH || opts.outWidth > reqW) {
                val halfH = opts.outHeight / 2
                val halfW = opts.outWidth / 2
                while (halfH / inSample >= reqH && halfW / inSample >= reqW) {
                    inSample *= 2
                }
            }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
                inSampleSize = inSample
                inPreferredConfig = Bitmap.Config.RGB_565
            }) ?: return@withContext null
            memoryCache.put(key, bmp)
            bmp
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun pruneDiskCache(dir: File) {
        runCatching {
            val files = dir.listFiles() ?: return
            if (files.size > 100) {
                files.sortedBy { it.lastModified() }.take(files.size - 80).forEach { it.delete() }
            }
        }
    }
}
