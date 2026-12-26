package com.airhybrid.app.core

import com.airhybrid.app.transports.LanTransport
import com.airhybrid.app.transports.MeshTransport
import com.airhybrid.app.transports.OnlineTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.Collections

/**
 * Invisible 3-layer Auto-Routing Engine.
 * Priority order (ZERO user intervention):
 * 1. Online Mode  (NET_CAPABILITY_VALIDATED)
 * 2. Local Router / Sub-line LAN Mode (TRANSPORT_WIFI + peer reachable)
 * 3. Offline E2EE P2P Mesh Mode (Wi-Fi Direct / BLE store-and-forward, TTL = 10)
 */
class AutoRoutingEngine(
    private val localDeviceId: String,
    private val localDisplayName: () -> String,
    private val localUsername: () -> String,
    private val localEmail: () -> String,
    private val localPublicKey: String,
    private val networkMonitor: NetworkMonitor,
    private val onlineTransport: OnlineTransport,
    private val lanTransport: LanTransport,
    private val meshTransport: MeshTransport,
    private val isPeerBlocked: (String) -> Boolean,
    private val keyProvider: (String) -> ByteArray,
    private val onPacketForMe: (HybridPacket, ByteArray, RouteMode) -> Unit,
    private val onBlindRelayPacket: (HybridPacket) -> Unit
) {

    private val _activeRoute = MutableStateFlow(computeBestRoute())
    val activeRoute: StateFlow<RouteMode> = _activeRoute.asStateFlow()

    // Bounded LRU deduplication cache for messageId across all 3 transports
    private val seenIds: MutableMap<String, Long> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Long>(256, 0.75f, true) {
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
            networkMonitor.isConnectedToWifiRouter() &&
                (targetPeerId == null || lanTransport.isPeerReachable(targetPeerId)) -> RouteMode.LAN
            else -> RouteMode.MESH
        }
    }

    suspend fun sendMessage(
        senderId: String,
        receiverId: String,
        plainText: String,
        sharedKey: ByteArray,
        type: PacketType = PacketType.TEXT,
        mimeType: String = "",
        fileName: String = ""
    ): RouteMode = sendMessageWithId(
        messageId = java.util.UUID.randomUUID().toString(),
        senderId = senderId,
        receiverId = receiverId,
        plainText = plainText,
        sharedKey = sharedKey,
        type = type,
        mimeType = mimeType,
        fileName = fileName
    )

    suspend fun sendMessageWithId(
        messageId: String,
        senderId: String,
        receiverId: String,
        plainText: String,
        sharedKey: ByteArray,
        type: PacketType = PacketType.TEXT,
        mimeType: String = "",
        fileName: String = ""
    ): RouteMode = withContext(Dispatchers.IO) {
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
            senderEmail = localEmail(),
            senderPublicKey = localPublicKey,
            mimeType = mimeType,
            fileName = fileName
        )
        routeOutgoingPacket(packet)
    }

    suspend fun sendBinaryPayload(
        senderId: String,
        receiverId: String,
        rawBytes: ByteArray,
        sharedKey: ByteArray,
        type: PacketType,
        mimeType: String,
        fileName: String
    ): RouteMode = withContext(Dispatchers.IO) {
        val encryptedBytes = CryptoManager.encryptBytes(rawBytes, sharedKey)
        val packet = HybridPacket(
            senderId = senderId,
            receiverId = receiverId,
            encryptedPayload = CryptoManager.encodeBase64(encryptedBytes),
            ttl = HybridPacket.MAX_TTL,
            type = type,
            senderName = localDisplayName(),
            senderUsername = localUsername(),
            senderEmail = localEmail(),
            senderPublicKey = localPublicKey,
            mimeType = mimeType,
            fileName = fileName
        )
        routeOutgoingPacket(packet)
    }

    suspend fun sendCallSignal(
        receiverId: String,
        signalJson: String
    ): RouteMode = sendMessage(
        senderId = localDeviceId,
        receiverId = receiverId,
        plainText = signalJson,
        sharedKey = keyProvider(receiverId),
        type = PacketType.CALL_SIGNAL
    )

    /**
     * Broadcasts critical call-control packets (CALL_END / CALL_REJECT / CALL_ACCEPT)
     * across ALL active transports simultaneously for instant two-way hangup.
     */
    suspend fun sendCallControlAllTransports(
        receiverId: String,
        signalJson: String
    ) = withContext(Dispatchers.IO) {
        val encrypted = CryptoManager.encrypt(signalJson, keyProvider(receiverId))
        val packet = HybridPacket(
            senderId = localDeviceId,
            receiverId = receiverId,
            encryptedPayload = encrypted,
            ttl = HybridPacket.MAX_TTL,
            type = PacketType.CALL_SIGNAL,
            senderName = localDisplayName(),
            senderUsername = localUsername(),
            senderEmail = localEmail(),
            senderPublicKey = localPublicKey
        )
        markSeen(packet.messageId)
        if (networkMonitor.hasInternet()) {
            runCatching { onlineTransport.send(packet) }
        }
        if (networkMonitor.isConnectedToWifiRouter()) {
            runCatching { lanTransport.send(packet) }
        }
        runCatching { meshTransport.broadcastEncryptedPacket(packet) }
    }

    suspend fun sendHandshake(receiverId: String): RouteMode = withContext(Dispatchers.IO) {
        val packet = HybridPacket(
            senderId = localDeviceId,
            receiverId = receiverId,
            encryptedPayload = CryptoManager.encrypt("HELLO", keyProvider(receiverId)),
            ttl = HybridPacket.MAX_TTL,
            type = PacketType.HANDSHAKE,
            senderName = localDisplayName(),
            senderPublicKey = localPublicKey
        )
        routeOutgoingPacket(packet)
    }

    suspend fun sendAck(receiverId: String, ackMessageId: String): RouteMode =
        withContext(Dispatchers.IO) {
            val packet = HybridPacket(
                senderId = localDeviceId,
                receiverId = receiverId,
                encryptedPayload = CryptoManager.encrypt(ackMessageId, keyProvider(receiverId)),
                ttl = HybridPacket.MAX_TTL,
                type = PacketType.ACK,
                senderName = localDisplayName(),
                senderPublicKey = localPublicKey
            )
            routeOutgoingPacket(packet)
        }

    suspend fun routeOutgoingPacket(packet: HybridPacket): RouteMode = withContext(Dispatchers.IO) {
        markSeen(packet.messageId)

        val chosenMode = when {
            networkMonitor.hasInternet() -> {
                val sentOnline = onlineTransport.send(packet)
                if (sentOnline) {
                    RouteMode.ONLINE
                } else if (networkMonitor.isConnectedToWifiRouter() &&
                    lanTransport.isPeerReachable(packet.receiverId)
                ) {
                    lanTransport.send(packet)
                    RouteMode.LAN
                } else {
                    meshTransport.broadcastEncryptedPacket(packet)
                    RouteMode.MESH
                }
            }

            networkMonitor.isConnectedToWifiRouter() &&
                lanTransport.isPeerReachable(packet.receiverId) -> {
                val sentLan = lanTransport.send(packet)
                if (sentLan) {
                    RouteMode.LAN
                } else {
                    meshTransport.broadcastEncryptedPacket(packet)
                    RouteMode.MESH
                }
            }

            else -> {
                meshTransport.broadcastEncryptedPacket(packet)
                RouteMode.MESH
            }
        }

        _activeRoute.value = computeBestRoute()
        chosenMode
    }

    /**
     * Entry point for every packet arriving from Online, LAN, or Mesh transport.
     * - Drops duplicates via messageId cache.
     * - Silently drops messages from blocked users (no notification, no storage).
     * - Decrypts ONLY when receiverId matches localDeviceId.
     * - Blind-relays packets addressed to other devices without decrypting or persisting.
     */
    fun onIncomingPacket(packet: HybridPacket, sourceRoute: RouteMode) {
        if (!markSeen(packet.messageId)) return
        if (packet.senderId == localDeviceId) return

        val isForMe = packet.receiverId == localDeviceId ||
            packet.receiverId == HybridPacket.BROADCAST_RECEIVER

        if (isForMe) {
            if (isPeerBlocked(packet.senderId)) return
            try {
                val key = keyProvider(packet.senderId)
                val decryptedBytes = when (packet.type) {
                    PacketType.IMAGE, PacketType.VOICE, PacketType.FILE, PacketType.AVATAR_SYNC ->
                        CryptoManager.decryptBytes(
                            CryptoManager.decodeBase64(packet.encryptedPayload),
                            key
                        )
                    else ->
                        CryptoManager.decrypt(packet.encryptedPayload, key)
                            .toByteArray(Charsets.UTF_8)
                }
                onPacketForMe(packet, decryptedBytes, sourceRoute)
            } catch (_: Exception) {
                // Wrong/rotated key or tampered ciphertext; fail closed
            }
            // If it was a broadcast packet, also relay to extend mesh reach
            if (packet.receiverId == HybridPacket.BROADCAST_RECEIVER && packet.ttl > 1) {
                onBlindRelayPacket(packet.nextHop())
            }
        } else {
            // BLIND RELAY: do NOT decrypt, do NOT store permanently, do NOT notify
            if (packet.ttl > 1) {
                onBlindRelayPacket(packet.nextHop())
            }
        }
    }

    private fun markSeen(messageId: String): Boolean {
        val now = System.currentTimeMillis()
        synchronized(seenIds) {
            val prev = seenIds[messageId]
            if (prev != null && now - prev < SEEN_EXPIRY_MS) {
                return false
            }
            seenIds[messageId] = now
            return true
        }
    }

    fun pruneExpiredSeenIds() {
        val now = System.currentTimeMillis()
        synchronized(seenIds) {
            val iter = seenIds.entries.iterator()
            while (iter.hasNext()) {
                if (now - iter.next().value >= SEEN_EXPIRY_MS) {
                    iter.remove()
                }
            }
        }
    }

    companion object {
        private const val MAX_SEEN_IDS = 2000
        private const val SEEN_EXPIRY_MS = 10 * 60 * 1000L // 10 minutes
    }
}
