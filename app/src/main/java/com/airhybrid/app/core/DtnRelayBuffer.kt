package com.airhybrid.app.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Delay-Tolerant Networking (DTN) / Epidemic Store-and-Forward Relay Buffer.
 *
 * Security & privacy guarantees:
 * - Stored separately from the user's visible chat history (hidden internal file).
 * - Holds ONLY opaque AES-256-GCM encrypted packets (blind relay — never decrypted).
 * - NEVER creates notifications or appears in the relay phone's UI.
 * - Enforces 48-hour expiry, max 200 packets, and 20 MB cap (oldest evicted first).
 * - Deletes packets immediately once an ACK arrives or expiry passes.
 */
class DtnRelayBuffer(context: Context) {

    private val bufferFile = File(context.applicationContext.filesDir, ".dtn_relay_buffer.json")
    private val seenFile = File(context.applicationContext.filesDir, ".dtn_seen_ids.json")

    private val entries = LinkedHashMap<String, RelayRecord>()
    private val seenIds = LinkedHashMap<String, Long>(512, 0.75f, true)

    init {
        loadFromDisk()
    }

    @Synchronized
    fun hasSeen(messageId: String): Boolean {
        val ts = seenIds[messageId] ?: return false
        return System.currentTimeMillis() - ts < SEEN_EXPIRY_MS
    }

    @Synchronized
    fun markSeen(messageId: String): Boolean {
        val now = System.currentTimeMillis()
        val prev = seenIds[messageId]
        if (prev != null && now - prev < SEEN_EXPIRY_MS) return false
        seenIds[messageId] = now
        while (seenIds.size > MAX_SEEN_IDS) {
            val firstKey = seenIds.entries.iterator().next().key
            seenIds.remove(firstKey)
        }
        persistSeenAsync()
        return true
    }

    @Synchronized
    fun put(packet: HybridPacket) {
        if (packet.encryptedPayload.length > MAX_SINGLE_PACKET_CHARS) return
        pruneExpiredLocked()
        if (!entries.containsKey(packet.messageId)) {
            entries[packet.messageId] = RelayRecord(
                packet = packet,
                storedAt = System.currentTimeMillis()
            )
            enforceCapsLocked()
            persistBuffer()
        }
    }

    @Synchronized
    fun removeById(messageId: String) {
        if (entries.remove(messageId) != null) {
            persistBuffer()
        }
    }

    @Synchronized
    fun getAllPackets(): List<HybridPacket> {
        pruneExpiredLocked()
        // Priority order: ACK / HAVE_IDS -> TEXT (SMS) -> VOICE / CHUNK -> other
        return entries.values
            .sortedBy { packetPriority(it.packet.type) }
            .map { it.packet }
    }

    @Synchronized
    fun getAllIds(): List<String> {
        pruneExpiredLocked()
        return entries.keys.toList()
    }

    @Synchronized
    fun getMissingPackets(peerHaveIds: Set<String>): List<HybridPacket> {
        pruneExpiredLocked()
        return entries.values
            .filter { !peerHaveIds.contains(it.packet.messageId) && it.packet.ttl > 0 }
            .sortedBy { packetPriority(it.packet.type) }
            .map { it.packet }
    }

    @Synchronized
    fun pruneExpired() {
        val changed = pruneExpiredLocked()
        if (changed) persistBuffer()
    }

    private fun packetPriority(type: PacketType): Int = when (type) {
        PacketType.ACK, PacketType.HAVE_IDS, PacketType.CHUNK_NACK -> 0
        PacketType.TEXT, PacketType.MESSAGE_EDIT, PacketType.MESSAGE_DELETE -> 1
        PacketType.CALL_SIGNAL -> 2
        PacketType.VOICE, PacketType.FILE_CHUNK -> 3
        else -> 4
    }

    private fun pruneExpiredLocked(): Boolean {
        val now = System.currentTimeMillis()
        var removed = false
        val iter = entries.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            if (now - e.value.storedAt > BUFFER_EXPIRY_MS) {
                iter.remove()
                removed = true
            }
        }
        return removed
    }

    private fun enforceCapsLocked() {
        while (entries.size > MAX_PACKETS) {
            val firstKey = entries.entries.iterator().next().key
            entries.remove(firstKey)
        }
        var totalChars = entries.values.sumOf { it.packet.encryptedPayload.length }
        while (totalChars > MAX_TOTAL_CHARS && entries.isNotEmpty()) {
            val first = entries.entries.iterator().next()
            totalChars -= first.value.packet.encryptedPayload.length
            entries.remove(first.key)
        }
    }

    private fun loadFromDisk() {
        runCatching {
            if (bufferFile.exists()) {
                val arr = JSONArray(bufferFile.readText(Charsets.UTF_8))
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val pkt = HybridPacket.fromJson(o.getString("pkt")) ?: continue
                    val at = o.optLong("at", System.currentTimeMillis())
                    entries[pkt.messageId] = RelayRecord(pkt, at)
                }
                pruneExpiredLocked()
                enforceCapsLocked()
            }
        }
        runCatching {
            if (seenFile.exists()) {
                val arr = JSONArray(seenFile.readText(Charsets.UTF_8))
                val now = System.currentTimeMillis()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.optString("id")
                    val ts = o.optLong("ts", 0L)
                    if (id.isNotEmpty() && now - ts < SEEN_EXPIRY_MS) {
                        seenIds[id] = ts
                    }
                }
            }
        }
    }

    private fun persistBuffer() {
        runCatching {
            val arr = JSONArray()
            entries.values.forEach { rec ->
                arr.put(JSONObject().apply {
                    put("pkt", rec.packet.toJson())
                    put("at", rec.storedAt)
                })
            }
            bufferFile.writeText(arr.toString(), Charsets.UTF_8)
        }
    }

    private var seenWriteCounter = 0

    private fun persistSeenAsync() {
        seenWriteCounter++
        if (seenWriteCounter % 5 != 0) return // Batch writes to save flash I/O
        runCatching {
            val arr = JSONArray()
            seenIds.entries.forEach { (id, ts) ->
                arr.put(JSONObject().apply {
                    put("id", id)
                    put("ts", ts)
                })
            }
            seenFile.writeText(arr.toString(), Charsets.UTF_8)
        }
    }

    private data class RelayRecord(
        val packet: HybridPacket,
        val storedAt: Long
    )

    companion object {
        const val BUFFER_EXPIRY_MS = 48L * 60L * 60L * 1000L // 48 hours
        const val SEEN_EXPIRY_MS = 48L * 60L * 60L * 1000L
        const val MAX_PACKETS = 200
        const val MAX_SEEN_IDS = 5000
        private const val MAX_SINGLE_PACKET_CHARS = 512 * 1024 // Avoid flooding relays with huge blobs
        private const val MAX_TOTAL_CHARS = 20 * 1024 * 1024 // ~20 MB cap
    }
}
