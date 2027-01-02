package com.airhybrid.app.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class CommunityHubType(val code: String, val badgeLabel: String) {
    SERVER("SERVER", "Server"),
    CHANNEL("CHANNEL", "Channel"),
    GROUP("GROUP", "Group");

    companion object {
        fun fromCode(raw: String?): CommunityHubType =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: SERVER
    }
}

enum class ChannelCategory(val code: String, val headerTitle: String) {
    WELCOME("WELCOME", "👋 | WELCOME"),
    ENTRANCE("ENTRANCE", "📢 | ENTRANCE"),
    CHAT("CHAT", "💬 | CHAT"),
    VOICE("VOICE", "🔊 | VOICE ROOMS");

    companion object {
        fun fromCode(raw: String?, kind: ChannelKind, id: String): ChannelCategory {
            val match = entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) }
            if (match != null) return match
            val cleanId = id.lowercase()
            return when {
                kind == ChannelKind.VOICE -> VOICE
                cleanId in setOf("welcome", "about_us", "about-us", "rules", "verify") -> WELCOME
                kind == ChannelKind.ANNOUNCEMENT || cleanId in setOf("announcements", "announcement", "updates_log", "updates-log", "media") -> ENTRANCE
                else -> CHAT
            }
        }
    }
}

enum class ChannelKind(val code: String, val categoryLabel: String, val prefix: String) {
    ANNOUNCEMENT("ANNOUNCEMENT", "ANNOUNCEMENTS", "📢"),
    TEXT("TEXT", "TEXT CHANNELS", "#"),
    VOICE("VOICE", "VOICE ROOMS", "🔊");

    companion object {
        fun fromCode(raw: String?): ChannelKind =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: TEXT
    }
}

data class CommunityChannel(
    val id: String,
    val communityId: String,
    val name: String,
    val kind: ChannelKind = ChannelKind.TEXT,
    val category: ChannelCategory = ChannelCategory.fromCode(null, kind, id),
    val categoryTitle: String = "",
    val iconEmoji: String = "",
    val locked: Boolean = false,
    val unreadCount: Int = 0,
    val order: Int = 0,
    val createdAtMs: Long = System.currentTimeMillis()
) {
    fun displayTitle(): String = when (kind) {
        ChannelKind.ANNOUNCEMENT -> "${iconEmoji.ifBlank { "📢" }} | $name"
        ChannelKind.TEXT -> "# ${if (iconEmoji.isNotBlank()) "$iconEmoji | " else ""}$name"
        ChannelKind.VOICE -> "${iconEmoji.ifBlank { "🔊" }} $name"
    }

    fun effectiveCategoryKey(): String =
        categoryTitle.trim().takeIf { it.isNotEmpty() }?.let { "custom:${it.lowercase()}" } ?: category.name

    fun toMap(): Map<String, Any> = hashMapOf(
        "id" to id,
        "communityId" to communityId,
        "name" to name,
        "kind" to kind.name,
        "category" to category.name,
        "categoryTitle" to categoryTitle,
        "iconEmoji" to iconEmoji,
        "locked" to locked,
        "unreadCount" to unreadCount,
        "order" to order,
        "createdAtMs" to createdAtMs
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("communityId", communityId)
        put("name", name)
        put("kind", kind.name)
        put("category", category.name)
        if (categoryTitle.isNotEmpty()) put("categoryTitle", categoryTitle)
        put("iconEmoji", iconEmoji)
        put("locked", locked)
        put("unreadCount", unreadCount)
        put("order", order)
        put("createdAtMs", createdAtMs)
    }

    companion object {
        fun fromMap(map: Map<String, Any?>): CommunityChannel? {
            val id = (map["id"] as? String)?.trim().orEmpty()
            val cid = (map["communityId"] as? String)?.trim().orEmpty()
            val name = (map["name"] as? String)?.trim().orEmpty()
            if (id.isEmpty() || name.isEmpty()) return null
            val kind = ChannelKind.fromCode(map["kind"] as? String)
            val cat = ChannelCategory.fromCode(map["category"] as? String, kind, id)
            return CommunityChannel(
                id = id,
                communityId = cid,
                name = name,
                kind = kind,
                category = cat,
                categoryTitle = (map["categoryTitle"] as? String).orEmpty(),
                iconEmoji = (map["iconEmoji"] as? String).orEmpty(),
                locked = map["locked"] as? Boolean ?: false,
                unreadCount = (map["unreadCount"] as? Number)?.toInt() ?: 0,
                order = (map["order"] as? Number)?.toInt() ?: 0,
                createdAtMs = (map["createdAtMs"] as? Number)?.toLong() ?: System.currentTimeMillis()
            )
        }

        fun fromJson(o: JSONObject): CommunityChannel? = runCatching {
            val id = o.optString("id").trim()
            val name = o.optString("name").trim()
            if (id.isEmpty() || name.isEmpty()) return null
            val kind = ChannelKind.fromCode(o.optString("kind"))
            val cat = ChannelCategory.fromCode(o.optString("category"), kind, id)
            CommunityChannel(
                id = id,
                communityId = o.optString("communityId"),
                name = name,
                kind = kind,
                category = cat,
                categoryTitle = o.optString("categoryTitle"),
                iconEmoji = o.optString("iconEmoji"),
                locked = o.optBoolean("locked", false),
                unreadCount = o.optInt("unreadCount", 0),
                order = o.optInt("order", 0),
                createdAtMs = o.optLong("createdAtMs", System.currentTimeMillis())
            )
        }.getOrNull()
    }
}

data class CommunityHubItem(
    val id: String,
    val name: String,
    val description: String = "",
    val iconEmoji: String = "💬",
    val type: CommunityHubType = CommunityHubType.SERVER,
    val ownerUsername: String = AppStore.OWNER_USERNAME,
    val ownerUserId: String = AppStore.OWNER_USER_ID,
    val admins: List<String> = emptyList(),
    val moderators: List<String> = emptyList(),
    val members: List<String> = emptyList(),
    val bannedMembers: List<String> = emptyList(),
    val mutedMembers: List<String> = emptyList(),
    val verified: Boolean = false,
    val pinned: Boolean = false,
    val isPrivate: Boolean = false,
    val inviteCode: String = "",
    val subscriberCount: Int = 1,
    val isLocked: Boolean = false,
    val slowModeSec: Int = 0,
    val customCategories: List<String> = emptyList(),
    val categoryTitles: Map<String, String> = emptyMap(),
    val createdAtMs: Long = System.currentTimeMillis(),
    val lastActivityMs: Long = System.currentTimeMillis(),
    val lastMessagePreview: String = ""
) {
    fun deepLinkUrl(channelId: String = "", isVoice: Boolean = false): String = when {
        isVoice && channelId.isNotBlank() -> "amairsms://join/voice/$id/$channelId"
        channelId.isNotBlank() -> "amairsms://join/${type.name.lowercase()}/$id/$channelId"
        else -> "amairsms://join/${type.name.lowercase()}/$id"
    }

    fun buildShareInviteText(channelId: String = "", isVoice: Boolean = false): String = buildString {
        append("Join ${iconEmoji.ifBlank { "💬" }} \"$name\" (${type.badgeLabel}) on AM Air sms!\n\n")
        append("🔗 Direct Open Link: ${deepLinkUrl(channelId, isVoice)}\n")
        if (inviteCode.isNotBlank()) append("🔑 Invite Code: $inviteCode\n")
        append("📥 Download / Update App: $SHARE_DOWNLOAD_URL")
    }

    fun resolveCategoryLabel(cat: ChannelCategory): String =
        categoryTitles[cat.name]?.takeIf { it.isNotBlank() } ?: cat.headerTitle
    fun roleFor(username: String, userId: String, store: AppStore): StaffRole {
        if (store.isOwnerAccountPublic(userId, username)) return StaffRole.OWNER
        val cleanU = cleanHandle(username)
        val cleanUid = userId.trim()
        if ((cleanU.isNotEmpty() && cleanU == cleanHandle(ownerUsername)) ||
            (cleanUid.isNotEmpty() && cleanUid == ownerUserId.trim())
        ) {
            return StaffRole.OWNER
        }
        if (admins.any { it.equals(cleanU, true) || it == cleanUid } ||
            store.staffRoleFor(userId, username, "").rank >= StaffRole.ADMIN.rank
        ) {
            return StaffRole.ADMIN
        }
        if (moderators.any { it.equals(cleanU, true) || it == cleanUid } ||
            store.staffRoleFor(userId, username, "") == StaffRole.MODERATOR
        ) {
            return StaffRole.MODERATOR
        }
        return StaffRole.USER
    }

    fun isBanned(username: String, userId: String, store: AppStore): Boolean {
        if (store.isOwnerAccountPublic(userId, username)) return false
        val cleanU = cleanHandle(username)
        val cleanUid = userId.trim()
        if (cleanU == cleanHandle(ownerUsername)) return false
        return bannedMembers.any { it.equals(cleanU, true) || it == cleanUid }
    }

    fun isMuted(username: String, userId: String, store: AppStore): Boolean {
        if (store.isOwnerAccountPublic(userId, username)) return false
        val cleanU = cleanHandle(username)
        val cleanUid = userId.trim()
        if (cleanU == cleanHandle(ownerUsername)) return false
        return mutedMembers.any { it.equals(cleanU, true) || it == cleanUid }
    }

    fun isMember(username: String): Boolean {
        val cleanU = cleanHandle(username)
        return cleanU == cleanHandle(ownerUsername) ||
            members.any { it.equals(cleanU, true) } ||
            admins.any { it.equals(cleanU, true) } ||
            moderators.any { it.equals(cleanU, true) }
    }

    fun canPost(channel: CommunityChannel, username: String, userId: String, store: AppStore): Boolean {
        if (isBanned(username, userId, store) || isMuted(username, userId, store)) return false
        val role = roleFor(username, userId, store)
        if (role.rank >= StaffRole.MODERATOR.rank) return true
        if (isLocked || channel.locked) return false
        if (type == CommunityHubType.CHANNEL) return false
        if (channel.kind == ChannelKind.ANNOUNCEMENT) return false
        return true
    }

    fun toMap(): Map<String, Any> = hashMapOf(
        "id" to id,
        "name" to name,
        "description" to description,
        "iconEmoji" to iconEmoji,
        "type" to type.name,
        "ownerUsername" to cleanHandle(ownerUsername),
        "ownerUserId" to ownerUserId,
        "admins" to admins.map(::cleanHandle).distinct(),
        "moderators" to moderators.map(::cleanHandle).distinct(),
        "members" to members.map(::cleanHandle).distinct(),
        "bannedMembers" to bannedMembers.map(::cleanHandle).distinct(),
        "mutedMembers" to mutedMembers.map(::cleanHandle).distinct(),
        "verified" to verified,
        "pinned" to pinned,
        "isPrivate" to isPrivate,
        "inviteCode" to inviteCode.uppercase(),
        "subscriberCount" to subscriberCount.coerceAtLeast(members.size.coerceAtLeast(1)),
        "isLocked" to isLocked,
        "slowModeSec" to slowModeSec,
        "customCategories" to customCategories.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
        "categoryTitles" to categoryTitles,
        "createdAtMs" to createdAtMs,
        "lastActivityMs" to lastActivityMs,
        "lastMessagePreview" to lastMessagePreview
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("description", description)
        put("iconEmoji", iconEmoji)
        put("type", type.name)
        put("ownerUsername", cleanHandle(ownerUsername))
        put("ownerUserId", ownerUserId)
        put("admins", JSONArray(admins))
        put("moderators", JSONArray(moderators))
        put("members", JSONArray(members))
        put("bannedMembers", JSONArray(bannedMembers))
        put("mutedMembers", JSONArray(mutedMembers))
        put("verified", verified)
        put("pinned", pinned)
        put("isPrivate", isPrivate)
        put("inviteCode", inviteCode)
        put("subscriberCount", subscriberCount)
        put("isLocked", isLocked)
        put("slowModeSec", slowModeSec)
        put("customCategories", JSONArray(customCategories))
        put("categoryTitles", JSONObject(categoryTitles))
        put("createdAtMs", createdAtMs)
        put("lastActivityMs", lastActivityMs)
        put("lastMessagePreview", lastMessagePreview)
    }

    companion object {
        const val GLOBAL_SERVER_ID = "am_air_global_rooms"
        const val SHARE_DOWNLOAD_URL = "https://github.com/mamavagne082-wq/air-sms/releases/latest"

        fun cleanHandle(raw: String?): String =
            raw.orEmpty().trim().lowercase().removePrefix("@")

        fun fromMap(map: Map<String, Any?>): CommunityHubItem? {
            val id = (map["id"] as? String)?.trim().orEmpty()
            val name = (map["name"] as? String)?.trim().orEmpty()
            if (id.isEmpty() || name.isEmpty()) return null
            val rawCatTitles = map["categoryTitles"] as? Map<*, *>
            val catTitles = buildMap<String, String> {
                rawCatTitles?.forEach { (k, v) ->
                    val ks = k as? String ?: return@forEach
                    val vs = (v as? String)?.trim().orEmpty()
                    if (vs.isNotEmpty()) put(ks, vs)
                }
            }
            val rawCustom = (map["customCategories"] as? List<*>)
                ?.mapNotNull { (it as? String)?.trim()?.takeIf(String::isNotEmpty) }
                .orEmpty()
            return CommunityHubItem(
                id = id,
                name = name,
                description = (map["description"] as? String).orEmpty(),
                iconEmoji = (map["iconEmoji"] as? String).orEmpty().ifBlank { "💬" },
                type = CommunityHubType.fromCode(map["type"] as? String),
                ownerUsername = cleanHandle(map["ownerUsername"] as? String),
                ownerUserId = (map["ownerUserId"] as? String).orEmpty(),
                admins = toStrList(map["admins"]),
                moderators = toStrList(map["moderators"]),
                members = toStrList(map["members"]),
                bannedMembers = toStrList(map["bannedMembers"]),
                mutedMembers = toStrList(map["mutedMembers"]),
                verified = map["verified"] as? Boolean ?: false,
                pinned = map["pinned"] as? Boolean ?: false,
                isPrivate = map["isPrivate"] as? Boolean ?: false,
                inviteCode = (map["inviteCode"] as? String).orEmpty().uppercase(),
                subscriberCount = (map["subscriberCount"] as? Number)?.toInt() ?: 1,
                isLocked = map["isLocked"] as? Boolean ?: false,
                slowModeSec = (map["slowModeSec"] as? Number)?.toInt() ?: 0,
                customCategories = rawCustom,
                categoryTitles = catTitles,
                createdAtMs = (map["createdAtMs"] as? Number)?.toLong() ?: System.currentTimeMillis(),
                lastActivityMs = (map["lastActivityMs"] as? Number)?.toLong() ?: System.currentTimeMillis(),
                lastMessagePreview = (map["lastMessagePreview"] as? String).orEmpty()
            )
        }

        fun fromJson(o: JSONObject): CommunityHubItem? = runCatching {
            val id = o.optString("id").trim()
            val name = o.optString("name").trim()
            if (id.isEmpty() || name.isEmpty()) return null
            val catTitles = buildMap<String, String> {
                o.optJSONObject("categoryTitles")?.let { obj ->
                    obj.keys().forEach { k ->
                        val v = obj.optString(k).trim()
                        if (v.isNotEmpty()) put(k, v)
                    }
                }
            }
            val customCats = buildList {
                o.optJSONArray("customCategories")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let(::add)
                    }
                }
            }
            CommunityHubItem(
                id = id,
                name = name,
                description = o.optString("description"),
                iconEmoji = o.optString("iconEmoji", "💬").ifBlank { "💬" },
                type = CommunityHubType.fromCode(o.optString("type")),
                ownerUsername = cleanHandle(o.optString("ownerUsername")),
                ownerUserId = o.optString("ownerUserId"),
                admins = jsonArrayToList(o.optJSONArray("admins")),
                moderators = jsonArrayToList(o.optJSONArray("moderators")),
                members = jsonArrayToList(o.optJSONArray("members")),
                bannedMembers = jsonArrayToList(o.optJSONArray("bannedMembers")),
                mutedMembers = jsonArrayToList(o.optJSONArray("mutedMembers")),
                verified = o.optBoolean("verified", false),
                pinned = o.optBoolean("pinned", false),
                isPrivate = o.optBoolean("isPrivate", false),
                inviteCode = o.optString("inviteCode").uppercase(),
                subscriberCount = o.optInt("subscriberCount", 1),
                isLocked = o.optBoolean("isLocked", false),
                slowModeSec = o.optInt("slowModeSec", 0),
                customCategories = customCats,
                categoryTitles = catTitles,
                createdAtMs = o.optLong("createdAtMs", System.currentTimeMillis()),
                lastActivityMs = o.optLong("lastActivityMs", System.currentTimeMillis()),
                lastMessagePreview = o.optString("lastMessagePreview")
            )
        }.getOrNull()

        private fun toStrList(raw: Any?): List<String> = when (raw) {
            is List<*> -> raw.mapNotNull { (it as? String)?.let(::cleanHandle)?.takeIf(String::isNotEmpty) }
            else -> emptyList()
        }

        private fun jsonArrayToList(arr: JSONArray?): List<String> {
            if (arr == null) return emptyList()
            return buildList {
                for (i in 0 until arr.length()) {
                    cleanHandle(arr.optString(i)).takeIf { it.isNotEmpty() }?.let(::add)
                }
            }
        }
    }
}

data class ChannelPost(
    val id: String = UUID.randomUUID().toString(),
    val communityId: String,
    val channelId: String,
    val senderUsername: String,
    val senderUserId: String = "",
    val senderName: String = "",
    val senderDeviceId: String = "",
    val text: String = "",
    val mediaType: String = "", // "", "IMAGE", "VOICE"
    val mediaBase64: String = "",
    val mediaName: String = "",
    val replyToId: String = "",
    val replyPreview: String = "",
    val pinned: Boolean = false,
    val deleted: Boolean = false,
    val reactions: Map<String, List<String>> = emptyMap(),
    val timestampMs: Long = System.currentTimeMillis()
) {
    fun toMap(): Map<String, Any> = hashMapOf(
        "id" to id,
        "communityId" to communityId,
        "channelId" to channelId,
        "senderUsername" to CommunityHubItem.cleanHandle(senderUsername),
        "senderUserId" to senderUserId,
        "senderName" to senderName,
        "senderDeviceId" to senderDeviceId,
        "text" to text,
        "mediaType" to mediaType,
        "mediaBase64" to mediaBase64,
        "mediaName" to mediaName,
        "replyToId" to replyToId,
        "replyPreview" to replyPreview,
        "pinned" to pinned,
        "deleted" to deleted,
        "reactions" to reactions,
        "timestampMs" to timestampMs
    )

    companion object {
        fun fromMap(map: Map<String, Any?>): ChannelPost? {
            val id = (map["id"] as? String)?.trim().orEmpty()
            val cid = (map["communityId"] as? String)?.trim().orEmpty()
            val chid = (map["channelId"] as? String)?.trim().orEmpty()
            if (id.isEmpty() || cid.isEmpty() || chid.isEmpty()) return null
            val rawReacts = map["reactions"] as? Map<*, *>
            val parsedReacts = buildMap<String, List<String>> {
                rawReacts?.forEach { (k, v) ->
                    val emoji = k as? String ?: return@forEach
                    val users = (v as? List<*>)?.mapNotNull { it as? String }.orEmpty()
                    if (users.isNotEmpty()) put(emoji, users)
                }
            }
            return ChannelPost(
                id = id,
                communityId = cid,
                channelId = chid,
                senderUsername = CommunityHubItem.cleanHandle(map["senderUsername"] as? String),
                senderUserId = (map["senderUserId"] as? String).orEmpty(),
                senderName = (map["senderName"] as? String).orEmpty(),
                senderDeviceId = (map["senderDeviceId"] as? String).orEmpty(),
                text = (map["text"] as? String).orEmpty(),
                mediaType = (map["mediaType"] as? String).orEmpty(),
                mediaBase64 = (map["mediaBase64"] as? String).orEmpty(),
                mediaName = (map["mediaName"] as? String).orEmpty(),
                replyToId = (map["replyToId"] as? String).orEmpty(),
                replyPreview = (map["replyPreview"] as? String).orEmpty(),
                pinned = map["pinned"] as? Boolean ?: false,
                deleted = map["deleted"] as? Boolean ?: false,
                reactions = parsedReacts,
                timestampMs = (map["timestampMs"] as? Number)?.toLong() ?: System.currentTimeMillis()
            )
        }
    }
}

data class VoiceRoomParticipant(
    val username: String,
    val userId: String = "",
    val displayName: String = "",
    val muted: Boolean = false,
    val forceMuted: Boolean = false,
    val speaking: Boolean = false,
    val joinedAtMs: Long = System.currentTimeMillis()
) {
    fun effectiveMuted(): Boolean = muted || forceMuted

    fun toMap(): Map<String, Any> = hashMapOf(
        "username" to CommunityHubItem.cleanHandle(username),
        "userId" to userId,
        "displayName" to displayName,
        "muted" to muted,
        "forceMuted" to forceMuted,
        "speaking" to speaking,
        "joinedAtMs" to joinedAtMs
    )

    companion object {
        fun fromMap(map: Map<String, Any?>): VoiceRoomParticipant? {
            val u = CommunityHubItem.cleanHandle(map["username"] as? String)
            if (u.isEmpty()) return null
            return VoiceRoomParticipant(
                username = u,
                userId = (map["userId"] as? String).orEmpty(),
                displayName = DisplayNameUtils.resolveDisplayTitle(
                    "",
                    (map["displayName"] as? String).orEmpty(),
                    u
                ),
                muted = map["muted"] as? Boolean ?: false,
                forceMuted = map["forceMuted"] as? Boolean ?: false,
                speaking = map["speaking"] as? Boolean ?: false,
                joinedAtMs = (map["joinedAtMs"] as? Number)?.toLong() ?: System.currentTimeMillis()
            )
        }
    }
}
