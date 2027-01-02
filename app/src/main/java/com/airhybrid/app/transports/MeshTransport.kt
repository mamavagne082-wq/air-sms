package com.airhybrid.app.transports

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pDeviceList
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.airhybrid.app.core.HybridPacket
import com.airhybrid.app.core.Peer
import com.airhybrid.app.core.RouteMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bluetooth-Free Offline E2EE Wi-Fi Direct Mesh Transport (`WifiP2pManager`).
 *
 * Uses TCP socket links over Wi-Fi Direct (`45456`) with messageId deduplication and TTL.
 * Store-and-forward buffer lives strictly in volatile RAM and deletes entries after expiry/relay.
 */
class MeshTransport(
    context: Context,
    private val localDeviceId: String,
    private val localDisplayName: () -> String,
    private val onPeerDiscovered: (Peer) -> Unit,
    private val onPacketReceived: (HybridPacket) -> Unit,
    private val onP2pStatusChanged: (String) -> Unit = {}
) {

    private val appContext = context.applicationContext
    private val wifiP2pManager =
        appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var p2pChannel: WifiP2pManager.Channel? = null

    private val running = AtomicBoolean(false)
    private var receiverRegistered = false
    private var scopeRef: CoroutineScope? = null

    private var serverSocket: ServerSocket? = null
    private var serverJob: Job? = null
    private var cleanupJob: Job? = null

    // Active Wi-Fi Direct peer socket addresses
    private val connectedHosts = ConcurrentHashMap<String, Long>()
    private val discoveredP2pDevices = ConcurrentHashMap<String, WifiP2pDevice>()

    // Ephemeral in-memory store-and-forward relay cache (never persisted to disk!)
    private val relayBuffer = ConcurrentHashMap<String, BufferedPacket>()

    // Deduplication cache for packets processed by MeshTransport
    private val meshSeenIds = ConcurrentHashMap<String, Long>()

    private val p2pReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                    if (state == WifiP2pManager.WIFI_P2P_STATE_ENABLED) {
                        discoverWifiDirectPeers()
                    }
                }

                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    requestPeers()
                }

                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    requestConnectionInfo()
                }

                android.location.LocationManager.PROVIDERS_CHANGED_ACTION -> {
                    discoverWifiDirectPeers()
                }
            }
        }
    }

    fun start(scope: CoroutineScope) {
        if (!running.compareAndSet(false, true)) return
        scopeRef = scope

        serverJob = scope.launch(Dispatchers.IO) { runMeshServer(this) }
        cleanupJob = scope.launch(Dispatchers.IO) { runBufferExpiryLoop() }

        initWifiDirect()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        serverJob?.cancel()
        cleanupJob?.cancel()
        serverJob = null
        cleanupJob = null

        runCatching { serverSocket?.close() }
        serverSocket = null

        if (receiverRegistered) {
            runCatching { appContext.unregisterReceiver(p2pReceiver) }
            receiverRegistered = false
        }

        relayBuffer.clear()
        meshSeenIds.clear()
        connectedHosts.clear()
        discoveredP2pDevices.clear()
    }

    /**
     * Discovery refresh called after permissions/Wi-Fi Direct turn on.
     */
    fun triggerManualDiscovery() {
        discoverWifiDirectPeers()
    }

    fun getPrimaryActiveHost(): String? {
        val now = System.currentTimeMillis()
        return connectedHosts.entries
            .filter { now - it.value < HOST_STALE_MS }
            .maxByOrNull { it.value }
            ?.key
    }

    @SuppressLint("MissingPermission")
    fun connectToPeerAddress(deviceAddress: String) {
        val mgr = wifiP2pManager ?: return
        val ch = p2pChannel ?: return
        if (!hasWifiDirectPermission()) return

        val config = WifiP2pConfig().apply {
            this.deviceAddress = deviceAddress
        }
        try {
            mgr.connect(ch, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    onP2pStatusChanged("Connecting…")
                }

                override fun onFailure(reason: Int) {
                    onP2pStatusChanged("Direct link unavailable ($reason)")
                }
            })
        } catch (_: SecurityException) {
            onP2pStatusChanged("Nearby permission required")
        }
    }

    fun getDiscoveredDevices(): List<WifiP2pDevice> = discoveredP2pDevices.values.toList()

    /**
     * Broadcasts an encrypted packet across all active mesh links and queues it in volatile
     * RAM briefly for store-and-forward relaying when new neighbors enter range.
     */
    suspend fun broadcastEncryptedPacket(packet: HybridPacket): Boolean = withContext(Dispatchers.IO) {
        if (packet.ttl <= 0) return@withContext false

        val bytes = packet.toJson().toByteArray(Charsets.UTF_8)
        var sentCount = 0

        // 1. Send over all active Wi-Fi Direct TCP hosts
        connectedHosts.keys.toList().forEach { host ->
            if (sendTcpFrame(host, MESH_TCP_PORT, bytes)) {
                sentCount++
            }
        }

        if (sentCount > 0) {
            markMeshSeen(packet.messageId)
        }

        // 3. Keep temporarily in volatile store-and-forward RAM buffer if not yet widely relayed
        if (relayBuffer.size >= MAX_BUFFER_PACKETS) {
            val oldest = relayBuffer.entries.minByOrNull { it.value.addedAt }?.key
            if (oldest != null) relayBuffer.remove(oldest)
        }
        relayBuffer[packet.messageId] = BufferedPacket(
            packet = packet,
            addedAt = System.currentTimeMillis(),
            forwardedCount = sentCount
        )

        // Immediately evict if successfully forwarded over multiple links
        if (sentCount >= IMMEDIATE_EVICT_FANOUT) {
            relayBuffer.remove(packet.messageId)
        }

        sentCount > 0
    }

    fun flushBufferToHost(host: String) {
        val scope = scopeRef ?: return
        scope.launch(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val snapshot = relayBuffer.values.toList()
            snapshot.forEach { entry ->
                if (now - entry.addedAt > BUFFER_TTL_MS || entry.packet.ttl <= 0) {
                    relayBuffer.remove(entry.packet.messageId)
                    return@forEach
                }
                val bytes = entry.packet.toJson().toByteArray(Charsets.UTF_8)
                if (sendTcpFrame(host, MESH_TCP_PORT, bytes)) {
                    val updated = entry.copy(forwardedCount = entry.forwardedCount + 1)
                    if (updated.forwardedCount >= IMMEDIATE_EVICT_FANOUT) {
                        relayBuffer.remove(entry.packet.messageId)
                    } else {
                        relayBuffer[entry.packet.messageId] = updated
                    }
                }
            }
        }
    }

    // --- Wi-Fi Direct ---

    private fun initWifiDirect() {
        val mgr = wifiP2pManager ?: return
        p2pChannel = mgr.initialize(appContext, appContext.mainLooper, null)

        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(android.location.LocationManager.PROVIDERS_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(p2pReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            appContext.registerReceiver(p2pReceiver, filter)
        }
        receiverRegistered = true
        discoverWifiDirectPeers()
    }

    @SuppressLint("MissingPermission")
    private fun discoverWifiDirectPeers() {
        val mgr = wifiP2pManager ?: return
        val ch = p2pChannel ?: return
        if (!hasWifiDirectPermission()) return

        try {
            mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {}
                override fun onFailure(reason: Int) {}
            })
        } catch (_: SecurityException) {
            // Permission not granted yet
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestPeers() {
        val mgr = wifiP2pManager ?: return
        val ch = p2pChannel ?: return
        if (!hasWifiDirectPermission()) return

        try {
            mgr.requestPeers(ch) { list: WifiP2pDeviceList ->
                list.deviceList.forEach { device ->
                    discoveredP2pDevices[device.deviceAddress] = device
                    onPeerDiscovered(
                        Peer(
                            id = "p2p_${device.deviceAddress.replace(":", "").lowercase()}",
                            name = device.deviceName.ifBlank { "Nearby Device" },
                            lastSeen = System.currentTimeMillis(),
                            route = RouteMode.MESH,
                            address = device.deviceAddress,
                            port = MESH_TCP_PORT
                        )
                    )
                }
            }
        } catch (_: SecurityException) {
            // Guarded
        }
    }

    private fun requestConnectionInfo() {
        val mgr = wifiP2pManager ?: return
        val ch = p2pChannel ?: return
        runCatching {
            mgr.requestConnectionInfo(ch) { info: WifiP2pInfo? ->
                val groupOwnerIp = info?.groupOwnerAddress?.hostAddress
                if (groupOwnerIp != null && info.groupFormed) {
                    if (!info.isGroupOwner) {
                        connectedHosts[groupOwnerIp] = System.currentTimeMillis()
                        flushBufferToHost(groupOwnerIp)
                    }
                    onP2pStatusChanged("Mesh link active")
                }
            }
        }
    }

    private fun runMeshServer(scope: CoroutineScope) {
        try {
            val server = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(MESH_TCP_PORT))
            }
            serverSocket = server
            while (scope.isActive && running.get()) {
                val client = server.accept()
                scope.launch(Dispatchers.IO) {
                    val host = client.inetAddress?.hostAddress
                    if (!host.isNullOrEmpty()) {
                        val isNew = !connectedHosts.containsKey(host)
                        connectedHosts[host] = System.currentTimeMillis()
                        if (isNew) flushBufferToHost(host)
                    }
                    handleMeshSocket(client)
                }
            }
        } catch (_: Exception) {
            // Stopped
        }
    }

    private fun handleMeshSocket(socket: Socket) {
        socket.use { s ->
            runCatching {
                s.soTimeout = SOCKET_TIMEOUT_MS
                val input = DataInputStream(BufferedInputStream(s.getInputStream()))
                val len = input.readInt()
                if (len <= 0 || len > MAX_PACKET_BYTES) return
                val bytes = ByteArray(len)
                input.readFully(bytes)
                val packet = HybridPacket.fromJson(String(bytes, Charsets.UTF_8)) ?: return
                if (!markMeshSeen(packet.messageId)) return
                onPacketReceived(packet)
            }
        }
    }

    private fun sendTcpFrame(host: String, port: Int, bytes: ByteArray): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                socket.soTimeout = SOCKET_TIMEOUT_MS
                val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
                out.writeInt(bytes.size)
                out.write(bytes)
                out.flush()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    // --- Housekeeping ---

    private suspend fun runBufferExpiryLoop() {
        while (running.get()) {
            val now = System.currentTimeMillis()
            relayBuffer.entries.removeIf {
                now - it.value.addedAt > BUFFER_TTL_MS || it.value.packet.ttl <= 0
            }
            meshSeenIds.entries.removeIf { now - it.value > SEEN_EXPIRY_MS }
            connectedHosts.entries.removeIf { now - it.value > HOST_STALE_MS }
            delay(CLEANUP_INTERVAL_MS)
        }
    }

    private fun markMeshSeen(messageId: String): Boolean {
        val now = System.currentTimeMillis()
        val prev = meshSeenIds.putIfAbsent(messageId, now)
        if (prev != null && now - prev < SEEN_EXPIRY_MS) return false
        if (meshSeenIds.size > MAX_SEEN_IDS) {
            meshSeenIds.entries.removeIf { now - it.value > SEEN_EXPIRY_MS / 2 }
        }
        return true
    }

    private fun hasWifiDirectPermission(): Boolean {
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

    private data class BufferedPacket(
        val packet: HybridPacket,
        val addedAt: Long,
        val forwardedCount: Int
    )

    companion object {
        const val MESH_TCP_PORT = 45456

        private const val BUFFER_TTL_MS = 5 * 60 * 1000L // 5 min ephemeral relay max
        private const val SEEN_EXPIRY_MS = 10 * 60 * 1000L
        private const val HOST_STALE_MS = 2 * 60 * 1000L
        private const val CLEANUP_INTERVAL_MS = 30_000L
        private const val CONNECT_TIMEOUT_MS = 3000
        private const val SOCKET_TIMEOUT_MS = 10000
        private const val MAX_BUFFER_PACKETS = 200
        private const val MAX_SEEN_IDS = 2000
        private const val IMMEDIATE_EVICT_FANOUT = 2
        private const val MAX_PACKET_BYTES = 16 * 1024 * 1024
    }
}
