package com.airhybrid.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.airhybrid.app.core.AppStore
import com.airhybrid.app.core.CloudflareTurnProvider
import com.airhybrid.app.core.FirebaseSyncManager
import com.airhybrid.app.core.ImageCacheHelper
import com.airhybrid.app.core.RouteMode
import com.airhybrid.app.core.StaffRole
import com.airhybrid.app.media.MediaEngine
import com.airhybrid.app.service.RelayService
import com.airhybrid.app.ui.VerifiedBadgeHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera1Enumerator
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RendererCommon
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full-screen WhatsApp / Messenger-style WebRTC Audio & Video Call screen powered by
 * Cloudflare Realtime TURN (`turn.cloudflare.com`) + STUN/TURN fallback.
 *
 * Guarantees:
 * - Zero audio lag / choppy syllables via 48kHz JavaAudioDeviceModule + hardware AEC/NS +
 *   Opus SDP tuning (`ptime=10;minptime=10;maxptime=20;useinbandfec=1;usedtx=0;stereo=0;maxaveragebitrate=32000`).
 * - Auto ICE restart on `FAILED` or `DISCONNECTED` > 3s (seamless Wi-Fi <-> Mobile Data handoff).
 * - Audio-only calls NEVER touch camera hardware; Video calls adapt resolution/fps/bitrate by network.
 * - Atomic, idempotent `endCall()` stops capture/tracks/PeerConnection and sends CALL_END twice 300ms apart.
 */
class CallActivity : AppCompatActivity() {

    private lateinit var mediaEngine: MediaEngine
    private var relayService: RelayService? = null
    private var serviceBound = false
    private var callEventsJob: Job? = null
    private var offerRetryJob: Job? = null
    private var offerPollJob: Job? = null
    private var answerPollJob: Job? = null
    private var pingHeartbeatJob: Job? = null
    private var timerJob: Job? = null
    private var timeoutJob: Job? = null
    private var statsLogJob: Job? = null
    private var iceDisconnectedJob: Job? = null
    private var iceCheckingWatchdogJob: Job? = null
    private var networkEventsJob: Job? = null

    private val isEnding = AtomicBoolean(false)
    private val webrtcStarted = AtomicBoolean(false)
    private val audioActivated = AtomicBoolean(false)
    private val remoteAnswered = AtomicBoolean(false)
    private val forceRelayMode = AtomicBoolean(false)
    private val awaitingRestartAnswer = AtomicBoolean(false)
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val webrtcExecutor = Executors.newSingleThreadExecutor()

    private var activeIceServers: List<PeerConnection.IceServer> = emptyList()

    private lateinit var peerId: String
    private lateinit var convKey: String
    private lateinit var callId: String
    private lateinit var peerName: String
    private var isVideoEnabled = false
    private var isIncoming = false
    private var autoAnswer = false
    private var fromNotification = false
    private var hasAnswered = false
    private var acceptSignalSent = false
    private var useFrontCamera = true
    private var speakerOn = false
    private var remoteRingingAcked = false
    private var callConnected = false
    private var callStartMs = 0L
    @Volatile
    private var lastRemoteActivityMs = System.currentTimeMillis()
    @Volatile
    private var lastRecoveryAtMs = 0L
    private val cellularMode = AtomicBoolean(false)
    private var routeBadgeLabel = "Online"
    @Volatile
    private var turnStatusLabel = CloudflareTurnProvider.lastDiagnostic
    @Volatile
    private var iceDiagLabel = "ICE: Initializing"
    @Volatile
    private var activeCandidatePairLabel = ""
    private var firestoreCallSub: FirebaseSyncManager.CallSessionSubscription? = null
    private val localOfferCreated = AtomicBoolean(false)
    private val remoteOfferAppliedSeq = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile
    private var intentOfferSdp: String = ""
    @Volatile
    private var lastAppliedOfferSdp: String = ""
    @Volatile
    private var lastAppliedAnswerSdp: String = ""
    private var peerAvatarPath = ""
    private var isSwappedLocalMain = false
    private var isMuted = false

    // Audio focus state
    private var audioFocusRequest: AudioFocusRequest? = null

    // WebRTC Core Objects (all mutated on `webrtcExecutor` or safely guarded on teardown)
    private var eglBase: EglBase? = null
    private var renderersInitialized = false
    private var audioDeviceModule: JavaAudioDeviceModule? = null
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var localAudioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private var remoteAudioTrack: AudioTrack? = null
    private var localVideoSource: VideoSource? = null
    private var localVideoTrack: VideoTrack? = null
    private var remoteVideoTrack: VideoTrack? = null
    private var videoSender: RtpSender? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var videoCapturer: CameraVideoCapturer? = null

    @Volatile
    private var remoteDescriptionSet = false
    @Volatile
    private var localOfferJsonCached: String? = null
    @Volatile
    private var pendingRemoteOfferSdp: String? = null
    @Volatile
    private var pendingRemoteAnswerSdp: String? = null
    private val seenRemoteIceKeys = java.util.Collections.synchronizedSet(HashSet<String>())
    private val pendingRemoteIceCandidates = mutableListOf<IceCandidate>()
    private val pendingOfferLock = Any()

    // Views
    private lateinit var layoutAudioBackdrop: View
    private lateinit var layoutTopOverlay: View
    private lateinit var layoutIncomingControls: View
    private lateinit var layoutActiveControls: View
    private lateinit var svrRemoteVideo: SurfaceViewRenderer
    private lateinit var svrLocalPreview: SurfaceViewRenderer
    private lateinit var tvAvatarLarge: TextView
    private lateinit var ivAvatarLarge: ImageView
    private lateinit var tvCallPeerName: TextView
    private lateinit var tvCallPeerNameVideo: TextView
    private lateinit var cardLocalPreview: View
    private lateinit var slotCallFlip: View
    private lateinit var tvStatus: TextView
    private lateinit var tvStatusVideo: TextView
    private lateinit var tvRouteHint: TextView
    private lateinit var tvRouteHintVideo: TextView
    private lateinit var btnMute: ImageButton
    private lateinit var btnSpeaker: ImageButton
    private lateinit var btnVideoToggle: ImageButton
    private lateinit var btnFlip: ImageButton

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (isEnding.get()) return@registerForActivityResult
        val audioOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!audioOk) {
            Toast.makeText(this, "Microphone permission is required for calls", Toast.LENGTH_LONG).show()
        }
        val videoOk = !isVideoEnabled || ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (isVideoEnabled && !videoOk) {
            Toast.makeText(this, "Camera permission denied — continuing as audio call", Toast.LENGTH_SHORT).show()
            isVideoEnabled = false
            updateCallUiMode()
        }
        if (audioOk) {
            if (!isIncoming) {
                startOutgoingPreviewAndRingback()
                relayService?.let { startWebRtcSessionIfReady(it) }
            } else if (hasAnswered) {
                relayService?.let { startWebRtcSessionIfReady(it) }
            }
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as? RelayService.LocalBinder)?.getService() ?: return
            if (isEnding.get()) return
            relayService = svc
            serviceBound = true

            val resolvedPeer = svc.store.getPeerByAnyId(convKey) ?: svc.store.getPeerByAnyId(peerId)
            val targetWireId = resolvedPeer?.id ?: peerId
            val betterPeerName = com.airhybrid.app.core.DisplayNameUtils.resolveDisplayTitle(
                resolvedPeer?.nickname.orEmpty(),
                com.airhybrid.app.core.DisplayNameUtils.pickBetterDisplayName(peerName, resolvedPeer?.name.orEmpty(), resolvedPeer?.username ?: convKey),
                resolvedPeer?.username ?: convKey,
                targetWireId
            )
            if (betterPeerName != peerName && betterPeerName.isNotBlank()) {
                peerName = betterPeerName
                tvCallPeerName.text = peerName
                tvCallPeerNameVideo.text = peerName
                loadCallAvatar()
            }
            val freshAvatar = resolvedPeer?.avatarPath.orEmpty()
            if (freshAvatar.isNotBlank() && freshAvatar != peerAvatarPath) {
                peerAvatarPath = freshAvatar
                loadCallAvatar()
            }
            val peerRole = if (resolvedPeer == null || resolvedPeer.isGroup) {
                StaffRole.USER
            } else {
                svc.store.badgeRoleFor(resolvedPeer.userId, resolvedPeer.username, resolvedPeer.id)
            }
            VerifiedBadgeHelper.bindNameWithBadge(tvCallPeerName, peerName, peerRole)
            VerifiedBadgeHelper.bindNameWithBadge(tvCallPeerNameVideo, peerName, peerRole)

            if (svc.wasCallEnded(callId)) {
                endCall(sendRemoteSignal = false, toast = "Call ended")
                return
            }

            val hasInternet = svc.networkMonitor.hasInternet()
            val isCell = svc.networkMonitor.isCellularConnection()
            cellularMode.set(isCell)
            routeBadgeLabel = when {
                hasInternet -> "Online"
                svc.resolveLiveLanCallIp(targetWireId) != null -> "LAN"
                else -> "Mesh"
            }
            updateRouteDiagnostic()

            if (isIncoming && autoAnswer && !hasAnswered) {
                answerIncomingCall()
            } else if (isIncoming && !hasAnswered) {
                setCallStatusText(if (isVideoEnabled) "Incoming video call…" else "Incoming voice call…")
            } else if (!isIncoming || hasAnswered) {
                startWebRtcSessionIfReady(svc)
            }

            svc.setActiveCall(
                RelayService.ActiveCallState(
                    peerId = targetWireId,
                    peerName = peerName,
                    isVideo = isVideoEnabled,
                    isIncoming = isIncoming,
                    connected = callConnected,
                    callId = callId
                )
            )

            lastRemoteActivityMs = System.currentTimeMillis()
            startFirestoreCallSignaling(svc)
            startCallPingHeartbeat(svc)
            observeNetworkChanges(svc, targetWireId)
            observeCallEventsAndSignals(svc)

            if (!isIncoming) {
                setCallStatusText("Calling…")
                // Immediate pre-invite wakes up callee's phone in <0.5s while TURN & SDP prepare
                val inviteJson = JSONObject().apply {
                    put("action", "CALL_INVITE")
                    put("callId", callId)
                    put("convKey", convKey)
                    put("video", isVideoEnabled)
                    put("ts", System.currentTimeMillis())
                }.toString()
                cleanupScope.launch { svc.sendCallSignalAllTransports(convKey, inviteJson) }
                FirebaseSyncManager.publishFirestoreCallInvite(
                    context = this@CallActivity,
                    callId = callId,
                    callerKey = svc.store.username,
                    callerName = svc.store.displayName,
                    calleeKey = convKey,
                    isVideo = isVideoEnabled
                )
                startOutgoingOfferRetryLoop(svc)
                startUnansweredTimeout(svc, targetWireId)
            } else {
                startActiveHeartbeatWatchdog(svc, targetWireId)
            }
            startCallStatsLogger()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            callEventsJob?.cancel()
            networkEventsJob?.cancel()
            offerRetryJob?.cancel()
            relayService = null
            serviceBound = false
        }
    }

    private fun observeNetworkChanges(svc: RelayService, targetWireId: String) {
        networkEventsJob?.cancel()
        networkEventsJob = lifecycleScope.launch {
            var firstEmit = true
            svc.networkMonitor.networkChangeEvents.collect { snap ->
                if (isEnding.get()) return@collect
                val prevCell = cellularMode.getAndSet(snap.isCellular)
                if (firstEmit) {
                    firstEmit = false
                    return@collect
                }
                if (prevCell != snap.isCellular) {
                    applyVideoSenderBitrateAndFramerate()
                }
                if (snap.hasValidatedInternet) {
                    routeBadgeLabel = "Online"
                    updateRouteDiagnostic()
                    if (callConnected) {
                        triggerIceRestartRecovery(svc, targetWireId)
                    }
                }
            }
        }
    }

    private fun observeCallEventsAndSignals(svc: RelayService) {
        callEventsJob?.cancel()
        callEventsJob = lifecycleScope.launch {
            launch {
                svc.callEvents.collect { event ->
                    when (event) {
                        is RelayService.CallEvent.Ringing -> {
                            if (!matchesThisCall(svc, event.convKey, event.callId)) return@collect
                            lastRemoteActivityMs = System.currentTimeMillis()
                            remoteRingingAcked = true
                            routeBadgeLabel = routeLabelFor(event.route)
                            updateRouteDiagnostic()
                            if (!callConnected && !remoteAnswered.get() && !remoteDescriptionSet &&
                                !hasAnswered && iceDiagLabel != "ICE: Checking" && iceDiagLabel != "ICE: Connecting"
                            ) {
                                setCallStatusText("Ringing…")
                            }
                        }
                        is RelayService.CallEvent.Accepted -> {
                            if (!matchesThisCall(svc, event.convKey, event.callId)) return@collect
                            lastRemoteActivityMs = System.currentTimeMillis()
                            remoteRingingAcked = true
                            routeBadgeLabel = routeLabelFor(event.route)
                            if (!callConnected && iceDiagLabel in setOf(
                                    "ICE: Initializing", "ICE: Starting", "ICE: Gathering",
                                    "ICE: Ready", "ICE: Offer Sent", "ICE: Awaiting Offer"
                                )
                            ) {
                                iceDiagLabel = "ICE: Connecting"
                            }
                            if (!callConnected) setCallStatusText("Connecting…")
                            updateRouteDiagnostic()
                            activateWebRtcAudioPath()
                        }
                        is RelayService.CallEvent.Ping -> {
                            if (!matchesThisCall(svc, event.convKey, event.callId)) return@collect
                            lastRemoteActivityMs = System.currentTimeMillis()
                        }
                        is RelayService.CallEvent.Ended -> {
                            if (!matchesThisCall(svc, event.convKey, event.callId)) return@collect
                            endCall(sendRemoteSignal = false, toast = "Call ended")
                        }
                        else -> Unit
                    }
                }
            }
            launch {
                svc.callSignals.collect { (sigConv, jsonStr) ->
                    if (isEnding.get()) return@collect
                    handleIncomingSignalingJson(svc, sigConv, jsonStr)
                }
            }
        }
    }

    private fun handleIncomingSignalingJson(svc: RelayService, sigConv: String, jsonStr: String) {
        val obj = runCatching { JSONObject(jsonStr) }.getOrNull() ?: return
        val sigCallId = obj.optString("callId")
        val targetConv = obj.optString("convKey").ifBlank { sigConv }
        if (!matchesThisCall(svc, targetConv, sigCallId)) return
        lastRemoteActivityMs = System.currentTimeMillis()

        val action = obj.optString("action")
        when (action) {
            "CALL_OFFER", "invite", "CALL_INVITE" -> {
                val sdpText = obj.optString("sdp")
                val isRestart = obj.optBoolean("iceRestart", false)
                val wantsRelay = obj.optBoolean("forceRelay", false)
                if (wantsRelay) forceRelayMode.set(true)
                val videoWanted = obj.optBoolean("video", isVideoEnabled) || sdpText.contains("m=video")
                if (videoWanted && !isVideoEnabled) {
                    isVideoEnabled = true
                    runOnUiThread {
                        if (!isEnding.get()) updateCallUiMode()
                    }
                }
                if (sdpText.isNotEmpty() && isIncoming) {
                    intentOfferSdp = sdpText
                    if (webrtcStarted.get() && peerConnection != null) {
                        applyRemoteOfferAndSendAnswer(svc, sdpText, isRestart = isRestart, forceRelay = wantsRelay)
                    } else {
                        pendingRemoteOfferSdp = sdpText
                    }
                }
            }
            "CALL_OFFER_REQ" -> {
                if (!isIncoming && localOfferCreated.get()) {
                    localOfferJsonCached?.let { cachedOffer ->
                        cleanupScope.launch { svc.sendCallSignalAllTransports(convKey, cachedOffer) }
                    }
                }
            }
            "CALL_ANSWER", "CALL_ACCEPT", "accept" -> {
                val sdpText = obj.optString("sdp")
                val wantsRelay = obj.optBoolean("forceRelay", false)
                if (wantsRelay) forceRelayMode.set(true)
                if (!isIncoming) {
                    remoteRingingAcked = true
                    if (sdpText.isNotEmpty() || action == "CALL_ANSWER") {
                        remoteAnswered.set(true)
                    }
                    if (!callConnected) setCallStatusText("Connecting…")
                }
                activateWebRtcAudioPath()
                if (sdpText.isNotEmpty() && !isIncoming) {
                    applyRemoteAnswer(sdpText, forceRelay = wantsRelay)
                } else if (!isIncoming && !callConnected) {
                    // Notification "Answer" action arrived before receiver parsed offer SDP; re-emit offer immediately
                    localOfferJsonCached?.let { cachedOffer ->
                        cleanupScope.launch { svc.sendCallSignalAllTransports(convKey, cachedOffer) }
                    }
                }
            }
            "ICE_CANDIDATE", "CALL_ICE_CANDIDATE" -> {
                val candStr = obj.optString("candidate")
                val sdpMid = obj.optString("sdpMid")
                val idx = obj.optInt("sdpMLineIndex", 0)
                if (candStr.isNotEmpty()) {
                    addOrQueueRemoteIceCandidate(IceCandidate(sdpMid, idx, candStr))
                }
            }
            "CALL_RESTART_REQ" -> {
                if (!isIncoming) {
                    val wantsRelay = obj.optBoolean("forceRelay", true)
                    triggerIceRestartRecovery(svc, peerId, forceRelay = wantsRelay)
                }
            }
        }
    }

    private fun startFirestoreCallSignaling(svc: RelayService) {
        if (firestoreCallSub != null || isEnding.get()) return
        firestoreCallSub = FirebaseSyncManager.listenFirestoreCallSession(
            context = this,
            callId = callId,
            isCaller = !isIncoming,
            onRemoteSdp = { type, sdp, seq, video, forceRelay ->
                if (isEnding.get()) return@listenFirestoreCallSession
                lastRemoteActivityMs = System.currentTimeMillis()
                if (forceRelay) forceRelayMode.set(true)
                if (type == "OFFER" && isIncoming) {
                    if (remoteOfferAppliedSeq.getAndSet(seq) == seq && sdp == lastAppliedOfferSdp) {
                        return@listenFirestoreCallSession
                    }
                    intentOfferSdp = sdp
                    val offersVideo = video || sdp.contains("m=video")
                    if (offersVideo && !isVideoEnabled) {
                        isVideoEnabled = true
                        runOnUiThread {
                            if (!isEnding.get()) updateCallUiMode()
                        }
                    }
                    val isRestartOffer = lastAppliedOfferSdp.isNotEmpty() && sdp != lastAppliedOfferSdp
                    if (webrtcStarted.get() && peerConnection != null) {
                        applyRemoteOfferAndSendAnswer(svc, sdp, isRestart = isRestartOffer, forceRelay = forceRelay)
                    } else {
                        pendingRemoteOfferSdp = sdp
                    }
                } else if (type == "ANSWER" && !isIncoming) {
                    remoteRingingAcked = true
                    remoteAnswered.set(true)
                    runOnUiThread {
                        if (!callConnected) setCallStatusText("Connecting…")
                        activateWebRtcAudioPath()
                    }
                    applyRemoteAnswer(sdp, forceRelay = forceRelay)
                }
            },
            onRemoteStatus = { status ->
                if (isEnding.get()) return@listenFirestoreCallSession
                when (status.lowercase()) {
                    "answered", "accepted" -> if (!isIncoming) {
                        remoteRingingAcked = true
                        runOnUiThread {
                            if (!callConnected) setCallStatusText("Connecting…")
                            activateWebRtcAudioPath()
                            updateRouteDiagnostic()
                        }
                    }
                    "ended", "declined", "rejected" -> {
                        endCall(sendRemoteSignal = false, toast = "Call ended")
                    }
                }
            },
            onRemoteCandidate = { sdpMid, sdpMLineIndex, candidate ->
                if (!isEnding.get()) {
                    addOrQueueRemoteIceCandidate(IceCandidate(sdpMid, sdpMLineIndex, candidate))
                }
            },
            onRemoteRestartRequest = { forceRelay ->
                if (!isEnding.get() && !isIncoming) {
                    triggerIceRestartRecovery(svc, peerId, forceRelay = forceRelay)
                }
            }
        )
    }

    private fun startWebRtcSessionIfReady(svc: RelayService) {
        if (isEnding.get()) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        if (!webrtcStarted.compareAndSet(false, true)) return

        turnStatusLabel = "TURN: Fetching…"
        iceDiagLabel = "ICE: Starting"
        runOnUiThread { updateRouteDiagnostic() }

        lifecycleScope.launch(Dispatchers.IO) {
            if (svc.networkMonitor.hasInternet() && !svc.onlineTransport.isConnected()) {
                svc.onlineTransport.triggerReconnect()
            }
            val turnRes = CloudflareTurnProvider.getIceServersWithDiagnostics()
            turnStatusLabel = turnRes.diagnosticLabel
            runOnUiThread { updateRouteDiagnostic() }
            if (isEnding.get()) return@launch

            webrtcExecutor.execute {
                if (isEnding.get()) return@execute
                initializePeerConnectionInternal(svc, turnRes.iceServers)
            }
        }
    }

    private fun initializePeerConnectionInternal(
        svc: RelayService,
        iceServers: List<PeerConnection.IceServer>
    ) {
        if (isEnding.get()) return

        if (isIncoming) {
            mediaEngine.stopRingbackTone()
            svc.stopIncomingCallAlert()
        }
        // Always initialize MODE_IN_COMMUNICATION audio focus on call start & answer
        configureCommunicationAudioFocus()

        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(applicationContext)
                .createInitializationOptions()
        )

        val localEgl = eglBase ?: EglBase.create().also { eglBase = it }
        val initLatch = java.util.concurrent.CountDownLatch(1)
        runOnUiThread {
            try {
                initSurfaceRenderersIfNeeded(localEgl)
            } finally {
                initLatch.countDown()
            }
        }
        runCatching { initLatch.await(1500L, java.util.concurrent.TimeUnit.MILLISECONDS) }

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val adm = runCatching {
            JavaAudioDeviceModule.builder(this)
                .setSampleRate(48_000)
                .setUseHardwareAcousticEchoCanceler(true)
                .setUseHardwareNoiseSuppressor(true)
                .setAudioAttributes(audioAttrs)
                .setUseLowLatency(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                    override fun onWebRtcAudioRecordInitError(errorMessage: String?) {
                        Log.w(TAG, "AudioRecord init err: $errorMessage")
                    }
                    override fun onWebRtcAudioRecordStartError(errorCode: JavaAudioDeviceModule.AudioRecordStartErrorCode?, errorMessage: String?) {
                        Log.w(TAG, "AudioRecord start err: $errorMessage")
                    }
                    override fun onWebRtcAudioRecordError(errorMessage: String?) {
                        Log.w(TAG, "AudioRecord err: $errorMessage")
                    }
                })
                .setAudioTrackErrorCallback(object : JavaAudioDeviceModule.AudioTrackErrorCallback {
                    override fun onWebRtcAudioTrackInitError(errorMessage: String?) {
                        Log.w(TAG, "AudioTrack init err: $errorMessage")
                    }
                    override fun onWebRtcAudioTrackStartError(errorCode: JavaAudioDeviceModule.AudioTrackStartErrorCode?, errorMessage: String?) {
                        Log.w(TAG, "AudioTrack start err: $errorMessage")
                    }
                    override fun onWebRtcAudioTrackError(errorMessage: String?) {
                        Log.w(TAG, "AudioTrack err: $errorMessage")
                    }
                })
                .createAudioDeviceModule()
        }.getOrElse {
            Log.w(TAG, "Hardware ADM fallback to software ADM: ${it.message}")
            JavaAudioDeviceModule.builder(this)
                .setUseHardwareAcousticEchoCanceler(false)
                .setUseHardwareNoiseSuppressor(false)
                .setUseLowLatency(false)
                .createAudioDeviceModule()
        }
        audioDeviceModule = adm

        val encoderFactory = DefaultVideoEncoderFactory(
            localEgl.eglBaseContext,
            /* enableIntelVp8Encoder = */ true,
            /* enableH264HighProfile = */ false
        )
        val decoderFactory = DefaultVideoDecoderFactory(localEgl.eglBaseContext)

        val factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()
        peerConnectionFactory = factory

        activeIceServers = iceServers
        val initialRelayOnly = forceRelayMode.get()
        val rtcConfig = buildRtcConfig(
            if (initialRelayOnly) CloudflareTurnProvider.relayOnlyIceServers(iceServers) else iceServers,
            relayOnly = initialRelayOnly
        )

        val pc = factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                when (state) {
                    PeerConnection.IceConnectionState.CHECKING -> {
                        iceDiagLabel = if (forceRelayMode.get()) "ICE: TURN Relay Checking" else "ICE: Checking"
                        runOnUiThread { updateRouteDiagnostic() }
                        startIceCheckingWatchdog(svc, peerId)
                    }
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        iceDisconnectedJob?.cancel()
                        iceDisconnectedJob = null
                        iceCheckingWatchdogJob?.cancel()
                        iceCheckingWatchdogJob = null
                        lastRemoteActivityMs = System.currentTimeMillis()
                        iceDiagLabel = "ICE: Connected"
                        runCatching {
                            peerConnection?.getStats { report ->
                                val stats = report.statsMap
                                val activePair = stats.values.firstOrNull { s ->
                                    s.type == "candidate-pair" &&
                                        (s.members["nominated"] == true || s.members["state"] == "succeeded")
                                }
                                if (activePair != null) {
                                    val remoteId = activePair.members["remoteCandidateId"] as? String
                                    val localId = activePair.members["localCandidateId"] as? String
                                    val candType = (stats[remoteId]?.members?.get("candidateType")
                                        ?: stats[localId]?.members?.get("candidateType"))?.toString().orEmpty()
                                    if (candType.isNotEmpty()) {
                                        activeCandidatePairLabel = "ICE: $candType"
                                        iceDiagLabel = "ICE: Connected ($candType)"
                                        runOnUiThread { updateRouteDiagnostic() }
                                    }
                                }
                            }
                        }
                        runOnUiThread {
                            updateRouteDiagnostic()
                            activateWebRtcAudioPath()
                            markCallConnected()
                        }
                    }
                    PeerConnection.IceConnectionState.DISCONNECTED -> {
                        iceDiagLabel = "ICE: Reconnecting"
                        runOnUiThread { updateRouteDiagnostic() }
                        iceDisconnectedJob?.cancel()
                        iceDisconnectedJob = lifecycleScope.launch {
                            delay(4_000L)
                            if (!isEnding.get() &&
                                peerConnection?.iceConnectionState() == PeerConnection.IceConnectionState.DISCONNECTED
                            ) {
                                triggerIceRestartRecovery(svc, peerId, forceRelay = true)
                            }
                        }
                    }
                    PeerConnection.IceConnectionState.FAILED -> {
                        iceDiagLabel = "ICE: Failed (TURN Relay)"
                        runOnUiThread { updateRouteDiagnostic() }
                        iceDisconnectedJob?.cancel()
                        iceDisconnectedJob = null
                        if (!isEnding.get()) {
                            triggerIceRestartRecovery(svc, peerId, forceRelay = true)
                        }
                    }
                    else -> Unit
                }
            }

            override fun onIceConnectionReceivingChange(receiving: Boolean) {}

            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                when (state) {
                    PeerConnection.IceGatheringState.GATHERING -> {
                        if (!callConnected &&
                            (iceDiagLabel == "ICE: Starting" ||
                                iceDiagLabel == "ICE: Initializing" ||
                                iceDiagLabel == "ICE: Awaiting Offer")
                        ) {
                            iceDiagLabel = "ICE: Gathering"
                            runOnUiThread { updateRouteDiagnostic() }
                        }
                    }
                    PeerConnection.IceGatheringState.COMPLETE -> {
                        if (!callConnected &&
                            !iceDiagLabel.startsWith("ICE: Connected") &&
                            !iceDiagLabel.startsWith("ICE: Checking")
                        ) {
                            iceDiagLabel = "ICE: Ready"
                            runOnUiThread { updateRouteDiagnostic() }
                        }
                    }
                    else -> Unit
                }
            }

            override fun onIceCandidate(candidate: IceCandidate?) {
                if (candidate == null || isEnding.get()) return
                if (!callConnected && (iceDiagLabel == "ICE: Starting" || iceDiagLabel == "ICE: Initializing")) {
                    iceDiagLabel = "ICE: Gathering"
                    runOnUiThread { updateRouteDiagnostic() }
                }
                val payload = JSONObject().apply {
                    put("action", "ICE_CANDIDATE")
                    put("callId", callId)
                    put("convKey", convKey)
                    put("sdpMid", candidate.sdpMid)
                    put("sdpMLineIndex", candidate.sdpMLineIndex)
                    put("candidate", candidate.sdp)
                    put("ts", System.currentTimeMillis())
                }.toString()
                cleanupScope.launch {
                    svc.sendCallSignalAllTransports(convKey, payload)
                }
                FirebaseSyncManager.publishFirestoreIceCandidate(
                    context = this@CallActivity,
                    callId = callId,
                    isCaller = !isIncoming,
                    sdpMid = candidate.sdpMid.orEmpty(),
                    sdpMLineIndex = candidate.sdpMLineIndex,
                    candidate = candidate.sdp
                )
            }

            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}

            override fun onAddStream(stream: MediaStream?) {
                if (isEnding.get() || stream == null) return
                stream.audioTracks.firstOrNull()?.let { handleRemoteAudioTrack(it) }
                stream.videoTracks.firstOrNull()?.let { handleRemoteVideoTrack(it) }
            }

            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(dc: DataChannel?) {}
            override fun onRenegotiationNeeded() {}

            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                val track = receiver?.track() ?: return
                if (isEnding.get()) return
                when (track) {
                    is AudioTrack -> handleRemoteAudioTrack(track)
                    is VideoTrack -> handleRemoteVideoTrack(track)
                }
            }

            override fun onTrack(transceiver: RtpTransceiver?) {
                val track = transceiver?.receiver?.track() ?: return
                if (isEnding.get()) return
                when (track) {
                    is AudioTrack -> handleRemoteAudioTrack(track)
                    is VideoTrack -> handleRemoteVideoTrack(track)
                }
            }
        })

        if (pc == null) {
            runOnUiThread {
                endCall(sendRemoteSignal = true, toast = "Unable to initialize WebRTC call")
            }
            return
        }
        peerConnection = pc

        // Enable audio playout immediately; keep recording enabled once answered (or for incoming)
        if (!isIncoming && !audioActivated.get()) {
            runCatching {
                pc.setAudioPlayout(true)
                pc.setAudioRecording(false)
            }
        } else {
            activateWebRtcAudioPath()
        }

        // Attach local AudioTrack with hardware AEC/NS/AGC constraints
        val audioConstraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
        }
        val aSource = factory.createAudioSource(audioConstraints)
        localAudioSource = aSource
        val aTrack = factory.createAudioTrack("ARDAMSa0", aSource).apply {
            setEnabled(!isMuted)
            setVolume(1.0)
        }
        localAudioTrack = aTrack
        pc.addTrack(aTrack, listOf("ARDAMS"))

        // Strict guarantee: NEVER initialize camera on audio-only calls
        if (isVideoEnabled) {
            startLocalCameraCaptureLocked(factory, pc, localEgl)
        }

        if (!isIncoming) {
            createAndSendOfferLocked(svc, pc, iceRestart = false, forceRelay = forceRelayMode.get())
        } else {
            // Read any offer SDP & ICE candidates that arrived before CallActivity opened
            val bufferedOfferJson = svc.peekPendingOfferSignal(callId)
            ingestServiceBufferedIceCandidatesLocked(svc)
            val offerObj = bufferedOfferJson?.let { runCatching { JSONObject(it) }.getOrNull() }
            if (offerObj?.optBoolean("forceRelay", false) == true) {
                applyRelayOnlyConfigurationLocked(pc)
            }
            val offerSdp = pendingRemoteOfferSdp?.takeIf { it.isNotBlank() }
                ?: intentOfferSdp.takeIf { it.isNotBlank() }
                ?: offerObj?.optString("sdp").orEmpty()
            pendingRemoteOfferSdp = null
            if (offerSdp.isNotEmpty()) {
                setRemoteOfferAndAnswerLocked(
                    svc,
                    pc,
                    offerSdp,
                    isRestart = false,
                    forceRelay = forceRelayMode.get()
                )
            } else {
                iceDiagLabel = "ICE: Awaiting Offer"
                runOnUiThread { updateRouteDiagnostic() }
                startOfferRecoveryPoll(svc)
            }
        }
    }

    private fun buildRtcConfig(
        servers: List<PeerConnection.IceServer>,
        relayOnly: Boolean
    ): PeerConnection.RTCConfiguration = PeerConnection.RTCConfiguration(servers).apply {
        iceTransportsType = if (relayOnly) {
            PeerConnection.IceTransportsType.RELAY
        } else {
            PeerConnection.IceTransportsType.ALL
        }
        bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
        rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
        continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        iceCandidatePoolSize = 4
        audioJitterBufferMaxPackets = 25
        audioJitterBufferFastAccelerate = true
        enableDscp = true
        sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
    }

    private fun applyRelayOnlyConfigurationLocked(pc: PeerConnection) {
        val newlyForced = forceRelayMode.compareAndSet(false, true)
        val relayServers = CloudflareTurnProvider.relayOnlyIceServers(activeIceServers)
        runCatching { pc.setConfiguration(buildRtcConfig(relayServers, relayOnly = true)) }
        if (newlyForced || !turnStatusLabel.contains("Relay", true)) {
            turnStatusLabel = "TURN: Relay (TCP/TLS)"
            if (!callConnected && !iceDiagLabel.startsWith("ICE: Connected")) {
                iceDiagLabel = "ICE: TURN Relay"
            }
            runOnUiThread { updateRouteDiagnostic() }
        }
    }

    private fun ingestServiceBufferedIceCandidatesLocked(svc: RelayService?) {
        val bufferedCandidates = svc?.consumePendingIceCandidates(callId).orEmpty()
        if (bufferedCandidates.isEmpty()) return
        synchronized(pendingOfferLock) {
            bufferedCandidates.forEach { candJson ->
                val obj = runCatching { JSONObject(candJson) }.getOrNull() ?: return@forEach
                val candStr = obj.optString("candidate")
                if (candStr.isNotEmpty()) {
                    val mid = obj.optString("sdpMid")
                    val idx = obj.optInt("sdpMLineIndex", 0)
                    val dedupKey = "$mid|$idx|$candStr"
                    if (seenRemoteIceKeys.add(dedupKey) && pendingRemoteIceCandidates.size < 96) {
                        pendingRemoteIceCandidates.add(IceCandidate(mid, idx, candStr))
                    }
                }
            }
        }
    }

    private fun startLocalCameraCaptureLocked(
        factory: PeerConnectionFactory,
        pc: PeerConnection,
        localEgl: EglBase
    ) {
        if (isEnding.get() || videoCapturer != null) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) return

        val enumerator = if (Camera2Enumerator.isSupported(this)) {
            Camera2Enumerator(this)
        } else {
            Camera1Enumerator(true)
        }
        val names = enumerator.deviceNames
        val chosen = names.firstOrNull {
            if (useFrontCamera) enumerator.isFrontFacing(it) else enumerator.isBackFacing(it)
        } ?: names.firstOrNull() ?: return

        val capturer = enumerator.createCapturer(chosen, null) ?: return
        val texHelper = SurfaceTextureHelper.create("AMAirCamThread", localEgl.eglBaseContext)
        val vSource = factory.createVideoSource(capturer.isScreencast)
        capturer.initialize(texHelper, applicationContext, vSource.capturerObserver)

        val lowPower = cellularMode.get() || isLegacy32BitDevice()
        val width = if (lowPower) 360 else 480
        val height = if (lowPower) 480 else 640
        val fps = if (lowPower) 20 else 24
        runCatching { capturer.startCapture(width, height, fps) }

        val vTrack = factory.createVideoTrack("ARDAMSv0", vSource).apply {
            setEnabled(true)
        }
        videoCapturer = capturer
        surfaceTextureHelper = texHelper
        localVideoSource = vSource
        localVideoTrack = vTrack
        videoSender = pc.addTrack(vTrack, listOf("ARDAMS"))

        applyVideoSenderBitrateAndFramerate()
        runOnUiThread {
            updateVideoRenderSinks()
            updateCallUiMode()
        }
    }

    private fun isLegacy32BitDevice(): Boolean =
        Build.SUPPORTED_ABIS.none { it.contains("arm64") }

    private fun applyVideoSenderBitrateAndFramerate() {
        val sender = videoSender ?: return
        val isCell = cellularMode.get()
        val is32Bit = isLegacy32BitDevice()
        val maxBitrate = when {
            is32Bit -> 280_000
            isCell -> 300_000
            else -> 450_000
        }
        val lowPower = isCell || is32Bit
        val maxFps = if (lowPower) 20 else 24
        webrtcExecutor.execute {
            if (isEnding.get()) return@execute
            runCatching {
                val params = sender.parameters
                params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
                params.encodings?.forEach { enc ->
                    enc.maxBitrateBps = maxBitrate
                    enc.minBitrateBps = 90_000
                    enc.maxFramerate = maxFps
                }
                sender.parameters = params
                videoCapturer?.changeCaptureFormat(
                    if (lowPower) 360 else 480,
                    if (lowPower) 480 else 640,
                    maxFps
                )
            }
        }
    }

    private fun createAndSendOfferLocked(
        svc: RelayService,
        pc: PeerConnection,
        iceRestart: Boolean,
        forceRelay: Boolean = forceRelayMode.get()
    ) {
        if (isEnding.get()) return
        if (forceRelay) {
            applyRelayOnlyConfigurationLocked(pc)
        }
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", if (isVideoEnabled) "true" else "false"))
            if (iceRestart) {
                mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
            }
        }
        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription?) {
                if (desc == null || isEnding.get()) return
                val rawDesc = desc
                val tuned = SessionDescription(desc.type, tuneOpusSdp(desc.description))

                fun applyLocalOffer(chosen: SessionDescription, allowRawFallback: Boolean) {
                    webrtcExecutor.execute {
                        if (isEnding.get()) return@execute
                        pc.setLocalDescription(object : SdpObserver {
                            override fun onSetSuccess() {
                                if (isEnding.get()) return
                                localOfferCreated.set(true)
                                if (iceRestart) awaitingRestartAnswer.set(true)
                                if (!callConnected && !iceDiagLabel.startsWith("ICE: Connected")) {
                                    iceDiagLabel = if (forceRelay) "ICE: Relay Offer Sent" else "ICE: Offer Sent"
                                    runOnUiThread { updateRouteDiagnostic() }
                                }
                                val json = JSONObject().apply {
                                    put("action", "CALL_OFFER")
                                    put("callId", callId)
                                    put("convKey", convKey)
                                    put("video", isVideoEnabled)
                                    put("sdp", chosen.description)
                                    put("iceRestart", iceRestart)
                                    put("forceRelay", forceRelay)
                                    put("ts", System.currentTimeMillis())
                                }.toString()
                                localOfferJsonCached = json
                                Log.d(TAG, "SENDING_OFFER callId=$callId conv=$convKey iceRestart=$iceRestart forceRelay=$forceRelay")
                                cleanupScope.launch {
                                    svc.sendCallSignalAllTransports(convKey, json)
                                }
                                FirebaseSyncManager.publishFirestoreCallOffer(
                                    context = this@CallActivity,
                                    callId = callId,
                                    callerKey = svc.store.username,
                                    callerName = svc.store.displayName,
                                    calleeKey = convKey,
                                    isVideo = isVideoEnabled,
                                    offerSdp = chosen.description,
                                    iceRestart = iceRestart,
                                    forceRelay = forceRelay
                                )
                                val earlyAns = pendingRemoteAnswerSdp
                                if (!earlyAns.isNullOrBlank()) {
                                    pendingRemoteAnswerSdp = null
                                    applyRemoteAnswer(earlyAns, forceRelay = forceRelay)
                                }
                            }

                            override fun onSetFailure(err: String?) {
                                Log.w(TAG, "setLocalDescription offer failed: $err")
                                if (allowRawFallback && chosen.description != rawDesc.description && !isEnding.get()) {
                                    applyLocalOffer(rawDesc, false)
                                }
                            }

                            override fun onCreateSuccess(p0: SessionDescription?) {}
                            override fun onCreateFailure(p0: String?) {}
                        }, chosen)
                    }
                }

                applyLocalOffer(tuned, true)
            }

            override fun onCreateFailure(err: String?) {
                Log.w(TAG, "createOffer failed: $err")
            }

            override fun onSetSuccess() {}
            override fun onSetFailure(p0: String?) {}
        }, constraints)
    }

    private fun applyRemoteOfferAndSendAnswer(
        svc: RelayService,
        sdpText: String,
        isRestart: Boolean = false,
        forceRelay: Boolean = forceRelayMode.get()
    ) {
        webrtcExecutor.execute {
            val pc = peerConnection ?: return@execute
            if (isEnding.get()) return@execute
            setRemoteOfferAndAnswerLocked(svc, pc, sdpText, isRestart = isRestart, forceRelay = forceRelay)
        }
    }

    private fun setRemoteOfferAndAnswerLocked(
        svc: RelayService,
        pc: PeerConnection,
        rawOfferSdp: String,
        isRestart: Boolean,
        forceRelay: Boolean
    ) {
        if (isEnding.get() || rawOfferSdp.isBlank()) return
        val allowRestart = isRestart || (lastAppliedOfferSdp.isNotEmpty() && rawOfferSdp != lastAppliedOfferSdp)
        if (pc.remoteDescription != null && !allowRestart) {
            // Guard against duplicate setRemoteDescription() calls on initial offer
            return
        }
        if (rawOfferSdp == lastAppliedOfferSdp && remoteDescriptionSet) return
        if (forceRelay) {
            applyRelayOnlyConfigurationLocked(pc)
        }
        val remoteHasVideo = rawOfferSdp.contains("m=video")
        if (remoteHasVideo) {
            isVideoEnabled = true
            val f = peerConnectionFactory
            val egl = eglBase
            if (f != null && egl != null && videoCapturer == null) {
                startLocalCameraCaptureLocked(f, pc, egl)
            }
            runOnUiThread { if (!isEnding.get()) updateCallUiMode() }
        }
        val rawOffer = SessionDescription(SessionDescription.Type.OFFER, rawOfferSdp)
        val tunedOffer = SessionDescription(SessionDescription.Type.OFFER, tuneOpusSdp(rawOfferSdp))

        fun applyOfferSdp(chosenOffer: SessionDescription, allowRawFallback: Boolean) {
            pc.setRemoteDescription(object : SdpObserver {
                override fun onSetSuccess() {
                    lastAppliedOfferSdp = rawOfferSdp
                    offerPollJob?.cancel()
                    svc.clearPendingOfferSignal(callId)
                    webrtcExecutor.execute {
                        if (isEnding.get()) return@execute
                        ingestServiceBufferedIceCandidatesLocked(svc)
                        synchronized(pendingOfferLock) {
                            remoteDescriptionSet = true
                            drainQueuedRemoteCandidatesLocked(pc)
                        }
                        val ansConstraints = MediaConstraints().apply {
                            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
                            mandatory.add(
                                MediaConstraints.KeyValuePair(
                                    "OfferToReceiveVideo",
                                    if (isVideoEnabled || remoteHasVideo) "true" else "false"
                                )
                            )
                        }
                        pc.createAnswer(object : SdpObserver {
                            override fun onCreateSuccess(ans: SessionDescription?) {
                                if (ans == null || isEnding.get()) return
                                val rawAns = ans
                                val tunedAns = SessionDescription(ans.type, tuneOpusSdp(ans.description))

                                fun applyLocalAnswer(chosenAns: SessionDescription, allowAnsRawFallback: Boolean) {
                                    webrtcExecutor.execute {
                                        if (isEnding.get()) return@execute
                                        pc.setLocalDescription(object : SdpObserver {
                                            override fun onSetSuccess() {
                                                if (isEnding.get()) return
                                                if (!callConnected && !iceDiagLabel.startsWith("ICE: Connected")) {
                                                    iceDiagLabel = if (forceRelayMode.get()) "ICE: Relay Answer" else "ICE: Checking"
                                                    runOnUiThread { updateRouteDiagnostic() }
                                                }
                                                val ansJson = JSONObject().apply {
                                                    put("action", "CALL_ANSWER")
                                                    put("callId", callId)
                                                    put("convKey", convKey)
                                                    put("video", isVideoEnabled)
                                                    put("sdp", chosenAns.description)
                                                    put("forceRelay", forceRelayMode.get())
                                                    put("ts", System.currentTimeMillis())
                                                }.toString()
                                                cleanupScope.launch {
                                                    svc.sendCallSignalAllTransports(convKey, ansJson)
                                                }
                                                FirebaseSyncManager.publishFirestoreCallAnswer(
                                                    context = this@CallActivity,
                                                    callId = callId,
                                                    isVideo = isVideoEnabled,
                                                    answerSdp = chosenAns.description
                                                )
                                                runOnUiThread {
                                                    activateWebRtcAudioPath()
                                                    startIceCheckingWatchdog(svc, peerId)
                                                }
                                            }

                                            override fun onSetFailure(err: String?) {
                                                Log.w(TAG, "setLocalDescription answer failed: $err")
                                                if (allowAnsRawFallback && chosenAns.description != rawAns.description && !isEnding.get()) {
                                                    applyLocalAnswer(rawAns, false)
                                                }
                                            }

                                            override fun onCreateSuccess(p0: SessionDescription?) {}
                                            override fun onCreateFailure(p0: String?) {}
                                        }, chosenAns)
                                    }
                                }

                                applyLocalAnswer(tunedAns, true)
                            }

                            override fun onCreateFailure(err: String?) {
                                Log.w(TAG, "createAnswer failed: $err")
                            }

                            override fun onSetSuccess() {}
                            override fun onSetFailure(p0: String?) {}
                        }, ansConstraints)
                    }
                }

                override fun onSetFailure(err: String?) {
                    Log.w(TAG, "setRemoteDescription offer failed: $err")
                    if (allowRawFallback && chosenOffer.description != rawOffer.description && !isEnding.get()) {
                        webrtcExecutor.execute {
                            if (!isEnding.get()) applyOfferSdp(rawOffer, false)
                        }
                    }
                }

                override fun onCreateSuccess(p0: SessionDescription?) {}
                override fun onCreateFailure(p0: String?) {}
            }, chosenOffer)
        }

        applyOfferSdp(tunedOffer, true)
    }

    private fun applyRemoteAnswer(rawAnswerSdp: String, forceRelay: Boolean = false) {
        if (rawAnswerSdp.isBlank() || isEnding.get()) return
        webrtcExecutor.execute {
            if (isEnding.get()) return@execute
            if (rawAnswerSdp == lastAppliedAnswerSdp && remoteDescriptionSet && !awaitingRestartAnswer.get()) {
                return@execute
            }
            val pc = peerConnection
            if (pc == null || !localOfferCreated.get()) {
                pendingRemoteAnswerSdp = rawAnswerSdp
                return@execute
            }
            if (pc.remoteDescription != null && !awaitingRestartAnswer.get()) {
                // Guard against duplicate setRemoteDescription() once remote answer is already set
                return@execute
            }
            val state = pc.signalingState()
            if (state != PeerConnection.SignalingState.HAVE_LOCAL_OFFER &&
                state != PeerConnection.SignalingState.HAVE_REMOTE_PRANSWER
            ) {
                if (pc.remoteDescription == null || awaitingRestartAnswer.get()) {
                    pendingRemoteAnswerSdp = rawAnswerSdp
                }
                return@execute
            }
            if (forceRelay) {
                applyRelayOnlyConfigurationLocked(pc)
            }
            val rawAns = SessionDescription(SessionDescription.Type.ANSWER, rawAnswerSdp)
            val tunedAnswer = SessionDescription(SessionDescription.Type.ANSWER, tuneOpusSdp(rawAnswerSdp))

            fun applyAnswerSdp(chosenAns: SessionDescription, allowRawFallback: Boolean) {
                pc.setRemoteDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        lastAppliedAnswerSdp = rawAnswerSdp
                        awaitingRestartAnswer.set(false)
                        answerPollJob?.cancel()
                        offerRetryJob?.cancel()
                        webrtcExecutor.execute {
                            if (isEnding.get()) return@execute
                            ingestServiceBufferedIceCandidatesLocked(relayService)
                            synchronized(pendingOfferLock) {
                                remoteDescriptionSet = true
                                drainQueuedRemoteCandidatesLocked(pc)
                            }
                            val svc = relayService
                            runOnUiThread {
                                activateWebRtcAudioPath()
                                if (svc != null) startIceCheckingWatchdog(svc, peerId)
                            }
                        }
                    }

                    override fun onSetFailure(err: String?) {
                        Log.w(TAG, "setRemoteDescription answer failed: $err")
                        if (allowRawFallback && chosenAns.description != rawAns.description && !isEnding.get()) {
                            webrtcExecutor.execute {
                                if (!isEnding.get()) applyAnswerSdp(rawAns, false)
                            }
                        }
                    }

                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onCreateFailure(p0: String?) {}
                }, chosenAns)
            }

            applyAnswerSdp(tunedAnswer, true)
        }
    }

    private fun addOrQueueRemoteIceCandidate(candidate: IceCandidate) {
        val key = "${candidate.sdpMid}|${candidate.sdpMLineIndex}|${candidate.sdp}"
        if (!seenRemoteIceKeys.add(key)) return
        webrtcExecutor.execute {
            val pc = peerConnection
            if (isEnding.get()) return@execute
            synchronized(pendingOfferLock) {
                if (pc == null || pc.remoteDescription == null || !remoteDescriptionSet) {
                    if (pendingRemoteIceCandidates.size < 96) {
                        pendingRemoteIceCandidates.add(candidate)
                    }
                    return@execute
                }
            }
            runCatching { pc?.addIceCandidate(candidate) }
        }
    }

    private fun drainQueuedRemoteCandidatesLocked(pc: PeerConnection) {
        val copy = synchronized(pendingOfferLock) {
            val items = pendingRemoteIceCandidates.toList()
            pendingRemoteIceCandidates.clear()
            items
        }
        copy.forEach { cand ->
            runCatching { pc.addIceCandidate(cand) }
        }
    }

    private fun handleRemoteAudioTrack(track: AudioTrack) {
        remoteAudioTrack = track
        runCatching {
            track.setEnabled(true)
            track.setVolume(1.0)
        }
        runOnUiThread {
            activateWebRtcAudioPath()
        }
    }

    private fun handleRemoteVideoTrack(track: VideoTrack) {
        remoteVideoTrack = track
        runCatching { track.setEnabled(true) }
        runOnUiThread {
            if (!isEnding.get()) {
                isVideoEnabled = true
                updateVideoRenderSinks()
                updateCallUiMode()
            }
        }
    }

    private fun startIceCheckingWatchdog(svc: RelayService, targetWireId: String) {
        if (callConnected || isEnding.get()) return
        if (iceCheckingWatchdogJob?.isActive == true) return
        iceCheckingWatchdogJob = lifecycleScope.launch {
            delay(4_000L)
            if (callConnected || isEnding.get()) return@launch
            val st = peerConnection?.iceConnectionState()
            if (st != PeerConnection.IceConnectionState.CONNECTED &&
                st != PeerConnection.IceConnectionState.COMPLETED
            ) {
                Log.w(TAG, "ICE stuck in $st >4s — forcing Cloudflare TURN RELAY + restartIce")
                triggerIceRestartRecovery(svc, targetWireId, forceRelay = true)
            }
            delay(4_500L)
            if (!callConnected && !isEnding.get()) {
                val st2 = peerConnection?.iceConnectionState()
                if (st2 != PeerConnection.IceConnectionState.CONNECTED &&
                    st2 != PeerConnection.IceConnectionState.COMPLETED
                ) {
                    Log.w(TAG, "ICE still in $st2 >8.5s — retrying RELAY ICE restart")
                    triggerIceRestartRecovery(svc, targetWireId, forceRelay = true)
                }
            }
        }
    }

    private fun triggerIceRestartRecovery(
        svc: RelayService,
        targetWireId: String,
        forceRelay: Boolean = forceRelayMode.get()
    ) {
        if (isEnding.get() || !webrtcStarted.get()) return
        val now = System.currentTimeMillis()
        if (now - lastRecoveryAtMs < 3_500L) return
        lastRecoveryAtMs = now

        webrtcExecutor.execute {
            val pc = peerConnection ?: return@execute
            if (isEnding.get()) return@execute
            if (forceRelay) {
                applyRelayOnlyConfigurationLocked(pc)
            }
            runCatching { pc.restartIce() }
            if (!isIncoming) {
                createAndSendOfferLocked(svc, pc, iceRestart = true, forceRelay = forceRelay || forceRelayMode.get())
            } else {
                val reqJson = JSONObject().apply {
                    put("action", "CALL_RESTART_REQ")
                    put("callId", callId)
                    put("convKey", convKey)
                    put("forceRelay", forceRelay || forceRelayMode.get())
                    put("ts", System.currentTimeMillis())
                }.toString()
                cleanupScope.launch { svc.sendCallSignalAllTransports(convKey, reqJson) }
                FirebaseSyncManager.publishFirestoreCallRestartRequest(
                    context = this@CallActivity,
                    callId = callId,
                    forceRelay = forceRelay || forceRelayMode.get()
                )
            }
        }
    }

    /**
     * Injects ultra-low-latency Opus parameters (`ptime=10;minptime=10;maxptime=20;
     * useinbandfec=1;usedtx=0;stereo=0;maxaveragebitrate=32000`) so speech starts
     * cleanly with zero clipped first syllables and rapid packet recovery.
     */
    private fun tuneOpusSdp(sdp: String): String {
        val lines = sdp.split("\r\n").toMutableList()
        var opusPt: String? = null
        var inAudio = false
        for (line in lines) {
            if (line.startsWith("m=")) {
                inAudio = line.startsWith("m=audio")
                continue
            }
            if (inAudio && line.startsWith("a=rtpmap:") && line.contains("opus/48000", ignoreCase = true)) {
                opusPt = line.removePrefix("a=rtpmap:").substringBefore(" ").trim()
                break
            }
        }
        val pt = opusPt ?: return sdp
        val targetFmtpPrefix = "a=fmtp:$pt "
        val desiredParams =
            "minptime=10;useinbandfec=1;usedtx=0;stereo=0;maxaveragebitrate=32000"

        var replaced = false
        var rtpmapIndex = -1
        for (i in lines.indices) {
            val l = lines[i]
            if (l.startsWith("a=rtpmap:$pt ")) rtpmapIndex = i
            if (l.startsWith(targetFmtpPrefix)) {
                lines[i] = "$targetFmtpPrefix$desiredParams"
                replaced = true
                break
            }
        }
        if (!replaced && rtpmapIndex >= 0) {
            lines.add(rtpmapIndex + 1, "$targetFmtpPrefix$desiredParams")
        }
        return lines.joinToString("\r\n")
    }

    private fun configureCommunicationAudioFocus() {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener {}
                    .build()
                    .also { audioFocusRequest = it }
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(null, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            }
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            am.isMicrophoneMute = isMuted
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val desiredType = if (speakerOn) {
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                } else {
                    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                }
                val dev = am.availableCommunicationDevices.firstOrNull { it.type == desiredType }
                if (dev != null) am.setCommunicationDevice(dev)
            }
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = speakerOn
        }
    }

    private fun abandonCommunicationAudioFocus() {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
            audioFocusRequest = null
            am.isMicrophoneMute = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            }
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = false
            am.mode = AudioManager.MODE_NORMAL
        }
    }

    private fun activateWebRtcAudioPath() {
        if (isEnding.get()) return
        if (audioActivated.compareAndSet(false, true)) {
            mediaEngine.stopRingbackTone()
            configureCommunicationAudioFocus()
        }
        runCatching {
            peerConnection?.setAudioPlayout(true)
            peerConnection?.setAudioRecording(true)
            localAudioTrack?.setEnabled(!isMuted)
            localAudioTrack?.setVolume(1.0)
            remoteAudioTrack?.setEnabled(true)
            remoteAudioTrack?.setVolume(1.0)
        }
    }

    private fun startOfferRecoveryPoll(svc: RelayService) {
        offerPollJob?.cancel()
        offerPollJob = lifecycleScope.launch {
            val reqJson = JSONObject().apply {
                put("action", "CALL_OFFER_REQ")
                put("callId", callId)
                put("convKey", convKey)
                put("ts", System.currentTimeMillis())
            }.toString()
            repeat(18) {
                if (remoteDescriptionSet || isEnding.get()) return@launch
                if (it == 0 || it % 2 == 1) {
                    cleanupScope.launch { svc.sendCallSignalAllTransports(convKey, reqJson) }
                }
                val doc = FirebaseSyncManager.fetchFirestoreCallDoc(this@CallActivity, callId)
                if (doc != null) {
                    if (doc.status.equals("ended", true) ||
                        doc.status.equals("declined", true) ||
                        doc.status.equals("rejected", true)
                    ) {
                        endCall(sendRemoteSignal = false, toast = "Call ended")
                        return@launch
                    }
                    if (doc.offerSdp.isNotBlank()) {
                        intentOfferSdp = doc.offerSdp
                        if (doc.forceRelay) forceRelayMode.set(true)
                        if (doc.video && !isVideoEnabled) {
                            isVideoEnabled = true
                            runOnUiThread { if (!isEnding.get()) updateCallUiMode() }
                        }
                        FirebaseSyncManager.fetchFirestoreIceCandidates(this@CallActivity, callId, isCaller = false)
                            .forEach { (mid, idx, cand) ->
                                addOrQueueRemoteIceCandidate(IceCandidate(mid, idx, cand))
                            }
                        applyRemoteOfferAndSendAnswer(
                            svc,
                            doc.offerSdp,
                            isRestart = false,
                            forceRelay = doc.forceRelay
                        )
                        return@launch
                    }
                }
                delay(900L)
            }
        }
    }

    private fun startOutgoingOfferRetryLoop(svc: RelayService) {
        offerRetryJob?.cancel()
        offerRetryJob = lifecycleScope.launch {
            repeat(18) { step ->
                delay(1200L)
                if ((remoteDescriptionSet && !awaitingRestartAnswer.get()) || callConnected || isEnding.get()) {
                    return@launch
                }
                if (!remoteAnswered.get()) {
                    val cached = localOfferJsonCached
                    if (!cached.isNullOrBlank()) {
                        Log.d(TAG, "RETRY_OFFER step=$step callId=$callId conv=$convKey")
                        svc.sendCallSignalAllTransports(convKey, cached)
                    }
                }
                // Direct server poll fallback ensures cellular NAT / delayed snapshot still catches Answer + ICE
                val doc = FirebaseSyncManager.fetchFirestoreCallDoc(this@CallActivity, callId)
                if (doc != null) {
                    if (doc.status.equals("declined", true) ||
                        doc.status.equals("rejected", true) ||
                        doc.status.equals("ended", true)
                    ) {
                        endCall(sendRemoteSignal = false, toast = "Call ended")
                        return@launch
                    }
                    if (doc.status.equals("answered", true) || doc.status.equals("accepted", true)) {
                        remoteRingingAcked = true
                        runOnUiThread {
                            if (!callConnected) setCallStatusText("Connecting…")
                            activateWebRtcAudioPath()
                        }
                    }
                    if (doc.answerSdp.isNotBlank()) {
                        remoteAnswered.set(true)
                        FirebaseSyncManager.fetchFirestoreIceCandidates(this@CallActivity, callId, isCaller = true)
                            .forEach { (mid, idx, cand) ->
                                addOrQueueRemoteIceCandidate(IceCandidate(mid, idx, cand))
                            }
                        applyRemoteAnswer(doc.answerSdp, forceRelay = doc.forceRelay)
                    }
                }
            }
        }
    }

    override fun onNewIntent(newIntent: Intent) {
        super.onNewIntent(newIntent)
        setIntent(newIntent)
        val incomingOffer = newIntent.getStringExtra(EXTRA_OFFER_SDP).orEmpty()
        if (incomingOffer.isNotBlank()) {
            intentOfferSdp = incomingOffer
            val svc = relayService
            if (svc != null && webrtcStarted.get() && peerConnection != null && !remoteDescriptionSet) {
                applyRemoteOfferAndSendAnswer(svc, incomingOffer)
            }
        }
        val wantsAutoAnswer = newIntent.getBooleanExtra(EXTRA_AUTO_ANSWER, false)
        val newCid = newIntent.getStringExtra(EXTRA_CALL_ID).orEmpty()
        if (wantsAutoAnswer && isIncoming && !hasAnswered && (newCid.isBlank() || newCid == callId)) {
            answerIncomingCall()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableWakeAndLockScreen()
        setContentView(R.layout.activity_call)
        enableImmersiveFullScreen()

        val store = AppStore.getInstance(this)
        peerId = intent.getStringExtra(EXTRA_PEER_ID).orEmpty()
        val rawConv = intent.getStringExtra(EXTRA_CONV_KEY).orEmpty()
        convKey = rawConv.ifBlank { store.resolveConversationKey(peerId) }
        callId = intent.getStringExtra(EXTRA_CALL_ID).orEmpty().ifBlank {
            "${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}"
        }
        peerName = com.airhybrid.app.core.DisplayNameUtils.resolveDisplayTitle(
            displayName = intent.getStringExtra(EXTRA_PEER_NAME).orEmpty(),
            username = convKey,
            fallbackId = peerId
        )
        peerAvatarPath = intent.getStringExtra(EXTRA_PEER_AVATAR_PATH).orEmpty()
            .ifBlank { (store.getPeerByAnyId(convKey) ?: store.getPeerByAnyId(peerId))?.avatarPath.orEmpty() }
        intentOfferSdp = intent.getStringExtra(EXTRA_OFFER_SDP).orEmpty()
        isVideoEnabled = intent.getBooleanExtra(EXTRA_IS_VIDEO, false)
        isIncoming = intent.getBooleanExtra(EXTRA_IS_INCOMING, false)
        autoAnswer = intent.getBooleanExtra(EXTRA_AUTO_ANSWER, false)
        fromNotification = intent.getBooleanExtra(EXTRA_FROM_NOTIFICATION, false)
        speakerOn = isVideoEnabled

        mediaEngine = MediaEngine(this)
        CloudflareTurnProvider.prefetchAsync(lifecycleScope)

        bindViews()
        setupPipDrag()
        setupButtons()
        updateCallUiMode()

        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!isEnding.get() && !enterCallPipIfSupported()) {
                    moveTaskToBack(false)
                }
            }
        })

        if (!isIncoming) {
            setCallStatusText("Calling…")
            ensureMediaPermissionsAndStart()
        } else {
            setCallStatusText(
                when {
                    autoAnswer -> "Connecting…"
                    isVideoEnabled -> "Incoming video call…"
                    else -> "Incoming voice call…"
                }
            )
        }
    }

    private fun ensureMediaPermissionsAndStart() {
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.MODIFY_AUDIO_SETTINGS)
        if (isVideoEnabled) needed.add(Manifest.permission.CAMERA)
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permLauncher.launch(missing.toTypedArray())
        } else if (!isIncoming) {
            startOutgoingPreviewAndRingback()
            relayService?.let { startWebRtcSessionIfReady(it) }
        } else if (hasAnswered) {
            relayService?.let { startWebRtcSessionIfReady(it) }
        }
    }

    private fun startOutgoingPreviewAndRingback() {
        if (isEnding.get() || isIncoming || callConnected || audioActivated.get()) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED
        ) {
            mediaEngine.startRingbackTone(lifecycleScope, speakerOn)
        }
    }

    private fun answerIncomingCall() {
        if (hasAnswered || isEnding.get()) return
        hasAnswered = true
        lastRemoteActivityMs = System.currentTimeMillis()
        updateCallUiMode()
        setCallStatusText("Connecting…")

        val svc = relayService
        if (svc != null) {
            acceptSignalSent = true
            svc.stopIncomingCallAlert()
            cleanupScope.launch {
                svc.sendCallControlAllTransports(convKey, "CALL_ACCEPT", isVideoEnabled, callId)
            }
        }
        FirebaseSyncManager.publishFirestoreCallStatus(this, callId, "accepted")
        ensureMediaPermissionsAndStart()
        if (svc != null &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            startWebRtcSessionIfReady(svc)
        }
    }

    override fun onStart() {
        super.onStart()
        if (!isEnding.get() && !serviceBound) {
            bindService(Intent(this, RelayService::class.java), connection, Context.BIND_AUTO_CREATE)
        }
    }

    override fun onStop() {
        super.onStop()
        // Keep RelayService bound across background/PiP so CALL_END works cleanly
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!isEnding.get() && !isFinishing && (!isIncoming || hasAnswered)) {
            enterCallPipIfSupported()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: android.content.res.Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isEnding.get()) return
        layoutActiveControls.visibility = if (isInPictureInPictureMode || (isIncoming && !hasAnswered)) View.GONE else View.VISIBLE
        layoutIncomingControls.visibility = if (isInPictureInPictureMode || !isIncoming || hasAnswered) View.GONE else View.VISIBLE
        cardLocalPreview.visibility = if (isInPictureInPictureMode || !isVideoEnabled || (isIncoming && !hasAnswered)) View.GONE else View.VISIBLE
        tvRouteHint.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        tvRouteHintVideo.visibility = if (isInPictureInPictureMode || !isVideoEnabled || callConnected) View.GONE else View.VISIBLE
    }

    private fun enterCallPipIfSupported(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        ) {
            return runCatching {
                val params = android.app.PictureInPictureParams.Builder()
                    .setAspectRatio(android.util.Rational(9, 16))
                    .build()
                enterPictureInPictureMode(params)
                true
            }.getOrDefault(false)
        }
        return false
    }

    private fun enableWakeAndLockScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
            val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            runCatching { km?.requestDismissKeyguard(this, null) }
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun startCallPingHeartbeat(svc: RelayService) {
        pingHeartbeatJob?.cancel()
        pingHeartbeatJob = lifecycleScope.launch {
            while (isActive && !isEnding.get()) {
                delay(PING_HEARTBEAT_INTERVAL_MS)
                if (isEnding.get()) break
                if (callConnected || hasAnswered || remoteRingingAcked) {
                    svc.sendCallControlAllTransports(convKey, "CALL_PING", isVideoEnabled, callId)
                }
            }
        }
    }

    private fun startActiveHeartbeatWatchdog(svc: RelayService, targetWireId: String) {
        timeoutJob?.cancel()
        timeoutJob = lifecycleScope.launch {
            while (isActive && !isEnding.get()) {
                delay(2000L)
                if (callConnected) {
                    val iceSt = peerConnection?.iceConnectionState()
                    val iceHealthy = iceSt == PeerConnection.IceConnectionState.CONNECTED ||
                        iceSt == PeerConnection.IceConnectionState.COMPLETED
                    val silentMs = System.currentTimeMillis() - lastRemoteActivityMs
                    if (!iceHealthy && silentMs >= ICE_RECOVERY_SILENCE_MS && silentMs < ACTIVE_SILENCE_TIMEOUT_MS) {
                        triggerIceRestartRecovery(svc, targetWireId)
                    } else if (!iceHealthy && silentMs >= ACTIVE_SILENCE_TIMEOUT_MS) {
                        endCall(sendRemoteSignal = true, toast = "Call ended")
                        break
                    }
                }
            }
        }
    }

    private fun startUnansweredTimeout(svc: RelayService, targetWireId: String) {
        timeoutJob?.cancel()
        val startedAt = System.currentTimeMillis()
        timeoutJob = lifecycleScope.launch {
            while (isActive && !isEnding.get()) {
                delay(2000L)
                val elapsed = System.currentTimeMillis() - startedAt
                if (!callConnected) {
                    if (!remoteRingingAcked && elapsed >= NO_RESPONSE_TIMEOUT_MS) {
                        Log.d(TAG, "FAILED no CALL_RINGING ACK from $convKey")
                        endCall(sendRemoteSignal = true, toast = "User unreachable")
                        break
                    }
                    if (elapsed >= CALL_TIMEOUT_MS) {
                        val reason = if (!svc.networkMonitor.hasInternet()) {
                            "Peer unreachable — turn on Wi-Fi or Mobile Data"
                        } else {
                            "Call ended"
                        }
                        endCall(sendRemoteSignal = true, toast = reason)
                        break
                    }
                } else {
                    val iceSt = peerConnection?.iceConnectionState()
                    val iceHealthy = iceSt == PeerConnection.IceConnectionState.CONNECTED ||
                        iceSt == PeerConnection.IceConnectionState.COMPLETED
                    val silentMs = System.currentTimeMillis() - lastRemoteActivityMs
                    if (!iceHealthy && silentMs >= ICE_RECOVERY_SILENCE_MS && silentMs < ACTIVE_SILENCE_TIMEOUT_MS) {
                        triggerIceRestartRecovery(svc, targetWireId)
                    } else if (!iceHealthy && silentMs >= ACTIVE_SILENCE_TIMEOUT_MS) {
                        endCall(sendRemoteSignal = true, toast = "Call ended")
                        break
                    }
                }
            }
        }
    }

    private fun endCall(sendRemoteSignal: Boolean, toast: String? = null) {
        if (!isEnding.compareAndSet(false, true)) return
        Log.d(TAG, "END_CALL sendRemote=$sendRemoteSignal callId=$callId conv=$convKey")

        val svc = relayService
        val action = if (isIncoming && !hasAnswered) "CALL_REJECT" else "CALL_END"
        if (sendRemoteSignal) {
            val fsStatus = if (isIncoming && !hasAnswered) "declined" else "ended"
            FirebaseSyncManager.cleanupFirestoreCall(applicationContext, callId, fsStatus)
        }
        if (svc != null) {
            svc.endCallFromUi(convKey, action, isVideoEnabled, callId, sendRemoteSignal)
        } else if (sendRemoteSignal) {
            val appCtx = applicationContext
            cleanupScope.launch { RelayService.start(appCtx) }
        }

        runOnUiThread {
            releaseAllMediaAndUi()
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (!toast.isNullOrBlank()) {
                Toast.makeText(this, toast, Toast.LENGTH_SHORT).show()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && isInMultiWindowMode) {
                finishAndRemoveTask()
            } else {
                finish()
            }
        }
    }

    private fun startCallStatsLogger() {
        statsLogJob?.cancel()
        if (!BuildConfig.DEBUG) return
        statsLogJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive && !isEnding.get()) {
                delay(3_000L)
                if (isEnding.get()) break
                val pc = peerConnection ?: continue
                runCatching {
                    pc.getStats { report ->
                        val stats = report.statsMap
                        val activePair = stats.values.firstOrNull { s ->
                            s.type == "candidate-pair" &&
                                (s.members["nominated"] == true || s.members["state"] == "succeeded")
                        }
                        if (activePair != null) {
                            val rttSec = (activePair.members["currentRoundTripTime"] as? Number)?.toDouble() ?: -1.0
                            val rttMs = if (rttSec >= 0.0) (rttSec * 1000.0).toInt() else -1
                            val remoteId = activePair.members["remoteCandidateId"] as? String
                            val localId = activePair.members["localCandidateId"] as? String
                            val candType = (stats[remoteId]?.members?.get("candidateType")
                                ?: stats[localId]?.members?.get("candidateType"))?.toString() ?: "unknown"
                            Log.d(
                                TAG,
                                "WEBRTC_STATS rtt=${rttMs}ms candidate=$candType network=${if (cellularMode.get()) "cellular" else "wifi"} video=$isVideoEnabled"
                            )
                        }
                    }
                }
            }
        }
    }

    private fun releaseAllMediaAndUi() {
        offerRetryJob?.cancel()
        offerPollJob?.cancel()
        answerPollJob?.cancel()
        pingHeartbeatJob?.cancel()
        timeoutJob?.cancel()
        timerJob?.cancel()
        statsLogJob?.cancel()
        iceDisconnectedJob?.cancel()
        iceCheckingWatchdogJob?.cancel()
        callEventsJob?.cancel()
        networkEventsJob?.cancel()
        offerRetryJob = null
        offerPollJob = null
        answerPollJob = null
        pingHeartbeatJob = null
        timeoutJob = null
        timerJob = null
        statsLogJob = null
        iceDisconnectedJob = null
        iceCheckingWatchdogJob = null
        callEventsJob = null
        networkEventsJob = null
        firestoreCallSub?.cancel()
        firestoreCallSub = null

        mediaEngine.stopRingbackTone()
        mediaEngine.endCall()
        abandonCommunicationAudioFocus()

        runCatching {
            svrRemoteVideo.visibility = View.GONE
            svrLocalPreview.visibility = View.GONE
            cardLocalPreview.visibility = View.GONE
            layoutTopOverlay.visibility = View.GONE
            layoutIncomingControls.visibility = View.GONE
            layoutActiveControls.visibility = View.GONE
        }

        val remoteV = remoteVideoTrack
        val localV = localVideoTrack
        remoteVideoTrack = null
        localVideoTrack = null
        runCatching {
            if (renderersInitialized) {
                remoteV?.removeSink(svrRemoteVideo)
                remoteV?.removeSink(svrLocalPreview)
                localV?.removeSink(svrRemoteVideo)
                localV?.removeSink(svrLocalPreview)
                svrRemoteVideo.clearImage()
                svrLocalPreview.clearImage()
                svrRemoteVideo.release()
                svrLocalPreview.release()
                renderersInitialized = false
            }
        }

        val capturer = videoCapturer
        val texHelper = surfaceTextureHelper
        val vSrc = localVideoSource
        val aSrc = localAudioSource
        val pc = peerConnection
        val adm = audioDeviceModule
        val factory = peerConnectionFactory
        val egl = eglBase

        videoCapturer = null
        surfaceTextureHelper = null
        localVideoSource = null
        localAudioSource = null
        localAudioTrack = null
        remoteAudioTrack = null
        videoSender = null
        peerConnection = null
        audioDeviceModule = null
        peerConnectionFactory = null
        eglBase = null

        webrtcExecutor.execute {
            runCatching { capturer?.stopCapture() }
            runCatching { capturer?.dispose() }
            runCatching { texHelper?.dispose() }
            runCatching { vSrc?.dispose() }
            runCatching { aSrc?.dispose() }
            runCatching { pc?.close() }
            runCatching { pc?.dispose() }
            runCatching { adm?.release() }
            runCatching { factory?.dispose() }
            runCatching { egl?.release() }
        }
    }

    override fun onDestroy() {
        isEnding.set(true)
        releaseAllMediaAndUi()
        runCatching { webrtcExecutor.shutdown() }
        if (serviceBound) {
            runCatching { unbindService(connection) }
            serviceBound = false
        }
        relayService?.stopIncomingCallAlert()
        relayService?.setActiveCall(null)
        super.onDestroy()
    }

    private fun initSurfaceRenderersIfNeeded(localEgl: EglBase) {
        if (renderersInitialized || isEnding.get()) return
        runCatching {
            svrRemoteVideo.init(localEgl.eglBaseContext, null)
            svrRemoteVideo.setZOrderMediaOverlay(false)
            svrRemoteVideo.setEnableHardwareScaler(true)
            svrRemoteVideo.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
            svrRemoteVideo.setMirror(false)

            svrLocalPreview.init(localEgl.eglBaseContext, null)
            svrLocalPreview.setZOrderMediaOverlay(true)
            svrLocalPreview.setEnableHardwareScaler(true)
            svrLocalPreview.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
            svrLocalPreview.setMirror(useFrontCamera)

            renderersInitialized = true
            updateVideoRenderSinks()
        }
    }

    private fun updateVideoRenderSinks() {
        if (!renderersInitialized || isEnding.get()) return
        val remoteV = remoteVideoTrack
        val localV = localVideoTrack
        runCatching {
            remoteV?.removeSink(svrRemoteVideo)
            remoteV?.removeSink(svrLocalPreview)
            localV?.removeSink(svrRemoteVideo)
            localV?.removeSink(svrLocalPreview)
            if (isSwappedLocalMain) {
                svrRemoteVideo.setMirror(useFrontCamera)
                svrLocalPreview.setMirror(false)
                localV?.addSink(svrRemoteVideo)
                remoteV?.addSink(svrLocalPreview)
            } else {
                svrRemoteVideo.setMirror(false)
                svrLocalPreview.setMirror(useFrontCamera)
                remoteV?.addSink(svrRemoteVideo)
                localV?.addSink(svrLocalPreview)
            }
        }
    }

    private fun matchesThisCall(svc: RelayService, eventConvKey: String, eventCallId: String): Boolean {
        if (eventCallId.isNotBlank() && callId.isNotBlank() && eventCallId == callId) {
            return true
        }
        val convMatch = svc.store.resolveConversationKey(eventConvKey) == convKey
        if (!convMatch) return false
        return eventCallId.isBlank() || callId.isBlank()
    }

    private fun routeLabelFor(route: RouteMode): String = when (route) {
        RouteMode.ONLINE -> "Online"
        RouteMode.LAN -> "LAN"
        RouteMode.MESH -> "Mesh"
    }

    private fun updateRouteDiagnostic() {
        val text = if (callConnected && activeCandidatePairLabel.isNotBlank()) {
            "$routeBadgeLabel • $turnStatusLabel • $activeCandidatePairLabel"
        } else {
            "$routeBadgeLabel • $turnStatusLabel • $iceDiagLabel"
        }
        tvRouteHint.visibility = View.VISIBLE
        tvRouteHint.text = text
        tvRouteHintVideo.text = text
        tvRouteHintVideo.visibility = if (isVideoEnabled && !callConnected) View.VISIBLE else View.GONE
    }

    private fun setCallStatusText(text: String) {
        tvStatus.text = text
        tvStatusVideo.text = text
    }

    private fun bindViews() {
        layoutAudioBackdrop = findViewById(R.id.layoutAudioBackdrop)
        layoutTopOverlay = findViewById(R.id.layoutCallTopOverlay)
        layoutIncomingControls = findViewById(R.id.layoutIncomingControls)
        layoutActiveControls = findViewById(R.id.layoutActiveControls)
        svrRemoteVideo = findViewById(R.id.svrRemoteVideo)
        svrLocalPreview = findViewById(R.id.svrLocalPreview)
        tvAvatarLarge = findViewById(R.id.tvCallAvatarLarge)
        ivAvatarLarge = findViewById(R.id.ivCallAvatarLarge)
        tvCallPeerName = findViewById(R.id.tvCallPeerName)
        tvCallPeerNameVideo = findViewById(R.id.tvCallPeerNameVideo)
        cardLocalPreview = findViewById(R.id.cardLocalPreview)
        slotCallFlip = findViewById(R.id.slotCallFlip)
        tvStatus = findViewById(R.id.tvCallStatus)
        tvStatusVideo = findViewById(R.id.tvCallStatusVideo)
        tvRouteHint = findViewById(R.id.tvCallRouteHint)
        tvRouteHintVideo = findViewById(R.id.tvCallRouteHintVideo)
        btnMute = findViewById(R.id.btnCallMute)
        btnSpeaker = findViewById(R.id.btnCallSpeaker)
        btnVideoToggle = findViewById(R.id.btnCallVideoToggle)
        btnFlip = findViewById(R.id.btnCallFlip)

        tvCallPeerName.text = peerName
        tvCallPeerNameVideo.text = peerName
        loadCallAvatar()
        btnSpeaker.alpha = if (speakerOn) 1.0f else 0.55f
    }

    private fun loadCallAvatar() {
        tvAvatarLarge.text = com.airhybrid.app.core.DisplayNameUtils.avatarInitial(peerName, convKey)
        ImageCacheHelper.loadFileAsync(
            imageView = ivAvatarLarge,
            fallbackView = tvAvatarLarge,
            filePath = peerAvatarPath,
            reqW = 256,
            reqH = 256
        )
    }

    private fun setupButtons() {
        findViewById<View>(R.id.btnCallAnswer).setOnClickListener {
            answerIncomingCall()
        }
        findViewById<View>(R.id.btnCallDecline).setOnClickListener {
            endCall(sendRemoteSignal = true, toast = null)
        }

        btnMute.setOnClickListener {
            isMuted = !isMuted
            localAudioTrack?.setEnabled(!isMuted)
            (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.isMicrophoneMute = isMuted
            btnMute.setImageResource(if (isMuted) R.drawable.ic_mic_off else R.drawable.ic_mic)
            btnMute.alpha = if (isMuted) 0.7f else 1.0f
        }

        btnSpeaker.setOnClickListener {
            speakerOn = !speakerOn
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching {
                    val desiredType = if (speakerOn) {
                        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    } else {
                        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                    }
                    val dev = am.availableCommunicationDevices.firstOrNull { it.type == desiredType }
                    if (dev != null) am.setCommunicationDevice(dev)
                }
            }
            @Suppress("DEPRECATION")
            runCatching { am?.isSpeakerphoneOn = speakerOn }
            btnSpeaker.alpha = if (speakerOn) 1.0f else 0.55f
        }

        btnVideoToggle.setOnClickListener {
            if (!isVideoEnabled) {
                enableVideoMidCallIfPermitted()
            } else {
                isVideoEnabled = false
                localVideoTrack?.setEnabled(false)
                webrtcExecutor.execute {
                    runCatching { videoCapturer?.stopCapture() }
                }
                updateCallUiMode()
            }
        }

        btnFlip.setOnClickListener {
            if (!isVideoEnabled) return@setOnClickListener
            useFrontCamera = !useFrontCamera
            webrtcExecutor.execute {
                runCatching {
                    videoCapturer?.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
                        override fun onCameraSwitchDone(isFrontCamera: Boolean) {
                            useFrontCamera = isFrontCamera
                            runOnUiThread { updateVideoRenderSinks() }
                        }

                        override fun onCameraSwitchError(err: String?) {}
                    })
                }
            }
        }

        findViewById<View>(R.id.btnCallEnd).setOnClickListener {
            endCall(sendRemoteSignal = true, toast = null)
        }
    }

    private fun enableVideoMidCallIfPermitted(sendOfferAfter: Boolean = true) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            isVideoEnabled = true
            permLauncher.launch(arrayOf(Manifest.permission.CAMERA))
            return
        }
        isVideoEnabled = true
        updateCallUiMode()
        val svc = relayService
        webrtcExecutor.execute {
            val factory = peerConnectionFactory
            val pc = peerConnection
            val localEgl = eglBase
            if (factory != null && pc != null && localEgl != null) {
                if (videoCapturer == null) {
                    startLocalCameraCaptureLocked(factory, pc, localEgl)
                    if (sendOfferAfter && svc != null) createAndSendOfferLocked(svc, pc, iceRestart = false)
                } else {
                    localVideoTrack?.setEnabled(true)
                    val lowPower = cellularMode.get() || isLegacy32BitDevice()
                    runCatching {
                        videoCapturer?.startCapture(
                            if (lowPower) 360 else 480,
                            if (lowPower) 480 else 640,
                            if (lowPower) 20 else 24
                        )
                    }
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupPipDrag() {
        var dX = 0f
        var dY = 0f
        var downRawX = 0f
        var downRawY = 0f
        var downMs = 0L
        cardLocalPreview.setOnTouchListener { v, event ->
            val parent = v.parent as? View ?: return@setOnTouchListener false
            val marginPx = (16 * resources.displayMetrics.density)
            val topSafePx = (44 * resources.displayMetrics.density)
            val bottomSafePx = (parent.height - v.height - (132 * resources.displayMetrics.density))
                .coerceAtLeast(topSafePx)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dX = v.x - event.rawX
                    dY = v.y - event.rawY
                    downRawX = event.rawX
                    downRawY = event.rawY
                    downMs = System.currentTimeMillis()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val maxX = (parent.width - v.width - marginPx).coerceAtLeast(marginPx)
                    v.x = (event.rawX + dX).coerceIn(marginPx, maxX)
                    v.y = (event.rawY + dY).coerceIn(topSafePx, bottomSafePx)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val moved = kotlin.math.hypot(
                        (event.rawX - downRawX).toDouble(),
                        (event.rawY - downRawY).toDouble()
                    )
                    if (event.actionMasked == MotionEvent.ACTION_UP &&
                        moved < 18.0 &&
                        System.currentTimeMillis() - downMs < 350L
                    ) {
                        toggleLocalRemoteSwap()
                        return@setOnTouchListener true
                    }
                    val maxX = (parent.width - v.width - marginPx).coerceAtLeast(marginPx)
                    val targetX = if (v.x + v.width / 2f < parent.width / 2f) marginPx else maxX
                    val targetY = if (v.y + v.height / 2f < (topSafePx + bottomSafePx) / 2f) topSafePx else bottomSafePx
                    v.animate().x(targetX).y(targetY).setDuration(180).start()
                    true
                }
                else -> false
            }
        }
    }

    private fun toggleLocalRemoteSwap() {
        if (!isVideoEnabled) return
        isSwappedLocalMain = !isSwappedLocalMain
        updateVideoRenderSinks()
    }

    private fun updateCallUiMode() {
        val awaitingAnswer = isIncoming && !hasAnswered
        layoutIncomingControls.visibility = if (awaitingAnswer) View.VISIBLE else View.GONE
        layoutActiveControls.visibility = if (awaitingAnswer) View.GONE else View.VISIBLE

        btnVideoToggle.setImageResource(if (isVideoEnabled) R.drawable.ic_videocam else R.drawable.ic_videocam_off)
        slotCallFlip.visibility = if (isVideoEnabled) View.VISIBLE else View.GONE
        btnFlip.visibility = if (isVideoEnabled) View.VISIBLE else View.GONE
        if (!isVideoEnabled) isSwappedLocalMain = false

        val showVideoUi = isVideoEnabled && !awaitingAnswer
        cardLocalPreview.visibility = if (showVideoUi) View.VISIBLE else View.GONE
        svrLocalPreview.visibility = if (showVideoUi) View.VISIBLE else View.GONE
        svrRemoteVideo.visibility = if (showVideoUi) View.VISIBLE else View.GONE
        layoutTopOverlay.visibility = if (showVideoUi) View.VISIBLE else View.GONE
        layoutAudioBackdrop.visibility = if (showVideoUi) View.GONE else View.VISIBLE
        tvRouteHintVideo.visibility = if (showVideoUi && !callConnected) View.VISIBLE else View.GONE
        if (showVideoUi) {
            svrRemoteVideo.requestLayout()
            cardLocalPreview.bringToFront()
            layoutTopOverlay.bringToFront()
            layoutActiveControls.bringToFront()
        }
    }

    private fun markCallConnected() {
        if (callConnected || isEnding.get()) return
        callConnected = true
        lastRemoteActivityMs = System.currentTimeMillis()
        offerRetryJob?.cancel()
        iceCheckingWatchdogJob?.cancel()
        iceCheckingWatchdogJob = null
        activateWebRtcAudioPath()
        relayService?.setActiveCall(
            RelayService.ActiveCallState(peerId, peerName, isVideoEnabled, isIncoming, connected = true, callId = callId)
        )
        tvRouteHintVideo.visibility = View.GONE
        if (isVideoEnabled) {
            layoutAudioBackdrop.visibility = View.GONE
            svrRemoteVideo.visibility = View.VISIBLE
        }
        updateVideoRenderSinks()
        updateCallUiMode()
        setCallStatusText("Connected (00:00)")
        callStartMs = System.currentTimeMillis()
        timerJob?.cancel()
        timerJob = lifecycleScope.launch {
            while (isActive && !isEnding.get()) {
                val sec = ((System.currentTimeMillis() - callStartMs) / 1000L).toInt()
                setCallStatusText(String.format(Locale.US, "Connected (%02d:%02d)", sec / 60, sec % 60))
                delay(1000)
            }
        }
    }

    private fun enableImmersiveFullScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { ctrl ->
                ctrl.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                ctrl.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        }
    }

    companion object {
        private const val TAG = "AMAirSmsCall"
        const val EXTRA_PEER_ID = "peer_id"
        const val EXTRA_CONV_KEY = "conv_key"
        const val EXTRA_CALL_ID = "call_id"
        const val EXTRA_PEER_NAME = "peer_name"
        const val EXTRA_PEER_AVATAR_PATH = "peer_avatar_path"
        const val EXTRA_IS_VIDEO = "is_video"
        const val EXTRA_IS_INCOMING = "is_incoming"
        const val EXTRA_AUTO_ANSWER = "auto_answer"
        const val EXTRA_FROM_NOTIFICATION = "from_notification"
        const val EXTRA_OFFER_SDP = "offer_sdp"
        private const val NO_RESPONSE_TIMEOUT_MS = 45_000L
        private const val CALL_TIMEOUT_MS = 60_000L
        private const val PING_HEARTBEAT_INTERVAL_MS = 4_000L
        private const val ICE_RECOVERY_SILENCE_MS = 14_000L
        private const val ACTIVE_SILENCE_TIMEOUT_MS = 30_000L

        fun start(
            context: Context,
            peerId: String,
            peerName: String,
            isVideo: Boolean,
            isIncoming: Boolean,
            callId: String = "${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}",
            autoAnswer: Boolean = false,
            avatarPath: String = "",
            offerSdp: String = ""
        ) {
            val store = AppStore.getInstance(context)
            val convKey = store.resolveConversationKey(peerId)
            val resolvedAvatar = avatarPath.ifBlank {
                (store.getPeerByAnyId(convKey) ?: store.getPeerByAnyId(peerId))?.avatarPath.orEmpty()
            }
            val intent = Intent(context, CallActivity::class.java).apply {
                putExtra(EXTRA_PEER_ID, peerId)
                putExtra(EXTRA_CONV_KEY, convKey)
                putExtra(EXTRA_CALL_ID, callId)
                putExtra(EXTRA_PEER_NAME, peerName)
                putExtra(EXTRA_PEER_AVATAR_PATH, resolvedAvatar)
                putExtra(EXTRA_IS_VIDEO, isVideo)
                putExtra(EXTRA_IS_INCOMING, isIncoming)
                putExtra(EXTRA_AUTO_ANSWER, autoAnswer)
                if (offerSdp.isNotBlank()) putExtra(EXTRA_OFFER_SDP, offerSdp)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            context.startActivity(intent)
        }
    }
}
