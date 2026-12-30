package com.airhybrid.app.media

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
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
import android.view.Surface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight native Android media engine — ZERO heavy WebRTC .so blobs.
 * - Voice notes: MediaRecorder (AAC/M4A 32 kbps) + MediaPlayer with live progress
 * - Audio calls: Off-UI-thread AudioRecord/AudioTrack (LOW_LATENCY) + Hardware AEC/NS/AGC + G.711 u-law 60ms batching
 * - Video & Screen share hooks: MediaCodec H.264 + MediaProjection VirtualDisplay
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

    fun getPlaybackSpeed(): Float = currentPlaybackSpeed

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

    fun formatDurationMs(ms: Int): String {
        val totalSec = (ms / 1000).coerceAtLeast(0)
        return String.format(Locale.US, "%d:%02d", totalSec / 60, totalSec % 60)
    }

    fun stopPlayback() {
        mediaPlayer?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        mediaPlayer = null
        playingPath = null
    }

    // --- Lightweight VoIP Audio Call (AudioRecord / AudioTrack + AEC/NS/AGC + G.711 u-law 60ms batching) ---
    private val callActive = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private var initJob: Job? = null
    private var audioSocket: DatagramSocket? = null
    private var sendJob: Job? = null
    private var recvJob: Job? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var autoGainControl: AutomaticGainControl? = null

    @SuppressLint("MissingPermission")
    fun startAudioCall(
        scope: CoroutineScope,
        remoteIp: String?,
        speakerOn: Boolean = false,
        onSendRemoteMuLawFrame: ((ByteArray, Int) -> Unit)? = null
    ) {
        if (!callActive.compareAndSet(false, true)) return

        initJob = scope.launch(Dispatchers.IO) {
            if (!isActive || !callActive.get()) return@launch
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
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
            ).coerceAtLeast(FRAME_BYTES * 4)

            runCatching {
                val recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    AUDIO_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minRecBuf
                )
                if (AcousticEchoCanceler.isAvailable()) {
                    echoCanceler = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply {
                        enabled = true
                    }
                }
                if (NoiseSuppressor.isAvailable()) {
                    noiseSuppressor = NoiseSuppressor.create(recorder.audioSessionId)?.apply {
                        enabled = true
                    }
                }
                if (AutomaticGainControl.isAvailable()) {
                    autoGainControl = AutomaticGainControl.create(recorder.audioSessionId)?.apply {
                        enabled = true
                    }
                }

                val trackBuilder = AudioTrack.Builder()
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
                    .setBufferSizeInBytes(minPlayBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    trackBuilder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                }
                val track = trackBuilder.build()

                val targetAddr = remoteIp?.takeIf { it.isNotBlank() }?.let {
                    runCatching { InetAddress.getByName(it) }.getOrNull()
                }
                val socket = if (targetAddr != null) {
                    DatagramSocket(null).apply {
                        reuseAddress = true
                        bind(java.net.InetSocketAddress(AUDIO_UDP_PORT))
                        soTimeout = 1000
                    }
                } else null

                if (!callActive.get()) {
                    runCatching { recorder.release() }
                    runCatching { track.release() }
                    runCatching { socket?.close() }
                    return@launch
                }

                audioRecord = recorder
                audioTrack = track
                audioSocket = socket

                recorder.startRecording()
                track.play()

                if (targetAddr != null || onSendRemoteMuLawFrame != null) {
                    sendJob = scope.launch(Dispatchers.IO) {
                        val rawBuf = ByteArray(FRAME_BYTES)
                        val onlineBatchPcm = ByteArray(ONLINE_PCM_BATCH_BYTES) // 60ms = 960 samples
                        val muLawOut = ByteArray(ONLINE_MULAW_BATCH_BYTES) // 960 bytes (16 KB/sec, 16.6 pkt/s)
                        var batchOffset = 0
                        while (isActive && callActive.get()) {
                            val read = recorder.read(rawBuf, 0, rawBuf.size)
                            if (read > 0 && !muted.get()) {
                                if (targetAddr != null && socket != null) {
                                    runCatching {
                                        socket.send(DatagramPacket(rawBuf, read, targetAddr, AUDIO_UDP_PORT))
                                    }
                                } else if (onSendRemoteMuLawFrame != null) {
                                    val copyLen = minOf(read, ONLINE_PCM_BATCH_BYTES - batchOffset)
                                    System.arraycopy(rawBuf, 0, onlineBatchPcm, batchOffset, copyLen)
                                    batchOffset += copyLen
                                    if (batchOffset >= ONLINE_PCM_BATCH_BYTES) {
                                        encodePcm16ToMuLaw(onlineBatchPcm, ONLINE_PCM_BATCH_BYTES, muLawOut)
                                        batchOffset = 0
                                        runCatching { onSendRemoteMuLawFrame.invoke(muLawOut, ONLINE_MULAW_BATCH_BYTES) }
                                    }
                                }
                            }
                        }
                    }
                }

                if (socket != null) {
                    recvJob = scope.launch(Dispatchers.IO) {
                        val buf = ByteArray(FRAME_BYTES * 2)
                        while (isActive && callActive.get()) {
                            runCatching {
                                val pkt = DatagramPacket(buf, buf.size)
                                socket.receive(pkt)
                                if (pkt.length > 0) {
                                    track.write(pkt.data, pkt.offset, pkt.length)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    fun feedRemoteAudioFrame(data: ByteArray, offset: Int, length: Int) {
        if (!callActive.get() || length <= 0) return
        runCatching { audioTrack?.write(data, offset, length) }
    }

    fun feedRemoteMuLawAudioFrame(data: ByteArray, offset: Int, length: Int) {
        if (!callActive.get() || length <= 0) return
        val pcmOut = ByteArray(length * 2)
        decodeMuLawToPcm16(data, offset, length, pcmOut)
        runCatching { audioTrack?.write(pcmOut, 0, pcmOut.size) }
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
            var sign = (sample shr 8) and 0x80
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
                setInteger(MediaFormat.KEY_BIT_RATE, 600_000)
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
        callActive.set(false)
        muted.set(false)
        initJob?.cancel()
        sendJob?.cancel()
        recvJob?.cancel()
        initJob = null
        sendJob = null
        recvJob = null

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
        private const val FRAME_BYTES = 640 // 20 ms PCM16 @ 16 kHz
        private const val ONLINE_PCM_BATCH_BYTES = 1920 // 60 ms PCM16 (960 samples)
        private const val ONLINE_MULAW_BATCH_BYTES = 960 // 60 ms u-law (16.6 pkt/s, 16 KB/s)
    }
}
