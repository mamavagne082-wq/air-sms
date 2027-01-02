package com.airhybrid.app.transports

import android.util.Base64
import android.util.Log
import com.airhybrid.app.core.AppStore
import com.airhybrid.app.core.CryptoManager
import com.airhybrid.app.core.DiscoverUser
import com.airhybrid.app.core.HybridPacket
import com.airhybrid.app.core.PacketType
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
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Pure-JDK Zero-Deployment Encrypted MQTT-over-WSS Internet Transport (zero external libraries).
 *
 * Uses RFC 6455 Binary WebSockets (`wss://broker.emqx.io:8084/mqtt` primary,
 * `wss://broker.hivemq.com:8884/mqtt` automatic fallback) over standard HTTPS port TLS,
 * passing cleanly through Banglalink/Robi/GP mobile data, restrictive CGNATs, and Wi-Fi routers.
 *
 * Topic namespace (`amairsms/v1/`):
 * - `amairsms/v1/user/<token>/inbox` (QoS 1) for deviceId, @username, userId, handle hashes
 * - `amairsms/v1/user/<token>/calls` (QoS 1) for real-time audio/video call signaling
 * - `amairsms/v1/directory/announce/<username>` (retained) & `amairsms/v1/directory/announce/#`
 * - `amairsms/v1/m/<token>` (QoS 0) for binary cross-network live audio & video frames
 */
class OnlineTransport(
    private val localDeviceId: String,
    private val localUsername: () -> String = { "" },
    private val localUserId: () -> String = { "" },
    private val localEmail: () -> String = { "" },
    private val localDisplayName: () -> String = { "" },
    private val localBio: () -> String = { "" },
    private val localPublicKey: () -> String = { "" },
    private val localAccountCreatedAt: () -> Long = { System.currentTimeMillis() },
    private val isStaff: () -> Boolean = { false },
    private val onPacketReceived: (HybridPacket) -> Unit,
    private val onCallMediaReceived: (ByteArray) -> Unit = {},
    private val onDirectoryUserReceived: (DiscoverUser) -> Unit = {},
    private val onConnectedCallback: () -> Unit = {},
    private val onDirectPacketReceived: ((HybridPacket, Boolean) -> Unit)? = null,
    private val onPresenceReceived: (String, Boolean, Long) -> Unit = { _, _, _ -> },
    private val onStrangerQueueMessage: (String) -> Unit = {},
    private val onStrangerSessionMessage: (String, String) -> Unit = { _, _ -> },
    private val onAdminRolePacket: (String) -> Unit = {},
    private val onVerifiedGrantsPacket: (String) -> Unit = {},
    private val onAdminBanPacket: (String) -> Unit = {},
    private val onAdminReportPacket: (String) -> Unit = {}
) {

    private val running = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)
    private val mediaConnected = AtomicBoolean(false)
    private val packetIdSeq = AtomicInteger(1)
    private val secureRandom = SecureRandom()
    private val writeBusy = AtomicBoolean(false)
    private val mediaWriteBusy = AtomicBoolean(false)

    @Volatile
    private var activeBroker: String = ""

    @Volatile
    private var activeSpec: BrokerSpec = SHARED_CLUSTER[0]

    @Volatile
    private var activeSocket: Socket? = null

    @Volatile
    private var rawOutput: BufferedOutputStream? = null

    @Volatile
    private var mediaSocket: Socket? = null

    @Volatile
    private var mediaOutput: BufferedOutputStream? = null

    @Volatile
    private var lastRxMs: Long = 0L
    @Volatile
    private var lastPresenceBeatMs: Long = 0L
    @Volatile
    private var appInForeground: Boolean = true
    private val writeLock = Any()
    private val mediaWriteLock = Any()

    private var connectionJob: Job? = null
    private var mediaConnectionJob: Job? = null
    private var pingJob: Job? = null
    private var scopeRef: CoroutineScope? = null

    private fun canonicalSelfToken(): String {
        val u = normalizeTarget(localUsername()).replace(Regex("[^a-z0-9._-]"), "")
        if (u.isNotEmpty()) return u
        val uid = normalizeTarget(localUserId()).replace(Regex("[^a-z0-9._-]"), "")
        if (uid.isNotEmpty()) return uid
        return localDeviceId.take(12).lowercase().replace(Regex("[^a-z0-9._-]"), "")
    }

    private fun buildClientId(): String {
        val devSuffix = localDeviceId.lowercase().replace(Regex("[^a-z0-9]"), "").take(4).ifEmpty { "0001" }
        return "am_${canonicalSelfToken().take(12)}_$devSuffix".take(23)
    }

    private val mediaClientId: String
        get() = "${buildClientId().take(20)}_m"

    fun start(scope: CoroutineScope) {
        scopeRef = scope
        if (!running.compareAndSet(false, true)) return
        connectionJob = scope.launch(Dispatchers.IO) {
            var backoffMs = INITIAL_BACKOFF_MS
            var brokerIdx = 0
            while (isActive && running.get()) {
                val spec = SHARED_CLUSTER[brokerIdx % SHARED_CLUSTER.size]
                try {
                    connectWssMqttAndRead(spec)
                    brokerIdx = 0
                    backoffMs = INITIAL_BACKOFF_MS
                } catch (e: Exception) {
                    Log.w(TAG, "WSS Relay (${spec.host}:${spec.port}) error: ${e.message}")
                    closeSocket()
                    brokerIdx = (brokerIdx + 1) % SHARED_CLUSTER.size
                }
                if (!running.get()) break
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
            }
        }
        pingJob = scope.launch(Dispatchers.IO) {
            while (isActive && running.get()) {
                delay(PING_INTERVAL_MS)
                if (connected.get()) {
                    val now = System.currentTimeMillis()
                    val staleMs = now - lastRxMs
                    if (lastRxMs > 0L && staleMs > DEAD_SOCKET_MS) {
                        Log.w(TAG, "WSS zombie socket detected (${staleMs}ms silent) — reconnecting")
                        closeSocket()
                    } else {
                        sendMqttPingReq()
                        if (appInForeground && now - lastPresenceBeatMs >= PRESENCE_HEARTBEAT_MS) {
                            publishOnlinePresence(online = true)
                        }
                    }
                }
                if (mediaConnected.get()) {
                    sendMediaPingReq()
                }
            }
        }
    }

    fun setAppForeground(inForeground: Boolean) {
        appInForeground = inForeground
        if (inForeground && connected.get()) {
            val scope = scopeRef ?: return
            scope.launch(Dispatchers.IO) { publishOnlinePresence(online = true) }
        }
    }

    suspend fun awaitConnected(timeoutMs: Long = 2000L): Boolean {
        if (connected.get()) return true
        triggerReconnect()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!connected.get() && running.get() && System.currentTimeMillis() < deadline) {
            delay(50)
        }
        return connected.get()
    }

    fun forceReconnectNow() {
        if (!running.get()) return
        closeSocket()
        closeMediaSocket()
        connectionJob?.cancel()
        connectionJob = null
        val scope = scopeRef ?: return
        connectionJob = scope.launch(Dispatchers.IO) {
            var backoffMs = INITIAL_BACKOFF_MS
            var brokerIdx = 0
            while (isActive && running.get()) {
                val spec = SHARED_CLUSTER[brokerIdx % SHARED_CLUSTER.size]
                try {
                    connectWssMqttAndRead(spec)
                    brokerIdx = 0
                    backoffMs = INITIAL_BACKOFF_MS
                } catch (_: Exception) {
                    closeSocket()
                    brokerIdx = (brokerIdx + 1) % SHARED_CLUSTER.size
                }
                if (!running.get()) break
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
            }
        }
    }

    fun triggerReconnect() {
        if (!running.get() || connected.get()) return
        val scope = scopeRef ?: return
        if (connectionJob?.isActive == true) return
        connectionJob = scope.launch(Dispatchers.IO) {
            for (spec in SHARED_CLUSTER) {
                if (!isActive || !running.get() || connected.get()) break
                try {
                    connectWssMqttAndRead(spec)
                    break
                } catch (_: Exception) {
                    closeSocket()
                }
            }
        }
    }

    fun updateSubscriptions() {
        if (!connected.get()) return
        val scope = scopeRef ?: return
        scope.launch(Dispatchers.IO) {
            runCatching {
                subscribeAllIdentityTopics()
                publishDirectoryPresence()
                publishOnlinePresence(online = true)
            }
        }
    }

    fun subscribeStrangerQueue() {
        if (!connected.get()) return
        val scope = scopeRef ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { sendMqttSubscribe(listOf(TOPIC_STRANGER_QUEUE to 1)) }
        }
    }

    fun unsubscribeStrangerQueue() {
        if (!connected.get()) return
        val scope = scopeRef ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { sendMqttUnsubscribe(listOf(TOPIC_STRANGER_QUEUE)) }
        }
    }

    fun subscribeStrangerSession(sessionId: String) {
        if (!connected.get() || sessionId.isBlank()) return
        val scope = scopeRef ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { sendMqttSubscribe(listOf("$TOPIC_STRANGER_SESSION_PREFIX$sessionId" to 1)) }
        }
    }

    fun unsubscribeStrangerSession(sessionId: String) {
        if (!connected.get() || sessionId.isBlank()) return
        val scope = scopeRef ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { sendMqttUnsubscribe(listOf("$TOPIC_STRANGER_SESSION_PREFIX$sessionId")) }
        }
    }

    fun publishStrangerQueue(jsonText: String): Boolean {
        if (!connected.get()) return false
        return publishMqtt(TOPIC_STRANGER_QUEUE, jsonText.toByteArray(Charsets.UTF_8), qos = 1, retain = false)
    }

    fun publishStrangerSession(sessionId: String, jsonText: String): Boolean {
        if (!connected.get() || sessionId.isBlank()) return false
        return publishMqtt("$TOPIC_STRANGER_SESSION_PREFIX$sessionId", jsonText.toByteArray(Charsets.UTF_8), qos = 1, retain = false)
    }

    fun publishAdminRole(targetKeys: List<String>, jsonText: String): Boolean {
        if (!connected.get()) return false
        val bytes = jsonText.toByteArray(Charsets.UTF_8)
        var ok = publishMqtt(TOPIC_ADMIN_ROLES_ROOT, bytes, qos = 1, retain = false)
        targetKeys.map { normalizeTarget(it) }.filter { it.isNotEmpty() }.distinct().forEach { k ->
            if (publishMqtt("$TOPIC_ADMIN_ROLES_PREFIX$k", bytes, qos = 1, retain = true)) ok = true
            if (publishMqtt("$TOPIC_ADMIN_ROLES_USER_PREFIX$k", bytes, qos = 1, retain = true)) ok = true
        }
        return ok
    }

    fun publishMasterStaffRoster(rosterJson: String, targetKeys: List<String> = emptyList()): Boolean {
        if (!connected.get()) return false
        val bytes = rosterJson.toByteArray(Charsets.UTF_8)
        var ok = publishMqtt(TOPIC_ADMIN_ROLES_MASTER, bytes, qos = 1, retain = true)
        targetKeys.map { normalizeTarget(it) }.filter { it.isNotEmpty() }.distinct().forEach { k ->
            if (publishMqtt("$TOPIC_ADMIN_ROLES_USER_PREFIX$k", bytes, qos = 1, retain = true)) ok = true
        }
        return ok
    }

    fun publishVerifiedGrantsRoster(grantsJson: String): Boolean {
        if (!connected.get()) return false
        val bytes = grantsJson.toByteArray(Charsets.UTF_8)
        return publishMqtt(TOPIC_ADMIN_VERIFIED_MASTER, bytes, qos = 1, retain = true)
    }

    fun publishAdminBan(targetKeys: List<String>, jsonText: String): Boolean {
        if (!connected.get()) return false
        val bytes = jsonText.toByteArray(Charsets.UTF_8)
        var ok = publishMqtt(TOPIC_ADMIN_BANS_ROOT, bytes, qos = 1, retain = false)
        targetKeys.map { normalizeTarget(it) }.filter { it.isNotEmpty() }.distinct().forEach { k ->
            if (publishMqtt("$TOPIC_ADMIN_BANS_PREFIX$k", bytes, qos = 1, retain = true)) ok = true
        }
        return ok
    }

    fun publishAdminReport(reportId: String, jsonText: String): Boolean {
        if (!connected.get()) return false
        val bytes = jsonText.toByteArray(Charsets.UTF_8)
        val okFeed = publishMqtt(TOPIC_ADMIN_REPORTS_ROOT, bytes, qos = 1, retain = false)
        val okItem = if (reportId.isNotBlank()) {
            publishMqtt("$TOPIC_ADMIN_REPORTS_PREFIX$reportId", bytes, qos = 1, retain = true)
        } else false
        return okFeed || okItem
    }

    fun publishDirectoryPresenceNow() {
        if (!connected.get()) return
        val scope = scopeRef ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { publishDirectoryPresence() }
        }
    }

    suspend fun fetchCustomRelayUsers(): List<DiscoverUser> = withContext(Dispatchers.IO) {
        if (CUSTOM_RELAY_HTTP_URL.isBlank()) return@withContext emptyList()
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("$CUSTOM_RELAY_HTTP_URL/api/users").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 7000
            }
            if (conn.responseCode !in 200..299) return@withContext emptyList()
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val arr = JSONObject(body).optJSONArray("users") ?: return@withContext emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { DiscoverUser.fromJson(it)?.let(::add) }
                }
            }
        } catch (_: Exception) {
            emptyList()
        } finally {
            conn?.disconnect()
        }
    }

    fun stop() {
        if (connected.get()) {
            runCatching { publishOnlinePresence(online = false) }
        }
        running.set(false)
        pingJob?.cancel()
        pingJob = null
        connectionJob?.cancel()
        connectionJob = null
        mediaConnectionJob?.cancel()
        mediaConnectionJob = null
        closeSocket()
        closeMediaSocket()
    }

    /** Opens a dedicated second WebSocket solely for QoS-0 voice/video frames so chat SMS & CALL_END never stall. */
    fun ensureMediaConnected() {
        if (!running.get() || mediaConnected.get() || mediaConnectionJob?.isActive == true) return
        val scope = scopeRef ?: return
        mediaConnectionJob = scope.launch(Dispatchers.IO) {
            val spec = activeSpec
            try {
                val rawSock = SSLSocketFactory.getDefault().createSocket()
                rawSock.connect(InetSocketAddress(spec.host, spec.port), CONNECT_TIMEOUT_MS)
                rawSock.tcpNoDelay = true
                rawSock.soTimeout = READ_TIMEOUT_MS
                if (rawSock is SSLSocket) {
                    runCatching {
                        val params = rawSock.sslParameters
                        params.serverNames = listOf(SNIHostName(spec.host))
                        rawSock.sslParameters = params
                    }
                    rawSock.startHandshake()
                }
                val out = BufferedOutputStream(rawSock.getOutputStream(), 16 * 1024)
                val rawIn = BufferedInputStream(rawSock.getInputStream(), 16 * 1024)
                performWebSocketUpgrade(rawIn, out, spec)
                val wsIn = DataInputStream(rawIn)
                val rxBuf = ByteArrayOutputStream(4096)

                mediaSocket = rawSock
                mediaOutput = out
                sendMqttConnectTo(out, mediaClientId, cleanSession = true, lock = mediaWriteLock)
                val connack = readNextMqttPacketFromWs(wsIn, out, rxBuf, mediaWriteLock)
                if (connack?.type == TYPE_CONNACK && connack.payload.size >= 2 && connack.payload[1].toInt() == 0) {
                    mediaConnected.set(true)
                    // Drain server PINGRESPs until call closes socket
                    while (running.get() && mediaConnected.get() && !rawSock.isClosed) {
                        readNextMqttPacketFromWs(wsIn, out, rxBuf, mediaWriteLock) ?: break
                    }
                }
            } catch (_: Exception) {
            } finally {
                closeMediaSocket()
            }
        }
    }

    fun isConnected(): Boolean = connected.get()

    fun activeBrokerName(): String = activeBroker.ifBlank { "Offline" }

    suspend fun send(packet: HybridPacket, extraTargets: List<String> = emptyList()): Boolean =
        withContext(Dispatchers.IO) {
            sendViaWebSocketOnly(packet, extraTargets)
        }

    fun sendViaWebSocketOnly(packet: HybridPacket, extraTargets: List<String> = emptyList()): Boolean {
        if (!connected.get()) return false
        val jsonBytes = packet.toJson().toByteArray(Charsets.UTF_8)
        if (packet.receiverId == HybridPacket.BROADCAST_RECEIVER) {
            return publishMqtt(TOPIC_BROADCAST_ALL, jsonBytes, qos = 0)
        }
        val targets = (listOf(packet.receiverId) + extraTargets)
            .map { normalizeTarget(it) }
            .filter { it.isNotEmpty() && it != "*" }
            .distinct()
        if (targets.isEmpty()) return false

        val isPing = packet.type == PacketType.CALL_SIGNAL &&
            packet.encryptedPayload.length < 400 &&
            extraTargets.isNotEmpty()
        var anySent = false
        targets.forEach { target ->
            if (packet.type == PacketType.CALL_SIGNAL) {
                if (publishMqtt("${TOPIC_USER_PREFIX}$target$SUFFIX_CALLS", jsonBytes, qos = 1)) {
                    anySent = true
                }
                if (publishMqtt("${TOPIC_USER_PREFIX}$target$SUFFIX_INBOX", jsonBytes, qos = 1)) {
                    anySent = true
                }
            } else if (!isPing) {
                if (publishMqtt("${TOPIC_USER_PREFIX}$target$SUFFIX_INBOX", jsonBytes, qos = 1)) {
                    anySent = true
                }
            }
        }
        return anySent
    }

    suspend fun sendHttpFallbackOnly(
        packet: HybridPacket,
        extraTargets: List<String> = emptyList()
    ): Boolean = withContext(Dispatchers.IO) {
        if (!connected.get()) {
            triggerReconnect()
            delay(750)
        }
        if (sendViaWebSocketOnly(packet, extraTargets)) return@withContext true

        // Optional self-hosted relay-server HTTP fallback
        if (CUSTOM_RELAY_HTTP_URL.isNotBlank()) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL("$CUSTOM_RELAY_HTTP_URL/api/relay").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 4000
                    readTimeout = 5000
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                conn.outputStream.use { it.write(packet.toJson().toByteArray(Charsets.UTF_8)) }
                return@withContext conn.responseCode in 200..299
            } catch (_: Exception) {
                return@withContext false
            } finally {
                conn?.disconnect()
            }
        }
        false
    }

    fun sendCallMedia(targetIds: List<String>, payload: ByteArray): Boolean {
        if (!connected.get() || payload.isEmpty()) return false
        val isVideo = payload[0].toInt() == 0x02
        val preferredTarget = targetIds.asSequence()
            .map { normalizeTarget(it) }
            .firstOrNull { it.isNotEmpty() && it != "*" }
            ?: return false

        // Non-blocking video/audio lane separation:
        // Video frames drop immediately if media socket is mid-flush; AUDIO (0x03) bypasses busy video socket onto main WSS!
        val mOut = if (mediaConnected.get()) mediaOutput else null
        if (isVideo) {
            if (mOut != null) {
                if (mediaWriteBusy.get()) return false
                return publishMqttTo(
                    out = mOut,
                    lock = mediaWriteLock,
                    busyFlag = mediaWriteBusy,
                    topic = "$TOPIC_MEDIA_PREFIX$preferredTarget",
                    payload = payload,
                    qos = 0,
                    retain = false,
                    onFail = { closeMediaSocket() }
                )
            }
            ensureMediaConnected()
            if (writeBusy.get()) return false
            return publishMqtt("$TOPIC_MEDIA_PREFIX$preferredTarget", payload, qos = 0)
        } else {
            if (mOut != null && !mediaWriteBusy.get()) {
                return publishMqttTo(
                    out = mOut,
                    lock = mediaWriteLock,
                    busyFlag = mediaWriteBusy,
                    topic = "$TOPIC_MEDIA_PREFIX$preferredTarget",
                    payload = payload,
                    qos = 0,
                    retain = false,
                    onFail = { closeMediaSocket() }
                )
            }
            ensureMediaConnected()
            return publishMqtt("$TOPIC_MEDIA_PREFIX$preferredTarget", payload, qos = 0)
        }
    }

    private fun connectWssMqttAndRead(spec: BrokerSpec) {
        val rawSocket = SSLSocketFactory.getDefault().createSocket()
        rawSocket.connect(InetSocketAddress(spec.host, spec.port), CONNECT_TIMEOUT_MS)
        rawSocket.tcpNoDelay = true
        rawSocket.soTimeout = READ_TIMEOUT_MS

        if (rawSocket is SSLSocket) {
            runCatching {
                val params = rawSocket.sslParameters
                params.serverNames = listOf(SNIHostName(spec.host))
                rawSocket.sslParameters = params
            }
            rawSocket.startHandshake()
        }

        val out = BufferedOutputStream(rawSocket.getOutputStream(), 16 * 1024)
        val rawIn = BufferedInputStream(rawSocket.getInputStream(), 16 * 1024)

        performWebSocketUpgrade(rawIn, out, spec)

        val wsIn = DataInputStream(rawIn)
        val rxBuffer = ByteArrayOutputStream(8192)

        activeSocket = rawSocket
        rawOutput = out
        activeSpec = spec

        val cid = buildClientId()
        val selfToken = canonicalSelfToken()
        val lwtTopic = if (selfToken.isNotEmpty()) "$TOPIC_PRESENCE_PREFIX$selfToken" else null
        val lwtPayload = if (selfToken.isNotEmpty()) {
            JSONObject().apply {
                put("status", "offline")
                put("u", normalizeTarget(localUsername()))
                put("uid", localUserId().trim())
                put("did", localDeviceId)
                put("ts", System.currentTimeMillis())
            }.toString()
        } else null

        sendMqttConnectTo(
            out = out,
            cid = cid,
            cleanSession = false,
            lock = writeLock,
            willTopic = lwtTopic,
            willPayload = lwtPayload
        )

        val connack = readNextMqttPacketFromWs(wsIn, out, rxBuffer)
            ?: throw IllegalStateException("No MQTT CONNACK over WSS from ${spec.host}")
        if (connack.type != TYPE_CONNACK || connack.payload.size < 2 || connack.payload[1].toInt() != 0) {
            throw IllegalStateException("MQTT CONNACK rejected (${connack.type})")
        }

        activeBroker = "wss://${spec.host}:${spec.port}${spec.path}"
        lastRxMs = System.currentTimeMillis()
        connected.set(true)
        Log.d(TAG, "Connected to WSS relay $activeBroker as $cid")

        // Immediately announce "online" (retained, QoS 1) the exact millisecond connected on Wi-Fi or Mobile Data
        publishOnlinePresence(online = true)
        subscribeAllIdentityTopics()
        publishDirectoryPresence()
        runCatching { onConnectedCallback() }

        while (running.get() && !rawSocket.isClosed) {
            val pkt = readNextMqttPacketFromWs(wsIn, out, rxBuffer) ?: break
            lastRxMs = System.currentTimeMillis()
            when (pkt.type) {
                TYPE_PUBLISH -> handleIncomingPublish(pkt.flags, pkt.payload)
                TYPE_PUBACK, TYPE_SUBACK, TYPE_PINGRESP -> Unit
            }
        }
        closeSocket()
    }

    private fun performWebSocketUpgrade(
        rawIn: BufferedInputStream,
        out: BufferedOutputStream,
        spec: BrokerSpec
    ) {
        val nonce = ByteArray(16).also { secureRandom.nextBytes(it) }
        val wsKey = Base64.encodeToString(nonce, Base64.NO_WRAP)
        val req = buildString {
            append("GET ").append(spec.path).append(" HTTP/1.1\r\n")
            append("Host: ").append(spec.host).append(':').append(spec.port).append("\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n")
            append("Sec-WebSocket-Version: 13\r\n")
            append("Sec-WebSocket-Protocol: mqtt\r\n")
            append("\r\n")
        }
        out.write(req.toByteArray(Charsets.US_ASCII))
        out.flush()

        val statusLine = readAsciiLine(rawIn)
            ?: throw IllegalStateException("EOF waiting for WSS 101 from ${spec.host}")
        if (!statusLine.contains(" 101 ")) {
            throw IllegalStateException("WSS handshake rejected: $statusLine")
        }
        while (true) {
            val line = readAsciiLine(rawIn) ?: throw EOFException("Truncated WSS headers")
            if (line.isEmpty()) break
        }
    }

    /** Reads a single CRLF line byte-by-byte so zero post-header WebSocket frame bytes are buffered away. */
    private fun readAsciiLine(input: BufferedInputStream): String? {
        val buf = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) return if (buf.size() == 0) null else buf.toString("US-ASCII")
            if (b == '\n'.code) {
                val raw = buf.toString("US-ASCII")
                return if (raw.endsWith("\r")) raw.dropLast(1) else raw
            }
            buf.write(b)
            if (buf.size() > 8192) throw IllegalStateException("HTTP header too large")
        }
    }

    private fun readNextMqttPacketFromWs(
        wsIn: DataInputStream,
        out: BufferedOutputStream,
        rxBuffer: ByteArrayOutputStream,
        lock: Any = writeLock
    ): MqttPacket? {
        while (true) {
            val existing = rxBuffer.toByteArray()
            val parsed = tryParseMqttFromBuffer(existing)
            if (parsed != null) {
                val (pkt, consumed) = parsed
                rxBuffer.reset()
                if (consumed < existing.size) {
                    rxBuffer.write(existing, consumed, existing.size - consumed)
                }
                return pkt
            }

            // Pull next WebSocket frame from socket
            val b0 = try {
                wsIn.read()
            } catch (_: EOFException) {
                return null
            }
            if (b0 == -1) return null
            val b1 = wsIn.read()
            if (b1 == -1) return null

            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            val len7 = b1 and 0x7F
            val payloadLen: Int = when {
                len7 < 126 -> len7
                len7 == 126 -> wsIn.readUnsignedShort()
                else -> {
                    val longLen = wsIn.readLong()
                    if (longLen < 0L || longLen > MAX_FRAME_BYTES) return null
                    longLen.toInt()
                }
            }
            if (payloadLen < 0 || payloadLen > MAX_FRAME_BYTES) return null

            val maskKey = if (masked) ByteArray(4).also { wsIn.readFully(it) } else null
            val framePayload = ByteArray(payloadLen)
            if (payloadLen > 0) wsIn.readFully(framePayload)
            if (maskKey != null) {
                for (i in framePayload.indices) {
                    framePayload[i] = (framePayload[i].toInt() xor (maskKey[i and 3].toInt() and 0xFF)).toByte()
                }
            }

            when (opcode) {
                WS_OPCODE_CLOSE -> return null
                WS_OPCODE_PING -> {
                    lastRxMs = System.currentTimeMillis()
                    writeWsFrame(out, WS_OPCODE_PONG, framePayload, lock)
                }
                WS_OPCODE_PONG -> lastRxMs = System.currentTimeMillis()
                WS_OPCODE_CONT, WS_OPCODE_TEXT, WS_OPCODE_BINARY -> {
                    if (framePayload.isNotEmpty()) rxBuffer.write(framePayload)
                }
            }
        }
    }

    private fun tryParseMqttFromBuffer(buf: ByteArray): Pair<MqttPacket, Int>? {
        if (buf.size < 2) return null
        val first = buf[0].toInt() and 0xFF
        val type = (first shr 4) and 0x0F
        val flags = first and 0x0F

        var pos = 1
        var multiplier = 1
        var remLen = 0
        var count = 0
        while (true) {
            if (pos >= buf.size) return null
            val encoded = buf[pos++].toInt() and 0xFF
            remLen += (encoded and 127) * multiplier
            if (++count > 4 || remLen > MAX_FRAME_BYTES) return null
            if ((encoded and 128) == 0) break
            multiplier *= 128
        }
        val totalLen = pos + remLen
        if (buf.size < totalLen) return null
        val payload = buf.copyOfRange(pos, totalLen)
        return MqttPacket(type, flags, payload) to totalLen
    }

    private fun subscribeAllIdentityTopics() {
        val topics = mutableListOf<Pair<String, Int>>()
        // 1. Prioritize Retained Master Staff Roster, Paid Verified Roster + Direct Role topics FIRST
        topics.add(TOPIC_ADMIN_ROLES_MASTER to 1)
        topics.add(TOPIC_ADMIN_VERIFIED_MASTER to 1)
        val uname = normalizeTarget(localUsername())
        val uid = normalizeTarget(localUserId())
        if (uname.isNotEmpty()) topics.add("$TOPIC_ADMIN_ROLES_USER_PREFIX$uname" to 1)
        if (uid.isNotEmpty()) topics.add("$TOPIC_ADMIN_ROLES_USER_PREFIX$uid" to 1)
        topics.add(TOPIC_ADMIN_ROLES_ROOT to 1)

        // 2. Identity messaging, call signaling, call media & ban topics
        val tokens = buildIdentityTokens()
        tokens.forEach { t ->
            topics.add("${TOPIC_USER_PREFIX}$t$SUFFIX_INBOX" to 1)
            topics.add("${TOPIC_USER_PREFIX}$t$SUFFIX_CALLS" to 1)
            topics.add("$TOPIC_MEDIA_PREFIX$t" to 0)
            topics.add("$TOPIC_ADMIN_BANS_PREFIX$t" to 1)
        }
        topics.add(TOPIC_BROADCAST_ALL to 0)
        topics.add("$TOPIC_DIR_ANNOUNCE_PREFIX#" to 0)
        topics.add(TOPIC_DIR_ANNOUNCE_ROOT to 0)
        topics.add("$TOPIC_PRESENCE_PREFIX#" to 1)
        topics.add("$TOPIC_ADMIN_ROLES_PREFIX#" to 1)
        if (isStaff()) {
            topics.add(TOPIC_ADMIN_BANS_ROOT to 1)
            topics.add("$TOPIC_ADMIN_BANS_PREFIX#" to 1)
            topics.add(TOPIC_ADMIN_REPORTS_ROOT to 1)
            topics.add("$TOPIC_ADMIN_REPORTS_PREFIX#" to 1)
        }
        // Chunk into batches of 8 topics so public EMQX/HiveMQ/Mosquitto brokers NEVER drop tail subscriptions!
        topics.distinctBy { it.first }.chunked(8).forEach { batch ->
            sendMqttSubscribe(batch)
        }
    }

    private fun publishOnlinePresence(online: Boolean) {
        if (!connected.get()) return
        val now = System.currentTimeMillis()
        if (online) lastPresenceBeatMs = now
        val uname = normalizeTarget(localUsername())
        val uid = localUserId().trim()
        val payload = JSONObject().apply {
            put("status", if (online) "online" else "offline")
            put("u", uname)
            put("uid", uid)
            put("did", localDeviceId)
            put("ts", now)
        }.toString().toByteArray(Charsets.UTF_8)
        val publishTokens = listOfNotNull(
            uname.takeIf { it.isNotEmpty() },
            uid.takeIf { it.isNotEmpty() },
            localDeviceId.trim().lowercase().takeIf { it.isNotEmpty() }
        ).distinct()
        publishTokens.forEach { tok ->
            publishMqtt("$TOPIC_PRESENCE_PREFIX$tok", payload, qos = 1, retain = true)
        }
    }

    private fun publishDirectoryPresence() {
        val uname = normalizeTarget(localUsername())
        if (uname.isEmpty()) return
        val entry = DiscoverUser(
            deviceId = localDeviceId,
            username = uname,
            userId = localUserId().trim(),
            name = localDisplayName().ifBlank { uname },
            bio = localBio().take(80),
            publicKey = localPublicKey(),
            lastSeen = System.currentTimeMillis(),
            createdAt = localAccountCreatedAt()
        )
        // Retained privacy-safe public entry (ZERO email or phone ever published)
        val payloadBytes = entry.toPublicJson().toString().toByteArray(Charsets.UTF_8)
        publishMqtt("$TOPIC_DIR_ANNOUNCE_PREFIX$uname", payloadBytes, qos = 1, retain = true)

        if (CUSTOM_RELAY_HTTP_URL.isNotBlank()) {
            runCatching {
                val conn = (URL("$CUSTOM_RELAY_HTTP_URL/api/register").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 4000
                    readTimeout = 4000
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                conn.outputStream.use { it.write(payloadBytes) }
                conn.responseCode
                conn.disconnect()
            }
        }
    }

    private fun buildIdentityTokens(): List<String> {
        val list = mutableListOf<String>()
        fun addToken(raw: String) {
            val clean = normalizeTarget(raw)
            if (clean.isNotEmpty() && clean != "*") {
                list.add(clean)
                list.add(AppStore.hashHandle(clean))
            }
        }
        list.add(localDeviceId.trim().lowercase())
        addToken(localUsername())
        addToken(localUserId())
        addToken(localEmail())
        return list.filter { it.isNotEmpty() }.distinct()
    }

    private fun normalizeTarget(raw: String): String =
        raw.trim().lowercase().removePrefix("@")

    private fun handleIncomingPublish(flags: Int, data: ByteArray) {
        if (data.size < 2) return
        val topicLen = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
        var pos = 2 + topicLen
        if (pos > data.size) return
        val topic = String(data, 2, topicLen, Charsets.UTF_8)

        val qos = (flags shr 1) and 0x03
        if (qos > 0) {
            if (pos + 2 > data.size) return
            val pidHi = data[pos]
            val pidLo = data[pos + 1]
            pos += 2
            if (qos == 1) sendMqttPubAck(pidHi, pidLo)
        }

        val payload = data.copyOfRange(pos, data.size)
        when {
            topic.startsWith(TOPIC_MEDIA_PREFIX) -> onCallMediaReceived(payload)
            topic.startsWith(TOPIC_PRESENCE_PREFIX) -> {
                val raw = String(payload, Charsets.UTF_8).trim()
                val token = topic.removePrefix(TOPIC_PRESENCE_PREFIX).trim().lowercase()
                if (raw.startsWith("{")) {
                    val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
                    val isOnline = obj.optString("status").equals("online", ignoreCase = true)
                    val ts = obj.optLong("ts", System.currentTimeMillis())
                    val u = obj.optString("u").trim().lowercase().removePrefix("@")
                    val uid = obj.optString("uid").trim().lowercase()
                    val did = obj.optString("did").trim().lowercase()
                    val selfDid = localDeviceId.trim().lowercase()
                    val selfU = normalizeTarget(localUsername())
                    if (did == selfDid || (u.isNotEmpty() && u == selfU)) return
                    listOf(token, u, uid, did).filter { it.isNotEmpty() }.distinct().forEach { k ->
                        onPresenceReceived(k, isOnline, ts)
                    }
                } else if (token.isNotEmpty() && token != canonicalSelfToken()) {
                    val isOnline = raw.equals("online", ignoreCase = true)
                    onPresenceReceived(token, isOnline, System.currentTimeMillis())
                }
            }
            topic == TOPIC_STRANGER_QUEUE -> {
                onStrangerQueueMessage(String(payload, Charsets.UTF_8))
            }
            topic.startsWith(TOPIC_STRANGER_SESSION_PREFIX) -> {
                val sid = topic.removePrefix(TOPIC_STRANGER_SESSION_PREFIX).trim()
                if (sid.isNotEmpty()) {
                    onStrangerSessionMessage(sid, String(payload, Charsets.UTF_8))
                }
            }
            topic == TOPIC_ADMIN_VERIFIED_MASTER -> {
                onVerifiedGrantsPacket(String(payload, Charsets.UTF_8))
            }
            topic == TOPIC_ADMIN_ROLES_MASTER ||
                topic == TOPIC_ADMIN_ROLES_ROOT ||
                topic.startsWith(TOPIC_ADMIN_ROLES_PREFIX) -> {
                onAdminRolePacket(String(payload, Charsets.UTF_8))
            }
            topic == TOPIC_ADMIN_BANS_ROOT || topic.startsWith(TOPIC_ADMIN_BANS_PREFIX) -> {
                onAdminBanPacket(String(payload, Charsets.UTF_8))
            }
            topic == TOPIC_ADMIN_REPORTS_ROOT || topic.startsWith(TOPIC_ADMIN_REPORTS_PREFIX) -> {
                if (isStaff()) {
                    onAdminReportPacket(String(payload, Charsets.UTF_8))
                }
            }
            topic.startsWith(TOPIC_DIR_ANNOUNCE_ROOT) -> {
                val obj = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull() ?: return
                DiscoverUser.fromJson(obj)?.let { user ->
                    if (user.deviceId != localDeviceId && !user.username.equals(localUsername(), ignoreCase = true)) {
                        onDirectoryUserReceived(user)
                    }
                }
            }
            else -> {
                val jsonText = String(payload, Charsets.UTF_8)
                val pkt = HybridPacket.fromJson(jsonText) ?: return
                val isDirectMailbox = topic.startsWith(TOPIC_USER_PREFIX) &&
                    topic != TOPIC_BROADCAST_ALL &&
                    (topic.endsWith(SUFFIX_INBOX) || topic.endsWith(SUFFIX_CALLS))
                val callback = onDirectPacketReceived
                if (callback != null) {
                    callback(pkt, isDirectMailbox)
                } else {
                    onPacketReceived(pkt)
                }
            }
        }
    }

    private fun sendMqttConnectTo(
        out: BufferedOutputStream,
        cid: String,
        cleanSession: Boolean,
        lock: Any,
        willTopic: String? = null,
        willPayload: String? = null
    ) {
        val hasWill = !willTopic.isNullOrBlank() && willPayload != null
        val flags = (if (cleanSession) 0x02 else 0x00) or (if (hasWill) 0x2C else 0x00)
        val varAndPayload = ByteArrayOutputStream()
        writeUtf8(varAndPayload, "MQTT")
        varAndPayload.write(0x04) // MQTT 3.1.1
        varAndPayload.write(flags)
        varAndPayload.write((KEEP_ALIVE_SEC shr 8) and 0xFF)
        varAndPayload.write(KEEP_ALIVE_SEC and 0xFF)
        writeUtf8(varAndPayload, cid)
        if (hasWill) {
            writeUtf8(varAndPayload, willTopic!!)
            writeUtf8(varAndPayload, willPayload!!)
        }

        val body = varAndPayload.toByteArray()
        val mqttFrame = ByteArrayOutputStream(body.size + 4)
        mqttFrame.write(TYPE_CONNECT shl 4)
        writeVarInt(mqttFrame, body.size)
        mqttFrame.write(body)
        writeWsFrame(out, WS_OPCODE_BINARY, mqttFrame.toByteArray(), lock)
    }

    private fun sendMqttSubscribe(topics: List<Pair<String, Int>>) {
        val out = rawOutput ?: return
        val body = ByteArrayOutputStream()
        val pid = nextPacketId()
        body.write((pid shr 8) and 0xFF)
        body.write(pid and 0xFF)
        topics.forEach { (topic, qos) ->
            writeUtf8(body, topic)
            body.write(qos and 0x03)
        }
        val bytes = body.toByteArray()
        val mqttFrame = ByteArrayOutputStream(bytes.size + 4)
        mqttFrame.write((TYPE_SUBSCRIBE shl 4) or 0x02)
        writeVarInt(mqttFrame, bytes.size)
        mqttFrame.write(bytes)
        runCatching { writeWsFrame(out, WS_OPCODE_BINARY, mqttFrame.toByteArray()) }
    }

    private fun sendMqttUnsubscribe(topics: List<String>) {
        val out = rawOutput ?: return
        if (topics.isEmpty()) return
        val body = ByteArrayOutputStream()
        val pid = nextPacketId()
        body.write((pid shr 8) and 0xFF)
        body.write(pid and 0xFF)
        topics.forEach { writeUtf8(body, it) }
        val bytes = body.toByteArray()
        val mqttFrame = ByteArrayOutputStream(bytes.size + 4)
        mqttFrame.write((TYPE_UNSUBSCRIBE shl 4) or 0x02)
        writeVarInt(mqttFrame, bytes.size)
        mqttFrame.write(bytes)
        runCatching { writeWsFrame(out, WS_OPCODE_BINARY, mqttFrame.toByteArray()) }
    }

    private fun publishMqtt(topic: String, payload: ByteArray, qos: Int, retain: Boolean = false): Boolean {
        val out = rawOutput ?: return false
        return publishMqttTo(out, writeLock, writeBusy, topic, payload, qos, retain) { closeSocket() }
    }

    private fun publishMqttTo(
        out: BufferedOutputStream,
        lock: Any,
        busyFlag: AtomicBoolean,
        topic: String,
        payload: ByteArray,
        qos: Int,
        retain: Boolean,
        onFail: () -> Unit
    ): Boolean {
        val body = ByteArrayOutputStream(topic.length + 8 + payload.size)
        writeUtf8(body, topic)
        if (qos > 0) {
            val pid = nextPacketId()
            body.write((pid shr 8) and 0xFF)
            body.write(pid and 0xFF)
        }
        body.write(payload)
        val full = body.toByteArray()
        val headerFlags = ((TYPE_PUBLISH shl 4) or ((qos and 0x03) shl 1) or (if (retain) 0x01 else 0x00))
        val mqttFrame = ByteArrayOutputStream(full.size + 5)
        mqttFrame.write(headerFlags)
        writeVarInt(mqttFrame, full.size)
        mqttFrame.write(full)
        return try {
            writeWsFrame(out, WS_OPCODE_BINARY, mqttFrame.toByteArray(), lock, busyFlag)
            true
        } catch (_: Exception) {
            onFail()
            false
        }
    }

    private fun sendMqttPubAck(pidHi: Byte, pidLo: Byte) {
        val out = rawOutput ?: return
        val pkt = byteArrayOf((TYPE_PUBACK shl 4).toByte(), 2, pidHi, pidLo)
        runCatching { writeWsFrame(out, WS_OPCODE_BINARY, pkt) }
    }

    private fun sendMqttPingReq() {
        val out = rawOutput ?: return
        try {
            val pkt = byteArrayOf((TYPE_PINGREQ shl 4).toByte(), 0)
            writeWsFrame(out, WS_OPCODE_BINARY, pkt)
        } catch (_: Exception) {
            closeSocket()
        }
    }

    private fun sendMediaPingReq() {
        val out = mediaOutput ?: return
        try {
            val pkt = byteArrayOf((TYPE_PINGREQ shl 4).toByte(), 0)
            writeWsFrame(out, WS_OPCODE_BINARY, pkt, mediaWriteLock, mediaWriteBusy)
        } catch (_: Exception) {
            closeMediaSocket()
        }
    }

    private fun writeWsFrame(
        out: BufferedOutputStream,
        opcode: Int,
        payload: ByteArray,
        lock: Any = writeLock,
        busyFlag: AtomicBoolean = writeBusy
    ) {
        val mask = ByteArray(4).also { secureRandom.nextBytes(it) }
        val len = payload.size
        val header = ByteArrayOutputStream(14)
        header.write(0x80 or (opcode and 0x0F)) // FIN=1
        when {
            len <= 125 -> header.write(0x80 or len)
            len <= 65535 -> {
                header.write(0x80 or 126)
                header.write((len shr 8) and 0xFF)
                header.write(len and 0xFF)
            }
            else -> {
                header.write(0x80 or 127)
                val l = len.toLong()
                for (shift in 56 downTo 0 step 8) {
                    header.write(((l ushr shift) and 0xFFL).toInt())
                }
            }
        }
        header.write(mask)

        val maskedPayload = ByteArray(len)
        for (i in 0 until len) {
            maskedPayload[i] = (payload[i].toInt() xor (mask[i and 3].toInt() and 0xFF)).toByte()
        }

        synchronized(lock) {
            busyFlag.set(true)
            try {
                out.write(header.toByteArray())
                if (len > 0) out.write(maskedPayload)
                out.flush()
            } finally {
                busyFlag.set(false)
            }
        }
    }

    private data class MqttPacket(val type: Int, val flags: Int, val payload: ByteArray)

    private fun writeUtf8(out: ByteArrayOutputStream, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        out.write((bytes.size shr 8) and 0xFF)
        out.write(bytes.size and 0xFF)
        out.write(bytes)
    }

    private fun writeVarInt(out: ByteArrayOutputStream, value: Int) {
        var x = value
        do {
            var digit = x % 128
            x /= 128
            if (x > 0) digit = digit or 0x80
            out.write(digit)
        } while (x > 0)
    }

    private fun nextPacketId(): Int {
        val next = packetIdSeq.getAndIncrement()
        if (next >= 65500) packetIdSeq.set(1)
        return ((next - 1) % 65000) + 1
    }

    private fun closeSocket() {
        connected.set(false)
        activeBroker = ""
        rawOutput = null
        try {
            activeSocket?.close()
        } catch (_: Exception) {
        }
        activeSocket = null
    }

    private fun closeMediaSocket() {
        mediaConnected.set(false)
        mediaOutput = null
        try {
            mediaSocket?.close()
        } catch (_: Exception) {
        }
        mediaSocket = null
    }

    companion object {
        private const val TAG = "OnlineTransport"
        private const val TOPIC_USER_PREFIX = "amairsms/v1/user/"
        private const val SUFFIX_INBOX = "/inbox"
        private const val SUFFIX_CALLS = "/calls"
        private const val TOPIC_BROADCAST_ALL = "amairsms/v1/user/all"
        private const val TOPIC_MEDIA_PREFIX = "amairsms/v1/m/"
        private const val TOPIC_DIR_ANNOUNCE_ROOT = "amairsms/v1/directory/announce"
        private const val TOPIC_DIR_ANNOUNCE_PREFIX = "amairsms/v1/directory/announce/"
        private const val TOPIC_PRESENCE_PREFIX = "amairsms/v1/presence/"
        const val TOPIC_STRANGER_QUEUE = "amairsms/v1/stranger/queue"
        const val TOPIC_STRANGER_SESSION_PREFIX = "amairsms/v1/stranger/session/"
        const val TOPIC_ADMIN_ROLES_ROOT = "amairsms/v1/admin/roles"
        const val TOPIC_ADMIN_ROLES_PREFIX = "amairsms/v1/admin/roles/"
        const val TOPIC_ADMIN_ROLES_MASTER = "amairsms/v1/admin/roles/roster"
        const val TOPIC_ADMIN_VERIFIED_MASTER = "amairsms/v1/admin/verified"
        const val TOPIC_ADMIN_ROLES_USER_PREFIX = "amairsms/v1/admin/roles/user/"
        const val TOPIC_ADMIN_BANS_ROOT = "amairsms/v1/admin/bans"
        const val TOPIC_ADMIN_BANS_PREFIX = "amairsms/v1/admin/bans/"
        const val TOPIC_ADMIN_REPORTS_ROOT = "amairsms/v1/admin/reports"
        const val TOPIC_ADMIN_REPORTS_PREFIX = "amairsms/v1/admin/reports/"

        // Optional custom self-hosted `relay-server/` HTTP/WSS endpoint URL (e.g., https://your-app.onrender.com)
        private const val CUSTOM_RELAY_HTTP_URL = ""

        private data class BrokerSpec(val host: String, val port: Int, val useTls: Boolean, val path: String)

        // Global multi-ISP WSS cluster with fast 2s failover across telecom firewalls
        private val SHARED_CLUSTER = listOf(
            BrokerSpec("broker.emqx.io", 8084, true, "/mqtt"),
            BrokerSpec("broker.hivemq.com", 8884, true, "/mqtt"),
            BrokerSpec("test.mosquitto.org", 8081, true, "/mqtt")
        )

        private const val CONNECT_TIMEOUT_MS = 2000
        private const val READ_TIMEOUT_MS = 35_000
        private const val DEAD_SOCKET_MS = 30_000L
        private const val KEEP_ALIVE_SEC = 15
        private const val INITIAL_BACKOFF_MS = 300L
        private const val MAX_BACKOFF_MS = 5_000L
        private const val PING_INTERVAL_MS = 10_000L
        private const val PRESENCE_HEARTBEAT_MS = 20_000L
        private const val MAX_FRAME_BYTES = 16 * 1024 * 1024

        private const val WS_OPCODE_CONT = 0x0
        private const val WS_OPCODE_TEXT = 0x1
        private const val WS_OPCODE_BINARY = 0x2
        private const val WS_OPCODE_CLOSE = 0x8
        private const val WS_OPCODE_PING = 0x9
        private const val WS_OPCODE_PONG = 0xA

        private const val TYPE_CONNECT = 1
        private const val TYPE_CONNACK = 2
        private const val TYPE_PUBLISH = 3
        private const val TYPE_PUBACK = 4
        private const val TYPE_SUBSCRIBE = 8
        private const val TYPE_SUBACK = 9
        private const val TYPE_UNSUBSCRIBE = 10
        private const val TYPE_PINGREQ = 12
        private const val TYPE_PINGRESP = 13
    }
}
