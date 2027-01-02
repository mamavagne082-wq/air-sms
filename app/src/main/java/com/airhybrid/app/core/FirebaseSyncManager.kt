package com.airhybrid.app.core

import android.content.Context
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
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
import kotlin.coroutines.resume

/**
 * Firebase Cloud Sync + Auth + FCM registration manager.
 *
 * Works alongside MQTT-over-WSS & offline mesh:
 * - Firestore `users/{username}` syncs public @username, 6-digit ID, display name, bio,
 *   publicKey & FCM token (STRICT PRIVACY: never stores Gmail or phone numbers).
 * - Firestore `app_config/staff_roster` mirrors Owner-signed Admin/Moderator roster.
 * - Firestore `mailboxes/{target}/packets` stores encrypted `HybridPacket` envelopes when
 *   recipients are in Doze or killed with sticky background notification OFF.
 */
object FirebaseSyncManager {

    private const val TAG = "FirebaseSync"
    private const val COL_USERS = "users"
    private const val COL_MAILBOXES = "mailboxes"
    private const val SUBCOL_PACKETS = "packets"
    private const val COL_APP_CONFIG = "app_config"
    private const val DOC_STAFF_ROSTER = "staff_roster"
    private const val DOC_VERIFIED_GRANTS = "verified_grants"

    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val authMutex = Mutex()

    @Volatile
    private var initialized = false

    private var usersReg: ListenerRegistration? = null
    private var rosterReg: ListenerRegistration? = null
    private var verifiedReg: ListenerRegistration? = null
    private var mailboxUsernameReg: ListenerRegistration? = null
    private var mailboxUidReg: ListenerRegistration? = null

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

    fun syncProfileToCloud(context: Context, store: AppStore) {
        if (!store.isSignedIn || !initIfConfigured(context)) return
        val uname = normalizeKey(store.username)
        if (uname.isEmpty()) return
        syncScope.launch {
            ensureFirebaseSession(context)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch
            val doc = hashMapOf<String, Any>(
                "username" to uname,
                "userId" to store.userId,
                "deviceId" to store.deviceId,
                "displayName" to store.displayName,
                "bio" to store.aboutStatus.take(120),
                "publicKey" to store.publicKeyBase64,
                "role" to store.myStaffRole().name,
                "lastSeen" to System.currentTimeMillis(),
                "createdAt" to store.accountCreatedAtMs
            )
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
        onVerifiedGrantsJson: (String) -> Unit = {}
    ) {
        if (!store.isSignedIn || !initIfConfigured(context)) return
        stopListeners()

        syncScope.launch {
            ensureFirebaseSession(context)
            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch

            // 1. Live Discover Directory sync
            usersReg = runCatching {
                db.collection(COL_USERS)
                    .limit(200)
                    .addSnapshotListener { snap, err ->
                        if (err != null || snap == null) return@addSnapshotListener
                        for (doc in snap.documents) {
                            val uname = doc.getString("username")?.trim()?.lowercase().orEmpty()
                            val did = doc.getString("deviceId")?.trim().orEmpty()
                            if (uname.isEmpty() || did == store.deviceId || uname.equals(store.username, true)) {
                                continue
                            }
                            val uid = doc.getString("userId").orEmpty()
                            val name = doc.getString("displayName").orEmpty().ifBlank { uname }
                            val bio = doc.getString("bio").orEmpty()
                            val pub = doc.getString("publicKey").orEmpty()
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
                                createdAt = createdAt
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
            }
            val uid = normalizeKey(store.userId)
            if (uid.isNotEmpty() && uid != uname) {
                mailboxUidReg = attachMailboxListener(db, uid, onPacketReceived)
            }
        }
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

    fun stopListeners() {
        runCatching { usersReg?.remove() }
        runCatching { rosterReg?.remove() }
        runCatching { verifiedReg?.remove() }
        runCatching { mailboxUsernameReg?.remove() }
        runCatching { mailboxUidReg?.remove() }
        usersReg = null
        rosterReg = null
        verifiedReg = null
        mailboxUsernameReg = null
        mailboxUidReg = null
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
