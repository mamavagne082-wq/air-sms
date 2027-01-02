package com.airhybrid.app.core

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream

/**
 * Explicit user-initiated image saving & avatar compression helpers.
 * - Android 10+ uses MediaStore Scoped Storage (no WRITE_EXTERNAL_STORAGE prompt).
 * - Android 9 and below writes to Pictures/AM Air sms (caller requests legacy permission).
 */
object MediaSaveHelper {

    fun saveImageToGallery(context: Context, sourceFile: File, displayName: String? = null): Boolean {
        if (!sourceFile.exists() || sourceFile.length() == 0L) return false
        val safeName = (displayName?.takeIf { it.isNotBlank() } ?: sourceFile.name)
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val fileName = if (safeName.contains('.')) safeName else "$safeName.jpg"
        val mime = when {
            fileName.endsWith(".png", ignoreCase = true) -> "image/png"
            fileName.endsWith(".webp", ignoreCase = true) -> "image/webp"
            else -> "image/jpeg"
        }

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, mime)
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/AM Air sms")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return false
                resolver.openOutputStream(uri)?.use { out ->
                    sourceFile.inputStream().use { input -> input.copyTo(out) }
                } ?: return false
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                true
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    "AM Air sms"
                ).apply { mkdirs() }
                val dest = File(dir, "${System.currentTimeMillis()}_$fileName")
                sourceFile.inputStream().use { input ->
                    FileOutputStream(dest).use { out -> input.copyTo(out) }
                }
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Lightweight WebP story compression (~75% quality, max 1080px) so Story images upload
     * quickly and consume minimal RAM/disk on all devices.
     */
    fun compressStoryImage(bytes: ByteArray, maxDim: Int = 1080, quality: Int = 75): ByteArray {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / sample > maxDim * 2 || bounds.outHeight / sample > maxDim * 2) {
                sample *= 2
            }
            val decoded = BitmapFactory.decodeByteArray(
                bytes,
                0,
                bytes.size,
                BitmapFactory.Options().apply { inSampleSize = sample }
            ) ?: return bytes

            val scale = minOf(1f, maxDim.toFloat() / maxOf(decoded.width, decoded.height).toFloat())
            val outBmp = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    decoded,
                    (decoded.width * scale).toInt().coerceAtLeast(1),
                    (decoded.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else decoded

            val baos = java.io.ByteArrayOutputStream()
            val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }
            outBmp.compress(fmt, quality, baos)
            if (outBmp !== decoded) outBmp.recycle()
            decoded.recycle()
            baos.toByteArray()
        } catch (_: Exception) {
            compressImageForOffline(bytes, maxDim, quality)
        }
    }

    /**
     * Fast chat photo compression (max 1080px, 75% quality WebP with JPEG fallback).
     */
    fun compressChatPhoto(bytes: ByteArray, maxDim: Int = 1080, quality: Int = 75): ByteArray =
        compressStoryImage(bytes, maxDim, quality)

    /**
     * Fast offline image compression: resizes to max 720px & compresses JPEG (~50-80 KB)
     * so photos transmit rapidly over LAN / Nearby Mesh without stalling the pending queue.
     */
    fun compressImageForOffline(bytes: ByteArray, maxDim: Int = 720, quality: Int = 62): ByteArray {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / sample > maxDim * 2 || bounds.outHeight / sample > maxDim * 2) {
                sample *= 2
            }
            val decoded = BitmapFactory.decodeByteArray(
                bytes,
                0,
                bytes.size,
                BitmapFactory.Options().apply { inSampleSize = sample }
            ) ?: return bytes

            val scale = minOf(1f, maxDim.toFloat() / maxOf(decoded.width, decoded.height).toFloat())
            val outBmp = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    decoded,
                    (decoded.width * scale).toInt().coerceAtLeast(1),
                    (decoded.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else decoded

            val baos = java.io.ByteArrayOutputStream()
            outBmp.compress(Bitmap.CompressFormat.JPEG, quality, baos)
            if (outBmp !== decoded) outBmp.recycle()
            decoded.recycle()
            baos.toByteArray()
        } catch (_: Exception) {
            bytes
        }
    }

    /**
     * Resizes & compresses a picked/captured image to max 512x512 JPEG for Profile DP.
     */
    fun saveResizedAvatar(bytes: ByteArray, targetFile: File, maxDim: Int = 512): Boolean {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / sample > maxDim * 2 || bounds.outHeight / sample > maxDim * 2) {
                sample *= 2
            }
            val decoded = BitmapFactory.decodeByteArray(
                bytes,
                0,
                bytes.size,
                BitmapFactory.Options().apply { inSampleSize = sample }
            ) ?: return false

            val scale = minOf(1f, maxDim.toFloat() / maxOf(decoded.width, decoded.height).toFloat())
            val outBmp = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    decoded,
                    (decoded.width * scale).toInt().coerceAtLeast(1),
                    (decoded.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else {
                decoded
            }

            FileOutputStream(targetFile).use { out ->
                outBmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
                out.flush()
            }
            if (outBmp !== decoded) outBmp.recycle()
            decoded.recycle()
            true
        } catch (_: Exception) {
            false
        }
    }
}
