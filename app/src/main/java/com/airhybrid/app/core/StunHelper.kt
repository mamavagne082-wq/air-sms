package com.airhybrid.app.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.security.SecureRandom

/**
 * Ultra-lightweight pure-JDK RFC 5389 STUN Binding probe (zero native .so bloat).
 * Works identically on armeabi-v7a (32-bit, Android 7+) and arm64-v8a (64-bit, Android 10–15).
 * Includes multiple public STUN servers + configurable TURN relay hook for Wi-Fi <-> Mobile Data.
 */
object StunHelper {

    val STUN_SERVERS = listOf(
        "stun.l.google.com" to 19302,
        "stun1.l.google.com" to 19302,
        "stun2.l.google.com" to 19302,
        "stun.cloudflare.com" to 3478
    )

    data class IceServerConfig(
        val urls: List<String> = listOf(
            "stun:stun.l.google.com:19302",
            "stun:stun1.l.google.com:19302",
            "stun:stun2.l.google.com:19302",
            "stun:stun.cloudflare.com:3478"
        ),
        val turnUrls: List<String> = listOf(
            "turn:global.relay.metered.ca:3478",
            "turn:global.relay.metered.ca:80",
            "turn:global.relay.metered.ca:80?transport=tcp",
            "turn:global.relay.metered.ca:443",
            "turns:global.relay.metered.ca:443?transport=tcp"
        ),
        val iceTransportsType: String = "ALL",
        val sdpSemantics: String = "UNIFIED_PLAN",
        val turnUrl: String = DEFAULT_TURN_URL,
        val turnUsername: String = DEFAULT_TURN_USERNAME,
        val turnCredential: String = DEFAULT_TURN_CREDENTIAL,
        val iceCandidatePoolSize: Int = 4,
        val continualGathering: Boolean = true
    ) {
        fun hasTurnRelay(): Boolean = true // Built-in TLS OnlineTransport media relay + TURN URLs always available
    }

    data class StunEndpoint(val publicIp: String, val publicPort: Int, val serverUsed: String)

    // Optional TURN relay server credentials for strict symmetric NAT / CGNAT traversal.
    private const val DEFAULT_TURN_URL = ""
    private const val DEFAULT_TURN_USERNAME = ""
    private const val DEFAULT_TURN_CREDENTIAL = ""

    private const val STUN_MAGIC_COOKIE = 0x2112A442

    fun currentIceConfig(): IceServerConfig = IceServerConfig()

    suspend fun discoverReflexiveAddress(timeoutMs: Int = 1800): StunEndpoint? =
        withContext(Dispatchers.IO) {
            for ((host, port) in STUN_SERVERS) {
                val res = probeSingleServer(host, port, timeoutMs)
                if (res != null) return@withContext res
            }
            null
        }

    fun buildBindingRequest(): ByteArray {
        val txId = ByteArray(12).apply { SecureRandom().nextBytes(this) }
        return ByteBuffer.allocate(20).apply {
            putShort(0x0001.toShort())
            putShort(0x0000.toShort())
            putInt(STUN_MAGIC_COOKIE)
            put(txId)
        }.array()
    }

    fun sendBindingProbeOnSocket(socket: DatagramSocket) {
        val req = buildBindingRequest()
        for ((host, port) in STUN_SERVERS.take(2)) {
            runCatching {
                val addr = InetAddress.getByName(host)
                socket.send(DatagramPacket(req, req.size, addr, port))
            }
        }
    }

    fun tryParseStunResponse(data: ByteArray, length: Int, server: String = "stun"): StunEndpoint? =
        parseBindingResponse(data, length, server)

    private fun probeSingleServer(host: String, port: Int, timeoutMs: Int): StunEndpoint? {
        return runCatching {
            val txId = ByteArray(12).apply { SecureRandom().nextBytes(this) }
            val req = ByteBuffer.allocate(20).apply {
                putShort(0x0001.toShort()) // Binding Request
                putShort(0x0000.toShort()) // Message length = 0
                putInt(STUN_MAGIC_COOKIE)
                put(txId)
            }.array()

            DatagramSocket().use { socket ->
                socket.soTimeout = timeoutMs
                val addr = InetAddress.getByName(host)
                socket.send(DatagramPacket(req, req.size, addr, port))

                val buf = ByteArray(512)
                val resp = DatagramPacket(buf, buf.size)
                socket.receive(resp)
                parseBindingResponse(buf, resp.length, "stun:$host:$port")
            }
        }.getOrNull()
    }

    private fun parseBindingResponse(data: ByteArray, length: Int, server: String): StunEndpoint? {
        if (length < 20) return null
        val bb = ByteBuffer.wrap(data, 0, length)
        val msgType = bb.short.toInt() and 0xFFFF
        if (msgType != 0x0101) return null // Binding Success Response
        val msgLen = bb.short.toInt() and 0xFFFF
        val magic = bb.int
        if (magic != STUN_MAGIC_COOKIE) return null
        bb.position(20)

        val end = (20 + msgLen).coerceAtMost(length)
        while (bb.position() + 4 <= end) {
            val attrType = bb.short.toInt() and 0xFFFF
            val attrLen = bb.short.toInt() and 0xFFFF
            if (bb.position() + attrLen > end) break
            val attrStart = bb.position()

            // XOR-MAPPED-ADDRESS (0x0020) IPv4
            if (attrType == 0x0020 && attrLen >= 8) {
                bb.get() // reserved
                val family = bb.get().toInt() and 0xFF
                if (family == 0x01) {
                    val xPort = bb.short.toInt() and 0xFFFF
                    val port = xPort xor (STUN_MAGIC_COOKIE ushr 16)
                    val xAddr = bb.int
                    val addr = xAddr xor STUN_MAGIC_COOKIE
                    val ip = "${(addr ushr 24) and 0xFF}.${(addr ushr 16) and 0xFF}.${(addr ushr 8) and 0xFF}.${addr and 0xFF}"
                    return StunEndpoint(ip, port, server)
                }
            }
            // MAPPED-ADDRESS (0x0001) IPv4 fallback
            if (attrType == 0x0001 && attrLen >= 8) {
                bb.get() // reserved
                val family = bb.get().toInt() and 0xFF
                if (family == 0x01) {
                    val port = bb.short.toInt() and 0xFFFF
                    val b1 = bb.get().toInt() and 0xFF
                    val b2 = bb.get().toInt() and 0xFF
                    val b3 = bb.get().toInt() and 0xFF
                    val b4 = bb.get().toInt() and 0xFF
                    return StunEndpoint("$b1.$b2.$b3.$b4", port, server)
                }
            }
            val padded = (attrLen + 3) and 3.inv()
            bb.position((attrStart + padded).coerceAtMost(end))
        }
        return null
    }
}
