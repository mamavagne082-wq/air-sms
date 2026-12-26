package com.airhybrid.app.core

import org.json.JSONObject
import java.util.UUID

enum class RouteMode {
    ONLINE,
    LAN,
    MESH
}

enum class MessageStatus {
    PENDING,
    SENT,
    DELIVERED
}

enum class PacketType {
    TEXT,
    VOICE,
    IMAGE,
    FILE,
    CALL_SIGNAL,
    ACK,
    HANDSHAKE,
    AVATAR_SYNC,
    MESSAGE_EDIT,
    MESSAGE_DELETE,
    HAVE_IDS,
    FILE_CHUNK,
    CHUNK_NACK
}

enum class AppTheme(val id: String, val label: String) {
    MIDNIGHT("midnight", "Midnight"),
    OBSIDIAN("obsidian", "Obsidian"),
    ARCTIC("arctic", "Arctic"),
    OCEAN("ocean", "Ocean");

    companion object {
        fun fromId(id: String?): AppTheme =
            values().firstOrNull { it.id == id } ?: MIDNIGHT
    }
}

data class HybridPacket(
    val messageId: String = UUID.randomUUID().toString(),
    val senderId: String,
    val receiverId: String,
    val encryptedPayload: String,
    val ttl: Int = MAX_TTL,
    val timestamp: Long = System.currentTimeMillis(),
    val type: PacketType = PacketType.TEXT,
    val senderName: String = "",
    val senderUsername: String = "",
    val senderEmail: String = "",
    val senderPublicKey: String = "",
    val mimeType: String = "",
    val fileName: String = "",
    val hopCount: Int = 0
) {
    fun nextHop(): HybridPacket = copy(
        ttl = (ttl - 1).coerceAtLeast(0),
        hopCount = hopCount + 1
    )

    fun toJson(): String {
        val obj = JSONObject()
        obj.put("messageId", messageId)
        obj.put("senderId", senderId)
        obj.put("receiverId", receiverId)
        obj.put("encryptedPayload", encryptedPayload)
        obj.put("ttl", ttl)
        obj.put("timestamp", timestamp)
        obj.put("type", type.name)
        if (senderName.isNotEmpty()) obj.put("senderName", senderName)
        if (senderUsername.isNotEmpty()) obj.put("senderUsername", senderUsername)
        if (senderEmail.isNotEmpty()) obj.put("senderEmail", senderEmail)
        if (senderPublicKey.isNotEmpty()) obj.put("senderPublicKey", senderPublicKey)
        if (mimeType.isNotEmpty()) obj.put("mimeType", mimeType)
        if (fileName.isNotEmpty()) obj.put("fileName", fileName)
        obj.put("hopCount", hopCount)
        return obj.toString()
    }

    companion object {
        const val MAX_TTL = 25
        const val BROADCAST_RECEIVER = "*"

        fun fromJson(json: String): HybridPacket? {
            return try {
                val obj = JSONObject(json)
                val typeStr = obj.optString("type", PacketType.TEXT.name)
                val type = try {
                    PacketType.valueOf(typeStr)
                } catch (_: IllegalArgumentException) {
                    PacketType.TEXT
                }
                HybridPacket(
                    messageId = obj.getString("messageId"),
                    senderId = obj.getString("senderId"),
                    receiverId = obj.getString("receiverId"),
                    encryptedPayload = obj.getString("encryptedPayload"),
                    ttl = obj.optInt("ttl", MAX_TTL),
                    timestamp = obj.optLong("timestamp", System.currentTimeMillis()),
                    type = type,
                    senderName = obj.optString("senderName", ""),
                    senderUsername = obj.optString("senderUsername", ""),
                    senderEmail = obj.optString("senderEmail", ""),
                    senderPublicKey = obj.optString("senderPublicKey", ""),
                    mimeType = obj.optString("mimeType", ""),
                    fileName = obj.optString("fileName", ""),
                    hopCount = obj.optInt("hopCount", 0)
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}

data class Peer(
    val id: String,
    val name: String,
    val lastSeen: Long = System.currentTimeMillis(),
    val route: RouteMode = RouteMode.MESH,
    val address: String = "",
    val port: Int = 0,
    val publicKeyBase64: String = "",
    val isBlocked: Boolean = false,
    val unreadCount: Int = 0,
    val email: String = "",
    val username: String = "",
    val lastMessagePreview: String = "",
    val lastMessageTime: Long = 0L,
    val lastMessageOutgoing: Boolean = false,
    val lastMessageDelivered: Boolean = false,
    val isFavorite: Boolean = false,
    val isGroup: Boolean = false,
    val isAccepted: Boolean = false,
    val lanIp: String = "",
    val meshEndpointId: String = "",
    val avatarPath: String = "",
    val nickname: String = ""
) {
    fun displayTitle(): String = nickname.ifBlank { name.ifBlank { username.ifBlank { id.take(8) } } }

    fun canonicalConversationKey(): String {
        val u = username.trim().lowercase().removePrefix("@").replace(Regex("[^a-z0-9._]"), "")
        if (u.isNotEmpty()) return u
        val e = email.trim().lowercase()
        if (e.isNotEmpty()) return e
        val cleanName = name.trim().lowercase().replace(Regex("\\s+"), "")
        if (cleanName.isNotEmpty() && !cleanName.startsWith("nearbydevice") && !cleanName.startsWith("user")) {
            return cleanName
        }
        return id.trim().lowercase().removePrefix("@")
    }

    fun canonicalKey(): String = canonicalConversationKey()
}

data class CallLogEntry(
    val id: String,
    val peerId: String,
    val peerName: String,
    val isVideo: Boolean,
    val isOutgoing: Boolean,
    val timestamp: Long = System.currentTimeMillis(),
    val routeMode: RouteMode = RouteMode.MESH
)

data class ChatMessage(
    val id: String,
    val peerId: String,
    val senderId: String,
    val isOutgoing: Boolean,
    val type: PacketType,
    val text: String = "",
    val attachmentPath: String = "",
    val attachmentName: String = "",
    val mimeType: String = "",
    val timestamp: Long = System.currentTimeMillis(),
    val routeMode: RouteMode = RouteMode.MESH,
    val delivered: Boolean = false,
    val edited: Boolean = false,
    val deleted: Boolean = false,
    val deliveryStatus: MessageStatus = if (delivered) MessageStatus.DELIVERED else MessageStatus.SENT
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("peerId", peerId)
        put("senderId", senderId)
        put("isOutgoing", isOutgoing)
        put("type", type.name)
        put("text", text)
        put("attachmentPath", attachmentPath)
        put("attachmentName", attachmentName)
        put("mimeType", mimeType)
        put("timestamp", timestamp)
        put("routeMode", routeMode.name)
        put("delivered", delivered)
        put("edited", edited)
        put("deleted", deleted)
        put("status", deliveryStatus.name)
    }

    companion object {
        fun fromJson(obj: JSONObject): ChatMessage? {
            return try {
                val deliveredVal = obj.optBoolean("delivered", false)
                val statusStr = obj.optString("status", if (deliveredVal) "DELIVERED" else "SENT")
                val statusVal = runCatching { MessageStatus.valueOf(statusStr) }
                    .getOrDefault(if (deliveredVal) MessageStatus.DELIVERED else MessageStatus.SENT)
                ChatMessage(
                    id = obj.getString("id"),
                    peerId = obj.getString("peerId"),
                    senderId = obj.getString("senderId"),
                    isOutgoing = obj.getBoolean("isOutgoing"),
                    type = runCatching { PacketType.valueOf(obj.getString("type")) }.getOrDefault(PacketType.TEXT),
                    text = obj.optString("text", ""),
                    attachmentPath = obj.optString("attachmentPath", ""),
                    attachmentName = obj.optString("attachmentName", ""),
                    mimeType = obj.optString("mimeType", ""),
                    timestamp = obj.optLong("timestamp", System.currentTimeMillis()),
                    routeMode = runCatching { RouteMode.valueOf(obj.optString("routeMode")) }.getOrDefault(RouteMode.MESH),
                    delivered = deliveredVal || statusVal == MessageStatus.DELIVERED,
                    edited = obj.optBoolean("edited", false),
                    deleted = obj.optBoolean("deleted", false),
                    deliveryStatus = statusVal
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}
