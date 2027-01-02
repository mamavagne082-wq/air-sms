package com.airhybrid.app.service

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import com.airhybrid.app.CallActivity
import com.airhybrid.app.MainActivity
import com.airhybrid.app.R
import com.airhybrid.app.core.AccountEnforcement
import com.airhybrid.app.core.AppStore
import com.airhybrid.app.core.AutoRoutingEngine
import com.airhybrid.app.core.ChatMessage
import com.airhybrid.app.core.ChunkManager
import com.airhybrid.app.core.CloudflareTurnProvider
import com.airhybrid.app.core.CryptoManager
import com.airhybrid.app.core.DtnRelayBuffer
import com.airhybrid.app.core.EnforcementAction
import com.airhybrid.app.core.FirebaseSyncManager
import com.airhybrid.app.core.FriendRequestEntry
import com.airhybrid.app.core.HybridPacket
import com.airhybrid.app.core.MessageStatus
import com.airhybrid.app.core.ModerationReport
import com.airhybrid.app.core.NetworkMonitor
import com.airhybrid.app.core.PacketType
import com.airhybrid.app.core.Peer
import com.airhybrid.app.core.RouteMode
import com.airhybrid.app.core.StaffRole
import com.airhybrid.app.core.StrangerMatchEngine
import com.airhybrid.app.core.VerifiedGrant
import com.airhybrid.app.core.VerifiedPlan
import com.airhybrid.app.transports.LanTransport
import com.airhybrid.app.transports.MeshRelayManager
import com.airhybrid.app.transports.MeshTransport
import com.airhybrid.app.transports.OnlineTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Lightweight background Foreground Service acting as the invisible hybrid transport anchor
 * and blind E2EE relay node.
 *
 * Blind relay guarantees:
 * - Relayed packets addressed to other devices are NEVER decrypted.
 * - Relayed packets are NEVER persisted to disk.
 * - Relayed packets NEVER generate notifications or appear in UI.
 * - Relayed packets are deleted from the ephemeral RAM cache immediately after forwarding/expiry.
 */
class RelayService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): RelayService = this@RelayService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var store: AppStore
        private set
    lateinit var networkMonitor: NetworkMonitor
        private set
    lateinit var onlineTransport: OnlineTransport
        private set
    lateinit var lanTransport: LanTransport
        private set
    lateinit var meshRelayManager: MeshRelayManager
        private set
    lateinit var meshTransport: MeshTransport
        private set
    lateinit var dtnBuffer: DtnRelayBuffer
        private set
    lateinit var routingEngine: AutoRoutingEngine
        private set
    lateinit var strangerEngine: StrangerMatchEngine
        private set

    // Ephemeral blind-relay RAM cache only; wiped immediately once forwarded or expired.
    private val ephemeralRelayCache = ConcurrentHashMap<String, RelayEntry>()
    private var relayWakeLock: PowerManager.WakeLock? = null
    private var incomingRingtone: Ringtone? = null
    private var incomingMediaPlayer: MediaPlayer? = null
    private var incomingVibrator: Vibrator? = null
    private var incomingRingTimeoutJob: Job? = null
    private val seenCallOfferIds = ConcurrentHashMap<String, Long>()
    private val endedCallIds = ConcurrentHashMap<String, Long>()
    private val seenSosIds = ConcurrentHashMap<String, Long>()
    private val pendingOfferSignalsByCallId = ConcurrentHashMap<String, String>()
    private val pendingAnswerSignalsByCallId = ConcurrentHashMap<String, String>()
    private val pendingIceCandidatesByCallId = ConcurrentHashMap<String, MutableList<String>>()

    sealed class CallEvent {
        data class Ringing(val convKey: String, val callId: String, val route: RouteMode) : CallEvent()
        data class Accepted(val convKey: String, val callId: String, val route: RouteMode) : CallEvent()
        data class P2pEndpoint(val convKey: String, val callId: String, val ip: String, val port: Int) : CallEvent()
        data class Ping(val convKey: String, val callId: String) : CallEvent()
        data class Ended(val convKey: String, val callId: String, val action: String) : CallEvent()
    }

    private val _callEvents = MutableSharedFlow<CallEvent>(replay = 6, extraBufferCapacity = 32)
    val callEvents: SharedFlow<CallEvent> = _callEvents.asSharedFlow()

    // Events for bound UI (only packets addressed to THIS device owner!)
    private val _incomingMessages = MutableSharedFlow<ChatMessage>(extraBufferCapacity = 32)
    val incomingMessages: SharedFlow<ChatMessage> = _incomingMessages.asSharedFlow()

    private val _peerUpdates = MutableSharedFlow<Peer>(extraBufferCapacity = 32)
    val peerUpdates: SharedFlow<Peer> = _peerUpdates.asSharedFlow()

    private val _roleAppointedEvents = MutableSharedFlow<StaffRole>(extraBufferCapacity = 8)
    val roleAppointedEvents: SharedFlow<StaffRole> = _roleAppointedEvents.asSharedFlow()

    private val _callSignals = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 64)
    val callSignals: SharedFlow<Pair<String, String>> = _callSignals.asSharedFlow()

    private val _callMediaFrames = MutableSharedFlow<ByteArray>(extraBufferCapacity = 64)
    val callMediaFrames: SharedFlow<ByteArray> = _callMediaFrames.asSharedFlow()

    private val _deliveryAcks = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 32)
    val deliveryAcks: SharedFlow<Pair<String, String>> = _deliveryAcks.asSharedFlow()

    private val _messageUpdates = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val messageUpdates: SharedFlow<String> = _messageUpdates.asSharedFlow()

    private val _scanStatus = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val scanStatus: SharedFlow<String> = _scanStatus.asSharedFlow()

    data class PeerPresenceState(
        val online: Boolean,
        val lastSeenMs: Long
    )

    private val _peerPresence = kotlinx.coroutines.flow.MutableStateFlow<Map<String, PeerPresenceState>>(emptyMap())
    val peerPresenceFlow: StateFlow<Map<String, PeerPresenceState>> = _peerPresence

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val ackDispatcher = Dispatchers.IO.limitedParallelism(2)

    data class ActiveCallState(
        val peerId: String,
        val peerName: String,
        val isVideo: Boolean,
        val isIncoming: Boolean,
        val connected: Boolean = false,
        val callId: String = ""
    )

    private val _activeCall = kotlinx.coroutines.flow.MutableStateFlow<ActiveCallState?>(null)
    val activeCall: StateFlow<ActiveCallState?> = _activeCall

    private val _typingPeers = kotlinx.coroutines.flow.MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val typingPeers: StateFlow<Map<String, Boolean>> = _typingPeers
    private val typingTimeoutJobs = ConcurrentHashMap<String, Job>()

    private fun setPeerTyping(convKey: String, typing: Boolean) {
        typingTimeoutJobs.remove(convKey)?.cancel()
        val next = _typingPeers.value.toMutableMap()
        if (typing) {
            next[convKey] = true
            typingTimeoutJobs[convKey] = serviceScope.launch {
                delay(4000L)
                val cleaned = _typingPeers.value.toMutableMap()
                cleaned.remove(convKey)
                _typingPeers.value = cleaned
            }
        } else {
            next.remove(convKey)
        }
        _typingPeers.value = next
    }

    fun setActiveCall(state: ActiveCallState?) {
        _activeCall.value = state
    }

    val activeRoute: StateFlow<RouteMode>
        get() = routingEngine.activeRoute

    @Volatile
    var activeChatPeerId: String? = null

    private var started = false

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        store = AppStore.getInstance(this)
        store.runStartupMigrationIfNeeded()
        dtnBuffer = DtnRelayBuffer(this)
        networkMonitor = NetworkMonitor(this)

        onlineTransport = OnlineTransport(
            localDeviceId = store.deviceId,
            localUsername = { store.username },
            localUserId = { store.userId },
            localEmail = { store.userEmail },
            localDisplayName = { store.displayName },
            localBio = { store.aboutStatus },
            localPublicKey = { store.publicKeyBase64 },
            localAccountCreatedAt = { store.accountCreatedAtMs },
            isStaff = { store.hasStaffAccess },
            onPacketReceived = { packet ->
                routingEngine.onIncomingPacket(packet, RouteMode.ONLINE)
            },
            onCallMediaReceived = { frame ->
                _callMediaFrames.tryEmit(frame)
            },
            onDirectoryUserReceived = { user ->
                store.upsertDiscoverUser(user)
                // Keep known peer publicKey/name updated for instant ECDH & delivery
                val known = store.getPeerByAnyId(user.username) ?: store.getPeerByAnyId(user.deviceId)
                val updated = Peer(
                    id = user.deviceId,
                    name = user.name.ifBlank { known?.name ?: user.username },
                    username = user.username,
                    userId = user.userId.ifBlank { known?.userId.orEmpty() },
                    lastSeen = user.lastSeen,
                    route = RouteMode.ONLINE,
                    publicKeyBase64 = user.publicKey.ifBlank { known?.publicKeyBase64.orEmpty() },
                    bio = user.bio,
                    isAccepted = known?.isAccepted == true
                )
                if (updated.isAccepted) store.upsertPeer(updated) else store.upsertKnownPeerOnly(updated)
            },
            onConnectedCallback = {
                serviceScope.launch {
                    if (store.isOwner) {
                        syncMasterStaffRosterIfOwner()
                        syncVerifiedGrantsIfOwner()
                    }
                    CloudflareTurnProvider.prefetchAsync(serviceScope)
                    if (store.isSignedIn) {
                        FirebaseSyncManager.syncProfileToCloud(this@RelayService, store)
                        FirebaseSyncManager.pullCloudMailboxNow(this@RelayService, store) { pkt, isDirect ->
                            routingEngine.onIncomingPacket(pkt, RouteMode.ONLINE, isDirect)
                        }
                    }
                    meshRelayManager.onInternetRestoredBridge()
                    flushPendingAndDtnQueue()
                    runCatching {
                        onlineTransport.fetchCustomRelayUsers().forEach { store.upsertDiscoverUser(it) }
                    }
                }
            },
            onDirectPacketReceived = { packet, isDirectMailbox ->
                routingEngine.onIncomingPacket(packet, RouteMode.ONLINE, isDirectMailbox)
            },
            onPresenceReceived = { token, isOnline, ts ->
                updatePeerPresence(token, isOnline, ts)
            },
            onStrangerQueueMessage = { json ->
                if (::strangerEngine.isInitialized) strangerEngine.onQueueMessage(json)
            },
            onStrangerSessionMessage = { sid, json ->
                if (::strangerEngine.isInitialized) strangerEngine.onSessionMessage(sid, json)
            },
            onAdminRolePacket = { json ->
                handleIncomingAdminRolePacket(json)
            },
            onVerifiedGrantsPacket = { json ->
                handleIncomingVerifiedGrantsPacket(json)
            },
            onAdminBanPacket = { json ->
                handleIncomingAdminBanPacket(json)
            },
            onAdminReportPacket = { json ->
                handleIncomingAdminReportPacket(json)
            }
        )

        lanTransport = LanTransport(
            context = this,
            localDeviceId = store.deviceId,
            localDisplayName = { store.displayName },
            localUsername = { store.username },
            localEmail = { store.userEmail },
            localUserId = { store.userId },
            localPublicKey = store.publicKeyBase64,
            onPeerDiscovered = { peer -> handleDiscoveredPeer(peer) },
            onPacketReceived = { packet ->
                routingEngine.onIncomingPacket(packet, RouteMode.LAN)
            }
        )

        meshRelayManager = MeshRelayManager(
            context = this,
            localDeviceId = store.deviceId,
            localUsername = { store.username },
            localUserId = { store.userId },
            localDisplayName = { store.displayName },
            networkMonitor = networkMonitor,
            onPeerDiscovered = { peer -> handleDiscoveredPeer(peer) },
            onPacketForLocalCheck = { packet, route ->
                routingEngine.onIncomingPacket(packet, route)
            },
            onBridgeToCloud = { packet, targets ->
                if (!networkMonitor.hasInternet()) {
                    false
                } else {
                    val allTargets = (listOf(packet.receiverId) + targets + resolveWireTargets(packet.receiverId))
                        .filter { it.isNotBlank() && it != HybridPacket.BROADCAST_RECEIVER }
                        .distinct()
                    FirebaseSyncManager.pushPacketToCloudMailbox(this@RelayService, allTargets, packet)
                    val wsOk = runCatching { onlineTransport.sendViaWebSocketOnly(packet, allTargets) }.getOrDefault(false)
                    wsOk || FirebaseSyncManager.initIfConfigured(this@RelayService)
                }
            }
        )

        meshTransport = MeshTransport(
            context = this,
            localDeviceId = store.deviceId,
            localDisplayName = { store.displayName },
            onPeerDiscovered = { peer -> handleDiscoveredPeer(peer) },
            onPacketReceived = { packet ->
                routingEngine.onIncomingPacket(packet, RouteMode.MESH)
            },
            onP2pStatusChanged = { msg -> _scanStatus.tryEmit(msg) }
        )

        routingEngine = AutoRoutingEngine(
            localDeviceId = store.deviceId,
            localDisplayName = { store.displayName },
            localUsername = { store.username },
            localEmail = { store.userEmail },
            localUserId = { store.userId },
            localPublicKey = store.publicKeyBase64,
            networkMonitor = networkMonitor,
            offlineModeEnabled = { store.offlineModeEnabled },
            onlineTransport = onlineTransport,
            lanTransport = lanTransport,
            meshRelayManager = meshRelayManager,
            meshTransport = meshTransport,
            dtnBuffer = dtnBuffer,
            isPeerBlocked = { peerId -> store.isBlocked(peerId) },
            keyProvider = { peerId, pubOverride -> store.deriveSessionKey(peerId, pubOverride) },
            onPacketForMe = { packet, decryptedBytes, route ->
                handlePacketForMe(packet, decryptedBytes, route)
            },
            onBlindRelayPacket = { packet ->
                handleBlindRelay(packet)
            },
            onCloudMirrorPacket = { packet, targets ->
                FirebaseSyncManager.pushPacketToCloudMailbox(this@RelayService, targets, packet)
            }
        )

        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        relayWakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AMAirSms::RelayBurst")?.apply {
            setReferenceCounted(false)
        }

        createNotificationChannels()
        strangerEngine = StrangerMatchEngine(serviceScope, store, onlineTransport)
        if (store.stickyBackgroundEnabled) {
            startForegroundSafely()
        } else {
            disableStickyForegroundNotification()
        }
        startEngine()
        startFirebaseCloudSync()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (store.stickyBackgroundEnabled || intent?.action == ACTION_INCOMING_CALL_WAKEUP) {
            startForegroundSafely()
        } else {
            disableStickyForegroundNotification()
        }
        if (!started) startEngine()
        when (intent?.action) {
            ACTION_DECLINE_CALL -> {
                val peerId = intent.getStringExtra(CallActivity.EXTRA_PEER_ID).orEmpty()
                val convKey = intent.getStringExtra(CallActivity.EXTRA_CONV_KEY).orEmpty()
                val callId = intent.getStringExtra(CallActivity.EXTRA_CALL_ID).orEmpty()
                val isVideo = intent.getBooleanExtra(CallActivity.EXTRA_IS_VIDEO, false)
                stopIncomingCallAlert()
                setActiveCall(null)
                val target = convKey.ifBlank { peerId }
                if (callId.isNotEmpty()) {
                    endedCallIds[callId] = System.currentTimeMillis()
                    FirebaseSyncManager.publishFirestoreCallStatus(applicationContext, callId, "declined")
                    FirebaseSyncManager.cleanupFirestoreCall(applicationContext, callId, "declined")
                }
                if (target.isNotEmpty()) {
                    _callEvents.tryEmit(CallEvent.Ended(store.resolveConversationKey(target), callId, "CALL_REJECT"))
                    serviceScope.launch {
                        sendCallControlAllTransports(target, "CALL_REJECT", isVideo, callId)
                    }
                }
            }
            ACTION_ACCEPT_CALL -> {
                val peerId = intent.getStringExtra(CallActivity.EXTRA_PEER_ID).orEmpty()
                val convKey = intent.getStringExtra(CallActivity.EXTRA_CONV_KEY).orEmpty()
                val callId = intent.getStringExtra(CallActivity.EXTRA_CALL_ID).orEmpty()
                val peerName = intent.getStringExtra(CallActivity.EXTRA_PEER_NAME).orEmpty()
                val offerSdp = intent.getStringExtra(CallActivity.EXTRA_OFFER_SDP).orEmpty()
                val isVideo = intent.getBooleanExtra(CallActivity.EXTRA_IS_VIDEO, false)
                stopIncomingCallAlert()
                val target = convKey.ifBlank { peerId }
                if (callId.isNotEmpty()) {
                    FirebaseSyncManager.publishFirestoreCallStatus(applicationContext, callId, "accepted")
                }
                if (target.isNotEmpty()) {
                    serviceScope.launch {
                        sendCallControlAllTransports(target, "CALL_ACCEPT", isVideo, callId)
                    }
                    CallActivity.start(
                        context = this,
                        peerId = peerId.ifBlank { target },
                        peerName = peerName.ifBlank { target.take(8) },
                        isVideo = isVideo,
                        isIncoming = true,
                        callId = callId,
                        autoAnswer = true,
                        offerSdp = offerSdp
                    )
                }
            }
            ACTION_INCOMING_CALL_WAKEUP -> {
                startFirebaseCloudSync()
                val callId = intent.getStringExtra(CallActivity.EXTRA_CALL_ID).orEmpty()
                val callerKey = intent.getStringExtra(CallActivity.EXTRA_CONV_KEY).orEmpty()
                    .ifBlank { intent.getStringExtra(CallActivity.EXTRA_PEER_ID).orEmpty() }
                val callerName = intent.getStringExtra(CallActivity.EXTRA_PEER_NAME).orEmpty()
                val isVideo = intent.getBooleanExtra(CallActivity.EXTRA_IS_VIDEO, false)
                val offerSdp = intent.getStringExtra(CallActivity.EXTRA_OFFER_SDP).orEmpty()
                if (callerKey.isNotBlank()) {
                    handleIncomingCloudCallNotification(callId, callerKey, callerName, isVideo, offerSdp)
                }
            }
        }
        return if (store.stickyBackgroundEnabled) START_STICKY else START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (store.isSignedIn && store.stickyBackgroundEnabled) {
            runCatching {
                val restartIntent = Intent(applicationContext, BootReceiver::class.java).apply {
                    action = "com.airhybrid.app.RESTART_RELAY"
                }
                val pi = PendingIntent.getBroadcast(
                    applicationContext,
                    4101,
                    restartIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                am?.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 1500L, pi)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        activeInstance = null
        started = false
        FirebaseSyncManager.stopListeners()
        stopIncomingCallAlert()
        ephemeralRelayCache.clear()
        runCatching {
            if (relayWakeLock?.isHeld == true) relayWakeLock?.release()
        }
        relayWakeLock = null
        onlineTransport.stop()
        lanTransport.stop()
        meshRelayManager.stop()
        meshTransport.stop()
        networkMonitor.stop()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startEngine() {
        if (started) return
        started = true
        networkMonitor.start()
        onlineTransport.start(serviceScope)
        CloudflareTurnProvider.prefetchAsync(serviceScope)
        // Passive NSD/mDNS + LAN bridge starts silently (0 permissions/popups) so nearby online phones can bridge offline mesh packets
        meshRelayManager.start(serviceScope)
        if (store.offlineModeEnabled) {
            lanTransport.start(serviceScope)
            meshTransport.start(serviceScope)
        } else {
            lanTransport.stop()
            meshTransport.stop()
        }

        // React automatically to network changes (Wi-Fi <-> Mobile Data / carrier handoff) + instant flush
        serviceScope.launch {
            networkMonitor.networkChangeEvents.collect { snap ->
                routingEngine.refreshRoute()
                if (snap.hasValidatedInternet) {
                    onlineTransport.forceReconnectNow()
                    meshRelayManager.onInternetRestoredBridge()
                }
                if (store.offlineModeEnabled && snap.isConnectedToWifi) {
                    lanTransport.triggerDiscovery()
                    meshRelayManager.enableWifiDirectDiscoveryNow()
                }
                flushPendingAndDtnQueue()
            }
        }

        // Fast 1.5s-2.5s retry loop for BOTH PENDING messages and unacknowledged SENT text messages
        serviceScope.launch {
            while (true) {
                val hasPending = store.hasPendingOutgoingMessages()
                val hasUnacked = store.getRecentUnackedSentTextMessages().isNotEmpty()
                delay(if (hasPending || hasUnacked) FAST_RETRY_INTERVAL_MS else IDLE_FLUSH_INTERVAL_MS)
                runCatching {
                    if (hasPending || hasUnacked || dtnBuffer.getAllIds().isNotEmpty()) {
                        flushPendingAndDtnQueue()
                    }
                }
            }
        }

        // Lightweight heartbeat / reconnect monitor keeps online call signaling always alive
        serviceScope.launch {
            while (true) {
                delay(AUTO_DISCOVERY_INTERVAL_MS)
                runCatching {
                    if (networkMonitor.hasInternet() && !onlineTransport.isConnected()) {
                        onlineTransport.triggerReconnect()
                    }
                    if (store.offlineModeEnabled) {
                        lanTransport.triggerDiscovery()
                        meshRelayManager.flushPendingMeshQueueAsync()
                        meshTransport.triggerManualDiscovery()
                    }
                }
            }
        }

        // Periodically expire ephemeral blind relay entries and seen caches
        serviceScope.launch {
            while (true) {
                delay(CLEANUP_INTERVAL_MS)
                val now = System.currentTimeMillis()
                ephemeralRelayCache.entries.removeIf {
                    now - it.value.storedAt > RELAY_EXPIRY_MS || it.value.packet.ttl <= 0
                }
                seenCallOfferIds.entries.removeIf { now - it.value > 2 * 60 * 1000L }
                endedCallIds.entries.removeIf { now - it.value > 5 * 60 * 1000L }
                pendingOfferSignalsByCallId.keys.removeIf { !seenCallOfferIds.containsKey(it) }
                pendingAnswerSignalsByCallId.keys.removeIf { endedCallIds.containsKey(it) }
                pendingIceCandidatesByCallId.keys.removeIf { endedCallIds.containsKey(it) }
                routingEngine.pruneExpiredSeenIds()
            }
        }
    }

    fun setUiForeground(inForeground: Boolean) {
        onlineTransport.setAppForeground(inForeground)
    }

    private fun updatePeerPresence(rawToken: String, isOnline: Boolean, ts: Long) {
        val norm = rawToken.trim().lowercase().removePrefix("@")
        if (norm.isEmpty()) return
        val convKey = store.resolveConversationKey(norm)
        val entry = PeerPresenceState(online = isOnline, lastSeenMs = ts)
        val next = _peerPresence.value.toMutableMap()
        next[norm] = entry
        if (convKey.isNotBlank()) next[convKey] = entry
        _peerPresence.value = next

        val peer = store.getPeerByAnyId(convKey) ?: store.getPeerByAnyId(norm)
        if (peer != null) {
            val updated = peer.copy(
                lastSeen = maxOf(peer.lastSeen, ts),
                route = if (isOnline) RouteMode.ONLINE else peer.route
            )
            if (updated.isAccepted) store.upsertPeer(updated) else store.upsertKnownPeerOnly(updated)
        }
    }

    fun setOfflineModeEnabled(enabled: Boolean) {
        store.offlineModeEnabled = enabled
        if (enabled) {
            lanTransport.start(serviceScope)
            meshRelayManager.start(serviceScope)
            meshTransport.start(serviceScope)
            triggerFindNearby()
        } else {
            lanTransport.stop()
            meshTransport.stop()
        }
        routingEngine.refreshRoute()
    }

    fun triggerFindNearby() {
        if (store.offlineModeEnabled) {
            lanTransport.triggerDiscovery()
            meshRelayManager.enableWifiDirectDiscoveryNow()
            meshTransport.triggerManualDiscovery()
        }
        serviceScope.launch { flushPendingAndDtnQueue() }
    }

    // --- 3-Tier RBAC Moderation, Enforcement & Reporting ---

    private fun resolveAdminTargets(username: String, userId: String, deviceId: String): List<String> =
        listOf(username, userId, deviceId)
            .map { it.trim().lowercase().removePrefix("@") }
            .filter { it.isNotEmpty() && it != "*" }
            .distinct()

    fun submitModerationReport(report: ModerationReport): Boolean {
        if (store.hasStaffAccess) store.upsertModerationReport(report)
        val ok = onlineTransport.publishAdminReport(report.id, report.toJson().toString())
        return ok
    }

    fun updateReportStatusByStaff(reportId: String, newStatus: String) {
        if (!store.hasStaffAccess) return
        val existing = store.getModerationReports().firstOrNull { it.id == reportId } ?: return
        val updated = existing.copy(status = newStatus, actedBy = store.username)
        store.upsertModerationReport(updated)
        serviceScope.launch {
            onlineTransport.publishAdminReport(updated.id, updated.toJson().toString())
        }
    }

    fun syncMasterStaffRosterIfOwner(extraTargets: List<String> = emptyList()): Boolean {
        if (!store.isOwner) return false
        val roster = store.getStaffRoster()
        val admins = roster.filterValues { it == StaffRole.ADMIN }.keys.sorted()
        val moderators = roster.filterValues { it == StaffRole.MODERATOR }.keys.sorted()
        val updatedAt = System.currentTimeMillis()
        val canonical = "MASTER_ROSTER|$updatedAt|${admins.joinToString(",")}|${moderators.joinToString(",")}|${store.username}|${store.userId}|${store.deviceId}"
        val sig = CryptoManager.signEcdsa(store.identityKeyPair.private, canonical)
        val masterJson = org.json.JSONObject().apply {
            put("admins", org.json.JSONArray(admins))
            put("moderators", org.json.JSONArray(moderators))
            put("updatedAt", updatedAt)
            put("actorUsername", store.username)
            put("actorUserId", store.userId)
            put("actorDeviceId", store.deviceId)
            put("actorPubKey", store.publicKeyBase64)
            put("sig", sig)
        }.toString()
        val allTargets = (admins + moderators + extraTargets).distinct()
        FirebaseSyncManager.publishMasterStaffRoster(this, masterJson)
        return onlineTransport.publishMasterStaffRoster(masterJson, allTargets)
    }

    fun startFirebaseCloudSync() {
        if (!store.isSignedIn) return
        FirebaseSyncManager.fetchAndRegisterFcmToken(this, store)
        FirebaseSyncManager.syncProfileToCloud(this, store)
        FirebaseSyncManager.startCloudSyncListeners(
            context = this,
            store = store,
            onPacketReceived = { pkt, isDirect ->
                routingEngine.onIncomingPacket(pkt, RouteMode.ONLINE, isDirect)
            },
            onMasterRosterJson = { masterJson ->
                handleIncomingAdminRolePacket(masterJson)
            },
            onVerifiedGrantsJson = { verifiedJson ->
                handleIncomingVerifiedGrantsPacket(verifiedJson)
            },
            onSocialAlert = { kind, senderKey, senderName, preview ->
                when (kind) {
                    "FRIEND_REQUEST" -> showFriendRequestNotification(
                        senderKey,
                        "New Friend Request",
                        "$senderName (@$senderKey) sent you a friend request",
                        openChatInstead = false
                    )
                    "FOLLOW" -> showFriendRequestNotification(
                        "follow_$senderKey",
                        "New Follower",
                        "$senderName (@$senderKey) started following you",
                        openChatInstead = false
                    )
                    "MESSAGE_REQUEST" -> showFriendRequestNotification(
                        "msgreq_$senderKey",
                        "Message Request from $senderName",
                        preview.ifBlank { "Wants to send you a message" },
                        openChatInstead = false
                    )
                }
            },
            onIncomingCloudCall = { callId, callerKey, callerName, isVideo, offerSdp ->
                handleIncomingCloudCallNotification(
                    callId = callId,
                    callerKey = callerKey,
                    callerName = callerName,
                    isVideo = isVideo,
                    offerSdp = offerSdp
                )
            },
            onCloudCallEnded = { callId ->
                if (callId.isNotBlank() && endedCallIds.putIfAbsent(callId, System.currentTimeMillis()) == null) {
                    val active = _activeCall.value
                    stopIncomingCallAlert()
                    if (active != null && active.callId == callId) {
                        _activeCall.value = null
                    }
                    pendingOfferSignalsByCallId.remove(callId)
                    pendingAnswerSignalsByCallId.remove(callId)
                    pendingIceCandidatesByCallId.remove(callId)
                    val key = active?.let { store.resolveConversationKey(it.peerId) }.orEmpty()
                    _callEvents.tryEmit(CallEvent.Ended(key, callId, "CALL_END"))
                }
            }
        )
    }

    fun handleIncomingCloudCallNotification(
        callId: String,
        callerKey: String,
        callerName: String,
        isVideo: Boolean,
        offerSdp: String = ""
    ) {
        if (!store.isSignedIn || store.isAccountRestricted()) return
        val convKey = store.resolveConversationKey(callerKey).ifBlank { callerKey.trim().lowercase() }
        if (convKey.isBlank() || store.isBlocked(convKey) || wasCallEnded(callId)) return

        if (offerSdp.isNotBlank() && callId.isNotBlank()) {
            val offerJson = org.json.JSONObject().apply {
                put("action", "CALL_OFFER")
                put("callId", callId)
                put("convKey", convKey)
                put("video", isVideo)
                put("sdp", offerSdp)
                put("ts", System.currentTimeMillis())
            }.toString()
            pendingOfferSignalsByCallId[callId] = offerJson
            _callSignals.tryEmit(convKey to offerJson)
        }

        val dedupKey = callId.ifBlank { "cloud:$convKey" }
        val now = System.currentTimeMillis()
        val prevTs = seenCallOfferIds.putIfAbsent(dedupKey, now)
        if (prevTs != null && now - prevTs < 45_000L) {
            return
        }

        // Cache sender publicKey/metadata cleanly so MQTT replies work even across reinstalls
        val knownSender = store.getPeerByAnyId(convKey) ?: store.getPeerByAnyId(callerKey)
        val discMatch = store.getDiscoverUsers().firstOrNull {
            it.username.equals(convKey, ignoreCase = true)
        }?.name.orEmpty()
        val cleanCallerName = com.airhybrid.app.core.DisplayNameUtils.pickBetterDisplayName(
            knownSender?.name.orEmpty(),
            com.airhybrid.app.core.DisplayNameUtils.pickBetterDisplayName(callerName, discMatch, convKey),
            convKey
        )
        if (knownSender == null && convKey.isNotBlank()) {
            store.upsertKnownPeerOnly(
                Peer(
                    id = convKey,
                    name = cleanCallerName,
                    username = convKey,
                    lastSeen = now,
                    route = RouteMode.ONLINE
                )
            )
        }

        runCatching { relayWakeLock?.acquire(15_000L) }
        val latestPeer = store.getPeerByAnyId(convKey)
        val displayTitle = latestPeer?.displayTitle()?.ifBlank { callerName } ?: callerName.ifBlank { convKey }
        val wireId = latestPeer?.id?.ifBlank { convKey } ?: convKey

        store.addCallLog(
            com.airhybrid.app.core.CallLogEntry(
                id = java.util.UUID.randomUUID().toString(),
                peerId = convKey,
                peerName = displayTitle,
                isVideo = isVideo,
                isOutgoing = false,
                routeMode = RouteMode.ONLINE
            )
        )
        store.recordCallActivityTimestamp(convKey, isVideo = isVideo, isOutgoing = false)

        if (callId.isNotBlank()) {
            FirebaseSyncManager.publishFirestoreCallStatus(this, callId, "ringing")
        }
        serviceScope.launch {
            sendCallControlAllTransports(convKey, "CALL_RINGING", isVideo, callId)
        }

        showIncomingCallFullScreenNotification(
            wirePeerId = wireId,
            convKey = convKey,
            peerName = displayTitle,
            isVideo = isVideo,
            callId = callId,
            avatarPath = latestPeer?.avatarPath.orEmpty(),
            offerSdp = offerSdp
        )
    }

    fun syncVerifiedGrantsIfOwner(): Boolean {
        if (!store.isOwner) return false
        val now = System.currentTimeMillis()
        val list = store.getVerifiedGrants().values
            .filter { it.isActive(now) }
            .sortedBy { it.targetKey }
        val updatedAt = System.currentTimeMillis()
        val arr = org.json.JSONArray()
        list.forEach { arr.put(it.toJson()) }
        val summary = list.joinToString(",") { "${it.targetKey}:${it.planCode}:${it.expiresAtMs}" }
        val canonical = "VERIFIED_GRANTS|$updatedAt|$summary|${store.username}|${store.userId}|${store.deviceId}"
        val sig = CryptoManager.signEcdsa(store.identityKeyPair.private, canonical)
        val json = org.json.JSONObject().apply {
            put("grants", arr)
            put("updatedAt", updatedAt)
            put("actorUsername", store.username)
            put("actorUserId", store.userId)
            put("actorDeviceId", store.deviceId)
            put("actorPubKey", store.publicKeyBase64)
            put("sig", sig)
        }.toString()
        FirebaseSyncManager.publishVerifiedGrants(this, json)
        return onlineTransport.publishVerifiedGrantsRoster(json)
    }

    fun publishOwnerVerifiedGrant(
        targetUsername: String,
        targetUserId: String,
        targetDeviceId: String,
        plan: VerifiedPlan,
        customDays: Int = 0
    ): Boolean {
        if (!store.isOwner) return false
        val cleanU = targetUsername.trim().lowercase().removePrefix("@")
        val cleanUid = targetUserId.trim()
        val cleanDid = targetDeviceId.trim()
        val key = cleanU.ifBlank { cleanUid.ifBlank { cleanDid } }
        if (key.isEmpty()) return false
        val now = System.currentTimeMillis()
        val expiresAt = when (plan) {
            VerifiedPlan.ONE_MONTH, VerifiedPlan.ONE_YEAR -> now + plan.durationMs
            VerifiedPlan.LIFETIME -> 0L
            VerifiedPlan.MANUAL -> if (customDays > 0) now + customDays * 24L * 60L * 60L * 1000L else -1L
        }
        val grant = if (expiresAt < 0L) null else VerifiedGrant(
            targetKey = key,
            planCode = plan.code,
            expiresAtMs = expiresAt,
            grantedAtMs = now,
            grantedBy = store.username
        )
        store.applyVerifiedGrantFromOwner(cleanU, cleanUid, cleanDid, grant)
        return syncVerifiedGrantsIfOwner()
    }

    private fun handleIncomingVerifiedGrantsPacket(jsonText: String) {
        val obj = runCatching { org.json.JSONObject(jsonText) }.getOrNull() ?: return
        val actorU = obj.optString("actorUsername", "").trim().lowercase().removePrefix("@")
        val actorUid = obj.optString("actorUserId", "").trim()
        val actorDid = obj.optString("actorDeviceId", "").trim()
        val actorPubB64 = obj.optString("actorPubKey", "")
        val sig = obj.optString("sig", "")
        if (!store.isOwnerAccountPublic(actorUid, actorU)) return
        val actorPub = CryptoManager.decodePublicKey(actorPubB64) ?: return
        if (CryptoManager.deriveDeviceId(actorPub) != actorDid) return

        val grantsArr = obj.optJSONArray("grants") ?: return
        val list = buildList {
            for (i in 0 until grantsArr.length()) {
                grantsArr.optJSONObject(i)?.let { VerifiedGrant.fromJson(it)?.let(::add) }
            }
        }
        val updatedAt = obj.optLong("updatedAt", 0L)
        val summary = list.sortedBy { it.targetKey }.joinToString(",") { "${it.targetKey}:${it.planCode}:${it.expiresAtMs}" }
        val canonical = "VERIFIED_GRANTS|$updatedAt|$summary|$actorU|$actorUid|$actorDid"
        if (!CryptoManager.verifyEcdsa(actorPubB64, canonical, sig)) return
        store.replaceVerifiedGrantsFromOwner(list)
    }

    fun onCloudMailboxPacket(pkt: HybridPacket, isDirect: Boolean = true) {
        routingEngine.onIncomingPacket(pkt, RouteMode.ONLINE, isDirect)
    }

    fun applyStickyBackgroundEnabled(enabled: Boolean) {
        store.stickyBackgroundEnabled = enabled
        if (enabled) {
            start(this)
            startForegroundSafely()
        } else {
            disableStickyForegroundNotification()
        }
    }

    fun publishOwnerRoleUpdate(
        targetUsername: String,
        targetUserId: String,
        targetDeviceId: String,
        role: StaffRole
    ): Boolean {
        if (!store.isOwner) return false
        if (store.isOwnerAccountPublic(targetUserId, targetUsername)) return false
        val cleanU = targetUsername.trim().lowercase().removePrefix("@")
        val cleanUid = targetUserId.trim()
        val cleanDid = targetDeviceId.trim()
        val ts = System.currentTimeMillis()
        val canonical = "ROLE|${role.name}|$cleanU|$cleanUid|$cleanDid|$ts|${store.username}|${store.userId}|${store.deviceId}"
        val sig = CryptoManager.signEcdsa(store.identityKeyPair.private, canonical)
        val json = org.json.JSONObject().apply {
            put("role", role.name)
            put("targetUsername", cleanU)
            put("targetUserId", cleanUid)
            put("targetDeviceId", cleanDid)
            put("ts", ts)
            put("actorUsername", store.username)
            put("actorUserId", store.userId)
            put("actorDeviceId", store.deviceId)
            put("actorPubKey", store.publicKeyBase64)
            put("sig", sig)
        }.toString()
        store.applyStaffRoleFromVerifiedOwner(cleanU, cleanUid, cleanDid, role)
        val targets = resolveAdminTargets(cleanU, cleanUid, cleanDid)
        val directOk = onlineTransport.publishAdminRole(targets, json)
        val masterOk = syncMasterStaffRosterIfOwner(targets)
        return directOk || masterOk
    }

    fun publishAdminBanOrWarn(
        targetUsername: String,
        targetUserId: String,
        targetDeviceId: String,
        action: EnforcementAction,
        reason: String
    ): Boolean {
        val myRole = store.myStaffRole()
        val cleanU = targetUsername.trim().lowercase().removePrefix("@")
        val cleanUid = targetUserId.trim()
        val cleanDid = targetDeviceId.trim()
        val targetRole = store.staffRoleFor(cleanUid, cleanU, cleanDid)
        if (!store.canActOn(myRole, targetRole, action)) return false

        val now = System.currentTimeMillis()
        val exp = when (action) {
            EnforcementAction.SUSPEND_24H -> now + 24L * 60L * 60L * 1000L
            EnforcementAction.SUSPEND_7D -> now + 7L * 24L * 60L * 60L * 1000L
            else -> 0L
        }
        val unsigned = AccountEnforcement(
            targetUsername = cleanU,
            targetUserId = cleanUid,
            targetDeviceId = cleanDid,
            action = action,
            reason = reason.trim().ifBlank { "Community policy violation" },
            expiresAtMs = exp,
            issuedAtMs = now,
            actorRole = myRole,
            actorUsername = store.username,
            actorUserId = store.userId,
            actorDeviceId = store.deviceId,
            actorPublicKey = store.publicKeyBase64
        )
        val sig = CryptoManager.signEcdsa(store.identityKeyPair.private, unsigned.signingPayload())
        val signed = unsigned.copy(signature = sig)
        store.applyVerifiedEnforcement(signed)
        val targets = resolveAdminTargets(cleanU, cleanUid, cleanDid)
        return onlineTransport.publishAdminBan(targets, signed.toJson().toString())
    }

    private fun handleIncomingAdminRolePacket(jsonText: String) {
        val obj = runCatching { org.json.JSONObject(jsonText) }.getOrNull() ?: return
        val actorU = obj.optString("actorUsername", "").trim().lowercase().removePrefix("@")
        val actorUid = obj.optString("actorUserId", "").trim()
        val actorDid = obj.optString("actorDeviceId", "").trim()
        val actorPubB64 = obj.optString("actorPubKey", "")
        val sig = obj.optString("sig", "")

        // Strictly reject ANY role updates NOT originating from OWNER (0000000001 / @alaminislam3829)
        if (!store.isOwnerAccountPublic(actorUid, actorU)) return
        val actorPub = CryptoManager.decodePublicKey(actorPubB64) ?: return
        if (CryptoManager.deriveDeviceId(actorPub) != actorDid) return

        val prevRole = store.myStaffRole()
        val wasStaff = store.hasStaffAccess

        if (obj.has("admins") || obj.has("moderators")) {
            val adminsArr = obj.optJSONArray("admins")
            val modsArr = obj.optJSONArray("moderators")
            val admins = buildList {
                if (adminsArr != null) {
                    for (i in 0 until adminsArr.length()) {
                        adminsArr.optString(i, "").trim().lowercase().removePrefix("@")
                            .takeIf { it.isNotEmpty() }?.let(::add)
                    }
                }
            }.sorted()
            val mods = buildList {
                if (modsArr != null) {
                    for (i in 0 until modsArr.length()) {
                        modsArr.optString(i, "").trim().lowercase().removePrefix("@")
                            .takeIf { it.isNotEmpty() }?.let(::add)
                    }
                }
            }.sorted()
            val updatedAt = obj.optLong("updatedAt", 0L)
            val canonical = "MASTER_ROSTER|$updatedAt|${admins.joinToString(",")}|${mods.joinToString(",")}|$actorU|$actorUid|$actorDid"
            if (!CryptoManager.verifyEcdsa(actorPubB64, canonical, sig)) return
            store.replaceStaffRosterFromVerifiedOwnerMaster(admins, mods)
        } else {
            val role = StaffRole.fromName(obj.optString("role"))
            val targetU = obj.optString("targetUsername", "").trim().lowercase().removePrefix("@")
            val targetUid = obj.optString("targetUserId", "").trim()
            val targetDid = obj.optString("targetDeviceId", "").trim()
            val ts = obj.optLong("ts", 0L)
            val canonical = "ROLE|${role.name}|$targetU|$targetUid|$targetDid|$ts|$actorU|$actorUid|$actorDid"
            if (!CryptoManager.verifyEcdsa(actorPubB64, canonical, sig)) return
            store.applyStaffRoleFromVerifiedOwner(targetU, targetUid, targetDid, role)
        }

        val nextRole = store.myStaffRole()
        if (wasStaff != store.hasStaffAccess || nextRole != prevRole) {
            onlineTransport.updateSubscriptions()
            if ((nextRole == StaffRole.ADMIN || nextRole == StaffRole.MODERATOR) && nextRole != prevRole) {
                _roleAppointedEvents.tryEmit(nextRole)
            }
        }
    }

    private fun handleIncomingAdminBanPacket(jsonText: String) {
        val obj = runCatching { org.json.JSONObject(jsonText) }.getOrNull() ?: return
        val enf = AccountEnforcement.fromJson(obj) ?: return
        // OWNER is immutable and can NEVER be banned, suspended, or warned
        if (store.isOwnerAccountPublic(enf.targetUserId, enf.targetUsername)) return

        val actorPub = CryptoManager.decodePublicKey(enf.actorPublicKey) ?: return
        if (CryptoManager.deriveDeviceId(actorPub) != enf.actorDeviceId) return
        if (!CryptoManager.verifyEcdsa(enf.actorPublicKey, enf.signingPayload(), enf.signature)) return

        val verifiedActorRole = store.staffRoleFor(enf.actorUserId, enf.actorUsername, enf.actorDeviceId)
        val targetRole = store.staffRoleFor(enf.targetUserId, enf.targetUsername, enf.targetDeviceId)
        if (!store.canActOn(verifiedActorRole, targetRole, enf.action)) return

        store.applyVerifiedEnforcement(enf)
        if (store.isAccountRestricted() && ::strangerEngine.isInitialized) {
            strangerEngine.stopChat(sendLeave = true)
        }
    }

    private fun handleIncomingAdminReportPacket(jsonText: String) {
        if (!store.hasStaffAccess) return
        val obj = runCatching { org.json.JSONObject(jsonText) }.getOrNull() ?: return
        val report = ModerationReport.fromJson(obj) ?: return
        store.upsertModerationReport(report)
    }

    fun cancelNotificationForPeer(peerIdOrKey: String) {
        val convKey = store.resolveConversationKey(peerIdOrKey)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching {
            nm.cancel(convKey.hashCode())
            nm.cancel(peerIdOrKey.hashCode())
        }
    }

    /**
     * Flushes all PENDING / PENDING_MESH outgoing messages AND DTN/Mesh relay packets on ANY reconnect.
     */
    private suspend fun flushPendingAndDtnQueue() {
        if (networkMonitor.hasInternet()) {
            meshRelayManager.onInternetRestoredBridge()
        }
        // 1. Flush owner's own PENDING / PENDING_MESH outgoing messages using real wire deviceId
        val pendingMsgs = store.getPendingOutgoingMessages()
        for (msg in pendingMsgs) {
            val convKey = store.resolveConversationKey(msg.peerId)
            val targetWireId = store.getPeerByAnyId(convKey)?.id ?: convKey
            val targets = resolveWireTargets(convKey)
            val result = when (msg.type) {
                PacketType.TEXT -> routingEngine.sendMessageWithResult(
                    messageId = msg.id,
                    senderId = store.deviceId,
                    receiverId = targetWireId,
                    plainText = msg.text,
                    sharedKey = store.deriveSessionKey(targetWireId),
                    type = PacketType.TEXT,
                    onlineTargets = targets
                )
                PacketType.VOICE, PacketType.IMAGE, PacketType.FILE -> {
                    val file = java.io.File(msg.attachmentPath)
                    if (!file.exists()) continue
                    routingEngine.sendBinaryPayloadWithResult(
                        messageId = msg.id,
                        senderId = store.deviceId,
                        receiverId = targetWireId,
                        rawBytes = file.readBytes(),
                        sharedKey = store.deriveSessionKey(targetWireId),
                        type = msg.type,
                        mimeType = msg.mimeType,
                        fileName = msg.attachmentName,
                        onlineTargets = targets
                    )
                }
                else -> continue
            }
            if (result.deliveredToTransport) {
                store.updateMessageStatus(convKey, msg.id, MessageStatus.SENT, result.route)
                _messageUpdates.tryEmit(convKey)
            }
        }

        // 2. Retry any unconfirmed outgoing follow/friend requests over newly active Internet / LAN
        if (onlineTransport.isConnected() || networkMonitor.isConnectedToWifiRouter()) {
            val outReqs = store.getOutgoingRequests()
            for (req in outReqs) {
                val payload = org.json.JSONObject().apply {
                    put("action", "FOLLOW_EVENT")
                    put("name", store.displayName)
                    put("username", store.username)
                    put("userId", store.userId)
                    put("ts", req.timestamp)
                }.toString()
                val targets = listOfNotNull(
                    req.username.takeIf { it.isNotBlank() },
                    req.userId.takeIf { it.isNotBlank() },
                    req.peerId.takeIf { it.isNotBlank() }
                ).distinct()
                val primary = targets.firstOrNull() ?: continue
                routingEngine.sendControlPacketAllTransports(
                    primary,
                    PacketType.FOLLOW_EVENT,
                    payload,
                    onlineTargets = targets
                )
            }
        }

        // 3. Re-push recent un-acknowledged SENT text messages after 2.5s once Online WSS is active (self-heals single ticks)
        if (onlineTransport.isConnected()) {
            val now = System.currentTimeMillis()
            val unacked = store.getRecentUnackedSentTextMessages().filter { now - it.timestamp >= 2500L }
            for (msg in unacked.take(10)) {
                val convKey = store.resolveConversationKey(msg.peerId)
                val targetWireId = store.getPeerByAnyId(convKey)?.id ?: convKey
                routingEngine.sendMessageWithResult(
                    messageId = msg.id,
                    senderId = store.deviceId,
                    receiverId = targetWireId,
                    plainText = msg.text,
                    sharedKey = store.deriveSessionKey(targetWireId),
                    type = PacketType.TEXT,
                    onlineTargets = resolveWireTargets(convKey)
                )
            }
        }

        // 4. Epidemic DTN blind relay flush (ACK first -> SMS -> compact Voice chunks)
        val buffered = dtnBuffer.getAllPackets()
        for (pkt in buffered.take(25)) {
            if (pkt.ttl <= 0) continue
            routingEngine.sendRawPacketOverBestMesh(pkt, resolveWireTargets(pkt.receiverId))
        }
    }

    fun connectDirectPeer(address: String) {
        meshTransport.connectToPeerAddress(address)
    }

    suspend fun sendText(
        peerIdOrKey: String,
        text: String,
        replyToMsgId: String = "",
        replyToPreview: String = ""
    ): ChatMessage {
        val convKey = store.resolveConversationKey(peerIdOrKey)
        val isSaved = convKey == AppStore.SAVED_MESSAGES_KEY
        val isOfflineNow = !isSaved && !networkMonitor.hasInternet()
        val messageId = java.util.UUID.randomUUID().toString()
        val initialMessage = ChatMessage(
            id = messageId,
            peerId = convKey,
            senderId = store.deviceId,
            isOutgoing = true,
            type = PacketType.TEXT,
            text = text,
            timestamp = System.currentTimeMillis(),
            routeMode = when {
                isSaved -> RouteMode.ONLINE
                isOfflineNow -> RouteMode.MESH
                else -> routingEngine.activeRoute.value
            },
            delivered = isSaved,
            deliveryStatus = when {
                isSaved -> MessageStatus.READ
                isOfflineNow -> MessageStatus.PENDING_MESH
                else -> MessageStatus.PENDING
            },
            replyToMsgId = replyToMsgId,
            replyToPreview = replyToPreview
        )
        if (!isSaved && store.isAccountRestricted()) {
            return initialMessage.copy(deliveryStatus = MessageStatus.PENDING)
        }
        store.appendMessage(initialMessage)
        if (isSaved) return initialMessage

        val targetWireId = store.getPeerByAnyId(convKey)?.id ?: peerIdOrKey
        val targets = resolveWireTargets(convKey)
        val sharedKey = store.deriveSessionKey(targetWireId)
        val result = routingEngine.sendMessageWithResult(
            messageId = messageId,
            senderId = store.deviceId,
            receiverId = targetWireId,
            plainText = text,
            sharedKey = sharedKey,
            type = PacketType.TEXT,
            onlineTargets = targets
        )
        // Always push encrypted packet into Wi-Fi Direct / LAN Offline-to-Online Bridge when offline
        if (isOfflineNow || !result.deliveredToTransport) {
            val usesEcdh = targetWireId != HybridPacket.BROADCAST_RECEIVER &&
                !sharedKey.contentEquals(CryptoManager.deriveBootstrapKey(store.deviceId, targetWireId))
            val bridgePkt = HybridPacket(
                messageId = messageId,
                senderId = store.deviceId,
                receiverId = targetWireId,
                encryptedPayload = CryptoManager.encrypt(text, sharedKey),
                ttl = com.airhybrid.app.transports.MeshRelayManager.MAX_MESH_TTL,
                type = PacketType.TEXT,
                senderName = store.displayName,
                senderUsername = store.username,
                senderUserId = store.userId,
                senderPublicKey = store.publicKeyBase64,
                usesEcdh = usesEcdh
            )
            runCatching { meshRelayManager.broadcastHybridPacket(bridgePkt, targetWireId) }
        }
        val finalStatus = when {
            result.deliveredToTransport && !isOfflineNow -> MessageStatus.SENT
            isOfflineNow -> MessageStatus.PENDING_MESH
            else -> MessageStatus.PENDING
        }
        if (result.deliveredToTransport && !isOfflineNow) {
            store.updateMessageStatus(convKey, messageId, finalStatus, result.route)
            val peerObj = store.getPeerByAnyId(convKey)
            if (peerObj?.isAccepted != true) {
                serviceScope.launch {
                    FirebaseSyncManager.sendMessageRequestToFirestore(
                        context = this@RelayService,
                        store = store,
                        targetUsername = peerObj?.username.orEmpty().ifBlank { convKey },
                        targetUserId = peerObj?.userId.orEmpty(),
                        targetDeviceId = targetWireId,
                        preview = text.take(100)
                    )
                }
            }
        }
        return initialMessage.copy(routeMode = result.route, deliveryStatus = finalStatus)
    }

    fun sendReadReceiptAsync(peerIdOrKey: String) {
        val convKey = store.resolveConversationKey(peerIdOrKey)
        if (convKey == AppStore.SAVED_MESSAGES_KEY) return
        val targetWireId = store.getPeerByAnyId(convKey)?.id ?: peerIdOrKey
        val targets = resolveWireTargets(convKey)
        serviceScope.launch {
            val payload = org.json.JSONObject().apply { put("convKey", convKey); put("ts", System.currentTimeMillis()) }.toString()
            routingEngine.sendDirectEphemeralControl(targetWireId, PacketType.READ_RECEIPT, payload, targets)
        }
    }

    fun sendTypingAsync(peerIdOrKey: String, isTyping: Boolean) {
        val convKey = store.resolveConversationKey(peerIdOrKey)
        if (convKey == AppStore.SAVED_MESSAGES_KEY) return
        val targetWireId = store.getPeerByAnyId(convKey)?.id ?: peerIdOrKey
        val targets = resolveWireTargets(convKey)
        serviceScope.launch {
            val payload = org.json.JSONObject().apply { put("typing", isTyping) }.toString()
            routingEngine.sendDirectEphemeralControl(targetWireId, PacketType.TYPING, payload, targets)
        }
    }

    fun sendReactionAsync(peerIdOrKey: String, messageId: String, emoji: String) {
        val convKey = store.resolveConversationKey(peerIdOrKey)
        if (convKey == AppStore.SAVED_MESSAGES_KEY) return
        val targetWireId = store.getPeerByAnyId(convKey)?.id ?: peerIdOrKey
        val targets = resolveWireTargets(convKey)
        serviceScope.launch {
            val payload = org.json.JSONObject().apply {
                put("msgId", messageId)
                put("emoji", emoji)
            }.toString()
            routingEngine.sendDirectEphemeralControl(targetWireId, PacketType.MSG_REACTION, payload, targets)
        }
    }

    fun sendPinMessageAsync(peerIdOrKey: String, messageId: String, pinned: Boolean) {
        val convKey = store.resolveConversationKey(peerIdOrKey)
        if (convKey == AppStore.SAVED_MESSAGES_KEY) return
        val targetWireId = store.getPeerByAnyId(convKey)?.id ?: peerIdOrKey
        val targets = resolveWireTargets(convKey)
        serviceScope.launch {
            val payload = org.json.JSONObject().apply {
                put("msgId", messageId)
                put("pinned", pinned)
            }.toString()
            routingEngine.sendDirectEphemeralControl(targetWireId, PacketType.PIN_MESSAGE, payload, targets)
        }
    }

    suspend fun broadcastNoteOnlineOnly(note: com.airhybrid.app.core.NoteEntry): Boolean {
        if (!networkMonitor.hasInternet()) return false
        val json = note.toJson().toString()
        var sentAny = false
        store.getPeers().filter { it.id != AppStore.SAVED_MESSAGES_KEY }.forEach { peer ->
            if (routingEngine.sendOnlineOnlyControl(peer.id, PacketType.NOTE_SYNC, json)) sentAny = true
        }
        return sentAny
    }

    suspend fun broadcastStoryOnlineOnly(story: com.airhybrid.app.core.StoryEntry): Boolean {
        if (!networkMonitor.hasInternet()) return false
        val json = story.toJson().toString()
        var sentAny = false
        store.getPeers().filter { it.id != AppStore.SAVED_MESSAGES_KEY }.forEach { peer ->
            if (routingEngine.sendOnlineOnlyControl(peer.id, PacketType.STORY_SYNC, json)) sentAny = true
        }
        return sentAny
    }

    suspend fun syncMyBioOnlineOnly() {
        val payload = org.json.JSONObject().apply {
            put("bio", store.aboutStatus)
            put("emojiStatus", store.emojiStatus)
            put("accentHex", store.accentBubbleHex)
            put("name", store.displayName)
            put("username", store.username)
            put("userId", store.userId)
        }.toString()
        store.getPeers().filter { it.id != AppStore.SAVED_MESSAGES_KEY && !it.isGroup }.forEach { peer ->
            routingEngine.sendDirectEphemeralControl(peer.id, PacketType.PROFILE_SYNC, payload)
        }
    }

    suspend fun broadcastCommunityMessageOnlineOnly(msg: com.airhybrid.app.core.CommunityMessage): Boolean {
        if (!networkMonitor.hasInternet() || !store.isCommunityMember) return false
        val type = if (msg.isPoll) PacketType.COMMUNITY_POLL else PacketType.COMMUNITY_MSG
        val json = msg.toJson().toString()
        var sentAny = false
        store.getPeers().filter { it.id != AppStore.SAVED_MESSAGES_KEY }.forEach { peer ->
            if (routingEngine.sendOnlineOnlyControl(peer.id, type, json)) sentAny = true
        }
        return sentAny
    }

    suspend fun broadcastCommunityPollVoteOnlineOnly(pollId: String, optionIndex: Int): Boolean {
        if (!networkMonitor.hasInternet() || !store.isCommunityMember) return false
        val json = org.json.JSONObject().apply {
            put("pollId", pollId)
            put("optionIndex", optionIndex)
            put("voterKey", store.username)
        }.toString()
        var sentAny = false
        store.getPeers().filter { it.id != AppStore.SAVED_MESSAGES_KEY }.forEach { peer ->
            if (routingEngine.sendOnlineOnlyControl(peer.id, PacketType.COMMUNITY_POLL_VOTE, json)) sentAny = true
        }
        return sentAny
    }

    suspend fun broadcastCommunityAdminActionOnlineOnly(action: String, target: String, value: String = ""): Boolean {
        if (!networkMonitor.hasInternet() || !store.isModerator) return false
        val json = org.json.JSONObject().apply {
            put("action", action)
            put("target", target.trim().lowercase().removePrefix("@"))
            put("value", value)
            put("actorUsername", store.username)
            put("actorUserId", store.userId)
        }.toString()
        var sentAny = false
        store.getPeers().filter { it.id != AppStore.SAVED_MESSAGES_KEY }.forEach { peer ->
            if (routingEngine.sendOnlineOnlyControl(peer.id, PacketType.COMMUNITY_ADMIN_ACTION, json)) sentAny = true
        }
        return sentAny
    }

    suspend fun sendMessageEdit(peerIdOrKey: String, messageId: String, newText: String) {
        val convKey = store.resolveConversationKey(peerIdOrKey)
        val targetWireId = store.getPeerByAnyId(convKey)?.id ?: peerIdOrKey
        val json = org.json.JSONObject().apply {
            put("msgId", messageId)
            put("newText", newText)
        }.toString()
        routingEngine.sendMessageWithResult(
            messageId = java.util.UUID.randomUUID().toString(),
            senderId = store.deviceId,
            receiverId = targetWireId,
            plainText = json,
            sharedKey = store.deriveSessionKey(targetWireId),
            type = PacketType.MESSAGE_EDIT,
            onlineTargets = resolveWireTargets(convKey)
        )
    }

    suspend fun sendMessageDelete(peerIdOrKey: String, messageId: String) {
        val convKey = store.resolveConversationKey(peerIdOrKey)
        val targetWireId = store.getPeerByAnyId(convKey)?.id ?: peerIdOrKey
        val json = org.json.JSONObject().apply {
            put("msgId", messageId)
        }.toString()
        routingEngine.sendMessageWithResult(
            messageId = java.util.UUID.randomUUID().toString(),
            senderId = store.deviceId,
            receiverId = targetWireId,
            plainText = json,
            sharedKey = store.deriveSessionKey(targetWireId),
            type = PacketType.MESSAGE_DELETE,
            onlineTargets = resolveWireTargets(convKey)
        )
    }

    fun syncMyAvatarToPeerAsync(peerId: String) {
        serviceScope.launch {
            runCatching {
                val file = store.getProfileAvatarFile()
                val bytes = if (file.exists() && file.length() in 1..250_000) file.readBytes() else ByteArray(0)
                routingEngine.sendBinaryPayload(
                    senderId = store.deviceId,
                    receiverId = peerId,
                    rawBytes = bytes,
                    sharedKey = store.deriveSessionKey(peerId),
                    type = PacketType.AVATAR_SYNC,
                    mimeType = "image/jpeg",
                    fileName = if (bytes.isEmpty()) "REMOVE" else "avatar.jpg",
                    onlineTargets = resolveWireTargets(peerId)
                )
            }
        }
    }

    fun syncMyAvatarToAllPeersAsync() {
        store.getPeers().forEach { peer -> syncMyAvatarToPeerAsync(peer.id) }
    }

    fun stageOptimisticAttachment(
        peerId: String,
        type: PacketType,
        mimeType: String,
        fileName: String,
        localPath: String
    ): ChatMessage {
        val convKey = store.resolveConversationKey(peerId)
        val isOfflineNow = !networkMonitor.hasInternet()
        val messageId = java.util.UUID.randomUUID().toString()
        val msg = ChatMessage(
            id = messageId,
            peerId = convKey,
            senderId = store.deviceId,
            isOutgoing = true,
            type = type,
            attachmentPath = localPath,
            attachmentName = fileName,
            mimeType = mimeType,
            timestamp = System.currentTimeMillis(),
            routeMode = if (isOfflineNow) RouteMode.MESH else routingEngine.activeRoute.value,
            delivered = false,
            deliveryStatus = if (isOfflineNow) MessageStatus.PENDING_MESH else MessageStatus.PENDING
        )
        if (!store.isAccountRestricted()) {
            store.appendMessage(msg)
        }
        return msg
    }

    suspend fun sendAttachment(
        peerId: String,
        rawBytes: ByteArray,
        type: PacketType,
        mimeType: String,
        fileName: String,
        localPath: String,
        existingMessageId: String? = null
    ): ChatMessage {
        val convKey = store.resolveConversationKey(peerId)
        val targetWireId = store.getPeerByAnyId(convKey)?.id ?: peerId
        val isOfflineNow = !networkMonitor.hasInternet()
        val messageId = existingMessageId ?: java.util.UUID.randomUUID().toString()
        val initialMessage = ChatMessage(
            id = messageId,
            peerId = convKey,
            senderId = store.deviceId,
            isOutgoing = true,
            type = type,
            attachmentPath = localPath,
            attachmentName = fileName,
            mimeType = mimeType,
            timestamp = System.currentTimeMillis(),
            routeMode = if (isOfflineNow) RouteMode.MESH else routingEngine.activeRoute.value,
            delivered = false,
            deliveryStatus = if (isOfflineNow) MessageStatus.PENDING_MESH else MessageStatus.PENDING
        )
        if (store.isAccountRestricted()) {
            return initialMessage.copy(deliveryStatus = MessageStatus.PENDING)
        }
        if (existingMessageId == null) {
            store.appendMessage(initialMessage)
        }

        val sendBytes = if (type == PacketType.IMAGE) {
            val webp = com.airhybrid.app.core.MediaSaveHelper.compressChatPhoto(rawBytes, 1080, 75)
            if (isOfflineNow && webp.size > 480 * 1024) {
                com.airhybrid.app.core.MediaSaveHelper.compressImageForOffline(rawBytes, 720, 62)
            } else {
                webp
            }
        } else rawBytes
        val targets = resolveWireTargets(convKey)
        val sharedKey = store.deriveSessionKey(targetWireId)

        val result = if (sendBytes.size > ChunkManager.CHUNK_SIZE_BYTES &&
            (type == PacketType.VOICE || type == PacketType.IMAGE)
        ) {
            val chunks = ChunkManager.splitIntoChunks(messageId, sendBytes, fileName, mimeType, type)
            var anySent = false
            var lastRoute = RouteMode.MESH
            chunks.forEach { chunkJson ->
                val res = routingEngine.sendMessageWithResult(
                    messageId = java.util.UUID.randomUUID().toString(),
                    senderId = store.deviceId,
                    receiverId = targetWireId,
                    plainText = chunkJson,
                    sharedKey = sharedKey,
                    type = PacketType.FILE_CHUNK,
                    onlineTargets = targets
                )
                if (res.deliveredToTransport) anySent = true
                lastRoute = res.route
            }
            AutoRoutingEngine.DispatchResult(lastRoute, anySent)
        } else {
            routingEngine.sendBinaryPayloadWithResult(
                messageId = messageId,
                senderId = store.deviceId,
                receiverId = targetWireId,
                rawBytes = sendBytes,
                sharedKey = sharedKey,
                type = type,
                mimeType = mimeType,
                fileName = fileName,
                onlineTargets = targets
            )
        }

        if ((isOfflineNow || !result.deliveredToTransport) && sendBytes.size <= 512 * 1024) {
            val usesEcdh = !sharedKey.contentEquals(CryptoManager.deriveBootstrapKey(store.deviceId, targetWireId))
            val bridgePkt = HybridPacket(
                messageId = messageId,
                senderId = store.deviceId,
                receiverId = targetWireId,
                encryptedPayload = CryptoManager.encodeBase64(CryptoManager.encryptBytes(sendBytes, sharedKey)),
                ttl = com.airhybrid.app.transports.MeshRelayManager.MAX_MESH_TTL,
                type = type,
                senderName = store.displayName,
                senderUsername = store.username,
                senderUserId = store.userId,
                senderPublicKey = store.publicKeyBase64,
                mimeType = mimeType,
                fileName = fileName,
                usesEcdh = usesEcdh
            )
            runCatching { meshRelayManager.broadcastHybridPacket(bridgePkt, targetWireId) }
        }

        val finalStatus = when {
            result.deliveredToTransport && !isOfflineNow -> MessageStatus.SENT
            isOfflineNow -> MessageStatus.PENDING_MESH
            else -> MessageStatus.PENDING
        }
        if (result.deliveredToTransport && !isOfflineNow) {
            store.updateMessageStatus(convKey, messageId, finalStatus, result.route)
            val peerObj = store.getPeerByAnyId(convKey)
            if (peerObj?.isAccepted != true) {
                val preview = when (type) {
                    PacketType.IMAGE -> "Sent a photo"
                    PacketType.VOICE -> "Sent a voice message"
                    else -> fileName.ifBlank { "Sent an attachment" }
                }
                serviceScope.launch {
                    FirebaseSyncManager.sendMessageRequestToFirestore(
                        context = this@RelayService,
                        store = store,
                        targetUsername = peerObj?.username.orEmpty().ifBlank { convKey },
                        targetUserId = peerObj?.userId.orEmpty(),
                        targetDeviceId = targetWireId,
                        preview = preview
                    )
                }
            }
        }
        return initialMessage.copy(routeMode = result.route, deliveryStatus = finalStatus)
    }

    suspend fun sendCallSignal(peerIdOrKey: String, signalJson: String): RouteMode {
        val convKey = store.resolveConversationKey(peerIdOrKey)
        val targets = resolveWireTargets(peerIdOrKey)
        if (store.isAccountRestricted()) return routingEngine.activeRoute.value
        val targetWireId = store.getPeerByAnyId(convKey)?.id ?: targets.firstOrNull() ?: peerIdOrKey
        routingEngine.sendControlPacketAllTransports(targetWireId, PacketType.CALL_SIGNAL, signalJson, targets)
        return routingEngine.activeRoute.value
    }

    suspend fun sendCallSignalAllTransports(peerIdOrKey: String, signalJson: String) {
        val convKey = store.resolveConversationKey(peerIdOrKey)
        val targets = resolveWireTargets(peerIdOrKey)
        if (store.isAccountRestricted()) return
        val targetWireId = store.getPeerByAnyId(convKey)?.id ?: targets.firstOrNull() ?: peerIdOrKey
        routingEngine.sendControlPacketAllTransports(targetWireId, PacketType.CALL_SIGNAL, signalJson, targets)
    }

    /**
     * Reliable two-way call control (CALL_END / CALL_REJECT / CALL_ACCEPT / CALL_RINGING) sent across
     * ALL active transports in parallel with an immediate retry so the remote call UI never hangs.
     */
    suspend fun sendCallControlAllTransports(
        peerIdOrKey: String,
        action: String,
        isVideo: Boolean = false,
        callId: String = ""
    ) {
        val convKey = store.resolveConversationKey(peerIdOrKey)
        val sentTargets = resolveWireTargets(peerIdOrKey)
        if (store.isAccountRestricted() && action != "CALL_END" && action != "CALL_REJECT") {
            return
        }
        if (sentTargets.isNotEmpty()) {
            if (onlineTransport.isConnected()) onlineTransport.ensureMediaConnected()
        }
        val primaryTarget = store.getPeerByAnyId(convKey)?.id ?: sentTargets.firstOrNull() ?: peerIdOrKey
        val json = org.json.JSONObject().apply {
            put("action", action)
            put("convKey", convKey)
            if (callId.isNotEmpty()) put("callId", callId)
            put("video", isVideo)
            put("ts", System.currentTimeMillis())
        }.toString()
        Log.d(TAG_CALL, "SIGNAL_OUT action=$action peer=$convKey callId=$callId targets=$sentTargets")
        routingEngine.sendControlPacketAllTransports(primaryTarget, PacketType.CALL_SIGNAL, json, sentTargets)
        if (action == "CALL_END" || action == "CALL_REJECT") {
            delay(300)
            routingEngine.sendControlPacketAllTransports(primaryTarget, PacketType.CALL_SIGNAL, json, sentTargets)
        }
    }

    fun sendOnlineCallMedia(peerIdOrKey: String, payload: ByteArray): Boolean {
        if (!onlineTransport.isConnected()) return false
        return onlineTransport.sendCallMedia(resolvePreferredMediaTargets(peerIdOrKey), payload)
    }

    fun wasCallEnded(callId: String): Boolean {
        val ts = if (callId.isNotBlank()) endedCallIds[callId] else null
        return ts != null && System.currentTimeMillis() - ts < 2 * 60 * 1000L
    }

    fun consumePendingOfferSignal(callId: String): String? =
        if (callId.isBlank()) null else pendingOfferSignalsByCallId.remove(callId)

    fun peekPendingOfferSignal(callId: String): String? =
        if (callId.isBlank()) null else pendingOfferSignalsByCallId[callId]

    fun clearPendingOfferSignal(callId: String) {
        if (callId.isNotBlank()) pendingOfferSignalsByCallId.remove(callId)
    }

    fun consumePendingAnswerSignal(callId: String): String? =
        if (callId.isBlank()) null else pendingAnswerSignalsByCallId.remove(callId)

    fun consumePendingIceCandidates(callId: String): List<String> {
        if (callId.isBlank()) return emptyList()
        val list = pendingIceCandidatesByCallId.remove(callId) ?: return emptyList()
        return synchronized(list) { list.toList() }
    }

    fun endCallFromUi(
        peerIdOrKey: String,
        action: String,
        isVideo: Boolean,
        callId: String,
        sendRemoteSignal: Boolean
    ) {
        stopIncomingCallAlert()
        setActiveCall(null)
        if (callId.isNotBlank()) {
            endedCallIds[callId] = System.currentTimeMillis()
        }
        val convKey = store.resolveConversationKey(peerIdOrKey)
        _callEvents.tryEmit(CallEvent.Ended(convKey, callId, action))
        if (sendRemoteSignal) {
            serviceScope.launch {
                sendCallControlAllTransports(convKey, action, isVideo, callId)
            }
        }
    }

    private fun resolvePreferredMediaTargets(peerIdOrKey: String): List<String> {
        val convKey = store.resolveConversationKey(peerIdOrKey)
        val peer = store.getPeerByAnyId(convKey) ?: store.getPeerByAnyId(peerIdOrKey)
        val uname = peer?.username?.trim()?.lowercase()?.removePrefix("@").orEmpty()
        if (uname.isNotEmpty()) return listOf(uname)
        return resolveWireTargets(peerIdOrKey)
    }

    private fun resolveWireTargets(peerIdOrKey: String): List<String> {
        val convKey = store.resolveConversationKey(peerIdOrKey)
        val peer = store.getPeerByAnyId(convKey) ?: store.getPeerByAnyId(peerIdOrKey)
        return listOfNotNull(
            peer?.id,
            peer?.username?.takeIf { it.isNotBlank() },
            peer?.userId?.takeIf { it.isNotBlank() },
            peerIdOrKey.takeIf { it.isNotBlank() }
        ).map { it.trim().lowercase().removePrefix("@") }
            .filter { it.isNotEmpty() && it != "*" }
            .distinct()
    }

    // --- Friend Requests, Follows, Message Requests & Unfriend (Real-Time Firestore + Optimistic UI) ---

    suspend fun sendFriendRequest(targetPeer: Peer): Result<Peer?> {
        val convKey = store.resolveConversationKey(
            targetPeer.username.ifBlank { targetPeer.email.ifBlank { targetPeer.userId.ifBlank { targetPeer.id } } }
        )
        // Mutual Auto-Accept: if target already sent us a request, confirm bidirectionally right away!
        val mutualIncoming = store.getIncomingRequests().firstOrNull { inc ->
            inc.id == convKey ||
                inc.peerId == targetPeer.id ||
                (targetPeer.username.isNotBlank() && inc.username.equals(targetPeer.username, ignoreCase = true)) ||
                (targetPeer.userId.isNotBlank() && inc.userId == targetPeer.userId)
        }
        if (mutualIncoming != null) {
            val peer = acceptFriendRequest(mutualIncoming)
            return Result.success(peer)
        }

        val entry = FriendRequestEntry(
            id = convKey,
            peerId = targetPeer.id,
            userId = targetPeer.userId,
            name = targetPeer.name.ifBlank { targetPeer.username.ifBlank { targetPeer.id.take(8) } },
            username = targetPeer.username,
            email = targetPeer.email,
            avatarPath = targetPeer.avatarPath,
            timestamp = System.currentTimeMillis(),
            isIncoming = false,
            route = routingEngine.activeRoute.value
        )
        // Optimistic UI update before network completes
        store.upsertOutgoingRequest(entry)
        store.upsertKnownPeerOnly(targetPeer.copy(isAccepted = false))

        if (networkMonitor.hasInternet() && FirebaseSyncManager.initIfConfigured(this)) {
            val fsRes = FirebaseSyncManager.sendFriendRequestToFirestore(
                context = this,
                store = store,
                targetUsername = targetPeer.username,
                targetUserId = targetPeer.userId,
                targetDeviceId = targetPeer.id
            )
            if (fsRes.isFailure) {
                // Roll back optimistic state on explicit Firestore rejection (e.g. Request Privacy block)
                store.removeOutgoingRequest(convKey)
                return Result.failure(fsRes.exceptionOrNull() ?: IllegalStateException("Request rejected"))
            }
        }

        val payload = org.json.JSONObject().apply {
            put("action", "FRIEND_REQUEST")
            put("name", store.displayName)
            put("username", store.username)
            put("userId", store.userId)
            put("ts", System.currentTimeMillis())
        }.toString()
        val targets = listOfNotNull(
            targetPeer.username.takeIf { it.isNotBlank() },
            targetPeer.userId.takeIf { it.isNotBlank() },
            targetPeer.id.takeIf { it.isNotBlank() }
        ).distinct()
        val primary = targets.firstOrNull()
        if (primary != null) {
            routingEngine.sendControlPacketAllTransports(primary, PacketType.FRIEND_REQUEST, payload, targets)
        }
        return Result.success(null)
    }

    suspend fun followUser(targetPeer: Peer): Result<Peer?> {
        val convKey = store.resolveConversationKey(
            targetPeer.username.ifBlank { targetPeer.userId.ifBlank { targetPeer.id } }
        )
        store.addFollowingKey(convKey)
        store.upsertKnownPeerOnly(targetPeer.copy(isAccepted = targetPeer.isAccepted))

        val isFollowerOfMe = store.getFollowers().any { f ->
            f.id == convKey ||
                f.peerId == targetPeer.id ||
                (targetPeer.username.isNotBlank() && f.username.equals(targetPeer.username, ignoreCase = true))
        }

        if (networkMonitor.hasInternet() && FirebaseSyncManager.initIfConfigured(this)) {
            val fsRes = FirebaseSyncManager.sendFollowToFirestore(
                context = this,
                store = store,
                targetUsername = targetPeer.username,
                targetUserId = targetPeer.userId,
                targetDeviceId = targetPeer.id
            )
            if (fsRes.isFailure) {
                store.removeFollowingKey(convKey)
                return Result.failure(fsRes.exceptionOrNull() ?: IllegalStateException("Follow failed"))
            }
        }

        val payload = org.json.JSONObject().apply {
            put("action", "FOLLOW")
            put("name", store.displayName)
            put("username", store.username)
            put("userId", store.userId)
            put("ts", System.currentTimeMillis())
        }.toString()
        val targets = listOfNotNull(
            targetPeer.username.takeIf { it.isNotBlank() },
            targetPeer.userId.takeIf { it.isNotBlank() },
            targetPeer.id.takeIf { it.isNotBlank() }
        ).distinct()
        val primary = targets.firstOrNull()
        if (primary != null) {
            routingEngine.sendControlPacketAllTransports(primary, PacketType.FOLLOW_EVENT, payload, targets)
        }

        // Follow Back -> Mutual Friends: move both users seamlessly into "Your friends"
        if (isFollowerOfMe) {
            val entry = FriendRequestEntry(
                id = convKey,
                peerId = targetPeer.id,
                userId = targetPeer.userId,
                name = targetPeer.displayTitle(),
                username = targetPeer.username.ifBlank { convKey },
                avatarPath = targetPeer.avatarPath,
                timestamp = System.currentTimeMillis(),
                isIncoming = true,
                route = RouteMode.ONLINE
            )
            val friend = acceptFriendRequest(entry)
            return Result.success(friend)
        }
        return Result.success(null)
    }

    suspend fun removeFollowerFromMe(entry: FriendRequestEntry) {
        store.removeFollower(entry.id)
        cancelRequestNotification("follow_${entry.id}")
        if (networkMonitor.hasInternet() && FirebaseSyncManager.initIfConfigured(this)) {
            FirebaseSyncManager.removeFollowerFromMeInFirestore(this, store, entry.id)
        }
    }

    suspend fun unfollowUser(targetPeerOrKey: String) {
        val convKey = store.resolveConversationKey(targetPeerOrKey)
        store.removeFollowingKey(convKey)
        if (networkMonitor.hasInternet() && FirebaseSyncManager.initIfConfigured(this)) {
            FirebaseSyncManager.removeFollowInFirestore(this, store, convKey)
        }
    }

    suspend fun acceptFriendRequest(entry: FriendRequestEntry): Peer {
        return acceptFriendRequestResult(entry).getOrElse {
            store.acceptIncomingRequest(entry)
        }
    }

    suspend fun acceptFriendRequestResult(entry: FriendRequestEntry): Result<Peer> {
        store.recordDismissedRequestKeys(
            listOf(entry.id, entry.username, entry.userId, entry.peerId),
            maxOf(System.currentTimeMillis(), entry.timestamp)
        )
        val acceptedPeer = store.acceptIncomingRequest(entry)
        cancelRequestNotification(entry.id)
        if (networkMonitor.hasInternet() && FirebaseSyncManager.initIfConfigured(this)) {
            val fsRes = FirebaseSyncManager.confirmFriendRequestBidirectional(this, store, entry)
            if (fsRes.isFailure) {
                return Result.failure(fsRes.exceptionOrNull() ?: IllegalStateException("Could not confirm friend"))
            }
        }
        val payload = org.json.JSONObject().apply {
            put("action", "FRIEND_ACCEPT")
            put("name", store.displayName)
            put("username", store.username)
            put("userId", store.userId)
            put("ts", System.currentTimeMillis())
        }.toString()
        val targets = resolveWireTargets(acceptedPeer.canonicalConversationKey())
        routingEngine.sendControlPacketAllTransports(acceptedPeer.id, PacketType.FRIEND_ACCEPT, payload, targets)
        syncMyAvatarToPeerAsync(acceptedPeer.id)
        _peerUpdates.tryEmit(acceptedPeer)
        return Result.success(acceptedPeer)
    }

    suspend fun rejectFriendRequest(entry: FriendRequestEntry): Result<Unit> {
        store.recordDismissedRequestKeys(
            listOf(entry.id, entry.username, entry.userId, entry.peerId),
            maxOf(System.currentTimeMillis(), entry.timestamp)
        )
        store.removeIncomingRequest(entry.id)
        cancelRequestNotification(entry.id)
        if (networkMonitor.hasInternet() && FirebaseSyncManager.initIfConfigured(this)) {
            val fsRes = FirebaseSyncManager.deleteFriendRequestInFirestore(
                this,
                store,
                entry.username.ifBlank { entry.id },
                isOutgoing = false
            )
            if (fsRes.isFailure) {
                return Result.failure(fsRes.exceptionOrNull() ?: IllegalStateException("Could not delete request"))
            }
        }
        val payload = org.json.JSONObject().apply {
            put("action", "FRIEND_REJECT")
            put("ts", System.currentTimeMillis())
        }.toString()
        val targets = listOfNotNull(
            entry.username.takeIf { it.isNotBlank() },
            entry.userId.takeIf { it.isNotBlank() },
            entry.peerId.takeIf { it.isNotBlank() }
        ).distinct()
        routingEngine.sendControlPacketAllTransports(entry.peerId, PacketType.FRIEND_REJECT, payload, targets)
        return Result.success(Unit)
    }

    suspend fun cancelOutgoingRequest(entry: FriendRequestEntry): Result<Unit> {
        store.removeOutgoingRequest(entry.id)
        if (networkMonitor.hasInternet() && FirebaseSyncManager.initIfConfigured(this)) {
            val fsRes = FirebaseSyncManager.deleteFriendRequestInFirestore(
                this,
                store,
                entry.username.ifBlank { entry.id },
                isOutgoing = true
            )
            if (fsRes.isFailure) {
                return Result.failure(fsRes.exceptionOrNull() ?: IllegalStateException("Could not cancel request"))
            }
        }
        val payload = org.json.JSONObject().apply {
            put("action", "FRIEND_REJECT")
            put("ts", System.currentTimeMillis())
        }.toString()
        val targets = listOfNotNull(
            entry.username.takeIf { it.isNotBlank() },
            entry.userId.takeIf { it.isNotBlank() },
            entry.peerId.takeIf { it.isNotBlank() }
        ).distinct()
        routingEngine.sendControlPacketAllTransports(entry.peerId, PacketType.FRIEND_REJECT, payload, targets)
        return Result.success(Unit)
    }

    suspend fun acceptMessageRequest(entry: com.airhybrid.app.core.MessageRequestEntry): Peer {
        val acceptedPeer = store.acceptMessageRequest(entry)
        cancelRequestNotification("msgreq_${entry.id}")
        if (networkMonitor.hasInternet() && FirebaseSyncManager.initIfConfigured(this)) {
            FirebaseSyncManager.acceptMessageRequestInFirestore(this, store, entry)
        }
        val payload = org.json.JSONObject().apply {
            put("action", "FRIEND_ACCEPT")
            put("name", store.displayName)
            put("username", store.username)
            put("userId", store.userId)
            put("ts", System.currentTimeMillis())
        }.toString()
        val targets = resolveWireTargets(acceptedPeer.canonicalConversationKey())
        routingEngine.sendControlPacketAllTransports(acceptedPeer.id, PacketType.FRIEND_ACCEPT, payload, targets)
        syncMyAvatarToPeerAsync(acceptedPeer.id)
        _peerUpdates.tryEmit(acceptedPeer)
        return acceptedPeer
    }

    suspend fun deleteMessageRequest(entry: com.airhybrid.app.core.MessageRequestEntry) {
        store.removeMessageRequest(entry.id)
        store.clearChat(entry.id)
        cancelRequestNotification("msgreq_${entry.id}")
        if (networkMonitor.hasInternet() && FirebaseSyncManager.initIfConfigured(this)) {
            FirebaseSyncManager.deleteMessageRequestInFirestore(this, store, entry.id)
        }
    }

    suspend fun unfriendPeer(peer: Peer) {
        val convKey = peer.canonicalConversationKey()
        store.unfriendPeer(convKey)
        if (networkMonitor.hasInternet() && FirebaseSyncManager.initIfConfigured(this)) {
            FirebaseSyncManager.unfriendBidirectionalInFirestore(this, store, convKey)
        }
        _peerUpdates.tryEmit(peer.copy(isAccepted = false))
    }

    fun meshRadarStats(): String {
        val lanCount = lanTransport.getDiscoveredPeers().size
        val meshCount = meshRelayManager.neighborCount()
        val meshBuf = meshRelayManager.bufferedRelayCount()
        val dtnCount = dtnBuffer.getAllIds().size
        val avgHops = dtnBuffer.getAllPackets().let { list ->
            if (list.isEmpty()) 0.0 else list.map { it.hopCount }.average()
        }
        val throttled = store.isBatterySaverThrottled()
        return buildString {
            append("• LAN peers reachable: $lanCount\n")
            append("• Wi-Fi/LAN Bridge neighbors: $meshCount\n")
            append("• Mesh Relay buffer (max 4 hops): $meshBuf packets\n")
            append("• DTN Relay buffer (TTL=25): $dtnCount packets\n")
            append("• Average relay hops: ${String.format(java.util.Locale.US, "%.1f", avgHops)}\n")
            append("• Battery Saver Relay (<15%): ${if (throttled) "ACTIVE (SOS prioritized)" else "OFF"}")
        }
    }

    suspend fun sendLocation(peerIdOrKey: String, lat: Double, lng: Double, label: String): ChatMessage {
        val convKey = store.resolveConversationKey(peerIdOrKey)
        val payload = org.json.JSONObject().apply {
            put("lat", lat)
            put("lng", lng)
            put("label", label.ifBlank { "Shared Location" })
        }.toString()
        val messageId = java.util.UUID.randomUUID().toString()
        val msg = ChatMessage(
            id = messageId,
            peerId = convKey,
            senderId = store.deviceId,
            isOutgoing = true,
            type = PacketType.LOCATION,
            text = payload,
            timestamp = System.currentTimeMillis(),
            routeMode = routingEngine.activeRoute.value,
            deliveryStatus = MessageStatus.PENDING
        )
        if (store.isAccountRestricted()) return msg
        store.appendMessage(msg)
        val targetWireId = store.getPeerByAnyId(convKey)?.id ?: peerIdOrKey
        val res = routingEngine.sendMessageWithResult(
            messageId = messageId,
            senderId = store.deviceId,
            receiverId = targetWireId,
            plainText = payload,
            sharedKey = store.deriveSessionKey(targetWireId),
            type = PacketType.LOCATION,
            onlineTargets = resolveWireTargets(convKey)
        )
        if (res.deliveredToTransport) store.updateMessageStatus(convKey, messageId, MessageStatus.SENT, res.route)
        return msg.copy(routeMode = res.route)
    }

    suspend fun sendContactCard(peerIdOrKey: String, contact: Peer): ChatMessage {
        val convKey = store.resolveConversationKey(peerIdOrKey)
        val payload = org.json.JSONObject().apply {
            put("name", contact.displayTitle())
            put("username", contact.username)
            put("userId", contact.userId.ifBlank { contact.id.take(8) })
            put("id", contact.id)
        }.toString()
        val messageId = java.util.UUID.randomUUID().toString()
        val msg = ChatMessage(
            id = messageId,
            peerId = convKey,
            senderId = store.deviceId,
            isOutgoing = true,
            type = PacketType.CONTACT_CARD,
            text = payload,
            timestamp = System.currentTimeMillis(),
            routeMode = routingEngine.activeRoute.value,
            deliveryStatus = MessageStatus.PENDING
        )
        if (store.isAccountRestricted()) return msg
        store.appendMessage(msg)
        val targetWireId = store.getPeerByAnyId(convKey)?.id ?: peerIdOrKey
        val res = routingEngine.sendMessageWithResult(
            messageId = messageId,
            senderId = store.deviceId,
            receiverId = targetWireId,
            plainText = payload,
            sharedKey = store.deriveSessionKey(targetWireId),
            type = PacketType.CONTACT_CARD,
            onlineTargets = resolveWireTargets(convKey)
        )
        if (res.deliveredToTransport) store.updateMessageStatus(convKey, messageId, MessageStatus.SENT, res.route)
        return msg.copy(routeMode = res.route)
    }

    suspend fun sendSosBroadcast(messageText: String, lat: Double?, lng: Double?) {
        val sosId = java.util.UUID.randomUUID().toString()
        seenSosIds[sosId] = System.currentTimeMillis()
        val payload = org.json.JSONObject().apply {
            put("sosId", sosId)
            put("name", store.displayName)
            put("username", store.username)
            put("userId", store.userId)
            put("text", messageText.ifBlank { "Emergency! I need help." })
            if (lat != null && lng != null) {
                put("lat", lat)
                put("lng", lng)
            }
            put("ts", System.currentTimeMillis())
        }.toString()
        val packet = HybridPacket(
            messageId = sosId,
            senderId = store.deviceId,
            receiverId = HybridPacket.BROADCAST_RECEIVER,
            encryptedPayload = com.airhybrid.app.core.CryptoManager.encrypt(
                payload,
                store.deriveSessionKey(HybridPacket.BROADCAST_RECEIVER)
            ),
            ttl = HybridPacket.MAX_TTL,
            type = PacketType.SOS_BROADCAST,
            senderName = store.displayName,
            senderUsername = store.username,
            senderUserId = store.userId,
            senderPublicKey = store.publicKeyBase64
        )
        dtnBuffer.put(packet)
        routingEngine.sendRawPacketOverBestMesh(packet)
    }

    fun cancelRequestNotification(idOrKey: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.cancel(NOTIF_ID_REQ_BASE + (idOrKey.hashCode() and 0x0FFF)) }
    }

    fun resolveLanAddress(peerId: String): String? =
        lanTransport.getPeerAddress(peerId)?.first

    fun resolveCallTargetIp(peerId: String): String? {
        val peer = store.getPeer(peerId)
        return lanTransport.getPeerAddress(peerId)?.first
            ?: peer?.lanIp?.takeIf { it.contains('.') }
            ?: meshTransport.getPrimaryActiveHost()
            ?: peer?.address?.takeIf { it.contains('.') }
    }

    /** Returns an active LAN/Wi-Fi Direct peer IP ONLY when the local LAN transport currently sees it. */
    fun resolveLiveLanCallIp(peerId: String): String? {
        return lanTransport.getPeerAddress(peerId)?.first
            ?: meshTransport.getPrimaryActiveHost()
    }

    /**
     * Passive discovery stores peers strictly in the hidden knownPeers routing cache.
     * Already-accepted contacts get their live route/IP updated in-place without duplicating.
     */
    private fun handleDiscoveredPeer(peer: Peer) {
        if (peer.id == store.deviceId) return
        store.upsertKnownPeerOnly(peer)
        _peerUpdates.tryEmit(peer)
        if (peer.publicKeyBase64.isEmpty() && peer.route == RouteMode.LAN) {
            serviceScope.launch {
                runCatching { routingEngine.sendHandshake(peer.id) }
            }
        }
    }

    private fun handlePacketForMe(packet: HybridPacket, decryptedBytes: ByteArray, route: RouteMode) {
        val existing = store.getPeerByAnyId(packet.senderId)
            ?: packet.senderUsername.takeIf { it.isNotBlank() }?.let { store.getPeerByAnyId(it) }
            ?: packet.senderUserId.takeIf { it.isNotBlank() }?.let { store.getPeerByAnyId(it) }
            ?: packet.senderEmail.takeIf { it.isNotBlank() }?.let { store.getPeerByAnyId(it) }
        val resolvedUser = packet.senderUsername.ifBlank { existing?.username.orEmpty() }
        val resolvedName = com.airhybrid.app.core.DisplayNameUtils.pickBetterDisplayName(
            existing?.name.orEmpty(),
            packet.senderName,
            resolvedUser
        )
        val peer = Peer(
            id = packet.senderId,
            name = resolvedName.ifBlank { packet.senderId.take(8) },
            username = resolvedUser,
            userId = packet.senderUserId.ifBlank { existing?.userId.orEmpty() },
            email = packet.senderEmail.ifBlank { existing?.email.orEmpty() },
            lastSeen = System.currentTimeMillis(),
            route = route,
            publicKeyBase64 = packet.senderPublicKey,
            avatarPath = existing?.avatarPath.orEmpty(),
            isAccepted = existing?.isAccepted == true ||
                packet.type == PacketType.FRIEND_ACCEPT
        )
        if (peer.isAccepted) {
            store.upsertPeer(peer)
        } else {
            store.upsertKnownPeerOnly(peer)
        }
        val convKey = store.resolveConversationKey(
            peer.username.ifBlank { peer.email.ifBlank { packet.senderId } }
        )
        store.registerPeerAliases(peer, convKey)
        _peerUpdates.tryEmit(peer)

        when (packet.type) {
            PacketType.HANDSHAKE -> {
                syncMyAvatarToPeerAsync(packet.senderId)
            }

            PacketType.AVATAR_SYNC -> {
                if (packet.fileName == "REMOVE" || decryptedBytes.isEmpty()) {
                    store.deletePeerAvatar(convKey)
                    store.setPeerAvatarPath(convKey, "")
                } else {
                    val saved = store.savePeerAvatar(convKey, decryptedBytes)
                    com.airhybrid.app.core.ImageCacheHelper.invalidatePath(saved.absolutePath)
                    store.setPeerAvatarPath(convKey, saved.absolutePath)
                }
                _peerUpdates.tryEmit(peer)
            }

            PacketType.MESSAGE_EDIT -> {
                val obj = runCatching { org.json.JSONObject(String(decryptedBytes, Charsets.UTF_8)) }.getOrNull()
                val msgId = obj?.optString("msgId").orEmpty()
                val newText = obj?.optString("newText").orEmpty()
                if (msgId.isNotEmpty() && store.editMessage(convKey, msgId, newText)) {
                    _messageUpdates.tryEmit(convKey)
                }
            }

            PacketType.MESSAGE_DELETE -> {
                val obj = runCatching { org.json.JSONObject(String(decryptedBytes, Charsets.UTF_8)) }.getOrNull()
                val msgId = obj?.optString("msgId").orEmpty()
                if (msgId.isNotEmpty() && store.markMessageDeletedForEveryone(convKey, msgId, byMe = false)) {
                    _messageUpdates.tryEmit(convKey)
                }
            }

            PacketType.ACK -> {
                val ackId = String(decryptedBytes, Charsets.UTF_8)
                dtnBuffer.removeById(ackId)
                store.markMessageDelivered(convKey, ackId)
                _deliveryAcks.tryEmit(convKey to ackId)
            }

            PacketType.HAVE_IDS -> {
                val peerIds = runCatching {
                    val arr = org.json.JSONArray(String(decryptedBytes, Charsets.UTF_8))
                    buildSet {
                        for (i in 0 until arr.length()) add(arr.getString(i))
                    }
                }.getOrDefault(emptySet())
                serviceScope.launch {
                    dtnBuffer.getMissingPackets(peerIds).take(25).forEach { pkt ->
                        routingEngine.sendRawPacketOverBestMesh(pkt)
                    }
                }
            }

            PacketType.FILE_CHUNK -> {
                val res = ChunkManager.acceptChunk(String(decryptedBytes, Charsets.UTF_8))
                if (res is ChunkManager.Result.Complete) {
                    val file = store.saveOwnMediaFile(res.fileName, res.bytes)
                    val label = when (res.mediaType) {
                        PacketType.VOICE -> "Voice note"
                        PacketType.IMAGE -> "Photo"
                        else -> res.fileName
                    }
                    val msg = ChatMessage(
                        id = res.fileId,
                        peerId = convKey,
                        senderId = packet.senderId,
                        isOutgoing = false,
                        type = res.mediaType,
                        attachmentPath = file.absolutePath,
                        attachmentName = res.fileName,
                        mimeType = res.mimeType,
                        timestamp = packet.timestamp,
                        routeMode = route,
                        delivered = true,
                        deliveryStatus = MessageStatus.DELIVERED
                    )
                    deliverIncomingMessage(msg, peer.displayTitle(), label, convKey)
                    sendAckAsync(packet.senderId, res.fileId, resolveWireTargets(convKey))
                }
            }

            PacketType.CHUNK_NACK, PacketType.VERIFIED_GRANT -> {
                // Reserved for future selective chunk resend / verified roster packets arrive on dedicated topic
            }

            PacketType.FRIEND_REQUEST, PacketType.FOLLOW_EVENT -> {
                val obj = runCatching { org.json.JSONObject(String(decryptedBytes, Charsets.UTF_8)) }.getOrNull()
                val action = obj?.optString("action").orEmpty()
                val reqName = obj?.optString("name").orEmpty().ifBlank { peer.name }
                val reqUser = obj?.optString("username").orEmpty().ifBlank { peer.username }
                val reqUid = obj?.optString("userId").orEmpty().ifBlank { peer.userId }
                val reqEmail = obj?.optString("email").orEmpty().ifBlank { peer.email }
                val entry = FriendRequestEntry(
                    id = convKey,
                    peerId = packet.senderId,
                    userId = reqUid,
                    name = reqName,
                    username = reqUser,
                    email = reqEmail,
                    avatarPath = peer.avatarPath,
                    timestamp = packet.timestamp,
                    isIncoming = true,
                    route = route
                )
                if (reqUser.isNotBlank()) {
                    store.upsertDiscoverUser(
                        com.airhybrid.app.core.DiscoverUser(
                            deviceId = packet.senderId,
                            username = reqUser,
                            userId = reqUid,
                            name = reqName,
                            publicKey = packet.senderPublicKey
                        )
                    )
                }

                if (action == "FOLLOW") {
                    store.upsertFollower(entry)
                    if (store.isFollowingKey(convKey)) {
                        serviceScope.launch {
                            val accepted = acceptFriendRequest(entry)
                            showFriendRequestNotification(
                                accepted.canonicalConversationKey(),
                                "Mutual Follow! You're now Friends",
                                "$reqName (@${reqUser.ifBlank { accepted.username }}) followed back — moved to Your friends!",
                                openChatInstead = true
                            )
                        }
                    } else {
                        showFriendRequestNotification(
                            "follow_$convKey",
                            "New Follower",
                            "$reqName (@${reqUser.ifBlank { reqName }}) started following you",
                            openChatInstead = false
                        )
                    }
                    return
                }

                val isAllowed = when (store.requestPrivacy) {
                    com.airhybrid.app.core.RequestPrivacy.EVERYONE -> true
                    com.airhybrid.app.core.RequestPrivacy.FOLLOWERS_ONLY -> store.isFollowerOrFollowing(convKey)
                    com.airhybrid.app.core.RequestPrivacy.NO_ONE -> false
                }
                if (!isAllowed) return

                // Mutual Follow / Request Auto-Accept: unlock Chats immediately when both request!
                val mutualOut = store.getOutgoingRequests().firstOrNull { out ->
                    out.id == convKey ||
                        out.peerId == packet.senderId ||
                        (reqUser.isNotBlank() && out.username.equals(reqUser, ignoreCase = true)) ||
                        (reqUid.isNotBlank() && out.userId == reqUid)
                }
                if (mutualOut != null) {
                    serviceScope.launch {
                        val accepted = acceptFriendRequest(entry)
                        showFriendRequestNotification(
                            accepted.canonicalConversationKey(),
                            "Friend Request Confirmed!",
                            "@${reqUser.ifBlank { accepted.username }} accepted — you are now friends!",
                            openChatInstead = true
                        )
                    }
                    return
                }

                store.upsertIncomingRequest(entry)
                val body = "@${reqUser.ifBlank { reqName }} sent you a friend request."
                showFriendRequestNotification(convKey, "New Friend Request", body, openChatInstead = false)
            }

            PacketType.FRIEND_ACCEPT -> {
                val obj = runCatching { org.json.JSONObject(String(decryptedBytes, Charsets.UTF_8)) }.getOrNull()
                val accName = obj?.optString("name").orEmpty().ifBlank { peer.displayTitle() }
                store.removeOutgoingRequest(convKey)
                store.removeIncomingRequest(convKey)
                store.upsertPeer(peer.copy(name = accName, isAccepted = true))
                syncMyAvatarToPeerAsync(packet.senderId)
                _peerUpdates.tryEmit(peer)
                showFriendRequestNotification(
                    convKey,
                    "Friend Request Accepted",
                    "$accName accepted your request. Tap to chat!",
                    openChatInstead = true
                )
            }

            PacketType.FRIEND_REJECT -> {
                store.removeOutgoingRequest(convKey)
                store.removeIncomingRequest(convKey)
            }

            PacketType.READ_RECEIPT -> {
                store.markOutgoingMessagesRead(convKey)
            }

            PacketType.TYPING -> {
                val obj = runCatching { org.json.JSONObject(String(decryptedBytes, Charsets.UTF_8)) }.getOrNull()
                setPeerTyping(convKey, obj?.optBoolean("typing", false) == true)
            }

            PacketType.MSG_REACTION -> {
                val obj = runCatching { org.json.JSONObject(String(decryptedBytes, Charsets.UTF_8)) }.getOrNull()
                val msgId = obj?.optString("msgId").orEmpty()
                val emoji = obj?.optString("emoji").orEmpty()
                if (msgId.isNotEmpty()) {
                    store.setMessageReaction(convKey, msgId, emoji)
                }
            }

            PacketType.PIN_MESSAGE -> {
                val obj = runCatching { org.json.JSONObject(String(decryptedBytes, Charsets.UTF_8)) }.getOrNull()
                val msgId = obj?.optString("msgId").orEmpty()
                if (msgId.isNotEmpty()) {
                    store.togglePinMessage(convKey, msgId)
                }
            }

            PacketType.NOTE_SYNC -> {
                val obj = runCatching { org.json.JSONObject(String(decryptedBytes, Charsets.UTF_8)) }.getOrNull()
                val note = obj?.let { com.airhybrid.app.core.NoteEntry.fromJson(it) }
                if (note != null && !note.isExpired()) {
                    store.upsertNote(note.copy(peerKey = convKey, isMine = false, avatarPath = peer.avatarPath))
                }
            }

            PacketType.STORY_SYNC -> {
                val obj = runCatching { org.json.JSONObject(String(decryptedBytes, Charsets.UTF_8)) }.getOrNull()
                val story = obj?.let { com.airhybrid.app.core.StoryEntry.fromJson(it) }
                if (story != null && !story.isExpired()) {
                    store.upsertStory(story.copy(peerKey = convKey, isMine = false))
                }
            }

            PacketType.PROFILE_SYNC -> {
                val obj = runCatching { org.json.JSONObject(String(decryptedBytes, Charsets.UTF_8)) }.getOrNull() ?: return
                val updated = peer.copy(
                    bio = obj.optString("bio", peer.bio),
                    emojiStatus = obj.optString("emojiStatus", peer.emojiStatus),
                    accentHex = obj.optString("accentHex", peer.accentHex),
                    name = obj.optString("name", peer.name)
                )
                if (peer.isAccepted) store.upsertPeer(updated) else store.upsertKnownPeerOnly(updated)
                _peerUpdates.tryEmit(updated)
            }

            PacketType.COMMUNITY_MSG, PacketType.COMMUNITY_POLL -> {
                // Strict Opt-In: if NOT joined, drop silently with ZERO storage or notification
                if (!store.isCommunityMember) return
                val obj = runCatching { org.json.JSONObject(String(decryptedBytes, Charsets.UTF_8)) }.getOrNull() ?: return
                val raw = com.airhybrid.app.core.CommunityMessage.fromJson(obj) ?: return
                // Enforce banned/muted sender filtering (owner can never be banned/muted)
                if (store.isCommunityUserBanned(raw.senderUsername, raw.senderUserId)) return
                if (store.isCommunityUserMuted(raw.senderUsername, raw.senderUserId)) return
                val verifiedRole = store.resolveCommunityRole(raw.senderUserId, raw.senderUsername, raw.senderRole)
                // Enforce Announcements posting strictly for OWNER / ADMIN / MOD
                if (raw.roomId == com.airhybrid.app.core.CommunitySubRoom.ANNOUNCEMENTS.id && verifiedRole.isBlank()) {
                    return
                }
                val cm = raw.copy(isMine = false, senderRole = verifiedRole)
                store.addCommunityMessage(cm)
                val myMention = "@${store.username}".lowercase()
                val myAlias = store.communityAlias.takeIf { it.isNotBlank() }?.let { "@$it".lowercase() }
                val isMentioned = cm.text.lowercase().contains(myMention) ||
                    (myAlias != null && cm.text.lowercase().contains(myAlias))
                if (isMentioned || !store.isCommunityMuted) {
                    val roleTag = if (verifiedRole == "OWNER") " [OWNER/ADMIN]" else if (verifiedRole == "MOD") " [MOD]" else ""
                    showIncomingMessageNotification(
                        com.airhybrid.app.core.CommunityMessage.GROUP_ID,
                        if (isMentioned) "Mentioned in AM Air Community" else "AM Air Community",
                        "${cm.senderAlias}$roleTag: ${cm.text.take(60)}"
                    )
                }
            }

            PacketType.COMMUNITY_ADMIN_ACTION -> {
                val obj = runCatching { org.json.JSONObject(String(decryptedBytes, Charsets.UTF_8)) }.getOrNull() ?: return
                val actorUser = obj.optString("actorUsername")
                val actorUid = obj.optString("actorUserId")
                val isActorOwner = store.isOwnerAccountPublic(actorUid, actorUser)
                val isActorMod = isActorOwner || store.isCommunityModerator(actorUser, actorUid)
                if (!isActorMod) return
                val action = obj.optString("action")
                val target = obj.optString("target")
                val value = obj.optString("value")
                when (action) {
                    "DELETE_MSG" -> if (target.isNotBlank()) store.deleteCommunityMessage(target)
                    "SET_MOD" -> if (isActorOwner && target.isNotBlank()) store.addCommunityModerator(target)
                    "REMOVE_MOD" -> if (isActorOwner && target.isNotBlank()) store.removeCommunityModerator(target)
                    "MUTE_USER" -> if (isActorOwner && target.isNotBlank()) store.muteCommunityUser(target)
                    "UNMUTE_USER" -> if (isActorOwner && target.isNotBlank()) store.unmuteCommunityUser(target)
                    "BAN_USER" -> if (isActorOwner && target.isNotBlank()) store.banCommunityUser(target)
                    "UNBAN_USER" -> if (isActorOwner && target.isNotBlank()) store.unbanCommunityUser(target)
                    "SLOW_MODE" -> if (isActorOwner) value.toIntOrNull()?.let { store.communitySlowModeSec = it }
                    "RETENTION" -> if (isActorOwner) value.toIntOrNull()?.let { store.communityRetentionHours = it }
                }
            }

            PacketType.COMMUNITY_POLL_VOTE -> {
                if (!store.isCommunityMember) return
                val obj = runCatching { org.json.JSONObject(String(decryptedBytes, Charsets.UTF_8)) }.getOrNull() ?: return
                val pollId = obj.optString("pollId").ifBlank { return }
                val optionIndex = obj.optInt("optionIndex", -1)
                val voterKey = obj.optString("voterKey", convKey)
                store.voteCommunityPoll(pollId, voterKey, optionIndex)
            }

            PacketType.COMMUNITY_VOICE_SIGNAL -> {
                // Reserved for drop-in Voice Lounge signaling (online-only, opt-in)
            }

            PacketType.LOCATION -> {
                val jsonText = String(decryptedBytes, Charsets.UTF_8)
                val canonicalTs = canonicalMessageTimestamp(packet.timestamp)
                val msg = ChatMessage(
                    id = packet.messageId,
                    peerId = convKey,
                    senderId = packet.senderId,
                    isOutgoing = false,
                    type = PacketType.LOCATION,
                    text = jsonText,
                    timestamp = canonicalTs,
                    routeMode = route,
                    delivered = true
                )
                deliverIncomingMessage(msg, peer.displayTitle(), "📍 Shared Location", convKey)
                sendAckAsync(packet.senderId, packet.messageId)
            }

            PacketType.CONTACT_CARD -> {
                val jsonText = String(decryptedBytes, Charsets.UTF_8)
                val canonicalTs = canonicalMessageTimestamp(packet.timestamp)
                val msg = ChatMessage(
                    id = packet.messageId,
                    peerId = convKey,
                    senderId = packet.senderId,
                    isOutgoing = false,
                    type = PacketType.CONTACT_CARD,
                    text = jsonText,
                    timestamp = canonicalTs,
                    routeMode = route,
                    delivered = true
                )
                deliverIncomingMessage(msg, peer.displayTitle(), "👤 Contact Card", convKey)
                sendAckAsync(packet.senderId, packet.messageId)
            }

            PacketType.SOS_BROADCAST -> {
                val obj = runCatching { org.json.JSONObject(String(decryptedBytes, Charsets.UTF_8)) }.getOrNull() ?: return
                val sosId = obj.optString("sosId", packet.messageId)
                if (seenSosIds.putIfAbsent(sosId, System.currentTimeMillis()) != null) return
                val senderName = obj.optString("name", peer.displayTitle())
                val msgText = obj.optString("text", "Emergency! I need help.")
                val lat = if (obj.has("lat")) obj.optDouble("lat") else null
                val lng = if (obj.has("lng")) obj.optDouble("lng") else null
                showSosAlertNotification(sosId, senderName, obj.optString("username"), msgText, lat, lng)
            }

            PacketType.CALL_SIGNAL -> {
                val json = String(decryptedBytes, Charsets.UTF_8)
                val obj = runCatching { org.json.JSONObject(json) }.getOrNull()
                val action = obj?.optString("action").orEmpty()
                val callId = obj?.optString("callId").orEmpty()
                val isVideo = obj?.optBoolean("video", false) ?: false
                Log.d(TAG_CALL, "SIGNAL_IN action=$action peer=$convKey callId=$callId route=$route")

                when (action) {
                    "invite", "CALL_INVITE", "CALL_OFFER" -> {
                        if (store.isAccountRestricted() || wasCallEnded(callId)) return
                        val pubIp = obj?.optString("publicIp").orEmpty()
                        val pubPort = obj?.optInt("publicPort", 0) ?: 0
                        if (pubIp.isNotBlank() && pubPort > 0) {
                            _callEvents.tryEmit(CallEvent.P2pEndpoint(convKey, callId, pubIp, pubPort))
                        }
                        val offerSdp = obj?.optString("sdp").orEmpty()
                        val hasSdp = offerSdp.isNotEmpty()
                        val isRestart = obj?.optBoolean("iceRestart", false) == true
                        if (hasSdp && callId.isNotBlank()) {
                            pendingOfferSignalsByCallId[callId] = json
                        }
                        val dedupKey = callId.ifBlank { "$convKey:${packet.messageId}" }
                        val now = System.currentTimeMillis()
                        val prevTs = seenCallOfferIds.putIfAbsent(dedupKey, now)
                        if (prevTs != null && now - prevTs < 45_000L) {
                            // Duplicate parallel offer or ICE restart / retry offer: re-ACK ringing and forward SDP if needed
                            if (!isRestart) {
                                serviceScope.launch {
                                    sendCallControlAllTransports(packet.senderId, "CALL_RINGING", isVideo, callId)
                                }
                            }
                            if (hasSdp || isRestart) {
                                _callSignals.tryEmit(convKey to json)
                            }
                            return
                        }
                        runCatching { relayWakeLock?.acquire(15_000L) }
                        Log.d(TAG_CALL, "OFFER_RECEIVED from=$convKey callId=$callId video=$isVideo route=$route")
                        store.addCallLog(
                            com.airhybrid.app.core.CallLogEntry(
                                id = java.util.UUID.randomUUID().toString(),
                                peerId = convKey,
                                peerName = peer.displayTitle(),
                                isVideo = isVideo,
                                isOutgoing = false,
                                routeMode = route
                            )
                        )
                        store.recordCallActivityTimestamp(convKey, isVideo = isVideo, isOutgoing = false)
                        // Immediately ACK ringing back across ALL channels (Firestore + MQTT)
                        if (callId.isNotBlank()) {
                            FirebaseSyncManager.publishFirestoreCallStatus(this, callId, "ringing")
                        }
                        serviceScope.launch {
                            sendCallControlAllTransports(convKey, "CALL_RINGING", isVideo, callId)
                        }
                        val latestPeer = store.getPeerByAnyId(convKey) ?: peer
                        showIncomingCallFullScreenNotification(
                            wirePeerId = packet.senderId,
                            convKey = convKey,
                            peerName = latestPeer.displayTitle(),
                            isVideo = isVideo,
                            callId = callId,
                            avatarPath = latestPeer.avatarPath,
                            offerSdp = offerSdp
                        )
                    }
                    "ICE_CANDIDATE", "CALL_ICE_CANDIDATE" -> {
                        if (callId.isNotBlank()) {
                            val bucket = pendingIceCandidatesByCallId.getOrPut(callId) {
                                java.util.Collections.synchronizedList(mutableListOf())
                            }
                            synchronized(bucket) {
                                if (bucket.size < 48) bucket.add(json)
                            }
                        }
                    }
                    "CALL_P2P_ENDPOINT" -> {
                        val pubIp = obj?.optString("publicIp").orEmpty()
                        val pubPort = obj?.optInt("publicPort", 0) ?: 0
                        if (pubIp.isNotBlank() && pubPort > 0) {
                            _callEvents.tryEmit(CallEvent.P2pEndpoint(convKey, callId, pubIp, pubPort))
                        }
                    }
                    "CALL_RINGING" -> {
                        Log.d(TAG_CALL, "RINGING remote=$convKey callId=$callId route=$route")
                        _callEvents.tryEmit(CallEvent.Ringing(convKey, callId, route))
                    }
                    "accept", "CALL_ACCEPT", "CALL_ANSWER" -> {
                        Log.d(TAG_CALL, "CONNECTED remote=$convKey callId=$callId route=$route")
                        val pubIp = obj?.optString("publicIp").orEmpty()
                        val pubPort = obj?.optInt("publicPort", 0) ?: 0
                        if (pubIp.isNotBlank() && pubPort > 0) {
                            _callEvents.tryEmit(CallEvent.P2pEndpoint(convKey, callId, pubIp, pubPort))
                        }
                        if (obj?.optString("sdp")?.isNotEmpty() == true && callId.isNotBlank()) {
                            pendingAnswerSignalsByCallId[callId] = json
                        }
                        stopIncomingCallAlert()
                        _callEvents.tryEmit(CallEvent.Accepted(convKey, callId, route))
                    }
                    "CALL_PING" -> {
                        _callEvents.tryEmit(CallEvent.Ping(convKey, callId))
                    }
                    "hangup", "reject", "CALL_END", "CALL_REJECT" -> {
                        Log.d(TAG_CALL, "ENDED remote=$convKey callId=$callId action=$action")
                        stopIncomingCallAlert()
                        if (callId.isNotBlank()) {
                            endedCallIds[callId] = System.currentTimeMillis()
                            pendingOfferSignalsByCallId.remove(callId)
                            pendingAnswerSignalsByCallId.remove(callId)
                            pendingIceCandidatesByCallId.remove(callId)
                        }
                        val active = _activeCall.value
                        if (active != null &&
                            (active.peerId == packet.senderId || store.resolveConversationKey(active.peerId) == convKey)
                        ) {
                            _activeCall.value = null
                        }
                        _callEvents.tryEmit(CallEvent.Ended(convKey, callId, action))
                    }
                }
                _callSignals.tryEmit(convKey to json)
            }

            PacketType.TEXT -> {
                // High-priority instant DELIVERY_ACK before DB/notification work so sender sees ✓✓ in <1s
                sendAckAsync(packet.senderId, packet.messageId, resolveWireTargets(convKey))
                val text = String(decryptedBytes, Charsets.UTF_8)
                val msg = ChatMessage(
                    id = packet.messageId,
                    peerId = convKey,
                    senderId = packet.senderId,
                    isOutgoing = false,
                    type = PacketType.TEXT,
                    text = text,
                    timestamp = canonicalMessageTimestamp(packet.timestamp),
                    routeMode = route,
                    delivered = true
                )
                deliverIncomingMessage(msg, peer.displayTitle(), text, convKey)
            }

            PacketType.VOICE, PacketType.IMAGE, PacketType.FILE -> {
                sendAckAsync(packet.senderId, packet.messageId, resolveWireTargets(convKey))
                val canonicalTs = canonicalMessageTimestamp(packet.timestamp)
                val fallbackExt = when (packet.type) {
                    PacketType.VOICE -> "voice_${canonicalTs}.m4a"
                    PacketType.IMAGE -> "img_${canonicalTs}.jpg"
                    else -> "file_${canonicalTs}.bin"
                }
                val fileName = packet.fileName.ifBlank { fallbackExt }
                val file = store.saveOwnMediaFile(fileName, decryptedBytes)
                val label = when (packet.type) {
                    PacketType.VOICE -> "Voice note"
                    PacketType.IMAGE -> "Photo"
                    else -> fileName
                }
                val msg = ChatMessage(
                    id = packet.messageId,
                    peerId = convKey,
                    senderId = packet.senderId,
                    isOutgoing = false,
                    type = packet.type,
                    attachmentPath = file.absolutePath,
                    attachmentName = fileName,
                    mimeType = packet.mimeType,
                    timestamp = canonicalTs,
                    routeMode = route,
                    delivered = true
                )
                deliverIncomingMessage(msg, peer.displayTitle(), label, convKey)
            }
        }
    }

    private fun canonicalMessageTimestamp(rawTs: Long): Long {
        val now = System.currentTimeMillis()
        if (rawTs <= 0L) return now
        // Guard against skewed future device clocks pinning a conversation at #1 forever.
        return if (rawTs > now + 15_000L) now else rawTs
    }

    private fun deliverIncomingMessage(
        msg: ChatMessage,
        senderName: String,
        preview: String,
        convKey: String = store.resolveConversationKey(msg.peerId)
    ) {
        val peerObj = store.getPeerByAnyId(convKey)
        val isFriend = peerObj?.isAccepted == true || convKey == AppStore.SAVED_MESSAGES_KEY
        if (!isFriend) {
            val allowed = when (store.requestPrivacy) {
                com.airhybrid.app.core.RequestPrivacy.EVERYONE -> true
                com.airhybrid.app.core.RequestPrivacy.FOLLOWERS_ONLY -> store.isFollowerOrFollowing(convKey)
                com.airhybrid.app.core.RequestPrivacy.NO_ONE -> false
            }
            if (!allowed) return
        }
        val stored = store.appendMessage(msg.copy(peerId = convKey))
        if (!isFriend) {
            store.upsertMessageRequest(
                com.airhybrid.app.core.MessageRequestEntry(
                    id = convKey,
                    peerId = peerObj?.id ?: msg.senderId,
                    userId = peerObj?.userId.orEmpty(),
                    name = senderName,
                    username = peerObj?.username.orEmpty(),
                    preview = preview.take(100),
                    avatarPath = peerObj?.avatarPath.orEmpty(),
                    timestamp = stored.timestamp
                )
            )
            showFriendRequestNotification(
                "msgreq_$convKey",
                "Message Request from $senderName",
                preview.take(80),
                openChatInstead = false
            )
            _incomingMessages.tryEmit(stored)
            return
        }
        val isChatOpen = activeChatPeerId != null &&
            store.resolveConversationKey(activeChatPeerId!!) == convKey
        if (!isChatOpen) {
            store.incrementUnread(convKey)
            showIncomingMessageNotification(convKey, senderName, preview)
        } else {
            cancelNotificationForPeer(convKey)
        }
        _incomingMessages.tryEmit(stored)
    }

    private fun sendAckAsync(
        peerId: String,
        messageId: String,
        extraTargets: List<String> = emptyList()
    ) {
        serviceScope.launch(ackDispatcher) {
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY) }
            runCatching { routingEngine.sendAck(peerId, messageId, extraTargets) }
        }
    }

    /**
     * Strict blind relay path:
     * - Does NOT decrypt payload.
     * - Does NOT persist to SharedPreferences or filesDir.
     * - Does NOT show any notification.
     * - Deletes packet from RAM cache as soon as forwarded.
     */
    private fun handleBlindRelay(packet: HybridPacket) {
        if (packet.ttl <= 0) return
        if (ephemeralRelayCache.containsKey(packet.messageId)) return
        // Auto-Relay Battery Saver: throttle non-emergency relays below 15% battery
        if (packet.type != PacketType.SOS_BROADCAST && store.isBatterySaverThrottled()) return

        if (ephemeralRelayCache.size >= MAX_RELAY_CACHE) {
            val oldest = ephemeralRelayCache.entries.minByOrNull { it.value.storedAt }?.key
            if (oldest != null) ephemeralRelayCache.remove(oldest)
        }
        ephemeralRelayCache[packet.messageId] = RelayEntry(packet, System.currentTimeMillis())

        serviceScope.launch {
            runCatching { relayWakeLock?.acquire(5_000L) }
            try {
                if (networkMonitor.hasInternet()) {
                    val allTargets = (listOf(packet.receiverId) + resolveWireTargets(packet.receiverId))
                        .filter { it.isNotBlank() && it != HybridPacket.BROADCAST_RECEIVER }
                        .distinct()
                    FirebaseSyncManager.pushPacketToCloudMailbox(this@RelayService, allTargets, packet)
                    onlineTransport.send(packet, allTargets)
                } else {
                    if (networkMonitor.isConnectedToWifiRouter()) {
                        lanTransport.forwardEncryptedPacket(packet)
                    }
                    meshRelayManager.broadcastHybridPacket(packet)
                    if (store.offlineModeEnabled) {
                        meshTransport.broadcastEncryptedPacket(packet)
                    }
                }
            } finally {
                // Immediately delete relayed packet from cache once forwarded
                ephemeralRelayCache.remove(packet.messageId)
                runCatching {
                    if (relayWakeLock?.isHeld == true) relayWakeLock?.release()
                }
            }
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val relayChannel = NotificationChannel(
                CHANNEL_RELAY,
                getString(R.string.channel_relay_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
                description = getString(R.string.channel_relay_desc)
            }
            val msgChannel = NotificationChannel(
                CHANNEL_MESSAGES,
                getString(R.string.channel_messages_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = getString(R.string.channel_messages_desc)
            }
            val callSound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val callChannel = NotificationChannel(
                CHANNEL_CALLS,
                "Incoming Calls",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Full-screen ringing alerts for incoming audio and video calls"
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 700, 500, 700)
                setSound(
                    callSound,
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
            }
            val reqChannel = NotificationChannel(
                CHANNEL_REQUESTS,
                "Friend Requests",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Instant alerts for incoming friend and contact requests"
                enableVibration(true)
            }
            val sosChannel = NotificationChannel(
                CHANNEL_SOS,
                "Emergency SOS Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "High-priority offline mesh emergency alerts"
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 800, 300, 800, 300, 800)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(relayChannel)
            nm.createNotificationChannel(msgChannel)
            nm.createNotificationChannel(callChannel)
            nm.createNotificationChannel(reqChannel)
            nm.createNotificationChannel(sosChannel)
        }
    }

    private fun showSosAlertNotification(
        sosId: String,
        senderName: String,
        username: String,
        text: String,
        lat: Double?,
        lng: Double?
    ) {
        val intent = if (lat != null && lng != null) {
            Intent(Intent.ACTION_VIEW, android.net.Uri.parse("geo:$lat,$lng?q=$lat,$lng(SOS:$senderName)"))
        } else {
            Intent(this, MainActivity::class.java)
        }.apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK }
        val pi = PendingIntent.getActivity(
            this,
            NOTIF_ID_SOS_BASE + (sosId.hashCode() and 0x0FFF),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val coordText = if (lat != null && lng != null) {
            "\n📍 ${String.format(java.util.Locale.US, "%.5f, %.5f", lat, lng)}"
        } else ""
        val who = if (username.isNotBlank()) "$senderName (@$username)" else senderName
        val n = NotificationCompat.Builder(this, CHANNEL_SOS)
            .setSmallIcon(R.drawable.ic_lock)
            .setContentTitle("🚨 SOS EMERGENCY — $who")
            .setContentText("$text$coordText")
            .setStyle(NotificationCompat.BigTextStyle().bigText("$text$coordText"))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        runCatching { nm?.notify(NOTIF_ID_SOS_BASE + (sosId.hashCode() and 0x0FFF), n) }
    }

    private fun showFriendRequestNotification(
        convKey: String,
        title: String,
        body: String,
        openChatInstead: Boolean
    ) {
        val intent = Intent(this, MainActivity::class.java).apply {
            if (openChatInstead) {
                putExtra(MainActivity.EXTRA_OPEN_PEER_ID, convKey)
            } else {
                putExtra(MainActivity.EXTRA_OPEN_TAB, "requests")
            }
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            NOTIF_ID_REQ_BASE + (convKey.hashCode() and 0x0FFF),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_REQUESTS)
            .setSmallIcon(R.drawable.ic_person_add)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setContentIntent(pi)
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        runCatching { nm?.notify(NOTIF_ID_REQ_BASE + (convKey.hashCode() and 0x0FFF), notification) }
    }

    private fun showIncomingCallFullScreenNotification(
        wirePeerId: String,
        convKey: String,
        peerName: String,
        isVideo: Boolean,
        callId: String = "",
        avatarPath: String = "",
        offerSdp: String = ""
    ) {
        stopIncomingCallAlert()
        val callIntent = Intent(this, CallActivity::class.java).apply {
            putExtra(CallActivity.EXTRA_PEER_ID, wirePeerId)
            putExtra(CallActivity.EXTRA_CONV_KEY, convKey)
            putExtra(CallActivity.EXTRA_CALL_ID, callId)
            putExtra(CallActivity.EXTRA_PEER_NAME, peerName)
            putExtra(CallActivity.EXTRA_PEER_AVATAR_PATH, avatarPath)
            putExtra(CallActivity.EXTRA_IS_VIDEO, isVideo)
            putExtra(CallActivity.EXTRA_IS_INCOMING, true)
            putExtra(CallActivity.EXTRA_AUTO_ANSWER, false)
            putExtra(CallActivity.EXTRA_FROM_NOTIFICATION, true)
            if (offerSdp.isNotBlank()) putExtra(CallActivity.EXTRA_OFFER_SDP, offerSdp)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val fullScreenPi = PendingIntent.getActivity(
            this,
            NOTIF_ID_INCOMING_CALL,
            callIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val acceptPi = PendingIntent.getService(
            this,
            NOTIF_ID_INCOMING_CALL + 1,
            Intent(this, RelayService::class.java).apply {
                action = ACTION_ACCEPT_CALL
                putExtra(CallActivity.EXTRA_PEER_ID, wirePeerId)
                putExtra(CallActivity.EXTRA_CONV_KEY, convKey)
                putExtra(CallActivity.EXTRA_CALL_ID, callId)
                putExtra(CallActivity.EXTRA_PEER_NAME, peerName)
                putExtra(CallActivity.EXTRA_PEER_AVATAR_PATH, avatarPath)
                putExtra(CallActivity.EXTRA_IS_VIDEO, isVideo)
                if (offerSdp.isNotBlank()) putExtra(CallActivity.EXTRA_OFFER_SDP, offerSdp)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val declinePi = PendingIntent.getService(
            this,
            NOTIF_ID_INCOMING_CALL + 2,
            Intent(this, RelayService::class.java).apply {
                action = ACTION_DECLINE_CALL
                putExtra(CallActivity.EXTRA_PEER_ID, wirePeerId)
                putExtra(CallActivity.EXTRA_CONV_KEY, convKey)
                putExtra(CallActivity.EXTRA_CALL_ID, callId)
                putExtra(CallActivity.EXTRA_IS_VIDEO, isVideo)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val label = if (isVideo) "Incoming video call" else "Incoming voice call"
        val displayCaller = peerName.ifBlank { convKey.ifBlank { "AM Air sms Call" } }
        val builder = NotificationCompat.Builder(this, CHANNEL_CALLS)
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle(displayCaller)
            .setContentText(label)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(true)
            .setTimeoutAfter(60_000L)
            .setContentIntent(fullScreenPi)
            .setFullScreenIntent(fullScreenPi, true)

        val callerPerson = Person.Builder()
            .setName(displayCaller)
            .setImportant(true)
            .build()
        val callStyleApplied = runCatching {
            builder.setStyle(
                NotificationCompat.CallStyle.forIncomingCall(callerPerson, declinePi, acceptPi)
            )
            true
        }.getOrDefault(false)
        if (!callStyleApplied) {
            builder
                .addAction(R.drawable.ic_call_end, "Decline", declinePi)
                .addAction(R.drawable.ic_call, "Answer", acceptPi)
        }

        // Briefly wake a locked screen so full-screen incoming call alert surfaces immediately
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            @Suppress("DEPRECATION")
            val screenWake = pm?.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "AMAirSms::CallScreenWake"
            )
            screenWake?.setReferenceCounted(false)
            screenWake?.acquire(8_000L)
        }

        val notification = builder.build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        runCatching { nm?.notify(NOTIF_ID_INCOMING_CALL, notification) }
        if (!store.stickyBackgroundEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                startForeground(
                    NOTIF_ID_INCOMING_CALL,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
                )
            }
        }

        // Start default ringtone + vibration until answered, declined, or 60s timeout
        startIncomingCallAlert()
        incomingRingTimeoutJob = serviceScope.launch {
            delay(60_000L)
            stopIncomingCallAlert()
        }

        // Also launch CallActivity directly when permitted (foreground or non-restricted OEMs)
        val canFullScreen = Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
            (nm?.canUseFullScreenIntent() ?: true)
        if (canFullScreen) {
            runCatching { startActivity(callIntent) }
        }
    }

    @Suppress("DEPRECATION")
    private fun startIncomingCallAlert() {
        val callAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

        var ringStarted = false
        if (uri != null) {
            runCatching {
                val rt = RingtoneManager.getRingtone(applicationContext, uri)
                if (rt != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        rt.audioAttributes = callAttrs
                        rt.isLooping = true
                    }
                    rt.play()
                    incomingRingtone = rt
                    ringStarted = true
                }
            }
            if (!ringStarted) {
                runCatching {
                    val mp = MediaPlayer().apply {
                        setAudioAttributes(callAttrs)
                        setDataSource(applicationContext, uri)
                        isLooping = true
                        prepare()
                        start()
                    }
                    incomingMediaPlayer = mp
                }
            }
        }
        runCatching {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            incomingVibrator = vib
            val pattern = longArrayOf(0, 700, 600)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib?.vibrate(VibrationEffect.createWaveform(pattern, 0), callAttrs)
            } else {
                vib?.vibrate(pattern, 0)
            }
        }
    }

    fun stopIncomingCallAlert() {
        incomingRingTimeoutJob?.cancel()
        incomingRingTimeoutJob = null
        runCatching { incomingRingtone?.stop() }
        incomingRingtone = null
        runCatching { incomingMediaPlayer?.stop() }
        runCatching { incomingMediaPlayer?.release() }
        incomingMediaPlayer = null
        runCatching { incomingVibrator?.cancel() }
        incomingVibrator = null
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        runCatching { nm?.cancel(NOTIF_ID_INCOMING_CALL) }
    }

    private fun disableStickyForegroundNotification() {
        runCatching {
            androidx.core.app.ServiceCompat.stopForeground(
                this,
                androidx.core.app.ServiceCompat.STOP_FOREGROUND_REMOVE
            )
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        runCatching { nm?.cancel(NOTIF_ID_RELAY) }
    }

    private fun startForegroundSafely() {
        val notification = buildSilentRelayNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID_RELAY,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIF_ID_RELAY, notification)
            }
        } catch (_: Exception) {
            runCatching { startForeground(NOTIF_ID_RELAY, notification) }
        }
    }

    private fun buildSilentRelayNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_RELAY)
            .setSmallIcon(R.drawable.ic_bubble)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.relay_running_text))
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .build()
    }

    private fun showIncomingMessageNotification(peerIdOrKey: String, senderName: String, preview: String) {
        val convKey = store.resolveConversationKey(peerIdOrKey)
        val openIntent = PendingIntent.getActivity(
            this,
            convKey.hashCode(),
            Intent(this, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_OPEN_PEER_ID, convKey)
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_MESSAGES)
            .setSmallIcon(R.drawable.ic_bubble)
            .setContentTitle(senderName)
            .setContentText(preview.take(80))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openIntent)
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        runCatching { nm?.notify(convKey.hashCode(), notification) }
    }

    private data class RelayEntry(
        val packet: HybridPacket,
        val storedAt: Long
    )

    companion object {
        private const val TAG_CALL = "AMAirSmsCall"
        private const val CHANNEL_RELAY = "airhybrid_relay"
        private const val CHANNEL_MESSAGES = "airhybrid_messages"
        private const val CHANNEL_CALLS = "airhybrid_calls_v2"
        private const val CHANNEL_REQUESTS = "airhybrid_requests"
        private const val CHANNEL_SOS = "airhybrid_sos"
        private const val NOTIF_ID_RELAY = 1001
        private const val NOTIF_ID_INCOMING_CALL = 2001
        private const val NOTIF_ID_REQ_BASE = 3000
        private const val NOTIF_ID_SOS_BASE = 4000
        const val ACTION_ACCEPT_CALL = "com.airhybrid.app.ACTION_ACCEPT_CALL"
        const val ACTION_DECLINE_CALL = "com.airhybrid.app.ACTION_DECLINE_CALL"
        const val ACTION_INCOMING_CALL_WAKEUP = "com.airhybrid.app.ACTION_INCOMING_CALL_WAKEUP"
        private const val CLEANUP_INTERVAL_MS = 30_000L
        private const val AUTO_DISCOVERY_INTERVAL_MS = 8_000L
        private const val FAST_RETRY_INTERVAL_MS = 1_500L
        private const val IDLE_FLUSH_INTERVAL_MS = 4_000L
        private const val RELAY_EXPIRY_MS = 5 * 60 * 1000L
        private const val MAX_RELAY_CACHE = 150

        @Volatile
        var activeInstance: RelayService? = null
            private set

        fun start(context: Context) {
            val store = AppStore.getInstance(context)
            if (!store.stickyBackgroundEnabled) {
                // Sticky background notification is OFF by default; MainActivity binds via BIND_AUTO_CREATE
                // and FCM handles wakeups silently when the app is closed.
                return
            }
            val intent = Intent(context, RelayService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {
                // Background start restriction on rare OEM states; binding will start it.
            }
        }
    }
}
