package com.airhybrid.app.core

import android.content.Context
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyPair
import java.util.concurrent.ConcurrentHashMap

/**
 * Single Source of Truth local persistence for the device owner's identity, contacts,
 * settings, and unified message timelines.
 *
 * Critical guarantees:
 * - Every conversation thread is stored, queried, and emitted under ONE canonical lowercase key:
 *   `canonicalPeerId = username.trim().lowercase().removePrefix("@")` (fallback: email -> name -> id).
 * - Never stores message threads under raw displayName, lanIp, meshEndpointId, or transport IDs.
 * - Real EC deviceId is preserved on Peer.id for wire routing & ECDH encryption.
 * - Reactive StateFlows notify Home Chats list and open Chat screens in milliseconds.
 * - Relayed packets for third parties are NEVER passed to or stored in AppStore.
 */
class AppStore private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mediaDir = File(appContext.filesDir, "media").apply { mkdirs() }

    val identityKeyPair: KeyPair by lazy { loadOrCreateIdentity() }
    val deviceId: String by lazy {
        prefs.getString(KEY_DEVICE_ID, null) ?: CryptoManager.deriveDeviceId(identityKeyPair.public).also {
            prefs.edit().putString(KEY_DEVICE_ID, it).apply()
        }
    }
    val userId: String
        get() {
            val saved = prefs.getString(KEY_USER_ID, null)?.trim().orEmpty()
            val storedEmail = prefs.getString(KEY_USER_EMAIL, null)?.trim().orEmpty()
            val storedUser = prefs.getString(KEY_USERNAME, null)?.trim()?.removePrefix("@").orEmpty()
            if (storedEmail.equals(OWNER_EMAIL, ignoreCase = true) &&
                storedUser.equals(OWNER_USERNAME, ignoreCase = true)
            ) {
                if (saved != OWNER_USER_ID) {
                    prefs.edit().putString(KEY_USER_ID, OWNER_USER_ID).apply()
                }
                return OWNER_USER_ID
            }
            if (saved.isNotBlank()) return saved
            val pending = deriveShortUserId(deviceId)
            prefs.edit().putString(KEY_USER_ID, pending).apply()
            return pending
        }

    @Synchronized
    fun updateAssignedUserId(newUid: String): Boolean {
        val clean = newUid.trim()
        if (!isValidSequentialUid(clean)) return false
        val isVerifiedOwner = userEmail.equals(OWNER_EMAIL, ignoreCase = true) &&
            username.equals(OWNER_USERNAME, ignoreCase = true)
        val finalUid = if (isVerifiedOwner) OWNER_USER_ID else clean
        if (prefs.getString(KEY_USER_ID, null) != finalUid) {
            prefs.edit().putString(KEY_USER_ID, finalUid).apply()
        }
        return true
    }
    val accountCreatedAtMs: Long
        get() {
            val existing = prefs.getLong(KEY_ACCOUNT_CREATED_AT, 0L)
            if (existing > 0L) return existing
            val now = System.currentTimeMillis()
            prefs.edit().putLong(KEY_ACCOUNT_CREATED_AT, now).apply()
            return now
        }
    val publicKeyBase64: String by lazy { CryptoManager.encodePublicKey(identityKeyPair.public) }

    var displayName: String
        get() = prefs.getString(KEY_DISPLAY_NAME, null) ?: defaultDeviceName()
        set(value) {
            val clean = value.trim().take(32).ifEmpty { defaultDeviceName() }
            prefs.edit().putString(KEY_DISPLAY_NAME, clean).apply()
        }

    var lastDisplayNameChangeAt: Long
        get() = prefs.getLong(KEY_LAST_DISPLAY_NAME_CHANGE_AT, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_DISPLAY_NAME_CHANGE_AT, value.coerceAtLeast(0L)).apply()
        }

    fun canChangeDisplayNameNow(): Boolean {
        if (isOwner) return true
        val last = lastDisplayNameChangeAt
        if (last <= 0L) return true
        return System.currentTimeMillis() - last >= DISPLAY_NAME_COOLDOWN_MS
    }

    fun displayNameCooldownRemainingMs(): Long {
        if (isOwner || lastDisplayNameChangeAt <= 0L) return 0L
        return (DISPLAY_NAME_COOLDOWN_MS - (System.currentTimeMillis() - lastDisplayNameChangeAt)).coerceAtLeast(0L)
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
            var clean = value.trim().lowercase().removePrefix("@").replace(Regex("[^a-z0-9._]"), "")
            if (clean.equals(OWNER_USERNAME, ignoreCase = true) && !userEmail.equals(OWNER_EMAIL, ignoreCase = true)) {
                clean = defaultUsername()
            }
            prefs.edit().putString(KEY_USERNAME, clean.ifEmpty { defaultUsername() }).apply()
        }

    var aboutStatus: String
        get() = prefs.getString(KEY_ABOUT, "Available").orEmpty().ifBlank { "Available" }
        set(value) {
            prefs.edit().putString(KEY_ABOUT, value.trim().take(60).ifEmpty { "Available" }).apply()
        }

    var emojiStatus: String
        get() = prefs.getString(KEY_EMOJI_STATUS, "🟢").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_EMOJI_STATUS, value.take(4)).apply()
        }

    var accentBubbleHex: String
        get() = prefs.getString(KEY_ACCENT_HEX, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_ACCENT_HEX, value.trim()).apply()
        }

    var chatWallpaperId: String
        get() = prefs.getString(KEY_WALLPAPER_ID, "doodle").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_WALLPAPER_ID, value.trim()).apply()
        }

    var customWallpaperPath: String
        get() = prefs.getString(KEY_WALLPAPER_PATH, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_WALLPAPER_PATH, value.trim()).apply()
        }

    // --- Security & Privacy Suite (App Lock PIN, Timeout, FLAG_SECURE) ---

    var appLockEnabled: Boolean
        get() = prefs.getBoolean(KEY_APP_LOCK_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_APP_LOCK_ENABLED, value).apply()
        }

    var appLockTimeoutMs: Long
        get() = prefs.getLong(KEY_APP_LOCK_TIMEOUT, 0L)
        set(value) {
            prefs.edit().putLong(KEY_APP_LOCK_TIMEOUT, value).apply()
        }

    var blockScreenshots: Boolean
        get() = prefs.getBoolean(KEY_BLOCK_SCREENSHOTS, false)
        set(value) {
            prefs.edit().putBoolean(KEY_BLOCK_SCREENSHOTS, value).apply()
        }

    var requestPrivacy: RequestPrivacy
        get() = RequestPrivacy.fromCode(prefs.getString(KEY_REQUEST_PRIVACY, RequestPrivacy.EVERYONE.code))
        set(value) {
            prefs.edit().putString(KEY_REQUEST_PRIVACY, value.code).apply()
        }

    var pendingInviteCode: String
        get() = prefs.getString(KEY_PENDING_INVITE_CODE, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_PENDING_INVITE_CODE, value.trim()).apply()
        }

    var communityAnonymousMode: Boolean
        get() = prefs.getBoolean(KEY_COMMUNITY_ANON_MODE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_COMMUNITY_ANON_MODE, value).apply()
        }

    fun anonAlias(): String {
        val suffix = userId.takeLast(4).ifBlank { deviceId.take(4) }
        return "Anonymous-$suffix"
    }

    fun getUserNote(targetKeyRaw: String): String {
        val k = resolveConversationKey(targetKeyRaw)
        if (k.isBlank()) return ""
        return prefs.getString("$KEY_USER_NOTE_PREFIX$k", "").orEmpty()
    }

    fun setUserNote(targetKeyRaw: String, note: String) {
        val k = resolveConversationKey(targetKeyRaw)
        if (k.isBlank()) return
        prefs.edit().putString("$KEY_USER_NOTE_PREFIX$k", note.trim().take(240)).apply()
    }

    fun setAppLockPin(pin4: String) {
        val hash = CryptoManager.sha256("pin:$pin4".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        prefs.edit().putString(KEY_APP_LOCK_PIN_HASH, hash).apply()
    }

    fun hasAppLockPin(): Boolean = !prefs.getString(KEY_APP_LOCK_PIN_HASH, null).isNullOrBlank()

    fun verifyAppLockPin(pin4: String): Boolean {
        val saved = prefs.getString(KEY_APP_LOCK_PIN_HASH, null) ?: return false
        val hash = CryptoManager.sha256("pin:$pin4".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return saved == hash
    }

    fun isBatterySaverThrottled(): Boolean {
        return runCatching {
            val bm = appContext.getSystemService(Context.BATTERY_SERVICE) as? android.os.BatteryManager
            val pct = bm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100
            val charging = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                bm?.isCharging == true
            } else false
            pct in 1..14 && !charging
        }.getOrDefault(false)
    }

    @Synchronized
    fun setDisappearingTimer(peerIdOrKey: String, durationMs: Long) {
        val convKey = resolveConversationKey(peerIdOrKey)
        val peers = readPeerArray(KEY_PEERS).map {
            if (it.canonicalConversationKey() == convKey || it.id == peerIdOrKey) {
                it.copy(disappearMs = durationMs)
            } else it
        }
        savePeers(peers)
        pruneDisappearingMessages(convKey)
    }

    @Synchronized
    fun pruneDisappearingMessages(peerIdOrKey: String) {
        val convKey = resolveConversationKey(peerIdOrKey)
        val peer = getPeerByAnyId(convKey) ?: return
        val ttl = peer.disappearMs
        if (ttl <= 0L) return
        val now = System.currentTimeMillis()
        val msgs = readMessagesDirect(convKey)
        val kept = msgs.filter { now - it.timestamp <= ttl }
        if (kept.size != msgs.size) {
            saveMessages(convKey, kept)
            refreshPeerPreviewFromMessages(convKey, kept)
        }
    }

    @Synchronized
    fun createGroupChat(name: String, memberPeers: List<Peer>): Peer {
        val groupId = "grp_${java.util.UUID.randomUUID().toString().take(10)}"
        val memberIds = (memberPeers.map { it.id } + deviceId).distinct()
        val groupPeer = Peer(
            id = groupId,
            name = name.trim().take(32).ifEmpty { "New Group" },
            username = groupId,
            lastSeen = System.currentTimeMillis(),
            route = RouteMode.MESH,
            isGroup = true,
            isAccepted = true,
            memberIds = memberIds
        )
        upsertPeer(groupPeer)
        return groupPeer
    }

    // --- Saved Messages (Telegram-style self-chat stored privately on-device) ---

    fun getOrCreateSavedMessagesPeer(): Peer {
        val existing = getPeerByAnyId(SAVED_MESSAGES_KEY)
        if (existing != null) return existing
        val selfPeer = Peer(
            id = SAVED_MESSAGES_KEY,
            name = "Saved Messages",
            username = SAVED_MESSAGES_KEY,
            lastSeen = System.currentTimeMillis(),
            route = RouteMode.ONLINE,
            isFavorite = true,
            isAccepted = true,
            emojiStatus = "🔖"
        )
        upsertPeer(selfPeer)
        return selfPeer
    }

    // --- 24h Messenger-Style Notes (Online only) ---

    @Synchronized
    fun getActiveNotes(): List<NoteEntry> {
        val raw = prefs.getString(KEY_NOTES, null) ?: return emptyList()
        val list = runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    NoteEntry.fromJson(arr.getJSONObject(i))?.let { if (!it.isExpired()) add(it) }
                }
            }
        }.getOrDefault(emptyList())
        return list.sortedByDescending { it.createdAt }
    }

    @Synchronized
    fun upsertNote(note: NoteEntry) {
        val list = getActiveNotes().filterNot { it.peerKey == note.peerKey }.toMutableList()
        list.add(0, note)
        saveNotes(list)
    }

    @Synchronized
    fun deleteMyNote() {
        val remaining = getActiveNotes().filterNot { it.isMine }
        saveNotes(remaining)
    }

    private fun saveNotes(list: List<NoteEntry>) {
        val arr = JSONArray()
        list.take(50).forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_NOTES, arr.toString()).apply()
        sharedNotesFlow.value = list
    }

    // --- 24h WhatsApp/Telegram-Style Stories (Online only) ---

    @Synchronized
    fun getActiveStories(): List<StoryEntry> {
        val raw = prefs.getString(KEY_STORIES, null) ?: return emptyList()
        val list = runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    StoryEntry.fromJson(arr.getJSONObject(i))?.let { if (!it.isExpired()) add(it) }
                }
            }
        }.getOrDefault(emptyList())
        return list.sortedByDescending { it.createdAt }
    }

    @Synchronized
    fun upsertStory(story: StoryEntry) {
        val list = getActiveStories().filterNot { it.id == story.id }.toMutableList()
        list.add(0, story)
        saveStories(list)
    }

    @Synchronized
    fun deleteStory(storyId: String) {
        val remaining = getActiveStories().filterNot { it.id == storyId }
        saveStories(remaining)
    }

    @Synchronized
    fun reactToNote(noteId: String, entryLabel: String) {
        val clean = entryLabel.trim().take(80)
        if (clean.isEmpty()) return
        val next = getActiveNotes().map { n ->
            if (n.id == noteId) {
                val updated = (n.reactions + clean).distinct().takeLast(40)
                n.copy(reactions = updated)
            } else n
        }
        saveNotes(next)
    }

    @Synchronized
    fun recordStoryView(storyId: String, viewerLabel: String) {
        val clean = viewerLabel.trim().take(80)
        if (clean.isEmpty()) return
        val next = getActiveStories().map { s ->
            if (s.id == storyId) {
                val baseKey = clean.substringBefore(" • ")
                val filtered = s.viewers.filterNot { it.startsWith(baseKey) }
                s.copy(viewers = (filtered + clean).takeLast(100))
            } else s
        }
        saveStories(next)
    }

    // --- Cloud & Local Encrypted Chat Backup Settings & Serialization ---

    var lastBackupAtMs: Long
        get() = prefs.getLong(KEY_LAST_BACKUP_AT_MS, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_BACKUP_AT_MS, value.coerceAtLeast(0L)).apply()
        }

    var lastBackupSizeBytes: Long
        get() = prefs.getLong(KEY_LAST_BACKUP_SIZE_BYTES, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_BACKUP_SIZE_BYTES, value.coerceAtLeast(0L)).apply()
        }

    /** "daily", "weekly", or "manual" */
    var autoBackupFrequency: String
        get() = prefs.getString(KEY_AUTO_BACKUP_FREQ, "manual").orEmpty().ifBlank { "manual" }
        set(value) {
            prefs.edit().putString(KEY_AUTO_BACKUP_FREQ, value).apply()
        }

    var backupWifiOnly: Boolean
        get() = prefs.getBoolean(KEY_BACKUP_WIFI_ONLY, true)
        set(value) {
            prefs.edit().putBoolean(KEY_BACKUP_WIFI_ONLY, value).apply()
        }

    var driveBackupConnected: Boolean
        get() = prefs.getBoolean(KEY_DRIVE_BACKUP_CONNECTED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_DRIVE_BACKUP_CONNECTED, value).apply()
        }

    var driveAccountEmail: String
        get() = prefs.getString(KEY_DRIVE_ACCOUNT_EMAIL, "").orEmpty().ifBlank { userEmail }
        set(value) {
            prefs.edit().putString(KEY_DRIVE_ACCOUNT_EMAIL, value.trim()).apply()
        }

    var backupPromptShown: Boolean
        get() = prefs.getBoolean(KEY_BACKUP_PROMPT_SHOWN, false)
        set(value) {
            prefs.edit().putBoolean(KEY_BACKUP_PROMPT_SHOWN, value).apply()
        }

    var offlineModeEnabled: Boolean
        get() = prefs.getBoolean(KEY_OFFLINE_MODE_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_OFFLINE_MODE_ENABLED, value).apply()
        }

    /** Always-on silent background listener is ON by default so incoming calls ring when minimized/locked. */
    var stickyBackgroundEnabled: Boolean
        get() = prefs.getBoolean(KEY_STICKY_BG_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_STICKY_BG_ENABLED, value).apply()
        }

    var fcmToken: String
        get() = prefs.getString(KEY_FCM_TOKEN, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_FCM_TOKEN, value.trim()).apply()
        }

    @Synchronized
    fun exportBackupJson(): JSONObject {
        val now = System.currentTimeMillis()
        val profileObj = JSONObject().apply {
            put("userId", userId)
            put("userEmail", userEmail)
            put("username", username)
            put("displayName", displayName)
            put("aboutStatus", aboutStatus)
            put("emojiStatus", emojiStatus)
            put("lastDisplayNameChangeAt", lastDisplayNameChangeAt)
        }
        val prefsObj = JSONObject().apply {
            put("theme", currentTheme.id)
            put("accentBubbleHex", accentBubbleHex)
            put("chatWallpaperId", chatWallpaperId)
            put("blockScreenshots", blockScreenshots)
            put("requestPrivacy", requestPrivacy.code)
            put("appLockEnabled", appLockEnabled)
            put("autoBackupFrequency", autoBackupFrequency)
            put("backupWifiOnly", backupWifiOnly)
            put("isCommunityMember", isCommunityMember)
            put("communityAlias", communityAlias)
            put("isCommunityMuted", isCommunityMuted)
        }
        val peersArr = JSONArray(serializePeerList(getPeers().filter { it.id != CommunityMessage.GROUP_ID }))
        val blockedArr = JSONArray(prefs.getStringSet(KEY_BLOCKED, emptySet()).orEmpty().toList())
        val aliasesRaw = prefs.getString(KEY_PEER_ALIASES, "{}").orEmpty().ifBlank { "{}" }
        val chatsObj = JSONObject()
        prefs.all.keys.filter { it.startsWith(KEY_MSG_PREFIX) }.forEach { prefKey ->
            val convKey = prefKey.removePrefix(KEY_MSG_PREFIX)
            if (convKey == CommunityMessage.GROUP_ID) return@forEach
            val disappearMs = getPeerByAnyId(convKey)?.disappearMs ?: 0L
            val msgs = getMessages(convKey).filter { m ->
                disappearMs <= 0L || (m.timestamp + disappearMs) > now
            }
            if (msgs.isNotEmpty()) {
                val arr = JSONArray()
                msgs.forEach { arr.put(it.toJson()) }
                chatsObj.put(convKey, arr)
            }
        }
        return JSONObject().apply {
            put("bundleVersion", 1)
            put("exportedAt", now)
            put("profile", profileObj)
            put("preferences", prefsObj)
            put("peers", peersArr)
            put("blockedPeers", blockedArr)
            put("aliases", JSONObject(aliasesRaw))
            put("chats", chatsObj)
        }
    }

    /** Returns Pair(restoredConversationsCount, restoredMessagesCount). */
    @Synchronized
    fun importBackupJson(root: JSONObject): Pair<Int, Int> {
        val prof = root.optJSONObject("profile")
        val prefsObj = root.optJSONObject("preferences")
        val editor = prefs.edit()

        if (prof != null) {
            val backupEmail = userEmail
            val backupUser = prof.optString("username", "").trim().lowercase().removePrefix("@")
            val isOwnerBackup = backupUser.equals(OWNER_USERNAME, ignoreCase = true) &&
                backupEmail.equals(OWNER_EMAIL, ignoreCase = true)
            if (isOwnerBackup) {
                editor.putString(KEY_USER_ID, OWNER_USER_ID)
            } else {
                prof.optString("userId", "").takeIf { it.isNotBlank() }?.let { editor.putString(KEY_USER_ID, it) }
            }
            prof.optString("username", "").takeIf { it.isNotBlank() }?.let { editor.putString(KEY_USERNAME, it.trim().lowercase().removePrefix("@")) }
            prof.optString("displayName", "").takeIf { it.isNotBlank() }?.let { editor.putString(KEY_DISPLAY_NAME, it.trim().take(32)) }
            prof.optString("aboutStatus", "").takeIf { it.isNotBlank() }?.let { editor.putString(KEY_ABOUT, it.trim().take(60)) }
            prof.optString("emojiStatus", "").takeIf { it.isNotBlank() }?.let { editor.putString(KEY_EMOJI_STATUS, it.take(4)) }
            val lastChange = prof.optLong("lastDisplayNameChangeAt", 0L)
            if (lastChange > 0L) editor.putLong(KEY_LAST_DISPLAY_NAME_CHANGE_AT, lastChange)
        }

        if (prefsObj != null) {
            prefsObj.optString("theme", "").takeIf { it.isNotBlank() }?.let { editor.putString(KEY_THEME, it) }
            if (prefsObj.has("accentBubbleHex")) editor.putString(KEY_ACCENT_HEX, prefsObj.optString("accentBubbleHex", ""))
            if (prefsObj.has("chatWallpaperId")) editor.putString(KEY_WALLPAPER_ID, prefsObj.optString("chatWallpaperId", "doodle"))
            if (prefsObj.has("blockScreenshots")) editor.putBoolean(KEY_BLOCK_SCREENSHOTS, prefsObj.optBoolean("blockScreenshots", false))
            if (prefsObj.has("requestPrivacy")) editor.putString(KEY_REQUEST_PRIVACY, prefsObj.optString("requestPrivacy", RequestPrivacy.EVERYONE.code))
            if (prefsObj.has("autoBackupFrequency")) editor.putString(KEY_AUTO_BACKUP_FREQ, prefsObj.optString("autoBackupFrequency", "manual"))
            if (prefsObj.has("backupWifiOnly")) editor.putBoolean(KEY_BACKUP_WIFI_ONLY, prefsObj.optBoolean("backupWifiOnly", true))
            if (prefsObj.has("isCommunityMember")) {
                val cm = prefsObj.optBoolean("isCommunityMember", false)
                editor.putBoolean(KEY_COMMUNITY_MEMBER, cm)
                sharedCommunityMemberFlow.value = cm
            }
            if (prefsObj.has("communityAlias")) editor.putString(KEY_COMMUNITY_ALIAS, prefsObj.optString("communityAlias", ""))
            if (prefsObj.has("isCommunityMuted")) editor.putBoolean(KEY_COMMUNITY_MUTED, prefsObj.optBoolean("isCommunityMuted", false))
        }

        root.optJSONArray("blockedPeers")?.let { arr ->
            val set = mutableSetOf<String>()
            for (i in 0 until arr.length()) {
                arr.optString(i, "").takeIf { it.isNotBlank() }?.let { set.add(it) }
            }
            editor.putStringSet(KEY_BLOCKED, set)
        }
        root.optJSONObject("aliases")?.let { aliasObj ->
            editor.putString(KEY_PEER_ALIASES, aliasObj.toString())
        }
        editor.apply()

        // Restore contacts / accepted friends
        root.optJSONArray("peers")?.let { arr ->
            val existingByKey = getPeers().associateBy { it.canonicalConversationKey() }.toMutableMap()
            val prevRaw = prefs.getString(KEY_PEERS, null)
            prefs.edit().putString(KEY_PEERS, arr.toString()).commit()
            val importedPeers = readPeerArray(KEY_PEERS)
            if (prevRaw != null) prefs.edit().putString(KEY_PEERS, prevRaw).commit()
            importedPeers.forEach { p ->
                val ck = p.canonicalConversationKey()
                if (!existingByKey.containsKey(ck)) existingByKey[ck] = p
            }
            savePeers(existingByKey.values.toList(), emit = false)
        }

        // Restore canonicalPeerId chat threads & messages
        var chatCount = 0
        var msgCount = 0
        val chatsObj = root.optJSONObject("chats")
        if (chatsObj != null) {
            val keys = chatsObj.keys()
            while (keys.hasNext()) {
                val rawKey = keys.next()
                val convKey = resolveConversationKey(rawKey)
                val arr = chatsObj.optJSONArray(rawKey) ?: continue
                val existing = getMessages(convKey).associateBy { it.id }.toMutableMap()
                for (i in 0 until arr.length()) {
                    val mObj = arr.optJSONObject(i) ?: continue
                    val m = ChatMessage.fromJson(mObj)?.copy(peerId = convKey) ?: continue
                    existing[m.id] = m
                    msgCount++
                }
                val merged = existing.values.sortedBy { it.timestamp }.takeLast(MAX_MESSAGES_PER_PEER)
                val outArr = JSONArray()
                merged.forEach { outArr.put(it.toJson()) }
                prefs.edit().putString(KEY_MSG_PREFIX + convKey, outArr.toString()).apply()
                sharedMessageFlows[convKey]?.value = merged
                chatCount++
            }
        }

        emitPeers(getPeers())
        return chatCount to msgCount
    }

    // --- Opt-In Global Community ("AM Air Community" — strictly Online-only) ---

    /**
     * Permanent Owner/Admin identity check (strictly local/auth-side).
     * Requires exact match on @username AND userId (0000000001) AND OTP-verified Owner Gmail.
     * NEVER expose or broadcast OWNER_EMAIL anywhere in peer UI or outgoing packets.
     */
    fun isOwnerAccount(
        userId: String = this.userId,
        username: String = this.username,
        email: String = this.userEmail
    ): Boolean {
        val cleanUid = userId.trim()
        val cleanUser = username.trim().removePrefix("@")
        val cleanEmail = email.trim()
        return cleanUid == OWNER_USER_ID &&
            cleanUser.equals(OWNER_USERNAME, ignoreCase = true) &&
            cleanEmail.equals(OWNER_EMAIL, ignoreCase = true)
    }

    /** Privacy-safe owner check for incoming network packets (requires BOTH 0000000001 AND @alaminislam3829). */
    fun isOwnerAccountPublic(userId: String, username: String): Boolean {
        return userId.trim() == OWNER_USER_ID &&
            username.trim().removePrefix("@").equals(OWNER_USERNAME, ignoreCase = true)
    }

    val isOwner: Boolean
        get() = isOwnerAccount()

    fun myStaffRole(): StaffRole = when {
        isOwner -> StaffRole.OWNER
        else -> resolveStaffRoleLookup(username, userId, deviceId)
    }

    val hasStaffAccess: Boolean
        get() = myStaffRole() != StaffRole.USER

    val isAdmin: Boolean
        get() = myStaffRole().rank >= StaffRole.ADMIN.rank

    val isModerator: Boolean
        get() = hasStaffAccess || isCommunityModerator(username, userId)

    val myCommunityRole: String
        get() = when (myStaffRole()) {
            StaffRole.OWNER -> "OWNER"
            StaffRole.ADMIN -> "ADMIN"
            StaffRole.MODERATOR -> "MOD"
            StaffRole.USER -> if (isCommunityModerator(username, userId)) "MOD" else ""
        }

    fun staffRoleFor(userId: String, username: String, deviceId: String = ""): StaffRole {
        if (isOwnerAccountPublic(userId, username)) return StaffRole.OWNER
        return resolveStaffRoleLookup(username, userId, deviceId)
    }

    /**
     * Visual Verified Checkmark role displayed next to names via `VerifiedBadgeHelper`:
     * - Combines permanent RBAC roles (`OWNER`, `ADMIN`, `MODERATOR`) AND Paid Verified Plans
     *   (`1M`, `1Y`, `Lifetime`, `Manual`) WITHOUT granting Paid Verified users Admin moderation access.
     */
    fun badgeRoleFor(userId: String, username: String, deviceId: String = ""): StaffRole {
        val staff = staffRoleFor(userId, username, deviceId)
        if (staff != StaffRole.USER) return staff
        return if (getActiveVerifiedGrant(username, userId, deviceId) != null) StaffRole.ADMIN else StaffRole.USER
    }

    fun myBadgeRole(): StaffRole = badgeRoleFor(userId, username, deviceId)

    val verifiedGrantsFlow: StateFlow<Map<String, VerifiedGrant>> = sharedVerifiedGrantsFlow.asStateFlow()

    @Synchronized
    fun getVerifiedGrants(): Map<String, VerifiedGrant> {
        val raw = prefs.getString(KEY_VERIFIED_GRANTS, null) ?: return emptyMap()
        val now = System.currentTimeMillis()
        return runCatching {
            val obj = JSONObject(raw)
            buildMap {
                obj.keys().forEach { k ->
                    val gObj = obj.optJSONObject(k) ?: return@forEach
                    val grant = VerifiedGrant.fromJson(gObj) ?: return@forEach
                    if (grant.isActive(now)) {
                        put(k.trim().lowercase().removePrefix("@"), grant)
                    }
                }
            }
        }.getOrDefault(emptyMap())
    }

    fun getActiveVerifiedGrant(username: String, userId: String = "", deviceId: String = ""): VerifiedGrant? {
        val grants = getVerifiedGrants()
        val now = System.currentTimeMillis()
        val keys = listOf(username, userId, deviceId)
            .map { it.trim().lowercase().removePrefix("@") }
            .filter { it.isNotEmpty() }
        for (k in keys) {
            val g = grants[k]
            if (g != null && g.isActive(now)) return g
        }
        return null
    }

    @Synchronized
    fun applyVerifiedGrantFromOwner(
        targetUsername: String,
        targetUserId: String,
        targetDeviceId: String,
        grant: VerifiedGrant?
    ) {
        val keys = listOf(targetUsername, targetUserId, targetDeviceId)
            .map { it.trim().lowercase().removePrefix("@") }
            .filter { it.isNotEmpty() }
        if (keys.isEmpty()) return
        val next = getVerifiedGrants().toMutableMap()
        keys.forEach { k ->
            if (grant != null && grant.isActive()) {
                next[k] = grant.copy(targetKey = k)
            } else {
                next.remove(k)
            }
        }
        saveVerifiedGrantsMap(next)
    }

    @Synchronized
    fun replaceVerifiedGrantsFromOwner(grants: List<VerifiedGrant>) {
        val now = System.currentTimeMillis()
        val next = linkedMapOf<String, VerifiedGrant>()
        grants.filter { it.isActive(now) }.forEach { g ->
            val k = g.targetKey.trim().lowercase().removePrefix("@")
            if (k.isNotEmpty()) next[k] = g.copy(targetKey = k)
        }
        saveVerifiedGrantsMap(next)
    }

    private fun saveVerifiedGrantsMap(map: Map<String, VerifiedGrant>) {
        val obj = JSONObject()
        map.forEach { (k, v) -> obj.put(k, v.toJson()) }
        prefs.edit().putString(KEY_VERIFIED_GRANTS, obj.toString()).apply()
        sharedVerifiedGrantsFlow.value = map
    }

    fun canActOn(actorRole: StaffRole, targetRole: StaffRole, action: EnforcementAction): Boolean {
        if (targetRole == StaffRole.OWNER) return false
        if (targetRole == StaffRole.ADMIN || targetRole == StaffRole.MODERATOR) {
            return actorRole == StaffRole.OWNER
        }
        return when (actorRole) {
            StaffRole.OWNER, StaffRole.ADMIN -> action != EnforcementAction.NONE
            StaffRole.MODERATOR -> action == EnforcementAction.WARN ||
                action == EnforcementAction.SUSPEND_24H ||
                action == EnforcementAction.SUSPEND_7D
            StaffRole.USER -> false
        }
    }

    // --- Strict 3-Tier RBAC Roster, Enforcement & Moderation Reports ---

    val staffRosterFlow: StateFlow<Map<String, StaffRole>> = sharedStaffRosterFlow.asStateFlow()
    val myEnforcementFlow: StateFlow<AccountEnforcement?> = sharedMyEnforcementFlow.asStateFlow()
    val pendingWarningsFlow: StateFlow<List<AccountEnforcement>> = sharedWarningsFlow.asStateFlow()
    val allEnforcementsFlow: StateFlow<List<AccountEnforcement>> = sharedAllEnforcementsFlow.asStateFlow()
    val reportsFlow: StateFlow<List<ModerationReport>> = sharedReportsFlow.asStateFlow()

    @Synchronized
    fun getStaffRoster(): Map<String, StaffRole> {
        val raw = prefs.getString(KEY_STAFF_ROSTER, null) ?: return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            buildMap {
                obj.keys().forEach { k ->
                    val role = StaffRole.fromName(obj.optString(k))
                    if (k.isNotBlank() && (role == StaffRole.ADMIN || role == StaffRole.MODERATOR)) {
                        put(k.trim().lowercase().removePrefix("@"), role)
                    }
                }
            }
        }.getOrDefault(emptyMap())
    }

    private fun resolveStaffRoleLookup(username: String, userId: String, deviceId: String): StaffRole {
        val roster = getStaffRoster()
        val keys = listOf(username, userId, deviceId)
            .map { it.trim().lowercase().removePrefix("@") }
            .filter { it.isNotEmpty() }
        for (k in keys) {
            val r = roster[k]
            if (r == StaffRole.ADMIN || r == StaffRole.MODERATOR) return r
        }
        return StaffRole.USER
    }

    @Synchronized
    fun applyStaffRoleFromVerifiedOwner(
        targetUsername: String,
        targetUserId: String,
        targetDeviceId: String,
        role: StaffRole
    ) {
        if (isOwnerAccountPublic(targetUserId, targetUsername)) return
        val keys = listOf(targetUsername, targetUserId, targetDeviceId)
            .map { it.trim().lowercase().removePrefix("@") }
            .filter { it.isNotEmpty() }
        if (keys.isEmpty()) return
        val next = getStaffRoster().toMutableMap()
        keys.forEach { k ->
            if (role == StaffRole.ADMIN || role == StaffRole.MODERATOR) {
                next[k] = role
            } else {
                next.remove(k)
            }
        }
        val obj = JSONObject()
        next.forEach { (k, v) -> obj.put(k, v.name) }
        prefs.edit().putString(KEY_STAFF_ROSTER, obj.toString()).apply()
        sharedStaffRosterFlow.value = next
    }

    @Synchronized
    fun replaceStaffRosterFromVerifiedOwnerMaster(admins: List<String>, moderators: List<String>) {
        val next = linkedMapOf<String, StaffRole>()
        admins.map { it.trim().lowercase().removePrefix("@") }
            .filter { it.isNotEmpty() && !isOwnerAccountPublic(it, it) }
            .forEach { next[it] = StaffRole.ADMIN }
        moderators.map { it.trim().lowercase().removePrefix("@") }
            .filter { it.isNotEmpty() && !isOwnerAccountPublic(it, it) && !next.containsKey(it) }
            .forEach { next[it] = StaffRole.MODERATOR }
        val obj = JSONObject()
        next.forEach { (k, v) -> obj.put(k, v.name) }
        prefs.edit().putString(KEY_STAFF_ROSTER, obj.toString()).apply()
        sharedStaffRosterFlow.value = next
    }

    @Synchronized
    fun getAllEnforcements(): List<AccountEnforcement> {
        val raw = prefs.getString(KEY_ALL_ENFORCEMENTS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { AccountEnforcement.fromJson(it)?.let(::add) }
                }
            }.sortedByDescending { it.issuedAtMs }
        }.getOrDefault(emptyList())
    }

    fun getLatestEnforcementForTarget(username: String, userId: String = "", deviceId: String = ""): AccountEnforcement? {
        if (isOwnerAccountPublic(userId, username)) return null
        val keys = listOf(username, userId, deviceId)
            .map { it.trim().lowercase().removePrefix("@") }
            .filter { it.isNotEmpty() }
            .toSet()
        if (keys.isEmpty()) return null
        return getAllEnforcements().firstOrNull { enf ->
            val eKeys = listOf(enf.targetUsername, enf.targetUserId, enf.targetDeviceId)
                .map { it.trim().lowercase().removePrefix("@") }
                .filter { it.isNotEmpty() }
            eKeys.any { it in keys }
        }
    }

    @Synchronized
    fun getMyActiveRestriction(): AccountEnforcement? {
        if (isOwner) return null
        val raw = prefs.getString(KEY_MY_ENFORCEMENT, null) ?: return null
        val enf = runCatching { AccountEnforcement.fromJson(JSONObject(raw)) }.getOrNull() ?: return null
        if (!enf.isActiveRestriction()) {
            prefs.edit().remove(KEY_MY_ENFORCEMENT).apply()
            sharedMyEnforcementFlow.value = null
            return null
        }
        return enf
    }

    fun isAccountRestricted(): Boolean = getMyActiveRestriction() != null

    private fun enforcementMatchesMe(enf: AccountEnforcement): Boolean {
        val myKeys = listOf(username, userId, deviceId)
            .map { it.trim().lowercase().removePrefix("@") }
            .filter { it.isNotEmpty() }
            .toSet()
        val targetKeys = listOf(enf.targetUsername, enf.targetUserId, enf.targetDeviceId)
            .map { it.trim().lowercase().removePrefix("@") }
            .filter { it.isNotEmpty() }
        return targetKeys.any { it in myKeys }
    }

    @Synchronized
    fun applyVerifiedEnforcement(enf: AccountEnforcement) {
        val targetRole = staffRoleFor(enf.targetUserId, enf.targetUsername, enf.targetDeviceId)
        val verifiedActorRole = if (isOwnerAccountPublic(enf.actorUserId, enf.actorUsername)) {
            StaffRole.OWNER
        } else {
            resolveStaffRoleLookup(enf.actorUsername, enf.actorUserId, enf.actorDeviceId)
        }
        if (!canActOn(verifiedActorRole, targetRole, enf.action)) return

        val cleaned = enf.copy(actorRole = verifiedActorRole)
        val primary = cleaned.primaryTargetKey()
        if (primary.isNotEmpty()) {
            val all = getAllEnforcements().filterNot { it.primaryTargetKey() == primary }.toMutableList()
            if (cleaned.action != EnforcementAction.WARN) {
                all.add(0, cleaned)
                saveAllEnforcements(all.take(250))
            }
        }

        if (!isOwner && enforcementMatchesMe(cleaned)) {
            when (cleaned.action) {
                EnforcementAction.UNBAN -> {
                    prefs.edit().remove(KEY_MY_ENFORCEMENT).apply()
                    sharedMyEnforcementFlow.value = null
                }
                EnforcementAction.WARN -> {
                    val seen = prefs.getStringSet(KEY_SEEN_WARNING_IDS, emptySet()).orEmpty()
                    if (!seen.contains(cleaned.id)) {
                        prefs.edit().putStringSet(KEY_SEEN_WARNING_IDS, seen + cleaned.id).apply()
                        sharedWarningsFlow.value = sharedWarningsFlow.value + cleaned
                    }
                }
                EnforcementAction.SUSPEND_24H, EnforcementAction.SUSPEND_7D, EnforcementAction.BAN -> {
                    prefs.edit().putString(KEY_MY_ENFORCEMENT, cleaned.toJson().toString()).apply()
                    sharedMyEnforcementFlow.value = cleaned
                }
                EnforcementAction.NONE -> Unit
            }
        }
    }

    fun consumePendingWarning(warningId: String) {
        sharedWarningsFlow.value = sharedWarningsFlow.value.filterNot { it.id == warningId }
    }

    private fun saveAllEnforcements(list: List<AccountEnforcement>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_ALL_ENFORCEMENTS, arr.toString()).apply()
        sharedAllEnforcementsFlow.value = list
    }

    @Synchronized
    fun getModerationReports(): List<ModerationReport> {
        val raw = prefs.getString(KEY_MODERATION_REPORTS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { ModerationReport.fromJson(it)?.let(::add) }
                }
            }.distinctBy { it.id }.sortedByDescending { it.createdAtMs }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun upsertModerationReport(report: ModerationReport) {
        val list = getModerationReports().toMutableList()
        val idx = list.indexOfFirst { it.id == report.id }
        if (idx >= 0) {
            list[idx] = report
        } else {
            list.add(0, report)
        }
        val trimmed = list.take(200)
        val arr = JSONArray()
        trimmed.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_MODERATION_REPORTS, arr.toString()).apply()
        sharedReportsFlow.value = trimmed
    }

    fun getReportCountForUser(username: String, userId: String = ""): Int {
        val u = username.trim().lowercase().removePrefix("@")
        val uid = userId.trim()
        return getModerationReports().count { r ->
            (u.isNotEmpty() && r.reportedUsername.equals(u, ignoreCase = true)) ||
                (uid.isNotEmpty() && r.reportedUserId == uid)
        }
    }

    fun hasStrangerReportForUser(username: String, userId: String = ""): Boolean {
        val u = username.trim().lowercase().removePrefix("@")
        val uid = userId.trim()
        return getModerationReports().any { r ->
            r.source == "STRANGER_CHAT" &&
                ((u.isNotEmpty() && r.reportedUsername.equals(u, ignoreCase = true)) ||
                    (uid.isNotEmpty() && r.reportedUserId == uid))
        }
    }

    // --- Stranger Chat Preferences ---

    var strangerMyGender: String
        get() = prefs.getString(KEY_STRANGER_GENDER, "Anonymous").orEmpty().ifBlank { "Anonymous" }
        set(value) {
            prefs.edit().putString(KEY_STRANGER_GENDER, value).apply()
        }

    var strangerInterestedIn: String
        get() = prefs.getString(KEY_STRANGER_WANT, "Anyone").orEmpty().ifBlank { "Anyone" }
        set(value) {
            prefs.edit().putString(KEY_STRANGER_WANT, value).apply()
        }

    var strangerInterests: Set<String>
        get() = prefs.getStringSet(KEY_STRANGER_INTERESTS, setOf("Bangla", "Chatting")).orEmpty()
        set(value) {
            prefs.edit().putStringSet(KEY_STRANGER_INTERESTS, value).apply()
        }

    private fun hydrateModerationAndStaffFlows() {
        sharedStaffRosterFlow.value = getStaffRoster()
        sharedAllEnforcementsFlow.value = getAllEnforcements()
        sharedReportsFlow.value = getModerationReports()
        sharedMyEnforcementFlow.value = getMyActiveRestriction()
    }

    fun resolveCommunityRole(userId: String, username: String, claimedRole: String = ""): String {
        if (isOwnerAccountPublic(userId, username)) return "OWNER"
        if (claimedRole.equals("OWNER", ignoreCase = true)) {
            return if (isOwnerAccountPublic(userId, username)) "OWNER" else ""
        }
        if (claimedRole.equals("ADMIN", ignoreCase = true)) return "ADMIN"
        if (isCommunityModerator(username, userId) || claimedRole.equals("MOD", ignoreCase = true)) return "MOD"
        return ""
    }

    var isCommunityMember: Boolean
        get() = prefs.getBoolean(KEY_COMMUNITY_MEMBER, false)
        set(value) {
            prefs.edit().putBoolean(KEY_COMMUNITY_MEMBER, value).apply()
            sharedCommunityMemberFlow.value = value
        }

    var communityAlias: String
        get() = prefs.getString(KEY_COMMUNITY_ALIAS, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_COMMUNITY_ALIAS, value.trim().take(28)).apply()
        }

    var isCommunityMuted: Boolean
        get() = prefs.getBoolean(KEY_COMMUNITY_MUTED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_COMMUNITY_MUTED, value).apply()
        }

    var isCommunityAdmin: Boolean
        get() = isAdmin
        set(value) {
            prefs.edit().putBoolean(KEY_COMMUNITY_ADMIN, value || isOwner).apply()
        }

    var communitySlowModeSec: Int
        get() = prefs.getInt(KEY_COMMUNITY_SLOW_MODE, 0)
        set(value) {
            prefs.edit().putInt(KEY_COMMUNITY_SLOW_MODE, value.coerceAtLeast(0)).apply()
        }

    /** Retention in hours: 24 (24 hours), 168 (7 days), or 0 (Off / never auto-delete). */
    var communityRetentionHours: Int
        get() = prefs.getInt(KEY_COMMUNITY_RETENTION_H, 168)
        set(value) {
            prefs.edit().putInt(KEY_COMMUNITY_RETENTION_H, value.coerceAtLeast(0)).apply()
        }

    var lastUpdateCheckAtMs: Long
        get() = prefs.getLong(KEY_LAST_UPDATE_CHECK_MS, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_UPDATE_CHECK_MS, value.coerceAtLeast(0L)).apply()
        }

    fun getCommunityModerators(): Set<String> =
        prefs.getStringSet(KEY_COMMUNITY_MODS, emptySet()).orEmpty().map { normalizeModKey(it) }.filter { it.isNotEmpty() }.toSet()

    fun addCommunityModerator(identifier: String) {
        val key = normalizeModKey(identifier)
        if (key.isEmpty()) return
        val next = getCommunityModerators().toMutableSet().apply { add(key) }
        prefs.edit().putStringSet(KEY_COMMUNITY_MODS, next).apply()
    }

    fun removeCommunityModerator(identifier: String) {
        val key = normalizeModKey(identifier)
        val next = getCommunityModerators().toMutableSet().apply { remove(key) }
        prefs.edit().putStringSet(KEY_COMMUNITY_MODS, next).apply()
    }

    fun isCommunityModerator(username: String, userId: String = ""): Boolean {
        val mods = getCommunityModerators()
        val u = normalizeModKey(username)
        val id = normalizeModKey(userId)
        return (u.isNotEmpty() && mods.contains(u)) || (id.isNotEmpty() && mods.contains(id))
    }

    fun getCommunityMutedUsers(): Set<String> =
        prefs.getStringSet(KEY_COMMUNITY_MUTED_USERS, emptySet()).orEmpty().map { normalizeModKey(it) }.filter { it.isNotEmpty() }.toSet()

    fun muteCommunityUser(identifier: String) {
        val key = normalizeModKey(identifier)
        if (key.isEmpty() || isOwnerAccountPublic(key, key)) return
        val next = getCommunityMutedUsers().toMutableSet().apply { add(key) }
        prefs.edit().putStringSet(KEY_COMMUNITY_MUTED_USERS, next).apply()
    }

    fun unmuteCommunityUser(identifier: String) {
        val key = normalizeModKey(identifier)
        val next = getCommunityMutedUsers().toMutableSet().apply { remove(key) }
        prefs.edit().putStringSet(KEY_COMMUNITY_MUTED_USERS, next).apply()
    }

    fun isCommunityUserMuted(username: String, userId: String = ""): Boolean {
        if (isOwnerAccountPublic(userId, username)) return false
        val set = getCommunityMutedUsers()
        return set.contains(normalizeModKey(username)) || (userId.isNotBlank() && set.contains(normalizeModKey(userId)))
    }

    fun getCommunityBannedUsers(): Set<String> =
        prefs.getStringSet(KEY_COMMUNITY_BANNED_USERS, emptySet()).orEmpty().map { normalizeModKey(it) }.filter { it.isNotEmpty() }.toSet()

    fun banCommunityUser(identifier: String) {
        val key = normalizeModKey(identifier)
        if (key.isEmpty() || isOwnerAccountPublic(key, key)) return
        val next = getCommunityBannedUsers().toMutableSet().apply { add(key) }
        prefs.edit().putStringSet(KEY_COMMUNITY_BANNED_USERS, next).apply()
    }

    fun unbanCommunityUser(identifier: String) {
        val key = normalizeModKey(identifier)
        val next = getCommunityBannedUsers().toMutableSet().apply { remove(key) }
        prefs.edit().putStringSet(KEY_COMMUNITY_BANNED_USERS, next).apply()
    }

    fun isCommunityUserBanned(username: String, userId: String = ""): Boolean {
        if (isOwnerAccountPublic(userId, username)) return false
        val set = getCommunityBannedUsers()
        return set.contains(normalizeModKey(username)) || (userId.isNotBlank() && set.contains(normalizeModKey(userId)))
    }

    private fun normalizeModKey(raw: String): String =
        raw.trim().lowercase().removePrefix("@")

    val communityMemberFlow: StateFlow<Boolean> = sharedCommunityMemberFlow.asStateFlow()
    val communityMessagesFlow: StateFlow<List<CommunityMessage>> = sharedCommunityMsgsFlow.asStateFlow()
    val discoverUsersFlow: StateFlow<List<DiscoverUser>> = sharedDiscoverUsersFlow.asStateFlow()

    @Synchronized
    fun getDiscoverUsers(): List<DiscoverUser> {
        val raw = prefs.getString(KEY_DISCOVER_USERS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { DiscoverUser.fromJson(it)?.let(::add) }
                }
            }.distinctBy { it.username.lowercase() }
                .filter {
                    it.deviceId != deviceId && !it.username.equals(username, ignoreCase = true)
                }
                .sortedByDescending { it.lastSeen }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun upsertDiscoverUser(user: DiscoverUser) {
        if (user.deviceId == deviceId || user.username.equals(username, ignoreCase = true)) return
        val existingList = getDiscoverUsers()
        val prev = existingList.firstOrNull { it.username.equals(user.username, ignoreCase = true) }
        val resolvedUid = preferSequentialUid(prev?.userId.orEmpty(), user.userId, user.lastSeen, prev?.lastSeen ?: 0L)
        val mergedUser = user.copy(
            userId = resolvedUid,
            name = DisplayNameUtils.pickBetterDisplayName(prev?.name.orEmpty(), user.name, user.username),
            bio = user.bio.ifBlank { prev?.bio.orEmpty() },
            publicKey = user.publicKey.ifBlank { prev?.publicKey.orEmpty() },
            createdAt = if (prev != null && prev.createdAt > 0L && user.createdAt > 0L) {
                minOf(prev.createdAt, user.createdAt)
            } else maxOf(prev?.createdAt ?: 0L, user.createdAt)
        )
        val list = existingList.filterNot { it.username.equals(user.username, ignoreCase = true) }.toMutableList()
        list.add(0, mergedUser)
        val trimmed = list.take(150)
        val arr = JSONArray()
        trimmed.forEach { arr.put(it.toPublicJson()) }
        prefs.edit().putString(KEY_DISCOVER_USERS, arr.toString()).apply()
        sharedDiscoverUsersFlow.value = trimmed

        // Propagate real non-@ displayName to cached accepted/known Peer immediately
        val cleanDiscName = DisplayNameUtils.cleanNonAtName(mergedUser.name)
        if (cleanDiscName.isNotEmpty()) {
            val convKey = resolveConversationKey(mergedUser.username.ifBlank { mergedUser.deviceId })
            val peers = readPeerArray(KEY_PEERS)
            var changed = false
            val updatedPeers = peers.map { p ->
                if (p.canonicalConversationKey() == convKey &&
                    DisplayNameUtils.isBetterDisplayName(p.name, cleanDiscName, p.username.ifBlank { mergedUser.username })
                ) {
                    changed = true
                    p.copy(name = cleanDiscName)
                } else p
            }
            if (changed) savePeers(updatedPeers, emit = true)
        }
    }

    @Synchronized
    fun applyCloudUidUpdates(uidByUsername: Map<String, String>) {
        val cleanMap = uidByUsername
            .mapKeys { resolveConversationKey(it.key) }
            .filter { (k, v) -> k.isNotBlank() && isValidSequentialUid(v) }
        if (cleanMap.isEmpty()) return

        var discChanged = false
        val discUpdated = getDiscoverUsers().map { d ->
            val key = resolveConversationKey(d.username.ifBlank { d.deviceId })
            val newUid = cleanMap[key]
            if (newUid != null && newUid != d.userId && (!isValidSequentialUid(d.userId) || newUid == OWNER_USER_ID)) {
                discChanged = true
                d.copy(userId = newUid)
            } else d
        }
        if (discChanged) {
            val arr = JSONArray()
            discUpdated.forEach { arr.put(it.toPublicJson()) }
            prefs.edit().putString(KEY_DISCOVER_USERS, arr.toString()).apply()
            sharedDiscoverUsersFlow.value = discUpdated
        }

        var peersChanged = false
        val peersUpdated = readPeerArray(KEY_PEERS).map { p ->
            val key = p.canonicalConversationKey()
            val newUid = cleanMap[key]
            if (newUid != null && newUid != p.userId && (!isValidSequentialUid(p.userId) || newUid == OWNER_USER_ID)) {
                peersChanged = true
                p.copy(userId = newUid)
            } else p
        }
        if (peersChanged) savePeers(peersUpdated, emit = true)

        var knownChanged = false
        val knownUpdated = readPeerArray(KEY_KNOWN_PEERS).map { kp ->
            val key = kp.canonicalConversationKey()
            val newUid = cleanMap[key]
            if (newUid != null && newUid != kp.userId && (!isValidSequentialUid(kp.userId) || newUid == OWNER_USER_ID)) {
                knownChanged = true
                kp.copy(userId = newUid)
            } else kp
        }
        if (knownChanged) saveKnownPeers(knownUpdated)

        fun upgradeReqList(prefKey: String) {
            val cur = readRequestArray(prefKey)
            var changed = false
            val next = cur.map { r ->
                val key = resolveConversationKey(r.username.ifBlank { r.id })
                val newUid = cleanMap[key]
                if (newUid != null && newUid != r.userId && !isValidSequentialUid(r.userId)) {
                    changed = true
                    r.copy(userId = newUid)
                } else r
            }
            if (changed) saveRequestArray(prefKey, next)
        }
        upgradeReqList(KEY_INCOMING_REQUESTS)
        upgradeReqList(KEY_OUTGOING_REQUESTS)
        upgradeReqList(KEY_FOLLOWERS)
    }

    @Synchronized
    fun getCommunityMessages(): List<CommunityMessage> {
        val raw = prefs.getString(KEY_COMMUNITY_MSGS, null) ?: return emptyList()
        val retH = communityRetentionHours
        val cutoff = if (retH <= 0) 0L else System.currentTimeMillis() - (retH * 3600_000L)
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    CommunityMessage.fromJson(arr.getJSONObject(i))?.let {
                        if (cutoff == 0L || it.timestamp >= cutoff) add(it)
                    }
                }
            }.distinctBy { it.id }.sortedBy { it.timestamp }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun addCommunityMessage(msg: CommunityMessage) {
        if (!isCommunityMember && !msg.isMine) return
        val list = getCommunityMessages().toMutableList()
        val idx = list.indexOfFirst { it.id == msg.id }
        if (idx >= 0) list[idx] = msg else list.add(msg)
        saveCommunityMessages(list.takeLast(300))
    }

    @Synchronized
    fun voteCommunityPoll(pollMsgId: String, voterKey: String, optionIndex: Int) {
        val list = getCommunityMessages().map { m ->
            if (m.id == pollMsgId && m.isPoll && optionIndex in m.pollOptions.indices) {
                val nextVotes = m.pollVotes.toMutableMap().apply { put(voterKey, optionIndex) }
                m.copy(pollVotes = nextVotes)
            } else m
        }
        saveCommunityMessages(list)
    }

    @Synchronized
    fun reactCommunityMessage(msgId: String, emoji: String) {
        val list = getCommunityMessages().map {
            if (it.id == msgId && !it.deleted) it.copy(reaction = emoji.take(8)) else it
        }
        saveCommunityMessages(list)
    }

    @Synchronized
    fun deleteCommunityMessage(msgId: String) {
        val list = getCommunityMessages().map {
            if (it.id == msgId) it.copy(text = "Message removed by moderator", deleted = true, isPoll = false) else it
        }
        saveCommunityMessages(list)
    }

    @Synchronized
    fun leaveCommunity(clearHistory: Boolean) {
        isCommunityMember = false
        communityAlias = ""
        if (clearHistory) {
            prefs.edit().remove(KEY_COMMUNITY_MSGS).apply()
            sharedCommunityMsgsFlow.value = emptyList()
        }
    }

    private fun saveCommunityMessages(list: List<CommunityMessage>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_COMMUNITY_MSGS, arr.toString()).apply()
        sharedCommunityMsgsFlow.value = list
    }

    private fun saveStories(list: List<StoryEntry>) {
        val arr = JSONArray()
        list.take(50).forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_STORIES, arr.toString()).apply()
        sharedStoriesFlow.value = list
    }

    var profileAvatarPath: String
        get() = prefs.getString(KEY_AVATAR_PATH, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_AVATAR_PATH, value).apply()
        }

    fun getProfileAvatarFile(): File = File(appContext.filesDir, "profile_avatar.jpg")

    fun savePeerAvatar(peerIdOrKey: String, jpegBytes: ByteArray): File {
        val convKey = resolveConversationKey(peerIdOrKey)
        val dir = File(appContext.filesDir, "avatars").apply { mkdirs() }
        val file = File(dir, "${convKey.replace(Regex("[^a-zA-Z0-9._-]"), "_")}.jpg")
        file.writeBytes(jpegBytes)
        return file
    }

    fun deletePeerAvatar(peerIdOrKey: String) {
        val convKey = resolveConversationKey(peerIdOrKey)
        val file = File(File(appContext.filesDir, "avatars"), "${convKey.replace(Regex("[^a-zA-Z0-9._-]"), "_")}.jpg")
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
        val isVerifiedOwnerEmail = cleanEmail.equals(OWNER_EMAIL, ignoreCase = true)
        val cleanName = name.trim().take(32).ifEmpty {
            cleanEmail.substringBefore("@").replaceFirstChar { it.uppercaseChar() }.ifEmpty { defaultDeviceName() }
        }
        var cleanUser = customUsername.trim().lowercase().removePrefix("@")
            .replace(Regex("[^a-z0-9._]"), "")
            .ifEmpty { cleanEmail.substringBefore("@").replace(Regex("[^a-z0-9._]"), "").ifEmpty { defaultUsername() } }
        if (!isVerifiedOwnerEmail && cleanUser.equals(OWNER_USERNAME, ignoreCase = true)) {
            cleanUser = defaultUsername()
        }
        if (isVerifiedOwnerEmail) {
            cleanUser = OWNER_USERNAME
        }
        val currentUid = prefs.getString(KEY_USER_ID, "").orEmpty().trim()
        val assignedUid = when {
            isVerifiedOwnerEmail -> OWNER_USER_ID
            isValidSequentialUid(currentUid) && currentUid != OWNER_USER_ID -> currentUid
            else -> deriveShortUserId(deviceId)
        }
        val editor = prefs.edit()
            .putString(KEY_USER_EMAIL, cleanEmail)
            .putString(KEY_DISPLAY_NAME, cleanName)
            .putString(KEY_USERNAME, cleanUser)
            .putString(KEY_USER_ID, assignedUid)
            .putBoolean(KEY_SIGNED_IN, true)
            .putBoolean(KEY_COMMUNITY_ADMIN, isVerifiedOwnerEmail || prefs.getBoolean(KEY_COMMUNITY_ADMIN, false))
        if (prefs.getLong(KEY_ACCOUNT_CREATED_AT, 0L) == 0L) {
            editor.putLong(KEY_ACCOUNT_CREATED_AT, System.currentTimeMillis())
        }
        editor.apply()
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

    // --- Reactive StateFlows (shared process-wide) ---

    val peersFlow: StateFlow<List<Peer>> = sharedPeersFlow.asStateFlow()
    val incomingRequestsFlow: StateFlow<List<FriendRequestEntry>> = sharedIncomingReqFlow.asStateFlow()
    val outgoingRequestsFlow: StateFlow<List<FriendRequestEntry>> = sharedOutgoingReqFlow.asStateFlow()
    val followersFlow: StateFlow<List<FriendRequestEntry>> = sharedFollowersFlow.asStateFlow()
    val followingKeysFlow: StateFlow<Set<String>> = sharedFollowingKeysFlow.asStateFlow()
    val messageRequestsFlow: StateFlow<List<MessageRequestEntry>> = sharedMessageRequestsFlow.asStateFlow()
    val notesFlow: StateFlow<List<NoteEntry>> = sharedNotesFlow.asStateFlow()
    val storiesFlow: StateFlow<List<StoryEntry>> = sharedStoriesFlow.asStateFlow()

    fun messagesFlow(peerIdOrKey: String): StateFlow<List<ChatMessage>> {
        val convKey = resolveConversationKey(peerIdOrKey)
        return sharedMessageFlows.getOrPut(convKey) {
            MutableStateFlow(readMessagesDirect(convKey))
        }.asStateFlow()
    }

    private fun emitConversation(convKey: String, messages: List<ChatMessage>) {
        val flow = sharedMessageFlows[convKey]
        if (flow != null) {
            flow.value = messages
        } else {
            sharedMessageFlows[convKey] = MutableStateFlow(messages)
        }
    }

    private fun emitPeers(peers: List<Peer>) {
        sharedPeersFlow.value = peers
            .filter { it.isAccepted }
            .sortedWith(CHAT_LIST_COMPARATOR)
    }

    // --- Canonical Conversation Key & Alias Resolution ---

    private fun loadAliases(): MutableMap<String, String> {
        val map = mutableMapOf<String, String>()
        val raw = prefs.getString(KEY_PEER_ALIASES, null) ?: return map
        runCatching {
            val obj = JSONObject(raw)
            obj.keys().forEach { k ->
                val v = obj.optString(k, "").trim().lowercase().removePrefix("@")
                if (k.isNotBlank() && v.isNotBlank()) map[k.trim().lowercase().removePrefix("@")] = v
            }
        }
        return map
    }

    private fun saveAliases(map: Map<String, String>) {
        val obj = JSONObject()
        map.forEach { (k, v) -> obj.put(k, v) }
        prefs.edit().putString(KEY_PEER_ALIASES, obj.toString()).apply()
    }

    @Synchronized
    fun registerPeerAliases(peer: Peer, canonicalKey: String = peer.canonicalConversationKey()) {
        if (canonicalKey.isBlank()) return
        val aliases = loadAliases()
        var changed = false

        fun bind(raw: String) {
            val norm = raw.trim().lowercase().removePrefix("@")
            if (norm.isNotEmpty() && norm != canonicalKey && aliases[norm] != canonicalKey) {
                aliases[norm] = canonicalKey
                changed = true
            }
        }

        bind(peer.id)
        if (peer.userId.isNotBlank()) {
            val cleanUid = peer.userId.trim().lowercase()
            bind(cleanUid)
            bind(hashHandle(cleanUid))
        }
        if (peer.username.isNotBlank()) {
            val cleanU = peer.username.trim().lowercase().removePrefix("@").replace(Regex("[^a-z0-9._]"), "")
            bind(cleanU)
            bind(hashHandle(cleanU))
        }
        if (peer.email.isNotBlank()) {
            val cleanE = peer.email.trim().lowercase()
            bind(cleanE)
            bind(hashHandle(cleanE))
        }
        val cleanName = peer.name.trim().lowercase().replace(Regex("\\s+"), "")
        if (cleanName.isNotEmpty() && !cleanName.startsWith("nearbydevice") && !cleanName.startsWith("user")) {
            bind(cleanName)
        }
        if (peer.meshEndpointId.isNotBlank()) bind(peer.meshEndpointId)
        if (changed) saveAliases(aliases)
    }

    /**
     * Resolves ANY peer identifier (real deviceId, sha256 handle hash, @username, email,
     * display name, or mesh endpoint ID) to ONE canonical lowercase conversation key.
     */
    @Synchronized
    fun resolveConversationKey(rawIdOrKey: String): String {
        val norm = rawIdOrKey.trim().lowercase().removePrefix("@")
        if (norm.isEmpty()) return ""

        // 1. Direct match against accepted peers first (highest authority)
        val accepted = readPeerArray(KEY_PEERS)
        accepted.firstOrNull { peerMatchesToken(it, norm) }?.let {
            return it.canonicalConversationKey()
        }

        // 2. Match against known routing cache
        val known = readPeerArray(KEY_KNOWN_PEERS)
        known.firstOrNull { peerMatchesToken(it, norm) }?.let {
            return it.canonicalConversationKey()
        }

        // 3. Match persisted alias map (handles deleted/renamed/historical IDs)
        val aliases = loadAliases()
        var current = norm
        val visited = mutableSetOf<String>()
        while (visited.add(current)) {
            val next = aliases[current] ?: break
            current = next
        }
        // Re-check if alias target matches an accepted peer canonical key
        accepted.firstOrNull { peerMatchesToken(it, current) }?.let {
            return it.canonicalConversationKey()
        }
        return current
    }

    private fun peerMatchesToken(peer: Peer, norm: String): Boolean {
        val cleanUser = peer.username.trim().lowercase().removePrefix("@").replace(Regex("[^a-z0-9._]"), "")
        val cleanEmail = peer.email.trim().lowercase()
        val cleanUid = peer.userId.trim().lowercase()
        val cleanName = peer.name.trim().lowercase().replace(Regex("\\s+"), "")
        return peer.canonicalConversationKey() == norm ||
            peer.id.trim().lowercase() == norm ||
            (cleanUid.isNotEmpty() && (cleanUid == norm || hashHandle(cleanUid) == norm)) ||
            (cleanUser.isNotEmpty() && (cleanUser == norm || hashHandle(cleanUser) == norm)) ||
            (cleanEmail.isNotEmpty() && (cleanEmail == norm || hashHandle(cleanEmail) == norm)) ||
            (cleanName.isNotEmpty() && cleanName == norm) ||
            (peer.meshEndpointId.isNotBlank() && peer.meshEndpointId.trim().lowercase() == norm)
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
    fun isBlocked(peerIdOrKey: String): Boolean {
        val blocked = getBlockedPeerIds()
        if (blocked.contains(peerIdOrKey)) return true
        val convKey = resolveConversationKey(peerIdOrKey)
        if (blocked.contains(convKey)) return true
        val peer = getPeerByAnyId(convKey)
        return peer != null && blocked.contains(peer.id)
    }

    @Synchronized
    fun setBlocked(peerIdOrKey: String, blocked: Boolean) {
        val convKey = resolveConversationKey(peerIdOrKey)
        val peer = getPeerByAnyId(convKey)
        val next = getBlockedPeerIds().toMutableSet()
        if (blocked) {
            next.add(convKey)
            if (peer != null) next.add(peer.id)
            removeIncomingRequest(convKey)
            removeOutgoingRequest(convKey)
            removeMessageRequest(convKey)
        } else {
            next.remove(convKey)
            next.remove(peerIdOrKey)
            if (peer != null) next.remove(peer.id)
        }
        prefs.edit().putStringSet(KEY_BLOCKED, next).apply()
        emitPeers(readPeerArray(KEY_PEERS))
    }

    // --- Startup Migrations (Merge Split Peers AND Split Message Buckets) ---

    @Synchronized
    fun runStartupMigrationIfNeeded() {
        val storedEmail = prefs.getString(KEY_USER_EMAIL, null)?.trim().orEmpty()
        val storedUser = prefs.getString(KEY_USERNAME, null)?.trim()?.removePrefix("@").orEmpty()
        if (storedEmail.equals(OWNER_EMAIL, ignoreCase = true) &&
            storedUser.equals(OWNER_USERNAME, ignoreCase = true) &&
            prefs.getString(KEY_USER_ID, null) != OWNER_USER_ID
        ) {
            prefs.edit().putString(KEY_USER_ID, OWNER_USER_ID).apply()
        }
        val rawAll = readPeerArray(KEY_PEERS)
        val hiddenKnown = readPeerArray(KEY_KNOWN_PEERS).toMutableList()
        val needsV2 = !prefs.getBoolean(KEY_MIGRATED_V2, false)
        val needsV3 = !prefs.getBoolean(KEY_MIGRATED_V3, false)

        if (!needsV2 && !needsV3) {
            // Ensure flows are hydrated on fresh process boot and heal any legacy @username peer names
            healPeerDisplayNamesFromCache()
            emitPeers(readPeerArray(KEY_PEERS))
            hydrateRequestFlows()
            hydrateModerationAndStaffFlows()
            return
        }

        // Step 1: Merge duplicate Peer rows under canonicalConversationKey(), keeping real EC deviceId
        val mergedByKey = linkedMapOf<String, Peer>()
        val extraKnown = mutableListOf<Peer>()

        for (p in rawAll) {
            val hasHistory = readMessagesDirect(p.id).isNotEmpty() ||
                readMessagesDirect(p.canonicalConversationKey()).isNotEmpty() ||
                p.lastMessageTime > 0L
            val isManual = !p.id.startsWith("p2p_")
            val shouldAccept = !needsV2 || p.isAccepted || hasHistory || (isManual && p.publicKeyBase64.isNotEmpty())
            if (!shouldAccept) {
                extraKnown.add(p.copy(isAccepted = false))
                continue
            }
            val key = p.canonicalConversationKey()
            val prev = mergedByKey[key]
            mergedByKey[key] = if (prev == null) {
                p.copy(isAccepted = true)
            } else {
                mergePeer(prev, p, forceAccepted = true)
            }
            registerPeerAliases(p, key)
        }

        // Also register aliases for hidden known peers so old transport message buckets find their owner
        (hiddenKnown + extraKnown).forEach { kp ->
            val key = kp.canonicalConversationKey()
            if (mergedByKey.containsKey(key)) {
                mergedByKey[key] = mergePeer(mergedByKey[key]!!, kp, forceAccepted = true)
            }
            registerPeerAliases(kp, key)
        }

        val finalPeers = mergedByKey.values.toList()
        val finalKnown = (hiddenKnown + extraKnown)
            .filterNot { kp -> mergedByKey.containsKey(kp.canonicalConversationKey()) }
            .distinctBy { it.canonicalConversationKey() }

        savePeers(finalPeers, emit = false)
        saveKnownPeers(finalKnown)

        // Step 2: Merge ALL split `msgs_*` buckets into single canonical keys, deduped & sorted!
        val allPrefs = prefs.all
        val msgBuckets = linkedMapOf<String, MutableMap<String, ChatMessage>>()
        val keysToRemove = mutableListOf<String>()

        for ((prefKey, _) in allPrefs) {
            if (!prefKey.startsWith(KEY_MSG_PREFIX)) continue
            val oldBucketKey = prefKey.removePrefix(KEY_MSG_PREFIX)
            val targetKey = resolveConversationKey(oldBucketKey)
            val msgs = readMessagesDirect(oldBucketKey)
            val targetMap = msgBuckets.getOrPut(targetKey) { linkedMapOf() }

            for (m in msgs) {
                val normalized = m.copy(peerId = targetKey)
                val existing = targetMap[normalized.id]
                targetMap[normalized.id] = if (existing == null) {
                    normalized
                } else {
                    pickBestMessageVersion(existing, normalized)
                }
            }
            if (oldBucketKey != targetKey) {
                keysToRemove.add(prefKey)
            }
        }

        val editor = prefs.edit()
        keysToRemove.forEach { editor.remove(it) }

        val updatedPeers = finalPeers.toMutableList()
        for ((convKey, msgMap) in msgBuckets) {
            val sorted = msgMap.values
                .sortedWith(compareBy({ it.timestamp }, { it.id }))
                .takeLast(MAX_MESSAGES_PER_PEER)
            val arr = JSONArray()
            sorted.forEach { arr.put(it.toJson()) }
            editor.putString("$KEY_MSG_PREFIX$convKey", arr.toString())

            val lastMsg = sorted.lastOrNull()
            if (lastMsg != null) {
                val idx = updatedPeers.indexOfFirst { it.canonicalConversationKey() == convKey }
                if (idx >= 0) {
                    val p = updatedPeers[idx]
                    updatedPeers[idx] = p.copy(
                        lastMessagePreview = formatPreview(lastMsg),
                        lastMessageTime = lastMsg.timestamp,
                        lastMessageOutgoing = lastMsg.isOutgoing,
                        lastMessageDelivered = lastMsg.delivered,
                        lastMessageStatus = lastMsg.deliveryStatus
                    )
                }
            }
            emitConversation(convKey, sorted)
        }

        editor.putBoolean(KEY_MIGRATED_V2, true)
        editor.putBoolean(KEY_MIGRATED_V3, true)
        editor.apply()

        savePeers(updatedPeers, emit = false)
        healPeerDisplayNamesFromCache()
        emitPeers(readPeerArray(KEY_PEERS))
        hydrateRequestFlows()
        sharedDiscoverUsersFlow.value = getDiscoverUsers()
    }

    @Synchronized
    fun healPeerDisplayNamesFromCache() {
        val discByKey = getDiscoverUsers().associateBy {
            resolveConversationKey(it.username.ifBlank { it.deviceId })
        }
        val peers = readPeerArray(KEY_PEERS)
        var changed = false
        val healed = peers.map { p ->
            val ck = p.canonicalConversationKey()
            val discName = discByKey[ck]?.name.orEmpty()
            val best = DisplayNameUtils.pickBetterDisplayName(
                current = p.name,
                incoming = discName,
                username = p.username.ifBlank { ck }
            )
            val cleaned = if (best.startsWith("@")) best.trimStart('@', ' ') else best
            if (cleaned.isNotBlank() && cleaned != p.name) {
                changed = true
                p.copy(name = cleaned)
            } else p
        }
        if (changed) savePeers(healed, emit = true)
    }

    private fun pickBestMessageVersion(a: ChatMessage, b: ChatMessage): ChatMessage {
        val statusRank = { s: MessageStatus ->
            when (s) {
                MessageStatus.READ -> 3
                MessageStatus.DELIVERED -> 2
                MessageStatus.SENT -> 1
                MessageStatus.PENDING, MessageStatus.PENDING_MESH -> 0
            }
        }
        val bestStatus = if (statusRank(b.deliveryStatus) >= statusRank(a.deliveryStatus)) {
            b.deliveryStatus
        } else a.deliveryStatus
        val deleted = a.deleted || b.deleted
        val edited = !deleted && (a.edited || b.edited)
        val bestText = when {
            b.deleted -> b.text
            a.deleted -> a.text
            b.edited -> b.text
            a.edited -> a.text
            else -> b.text.ifBlank { a.text }
        }
        return b.copy(
            text = bestText,
            attachmentPath = b.attachmentPath.ifBlank { a.attachmentPath },
            attachmentName = b.attachmentName.ifBlank { a.attachmentName },
            delivered = a.delivered || b.delivered || bestStatus == MessageStatus.DELIVERED || bestStatus == MessageStatus.READ,
            deliveryStatus = bestStatus,
            edited = edited,
            deleted = deleted,
            timestamp = minOf(a.timestamp, b.timestamp)
        )
    }

    @Synchronized
    fun getPeers(): List<Peer> = readPeerArray(KEY_PEERS)
        .filter { it.isAccepted }
        .sortedWith(CHAT_LIST_COMPARATOR)

    @Synchronized
    fun getKnownPeers(): List<Peer> = readPeerArray(KEY_KNOWN_PEERS)

    @Synchronized
    fun searchKnownPeersByExactQuery(query: String): List<Peer> {
        val q = query.trim().lowercase().removePrefix("@")
        if (q.isEmpty()) return emptyList()
        val paddedUid = normalizeUidQuery(q)
        return getKnownPeers().filter { kp ->
            kp.username.lowercase() == q ||
                kp.email.lowercase() == q ||
                kp.userId.lowercase() == q ||
                (paddedUid.isNotEmpty() && normalizeUidQuery(kp.userId) == paddedUid) ||
                kp.id.lowercase() == q ||
                kp.name.lowercase() == q
        }
    }

    // --- Friend / Message Requests (Facebook / Messenger style, deduplicated by canonicalPeerId) ---

    private fun hydrateRequestFlows() {
        sharedIncomingReqFlow.value = readRequestArray(KEY_INCOMING_REQUESTS)
        sharedOutgoingReqFlow.value = readRequestArray(KEY_OUTGOING_REQUESTS)
        sharedFollowersFlow.value = readRequestArray(KEY_FOLLOWERS)
        sharedFollowingKeysFlow.value = readStringSetLower(KEY_FOLLOWING_KEYS)
        sharedMessageRequestsFlow.value = readMessageRequestArray()
        sharedNotesFlow.value = getActiveNotes()
        sharedStoriesFlow.value = getActiveStories()
        sharedCommunityMemberFlow.value = isCommunityMember
        sharedCommunityMsgsFlow.value = if (isCommunityMember) getCommunityMessages() else emptyList()
    }

    private fun readStringSetLower(prefKey: String): Set<String> =
        prefs.getStringSet(prefKey, emptySet()).orEmpty()
            .map { resolveConversationKey(it) }
            .filter { it.isNotBlank() }
            .toSet()

    @Synchronized
    fun getIncomingRequests(): List<FriendRequestEntry> = readRequestArray(KEY_INCOMING_REQUESTS)

    @Synchronized
    fun getOutgoingRequests(): List<FriendRequestEntry> = readRequestArray(KEY_OUTGOING_REQUESTS)

    @Synchronized
    fun getFollowers(): List<FriendRequestEntry> = readRequestArray(KEY_FOLLOWERS)

    @Synchronized
    fun getFollowingKeys(): Set<String> = readStringSetLower(KEY_FOLLOWING_KEYS)

    fun isFollowingKey(keyOrUsername: String): Boolean {
        val k = resolveConversationKey(keyOrUsername)
        return sharedFollowingKeysFlow.value.contains(k) ||
            readRequestArray(KEY_OUTGOING_REQUESTS).any { resolveConversationKey(it.id) == k }
    }

    fun isFollowerOrFollowing(keyOrUsername: String): Boolean {
        val k = resolveConversationKey(keyOrUsername)
        if (getPeerByAnyId(k)?.isAccepted == true) return true
        if (isFollowingKey(k)) return true
        return sharedFollowersFlow.value.any { resolveConversationKey(it.id) == k }
    }

    @Synchronized
    fun getMessageRequests(): List<MessageRequestEntry> = readMessageRequestArray()

    private fun readRequestArray(prefKey: String): List<FriendRequestEntry> {
        val raw = prefs.getString(prefKey, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    FriendRequestEntry.fromJson(arr.getJSONObject(i))?.let { add(it) }
                }
            }.distinctBy { resolveConversationKey(it.id) }
                .sortedByDescending { it.timestamp }
        }.getOrDefault(emptyList())
    }

    private fun saveRequestArray(prefKey: String, list: List<FriendRequestEntry>) {
        val sorted = list.sortedByDescending { it.timestamp }
        val arr = JSONArray()
        sorted.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(prefKey, arr.toString()).apply()
        when (prefKey) {
            KEY_INCOMING_REQUESTS -> sharedIncomingReqFlow.value = sorted
            KEY_OUTGOING_REQUESTS -> sharedOutgoingReqFlow.value = sorted
            KEY_FOLLOWERS -> sharedFollowersFlow.value = sorted
        }
    }

    @Synchronized
    fun recordDismissedRequestKeys(keys: List<String>, ts: Long = System.currentTimeMillis()) {
        val cleanKeys = keys.map { it.trim().lowercase().removePrefix("@") }
            .filter { it.isNotBlank() }
        if (cleanKeys.isEmpty()) return
        val obj = runCatching { JSONObject(prefs.getString(KEY_DISMISSED_REQUESTS, null) ?: "{}") }
            .getOrDefault(JSONObject())
        cleanKeys.forEach { k ->
            val prev = obj.optLong(k, 0L)
            if (ts > prev) obj.put(k, ts)
        }
        // Keep bounded to most recent 300 entries
        if (obj.length() > 300) {
            val sorted = buildList {
                val it = obj.keys()
                while (it.hasNext()) {
                    val key = it.next()
                    add(key to obj.optLong(key, 0L))
                }
            }.sortedByDescending { it.second }.take(300)
            val trimmed = JSONObject()
            sorted.forEach { (k, v) -> trimmed.put(k, v) }
            prefs.edit().putString(KEY_DISMISSED_REQUESTS, trimmed.toString()).apply()
        } else {
            prefs.edit().putString(KEY_DISMISSED_REQUESTS, obj.toString()).apply()
        }
    }

    @Synchronized
    fun isIncomingRequestSuppressed(
        senderKey: String,
        senderUid: String = "",
        deviceId: String = "",
        docId: String = "",
        requestTs: Long = 0L
    ): Boolean {
        val convKey = resolveConversationKey(senderKey.ifBlank { docId })
        if (isBlocked(convKey) || isBlocked(senderKey)) return true
        if (getPeerByAnyId(convKey)?.isAccepted == true ||
            (senderUid.isNotBlank() && getPeerByAnyId(senderUid)?.isAccepted == true) ||
            (deviceId.isNotBlank() && getPeerByAnyId(deviceId)?.isAccepted == true) ||
            (docId.isNotBlank() && getPeerByAnyId(docId)?.isAccepted == true)
        ) {
            return true
        }
        val obj = runCatching { JSONObject(prefs.getString(KEY_DISMISSED_REQUESTS, null) ?: "{}") }
            .getOrNull() ?: return false
        val candidates = listOf(convKey, senderKey, senderUid, deviceId, docId)
            .map { it.trim().lowercase().removePrefix("@") }
            .filter { it.isNotBlank() }
        val maxDismissedTs = candidates.maxOfOrNull { obj.optLong(it, 0L) } ?: 0L
        if (maxDismissedTs <= 0L) return false
        // Suppress if request arrived before or right around our local Confirm/Delete action.
        return requestTs <= 0L || requestTs <= maxDismissedTs + 1500L
    }

    @Synchronized
    fun replaceIncomingRequests(list: List<FriendRequestEntry>) {
        val cleaned = list
            .filterNot {
                isIncomingRequestSuppressed(
                    senderKey = it.username.ifBlank { it.id },
                    senderUid = it.userId,
                    deviceId = it.peerId,
                    docId = it.id,
                    requestTs = it.timestamp
                )
            }
            .distinctBy { resolveConversationKey(it.id) }
        saveRequestArray(KEY_INCOMING_REQUESTS, cleaned)
    }

    @Synchronized
    fun syncCloudOutgoingRequests(cloudList: List<FriendRequestEntry>) {
        val now = System.currentTimeMillis()
        val byKey = linkedMapOf<String, FriendRequestEntry>()
        cloudList.forEach { entry ->
            val ck = resolveConversationKey(entry.username.ifBlank { entry.id })
            if (ck.isNotBlank() && getPeerByAnyId(ck)?.isAccepted != true && !isBlocked(ck)) {
                byKey[ck] = entry.copy(id = ck, isIncoming = false)
            }
        }
        // Preserve freshly-sent optimistic requests for 15s while Firestore offline persistence / server catches up.
        readRequestArray(KEY_OUTGOING_REQUESTS).forEach { local ->
            val ck = resolveConversationKey(local.username.ifBlank { local.id })
            if (ck.isNotBlank() && !byKey.containsKey(ck) &&
                getPeerByAnyId(ck)?.isAccepted != true &&
                (now - local.timestamp) < 15_000L
            ) {
                byKey[ck] = local
            }
        }
        saveRequestArray(KEY_OUTGOING_REQUESTS, byKey.values.toList())
    }

    @Synchronized
    fun replaceFollowers(list: List<FriendRequestEntry>) {
        val cleaned = list
            .filterNot { isBlocked(it.id) }
            .distinctBy { resolveConversationKey(it.id) }
        saveRequestArray(KEY_FOLLOWERS, cleaned)
    }

    @Synchronized
    fun upsertFollower(entry: FriendRequestEntry) {
        val convKey = resolveConversationKey(entry.username.ifBlank { entry.email.ifBlank { entry.userId.ifBlank { entry.peerId } } })
        if (isBlocked(convKey)) return
        val normalized = entry.copy(id = convKey, isIncoming = true)
        val existing = readRequestArray(KEY_FOLLOWERS).toMutableList()
        val idx = existing.indexOfFirst { it.id == convKey || it.peerId == entry.peerId }
        if (idx >= 0) existing[idx] = normalized.copy(
            userId = normalized.userId.ifBlank { existing[idx].userId },
            avatarPath = normalized.avatarPath.ifBlank { existing[idx].avatarPath }
        ) else existing.add(0, normalized)
        saveRequestArray(KEY_FOLLOWERS, existing)
    }

    @Synchronized
    fun removeFollower(idOrKey: String) {
        val convKey = resolveConversationKey(idOrKey)
        val remaining = readRequestArray(KEY_FOLLOWERS).filterNot {
            it.id == convKey || it.id == idOrKey || it.peerId == idOrKey
        }
        saveRequestArray(KEY_FOLLOWERS, remaining)
    }

    @Synchronized
    fun addFollowingKey(keyOrUsername: String) {
        val convKey = resolveConversationKey(keyOrUsername)
        if (convKey.isBlank()) return
        val next = (getFollowingKeys() + convKey).toSet()
        prefs.edit().putStringSet(KEY_FOLLOWING_KEYS, next).apply()
        sharedFollowingKeysFlow.value = next
    }

    @Synchronized
    fun replaceFollowingKeys(cloudKeys: Set<String>) {
        val normalized = cloudKeys
            .map { resolveConversationKey(it) }
            .filter { it.isNotBlank() }
            .toSet()
        val merged = (getFollowingKeys() + normalized).toSet()
        prefs.edit().putStringSet(KEY_FOLLOWING_KEYS, merged).apply()
        sharedFollowingKeysFlow.value = merged
    }

    fun getMyFriendKeys(): Set<String> =
        getPeers()
            .filter { !it.isGroup && it.canonicalConversationKey() != SAVED_MESSAGES_KEY }
            .map { it.canonicalConversationKey() }
            .toSet()

    @Synchronized
    fun removeFollowingKey(keyOrUsername: String) {
        val convKey = resolveConversationKey(keyOrUsername)
        val next = (getFollowingKeys() - convKey - keyOrUsername.trim().lowercase()).toSet()
        prefs.edit().putStringSet(KEY_FOLLOWING_KEYS, next).apply()
        sharedFollowingKeysFlow.value = next
    }

    private fun readMessageRequestArray(): List<MessageRequestEntry> {
        val raw = prefs.getString(KEY_MESSAGE_REQUESTS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    MessageRequestEntry.fromJson(arr.getJSONObject(i))?.let { add(it) }
                }
            }.distinctBy { resolveConversationKey(it.id) }
                .sortedByDescending { it.timestamp }
        }.getOrDefault(emptyList())
    }

    private fun saveMessageRequestArray(list: List<MessageRequestEntry>) {
        val sorted = list.sortedByDescending { it.timestamp }
        val arr = JSONArray()
        sorted.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_MESSAGE_REQUESTS, arr.toString()).apply()
        sharedMessageRequestsFlow.value = sorted
    }

    @Synchronized
    fun replaceMessageRequests(list: List<MessageRequestEntry>) {
        val cleaned = list
            .filterNot { isBlocked(it.id) || getPeerByAnyId(it.id)?.isAccepted == true }
            .distinctBy { resolveConversationKey(it.id) }
        saveMessageRequestArray(cleaned)
    }

    @Synchronized
    fun upsertMessageRequest(entry: MessageRequestEntry) {
        val convKey = resolveConversationKey(entry.username.ifBlank { entry.userId.ifBlank { entry.peerId } })
        if (isBlocked(convKey) || getPeerByAnyId(convKey)?.isAccepted == true) return
        val normalized = entry.copy(id = convKey)
        val existing = readMessageRequestArray().toMutableList()
        val idx = existing.indexOfFirst { it.id == convKey || it.peerId == entry.peerId }
        if (idx >= 0) existing[idx] = normalized.copy(
            userId = normalized.userId.ifBlank { existing[idx].userId },
            avatarPath = normalized.avatarPath.ifBlank { existing[idx].avatarPath }
        ) else existing.add(0, normalized)
        saveMessageRequestArray(existing)
    }

    @Synchronized
    fun removeMessageRequest(idOrKey: String) {
        val convKey = resolveConversationKey(idOrKey)
        val remaining = readMessageRequestArray().filterNot {
            it.id == convKey || it.id == idOrKey || it.peerId == idOrKey
        }
        saveMessageRequestArray(remaining)
    }

    @Synchronized
    fun acceptMessageRequest(entry: MessageRequestEntry): Peer {
        removeMessageRequest(entry.id)
        removeIncomingRequest(entry.id)
        val existing = getPeerByAnyId(entry.id) ?: getPeerByAnyId(entry.peerId)
        val resolvedUsername = entry.username.ifBlank { existing?.username.orEmpty() }
        val discName = getDiscoverUsers().firstOrNull {
            it.username.equals(resolvedUsername.ifBlank { entry.id }, ignoreCase = true)
        }?.name.orEmpty()
        val bestName = DisplayNameUtils.pickBetterDisplayName(
            DisplayNameUtils.pickBetterDisplayName(existing?.name.orEmpty(), entry.name, resolvedUsername),
            discName,
            resolvedUsername
        )
        val peer = Peer(
            id = existing?.id?.takeIf { it.isNotBlank() } ?: entry.peerId,
            name = bestName,
            username = resolvedUsername,
            userId = entry.userId.ifBlank { existing?.userId.orEmpty() },
            email = existing?.email.orEmpty(),
            avatarPath = entry.avatarPath.ifBlank { existing?.avatarPath.orEmpty() },
            publicKeyBase64 = existing?.publicKeyBase64.orEmpty(),
            lanIp = existing?.lanIp.orEmpty(),
            meshEndpointId = existing?.meshEndpointId.orEmpty(),
            lastSeen = System.currentTimeMillis(),
            route = existing?.route ?: RouteMode.ONLINE,
            isAccepted = true
        )
        upsertPeer(peer)
        return getPeerByAnyId(peer.canonicalConversationKey()) ?: peer
    }

    @Synchronized
    fun syncCloudFriends(cloudFriends: List<FriendRequestEntry>) {
        val discByKey = getDiscoverUsers().associateBy {
            resolveConversationKey(it.username.ifBlank { it.deviceId })
        }
        cloudFriends.forEach { entry ->
            val convKey = resolveConversationKey(entry.username.ifBlank { entry.userId.ifBlank { entry.id } })
            if (isBlocked(convKey)) return@forEach
            recordDismissedRequestKeys(
                listOf(convKey, entry.id, entry.username, entry.userId, entry.peerId),
                maxOf(entry.timestamp, System.currentTimeMillis())
            )
            removeIncomingRequest(convKey)
            removeOutgoingRequest(convKey)
            removeMessageRequest(convKey)
            val existing = getPeerByAnyId(convKey) ?: getPeerByAnyId(entry.peerId)
            val resolvedUsername = entry.username.ifBlank { existing?.username.orEmpty() }
            val discName = discByKey[convKey]?.name.orEmpty()
            val candidateName = DisplayNameUtils.pickBetterDisplayName(entry.name, discName, resolvedUsername)
            val needsNameUpgrade = existing != null &&
                DisplayNameUtils.isBetterDisplayName(existing.name, candidateName, resolvedUsername)
            if (existing == null || !existing.isAccepted ||
                needsNameUpgrade ||
                (isValidSequentialUid(entry.userId) && !isValidSequentialUid(existing.userId))
            ) {
                val finalName = DisplayNameUtils.pickBetterDisplayName(
                    existing?.name.orEmpty(),
                    candidateName,
                    resolvedUsername
                )
                val peer = Peer(
                    id = existing?.id?.takeIf { it.isNotBlank() } ?: entry.peerId,
                    name = finalName,
                    username = resolvedUsername,
                    userId = preferSequentialUid(existing?.userId.orEmpty(), entry.userId),
                    email = existing?.email.orEmpty(),
                    avatarPath = entry.avatarPath.ifBlank { existing?.avatarPath.orEmpty() },
                    publicKeyBase64 = existing?.publicKeyBase64.orEmpty(),
                    lanIp = existing?.lanIp.orEmpty(),
                    meshEndpointId = existing?.meshEndpointId.orEmpty(),
                    lastSeen = maxOf(existing?.lastSeen ?: 0L, entry.timestamp),
                    route = RouteMode.ONLINE,
                    isAccepted = true
                )
                upsertPeer(peer)
            }
        }
    }

    @Synchronized
    fun unfriendPeer(peerIdOrKey: String) {
        val convKey = resolveConversationKey(peerIdOrKey)
        val peers = readPeerArray(KEY_PEERS).map {
            if (it.canonicalConversationKey() == convKey || it.id == peerIdOrKey) {
                it.copy(isAccepted = false)
            } else it
        }
        savePeers(peers)
    }

    @Synchronized
    fun upsertIncomingRequest(entry: FriendRequestEntry): FriendRequestEntry {
        val convKey = resolveConversationKey(entry.username.ifBlank { entry.email.ifBlank { entry.userId.ifBlank { entry.peerId } } })
        val normalized = entry.copy(id = convKey, isIncoming = true)
        if (isIncomingRequestSuppressed(convKey, entry.userId, entry.peerId, entry.id, entry.timestamp)) {
            return normalized
        }
        val existing = readRequestArray(KEY_INCOMING_REQUESTS).toMutableList()
        val idx = existing.indexOfFirst { it.id == convKey || it.peerId == entry.peerId }
        if (idx >= 0) existing[idx] = normalized.copy(
            userId = preferSequentialUid(existing[idx].userId, normalized.userId),
            avatarPath = normalized.avatarPath.ifBlank { existing[idx].avatarPath }
        ) else existing.add(0, normalized)
        saveRequestArray(KEY_INCOMING_REQUESTS, existing)
        return normalized
    }

    @Synchronized
    fun removeIncomingRequest(idOrKey: String) {
        val convKey = resolveConversationKey(idOrKey)
        val existing = readRequestArray(KEY_INCOMING_REQUESTS)
        val removed = existing.filter {
            it.id == convKey || it.id == idOrKey || it.peerId == idOrKey ||
                it.username.equals(convKey, true) || (it.userId.isNotBlank() && it.userId == idOrKey)
        }
        val dismissTs = maxOf(System.currentTimeMillis(), removed.maxOfOrNull { it.timestamp } ?: 0L)
        val extraKeys = removed.flatMap { listOf(it.id, it.username, it.userId, it.peerId) } +
            listOf(convKey, idOrKey)
        recordDismissedRequestKeys(extraKeys, dismissTs)
        val remaining = existing.filterNot {
            it.id == convKey || it.id == idOrKey || it.peerId == idOrKey ||
                it.username.equals(convKey, true) || (it.userId.isNotBlank() && it.userId == idOrKey)
        }
        saveRequestArray(KEY_INCOMING_REQUESTS, remaining)
    }

    @Synchronized
    fun upsertOutgoingRequest(entry: FriendRequestEntry): FriendRequestEntry {
        val convKey = resolveConversationKey(entry.username.ifBlank { entry.email.ifBlank { entry.userId.ifBlank { entry.peerId } } })
        val normalized = entry.copy(id = convKey, isIncoming = false)
        val existing = readRequestArray(KEY_OUTGOING_REQUESTS).toMutableList()
        val idx = existing.indexOfFirst { it.id == convKey || it.peerId == entry.peerId }
        if (idx >= 0) existing[idx] = normalized else existing.add(0, normalized)
        saveRequestArray(KEY_OUTGOING_REQUESTS, existing)
        return normalized
    }

    @Synchronized
    fun removeOutgoingRequest(idOrKey: String) {
        val convKey = resolveConversationKey(idOrKey)
        val remaining = readRequestArray(KEY_OUTGOING_REQUESTS).filterNot {
            it.id == convKey || it.id == idOrKey || it.peerId == idOrKey
        }
        saveRequestArray(KEY_OUTGOING_REQUESTS, remaining)
    }

    @Synchronized
    fun acceptIncomingRequest(entry: FriendRequestEntry): Peer {
        recordDismissedRequestKeys(
            listOf(entry.id, entry.username, entry.userId, entry.peerId),
            maxOf(System.currentTimeMillis(), entry.timestamp)
        )
        removeIncomingRequest(entry.id)
        removeOutgoingRequest(entry.id)
        removeMessageRequest(entry.id)
        val existing = getPeerByAnyId(entry.id) ?: getPeerByAnyId(entry.peerId)
        val resolvedUsername = entry.username.ifBlank { existing?.username.orEmpty() }
        val discName = getDiscoverUsers().firstOrNull {
            it.username.equals(resolvedUsername.ifBlank { entry.id }, ignoreCase = true)
        }?.name.orEmpty()
        val bestName = DisplayNameUtils.pickBetterDisplayName(
            DisplayNameUtils.pickBetterDisplayName(existing?.name.orEmpty(), entry.name, resolvedUsername),
            discName,
            resolvedUsername
        )
        val peer = Peer(
            id = existing?.id?.takeIf { it.isNotBlank() } ?: entry.peerId,
            name = bestName,
            username = resolvedUsername,
            userId = preferSequentialUid(existing?.userId.orEmpty(), entry.userId),
            email = entry.email.ifBlank { existing?.email.orEmpty() },
            avatarPath = entry.avatarPath.ifBlank { existing?.avatarPath.orEmpty() },
            publicKeyBase64 = existing?.publicKeyBase64.orEmpty(),
            lanIp = existing?.lanIp.orEmpty(),
            meshEndpointId = existing?.meshEndpointId.orEmpty(),
            lastSeen = System.currentTimeMillis(),
            route = entry.route,
            isAccepted = true
        )
        upsertPeer(peer)
        return getPeerByAnyId(peer.canonicalConversationKey()) ?: peer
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
                    val p = Peer(
                        id = id,
                        name = obj.optString("name", id.take(8)),
                        lastSeen = obj.optLong("lastSeen", 0L),
                        route = runCatching { RouteMode.valueOf(obj.optString("route", "MESH")) }
                            .getOrDefault(RouteMode.MESH),
                        address = obj.optString("address", ""),
                        port = obj.optInt("port", 0),
                        publicKeyBase64 = obj.optString("publicKey", ""),
                        isBlocked = false,
                        unreadCount = obj.optInt("unread", 0),
                        email = obj.optString("email", ""),
                        username = obj.optString("username", ""),
                        userId = obj.optString("userId", ""),
                        lastMessagePreview = obj.optString("lastPreview", ""),
                        lastMessageTime = obj.optLong("lastMsgTime", 0L),
                        lastMessageOutgoing = obj.optBoolean("lastOut", false),
                        lastMessageDelivered = obj.optBoolean("lastDeliv", false),
                        lastMessageStatus = runCatching {
                            MessageStatus.valueOf(
                                obj.optString(
                                    "lastStatus",
                                    if (obj.optBoolean("lastDeliv", false)) "DELIVERED" else "SENT"
                                )
                            )
                        }.getOrDefault(
                            if (obj.optBoolean("lastDeliv", false)) MessageStatus.DELIVERED else MessageStatus.SENT
                        ),
                        isFavorite = obj.optBoolean("fav", false),
                        isPinned = obj.optBoolean("pinned", false),
                        isGroup = obj.optBoolean("group", false),
                        isAccepted = obj.optBoolean("accepted", prefKey == KEY_PEERS),
                        lanIp = obj.optString("lanIp", ""),
                        meshEndpointId = obj.optString("meshId", ""),
                        avatarPath = obj.optString("avatarPath", ""),
                        nickname = obj.optString("nickname", ""),
                        emojiStatus = obj.optString("emojiStatus", ""),
                        accentHex = obj.optString("accentHex", ""),
                        bio = obj.optString("bio", ""),
                        memberIds = obj.optJSONArray("members")?.let { mArr ->
                            buildList { for (j in 0 until mArr.length()) add(mArr.getString(j)) }
                        } ?: emptyList(),
                        disappearMs = obj.optLong("disappearMs", 0L)
                    )
                    val convKey = p.canonicalConversationKey()
                    add(p.copy(isBlocked = blocked.contains(id) || blocked.contains(convKey)))
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun getPeer(peerIdOrKey: String): Peer? = getPeerByAnyId(peerIdOrKey)

    @Synchronized
    fun getPeerByAnyId(rawIdOrKey: String): Peer? {
        val norm = rawIdOrKey.trim().lowercase().removePrefix("@")
        if (norm.isEmpty()) return null
        val accepted = readPeerArray(KEY_PEERS)
        accepted.firstOrNull { peerMatchesToken(it, norm) }?.let { return it }
        val known = readPeerArray(KEY_KNOWN_PEERS)
        known.firstOrNull { peerMatchesToken(it, norm) }?.let { return it }

        val resolved = resolveConversationKey(norm)
        if (resolved != norm) {
            accepted.firstOrNull { peerMatchesToken(it, resolved) }?.let { return it }
            known.firstOrNull { peerMatchesToken(it, resolved) }?.let { return it }
        }
        return null
    }

    @Synchronized
    fun upsertKnownPeerOnly(peer: Peer) {
        if (peer.id == deviceId || peer.id.isBlank()) return
        val incomingKey = peer.canonicalConversationKey()
        registerPeerAliases(peer, incomingKey)

        val accepted = readPeerArray(KEY_PEERS).toMutableList()
        val matchIdx = accepted.indexOfFirst {
            it.id == peer.id || it.canonicalConversationKey() == incomingKey
        }
        if (matchIdx >= 0) {
            accepted[matchIdx] = mergePeer(accepted[matchIdx], peer, forceAccepted = true)
            savePeers(accepted)
            return
        }

        val known = readPeerArray(KEY_KNOWN_PEERS).toMutableList()
        val kIdx = known.indexOfFirst {
            it.id == peer.id || it.canonicalConversationKey() == incomingKey
        }
        if (kIdx >= 0) {
            known[kIdx] = mergePeer(known[kIdx], peer, forceAccepted = false)
        } else {
            known.add(peer.copy(isAccepted = false, isBlocked = isBlocked(incomingKey)))
        }
        saveKnownPeers(known.take(150))
    }

    @Synchronized
    fun upsertPeer(peer: Peer) {
        if (peer.id == deviceId || peer.id.isBlank()) return
        val incomingKey = peer.canonicalConversationKey()
        registerPeerAliases(peer, incomingKey)

        val peers = readPeerArray(KEY_PEERS).toMutableList()
        val idx = peers.indexOfFirst {
            it.id == peer.id || it.canonicalConversationKey() == incomingKey
        }
        if (idx >= 0) {
            peers[idx] = mergePeer(peers[idx], peer, forceAccepted = true)
        } else {
            val cached = readPeerArray(KEY_KNOWN_PEERS)
                .firstOrNull { it.id == peer.id || it.canonicalConversationKey() == incomingKey }
            val merged = if (cached != null) mergePeer(peer, cached, forceAccepted = true)
            else peer.copy(isAccepted = true, isBlocked = isBlocked(incomingKey))
            peers.add(merged)
        }
        savePeers(peers)
        val msgs = readMessagesDirect(incomingKey)
        if (msgs.isNotEmpty()) {
            refreshPeerPreviewFromMessages(incomingKey, msgs)
        }
    }

    private fun mergePeer(base: Peer, update: Peer, forceAccepted: Boolean): Peer {
        // Prefer the newest non-p2p identity carrying a real EC publicKeyBase64 so reinstalls auto-heal
        val preferredId = when {
            update.publicKeyBase64.isNotBlank() && base.publicKeyBase64.isBlank() -> update.id
            update.publicKeyBase64.isNotBlank() && !update.id.startsWith("p2p_") && base.id.startsWith("p2p_") -> update.id
            update.publicKeyBase64.isNotBlank() && !update.id.startsWith("p2p_") && update.lastSeen >= base.lastSeen -> update.id
            !update.id.startsWith("p2p_") && base.id.startsWith("p2p_") -> update.id
            else -> base.id
        }
        val bestPublicKey = if (update.publicKeyBase64.isNotBlank() &&
            (base.publicKeyBase64.isBlank() || update.lastSeen >= base.lastSeen)
        ) {
            update.publicKeyBase64
        } else {
            base.publicKeyBase64
        }
        val nextLanIp = update.lanIp.ifBlank {
            update.address.takeIf { it.contains('.') }.orEmpty()
        }.ifBlank { base.lanIp }
        val nextMeshId = update.meshEndpointId.ifBlank {
            update.address.takeIf { it.contains(':') }.orEmpty()
        }.ifBlank { base.meshEndpointId }
        val bestRoute = if (update.lastSeen >= base.lastSeen) update.route else base.route
        val convKey = update.username.takeIf { it.isNotBlank() }?.let { update.canonicalConversationKey() }
            ?: base.canonicalConversationKey()

        return base.copy(
            id = preferredId,
            name = DisplayNameUtils.pickBetterDisplayName(
                current = base.name,
                incoming = update.name,
                username = update.username.ifBlank { base.username }
            ),
            lastSeen = maxOf(base.lastSeen, update.lastSeen),
            route = bestRoute,
            address = update.address.ifBlank { base.address },
            port = if (update.port > 0) update.port else base.port,
            publicKeyBase64 = bestPublicKey,
            isBlocked = isBlocked(convKey),
            unreadCount = maxOf(base.unreadCount, update.unreadCount),
            email = base.email.ifBlank { update.email },
            username = base.username.ifBlank { update.username },
            userId = preferSequentialUid(base.userId, update.userId, update.lastSeen, base.lastSeen),
            lastMessagePreview = if (update.lastMessageTime >= base.lastMessageTime && update.lastMessagePreview.isNotBlank())
                update.lastMessagePreview else base.lastMessagePreview.ifBlank { update.lastMessagePreview },
            lastMessageTime = maxOf(base.lastMessageTime, update.lastMessageTime),
            lastMessageOutgoing = if (update.lastMessageTime >= base.lastMessageTime && update.lastMessageTime > 0L)
                update.lastMessageOutgoing else base.lastMessageOutgoing,
            lastMessageDelivered = if (update.lastMessageTime >= base.lastMessageTime && update.lastMessageTime > 0L)
                update.lastMessageDelivered else base.lastMessageDelivered,
            lastMessageStatus = if (update.lastMessageTime >= base.lastMessageTime && update.lastMessageTime > 0L)
                update.lastMessageStatus else base.lastMessageStatus,
            isFavorite = base.isFavorite || update.isFavorite,
            isPinned = base.isPinned || update.isPinned,
            isGroup = base.isGroup || update.isGroup,
            isAccepted = forceAccepted || base.isAccepted || update.isAccepted,
            lanIp = nextLanIp,
            meshEndpointId = nextMeshId,
            avatarPath = update.avatarPath.ifBlank { base.avatarPath },
            nickname = update.nickname.ifBlank { base.nickname },
            emojiStatus = update.emojiStatus.ifBlank { base.emojiStatus },
            accentHex = update.accentHex.ifBlank { base.accentHex },
            bio = update.bio.ifBlank { base.bio },
            memberIds = if (update.memberIds.isNotEmpty()) update.memberIds else base.memberIds,
            disappearMs = if (update.disappearMs > 0L) update.disappearMs else base.disappearMs
        )
    }

    @Synchronized
    fun setPeerNickname(peerIdOrKey: String, nickname: String) {
        val convKey = resolveConversationKey(peerIdOrKey)
        val clean = nickname.trim().take(32)
        val peers = readPeerArray(KEY_PEERS).map {
            if (it.canonicalConversationKey() == convKey || it.id == peerIdOrKey) it.copy(nickname = clean) else it
        }
        savePeers(peers)
    }

    @Synchronized
    fun setPeerAvatarPath(peerIdOrKey: String, avatarPath: String) {
        val convKey = resolveConversationKey(peerIdOrKey)
        val peers = readPeerArray(KEY_PEERS).map {
            if (it.canonicalConversationKey() == convKey || it.id == peerIdOrKey) it.copy(avatarPath = avatarPath) else it
        }
        savePeers(peers)
    }

    @Synchronized
    fun removeContact(peerIdOrKey: String) {
        val convKey = resolveConversationKey(peerIdOrKey)
        clearChat(convKey)
        val remaining = readPeerArray(KEY_PEERS).filterNot {
            it.canonicalConversationKey() == convKey || it.id == peerIdOrKey
        }
        savePeers(remaining)
    }

    @Synchronized
    fun editMessage(peerIdOrKey: String, messageId: String, newText: String): Boolean {
        val convKey = resolveConversationKey(peerIdOrKey)
        var found = false
        val updated = readMessagesDirect(convKey).map {
            if (it.id == messageId && !it.deleted) {
                found = true
                it.copy(text = newText, edited = true)
            } else it
        }
        if (found) {
            saveMessages(convKey, updated)
            refreshPeerPreviewFromMessages(convKey, updated)
        }
        return found
    }

    @Synchronized
    fun deleteMessageForMe(peerIdOrKey: String, messageId: String) {
        val convKey = resolveConversationKey(peerIdOrKey)
        val remaining = readMessagesDirect(convKey).filterNot { it.id == messageId }
        saveMessages(convKey, remaining)
        refreshPeerPreviewFromMessages(convKey, remaining)
    }

    @Synchronized
    fun markMessageDeletedForEveryone(peerIdOrKey: String, messageId: String, byMe: Boolean): Boolean {
        val convKey = resolveConversationKey(peerIdOrKey)
        var found = false
        val placeholder = if (byMe) "You deleted this message" else "This message was deleted"
        val updated = readMessagesDirect(convKey).map {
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
        if (found) {
            saveMessages(convKey, updated)
            refreshPeerPreviewFromMessages(convKey, updated)
        }
        return found
    }

    private fun refreshPeerPreviewFromMessages(convKey: String, messages: List<ChatMessage>) {
        val last = messages.lastOrNull()
        val peers = readPeerArray(KEY_PEERS).map { p ->
            if (p.canonicalConversationKey() == convKey) {
                if (last == null) {
                    p.copy(
                        lastMessagePreview = "",
                        lastMessageTime = 0L,
                        lastMessageOutgoing = false,
                        lastMessageDelivered = false,
                        lastMessageStatus = MessageStatus.SENT
                    )
                } else {
                    p.copy(
                        lastMessagePreview = formatPreview(last),
                        lastMessageTime = last.timestamp,
                        lastMessageOutgoing = last.isOutgoing,
                        lastMessageDelivered = last.delivered,
                        lastMessageStatus = last.deliveryStatus
                    )
                }
            } else p
        }
        savePeers(peers)
    }

    private fun saveKnownPeers(peers: List<Peer>) {
        prefs.edit().putString(KEY_KNOWN_PEERS, serializePeerList(peers)).apply()
    }

    @Synchronized
    fun toggleFavorite(peerIdOrKey: String) {
        val convKey = resolveConversationKey(peerIdOrKey)
        val updated = readPeerArray(KEY_PEERS).map {
            if (it.canonicalConversationKey() == convKey || it.id == peerIdOrKey) {
                it.copy(isFavorite = !it.isFavorite)
            } else it
        }
        savePeers(updated)
    }

    @Synchronized
    fun togglePinChat(peerIdOrKey: String): Boolean {
        val convKey = resolveConversationKey(peerIdOrKey)
        var newState = false
        val updated = readPeerArray(KEY_PEERS).map {
            if (it.canonicalConversationKey() == convKey || it.id == peerIdOrKey) {
                newState = !it.isPinned
                it.copy(isPinned = newState)
            } else it
        }
        savePeers(updated)
        return newState
    }

    @Synchronized
    fun recordCallActivityTimestamp(
        peerIdOrKey: String,
        isVideo: Boolean,
        isOutgoing: Boolean,
        timestampMs: Long = System.currentTimeMillis()
    ) {
        val convKey = resolveConversationKey(peerIdOrKey)
        var changed = false
        val label = if (isVideo) "📹 Video call" else "📞 Voice call"
        val updated = readPeerArray(KEY_PEERS).map { p ->
            if ((p.canonicalConversationKey() == convKey || p.id == peerIdOrKey) &&
                timestampMs > p.lastMessageTime
            ) {
                changed = true
                p.copy(
                    lastMessagePreview = label,
                    lastMessageTime = timestampMs,
                    lastMessageOutgoing = isOutgoing,
                    lastMessageDelivered = false,
                    lastMessageStatus = MessageStatus.SENT
                )
            } else p
        }
        if (changed) savePeers(updated)
    }

    @Synchronized
    fun markAllRead() {
        val updated = readPeerArray(KEY_PEERS).map { it.copy(unreadCount = 0) }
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
    fun incrementUnread(peerIdOrKey: String) {
        val convKey = resolveConversationKey(peerIdOrKey)
        val peers = readPeerArray(KEY_PEERS).map {
            if (it.canonicalConversationKey() == convKey || it.id == peerIdOrKey) {
                it.copy(unreadCount = it.unreadCount + 1)
            } else it
        }
        savePeers(peers)
    }

    @Synchronized
    fun clearUnread(peerIdOrKey: String) {
        val convKey = resolveConversationKey(peerIdOrKey)
        val peers = readPeerArray(KEY_PEERS).map {
            if (it.canonicalConversationKey() == convKey || it.id == peerIdOrKey) {
                it.copy(unreadCount = 0)
            } else it
        }
        savePeers(peers)
    }

    @Synchronized
    fun getTotalUnread(): Int = getPeers().sumOf { if (it.isBlocked) 0 else it.unreadCount }

    private fun savePeers(peers: List<Peer>, emit: Boolean = true) {
        prefs.edit().putString(KEY_PEERS, serializePeerList(peers)).apply()
        if (emit) emitPeers(peers)
    }

    private fun serializePeerList(peers: List<Peer>): String {
        val arr = JSONArray()
        peers.sortedWith(CHAT_LIST_COMPARATOR).forEach { p ->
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
                put("userId", p.userId)
                put("lastPreview", p.lastMessagePreview)
                put("lastMsgTime", p.lastMessageTime)
                put("lastOut", p.lastMessageOutgoing)
                put("lastDeliv", p.lastMessageDelivered)
                put("lastStatus", p.lastMessageStatus.name)
                put("fav", p.isFavorite)
                put("pinned", p.isPinned)
                put("group", p.isGroup)
                put("accepted", p.isAccepted)
                put("lanIp", p.lanIp)
                put("meshId", p.meshEndpointId)
                put("avatarPath", p.avatarPath)
                put("nickname", p.nickname)
                put("emojiStatus", p.emojiStatus)
                put("accentHex", p.accentHex)
                put("bio", p.bio)
                if (p.memberIds.isNotEmpty()) put("members", JSONArray(p.memberIds))
                if (p.disappearMs > 0L) put("disappearMs", p.disappearMs)
            })
        }
        return arr.toString()
    }

    // --- Shared Session Key Derivation ---

    fun deriveSessionKey(peerIdOrKey: String, senderPublicKeyOverride: String = ""): ByteArray =
        deriveSessionKeyWithMode(peerIdOrKey, senderPublicKeyOverride).first

    fun deriveSessionKeyWithMode(
        peerIdOrKey: String,
        senderPublicKeyOverride: String = ""
    ): Pair<ByteArray, Boolean> {
        val peer = getPeerByAnyId(peerIdOrKey)
        val peerPubB64 = senderPublicKeyOverride.ifBlank { peer?.publicKeyBase64.orEmpty() }
        if (peerPubB64.isNotEmpty()) {
            val peerPub = CryptoManager.decodePublicKey(peerPubB64)
            if (peerPub != null) {
                return CryptoManager.deriveSharedKey(identityKeyPair.private, peerPub) to true
            }
        }
        val wireId = peer?.id ?: peerIdOrKey
        return CryptoManager.deriveBootstrapKey(deviceId, wireId) to false
    }

    // --- Unified Messages (Canonical Key ONLY) ---

    private fun readMessagesDirect(key: String): List<ChatMessage> {
        val raw = prefs.getString("$KEY_MSG_PREFIX$key", null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    ChatMessage.fromJson(arr.getJSONObject(i))?.let { add(it) }
                }
            }.distinctBy { it.id }
                .sortedWith(compareBy({ it.timestamp }, { it.id }))
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun getMessages(peerIdOrKey: String): List<ChatMessage> {
        val convKey = resolveConversationKey(peerIdOrKey)
        return readMessagesDirect(convKey)
    }

    @Synchronized
    fun appendMessage(message: ChatMessage): ChatMessage {
        val convKey = resolveConversationKey(message.peerId)
        val normalized = message.copy(peerId = convKey)
        val existing = readMessagesDirect(convKey).toMutableList()
        val idx = existing.indexOfFirst { it.id == normalized.id }
        val stored = if (idx >= 0) {
            val best = pickBestMessageVersion(existing[idx], normalized)
            existing[idx] = best
            best
        } else {
            existing.add(normalized)
            normalized
        }
        val trimmed = existing
            .distinctBy { it.id }
            .sortedWith(compareBy({ it.timestamp }, { it.id }))
            .takeLast(MAX_MESSAGES_PER_PEER)
        saveMessages(convKey, trimmed)

        val last = trimmed.lastOrNull() ?: stored
        val peers = readPeerArray(KEY_PEERS).map { p ->
            if (p.canonicalConversationKey() == convKey || p.id == message.peerId) {
                p.copy(
                    lastMessagePreview = formatPreview(last),
                    lastMessageTime = last.timestamp,
                    lastMessageOutgoing = last.isOutgoing,
                    lastMessageDelivered = last.delivered,
                    lastMessageStatus = last.deliveryStatus,
                    lastSeen = maxOf(p.lastSeen, stored.timestamp),
                    route = stored.routeMode
                )
            } else p
        }
        savePeers(peers)
        return stored
    }

    private fun formatPreview(message: ChatMessage): String = when {
        message.deleted -> message.text.ifBlank { "Deleted message" }
        message.type == PacketType.VOICE -> "Voice note"
        message.type == PacketType.IMAGE -> "Photo"
        message.type == PacketType.FILE -> message.attachmentName.ifBlank { "File" }
        else -> message.text.take(60)
    }

    @Synchronized
    fun markMessageDelivered(peerIdOrKey: String, messageId: String) {
        val convKey = resolveConversationKey(peerIdOrKey)
        var changed = false
        val updated = readMessagesDirect(convKey).map {
            if (it.id == messageId && it.deliveryStatus != MessageStatus.READ &&
                (!it.delivered || it.deliveryStatus != MessageStatus.DELIVERED)
            ) {
                changed = true
                it.copy(delivered = true, deliveryStatus = MessageStatus.DELIVERED)
            } else it
        }
        if (changed) {
            saveMessages(convKey, updated)
            refreshPeerPreviewFromMessages(convKey, updated)
        }
    }

    @Synchronized
    fun markOutgoingMessagesRead(peerIdOrKey: String) {
        val convKey = resolveConversationKey(peerIdOrKey)
        var changed = false
        val updated = readMessagesDirect(convKey).map {
            if (it.isOutgoing && !it.deleted && it.deliveryStatus != MessageStatus.READ) {
                changed = true
                it.copy(delivered = true, deliveryStatus = MessageStatus.READ)
            } else it
        }
        if (changed) {
            saveMessages(convKey, updated)
            refreshPeerPreviewFromMessages(convKey, updated)
        }
    }

    @Synchronized
    fun setMessageReaction(peerIdOrKey: String, messageId: String, emoji: String): Boolean {
        val convKey = resolveConversationKey(peerIdOrKey)
        var changed = false
        val updated = readMessagesDirect(convKey).map {
            if (it.id == messageId && !it.deleted) {
                changed = true
                it.copy(reaction = emoji.take(8))
            } else it
        }
        if (changed) saveMessages(convKey, updated)
        return changed
    }

    @Synchronized
    fun togglePinMessage(peerIdOrKey: String, messageId: String): ChatMessage? {
        val convKey = resolveConversationKey(peerIdOrKey)
        val current = readMessagesDirect(convKey)
        val target = current.firstOrNull { it.id == messageId && !it.deleted } ?: return null
        val nextPinState = !target.isPinned
        val updated = current.map {
            when {
                it.id == messageId -> it.copy(isPinned = nextPinState)
                nextPinState && it.isPinned -> it.copy(isPinned = false)
                else -> it
            }
        }
        saveMessages(convKey, updated)
        return if (nextPinState) target.copy(isPinned = true) else null
    }

    @Synchronized
    fun getPinnedMessage(peerIdOrKey: String): ChatMessage? {
        val convKey = resolveConversationKey(peerIdOrKey)
        return readMessagesDirect(convKey).lastOrNull { it.isPinned && !it.deleted }
    }

    @Synchronized
    fun setMessageTranscript(peerIdOrKey: String, messageId: String, transcript: String) {
        val convKey = resolveConversationKey(peerIdOrKey)
        val updated = readMessagesDirect(convKey).map {
            if (it.id == messageId) it.copy(transcript = transcript.trim()) else it
        }
        saveMessages(convKey, updated)
    }

    @Synchronized
    fun updateMessageStatus(peerIdOrKey: String, messageId: String, status: MessageStatus, routeMode: RouteMode? = null) {
        val convKey = resolveConversationKey(peerIdOrKey)
        var changed = false
        val updated = readMessagesDirect(convKey).map {
            if (it.id == messageId) {
                val rank = { s: MessageStatus ->
                    when (s) {
                        MessageStatus.READ -> 3
                        MessageStatus.DELIVERED -> 2
                        MessageStatus.SENT -> 1
                        MessageStatus.PENDING, MessageStatus.PENDING_MESH -> 0
                    }
                }
                val nextStatus = if (rank(it.deliveryStatus) > rank(status)) it.deliveryStatus else status
                val nextRoute = routeMode ?: it.routeMode
                if (nextStatus != it.deliveryStatus || nextRoute != it.routeMode) {
                    changed = true
                }
                it.copy(
                    delivered = nextStatus == MessageStatus.DELIVERED || nextStatus == MessageStatus.READ,
                    deliveryStatus = nextStatus,
                    routeMode = nextRoute
                )
            } else it
        }
        if (changed) {
            saveMessages(convKey, updated)
            refreshPeerPreviewFromMessages(convKey, updated)
        }
    }

    @Synchronized
    fun hasPendingOutgoingMessages(): Boolean {
        return getPeers().any { peer ->
            val convKey = peer.canonicalConversationKey()
            readMessagesDirect(convKey).any {
                it.isOutgoing && !it.deleted &&
                    (it.deliveryStatus == MessageStatus.PENDING || it.deliveryStatus == MessageStatus.PENDING_MESH)
            }
        }
    }

    @Synchronized
    fun getPendingOutgoingMessages(): List<ChatMessage> {
        val result = mutableListOf<ChatMessage>()
        val seenKeys = mutableSetOf<String>()
        getPeers().forEach { peer ->
            val convKey = peer.canonicalConversationKey()
            if (!seenKeys.add(convKey)) return@forEach
            readMessagesDirect(convKey).forEach { msg ->
                if (msg.isOutgoing && !msg.deleted &&
                    (msg.deliveryStatus == MessageStatus.PENDING || msg.deliveryStatus == MessageStatus.PENDING_MESH)
                ) {
                    result.add(msg.copy(peerId = convKey))
                }
            }
        }
        return result.sortedBy { it.timestamp }
    }

    @Synchronized
    fun getRecentUnackedSentTextMessages(maxAgeMs: Long = 5 * 60 * 1000L): List<ChatMessage> {
        val cutoff = System.currentTimeMillis() - maxAgeMs
        val result = mutableListOf<ChatMessage>()
        val seenKeys = mutableSetOf<String>()
        getPeers().forEach { peer ->
            val convKey = peer.canonicalConversationKey()
            if (convKey == SAVED_MESSAGES_KEY || !seenKeys.add(convKey)) return@forEach
            readMessagesDirect(convKey).forEach { msg ->
                if (msg.isOutgoing && !msg.deleted &&
                    msg.type == PacketType.TEXT &&
                    msg.deliveryStatus == MessageStatus.SENT &&
                    msg.timestamp >= cutoff
                ) {
                    result.add(msg.copy(peerId = convKey))
                }
            }
        }
        return result.sortedBy { it.timestamp }
    }

    @Synchronized
    fun clearChat(peerIdOrKey: String) {
        val convKey = resolveConversationKey(peerIdOrKey)
        val msgs = readMessagesDirect(convKey)
        msgs.forEach { msg ->
            if (msg.attachmentPath.isNotEmpty()) {
                runCatching { File(msg.attachmentPath).delete() }
            }
        }
        prefs.edit().remove("$KEY_MSG_PREFIX$convKey").apply()
        emitConversation(convKey, emptyList())
        refreshPeerPreviewFromMessages(convKey, emptyList())
    }

    private fun saveMessages(convKey: String, messages: List<ChatMessage>) {
        val arr = JSONArray()
        messages.forEach { arr.put(it.toJson()) }
        prefs.edit().putString("$KEY_MSG_PREFIX$convKey", arr.toString()).apply()
        emitConversation(convKey, messages)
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
        private const val KEY_USER_ID = "short_user_id"
        private const val KEY_DISPLAY_NAME = "display_name"
        private const val KEY_LAST_DISPLAY_NAME_CHANGE_AT = "last_display_name_change_at"
        private const val DISPLAY_NAME_COOLDOWN_MS = 24L * 60L * 60L * 1000L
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
        private const val KEY_PEER_ALIASES = "peer_canonical_aliases"
        private const val KEY_MIGRATED_V2 = "migrated_canonical_v2"
        private const val KEY_MIGRATED_V3 = "migrated_unified_conv_v3"
        private const val KEY_MSG_PREFIX = "msgs_"
        private const val MAX_MESSAGES_PER_PEER = 300

        @Volatile
        private var instance: AppStore? = null

        private val sharedPeersFlow = MutableStateFlow<List<Peer>>(emptyList())
        private val sharedIncomingReqFlow = MutableStateFlow<List<FriendRequestEntry>>(emptyList())
        private val sharedOutgoingReqFlow = MutableStateFlow<List<FriendRequestEntry>>(emptyList())
        private val sharedFollowersFlow = MutableStateFlow<List<FriendRequestEntry>>(emptyList())
        private val sharedFollowingKeysFlow = MutableStateFlow<Set<String>>(emptySet())
        private val sharedMessageRequestsFlow = MutableStateFlow<List<MessageRequestEntry>>(emptyList())
        private val sharedMessageFlows = ConcurrentHashMap<String, MutableStateFlow<List<ChatMessage>>>()

        private const val KEY_INCOMING_REQUESTS = "incoming_friend_requests"
        private const val KEY_OUTGOING_REQUESTS = "outgoing_friend_requests"
        private const val KEY_DISMISSED_REQUESTS = "dismissed_friend_requests_map"
        private const val KEY_FOLLOWERS = "social_followers"
        private const val KEY_FOLLOWING_KEYS = "social_following_keys"
        private const val KEY_MESSAGE_REQUESTS = "social_message_requests"
        private const val KEY_REQUEST_PRIVACY = "request_privacy_mode"
        private const val KEY_PENDING_INVITE_CODE = "pending_invite_code"
        private const val KEY_COMMUNITY_ANON_MODE = "community_anonymous_mode"
        private const val KEY_USER_NOTE_PREFIX = "private_user_note_"
        private const val KEY_EMOJI_STATUS = "emoji_status"
        private const val KEY_ACCENT_HEX = "accent_bubble_hex"
        private const val KEY_WALLPAPER_ID = "chat_wallpaper_id"
        private const val KEY_WALLPAPER_PATH = "custom_wallpaper_path"
        private const val KEY_APP_LOCK_ENABLED = "app_lock_enabled"
        private const val KEY_APP_LOCK_PIN_HASH = "app_lock_pin_hash"
        private const val KEY_APP_LOCK_TIMEOUT = "app_lock_timeout_ms"
        private const val KEY_BLOCK_SCREENSHOTS = "block_screenshots"
        private const val KEY_NOTES = "notes_24h"
        private const val KEY_STORIES = "stories_24h"
        private const val KEY_COMMUNITY_MEMBER = "community_is_member"
        private const val KEY_COMMUNITY_ALIAS = "community_alias"
        private const val KEY_COMMUNITY_MUTED = "community_muted"
        private const val KEY_COMMUNITY_ADMIN = "community_is_admin"
        private const val KEY_COMMUNITY_MODS = "community_moderators"
        private const val KEY_COMMUNITY_MUTED_USERS = "community_muted_users"
        private const val KEY_COMMUNITY_BANNED_USERS = "community_banned_users"
        private const val KEY_COMMUNITY_SLOW_MODE = "community_slow_mode_sec"
        private const val KEY_COMMUNITY_RETENTION_H = "community_retention_h"
        private const val KEY_COMMUNITY_MSGS = "community_global_msgs"
        private const val KEY_DISCOVER_USERS = "public_discover_users"
        private const val KEY_LAST_UPDATE_CHECK_MS = "last_update_check_at_ms"
        private const val KEY_LAST_BACKUP_AT_MS = "last_backup_at_ms"
        private const val KEY_LAST_BACKUP_SIZE_BYTES = "last_backup_size_bytes"
        private const val KEY_AUTO_BACKUP_FREQ = "auto_backup_frequency"
        private const val KEY_BACKUP_WIFI_ONLY = "backup_wifi_only"
        private const val KEY_DRIVE_BACKUP_CONNECTED = "drive_backup_connected"
        private const val KEY_DRIVE_ACCOUNT_EMAIL = "drive_account_email"
        private const val KEY_BACKUP_PROMPT_SHOWN = "backup_prompt_shown"
        private const val KEY_OFFLINE_MODE_ENABLED = "offline_mode_enabled"
        private const val KEY_STICKY_BG_ENABLED = "sticky_background_enabled"
        private const val KEY_FCM_TOKEN = "fcm_token"
        private const val KEY_ACCOUNT_CREATED_AT = "account_created_at_ms"
        private const val KEY_STAFF_ROSTER = "rbac_staff_roster_json"
        private const val KEY_VERIFIED_GRANTS = "paid_verified_grants_json"
        private const val KEY_MY_ENFORCEMENT = "rbac_my_enforcement_json"
        private const val KEY_ALL_ENFORCEMENTS = "rbac_all_enforcements_json"
        private const val KEY_SEEN_WARNING_IDS = "rbac_seen_warning_ids"
        private const val KEY_MODERATION_REPORTS = "rbac_moderation_reports_json"
        private const val KEY_STRANGER_GENDER = "stranger_my_gender"
        private const val KEY_STRANGER_WANT = "stranger_want_gender"
        private const val KEY_STRANGER_INTERESTS = "stranger_interests"
        const val SAVED_MESSAGES_KEY = "saved_messages"
        const val OWNER_USER_ID = "0000000001"
        const val RESERVED_UID_MAX = 50L
        const val FIRST_REGULAR_UID = 51L
        const val OWNER_USERNAME = "alaminislam3829"
        private const val OWNER_EMAIL = "alaminislam3829@gmail.com"

        /**
         * Canonical WhatsApp / Messenger chat order:
         * 1. Pinned chats stay at top
         * 2. Strictly `lastMessageTime` descending (0L / inactive chats stay at bottom;
         *    online status / lastSeen / profile updates NEVER reorder chats)
         * 3. Deterministic tie-breaker (`userId` then canonical conversation key)
         */
        val CHAT_LIST_COMPARATOR: Comparator<Peer> =
            compareByDescending<Peer> { it.isPinned }
                .thenByDescending { it.lastMessageTime }
                .thenBy { it.userId.ifBlank { it.canonicalConversationKey() } }
                .thenBy { it.canonicalConversationKey() }

        private val sharedNotesFlow = MutableStateFlow<List<NoteEntry>>(emptyList())
        private val sharedStoriesFlow = MutableStateFlow<List<StoryEntry>>(emptyList())
        private val sharedCommunityMemberFlow = MutableStateFlow(false)
        private val sharedCommunityMsgsFlow = MutableStateFlow<List<CommunityMessage>>(emptyList())
        private val sharedDiscoverUsersFlow = MutableStateFlow<List<DiscoverUser>>(emptyList())
        private val sharedStaffRosterFlow = MutableStateFlow<Map<String, StaffRole>>(emptyMap())
        private val sharedVerifiedGrantsFlow = MutableStateFlow<Map<String, VerifiedGrant>>(emptyMap())
        private val sharedMyEnforcementFlow = MutableStateFlow<AccountEnforcement?>(null)
        private val sharedWarningsFlow = MutableStateFlow<List<AccountEnforcement>>(emptyList())
        private val sharedAllEnforcementsFlow = MutableStateFlow<List<AccountEnforcement>>(emptyList())
        private val sharedReportsFlow = MutableStateFlow<List<ModerationReport>>(emptyList())

        fun getInstance(context: Context): AppStore {
            return instance ?: synchronized(this) {
                instance ?: AppStore(context.applicationContext).also { instance = it }
            }
        }

        fun formatSequentialUid(idNum: Long): String {
            return idNum.coerceAtLeast(1L).toString().padStart(10, '0')
        }

        fun isValidSequentialUid(raw: String): Boolean {
            val s = raw.trim()
            if (s.length != 10 || !s.all { it.isDigit() }) return false
            val num = s.toLongOrNull() ?: return false
            return s == OWNER_USER_ID || num >= FIRST_REGULAR_UID
        }

        fun preferSequentialUid(
            current: String,
            incoming: String,
            incomingTimestamp: Long = 0L,
            baseTimestamp: Long = 0L
        ): String {
            val cur = current.trim()
            val inc = incoming.trim()
            if (inc == OWNER_USER_ID || cur == OWNER_USER_ID) return OWNER_USER_ID
            if (isValidSequentialUid(inc)) {
                return if (isValidSequentialUid(cur) && incomingTimestamp in 1 until baseTimestamp) {
                    cur
                } else inc
            }
            if (isValidSequentialUid(cur)) return cur
            return inc.ifBlank { cur }
        }

        fun normalizeUidQuery(raw: String): String {
            val s = raw.trim()
            if (s.isEmpty() || !s.all { it.isDigit() }) return ""
            val num = s.toLongOrNull() ?: return ""
            return if (num >= 1L) formatSequentialUid(num) else ""
        }

        fun deriveShortUserId(@Suppress("UNUSED_PARAMETER") deviceId: String): String {
            return "0000000000"
        }

        fun hashHandle(normalized: String): String {
            return CryptoManager.sha256(normalized.trim().lowercase().removePrefix("@").toByteArray(Charsets.UTF_8))
                .take(8).joinToString("") { "%02x".format(it) }
        }
    }
}
