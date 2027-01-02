package com.airhybrid.app.core

import android.content.Context
import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import java.util.UUID
import kotlin.coroutines.resume

/**
 * Firestore-backed Unified Community Hub repository (Discord Servers, Telegram Broadcast Channels,
 * and WhatsApp/Messenger/Instagram Group Chats).
 *
 * Firestore paths:
 * - `communities/{communityId}`
 * - `communities/{communityId}/channels/{channelId}`
 * - `communities/{communityId}/channels/{channelId}/messages/{messageId}`
 *
 * Includes instant local cache (`SharedPreferences`) + Firestore offline persistence + idempotent
 * seeding of `AM Air Global Rooms` (pinned), `Bangla Adda`, `Tech & AI`, `Gaming Zone`, and `Study & Help`.
 */
object CommunityHubRepository {

    private const val TAG = "CommunityHubRepo"
    private const val PREFS_NAME = "am_community_hub_cache"
    private const val KEY_HUBS_JSON = "cached_hubs_v1"
    const val COL_COMMUNITIES = "communities"
    const val SUBCOL_CHANNELS = "channels"
    const val SUBCOL_MESSAGES = "messages"
    const val SUBCOL_VOICE_PARTICIPANTS = "voice_participants"
    const val SUBCOL_VOICE_SIGNALS = "voice_signals"

    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _communities = MutableStateFlow<List<CommunityHubItem>>(buildDefaultSeedHubs())
    val communitiesFlow: StateFlow<List<CommunityHubItem>> = _communities.asStateFlow()

    private val _channels = MutableStateFlow<List<CommunityChannel>>(emptyList())
    val channelsFlow: StateFlow<List<CommunityChannel>> = _channels.asStateFlow()

    private val _messages = MutableStateFlow<List<ChannelPost>>(emptyList())
    val messagesFlow: StateFlow<List<ChannelPost>> = _messages.asStateFlow()

    private val _voiceParticipantsByChannel = MutableStateFlow<Map<String, List<VoiceRoomParticipant>>>(emptyMap())
    val voiceParticipantsByChannelFlow: StateFlow<Map<String, List<VoiceRoomParticipant>>> = _voiceParticipantsByChannel.asStateFlow()

    private val _activeVoiceServers = MutableStateFlow<Set<String>>(emptySet())
    val activeVoiceServersFlow: StateFlow<Set<String>> = _activeVoiceServers.asStateFlow()

    private var communitiesReg: ListenerRegistration? = null
    private var channelsReg: ListenerRegistration? = null
    private var messagesReg: ListenerRegistration? = null
    private val voiceParticipantRegs = mutableMapOf<String, ListenerRegistration>()

    @Volatile
    private var seedAttempted = false

    fun loadCachedSync(context: Context, store: AppStore) {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_HUBS_JSON, null)
        if (!raw.isNullOrBlank()) {
            val list = runCatching {
                val arr = JSONArray(raw)
                buildList {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { CommunityHubItem.fromJson(it)?.let(::add) }
                    }
                }
            }.getOrNull().orEmpty()
            if (list.isNotEmpty()) {
                _communities.value = sortAndFilterVisible(list, store)
                return
            }
        }
        _communities.value = sortAndFilterVisible(buildDefaultSeedHubs(), store)
    }

    fun startHubListSync(context: Context, store: AppStore) {
        loadCachedSync(context, store)
        if (!store.isSignedIn || !FirebaseSyncManager.initIfConfigured(context)) return

        repoScope.launch {
            FirebaseSyncManager.ensureFirebaseSession(context)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch

            if (!seedAttempted) {
                seedAttempted = true
                ensureDefaultCommunitiesSeeded(db)
            }

            communitiesReg?.remove()
            communitiesReg = runCatching {
                db.collection(COL_COMMUNITIES)
                    .limit(120)
                    .addSnapshotListener { snap, err ->
                        if (err != null || snap == null) return@addSnapshotListener
                        val remote = snap.documents.mapNotNull { doc ->
                            doc.data?.let { CommunityHubItem.fromMap(it) }
                        }
                        if (remote.isNotEmpty()) {
                            val merged = mergeWithDefaults(remote)
                            cacheHubs(context, merged)
                            _communities.value = sortAndFilterVisible(merged, store)
                        }
                    }
            }.getOrNull()
        }
    }

    fun stopHubListSync() {
        runCatching { communitiesReg?.remove() }
        communitiesReg = null
    }

    fun listenCommunityChannels(context: Context, communityId: String) {
        channelsReg?.remove()
        _channels.value = defaultChannelsForSeed(communityId)
        if (!FirebaseSyncManager.initIfConfigured(context)) return

        repoScope.launch {
            FirebaseSyncManager.ensureFirebaseSession(context)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch
            channelsReg = runCatching {
                db.collection(COL_COMMUNITIES)
                    .document(communityId)
                    .collection(SUBCOL_CHANNELS)
                    .orderBy("order", Query.Direction.ASCENDING)
                    .addSnapshotListener { snap, err ->
                        if (err != null || snap == null) return@addSnapshotListener
                        val list = snap.documents.mapNotNull { doc ->
                            doc.data?.let { CommunityChannel.fromMap(it) }
                        }
                        if (list.isNotEmpty()) {
                            val sorted = list.sortedWith(
                                compareBy({ it.category.ordinal }, { it.kind.ordinal }, { it.order }, { it.createdAtMs })
                            )
                            _channels.value = sorted
                            listenVoiceParticipantsForChannels(db, communityId, sorted.filter { it.kind == ChannelKind.VOICE })
                        }
                    }
            }.getOrNull()
        }
    }

    private fun listenVoiceParticipantsForChannels(
        db: FirebaseFirestore,
        communityId: String,
        voiceChannels: List<CommunityChannel>
    ) {
        val activeIds = voiceChannels.map { it.id }.toSet()
        voiceParticipantRegs.keys.filter { it !in activeIds }.forEach { gone ->
            runCatching { voiceParticipantRegs.remove(gone)?.remove() }
        }
        if (voiceChannels.isEmpty()) {
            _voiceParticipantsByChannel.value = emptyMap()
            return
        }
        voiceChannels.forEach { ch ->
            if (voiceParticipantRegs.containsKey(ch.id)) return@forEach
            val reg = runCatching {
                db.collection(COL_COMMUNITIES).document(communityId)
                    .collection(SUBCOL_CHANNELS).document(ch.id)
                    .collection(SUBCOL_VOICE_PARTICIPANTS)
                    .addSnapshotListener { snap, err ->
                        if (err != null || snap == null) return@addSnapshotListener
                        val parts = snap.documents.mapNotNull { it.data?.let(VoiceRoomParticipant::fromMap) }
                            .sortedBy { it.joinedAtMs }
                        val nextMap = _voiceParticipantsByChannel.value.toMutableMap()
                        nextMap[ch.id] = parts
                        _voiceParticipantsByChannel.value = nextMap
                        val servers = _activeVoiceServers.value.toMutableSet()
                        if (nextMap.values.any { it.isNotEmpty() }) servers.add(communityId) else servers.remove(communityId)
                        _activeVoiceServers.value = servers
                    }
            }.getOrNull()
            if (reg != null) voiceParticipantRegs[ch.id] = reg
        }
    }

    fun stopChannelListenersOnly() {
        runCatching { channelsReg?.remove() }
        channelsReg = null
        voiceParticipantRegs.values.forEach { runCatching { it.remove() } }
        voiceParticipantRegs.clear()
        _voiceParticipantsByChannel.value = emptyMap()
    }

    fun listenChannelMessages(context: Context, communityId: String, channelId: String) {
        messagesReg?.remove()
        _messages.value = emptyList()
        if (!FirebaseSyncManager.initIfConfigured(context)) return

        repoScope.launch {
            FirebaseSyncManager.ensureFirebaseSession(context)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch
            messagesReg = runCatching {
                db.collection(COL_COMMUNITIES)
                    .document(communityId)
                    .collection(SUBCOL_CHANNELS)
                    .document(channelId)
                    .collection(SUBCOL_MESSAGES)
                    .orderBy("timestampMs", Query.Direction.ASCENDING)
                    .limitToLast(150)
                    .addSnapshotListener { snap, err ->
                        if (err != null || snap == null) return@addSnapshotListener
                        val list = snap.documents.mapNotNull { doc ->
                            doc.data?.let { ChannelPost.fromMap(it) }
                        }
                        _messages.value = list
                    }
            }.getOrNull()
        }
    }

    fun stopRoomListeners() {
        stopChannelListenersOnly()
        runCatching { messagesReg?.remove() }
        messagesReg = null
    }

    suspend fun createCommunityHub(
        context: Context,
        store: AppStore,
        name: String,
        description: String,
        iconEmoji: String,
        type: CommunityHubType,
        isPrivate: Boolean,
        invitedUsernames: List<String>
    ): CommunityHubItem? {
        if (!FirebaseSyncManager.initIfConfigured(context)) return null
        FirebaseSyncManager.ensureFirebaseSession(context)
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return null

        val prefix = when (type) {
            CommunityHubType.SERVER -> "srv"
            CommunityHubType.CHANNEL -> "chn"
            CommunityHubType.GROUP -> "grp"
        }
        val id = "${prefix}_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val myU = CommunityHubItem.cleanHandle(store.username)
        val members = (listOf(myU) + invitedUsernames.map(CommunityHubItem::cleanHandle))
            .filter { it.isNotEmpty() }
            .distinct()
        val inviteCode = UUID.randomUUID().toString().replace("-", "").take(8).uppercase()
        val now = System.currentTimeMillis()

        val hub = CommunityHubItem(
            id = id,
            name = name.trim(),
            description = description.trim(),
            iconEmoji = iconEmoji.ifBlank {
                when (type) {
                    CommunityHubType.SERVER -> "🏰"
                    CommunityHubType.CHANNEL -> "📣"
                    CommunityHubType.GROUP -> "👥"
                }
            },
            type = type,
            ownerUsername = myU,
            ownerUserId = store.userId,
            admins = listOf(myU),
            moderators = emptyList(),
            members = members,
            verified = store.badgeRoleFor(store.userId, store.username, store.deviceId) != StaffRole.USER,
            pinned = false,
            isPrivate = isPrivate,
            inviteCode = inviteCode,
            subscriberCount = members.size,
            createdAtMs = now,
            lastActivityMs = now,
            lastMessagePreview = "Created by @$myU"
        )

        val defaultChannels = when (type) {
            CommunityHubType.SERVER -> listOf(
                CommunityChannel("welcome", id, "welcome", ChannelKind.TEXT, ChannelCategory.WELCOME, "✨", order = 0, createdAtMs = now),
                CommunityChannel("rules", id, "rules", ChannelKind.ANNOUNCEMENT, ChannelCategory.WELCOME, "📜", order = 1, createdAtMs = now),
                CommunityChannel("announcements", id, "announcements", ChannelKind.ANNOUNCEMENT, ChannelCategory.ENTRANCE, "📢", order = 2, createdAtMs = now),
                CommunityChannel("general", id, "general", ChannelKind.TEXT, ChannelCategory.CHAT, "", order = 3, createdAtMs = now),
                CommunityChannel("help", id, "help", ChannelKind.TEXT, ChannelCategory.CHAT, "❓", order = 4, createdAtMs = now),
                CommunityChannel("general_voice", id, "General Voice", ChannelKind.VOICE, ChannelCategory.VOICE, "🔊", order = 5, createdAtMs = now),
                CommunityChannel("hangout_room", id, "Hangout Room", ChannelKind.VOICE, ChannelCategory.VOICE, "🎧", order = 6, createdAtMs = now)
            )
            CommunityHubType.CHANNEL -> listOf(
                CommunityChannel("broadcast", id, "broadcast", ChannelKind.ANNOUNCEMENT, ChannelCategory.ENTRANCE, "📣", order = 0, createdAtMs = now)
            )
            CommunityHubType.GROUP -> listOf(
                CommunityChannel("general", id, "general", ChannelKind.TEXT, ChannelCategory.CHAT, "", order = 0, createdAtMs = now),
                CommunityChannel("voice_call", id, "Group Voice Room", ChannelKind.VOICE, ChannelCategory.VOICE, "🔊", order = 1, createdAtMs = now)
            )
        }

        return runCatching {
            val hubRef = db.collection(COL_COMMUNITIES).document(id)
            hubRef.set(hub.toMap()).awaitTask()
            defaultChannels.forEach { ch ->
                hubRef.collection(SUBCOL_CHANNELS).document(ch.id).set(ch.toMap()).awaitTask()
            }
            val welcome = ChannelPost(
                communityId = id,
                channelId = defaultChannels.first().id,
                senderUsername = myU,
                senderUserId = store.userId,
                senderName = store.displayName,
                senderDeviceId = store.deviceId,
                text = when (type) {
                    CommunityHubType.SERVER -> "Welcome to ${hub.name}! Use Invite Code $inviteCode to invite friends."
                    CommunityHubType.CHANNEL -> "Welcome to ${hub.name} broadcast channel! Admins can post; members can react."
                    CommunityHubType.GROUP -> "Created group \"${hub.name}\"."
                },
                timestampMs = now
            )
            hubRef.collection(SUBCOL_CHANNELS)
                .document(defaultChannels.first().id)
                .collection(SUBCOL_MESSAGES)
                .document(welcome.id)
                .set(welcome.toMap())
                .awaitTask()
            hub
        }.onFailure { e ->
            Log.w(TAG, "createCommunityHub failed: ${e.message}")
        }.getOrNull()
    }

    suspend fun joinByInviteCode(context: Context, store: AppStore, rawCode: String): CommunityHubItem? {
        val code = rawCode.trim().uppercase()
        if (code.isEmpty() || !FirebaseSyncManager.initIfConfigured(context)) return null
        FirebaseSyncManager.ensureFirebaseSession(context)
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return null
        val snap = db.collection(COL_COMMUNITIES)
            .whereEqualTo("inviteCode", code)
            .limit(1)
            .get()
            .awaitTask() ?: return null
        val doc = snap.documents.firstOrNull() ?: return null
        val hub = doc.data?.let { CommunityHubItem.fromMap(it) } ?: return null
        if (hub.isBanned(store.username, store.userId, store)) return null
        val myU = CommunityHubItem.cleanHandle(store.username)
        val already = hub.members.any { it.equals(myU, true) }
        if (!already) {
            doc.reference.update(
                mapOf(
                    "members" to FieldValue.arrayUnion(myU),
                    "subscriberCount" to (hub.members.size + 1)
                )
            ).awaitTask()
        }
        return hub
    }

    suspend fun ensureMemberJoined(context: Context, store: AppStore, hub: CommunityHubItem) {
        val myU = CommunityHubItem.cleanHandle(store.username)
        if (myU.isEmpty() || hub.isMember(myU) || hub.isBanned(myU, store.userId, store)) return
        if (!FirebaseSyncManager.initIfConfigured(context)) return
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return
        runCatching {
            db.collection(COL_COMMUNITIES).document(hub.id)
                .update(
                    mapOf(
                        "members" to FieldValue.arrayUnion(myU),
                        "subscriberCount" to (hub.members.size + 1).coerceAtLeast(hub.subscriberCount)
                    )
                )
        }
    }

    suspend fun sendPost(context: Context, post: ChannelPost): Boolean {
        if (!FirebaseSyncManager.initIfConfigured(context)) return false
        FirebaseSyncManager.ensureFirebaseSession(context)
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return false
        return runCatching {
            val hubRef = db.collection(COL_COMMUNITIES).document(post.communityId)
            hubRef.collection(SUBCOL_CHANNELS)
                .document(post.channelId)
                .collection(SUBCOL_MESSAGES)
                .document(post.id)
                .set(post.toMap())
                .awaitTask() ?: return@runCatching false
            val preview = when {
                post.mediaType == "VOICE" -> "🎤 Voice note"
                post.mediaType == "IMAGE" -> "📷 Photo"
                else -> post.text.take(60)
            }
            hubRef.update(
                mapOf(
                    "lastActivityMs" to post.timestampMs,
                    "lastMessagePreview" to "${post.senderName.ifBlank { post.senderUsername }}: $preview"
                )
            )
            true
        }.getOrDefault(false)
    }

    fun toggleReaction(context: Context, post: ChannelPost, emoji: String, username: String) {
        val cleanU = CommunityHubItem.cleanHandle(username)
        if (cleanU.isEmpty() || !FirebaseSyncManager.initIfConfigured(context)) return
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return
        val next = post.reactions.toMutableMap()
        val voters = next[emoji]?.toMutableList() ?: mutableListOf()
        if (voters.contains(cleanU)) voters.remove(cleanU) else voters.add(cleanU)
        if (voters.isEmpty()) next.remove(emoji) else next[emoji] = voters
        db.collection(COL_COMMUNITIES)
            .document(post.communityId)
            .collection(SUBCOL_CHANNELS)
            .document(post.channelId)
            .collection(SUBCOL_MESSAGES)
            .document(post.id)
            .update("reactions", next)
    }

    fun pinOrUnpinPost(context: Context, post: ChannelPost, pinned: Boolean) {
        if (!FirebaseSyncManager.initIfConfigured(context)) return
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return
        db.collection(COL_COMMUNITIES)
            .document(post.communityId)
            .collection(SUBCOL_CHANNELS)
            .document(post.channelId)
            .collection(SUBCOL_MESSAGES)
            .document(post.id)
            .update("pinned", pinned)
    }

    fun deletePost(context: Context, post: ChannelPost) {
        if (!FirebaseSyncManager.initIfConfigured(context)) return
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return
        db.collection(COL_COMMUNITIES)
            .document(post.communityId)
            .collection(SUBCOL_CHANNELS)
            .document(post.channelId)
            .collection(SUBCOL_MESSAGES)
            .document(post.id)
            .update(
                mapOf(
                    "deleted" to true,
                    "text" to "This message was removed by Moderator",
                    "mediaType" to "",
                    "mediaBase64" to "",
                    "pinned" to false
                )
            )
    }

    fun setCommunityLocked(context: Context, communityId: String, locked: Boolean) {
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return
        db.collection(COL_COMMUNITIES).document(communityId).update("isLocked", locked)
    }

    fun setChannelLocked(context: Context, communityId: String, channelId: String, locked: Boolean) {
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return
        db.collection(COL_COMMUNITIES).document(communityId)
            .collection(SUBCOL_CHANNELS).document(channelId)
            .update("locked", locked)
    }

    fun updateHubDetails(
        context: Context,
        communityId: String,
        newName: String,
        newIconEmoji: String,
        newDescription: String
    ) {
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return
        val updates = hashMapOf<String, Any>(
            "name" to newName.trim().take(48),
            "description" to newDescription.trim().take(160)
        )
        if (newIconEmoji.trim().isNotEmpty()) {
            updates["iconEmoji"] = newIconEmoji.trim().take(8)
        }
        db.collection(COL_COMMUNITIES).document(communityId).update(updates)
    }

    fun deleteCommunityHub(context: Context, store: AppStore, communityId: String): Boolean {
        val hub = _communities.value.firstOrNull { it.id == communityId }
        if (hub != null && hub.roleFor(store.username, store.userId, store) != StaffRole.OWNER && !store.isOwner) {
            return false
        }
        if (communityId == CommunityHubItem.GLOBAL_SERVER_ID && !store.isOwner) return false

        val next = _communities.value.filterNot { it.id == communityId }
        _communities.value = next
        cacheHubs(context, next)

        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull()
        db?.collection(COL_COMMUNITIES)?.document(communityId)?.delete()
        return true
    }

    fun createCategory(context: Context, communityId: String, categoryTitle: String) {
        val clean = categoryTitle.trim().take(32)
        if (clean.isEmpty()) return
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return
        db.collection(COL_COMMUNITIES).document(communityId)
            .update("customCategories", FieldValue.arrayUnion(clean))
    }

    fun renameCategory(
        context: Context,
        communityId: String,
        cat: ChannelCategory,
        customTitle: String?,
        newTitle: String
    ) {
        val clean = newTitle.trim().take(32)
        if (clean.isEmpty()) return
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return
        val hubRef = db.collection(COL_COMMUNITIES).document(communityId)
        if (customTitle.isNullOrBlank()) {
            hubRef.update("categoryTitles.${cat.name}", clean)
        } else {
            hubRef.update("customCategories", FieldValue.arrayRemove(customTitle))
            hubRef.update("customCategories", FieldValue.arrayUnion(clean))
            _channels.value.filter { it.categoryTitle.equals(customTitle, true) }.forEach { ch ->
                hubRef.collection(SUBCOL_CHANNELS).document(ch.id).update("categoryTitle", clean)
            }
        }
    }

    fun deleteCategory(
        context: Context,
        communityId: String,
        customTitle: String
    ) {
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return
        val hubRef = db.collection(COL_COMMUNITIES).document(communityId)
        hubRef.update("customCategories", FieldValue.arrayRemove(customTitle))
        _channels.value.filter { it.categoryTitle.equals(customTitle, true) }.forEach { ch ->
            hubRef.collection(SUBCOL_CHANNELS).document(ch.id)
                .update(mapOf("categoryTitle" to "", "category" to ChannelCategory.CHAT.name))
        }
    }

    fun createChannel(
        context: Context,
        communityId: String,
        name: String,
        kind: ChannelKind,
        category: ChannelCategory? = null,
        categoryTitle: String = ""
    ) {
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return
        val clean = name.trim().lowercase().replace(Regex("[^a-z0-9_-]"), "_").take(24)
        val chId = "${clean.ifBlank { "room" }}_${System.currentTimeMillis() % 10000}"
        val resolvedCat = category ?: when (kind) {
            ChannelKind.ANNOUNCEMENT -> ChannelCategory.ENTRANCE
            ChannelKind.VOICE -> ChannelCategory.VOICE
            ChannelKind.TEXT -> ChannelCategory.CHAT
        }
        val ch = CommunityChannel(
            id = chId,
            communityId = communityId,
            name = name.trim(),
            kind = kind,
            category = resolvedCat,
            categoryTitle = categoryTitle.trim(),
            iconEmoji = when (kind) {
                ChannelKind.VOICE -> "🔊"
                ChannelKind.ANNOUNCEMENT -> "📢"
                ChannelKind.TEXT -> ""
            },
            order = 50
        )
        db.collection(COL_COMMUNITIES).document(communityId)
            .collection(SUBCOL_CHANNELS).document(ch.id)
            .set(ch.toMap())
    }

    fun renameChannel(context: Context, communityId: String, channelId: String, newName: String) {
        val clean = newName.trim().take(36)
        if (clean.isEmpty()) return
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return
        db.collection(COL_COMMUNITIES).document(communityId)
            .collection(SUBCOL_CHANNELS).document(channelId)
            .update("name", clean)
    }

    fun deleteChannel(context: Context, communityId: String, channelId: String) {
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return
        db.collection(COL_COMMUNITIES).document(communityId)
            .collection(SUBCOL_CHANNELS).document(channelId)
            .delete()
    }

    suspend fun joinByInviteOrDeepLink(
        context: Context,
        store: AppStore,
        rawInput: String
    ): Triple<CommunityHubItem, String, Boolean>? {
        val raw = rawInput.trim()
        if (raw.isEmpty() || !FirebaseSyncManager.initIfConfigured(context)) return null
        FirebaseSyncManager.ensureFirebaseSession(context)
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return null

        var targetHubId = ""
        var targetChId = ""
        var isVoiceLink = false
        var codeCandidate = raw

        if (raw.startsWith("amairsms://", ignoreCase = true)) {
            val uri = runCatching { android.net.Uri.parse(raw) }.getOrNull()
            val segs = uri?.pathSegments.orEmpty()
            // amairsms://join/{type}/{communityId}/{channelId?}
            if (segs.size >= 2) {
                val linkType = segs[0].lowercase()
                targetHubId = segs[1]
                if (segs.size >= 3) targetChId = segs[2]
                isVoiceLink = linkType == "voice"
            } else if (segs.size == 1) {
                codeCandidate = segs[0]
            }
        } else if (raw.contains("/")) {
            codeCandidate = raw.substringAfterLast("/")
        }

        val hubDoc = if (targetHubId.isNotEmpty()) {
            db.collection(COL_COMMUNITIES).document(targetHubId).get().awaitTask()
        } else {
            val byId = db.collection(COL_COMMUNITIES).document(codeCandidate).get().awaitTask()
            if (byId != null && byId.exists()) {
                byId
            } else {
                val snap = db.collection(COL_COMMUNITIES)
                    .whereEqualTo("inviteCode", codeCandidate.trim().uppercase())
                    .limit(1)
                    .get()
                    .awaitTask()
                snap?.documents?.firstOrNull()
            }
        } ?: return null

        val hub = hubDoc.data?.let { CommunityHubItem.fromMap(it) } ?: return null
        if (hub.isBanned(store.username, store.userId, store)) return null
        val myU = CommunityHubItem.cleanHandle(store.username)
        val already = hub.members.any { it.equals(myU, true) }
        if (!already && myU.isNotEmpty()) {
            hubDoc.reference.update(
                mapOf(
                    "members" to FieldValue.arrayUnion(myU),
                    "subscriberCount" to (hub.members.size + 1)
                )
            ).awaitTask()
        }
        return Triple(hub, targetChId, isVoiceLink)
    }

    fun addOrInviteMember(context: Context, communityId: String, rawHandle: String) {
        val handle = CommunityHubItem.cleanHandle(rawHandle)
        if (handle.isEmpty()) return
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return
        db.collection(COL_COMMUNITIES).document(communityId)
            .update(
                mapOf(
                    "members" to FieldValue.arrayUnion(handle),
                    "bannedMembers" to FieldValue.arrayRemove(handle)
                )
            )
    }

    fun kickMember(context: Context, communityId: String, rawHandle: String) {
        val handle = CommunityHubItem.cleanHandle(rawHandle)
        if (handle.isEmpty()) return
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return
        db.collection(COL_COMMUNITIES).document(communityId)
            .update(
                mapOf(
                    "members" to FieldValue.arrayRemove(handle),
                    "admins" to FieldValue.arrayRemove(handle),
                    "moderators" to FieldValue.arrayRemove(handle)
                )
            )
    }

    fun banOrUnbanMember(context: Context, communityId: String, rawHandle: String, ban: Boolean) {
        val handle = CommunityHubItem.cleanHandle(rawHandle)
        if (handle.isEmpty()) return
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return
        val updates = if (ban) {
            mapOf(
                "bannedMembers" to FieldValue.arrayUnion(handle),
                "members" to FieldValue.arrayRemove(handle),
                "admins" to FieldValue.arrayRemove(handle),
                "moderators" to FieldValue.arrayRemove(handle)
            )
        } else {
            mapOf("bannedMembers" to FieldValue.arrayRemove(handle))
        }
        db.collection(COL_COMMUNITIES).document(communityId).update(updates)
    }

    fun muteOrUnmuteMember(context: Context, communityId: String, rawHandle: String, mute: Boolean) {
        val handle = CommunityHubItem.cleanHandle(rawHandle)
        if (handle.isEmpty()) return
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return
        db.collection(COL_COMMUNITIES).document(communityId)
            .update("mutedMembers", if (mute) FieldValue.arrayUnion(handle) else FieldValue.arrayRemove(handle))
    }

    fun setMemberRole(context: Context, communityId: String, rawHandle: String, role: StaffRole) {
        val handle = CommunityHubItem.cleanHandle(rawHandle)
        if (handle.isEmpty()) return
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return
        val updates = when (role) {
            StaffRole.ADMIN -> mapOf(
                "admins" to FieldValue.arrayUnion(handle),
                "moderators" to FieldValue.arrayRemove(handle)
            )
            StaffRole.MODERATOR -> mapOf(
                "moderators" to FieldValue.arrayUnion(handle),
                "admins" to FieldValue.arrayRemove(handle)
            )
            else -> mapOf(
                "admins" to FieldValue.arrayRemove(handle),
                "moderators" to FieldValue.arrayRemove(handle)
            )
        }
        db.collection(COL_COMMUNITIES).document(communityId).update(updates)
    }

    fun setHubVerifiedByGlobalOwner(context: Context, store: AppStore, communityId: String, verified: Boolean) {
        if (!store.isOwner) return
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return
        db.collection(COL_COMMUNITIES).document(communityId).update("verified", verified)
    }

    fun forceMuteVoiceParticipant(
        context: Context,
        communityId: String,
        channelId: String,
        targetUsername: String,
        forceMute: Boolean
    ) {
        val handle = CommunityHubItem.cleanHandle(targetUsername)
        if (handle.isEmpty()) return
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return
        db.collection(COL_COMMUNITIES).document(communityId)
            .collection(SUBCOL_CHANNELS).document(channelId)
            .collection(SUBCOL_VOICE_PARTICIPANTS).document(handle)
            .update("forceMuted", forceMute)
    }

    private suspend fun ensureDefaultCommunitiesSeeded(db: FirebaseFirestore) {
        buildDefaultSeedHubs().forEach { hub ->
            runCatching {
                val docRef = db.collection(COL_COMMUNITIES).document(hub.id)
                val snap = docRef.get().awaitTask() ?: return@runCatching
                if (!snap.exists()) {
                    docRef.set(hub.toMap(), SetOptions.merge()).awaitTask()
                }
                // Idempotently ensure new Discord-style categories & channels exist without overwriting messages
                val existingChSnap = docRef.collection(SUBCOL_CHANNELS).get().awaitTask()
                val existingChIds = existingChSnap?.documents?.map { it.id }?.toSet().orEmpty()
                defaultChannelsForSeed(hub.id).forEach { ch ->
                    if (ch.id !in existingChIds) {
                        docRef.collection(SUBCOL_CHANNELS).document(ch.id)
                            .set(ch.toMap(), SetOptions.merge())
                            .awaitTask()
                    }
                }
            }.onFailure { e ->
                Log.w(TAG, "Seed check skipped for ${hub.id}: ${e.message}")
            }
        }
    }

    private suspend fun <T> Task<T>.awaitTask(): T? = withTimeoutOrNull(8000L) {
        suspendCancellableCoroutine { cont ->
            addOnSuccessListener { res ->
                if (cont.isActive) cont.resume(res)
            }
            addOnFailureListener {
                if (cont.isActive) cont.resume(null)
            }
            addOnCanceledListener {
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    private fun mergeWithDefaults(remote: List<CommunityHubItem>): List<CommunityHubItem> {
        val byId = linkedMapOf<String, CommunityHubItem>()
        remote.forEach { byId[it.id] = it }
        buildDefaultSeedHubs().forEach { seed ->
            if (!byId.containsKey(seed.id)) byId[seed.id] = seed
        }
        return byId.values.toList()
    }

    private fun sortAndFilterVisible(items: List<CommunityHubItem>, store: AppStore): List<CommunityHubItem> {
        val myU = CommunityHubItem.cleanHandle(store.username)
        return items
            .filter { hub ->
                !hub.isPrivate || hub.isMember(myU) || store.isOwner
            }
            .sortedWith(
                compareByDescending<CommunityHubItem> { it.pinned || it.id == CommunityHubItem.GLOBAL_SERVER_ID }
                    .thenByDescending { it.verified }
                    .thenByDescending { it.lastActivityMs }
            )
    }

    private fun cacheHubs(context: Context, list: List<CommunityHubItem>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_HUBS_JSON, arr.toString())
            .apply()
    }

    private fun buildDefaultSeedHubs(): List<CommunityHubItem> {
        val now = 1_798_000_000_000L
        return listOf(
            CommunityHubItem(
                id = CommunityHubItem.GLOBAL_SERVER_ID,
                name = "AM Air Global Rooms",
                description = "Official Discord-style Server • Announcements, General Chat, Help & Live Voice Stage",
                iconEmoji = "🌐",
                type = CommunityHubType.SERVER,
                ownerUsername = AppStore.OWNER_USERNAME,
                ownerUserId = AppStore.OWNER_USER_ID,
                admins = listOf(AppStore.OWNER_USERNAME),
                verified = true,
                pinned = true,
                inviteCode = "AMGLOBAL",
                subscriberCount = 128,
                createdAtMs = now,
                lastActivityMs = now,
                lastMessagePreview = "Announcements, General Text & Live Voice Rooms"
            ),
            CommunityHubItem(
                id = "room_bangla_adda",
                name = "Bangla Adda",
                description = "বাংলাদেশের বন্ধুদের আড্ডা, টেক্সট চ্যানেল ও ভয়েস রুম",
                iconEmoji = "🇧🇩",
                type = CommunityHubType.SERVER,
                ownerUsername = AppStore.OWNER_USERNAME,
                ownerUserId = AppStore.OWNER_USER_ID,
                admins = listOf(AppStore.OWNER_USERNAME),
                verified = true,
                inviteCode = "BANGLA01",
                subscriberCount = 86,
                createdAtMs = now - 1000L,
                lastActivityMs = now - 1000L,
                lastMessagePreview = "#general • Welcome to Bangla Adda!"
            ),
            CommunityHubItem(
                id = "channel_tech_ai",
                name = "Tech & AI",
                description = "Official Broadcast Channel • App updates, AI news & tech tips",
                iconEmoji = "🤖",
                type = CommunityHubType.CHANNEL,
                ownerUsername = AppStore.OWNER_USERNAME,
                ownerUserId = AppStore.OWNER_USER_ID,
                admins = listOf(AppStore.OWNER_USERNAME),
                verified = true,
                inviteCode = "TECHAI99",
                subscriberCount = 112,
                createdAtMs = now - 2000L,
                lastActivityMs = now - 2000L,
                lastMessagePreview = "📢 Latest AI & AM Air sms release updates"
            ),
            CommunityHubItem(
                id = "room_gaming_zone",
                name = "Gaming Zone",
                description = "Squad voice chat, tournaments & game discussions",
                iconEmoji = "🎮",
                type = CommunityHubType.SERVER,
                ownerUsername = AppStore.OWNER_USERNAME,
                ownerUserId = AppStore.OWNER_USER_ID,
                admins = listOf(AppStore.OWNER_USERNAME),
                verified = true,
                inviteCode = "GAMING77",
                subscriberCount = 64,
                createdAtMs = now - 3000L,
                lastActivityMs = now - 3000L,
                lastMessagePreview = "🔊 Squad Voice Room ready!"
            ),
            CommunityHubItem(
                id = "group_study_help",
                name = "Study & Help",
                description = "Open study group, coding Q&A & community support",
                iconEmoji = "📚",
                type = CommunityHubType.GROUP,
                ownerUsername = AppStore.OWNER_USERNAME,
                ownerUserId = AppStore.OWNER_USER_ID,
                admins = listOf(AppStore.OWNER_USERNAME),
                verified = true,
                inviteCode = "STUDY101",
                subscriberCount = 74,
                createdAtMs = now - 4000L,
                lastActivityMs = now - 4000L,
                lastMessagePreview = "Ask any study or app question here!"
            )
        )
    }

    fun defaultChannelsForSeed(communityId: String): List<CommunityChannel> = when (communityId) {
        "channel_tech_ai" -> listOf(
            CommunityChannel("broadcast", communityId, "announcements", ChannelKind.ANNOUNCEMENT, ChannelCategory.ENTRANCE, "📣", order = 0)
        )
        "group_study_help" -> listOf(
            CommunityChannel("general", communityId, "general", ChannelKind.TEXT, ChannelCategory.CHAT, "", order = 0),
            CommunityChannel("study_voice", communityId, "Study Voice", ChannelKind.VOICE, ChannelCategory.VOICE, "🔊", order = 1)
        )
        else -> listOf(
            CommunityChannel("welcome", communityId, "welcome", ChannelKind.TEXT, ChannelCategory.WELCOME, "✨", order = 0),
            CommunityChannel("about_us", communityId, "about-us", ChannelKind.ANNOUNCEMENT, ChannelCategory.WELCOME, "🌐", order = 1),
            CommunityChannel("rules", communityId, "rules", ChannelKind.ANNOUNCEMENT, ChannelCategory.WELCOME, "📜", order = 2),
            CommunityChannel("announcements", communityId, "announcements", ChannelKind.ANNOUNCEMENT, ChannelCategory.ENTRANCE, "📢", order = 3),
            CommunityChannel("updates_log", communityId, "updates-log", ChannelKind.ANNOUNCEMENT, ChannelCategory.ENTRANCE, "🚀", order = 4),
            CommunityChannel("media", communityId, "media", ChannelKind.TEXT, ChannelCategory.ENTRANCE, "🎬", order = 5),
            CommunityChannel("general", communityId, "general", ChannelKind.TEXT, ChannelCategory.CHAT, "", order = 6),
            CommunityChannel("help", communityId, "help", ChannelKind.TEXT, ChannelCategory.CHAT, "❓", order = 7),
            CommunityChannel("general_voice", communityId, "General Voice", ChannelKind.VOICE, ChannelCategory.VOICE, "🔊", order = 8),
            CommunityChannel("hangout_room", communityId, "Hangout Room", ChannelKind.VOICE, ChannelCategory.VOICE, "🎧", order = 9)
        )
    }
}
