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
    PENDING_MESH,
    SENT,
    DELIVERED,
    READ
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
    CHUNK_NACK,
    FRIEND_REQUEST,
    FRIEND_ACCEPT,
    FRIEND_REJECT,
    READ_RECEIPT,
    TYPING,
    MSG_REACTION,
    PIN_MESSAGE,
    NOTE_SYNC,
    STORY_SYNC,
    LOCATION,
    CONTACT_CARD,
    SOS_BROADCAST,
    PROFILE_SYNC,
    COMMUNITY_MSG,
    COMMUNITY_POLL,
    COMMUNITY_POLL_VOTE,
    COMMUNITY_VOICE_SIGNAL,
    COMMUNITY_ADMIN_ACTION,
    FOLLOW_EVENT,
    VERIFIED_GRANT
}

enum class VerifiedPlan(val code: String, val label: String, val durationMs: Long) {
    ONE_MONTH("1M", "1 Month Verified", 30L * 24L * 60L * 60L * 1000L),
    ONE_YEAR("1Y", "1 Year Verified", 365L * 24L * 60L * 60L * 1000L),
    LIFETIME("Lifetime", "Lifetime Verified", 0L),
    MANUAL("Manual", "Manual / Custom", -1L);

    companion object {
        fun fromCode(raw: String?): VerifiedPlan =
            entries.firstOrNull { it.code.equals(raw?.trim(), ignoreCase = true) } ?: MANUAL
    }
}

data class VerifiedGrant(
    val targetKey: String,
    val planCode: String = VerifiedPlan.MANUAL.code,
    val expiresAtMs: Long = 0L, // 0L = Lifetime / never expires
    val grantedAtMs: Long = System.currentTimeMillis(),
    val grantedBy: String = AppStore.OWNER_USERNAME
) {
    fun isActive(nowMs: Long = System.currentTimeMillis()): Boolean =
        expiresAtMs == 0L || nowMs < expiresAtMs

    fun toJson(): JSONObject = JSONObject().apply {
        put("targetKey", targetKey.trim().lowercase().removePrefix("@"))
        put("planCode", planCode)
        put("expiresAtMs", expiresAtMs)
        put("grantedAtMs", grantedAtMs)
        put("grantedBy", grantedBy)
    }

    companion object {
        fun fromJson(o: JSONObject): VerifiedGrant? = runCatching {
            val k = o.optString("targetKey", "").trim().lowercase().removePrefix("@")
            if (k.isEmpty()) return null
            VerifiedGrant(
                targetKey = k,
                planCode = o.optString("planCode", VerifiedPlan.MANUAL.code),
                expiresAtMs = o.optLong("expiresAtMs", 0L),
                grantedAtMs = o.optLong("grantedAtMs", System.currentTimeMillis()),
                grantedBy = o.optString("grantedBy", AppStore.OWNER_USERNAME)
            )
        }.getOrNull()
    }
}

enum class RequestPrivacy(val code: String, val label: String) {
    EVERYONE("EVERYONE", "Everyone"),
    FOLLOWERS_ONLY("FOLLOWERS_ONLY", "Followers only"),
    NO_ONE("NO_ONE", "No one (Off)");

    companion object {
        fun fromCode(code: String?): RequestPrivacy =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: EVERYONE
    }
}

data class DiscoverUser(
    val deviceId: String,
    val username: String,
    val userId: String = "",
    val name: String = "",
    val bio: String = "",
    val publicKey: String = "",
    val lastSeen: Long = System.currentTimeMillis(),
    val createdAt: Long = System.currentTimeMillis(),
    val requestPrivacy: String = RequestPrivacy.EVERYONE.code
) {
    fun displayTitle(): String = DisplayNameUtils.resolveDisplayTitle("", name, username, deviceId)

    fun privacyMode(): RequestPrivacy = RequestPrivacy.fromCode(requestPrivacy)

    fun toPublicJson(): JSONObject = JSONObject().apply {
        put("deviceId", deviceId)
        put("username", username.trim().lowercase().removePrefix("@"))
        if (userId.isNotEmpty()) put("userId", userId)
        put("name", name.ifBlank { username })
        if (bio.isNotEmpty()) put("bio", bio.take(80))
        if (publicKey.isNotEmpty()) put("publicKey", publicKey)
        put("lastSeen", lastSeen)
        put("createdAt", createdAt)
        put("requestPrivacy", requestPrivacy)
    }

    companion object {
        fun fromJson(o: JSONObject): DiscoverUser? = runCatching {
            val u = o.optString("username", "").trim().lowercase().removePrefix("@")
            val did = o.optString("deviceId", "").trim()
            if (u.isEmpty() && did.isEmpty()) return null
            val seen = o.optLong("lastSeen", System.currentTimeMillis())
            DiscoverUser(
                deviceId = did.ifBlank { AppStore.hashHandle(u) },
                username = u,
                userId = o.optString("userId", ""),
                name = o.optString("name", u),
                bio = o.optString("bio", ""),
                publicKey = o.optString("publicKey", ""),
                lastSeen = seen,
                createdAt = o.optLong("createdAt", seen),
                requestPrivacy = o.optString("requestPrivacy", RequestPrivacy.EVERYONE.code)
            )
        }.getOrNull()
    }
}

enum class StaffRole(val rank: Int, val badge: String) {
    OWNER(3, "OWNER"),
    ADMIN(2, "ADMIN"),
    MODERATOR(1, "MODERATOR"),
    USER(0, "USER");

    companion object {
        fun fromName(raw: String?): StaffRole = when (raw?.trim()?.uppercase()) {
            "OWNER" -> OWNER
            "ADMIN" -> ADMIN
            "MODERATOR", "MOD" -> MODERATOR
            else -> USER
        }
    }
}

enum class EnforcementAction {
    NONE,
    WARN,
    SUSPEND_24H,
    SUSPEND_7D,
    BAN,
    UNBAN;

    companion object {
        fun fromName(raw: String?): EnforcementAction =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: NONE
    }
}

data class AccountEnforcement(
    val id: String = UUID.randomUUID().toString(),
    val targetUsername: String = "",
    val targetUserId: String = "",
    val targetDeviceId: String = "",
    val action: EnforcementAction = EnforcementAction.NONE,
    val reason: String = "",
    val expiresAtMs: Long = 0L,
    val issuedAtMs: Long = System.currentTimeMillis(),
    val actorRole: StaffRole = StaffRole.USER,
    val actorUsername: String = "",
    val actorUserId: String = "",
    val actorDeviceId: String = "",
    val actorPublicKey: String = "",
    val signature: String = ""
) {
    fun primaryTargetKey(): String =
        targetUsername.trim().lowercase().removePrefix("@")
            .ifBlank { targetUserId.trim().lowercase() }
            .ifBlank { targetDeviceId.trim().lowercase() }

    fun signingPayload(): String =
        "$id|${action.name}|${primaryTargetKey()}|$targetUserId|$expiresAtMs|$issuedAtMs|${actorRole.name}|$actorUsername|$actorUserId|$actorDeviceId"

    fun isActiveRestriction(nowMs: Long = System.currentTimeMillis()): Boolean = when (action) {
        EnforcementAction.BAN -> true
        EnforcementAction.SUSPEND_24H, EnforcementAction.SUSPEND_7D -> expiresAtMs == 0L || nowMs < expiresAtMs
        else -> false
    }

    fun statusLabel(nowMs: Long = System.currentTimeMillis()): String = when {
        action == EnforcementAction.BAN -> "Banned"
        (action == EnforcementAction.SUSPEND_24H || action == EnforcementAction.SUSPEND_7D) &&
            (expiresAtMs == 0L || nowMs < expiresAtMs) -> "Suspended"
        else -> "Active"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("targetUsername", targetUsername)
        put("targetUserId", targetUserId)
        put("targetDeviceId", targetDeviceId)
        put("action", action.name)
        put("reason", reason)
        put("expiresAtMs", expiresAtMs)
        put("issuedAtMs", issuedAtMs)
        put("actorRole", actorRole.name)
        put("actorUsername", actorUsername)
        put("actorUserId", actorUserId)
        put("actorDeviceId", actorDeviceId)
        put("actorPublicKey", actorPublicKey)
        put("sig", signature)
    }

    companion object {
        fun fromJson(o: JSONObject): AccountEnforcement? = runCatching {
            val act = EnforcementAction.fromName(o.optString("action"))
            if (act == EnforcementAction.NONE) return null
            AccountEnforcement(
                id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                targetUsername = o.optString("targetUsername", "").trim().lowercase().removePrefix("@"),
                targetUserId = o.optString("targetUserId", "").trim(),
                targetDeviceId = o.optString("targetDeviceId", "").trim(),
                action = act,
                reason = o.optString("reason", "").take(200),
                expiresAtMs = o.optLong("expiresAtMs", 0L),
                issuedAtMs = o.optLong("issuedAtMs", System.currentTimeMillis()),
                actorRole = StaffRole.fromName(o.optString("actorRole")),
                actorUsername = o.optString("actorUsername", "").trim().lowercase().removePrefix("@"),
                actorUserId = o.optString("actorUserId", "").trim(),
                actorDeviceId = o.optString("actorDeviceId", "").trim(),
                actorPublicKey = o.optString("actorPublicKey", ""),
                signature = o.optString("sig", "")
            )
        }.getOrNull()
    }
}

data class ModerationReport(
    val id: String = UUID.randomUUID().toString(),
    val reporterUsername: String = "",
    val reporterUserId: String = "",
    val reporterDeviceId: String = "",
    val reportedUsername: String = "",
    val reportedUserId: String = "",
    val reportedDeviceId: String = "",
    val reportedAnonId: String = "",
    val source: String = "STRANGER_CHAT",
    val reason: String = "Spam",
    val evidenceLines: List<String> = emptyList(),
    val createdAtMs: Long = System.currentTimeMillis(),
    val status: String = "OPEN",
    val actedBy: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("reporterUsername", reporterUsername)
        put("reporterUserId", reporterUserId)
        put("reporterDeviceId", reporterDeviceId)
        put("reportedUsername", reportedUsername)
        put("reportedUserId", reportedUserId)
        put("reportedDeviceId", reportedDeviceId)
        put("reportedAnonId", reportedAnonId)
        put("source", source)
        put("reason", reason)
        put("evidence", org.json.JSONArray(evidenceLines))
        put("createdAtMs", createdAtMs)
        put("status", status)
        if (actedBy.isNotEmpty()) put("actedBy", actedBy)
    }

    companion object {
        fun fromJson(o: JSONObject): ModerationReport? = runCatching {
            val evArr = o.optJSONArray("evidence")
            val evList = buildList {
                if (evArr != null) {
                    for (i in 0 until evArr.length()) {
                        evArr.optString(i, "").takeIf { it.isNotBlank() }?.let { add(it.take(180)) }
                    }
                }
            }
            ModerationReport(
                id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                reporterUsername = o.optString("reporterUsername", ""),
                reporterUserId = o.optString("reporterUserId", ""),
                reporterDeviceId = o.optString("reporterDeviceId", ""),
                reportedUsername = o.optString("reportedUsername", ""),
                reportedUserId = o.optString("reportedUserId", ""),
                reportedDeviceId = o.optString("reportedDeviceId", ""),
                reportedAnonId = o.optString("reportedAnonId", ""),
                source = o.optString("source", "STRANGER_CHAT"),
                reason = o.optString("reason", "Spam"),
                evidenceLines = evList.take(5),
                createdAtMs = o.optLong("createdAtMs", System.currentTimeMillis()),
                status = o.optString("status", "OPEN"),
                actedBy = o.optString("actedBy", "")
            )
        }.getOrNull()
    }
}

data class StrangerMessage(
    val id: String = UUID.randomUUID().toString(),
    val text: String,
    val isMine: Boolean,
    val isSystem: Boolean = false,
    val timestamp: Long = System.currentTimeMillis()
)

enum class AppTheme(val id: String, val label: String) {
    MIDNIGHT("midnight", "Midnight (WhatsApp)"),
    OBSIDIAN("obsidian", "Obsidian AMOLED"),
    ARCTIC("arctic", "Arctic Light"),
    OCEAN("ocean", "Ocean (Telegram)");

    companion object {
        fun fromId(id: String?): AppTheme =
            values().firstOrNull { it.id == id } ?: MIDNIGHT
    }
}

data class NoteEntry(
    val id: String,
    val peerKey: String,
    val authorName: String,
    val authorUsername: String = "",
    val emojiStatus: String = "",
    val text: String,
    val createdAt: Long = System.currentTimeMillis(),
    val avatarPath: String = "",
    val isMine: Boolean = false,
    val musicTitle: String = "",
    val musicArtist: String = "",
    val musicUri: String = "",
    val musicArtworkUrl: String = "",
    val musicPreviewUrl: String = "",
    val clipStartMs: Int = 0,
    val clipDurationMs: Int = 15_000,
    val reactions: List<String> = emptyList()
) {
    fun isExpired(): Boolean = System.currentTimeMillis() - createdAt > EXPIRY_MS

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("peerKey", peerKey)
        put("authorName", authorName)
        put("authorUsername", authorUsername)
        put("emojiStatus", emojiStatus)
        put("text", text)
        put("createdAt", createdAt)
        put("avatarPath", avatarPath)
        put("isMine", isMine)
        if (musicTitle.isNotEmpty()) put("musicTitle", musicTitle)
        if (musicArtist.isNotEmpty()) put("musicArtist", musicArtist)
        if (musicUri.isNotEmpty()) put("musicUri", musicUri)
        if (musicArtworkUrl.isNotEmpty()) put("musicArtworkUrl", musicArtworkUrl)
        if (musicPreviewUrl.isNotEmpty()) put("musicPreviewUrl", musicPreviewUrl)
        if (clipStartMs > 0) put("clipStartMs", clipStartMs)
        if (clipDurationMs != 15_000) put("clipDurationMs", clipDurationMs)
        if (reactions.isNotEmpty()) put("reactions", org.json.JSONArray(reactions))
    }

    companion object {
        const val EXPIRY_MS = 24L * 60L * 60L * 1000L
        fun fromJson(o: JSONObject): NoteEntry? = runCatching {
            val reacts = mutableListOf<String>()
            o.optJSONArray("reactions")?.let { arr ->
                for (i in 0 until arr.length()) reacts.add(arr.getString(i))
            }
            NoteEntry(
                id = o.getString("id"),
                peerKey = o.getString("peerKey"),
                authorName = o.optString("authorName", "User"),
                authorUsername = o.optString("authorUsername", ""),
                emojiStatus = o.optString("emojiStatus", ""),
                text = o.optString("text", ""),
                createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                avatarPath = o.optString("avatarPath", ""),
                isMine = o.optBoolean("isMine", false),
                musicTitle = o.optString("musicTitle", ""),
                musicArtist = o.optString("musicArtist", ""),
                musicUri = o.optString("musicUri", ""),
                musicArtworkUrl = o.optString("musicArtworkUrl", ""),
                musicPreviewUrl = o.optString("musicPreviewUrl", ""),
                clipStartMs = o.optInt("clipStartMs", 0),
                clipDurationMs = o.optInt("clipDurationMs", 15_000),
                reactions = reacts
            )
        }.getOrNull()
    }
}

data class StoryEntry(
    val id: String,
    val peerKey: String,
    val authorName: String,
    val authorUsername: String = "",
    val text: String = "",
    val bgColorHex: String = "#103529",
    val imagePath: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val isMine: Boolean = false,
    val musicTitle: String = "",
    val musicArtist: String = "",
    val fontStyle: String = "bold",
    val musicArtworkUrl: String = "",
    val musicPreviewUrl: String = "",
    val clipStartMs: Int = 0,
    val clipDurationMs: Int = 15_000,
    val emojiSticker: String = "",
    val viewers: List<String> = emptyList(),
    val filterName: String = "normal",
    val musicStyle: String = "pill", // "large", "pill", "badge", "hidden"
    val musicPosX: Float = -1f,
    val musicPosY: Float = -1f,
    val textHighlight: Boolean = false
) {
    fun isExpired(): Boolean = System.currentTimeMillis() - createdAt > EXPIRY_MS

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("peerKey", peerKey)
        put("authorName", authorName)
        put("authorUsername", authorUsername)
        put("text", text)
        put("bgColorHex", bgColorHex)
        put("imagePath", imagePath)
        put("createdAt", createdAt)
        put("isMine", isMine)
        if (musicTitle.isNotEmpty()) put("musicTitle", musicTitle)
        if (musicArtist.isNotEmpty()) put("musicArtist", musicArtist)
        if (fontStyle.isNotEmpty()) put("fontStyle", fontStyle)
        if (musicArtworkUrl.isNotEmpty()) put("musicArtworkUrl", musicArtworkUrl)
        if (musicPreviewUrl.isNotEmpty()) put("musicPreviewUrl", musicPreviewUrl)
        if (clipStartMs > 0) put("clipStartMs", clipStartMs)
        if (clipDurationMs != 15_000) put("clipDurationMs", clipDurationMs)
        if (emojiSticker.isNotEmpty()) put("emojiSticker", emojiSticker)
        if (viewers.isNotEmpty()) put("viewers", org.json.JSONArray(viewers))
        if (filterName != "normal") put("filterName", filterName)
        if (musicStyle != "pill") put("musicStyle", musicStyle)
        if (musicPosX >= 0f) put("musicPosX", musicPosX.toDouble())
        if (musicPosY >= 0f) put("musicPosY", musicPosY.toDouble())
        if (textHighlight) put("textHighlight", true)
    }

    companion object {
        const val EXPIRY_MS = 24L * 60L * 60L * 1000L
        fun fromJson(o: JSONObject): StoryEntry? = runCatching {
            val viewerList = mutableListOf<String>()
            o.optJSONArray("viewers")?.let { arr ->
                for (i in 0 until arr.length()) viewerList.add(arr.getString(i))
            }
            StoryEntry(
                id = o.getString("id"),
                peerKey = o.getString("peerKey"),
                authorName = o.optString("authorName", "User"),
                authorUsername = o.optString("authorUsername", ""),
                text = o.optString("text", ""),
                bgColorHex = o.optString("bgColorHex", "#103529"),
                imagePath = o.optString("imagePath", ""),
                createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                isMine = o.optBoolean("isMine", false),
                musicTitle = o.optString("musicTitle", ""),
                musicArtist = o.optString("musicArtist", ""),
                fontStyle = o.optString("fontStyle", "bold"),
                musicArtworkUrl = o.optString("musicArtworkUrl", ""),
                musicPreviewUrl = o.optString("musicPreviewUrl", ""),
                clipStartMs = o.optInt("clipStartMs", 0),
                clipDurationMs = o.optInt("clipDurationMs", 15_000),
                emojiSticker = o.optString("emojiSticker", ""),
                viewers = viewerList,
                filterName = o.optString("filterName", "normal"),
                musicStyle = o.optString("musicStyle", "pill"),
                musicPosX = o.optDouble("musicPosX", -1.0).toFloat(),
                musicPosY = o.optDouble("musicPosY", -1.0).toFloat(),
                textHighlight = o.optBoolean("textHighlight", false)
            )
        }.getOrNull()
    }
}

enum class CommunitySubRoom(val id: String, val label: String) {
    GENERAL("general", "General"),
    TECH("tech", "Tech & Gaming"),
    HELP("help", "Help & Support"),
    ANNOUNCEMENTS("announcements", "Announcements");

    companion object {
        fun fromId(id: String?): CommunitySubRoom =
            values().firstOrNull { it.id == id } ?: GENERAL
    }
}

data class CommunityMessage(
    val id: String = UUID.randomUUID().toString(),
    val roomId: String = CommunitySubRoom.GENERAL.id,
    val senderPeerKey: String,
    val senderDeviceId: String,
    val senderAlias: String,
    val senderUsername: String,
    val senderUserId: String = "",
    val senderRole: String = "", // "OWNER", "ADMIN", "MOD", or ""
    val text: String,
    val timestamp: Long = System.currentTimeMillis(),
    val isMine: Boolean = false,
    val reaction: String = "",
    val replyPreview: String = "",
    val isPoll: Boolean = false,
    val pollOptions: List<String> = emptyList(),
    val pollVotes: Map<String, Int> = emptyMap(), // voter canonicalPeerKey -> optionIndex
    val deleted: Boolean = false,
    val mediaType: String = "", // "", "PHOTO", or "VOICE"
    val mediaCaption: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("roomId", roomId)
        put("senderPeerKey", senderPeerKey)
        put("senderDeviceId", senderDeviceId)
        put("senderAlias", senderAlias)
        put("senderUsername", senderUsername)
        put("senderUserId", senderUserId)
        put("senderRole", senderRole)
        put("text", text)
        put("ts", timestamp)
        put("isMine", isMine)
        if (reaction.isNotEmpty()) put("reaction", reaction)
        if (replyPreview.isNotEmpty()) put("replyPreview", replyPreview)
        if (mediaType.isNotEmpty()) put("mediaType", mediaType)
        if (mediaCaption.isNotEmpty()) put("mediaCaption", mediaCaption)
        if (isPoll) {
            put("isPoll", true)
            put("pollOptions", org.json.JSONArray(pollOptions))
            val vObj = JSONObject()
            pollVotes.forEach { (k, v) -> vObj.put(k, v) }
            put("pollVotes", vObj)
        }
        if (deleted) put("deleted", true)
    }

    companion object {
        const val GROUP_ID = "community_global"
        fun fromJson(o: JSONObject): CommunityMessage? = runCatching {
            val opts = mutableListOf<String>()
            o.optJSONArray("pollOptions")?.let { arr ->
                for (i in 0 until arr.length()) opts.add(arr.getString(i))
            }
            val votes = mutableMapOf<String, Int>()
            o.optJSONObject("pollVotes")?.let { vo ->
                vo.keys().forEach { k -> votes[k] = vo.optInt(k, 0) }
            }
            CommunityMessage(
                id = o.getString("id"),
                roomId = o.optString("roomId", CommunitySubRoom.GENERAL.id),
                senderPeerKey = o.optString("senderPeerKey", ""),
                senderDeviceId = o.optString("senderDeviceId", ""),
                senderAlias = o.optString("senderAlias", "Member"),
                senderUsername = o.optString("senderUsername", ""),
                senderUserId = o.optString("senderUserId", ""),
                senderRole = o.optString("senderRole", ""),
                text = o.optString("text", ""),
                timestamp = o.optLong("ts", System.currentTimeMillis()),
                isMine = o.optBoolean("isMine", false),
                reaction = o.optString("reaction", ""),
                replyPreview = o.optString("replyPreview", ""),
                isPoll = o.optBoolean("isPoll", false),
                pollOptions = opts,
                pollVotes = votes,
                deleted = o.optBoolean("deleted", false),
                mediaType = o.optString("mediaType", ""),
                mediaCaption = o.optString("mediaCaption", "")
            )
        }.getOrNull()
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
    val senderUserId: String = "",
    val senderPublicKey: String = "",
    val mimeType: String = "",
    val fileName: String = "",
    val hopCount: Int = 0,
    val usesEcdh: Boolean = false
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
        // Strict Telegram-style privacy: NEVER transmit senderEmail over the wire
        if (senderUserId.isNotEmpty()) obj.put("senderUserId", senderUserId)
        if (senderPublicKey.isNotEmpty()) obj.put("senderPublicKey", senderPublicKey)
        if (mimeType.isNotEmpty()) obj.put("mimeType", mimeType)
        if (fileName.isNotEmpty()) obj.put("fileName", fileName)
        obj.put("hopCount", hopCount)
        if (usesEcdh) obj.put("ecdh", true)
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
                    senderUserId = obj.optString("senderUserId", ""),
                    senderPublicKey = obj.optString("senderPublicKey", ""),
                    mimeType = obj.optString("mimeType", ""),
                    fileName = obj.optString("fileName", ""),
                    hopCount = obj.optInt("hopCount", 0),
                    usesEcdh = obj.optBoolean("ecdh", false)
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}

/**
 * Shared single-source-of-truth display name and circle-avatar initial resolver across the app.
 *
 * Strict priority:
 * 1. Local custom nickname set in Contact Info
 * 2. Real non-`@` displayName from profile/Firestore
 * 3. Clean formatted fallback from username (leading `@` stripped)
 */
object DisplayNameUtils {

    private val GENERIC_PLACEHOLDERS = setOf("", "user", "am air user", "am air sms user", "unknown")

    fun cleanNonAtName(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("@")) return ""
        return trimmed
    }

    fun nameQuality(rawName: String, username: String = ""): Int {
        val trimmed = rawName.trim()
        if (trimmed.isEmpty() || trimmed == "@") return 0
        if (trimmed.lowercase() in GENERIC_PLACEHOLDERS || trimmed.lowercase().startsWith("nearbydevice")) return 0
        if (trimmed.startsWith("@")) return 1
        val cleanU = username.trim().lowercase().removePrefix("@")
        if (cleanU.isNotEmpty() && trimmed == cleanU) return 2
        return 3
    }

    fun isBetterDisplayName(current: String, candidate: String, username: String = ""): Boolean {
        val candQ = nameQuality(candidate, username)
        if (candQ <= 1) return false
        val curQ = nameQuality(current, username)
        if (candQ > curQ) return true
        return candQ == curQ && candQ >= 3 && candidate.trim().isNotEmpty()
    }

    fun pickBetterDisplayName(current: String, incoming: String, username: String = ""): String {
        val cur = current.trim()
        val inc = incoming.trim()
        val cleanU = username.trim().removePrefix("@")
        val curQ = nameQuality(cur, cleanU)
        val incQ = nameQuality(inc, cleanU)
        return when {
            incQ > curQ -> inc
            incQ == curQ && incQ >= 2 && inc.isNotEmpty() -> inc
            curQ >= 2 -> cur
            cleanU.isNotEmpty() -> cleanU
            inc.startsWith("@") -> inc.trimStart('@', ' ').ifBlank { cur.trimStart('@', ' ') }
            cur.startsWith("@") -> cur.trimStart('@', ' ')
            else -> inc.ifBlank { cur }
        }
    }

    fun needsCloudNameRefresh(rawName: String, username: String = ""): Boolean =
        nameQuality(rawName, username) < 3 && username.trim().removePrefix("@").isNotEmpty()

    fun resolveDisplayTitle(
        nickname: String = "",
        displayName: String = "",
        username: String = "",
        fallbackId: String = ""
    ): String {
        val nick = nickname.trim()
        if (nick.isNotEmpty() && nick != "@") return nick
        val real = displayName.trim()
        if (real.isNotEmpty() && !real.startsWith("@") &&
            real.lowercase() !in setOf("am air user", "am air sms user")
        ) {
            return real
        }
        val cleanUser = username.trim().trimStart('@', ' ')
        if (cleanUser.isNotEmpty()) return cleanUser
        val strippedReal = real.trimStart('@', ' ')
        if (strippedReal.isNotEmpty()) return strippedReal
        return fallbackId.take(8).ifBlank { "User" }
    }

    fun avatarInitial(rawName: String, fallbackUsername: String = ""): String {
        val cleaned = rawName.trim().trimStart('@', ' ', '\u200E', '\u200F')
        val ch = cleaned.firstOrNull { !it.isWhitespace() && it != '@' }
            ?: fallbackUsername.trim().trimStart('@', ' ').firstOrNull { !it.isWhitespace() && it != '@' }
        return ch?.uppercaseChar()?.toString() ?: "U"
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
    val userId: String = "",
    val lastMessagePreview: String = "",
    val lastMessageTime: Long = 0L,
    val lastMessageOutgoing: Boolean = false,
    val lastMessageDelivered: Boolean = false,
    val lastMessageStatus: MessageStatus = if (lastMessageDelivered) MessageStatus.DELIVERED else MessageStatus.SENT,
    val isFavorite: Boolean = false,
    val isPinned: Boolean = false,
    val isGroup: Boolean = false,
    val isAccepted: Boolean = false,
    val lanIp: String = "",
    val meshEndpointId: String = "",
    val avatarPath: String = "",
    val nickname: String = "",
    val emojiStatus: String = "",
    val accentHex: String = "",
    val bio: String = "",
    val memberIds: List<String> = emptyList(),
    val disappearMs: Long = 0L
) {
    val lastMessageTimestamp: Long
        get() = lastMessageTime

    fun displayTitle(): String = DisplayNameUtils.resolveDisplayTitle(nickname, name, username, id)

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

data class FriendRequestEntry(
    val id: String,
    val peerId: String,
    val userId: String = "",
    val name: String,
    val username: String = "",
    val email: String = "",
    val avatarPath: String = "",
    val timestamp: Long = System.currentTimeMillis(),
    val isIncoming: Boolean = true,
    val route: RouteMode = RouteMode.MESH
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("peerId", peerId)
        put("userId", userId)
        put("name", name)
        put("username", username)
        // Privacy: omit email from serialized peer-facing request entries
        put("avatarPath", avatarPath)
        put("ts", timestamp)
        put("isIncoming", isIncoming)
        put("route", route.name)
    }

    companion object {
        fun fromJson(o: JSONObject): FriendRequestEntry? = runCatching {
            FriendRequestEntry(
                id = o.getString("id"),
                peerId = o.optString("peerId", o.getString("id")),
                userId = o.optString("userId", ""),
                name = o.optString("name", o.optString("username", "User")),
                username = o.optString("username", ""),
                email = o.optString("email", ""),
                avatarPath = o.optString("avatarPath", ""),
                timestamp = o.optLong("ts", System.currentTimeMillis()),
                isIncoming = o.optBoolean("isIncoming", true),
                route = runCatching { RouteMode.valueOf(o.optString("route", "MESH")) }
                    .getOrDefault(RouteMode.MESH)
            )
        }.getOrNull()
    }
}

data class MessageRequestEntry(
    val id: String,
    val peerId: String,
    val userId: String = "",
    val name: String,
    val username: String = "",
    val preview: String = "",
    val avatarPath: String = "",
    val timestamp: Long = System.currentTimeMillis()
) {
    fun displayTitle(): String = name.ifBlank { username.ifBlank { id.take(8) } }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("peerId", peerId)
        put("userId", userId)
        put("name", name)
        put("username", username)
        put("preview", preview.take(100))
        put("avatarPath", avatarPath)
        put("ts", timestamp)
    }

    companion object {
        fun fromJson(o: JSONObject): MessageRequestEntry? = runCatching {
            val id = o.getString("id")
            MessageRequestEntry(
                id = id,
                peerId = o.optString("peerId", id),
                userId = o.optString("userId", ""),
                name = o.optString("name", o.optString("username", "User")),
                username = o.optString("username", ""),
                preview = o.optString("preview", ""),
                avatarPath = o.optString("avatarPath", ""),
                timestamp = o.optLong("ts", System.currentTimeMillis())
            )
        }.getOrNull()
    }
}

data class UserSocialProfile(
    val username: String,
    val userId: String = "",
    val deviceId: String = "",
    val name: String = "",
    val bio: String = "",
    val publicKey: String = "",
    val requestPrivacy: String = RequestPrivacy.EVERYONE.code,
    val role: String = "USER",
    val lastSeen: Long = 0L,
    val createdAt: Long = 0L,
    val friendsSinceMs: Long = 0L,
    val friendsCount: Int = 0,
    val followersCount: Int = 0,
    val followingCount: Int = 0,
    val mutualFriendsCount: Int = 0,
    val friendKeys: List<String> = emptyList()
) {
    fun displayTitle(): String = name.ifBlank { "@$username" }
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
    val deliveryStatus: MessageStatus = if (delivered) MessageStatus.DELIVERED else MessageStatus.SENT,
    val reaction: String = "",
    val replyToMsgId: String = "",
    val replyToPreview: String = "",
    val isPinned: Boolean = false,
    val transcript: String = "",
    val senderDisplayName: String = ""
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
        if (reaction.isNotEmpty()) put("reaction", reaction)
        if (replyToMsgId.isNotEmpty()) put("replyToMsgId", replyToMsgId)
        if (replyToPreview.isNotEmpty()) put("replyToPreview", replyToPreview)
        if (isPinned) put("pinned", true)
        if (transcript.isNotEmpty()) put("transcript", transcript)
        if (senderDisplayName.isNotEmpty()) put("senderDisplayName", senderDisplayName)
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
                    delivered = deliveredVal || statusVal == MessageStatus.DELIVERED || statusVal == MessageStatus.READ,
                    edited = obj.optBoolean("edited", false),
                    deleted = obj.optBoolean("deleted", false),
                    deliveryStatus = statusVal,
                    reaction = obj.optString("reaction", ""),
                    replyToMsgId = obj.optString("replyToMsgId", ""),
                    replyToPreview = obj.optString("replyToPreview", ""),
                    isPinned = obj.optBoolean("pinned", false),
                    transcript = obj.optString("transcript", ""),
                    senderDisplayName = obj.optString("senderDisplayName", "")
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}

/**
 * Shared single-source-of-truth display name and circle-avatar initial resolver across the app.
 *
 * Strict priority:
 * 1. Local custom nickname set in Contact Info
 * 2. Real non-`@` displayName from profile/Firestore
 * 3. Clean formatted fallback from username (leading `@` stripped)
 */
object DisplayNameUtils {

    private val GENERIC_PLACEHOLDERS = setOf("", "user", "am air user", "am air sms user", "unknown")

    fun cleanNonAtName(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("@")) return ""
        return trimmed
    }

    fun nameQuality(rawName: String, username: String = ""): Int {
        val trimmed = rawName.trim()
        if (trimmed.isEmpty() || trimmed == "@") return 0
        if (trimmed.lowercase() in GENERIC_PLACEHOLDERS || trimmed.lowercase().startsWith("nearbydevice")) return 0
        if (trimmed.startsWith("@")) return 1
        val cleanU = username.trim().lowercase().removePrefix("@")
        if (cleanU.isNotEmpty() && trimmed == cleanU) return 2
        return 3
    }

    fun isBetterDisplayName(current: String, candidate: String, username: String = ""): Boolean {
        val candQ = nameQuality(candidate, username)
        if (candQ <= 1) return false
        val curQ = nameQuality(current, username)
        if (candQ > curQ) return true
        return candQ == curQ && candQ >= 3 && candidate.trim().isNotEmpty()
    }

    fun pickBetterDisplayName(current: String, incoming: String, username: String = ""): String {
        val cur = current.trim()
        val inc = incoming.trim()
        val cleanU = username.trim().removePrefix("@")
        val curQ = nameQuality(cur, cleanU)
        val incQ = nameQuality(inc, cleanU)
        return when {
            incQ > curQ -> inc
            incQ == curQ && incQ >= 2 && inc.isNotEmpty() -> inc
            curQ >= 2 -> cur
            cleanU.isNotEmpty() -> cleanU
            inc.startsWith("@") -> inc.trimStart('@', ' ').ifBlank { cur.trimStart('@', ' ') }
            cur.startsWith("@") -> cur.trimStart('@', ' ')
            else -> inc.ifBlank { cur }
        }
    }

    fun needsCloudNameRefresh(rawName: String, username: String = ""): Boolean =
        nameQuality(rawName, username) < 3 && username.trim().removePrefix("@").isNotEmpty()

    fun resolveDisplayTitle(
        nickname: String = "",
        displayName: String = "",
        username: String = "",
        fallbackId: String = ""
    ): String {
        val nick = nickname.trim()
        if (nick.isNotEmpty() && nick != "@") return nick
        val real = displayName.trim()
        if (real.isNotEmpty() && !real.startsWith("@") &&
            real.lowercase() !in setOf("am air user", "am air sms user")
        ) {
            return real
        }
        val cleanUser = username.trim().trimStart('@', ' ')
        if (cleanUser.isNotEmpty()) return cleanUser
        val strippedReal = real.trimStart('@', ' ')
        if (strippedReal.isNotEmpty()) return strippedReal
        return fallbackId.take(8).ifBlank { "User" }
    }

    fun avatarInitial(rawName: String, fallbackUsername: String = ""): String {
        val cleaned = rawName.trim().trimStart('@', ' ', '\u200E', '\u200F')
        val ch = cleaned.firstOrNull { !it.isWhitespace() && it != '@' }
            ?: fallbackUsername.trim().trimStart('@', ' ').firstOrNull { !it.isWhitespace() && it != '@' }
        return ch?.uppercaseChar()?.toString() ?: "U"
    }
}
