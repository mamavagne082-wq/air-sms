package com.airhybrid.app.core

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-latency WebRTC Audio Stage Engine powered by Cloudflare Realtime TURN
 * (`CloudflareTurnProvider`) + Firestore signaling under
 * `communities/{cid}/channels/{chid}/voice_participants` & `voice_signals`.
 */
class CommunityVoiceEngine private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val store = AppStore.getInstance(appContext)
    private val executor = Executors.newSingleThreadExecutor()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _joinedRoom = MutableStateFlow<Pair<String, String>?>(null) // communityId, channelId
    val joinedRoom: StateFlow<Pair<String, String>?> = _joinedRoom.asStateFlow()

    private val _participants = MutableStateFlow<List<VoiceRoomParticipant>>(emptyList())
    val participants: StateFlow<List<VoiceRoomParticipant>> = _participants.asStateFlow()

    private val _isMuted = MutableStateFlow(false)
    val isMuted: StateFlow<Boolean> = _isMuted.asStateFlow()

    private val _isForceMuted = MutableStateFlow(false)
    val isForceMuted: StateFlow<Boolean> = _isForceMuted.asStateFlow()

    private val _isSpeakerOn = MutableStateFlow(true)
    val isSpeakerOn: StateFlow<Boolean> = _isSpeakerOn.asStateFlow()

    private val _isCameraOn = MutableStateFlow(false)
    val isCameraOn: StateFlow<Boolean> = _isCameraOn.asStateFlow()

    private val _isScreenShareOn = MutableStateFlow(false)
    val isScreenShareOn: StateFlow<Boolean> = _isScreenShareOn.asStateFlow()

    private val _statusText = MutableStateFlow("Idle")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    private var participantsReg: ListenerRegistration? = null
    private var signalsReg: ListenerRegistration? = null

    private var factory: PeerConnectionFactory? = null
    private var adm: JavaAudioDeviceModule? = null
    private var audioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private val remoteAudioTracks = ConcurrentHashMap<String, AudioTrack>()
    private var iceServers: List<PeerConnection.IceServer> = emptyList()
    private var audioFocusRequest: AudioFocusRequest? = null

    private val peerConnections = ConcurrentHashMap<String, PeerConnection>()
    private val remoteDescSet = ConcurrentHashMap<String, Boolean>()
    private val pendingIce = ConcurrentHashMap<String, MutableList<IceCandidate>>()
    private val seenSignalIds = ConcurrentHashMap.newKeySet<String>()
    private val activeFlag = AtomicBoolean(false)

    private var prevAudioMode: Int = AudioManager.MODE_NORMAL

    fun joinRoom(communityId: String, channelId: String) {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            _statusText.value = "Microphone permission required"
            return
        }
        val current = _joinedRoom.value
        if (current != null && current.first == communityId && current.second == channelId && activeFlag.get()) {
            return
        }
        leaveRoom()

        if (!FirebaseSyncManager.initIfConfigured(appContext)) {
            _statusText.value = "Internet required for Voice Room"
            return
        }

        val myU = CommunityHubItem.cleanHandle(store.username)
        if (myU.isEmpty()) return

        activeFlag.set(true)
        _isMuted.value = false
        _isForceMuted.value = false
        _isSpeakerOn.value = true
        _isCameraOn.value = false
        _isScreenShareOn.value = false
        _joinedRoom.value = communityId to channelId
        _statusText.value = "Connecting via Cloudflare TURN…"

        scope.launch {
            FirebaseSyncManager.ensureFirebaseSession(appContext)
            iceServers = CloudflareTurnProvider.getIceServers()
            if (!activeFlag.get()) return@launch

            executor.execute {
                val initOk = initAudioFactoryLocked()
                runCatching { applyAudioRoutingLocked() }
                if (!initOk) {
                    _statusText.value = "Audio engine unavailable"
                }
            }

            val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return@launch
            val chRef = db.collection(CommunityHubRepository.COL_COMMUNITIES).document(communityId)
                .collection(CommunityHubRepository.SUBCOL_CHANNELS).document(channelId)

            val selfDoc = VoiceRoomParticipant(
                username = myU,
                userId = store.userId,
                displayName = store.displayName,
                muted = false,
                forceMuted = false,
                speaking = true
            )
            chRef.collection(CommunityHubRepository.SUBCOL_VOICE_PARTICIPANTS)
                .document(myU)
                .set(selfDoc.toMap(), SetOptions.merge())

            _statusText.value = "Voice Connected • Live Audio"

            participantsReg = chRef.collection(CommunityHubRepository.SUBCOL_VOICE_PARTICIPANTS)
                .addSnapshotListener { snap, err ->
                    if (err != null || snap == null || !activeFlag.get()) return@addSnapshotListener
                    val list = snap.documents.mapNotNull { it.data?.let(VoiceRoomParticipant::fromMap) }
                        .sortedBy { it.joinedAtMs }
                    _participants.value = list

                    val selfState = list.firstOrNull { it.username == myU }
                    if (selfState != null) {
                        val forced = selfState.forceMuted
                        if (_isForceMuted.value != forced) {
                            _isForceMuted.value = forced
                            updateTrackEnabled()
                        }
                    }

                    val remoteUsers = list.map { it.username }.filter { it != myU }.toSet()
                    peerConnections.keys.filter { it !in remoteUsers }.forEach { gone ->
                        closePeerConnection(gone)
                    }
                    remoteUsers.forEach { peerU ->
                        if (!peerConnections.containsKey(peerU) && myU < peerU) {
                            executor.execute { createAndOfferPeerLocked(communityId, channelId, peerU) }
                        }
                    }
                }

            signalsReg = chRef.collection(CommunityHubRepository.SUBCOL_VOICE_SIGNALS)
                .whereEqualTo("to", myU)
                .addSnapshotListener { snap, err ->
                    if (err != null || snap == null || !activeFlag.get()) return@addSnapshotListener
                    for (doc in snap.documents) {
                        val id = doc.id
                        if (!seenSignalIds.add(id)) continue
                        val data = doc.data ?: continue
                        val from = CommunityHubItem.cleanHandle(data["from"] as? String)
                        val kind = (data["kind"] as? String).orEmpty()
                        val payload = (data["payload"] as? String).orEmpty()
                        if (from.isNotEmpty() && from != myU && payload.isNotEmpty()) {
                            executor.execute { handleSignalLocked(communityId, channelId, from, kind, payload) }
                        }
                        runCatching { doc.reference.delete() }
                    }
                }
        }
    }

    fun toggleMute() {
        val room = _joinedRoom.value ?: return
        if (_isForceMuted.value) return
        val next = !_isMuted.value
        _isMuted.value = next
        updateTrackEnabled()
        val myU = CommunityHubItem.cleanHandle(store.username)
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return
        db.collection(CommunityHubRepository.COL_COMMUNITIES).document(room.first)
            .collection(CommunityHubRepository.SUBCOL_CHANNELS).document(room.second)
            .collection(CommunityHubRepository.SUBCOL_VOICE_PARTICIPANTS).document(myU)
            .update(mapOf("muted" to next, "speaking" to !next))
    }

    fun toggleSpeaker() {
        _isSpeakerOn.value = !_isSpeakerOn.value
        executor.execute { applyAudioRoutingLocked() }
    }

    fun setCameraEnabled(enabled: Boolean) {
        _isCameraOn.value = enabled
    }

    fun setScreenShareEnabled(enabled: Boolean) {
        _isScreenShareOn.value = enabled
    }

    fun leaveRoom() {
        val room = _joinedRoom.value
        activeFlag.set(false)
        _joinedRoom.value = null
        _participants.value = emptyList()
        _isCameraOn.value = false
        _isScreenShareOn.value = false
        _statusText.value = "Idle"

        runCatching { participantsReg?.remove() }
        runCatching { signalsReg?.remove() }
        participantsReg = null
        signalsReg = null
        seenSignalIds.clear()

        if (room != null) {
            val myU = CommunityHubItem.cleanHandle(store.username)
            if (myU.isNotEmpty()) {
                val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull()
                db?.collection(CommunityHubRepository.COL_COMMUNITIES)?.document(room.first)
                    ?.collection(CommunityHubRepository.SUBCOL_CHANNELS)?.document(room.second)
                    ?.collection(CommunityHubRepository.SUBCOL_VOICE_PARTICIPANTS)?.document(myU)
                    ?.delete()
            }
        }

        executor.execute {
            peerConnections.keys.toList().forEach { closePeerConnection(it) }
            remoteAudioTracks.clear()
            runCatching { localAudioTrack?.dispose() }
            localAudioTrack = null
            runCatching { audioSource?.dispose() }
            audioSource = null
            runCatching { factory?.dispose() }
            factory = null
            runCatching { adm?.release() }
            adm = null
            abandonAudioFocusLocked()
        }
    }

    private fun updateTrackEnabled() {
        val active = activeFlag.get() && !_isMuted.value && !_isForceMuted.value
        executor.execute {
            runCatching {
                localAudioTrack?.setEnabled(active)
                localAudioTrack?.setVolume(if (active) 1.0 else 0.0)
                val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                am?.isMicrophoneMute = !active
            }
        }
    }

    private fun initAudioFactoryLocked(): Boolean {
        if (factory != null) return true
        return runCatching {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(appContext).createInitializationOptions()
            )
            val audioAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()

            val module = runCatching {
                JavaAudioDeviceModule.builder(appContext)
                    .setSampleRate(48_000)
                    .setUseHardwareAcousticEchoCanceler(true)
                    .setUseHardwareNoiseSuppressor(true)
                    .setAudioAttributes(audioAttrs)
                    .setUseLowLatency(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    .createAudioDeviceModule()
            }.getOrElse {
                Log.w(TAG, "Hardware ADM fallback to safe software ADM: ${it.message}")
                JavaAudioDeviceModule.builder(appContext)
                    .setUseHardwareAcousticEchoCanceler(false)
                    .setUseHardwareNoiseSuppressor(false)
                    .setUseLowLatency(false)
                    .createAudioDeviceModule()
            }
            adm = module

            val pcf = PeerConnectionFactory.builder()
                .setAudioDeviceModule(module)
                .createPeerConnectionFactory()
            factory = pcf

            val constraints = MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
            }
            val src = pcf.createAudioSource(constraints)
            audioSource = src
            localAudioTrack = pcf.createAudioTrack("AMAirStageA0", src).apply {
                setEnabled(!_isMuted.value && !_isForceMuted.value)
                setVolume(1.0)
            }
            true
        }.onFailure { e ->
            Log.e(TAG, "initAudioFactoryLocked failed", e)
        }.getOrDefault(false)
    }

    @Suppress("DEPRECATION")
    private fun applyAudioRoutingLocked() {
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            if (prevAudioMode == AudioManager.MODE_NORMAL && am.mode != AudioManager.MODE_IN_COMMUNICATION) {
                prevAudioMode = am.mode
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && audioFocusRequest == null) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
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
            } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                am.requestAudioFocus(null, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            }
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            am.isMicrophoneMute = _isMuted.value || _isForceMuted.value
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val desiredType = if (_isSpeakerOn.value) {
                    android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                } else {
                    android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                }
                val dev = am.availableCommunicationDevices.firstOrNull { it.type == desiredType }
                if (dev != null) am.setCommunicationDevice(dev)
            }
            am.isSpeakerphoneOn = _isSpeakerOn.value
        }
    }

    @Suppress("DEPRECATION")
    private fun abandonAudioFocusLocked() {
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
            } else {
                am.abandonAudioFocus(null)
            }
            audioFocusRequest = null
            am.isMicrophoneMute = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            }
            am.isSpeakerphoneOn = false
            am.mode = prevAudioMode
        }
    }

    private fun activateAllAudioPaths(pc: PeerConnection, remoteUser: String) {
        runCatching {
            pc.setAudioPlayout(true)
            pc.setAudioRecording(true)
            localAudioTrack?.setEnabled(!_isMuted.value && !_isForceMuted.value)
            localAudioTrack?.setVolume(if (!_isMuted.value && !_isForceMuted.value) 1.0 else 0.0)
            remoteAudioTracks[remoteUser]?.apply {
                setEnabled(true)
                setVolume(1.0)
            }
        }
    }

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
        val desiredParams = "minptime=10;ptime=10;maxptime=20;useinbandfec=1;usedtx=0;stereo=0;maxaveragebitrate=32000"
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

    private fun createPeerConnectionLocked(
        communityId: String,
        channelId: String,
        remoteUser: String
    ): PeerConnection? {
        val pcf = factory ?: return null
        val track = localAudioTrack ?: return null
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            iceTransportsType = PeerConnection.IceTransportsType.ALL
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            audioJitterBufferMaxPackets = 25
            audioJitterBufferFastAccelerate = true
            enableDscp = true
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }
        val pc = pcf.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                when (s) {
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        executor.execute {
                            applyAudioRoutingLocked()
                            peerConnections[remoteUser]?.let { activateAllAudioPaths(it, remoteUser) }
                        }
                        _statusText.value = "Voice Connected • Clear Audio"
                    }
                    else -> Unit
                }
            }
            override fun onIceConnectionReceivingChange(r: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidate(cand: IceCandidate?) {
                if (cand == null || !activeFlag.get()) return
                val payload = JSONObject().apply {
                    put("sdpMid", cand.sdpMid)
                    put("sdpMLineIndex", cand.sdpMLineIndex)
                    put("sdp", cand.sdp)
                }.toString()
                sendSignal(communityId, channelId, remoteUser, "ICE", payload)
            }
            override fun onIceCandidatesRemoved(cands: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {
                val t = stream?.audioTracks?.firstOrNull() ?: return
                t.setEnabled(true)
                t.setVolume(1.0)
                remoteAudioTracks[remoteUser] = t
            }
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(dc: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                val t = receiver?.track() as? AudioTrack ?: return
                t.setEnabled(true)
                t.setVolume(1.0)
                remoteAudioTracks[remoteUser] = t
            }
            override fun onTrack(transceiver: RtpTransceiver?) {
                val t = transceiver?.receiver?.track() as? AudioTrack ?: return
                t.setEnabled(true)
                t.setVolume(1.0)
                remoteAudioTracks[remoteUser] = t
            }
        }) ?: return null

        pc.addTrack(track, listOf("AMAirStage"))
        peerConnections[remoteUser] = pc
        remoteDescSet[remoteUser] = false
        return pc
    }

    private fun createAndOfferPeerLocked(communityId: String, channelId: String, remoteUser: String) {
        if (!activeFlag.get()) return
        val pc = peerConnections[remoteUser] ?: createPeerConnectionLocked(communityId, channelId, remoteUser) ?: return
        val mc = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
        }
        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription?) {
                if (desc == null || !activeFlag.get()) return
                val tuned = SessionDescription(desc.type, tuneOpusSdp(desc.description))
                executor.execute {
                    pc.setLocalDescription(object : SdpObserver {
                        override fun onSetSuccess() {
                            sendSignal(communityId, channelId, remoteUser, "OFFER", tuned.description)
                        }
                        override fun onSetFailure(p0: String?) {}
                        override fun onCreateSuccess(p0: SessionDescription?) {}
                        override fun onCreateFailure(p0: String?) {}
                    }, tuned)
                }
            }
            override fun onCreateFailure(p0: String?) {}
            override fun onSetSuccess() {}
            override fun onSetFailure(p0: String?) {}
        }, mc)
    }

    private fun handleSignalLocked(
        communityId: String,
        channelId: String,
        from: String,
        kind: String,
        payload: String
    ) {
        if (!activeFlag.get()) return
        when (kind) {
            "OFFER" -> {
                val pc = peerConnections[from] ?: createPeerConnectionLocked(communityId, channelId, from) ?: return
                val desc = SessionDescription(SessionDescription.Type.OFFER, tuneOpusSdp(payload))
                pc.setRemoteDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        remoteDescSet[from] = true
                        drainIceLocked(from, pc)
                        val mc = MediaConstraints().apply {
                            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
                        }
                        pc.createAnswer(object : SdpObserver {
                            override fun onCreateSuccess(ans: SessionDescription?) {
                                if (ans == null || !activeFlag.get()) return
                                val tuned = SessionDescription(ans.type, tuneOpusSdp(ans.description))
                                executor.execute {
                                    pc.setLocalDescription(object : SdpObserver {
                                        override fun onSetSuccess() {
                                            sendSignal(communityId, channelId, from, "ANSWER", tuned.description)
                                            activateAllAudioPaths(pc, from)
                                        }
                                        override fun onSetFailure(p0: String?) {}
                                        override fun onCreateSuccess(p0: SessionDescription?) {}
                                        override fun onCreateFailure(p0: String?) {}
                                    }, tuned)
                                }
                            }
                            override fun onCreateFailure(p0: String?) {}
                            override fun onSetSuccess() {}
                            override fun onSetFailure(p0: String?) {}
                        }, mc)
                    }
                    override fun onSetFailure(p0: String?) {}
                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onCreateFailure(p0: String?) {}
                }, desc)
            }
            "ANSWER" -> {
                val pc = peerConnections[from] ?: return
                val desc = SessionDescription(SessionDescription.Type.ANSWER, tuneOpusSdp(payload))
                pc.setRemoteDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        remoteDescSet[from] = true
                        drainIceLocked(from, pc)
                        activateAllAudioPaths(pc, from)
                    }
                    override fun onSetFailure(p0: String?) {}
                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onCreateFailure(p0: String?) {}
                }, desc)
            }
            "ICE" -> {
                val obj = runCatching { JSONObject(payload) }.getOrNull() ?: return
                val cand = IceCandidate(obj.optString("sdpMid"), obj.optInt("sdpMLineIndex", 0), obj.optString("sdp"))
                val pc = peerConnections[from]
                if (pc != null && remoteDescSet[from] == true) {
                    pc.addIceCandidate(cand)
                } else {
                    pendingIce.getOrPut(from) { mutableListOf() }.add(cand)
                }
            }
        }
    }

    private fun drainIceLocked(remoteUser: String, pc: PeerConnection) {
        val list = pendingIce.remove(remoteUser) ?: return
        list.forEach { runCatching { pc.addIceCandidate(it) } }
    }

    private fun closePeerConnection(remoteUser: String) {
        remoteDescSet.remove(remoteUser)
        pendingIce.remove(remoteUser)
        remoteAudioTracks.remove(remoteUser)
        peerConnections.remove(remoteUser)?.let { runCatching { it.close(); it.dispose() } }
    }

    private fun sendSignal(
        communityId: String,
        channelId: String,
        toUser: String,
        kind: String,
        payload: String
    ) {
        val myU = CommunityHubItem.cleanHandle(store.username)
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return
        val id = UUID.randomUUID().toString()
        val map = hashMapOf<String, Any>(
            "from" to myU,
            "to" to CommunityHubItem.cleanHandle(toUser),
            "kind" to kind,
            "payload" to payload,
            "ts" to System.currentTimeMillis()
        )
        db.collection(CommunityHubRepository.COL_COMMUNITIES).document(communityId)
            .collection(CommunityHubRepository.SUBCOL_CHANNELS).document(channelId)
            .collection(CommunityHubRepository.SUBCOL_VOICE_SIGNALS).document(id)
            .set(map)
            .addOnFailureListener { e ->
                Log.w(TAG, "Voice signal drop ($kind): ${e.message}")
            }
    }

    companion object {
        private const val TAG = "CommunityVoiceEngine"

        @Volatile
        private var instance: CommunityVoiceEngine? = null

        fun getInstance(context: Context): CommunityVoiceEngine {
            return instance ?: synchronized(this) {
                instance ?: CommunityVoiceEngine(context.applicationContext).also { instance = it }
            }
        }
    }
}
