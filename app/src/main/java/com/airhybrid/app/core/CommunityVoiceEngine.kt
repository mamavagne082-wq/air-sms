package com.airhybrid.app.core

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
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
 * Low-latency WebRTC Audio Room / Stage Engine powered by Cloudflare Realtime TURN
 * (`CloudflareTurnProvider`) + Firestore signaling under
 * `communities/{cid}/channels/{chid}/voice_participants` & `voice_signals`.
 *
 * Uses deterministic offer ownership (`myUsername < peerUsername`) so N participants form
 * clean full-duplex Opus 48kHz audio meshes without glare or extra native binaries.
 */
class CommunityVoiceEngine(private val context: Context) {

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

    private val _statusText = MutableStateFlow("Idle")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    private var participantsReg: ListenerRegistration? = null
    private var signalsReg: ListenerRegistration? = null

    private var factory: PeerConnectionFactory? = null
    private var adm: JavaAudioDeviceModule? = null
    private var audioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private var iceServers: List<PeerConnection.IceServer> = emptyList()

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
        _joinedRoom.value = communityId to channelId
        _statusText.value = "Connecting via Cloudflare TURN…"

        scope.launch {
            FirebaseSyncManager.ensureFirebaseSession(appContext)
            iceServers = CloudflareTurnProvider.getIceServers()
            if (!activeFlag.get()) return@launch

            executor.execute {
                initAudioFactoryLocked()
                runCatching { applyAudioRoutingLocked() }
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

            _statusText.value = "Connected • Live Audio"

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

    fun leaveRoom() {
        val room = _joinedRoom.value
        activeFlag.set(false)
        _joinedRoom.value = null
        _participants.value = emptyList()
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
            runCatching { localAudioTrack?.dispose() }
            localAudioTrack = null
            runCatching { audioSource?.dispose() }
            audioSource = null
            runCatching { factory?.dispose() }
            factory = null
            runCatching { adm?.release() }
            adm = null
            runCatching {
                val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                am?.isSpeakerphoneOn = false
                am?.mode = prevAudioMode
            }
        }
    }

    private fun updateTrackEnabled() {
        val active = activeFlag.get() && !_isMuted.value && !_isForceMuted.value
        executor.execute {
            runCatching {
                localAudioTrack?.setEnabled(active)
                localAudioTrack?.setVolume(if (active) 1.0 else 0.0)
            }
        }
    }

    private fun initAudioFactoryLocked() {
        if (factory != null) return
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(appContext).createInitializationOptions()
        )
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val module = JavaAudioDeviceModule.builder(appContext)
            .setSampleRate(48_000)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .setAudioAttributes(audioAttrs)
            .setUseLowLatency(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            .createAudioDeviceModule()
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
    }

    @Suppress("DEPRECATION")
    private fun applyAudioRoutingLocked() {
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        prevAudioMode = am.mode
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        am.isSpeakerphoneOn = _isSpeakerOn.value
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
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }
        val pc = pcf.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {}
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
                stream?.audioTracks?.firstOrNull()?.apply { setEnabled(true); setVolume(1.0) }
            }
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(dc: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                val t = receiver?.track() as? AudioTrack
                t?.apply { setEnabled(true); setVolume(1.0) }
            }
            override fun onTrack(transceiver: RtpTransceiver?) {
                val t = transceiver?.receiver?.track() as? AudioTrack
                t?.apply { setEnabled(true); setVolume(1.0) }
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
                executor.execute {
                    pc.setLocalDescription(object : SdpObserver {
                        override fun onSetSuccess() {
                            sendSignal(communityId, channelId, remoteUser, "OFFER", desc.description)
                        }
                        override fun onSetFailure(p0: String?) {}
                        override fun onCreateSuccess(p0: SessionDescription?) {}
                        override fun onCreateFailure(p0: String?) {}
                    }, desc)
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
                val desc = SessionDescription(SessionDescription.Type.OFFER, payload)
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
                                executor.execute {
                                    pc.setLocalDescription(object : SdpObserver {
                                        override fun onSetSuccess() {
                                            sendSignal(communityId, channelId, from, "ANSWER", ans.description)
                                        }
                                        override fun onSetFailure(p0: String?) {}
                                        override fun onCreateSuccess(p0: SessionDescription?) {}
                                        override fun onCreateFailure(p0: String?) {}
                                    }, ans)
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
                val desc = SessionDescription(SessionDescription.Type.ANSWER, payload)
                pc.setRemoteDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        remoteDescSet[from] = true
                        drainIceLocked(from, pc)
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
    }
}
