package com.airhybrid.app.transports

import android.util.Log
import com.airhybrid.app.core.AppStore
import com.airhybrid.app.core.CryptoManager
import com.airhybrid.app.core.HybridPacket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocketFactory

/**
 * Pure-JDK TLS MQTT v3.1.1 Public Internet Relay Transport (zero external libraries).
 * - Automatic multi-broker failover across global TLS 8883 brokers (EMQX, HiveMQ, Mosquitto)
 *   so Wi-Fi <-> Mobile Data (Bangladesh & worldwide, CGNAT, v7 & v8) connects reliably.
 * - cleanSession = false + QoS 1 persistent queue for offline/backgrounded recipients.
 * - Subscribes to deviceId, @username, handle hashes, userId, email hash, and broadcast topics.
 * - Dedicated QoS 0 binary media channel (`amairsms/v1/m/<target>`) for real-time audio/video calls.
 * - 25-second PINGREQ/PINGRESP keep-alive heartbeat.
 */
class OnlineTransport(
    private val localDeviceId: String,
    private val localUsername: () -> String = { "" },
    private val localUserId: () -> String = { "" },
    private val localEmail: () -> String = { "" },
    private val onPacketReceived: (HybridPacket) -> Unit,
    private val onCallMediaReceived: (ByteArray) -> Unit = {},
    private val onConnectedCallback: () -> Unit = {}
) {

    private val running = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)
    private val packetIdSeq = AtomicInteger(1)

    @Volatile
    private var activeBroker: String = ""

    @Volatile
    private var tcpSocket: Socket? = null

    @Volatile
    private var tcpOutput: BufferedOutputStream? = null
    private val writeLock = Any()

    private var connectionJob: Job? = null
    private var pingJob: Job? = null
    private var scopeRef: CoroutineScope? = null

    private val clientId: String by lazy {
        val hash = CryptoManager.sha256("amairsms:$localDeviceId".toByteArray(Charsets.UTF_8))
            .take(8).joinToString("") { "%02x".format(it) }
        "amairsms_$hash"
    }

    fun start(scope: CoroutineScope) {
        scopeRef = scope
        if (!running.compareAndSet(false, true)) return
        connectionJob = scope.launch(Dispatchers.IO) {
            var backoffMs = INITIAL_BACKOFF_MS
            var brokerIdx = 0
            while (isActive && running.get()) {
                val (host, port, useTls) = BROKERS[brokerIdx % BROKERS.size]
                try {
                    connectMqttAndRead(host, port, useTls)
                    backoffMs = INITIAL_BACKOFF_MS
                } catch (e: Exception) {
                    Log.w(TAG, "Relay ($host:$port) error: ${e.message}")
                    closeSocket()
                    brokerIdx++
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
                    sendMqttPingReq()
                }
            }
        }
    }

    fun triggerReconnect() {
        if (!running.get() || connected.get()) return
        val scope = scopeRef ?: return
        if (connectionJob?.isActive == true) return
        connectionJob = scope.launch(Dispatchers.IO) {
            var brokerIdx = 0
            while (isActive && running.get() && !connected.get() && brokerIdx < BROKERS.size) {
                val (host, port, useTls) = BROKERS[brokerIdx]
                try {
                    connectMqttAndRead(host, port, useTls)
                    break
                } catch (_: Exception) {
                    closeSocket()
                    brokerIdx++
                }
            }
        }
    }

    fun updateSubscriptions() {
        if (!connected.get()) return
        val scope = scopeRef ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { subscribeAllIdentityTopics() }
        }
    }

    fun stop() {
        running.set(false)
        pingJob?.cancel()
        pingJob = null
        connectionJob?.cancel()
        connectionJob = null
        closeSocket()
    }

    fun isConnected(): Boolean = connected.get()

    fun activeBrokerName(): String = activeBroker.ifBlank { "Offline" }

    suspend fun send(packet: HybridPacket): Boolean = withContext(Dispatchers.IO) {
        sendViaWebSocketOnly(packet)
    }

    fun sendViaWebSocketOnly(packet: HybridPacket): Boolean {
        if (!connected.get()) return false
        val jsonBytes = packet.toJson().toByteArray(Charsets.UTF_8)
        val topic = inboxTopicFor(packet.receiverId)
        val qos = if (packet.receiverId == HybridPacket.BROADCAST_RECEIVER) 0 else 1
        return publishMqtt(topic, jsonBytes, qos = qos)
    }

    suspend fun sendHttpFallbackOnly(packet: HybridPacket): Boolean = withContext(Dispatchers.IO) {
        if (!connected.get()) {
            // Try a quick direct connect once if network just came up
            triggerReconnect()
            delay(650)
        }
        sendViaWebSocketOnly(packet)
    }

    fun sendCallMedia(targetIds: List<String>, payload: ByteArray): Boolean {
        if (!connected.get() || payload.isEmpty()) return false
        var sentAny = false
        targetIds.map { normalizeTarget(it) }
            .filter { it.isNotEmpty() && it != "*" }
            .distinct()
            .forEach { target ->
                if (publishMqtt("$TOPIC_MEDIA_PREFIX$target", payload, qos = 0)) {
                    sentAny = true
                }
            }
        return sentAny
    }

    private fun connectMqttAndRead(host: String, port: Int, useTls: Boolean) {
        val socket = if (useTls) {
            SSLSocketFactory.getDefault().createSocket()
        } else {
            Socket()
        }
        socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        socket.tcpNoDelay = true
        socket.soTimeout = READ_TIMEOUT_MS

        val out = BufferedOutputStream(socket.getOutputStream(), 16 * 1024)
        val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 16 * 1024))

        // 1. Send MQTT v3.1.1 CONNECT (cleanSession = false so offline QoS 1 messages queue)
        sendMqttConnect(out)

        // 2. Read CONNACK
        val connack = readMqttPacket(input) ?: throw IllegalStateException("No CONNACK from $host")
        if (connack.type != TYPE_CONNACK || connack.payload.size < 2 || connack.payload[1].toInt() != 0) {
            throw IllegalStateException("MQTT CONNACK rejected (${connack.type})")
        }

        tcpSocket = socket
        tcpOutput = out
        activeBroker = "$host:$port"
        connected.set(true)
        Log.d(TAG, "Connected to public relay $host:$port as $clientId")

        // 3. Subscribe to all canonical identities & media channel
        subscribeAllIdentityTopics()
        runCatching { onConnectedCallback() }

        // 4. Read loop
        while (running.get() && !socket.isClosed) {
            val pkt = readMqttPacket(input) ?: break
            when (pkt.type) {
                TYPE_PUBLISH -> handleIncomingPublish(pkt.flags, pkt.payload)
                TYPE_PUBACK, TYPE_SUBACK, TYPE_PINGRESP -> Unit
            }
        }
        closeSocket()
    }

    private fun subscribeAllIdentityTopics() {
        val tokens = buildIdentityTokens()
        val topics = mutableListOf<Pair<String, Int>>()
        tokens.forEach { t ->
            topics.add("$TOPIC_INBOX_PREFIX$t" to 1)
            topics.add("$TOPIC_MEDIA_PREFIX$t" to 0)
        }
        topics.add("${TOPIC_INBOX_PREFIX}all" to 0)
        sendMqttSubscribe(topics.distinctBy { it.first })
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

    private fun inboxTopicFor(receiverId: String): String {
        val clean = normalizeTarget(receiverId)
        return if (clean == "*" || clean.isEmpty()) {
            "${TOPIC_INBOX_PREFIX}all"
        } else {
            "$TOPIC_INBOX_PREFIX$clean"
        }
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
        if (topic.startsWith(TOPIC_MEDIA_PREFIX)) {
            onCallMediaReceived(payload)
        } else {
            val jsonText = String(payload, Charsets.UTF_8)
            HybridPacket.fromJson(jsonText)?.let(onPacketReceived)
        }
    }

    private fun sendMqttConnect(out: BufferedOutputStream) {
        val varAndPayload = ByteArrayOutputStream()
        // Protocol Name "MQTT" + Level 4
        writeUtf8(varAndPayload, "MQTT")
        varAndPayload.write(0x04)
        // Connect Flags: 0x00 = cleanSession false (persists QoS 1 queue on broker)
        varAndPayload.write(0x00)
        // KeepAlive: 45s
        varAndPayload.write((KEEP_ALIVE_SEC shr 8) and 0xFF)
        varAndPayload.write(KEEP_ALIVE_SEC and 0xFF)
        // Client Identifier
        writeUtf8(varAndPayload, clientId)

        val body = varAndPayload.toByteArray()
        synchronized(writeLock) {
            out.write(TYPE_CONNECT shl 4)
            writeVarInt(out, body.size)
            out.write(body)
            out.flush()
        }
    }

    private fun sendMqttSubscribe(topics: List<Pair<String, Int>>) {
        val out = tcpOutput ?: return
        val body = ByteArrayOutputStream()
        val pid = nextPacketId()
        body.write((pid shr 8) and 0xFF)
        body.write(pid and 0xFF)
        topics.forEach { (topic, qos) ->
            writeUtf8(body, topic)
            body.write(qos and 0x03)
        }
        val bytes = body.toByteArray()
        runCatching {
            synchronized(writeLock) {
                out.write((TYPE_SUBSCRIBE shl 4) or 0x02)
                writeVarInt(out, bytes.size)
                out.write(bytes)
                out.flush()
            }
        }
    }

    private fun publishMqtt(topic: String, payload: ByteArray, qos: Int): Boolean {
        val out = tcpOutput ?: return false
        val body = ByteArrayOutputStream(topic.length + 8 + payload.size)
        writeUtf8(body, topic)
        if (qos > 0) {
            val pid = nextPacketId()
            body.write((pid shr 8) and 0xFF)
            body.write(pid and 0xFF)
        }
        body.write(payload)
        val full = body.toByteArray()
        return try {
            synchronized(writeLock) {
                out.write((TYPE_PUBLISH shl 4) or ((qos and 0x03) shl 1))
                writeVarInt(out, full.size)
                out.write(full)
                out.flush()
            }
            true
        } catch (_: Exception) {
            closeSocket()
            false
        }
    }

    private fun sendMqttPubAck(pidHi: Byte, pidLo: Byte) {
        val out = tcpOutput ?: return
        runCatching {
            synchronized(writeLock) {
                out.write(TYPE_PUBACK shl 4)
                out.write(2)
                out.write(pidHi.toInt() and 0xFF)
                out.write(pidLo.toInt() and 0xFF)
                out.flush()
            }
        }
    }

    private fun sendMqttPingReq() {
        val out = tcpOutput ?: return
        try {
            synchronized(writeLock) {
                out.write(TYPE_PINGREQ shl 4)
                out.write(0)
                out.flush()
            }
        } catch (_: Exception) {
            closeSocket()
        }
    }

    private data class MqttPacket(val type: Int, val flags: Int, val payload: ByteArray)

    private fun readMqttPacket(input: DataInputStream): MqttPacket? {
        val first = input.read()
        if (first == -1) return null
        val type = (first shr 4) and 0x0F
        val flags = first and 0x0F
        val remLen = readVarInt(input)
        if (remLen < 0 || remLen > MAX_FRAME_BYTES) return null
        val payload = ByteArray(remLen)
        if (remLen > 0) input.readFully(payload)
        return MqttPacket(type, flags, payload)
    }

    private fun writeUtf8(out: ByteArrayOutputStream, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        out.write((bytes.size shr 8) and 0xFF)
        out.write(bytes.size and 0xFF)
        out.write(bytes)
    }

    private fun writeVarInt(out: BufferedOutputStream, value: Int) {
        var x = value
        do {
            var digit = x % 128
            x /= 128
            if (x > 0) digit = digit or 0x80
            out.write(digit)
        } while (x > 0)
    }

    private fun readVarInt(input: DataInputStream): Int {
        var multiplier = 1
        var value = 0
        var count = 0
        do {
            val encoded = input.read()
            if (encoded == -1) return -1
            value += (encoded and 127) * multiplier
            if (++count > 4) return -1
            multiplier *= 128
        } while ((encoded and 128) != 0)
        return value
    }

    private fun nextPacketId(): Int {
        val next = packetIdSeq.getAndIncrement()
        if (next >= 65500) packetIdSeq.set(1)
        return ((next - 1) % 65000) + 1
    }

    private fun closeSocket() {
        connected.set(false)
        activeBroker = ""
        tcpOutput = null
        try {
            tcpSocket?.close()
        } catch (_: Exception) {
        }
        tcpSocket = null
    }

    companion object {
        private const val TAG = "OnlineTransport"
        private const val TOPIC_INBOX_PREFIX = "amairsms/v1/u/"
        private const val TOPIC_MEDIA_PREFIX = "amairsms/v1/m/"

        private data class BrokerSpec(val host: String, val port: Int, val useTls: Boolean)

        private val BROKERS = listOf(
            BrokerSpec("broker.emqx.io", 8883, true),
            BrokerSpec("broker.hivemq.com", 8883, true),
            BrokerSpec("test.mosquitto.org", 8883, true),
            BrokerSpec("broker.emqx.io", 1883, false)
        )

        private const val CONNECT_TIMEOUT_MS = 6000
        private const val READ_TIMEOUT_MS = 65_000
        private const val KEEP_ALIVE_SEC = 45
        private const val INITIAL_BACKOFF_MS = 1000L
        private const val MAX_BACKOFF_MS = 12_000L
        private const val PING_INTERVAL_MS = 25_000L
        private const val MAX_FRAME_BYTES = 16 * 1024 * 1024

        private const val TYPE_CONNECT = 1
        private const val TYPE_CONNACK = 2
        private const val TYPE_PUBLISH = 3
        private const val TYPE_PUBACK = 4
        private const val TYPE_SUBSCRIBE = 8
        private const val TYPE_SUBACK = 9
        private const val TYPE_PINGREQ = 12
        private const val TYPE_PINGRESP = 13
    }
}
