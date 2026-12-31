package com.airhybrid.app.media

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Process
import android.view.Surface
import com.airhybrid.app.core.StunHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.sin
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight native Android media engine — ZERO heavy WebRTC .so blobs.
 * - Voice notes: MediaRecorder (AAC/M4A 32 kbps) + MediaPlayer with live progress
 * - VoIP Audio calls:
 *   • AudioFocus AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE + MODE_IN_COMMUNICATION
 *   • AudioRecord fallback chain (VOICE_COMMUNICATION -> MIC) + Hardware AEC / NS / AGC
 *   • Bounded 8-frame Jitter Buffer + high-priority Playout thread (never accumulates multi-second delay)
 *   • Direct P2P UDP Hole-Punch via bound STUN socket + G.711 u-law 60ms Relay fallback
 */
class MediaEngine(private val context: Context) {

    // --- Voice Note Recording & Playback ---
    private var voiceRecorder: MediaRecorder? = null
    private var currentVoiceFile: File? = null
    private var voiceStartMs: Long = 0L
    private var mediaPlayer: MediaPlayer? = null
    private var playingPath: String? = null
    private val durationCache = ConcurrentHashMap<String, Int>()

    fun startVoiceNote(outputFile: File): Boolean {
        stopVoiceNote()
        return try {
            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            recorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioChannels(1)
                setAudioEncodingBitRate(32_000)
                setAudioSamplingRate(16_000)
                setOutputFile(outputFile.absolutePath)
                prepare()
                start()
            }
            voiceRecorder = recorder
            currentVoiceFile = outputFile
            voiceStartMs = System.currentTimeMillis()
            true
        } catch (_: Exception) {
            runCatching { outputFile.delete() }
            voiceRecorder = null
            currentVoiceFile = null
            false
        }
    }

    fun stopVoiceNote(): Pair<File, Long>? {
        val file = currentVoiceFile
        val durationMs = (System.currentTimeMillis() - voiceStartMs).coerceAtLeast(0L)
        voiceRecorder?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        voiceRecorder = null
        currentVoiceFile = null
        return if (file != null && file.exists() && file.length() > 0 && durationMs >= 350L) {
            durationCache[file.absolutePath] = durationMs.toInt()
            file to durationMs
        } else {
            runCatching { file?.delete() }
            null
        }
    }

    fun cancelVoiceNote() {
        val file = currentVoiceFile
        voiceRecorder?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        voiceRecorder = null
        currentVoiceFile = null
        runCatching { file?.delete() }
    }

    private var currentPlaybackSpeed: Float = 1.0f

    fun cyclePlaybackSpeed(): Float {
        currentPlaybackSpeed = when (currentPlaybackSpeed) {
            1.0f -> 1.5f
            1.5f -> 2.0f
            else -> 1.0f
        }
        applyPlaybackSpeed(currentPlaybackSpeed)
        return currentPlaybackSpeed
    }

    private fun applyPlaybackSpeed(speed: Float) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching {
                val player = mediaPlayer ?: return
                val params = player.playbackParams
                params.speed = speed
                player.playbackParams = params
            }
        }
    }

    fun togglePlayVoiceNote(filePath: String, onCompleted: () -> Unit): Boolean {
        if (playingPath == filePath && mediaPlayer?.isPlaying == true) {
            stopPlayback()
            return false
        }
        stopPlayback()
        return try {
            val player = MediaPlayer().apply {
                setDataSource(filePath)
                prepare()
                if (duration > 0) durationCache[filePath] = duration
                setOnCompletionListener {
                    stopPlayback()
                    onCompleted()
                }
                start()
            }
            mediaPlayer = player
            playingPath = filePath
            applyPlaybackSpeed(currentPlaybackSpeed)
            true
        } catch (_: Exception) {
            stopPlayback()
            false
        }
    }

    fun isPlaying(): Boolean = runCatching { mediaPlayer?.isPlaying == true }.getOrDefault(false)

    fun getPlaybackPositionMs(): Int = runCatching { mediaPlayer?.currentPosition ?: 0 }.getOrDefault(0)

    fun getPlaybackDurationMs(): Int = runCatching { mediaPlayer?.duration ?: 0 }.getOrDefault(0)

    fun getVoiceDurationMs(filePath: String): Int {
        if (filePath.isBlank()) return 0
        durationCache[filePath]?.let { return it }
        val file = File(filePath)
        if (!file.exists() || file.length() <= 0L) return 0
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(filePath)
            val dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toIntOrNull() ?: 0
            if (dur > 0) durationCache[filePath] = dur
            dur
        } catch (_: Exception) {
            0
        } finally {
            runCatching { mmr.release() }
        }
    }

    fun stopPlayback() {
        mediaPlayer?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        mediaPlayer = null
        playingPath = null
    }

    // --- Crystal-Clear VoIP Audio Call Engine (AudioFocus + AEC/NS + Jitter Buffer + P2P STUN Punch) ---
    private val ringbackActive = AtomicBoolean(false)
    private var ringbackJob: Job? = null
    @Volatile
    private var ringbackTrack: AudioTrack? = null

    private val callActive = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private var initJob: Job? = null
    private var sendJob: Job? = null
    private var recvJob: Job? = null
    private var playoutJob: Job? = null
    private var audioSocket: DatagramSocket? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var autoGainControl: AutomaticGainControl? = null
    private var focusRequest: AudioFocusRequest? = null
    private val jitterQueue = ArrayBlockingQueue<ByteArray>(4)

    @Volatile
    var isCellularMode: Boolean = false

    @Volatile
    private var p2pPunchTarget: InetSocketAddress? = null
    @Volatile
    private var p2pVerifiedEndpoint: InetSocketAddress? = null
    @Volatile
    private var p2pLastRecvAtMs: Long = 0L
    private val lastUdpRttMs = AtomicLong(-1L)

    fun updateP2pRemoteAddress(ip: String, port: Int) {
        if (ip.isBlank() || port !in 1..65535) return
        val addr = InetSocketAddress(ip, port)
        p2pPunchTarget = addr
        val sock = audioSocket ?: return
        runCatching {
            val punch = PUNCH_MAGIC
            repeat(3) { sock.send(DatagramPacket(punch, punch.size, addr)) }
            sendUdpPingLocked(sock, addr)
        }
    }

    fun isUsingDirectP2p(): Boolean =
        p2pVerifiedEndpoint != null && (System.currentTimeMillis() - p2pLastRecvAtMs < 5_000L)

    fun getAudioPathStats(isCellular: Boolean, isLan: Boolean): String {
        val path = when {
            isLan -> "LAN"
            isUsingDirectP2p() -> "P2P(srflx)"
            else -> "TLS-Relay"
        }
        val rtt = lastUdpRttMs.get()
        val rttStr = if (rtt >= 0L) "${rtt}ms" else "n/a"
        val net = if (isCellular) "CELLULAR" else "WIFI"
        return "path=$path net=$net rtt=$rttStr"
    }

    private fun sendUdpPingLocked(sock: DatagramSocket, target: InetSocketAddress) {
        val now = System.currentTimeMillis()
        val ping = ByteArray(9)
        ping[0] = 0x05.toByte()
        for (i in 0 until 8) {
            ping[1 + i] = ((now ushr (56 - i * 8)) and 0xFFL).toByte()
        }
        runCatching { sock.send(DatagramPacket(ping, ping.size, target)) }
    }

    /** Triggers a fresh STUN binding probe on the active UDP socket after a Wi-Fi <-> Mobile Data switch. */
    fun triggerNetworkReprobe() {
        if (!callActive.get()) return
        p2pVerifiedEndpoint = null
        val sock = audioSocket ?: return
        val probeScope = initJob
        Thread {
            runCatching { StunHelper.sendBindingProbeOnSocket(sock) }
            p2pPunchTarget?.let { target ->
                runCatching {
                    repeat(3) { sock.send(DatagramPacket(PUNCH_MAGIC, PUNCH_MAGIC.size, target)) }
                }
            }
        }.start()
    }

    @SuppressLint("MissingPermission")
    private fun createBestAudioRecord(minBuf: Int): AudioRecord? {
        val sources = listOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.MIC
        )
        for (src in sources) {
            val rec = runCatching {
                AudioRecord(
                    src,
                    AUDIO_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf
                )
            }.getOrNull()
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                return rec
            }
            runCatching { rec?.release() }
        }
        return null
    }

    private fun createBestAudioTrack(bufBytes: Int): AudioTrack? {
        val modes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            listOf(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY, AudioTrack.PERFORMANCE_MODE_NONE)
        } else {
            listOf(0)
        }
        for (perf in modes) {
            val track = runCatching {
                val b = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(AUDIO_SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    b.setPerformanceMode(perf)
                }
                b.build()
            }.getOrNull()
            if (track != null && track.state == AudioTrack.STATE_INITIALIZED) {
                return track
            }
            runCatching { track?.release() }
        }
        return null
    }

    private fun requestVoiceFocus(am: AudioManager?) {
        if (am == null) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .build()
                focusRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(null, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            }
        }
    }

    private fun abandonVoiceFocus(am: AudioManager?) {
        if (am == null) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { am.abandonAudioFocusRequest(it) }
                focusRequest = null
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
        }
    }

    /**
     * Plays a soft, looping WhatsApp / Instagram style double-chime ringback tone ("kung... kung...")
     * while an outgoing call is Calling/Ringing, routed cleanly to earpiece or speakerphone.
     */
    fun startRingbackTone(scope: CoroutineScope, speakerOn: Boolean = false) {
        if (callActive.get()) return
        if (!ringbackActive.compareAndSet(false, true)) return

        ringbackJob = scope.launch(Dispatchers.IO) {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            requestVoiceFocus(am)
            runCatching {
                am?.mode = AudioManager.MODE_IN_COMMUNICATION
                am?.isMicrophoneMute = false
                @Suppress("DEPRECATION")
                am?.isSpeakerphoneOn = speakerOn
            }

            // Build one 2.7s cycle: pulse1 (320ms) + gap (160ms) + pulse2 (320ms) + pause (1900ms)
            val sr = AUDIO_SAMPLE_RATE
            val chunkSamples = sr / 25 // 40ms chunks -> instant interruptibility
            val p1Samples = (sr * 0.32).toInt()
            val gapSamples = (sr * 0.16).toInt()
            val p2Samples = (sr * 0.32).toInt()
            val pauseSamples = (sr * 1.90).toInt()
            val fadeSamples = (sr * 0.025).toInt()

            fun buildPulsePcm(samples: Int): ByteArray {
                val out = ByteArray(samples * 2)
                for (i in 0 until samples) {
                    val env = when {
                        i < fadeSamples -> 0.5 * (1.0 - kotlin.math.cos(PI * i / fadeSamples))
                        i > samples - fadeSamples -> 0.5 * (1.0 - kotlin.math.cos(PI * (samples - i) / fadeSamples))
                        else -> 1.0
                    }
                    val t = i.toDouble() / sr
                    val wave = 0.55 * sin(2.0 * PI * 425.0 * t) + 0.45 * sin(2.0 * PI * 480.0 * t)
                    val s = (wave * env * 4600.0).toInt().coerceIn(-32767, 32767)
                    out[i * 2] = (s and 0xFF).toByte()
                    out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
                }
                return out
            }

            val pulse1 = buildPulsePcm(p1Samples)
            val gapBuf = ByteArray(gapSamples * 2)
            val pulse2 = buildPulsePcm(p2Samples)
            val cyclePcm = pulse1 + gapBuf + pulse2

            val minBuf = AudioTrack.getMinBufferSize(
                sr,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(chunkSamples * 2 * 4)

            val track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sr)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            }.getOrNull()

            if (track == null || track.state != AudioTrack.STATE_INITIALIZED || !ringbackActive.get() || callActive.get()) {
                runCatching { track?.release() }
                ringbackActive.set(false)
                return@launch
            }
            ringbackTrack = track
            runCatching { track.play() }

            val chunkBytes = chunkSamples * 2
            val pauseDurationMs = (pauseSamples * 1000L) / sr
            try {
                while (isActive && ringbackActive.get() && !callActive.get()) {
                    var offset = 0
                    while (isActive && ringbackActive.get() && !callActive.get() && offset < cyclePcm.size) {
                        val len = minOf(chunkBytes, cyclePcm.size - offset)
                        val written = runCatching { track.write(cyclePcm, offset, len) }.getOrDefault(-1)
                        if (written <= 0) break
                        offset += written
                    }
                    var waited = 0L
                    while (isActive && ringbackActive.get() && !callActive.get() && waited < pauseDurationMs) {
                        delay(80L)
                        waited += 80L
                    }
                }
            } finally {
                runCatching { track.pause() }
                runCatching { track.flush() }
                runCatching { track.stop() }
                runCatching { track.release() }
                if (ringbackTrack === track) ringbackTrack = null
            }
        }
    }

    fun stopRingbackTone() {
        ringbackActive.set(false)
        ringbackJob?.cancel()
        ringbackJob = null
        val t = ringbackTrack
        ringbackTrack = null
        if (t != null) {
            runCatching { t.pause() }
            runCatching { t.flush() }
            runCatching { t.stop() }
            runCatching { t.release() }
        }
    }

    @SuppressLint("MissingPermission")
    fun startAudioCall(
        scope: CoroutineScope,
        remoteIp: String?,
        speakerOn: Boolean = false,
        onStunDiscovered: ((String, Int) -> Unit)? = null,
        onSendRemoteMuLawFrame: ((ByteArray, Int) -> Unit)? = null
    ) {
        if (!callActive.compareAndSet(false, true)) return
        // Ensure ringback AudioTrack is stopped and released BEFORE opening call AudioTrack (MIUI fix)
        stopRingbackTone()
        jitterQueue.clear()

        initJob = scope.launch(Dispatchers.IO) {
            if (!isActive || !callActive.get()) return@launch
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            requestVoiceFocus(audioManager)
            runCatching {
                audioManager?.mode = AudioManager.MODE_IN_COMMUNICATION
                audioManager?.isMicrophoneMute = false
                @Suppress("DEPRECATION")
                audioManager?.isSpeakerphoneOn = speakerOn
            }

            val minRecBuf = AudioRecord.getMinBufferSize(
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(FRAME_BYTES * 4)

            val minPlayBuf = AudioTrack.getMinBufferSize(
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(FRAME_BYTES * 2)

            val recorder = createBestAudioRecord(minRecBuf)
            val track = createBestAudioTrack(minPlayBuf)
            if (recorder == null || track == null || !callActive.get()) {
                runCatching { recorder?.release() }
                runCatching { track?.release() }
                return@launch
            }

            runCatching {
                if (AcousticEchoCanceler.isAvailable()) {
                    echoCanceler = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
                }
                if (NoiseSuppressor.isAvailable()) {
                    noiseSuppressor = NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true }
                }
                if (AutomaticGainControl.isAvailable()) {
                    autoGainControl = AutomaticGainControl.create(recorder.audioSessionId)?.apply { enabled = true }
                }
            }

            val socket = runCatching {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(AUDIO_UDP_PORT))
                    soTimeout = 600
                }
            }.getOrElse {
                runCatching { DatagramSocket().apply { soTimeout = 600 } }.getOrNull()
            }

            audioRecord = recorder
            audioTrack = track
            audioSocket = socket

            runCatching { recorder.startRecording() }
            runCatching { track.play() }

            // Zero-poll blocking Playout thread: wakes instantaneously (<0.1ms) on frame arrival
            playoutJob = scope.launch(Dispatchers.IO) {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                while (isActive && callActive.get()) {
                    val frame = jitterQueue.poll(80L, TimeUnit.MILLISECONDS)
                    if (frame != null) {
                        runCatching { track.write(frame, 0, frame.size) }
                    }
                }
            }

            val targetLanAddr = remoteIp?.takeIf { it.isNotBlank() }?.let {
                runCatching { InetSocketAddress(InetAddress.getByName(it), AUDIO_UDP_PORT) }.getOrNull()
            }

            // Probe STUN on THIS active socket so NAT port matches AUDIO_UDP_PORT cleanly
            if (socket != null && onStunDiscovered != null) {
                scope.launch(Dispatchers.IO) {
                    runCatching { StunHelper.sendBindingProbeOnSocket(socket) }
                }
            }

            // UDP Receiver + STUN Response + Hole-Punch Detection
            if (socket != null) {
                recvJob = scope.launch(Dispatchers.IO) {
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                    val buf = ByteArray(4096)
                    var stunReported = false
                    while (isActive && callActive.get()) {
                        runCatching {
                            val pkt = DatagramPacket(buf, buf.size)
                            socket.receive(pkt)
                            val len = pkt.length
                            if (len >= 20 && !stunReported) {
                                val stunRes = StunHelper.tryParseStunResponse(buf, len)
                                if (stunRes != null) {
                                    stunReported = true
                                    onStunDiscovered?.invoke(stunRes.publicIp, stunRes.publicPort)
                                    return@runCatching
                                }
                            }
                            if (len == PUNCH_MAGIC.size && buf.copyOfRange(0, len).contentEquals(PUNCH_MAGIC)) {
                                val sa = pkt.socketAddress as? InetSocketAddress
                                if (sa != null) {
                                    p2pVerifiedEndpoint = sa
                                    p2pLastRecvAtMs = System.currentTimeMillis()
                                    runCatching { socket.send(DatagramPacket(PUNCH_MAGIC, PUNCH_MAGIC.size, sa)) }
                                }
                                return@runCatching
                            }
                            if (len == 9 && buf[0] == 0x05.toByte()) {
                                val sa = pkt.socketAddress as? InetSocketAddress
                                if (sa != null) {
                                    buf[0] = 0x06.toByte()
                                    runCatching { socket.send(DatagramPacket(buf, 9, sa)) }
                                }
                                return@runCatching
                            }
                            if (len == 9 && buf[0] == 0x06.toByte()) {
                                var sentAt = 0L
                                for (i in 0 until 8) {
                                    sentAt = (sentAt shl 8) or (buf[1 + i].toLong() and 0xFFL)
                                }
                                val rtt = (System.currentTimeMillis() - sentAt).coerceIn(0L, 10_000L)
                                lastUdpRttMs.set(rtt)
                                return@runCatching
                            }
                            if (len > 1 && buf[0] == 0x04.toByte()) {
                                val sa = pkt.socketAddress as? InetSocketAddress
                                if (sa != null) {
                                    p2pVerifiedEndpoint = sa
                                    p2pLastRecvAtMs = System.currentTimeMillis()
                                }
                                val pcmOut = ByteArray((len - 1) * 2)
                                decodeMuLawToPcm16(buf, 1, len - 1, pcmOut)
                                enqueuePlayout(pcmOut)
                            } else if (len > 32) {
                                enqueuePlayout(buf.copyOfRange(pkt.offset, pkt.offset + len))
                            }
                        }
                    }
                }
            }

            // Capture & Transmit loop (Direct LAN / P2P STUN UDP first, seamlessly keeping Relay warm)
            sendJob = scope.launch(Dispatchers.IO) {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                val rawBuf = ByteArray(FRAME_BYTES)
                val maxBatchBytes = maxOf(WIFI_PCM_BATCH_BYTES, CELLULAR_PCM_BATCH_BYTES)
                val onlineBatchPcm = ByteArray(maxBatchBytes)
                val muLawOut = ByteArray(maxBatchBytes / 2)
                val udpFramedMuLaw = ByteArray(maxBatchBytes / 2 + 1).also { it[0] = 0x04 }
                var batchOffset = 0
                var loopCount = 0

                while (isActive && callActive.get()) {
                    val read = recorder.read(rawBuf, 0, rawBuf.size)
                    if (read > 0 && !muted.get()) {
                        loopCount++
                        if (socket != null && targetLanAddr != null) {
                            if (loopCount % 150 == 1) sendUdpPingLocked(socket, targetLanAddr)
                            runCatching { socket.send(DatagramPacket(rawBuf, read, targetLanAddr)) }
                        } else {
                            // Frequent P2P hole-punch attempts (every 10 frames / ~200ms) while relay active
                            val punchTarget = p2pPunchTarget
                            if (socket != null && punchTarget != null && loopCount % 10 == 1 && !isUsingDirectP2p()) {
                                runCatching { socket.send(DatagramPacket(PUNCH_MAGIC, PUNCH_MAGIC.size, punchTarget)) }
                            }
                            val verifiedUdp = p2pVerifiedEndpoint
                            val usingP2p = socket != null && verifiedUdp != null && isUsingDirectP2p()
                            if (usingP2p && verifiedUdp != null && loopCount % 150 == 1) {
                                sendUdpPingLocked(socket!!, verifiedUdp)
                            }
                            val activeBatchPcmBytes = when {
                                usingP2p -> P2P_PCM_BATCH_BYTES
                                isCellularMode -> CELLULAR_PCM_BATCH_BYTES
                                else -> WIFI_PCM_BATCH_BYTES
                            }
                            val activeMuLawBytes = activeBatchPcmBytes / 2
                            val copyLen = minOf(read, activeBatchPcmBytes - batchOffset)
                            System.arraycopy(rawBuf, 0, onlineBatchPcm, batchOffset, copyLen)
                            batchOffset += copyLen
                            if (batchOffset >= activeBatchPcmBytes) {
                                encodePcm16ToMuLaw(onlineBatchPcm, activeBatchPcmBytes, muLawOut)
                                batchOffset = 0
                                if (usingP2p && verifiedUdp != null) {
                                    System.arraycopy(muLawOut, 0, udpFramedMuLaw, 1, activeMuLawBytes)
                                    runCatching {
                                        socket?.send(DatagramPacket(udpFramedMuLaw, activeMuLawBytes + 1, verifiedUdp))
                                    }
                                } else {
                                    runCatching { onSendRemoteMuLawFrame?.invoke(muLawOut, activeMuLawBytes) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun enqueuePlayout(pcm: ByteArray) {
        if (!callActive.get() || pcm.isEmpty()) return
        // Strict <=3-frame (60-120ms) real-time cap: drop stale tail so latency NEVER snowballs
        while (jitterQueue.size >= 3) {
            jitterQueue.poll()
        }
        jitterQueue.offer(pcm)
    }

    fun feedRemoteAudioFrame(data: ByteArray, offset: Int, length: Int) {
        if (!callActive.get() || length <= 0) return
        enqueuePlayout(data.copyOfRange(offset, offset + length))
    }

    fun feedRemoteMuLawAudioFrame(data: ByteArray, offset: Int, length: Int) {
        if (!callActive.get() || length <= 0) return
        val pcmOut = ByteArray(length * 2)
        decodeMuLawToPcm16(data, offset, length, pcmOut)
        enqueuePlayout(pcmOut)
    }

    fun setMuted(mute: Boolean) {
        muted.set(mute)
        runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.isMicrophoneMute = mute
        }
    }

    fun isMuted(): Boolean = muted.get()

    fun setSpeaker(enabled: Boolean) {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        runCatching {
            audioManager?.mode = AudioManager.MODE_IN_COMMUNICATION
            @Suppress("DEPRECATION")
            audioManager?.isSpeakerphoneOn = enabled
        }
    }

    // --- Pure-Kotlin G.711 u-law Codec (zero bloat, 50% bandwidth savings) ---

    private fun encodePcm16ToMuLaw(pcm: ByteArray, pcmBytes: Int, outMuLaw: ByteArray) {
        val samples = pcmBytes / 2
        for (i in 0 until samples) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt()
            var sample = (hi shl 8) or lo
            val sign = (sample shr 8) and 0x80
            if (sign != 0) sample = -sample
            if (sample > 32635) sample = 32635
            sample += 0x84
            var exponent = 7
            var expMask = 0x4000
            while ((sample and expMask) == 0 && exponent > 0) {
                exponent--
                expMask = expMask shr 1
            }
            val mantissa = (sample shr (exponent + 3)) and 0x0F
            outMuLaw[i] = ((sign or (exponent shl 4) or mantissa).inv() and 0xFF).toByte()
        }
    }

    private fun decodeMuLawToPcm16(muLaw: ByteArray, offset: Int, len: Int, outPcm: ByteArray) {
        for (i in 0 until len) {
            val uVal = (muLaw[offset + i].toInt() and 0xFF).inv()
            var t = ((uVal and 0x0F) shl 3) + 0x84
            t = t shl ((uVal and 0x70) shr 4)
            val sample = if ((uVal and 0x80) != 0) (0x84 - t) else (t - 0x84)
            outPcm[i * 2] = (sample and 0xFF).toByte()
            outPcm[i * 2 + 1] = ((sample shr 8) and 0xFF).toByte()
        }
    }

    // --- Lightweight H.264 MediaCodec & MediaProjection Screen Share Hooks ---
    private var videoEncoder: MediaCodec? = null
    private var encoderSurface: Surface? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null

    fun createScreenCaptureIntent(): Intent? {
        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        return mgr?.createScreenCaptureIntent()
    }

    fun startScreenShareHook(
        resultCode: Int,
        data: Intent,
        width: Int = 720,
        height: Int = 1280,
        dpi: Int = 320
    ): Boolean {
        return try {
            val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
                ?: return false
            val projection = mgr.getMediaProjection(resultCode, data) ?: return false

            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 450_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 15)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }
            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = encoder.createInputSurface()
            encoder.start()

            val display = projection.createVirtualDisplay(
                "AirHybridShare",
                width,
                height,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                null
            )

            mediaProjection = projection
            videoEncoder = encoder
            encoderSurface = surface
            virtualDisplay = display
            true
        } catch (_: Exception) {
            stopScreenShareHook()
            false
        }
    }

    fun stopScreenShareHook() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { encoderSurface?.release() }
        encoderSurface = null
        runCatching { videoEncoder?.stop() }
        runCatching { videoEncoder?.release() }
        videoEncoder = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
    }

    fun endCall() {
        stopRingbackTone()
        callActive.set(false)
        muted.set(false)
        p2pPunchTarget = null
        p2pVerifiedEndpoint = null
        jitterQueue.clear()
        initJob?.cancel()
        sendJob?.cancel()
        recvJob?.cancel()
        playoutJob?.cancel()
        initJob = null
        sendJob = null
        recvJob = null
        playoutJob = null

        stopScreenShareHook()

        runCatching { audioSocket?.close() }
        audioSocket = null
        runCatching { echoCanceler?.release() }
        echoCanceler = null
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
        runCatching { autoGainControl?.release() }
        autoGainControl = null
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        runCatching { audioTrack?.stop() }
        runCatching { audioTrack?.release() }
        audioTrack = null

        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        abandonVoiceFocus(audioManager)
        runCatching {
            audioManager?.isMicrophoneMute = false
            audioManager?.mode = AudioManager.MODE_NORMAL
        }
    }

    fun release() {
        stopVoiceNote()
        stopPlayback()
        endCall()
    }

    companion object {
        const val AUDIO_UDP_PORT = 45457
        private const val AUDIO_SAMPLE_RATE = 16_000
        private const val FRAME_BYTES = 640 // 20 ms PCM16 @ 16 kHz (instant capture)
        private const val ONLINE_PCM_BATCH_BYTES = 1280 // 40 ms max fallback size
        private const val P2P_PCM_BATCH_BYTES = 640 // 20 ms instant P2P UDP (320B u-law @ 50 pkt/s)
        private const val WIFI_PCM_BATCH_BYTES = 640 // 20 ms instant Wi-Fi WSS (320B u-law, usedtx=0)
        private const val CELLULAR_PCM_BATCH_BYTES = 1280 // 40 ms smooth Cellular WSS (640B u-law, 25 pkt/s)
        private val PUNCH_MAGIC = "AM_UDP_PUNCH_V1".toByteArray(Charsets.US_ASCII)
    }
}
