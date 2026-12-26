package com.airhybrid.app.transports

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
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
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local Router / Sub-line LAN Transport.
 * Uses Android NSD (mDNS) AND UDP broadcast beacons so peers on the same router or
 * interconnected sub-line routers discover and message each other with zero internet.
 */
class LanTransport(
    context: Context,
    private val localDeviceId: String,
    private val localDisplayName: () -> String,
    private val localUsername: () -> String = { "" },
    private val localEmail: () -> String = { "" },
    private val localUserId: () -> String = { "" },
    private val localPublicKey: String,
    private val onPeerDiscovered: (Peer) -> Unit,
    private val onPacketReceived: (HybridPacket) -> Unit
) {

    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private val running = AtomicBoolean(false)
    private val peers = ConcurrentHashMap<String, LanPeerEntry>()

    private var multicastLock: WifiManager.MulticastLock? = null
    private var tcpServer: ServerSocket? = null
    private var udpSocket: DatagramSocket? = null
    private var udpDataSocket: DatagramSocket? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var activePort: Int = TCP_PORT

    private val jobs = mutableListOf<Job>()

    fun start(scope: CoroutineScope) {
        if (!running.compareAndSet(false, true)) return
        acquireMulticastLock()

        jobs += scope.launch(Dispatchers.IO) { runTcpServer(this) }
        jobs += scope.launch(Dispatchers.IO) { runUdpListener() }
        jobs += scope.launch(Dispatchers.IO) { runUdpDataListener() }
        jobs += scope.launch(Dispatchers.IO) { runUdpBeaconLoop() }

        startNsd()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        jobs.forEach { it.cancel() }
        jobs.clear()

        stopNsd()
        runCatching { tcpServer?.close() }
        tcpServer = null
        runCatching { udpSocket?.close() }
        udpSocket = null
        runCatching { udpDataSocket?.close() }
        udpDataSocket = null
        releaseMulticastLock()
    }

    fun triggerDiscovery() {
        if (!running.get()) return
        CoroutineScope(Dispatchers.IO).launch {
            sendUdpBeacon()
        }
    }

    fun isPeerReachable(peerId: String): Boolean {
        val entry = peers[peerId] ?: return false
        return System.currentTimeMillis() - entry.lastSeen < PEER_TIMEOUT_MS
    }

    fun getPeerAddress(peerId: String): Pair<String, Int>? {
        val entry = peers[peerId] ?: return null
        if (System.currentTimeMillis() - entry.lastSeen >= PEER_TIMEOUT_MS) return null
        return entry.host to entry.port
    }

    fun getDiscoveredPeers(): List<Peer> {
        val now = System.currentTimeMillis()
        return peers.values
            .filter { now - it.lastSeen < PEER_TIMEOUT_MS }
            .map {
                Peer(
                    id = it.id,
                    name = it.name,
                    lastSeen = it.lastSeen,
                    route = RouteMode.LAN,
                    address = it.host,
                    port = it.port,
                    publicKeyBase64 = it.publicKey
                )
            }
    }

    suspend fun send(packet: HybridPacket): Boolean = withContext(Dispatchers.IO) {
        val payload = packet.toJson().toByteArray(Charsets.UTF_8)

        if (packet.receiverId == HybridPacket.BROADCAST_RECEIVER) {
            var anySent = false
            peers.values.forEach { entry ->
                if (sendFastPacket(entry.host, entry.port, payload)) anySent = true
            }
            return@withContext anySent
        }

        val target = peers[packet.receiverId]
        if (target != null) {
            return@withContext sendFastPacket(target.host, target.port, payload)
        }

        // Fallback: fan out encrypted packet to active LAN neighbors for sub-line relay
        var sent = false
        val now = System.currentTimeMillis()
        peers.values.filter { now - it.lastSeen < PEER_TIMEOUT_MS }.forEach { entry ->
            if (sendFastPacket(entry.host, entry.port, payload)) {
                sent = true
            }
        }
        sent
    }

    suspend fun forwardEncryptedPacket(packet: HybridPacket) = withContext(Dispatchers.IO) {
        val payload = packet.toJson().toByteArray(Charsets.UTF_8)
        val now = System.currentTimeMillis()
        val target = peers[packet.receiverId]
        if (target != null && now - target.lastSeen < PEER_TIMEOUT_MS) {
            sendFastPacket(target.host, target.port, payload)
            return@withContext
        }
        peers.values
            .filter { it.id != packet.senderId && now - it.lastSeen < PEER_TIMEOUT_MS }
            .forEach { entry ->
                sendFastPacket(entry.host, entry.port, payload)
            }
    }

    /**
     * Sub-second LAN fast path: uses raw UDP datagram socket for small payloads,
     * falling back automatically to framed TCP for larger files/media.
     */
    private fun sendFastPacket(host: String, tcpPort: Int, bytes: ByteArray): Boolean {
        if (bytes.size <= UDP_MAX_PAYLOAD_BYTES) {
            if (sendUdpFrame(host, bytes)) return true
        }
        return sendTcpFrame(host, tcpPort, bytes)
    }

    private fun sendUdpFrame(host: String, bytes: ByteArray): Boolean {
        return try {
            val socket = udpDataSocket ?: DatagramSocket()
            val dp = DatagramPacket(bytes, bytes.size, InetAddress.getByName(host), UDP_DATA_PORT)
            socket.send(dp)
            if (udpDataSocket == null) socket.close()
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun runUdpDataListener() {
        try {
            val socket = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(UDP_DATA_PORT))
            }
            udpDataSocket = socket
            val buffer = ByteArray(UDP_MAX_PAYLOAD_BYTES + 256)
            while (running.get() && !socket.isClosed) {
                val dp = DatagramPacket(buffer, buffer.size)
                socket.receive(dp)
                val json = String(dp.data, dp.offset, dp.length, Charsets.UTF_8)
                val packet = HybridPacket.fromJson(json) ?: continue
                val remoteIp = dp.address?.hostAddress.orEmpty()
                if (packet.senderId != localDeviceId && remoteIp.isNotEmpty() && !peers.containsKey(packet.senderId)) {
                    recordPeer(
                        id = packet.senderId,
                        name = packet.senderName.ifBlank { packet.senderId.take(8) },
                        host = remoteIp,
                        port = TCP_PORT,
                        publicKey = packet.senderPublicKey,
                        username = packet.senderUsername,
                        email = packet.senderEmail,
                        userId = packet.senderUserId
                    )
                }
                onPacketReceived(packet)
            }
        } catch (_: Exception) {
            // Closed on stop
        }
    }

    private fun runTcpServer(scope: CoroutineScope) {
        try {
            val server = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(TCP_PORT))
            }
            activePort = server.localPort
            tcpServer = server

            while (scope.isActive && running.get()) {
                val client = server.accept()
                scope.launch(Dispatchers.IO) {
                    handleTcpClient(client)
                }
            }
        } catch (_: Exception) {
            // Try ephemeral port if 45455 is busy
            if (running.get() && tcpServer == null) {
                runCatching {
                    val fallback = ServerSocket(0)
                    activePort = fallback.localPort
                    tcpServer = fallback
                    while (scope.isActive && running.get()) {
                        val client = fallback.accept()
                        scope.launch(Dispatchers.IO) { handleTcpClient(client) }
                    }
                }
            }
        }
    }

    private fun handleTcpClient(socket: Socket) {
        socket.use { s ->
            runCatching {
                s.soTimeout = SOCKET_TIMEOUT_MS
                val input = DataInputStream(BufferedInputStream(s.getInputStream()))
                val len = input.readInt()
                if (len <= 0 || len > MAX_PACKET_BYTES) return
                val bytes = ByteArray(len)
                input.readFully(bytes)
                val json = String(bytes, Charsets.UTF_8)
                val packet = HybridPacket.fromJson(json) ?: return

                val remoteIp = s.inetAddress?.hostAddress.orEmpty()
                if (packet.senderId != localDeviceId && remoteIp.isNotEmpty() && !peers.containsKey(packet.senderId)) {
                    recordPeer(
                        id = packet.senderId,
                        name = packet.senderName.ifBlank { packet.senderId.take(8) },
                        host = remoteIp,
                        port = TCP_PORT,
                        publicKey = packet.senderPublicKey,
                        username = packet.senderUsername,
                        email = packet.senderEmail,
                        userId = packet.senderUserId
                    )
                }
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

    private fun runUdpListener() {
        try {
            val socket = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(UDP_DISCOVERY_PORT))
            }
            udpSocket = socket
            val buffer = ByteArray(4096)

            while (running.get() && !socket.isClosed) {
                val dp = DatagramPacket(buffer, buffer.size)
                socket.receive(dp)
                val text = String(dp.data, dp.offset, dp.length, Charsets.UTF_8)
                val obj = runCatching { JSONObject(text) }.getOrNull() ?: continue
                if (obj.optString("proto") != BEACON_PROTO) continue
                val id = obj.optString("id")
                if (id.isBlank() || id == localDeviceId) continue
                val host = dp.address?.hostAddress ?: continue
                val port = obj.optInt("port", TCP_PORT)
                val name = obj.optString("name", id.take(8))
                val username = obj.optString("username", "")
                val email = obj.optString("email", "")
                val userId = obj.optString("userId", "")
                val pubKey = obj.optString("pubKey", "")
                recordPeer(id, name, host, port, pubKey, username, email, userId)
            }
        } catch (_: Exception) {
            // Closed on stop or port blocked by OEM firewall
        }
    }

    private suspend fun runUdpBeaconLoop() {
        while (running.get()) {
            sendUdpBeacon()
            pruneStalePeers()
            delay(BEACON_INTERVAL_MS)
        }
    }

    private fun sendUdpBeacon() {
        val payload = JSONObject().apply {
            put("proto", BEACON_PROTO)
            put("id", localDeviceId)
            put("name", localDisplayName())
            put("username", localUsername())
            put("email", localEmail())
            put("userId", localUserId())
            put("port", activePort)
            put("pubKey", localPublicKey)
        }.toString().toByteArray(Charsets.UTF_8)

        runCatching {
            val socket = udpSocket ?: DatagramSocket().apply { broadcast = true }
            val targets = collectBroadcastAddresses()
            targets.forEach { addr ->
                runCatching {
                    val dp = DatagramPacket(payload, payload.size, addr, UDP_DISCOVERY_PORT)
                    socket.send(dp)
                }
            }
            if (udpSocket == null) socket.close()
        }
    }

    private fun collectBroadcastAddresses(): List<InetAddress> {
        val addresses = mutableSetOf<InetAddress>()
        runCatching { addresses.add(InetAddress.getByName("255.255.255.255")) }
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                ni.interfaceAddresses.forEach { ia ->
                    val bcast = ia.broadcast
                    if (bcast is Inet4Address) addresses.add(bcast)
                }
            }
        }
        return addresses.toList()
    }

    private fun startNsd() {
        val mgr = nsdManager ?: return
        val serviceName = "AirHybrid-${localDeviceId.take(6)}"
        val serviceInfo = NsdServiceInfo().apply {
            this.serviceName = serviceName
            serviceType = SERVICE_TYPE
            port = activePort
            runCatching {
                setAttribute("id", localDeviceId)
                setAttribute("name", localDisplayName().take(20))
                setAttribute("user", localUsername().take(20))
                setAttribute("uid", localUserId().take(12))
            }
        }

        registrationListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {}
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
        }

        discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(service: NsdServiceInfo) {
                if (!service.serviceType.contains("_airhybrid")) return
                if (service.serviceName == serviceName) return
                resolveService(service)
            }

            override fun onServiceLost(service: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }

        runCatching { mgr.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, registrationListener) }
        runCatching { mgr.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener) }
    }

    @Suppress("DEPRECATION")
    private fun resolveService(service: NsdServiceInfo) {
        val mgr = nsdManager ?: return
        runCatching {
            mgr.resolveService(service, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}
                override fun onServiceResolved(info: NsdServiceInfo) {
                    val host = info.host?.hostAddress ?: return
                    val idAttr = info.attributes?.get("id")?.let { String(it, Charsets.UTF_8) }
                    val nameAttr = info.attributes?.get("name")?.let { String(it, Charsets.UTF_8) }
                    val userAttr = info.attributes?.get("user")?.let { String(it, Charsets.UTF_8) }
                    val uidAttr = info.attributes?.get("uid")?.let { String(it, Charsets.UTF_8) }
                    val id = idAttr?.takeIf { it.isNotBlank() } ?: return
                    if (id == localDeviceId) return
                    recordPeer(
                        id = id,
                        name = nameAttr?.ifBlank { id.take(8) } ?: id.take(8),
                        host = host,
                        port = info.port,
                        publicKey = "",
                        username = userAttr.orEmpty(),
                        userId = uidAttr.orEmpty()
                    )
                }
            })
        }
    }

    private fun stopNsd() {
        val mgr = nsdManager ?: return
        registrationListener?.let { runCatching { mgr.unregisterService(it) } }
        discoveryListener?.let { runCatching { mgr.stopServiceDiscovery(it) } }
        registrationListener = null
        discoveryListener = null
    }

    private fun recordPeer(
        id: String,
        name: String,
        host: String,
        port: Int,
        publicKey: String,
        username: String = "",
        email: String = "",
        userId: String = ""
    ) {
        val now = System.currentTimeMillis()
        val prev = peers[id]
        val mergedKey = publicKey.ifBlank { prev?.publicKey.orEmpty() }
        val mergedUser = username.ifBlank { prev?.username.orEmpty() }
        val mergedEmail = email.ifBlank { prev?.email.orEmpty() }
        val mergedUserId = userId.ifBlank { prev?.userId.orEmpty() }
        val entry = LanPeerEntry(
            id = id,
            name = name.ifBlank { prev?.name ?: id.take(8) },
            host = host,
            port = if (port > 0) port else TCP_PORT,
            publicKey = mergedKey,
            lastSeen = now,
            username = mergedUser,
            email = mergedEmail,
            userId = mergedUserId
        )
        peers[id] = entry
        onPeerDiscovered(
            Peer(
                id = entry.id,
                name = entry.name,
                lastSeen = entry.lastSeen,
                route = RouteMode.LAN,
                address = entry.host,
                port = entry.port,
                publicKeyBase64 = entry.publicKey,
                username = entry.username,
                email = entry.email,
                userId = entry.userId,
                lanIp = entry.host
            )
        )
    }

    private fun pruneStalePeers() {
        val now = System.currentTimeMillis()
        peers.entries.removeIf { now - it.value.lastSeen > PEER_TIMEOUT_MS * 2 }
    }

    private fun acquireMulticastLock() {
        runCatching {
            val lock = wifiManager?.createMulticastLock("AirHybridMdns")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        multicastLock = null
    }

    private data class LanPeerEntry(
        val id: String,
        val name: String,
        val host: String,
        val port: Int,
        val publicKey: String,
        val lastSeen: Long,
        val username: String = "",
        val email: String = "",
        val userId: String = ""
    )

    companion object {
        private const val SERVICE_TYPE = "_airhybrid._tcp."
        private const val BEACON_PROTO = "AIRHYBRID_LAN_V1"
        private const val UDP_DISCOVERY_PORT = 45454
        const val TCP_PORT = 45455
        const val UDP_DATA_PORT = 45458
        private const val UDP_MAX_PAYLOAD_BYTES = 48 * 1024
        private const val BEACON_INTERVAL_MS = 3000L
        private const val PEER_TIMEOUT_MS = 30000L
        private const val CONNECT_TIMEOUT_MS = 3000
        private const val SOCKET_TIMEOUT_MS = 10000
        private const val MAX_PACKET_BYTES = 16 * 1024 * 1024
    }
}
