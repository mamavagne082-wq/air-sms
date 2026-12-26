
package com.airhybrid.app.core

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyPair

/**
 * Lightweight local persistence for the device owner's OWN identity, contacts, settings, and chats.
 * Relayed packets for third parties are NEVER passed to or stored in AppStore.
 */
class AppStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mediaDir = File(appContext.filesDir, "media").apply { mkdirs() }

    val identityKeyPair: KeyPair by lazy { loadOrCreateIdentity() }
    val deviceId: String by lazy {
        prefs.getString(KEY_DEVICE_ID, null) ?: CryptoManager.deriveDeviceId(identityKeyPair.public).also {
            prefs.edit().putString(KEY_DEVICE_ID, it).apply()
        }
    }
    val publicKeyBase64: String by lazy { CryptoManager.encodePublicKey(identityKeyPair.public) }

    var displayName: String
        get() = prefs.getString(KEY_DISPLAY_NAME, null) ?: defaultDeviceName()
        set(value) {
            val clean = value.trim().take(32).ifEmpty { defaultDeviceName() }
            prefs.edit().putString(KEY_DISPLAY_NAME, clean).apply()
        }

    var currentTheme: AppTheme
        get() = AppTheme.fromId(prefs.getString(KEY_THEME, AppTheme.MIDNIGHT.id))
        set(value) {
            prefs.edit().putString(KEY_THEME, value.id).apply()
        }

    var userEmail: String
        get() = prefs.getString(KEY_USER_EMAIL, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_USER_EMAIL, value.trim().lowercase()).apply()
        }

    var username: String
        get() = prefs.getString(KEY_USERNAME, null) ?: defaultUsername()
        set(value) {
            val clean = value.trim().lowercase().removePrefix("@").replace(Regex("[^a-z0-9._]"), "")
            prefs.edit().putString(KEY_USERNAME, clean.ifEmpty { defaultUsername() }).apply()
        }

    var aboutStatus: String
        get() = prefs.getString(KEY_ABOUT, "Available").orEmpty().ifBlank { "Available" }
        set(value) {
            prefs.edit().putString(KEY_ABOUT, value.trim().take(60).ifEmpty { "Available" }).apply()
        }

    var profileAvatarPath: String
        get() = prefs.getString(KEY_AVATAR_PATH, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_AVATAR_PATH, value).apply()
        }

    fun getProfileAvatarFile(): File = File(appContext.filesDir, "profile_avatar.jpg")

    fun savePeerAvatar(peerId: String, jpegBytes: ByteArray): File {
        val dir = File(appContext.filesDir, "avatars").apply { mkdirs() }
        val file = File(dir, "${peerId.replace(Regex("[^a-zA-Z0-9._-]"), "_")}.jpg")
        file.writeBytes(jpegBytes)
        return file
    }

    fun deletePeerAvatar(peerId: String) {
        val file = File(File(appContext.filesDir, "avatars"), "${peerId.replace(Regex("[^a-zA-Z0-9._-]"), "_")}.jpg")
        runCatching { file.delete() }
    }

    fun clearProfileAvatar() {
        runCatching { getProfileAvatarFile().delete() }
        profileAvatarPath = ""
    }

    var isSignedIn: Boolean
        get() = prefs.getBoolean(KEY_SIGNED_IN, false) && userEmail.isNotBlank()
        set(value) {
            prefs.edit().putBoolean(KEY_SIGNED_IN, value).apply()
        }

    fun signInWithGmail(email: String, name: String, customUsername: String = "") {
        val cleanEmail = email.trim().lowercase()
        val cleanName = name.trim().take(32).ifEmpty {
            cleanEmail.substringBefore("@").replaceFirstChar { it.uppercaseChar() }.ifEmpty { defaultDeviceName() }
        }
        val cleanUser = customUsername.trim().lowercase().removePrefix("@")
            .replace(Regex("[^a-z0-9._]"), "")
            .ifEmpty { cleanEmail.substringBefore("@").replace(Regex("[^a-z0-9._]"), "").ifEmpty { defaultUsername() } }
        prefs.edit()
            .putString(KEY_USER_EMAIL, cleanEmail)
            .putString(KEY_DISPLAY_NAME, cleanName)
            .putString(KEY_USERNAME, cleanUser)
            .putBoolean(KEY_SIGNED_IN, true)
            .apply()
    }

    private fun defaultUsername(): String {
        val base = userEmail.substringBefore("@").replace(Regex("[^a-z0-9]"), "")
        return if (base.isNotEmpty()) base else "user${deviceId.take(4)}"
    }

    fun signOut() {
        prefs.edit()
            .putBoolean(KEY_SIGNED_IN, false)
            .remove(KEY_USER_EMAIL)
            .apply()
    }

    var floatingHeadEnabled: Boolean
        get() = false
        set(_) {
            prefs.edit().putBoolean(KEY_FLOATING_HEAD, false).apply()
        }

    private fun loadOrCreateIdentity(): KeyPair {
        val pubB64 = prefs.getString(KEY_PUBLIC_KEY, null)
        val privB64 = prefs.getString(KEY_PRIVATE_KEY, null)
        if (!pubB64.isNullOrEmpty() && !privB64.isNullOrEmpty()) {
            val pub = CryptoManager.decodePublicKey(pubB64)
            val priv = CryptoManager.decodePrivateKey(privB64)
            if (pub != null && priv != null) {
                return KeyPair(pub, priv)
            }
        }
        val kp = CryptoManager.generateIdentityKeyPair()
        prefs.edit()
            .putString(KEY_PUBLIC_KEY, CryptoManager.encodePublicKey(kp.public))
            .putString(KEY_PRIVATE_KEY, CryptoManager.encodePrivateKey(kp.private))
            .apply()
        return kp
    }

    private fun defaultDeviceName(): String {
        val model = Build.MODEL?.trim().orEmpty()
        return if (model.isNotEmpty()) model.take(20) else "AM Air sms User"
    }

    // --- Blocked Peers ---

    @Synchronized
    fun getBlockedPeerIds(): Set<String> =
        prefs.getStringSet(KEY_BLOCKED, emptySet())?.toSet() ?: emptySet()

    @Synchronized
    fun isBlocked(peerId: String): Boolean = getBlockedPeerIds().contains(peerId)

    @Synchronized
    fun setBlocked(peerId: String, blocked: Boolean) {
        val next = getBlockedPeerIds().toMutableSet()
        if (blocked) next.add(peerId) else next.remove(peerId)
        prefs.edit().putStringSet(KEY_BLOCKED, next).apply()
    }

    // --- Accepted Contacts (Chats Tab ONLY) & Hidden Known Peers (Routing / Search Cache) ---

    @Synchronized
    fun runStartupMigrationIfNeeded() {
        if (prefs.getBoolean(KEY_MIGRATED_V2, false)) return
        val rawAll = readPeerArray(KEY_PEERS)
        val mergedByKey = linkedMapOf<String, Peer>()
        val hiddenKnown = mutableListOf<Peer>()

        for (p in rawAll) {
            val hasHistory = getMessages(p.id).isNotEmpty() || p.lastMessageTime > 0L
            val isManual = !p.id.startsWith("p2p_")
            val shouldAccept = p.isAccepted || hasHistory || (isManual && p.publicKeyBase64.isNotEmpty())
            if (!shouldAccept) {
                hiddenKnown.add(p.copy(isAccepted = false))
                continue
            }
            val key = p.canonicalKey()
            val prev = mergedByKey[key]
            if (prev == null) {
                mergedByKey[key] = p.copy(isAccepted = true)
            } else {
                val primary = if (p.lastMessageTime > prev.lastMessageTime ||
                    (getMessages(p.id).size > getMessages(prev.id).size)
                ) p else prev
                val secondary = if (primary === p) prev else p
                mergedByKey[key] = primary.copy(
                    name = primary.name.ifBlank { secondary.name },
                    username = primary.username.ifBlank { secondary.username },
                    email = primary.email.ifBlank { secondary.email },
                    publicKeyBase64 = primary.publicKeyBase64.ifBlank { secondary.publicKeyBase64 },
                    lanIp = primary.lanIp.ifBlank {
                        secondary.lanIp.ifBlank { secondary.address.takeIf { it.contains('.') }.orEmpty() }
                    },
                    meshEndpointId = primary.meshEndpointId.ifBlank {
                        secondary.meshEndpointId.ifBlank { secondary.address.takeIf { it.contains(':') }.orEmpty() }
                    },
                    address = primary.address.ifBlank { secondary.address },
                    lastSeen = maxOf(primary.lastSeen, secondary.lastSeen),
                    isFavorite = primary.isFavorite || secondary.isFavorite,
                    unreadCount = primary.unreadCount + secondary.unreadCount,
                    isAccepted = true
                )
            }
        }

        savePeers(mergedByKey.values.toList())
        saveKnownPeers(hiddenKnown)
        prefs.edit().putBoolean(KEY_MIGRATED_V2, true).apply()
    }

    @Synchronized
    fun getPeers(): List<Peer> = readPeerArray(KEY_PEERS).filter { it.isAccepted }

    @Synchronized
    fun getKnownPeers(): List<Peer> = readPeerArray(KEY_KNOWN_PEERS)

    @Synchronized
    fun searchKnownPeersByExactQuery(query: String): List<Peer> {
        val q = query.trim().lowercase().removePrefix("@")
        if (q.isEmpty()) return emptyList()
        return getKnownPeers().filter { kp ->
            kp.username.lowercase() == q ||
                kp.email.lowercase() == q ||
                kp.id.lowercase() == q ||
                kp.name.lowercase() == q
        }
    }

    private fun readPeerArray(prefKey: String): List<Peer> {
        val raw = prefs.getString(prefKey, null) ?: return emptyList()
        val blocked = getBlockedPeerIds()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val id = obj.getString("id")
                    add(
                        Peer(
                            id = id,
                            name = obj.optString("name", id.take(8)),
                            lastSeen = obj.optLong("lastSeen", 0L),
                            route = runCatching { RouteMode.valueOf(obj.optString("route", "MESH")) }
                                .getOrDefault(RouteMode.MESH),
                            address = obj.optString("address", ""),
                            port = obj.optInt("port", 0),
                            publicKeyBase64 = obj.optString("publicKey", ""),
                            isBlocked = blocked.contains(id),
                            unreadCount = obj.optInt("unread", 0),
                            email = obj.optString("email", ""),
                            username = obj.optString("username", ""),
                            lastMessagePreview = obj.optString("lastPreview", ""),
                            lastMessageTime = obj.optLong("lastMsgTime", 0L),
                            lastMessageOutgoing = obj.optBoolean("lastOut", false),
                            lastMessageDelivered = obj.optBoolean("lastDeliv", false),
                            isFavorite = obj.optBoolean("fav", false),
                            isGroup = obj.optBoolean("group", false),
                            isAccepted = obj.optBoolean("accepted", prefKey == KEY_PEERS),
                            lanIp = obj.optString("lanIp", ""),
                            meshEndpointId = obj.optString("meshId", ""),
                            avatarPath = obj.optString("avatarPath", ""),
                            nickname = obj.optString("nickname", "")
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun getPeer(peerId: String): Peer? {
        val accepted = readPeerArray(KEY_PEERS)
        accepted.firstOrNull { it.id == peerId }?.let { return it }
        return readPeerArray(KEY_KNOWN_PEERS).firstOrNull { it.id == peerId }
    }

    @Synchronized
    fun upsertKnownPeerOnly(peer: Peer) {
        if (peer.id == deviceId || peer.id.isBlank()) return
        val incomingKey = peer.canonicalKey()
        val accepted = readPeerArray(KEY_PEERS).toMutableList()
        val matchIdx = accepted.indexOfFirst {
            it.id == peer.id || it.canonicalKey() == incomingKey
        }
        if (matchIdx >= 0) {
            accepted[matchIdx] = mergePeer(accepted[matchIdx], peer, forceAccepted = true)
            savePeers(accepted)
            return
        }

        val known = readPeerArray(KEY_KNOWN_PEERS).toMutableList()
        val kIdx = known.indexOfFirst {
            it.id == peer.id || it.canonicalKey() == incomingKey
        }
        if (kIdx >= 0) {
            known[kIdx] = mergePeer(known[kIdx], peer, forceAccepted = false)
        } else {
            known.add(peer.copy(isAccepted = false, isBlocked = isBlocked(peer.id)))
        }
        saveKnownPeers(known.take(150))
    }

    @Synchronized
    fun upsertPeer(peer: Peer) {
        if (peer.id == deviceId || peer.id.isBlank()) return
        val peers = readPeerArray(KEY_PEERS).toMutableList()
        val incomingKey = peer.canonicalKey()
        val idx = peers.indexOfFirst {
            it.id == peer.id || it.canonicalKey() == incomingKey
        }
        if (idx >= 0) {
            peers[idx] = mergePeer(peers[idx], peer, forceAccepted = true)
        } else {
            val cached = readPeerArray(KEY_KNOWN_PEERS)
                .firstOrNull { it.id == peer.id || it.canonicalKey() == incomingKey }
            val merged = if (cached != null) mergePeer(peer, cached, forceAccepted = true)
            else peer.copy(isAccepted = true, isBlocked = isBlocked(peer.id))
            peers.add(merged)
        }
        savePeers(peers)
    }

    private fun mergePeer(base: Peer, update: Peer, forceAccepted: Boolean): Peer {
        val nextLanIp = update.lanIp.ifBlank {
            update.address.takeIf { it.contains('.') }.orEmpty()
        }.ifBlank { base.lanIp }
        val nextMeshId = update.meshEndpointId.ifBlank {
            update.address.takeIf { it.contains(':') }.orEmpty()
        }.ifBlank { base.meshEndpointId }
        val bestRoute = if (update.lastSeen >= base.lastSeen) update.route else base.route
        return base.copy(
            name = update.name.ifBlank { base.name },
            lastSeen = maxOf(base.lastSeen, update.lastSeen),
            route = bestRoute,
            address = update.address.ifBlank { base.address },
            port = if (update.port > 0) update.port else base.port,
            publicKeyBase64 = update.publicKeyBase64.ifBlank { base.publicKeyBase64 },
            isBlocked = isBlocked(base.id),
            unreadCount = maxOf(base.unreadCount, update.unreadCount),
            email = base.email.ifBlank { update.email },
            username = base.username.ifBlank { update.username },
            lastMessagePreview = update.lastMessagePreview.ifBlank { base.lastMessagePreview },
            lastMessageTime = maxOf(base.lastMessageTime, update.lastMessageTime),
            lastMessageOutgoing = if (update.lastMessageTime >= base.lastMessageTime && update.lastMessageTime > 0L)
                update.lastMessageOutgoing else base.lastMessageOutgoing,
            lastMessageDelivered = if (update.lastMessageTime >= base.lastMessageTime && update.lastMessageTime > 0L)
                update.lastMessageDelivered else base.lastMessageDelivered,
            isFavorite = base.isFavorite || update.isFavorite,
            isGroup = base.isGroup || update.isGroup,
            isAccepted = forceAccepted || base.isAccepted || update.isAccepted,
            lanIp = nextLanIp,
            meshEndpointId = nextMeshId,
            avatarPath = update.avatarPath.ifBlank { base.avatarPath },
            nickname = update.nickname.ifBlank { base.nickname }
        )
    }

    @Synchronized
    fun setPeerNickname(peerId: String, nickname: String) {
        val clean = nickname.trim().take(32)
        val peers = readPeerArray(KEY_PEERS).map {
            if (it.id == peerId) it.copy(nickname = clean) else it
        }
        savePeers(peers)
    }

    @Synchronized
    fun setPeerAvatarPath(peerId: String, avatarPath: String) {
        val peers = readPeerArray(KEY_PEERS).map {
            if (it.id == peerId) it.copy(avatarPath = avatarPath) else it
        }
        savePeers(peers)
    }

    @Synchronized
    fun removeContact(peerId: String) {
        clearChat(peerId)
        val remaining = readPeerArray(KEY_PEERS).filterNot { it.id == peerId }
        savePeers(remaining)
    }

    @Synchronized
    fun editMessage(peerId: String, messageId: String, newText: String): Boolean {
        var found = false
        val updated = getMessages(peerId).map {
            if (it.id == messageId && !it.deleted) {
                found = true
                it.copy(text = newText, edited = true)
            } else it
        }
        if (found) saveMessages(peerId, updated)
        return found
    }

    @Synchronized
    fun deleteMessageForMe(peerId: String, messageId: String) {
        val remaining = getMessages(peerId).filterNot { it.id == messageId }
        saveMessages(peerId, remaining)
    }

    @Synchronized
    fun markMessageDeletedForEveryone(peerId: String, messageId: String, byMe: Boolean): Boolean {
        var found = false
        val placeholder = if (byMe) "You deleted this message" else "This message was deleted"
        val updated = getMessages(peerId).map {
            if (it.id == messageId) {
                found = true
                it.copy(
                    type = PacketType.TEXT,
                    text = placeholder,
                    attachmentPath = "",
                    attachmentName = "",
                    deleted = true,
                    edited = false
                )
            } else it
        }
        if (found) saveMessages(peerId, updated)
        return found
    }

    private fun saveKnownPeers(peers: List<Peer>) {
        prefs.edit().putString(KEY_KNOWN_PEERS, serializePeerList(peers)).apply()
    }

    @Synchronized
    fun toggleFavorite(peerId: String) {
        val updated = getPeers().map { if (it.id == peerId) it.copy(isFavorite = !it.isFavorite) else it }
        savePeers(updated)
    }

    @Synchronized
    fun markAllRead() {
        val updated = getPeers().map { it.copy(unreadCount = 0) }
        savePeers(updated)
    }

    @Synchronized
    fun getCallLogs(): List<CallLogEntry> {
        val raw = prefs.getString(KEY_CALL_LOGS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        CallLogEntry(
                            id = o.optString("id"),
                            peerId = o.optString("peerId"),
                            peerName = o.optString("peerName"),
                            isVideo = o.optBoolean("isVideo", false),
                            isOutgoing = o.optBoolean("isOut", true),
                            timestamp = o.optLong("ts", 0L),
                            routeMode = runCatching { RouteMode.valueOf(o.optString("route", "MESH")) }
                                .getOrDefault(RouteMode.MESH)
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun addCallLog(entry: CallLogEntry) {
        val list = getCallLogs().toMutableList()
        list.add(0, entry)
        val trimmed = list.take(50)
        val arr = JSONArray()
        trimmed.forEach {
            arr.put(JSONObject().apply {
                put("id", it.id)
                put("peerId", it.peerId)
                put("peerName", it.peerName)
                put("isVideo", it.isVideo)
                put("isOut", it.isOutgoing)
                put("ts", it.timestamp)
                put("route", it.routeMode.name)
            })
        }
        prefs.edit().putString(KEY_CALL_LOGS, arr.toString()).apply()
    }

    @Synchronized
    fun incrementUnread(peerId: String) {
        val peers = getPeers().map {
            if (it.id == peerId) it.copy(unreadCount = it.unreadCount + 1) else it
        }
        savePeers(peers)
    }

    @Synchronized
    fun clearUnread(peerId: String) {
        val peers = getPeers().map {
            if (it.id == peerId) it.copy(unreadCount = 0) else it
        }
        savePeers(peers)
    }

    @Synchronized
    fun getTotalUnread(): Int = getPeers().sumOf { if (it.isBlocked) 0 else it.unreadCount }

    private fun savePeers(peers: List<Peer>) {
        prefs.edit().putString(KEY_PEERS, serializePeerList(peers)).apply()
    }

    private fun serializePeerList(peers: List<Peer>): String {
        val arr = JSONArray()
        peers.sortedByDescending { maxOf(it.lastMessageTime, it.lastSeen) }.forEach { p ->
            arr.put(JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("lastSeen", p.lastSeen)
                put("route", p.route.name)
                put("address", p.address)
                put("port", p.port)
                put("publicKey", p.publicKeyBase64)
                put("unread", p.unreadCount)
                put("email", p.email)
                put("username", p.username)
                put("lastPreview", p.lastMessagePreview)
                put("lastMsgTime", p.lastMessageTime)
                put("lastOut", p.lastMessageOutgoing)
                put("lastDeliv", p.lastMessageDelivered)
                put("fav", p.isFavorite)
                put("group", p.isGroup)
                put("accepted", p.isAccepted)
                put("lanIp", p.lanIp)
                put("meshId", p.meshEndpointId)
                put("avatarPath", p.avatarPath)
                put("nickname", p.nickname)
            })
        }
        return arr.toString()
    }

    // --- Shared Session Key Derivation ---

    fun deriveSessionKey(peerId: String): ByteArray {
        val peerPubB64 = getPeer(peerId)?.publicKeyBase64.orEmpty()
        if (peerPubB64.isNotEmpty()) {
            val peerPub = CryptoManager.decodePublicKey(peerPubB64)
            if (peerPub != null) {
                return CryptoManager.deriveSharedKey(identityKeyPair.private, peerPub)
            }
        }
        return CryptoManager.deriveBootstrapKey(deviceId, peerId)
    }

    // --- Own Messages ---

    @Synchronized
    fun getMessages(peerId: String): List<ChatMessage> {
        val raw = prefs.getString("$KEY_MSG_PREFIX$peerId", null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    ChatMessage.fromJson(arr.getJSONObject(i))?.let { add(it) }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun appendMessage(message: ChatMessage) {
        val existing = getMessages(message.peerId).toMutableList()
        if (existing.any { it.id == message.id }) return
        existing.add(message)
        val trimmed = if (existing.size > MAX_MESSAGES_PER_PEER) {
            existing.takeLast(MAX_MESSAGES_PER_PEER)
        } else {
            existing
        }
        saveMessages(message.peerId, trimmed)

        val preview = when (message.type) {
            PacketType.VOICE -> "Voice note"
            PacketType.IMAGE -> "Photo"
            PacketType.FILE -> message.attachmentName.ifBlank { "File" }
            else -> message.text.take(60)
        }
        val peers = getPeers().map { p ->
            if (p.id == message.peerId) {
                p.copy(
                    lastMessagePreview = preview,
                    lastMessageTime = message.timestamp,
                    lastMessageOutgoing = message.isOutgoing,
                    lastMessageDelivered = message.delivered,
                    lastSeen = maxOf(p.lastSeen, message.timestamp),
                    route = message.routeMode
                )
            } else p
        }
        savePeers(peers)
    }

    @Synchronized
    fun markMessageDelivered(peerId: String, messageId: String) {
        val updated = getMessages(peerId).map {
            if (it.id == messageId) it.copy(delivered = true, deliveryStatus = MessageStatus.DELIVERED) else it
        }
        saveMessages(peerId, updated)
    }

    @Synchronized
    fun updateMessageStatus(peerId: String, messageId: String, status: MessageStatus) {
        val updated = getMessages(peerId).map {
            if (it.id == messageId) it.copy(
                delivered = status == MessageStatus.DELIVERED,
                deliveryStatus = status
            ) else it
        }
        saveMessages(peerId, updated)
    }

    @Synchronized
    fun getPendingOutgoingMessages(): List<ChatMessage> {
        val result = mutableListOf<ChatMessage>()
        getPeers().forEach { peer ->
            getMessages(peer.id).forEach { msg ->
                if (msg.isOutgoing && !msg.deleted && msg.deliveryStatus == MessageStatus.PENDING) {
                    result.add(msg)
                }
            }
        }
        return result.sortedBy { it.timestamp }
    }

    @Synchronized
    fun clearChat(peerId: String) {
        val msgs = getMessages(peerId)
        msgs.forEach { msg ->
            if (msg.attachmentPath.isNotEmpty()) {
                runCatching { File(msg.attachmentPath).delete() }
            }
        }
        prefs.edit().remove("$KEY_MSG_PREFIX$peerId").apply()
    }

    private fun saveMessages(peerId: String, messages: List<ChatMessage>) {
        val arr = JSONArray()
        messages.forEach { arr.put(it.toJson()) }
        prefs.edit().putString("$KEY_MSG_PREFIX$peerId", arr.toString()).apply()
    }

    // --- Own Attachment Files ---

    fun saveOwnMediaFile(fileName: String, bytes: ByteArray): File {
        val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(64)
        val file = File(mediaDir, "${System.currentTimeMillis()}_$safeName")
        file.writeBytes(bytes)
        return file
    }

    fun createVoiceNoteFile(): File =
        File(mediaDir, "voice_${System.currentTimeMillis()}.m4a")

    companion object {
        private const val PREFS_NAME = "airhybrid_prefs"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DISPLAY_NAME = "display_name"
        private const val KEY_USER_EMAIL = "user_email"
        private const val KEY_USERNAME = "username"
        private const val KEY_ABOUT = "about_status"
        private const val KEY_AVATAR_PATH = "profile_avatar_path"
        private const val KEY_CALL_LOGS = "call_logs"
        private const val KEY_SIGNED_IN = "is_signed_in"
        private const val KEY_PUBLIC_KEY = "ec_pub"
        private const val KEY_PRIVATE_KEY = "ec_priv"
        private const val KEY_THEME = "theme"
        private const val KEY_FLOATING_HEAD = "floating_head"
        private const val KEY_BLOCKED = "blocked_peers"
        private const val KEY_PEERS = "known_peers"
        private const val KEY_KNOWN_PEERS = "hidden_routing_peers"
        private const val KEY_MIGRATED_V2 = "migrated_canonical_v2"
        private const val KEY_MSG_PREFIX = "msgs_"
        private const val MAX_MESSAGES_PER_PEER = 300
    }
}
