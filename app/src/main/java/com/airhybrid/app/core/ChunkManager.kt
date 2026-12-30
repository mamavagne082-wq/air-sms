package com.airhybrid.app.core

import android.util.Base64
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32

/**
 * Splits compact offline voice notes & images into 24 KB chunks with CRC32 verification
 * and reassembles them safely across intermittent multi-hop mesh links.
 */
object ChunkManager {

    const val CHUNK_SIZE_BYTES = 48 * 1024 // 48 KB so short voice notes fit in 1 MQTT packet

    data class FileChunkMeta(
        val fileId: String,
        val chunkIndex: Int,
        val totalChunks: Int,
        val crc32: Long,
        val fileName: String,
        val mimeType: String,
        val mediaType: PacketType,
        val dataBytes: ByteArray
    )

    private data class AssemblyState(
        val totalChunks: Int,
        val fileName: String,
        val mimeType: String,
        val mediaType: PacketType,
        val chunks: ConcurrentHashMap<Int, ByteArray> = ConcurrentHashMap(),
        val createdAt: Long = System.currentTimeMillis()
    )

    private val incomingAssemblies = ConcurrentHashMap<String, AssemblyState>()

    fun splitIntoChunks(
        fileId: String,
        rawBytes: ByteArray,
        fileName: String,
        mimeType: String,
        mediaType: PacketType
    ): List<String> {
        val total = ((rawBytes.size + CHUNK_SIZE_BYTES - 1) / CHUNK_SIZE_BYTES).coerceAtLeast(1)
        val result = ArrayList<String>(total)
        for (i in 0 until total) {
            val start = i * CHUNK_SIZE_BYTES
            val end = minOf(rawBytes.size, start + CHUNK_SIZE_BYTES)
            val slice = rawBytes.copyOfRange(start, end)
            val crc = CRC32().apply { update(slice) }.value
            val obj = JSONObject().apply {
                put("fileId", fileId)
                put("chunkIndex", i)
                put("totalChunks", total)
                put("crc", crc)
                put("fileName", fileName)
                put("mimeType", mimeType)
                put("mediaType", mediaType.name)
                put("data", Base64.encodeToString(slice, Base64.NO_WRAP))
            }
            result.add(obj.toString())
        }
        return result
    }

    /**
     * Ingests a received chunk JSON string.
     * Returns Pair(completeBytes, meta) once ALL chunks arrive, or null while waiting.
     * If checksum fails, returns null so caller can emit CHUNK_NACK for that chunkIndex.
     */
    fun acceptChunk(json: String): Result {
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return Result.Invalid
        val fileId = obj.optString("fileId").takeIf { it.isNotBlank() } ?: return Result.Invalid
        val idx = obj.optInt("chunkIndex", -1)
        val total = obj.optInt("totalChunks", 0)
        val expectedCrc = obj.optLong("crc", -1L)
        val dataB64 = obj.optString("data")
        if (idx < 0 || total <= 0 || idx >= total || dataB64.isEmpty()) return Result.Invalid

        val slice = runCatching { Base64.decode(dataB64, Base64.NO_WRAP) }.getOrNull()
            ?: return Result.Invalid
        val actualCrc = CRC32().apply { update(slice) }.value
        if (expectedCrc >= 0 && actualCrc != expectedCrc) {
            return Result.ChecksumMismatch(fileId, idx)
        }

        val state = incomingAssemblies.getOrPut(fileId) {
            AssemblyState(
                totalChunks = total,
                fileName = obj.optString("fileName", "file_$fileId"),
                mimeType = obj.optString("mimeType", "application/octet-stream"),
                mediaType = runCatching { PacketType.valueOf(obj.optString("mediaType", "FILE")) }
                    .getOrDefault(PacketType.FILE)
            )
        }
        state.chunks[idx] = slice

        if (state.chunks.size == state.totalChunks) {
            incomingAssemblies.remove(fileId)
            val totalLen = (0 until state.totalChunks).sumOf { state.chunks[it]?.size ?: 0 }
            val assembled = ByteArray(totalLen)
            var offset = 0
            for (i in 0 until state.totalChunks) {
                val part = state.chunks[i] ?: return Result.Missing(fileId, i)
                System.arraycopy(part, 0, assembled, offset, part.size)
                offset += part.size
            }
            return Result.Complete(
                fileId = fileId,
                bytes = assembled,
                fileName = state.fileName,
                mimeType = state.mimeType,
                mediaType = state.mediaType
            )
        }

        // Prune stale assemblies older than 2 hours
        val now = System.currentTimeMillis()
        incomingAssemblies.entries.removeIf { now - it.value.createdAt > 2 * 60 * 60 * 1000L }

        return Result.Partial(fileId, state.chunks.size, state.totalChunks)
    }

    sealed class Result {
        object Invalid : Result()
        data class ChecksumMismatch(val fileId: String, val chunkIndex: Int) : Result()
        data class Missing(val fileId: String, val chunkIndex: Int) : Result()
        data class Partial(val fileId: String, val received: Int, val total: Int) : Result()
        data class Complete(
            val fileId: String,
            val bytes: ByteArray,
            val fileName: String,
            val mimeType: String,
            val mediaType: PacketType
        ) : Result()
    }
}
