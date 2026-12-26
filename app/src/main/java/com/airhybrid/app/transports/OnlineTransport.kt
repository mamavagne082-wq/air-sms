package com.airhybrid.app.transports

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
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocketFactory

/**
 * Lightweight Online Transport using pure-JDK WebSocket (RFC 6455) with HTTP signaling fallback.
 * Zero external networking libraries required (keeps release APK tiny).
 */
class OnlineTransport(
    private val localDeviceId: String,
    private val wsEndpoint: String = DEFAULT_WS_ENDPOINT,
    private val httpEndpoint: String = DEFAULT_HTTP_ENDPOINT,
    private val onPacketReceived: (HybridPacket) -> Unit
) {

    private val running = AtomicBoolean(false)
    private val wsConnected = AtomicBoolean(false)

    @Volatile
    private var wsSocket: Socket? = null
    @Volatile
    private var wsOutput: BufferedOutputStream? = null
    private val wsWriteLock = Any()

    private var connectionJob: Job? = null
    private var pingJob: Job? = null
    private var scopeRef: CoroutineScope? = null

    fun start(scope: CoroutineScope) {
        scopeRef = scope
        if (!running.compareAndSet(false, true)) return
        connectionJob = scope.launch(Dispatchers.IO) {
            var backoffMs = INITIAL_BACKOFF_MS
            while (isActive && running.get()) {
                try {
                    connectWebSocketAndRead()
                    backoffMs = INITIAL_BACKOFF_MS
                } catch (_: Exception) {
                    closeSocket()
                }
                if (!running.get()) break
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
            }
        }
        pingJob = scope.launch(Dispatchers.IO) {
            while (isActive && running.get()) {
                delay(PING_INTERVAL_MS)
                if (wsConnected.get()) {
                    sendControlFrame(OPCODE_PING, ByteArray(0))
                }
            }
        }
    }

    fun triggerReconnect() {
        if (!running.get() || wsConnected.get()) return
        val scope = scopeRef ?: return
        if (connectionJob?.isActive == true) {
            connectionJob?.cancel()
        }
        connectionJob = scope.launch(Dispatchers.IO) {
            runCatching { connectWebSocketAndRead() }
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

    fun isConnected(): Boolean = wsConnected.get()

    suspend fun send(packet: HybridPacket): Boolean = withContext(Dispatchers.IO) {
        val json = packet.toJson()
        if (wsConnected.get() && sendWebSocketText(json)) {
            return@withContext true
        }
        sendHttpFallback(json)
    }

    fun sendViaWebSocketOnly(packet: HybridPacket): Boolean {
        if (!wsConnected.get()) return false
        return sendWebSocketText(packet.toJson())
    }

    suspend fun sendHttpFallbackOnly(packet: HybridPacket): Boolean = withContext(Dispatchers.IO) {
        sendHttpFallback(packet.toJson())
    }

    private fun connectWebSocketAndRead() {
        val uri = URI(wsEndpoint)
        val useTls = uri.scheme.equals("wss", ignoreCase = true)
        val host = uri.host ?: return
        val port = when {
            uri.port > 0 -> uri.port
            useTls -> 443
            else -> 80
        }
        val path = buildString {
            append(uri.rawPath?.ifEmpty { "/" } ?: "/")
            if (!uri.rawQuery.isNullOrEmpty()) append("?${uri.rawQuery}")
            append(if (contains("?")) "&" else "?")
            append("peerId=").append(localDeviceId)
        }

        val socket = if (useTls) {
            SSLSocketFactory.getDefault().createSocket()
        } else {
            Socket()
        }
        socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        socket.soTimeout = READ_TIMEOUT_MS

        val out = BufferedOutputStream(socket.getOutputStream())
        val input = DataInputStream(BufferedInputStream(socket.getInputStream()))

        // RFC 6455 Upgrade Handshake
        val wsKey = CryptoManager.encodeBase64(CryptoManager.randomBytes(16))
        val handshake = buildString {
            append("GET ").append(path).append(" HTTP/1.1\r\n")
            append("Host: ").append(host).append(":").append(port).append("\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n")
            append("Sec-WebSocket-Version: 13\r\n")
            append("X-AirHybrid-Peer: ").append(localDeviceId).append("\r\n\r\n")
        }
        out.write(handshake.toByteArray(Charsets.UTF_8))
        out.flush()

        val statusLine = readHttpLine(input) ?: throw IllegalStateException("Empty WS handshake")
        if (!statusLine.contains("101")) {
            throw IllegalStateException("WS upgrade rejected: $statusLine")
        }
        // Drain response headers
        while (true) {
            val line = readHttpLine(input) ?: break
            if (line.isEmpty()) break
        }

        wsSocket = socket
        wsOutput = out
        wsConnected.set(true)

        // Read frames until socket closes
        while (running.get() && !socket.isClosed) {
            val frame = readWebSocketFrame(input) ?: break
            when (frame.opcode) {
                OPCODE_TEXT -> {
                    val text = String(frame.payload, Charsets.UTF_8)
                    HybridPacket.fromJson(text)?.let(onPacketReceived)
                }
                OPCODE_PING -> sendControlFrame(OPCODE_PONG, frame.payload)
                OPCODE_CLOSE -> break
            }
        }
        closeSocket()
    }

    private fun sendWebSocketText(text: String): Boolean {
        val out = wsOutput ?: return false
        val payload = text.toByteArray(Charsets.UTF_8)
        return try {
            synchronized(wsWriteLock) {
                writeMaskedFrame(out, OPCODE_TEXT, payload)
                out.flush()
            }
            true
        } catch (_: Exception) {
            closeSocket()
            false
        }
    }

    private fun sendControlFrame(opcode: Int, payload: ByteArray) {
        val out = wsOutput ?: return
        try {
            synchronized(wsWriteLock) {
                writeMaskedFrame(out, opcode, payload)
                out.flush()
            }
        } catch (_: Exception) {
            closeSocket()
        }
    }

    private fun writeMaskedFrame(out: BufferedOutputStream, opcode: Int, payload: ByteArray) {
        val mask = CryptoManager.randomBytes(4)
        out.write(0x80 or (opcode and 0x0F))
        val len = payload.size
        when {
            len <= 125 -> out.write(0x80 or len)
            len <= 65535 -> {
                out.write(0x80 or 126)
                out.write((len shr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x80 or 127)
                val buf = ByteBuffer.allocate(8).putLong(len.toLong()).array()
                out.write(buf)
            }
        }
        out.write(mask)
        val masked = ByteArray(len)
        for (i in 0 until len) {
            masked[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
        }
        out.write(masked)
    }

    private fun readWebSocketFrame(input: DataInputStream): WsFrame? {
        val b0 = input.read()
        if (b0 == -1) return null
        val b1 = input.read()
        if (b1 == -1) return null

        val opcode = b0 and 0x0F
        val isMasked = (b1 and 0x80) != 0
        var length = (b1 and 0x7F).toLong()
        when (length) {
            126L -> length = input.readUnsignedShort().toLong()
            127L -> length = input.readLong()
        }
        if (length < 0 || length > MAX_FRAME_BYTES) return null

        val maskKey = if (isMasked) {
            ByteArray(4).also { input.readFully(it) }
        } else {
            null
        }
        val payload = ByteArray(length.toInt())
        input.readFully(payload)
        if (maskKey != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
            }
        }
        return WsFrame(opcode, payload)
    }

    private fun readHttpLine(input: DataInputStream): String? {
        val baos = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val c = input.read()
            if (c == -1) {
                return if (baos.size() == 0) null else String(baos.toByteArray(), Charsets.UTF_8)
            }
            if (c == '\n'.code) {
                val bytes = baos.toByteArray()
                val end = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, end, Charsets.UTF_8)
            }
            baos.write(c)
            prev = c
        }
    }

    private fun sendHttpFallback(jsonPayload: String): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("$httpEndpoint/relay")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = HTTP_TIMEOUT_MS
                readTimeout = HTTP_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("X-AirHybrid-Peer", localDeviceId)
            }
            val bytes = jsonPayload.toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            code in 200..299
        } catch (_: Exception) {
            false
        } finally {
            conn?.disconnect()
        }
    }

    private fun closeSocket() {
        wsConnected.set(false)
        wsOutput = null
        try {
            wsSocket?.close()
        } catch (_: Exception) {
        }
        wsSocket = null
    }

    private data class WsFrame(val opcode: Int, val payload: ByteArray)

    companion object {
        // Lightweight relay signaling endpoint; seamlessly falls back to LAN/Mesh when unreachable.
        private const val DEFAULT_WS_ENDPOINT = "wss://relay.airhybrid.local/ws"
        private const val DEFAULT_HTTP_ENDPOINT = "https://relay.airhybrid.local/api"
        private const val CONNECT_TIMEOUT_MS = 2500
        private const val READ_TIMEOUT_MS = 45000
        private const val HTTP_TIMEOUT_MS = 1800
        private const val INITIAL_BACKOFF_MS = 1000L
        private const val MAX_BACKOFF_MS = 30000L
        private const val PING_INTERVAL_MS = 20000L
        private const val MAX_FRAME_BYTES = 16 * 1024 * 1024L // 16 MB
        private const val OPCODE_TEXT = 0x1
        private const val OPCODE_CLOSE = 0x8
        private const val OPCODE_PING = 0x9
        private const val OPCODE_PONG = 0xA
    }
}
