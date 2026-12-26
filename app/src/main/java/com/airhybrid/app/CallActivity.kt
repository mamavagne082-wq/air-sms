package com.airhybrid.app

import android.Manifest
import android.annotation.SuppressLint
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
import com.airhybrid.app.core.StunHelper
import com.airhybrid.app.media.MediaEngine
import com.airhybrid.app.service.RelayService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full-screen WhatsApp / Messenger-style audio & video call screen.
 * - Uses native Camera2 API bound to TextureView (live local preview, never a black box).
 * - Uses lightweight UDP JPEG frame streaming (port 45459) for remote video over LAN/Wi-Fi Direct.
 * - Uses MediaEngine (AudioRecord/AudioTrack over UDP port 45457) for full-duplex audio.
 */
class CallActivity : AppCompatActivity() {

    private lateinit var mediaEngine: MediaEngine
    private var relayService: RelayService? = null
    private var serviceBound = false
    private var signalJob: Job? = null
    private var offerRetryJob: Job? = null
    private var timerJob: Job? = null
    private var timeoutJob: Job? = null
    private var videoSendJob: Job? = null
    private var videoRecvJob: Job? = null
    private var endingCall = false

    private lateinit var peerId: String
    private lateinit var convKey: String
    private lateinit var peerName: String
    private var isVideoEnabled = false
    private var isIncoming = false
    private var fromNotification = false
    private var useFrontCamera = true
    private var speakerOn = false
    private var remoteRingingAcked = false
    private var callConnected = false
    private var callStartMs = 0L

    // Views
    private lateinit var layoutAudioBackdrop: View
    private lateinit var layoutTopOverlay: View
    private lateinit var ivRemoteVideo: ImageView
    private lateinit var cardLocalPreview: View
    private lateinit var textureLocalPreview: TextureView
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
            startCallMedia()
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as? RelayService.LocalBinder)?.getService() ?: return
            relayService = svc
            serviceBound = true

            if (isIncoming || fromNotification) {
                // Stop ringtone/vibration as soon as full-screen call UI is opened
                svc.stopIncomingCallAlert()
                if (isIncoming && !callConnected) {
                    lifecycleScope.launch {
                        svc.sendCallControlAllTransports(convKey, "CALL_ACCEPT", isVideoEnabled)
                    }
                    markCallConnected()
                }
            }

            // Resolve best direct IP (LAN or Wi-Fi Direct mesh host)
            val resolvedPeer = svc.store.getPeerByAnyId(convKey) ?: svc.store.getPeerByAnyId(peerId)
            val targetWireId = resolvedPeer?.id ?: peerId
            activeRemoteIp = svc.resolveCallTargetIp(targetWireId) ?: svc.resolveCallTargetIp(peerId)
            val isOfflineNoDirectIp = activeRemoteIp == null && !svc.networkMonitor.hasInternet()
            val routeLabel = when {
                activeRemoteIp != null -> "Direct local link"
                svc.networkMonitor.hasInternet() -> "Online signaling (STUN active)"
                else -> "Offline mesh (audio-only — Wi-Fi Direct needed for video)"
            }
            tvRouteHint.visibility = View.VISIBLE
            tvRouteHint.text = routeLabel

            // Default to audio-only when offline without direct LAN/Wi-Fi Direct socket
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

            svc.setActiveCall(
                RelayService.ActiveCallState(
                    peerId = targetWireId,
                    peerName = peerName,
                    isVideo = isVideoEnabled,
                    isIncoming = isIncoming,
                    connected = callConnected
                )
            )

            // Restart audio/video sockets with resolved target IP if needed
            if (activeRemoteIp != null) {
                mediaEngine.endCall()
                mediaEngine.startAudioCall(lifecycleScope, activeRemoteIp, speakerOn)
                if (isVideoEnabled) {
                    stopVideoUdpStreaming()
                    startVideoUdpStreaming(activeRemoteIp)
                }
            } else if (!svc.networkMonitor.hasInternet()) {
                tvStatus.text = "Connecting via offline mesh…"
                tvStatusVideo.text = "Connecting via offline mesh…"
            }

            if (!isIncoming) {
                startOutgoingOfferWithRetries(svc, targetWireId)
                startUnansweredTimeout(svc)
            }

            signalJob?.cancel()
            signalJob = lifecycleScope.launch {
                svc.callSignals.collect { (senderConvOrId, jsonStr) ->
                    val senderConv = svc.store.resolveConversationKey(senderConvOrId)
                    if (senderConv != convKey && senderConvOrId != peerId && senderConvOrId != targetWireId) {
                        return@collect
                    }
                    val obj = runCatching { JSONObject(jsonStr) }.getOrNull() ?: return@collect
                    when (obj.optString("action")) {
                        "CALL_RINGING" -> {
                            remoteRingingAcked = true
                            offerRetryJob?.cancel()
                            Log.d(TAG, "RINGING confirmed by $convKey")
                            if (!callConnected) {
                                tvStatus.text = "Ringing…"
                                tvStatusVideo.text = "Ringing…"
                            }
                        }
                        "accept", "CALL_ACCEPT", "CALL_ANSWER" -> {
                            remoteRingingAcked = true
                            offerRetryJob?.cancel()
                            Log.d(TAG, "CONNECTED with $convKey")
                            markCallConnected()
                        }
                        "hangup", "reject", "CALL_END", "CALL_REJECT" -> {
                            offerRetryJob?.cancel()
                            Log.d(TAG, "FAILED/ENDED by $convKey")
                            finishCallLocally("Call ended")
                        }
                    }
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            signalJob?.cancel()
            offerRetryJob?.cancel()
            relayService = null
            serviceBound = false
        }
    }

    private fun startOutgoingOfferWithRetries(svc: RelayService, targetWireId: String) {
        offerRetryJob?.cancel()
        offerRetryJob = lifecycleScope.launch {
            val stunEndpoint = if (svc.networkMonitor.hasInternet()) {
                runCatching { StunHelper.discoverReflexiveAddress(1500) }.getOrNull()
            } else null

            val offerJson = JSONObject().apply {
                put("action", "CALL_OFFER")
                put("convKey", convKey)
                put("video", isVideoEnabled)
                put("ts", System.currentTimeMillis())
                if (stunEndpoint != null) {
                    put("publicIp", stunEndpoint.publicIp)
                    put("publicPort", stunEndpoint.publicPort)
                    put("stun", "stun:stun.l.google.com:19302")
                }
            }.toString()

            // 3 quick offer retries within ~3 seconds if no CALL_RINGING ACK returns
            repeat(3) { attempt ->
                if (remoteRingingAcked || callConnected || endingCall) return@launch
                Log.d(TAG, "SENDING_OFFER attempt=${attempt + 1} conv=$convKey wire=$targetWireId")
                svc.sendCallSignalAllTransports(targetWireId, offerJson)
                delay(1000L)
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
        peerName = intent.getStringExtra(EXTRA_PEER_NAME).orEmpty().ifBlank { peerId.take(8) }
        isVideoEnabled = intent.getBooleanExtra(EXTRA_IS_VIDEO, false)
        isIncoming = intent.getBooleanExtra(EXTRA_IS_INCOMING, false)
        fromNotification = intent.getBooleanExtra(EXTRA_FROM_NOTIFICATION, false)
        speakerOn = isVideoEnabled

        mediaEngine = MediaEngine(this)

        bindViews()
        setupPipDrag()
        setupButtons()
        updateCallUiMode()

        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!enterCallPipIfSupported()) {
                    moveTaskToBack(false)
                }
            }
        })

        if (isIncoming) {
            markCallConnected()
        }

        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (isVideoEnabled) needed.add(Manifest.permission.CAMERA)
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permLauncher.launch(missing.toTypedArray())
        } else {
            startCallMedia()
        }
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, RelayService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        super.onStop()
        if (serviceBound) {
            signalJob?.cancel()
            unbindService(connection)
            serviceBound = false
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!endingCall && !isFinishing) {
            enterCallPipIfSupported()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: android.content.res.Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        val controlsVisibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        findViewById<View>(R.id.btnCallMute)?.parent?.let { (it as? View)?.visibility = controlsVisibility }
        cardLocalPreview.visibility = if (isInPictureInPictureMode || !isVideoEnabled) View.GONE else View.VISIBLE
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
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun startUnansweredTimeout(svc: RelayService) {
        timeoutJob?.cancel()
        timeoutJob = lifecycleScope.launch {
            // 15-second explicit check if peer never sent CALL_RINGING ACK
            delay(NO_RESPONSE_TIMEOUT_MS)
            if (!remoteRingingAcked && !callConnected && !endingCall) {
                Log.d(TAG, "FAILED no CALL_RINGING ACK from $convKey within 15s")
                svc.sendCallControlAllTransports(convKey, "CALL_END", isVideoEnabled)
                finishCallLocally("Peer did not respond")
                return@launch
            }
            // Remaining 30s (total 45s) unanswered ringing timeout
            delay((CALL_TIMEOUT_MS - NO_RESPONSE_TIMEOUT_MS).coerceAtLeast(1000L))
            if (!callConnected && !endingCall) {
                svc.sendCallControlAllTransports(convKey, "CALL_END", isVideoEnabled)
                val reason = if (activeRemoteIp == null && !svc.networkMonitor.hasInternet()) {
                    "Peer unreachable — turn on Wi-Fi (no MB needed)"
                } else {
                    "Connection timed out"
                }
                finishCallLocally(reason)
            }
        }
    }

    override fun onDestroy() {
        offerRetryJob?.cancel()
        timeoutJob?.cancel()
        timerJob?.cancel()
        stopVideoUdpStreaming()
        closeCamera()
        stopCameraThread()
        mediaEngine.endCall()
        if (endingCall) {
            relayService?.stopIncomingCallAlert()
            relayService?.setActiveCall(null)
        }
        super.onDestroy()
    }

    private fun bindViews() {
        layoutAudioBackdrop = findViewById(R.id.layoutAudioBackdrop)
        layoutTopOverlay = findViewById(R.id.layoutCallTopOverlay)
        ivRemoteVideo = findViewById(R.id.ivRemoteVideo)
        cardLocalPreview = findViewById(R.id.cardLocalPreview)
        textureLocalPreview = findViewById(R.id.textureLocalPreview)
        tvStatus = findViewById(R.id.tvCallStatus)
        tvStatusVideo = findViewById(R.id.tvCallStatusVideo)
        tvRouteHint = findViewById(R.id.tvCallRouteHint)
        btnMute = findViewById(R.id.btnCallMute)
        btnSpeaker = findViewById(R.id.btnCallSpeaker)
        btnVideoToggle = findViewById(R.id.btnCallVideoToggle)
        btnFlip = findViewById(R.id.btnCallFlip)

        findViewById<TextView>(R.id.tvCallAvatarLarge).text =
            peerName.firstOrNull()?.uppercaseChar()?.toString() ?: "?"
        findViewById<TextView>(R.id.tvCallPeerName).text = peerName
        findViewById<TextView>(R.id.tvCallPeerNameVideo).text = peerName
        btnSpeaker.alpha = if (speakerOn) 1.0f else 0.55f
    }

    private fun setupButtons() {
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
            endingCall = true
            val svc = relayService
            if (svc != null) {
                kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                    svc.sendCallControlAllTransports(peerId, "CALL_END", isVideoEnabled)
                }
                svc.setActiveCall(null)
            }
            finishCallLocally(null)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupPipDrag() {
        var dX = 0f
        var dY = 0f
        cardLocalPreview.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dX = v.x - event.rawX
                    dY = v.y - event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val parent = v.parent as? View ?: return@setOnTouchListener true
                    val nextX = (event.rawX + dX).coerceIn(16f, (parent.width - v.width - 16).toFloat())
                    val nextY = (event.rawY + dY).coerceIn(48f, (parent.height - v.height - 200).toFloat())
                    v.x = nextX
                    v.y = nextY
                    true
                }
                else -> false
            }
        }
    }

    private fun updateCallUiMode() {
        btnVideoToggle.setImageResource(if (isVideoEnabled) R.drawable.ic_videocam else R.drawable.ic_videocam_off)
        btnFlip.visibility = if (isVideoEnabled) View.VISIBLE else View.GONE
        cardLocalPreview.visibility = if (isVideoEnabled) View.VISIBLE else View.GONE
        if (!isVideoEnabled) {
            ivRemoteVideo.visibility = View.GONE
            layoutTopOverlay.visibility = View.GONE
            layoutAudioBackdrop.visibility = View.VISIBLE
        }
    }

    private fun startCallMedia() {
        mediaEngine.startAudioCall(lifecycleScope, activeRemoteIp, speakerOn)
        if (isVideoEnabled) {
            openCameraWhenReady()
            startVideoUdpStreaming(activeRemoteIp)
        }
    }

    private fun markCallConnected() {
        if (callConnected) return
        callConnected = true
        timeoutJob?.cancel()
        relayService?.setActiveCall(
            RelayService.ActiveCallState(peerId, peerName, isVideoEnabled, isIncoming, connected = true)
        )
        callStartMs = System.currentTimeMillis()
        timerJob?.cancel()
        timerJob = lifecycleScope.launch {
            while (isActive) {
                val sec = ((System.currentTimeMillis() - callStartMs) / 1000L).toInt()
                val text = String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60)
                tvStatus.text = text
                tvStatusVideo.text = text
                delay(1000)
            }
        }
    }

    private fun finishCallLocally(toast: String?) {
        endingCall = true
        timeoutJob?.cancel()
        relayService?.setActiveCall(null)
        if (!toast.isNullOrBlank()) {
            Toast.makeText(this, toast, Toast.LENGTH_SHORT).show()
        }
        finish()
    }

    // --- Native Camera2 Preview (fixes black screen completely!) ---

    private fun startCameraThread() {
        if (cameraThread != null) return
        cameraThread = HandlerThread("AMAirSmsCam").apply { start() }
        cameraHandler = Handler(cameraThread!!.looper)
    }

    private fun stopCameraThread() {
        cameraThread?.quitSafely()
        runCatching { cameraThread?.join(500) }
        cameraThread = null
        cameraHandler = null
    }

    private fun openCameraWhenReady() {
        if (!isVideoEnabled) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) return

        if (textureLocalPreview.isAvailable) {
            openCamera()
        } else {
            textureLocalPreview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    openCamera()
                }
                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                    closeCamera()
                    return true
                }
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (!isVideoEnabled || cameraDevice != null) return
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

        runCatching {
            mgr.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    createPreviewSession(camera)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                }
            }, cameraHandler)
        }
    }

    private fun createPreviewSession(camera: CameraDevice) {
        val st = textureLocalPreview.surfaceTexture ?: return
        st.setDefaultBufferSize(640, 480)
        val previewSurface = Surface(st)
        runCatching {
            val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            }
            @Suppress("DEPRECATION")
            camera.createCaptureSession(
                listOf(previewSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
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
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
    }

    // --- Lightweight UDP JPEG Video Frame Streaming (LAN / Wi-Fi Direct, zero WebRTC) ---

    private fun startVideoUdpStreaming(remoteIp: String?) {
        if (!videoStreamActive.compareAndSet(false, true)) return

        runCatching {
            val socket = DatagramSocket(null).apply {
                reuseAddress = true
                bind(java.net.InetSocketAddress(VIDEO_UDP_PORT))
                soTimeout = 1000
            }
            videoSocket = socket

            // Receive remote frames
            videoRecvJob = lifecycleScope.launch(Dispatchers.IO) {
                val buf = ByteArray(64 * 1024)
                while (isActive && videoStreamActive.get()) {
                    runCatching {
                        val pkt = DatagramPacket(buf, buf.size)
                        socket.receive(pkt)
                        if (pkt.length > 100) {
                            val bmp = BitmapFactory.decodeByteArray(pkt.data, pkt.offset, pkt.length)
                            if (bmp != null) {
                                runOnUiThread {
                                    if (!isFinishing && !isDestroyed) {
                                        ivRemoteVideo.visibility = View.VISIBLE
                                        ivRemoteVideo.setImageBitmap(bmp)
                                        layoutAudioBackdrop.visibility = View.GONE
                                        layoutTopOverlay.visibility = View.VISIBLE
                                        markCallConnected()
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Send compact local preview frames when remote IP is known
            if (!remoteIp.isNullOrBlank()) {
                val target = InetAddress.getByName(remoteIp)
                videoSendJob = lifecycleScope.launch(Dispatchers.IO) {
                    val out = ByteArrayOutputStream()
                    while (isActive && videoStreamActive.get()) {
                        if (isVideoEnabled && textureLocalPreview.isAvailable) {
                            val bmp = textureLocalPreview.getBitmap(240, 320)
                            if (bmp != null) {
                                out.reset()
                                val sendBmp = if (useFrontCamera) mirrorBitmap(bmp) else bmp
                                sendBmp.compress(Bitmap.CompressFormat.JPEG, 52, out)
                                val bytes = out.toByteArray()
                                if (bytes.size <= 60_000) {
                                    runCatching {
                                        socket.send(DatagramPacket(bytes, bytes.size, target, VIDEO_UDP_PORT))
                                    }
                                }
                                if (sendBmp !== bmp) sendBmp.recycle()
                                bmp.recycle()
                            }
                        }
                        delay(110) // ~9 fps lightweight stream
                    }
                }
            }
        }
    }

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
        const val EXTRA_PEER_NAME = "peer_name"
        const val EXTRA_IS_VIDEO = "is_video"
        const val EXTRA_IS_INCOMING = "is_incoming"
        const val EXTRA_FROM_NOTIFICATION = "from_notification"
        private const val VIDEO_UDP_PORT = 45459
        private const val NO_RESPONSE_TIMEOUT_MS = 15_000L
        private const val CALL_TIMEOUT_MS = 45_000L

        fun start(context: Context, peerId: String, peerName: String, isVideo: Boolean, isIncoming: Boolean) {
            val convKey = AppStore.getInstance(context).resolveConversationKey(peerId)
            val intent = Intent(context, CallActivity::class.java).apply {
                putExtra(EXTRA_PEER_ID, peerId)
                putExtra(EXTRA_CONV_KEY, convKey)
                putExtra(EXTRA_PEER_NAME, peerName)
                putExtra(EXTRA_IS_VIDEO, isVideo)
                putExtra(EXTRA_IS_INCOMING, isIncoming)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            context.startActivity(intent)
        }
    }
}
