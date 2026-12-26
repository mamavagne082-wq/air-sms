package com.airhybrid.app.core

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONObject

/**
 * Pure-Java ZXing QR generator for offline friend add (no Google Vision bloat).
 */
object QrHelper {

    fun buildUserQrPayload(
        deviceId: String,
        username: String,
        displayName: String,
        @Suppress("UNUSED_PARAMETER") email: String = "",
        userId: String = ""
    ): String = JSONObject().apply {
        put("proto", "AM_AIR_SMS_QR_V1")
        put("id", deviceId)
        put("userId", userId)
        put("username", username)
        put("name", displayName)
        // Strict privacy: NEVER include Gmail/email or phone in peer-facing QR payload
    }.toString()

    fun parseUserQrPayload(raw: String): Peer? {
        return runCatching {
            val obj = JSONObject(raw.trim())
            if (obj.optString("proto") != "AM_AIR_SMS_QR_V1") return null
            val id = obj.optString("id").takeIf { it.isNotBlank() } ?: return null
            Peer(
                id = id,
                name = obj.optString("name", id.take(8)),
                username = obj.optString("username", ""),
                userId = obj.optString("userId", ""),
                lastSeen = System.currentTimeMillis(),
                isAccepted = false
            )
        }.getOrNull()
    }

    fun generateQrBitmap(content: String, sizePx: Int = 520): Bitmap? {
        return runCatching {
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
            val pixels = IntArray(sizePx * sizePx)
            for (y in 0 until sizePx) {
                val offset = y * sizePx
                for (x in 0 until sizePx) {
                    pixels[offset + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
                }
            }
            Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).apply {
                setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
            }
        }.getOrNull()
    }
}
