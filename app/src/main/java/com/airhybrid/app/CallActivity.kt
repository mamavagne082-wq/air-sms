package com.airhybrid.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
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
import com.airhybrid.app.core.ImageCacheHelper
import com.airhybrid.app.core.RouteMode
import com.airhybrid.app.core.StunHelper
import com.airhybrid.app.media.MediaEngine
import com.airhybrid.app.service.RelayService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full-screen WhatsApp / Messenger-style audio & video call screen.
 *
 * Guarantees:
 * - Atomic, idempotent `endCall(sendRemoteSignal)` stops Camera2, clears frozen last frame,
 *   stops AudioRecord/AudioTrack & UDP sockets, cancels ringtone/notifications, sends CALL_END
 *   twice across ALL transports, and finishes immediately (even from mini-PiP).
 * - Full-screen Incoming Answer / Decline controls with lockscreen wakeup & Keyguard dismiss.
 * - Parallel CALL_OFFER signaling (Online + LAN + Nearby + Mesh) with callId deduplication,
 *   STUN/TURN config, and fast 1.5s retries.
 */
class CallActivity : AppCompatActivity() {

    private lateinit var mediaEngine: MediaEngine
    private var relayService: RelayService? = null
    private var serviceBound = false
    private var callEventsJob: Job? = null
    private var callMediaJob: Job? = null
    private var networkEventsJob: Job? = null
    private var offerRetryJob: Job? = null
    private var pingHeartbeatJob: Job? = null
    private var timerJob: Job? = null
    private var timeoutJob: Job? = null
    private var statsLogJob: Job? = null
    private var videoSendJob: Job? = null
    private var videoRecvJob: Job? = null

    private val isEnding = AtomicBoolean(false)
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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
    private var peerAvatarPath = ""
    private var isSwappedLocalMain = false
    private var overlaysBroughtToFront = false
    private val decodingVideoFrame = AtomicBoolean(false)

    // Views
    private lateinit var layoutAudioBackdrop: View
    private lateinit var layoutTopOverlay: View
    private lateinit var layoutIncomingControls: View
    private lateinit var layoutActiveControls: View
    private lateinit var ivRemoteVideo: ImageView
    private lateinit var ivPipRemoteVideo: ImageView
    private lateinit var tvAvatarLarge: TextView
    private lateinit var ivAvatarLarge: ImageView
    private lateinit var textureMainLocalPreview: TextureView
    private lateinit var cardLocalPreview: View
    private lateinit var textureLocalPreview: TextureView
    private lateinit var slotCallFlip: View
    private lateinit var tvStatus: TextView
    private lateinit var tvStatusVideo: TextView
    private lateinit var tvRouteHint: TextView
    private lateinit var btnMute: ImageButton
    private lateinit var btnSpeaker: ImageButton
    private lateinit var btnVideoToggle: ImageButton
    private lateinit var btnFlip: ImageButton

    // Camera2
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null

    // UDP video stream
    private val videoStreamActive = AtomicBoolean(false)
    private var videoSocket: DatagramSocket? = null
    @Volatile
    private var activeRemoteIp: String? = null

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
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
        if (grants.isNotEmpty() || audioOk) {
            if (callConnected || (isIncoming && hasAnswered)) {
                startCallMedia()
            } else if (!isIncoming) {
                startOutgoingPreviewAndRingback()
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
            val freshAvatar = resolvedPeer?.avatarPath.orEmpty()
            if (freshAvatar.isNotBlank() && freshAvatar != peerAvatarPath) {
                peerAvatarPath = freshAvatar
                loadCallAvatar()
            }
            if (svc.wasCallEnded(callId)) {
                endCall(sendRemoteSignal = false, toast = "Call ended")
                return
            }
            val hasInternet = svc.networkMonitor.hasInternet()
            val isCell = svc.networkMonitor.isCellularConnection()
            cellularMode.set(isCell)
            mediaEngine.isCellularMode = isCell
            if (hasInternet) {
                if (!svc.onlineTransport.isConnected()) svc.onlineTransport.triggerReconnect()
                activeRemoteIp = null
                routeBadgeLabel = "Online"
            } else {
                val liveLanIp = svc.resolveLiveLanCallIp(targetWireId) ?: svc.resolveLiveLanCallIp(peerId)
                activeRemoteIp = liveLanIp
                routeBadgeLabel = when {
                    liveLanIp != null -> "LAN"
                    else -> "Mesh"
                }
            }
            val isOfflineNoDirectIp = activeRemoteIp == null && !hasInternet
            updateRouteDiagnostic()

            if (isOfflineNoDirectIp && isVideoEnabled) {
                isVideoEnabled = false
                closeCamera()
                updateCallUiMode()
                Toast.makeText(
                    this@CallActivity,
                    "Offline video requires Wi-Fi Direct / LAN. Switching to audio-only.",
                    Toast.LENGTH_LONG
                ).show()
            }

            if (isIncoming && autoAnswer && !hasAnswered) {
                answerIncomingCall()
            } else if (isIncoming && hasAnswered && !acceptSignalSent) {
                acceptSignalSent = true
                svc.stopIncomingCallAlert()
                cleanupScope.launch {
                    svc.sendCallControlAllTransports(convKey, "CALL_ACCEPT", isVideoEnabled, callId)
                }
            } else if (isIncoming && !hasAnswered) {
                setCallStatusText(if (isVideoEnabled) "Incoming video call…" else "Incoming voice call…")
            }

            svc.setActiveCall(
                RelayService.ActiveCallState(
                    peerId = targetWireId,
                    peerName = peerName,
                    isVideo = isVideoEnabled,
                    isIncoming = isIncoming,
                    connected = callConnected
                )
            )

            if (callConnected || (isIncoming && hasAnswered)) {
                startCallMedia()
            } else if (!isIncoming) {
                startOutgoingPreviewAndRingback()
            }

            lastRemoteActivityMs = System.currentTimeMillis()
            startCallPingHeartbeat(svc)

            if (!isIncoming) {
                setCallStatusText("Calling…")
                startOutgoingOfferWithRetries(svc, targetWireId)
                startUnansweredTimeout(svc, targetWireId)
            } else {
                startActiveHeartbeatWatchdog(svc, targetWireId)
            }
            startCallStatsLogger()

            networkEventsJob?.cancel()
            networkEventsJob = lifecycleScope.launch {
                var firstEmit = true
                svc.networkMonitor.networkChangeEvents.collect { snap ->
                    if (isEnding.get()) return@collect
                    cellularMode.set(snap.isCellular)
                    mediaEngine.isCellularMode = snap.isCellular
                    if (firstEmit) {
                        firstEmit = false
                        return@collect
                    }
                    if (snap.hasValidatedInternet) {
                        activeRemoteIp = null
                        routeBadgeLabel = "Online"
                        updateRouteDiagnostic()
                        triggerIceOrNetworkRecovery(svc, targetWireId)
                    }
                }
            }

            callMediaJob?.cancel()
            callMediaJob = lifecycleScope.launch(Dispatchers.Default) {
                svc.callMediaFrames.collect { frame ->
                    if (isEnding.get() || frame.size < 2) return@collect
                    lastRemoteActivityMs = System.currentTimeMillis()
                    when (frame[0].toInt()) {
                        0x01 -> {
                            if (!callConnected) {
                                withContext(Dispatchers.Main) { markCallConnected() }
                            }
                            mediaEngine.feedRemoteAudioFrame(frame, 1, frame.size - 1)
                        }
                        0x03 -> {
                            if (!callConnected) {
                                withContext(Dispatchers.Main) { markCallConnected() }
                            }
                            mediaEngine.feedRemoteMuLawAudioFrame(frame, 1, frame.size - 1)
                        }
                        0x02 -> {
                            // Drop overlapping backlog decode frames to stay at 60fps with zero stutter
                            if (!decodingVideoFrame.compareAndSet(false, true)) return@collect
                            try {
                                val bmp = BitmapFactory.decodeByteArray(frame, 1, frame.size - 1)
                                if (bmp != null) {
                                    withContext(Dispatchers.Main) {
                                        if (!isEnding.get() && !isFinishing && !isDestroyed) {
                                            renderRemoteVideoBitmap(bmp)
                                        } else {
                                            bmp.recycle()
                                        }
                                    }
                                }
                            } finally {
                                decodingVideoFrame.set(false)
                            }
                        }
                    }
                }
            }

            callEventsJob?.cancel()
            callEventsJob = lifecycleScope.launch {
                svc.callEvents.collect { event ->
                    when (event) {
                        is RelayService.CallEvent.Ringing -> {
                            if (!matchesThisCall(svc, event.convKey, event.callId)) return@collect
                            lastRemoteActivityMs = System.currentTimeMillis()
                            remoteRingingAcked = true
                            offerRetryJob?.cancel()
                            routeBadgeLabel = routeLabelFor(event.route)
                            updateRouteDiagnostic()
                            if (!callConnected) setCallStatusText("Ringing…")
                        }
                        is RelayService.CallEvent.Accepted -> {
                            if (!matchesThisCall(svc, event.convKey, event.callId)) return@collect
                            lastRemoteActivityMs = System.currentTimeMillis()
                            remoteRingingAcked = true
                            offerRetryJob?.cancel()
                            routeBadgeLabel = routeLabelFor(event.route)
                            updateRouteDiagnostic()
                            markCallConnected()
                        }
                        is RelayService.CallEvent.P2pEndpoint -> {
                            if (!matchesThisCall(svc, event.convKey, event.callId)) return@collect
                            mediaEngine.updateP2pRemoteAddress(event.ip, event.port)
                        }
                        is RelayService.CallEvent.Ping -> {
                            if (!matchesThisCall(svc, event.convKey, event.callId)) return@collect
                            lastRemoteActivityMs = System.currentTimeMillis()
                        }
                        is RelayService.CallEvent.Ended -> {
                            if (!matchesThisCall(svc, event.convKey, event.callId)) return@collect
                            endCall(sendRemoteSignal = false, toast = "Call ended")
                        }
                    }
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            callEventsJob?.cancel()
            callMediaJob?.cancel()
            networkEventsJob?.cancel()
            offerRetryJob?.cancel()
            relayService = null
            serviceBound = false
        }
    }

    private fun triggerIceOrNetworkRecovery(svc: RelayService, targetWireId: String) {
        if (isEnding.get()) return
        val now = System.currentTimeMillis()
        if (now - lastRecoveryAtMs < 3_500L) return
        lastRecoveryAtMs = now
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                svc.onlineTransport.awaitConnected(2000L)
                svc.onlineTransport.ensureMediaConnected()
                mediaEngine.triggerNetworkReprobe()
                val ice = StunHelper.currentIceConfig()
                val stun = if (svc.networkMonitor.hasInternet()) {
                    runCatching { StunHelper.discoverReflexiveAddress(1200) }.getOrNull()
                } else null
                if (stun != null) {
                    val endpointJson = JSONObject().apply {
                        put("action", "CALL_P2P_ENDPOINT")
                        put("callId", callId)
                        put("convKey", convKey)
                        put("publicIp", stun.publicIp)
                        put("publicPort", stun.publicPort)
                        put("stun", stun.serverUsed)
                        put("icePool", ice.iceCandidatePoolSize)
                        put("iceRestart", true)
                        put("ts", System.currentTimeMillis())
                    }.toString()
                    svc.sendCallSignalAllTransports(convKey, endpointJson)
                }
                if (callConnected || hasAnswered || remoteRingingAcked) {
                    svc.sendCallControlAllTransports(convKey, "CALL_PING", isVideoEnabled, callId)
                } else if (!isIncoming) {
                    val offerJson = JSONObject().apply {
                        put("action", "CALL_OFFER")
                        put("callId", callId)
                        put("convKey", convKey)
                        put("video", isVideoEnabled)
                        put("icePool", ice.iceCandidatePoolSize)
                        put("iceRestart", true)
                        put("ts", System.currentTimeMillis())
                    }.toString()
                    svc.sendCallSignalAllTransports(targetWireId, offerJson)
                }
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
        tvRouteHint.visibility = View.VISIBLE
        tvRouteHint.text = routeBadgeLabel
    }

    private fun setCallStatusText(text: String) {
        tvStatus.text = text
        tvStatusVideo.text = text
    }

    private fun renderRemoteVideoBitmap(bmp: Bitmap) {
        if (isSwappedLocalMain) {
            ivRemoteVideo.visibility = View.GONE
            textureMainLocalPreview.visibility = View.VISIBLE
            ivPipRemoteVideo.visibility = View.VISIBLE
            ivPipRemoteVideo.setImageBitmap(bmp)
            textureLocalPreview.visibility = View.GONE
        } else {
            ivPipRemoteVideo.visibility = View.GONE
            textureMainLocalPreview.visibility = View.GONE
            ivRemoteVideo.visibility = View.VISIBLE
            ivRemoteVideo.setImageBitmap(bmp)
            if (isVideoEnabled && (!isIncoming || hasAnswered)) {
                textureLocalPreview.visibility = View.VISIBLE
            }
        }
        layoutAudioBackdrop.visibility = View.GONE
        layoutTopOverlay.visibility = View.VISIBLE
        if (isVideoEnabled && (!isIncoming || hasAnswered)) {
            cardLocalPreview.visibility = View.VISIBLE
        }
        if (!overlaysBroughtToFront) {
            overlaysBroughtToFront = true
            cardLocalPreview.bringToFront()
            layoutTopOverlay.bringToFront()
            layoutActiveControls.bringToFront()
        }
        markCallConnected()
    }

    private fun startOutgoingOfferWithRetries(svc: RelayService, targetWireId: String) {
        offerRetryJob?.cancel()
        offerRetryJob = lifecycleScope.launch {
            if (svc.networkMonitor.hasInternet() && !svc.onlineTransport.isConnected()) {
                svc.onlineTransport.awaitConnected(1800L)
            }
            val ice = StunHelper.currentIceConfig()
            // Send first CALL_OFFER immediately (0ms STUN wait); enrich retries with STUN if needed
            var stunEndpoint: StunHelper.StunEndpoint? = null
            repeat(6) { attempt ->
                if (remoteRingingAcked || callConnected || isEnding.get()) return@launch
                if (attempt == 1 && stunEndpoint == null && svc.networkMonitor.hasInternet()) {
                    stunEndpoint = runCatching { StunHelper.discoverReflexiveAddress(900) }.getOrNull()
                }
                val offerJson = JSONObject().apply {
                    put("action", "CALL_OFFER")
                    put("callId", callId)
                    put("convKey", convKey)
                    put("video", isVideoEnabled)
                    put("ts", System.currentTimeMillis())
                    put("icePool", ice.iceCandidatePoolSize)
                    put("audioOpts", "pcmu-tuned;fec=1;usedtx=0;frameMs=${if (cellularMode.get()) 40 else 20};jitterMaxMs=60")
                    stunEndpoint?.let {
                        put("publicIp", it.publicIp)
                        put("publicPort", it.publicPort)
                        put("stun", it.serverUsed)
                    }
                }.toString()
                Log.d(TAG, "SENDING_OFFER attempt=${attempt + 1} callId=$callId conv=$convKey")
                svc.sendCallSignalAllTransports(convKey, offerJson)
                delay(1200L)
            }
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
        callId = intent.getStringExtra(EXTRA_CALL_ID).orEmpty().ifBlank { UUID.randomUUID().toString() }
        peerName = intent.getStringExtra(EXTRA_PEER_NAME).orEmpty().ifBlank { peerId.take(8) }
        peerAvatarPath = intent.getStringExtra(EXTRA_PEER_AVATAR_PATH).orEmpty()
            .ifBlank { (store.getPeerByAnyId(convKey) ?: store.getPeerByAnyId(peerId))?.avatarPath.orEmpty() }
        isVideoEnabled = intent.getBooleanExtra(EXTRA_IS_VIDEO, false)
        isIncoming = intent.getBooleanExtra(EXTRA_IS_INCOMING, false)
        autoAnswer = intent.getBooleanExtra(EXTRA_AUTO_ANSWER, false)
        fromNotification = intent.getBooleanExtra(EXTRA_FROM_NOTIFICATION, false)
        speakerOn = isVideoEnabled

        mediaEngine = MediaEngine(this)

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
        } else if (callConnected || (isIncoming && hasAnswered)) {
            startCallMedia()
        } else if (!isIncoming) {
            startOutgoingPreviewAndRingback()
        }
    }

    private fun startOutgoingPreviewAndRingback() {
        if (isEnding.get() || isIncoming || callConnected) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED
        ) {
            mediaEngine.startRingbackTone(lifecycleScope, speakerOn)
        }
        val svcInit = relayService
        if (svcInit != null && svcInit.networkMonitor.hasInternet()) {
            svcInit.onlineTransport.ensureMediaConnected()
        }
        if (isVideoEnabled && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            openCameraWhenReady()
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
        markCallConnected()
        ensureMediaPermissionsAndStart()
    }

    override fun onStart() {
        super.onStart()
        if (!isEnding.get() && !serviceBound) {
            bindService(Intent(this, RelayService::class.java), connection, Context.BIND_AUTO_CREATE)
        }
    }

    override fun onStop() {
        super.onStop()
        // Keep RelayService bound while CallActivity is backgrounded/locked/PiP so CALL_END never drops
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
                delay(1500L)
                if (callConnected) {
                    val silentMs = System.currentTimeMillis() - lastRemoteActivityMs
                    if (silentMs >= ICE_RECOVERY_SILENCE_MS && silentMs < ACTIVE_SILENCE_TIMEOUT_MS) {
                        triggerIceOrNetworkRecovery(svc, targetWireId)
                    } else if (silentMs >= ACTIVE_SILENCE_TIMEOUT_MS) {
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
                delay(1500L)
                val elapsed = System.currentTimeMillis() - startedAt
                if (!callConnected) {
                    if (!remoteRingingAcked && elapsed >= NO_RESPONSE_TIMEOUT_MS) {
                        Log.d(TAG, "FAILED no CALL_RINGING ACK from $convKey")
                        endCall(sendRemoteSignal = true, toast = "User unreachable")
                        break
                    }
                    if (elapsed >= CALL_TIMEOUT_MS) {
                        val reason = if (activeRemoteIp == null && !svc.networkMonitor.hasInternet()) {
                            "Peer unreachable — turn on Wi-Fi (no MB needed)"
                        } else {
                            "Call ended"
                        }
                        endCall(sendRemoteSignal = true, toast = reason)
                        break
                    }
                } else {
                    val silentMs = System.currentTimeMillis() - lastRemoteActivityMs
                    if (silentMs >= ICE_RECOVERY_SILENCE_MS && silentMs < ACTIVE_SILENCE_TIMEOUT_MS) {
                        triggerIceOrNetworkRecovery(svc, targetWireId)
                    } else if (silentMs >= ACTIVE_SILENCE_TIMEOUT_MS) {
                        endCall(sendRemoteSignal = true, toast = "Call ended")
                        break
                    }
                }
            }
        }
    }

    /**
     * Single atomic, idempotent cleanup executed on local hangup, remote CALL_END/REJECT,
     * timeout, or error. Delegates CALL_END (sent twice with 300ms retry across BOTH deviceId
     * and @username) to RelayService so it survives CallActivity.finish().
     */
    private fun endCall(sendRemoteSignal: Boolean, toast: String? = null) {
        if (!isEnding.compareAndSet(false, true)) return
        Log.d(TAG, "END_CALL sendRemote=$sendRemoteSignal callId=$callId conv=$convKey")

        val svc = relayService
        val action = if (isIncoming && !hasAnswered) "CALL_REJECT" else "CALL_END"
        if (svc != null) {
            svc.endCallFromUi(convKey, action, isVideoEnabled, callId, sendRemoteSignal)
        } else if (sendRemoteSignal) {
            val appCtx = applicationContext
            cleanupScope.launch {
                RelayService.start(appCtx)
            }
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
        statsLogJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive && !released.get()) {
                delay(3_000L)
                if (released.get()) break
                val pathStats = mediaEngine.getAudioPathStats(cellularMode.get(), activeRemoteIp != null)
                Log.i(TAG, "CALL_STATS $pathStats audio=pcmu-tuned usedtx=0 buffer<=60ms video=$isVideoEnabled")
            }
        }
    }

    private fun releaseAllMediaAndUi() {
        offerRetryJob?.cancel()
        pingHeartbeatJob?.cancel()
        timeoutJob?.cancel()
        timerJob?.cancel()
        statsLogJob?.cancel()
        callEventsJob?.cancel()
        callMediaJob?.cancel()
        offerRetryJob = null
        pingHeartbeatJob = null
        timeoutJob = null
        timerJob = null
        statsLogJob = null
        callEventsJob = null
        callMediaJob = null
        networkEventsJob?.cancel()
        networkEventsJob = null

        stopVideoUdpStreaming()
        closeCamera()
        stopCameraThread()
        mediaEngine.endCall()

        // Immediately clear any frozen last remote frame & hide local camera surface
        runCatching {
            ivRemoteVideo.setImageDrawable(null)
            ivRemoteVideo.setImageBitmap(null)
            ivRemoteVideo.visibility = View.GONE
            ivPipRemoteVideo.setImageDrawable(null)
            ivPipRemoteVideo.setImageBitmap(null)
            ivPipRemoteVideo.visibility = View.GONE
            textureMainLocalPreview.visibility = View.GONE
            textureLocalPreview.visibility = View.GONE
            cardLocalPreview.visibility = View.GONE
            layoutTopOverlay.visibility = View.GONE
            layoutIncomingControls.visibility = View.GONE
            layoutActiveControls.visibility = View.GONE
        }
    }

    override fun onDestroy() {
        isEnding.set(true)
        releaseAllMediaAndUi()
        if (serviceBound) {
            runCatching { unbindService(connection) }
            serviceBound = false
        }
        relayService?.stopIncomingCallAlert()
        relayService?.setActiveCall(null)
        super.onDestroy()
    }

    private fun bindViews() {
        layoutAudioBackdrop = findViewById(R.id.layoutAudioBackdrop)
        layoutTopOverlay = findViewById(R.id.layoutCallTopOverlay)
        layoutIncomingControls = findViewById(R.id.layoutIncomingControls)
        layoutActiveControls = findViewById(R.id.layoutActiveControls)
        ivRemoteVideo = findViewById(R.id.ivRemoteVideo)
        ivPipRemoteVideo = findViewById(R.id.ivPipRemoteVideo)
        tvAvatarLarge = findViewById(R.id.tvCallAvatarLarge)
        ivAvatarLarge = findViewById(R.id.ivCallAvatarLarge)
        textureMainLocalPreview = findViewById(R.id.textureMainLocalPreview)
        cardLocalPreview = findViewById(R.id.cardLocalPreview)
        textureLocalPreview = findViewById(R.id.textureLocalPreview)
        slotCallFlip = findViewById(R.id.slotCallFlip)
        tvStatus = findViewById(R.id.tvCallStatus)
        tvStatusVideo = findViewById(R.id.tvCallStatusVideo)
        tvRouteHint = findViewById(R.id.tvCallRouteHint)
        btnMute = findViewById(R.id.btnCallMute)
        btnSpeaker = findViewById(R.id.btnCallSpeaker)
        btnVideoToggle = findViewById(R.id.btnCallVideoToggle)
        btnFlip = findViewById(R.id.btnCallFlip)

        findViewById<TextView>(R.id.tvCallPeerName).text = peerName
        findViewById<TextView>(R.id.tvCallPeerNameVideo).text = peerName
        loadCallAvatar()
        btnSpeaker.alpha = if (speakerOn) 1.0f else 0.55f
    }

    private fun loadCallAvatar() {
        tvAvatarLarge.text = peerName.firstOrNull()?.uppercaseChar()?.toString() ?: "?"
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
            val next = !mediaEngine.isMuted()
            mediaEngine.setMuted(next)
            btnMute.setImageResource(if (next) R.drawable.ic_mic_off else R.drawable.ic_mic)
            btnMute.alpha = if (next) 0.7f else 1.0f
        }

        btnSpeaker.setOnClickListener {
            speakerOn = !speakerOn
            mediaEngine.setSpeaker(speakerOn)
            btnSpeaker.alpha = if (speakerOn) 1.0f else 0.55f
        }

        btnVideoToggle.setOnClickListener {
            if (!isVideoEnabled) {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    permLauncher.launch(arrayOf(Manifest.permission.CAMERA))
                    return@setOnClickListener
                }
                isVideoEnabled = true
                updateCallUiMode()
                openCameraWhenReady()
                startVideoUdpStreaming(activeRemoteIp)
            } else {
                isVideoEnabled = false
                closeCamera()
                updateCallUiMode()
            }
        }

        btnFlip.setOnClickListener {
            if (!isVideoEnabled) return@setOnClickListener
            useFrontCamera = !useFrontCamera
            closeCamera()
            openCameraWhenReady()
        }

        findViewById<View>(R.id.btnCallEnd).setOnClickListener {
            endCall(sendRemoteSignal = true, toast = null)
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
                    // Smooth magnetic snap to nearest of the 4 screen corners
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
        updateCallUiMode()
        closeCamera()
        openCameraWhenReady()
    }

    private fun activeLocalTextureView(): TextureView =
        if (isSwappedLocalMain) textureMainLocalPreview else textureLocalPreview

    private fun updateCallUiMode() {
        val awaitingAnswer = isIncoming && !hasAnswered
        layoutIncomingControls.visibility = if (awaitingAnswer) View.VISIBLE else View.GONE
        layoutActiveControls.visibility = if (awaitingAnswer) View.GONE else View.VISIBLE

        btnVideoToggle.setImageResource(if (isVideoEnabled) R.drawable.ic_videocam else R.drawable.ic_videocam_off)
        slotCallFlip.visibility = if (isVideoEnabled) View.VISIBLE else View.GONE
        btnFlip.visibility = if (isVideoEnabled) View.VISIBLE else View.GONE
        if (!isVideoEnabled) isSwappedLocalMain = false

        val showPip = isVideoEnabled && !awaitingAnswer
        cardLocalPreview.visibility = if (showPip) View.VISIBLE else View.GONE
        overlaysBroughtToFront = false
        if (showPip) {
            if (isSwappedLocalMain) {
                textureMainLocalPreview.visibility = View.VISIBLE
                ivPipRemoteVideo.visibility = View.VISIBLE
                ivRemoteVideo.visibility = View.GONE
                textureLocalPreview.visibility = View.GONE
            } else {
                textureMainLocalPreview.visibility = View.GONE
                ivPipRemoteVideo.visibility = View.GONE
                textureLocalPreview.visibility = View.VISIBLE
            }
            cardLocalPreview.bringToFront()
            layoutTopOverlay.bringToFront()
            layoutActiveControls.bringToFront()
            overlaysBroughtToFront = true
        } else {
            ivRemoteVideo.setImageDrawable(null)
            ivRemoteVideo.visibility = View.GONE
            ivPipRemoteVideo.setImageDrawable(null)
            ivPipRemoteVideo.visibility = View.GONE
            textureMainLocalPreview.visibility = View.GONE
            textureLocalPreview.visibility = View.GONE
            layoutTopOverlay.visibility = View.GONE
            layoutAudioBackdrop.visibility = View.VISIBLE
        }
    }

    private fun startCallMedia() {
        if (isEnding.get()) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ensureMediaPermissionsAndStart()
            return
        }
        mediaEngine.stopRingbackTone()
        val svcInit = relayService
        if (svcInit != null && svcInit.networkMonitor.hasInternet()) {
            svcInit.onlineTransport.ensureMediaConnected()
        }
        mediaEngine.endCall()
        mediaEngine.startAudioCall(
            scope = lifecycleScope,
            remoteIp = activeRemoteIp,
            speakerOn = speakerOn,
            onStunDiscovered = { pubIp, pubPort ->
                val svc = relayService
                if (svc != null && !isEnding.get() && svc.networkMonitor.hasInternet()) {
                    cleanupScope.launch {
                        val endpointJson = JSONObject().apply {
                            put("action", "CALL_P2P_ENDPOINT")
                            put("callId", callId)
                            put("convKey", convKey)
                            put("publicIp", pubIp)
                            put("publicPort", pubPort)
                            put("ts", System.currentTimeMillis())
                        }.toString()
                        svc.sendCallSignalAllTransports(convKey, endpointJson)
                    }
                }
            },
            onSendRemoteMuLawFrame = { muLaw, len ->
                val svc = relayService
                if (svc != null && !isEnding.get() && (callConnected || hasAnswered || remoteRingingAcked)) {
                    val framed = ByteArray(len + 1)
                    framed[0] = 0x03
                    System.arraycopy(muLaw, 0, framed, 1, len)
                    svc.sendOnlineCallMedia(convKey, framed)
                }
            }
        )
        if (isVideoEnabled) {
            openCameraWhenReady()
            stopVideoUdpStreaming()
            startVideoUdpStreaming(activeRemoteIp)
        }
    }

    private fun markCallConnected() {
        if (callConnected || isEnding.get()) return
        callConnected = true
        lastRemoteActivityMs = System.currentTimeMillis()
        offerRetryJob?.cancel()
        mediaEngine.stopRingbackTone()
        if (!isIncoming) {
            startCallMedia()
        }
        relayService?.setActiveCall(
            RelayService.ActiveCallState(peerId, peerName, isVideoEnabled, isIncoming, connected = true)
        )
        callStartMs = System.currentTimeMillis()
        timerJob?.cancel()
        timerJob = lifecycleScope.launch {
            while (isActive && !isEnding.get()) {
                val sec = ((System.currentTimeMillis() - callStartMs) / 1000L).toInt()
                setCallStatusText(String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60))
                delay(1000)
            }
        }
    }

    // --- Native Camera2 Preview (strictly stopped & disposed on endCall) ---

    private fun startCameraThread() {
        if (cameraThread != null) return
        cameraThread = HandlerThread("AMAirSmsCam").apply { start() }
        cameraHandler = Handler(cameraThread!!.looper)
    }

    private fun stopCameraThread() {
        val thread = cameraThread ?: return
        cameraThread = null
        cameraHandler = null
        runCatching { thread.quitSafely() }
        runCatching { thread.join(350) }
    }

    private fun openCameraWhenReady() {
        if (!isVideoEnabled || isEnding.get()) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) return

        val targetTex = activeLocalTextureView()
        if (targetTex.isAvailable) {
            openCamera()
        } else {
            targetTex.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    if (!isEnding.get() && activeLocalTextureView() === targetTex) openCamera()
                }
                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                    if (activeLocalTextureView() === targetTex) closeCamera()
                    return true
                }
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (!isVideoEnabled || cameraDevice != null || isEnding.get()) return
        startCameraThread()
        val mgr = getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
        val desiredFacing = if (useFrontCamera) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        val camId = mgr.cameraIdList.firstOrNull { id ->
            mgr.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == desiredFacing
        } ?: mgr.cameraIdList.firstOrNull() ?: return

        openCameraById(mgr, camId, fallbackTried = false)
    }

    @SuppressLint("MissingPermission")
    private fun openCameraById(mgr: CameraManager, camId: String, fallbackTried: Boolean) {
        if (!isVideoEnabled || cameraDevice != null || isEnding.get()) return
        runCatching {
            mgr.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (isEnding.get() || !isVideoEnabled) {
                        runCatching { camera.close() }
                        return
                    }
                    cameraDevice = camera
                    createPreviewSession(camera)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    runCatching { camera.close() }
                    cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    runCatching { camera.close() }
                    cameraDevice = null
                    if (!fallbackTried && isVideoEnabled && !isEnding.get()) {
                        val altId = mgr.cameraIdList.firstOrNull { it != camId }
                        if (altId != null) {
                            runOnUiThread { openCameraById(mgr, altId, fallbackTried = true) }
                        }
                    }
                }
            }, cameraHandler)
        }
    }

    private fun createPreviewSession(camera: CameraDevice) {
        if (isEnding.get()) return
        val st = activeLocalTextureView().surfaceTexture ?: return
        val isCell = cellularMode.get()
        if (isCell) st.setDefaultBufferSize(360, 480) else st.setDefaultBufferSize(480, 640)
        val targetMaxFps = if (isCell) 20 else 24
        val previewSurface = Surface(st)
        runCatching {
            val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                runCatching {
                    val mgr = getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                    val chars = mgr?.getCameraCharacteristics(camera.id)
                    val ranges = chars?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    val best = ranges?.firstOrNull { it.upper in 18..targetMaxFps } ?: ranges?.minByOrNull { it.upper }
                    if (best != null) set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, best)
                }
            }
            @Suppress("DEPRECATION")
            camera.createCaptureSession(
                listOf(previewSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (isEnding.get()) {
                            runCatching { session.close() }
                            return
                        }
                        captureSession = session
                        runCatching {
                            session.setRepeatingRequest(reqBuilder.build(), null, cameraHandler)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {}
                },
                cameraHandler
            )
        }
    }

    private fun closeCamera() {
        val session = captureSession
        captureSession = null
        if (session != null) {
            runCatching { session.stopRepeating() }
            runCatching { session.abortCaptures() }
            runCatching { session.close() }
        }
        val cam = cameraDevice
        cameraDevice = null
        if (cam != null) {
            runCatching { cam.close() }
        }
    }

    // --- Lightweight UDP JPEG Video Frame Streaming (LAN / Wi-Fi Direct, zero WebRTC bloat) ---

    private fun startVideoUdpStreaming(remoteIp: String?) {
        if (isEnding.get()) return
        if (!videoStreamActive.compareAndSet(false, true)) return

        val target = remoteIp?.takeIf { it.isNotBlank() }?.let {
            runCatching { InetAddress.getByName(it) }.getOrNull()
        }
        val socket = if (target != null) {
            runCatching {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(java.net.InetSocketAddress(VIDEO_UDP_PORT))
                    soTimeout = 1000
                }
            }.getOrNull().also { videoSocket = it }
        } else null

        if (socket != null) {
            videoRecvJob = lifecycleScope.launch(Dispatchers.IO) {
                val buf = ByteArray(64 * 1024)
                while (isActive && videoStreamActive.get() && !isEnding.get()) {
                    runCatching {
                        val pkt = DatagramPacket(buf, buf.size)
                        socket.receive(pkt)
                        if (pkt.length > 100 && !isEnding.get()) {
                            val bmp = BitmapFactory.decodeByteArray(pkt.data, pkt.offset, pkt.length)
                            if (bmp != null) {
                                runOnUiThread {
                                    if (!isEnding.get() && !isFinishing && !isDestroyed) {
                                        renderRemoteVideoBitmap(bmp)
                                    } else {
                                        bmp.recycle()
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        val svc = relayService
        videoSendJob = lifecycleScope.launch(Dispatchers.Default) {
            val out = ByteArrayOutputStream(24 * 1024)
            var slowConsecutive = 0
            var budgetWindowStart = System.currentTimeMillis()
            var bytesInWindow = 0L
            while (isActive && videoStreamActive.get() && !isEnding.get()) {
                val tex = activeLocalTextureView()
                val frameStart = System.currentTimeMillis()
                val isCell = cellularMode.get() || (svc?.networkMonitor?.isCellularConnection() == true)
                if (frameStart - budgetWindowStart >= 1000L) {
                    budgetWindowStart = frameStart
                    bytesInWindow = 0L
                }
                // Cap rolling video bitrate strictly: 300 kbps on Cellular (37.5 KB/s), 450 kbps on Wi-Fi (56.25 KB/s)
                val maxBytesPerSec = if (isCell) 37_500L else 56_250L
                if (isVideoEnabled && tex.isAvailable) {
                    val congested = slowConsecutive >= 3 || (target == null && bytesInWindow >= (maxBytesPerSec * 85L / 100L))
                    val w = when {
                        target != null -> if (isCell) 240 else 360
                        congested -> 128
                        isCell -> 160
                        else -> 208
                    }
                    val h = when {
                        target != null -> if (isCell) 320 else 480
                        congested -> 170
                        isCell -> 212
                        else -> 276
                    }
                    val q = when {
                        target != null -> if (isCell) 42 else 52
                        congested -> 24
                        isCell -> 28
                        else -> 34
                    }
                    val maxBytes = when {
                        target != null -> 55_000
                        congested -> 8_000
                        isCell -> 12_000
                        else -> 18_000
                    }
                    val bmp = tex.getBitmap(w, h)
                    if (bmp != null) {
                        out.reset()
                        val sendBmp = if (useFrontCamera) mirrorBitmap(bmp) else bmp
                        sendBmp.compress(Bitmap.CompressFormat.JPEG, q, out)
                        val bytes = out.toByteArray()
                        if (!isEnding.get()) {
                            if (target != null && socket != null && bytes.size <= maxBytes) {
                                runCatching {
                                    socket.send(DatagramPacket(bytes, bytes.size, target, VIDEO_UDP_PORT))
                                }
                            } else if (bytes.size <= maxBytes &&
                                bytesInWindow + bytes.size <= maxBytesPerSec &&
                                (callConnected || hasAnswered || remoteRingingAcked)
                            ) {
                                val framed = ByteArray(bytes.size + 1)
                                framed[0] = 0x02
                                System.arraycopy(bytes, 0, framed, 1, bytes.size)
                                (svc ?: relayService)?.sendOnlineCallMedia(convKey, framed)
                                bytesInWindow += bytes.size
                            }
                        }
                        if (sendBmp !== bmp) sendBmp.recycle()
                        bmp.recycle()
                    }
                }
                val elapsed = System.currentTimeMillis() - frameStart
                if (elapsed > 65L) slowConsecutive = (slowConsecutive + 1).coerceAtMost(6)
                else if (elapsed < 40L && slowConsecutive > 0) slowConsecutive--
                // Maintain smooth framerate: ~20 fps on Cellular (50ms), ~24 fps on Wi-Fi (42ms)
                val targetInterval = when {
                    isCell -> if (congestedFrameDelay(slowConsecutive)) 75L else 50L
                    target != null -> 42L
                    slowConsecutive >= 3 -> 75L
                    else -> 42L
                }
                delay((targetInterval - elapsed).coerceAtLeast(16L))
            }
        }
    }

    private fun congestedFrameDelay(slowConsecutive: Int): Boolean = slowConsecutive >= 3

    private fun stopVideoUdpStreaming() {
        videoStreamActive.set(false)
        videoSendJob?.cancel()
        videoRecvJob?.cancel()
        videoSendJob = null
        videoRecvJob = null
        runCatching { videoSocket?.close() }
        videoSocket = null
    }

    private fun mirrorBitmap(src: Bitmap): Bitmap {
        val m = Matrix().apply { postScale(-1f, 1f, src.width / 2f, src.height / 2f) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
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
        private const val VIDEO_UDP_PORT = 45459
        private const val NO_RESPONSE_TIMEOUT_MS = 22_000L
        private const val CALL_TIMEOUT_MS = 35_000L
        private const val PING_HEARTBEAT_INTERVAL_MS = 6_000L
        private const val ICE_RECOVERY_SILENCE_MS = 3_500L
        private const val ACTIVE_SILENCE_TIMEOUT_MS = 14_000L

        fun start(
            context: Context,
            peerId: String,
            peerName: String,
            isVideo: Boolean,
            isIncoming: Boolean,
            callId: String = UUID.randomUUID().toString(),
            autoAnswer: Boolean = false,
            avatarPath: String = ""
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
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            context.startActivity(intent)
        }
    }
}
