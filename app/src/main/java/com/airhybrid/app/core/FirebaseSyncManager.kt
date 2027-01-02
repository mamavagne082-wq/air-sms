package com.airhybrid.app.core

import android.content.Context
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreSettings
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * Firebase Cloud Sync + Auth + FCM registration manager.
 *
 * Works alongside MQTT-over-WSS & offline mesh:
 * - Firestore `users/{username}` syncs public @username, Free Fire-style 10-digit sequential UID,
 *   display name, bio, publicKey & FCM token (STRICT PRIVACY: never stores Gmail or phone numbers).
 * - Firestore `system/counters` (`lastUserId`, initialized at 50) atomically allocates regular
 *   sequential IDs starting from `0000000051`, keeping `0000000001` locked for Owner and
 *   `0000000002`..`0000000050` strictly reserved.
 * - Firestore `app_config/staff_roster` mirrors Owner-signed Admin/Moderator roster.
 * - Firestore `mailboxes/{target}/packets` stores encrypted `HybridPacket` envelopes when
 *   recipients are in Doze or killed with sticky background notification OFF.
 */
object FirebaseSyncManager {

    private const val TAG = "FirebaseSync"
    private const val COL_USERS = "users"
    private const val COL_SYSTEM = "system"
    private const val DOC_COUNTERS = "counters"
    private const val FIELD_LAST_USER_ID = "lastUserId"
    private const val COL_CALLS = "calls"
    private const val COL_MAILBOXES = "mailboxes"
    private const val SUBCOL_PACKETS = "packets"
    private const val SUBCOL_FRIEND_REQUESTS = "friend_requests"
    private const val SUBCOL_FOLLOWERS = "followers"
    private const val SUBCOL_FOLLOWING = "following"
    private const val SUBCOL_FRIENDS = "friends"
    private const val SUBCOL_PRIVATE_NOTES = "private_notes"
    private const val SUBCOL_MESSAGE_REQUESTS = "message_requests"
    private const val SUBCOL_CALLER_CANDS = "callerCandidates"
    private const val SUBCOL_CALLEE_CANDS = "calleeCandidates"
    private const val COL_APP_CONFIG = "app_config"
    private const val DOC_STAFF_ROSTER = "staff_roster"
    private const val DOC_VERIFIED_GRANTS = "verified_grants"

    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val authMutex = Mutex()
    private val uidAllocMutex = Mutex()
    private val syncedCloudFriendKeys = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var initialized = false

    private var usersReg: ListenerRegistration? = null
    private var rosterReg: ListenerRegistration? = null
    private var verifiedReg: ListenerRegistration? = null
    private var mailboxUsernameReg: ListenerRegistration? = null
    private var mailboxUidReg: ListenerRegistration? = null
    private var friendRequestsReg: ListenerRegistration? = null
    private var followersReg: ListenerRegistration? = null
    private var followingReg: ListenerRegistration? = null
    private var friendsReg: ListenerRegistration? = null
    private var messageRequestsReg: ListenerRegistration? = null

    fun initIfConfigured(context: Context): Boolean {
        return runCatching {
            val app = FirebaseApp.getApps(context.applicationContext).firstOrNull()
                ?: FirebaseApp.initializeApp(context.applicationContext)
            if (app != null) {
                if (!initialized) {
                    runCatching {
                        val db = FirebaseFirestore.getInstance()
                        db.firestoreSettings = FirebaseFirestoreSettings.Builder()
                            .setPersistenceEnabled(true)
                            .build()
                    }
                    initialized = true
                }
                true
            } else {
                false
            }
        }.getOrDefault(false)
    }

    suspend fun ensureFirebaseSession(context: Context): Boolean {
        if (!initIfConfigured(context)) return false
        return authMutex.withLock {
            val auth = runCatching { FirebaseAuth.getInstance() }.getOrNull() ?: return@withLock false
            if (auth.currentUser != null) return@withLock true
            val ok = withTimeoutOrNull(4500L) {
                suspendCancellableCoroutine<Boolean> { cont ->
                    auth.signInAnonymously()
                        .addOnSuccessListener { if (cont.isActive) cont.resume(true) }
                        .addOnFailureListener { e ->
                            Log.w(TAG, "Firebase Auth skip/fail: ${e.message}")
                            if (cont.isActive) cont.resume(false)
                        }
                }
            }
            ok == true
        }
    }

    fun fetchAndRegisterFcmToken(context: Context, store: AppStore) {
        if (!store.isSignedIn || !initIfConfigured(context)) return
        syncScope.launch {
            ensureFirebaseSession(context)
            runCatching {
                FirebaseMessaging.getInstance().token
                    .addOnSuccessListener { token ->
                        if (!token.isNullOrBlank()) {
                            store.fcmToken = token
                            syncProfileToCloud(context, store)
                        }
                    }
            }
            subscribeUserTopics(context, store)
        }
    }

    fun subscribeUserTopics(context: Context, store: AppStore) {
        if (!store.isSignedIn || !initIfConfigured(context)) return
        val uname = normalizeKey(store.username)
        val fm = runCatching { FirebaseMessaging.getInstance() }.getOrNull() ?: return
        runCatching { fm.subscribeToTopic("amair_all") }
        if (uname.isNotEmpty()) {
            val safeTopic = "amair_u_${uname.replace(Regex("[^a-zA-Z0-9-_.~%]"), "_")}"
            runCatching { fm.subscribeToTopic(safeTopic) }
        }
    }

    /**
     * Ensures the signed-in account holds a permanent Free Fire-style 10-digit sequential UID:
     * - Owner (`@alaminislam3829`) is permanently locked to `0000000001`.
     * - Regular users receive an atomic sequential ID starting at `0000000051` via
     *   Firestore `runTransaction` on `system/counters.lastUserId` (keeping 2..50 reserved).
     * - Existing valid sequential IDs in `users/{uname}` are preserved across devices.
     */
    suspend fun ensureSequentialUserIdAllocated(context: Context, store: AppStore): String {
        if (!store.isSignedIn || !initIfConfigured(context)) return store.userId
        val uname = normalizeKey(store.username)
        if (uname.isEmpty()) return store.userId

        return uidAllocMutex.withLock {
            ensureFirebaseSession(context)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@withLock store.userId
            val userRef = db.collection(COL_USERS).document(uname)
            val counterRef = db.collection(COL_SYSTEM).document(DOC_COUNTERS)

            if (store.isOwner) {
                // Ensure reserved counter floor (>= 50) exists without resetting higher counts.
                withTimeoutOrNull(5000L) {
                    suspendCancellableCoroutine<Unit> { cont ->
                        db.runTransaction { tx ->
                            val counterSnap = tx.get(counterRef)
                            val cur = counterSnap.getLong(FIELD_LAST_USER_ID)
                            if (cur == null || cur < AppStore.RESERVED_UID_MAX) {
                                tx.set(
                                    counterRef,
                                    hashMapOf<String, Any>(
                                        FIELD_LAST_USER_ID to AppStore.RESERVED_UID_MAX,
                                        "reservedUntil" to AppStore.RESERVED_UID_MAX,
                                        "ownerUserId" to AppStore.OWNER_USER_ID,
                                        "updatedAt" to System.currentTimeMillis()
                                    ),
                                    SetOptions.merge()
                                )
                            }
                            tx.set(
                                userRef,
                                hashMapOf<String, Any>(
                                    "username" to uname,
                                    "userId" to AppStore.OWNER_USER_ID,
                                    "displayId" to AppStore.OWNER_USER_ID,
                                    "displayIdNum" to 1L
                                ),
                                SetOptions.merge()
                            )
                            Unit
                        }.addOnCompleteListener { if (cont.isActive) cont.resume(Unit) }
                    }
                }
                return@withLock AppStore.OWNER_USER_ID
            }

            // First inspect user's Firestore doc so migrated or returning users adopt cloud UID immediately.
            val existingDoc = withTimeoutOrNull(4500L) {
                suspendCancellableCoroutine<com.google.firebase.firestore.DocumentSnapshot?> { cont ->
                    userRef.get()
                        .addOnSuccessListener { d -> if (cont.isActive) cont.resume(d) }
                        .addOnFailureListener { if (cont.isActive) cont.resume(null) }
                }
            }
            val cloudUid = existingDoc?.getString("displayId").orEmpty()
                .ifBlank { existingDoc?.getString("userId").orEmpty() }
                .trim()
            if (AppStore.isValidSequentialUid(cloudUid) && cloudUid != AppStore.OWNER_USER_ID) {
                store.updateAssignedUserId(cloudUid)
                return@withLock cloudUid
            }

            // Allocate next atomic sequential ID >= 51 via Firestore transaction.
            val allocated = withTimeoutOrNull(6500L) {
                suspendCancellableCoroutine<String?> { cont ->
                    db.runTransaction { tx ->
                        val userSnap = tx.get(userRef)
                        val counterSnap = tx.get(counterRef)
                        val insideCloud = userSnap.getString("displayId").orEmpty()
                            .ifBlank { userSnap.getString("userId").orEmpty() }
                            .trim()
                        if (AppStore.isValidSequentialUid(insideCloud) && insideCloud != AppStore.OWNER_USER_ID) {
                            return@runTransaction insideCloud
                        }
                        val currentLast = (counterSnap.getLong(FIELD_LAST_USER_ID) ?: AppStore.RESERVED_UID_MAX)
                            .coerceAtLeast(AppStore.RESERVED_UID_MAX)
                        val nextIdNum = currentLast + 1L
                        val paddedUid = AppStore.formatSequentialUid(nextIdNum)
                        tx.set(
                            counterRef,
                            hashMapOf<String, Any>(
                                FIELD_LAST_USER_ID to nextIdNum,
                                "reservedUntil" to AppStore.RESERVED_UID_MAX,
                                "updatedAt" to System.currentTimeMillis()
                            ),
                            SetOptions.merge()
                        )
                        tx.set(
                            userRef,
                            hashMapOf<String, Any>(
                                "username" to uname,
                                "userId" to paddedUid,
                                "displayId" to paddedUid,
                                "displayIdNum" to nextIdNum,
                                "deviceId" to store.deviceId,
                                "displayName" to store.displayName,
                                "bio" to store.aboutStatus.take(120),
                                "publicKey" to store.publicKeyBase64,
                                "role" to store.myStaffRole().name,
                                "requestPrivacy" to store.requestPrivacy.code,
                                "lastSeen" to System.currentTimeMillis(),
                                "createdAt" to (userSnap.getLong("createdAt") ?: store.accountCreatedAtMs)
                            ),
                            SetOptions.merge()
                        )
                        paddedUid
                    }.addOnSuccessListener { assigned ->
                        if (cont.isActive) cont.resume(assigned)
                    }.addOnFailureListener { e ->
                        Log.w(TAG, "Sequential UID transaction failed: ${e.message}")
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }

            if (!allocated.isNullOrBlank() && AppStore.isValidSequentialUid(allocated)) {
                store.updateAssignedUserId(allocated)
                subscribeUserTopics(context, store)
                return@withLock allocated
            }
            store.userId
        }
    }

    fun syncProfileToCloud(context: Context, store: AppStore) {
        if (!store.isSignedIn || !initIfConfigured(context)) return
        val uname = normalizeKey(store.username)
        if (uname.isEmpty()) return
        syncScope.launch {
            ensureFirebaseSession(context)
            val resolvedUid = ensureSequentialUserIdAllocated(context, store)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch
            val doc = hashMapOf<String, Any>(
                "username" to uname,
                "deviceId" to store.deviceId,
                "displayName" to store.displayName,
                "bio" to store.aboutStatus.take(120),
                "publicKey" to store.publicKeyBase64,
                "role" to store.myStaffRole().name,
                "requestPrivacy" to store.requestPrivacy.code,
                "lastSeen" to System.currentTimeMillis(),
                "createdAt" to store.accountCreatedAtMs
            )
            if (AppStore.isValidSequentialUid(resolvedUid)) {
                doc["userId"] = resolvedUid
                doc["displayId"] = resolvedUid
                doc["displayIdNum"] = resolvedUid.toLongOrNull() ?: 0L
            }
            val tok = store.fcmToken
            if (tok.isNotBlank()) {
                doc["fcmToken"] = tok
            }
            db.collection(COL_USERS).document(uname)
                .set(doc, SetOptions.merge())
                .addOnFailureListener { e ->
                    Log.w(TAG, "Profile cloud sync skipped: ${e.message}")
                }
        }
    }

    fun publishMasterStaffRoster(context: Context, masterJson: String) {
        if (!initIfConfigured(context) || masterJson.isBlank()) return
        syncScope.launch {
            ensureFirebaseSession(context)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch
            val payload = hashMapOf<String, Any>(
                "masterJson" to masterJson,
                "updatedAt" to System.currentTimeMillis()
            )
            db.collection(COL_APP_CONFIG).document(DOC_STAFF_ROSTER)
                .set(payload, SetOptions.merge())
                .addOnFailureListener { e ->
                    Log.w(TAG, "Roster cloud publish skipped: ${e.message}")
                }
        }
    }

    fun publishVerifiedGrants(context: Context, verifiedJson: String) {
        if (!initIfConfigured(context) || verifiedJson.isBlank()) return
        syncScope.launch {
            ensureFirebaseSession(context)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch
            val payload = hashMapOf<String, Any>(
                "verifiedJson" to verifiedJson,
                "updatedAt" to System.currentTimeMillis()
            )
            db.collection(COL_APP_CONFIG).document(DOC_VERIFIED_GRANTS)
                .set(payload, SetOptions.merge())
                .addOnFailureListener { e ->
                    Log.w(TAG, "Verified grants cloud publish skipped: ${e.message}")
                }
        }
    }

    fun pushPacketToCloudMailbox(context: Context, targetKeys: List<String>, packet: HybridPacket) {
        if (!initIfConfigured(context)) return
        if (!shouldMirrorPacketType(packet.type)) return
        val cleanTargets = targetKeys.asSequence()
            .map { normalizeKey(it) }
            .filter { it.isNotEmpty() && it != "*" && it != normalizeKey(AppStore.SAVED_MESSAGES_KEY) }
            .distinct()
            .take(3)
            .toList()
        if (cleanTargets.isEmpty()) return

        val jsonStr = packet.toJson().toString()
        if (jsonStr.length > 512 * 1024) return // Keep Firestore writes lean (<512 KB)

        syncScope.launch {
            ensureFirebaseSession(context)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch
            val data = hashMapOf<String, Any>(
                "messageId" to packet.messageId,
                "senderId" to packet.senderId,
                "type" to packet.type.name,
                "packetJson" to jsonStr,
                "ts" to System.currentTimeMillis()
            )
            cleanTargets.forEach { target ->
                db.collection(COL_MAILBOXES)
                    .document(target)
                    .collection(SUBCOL_PACKETS)
                    .document(packet.messageId)
                    .set(data, SetOptions.merge())
                    .addOnFailureListener { e ->
                        Log.w(TAG, "Cloud mailbox write skipped: ${e.message}")
                    }
            }
        }
    }

    fun startCloudSyncListeners(
        context: Context,
        store: AppStore,
        onPacketReceived: (HybridPacket, Boolean) -> Unit,
        onMasterRosterJson: (String) -> Unit,
        onVerifiedGrantsJson: (String) -> Unit = {},
        onSocialAlert: (kind: String, senderKey: String, senderName: String, preview: String) -> Unit = { _, _, _, _ -> }
    ) {
        if (!store.isSignedIn || !initIfConfigured(context)) return
        stopListeners()

        syncScope.launch {
            ensureFirebaseSession(context)
            backfillMySocialGraphToCloud(context, store)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch

            // 1. Live Discover Directory sync (every newly registered user in real time)
            usersReg = runCatching {
                db.collection(COL_USERS)
                    .limit(500)
                    .addSnapshotListener { snap, err ->
                        if (err != null || snap == null) return@addSnapshotListener
                        for (doc in snap.documents) {
                            val uname = doc.getString("username")?.trim()?.lowercase().orEmpty()
                            val did = doc.getString("deviceId")?.trim().orEmpty()
                            val uid = doc.getString("displayId").orEmpty()
                                .ifBlank { doc.getString("userId").orEmpty() }
                                .trim()
                            if (uname.isEmpty()) continue
                            if (uname.equals(store.username, true) || did == store.deviceId) {
                                // Adopt migrated cloud sequential UID automatically if updated by Owner.
                                if (!store.isOwner &&
                                    AppStore.isValidSequentialUid(uid) &&
                                    uid != AppStore.OWNER_USER_ID &&
                                    uid != store.userId
                                ) {
                                    store.updateAssignedUserId(uid)
                                }
                                continue
                            }
                            val name = doc.getString("displayName").orEmpty().ifBlank { uname }
                            val bio = doc.getString("bio").orEmpty()
                            val pub = doc.getString("publicKey").orEmpty()
                            val privacy = doc.getString("requestPrivacy").orEmpty().ifBlank { RequestPrivacy.EVERYONE.code }
                            val lastSeen = doc.getLong("lastSeen") ?: System.currentTimeMillis()
                            val createdAt = doc.getLong("createdAt") ?: lastSeen
                            val user = DiscoverUser(
                                deviceId = did.ifBlank { uname },
                                username = uname,
                                userId = uid,
                                name = name,
                                bio = bio,
                                publicKey = pub,
                                lastSeen = lastSeen,
                                createdAt = createdAt,
                                requestPrivacy = privacy
                            )
                            store.upsertDiscoverUser(user)
                            val existing = store.getPeerByAnyId(uname) ?: store.getPeerByAnyId(user.deviceId)
                            val peer = Peer(
                                id = user.deviceId,
                                name = user.displayTitle(),
                                username = uname,
                                userId = uid,
                                lastSeen = lastSeen,
                                route = RouteMode.ONLINE,
                                publicKeyBase64 = pub.ifBlank { existing?.publicKeyBase64.orEmpty() },
                                bio = bio,
                                isAccepted = existing?.isAccepted == true
                            )
                            if (peer.isAccepted) store.upsertPeer(peer) else store.upsertKnownPeerOnly(peer)
                        }
                    }
            }.getOrNull()

            // 2. Owner-signed Master Staff Roster + Paid Verified Grants sync
            rosterReg = runCatching {
                db.collection(COL_APP_CONFIG).document(DOC_STAFF_ROSTER)
                    .addSnapshotListener { snap, err ->
                        if (err != null || snap == null || !snap.exists()) return@addSnapshotListener
                        val masterJson = snap.getString("masterJson").orEmpty()
                        if (masterJson.isNotBlank()) {
                            onMasterRosterJson(masterJson)
                        }
                    }
            }.getOrNull()

            verifiedReg = runCatching {
                db.collection(COL_APP_CONFIG).document(DOC_VERIFIED_GRANTS)
                    .addSnapshotListener { snap, err ->
                        if (err != null || snap == null || !snap.exists()) return@addSnapshotListener
                        val vJson = snap.getString("verifiedJson").orEmpty()
                        if (vJson.isNotBlank()) {
                            onVerifiedGrantsJson(vJson)
                        }
                    }
            }.getOrNull()

            // 3. Encrypted Cloud Mailbox sync for offline/Doze catchup
            val uname = normalizeKey(store.username)
            if (uname.isNotEmpty()) {
                mailboxUsernameReg = attachMailboxListener(db, uname, onPacketReceived)
                attachSocialListeners(db, store, uname, onSocialAlert)
            }
            val uid = normalizeKey(store.userId)
            if (uid.isNotEmpty() && uid != uname) {
                mailboxUidReg = attachMailboxListener(db, uid, onPacketReceived)
            }
        }
    }

    private fun attachSocialListeners(
        db: FirebaseFirestore,
        store: AppStore,
        myKey: String,
        onSocialAlert: (kind: String, senderKey: String, senderName: String, preview: String) -> Unit
    ) {
        val myUserDoc = db.collection(COL_USERS).document(myKey)

        // Real-time Incoming Friend Requests
        friendRequestsReg = runCatching {
            myUserDoc.collection(SUBCOL_FRIEND_REQUESTS)
                .addSnapshotListener { snap, err ->
                    if (err != null || snap == null) return@addSnapshotListener
                    val incoming = snap.documents.mapNotNull { doc ->
                        val status = doc.getString("status").orEmpty()
                        if (status == "deleted" || status == "rejected") return@mapNotNull null
                        val skey = normalizeKey(doc.getString("senderKey").orEmpty().ifBlank {
                            doc.getString("username").orEmpty().ifBlank { doc.id }
                        })
                        if (skey.isEmpty() || skey == myKey) return@mapNotNull null
                        val suid = doc.getString("senderUid").orEmpty().ifBlank { doc.getString("userId").orEmpty() }
                        val did = doc.getString("deviceId").orEmpty().ifBlank { skey }
                        val dname = doc.getString("displayName").orEmpty().ifBlank { "@$skey" }
                        val ts = doc.getLong("timestamp") ?: System.currentTimeMillis()
                        FriendRequestEntry(
                            id = skey,
                            peerId = did,
                            userId = suid,
                            name = dname,
                            username = skey,
                            timestamp = ts,
                            isIncoming = true,
                            route = RouteMode.ONLINE
                        )
                    }
                    store.replaceIncomingRequests(incoming)
                    for (dc in snap.documentChanges) {
                        if (dc.type == DocumentChange.Type.ADDED) {
                            val d = dc.document
                            val skey = normalizeKey(d.getString("senderKey").orEmpty().ifBlank { d.id })
                            val dname = d.getString("displayName").orEmpty().ifBlank { "@$skey" }
                            if (skey.isNotEmpty() && skey != myKey && !store.isBlocked(skey) &&
                                store.getPeerByAnyId(skey)?.isAccepted != true
                            ) {
                                onSocialAlert("FRIEND_REQUEST", skey, dname, "Sent you a friend request")
                            }
                        }
                    }
                }
        }.getOrNull()

        // Real-time Followers
        followersReg = runCatching {
            myUserDoc.collection(SUBCOL_FOLLOWERS)
                .addSnapshotListener { snap, err ->
                    if (err != null || snap == null) return@addSnapshotListener
                    val followers = snap.documents.mapNotNull { doc ->
                        val skey = normalizeKey(doc.getString("senderKey").orEmpty().ifBlank {
                            doc.getString("username").orEmpty().ifBlank { doc.id }
                        })
                        if (skey.isEmpty() || skey == myKey) return@mapNotNull null
                        val suid = doc.getString("senderUid").orEmpty().ifBlank { doc.getString("userId").orEmpty() }
                        val did = doc.getString("deviceId").orEmpty().ifBlank { skey }
                        val dname = doc.getString("displayName").orEmpty().ifBlank { "@$skey" }
                        val ts = doc.getLong("timestamp") ?: System.currentTimeMillis()
                        FriendRequestEntry(
                            id = skey,
                            peerId = did,
                            userId = suid,
                            name = dname,
                            username = skey,
                            timestamp = ts,
                            isIncoming = true,
                            route = RouteMode.ONLINE
                        )
                    }
                    store.replaceFollowers(followers)
                    for (dc in snap.documentChanges) {
                        if (dc.type == DocumentChange.Type.ADDED) {
                            val d = dc.document
                            val skey = normalizeKey(d.getString("senderKey").orEmpty().ifBlank { d.id })
                            val dname = d.getString("displayName").orEmpty().ifBlank { "@$skey" }
                            if (skey.isNotEmpty() && skey != myKey && !store.isBlocked(skey)) {
                                onSocialAlert("FOLLOW", skey, dname, "Started following you")
                            }
                        }
                    }
                }
        }.getOrNull()

        // Real-time Following (persists outgoing follows across reinstalls)
        followingReg = runCatching {
            myUserDoc.collection(SUBCOL_FOLLOWING)
                .addSnapshotListener { snap, err ->
                    if (err != null || snap == null) return@addSnapshotListener
                    val keys = snap.documents.mapNotNull { doc ->
                        val k = normalizeKey(doc.getString("targetKey").orEmpty().ifBlank { doc.id })
                        k.takeIf { it.isNotEmpty() && it != myKey }
                    }.toSet()
                    store.replaceFollowingKeys(keys)
                }
        }.getOrNull()

        // Real-time Bidirectional Friends
        friendsReg = runCatching {
            myUserDoc.collection(SUBCOL_FRIENDS)
                .addSnapshotListener { snap, err ->
                    if (err != null || snap == null) return@addSnapshotListener
                    val cloudFriends = snap.documents.mapNotNull { doc ->
                        val fkey = normalizeKey(doc.getString("friendKey").orEmpty().ifBlank {
                            doc.getString("username").orEmpty().ifBlank { doc.id }
                        })
                        if (fkey.isEmpty() || fkey == myKey) return@mapNotNull null
                        val fuid = doc.getString("uid").orEmpty().ifBlank { doc.getString("userId").orEmpty() }
                        val did = doc.getString("deviceId").orEmpty().ifBlank { fkey }
                        val dname = doc.getString("displayName").orEmpty().ifBlank { "@$fkey" }
                        val ts = doc.getLong("timestamp") ?: System.currentTimeMillis()
                        syncedCloudFriendKeys.add(fkey)
                        FriendRequestEntry(
                            id = fkey,
                            peerId = did,
                            userId = fuid,
                            name = dname,
                            username = fkey,
                            timestamp = ts,
                            isIncoming = true,
                            route = RouteMode.ONLINE
                        )
                    }
                    if (cloudFriends.isNotEmpty()) {
                        store.syncCloudFriends(cloudFriends)
                    }
                    for (dc in snap.documentChanges) {
                        if (dc.type == DocumentChange.Type.REMOVED) {
                            val rKey = normalizeKey(dc.document.getString("friendKey").orEmpty().ifBlank { dc.document.id })
                            if (rKey.isNotEmpty() && syncedCloudFriendKeys.remove(rKey)) {
                                store.unfriendPeer(rKey)
                            }
                        }
                    }
                }
        }.getOrNull()

        // Real-time Message Requests (from non-friends)
        messageRequestsReg = runCatching {
            myUserDoc.collection(SUBCOL_MESSAGE_REQUESTS)
                .addSnapshotListener { snap, err ->
                    if (err != null || snap == null) return@addSnapshotListener
                    val msgReqs = snap.documents.mapNotNull { doc ->
                        val skey = normalizeKey(doc.getString("senderKey").orEmpty().ifBlank {
                            doc.getString("username").orEmpty().ifBlank { doc.id }
                        })
                        if (skey.isEmpty() || skey == myKey) return@mapNotNull null
                        val suid = doc.getString("senderUid").orEmpty().ifBlank { doc.getString("userId").orEmpty() }
                        val did = doc.getString("deviceId").orEmpty().ifBlank { skey }
                        val dname = doc.getString("displayName").orEmpty().ifBlank { "@$skey" }
                        val preview = doc.getString("preview").orEmpty()
                        val ts = doc.getLong("timestamp") ?: System.currentTimeMillis()
                        MessageRequestEntry(
                            id = skey,
                            peerId = did,
                            userId = suid,
                            name = dname,
                            username = skey,
                            preview = preview,
                            timestamp = ts
                        )
                    }
                    store.replaceMessageRequests(msgReqs)
                    for (dc in snap.documentChanges) {
                        if (dc.type == DocumentChange.Type.ADDED) {
                            val d = dc.document
                            val skey = normalizeKey(d.getString("senderKey").orEmpty().ifBlank { d.id })
                            val dname = d.getString("displayName").orEmpty().ifBlank { "@$skey" }
                            val prev = d.getString("preview").orEmpty().ifBlank { "New message request" }
                            if (skey.isNotEmpty() && skey != myKey && !store.isBlocked(skey) &&
                                store.getPeerByAnyId(skey)?.isAccepted != true
                            ) {
                                onSocialAlert("MESSAGE_REQUEST", skey, dname, prev)
                            }
                        }
                    }
                }
        }.getOrNull()
    }

    private fun attachMailboxListener(
        db: FirebaseFirestore,
        mailboxKey: String,
        onPacketReceived: (HybridPacket, Boolean) -> Unit
    ): ListenerRegistration? {
        return runCatching {
            db.collection(COL_MAILBOXES)
                .document(mailboxKey)
                .collection(SUBCOL_PACKETS)
                .limit(50)
                .addSnapshotListener { snap, err ->
                    if (err != null || snap == null) return@addSnapshotListener
                    for (doc in snap.documents) {
                        val raw = doc.getString("packetJson").orEmpty()
                        if (raw.isNotBlank()) {
                            val pkt = HybridPacket.fromJson(raw)
                            if (pkt != null) {
                                onPacketReceived(pkt, true)
                            }
                        }
                        runCatching { doc.reference.delete() }
                    }
                }
        }.getOrNull()
    }

    suspend fun pullCloudMailboxNow(
        context: Context,
        store: AppStore,
        onPacketReceived: (HybridPacket, Boolean) -> Unit
    ): Int {
        if (!store.isSignedIn || !initIfConfigured(context)) return 0
        ensureFirebaseSession(context)
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return 0
        val keys = listOfNotNull(
            normalizeKey(store.username).takeIf { it.isNotEmpty() },
            normalizeKey(store.userId).takeIf { it.isNotEmpty() }
        ).distinct()

        var processed = 0
        for (key in keys) {
            val docs = withTimeoutOrNull(5000L) {
                suspendCancellableCoroutine<List<Pair<String, com.google.firebase.firestore.DocumentReference>>> { cont ->
                    db.collection(COL_MAILBOXES)
                        .document(key)
                        .collection(SUBCOL_PACKETS)
                        .limit(30)
                        .get()
                        .addOnSuccessListener { snap ->
                            val items = snap.documents.mapNotNull { d ->
                                val json = d.getString("packetJson") ?: return@mapNotNull null
                                json to d.reference
                            }
                            if (cont.isActive) cont.resume(items)
                        }
                        .addOnFailureListener {
                            if (cont.isActive) cont.resume(emptyList())
                        }
                }
            }.orEmpty()

            for ((raw, ref) in docs) {
                val pkt = HybridPacket.fromJson(raw)
                if (pkt != null) {
                    onPacketReceived(pkt, true)
                    processed++
                }
                runCatching { ref.delete() }
            }
        }
        return processed
    }

    suspend fun resolveCanonicalUserKey(
        db: FirebaseFirestore,
        store: AppStore,
        targetUsername: String,
        targetUserId: String,
        targetDeviceId: String
    ): String {
        val cleanU = normalizeKey(targetUsername)
        if (cleanU.isNotEmpty()) return cleanU

        val cached = store.getDiscoverUsers().firstOrNull {
            (targetUserId.isNotBlank() && it.userId == targetUserId) ||
                (targetDeviceId.isNotBlank() && it.deviceId == targetDeviceId)
        }?.username?.let { normalizeKey(it) }.orEmpty()
        if (cached.isNotEmpty()) return cached

        val localPeer = listOfNotNull(
            targetUserId.takeIf { it.isNotBlank() }?.let { store.getPeerByAnyId(it) },
            targetDeviceId.takeIf { it.isNotBlank() }?.let { store.getPeerByAnyId(it) }
        ).firstOrNull()?.username?.let { normalizeKey(it) }.orEmpty()
        if (localPeer.isNotEmpty()) return localPeer

        if (targetUserId.isNotBlank()) {
            val paddedUid = AppStore.normalizeUidQuery(targetUserId).ifBlank { targetUserId }
            val found = withTimeoutOrNull(3000L) {
                suspendCancellableCoroutine<String?> { cont ->
                    db.collection(COL_USERS).whereEqualTo("displayId", paddedUid).limit(1).get()
                        .addOnSuccessListener { snap ->
                            val u = snap.documents.firstOrNull()?.getString("username").orEmpty()
                            if (u.isNotBlank()) {
                                if (cont.isActive) cont.resume(normalizeKey(u))
                            } else {
                                db.collection(COL_USERS).whereEqualTo("userId", targetUserId).limit(1).get()
                                    .addOnSuccessListener { snap2 ->
                                        val u2 = snap2.documents.firstOrNull()?.getString("username").orEmpty()
                                        if (cont.isActive) cont.resume(normalizeKey(u2).takeIf { it.isNotEmpty() })
                                    }
                                    .addOnFailureListener { if (cont.isActive) cont.resume(null) }
                            }
                        }
                        .addOnFailureListener { if (cont.isActive) cont.resume(null) }
                }
            }
            if (!found.isNullOrBlank()) return found
        }
        if (targetDeviceId.isNotBlank()) {
            val found = withTimeoutOrNull(3000L) {
                suspendCancellableCoroutine<String?> { cont ->
                    db.collection(COL_USERS).whereEqualTo("deviceId", targetDeviceId).limit(1).get()
                        .addOnSuccessListener { snap ->
                            val u = snap.documents.firstOrNull()?.getString("username").orEmpty()
                            if (cont.isActive) cont.resume(normalizeKey(u).takeIf { it.isNotEmpty() })
                        }
                        .addOnFailureListener { if (cont.isActive) cont.resume(null) }
                }
            }
            if (!found.isNullOrBlank()) return found
        }
        return normalizeKey(targetUserId.ifBlank { targetDeviceId })
    }

    private suspend fun checkTargetRequestPrivacy(
        db: FirebaseFirestore,
        store: AppStore,
        myKey: String,
        targetKey: String
    ): Result<Unit> {
        val privacyStr = withTimeoutOrNull(3000L) {
            suspendCancellableCoroutine<String?> { cont ->
                db.collection(COL_USERS).document(targetKey).get()
                    .addOnSuccessListener { doc ->
                        if (cont.isActive) cont.resume(doc.getString("requestPrivacy"))
                    }
                    .addOnFailureListener { if (cont.isActive) cont.resume(null) }
            }
        } ?: store.getDiscoverUsers()
            .firstOrNull { normalizeKey(it.username) == targetKey }
            ?.requestPrivacy

        return when (RequestPrivacy.fromCode(privacyStr)) {
            RequestPrivacy.EVERYONE -> Result.success(Unit)
            RequestPrivacy.NO_ONE -> Result.failure(
                IllegalStateException("@$targetKey has disabled incoming requests")
            )
            RequestPrivacy.FOLLOWERS_ONLY -> {
                if (store.isFollowerOrFollowing(targetKey)) {
                    Result.success(Unit)
                } else {
                    val isRel = withTimeoutOrNull(2500L) {
                        suspendCancellableCoroutine<Boolean> { cont ->
                            db.collection(COL_USERS).document(targetKey)
                                .collection(SUBCOL_FOLLOWERS).document(myKey).get()
                                .addOnSuccessListener { d ->
                                    if (cont.isActive) cont.resume(d.exists())
                                }
                                .addOnFailureListener { if (cont.isActive) cont.resume(false) }
                        }
                    } ?: false
                    if (isRel) Result.success(Unit)
                    else Result.failure(
                        IllegalStateException("@$targetKey accepts requests from followers only — follow first")
                    )
                }
            }
        }
    }

    suspend fun sendFriendRequestToFirestore(
        context: Context,
        store: AppStore,
        targetUsername: String,
        targetUserId: String,
        targetDeviceId: String
    ): Result<String> {
        if (!initIfConfigured(context)) return Result.failure(IllegalStateException("Firebase not ready"))
        ensureFirebaseSession(context)
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull()
            ?: return Result.failure(IllegalStateException("Firestore unavailable"))
        val myKey = normalizeKey(store.username)
        val targetKey = resolveCanonicalUserKey(db, store, targetUsername, targetUserId, targetDeviceId)
        if (myKey.isEmpty() || targetKey.isEmpty() || targetKey == myKey) {
            return Result.failure(IllegalStateException("Invalid recipient"))
        }
        val privCheck = checkTargetRequestPrivacy(db, store, myKey, targetKey)
        if (privCheck.isFailure) return Result.failure(privCheck.exceptionOrNull()!!)

        val payload = hashMapOf<String, Any>(
            "senderUid" to store.userId,
            "senderKey" to myKey,
            "deviceId" to store.deviceId,
            "displayName" to store.displayName,
            "username" to myKey,
            "timestamp" to System.currentTimeMillis(),
            "status" to "pending"
        )
        val ok = withTimeoutOrNull(6000L) {
            suspendCancellableCoroutine<Boolean> { cont ->
                db.collection(COL_USERS).document(targetKey)
                    .collection(SUBCOL_FRIEND_REQUESTS).document(myKey)
                    .set(payload, SetOptions.merge())
                    .addOnSuccessListener { if (cont.isActive) cont.resume(true) }
                    .addOnFailureListener { e ->
                        Log.w(TAG, "sendFriendRequest failed: ${e.message}")
                        if (cont.isActive) cont.resume(false)
                    }
            }
        } ?: false
        return if (ok) Result.success(targetKey) else Result.failure(IllegalStateException("Could not send request"))
    }

    suspend fun sendFollowToFirestore(
        context: Context,
        store: AppStore,
        targetUsername: String,
        targetUserId: String,
        targetDeviceId: String
    ): Result<String> {
        if (!initIfConfigured(context)) return Result.failure(IllegalStateException("Firebase not ready"))
        ensureFirebaseSession(context)
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull()
            ?: return Result.failure(IllegalStateException("Firestore unavailable"))
        val myKey = normalizeKey(store.username)
        val targetKey = resolveCanonicalUserKey(db, store, targetUsername, targetUserId, targetDeviceId)
        if (myKey.isEmpty() || targetKey.isEmpty() || targetKey == myKey) {
            return Result.failure(IllegalStateException("Invalid recipient"))
        }
        val payload = hashMapOf<String, Any>(
            "senderUid" to store.userId,
            "senderKey" to myKey,
            "deviceId" to store.deviceId,
            "displayName" to store.displayName,
            "username" to myKey,
            "timestamp" to System.currentTimeMillis()
        )
        val batch = db.batch()
        batch.set(
            db.collection(COL_USERS).document(targetKey).collection(SUBCOL_FOLLOWERS).document(myKey),
            payload,
            SetOptions.merge()
        )
        batch.set(
            db.collection(COL_USERS).document(myKey).collection(SUBCOL_FOLLOWING).document(targetKey),
            hashMapOf(
                "targetKey" to targetKey,
                "username" to targetKey,
                "userId" to targetUserId,
                "deviceId" to targetDeviceId,
                "timestamp" to System.currentTimeMillis()
            ),
            SetOptions.merge()
        )
        val ok = withTimeoutOrNull(6000L) {
            suspendCancellableCoroutine<Boolean> { cont ->
                batch.commit()
                    .addOnSuccessListener { if (cont.isActive) cont.resume(true) }
                    .addOnFailureListener { e ->
                        Log.w(TAG, "sendFollow failed: ${e.message}")
                        if (cont.isActive) cont.resume(false)
                    }
            }
        } ?: false
        return if (ok) Result.success(targetKey) else Result.failure(IllegalStateException("Follow failed"))
    }

    suspend fun removeFollowInFirestore(
        context: Context,
        store: AppStore,
        targetKeyRaw: String
    ): Result<Unit> {
        if (!initIfConfigured(context)) return Result.success(Unit)
        ensureFirebaseSession(context)
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return Result.success(Unit)
        val myKey = normalizeKey(store.username)
        val targetKey = normalizeKey(targetKeyRaw)
        if (myKey.isEmpty() || targetKey.isEmpty()) return Result.success(Unit)
        val batch = db.batch()
        batch.delete(db.collection(COL_USERS).document(targetKey).collection(SUBCOL_FOLLOWERS).document(myKey))
        batch.delete(db.collection(COL_USERS).document(myKey).collection(SUBCOL_FOLLOWING).document(targetKey))
        withTimeoutOrNull(5000L) {
            suspendCancellableCoroutine<Unit> { cont ->
                batch.commit().addOnCompleteListener { if (cont.isActive) cont.resume(Unit) }
            }
        }
        return Result.success(Unit)
    }

    suspend fun removeFollowerFromMeInFirestore(
        context: Context,
        store: AppStore,
        followerKeyRaw: String
    ): Result<Unit> {
        if (!initIfConfigured(context)) return Result.success(Unit)
        ensureFirebaseSession(context)
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return Result.success(Unit)
        val myKey = normalizeKey(store.username)
        val followerKey = normalizeKey(followerKeyRaw)
        if (myKey.isEmpty() || followerKey.isEmpty()) return Result.success(Unit)
        val batch = db.batch()
        batch.delete(db.collection(COL_USERS).document(myKey).collection(SUBCOL_FOLLOWERS).document(followerKey))
        batch.delete(db.collection(COL_USERS).document(followerKey).collection(SUBCOL_FOLLOWING).document(myKey))
        withTimeoutOrNull(5000L) {
            suspendCancellableCoroutine<Unit> { cont ->
                batch.commit().addOnCompleteListener { if (cont.isActive) cont.resume(Unit) }
            }
        }
        return Result.success(Unit)
    }

    /**
     * Fetches a full profile snapshot (Friends, Followers, Following counts & mutual friends) for UserProfileActivity.
     */
    suspend fun fetchUserSocialProfile(
        context: Context,
        store: AppStore,
        targetUsernameRaw: String,
        targetUserId: String = "",
        targetDeviceId: String = ""
    ): UserSocialProfile? {
        if (!initIfConfigured(context)) return null
        ensureFirebaseSession(context)
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return null
        val targetKey = resolveCanonicalUserKey(db, store, targetUsernameRaw, targetUserId, targetDeviceId)
        if (targetKey.isEmpty()) return null
        val userRef = db.collection(COL_USERS).document(targetKey)

        val baseDoc = withTimeoutOrNull(4500L) {
            suspendCancellableCoroutine<com.google.firebase.firestore.DocumentSnapshot?> { cont ->
                userRef.get()
                    .addOnSuccessListener { d -> if (cont.isActive) cont.resume(d) }
                    .addOnFailureListener { if (cont.isActive) cont.resume(null) }
            }
        }

        val friendDocs = withTimeoutOrNull(4500L) {
            suspendCancellableCoroutine<List<String>> { cont ->
                userRef.collection(SUBCOL_FRIENDS).get()
                    .addOnSuccessListener { s ->
                        val keys = s.documents.mapNotNull { doc ->
                            normalizeKey(doc.getString("friendKey").orEmpty().ifBlank { doc.id }).takeIf { it.isNotEmpty() }
                        }
                        if (cont.isActive) cont.resume(keys)
                    }
                    .addOnFailureListener { if (cont.isActive) cont.resume(emptyList()) }
            }
        }.orEmpty()

        val followersCount = withTimeoutOrNull(4500L) {
            suspendCancellableCoroutine<Int> { cont ->
                userRef.collection(SUBCOL_FOLLOWERS).get()
                    .addOnSuccessListener { s -> if (cont.isActive) cont.resume(s.size()) }
                    .addOnFailureListener { if (cont.isActive) cont.resume(0) }
            }
        } ?: 0

        val followingCount = withTimeoutOrNull(4500L) {
            suspendCancellableCoroutine<Int> { cont ->
                userRef.collection(SUBCOL_FOLLOWING).get()
                    .addOnSuccessListener { s -> if (cont.isActive) cont.resume(s.size()) }
                    .addOnFailureListener { if (cont.isActive) cont.resume(0) }
            }
        } ?: 0

        val uname = normalizeKey(baseDoc?.getString("username").orEmpty().ifBlank { targetKey })
        val uid = baseDoc?.getString("displayId").orEmpty()
            .ifBlank { baseDoc?.getString("userId").orEmpty() }
            .ifBlank { targetUserId }
        val did = baseDoc?.getString("deviceId").orEmpty().ifBlank { targetDeviceId.ifBlank { uname } }
        val dname = baseDoc?.getString("displayName").orEmpty().ifBlank { "@$uname" }
        val bio = baseDoc?.getString("bio").orEmpty()
        val pub = baseDoc?.getString("publicKey").orEmpty()
        val privacy = baseDoc?.getString("requestPrivacy").orEmpty().ifBlank { RequestPrivacy.EVERYONE.code }
        val lastSeen = baseDoc?.getLong("lastSeen") ?: 0L
        val createdAt = baseDoc?.getLong("createdAt") ?: lastSeen

        if (uname.isNotEmpty() && !uname.equals(store.username, true) && baseDoc?.exists() == true) {
            store.upsertDiscoverUser(
                DiscoverUser(
                    deviceId = did,
                    username = uname,
                    userId = uid,
                    name = dname,
                    bio = bio,
                    publicKey = pub,
                    lastSeen = lastSeen,
                    createdAt = createdAt,
                    requestPrivacy = privacy
                )
            )
        }

        val myFriends = store.getMyFriendKeys()
        val mutualCount = friendDocs.count { it in myFriends && it != targetKey }
        val isSelf = targetKey == normalizeKey(store.username)
        val localPeer = store.getPeerByAnyId(targetKey) ?: store.getPeerByAnyId(did)

        val friendSinceMs = if (!isSelf && (localPeer?.isAccepted == true || friendDocs.contains(normalizeKey(store.username)))) {
            val myKey = normalizeKey(store.username)
            val fromMyFriends = if (myKey.isNotEmpty()) {
                withTimeoutOrNull(2500L) {
                    suspendCancellableCoroutine<Long> { cont ->
                        db.collection(COL_USERS).document(myKey)
                            .collection(SUBCOL_FRIENDS).document(targetKey).get()
                            .addOnSuccessListener { d ->
                                if (cont.isActive) cont.resume(d.getLong("timestamp") ?: 0L)
                            }
                            .addOnFailureListener { if (cont.isActive) cont.resume(0L) }
                    }
                } ?: 0L
            } else 0L
            fromMyFriends.takeIf { it > 0L } ?: (localPeer?.lastSeen ?: 0L)
        } else 0L

        val effectiveFriends = if (isSelf) {
            maxOf(friendDocs.size, myFriends.size)
        } else {
            maxOf(friendDocs.size, if (localPeer?.isAccepted == true) 1 else 0)
        }
        val effectiveFollowers = if (isSelf) maxOf(followersCount, store.getFollowers().size) else followersCount
        val effectiveFollowing = if (isSelf) maxOf(followingCount, store.getFollowingKeys().size) else followingCount

        return UserSocialProfile(
            username = uname,
            userId = uid,
            deviceId = did,
            name = dname,
            bio = bio,
            publicKey = pub,
            requestPrivacy = privacy,
            role = baseDoc?.getString("role").orEmpty().ifBlank { "USER" },
            lastSeen = lastSeen,
            createdAt = createdAt,
            friendsSinceMs = friendSinceMs,
            friendsCount = effectiveFriends,
            followersCount = effectiveFollowers,
            followingCount = effectiveFollowing,
            mutualFriendsCount = mutualCount,
            friendKeys = friendDocs
        )
    }

    /**
     * Backfills accepted local friends + outgoing follows into canonical Firestore subcollections
     * so every peer's UserProfileActivity displays accurate real-time counts instead of 0.
     */
    fun backfillMySocialGraphToCloud(context: Context, store: AppStore) {
        if (!store.isSignedIn || !initIfConfigured(context)) return
        val myKey = normalizeKey(store.username)
        if (myKey.isEmpty()) return
        syncScope.launch {
            ensureFirebaseSession(context)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch
            val myUserDoc = db.collection(COL_USERS).document(myKey)
            val peers = store.getPeers().filter { !it.isGroup && it.canonicalConversationKey() != AppStore.SAVED_MESSAGES_KEY }
            peers.forEach { p ->
                val fKey = normalizeKey(p.username.ifBlank { p.canonicalConversationKey() })
                if (fKey.isNotEmpty() && fKey != myKey) {
                    val ts = if (p.lastSeen > 0L) p.lastSeen else System.currentTimeMillis()
                    runCatching {
                        myUserDoc.collection(SUBCOL_FRIENDS).document(fKey).set(
                            hashMapOf(
                                "uid" to p.userId,
                                "friendKey" to fKey,
                                "deviceId" to p.id,
                                "displayName" to p.displayTitle(),
                                "username" to fKey,
                                "timestamp" to ts
                            ),
                            SetOptions.merge()
                        )
                    }
                }
            }
            store.getFollowingKeys().forEach { tKey ->
                val cleanT = normalizeKey(tKey)
                if (cleanT.isNotEmpty() && cleanT != myKey) {
                    runCatching {
                        myUserDoc.collection(SUBCOL_FOLLOWING).document(cleanT).set(
                            hashMapOf(
                                "targetKey" to cleanT,
                                "username" to cleanT,
                                "timestamp" to System.currentTimeMillis()
                            ),
                            SetOptions.merge()
                        )
                        db.collection(COL_USERS).document(cleanT).collection(SUBCOL_FOLLOWERS).document(myKey).set(
                            hashMapOf(
                                "senderUid" to store.userId,
                                "senderKey" to myKey,
                                "deviceId" to store.deviceId,
                                "displayName" to store.displayName,
                                "username" to myKey,
                                "timestamp" to System.currentTimeMillis()
                            ),
                            SetOptions.merge()
                        )
                    }
                }
            }
        }
    }

    /**
     * Real-time listeners for UserProfileActivity so Friends, Followers, Following, Bio, and online
     * presence update live whenever changed from any device.
     */
    fun listenUserSocialCountsLive(
        context: Context,
        targetKeyRaw: String,
        onUpdated: (friendsCount: Int?, followersCount: Int?, followingCount: Int?, friendKeys: List<String>?, bio: String?, createdAt: Long?, lastSeen: Long?) -> Unit
    ): List<ListenerRegistration> {
        val targetKey = normalizeKey(targetKeyRaw)
        if (targetKey.isEmpty() || !initIfConfigured(context)) return emptyList()
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return emptyList()
        val userDoc = db.collection(COL_USERS).document(targetKey)
        val regs = mutableListOf<ListenerRegistration>()
        runCatching {
            regs.add(userDoc.addSnapshotListener { doc, err ->
                if (err != null || doc == null || !doc.exists()) return@addSnapshotListener
                onUpdated(null, null, null, null, doc.getString("bio"), doc.getLong("createdAt"), doc.getLong("lastSeen"))
            })
        }
        runCatching {
            regs.add(userDoc.collection(SUBCOL_FRIENDS).addSnapshotListener { snap, err ->
                if (err != null || snap == null) return@addSnapshotListener
                val keys = snap.documents.mapNotNull { d ->
                    normalizeKey(d.getString("friendKey").orEmpty().ifBlank { d.id }).takeIf { it.isNotEmpty() }
                }
                onUpdated(snap.size(), null, null, keys, null, null, null)
            })
        }
        runCatching {
            regs.add(userDoc.collection(SUBCOL_FOLLOWERS).addSnapshotListener { snap, err ->
                if (err != null || snap == null) return@addSnapshotListener
                onUpdated(null, snap.size(), null, null, null, null, null)
            })
        }
        runCatching {
            regs.add(userDoc.collection(SUBCOL_FOLLOWING).addSnapshotListener { snap, err ->
                if (err != null || snap == null) return@addSnapshotListener
                onUpdated(null, null, snap.size(), null, null, null, null)
            })
        }
        return regs
    }

    suspend fun loadPrivateUserNote(context: Context, store: AppStore, targetKeyRaw: String): String {
        val targetKey = normalizeKey(targetKeyRaw)
        val local = store.getUserNote(targetKey)
        if (targetKey.isEmpty() || !initIfConfigured(context)) return local
        ensureFirebaseSession(context)
        val myKey = normalizeKey(store.username)
        if (myKey.isEmpty()) return local
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return local
        val remote = withTimeoutOrNull(3000L) {
            suspendCancellableCoroutine<String?> { cont ->
                db.collection(COL_USERS).document(myKey)
                    .collection(SUBCOL_PRIVATE_NOTES).document(targetKey).get()
                    .addOnSuccessListener { d -> if (cont.isActive) cont.resume(d.getString("note")) }
                    .addOnFailureListener { if (cont.isActive) cont.resume(null) }
            }
        }
        if (!remote.isNullOrBlank()) {
            store.setUserNote(targetKey, remote)
            return remote
        }
        return local
    }

    fun savePrivateUserNote(context: Context, store: AppStore, targetKeyRaw: String, noteText: String) {
        val targetKey = normalizeKey(targetKeyRaw)
        if (targetKey.isEmpty()) return
        store.setUserNote(targetKey, noteText)
        if (!initIfConfigured(context)) return
        val myKey = normalizeKey(store.username)
        if (myKey.isEmpty()) return
        syncScope.launch {
            ensureFirebaseSession(context)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch
            val docRef = db.collection(COL_USERS).document(myKey)
                .collection(SUBCOL_PRIVATE_NOTES).document(targetKey)
            val clean = noteText.trim().take(240)
            if (clean.isEmpty()) {
                runCatching { docRef.delete() }
            } else {
                runCatching {
                    docRef.set(
                        hashMapOf("note" to clean, "updatedAt" to System.currentTimeMillis()),
                        SetOptions.merge()
                    )
                }
            }
        }
    }

    // ==================== REAL-TIME FIRESTORE CALL SIGNALING (`calls/{callId}`) ====================

    fun publishFirestoreCallOffer(
        context: Context,
        callId: String,
        callerKey: String,
        calleeKey: String,
        isVideo: Boolean,
        offerSdp: String,
        iceRestart: Boolean
    ) {
        if (callId.isBlank() || offerSdp.isBlank() || !initIfConfigured(context)) return
        syncScope.launch {
            ensureFirebaseSession(context)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch
            val data = hashMapOf<String, Any>(
                "callId" to callId,
                "callerKey" to normalizeKey(callerKey),
                "calleeKey" to normalizeKey(calleeKey),
                "video" to isVideo,
                "offerSdp" to offerSdp,
                "offerSeq" to System.currentTimeMillis(),
                "iceRestart" to iceRestart,
                "status" to if (iceRestart) "active" else "ringing",
                "updatedAt" to System.currentTimeMillis()
            )
            db.collection(COL_CALLS).document(callId)
                .set(data, SetOptions.merge())
                .addOnFailureListener { e -> Log.w(TAG, "Call offer Firestore write failed: ${e.message}") }
        }
    }

    fun publishFirestoreCallAnswer(
        context: Context,
        callId: String,
        isVideo: Boolean,
        answerSdp: String
    ) {
        if (callId.isBlank() || answerSdp.isBlank() || !initIfConfigured(context)) return
        syncScope.launch {
            ensureFirebaseSession(context)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch
            val data = hashMapOf<String, Any>(
                "callId" to callId,
                "video" to isVideo,
                "answerSdp" to answerSdp,
                "answerSeq" to System.currentTimeMillis(),
                "status" to "accepted",
                "updatedAt" to System.currentTimeMillis()
            )
            db.collection(COL_CALLS).document(callId)
                .set(data, SetOptions.merge())
                .addOnFailureListener { e -> Log.w(TAG, "Call answer Firestore write failed: ${e.message}") }
        }
    }

    fun publishFirestoreCallStatus(context: Context, callId: String, status: String) {
        if (callId.isBlank() || !initIfConfigured(context)) return
        syncScope.launch {
            ensureFirebaseSession(context)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch
            db.collection(COL_CALLS).document(callId)
                .set(
                    hashMapOf("status" to status, "updatedAt" to System.currentTimeMillis()),
                    SetOptions.merge()
                )
        }
    }

    fun publishFirestoreIceCandidate(
        context: Context,
        callId: String,
        isCaller: Boolean,
        sdpMid: String,
        sdpMLineIndex: Int,
        candidate: String
    ) {
        if (callId.isBlank() || candidate.isBlank() || !initIfConfigured(context)) return
        val sub = if (isCaller) SUBCOL_CALLER_CANDS else SUBCOL_CALLEE_CANDS
        syncScope.launch {
            ensureFirebaseSession(context)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch
            val docId = java.util.UUID.randomUUID().toString()
            db.collection(COL_CALLS).document(callId).collection(sub).document(docId)
                .set(
                    hashMapOf(
                        "sdpMid" to sdpMid,
                        "sdpMLineIndex" to sdpMLineIndex,
                        "candidate" to candidate,
                        "ts" to System.currentTimeMillis()
                    )
                )
                .addOnFailureListener { e -> Log.w(TAG, "ICE candidate Firestore write failed: ${e.message}") }
        }
    }

    fun listenFirestoreCallSession(
        context: Context,
        callId: String,
        isCaller: Boolean,
        onRemoteSdp: (type: String, sdp: String, seq: Long, video: Boolean) -> Unit,
        onRemoteStatus: (status: String) -> Unit,
        onRemoteCandidate: (sdpMid: String, sdpMLineIndex: Int, candidate: String) -> Unit
    ): List<ListenerRegistration> {
        if (callId.isBlank() || !initIfConfigured(context)) return emptyList()
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return emptyList()
        val callDoc = db.collection(COL_CALLS).document(callId)
        val regs = mutableListOf<ListenerRegistration>()
        val seenCands = ConcurrentHashMap.newKeySet<String>()
        var lastSeqSeen = 0L

        runCatching {
            regs.add(callDoc.addSnapshotListener { snap, err ->
                if (err != null || snap == null || !snap.exists()) return@addSnapshotListener
                val status = snap.getString("status").orEmpty()
                if (status.isNotEmpty()) onRemoteStatus(status)
                val video = snap.getBoolean("video") ?: false
                if (isCaller) {
                    val ansSdp = snap.getString("answerSdp").orEmpty()
                    val ansSeq = snap.getLong("answerSeq") ?: 1L
                    if (ansSdp.isNotEmpty() && ansSeq != lastSeqSeen) {
                        lastSeqSeen = ansSeq
                        onRemoteSdp("ANSWER", ansSdp, ansSeq, video)
                    }
                } else {
                    val offerSdp = snap.getString("offerSdp").orEmpty()
                    val offerSeq = snap.getLong("offerSeq") ?: 1L
                    if (offerSdp.isNotEmpty() && offerSeq != lastSeqSeen) {
                        lastSeqSeen = offerSeq
                        onRemoteSdp("OFFER", offerSdp, offerSeq, video)
                    }
                }
            })
        }

        val remoteSub = if (isCaller) SUBCOL_CALLEE_CANDS else SUBCOL_CALLER_CANDS
        runCatching {
            regs.add(callDoc.collection(remoteSub).addSnapshotListener { snap, err ->
                if (err != null || snap == null) return@addSnapshotListener
                for (doc in snap.documents) {
                    if (!seenCands.add(doc.id)) continue
                    val cand = doc.getString("candidate").orEmpty()
                    if (cand.isNotEmpty()) {
                        val mid = doc.getString("sdpMid").orEmpty()
                        val idx = (doc.getLong("sdpMLineIndex") ?: 0L).toInt()
                        onRemoteCandidate(mid, idx, cand)
                    }
                }
            })
        }
        return regs
    }

    fun cleanupFirestoreCall(context: Context, callId: String) {
        if (callId.isBlank() || !initIfConfigured(context)) return
        syncScope.launch {
            ensureFirebaseSession(context)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch
            val callDoc = db.collection(COL_CALLS).document(callId)
            runCatching {
                callDoc.set(
                    hashMapOf("status" to "ended", "updatedAt" to System.currentTimeMillis()),
                    SetOptions.merge()
                )
            }
            listOf(SUBCOL_CALLER_CANDS, SUBCOL_CALLEE_CANDS).forEach { sub ->
                runCatching {
                    callDoc.collection(sub).get().addOnSuccessListener { snap ->
                        snap.documents.forEach { d -> runCatching { d.reference.delete() } }
                    }
                }
            }
        }
    }

    /**
     * Live server-backed Firestore search by @username, User ID, or displayName (syncs hits into DiscoverUser cache).
     */
    suspend fun searchUsersInFirestore(
        context: Context,
        store: AppStore,
        rawQuery: String
    ): List<DiscoverUser> {
        val q = rawQuery.trim().removePrefix("@")
        if (q.isEmpty() || !initIfConfigured(context)) return emptyList()
        ensureFirebaseSession(context)
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return emptyList()
        val qLower = q.lowercase()
        val results = mutableMapOf<String, DiscoverUser>()

        suspend fun runQuery(qTask: com.google.firebase.firestore.Query) {
            val docs = withTimeoutOrNull(3500L) {
                suspendCancellableCoroutine<List<com.google.firebase.firestore.DocumentSnapshot>> { cont ->
                    qTask.get()
                        .addOnSuccessListener { snap -> if (cont.isActive) cont.resume(snap.documents) }
                        .addOnFailureListener { if (cont.isActive) cont.resume(emptyList()) }
                }
            }.orEmpty()
            docs.forEach { doc ->
                val uname = normalizeKey(doc.getString("username").orEmpty().ifBlank { doc.id })
                val did = doc.getString("deviceId").orEmpty()
                if (uname.isNotEmpty() && !uname.equals(store.username, true) && did != store.deviceId) {
                    val lastSeen = doc.getLong("lastSeen") ?: 0L
                    val u = DiscoverUser(
                        deviceId = did.ifBlank { uname },
                        username = uname,
                        userId = doc.getString("displayId").orEmpty().ifBlank { doc.getString("userId").orEmpty() },
                        name = doc.getString("displayName").orEmpty().ifBlank { "@$uname" },
                        bio = doc.getString("bio").orEmpty(),
                        publicKey = doc.getString("publicKey").orEmpty(),
                        lastSeen = lastSeen,
                        createdAt = doc.getLong("createdAt") ?: lastSeen,
                        requestPrivacy = doc.getString("requestPrivacy").orEmpty().ifBlank { RequestPrivacy.EVERYONE.code }
                    )
                    store.upsertDiscoverUser(u)
                    results[uname] = u
                }
            }
        }

        // Exact / zero-padded 10-digit UID match (supports "0000000051", "51", "0000000001", "1")
        if (q.all { it.isDigit() }) {
            val paddedUid = AppStore.normalizeUidQuery(q)
            runQuery(db.collection(COL_USERS).whereEqualTo("userId", q).limit(10))
            if (paddedUid.isNotEmpty() && paddedUid != q) {
                runQuery(db.collection(COL_USERS).whereEqualTo("userId", paddedUid).limit(10))
            }
            if (paddedUid.isNotEmpty()) {
                runQuery(db.collection(COL_USERS).whereEqualTo("displayId", paddedUid).limit(10))
                paddedUid.toLongOrNull()?.let { numId ->
                    runQuery(db.collection(COL_USERS).whereEqualTo("displayIdNum", numId).limit(10))
                }
            }
        }
        // Username prefix match
        runQuery(
            db.collection(COL_USERS)
                .orderBy("username")
                .startAt(qLower)
                .endAt("$qLower\uf8ff")
                .limit(25)
        )
        // DisplayName prefix match (as-typed and Capitalized)
        runQuery(
            db.collection(COL_USERS)
                .orderBy("displayName")
                .startAt(q)
                .endAt("$q\uf8ff")
                .limit(25)
        )
        return results.values.toList()
    }

    suspend fun confirmFriendRequestBidirectional(
        context: Context,
        store: AppStore,
        entry: FriendRequestEntry
    ): Result<Unit> {
        if (!initIfConfigured(context)) return Result.failure(IllegalStateException("Firebase not ready"))
        ensureFirebaseSession(context)
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull()
            ?: return Result.failure(IllegalStateException("Firestore unavailable"))
        val myKey = normalizeKey(store.username)
        val friendKey = resolveCanonicalUserKey(db, store, entry.username, entry.userId, entry.peerId)
        if (myKey.isEmpty() || friendKey.isEmpty()) return Result.failure(IllegalStateException("Invalid user"))

        val now = System.currentTimeMillis()
        val myUserDoc = db.collection(COL_USERS).document(myKey)
        val friendUserDoc = db.collection(COL_USERS).document(friendKey)
        val batch = db.batch()
        batch.delete(myUserDoc.collection(SUBCOL_FRIEND_REQUESTS).document(friendKey))
        batch.delete(friendUserDoc.collection(SUBCOL_FRIEND_REQUESTS).document(myKey))
        batch.delete(myUserDoc.collection(SUBCOL_MESSAGE_REQUESTS).document(friendKey))
        batch.set(
            myUserDoc.collection(SUBCOL_FRIENDS).document(friendKey),
            hashMapOf(
                "uid" to entry.userId,
                "friendKey" to friendKey,
                "deviceId" to entry.peerId,
                "displayName" to entry.name.ifBlank { "@$friendKey" },
                "username" to friendKey,
                "timestamp" to now
            ),
            SetOptions.merge()
        )
        batch.set(
            friendUserDoc.collection(SUBCOL_FRIENDS).document(myKey),
            hashMapOf(
                "uid" to store.userId,
                "friendKey" to myKey,
                "deviceId" to store.deviceId,
                "displayName" to store.displayName,
                "username" to myKey,
                "timestamp" to now
            ),
            SetOptions.merge()
        )

        val ok = withTimeoutOrNull(6000L) {
            suspendCancellableCoroutine<Boolean> { cont ->
                batch.commit()
                    .addOnSuccessListener { if (cont.isActive) cont.resume(true) }
                    .addOnFailureListener { e ->
                        Log.w(TAG, "confirmFriendRequest failed: ${e.message}")
                        if (cont.isActive) cont.resume(false)
                    }
            }
        } ?: false
        return if (ok) Result.success(Unit) else Result.failure(IllegalStateException("Could not confirm friend"))
    }

    suspend fun deleteFriendRequestInFirestore(
        context: Context,
        store: AppStore,
        senderKeyRaw: String,
        isOutgoing: Boolean
    ): Result<Unit> {
        if (!initIfConfigured(context)) return Result.success(Unit)
        ensureFirebaseSession(context)
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return Result.success(Unit)
        val myKey = normalizeKey(store.username)
        val otherKey = normalizeKey(senderKeyRaw)
        if (myKey.isEmpty() || otherKey.isEmpty()) return Result.success(Unit)
        val docRef = if (isOutgoing) {
            db.collection(COL_USERS).document(otherKey).collection(SUBCOL_FRIEND_REQUESTS).document(myKey)
        } else {
            db.collection(COL_USERS).document(myKey).collection(SUBCOL_FRIEND_REQUESTS).document(otherKey)
        }
        val ok = withTimeoutOrNull(5000L) {
            suspendCancellableCoroutine<Boolean> { cont ->
                docRef.delete()
                    .addOnSuccessListener { if (cont.isActive) cont.resume(true) }
                    .addOnFailureListener { if (cont.isActive) cont.resume(false) }
            }
        } ?: false
        return if (ok) Result.success(Unit) else Result.failure(IllegalStateException("Failed to delete request"))
    }

    suspend fun sendMessageRequestToFirestore(
        context: Context,
        store: AppStore,
        targetUsername: String,
        targetUserId: String,
        targetDeviceId: String,
        preview: String
    ): Result<Unit> {
        if (!initIfConfigured(context)) return Result.failure(IllegalStateException("Firebase not ready"))
        ensureFirebaseSession(context)
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull()
            ?: return Result.failure(IllegalStateException("Firestore unavailable"))
        val myKey = normalizeKey(store.username)
        val targetKey = resolveCanonicalUserKey(db, store, targetUsername, targetUserId, targetDeviceId)
        if (myKey.isEmpty() || targetKey.isEmpty() || targetKey == myKey) return Result.success(Unit)
        val privCheck = checkTargetRequestPrivacy(db, store, myKey, targetKey)
        if (privCheck.isFailure) return Result.failure(privCheck.exceptionOrNull()!!)

        val payload = hashMapOf<String, Any>(
            "senderUid" to store.userId,
            "senderKey" to myKey,
            "deviceId" to store.deviceId,
            "displayName" to store.displayName,
            "username" to myKey,
            "preview" to preview.take(100),
            "timestamp" to System.currentTimeMillis()
        )
        withTimeoutOrNull(5000L) {
            suspendCancellableCoroutine<Unit> { cont ->
                db.collection(COL_USERS).document(targetKey)
                    .collection(SUBCOL_MESSAGE_REQUESTS).document(myKey)
                    .set(payload, SetOptions.merge())
                    .addOnCompleteListener { if (cont.isActive) cont.resume(Unit) }
            }
        }
        return Result.success(Unit)
    }

    suspend fun acceptMessageRequestInFirestore(
        context: Context,
        store: AppStore,
        entry: MessageRequestEntry
    ): Result<Unit> {
        return confirmFriendRequestBidirectional(
            context,
            store,
            FriendRequestEntry(
                id = entry.id,
                peerId = entry.peerId,
                userId = entry.userId,
                name = entry.name,
                username = entry.username,
                timestamp = entry.timestamp
            )
        )
    }

    suspend fun deleteMessageRequestInFirestore(
        context: Context,
        store: AppStore,
        senderKeyRaw: String
    ): Result<Unit> {
        if (!initIfConfigured(context)) return Result.success(Unit)
        ensureFirebaseSession(context)
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return Result.success(Unit)
        val myKey = normalizeKey(store.username)
        val otherKey = normalizeKey(senderKeyRaw)
        if (myKey.isEmpty() || otherKey.isEmpty()) return Result.success(Unit)
        withTimeoutOrNull(5000L) {
            suspendCancellableCoroutine<Unit> { cont ->
                db.collection(COL_USERS).document(myKey)
                    .collection(SUBCOL_MESSAGE_REQUESTS).document(otherKey)
                    .delete()
                    .addOnCompleteListener { if (cont.isActive) cont.resume(Unit) }
            }
        }
        return Result.success(Unit)
    }

    suspend fun unfriendBidirectionalInFirestore(
        context: Context,
        store: AppStore,
        friendKeyRaw: String
    ): Result<Unit> {
        if (!initIfConfigured(context)) return Result.success(Unit)
        ensureFirebaseSession(context)
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return Result.success(Unit)
        val myKey = normalizeKey(store.username)
        val friendKey = normalizeKey(friendKeyRaw)
        if (myKey.isEmpty() || friendKey.isEmpty()) return Result.success(Unit)
        syncedCloudFriendKeys.remove(friendKey)
        val batch = db.batch()
        batch.delete(db.collection(COL_USERS).document(myKey).collection(SUBCOL_FRIENDS).document(friendKey))
        batch.delete(db.collection(COL_USERS).document(friendKey).collection(SUBCOL_FRIENDS).document(myKey))
        withTimeoutOrNull(5000L) {
            suspendCancellableCoroutine<Unit> { cont ->
                batch.commit().addOnCompleteListener { if (cont.isActive) cont.resume(Unit) }
            }
        }
        return Result.success(Unit)
    }

    /**
     * One-time Owner migration:
     * - Locks Owner (@alaminislam3829) to `0000000001` (`displayIdNum = 1`).
     * - Preserves existing non-colliding sequential UIDs (`>= 51`) and converts all legacy
     *   6-digit / unmigrated accounts sorted ascending by `createdAt` into `0000000051`+.
     * - Updates `system/counters.lastUserId` to at least the highest assigned ID (`>= 50`).
     */
    suspend fun migrateExistingUsersToSequentialIds(
        context: Context,
        store: AppStore,
        onlyIfNeeded: Boolean = false
    ): Result<Int> {
        if (!store.isOwner) {
            return Result.failure(SecurityException("Only Owner can migrate existing UIDs"))
        }
        if (!initIfConfigured(context)) {
            return Result.failure(IllegalStateException("Firebase not initialized"))
        }
        ensureFirebaseSession(context)
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull()
            ?: return Result.failure(IllegalStateException("Firestore unavailable"))

        val usersSnap = withTimeoutOrNull(10_000L) {
            suspendCancellableCoroutine<com.google.firebase.firestore.QuerySnapshot?> { cont ->
                db.collection(COL_USERS).get()
                    .addOnSuccessListener { s -> if (cont.isActive) cont.resume(s) }
                    .addOnFailureListener { if (cont.isActive) cont.resume(null) }
            }
        } ?: return Result.failure(IllegalStateException("Failed to fetch users collection"))

        val counterRef = db.collection(COL_SYSTEM).document(DOC_COUNTERS)
        val counterSnap = withTimeoutOrNull(5000L) {
            suspendCancellableCoroutine<com.google.firebase.firestore.DocumentSnapshot?> { cont ->
                counterRef.get()
                    .addOnSuccessListener { s -> if (cont.isActive) cont.resume(s) }
                    .addOnFailureListener { if (cont.isActive) cont.resume(null) }
            }
        }

        val usedNums = mutableSetOf(1L)
        var maxAssignedNum = AppStore.RESERVED_UID_MAX
        val updates = mutableListOf<Pair<com.google.firebase.firestore.DocumentReference, Map<String, Any>>>()
        val legacyDocs = mutableListOf<Triple<String, Long, com.google.firebase.firestore.DocumentSnapshot>>()

        for (doc in usersSnap.documents) {
            val uname = normalizeKey(doc.getString("username").orEmpty().ifBlank { doc.id })
            if (uname.equals(AppStore.OWNER_USERNAME, ignoreCase = true)) {
                val curUid = doc.getString("userId").orEmpty()
                val curDisp = doc.getString("displayId").orEmpty()
                val curNum = doc.getLong("displayIdNum") ?: 0L
                if (curUid != AppStore.OWNER_USER_ID || curDisp != AppStore.OWNER_USER_ID || curNum != 1L) {
                    updates.add(
                        doc.reference to hashMapOf(
                            "username" to AppStore.OWNER_USERNAME,
                            "userId" to AppStore.OWNER_USER_ID,
                            "displayId" to AppStore.OWNER_USER_ID,
                            "displayIdNum" to 1L
                        )
                    )
                }
                continue
            }

            val curDisp = doc.getString("displayId").orEmpty().trim()
            val curUid = doc.getString("userId").orEmpty().trim()
            val candidate = curDisp.ifBlank { curUid }
            val parsedNum = candidate.toLongOrNull() ?: 0L
            val isAlreadyValid = AppStore.isValidSequentialUid(candidate) &&
                candidate != AppStore.OWNER_USER_ID &&
                parsedNum >= AppStore.FIRST_REGULAR_UID &&
                !usedNums.contains(parsedNum)

            if (isAlreadyValid) {
                usedNums.add(parsedNum)
                if (parsedNum > maxAssignedNum) maxAssignedNum = parsedNum
                if (curUid != candidate || curDisp != candidate || (doc.getLong("displayIdNum") ?: 0L) != parsedNum) {
                    updates.add(
                        doc.reference to hashMapOf(
                            "userId" to candidate,
                            "displayId" to candidate,
                            "displayIdNum" to parsedNum
                        )
                    )
                }
            } else {
                val created = doc.getLong("createdAt") ?: doc.getLong("lastSeen") ?: Long.MAX_VALUE
                legacyDocs.add(Triple(uname, created, doc))
            }
        }

        val sortedLegacy = legacyDocs.sortedWith(compareBy({ it.second }, { it.first }))
        var nextNum = maxOf(
            AppStore.RESERVED_UID_MAX,
            maxAssignedNum,
            counterSnap?.getLong(FIELD_LAST_USER_ID) ?: AppStore.RESERVED_UID_MAX
        )
        // If no sequential regular users existed yet beyond reserved base, start right at 51 (after 50).
        if (maxAssignedNum <= AppStore.RESERVED_UID_MAX) {
            nextNum = AppStore.RESERVED_UID_MAX
        }

        for ((uname, _, doc) in sortedLegacy) {
            nextNum += 1L
            while (usedNums.contains(nextNum) || nextNum <= AppStore.RESERVED_UID_MAX) {
                nextNum += 1L
            }
            usedNums.add(nextNum)
            val padded = AppStore.formatSequentialUid(nextNum)
            updates.add(
                doc.reference to hashMapOf(
                    "userId" to padded,
                    "displayId" to padded,
                    "displayIdNum" to nextNum
                )
            )
            // Keep local cache immediately in sync for the Owner UI.
            val did = doc.getString("deviceId").orEmpty().ifBlank { uname }
            store.upsertDiscoverUser(
                DiscoverUser(
                    deviceId = did,
                    username = uname,
                    userId = padded,
                    name = doc.getString("displayName").orEmpty().ifBlank { "@$uname" },
                    bio = doc.getString("bio").orEmpty(),
                    publicKey = doc.getString("publicKey").orEmpty(),
                    lastSeen = doc.getLong("lastSeen") ?: 0L,
                    createdAt = doc.getLong("createdAt") ?: 0L,
                    requestPrivacy = doc.getString("requestPrivacy").orEmpty().ifBlank { RequestPrivacy.EVERYONE.code }
                )
            )
            store.getPeerByAnyId(uname)?.let { existingPeer ->
                store.upsertPeer(existingPeer.copy(userId = padded))
            }
        }

        val currentCounter = counterSnap?.getLong(FIELD_LAST_USER_ID) ?: 0L
        val targetCounter = maxOf(nextNum, maxAssignedNum, AppStore.RESERVED_UID_MAX)
        if (onlyIfNeeded && updates.isEmpty() && currentCounter >= targetCounter) {
            return Result.success(0)
        }

        if (updates.isNotEmpty() || currentCounter < targetCounter) {
            updates.add(
                counterRef to hashMapOf(
                    FIELD_LAST_USER_ID to targetCounter,
                    "reservedUntil" to AppStore.RESERVED_UID_MAX,
                    "ownerUserId" to AppStore.OWNER_USER_ID,
                    "updatedAt" to System.currentTimeMillis()
                )
            )
        }

        var committed = 0
        for (chunk in updates.chunked(400)) {
            val b = db.batch()
            chunk.forEach { (ref, map) -> b.set(ref, map, SetOptions.merge()) }
            val ok = withTimeoutOrNull(8000L) {
                suspendCancellableCoroutine<Boolean> { cont ->
                    b.commit()
                        .addOnSuccessListener { if (cont.isActive) cont.resume(true) }
                        .addOnFailureListener { if (cont.isActive) cont.resume(false) }
                }
            } ?: false
            if (!ok) {
                return Result.failure(IllegalStateException("Batch commit interrupted after $committed updates"))
            }
            committed += chunk.size
        }

        return Result.success(sortedLegacy.size)
    }

    fun stopListeners() {
        runCatching { usersReg?.remove() }
        runCatching { rosterReg?.remove() }
        runCatching { verifiedReg?.remove() }
        runCatching { mailboxUsernameReg?.remove() }
        runCatching { mailboxUidReg?.remove() }
        runCatching { friendRequestsReg?.remove() }
        runCatching { followersReg?.remove() }
        runCatching { followingReg?.remove() }
        runCatching { friendsReg?.remove() }
        runCatching { messageRequestsReg?.remove() }
        usersReg = null
        rosterReg = null
        verifiedReg = null
        mailboxUsernameReg = null
        mailboxUidReg = null
        friendRequestsReg = null
        followersReg = null
        followingReg = null
        friendsReg = null
        messageRequestsReg = null
        syncedCloudFriendKeys.clear()
    }

    private fun shouldMirrorPacketType(type: PacketType): Boolean = when (type) {
        PacketType.TEXT,
        PacketType.IMAGE,
        PacketType.VOICE,
        PacketType.FILE,
        PacketType.LOCATION,
        PacketType.CONTACT_CARD,
        PacketType.ACK,
        PacketType.READ_RECEIPT,
        PacketType.MESSAGE_EDIT,
        PacketType.MESSAGE_DELETE,
        PacketType.MSG_REACTION,
        PacketType.PIN_MESSAGE,
        PacketType.PROFILE_SYNC,
        PacketType.AVATAR_SYNC,
        PacketType.FRIEND_REQUEST,
        PacketType.FOLLOW_EVENT,
        PacketType.FRIEND_ACCEPT,
        PacketType.FRIEND_REJECT,
        PacketType.CALL_SIGNAL -> true
        else -> false
    }

    private fun normalizeKey(raw: String): String =
        raw.trim().lowercase().removePrefix("@").replace(Regex("[^a-z0-9._-]"), "")
}
