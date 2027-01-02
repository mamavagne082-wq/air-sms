package com.airhybrid.app.core

import android.content.Context
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.FirebaseFirestoreSettings
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Source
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
    private const val FIELD_MIGRATION_V1_DONE = "migrationV1Done"
    private const val COL_CALLS = "calls"
    private const val COL_MAILBOXES = "mailboxes"
    private const val SUBCOL_PACKETS = "packets"
    private const val SUBCOL_FRIEND_REQUESTS = "friend_requests"
    private const val SUBCOL_SENT_REQUESTS = "sent_requests"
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

    data class UidMigrationSummary(
        val migratedCount: Int,
        val firstAssignedUid: String = "",
        val lastAssignedUid: String = "",
        val highestCounterNum: Long = AppStore.RESERVED_UID_MAX,
        val alreadyDoneFlag: Boolean = false
    ) {
        fun summaryText(): String = when {
            migratedCount > 1 -> "Migrated $migratedCount users: $firstAssignedUid–$lastAssignedUid"
            migratedCount == 1 -> "Migrated 1 user: $firstAssignedUid"
            else -> "All users already migrated (lastUserId: ${AppStore.formatSequentialUid(highestCounterNum)})"
        }
    }

    private data class ResolvedUserDoc(
        val docId: String,
        val canonicalUsername: String,
        val displayId: String,
        val authUid: String
    )

    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val authMutex = Mutex()
    private val uidAllocMutex = Mutex()
    private val syncedCloudFriendKeys = ConcurrentHashMap.newKeySet<String>()
    private val syncedDisplayNameKeys = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var initialized = false

    @Volatile
    private var lastAuthError: String? = null

    private var usersReg: ListenerRegistration? = null
    private var rosterReg: ListenerRegistration? = null
    private var verifiedReg: ListenerRegistration? = null
    private var mailboxUsernameReg: ListenerRegistration? = null
    private var mailboxUidReg: ListenerRegistration? = null
    private var friendRequestsReg: ListenerRegistration? = null
    private var sentRequestsReg: ListenerRegistration? = null
    private var followersReg: ListenerRegistration? = null
    private var followingReg: ListenerRegistration? = null
    private var friendsReg: ListenerRegistration? = null
    private var messageRequestsReg: ListenerRegistration? = null
    private var incomingCallsReg: ListenerRegistration? = null
    private var incomingCallsByUidReg: ListenerRegistration? = null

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
            if (auth.currentUser != null) {
                lastAuthError = null
                return@withLock true
            }
            val ok = withTimeoutOrNull(7000L) {
                suspendCancellableCoroutine<Boolean> { cont ->
                    auth.signInAnonymously()
                        .addOnSuccessListener {
                            lastAuthError = null
                            if (cont.isActive) cont.resume(true)
                        }
                        .addOnFailureListener { e ->
                            val code = (e as? FirebaseAuthException)?.errorCode
                            lastAuthError = listOfNotNull(code, e.localizedMessage ?: e.message)
                                .joinToString(": ").ifBlank { "Anonymous auth failed" }
                            Log.w(TAG, "Firebase Auth skip/fail: $lastAuthError")
                            if (cont.isActive) cont.resume(false)
                        }
                }
            }
            if (ok == null) {
                lastAuthError = "Firebase Auth sign-in timed out"
            }
            ok == true
        }
    }

    private fun formatFirestoreError(e: Throwable, fallback: String): String {
        val ffe = e as? FirebaseFirestoreException
        val codeName = ffe?.code?.name
        val msg = e.localizedMessage ?: e.message
        return listOfNotNull(codeName, msg).joinToString(": ").ifBlank { fallback }
    }

    private fun isHardFirestoreRejection(e: Throwable): Boolean {
        val code = (e as? FirebaseFirestoreException)?.code ?: return true
        return when (code) {
            FirebaseFirestoreException.Code.PERMISSION_DENIED,
            FirebaseFirestoreException.Code.UNAUTHENTICATED,
            FirebaseFirestoreException.Code.INVALID_ARGUMENT,
            FirebaseFirestoreException.Code.FAILED_PRECONDITION,
            FirebaseFirestoreException.Code.NOT_FOUND,
            FirebaseFirestoreException.Code.OUT_OF_RANGE,
            FirebaseFirestoreException.Code.RESOURCE_EXHAUSTED -> true
            else -> false
        }
    }

    /**
     * Persistence-safe await for Firestore writes/batches:
     * - Returns exact exception details ONLY on hard Firestore rejections (`PERMISSION_DENIED`,
     *   `INVALID_ARGUMENT`, etc.).
     * - When `Source.DEFAULT` offline persistence is active and the write is queued locally during
     *   network latency/timeout or `UNAVAILABLE`, returns success so UI does NOT prematurely roll back.
     */
    private suspend fun awaitFirestoreWrite(
        task: com.google.android.gms.tasks.Task<Void>,
        actionLabel: String
    ): Result<Unit> {
        val outcome = withTimeoutOrNull(4500L) {
            suspendCancellableCoroutine<Result<Unit>> { cont ->
                task.addOnSuccessListener {
                    if (cont.isActive) cont.resume(Result.success(Unit))
                }.addOnFailureListener { e ->
                    Log.w(TAG, "$actionLabel failed: ${e.message}", e)
                    if (isHardFirestoreRejection(e)) {
                        if (cont.isActive) cont.resume(Result.failure(IllegalStateException(formatFirestoreError(e, actionLabel))))
                    } else {
                        if (cont.isActive) cont.resume(Result.success(Unit))
                    }
                }
            }
        }
        return outcome ?: Result.success(Unit)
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
                        val authUidNow = runCatching { FirebaseAuth.getInstance().currentUser?.uid }.getOrNull().orEmpty()
                        val userMap = hashMapOf<String, Any>(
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
                        )
                        if (authUidNow.isNotBlank()) userMap["authUid"] = authUidNow
                        tx.set(
                            userRef,
                            userMap,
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
            val authUid = runCatching { FirebaseAuth.getInstance().currentUser?.uid }.getOrNull().orEmpty()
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
            if (authUid.isNotBlank()) {
                doc["authUid"] = authUid
            }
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
                "clientTs" to packet.timestamp,
                "ts" to FieldValue.serverTimestamp()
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
        onSocialAlert: (kind: String, senderKey: String, senderName: String, preview: String) -> Unit = { _, _, _, _ -> },
        onIncomingCloudCall: (callId: String, callerKey: String, callerName: String, isVideo: Boolean, offerSdp: String) -> Unit = { _, _, _, _, _ -> },
        onCloudCallEnded: (callId: String) -> Unit = {}
    ) {
        if (!store.isSignedIn || !initIfConfigured(context)) return
        stopListeners()

        syncScope.launch {
            ensureFirebaseSession(context)
            backfillMySocialGraphToCloud(context, store)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch
            val unameSelf = normalizeKey(store.username)
            val authUidSelf = runCatching { FirebaseAuth.getInstance().currentUser?.uid }.getOrNull().orEmpty()
            if (unameSelf.isNotEmpty() && authUidSelf.isNotBlank()) {
                runCatching {
                    db.collection(COL_USERS).document(unameSelf)
                        .set(hashMapOf("authUid" to authUidSelf), SetOptions.merge())
                }
            }

            // 1. Live Discover Directory sync (every newly registered user in real time)
            usersReg = runCatching {
                db.collection(COL_USERS)
                    .limit(500)
                    .addSnapshotListener { snap, err ->
                        if (err != null || snap == null) return@addSnapshotListener
                        val uidUpgrades = mutableMapOf<String, String>()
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
                            if (AppStore.isValidSequentialUid(uid)) {
                                uidUpgrades[uname] = uid
                            }
                            val bio = doc.getString("bio").orEmpty()
                            val pub = doc.getString("publicKey").orEmpty()
                            val privacy = doc.getString("requestPrivacy").orEmpty().ifBlank { RequestPrivacy.EVERYONE.code }
                            val lastSeen = doc.getLong("lastSeen") ?: System.currentTimeMillis()
                            val createdAt = doc.getLong("createdAt") ?: lastSeen
                            val resolvedDeviceId = did.ifBlank { uname }
                            val existing = store.getPeerByAnyId(uname) ?: store.getPeerByAnyId(resolvedDeviceId)
                            val rawName = DisplayNameUtils.cleanNonAtName(doc.getString("displayName").orEmpty())
                            val resolvedTitle = DisplayNameUtils.pickBetterDisplayName(
                                existing?.name.orEmpty(),
                                rawName,
                                uname
                            )
                            val userObj = DiscoverUser(
                                deviceId = resolvedDeviceId,
                                username = uname,
                                userId = uid,
                                name = resolvedTitle,
                                bio = bio,
                                publicKey = pub,
                                lastSeen = lastSeen,
                                createdAt = createdAt,
                                requestPrivacy = privacy
                            )
                            store.upsertDiscoverUser(userObj)
                            val peer = Peer(
                                id = userObj.deviceId,
                                name = resolvedTitle,
                                username = uname,
                                userId = uid,
                                lastSeen = maxOf(lastSeen, existing?.lastSeen ?: 0L),
                                route = RouteMode.ONLINE,
                                publicKeyBase64 = pub.ifBlank { existing?.publicKeyBase64.orEmpty() },
                                bio = bio,
                                isAccepted = existing?.isAccepted == true
                            )
                            if (peer.isAccepted) store.upsertPeer(peer) else store.upsertKnownPeerOnly(peer)
                        }
                        if (uidUpgrades.isNotEmpty()) {
                            store.applyCloudUidUpdates(uidUpgrades)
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

            // 3. Encrypted Cloud Mailbox sync + direct incoming Firestore calls listener
            val uname = normalizeKey(store.username)
            if (uname.isNotEmpty()) {
                mailboxUsernameReg = attachMailboxListener(db, uname, onPacketReceived)
                attachSocialListeners(db, store, uname, onSocialAlert)
                attachIncomingCallsListener(db, uname, onIncomingCloudCall, onCloudCallEnded)
            }
            val uid = normalizeKey(store.userId)
            if (uid.isNotEmpty() && uid != uname) {
                mailboxUidReg = attachMailboxListener(db, uid, onPacketReceived)
            }
        }
    }

    private fun attachIncomingCallsListener(
        db: FirebaseFirestore,
        myKey: String,
        onIncomingCloudCall: (callId: String, callerKey: String, callerName: String, isVideo: Boolean, offerSdp: String) -> Unit,
        onCloudCallEnded: (callId: String) -> Unit = {}
    ) {
        val myAuthUid = runCatching { FirebaseAuth.getInstance().currentUser?.uid }.getOrNull().orEmpty()
        fun processSnapshot(snap: com.google.firebase.firestore.QuerySnapshot?) {
            if (snap == null) return
            val now = System.currentTimeMillis()
            for (doc in snap.documents) {
                val cid = doc.getString("callId").orEmpty().ifBlank { doc.id }
                val status = doc.getString("status").orEmpty().lowercase()
                if (status == "ended" || status == "declined" || status == "rejected") {
                    if (cid.isNotBlank()) onCloudCallEnded(cid)
                    continue
                }
                if (status != "calling" && status != "ringing") continue
                val updatedAt = doc.getLong("updatedAt") ?: doc.getLong("createdAt") ?: 0L
                if (updatedAt > 0L && now - updatedAt > 70_000L) continue
                val callerKey = normalizeKey(doc.getString("callerKey").orEmpty())
                val callerUid = doc.getString("callerUid").orEmpty()
                if (cid.isBlank() || callerKey.isBlank()) continue
                if (callerKey == myKey || (myAuthUid.isNotBlank() && callerUid == myAuthUid)) continue
                val callerName = doc.getString("callerName").orEmpty().ifBlank { callerKey }
                val isVideo = doc.getBoolean("isVideo") ?: doc.getBoolean("video") ?: false
                val offerSdp = extractOfferSdpFromDoc(doc)
                onIncomingCloudCall(cid, callerKey, callerName, isVideo, offerSdp)
            }
        }
        incomingCallsReg = runCatching {
            db.collection(COL_CALLS)
                .whereEqualTo("calleeKey", myKey)
                .addSnapshotListener { snap, err ->
                    if (err == null) processSnapshot(snap)
                }
        }.getOrNull()
        if (myAuthUid.isNotBlank()) {
            incomingCallsByUidReg = runCatching {
                db.collection(COL_CALLS)
                    .whereEqualTo("calleeUid", myAuthUid)
                    .addSnapshotListener { snap, err ->
                        if (err == null) processSnapshot(snap)
                    }
            }.getOrNull()
        }
    }

    private fun attachSocialListeners(
        db: FirebaseFirestore,
        store: AppStore,
        myKey: String,
        onSocialAlert: (kind: String, senderKey: String, senderName: String, preview: String) -> Unit
    ) {
        val myUserDoc = db.collection(COL_USERS).document(myKey)

        // Real-time Incoming Friend Requests (strictly deduplicated against friends & local Confirm/Delete set)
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
                        val discMatch = store.getDiscoverUsers().firstOrNull {
                            normalizeKey(it.username) == skey
                        }?.name.orEmpty()
                        val dname = DisplayNameUtils.pickBetterDisplayName(
                            DisplayNameUtils.cleanNonAtName(doc.getString("displayName").orEmpty()),
                            discMatch,
                            skey
                        )
                        val ts = doc.getLong("timestamp") ?: System.currentTimeMillis()
                        if (store.isIncomingRequestSuppressed(skey, suid, did, doc.id, ts)) {
                            // Clean up lingering already-accepted/dismissed doc in Firestore quietly.
                            runCatching { doc.reference.delete() }
                            return@mapNotNull null
                        }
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
                            val suid = d.getString("senderUid").orEmpty().ifBlank { d.getString("userId").orEmpty() }
                            val did = d.getString("deviceId").orEmpty().ifBlank { skey }
                            val dname = DisplayNameUtils.resolveDisplayTitle(
                                "",
                                d.getString("displayName").orEmpty(),
                                skey
                            )
                            val ts = d.getLong("timestamp") ?: 0L
                            if (skey.isNotEmpty() && skey != myKey &&
                                !store.isIncomingRequestSuppressed(skey, suid, did, d.id, ts)
                            ) {
                                onSocialAlert("FRIEND_REQUEST", skey, dname, "Sent you a friend request")
                            }
                        }
                    }
                }
        }.getOrNull()

        // Real-time Outgoing Sent Friend Requests
        sentRequestsReg = runCatching {
            myUserDoc.collection(SUBCOL_SENT_REQUESTS)
                .addSnapshotListener { snap, err ->
                    if (err != null || snap == null) return@addSnapshotListener
                    val outgoing = snap.documents.mapNotNull { doc ->
                        val tkey = normalizeKey(doc.getString("targetKey").orEmpty().ifBlank {
                            doc.getString("username").orEmpty().ifBlank { doc.id }
                        })
                        if (tkey.isEmpty() || tkey == myKey) return@mapNotNull null
                        if (store.getPeerByAnyId(tkey)?.isAccepted == true) {
                            runCatching { doc.reference.delete() }
                            return@mapNotNull null
                        }
                        val tuid = doc.getString("targetUid").orEmpty().ifBlank { doc.getString("userId").orEmpty() }
                        val did = doc.getString("deviceId").orEmpty().ifBlank { tkey }
                        val discMatch = store.getDiscoverUsers().firstOrNull {
                            normalizeKey(it.username) == tkey
                        }?.name.orEmpty()
                        val dname = DisplayNameUtils.pickBetterDisplayName(
                            DisplayNameUtils.cleanNonAtName(doc.getString("displayName").orEmpty()),
                            discMatch,
                            tkey
                        )
                        val ts = doc.getLong("timestamp") ?: System.currentTimeMillis()
                        FriendRequestEntry(
                            id = tkey,
                            peerId = did,
                            userId = tuid,
                            name = dname,
                            username = tkey,
                            timestamp = ts,
                            isIncoming = false,
                            route = RouteMode.ONLINE
                        )
                    }
                    store.syncCloudOutgoingRequests(outgoing)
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
                        val discMatch = store.getDiscoverUsers().firstOrNull {
                            normalizeKey(it.username) == skey
                        }?.name.orEmpty()
                        val dname = DisplayNameUtils.pickBetterDisplayName(
                            DisplayNameUtils.cleanNonAtName(doc.getString("displayName").orEmpty()),
                            discMatch,
                            skey
                        )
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
                            val dname = DisplayNameUtils.resolveDisplayTitle(
                                "",
                                d.getString("displayName").orEmpty(),
                                skey
                            )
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
                        val discMatch = store.getDiscoverUsers().firstOrNull {
                            normalizeKey(it.username) == fkey
                        }?.name.orEmpty()
                        val dname = DisplayNameUtils.pickBetterDisplayName(
                            DisplayNameUtils.cleanNonAtName(doc.getString("displayName").orEmpty()),
                            discMatch,
                            fkey
                        )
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
                        val discMatch = store.getDiscoverUsers().firstOrNull {
                            normalizeKey(it.username) == skey
                        }?.name.orEmpty()
                        val dname = DisplayNameUtils.pickBetterDisplayName(
                            DisplayNameUtils.cleanNonAtName(doc.getString("displayName").orEmpty()),
                            discMatch,
                            skey
                        )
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
                            val dname = DisplayNameUtils.resolveDisplayTitle(
                                "",
                                d.getString("displayName").orEmpty(),
                                skey
                            )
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

    private fun extractServerTimestampMs(doc: com.google.firebase.firestore.DocumentSnapshot): Long {
        return runCatching { doc.getTimestamp("ts")?.toDate()?.time }.getOrNull()
            ?: runCatching { doc.getLong("ts") }.getOrNull()
            ?: 0L
    }

    private fun normalizePacketTimestamp(pkt: HybridPacket, serverTsMs: Long): HybridPacket {
        if (serverTsMs <= 0L) return pkt
        val isChatItem = pkt.type == PacketType.TEXT ||
            pkt.type == PacketType.VOICE ||
            pkt.type == PacketType.IMAGE ||
            pkt.type == PacketType.FILE ||
            pkt.type == PacketType.LOCATION ||
            pkt.type == PacketType.CONTACT_CARD
        if (!isChatItem) return pkt
        return if (kotlin.math.abs(pkt.timestamp - serverTsMs) > 15_000L) {
            pkt.copy(timestamp = serverTsMs)
        } else pkt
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
                                val normalized = normalizePacketTimestamp(pkt, extractServerTimestampMs(doc))
                                onPacketReceived(normalized, true)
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
                suspendCancellableCoroutine<List<Triple<String, Long, com.google.firebase.firestore.DocumentReference>>> { cont ->
                    db.collection(COL_MAILBOXES)
                        .document(key)
                        .collection(SUBCOL_PACKETS)
                        .limit(30)
                        .get()
                        .addOnSuccessListener { snap ->
                            val items = snap.documents.mapNotNull { d ->
                                val json = d.getString("packetJson") ?: return@mapNotNull null
                                Triple(json, extractServerTimestampMs(d), d.reference)
                            }
                            if (cont.isActive) cont.resume(items)
                        }
                        .addOnFailureListener {
                            if (cont.isActive) cont.resume(emptyList())
                        }
                }
            }.orEmpty()

            for ((raw, serverTs, ref) in docs) {
                val pkt = HybridPacket.fromJson(raw)
                if (pkt != null) {
                    val normalized = normalizePacketTimestamp(pkt, serverTs)
                    onPacketReceived(normalized, true)
                    processed++
                }
                runCatching { ref.delete() }
            }
        }
        return processed
    }

    private suspend fun resolveUserDocInfo(
        db: FirebaseFirestore,
        store: AppStore,
        targetUsername: String,
        targetUserId: String,
        targetDeviceId: String
    ): ResolvedUserDoc {
        val cleanU = normalizeKey(targetUsername)
        val cleanUid = targetUserId.trim()
        val paddedUid = AppStore.normalizeUidQuery(cleanUid).ifBlank { cleanUid }
        val cleanDid = targetDeviceId.trim()

        suspend fun fetchSingleDoc(docId: String): com.google.firebase.firestore.DocumentSnapshot? {
            if (docId.isBlank()) return null
            return withTimeoutOrNull(2500L) {
                suspendCancellableCoroutine<com.google.firebase.firestore.DocumentSnapshot?> { cont ->
                    db.collection(COL_USERS).document(docId).get()
                        .addOnSuccessListener { d -> if (cont.isActive) cont.resume(d) }
                        .addOnFailureListener { if (cont.isActive) cont.resume(null) }
                }
            }
        }

        suspend fun queryFirst(q: com.google.firebase.firestore.Query): com.google.firebase.firestore.DocumentSnapshot? {
            return withTimeoutOrNull(2500L) {
                suspendCancellableCoroutine<com.google.firebase.firestore.DocumentSnapshot?> { cont ->
                    q.limit(1).get()
                        .addOnSuccessListener { s -> if (cont.isActive) cont.resume(s.documents.firstOrNull()) }
                        .addOnFailureListener { if (cont.isActive) cont.resume(null) }
                }
            }
        }

        // 1. Direct lookup if keyed by @username
        if (cleanU.isNotEmpty()) {
            val d = fetchSingleDoc(cleanU)
            if (d != null && d.exists()) {
                return ResolvedUserDoc(
                    docId = d.id,
                    canonicalUsername = normalizeKey(d.getString("username").orEmpty().ifBlank { cleanU }),
                    displayId = d.getString("displayId").orEmpty().ifBlank { d.getString("userId").orEmpty() },
                    authUid = d.getString("authUid").orEmpty()
                )
            }
            // 2. Fallback query by username field in case docId is a Firebase Auth UID
            val qByU = queryFirst(db.collection(COL_USERS).whereEqualTo("username", cleanU))
            if (qByU != null && qByU.exists()) {
                return ResolvedUserDoc(
                    docId = qByU.id,
                    canonicalUsername = normalizeKey(qByU.getString("username").orEmpty().ifBlank { cleanU }),
                    displayId = qByU.getString("displayId").orEmpty().ifBlank { qByU.getString("userId").orEmpty() },
                    authUid = qByU.getString("authUid").orEmpty().ifBlank { if (qByU.id != cleanU) qByU.id else "" }
                )
            }
        }

        // 3. Query by 10-digit displayId / legacy userId
        if (cleanUid.isNotEmpty()) {
            val qDisp = if (paddedUid.isNotEmpty()) {
                queryFirst(db.collection(COL_USERS).whereEqualTo("displayId", paddedUid))
            } else null
            val qUid = qDisp ?: queryFirst(db.collection(COL_USERS).whereEqualTo("userId", cleanUid))
                ?: queryFirst(db.collection(COL_USERS).whereEqualTo("authUid", cleanUid))
            if (qUid != null && qUid.exists()) {
                return ResolvedUserDoc(
                    docId = qUid.id,
                    canonicalUsername = normalizeKey(qUid.getString("username").orEmpty().ifBlank { qUid.id }),
                    displayId = qUid.getString("displayId").orEmpty().ifBlank { qUid.getString("userId").orEmpty() },
                    authUid = qUid.getString("authUid").orEmpty()
                )
            }
        }

        // 4. Query by deviceId
        if (cleanDid.isNotEmpty()) {
            val qDid = queryFirst(db.collection(COL_USERS).whereEqualTo("deviceId", cleanDid))
            if (qDid != null && qDid.exists()) {
                return ResolvedUserDoc(
                    docId = qDid.id,
                    canonicalUsername = normalizeKey(qDid.getString("username").orEmpty().ifBlank { qDid.id }),
                    displayId = qDid.getString("displayId").orEmpty().ifBlank { qDid.getString("userId").orEmpty() },
                    authUid = qDid.getString("authUid").orEmpty()
                )
            }
        }

        val fallbackKey = resolveCanonicalUserKey(db, store, targetUsername, targetUserId, targetDeviceId)
        return ResolvedUserDoc(
            docId = fallbackKey,
            canonicalUsername = cleanU.ifBlank { fallbackKey },
            displayId = paddedUid.ifBlank { cleanUid },
            authUid = ""
        )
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
        if (!initIfConfigured(context)) return Result.failure(IllegalStateException("Firebase not initialized"))
        if (!ensureFirebaseSession(context)) {
            return Result.failure(
                IllegalStateException("Auth failed: ${lastAuthError ?: "Firebase Auth session unavailable"}")
            )
        }
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull()
            ?: return Result.failure(IllegalStateException("Firestore unavailable"))
        val myKey = normalizeKey(store.username)
        val targetDoc = resolveUserDocInfo(db, store, targetUsername, targetUserId, targetDeviceId)
        val targetKey = targetDoc.canonicalUsername.ifBlank { targetDoc.docId }
        if (myKey.isEmpty() || targetDoc.docId.isEmpty() || targetKey == myKey) {
            return Result.failure(IllegalStateException("Invalid recipient ($targetUsername)"))
        }
        val privCheck = checkTargetRequestPrivacy(db, store, myKey, targetDoc.docId)
        if (privCheck.isFailure) return Result.failure(privCheck.exceptionOrNull()!!)

        val now = System.currentTimeMillis()
        val myAuthUid = runCatching { FirebaseAuth.getInstance().currentUser?.uid }.getOrNull().orEmpty()
        val incomingPayload = hashMapOf<String, Any>(
            "senderUid" to store.userId,
            "senderAuthUid" to myAuthUid,
            "senderKey" to myKey,
            "deviceId" to store.deviceId,
            "displayName" to store.displayName,
            "username" to myKey,
            "timestamp" to now,
            "status" to "pending"
        )
        val targetDisc = store.getDiscoverUsers().firstOrNull {
            normalizeKey(it.username) == targetKey
        }
        val outgoingPayload = hashMapOf<String, Any>(
            "targetUid" to targetDoc.displayId.ifBlank { targetUserId },
            "targetKey" to targetKey,
            "targetDocId" to targetDoc.docId,
            "deviceId" to targetDeviceId.ifBlank { targetDisc?.deviceId.orEmpty() },
            "displayName" to DisplayNameUtils.resolveDisplayTitle("", targetDisc?.name.orEmpty(), targetKey),
            "username" to targetKey,
            "timestamp" to now,
            "status" to "pending"
        )
        val batch = db.batch()
        batch.set(
            db.collection(COL_USERS).document(targetDoc.docId)
                .collection(SUBCOL_FRIEND_REQUESTS).document(myKey),
            incomingPayload,
            SetOptions.merge()
        )
        batch.set(
            db.collection(COL_USERS).document(myKey)
                .collection(SUBCOL_SENT_REQUESTS).document(targetKey),
            outgoingPayload,
            SetOptions.merge()
        )
        val commitRes = awaitFirestoreWrite(batch.commit(), "Send friend request")
        return commitRes.map { targetKey }
    }

    suspend fun sendFollowToFirestore(
        context: Context,
        store: AppStore,
        targetUsername: String,
        targetUserId: String,
        targetDeviceId: String
    ): Result<String> {
        if (!initIfConfigured(context)) return Result.failure(IllegalStateException("Firebase not initialized"))
        if (!ensureFirebaseSession(context)) {
            return Result.failure(
                IllegalStateException("Auth failed: ${lastAuthError ?: "Firebase Auth session unavailable"}")
            )
        }
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull()
            ?: return Result.failure(IllegalStateException("Firestore unavailable"))
        val myKey = normalizeKey(store.username)
        val targetDoc = resolveUserDocInfo(db, store, targetUsername, targetUserId, targetDeviceId)
        val targetKey = targetDoc.canonicalUsername.ifBlank { targetDoc.docId }
        if (myKey.isEmpty() || targetDoc.docId.isEmpty() || targetKey == myKey) {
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
            db.collection(COL_USERS).document(targetDoc.docId).collection(SUBCOL_FOLLOWERS).document(myKey),
            payload,
            SetOptions.merge()
        )
        batch.set(
            db.collection(COL_USERS).document(myKey).collection(SUBCOL_FOLLOWING).document(targetKey),
            hashMapOf(
                "targetKey" to targetKey,
                "username" to targetKey,
                "userId" to targetDoc.displayId.ifBlank { targetUserId },
                "deviceId" to targetDeviceId,
                "timestamp" to System.currentTimeMillis()
            ),
            SetOptions.merge()
        )
        val commitRes = awaitFirestoreWrite(batch.commit(), "Follow user")
        return commitRes.map { targetKey }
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
        val targetDoc = resolveUserDocInfo(db, store, targetUsernameRaw, targetUserId, targetDeviceId)
        val targetKey = targetDoc.canonicalUsername.ifBlank { targetDoc.docId }
        if (targetDoc.docId.isEmpty()) return null
        val userRef = db.collection(COL_USERS).document(targetDoc.docId)

        val baseDoc = withTimeoutOrNull(4500L) {
            suspendCancellableCoroutine<com.google.firebase.firestore.DocumentSnapshot?> { cont ->
                userRef.get(Source.SERVER)
                    .addOnSuccessListener { d -> if (cont.isActive) cont.resume(d) }
                    .addOnFailureListener {
                        userRef.get()
                            .addOnSuccessListener { cached -> if (cont.isActive) cont.resume(cached) }
                            .addOnFailureListener { if (cont.isActive) cont.resume(null) }
                    }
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
        val dname = DisplayNameUtils.resolveDisplayTitle(
            "",
            baseDoc?.getString("displayName").orEmpty(),
            uname
        )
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
            if (AppStore.isValidSequentialUid(uid)) {
                store.applyCloudUidUpdates(mapOf(uname to uid))
            }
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
                    val cleanRealName = DisplayNameUtils.cleanNonAtName(p.name)
                    val friendMap = hashMapOf<String, Any>(
                        "uid" to p.userId,
                        "friendKey" to fKey,
                        "deviceId" to p.id,
                        "username" to fKey,
                        "timestamp" to ts
                    )
                    if (cleanRealName.isNotEmpty() && !cleanRealName.equals(fKey, true)) {
                        friendMap["displayName"] = cleanRealName
                    }
                    runCatching {
                        myUserDoc.collection(SUBCOL_FRIENDS).document(fKey).set(friendMap, SetOptions.merge())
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
        onUserIdChanged: ((String) -> Unit)? = null,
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
                val liveUid = doc.getString("displayId").orEmpty()
                    .ifBlank { doc.getString("userId").orEmpty() }
                    .trim()
                if (AppStore.isValidSequentialUid(liveUid)) {
                    onUserIdChanged?.invoke(liveUid)
                    AppStore.getInstance(context).applyCloudUidUpdates(mapOf(targetKey to liveUid))
                }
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

    data class FirestoreCallSnapshot(
        val callId: String,
        val offerSdp: String,
        val answerSdp: String,
        val status: String,
        val video: Boolean,
        val forceRelay: Boolean,
        val callerKey: String,
        val callerName: String,
        val updatedAt: Long
    )

    private val callDocInitLock = ConcurrentHashMap<String, Boolean>()

    private fun callStatusRank(status: String): Int = when (status.trim().lowercase()) {
        "calling" -> 1
        "ringing" -> 2
        "accepted" -> 3
        "answered" -> 4
        "ended", "declined", "rejected" -> 5
        else -> 0
    }

    class CallSessionSubscription {
        @Volatile
        var cancelled: Boolean = false
            private set

        private val regs = java.util.Collections.synchronizedList(mutableListOf<ListenerRegistration>())

        fun add(reg: ListenerRegistration?) {
            if (reg == null) return
            if (cancelled) {
                runCatching { reg.remove() }
            } else {
                regs.add(reg)
            }
        }

        fun cancel() {
            cancelled = true
            synchronized(regs) {
                regs.forEach { runCatching { it.remove() } }
                regs.clear()
            }
        }
    }

    private fun extractOfferSdpFromDoc(doc: com.google.firebase.firestore.DocumentSnapshot): String {
        val direct = doc.getString("offerSdp").orEmpty()
        if (direct.isNotBlank()) return direct
        val mapSdp = (doc.get("offer") as? Map<*, *>)?.get("sdp") as? String
        return mapSdp.orEmpty()
    }

    private fun extractAnswerSdpFromDoc(doc: com.google.firebase.firestore.DocumentSnapshot): String {
        val direct = doc.getString("answerSdp").orEmpty()
        if (direct.isNotBlank()) return direct
        val mapSdp = (doc.get("answer") as? Map<*, *>)?.get("sdp") as? String
        return mapSdp.orEmpty()
    }

    private suspend fun resolveCallTargetIdentity(
        db: FirebaseFirestore,
        store: AppStore,
        rawTarget: String
    ): Pair<String, String> {
        val clean = rawTarget.trim().removePrefix("@")
        val peer = store.getPeerByAnyId(clean)
        val candidateU = peer?.username.orEmpty().ifBlank { clean }
        val candidateUid = peer?.userId.orEmpty()
        val candidateDid = peer?.id.orEmpty()
        val resolved = resolveUserDocInfo(db, store, candidateU, candidateUid, candidateDid)
        val canonicalKey = normalizeKey(resolved.canonicalUsername.ifBlank { clean })
        val authUid = resolved.authUid.takeIf { it.isNotBlank() && it != resolved.displayId }
            ?: ""
        return canonicalKey to authUid
    }

    fun publishFirestoreCallInvite(
        context: Context,
        callId: String,
        callerKey: String,
        callerName: String,
        calleeKey: String,
        isVideo: Boolean
    ) {
        if (callId.isBlank() || !initIfConfigured(context)) return
        val store = AppStore.getInstance(context)
        syncScope.launch {
            ensureFirebaseSession(context)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch
            val callerUid = runCatching { FirebaseAuth.getInstance().currentUser?.uid }.getOrNull().orEmpty()
            val (resolvedCalleeKey, calleeUid) = resolveCallTargetIdentity(db, store, calleeKey)
            val now = System.currentTimeMillis()
            val docRef = db.collection(COL_CALLS).document(callId)
            val data = hashMapOf<String, Any>(
                "callId" to callId,
                "callerUid" to callerUid,
                "calleeUid" to calleeUid,
                "callerKey" to normalizeKey(callerKey),
                "callerName" to callerName.ifBlank { normalizeKey(callerKey) },
                "calleeKey" to resolvedCalleeKey.ifBlank { normalizeKey(calleeKey) },
                "isVideo" to isVideo,
                "video" to isVideo,
                "createdAt" to now,
                "updatedAt" to now
            )
            // Only mark initial status = "calling" once so we never overwrite ringing / answered / ended
            if (callDocInitLock.putIfAbsent(callId, true) == null) {
                data["status"] = "calling"
            }
            docRef.set(data, SetOptions.merge())
                .addOnFailureListener { e -> Log.w(TAG, "Call invite Firestore write failed: ${e.message}") }
        }
    }

    fun publishFirestoreCallOffer(
        context: Context,
        callId: String,
        callerKey: String,
        callerName: String,
        calleeKey: String,
        isVideo: Boolean,
        offerSdp: String,
        iceRestart: Boolean,
        forceRelay: Boolean = false
    ) {
        if (callId.isBlank() || offerSdp.isBlank() || !initIfConfigured(context)) return
        val store = AppStore.getInstance(context)
        syncScope.launch {
            ensureFirebaseSession(context)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch
            val callerUid = runCatching { FirebaseAuth.getInstance().currentUser?.uid }.getOrNull().orEmpty()
            val (resolvedCalleeKey, calleeUid) = resolveCallTargetIdentity(db, store, calleeKey)
            val docRef = db.collection(COL_CALLS).document(callId)
            val now = System.currentTimeMillis()
            val data = hashMapOf<String, Any>(
                "callId" to callId,
                "callerUid" to callerUid,
                "calleeUid" to calleeUid,
                "callerKey" to normalizeKey(callerKey),
                "callerName" to callerName.ifBlank { normalizeKey(callerKey) },
                "calleeKey" to resolvedCalleeKey.ifBlank { normalizeKey(calleeKey) },
                "isVideo" to isVideo,
                "video" to isVideo,
                "offerSdp" to offerSdp,
                "offerType" to "offer",
                "offerSeq" to now,
                "iceRestart" to iceRestart,
                "updatedAt" to now
            )
            if (forceRelay) data["forceRelay"] = true
            // Guarantee initial status = "calling" if offer arrives before invite write completes
            if (!iceRestart && callDocInitLock.putIfAbsent(callId, true) == null) {
                data["status"] = "calling"
                data["createdAt"] = now
            }
            docRef.set(data, SetOptions.merge())
                .addOnFailureListener { e -> Log.w(TAG, "Call offer Firestore write failed: ${e.message}") }
        }
    }

    fun publishFirestoreCallRestartRequest(
        context: Context,
        callId: String,
        forceRelay: Boolean = true
    ) {
        if (callId.isBlank() || !initIfConfigured(context)) return
        syncScope.launch {
            ensureFirebaseSession(context)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch
            val now = System.currentTimeMillis()
            db.collection(COL_CALLS).document(callId)
                .set(
                    hashMapOf(
                        "restartReqSeq" to now,
                        "forceRelay" to forceRelay,
                        "updatedAt" to now
                    ),
                    SetOptions.merge()
                )
                .addOnFailureListener { e -> Log.w(TAG, "Call restart req write failed: ${e.message}") }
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
            val calleeUid = runCatching { FirebaseAuth.getInstance().currentUser?.uid }.getOrNull().orEmpty()
            val now = System.currentTimeMillis()
            val docRef = db.collection(COL_CALLS).document(callId)
            val data = hashMapOf<String, Any>(
                "callId" to callId,
                "isVideo" to isVideo,
                "video" to isVideo,
                "answerSdp" to answerSdp,
                "answerType" to "answer",
                "answerSeq" to now,
                "status" to "answered",
                "updatedAt" to now
            )
            if (calleeUid.isNotBlank()) data["calleeUid"] = calleeUid
            docRef.set(data, SetOptions.merge())
                .addOnFailureListener { e -> Log.w(TAG, "Call answer Firestore write failed: ${e.message}") }
        }
    }

    fun publishFirestoreCallStatus(context: Context, callId: String, status: String) {
        if (callId.isBlank() || !initIfConfigured(context)) return
        syncScope.launch {
            ensureFirebaseSession(context)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch
            val docRef = db.collection(COL_CALLS).document(callId)
            val desiredRank = callStatusRank(status)
            db.runTransaction { tx ->
                val snap = tx.get(docRef)
                val curStatus = snap.getString("status").orEmpty()
                if (desiredRank >= callStatusRank(curStatus)) {
                    tx.set(
                        docRef,
                        hashMapOf("status" to status, "updatedAt" to System.currentTimeMillis()),
                        SetOptions.merge()
                    )
                }
                Unit
            }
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

    suspend fun fetchFirestoreCallDoc(context: Context, callId: String): FirestoreCallSnapshot? {
        if (callId.isBlank() || !initIfConfigured(context)) return null
        ensureFirebaseSession(context)
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return null
        val ref = db.collection(COL_CALLS).document(callId)
        val snap = withTimeoutOrNull(4000L) {
            suspendCancellableCoroutine<com.google.firebase.firestore.DocumentSnapshot?> { cont ->
                ref.get(Source.SERVER)
                    .addOnSuccessListener { d -> if (cont.isActive) cont.resume(d) }
                    .addOnFailureListener {
                        ref.get()
                            .addOnSuccessListener { cached -> if (cont.isActive) cont.resume(cached) }
                            .addOnFailureListener { if (cont.isActive) cont.resume(null) }
                    }
            }
        } ?: return null
        if (!snap.exists()) return null
        return FirestoreCallSnapshot(
            callId = callId,
            offerSdp = extractOfferSdpFromDoc(snap),
            answerSdp = extractAnswerSdpFromDoc(snap),
            status = snap.getString("status").orEmpty(),
            video = snap.getBoolean("isVideo") ?: snap.getBoolean("video") ?: false,
            forceRelay = snap.getBoolean("forceRelay") == true,
            callerKey = normalizeKey(snap.getString("callerKey").orEmpty()),
            callerName = snap.getString("callerName").orEmpty(),
            updatedAt = snap.getLong("updatedAt") ?: 0L
        )
    }

    suspend fun fetchFirestoreIceCandidates(
        context: Context,
        callId: String,
        isCaller: Boolean
    ): List<Triple<String, Int, String>> {
        if (callId.isBlank() || !initIfConfigured(context)) return emptyList()
        ensureFirebaseSession(context)
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return emptyList()
        val remoteSub = if (isCaller) SUBCOL_CALLEE_CANDS else SUBCOL_CALLER_CANDS
        val ref = db.collection(COL_CALLS).document(callId).collection(remoteSub)
        val docs = withTimeoutOrNull(3500L) {
            suspendCancellableCoroutine<List<com.google.firebase.firestore.DocumentSnapshot>> { cont ->
                ref.get(Source.SERVER)
                    .addOnSuccessListener { s -> if (cont.isActive) cont.resume(s.documents) }
                    .addOnFailureListener {
                        ref.get()
                            .addOnSuccessListener { c -> if (cont.isActive) cont.resume(c.documents) }
                            .addOnFailureListener { if (cont.isActive) cont.resume(emptyList()) }
                    }
            }
        }.orEmpty()
        return docs.mapNotNull { doc ->
            val cand = doc.getString("candidate").orEmpty()
            if (cand.isBlank()) null else Triple(
                doc.getString("sdpMid").orEmpty(),
                (doc.getLong("sdpMLineIndex") ?: 0L).toInt(),
                cand
            )
        }
    }

    fun listenFirestoreCallSession(
        context: Context,
        callId: String,
        isCaller: Boolean,
        onRemoteSdp: (type: String, sdp: String, seq: Long, video: Boolean, forceRelay: Boolean) -> Unit,
        onRemoteStatus: (status: String) -> Unit,
        onRemoteCandidate: (sdpMid: String, sdpMLineIndex: Int, candidate: String) -> Unit,
        onRemoteRestartRequest: (forceRelay: Boolean) -> Unit = {}
    ): CallSessionSubscription {
        val subscription = CallSessionSubscription()
        if (callId.isBlank() || !initIfConfigured(context)) return subscription

        syncScope.launch {
            ensureFirebaseSession(context)
            if (subscription.cancelled) return@launch
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch
            val callDoc = db.collection(COL_CALLS).document(callId)
            val seenCands = ConcurrentHashMap.newKeySet<String>()
            var lastOfferSeqSeen = 0L
            var lastAnswerSeqSeen = 0L
            var lastRestartReqSeqSeen = 0L

            subscription.add(runCatching {
                callDoc.addSnapshotListener { snap, err ->
                    if (err != null || snap == null || !snap.exists() || subscription.cancelled) return@addSnapshotListener
                    val status = snap.getString("status").orEmpty()
                    if (status.isNotEmpty()) onRemoteStatus(status)
                    val video = snap.getBoolean("isVideo") ?: snap.getBoolean("video") ?: false
                    val forceRelay = snap.getBoolean("forceRelay") == true
                    if (isCaller) {
                        val reqSeq = snap.getLong("restartReqSeq") ?: 0L
                        if (reqSeq > 0L && reqSeq != lastRestartReqSeqSeen) {
                            lastRestartReqSeqSeen = reqSeq
                            onRemoteRestartRequest(forceRelay)
                        }
                        val ansSdp = extractAnswerSdpFromDoc(snap)
                        val ansSeq = snap.getLong("answerSeq") ?: 1L
                        if (ansSdp.isNotEmpty() && ansSeq != lastAnswerSeqSeen) {
                            lastAnswerSeqSeen = ansSeq
                            onRemoteSdp("ANSWER", ansSdp, ansSeq, video, forceRelay)
                        }
                    } else {
                        val offerSdp = extractOfferSdpFromDoc(snap)
                        val offerSeq = snap.getLong("offerSeq") ?: 1L
                        if (offerSdp.isNotEmpty() && offerSeq != lastOfferSeqSeen) {
                            lastOfferSeqSeen = offerSeq
                            onRemoteSdp("OFFER", offerSdp, offerSeq, video, forceRelay)
                        }
                    }
                }
            }.getOrNull())

            val remoteSub = if (isCaller) SUBCOL_CALLEE_CANDS else SUBCOL_CALLER_CANDS
            subscription.add(runCatching {
                callDoc.collection(remoteSub).addSnapshotListener { snap, err ->
                    if (err != null || snap == null || subscription.cancelled) return@addSnapshotListener
                    for (doc in snap.documents) {
                        if (!seenCands.add(doc.id)) continue
                        val cand = doc.getString("candidate").orEmpty()
                        if (cand.isNotEmpty()) {
                            val mid = doc.getString("sdpMid").orEmpty()
                            val idx = (doc.getLong("sdpMLineIndex") ?: 0L).toInt()
                            onRemoteCandidate(mid, idx, cand)
                        }
                    }
                }
            }.getOrNull())

            // Perform one immediate server read so late-bound clients never miss pre-existing SDP/ICE
            val initialDoc = fetchFirestoreCallDoc(context, callId)
            if (initialDoc != null && !subscription.cancelled) {
                if (initialDoc.status.isNotEmpty()) onRemoteStatus(initialDoc.status)
                if (isCaller && initialDoc.answerSdp.isNotEmpty() && lastAnswerSeqSeen == 0L) {
                    lastAnswerSeqSeen = 1L
                    onRemoteSdp("ANSWER", initialDoc.answerSdp, 1L, initialDoc.video, initialDoc.forceRelay)
                } else if (!isCaller && initialDoc.offerSdp.isNotEmpty() && lastOfferSeqSeen == 0L) {
                    lastOfferSeqSeen = 1L
                    onRemoteSdp("OFFER", initialDoc.offerSdp, 1L, initialDoc.video, initialDoc.forceRelay)
                }
            }
            fetchFirestoreIceCandidates(context, callId, isCaller).forEach { (mid, idx, cand) ->
                if (!subscription.cancelled && seenCands.add("$mid|$idx|$cand")) {
                    onRemoteCandidate(mid, idx, cand)
                }
            }
        }
        return subscription
    }

    fun cleanupFirestoreCall(context: Context, callId: String, finalStatus: String = "ended") {
        if (callId.isBlank() || !initIfConfigured(context)) return
        syncScope.launch {
            ensureFirebaseSession(context)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch
            val callDoc = db.collection(COL_CALLS).document(callId)
            val resolvedStatus = finalStatus.ifBlank { "ended" }
            runCatching {
                db.runTransaction { tx ->
                    val snap = tx.get(callDoc)
                    val curStatus = snap.getString("status").orEmpty()
                    val nextStatus = if (callStatusRank(curStatus) >= 5) curStatus else resolvedStatus
                    tx.set(
                        callDoc,
                        hashMapOf("status" to nextStatus, "updatedAt" to System.currentTimeMillis()),
                        SetOptions.merge()
                    )
                    Unit
                }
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

    fun syncMissingPeerDisplayNames(context: Context, store: AppStore) {
        if (!store.isSignedIn || !initIfConfigured(context)) return
        val candidates = store.getPeers().filter { p ->
            !p.isGroup &&
                p.canonicalConversationKey() != AppStore.SAVED_MESSAGES_KEY &&
                DisplayNameUtils.needsCloudNameRefresh(p.name, p.username.ifBlank { p.canonicalConversationKey() })
        }
        if (candidates.isEmpty()) return
        syncScope.launch {
            ensureFirebaseSession(context)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch
            for (p in candidates.take(25)) {
                val ck = p.canonicalConversationKey()
                if (!syncedDisplayNameKeys.add(ck)) continue
                val resolved = resolveUserDocInfo(db, store, p.username.ifBlank { ck }, p.userId, p.id)
                val docSnap = withTimeoutOrNull(2500L) {
                    suspendCancellableCoroutine<com.google.firebase.firestore.DocumentSnapshot?> { cont ->
                        db.collection(COL_USERS).document(resolved.docId).get()
                            .addOnSuccessListener { d -> if (cont.isActive) cont.resume(d) }
                            .addOnFailureListener { if (cont.isActive) cont.resume(null) }
                    }
                } ?: continue
                if (!docSnap.exists()) continue
                val realName = DisplayNameUtils.cleanNonAtName(docSnap.getString("displayName").orEmpty())
                val uname = normalizeKey(docSnap.getString("username").orEmpty().ifBlank { resolved.canonicalUsername })
                val uid = docSnap.getString("displayId").orEmpty().ifBlank { docSnap.getString("userId").orEmpty() }.trim()
                val did = docSnap.getString("deviceId").orEmpty().ifBlank { p.id }
                val pub = docSnap.getString("publicKey").orEmpty()
                val bio = docSnap.getString("bio").orEmpty()
                val updatedPeer = p.copy(
                    id = did.ifBlank { p.id },
                    name = DisplayNameUtils.pickBetterDisplayName(p.name, realName, uname),
                    username = uname.ifBlank { p.username },
                    userId = AppStore.preferSequentialUid(p.userId, uid),
                    publicKeyBase64 = pub.ifBlank { p.publicKeyBase64 },
                    bio = bio.ifBlank { p.bio }
                )
                store.upsertPeer(updatedPeer)
                if (uname.isNotEmpty() && realName.isNotEmpty()) {
                    store.upsertDiscoverUser(
                        DiscoverUser(
                            deviceId = did.ifBlank { uname },
                            username = uname,
                            userId = AppStore.preferSequentialUid(p.userId, uid),
                            name = realName,
                            bio = bio,
                            publicKey = pub
                        )
                    )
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
                        name = DisplayNameUtils.resolveDisplayTitle(
                            "",
                            doc.getString("displayName").orEmpty(),
                            uname
                        ),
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
        if (!initIfConfigured(context)) return Result.failure(IllegalStateException("Firebase not initialized"))
        if (!ensureFirebaseSession(context)) {
            return Result.failure(
                IllegalStateException("Auth failed: ${lastAuthError ?: "Firebase Auth session unavailable"}")
            )
        }
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull()
            ?: return Result.failure(IllegalStateException("Firestore unavailable"))
        val myKey = normalizeKey(store.username)
        val friendDoc = resolveUserDocInfo(db, store, entry.username.ifBlank { entry.id }, entry.userId, entry.peerId)
        val friendKey = friendDoc.canonicalUsername.ifBlank { friendDoc.docId }
        if (myKey.isEmpty() || friendKey.isEmpty() || friendDoc.docId.isEmpty()) {
            return Result.failure(IllegalStateException("Invalid user key"))
        }

        val resolvedFriendUid = friendDoc.displayId.ifBlank { entry.userId }
        val now = System.currentTimeMillis()
        val myUserDoc = db.collection(COL_USERS).document(myKey)
        val friendUserDoc = db.collection(COL_USERS).document(friendDoc.docId)
        val batch = db.batch()
        val friendExisting = store.getPeerByAnyId(friendKey)
        val friendDisc = store.getDiscoverUsers().firstOrNull { normalizeKey(it.username) == friendKey }
        val resolvedFriendDisplayName = DisplayNameUtils.resolveDisplayTitle(
            "",
            DisplayNameUtils.pickBetterDisplayName(
                friendExisting?.name.orEmpty(),
                DisplayNameUtils.pickBetterDisplayName(entry.name, friendDisc?.name.orEmpty(), friendKey),
                friendKey
            ),
            friendKey
        )
        batch.set(
            myUserDoc.collection(SUBCOL_FRIENDS).document(friendKey),
            hashMapOf(
                "uid" to resolvedFriendUid,
                "friendKey" to friendKey,
                "deviceId" to entry.peerId,
                "displayName" to resolvedFriendDisplayName,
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
        // Atomically delete ALL possible incoming/sent request doc IDs on both sides so it never resurfaces.
        val incomingDeleteIds = listOf(friendKey, friendDoc.docId, entry.id, entry.userId, entry.peerId)
            .map { it.trim() }.filter { it.isNotBlank() }.distinct()
        incomingDeleteIds.forEach { dId ->
            batch.delete(myUserDoc.collection(SUBCOL_FRIEND_REQUESTS).document(dId))
            batch.delete(myUserDoc.collection(SUBCOL_SENT_REQUESTS).document(dId))
        }
        val senderDeleteIds = listOf(myKey, store.userId, store.deviceId)
            .map { it.trim() }.filter { it.isNotBlank() }.distinct()
        senderDeleteIds.forEach { sId ->
            batch.delete(friendUserDoc.collection(SUBCOL_SENT_REQUESTS).document(sId))
            batch.delete(friendUserDoc.collection(SUBCOL_FRIEND_REQUESTS).document(sId))
        }
        batch.delete(myUserDoc.collection(SUBCOL_MESSAGE_REQUESTS).document(friendKey))

        return awaitFirestoreWrite(batch.commit(), "Confirm friend request")
    }

    suspend fun deleteFriendRequestInFirestore(
        context: Context,
        store: AppStore,
        senderKeyRaw: String,
        isOutgoing: Boolean
    ): Result<Unit> {
        if (!initIfConfigured(context)) return Result.success(Unit)
        if (!ensureFirebaseSession(context)) {
            return Result.failure(
                IllegalStateException("Auth failed: ${lastAuthError ?: "Firebase Auth session unavailable"}")
            )
        }
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull()
            ?: return Result.failure(IllegalStateException("Firestore unavailable"))
        val myKey = normalizeKey(store.username)
        val otherDoc = resolveUserDocInfo(db, store, senderKeyRaw, "", senderKeyRaw)
        val otherKey = otherDoc.canonicalUsername.ifBlank { normalizeKey(senderKeyRaw) }
        if (myKey.isEmpty() || otherKey.isEmpty()) return Result.success(Unit)

        val batch = db.batch()
        val myUserDoc = db.collection(COL_USERS).document(myKey)
        val otherUserDoc = db.collection(COL_USERS).document(otherDoc.docId.ifBlank { otherKey })
        if (isOutgoing) {
            batch.delete(otherUserDoc.collection(SUBCOL_FRIEND_REQUESTS).document(myKey))
            batch.delete(myUserDoc.collection(SUBCOL_SENT_REQUESTS).document(otherKey))
            if (otherDoc.docId.isNotBlank() && otherDoc.docId != otherKey) {
                batch.delete(myUserDoc.collection(SUBCOL_SENT_REQUESTS).document(otherDoc.docId))
            }
        } else {
            val delIds = listOf(otherKey, otherDoc.docId, senderKeyRaw.trim()).filter { it.isNotBlank() }.distinct()
            delIds.forEach { dId ->
                batch.delete(myUserDoc.collection(SUBCOL_FRIEND_REQUESTS).document(dId))
            }
            batch.delete(otherUserDoc.collection(SUBCOL_SENT_REQUESTS).document(myKey))
        }
        return awaitFirestoreWrite(batch.commit(), if (isOutgoing) "Cancel request" else "Delete friend request")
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
     * One-time Owner migration (`system/counters.migrationV1Done`):
     * - Locks Owner (@alaminislam3829) to `displayId = "0000000001"` (`displayIdNum = 1`).
     * - Fetches live `users` collection from `Source.SERVER` (never silently marks done offline).
     * - Separates users who already have valid 10-digit UIDs (`>= 51`) from unmigrated legacy accounts.
     * - Sorts unmigrated accounts by `createdAt` ascending and assigns `0000000051+` sequentially.
     * - Updates both Firestore (`userId`, `displayId`, `displayIdNum`, `system/counters`) and local caches.
     */
    suspend fun migrateExistingUsersToSequentialIds(
        context: Context,
        store: AppStore,
        onlyIfNeeded: Boolean = false
    ): Result<UidMigrationSummary> {
        if (!store.isOwner) {
            return Result.failure(SecurityException("Only Owner can migrate existing UIDs"))
        }
        if (!initIfConfigured(context)) {
            return Result.failure(IllegalStateException("Firebase not initialized"))
        }
        if (!ensureFirebaseSession(context)) {
            return Result.failure(
                IllegalStateException("Auth required: ${lastAuthError ?: "Firebase Auth session unavailable"}")
            )
        }
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull()
            ?: return Result.failure(IllegalStateException("Firestore unavailable"))

        val counterRef = db.collection(COL_SYSTEM).document(DOC_COUNTERS)
        val counterSnap = withTimeoutOrNull(7000L) {
            suspendCancellableCoroutine<com.google.firebase.firestore.DocumentSnapshot?> { cont ->
                counterRef.get(Source.SERVER)
                    .addOnSuccessListener { s -> if (cont.isActive) cont.resume(s) }
                    .addOnFailureListener {
                        counterRef.get()
                            .addOnSuccessListener { cached -> if (cont.isActive) cont.resume(cached) }
                            .addOnFailureListener { if (cont.isActive) cont.resume(null) }
                    }
            }
        }
        val currentCounter = counterSnap?.getLong(FIELD_LAST_USER_ID) ?: AppStore.RESERVED_UID_MAX
        val migrationAlreadyDone = counterSnap?.getBoolean(FIELD_MIGRATION_V1_DONE) == true
        if (onlyIfNeeded && migrationAlreadyDone && counterSnap?.metadata?.isFromCache != true) {
            return Result.success(
                UidMigrationSummary(
                    migratedCount = 0,
                    highestCounterNum = maxOf(currentCounter, AppStore.RESERVED_UID_MAX),
                    alreadyDoneFlag = true
                )
            )
        }

        val usersSnap = withTimeoutOrNull(14_000L) {
            suspendCancellableCoroutine<com.google.firebase.firestore.QuerySnapshot?> { cont ->
                db.collection(COL_USERS).get(Source.SERVER)
                    .addOnSuccessListener { s -> if (cont.isActive) cont.resume(s) }
                    .addOnFailureListener { e ->
                        Log.w(TAG, "Server users fetch failed during migration: ${e.message}")
                        if (cont.isActive) cont.resume(null)
                    }
            }
        } ?: return Result.failure(IllegalStateException("Could not fetch live Firestore users (check internet/rules)"))

        val usedNums = mutableSetOf(1L)
        var maxAssignedNum = AppStore.RESERVED_UID_MAX
        val updates = mutableListOf<Pair<com.google.firebase.firestore.DocumentReference, Map<String, Any>>>()
        val legacyDocs = mutableListOf<Triple<String, Long, com.google.firebase.firestore.DocumentSnapshot>>()
        val allUidMappings = mutableMapOf<String, String>()

        for (doc in usersSnap.documents) {
            val uname = normalizeKey(doc.getString("username").orEmpty().ifBlank { doc.id })
            if (uname.equals(AppStore.OWNER_USERNAME, ignoreCase = true)) {
                val curUid = doc.getString("userId").orEmpty()
                val curDisp = doc.getString("displayId").orEmpty()
                val curNum = doc.getLong("displayIdNum") ?: 0L
                allUidMappings[uname] = AppStore.OWNER_USER_ID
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
                if (uname.isNotEmpty()) allUidMappings[uname] = candidate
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
        var nextNum = maxOf(AppStore.RESERVED_UID_MAX, maxAssignedNum)
        var firstAssigned = ""
        var lastAssigned = ""

        for ((uname, _, doc) in sortedLegacy) {
            nextNum += 1L
            while (usedNums.contains(nextNum) || nextNum <= AppStore.RESERVED_UID_MAX) {
                nextNum += 1L
            }
            usedNums.add(nextNum)
            val padded = AppStore.formatSequentialUid(nextNum)
            if (firstAssigned.isEmpty()) firstAssigned = padded
            lastAssigned = padded
            if (uname.isNotEmpty()) allUidMappings[uname] = padded
            updates.add(
                doc.reference to hashMapOf(
                    "userId" to padded,
                    "displayId" to padded,
                    "displayIdNum" to nextNum
                )
            )
            val did = doc.getString("deviceId").orEmpty().ifBlank { uname }
            if (uname.isNotEmpty() && !uname.equals(store.username, true) && did != store.deviceId) {
                store.upsertDiscoverUser(
                    DiscoverUser(
                        deviceId = did,
                        username = uname,
                        userId = padded,
                        name = DisplayNameUtils.resolveDisplayTitle(
                            "",
                            doc.getString("displayName").orEmpty(),
                            uname
                        ),
                        bio = doc.getString("bio").orEmpty(),
                        publicKey = doc.getString("publicKey").orEmpty(),
                        lastSeen = doc.getLong("lastSeen") ?: 0L,
                        createdAt = doc.getLong("createdAt") ?: 0L,
                        requestPrivacy = doc.getString("requestPrivacy").orEmpty().ifBlank { RequestPrivacy.EVERYONE.code }
                    )
                )
            }
        }

        val targetCounter = maxOf(nextNum, maxAssignedNum, AppStore.RESERVED_UID_MAX)
        updates.add(
            counterRef to hashMapOf(
                FIELD_LAST_USER_ID to targetCounter,
                FIELD_MIGRATION_V1_DONE to true,
                "reservedUntil" to AppStore.RESERVED_UID_MAX,
                "ownerUserId" to AppStore.OWNER_USER_ID,
                "updatedAt" to System.currentTimeMillis()
            )
        )

        var committed = 0
        for (chunk in updates.chunked(400)) {
            val b = db.batch()
            chunk.forEach { (ref, map) -> b.set(ref, map, SetOptions.merge()) }
            val commitOutcome = withTimeoutOrNull(10_000L) {
                suspendCancellableCoroutine<Result<Unit>> { cont ->
                    b.commit()
                        .addOnSuccessListener { if (cont.isActive) cont.resume(Result.success(Unit)) }
                        .addOnFailureListener { e ->
                            if (cont.isActive) {
                                cont.resume(Result.failure(IllegalStateException(formatFirestoreError(e, "Batch commit failed"))))
                            }
                        }
                }
            } ?: Result.failure(IllegalStateException("Batch commit timed out after $committed updates"))
            if (commitOutcome.isFailure) {
                return Result.failure(commitOutcome.exceptionOrNull()!!)
            }
            committed += chunk.size
        }

        if (allUidMappings.isNotEmpty()) {
            store.applyCloudUidUpdates(allUidMappings)
        }
        return Result.success(
            UidMigrationSummary(
                migratedCount = sortedLegacy.size,
                firstAssignedUid = firstAssigned,
                lastAssignedUid = lastAssigned,
                highestCounterNum = targetCounter,
                alreadyDoneFlag = sortedLegacy.isEmpty()
            )
        )
    }

    fun stopListeners() {
        runCatching { usersReg?.remove() }
        runCatching { rosterReg?.remove() }
        runCatching { verifiedReg?.remove() }
        runCatching { mailboxUsernameReg?.remove() }
        runCatching { mailboxUidReg?.remove() }
        runCatching { friendRequestsReg?.remove() }
        runCatching { sentRequestsReg?.remove() }
        runCatching { followersReg?.remove() }
        runCatching { followingReg?.remove() }
        runCatching { friendsReg?.remove() }
        runCatching { messageRequestsReg?.remove() }
        runCatching { incomingCallsReg?.remove() }
        runCatching { incomingCallsByUidReg?.remove() }
        usersReg = null
        rosterReg = null
        verifiedReg = null
        mailboxUsernameReg = null
        mailboxUidReg = null
        friendRequestsReg = null
        sentRequestsReg = null
        followersReg = null
        followingReg = null
        friendsReg = null
        messageRequestsReg = null
        incomingCallsReg = null
        incomingCallsByUidReg = null
        syncedCloudFriendKeys.clear()
        syncedDisplayNameKeys.clear()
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
