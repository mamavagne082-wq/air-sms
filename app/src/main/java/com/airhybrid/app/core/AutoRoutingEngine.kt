package com.airhybrid.app.core

import com.airhybrid.app.transports.LanTransport
import com.airhybrid.app.transports.MeshTransport
import com.airhybrid.app.transports.NearbyMeshTransport
import com.airhybrid.app.transports.OnlineTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.Collections

/**
 * Smart Dynamic Auto-Routing Engine (invisible 4-tier priority order):
 * 1. Online Mode (NET_CAPABILITY_VALIDATED)
 * 2. Local Router / Sub-line LAN Mode (TRANSPORT_WIFI + peer reachable)
 * 3. Google Nearby Connections API (Strategy.P2P_CLUSTER)
 * 4. Legacy Wi-Fi Direct / BLE / Bluetooth Classic RFCOMM fallback
 *
 * Includes DTN multi-hop blind relaying (TTL = 25) and 5000-ID LRU deduplication.
 */
class AutoRoutingEngine(
    private val localDeviceId: String,
    private val localDisplayName: () -> String,
    private val localUsername: () -> String,
    private val localEmail: () -> String,
    private val localUserId: () -> String = { "" },
    private val localPublicKey: String,
    private val networkMonitor: NetworkMonitor,
    private val offlineModeEnabled: () -> Boolean = { false },
    private val onlineTransport: OnlineTransport,
    private val lanTransport: LanTransport,
    private val nearbyMeshTransport: NearbyMeshTransport,
    private val meshTransport: MeshTransport,
    private val dtnBuffer: DtnRelayBuffer,
    private val isPeerBlocked: (String) -> Boolean,
    private val keyProvider: (String, String) -> ByteArray,
    private val onPacketForMe: (HybridPacket, ByteArray, RouteMode) -> Unit,
    private val onBlindRelayPacket: (HybridPacket) -> Unit,
    private val onCloudMirrorPacket: (HybridPacket, List<String>) -> Unit = { _, _ -> }
) {

    data class DispatchResult(
        val route: RouteMode,
        val deliveredToTransport: Boolean
    )

    private val _activeRoute = MutableStateFlow(computeBestRoute())
    val activeRoute: StateFlow<RouteMode> = _activeRoute.asStateFlow()

    private val seenIds: MutableMap<String, Long> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Long>(512, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>): Boolean {
                return size > MAX_SEEN_IDS
            }
        }
    )

    fun refreshRoute(): RouteMode {
        val mode = computeBestRoute()
        _activeRoute.value = mode
        return mode
    }

    fun computeBestRoute(targetPeerId: String? = null): RouteMode {
        return when {
            networkMonitor.hasInternet() -> RouteMode.ONLINE
            offlineModeEnabled() && networkMonitor.isConnectedToWifiRouter() &&
                (targetPeerId == null || lanTransport.isPeerReachable(targetPeerId)) -> RouteMode.LAN
            offlineModeEnabled() -> RouteMode.MESH
            else -> RouteMode.ONLINE
        }
    }

    suspend fun sendMessageWithResult(
        messageId: String,
        senderId: String,
        receiverId: String,
        plainText: String,
        sharedKey: ByteArray,
        type: PacketType = PacketType.TEXT,
        mimeType: String = "",
        fileName: String = "",
        usesEcdhOverride: Boolean? = null,
        onlineTargets: List<String> = emptyList()
    ): DispatchResult = withContext(Dispatchers.IO) {
        val usesEcdh = usesEcdhOverride ?: (receiverId != HybridPacket.BROADCAST_RECEIVER &&
            !sharedKey.contentEquals(CryptoManager.deriveBootstrapKey(senderId, receiverId)))
        val encrypted = CryptoManager.encrypt(plainText, sharedKey)
        val packet = HybridPacket(
            messageId = messageId,
            senderId = senderId,
            receiverId = receiverId,
            encryptedPayload = encrypted,
            ttl = HybridPacket.MAX_TTL,
            type = type,
            senderName = localDisplayName(),
            senderUsername = localUsername(),
            senderUserId = localUserId(),
            senderPublicKey = localPublicKey,
            mimeType = mimeType,
            fileName = fileName,
            usesEcdh = usesEcdh
        )
        routeOutgoingPacketWithResult(packet, onlineTargets)
    }

    suspend fun sendMessage(
        senderId: String,
        receiverId: String,
        plainText: String,
        sharedKey: ByteArray,
        type: PacketType = PacketType.TEXT,
        mimeType: String = "",
        fileName: String = ""
    ): RouteMode = sendMessageWithResult(
        messageId = java.util.UUID.randomUUID().toString(),
        senderId = senderId,
        receiverId = receiverId,
        plainText = plainText,
        sharedKey = sharedKey,
        type = type,
        mimeType = mimeType,
        fileName = fileName
    ).route

    suspend fun sendMessageWithId(
        messageId: String,
        senderId: String,
        receiverId: String,
        plainText: String,
        sharedKey: ByteArray,
        type: PacketType = PacketType.TEXT,
        mimeType: String = "",
        fileName: String = ""
    ): RouteMode = sendMessageWithResult(
        messageId, senderId, receiverId, plainText, sharedKey, type, mimeType, fileName
    ).route

    suspend fun sendBinaryPayloadWithResult(
        messageId: String = java.util.UUID.randomUUID().toString(),
        senderId: String,
        receiverId: String,
        rawBytes: ByteArray,
        sharedKey: ByteArray,
        type: PacketType,
        mimeType: String,
        fileName: String,
        onlineTargets: List<String> = emptyList()
    ): DispatchResult = withContext(Dispatchers.IO) {
        val usesEcdh = !sharedKey.contentEquals(CryptoManager.deriveBootstrapKey(senderId, receiverId))
        val encryptedBytes = CryptoManager.encryptBytes(rawBytes, sharedKey)
        val packet = HybridPacket(
            messageId = messageId,
            senderId = senderId,
            receiverId = receiverId,
            encryptedPayload = CryptoManager.encodeBase64(encryptedBytes),
            ttl = HybridPacket.MAX_TTL,
            type = type,
            senderName = localDisplayName(),
            senderUsername = localUsername(),
            senderUserId = localUserId(),
            senderPublicKey = localPublicKey,
            mimeType = mimeType,
            fileName = fileName,
            usesEcdh = usesEcdh
        )
        routeOutgoingPacketWithResult(packet, onlineTargets)
    }

    suspend fun sendBinaryPayload(
        senderId: String,
        receiverId: String,
        rawBytes: ByteArray,
        sharedKey: ByteArray,
        type: PacketType,
        mimeType: String,
        fileName: String,
        onlineTargets: List<String> = emptyList()
    ): RouteMode = sendBinaryPayloadWithResult(
        senderId = senderId,
        receiverId = receiverId,
        rawBytes = rawBytes,
        sharedKey = sharedKey,
        type = type,
        mimeType = mimeType,
        fileName = fileName,
        onlineTargets = onlineTargets
    ).route

    suspend fun sendCallSignal(
        receiverId: String,
        signalJson: String
    ): RouteMode = sendMessage(
        senderId = localDeviceId,
        receiverId = receiverId,
        plainText = signalJson,
        sharedKey = keyProvider(receiverId, ""),
        type = PacketType.CALL_SIGNAL
    )

    suspend fun sendCallControlAllTransports(
        receiverId: String,
        signalJson: String
    ) = sendControlPacketAllTransports(receiverId, PacketType.CALL_SIGNAL, signalJson)

    suspend fun sendControlPacketAllTransports(
        receiverId: String,
        type: PacketType,
        plainText: String,
        onlineTargets: List<String> = emptyList()
    ) = withContext(Dispatchers.IO) {
        val rawKey = keyProvider(receiverId, "")
        val usesEcdh = receiverId != HybridPacket.BROADCAST_RECEIVER &&
            !rawKey.contentEquals(CryptoManager.deriveBootstrapKey(localDeviceId, receiverId))
        val keyToUse = if (usesEcdh) rawKey else CryptoManager.deriveBootstrapKey(localDeviceId, receiverId)
        val encrypted = CryptoManager.encrypt(plainText, keyToUse)
        val packet = HybridPacket(
            senderId = localDeviceId,
            receiverId = receiverId,
            encryptedPayload = encrypted,
            ttl = HybridPacket.MAX_TTL,
            type = type,
            senderName = localDisplayName(),
            senderUsername = localUsername(),
            senderEmail = localEmail(),
            senderUserId = localUserId(),
            senderPublicKey = localPublicKey,
            usesEcdh = usesEcdh
        )
        markSeen(packet.messageId)
        if (type == PacketType.FRIEND_REQUEST ||
            type == PacketType.FOLLOW_EVENT ||
            type == PacketType.FRIEND_ACCEPT ||
            type == PacketType.FRIEND_REJECT ||
            type == PacketType.SOS_BROADCAST
        ) {
            dtnBuffer.put(packet)
        }
        if (networkMonitor.hasInternet()) {
            onCloudMirrorPacket(packet, (listOf(receiverId) + onlineTargets).distinct())
            val wsReady = onlineTransport.isConnected() || onlineTransport.awaitConnected(1800L)
            val ok = if (wsReady) {
                runCatching { onlineTransport.sendViaWebSocketOnly(packet, onlineTargets) }.getOrDefault(false)
            } else {
                runCatching { onlineTransport.sendHttpFallbackOnly(packet, onlineTargets) }.getOrDefault(false)
            }
            if (!ok && offlineModeEnabled()) {
                // Only touch offline transports if Online send failed AND manual Offline Mode is enabled
                if (networkMonitor.isConnectedToWifiRouter()) runCatching { lanTransport.send(packet) }
                if (nearbyMeshTransport.hasConnectedPeers()) runCatching { nearbyMeshTransport.sendPacket(packet) }
                runCatching { meshTransport.broadcastEncryptedPacket(packet) }
            }
        } else if (offlineModeEnabled()) {
            if (networkMonitor.isConnectedToWifiRouter()) {
                runCatching { lanTransport.send(packet) }
            }
            runCatching { nearbyMeshTransport.sendPacket(packet) }
            runCatching { meshTransport.broadcastEncryptedPacket(packet) }
        }
        Unit
    }

    suspend fun sendHandshake(receiverId: String): RouteMode = withContext(Dispatchers.IO) {
        val packet = HybridPacket(
            senderId = localDeviceId,
            receiverId = receiverId,
            encryptedPayload = CryptoManager.encrypt("HELLO", keyProvider(receiverId, "")),
            ttl = HybridPacket.MAX_TTL,
            type = PacketType.HANDSHAKE,
            senderName = localDisplayName(),
            senderUsername = localUsername(),
            senderEmail = localEmail(),
            senderPublicKey = localPublicKey
        )
        routeOutgoingPacketWithResult(packet).route
    }

    suspend fun sendAck(
        receiverId: String,
        ackMessageId: String,
        onlineTargets: List<String> = emptyList()
    ): RouteMode =
        withContext(Dispatchers.IO) {
            val shared = keyProvider(receiverId, "")
            val usesEcdh = !shared.contentEquals(CryptoManager.deriveBootstrapKey(localDeviceId, receiverId))
            val packet = HybridPacket(
                senderId = localDeviceId,
                receiverId = receiverId,
                encryptedPayload = CryptoManager.encrypt(ackMessageId, shared),
                ttl = HybridPacket.MAX_TTL,
                type = PacketType.ACK,
                senderName = localDisplayName(),
                senderUsername = localUsername(),
                senderEmail = localEmail(),
                senderUserId = localUserId(),
                senderPublicKey = localPublicKey,
                usesEcdh = usesEcdh
            )
            routeOutgoingPacketWithResult(packet, onlineTargets).route
        }

    suspend fun sendRawPacketOverBestMesh(
        packet: HybridPacket,
        onlineTargets: List<String> = emptyList()
    ): Boolean = withContext(Dispatchers.IO) {
        if (networkMonitor.hasInternet()) {
            if (onlineTransport.isConnected() || onlineTransport.awaitConnected(1500L)) {
                if (runCatching { onlineTransport.sendViaWebSocketOnly(packet, onlineTargets) }.getOrDefault(false)) {
                    return@withContext true
                }
            }
        }
        if (!offlineModeEnabled()) return@withContext false
        var sent = false
        if (networkMonitor.isConnectedToWifiRouter()) {
            sent = runCatching { lanTransport.forwardEncryptedPacket(packet); true }.getOrDefault(false) || sent
        }
        if (nearbyMeshTransport.hasConnectedPeers()) {
            sent = runCatching { nearbyMeshTransport.sendPacket(packet) }.getOrDefault(false) || sent
        }
        sent = runCatching { meshTransport.broadcastEncryptedPacket(packet) }.getOrDefault(false) || sent
        sent
    }

    suspend fun routeOutgoingPacket(packet: HybridPacket): RouteMode =
        routeOutgoingPacketWithResult(packet).route

    suspend fun routeOutgoingPacketWithResult(
        packet: HybridPacket,
        onlineTargets: List<String> = emptyList()
    ): DispatchResult =
        withContext(Dispatchers.IO) {
            markSeen(packet.messageId)

            var sent = false
            var mode = RouteMode.MESH

            // 1. STRICT ONLINE-FIRST: always try MQTT-over-WSS first when internet exists (await quick wake if needed)
            if (networkMonitor.hasInternet()) {
                onCloudMirrorPacket(packet, (listOf(packet.receiverId) + onlineTargets).distinct())
                val ready = onlineTransport.isConnected() || onlineTransport.awaitConnected(2000L)
                val ok = if (ready) {
                    runCatching { onlineTransport.sendViaWebSocketOnly(packet, onlineTargets) }.getOrDefault(false)
                } else {
                    runCatching { onlineTransport.sendHttpFallbackOnly(packet, onlineTargets) }.getOrDefault(false)
                }
                if (ok) {
                    sent = true
                    mode = RouteMode.ONLINE
                }
            }

            // 2. Local Router / Sub-line LAN ONLY when Offline Mode enabled and Internet absent/failed
            if (!sent && offlineModeEnabled() && networkMonitor.isConnectedToWifiRouter()) {
                val ok = runCatching { lanTransport.send(packet) }.getOrDefault(false)
                if (ok) {
                    sent = true
                    mode = RouteMode.LAN
                }
            }

            // 3. Google Nearby Connections API (P2P_CLUSTER)
            if (!sent && offlineModeEnabled() && nearbyMeshTransport.hasConnectedPeers()) {
                val ok = runCatching { nearbyMeshTransport.sendPacket(packet) }.getOrDefault(false)
                if (ok) {
                    sent = true
                    mode = RouteMode.MESH
                }
            }

            // 4. Legacy Wi-Fi Direct / BLE / Bluetooth Classic RFCOMM fallback
            if (!sent && offlineModeEnabled()) {
                val ok = runCatching { meshTransport.broadcastEncryptedPacket(packet) }.getOrDefault(false)
                sent = ok
                mode = RouteMode.MESH
            }
            if (!sent && !offlineModeEnabled()) {
                mode = RouteMode.ONLINE
            }

        // Store compact SMS / ACK / Voice / Location / Contact / SOS in DTN buffer.
        // STRICT RULE: Never store Notes, Stories, Typing, Reactions, or Read Receipts in DTN!
        if (packet.type == PacketType.TEXT ||
            packet.type == PacketType.ACK ||
            packet.type == PacketType.FILE_CHUNK ||
            packet.type == PacketType.LOCATION ||
            packet.type == PacketType.CONTACT_CARD ||
            packet.type == PacketType.SOS_BROADCAST
        ) {
            dtnBuffer.put(packet)
        }

            _activeRoute.value = computeBestRoute()
            DispatchResult(mode, sent)
        }

    /**
     * Online-only lightweight dispatch for 24h Notes & Stories.
     * STRICT RULE: NEVER broadcasts over Nearby P2P_CLUSTER, Wi-Fi Direct, or DTN relayBuffer.
     */
    suspend fun sendOnlineOnlyControl(
        receiverId: String,
        type: PacketType,
        plainText: String
    ): Boolean = withContext(Dispatchers.IO) {
        if (!networkMonitor.hasInternet()) return@withContext false
        val encrypted = CryptoManager.encrypt(plainText, keyProvider(receiverId, ""))
        val packet = HybridPacket(
            senderId = localDeviceId,
            receiverId = receiverId,
            encryptedPayload = encrypted,
            ttl = 1,
            type = type,
            senderName = localDisplayName(),
            senderUsername = localUsername(),
            senderEmail = localEmail(),
            senderUserId = localUserId(),
            senderPublicKey = localPublicKey
        )
        markSeen(packet.messageId)
        onlineTransport.sendViaWebSocketOnly(packet) || onlineTransport.sendHttpFallbackOnly(packet)
    }

    /**
     * Direct ephemeral control event (TYPING / READ_RECEIPT / MSG_REACTION / PIN_MESSAGE).
     * Never persisted into DTN relayBuffer so offline multi-hop stays ultra-fast.
     */
    suspend fun sendDirectEphemeralControl(
        receiverId: String,
        type: PacketType,
        plainText: String,
        onlineTargets: List<String> = emptyList()
    ): Boolean = withContext(Dispatchers.IO) {
        val rawKey = keyProvider(receiverId, "")
        val usesEcdh = receiverId != HybridPacket.BROADCAST_RECEIVER &&
            !rawKey.contentEquals(CryptoManager.deriveBootstrapKey(localDeviceId, receiverId))
        val encrypted = CryptoManager.encrypt(plainText, rawKey)
        val packet = HybridPacket(
            senderId = localDeviceId,
            receiverId = receiverId,
            encryptedPayload = encrypted,
            ttl = 2,
            type = type,
            senderName = localDisplayName(),
            senderUsername = localUsername(),
            senderEmail = localEmail(),
            senderUserId = localUserId(),
            senderPublicKey = localPublicKey,
            usesEcdh = usesEcdh
        )
        markSeen(packet.messageId)
        var sent = false
        if (networkMonitor.hasInternet()) {
            if (onlineTransport.isConnected() || onlineTransport.awaitConnected(1200L)) {
                sent = runCatching {
                    onlineTransport.sendViaWebSocketOnly(packet, onlineTargets)
                }.getOrDefault(false)
            }
        }
        if (!sent && offlineModeEnabled() && networkMonitor.isConnectedToWifiRouter() && lanTransport.isPeerReachable(receiverId)) {
            sent = runCatching { lanTransport.send(packet) }.getOrDefault(false)
        }
        if (!sent && offlineModeEnabled() && nearbyMeshTransport.hasConnectedPeers()) {
            sent = runCatching { nearbyMeshTransport.sendPacket(packet) }.getOrDefault(false)
        }
        sent
    }

    fun onIncomingPacket(
        packet: HybridPacket,
        sourceRoute: RouteMode,
        addressedToMe: Boolean = false
    ) {
        if (!markSeen(packet.messageId)) return
        if (packet.senderId == localDeviceId) return

        // Unencrypted control summary exchange (epidemic DTN HAVE_IDS)
        if (packet.type == PacketType.HAVE_IDS) {
            onPacketForMe(packet, packet.encryptedPayload.toByteArray(Charsets.UTF_8), sourceRoute)
            return
        }

        val myUsernameNorm = localUsername().trim().lowercase().removePrefix("@").replace(Regex("[^a-z0-9._]"), "")
        val myEmailNorm = localEmail().trim().lowercase()
        val myUserIdNorm = localUserId().trim().lowercase()
        val myUserHash = if (myUsernameNorm.isNotEmpty()) AppStore.hashHandle(myUsernameNorm) else ""
        val myEmailHash = if (myEmailNorm.isNotEmpty()) AppStore.hashHandle(myEmailNorm) else ""
        val myUserIdHash = if (myUserIdNorm.isNotEmpty()) AppStore.hashHandle(myUserIdNorm) else ""
        val recv = packet.receiverId.trim().lowercase().removePrefix("@")

        val isForMe = addressedToMe ||
            packet.receiverId == localDeviceId ||
            packet.receiverId == HybridPacket.BROADCAST_RECEIVER ||
            (myUsernameNorm.isNotEmpty() && (recv == myUsernameNorm || recv == myUserHash)) ||
            (myEmailNorm.isNotEmpty() && (recv == myEmailNorm || recv == myEmailHash)) ||
            (myUserIdNorm.isNotEmpty() && (recv == myUserIdNorm || recv == myUserIdHash))

        if (isForMe) {
            if (isPeerBlocked(packet.senderId)) return
            val candidateKeys = buildList {
                if (packet.usesEcdh) {
                    add(keyProvider(packet.senderId, packet.senderPublicKey))
                }
                add(CryptoManager.deriveBootstrapKey(packet.senderId, packet.receiverId))
                add(CryptoManager.deriveBootstrapKey(localDeviceId, packet.senderId))
                if (myUsernameNorm.isNotEmpty()) {
                    add(CryptoManager.deriveBootstrapKey(packet.senderId, myUsernameNorm))
                }
                if (myUserIdNorm.isNotEmpty()) {
                    add(CryptoManager.deriveBootstrapKey(packet.senderId, myUserIdNorm))
                }
                if (!packet.usesEcdh) {
                    add(keyProvider(packet.senderId, packet.senderPublicKey))
                }
            }
            var decryptedBytes: ByteArray? = null
            for (key in candidateKeys) {
                decryptedBytes = runCatching {
                    when (packet.type) {
                        PacketType.IMAGE, PacketType.VOICE, PacketType.FILE, PacketType.AVATAR_SYNC ->
                            CryptoManager.decryptBytes(
                                CryptoManager.decodeBase64(packet.encryptedPayload),
                                key
                            )
                        else ->
                            CryptoManager.decrypt(packet.encryptedPayload, key)
                                .toByteArray(Charsets.UTF_8)
                    }
                }.getOrNull()
                if (decryptedBytes != null) break
            }
            if (decryptedBytes != null) {
                onPacketForMe(packet, decryptedBytes, sourceRoute)
            }
            if (packet.receiverId == HybridPacket.BROADCAST_RECEIVER && packet.ttl > 1) {
                onBlindRelayPacket(packet.nextHop())
            }
        } else {
            // BLIND RELAY: Never buffer Notes/Stories/Typing/Community/Ephemeral events on relay phones!
            if (packet.type == PacketType.NOTE_SYNC ||
                packet.type == PacketType.STORY_SYNC ||
                packet.type == PacketType.TYPING ||
                packet.type == PacketType.READ_RECEIPT ||
                packet.type == PacketType.COMMUNITY_MSG ||
                packet.type == PacketType.COMMUNITY_POLL ||
                packet.type == PacketType.COMMUNITY_POLL_VOTE ||
                packet.type == PacketType.COMMUNITY_VOICE_SIGNAL ||
                packet.type == PacketType.COMMUNITY_ADMIN_ACTION
            ) {
                return
            }
            val next = packet.nextHop()
            dtnBuffer.put(next)
            if (packet.ttl > 1) {
                onBlindRelayPacket(next)
            }
        }
    }

    private fun markSeen(messageId: String): Boolean {
        if (dtnBuffer.hasSeen(messageId)) return false
        val now = System.currentTimeMillis()
        synchronized(seenIds) {
            val prev = seenIds[messageId]
            if (prev != null && now - prev < SEEN_EXPIRY_MS) return false
            seenIds[messageId] = now
        }
        return dtnBuffer.markSeen(messageId)
    }

    fun pruneExpiredSeenIds() {
        val now = System.currentTimeMillis()
        synchronized(seenIds) {
            val iter = seenIds.entries.iterator()
            while (iter.hasNext()) {
                if (now - iter.next().value >= SEEN_EXPIRY_MS) iter.remove()
            }
        }
        dtnBuffer.pruneExpired()
    }

    companion object {
        private const val MAX_SEEN_IDS = 5000
        private const val SEEN_EXPIRY_MS = 48L * 60L * 60L * 1000L // 48 hours
    }
}
