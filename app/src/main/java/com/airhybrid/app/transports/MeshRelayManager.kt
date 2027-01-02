package com.airhybrid.app.transports

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.p2p.WifiP2pDeviceList
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.airhybrid.app.core.HybridPacket
import com.airhybrid.app.core.NetworkMonitor
import com.airhybrid.app.core.PacketType
import com.airhybrid.app.core.Peer
import com.airhybrid.app.core.RouteMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bluetooth-Free Wi-Fi Direct + LAN/Hotspot Store-and-Forward Mesh Relay & Offline-to-Online Bridge.
 *
 * Uses strictly native Android APIs (`WifiP2pManager` + `NsdManager`/mDNS + TCP/UDP) — adds 0 MB
 * to the APK and requires zero Bluetooth permissions or Bluetooth prompts.
 *
 * Packet envelope:
 * `{ packetId, senderId, targetId, encryptedPayload, ttl (max 4 hops), timestamp }`
 * wrapping `HybridPacket` so AES-256-GCM / ECDH ciphertext stays 100% blind on intermediate relays.
 *
 * Offline-to-Online Bridge:
 * When an offline sender broadcasts an encrypted packet over Wi-Fi Direct or local Hotspot/LAN,
 * any nearby AM Air sms phone with active internet (MB or Wi-Fi) acts as a silent Bridge Node:
 * it deduplicates `packetId`, never decrypts or persists the message locally, and uploads the
 * encrypted packet immediately to Firebase Firestore + MQTT so the online recipient receives it.
 */
class MeshRelayManager(
    context: Context,
    private val localDeviceId: String,
    private val localUsername: () -> String,
    private val localUserId: () -> String,
    private val localDisplayName: () -> String,
    private val networkMonitor: NetworkMonitor,
    private val onPeerDiscovered: (Peer) -> Unit,
    private val onPacketForLocalCheck: (HybridPacket, RouteMode) -> Unit,
    private val onBridgeToCloud: (HybridPacket, List<String>) -> Boolean
) {

    data class MeshEnvelope(
        val packetId: String,
        val senderId: String,
        val targetId: String,
        val encryptedPayload: String,
        val ttl: Int,
        val timestamp: Long,
        val hybridPacket: HybridPacket
    ) {
        fun toJsonString(): String = JSONObject().apply {
            put("packetId", packetId)
            put("senderId", senderId)
            put("targetId", targetId)
            put("encryptedPayload", encryptedPayload)
            put("ttl", ttl.coerceIn(0, MAX_MESH_TTL))
            put("timestamp", timestamp)
            put("hybrid", hybridPacket.toJson())
        }.toString()

        companion object {
            fun fromHybridPacket(packet: HybridPacket, targetIdOverride: String = ""): MeshEnvelope {
                val cleanTarget = targetIdOverride.ifBlank { packet.receiverId }
                return MeshEnvelope(
                    packetId = packet.messageId.ifBlank { UUID.randomUUID().toString() },
                    senderId = packet.senderId,
                    targetId = cleanTarget,
                    encryptedPayload = packet.encryptedPayload,
                    ttl = packet.ttl.coerceIn(1, MAX_MESH_TTL),
                    timestamp = packet.timestamp,
                    hybridPacket = packet.copy(ttl = packet.ttl.coerceIn(1, MAX_MESH_TTL))
                )
            }

            fun fromJsonString(raw: String): MeshEnvelope? = runCatching {
                val obj = JSONObject(raw)
                val packetId = obj.optString("packetId").ifBlank { return null }
                val senderId = obj.optString("senderId").ifBlank { return null }
                val targetId = obj.optString("targetId").ifBlank { HybridPacket.BROADCAST_RECEIVER }
                val encryptedPayload = obj.optString("encryptedPayload")
                val ttl = obj.optInt("ttl", MAX_MESH_TTL).coerceIn(0, MAX_MESH_TTL)
                val timestamp = obj.optLong("timestamp", System.currentTimeMillis())
                val hybridRaw = obj.optString("hybrid")
                val hybrid = if (hybridRaw.isNotBlank()) {
                    HybridPacket.fromJson(hybridRaw)
                } else null
                val resolvedHybrid = hybrid ?: HybridPacket(
                    messageId = packetId,
                    senderId = senderId,
                    receiverId = targetId,
                    encryptedPayload = encryptedPayload,
                    ttl = ttl,
                    timestamp = timestamp,
                    type = PacketType.TEXT
                )
                MeshEnvelope(
                    packetId = packetId,
                    senderId = senderId,
                    targetId = targetId,
                    encryptedPayload = encryptedPayload,
                    ttl = ttl,
                    timestamp = timestamp,
                    hybridPacket = resolvedHybrid.copy(ttl = ttl)
                )
            }.getOrNull()
        }
    }

    private data class QueuedMeshEntry(
        val envelope: MeshEnvelope,
        val addedAtMs: Long,
        val relayCount: Int = 0
    )

    private val appContext = context.applicationContext
    private val seenPrefs = appContext.getSharedPreferences(PREFS_SEEN, Context.MODE_PRIVATE)
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifiP2pManager = appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var p2pChannel: WifiP2pManager.Channel? = null

    private val running = AtomicBoolean(false)
    private val wifiDirectStarted = AtomicBoolean(false)
    private var receiverRegistered = false
    private var scopeRef: CoroutineScope? = null

    private var tcpServer: ServerSocket? = null
    private var udpSocket: DatagramSocket? = null
    private var tcpJob: Job? = null
    private var udpJob: Job? = null
    private var cleanupJob: Job? = null

    private var nsdRegListener: NsdManager.RegistrationListener? = null
    private var nsdDiscListener: NsdManager.DiscoveryListener? = null

    // Active LAN/Hotspot and Wi-Fi Direct neighbor endpoints -> last seen ms
    private val neighborHosts = ConcurrentHashMap<String, Long>()
    // Deduplication cache of relayed packetIds (in-memory + persisted recent set)
    private val seenPacketIds = ConcurrentHashMap<String, Long>()
    // Volatile store-and-forward queue (never saved as user chat history)
    private val pendingRelayQueue = ConcurrentHashMap<String, QueuedMeshEntry>()

    private val p2pReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                    if (state == WifiP2pManager.WIFI_P2P_STATE_ENABLED) {
                        discoverWifiDirectPeersIfPermitted()
                    }
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> requestWifiDirectPeers()
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> requestWifiDirectConnectionInfo()
            }
        }
    }

    /**
     * Starts passive NSD/mDNS + UDP/TCP LAN listener (requires ZERO runtime permissions/popups).
     * Wi-Fi Direct discovery starts automatically only when Location/Nearby Wi-Fi permission is granted.
     */
    fun start(scope: CoroutineScope) {
        if (!running.compareAndSet(false, true)) {
            if (hasWifiDirectPermission()) startWifiDirectIfReady()
            return
        }
        scopeRef = scope
        loadSeenCacheFromDisk()

        tcpJob = scope.launch(Dispatchers.IO) { runTcpServer(this) }
        udpJob = scope.launch(Dispatchers.IO) { runUdpBeaconLoop(this) }
        cleanupJob = scope.launch(Dispatchers.IO) { runMaintenanceLoop() }

        startNsdMeshService()
        if (hasWifiDirectPermission()) {
            startWifiDirectIfReady()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        tcpJob?.cancel()
        udpJob?.cancel()
        cleanupJob?.cancel()
        tcpJob = null
        udpJob = null
        cleanupJob = null

        runCatching { tcpServer?.close() }
        tcpServer = null
        runCatching { udpSocket?.close() }
        udpSocket = null

        stopNsdMeshService()
        if (receiverRegistered) {
            runCatching { appContext.unregisterReceiver(p2pReceiver) }
            receiverRegistered = false
        }
        wifiDirectStarted.set(false)
        pendingRelayQueue.clear()
        neighborHosts.clear()
    }

    /**
     * Triggered only after the user grants ACCESS_FINE_LOCATION / NEARBY_WIFI_DEVICES
     * or taps "Enable Offline Mode" on the Quick Share offline sheet.
     */
    fun enableWifiDirectDiscoveryNow() {
        if (!running.get()) {
            scopeRef?.let { start(it) }
        }
        if (hasWifiDirectPermission()) {
            startWifiDirectIfReady()
            discoverWifiDirectPeersIfPermitted()
        }
        triggerLanBeaconNow()
        flushPendingMeshQueueAsync()
    }

    fun neighborCount(): Int {
        val now = System.currentTimeMillis()
        return neighborHosts.values.count { now - it < NEIGHBOR_STALE_MS }
    }

    fun bufferedRelayCount(): Int = pendingRelayQueue.size

    fun broadcastHybridPacket(packet: HybridPacket, targetIdOverride: String = ""): Boolean {
        val env = MeshEnvelope.fromHybridPacket(packet, targetIdOverride)
        markSeen(env.packetId)
        enqueueRelayEntry(env)
        val payload = env.toJsonString().toByteArray(Charsets.UTF_8)
        val sent = pushToAllNeighbors(payload)
        if (networkMonitor.hasInternet() && env.hybridPacket.senderId != localDeviceId) {
            if (onBridgeToCloud(env.hybridPacket, listOf(env.targetId))) {
                pendingRelayQueue.remove(env.packetId)
            }
        }
        return sent || pendingRelayQueue.containsKey(env.packetId)
    }

    /**
     * Called when internet connectivity is restored or upgraded so any nearby relay device can
     * immediately upload blind third-party packets to Firebase Firestore & MQTT.
     */
    fun onInternetRestoredBridge() {
        val scope = scopeRef ?: return
        if (!networkMonitor.hasInternet()) return
        scope.launch(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            pendingRelayQueue.values.toList().forEach { entry ->
                if (now - entry.addedAtMs > BUFFER_TTL_MS || entry.envelope.ttl <= 0) {
                    pendingRelayQueue.remove(entry.envelope.packetId)
                    return@forEach
                }
                val pkt = entry.envelope.hybridPacket
                val targets = listOf(entry.envelope.targetId, pkt.receiverId)
                    .filter { it.isNotBlank() && it != HybridPacket.BROADCAST_RECEIVER }
                    .distinct()
                if (targets.isNotEmpty() && onBridgeToCloud(pkt, targets)) {
                    pendingRelayQueue.remove(entry.envelope.packetId)
                }
            }
        }
    }

    fun flushPendingMeshQueueAsync() {
        val scope = scopeRef ?: return
        scope.launch(Dispatchers.IO) {
            onInternetRestoredBridge()
            val now = System.currentTimeMillis()
            pendingRelayQueue.values.toList().forEach { entry ->
                if (now - entry.addedAtMs > BUFFER_TTL_MS || entry.envelope.ttl <= 0) {
                    pendingRelayQueue.remove(entry.envelope.packetId)
                    return@forEach
                }
                val bytes = entry.envelope.toJsonString().toByteArray(Charsets.UTF_8)
                val sent = pushToAllNeighbors(bytes)
                if (sent) {
                    val nextCount = entry.relayCount + 1
                    if (nextCount >= MAX_NEIGHBOR_FANOUT) {
                        pendingRelayQueue.remove(entry.envelope.packetId)
                    } else {
                        pendingRelayQueue[entry.envelope.packetId] = entry.copy(relayCount = nextCount)
                    }
                }
            }
        }
    }

    private fun handleIncomingEnvelope(env: MeshEnvelope, sourceHost: String?) {
        if (!sourceHost.isNullOrBlank()) {
            neighborHosts[sourceHost] = System.currentTimeMillis()
        }
        if (env.senderId == localDeviceId) return
        if (!markSeen(env.packetId)) return
        if (env.ttl <= 0) return

        val route = if (networkMonitor.isConnectedToWifiRouter()) RouteMode.LAN else RouteMode.MESH
        onPacketForLocalCheck(env.hybridPacket, route)

        // Check if this device is purely an intermediate blind relay (packet not addressed to us)
        val selfUser = localUsername().trim().lowercase().removePrefix("@")
        val selfUid = localUserId().trim().lowercase()
        val tgt = env.targetId.trim().lowercase().removePrefix("@")
        val addressedLocally = tgt == localDeviceId.trim().lowercase() ||
            (selfUser.isNotEmpty() && tgt == selfUser) ||
            (selfUid.isNotEmpty() && tgt == selfUid)

        if (addressedLocally) return

        val nextTtl = (env.ttl - 1).coerceIn(0, MAX_MESH_TTL)
        if (nextTtl <= 0) return

        val nextEnv = env.copy(
            ttl = nextTtl,
            hybridPacket = env.hybridPacket.copy(
                ttl = nextTtl,
                hopCount = env.hybridPacket.hopCount + 1
            )
        )

        // Offline-to-Online Bridge: if THIS phone has active internet, upload blind encrypted packet to Firebase immediately!
        if (networkMonitor.hasInternet()) {
            val targets = listOf(nextEnv.targetId, nextEnv.hybridPacket.receiverId)
                .filter { it.isNotBlank() && it != HybridPacket.BROADCAST_RECEIVER }
                .distinct()
            if (targets.isNotEmpty() && onBridgeToCloud(nextEnv.hybridPacket, targets)) {
                Log.d(TAG, "Bridged blind offline packet ${env.packetId} -> Firebase cloud")
                return
            }
        }

        // Otherwise buffer briefly for multi-hop Wi-Fi Direct / LAN store-and-forward (max 4 hops)
        enqueueRelayEntry(nextEnv)
        val payload = nextEnv.toJsonString().toByteArray(Charsets.UTF_8)
        pushToAllNeighbors(payload, excludeHost = sourceHost)
    }

    private fun pushToAllNeighbors(payload: ByteArray, excludeHost: String? = null): Boolean {
        var sentCount = 0
        val now = System.currentTimeMillis()
        neighborHosts.entries
            .filter { (host, ts) -> host != excludeHost && now - ts < NEIGHBOR_STALE_MS }
            .forEach { (host, _) ->
                if (sendTcpFrame(host, MESH_RELAY_TCP_PORT, payload)) {
                    sentCount++
                }
            }
        if (payload.size <= MAX_UDP_PACKET_BYTES) {
            runCatching {
                val pkt = DatagramPacket(
                    payload,
                    payload.size,
                    InetAddress.getByName("255.255.255.255"),
                    MESH_RELAY_UDP_PORT
                )
                udpSocket?.send(pkt)
                sentCount++
            }
        }
        return sentCount > 0
    }

    private suspend fun runTcpServer(scope: CoroutineScope) {
        try {
            val server = ServerSocket(MESH_RELAY_TCP_PORT)
            tcpServer = server
            while (scope.isActive && running.get()) {
                val sock = server.accept() ?: continue
                scope.launch(Dispatchers.IO) {
                    runCatching {
                        sock.use { client ->
                            client.soTimeout = SOCKET_TIMEOUT_MS
                            val host = client.inetAddress?.hostAddress
                            val input = DataInputStream(BufferedInputStream(client.getInputStream()))
                            val len = input.readInt()
                            if (len <= 0 || len > MAX_TCP_PACKET_BYTES) return@use
                            val buf = ByteArray(len)
                            input.readFully(buf)
                            val env = MeshEnvelope.fromJsonString(String(buf, Charsets.UTF_8)) ?: return@use
                            handleIncomingEnvelope(env, host)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Stopped cleanly
        }
    }

    private suspend fun runUdpBeaconLoop(scope: CoroutineScope) {
        val sock = runCatching {
            DatagramSocket(MESH_RELAY_UDP_PORT).apply {
                broadcast = true
                reuseAddress = true
            }
        }.getOrNull() ?: return
        udpSocket = sock

        // Reader coroutine
        scope.launch(Dispatchers.IO) {
            val rx = ByteArray(64 * 1024)
            while (isActive && running.get()) {
                runCatching {
                    val dp = DatagramPacket(rx, rx.size)
                    sock.receive(dp)
                    val host = dp.address?.hostAddress.orEmpty()
                    val text = String(dp.data, 0, dp.length, Charsets.UTF_8).trim()
                    if (text.startsWith("{")) {
                        val obj = JSONObject(text)
                        if (obj.has("packetId")) {
                            MeshEnvelope.fromJsonString(text)?.let { handleIncomingEnvelope(it, host) }
                        } else if (obj.optString("kind") == BEACON_KIND) {
                            val did = obj.optString("did")
                            if (did.isNotEmpty() && did != localDeviceId) {
                                if (host.isNotEmpty()) neighborHosts[host] = System.currentTimeMillis()
                                onPeerDiscovered(
                                    Peer(
                                        id = did,
                                        name = obj.optString("name", did.take(8)),
                                        username = obj.optString("u", ""),
                                        userId = obj.optString("uid", ""),
                                        lastSeen = System.currentTimeMillis(),
                                        route = if (networkMonitor.isConnectedToWifiRouter()) RouteMode.LAN else RouteMode.MESH,
                                        address = host,
                                        lanIp = host,
                                        port = MESH_RELAY_TCP_PORT
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }

        // Beacon transmitter (only sends small LAN/Hotspot beacon when Wi-Fi or Hotspot is up)
        while (scope.isActive && running.get()) {
            triggerLanBeaconNow()
            delay(BEACON_INTERVAL_MS)
        }
    }

    private fun triggerLanBeaconNow() {
        val sock = udpSocket ?: return
        val beacon = JSONObject().apply {
            put("kind", BEACON_KIND)
            put("did", localDeviceId)
            put("u", localUsername())
            put("uid", localUserId())
            put("name", localDisplayName())
        }.toString().toByteArray(Charsets.UTF_8)
        runCatching {
            val dp = DatagramPacket(beacon, beacon.size, InetAddress.getByName("255.255.255.255"), MESH_RELAY_UDP_PORT)
            sock.send(dp)
        }
    }

    private fun startNsdMeshService() {
        val mgr = nsdManager ?: return
        val cleanId = localDeviceId.takeLast(6).replace(Regex("[^a-zA-Z0-9]"), "")
        val info = NsdServiceInfo().apply {
            serviceName = "AMAirMesh_$cleanId"
            serviceType = NSD_SERVICE_TYPE
            port = MESH_RELAY_TCP_PORT
        }
        val regCb = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        nsdRegListener = regCb
        runCatching { mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, regCb) }

        val discCb = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit
            override fun onServiceFound(service: NsdServiceInfo) {
                if (service.serviceType != NSD_SERVICE_TYPE || service.serviceName.endsWith(cleanId)) return
                runCatching {
                    @Suppress("DEPRECATION")
                    mgr.resolveService(service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
                        override fun onServiceResolved(resolved: NsdServiceInfo) {
                            val host = resolved.host?.hostAddress ?: return
                            if (resolved.host !is Inet4Address && host.contains(":")) return
                            neighborHosts[host] = System.currentTimeMillis()
                            flushPendingMeshQueueAsync()
                        }
                    })
                }
            }
            override fun onServiceLost(service: NsdServiceInfo) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        nsdDiscListener = discCb
        runCatching { mgr.discoverServices(NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discCb) }
    }

    private fun stopNsdMeshService() {
        val mgr = nsdManager ?: return
        nsdRegListener?.let { runCatching { mgr.unregisterService(it) } }
        nsdDiscListener?.let { runCatching { mgr.stopServiceDiscovery(it) } }
        nsdRegListener = null
        nsdDiscListener = null
    }

    private fun startWifiDirectIfReady() {
        if (!wifiDirectStarted.compareAndSet(false, true)) return
        val mgr = wifiP2pManager ?: return
        p2pChannel = mgr.initialize(appContext, appContext.mainLooper, null)
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(p2pReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            appContext.registerReceiver(p2pReceiver, filter)
        }
        receiverRegistered = true
        discoverWifiDirectPeersIfPermitted()
    }

    @SuppressLint("MissingPermission")
    private fun discoverWifiDirectPeersIfPermitted() {
        val mgr = wifiP2pManager ?: return
        val ch = p2pChannel ?: return
        if (!hasWifiDirectPermission()) return
        runCatching {
            mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() = requestWifiDirectPeers()
                override fun onFailure(reason: Int) = Unit
            })
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestWifiDirectPeers() {
        val mgr = wifiP2pManager ?: return
        val ch = p2pChannel ?: return
        if (!hasWifiDirectPermission()) return
        runCatching {
            mgr.requestPeers(ch) { list: WifiP2pDeviceList ->
                list.deviceList.forEach { dev ->
                    onPeerDiscovered(
                        Peer(
                            id = "p2p_${dev.deviceAddress}",
                            name = dev.deviceName.ifBlank { "Wi-Fi Direct Peer" },
                            lastSeen = System.currentTimeMillis(),
                            route = RouteMode.MESH,
                            address = dev.deviceAddress
                        )
                    )
                }
            }
        }
    }

    private fun requestWifiDirectConnectionInfo() {
        val mgr = wifiP2pManager ?: return
        val ch = p2pChannel ?: return
        runCatching {
            mgr.requestConnectionInfo(ch) { info: WifiP2pInfo? ->
                val goHost = info?.groupOwnerAddress?.hostAddress
                if (info?.groupFormed == true && !goHost.isNullOrBlank()) {
                    neighborHosts[goHost] = System.currentTimeMillis()
                    flushPendingMeshQueueAsync()
                }
            }
        }
    }

    private fun sendTcpFrame(host: String, port: Int, bytes: ByteArray): Boolean {
        return try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                sock.soTimeout = SOCKET_TIMEOUT_MS
                val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))
                out.writeInt(bytes.size)
                out.write(bytes)
                out.flush()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun enqueueRelayEntry(env: MeshEnvelope) {
        if (pendingRelayQueue.size >= MAX_QUEUE_SIZE) {
            val oldest = pendingRelayQueue.entries.minByOrNull { it.value.addedAtMs }?.key
            if (oldest != null) pendingRelayQueue.remove(oldest)
        }
        pendingRelayQueue.putIfAbsent(env.packetId, QueuedMeshEntry(env, System.currentTimeMillis()))
    }

    private fun markSeen(packetId: String): Boolean {
        val now = System.currentTimeMillis()
        val prev = seenPacketIds.putIfAbsent(packetId, now)
        if (prev != null && now - prev < SEEN_EXPIRY_MS) return false
        seenPacketIds[packetId] = now
        persistSeenIds()
        return true
    }

    private fun loadSeenCacheFromDisk() {
        runCatching {
            val arr = JSONArray(seenPrefs.getString(KEY_SEEN_IDS, "[]") ?: "[]")
            val now = System.currentTimeMillis()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id")
                val ts = obj.optLong("ts", 0L)
                if (id.isNotEmpty() && now - ts < SEEN_EXPIRY_MS) {
                    seenPacketIds[id] = ts
                }
            }
        }
    }

    private fun persistSeenIds() {
        runCatching {
            val arr = JSONArray()
            seenPacketIds.entries
                .sortedByDescending { it.value }
                .take(MAX_PERSISTED_SEEN_IDS)
                .forEach { (id, ts) ->
                    arr.put(JSONObject().put("id", id).put("ts", ts))
                }
            seenPrefs.edit().putString(KEY_SEEN_IDS, arr.toString()).apply()
        }
    }

    private suspend fun runMaintenanceLoop() {
        while (running.get()) {
            val now = System.currentTimeMillis()
            pendingRelayQueue.entries.removeIf {
                now - it.value.addedAtMs > BUFFER_TTL_MS || it.value.envelope.ttl <= 0
            }
            seenPacketIds.entries.removeIf { now - it.value > SEEN_EXPIRY_MS }
            neighborHosts.entries.removeIf { now - it.value > NEIGHBOR_STALE_MS }
            delay(CLEANUP_INTERVAL_MS)
        }
    }

    fun hasWifiDirectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.NEARBY_WIFI_DEVICES) ==
                PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    companion object {
        private const val TAG = "MeshRelayManager"
        private const val PREFS_SEEN = "am_mesh_relay_seen"
        private const val KEY_SEEN_IDS = "seen_ids_v1"
        private const val NSD_SERVICE_TYPE = "_amairsmsmesh._tcp."
        private const val BEACON_KIND = "AM_MESH_HELLO"
        const val MESH_RELAY_TCP_PORT = 45457
        const val MESH_RELAY_UDP_PORT = 45459
        const val MAX_MESH_TTL = 4

        private const val BUFFER_TTL_MS = 10 * 60 * 1000L
        private const val SEEN_EXPIRY_MS = 60 * 60 * 1000L
        private const val NEIGHBOR_STALE_MS = 90_000L
        private const val CLEANUP_INTERVAL_MS = 30_000L
        private const val BEACON_INTERVAL_MS = 12_000L
        private const val CONNECT_TIMEOUT_MS = 2500
        private const val SOCKET_TIMEOUT_MS = 6000
        private const val MAX_QUEUE_SIZE = 200
        private const val MAX_PERSISTED_SEEN_IDS = 400
        private const val MAX_NEIGHBOR_FANOUT = 3
        private const val MAX_UDP_PACKET_BYTES = 32 * 1024
        private const val MAX_TCP_PACKET_BYTES = 8 * 1024 * 1024
    }
}
