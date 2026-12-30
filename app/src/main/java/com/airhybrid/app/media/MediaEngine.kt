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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight native Android media engine — ZERO heavy WebRTC .so blobs.
 * - Voice notes: MediaRecorder (AAC/M4A) + MediaPlayer
 * - Audio calls: Off-UI-thread AudioRecord/AudioTrack (LOW_LATENCY) + Hardware AEC/NS/AGC + DTX silence gating
 * - Video & Screen share hooks: MediaCodec H.264 + MediaProjection VirtualDisplay
 */
class MediaEngine(private val context: Context) {

    // --- Voice Note Recording & Playback ---
    private var voiceRecorder: MediaRecorder? = null
    private var currentVoiceFile: File? = null
    private var voiceStartMs: Long = 0L
    private var mediaPlayer: MediaPlayer? = null
    private var playingPath: String? = null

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
                setAudioEncodingBitRate(16_000)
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
        return if (file != null && file.exists() && file.length() > 0 && durationMs >= 300L) {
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

    fun stopPlayback() {
        mediaPlayer?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        mediaPlayer = null
        playingPath = null
    }

    // --- Lightweight VoIP Audio Call (AudioRecord / AudioTrack + Hardware AEC/NS/AGC + DTX) ---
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
        onSendRemoteAudioFrame: ((ByteArray, Int) -> Unit)? = null
    ) {
        if (!callActive.compareAndSet(false, true)) return

        // Move ALL AudioRecord, AudioTrack, FX, and Socket initialization off the UI thread!
        initJob = scope.launch(Dispatchers.IO) {
            if (!isActive || !callActive.get()) return@launch
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            audioManager?.mode = AudioManager.MODE_IN_COMMUNICATION
            @Suppress("DEPRECATION")
            audioManager?.isSpeakerphoneOn = speakerOn

            val minRecBuf = AudioRecord.getMinBufferSize(
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(FRAME_BYTES * 2)

            val minPlayBuf = AudioTrack.getMinBufferSize(
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(FRAME_BYTES * 2)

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

                if (targetAddr != null || onSendRemoteAudioFrame != null) {
                    sendJob = scope.launch(Dispatchers.IO) {
                        val buf = ByteArray(FRAME_BYTES)
                        var silentFrames = 0
                        while (isActive && callActive.get()) {
                            val read = recorder.read(buf, 0, buf.size)
                            if (read > 0 && !muted.get()) {
                                if (targetAddr != null && socket != null) {
                                    runCatching {
                                        socket.send(DatagramPacket(buf, read, targetAddr, AUDIO_UDP_PORT))
                                    }
                                } else if (onSendRemoteAudioFrame != null) {
                                    // Lightweight DTX gating over mobile/online relay to save bandwidth during silence
                                    val isSpeech = frameHasEnergy(buf, read)
                                    if (isSpeech) {
                                        silentFrames = 0
                                        runCatching { onSendRemoteAudioFrame.invoke(buf, read) }
                                    } else {
                                        silentFrames++
                                        if (silentFrames % 18 == 1) {
                                            runCatching { onSendRemoteAudioFrame.invoke(buf, read) }
                                        }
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

    private fun frameHasEnergy(pcm: ByteArray, len: Int): Boolean {
        var sumAbs = 0L
        var i = 0
        var samples = 0
        while (i + 1 < len) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val sample = (hi shl 8) or lo
            sumAbs += kotlin.math.abs(sample)
            samples++
            i += 4 // stride 2 samples for fast peak/average check
        }
        return samples > 0 && (sumAbs / samples) >= 36L
    }

    fun feedRemoteAudioFrame(data: ByteArray, offset: Int, length: Int) {
        if (!callActive.get() || length <= 0) return
        runCatching { audioTrack?.write(data, offset, length) }
    }

    fun setMuted(mute: Boolean) {
        muted.set(mute)
    }

    fun isMuted(): Boolean = muted.get()

    fun setSpeaker(enabled: Boolean) {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        @Suppress("DEPRECATION")
        audioManager?.isSpeakerphoneOn = enabled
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
        audioManager?.mode = AudioManager.MODE_NORMAL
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
    }
}
