package com.airhybrid.app.core

import com.airhybrid.app.transports.OnlineTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyPair
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Zero-Deployment MQTT-over-WSS Anonymous Stranger Matchmaking & Chat Engine.
 *
 * Privacy rules:
 * - Queue (`amairsms/v1/stranger/queue`) and Session (`amairsms/v1/stranger/session/<id>`)
 *   messages NEVER carry real Display Name, @username, Email, Phone, or Profile Picture.
 * - Uses ephemeral per-search ECDH secp256r1 keys to E2EE encrypt session chat packets.
 * - Matching algorithm prefers compatible `I am` <-> `Interested in` + shared interests,
 *   automatically falling back to `Anyone` after 5+ seconds if no exact match is waiting.
 * - Identity reveal occurs ONLY if BOTH users explicitly consent via mutual Reveal accept.
 * - Sealed staff moderation token lets abused users report a Stranger to Staff without ever
 *   exposing the Stranger's identity to the reporter UI.
 */
class StrangerMatchEngine(
    private val scope: CoroutineScope,
    private val store: AppStore,
    private val onlineTransport: OnlineTransport
) {

    enum class MatchState {
        IDLE,
        SEARCHING,
        CONNECTED,
        ENDED
    }

    data class StrangerUiState(
        val state: MatchState = MatchState.IDLE,
        val sessionId: String = "",
        val messages: List<StrangerMessage> = emptyList(),
        val strangerTyping: Boolean = false,
        val matchedTags: List<String> = emptyList(),
        val statusHint: String = "Ready",
        val revealRequestedByMe: Boolean = false,
        val revealRequestedByPeer: Boolean = false,
        val revealedPeerUsername: String = "",
        val revealedPeerName: String = "",
        val canReport: Boolean = false
    )

    private data class SeekerTicket(
        val anonId: String,
        val myGender: String,
        val wantGender: String,
        val interests: List<String>,
        val pubKey: String,
        val waitMs: Long,
        val staffToken: String,
        val seenAtMs: Long
    )

    private val _uiState = MutableStateFlow(StrangerUiState())
    val uiState: StateFlow<StrangerUiState> = _uiState.asStateFlow()

    private val activeSeekers = ConcurrentHashMap<String, SeekerTicket>()
    private val recentlyMatched = ConcurrentHashMap<String, Long>()
    private val seenSessionMsgIds = ConcurrentHashMap<String, Long>()

    @Volatile
    private var myAnonId: String = ""

    @Volatile
    private var myEphemeralKeyPair: KeyPair? = null

    @Volatile
    private var activeSessionId: String = ""

    @Volatile
    private var sessionSharedKey: ByteArray? = null

    @Volatile
    private var currentPeerAnonId: String = ""

    @Volatile
    private var currentPeerStaffToken: String = ""

    @Volatile
    private var searchStartedAtMs: Long = 0L

    @Volatile
    private var myGender: String = "Anonymous"

    @Volatile
    private var myWantGender: String = "Anyone"

    @Volatile
    private var myInterests: List<String> = emptyList()

    private var searchLoopJob: Job? = null
    private var typingClearJob: Job? = null

    @Synchronized
    fun startSearch(gender: String, wantGender: String, interests: List<String>) {
        if (store.isAccountRestricted()) {
            stopAndReset("Your account is restricted.")
            return
        }
        teardownSessionOnly(sendLeave = false)

        myGender = gender.ifBlank { "Anonymous" }
        myWantGender = wantGender.ifBlank { "Anyone" }
        myInterests = interests.take(8)
        myAnonId = "st_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        myEphemeralKeyPair = CryptoManager.generateIdentityKeyPair()
        searchStartedAtMs = System.currentTimeMillis()
        activeSeekers.clear()
        seenSessionMsgIds.clear()

        _uiState.value = StrangerUiState(
            state = MatchState.SEARCHING,
            statusHint = "Looking for a match (${myWantGender})…",
            messages = listOf(
                StrangerMessage(
                    text = "Searching for an anonymous stranger matching your preferences…",
                    isMine = false,
                    isSystem = true
                )
            )
        )

        searchLoopJob?.cancel()
        searchLoopJob = scope.launch(Dispatchers.IO) {
            if (!onlineTransport.isConnected()) {
                onlineTransport.awaitConnected(2500L)
            }
            onlineTransport.subscribeStrangerQueue()

            while (isActive && _uiState.value.state == MatchState.SEARCHING) {
                val now = System.currentTimeMillis()
                val elapsed = (now - searchStartedAtMs).coerceAtLeast(0L)
                publishSeekTicket(elapsed)

                // Prune stale seekers (>7s without heartbeat) & expired recent blocks (>15s)
                activeSeekers.entries.removeIf { now - it.value.seenAtMs > 7_000L }
                recentlyMatched.entries.removeIf { now - it.value > 15_000L }

                val candidate = pickBestCandidate(now, elapsed)
                if (candidate != null) {
                    val initiator = myAnonId < candidate.anonId || (elapsed >= 5_000L && candidate.waitMs < 2_500L)
                    if (initiator) {
                        initiateOffer(candidate)
                    }
                } else if (elapsed >= 5_000L) {
                    _uiState.value = _uiState.value.copy(
                        statusHint = "No exact match yet • Matching with anyone online…"
                    )
                }
                delay(1400L)
            }
        }
    }

    fun nextStranger() {
        val prevGender = myGender
        val prevWant = myWantGender
        val prevTags = myInterests
        val peerAnon = currentPeerAnonId
        if (peerAnon.isNotBlank()) {
            recentlyMatched[peerAnon] = System.currentTimeMillis()
        }
        teardownSessionOnly(sendLeave = true)
        startSearch(prevGender, prevWant, prevTags)
    }

    fun stopChat(sendLeave: Boolean = true) {
        teardownSessionOnly(sendLeave = sendLeave)
        _uiState.value = StrangerUiState(state = MatchState.IDLE)
    }

    private fun stopAndReset(msg: String) {
        teardownSessionOnly(sendLeave = false)
        _uiState.value = StrangerUiState(state = MatchState.ENDED, statusHint = msg)
    }

    private fun buildMySealedStaffToken(): String {
        val obj = JSONObject().apply {
            put("u", store.username)
            put("uid", store.userId)
            put("did", store.deviceId)
        }.toString()
        return CryptoManager.sealModerationToken(obj)
    }

    private fun publishSeekTicket(elapsedMs: Long) {
        val kp = myEphemeralKeyPair ?: return
        val obj = JSONObject().apply {
            put("op", "SEEK")
            put("anonId", myAnonId)
            put("gender", myGender)
            put("want", myWantGender)
            put("tags", JSONArray(myInterests))
            put("pub", CryptoManager.encodePublicKey(kp.public))
            put("waitMs", elapsedMs)
            put("st", buildMySealedStaffToken())
            put("ts", System.currentTimeMillis())
        }
        onlineTransport.publishStrangerQueue(obj.toString())
    }

    private fun pickBestCandidate(now: Long, myWaitMs: Long): SeekerTicket? {
        val allowAnyFallback = myWaitMs >= 5_000L
        val relaxTags = myWaitMs >= 2_500L
        var best: SeekerTicket? = null
        var bestScore = -1

        for (t in activeSeekers.values) {
            if (t.anonId == myAnonId) continue
            if (recentlyMatched.containsKey(t.anonId)) continue

            val iWantThem = myWantGender.equals("Anyone", true) || myWantGender.equals(t.myGender, true)
            val theyWantMe = t.wantGender.equals("Anyone", true) || t.wantGender.equals(myGender, true)
            val genderCompatible = iWantThem && theyWantMe

            val sharedTags = myInterests.count { tag ->
                t.interests.any { it.equals(tag, ignoreCase = true) }
            }
            val tagsCompatible = sharedTags > 0 || myInterests.isEmpty() || t.interests.isEmpty()

            if (!allowAnyFallback && !t.waitMs.let { it >= 5_000L }) {
                if (!genderCompatible) continue
                if (!relaxTags && !tagsCompatible) continue
            }

            val score = (if (genderCompatible) 100 else 10) + sharedTags * 25
            if (score > bestScore) {
                bestScore = score
                best = t
            }
        }
        return best
    }

    private fun initiateOffer(candidate: SeekerTicket) {
        val kp = myEphemeralKeyPair ?: return
        val peerPub = CryptoManager.decodePublicKey(candidate.pubKey) ?: return
        val shared = CryptoManager.deriveSharedKey(kp.private, peerPub)
        val sid = UUID.randomUUID().toString().replace("-", "").take(20)
        val matched = myInterests.filter { tag ->
            candidate.interests.any { it.equals(tag, ignoreCase = true) }
        }

        // Prevent re-offering the same candidate every tick if they're slow or already left
        recentlyMatched[candidate.anonId] = System.currentTimeMillis()

        onlineTransport.subscribeStrangerSession(sid)

        val offer = JSONObject().apply {
            put("op", "MATCH_OFFER")
            put("sessionId", sid)
            put("fromAnonId", myAnonId)
            put("toAnonId", candidate.anonId)
            put("fromPub", CryptoManager.encodePublicKey(kp.public))
            put("tags", JSONArray(matched))
            put("st", candidate.staffToken.ifBlank { "" })
            put("fromSt", buildMySealedStaffToken())
            put("ts", System.currentTimeMillis())
        }
        onlineTransport.publishStrangerQueue(offer.toString())
    }

    @Synchronized
    fun onQueueMessage(jsonText: String) {
        val obj = runCatching { JSONObject(jsonText) }.getOrNull() ?: return
        val op = obj.optString("op")
        val fromAnon = obj.optString("fromAnonId", obj.optString("anonId"))
        if (fromAnon.isBlank() || fromAnon == myAnonId) return

        when (op) {
            "SEEK" -> {
                if (_uiState.value.state != MatchState.SEARCHING) return
                val pub = obj.optString("pub")
                if (pub.isBlank()) return
                val arr = obj.optJSONArray("tags")
                val tags = buildList {
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            arr.optString(i, "").takeIf { it.isNotBlank() }?.let(::add)
                        }
                    }
                }
                activeSeekers[fromAnon] = SeekerTicket(
                    anonId = fromAnon,
                    myGender = obj.optString("gender", "Anonymous"),
                    wantGender = obj.optString("want", "Anyone"),
                    interests = tags,
                    pubKey = pub,
                    waitMs = obj.optLong("waitMs", 0L),
                    staffToken = obj.optString("st", ""),
                    seenAtMs = System.currentTimeMillis()
                )
            }

            "MATCH_OFFER" -> {
                if (obj.optString("toAnonId") != myAnonId) return
                if (_uiState.value.state != MatchState.SEARCHING) return
                val sid = obj.optString("sessionId")
                val peerPubB64 = obj.optString("fromPub")
                val kp = myEphemeralKeyPair ?: return
                val peerPub = CryptoManager.decodePublicKey(peerPubB64) ?: return

                val shared = CryptoManager.deriveSharedKey(kp.private, peerPub)
                val tagsArr = obj.optJSONArray("tags")
                val matched = buildList {
                    if (tagsArr != null) {
                        for (i in 0 until tagsArr.length()) {
                            tagsArr.optString(i, "").takeIf { it.isNotBlank() }?.let(::add)
                        }
                    }
                }

                activeSessionId = sid
                sessionSharedKey = shared
                currentPeerAnonId = fromAnon
                currentPeerStaffToken = obj.optString("fromSt", "")
                searchLoopJob?.cancel()

                onlineTransport.subscribeStrangerSession(sid)
                onlineTransport.unsubscribeStrangerQueue()

                val ack = JSONObject().apply {
                    put("op", "MATCH_ACK")
                    put("sessionId", sid)
                    put("fromAnonId", myAnonId)
                    put("toAnonId", fromAnon)
                    put("fromPub", CryptoManager.encodePublicKey(kp.public))
                    put("tags", JSONArray(matched))
                    put("st", buildMySealedStaffToken())
                    put("ts", System.currentTimeMillis())
                }
                onlineTransport.publishStrangerQueue(ack.toString())

                transitionToConnected(sid, matched)
            }

            "MATCH_ACK" -> {
                if (obj.optString("toAnonId") != myAnonId) return
                if (_uiState.value.state != MatchState.SEARCHING) return
                val sid = obj.optString("sessionId")
                val peerPubB64 = obj.optString("fromPub")
                val kp = myEphemeralKeyPair ?: return
                val peerPub = CryptoManager.decodePublicKey(peerPubB64) ?: return

                val shared = CryptoManager.deriveSharedKey(kp.private, peerPub)
                val tagsArr = obj.optJSONArray("tags")
                val matched = buildList {
                    if (tagsArr != null) {
                        for (i in 0 until tagsArr.length()) {
                            tagsArr.optString(i, "").takeIf { it.isNotBlank() }?.let(::add)
                        }
                    }
                }

                activeSessionId = sid
                sessionSharedKey = shared
                currentPeerAnonId = fromAnon
                currentPeerStaffToken = obj.optString("st", "")
                searchLoopJob?.cancel()

                onlineTransport.unsubscribeStrangerQueue()
                transitionToConnected(sid, matched)
            }
        }
    }

    private fun transitionToConnected(sid: String, matchedTags: List<String>) {
        val tagLine = if (matchedTags.isNotEmpty()) {
            "Matched interests: ${matchedTags.joinToString(", ")}"
        } else {
            "Online • Anonymous E2EE Chat"
        }
        _uiState.value = StrangerUiState(
            state = MatchState.CONNECTED,
            sessionId = sid,
            matchedTags = matchedTags,
            statusHint = tagLine,
            canReport = true,
            messages = listOf(
                StrangerMessage(
                    text = "You are now connected with a Stranger. Say hi! 👋\n" +
                        (if (matchedTags.isNotEmpty()) "Common tags: ${matchedTags.joinToString(", ")}" else "Your name, @username, photo & email remain hidden."),
                    isMine = false,
                    isSystem = true
                )
            )
        )
    }

    fun sendChatMessage(text: String) {
        val clean = text.trim()
        if (clean.isEmpty() || _uiState.value.state != MatchState.CONNECTED) return
        val sid = activeSessionId
        val key = sessionSharedKey ?: return
        val msgId = UUID.randomUUID().toString()
        val msg = StrangerMessage(id = msgId, text = clean, isMine = true)
        appendMessage(msg)

        scope.launch(Dispatchers.IO) {
            val payload = JSONObject().apply {
                put("op", "MSG")
                put("id", msgId)
                put("text", clean)
                put("ts", msg.timestamp)
            }.toString()
            publishEncryptedSessionOp(sid, key, payload)
        }
    }

    fun sendTyping(typing: Boolean) {
        val sid = activeSessionId
        val key = sessionSharedKey ?: return
        if (_uiState.value.state != MatchState.CONNECTED) return
        scope.launch(Dispatchers.IO) {
            val payload = JSONObject().apply {
                put("op", "TYPING")
                put("typing", typing)
            }.toString()
            publishEncryptedSessionOp(sid, key, payload)
        }
    }

    /**
     * Step 1 of Mutual Identity Reveal: asks peer to agree before ANY identity leaves the device.
     */
    fun requestOrAcceptReveal() {
        val cur = _uiState.value
        if (cur.state != MatchState.CONNECTED || cur.revealedPeerUsername.isNotEmpty()) return
        val sid = activeSessionId
        val key = sessionSharedKey ?: return

        if (cur.revealRequestedByPeer) {
            // Peer already requested -> both now agree! Reveal & add as Friends.
            _uiState.value = cur.copy(revealRequestedByMe = true)
            scope.launch(Dispatchers.IO) {
                sendRevealAcceptAndIdentity(sid, key)
            }
            return
        }

        if (cur.revealRequestedByMe) return
        _uiState.value = cur.copy(revealRequestedByMe = true)
        appendMessage(
            StrangerMessage(
                text = "You asked to reveal identities & add as Friend. Waiting for Stranger to agree…",
                isMine = false,
                isSystem = true
            )
        )
        scope.launch(Dispatchers.IO) {
            val payload = JSONObject().apply { put("op", "REVEAL_REQUEST") }.toString()
            publishEncryptedSessionOp(sid, key, payload)
        }
    }

    fun declineReveal() {
        val cur = _uiState.value
        if (cur.state != MatchState.CONNECTED) return
        _uiState.value = cur.copy(revealRequestedByPeer = false)
        appendMessage(
            StrangerMessage(
                text = "You declined identity reveal. Chat stays 100% anonymous.",
                isMine = false,
                isSystem = true
            )
        )
        val sid = activeSessionId
        val key = sessionSharedKey ?: return
        scope.launch(Dispatchers.IO) {
            val payload = JSONObject().apply { put("op", "REVEAL_DECLINE") }.toString()
            publishEncryptedSessionOp(sid, key, payload)
        }
    }

    private fun sendRevealAcceptAndIdentity(sid: String, key: ByteArray) {
        val payload = JSONObject().apply {
            put("op", "REVEAL_DATA")
            put("deviceId", store.deviceId)
            put("username", store.username)
            put("userId", store.userId)
            put("name", store.displayName)
            put("bio", store.aboutStatus)
            put("publicKey", store.publicKeyBase64)
        }.toString()
        publishEncryptedSessionOp(sid, key, payload)
    }

    @Synchronized
    fun onSessionMessage(sessionId: String, jsonText: String) {
        if (sessionId != activeSessionId) return
        val key = sessionSharedKey ?: return
        val wrapper = runCatching { JSONObject(jsonText) }.getOrNull() ?: return
        val fromAnon = wrapper.optString("from")
        if (fromAnon == myAnonId) return
        val enc = wrapper.optString("enc")
        val plain = runCatching { CryptoManager.decrypt(enc, key) }.getOrNull() ?: return
        val obj = runCatching { JSONObject(plain) }.getOrNull() ?: return

        when (obj.optString("op")) {
            "MSG" -> {
                val id = obj.optString("id").ifBlank { UUID.randomUUID().toString() }
                if (seenSessionMsgIds.putIfAbsent(id, System.currentTimeMillis()) != null) return
                val text = obj.optString("text", "")
                if (text.isNotEmpty()) {
                    _uiState.value = _uiState.value.copy(strangerTyping = false)
                    appendMessage(
                        StrangerMessage(
                            id = id,
                            text = text,
                            isMine = false,
                            timestamp = obj.optLong("ts", System.currentTimeMillis())
                        )
                    )
                }
            }

            "TYPING" -> {
                val typing = obj.optBoolean("typing", false)
                _uiState.value = _uiState.value.copy(strangerTyping = typing)
                typingClearJob?.cancel()
                if (typing) {
                    typingClearJob = scope.launch {
                        delay(3500L)
                        _uiState.value = _uiState.value.copy(strangerTyping = false)
                    }
                }
            }

            "REVEAL_REQUEST" -> {
                val cur = _uiState.value
                if (cur.revealedPeerUsername.isNotEmpty()) return
                if (cur.revealRequestedByMe) {
                    // Mutual consent reached!
                    scope.launch(Dispatchers.IO) {
                        sendRevealAcceptAndIdentity(activeSessionId, key)
                    }
                } else {
                    _uiState.value = cur.copy(revealRequestedByPeer = true)
                    appendMessage(
                        StrangerMessage(
                            text = "Stranger wants to reveal identities & become Friends!",
                            isMine = false,
                            isSystem = true
                        )
                    )
                }
            }

            "REVEAL_DECLINE" -> {
                _uiState.value = _uiState.value.copy(revealRequestedByMe = false, revealRequestedByPeer = false)
                appendMessage(
                    StrangerMessage(
                        text = "Stranger kept their identity private.",
                        isMine = false,
                        isSystem = true
                    )
                )
            }

            "REVEAL_DATA" -> {
                val peerUname = obj.optString("username", "").trim().lowercase().removePrefix("@")
                val peerUid = obj.optString("userId", "")
                val peerDid = obj.optString("deviceId", "")
                val peerName = obj.optString("name", peerUname).ifBlank { "@$peerUname" }
                val peerBio = obj.optString("bio", "")
                val peerPub = obj.optString("publicKey", "")
                if (peerUname.isBlank() && peerDid.isBlank()) return

                val cur = _uiState.value
                val shouldSendBack = cur.revealRequestedByMe && cur.revealedPeerUsername.isEmpty()

                val peer = Peer(
                    id = peerDid.ifBlank { peerUname },
                    name = peerName,
                    username = peerUname,
                    userId = peerUid,
                    bio = peerBio,
                    publicKeyBase64 = peerPub,
                    route = RouteMode.ONLINE,
                    isAccepted = true
                )
                store.upsertPeer(peer)
                store.removeIncomingRequest(peer.canonicalConversationKey())
                store.removeOutgoingRequest(peer.canonicalConversationKey())

                _uiState.value = _uiState.value.copy(
                    revealRequestedByPeer = false,
                    revealRequestedByMe = true,
                    revealedPeerUsername = peerUname,
                    revealedPeerName = peerName,
                    statusHint = "Revealed: $peerName (@$peerUname)"
                )
                appendMessage(
                    StrangerMessage(
                        text = "✨ Mutual Reveal! You and $peerName (@$peerUname) are now Friends in your Chats tab.",
                        isMine = false,
                        isSystem = true
                    )
                )

                if (shouldSendBack) {
                    scope.launch(Dispatchers.IO) {
                        sendRevealAcceptAndIdentity(activeSessionId, key)
                    }
                }
            }

            "LEAVE" -> {
                searchLoopJob?.cancel()
                typingClearJob?.cancel()
                val sid = activeSessionId
                if (sid.isNotBlank()) onlineTransport.unsubscribeStrangerSession(sid)
                activeSessionId = ""
                sessionSharedKey = null
                _uiState.value = _uiState.value.copy(
                    state = MatchState.ENDED,
                    strangerTyping = false,
                    statusHint = "Stranger disconnected",
                    revealRequestedByPeer = false
                )
                appendMessage(
                    StrangerMessage(
                        text = "Stranger disconnected. Tap Next ⇄ to match with someone new.",
                        isMine = false,
                        isSystem = true
                    )
                )
            }
        }
    }

    /** Builds a staff-routable report even while keeping reported user identity hidden from the reporter UI. */
    fun buildReportForCurrentStranger(reason: String, attachEvidence: Boolean): ModerationReport? {
        val sealed = currentPeerStaffToken
        val unsealed = if (sealed.isNotBlank()) CryptoManager.unsealModerationToken(sealed) else ""
        val targetObj = if (unsealed.isNotBlank()) runCatching { JSONObject(unsealed) }.getOrNull() else null
        val targetU = targetObj?.optString("u").orEmpty().ifBlank { _uiState.value.revealedPeerUsername }
        val targetUid = targetObj?.optString("uid").orEmpty()
        val targetDid = targetObj?.optString("did").orEmpty()
        val peerAnon = currentPeerAnonId
        if (targetU.isBlank() && targetUid.isBlank() && peerAnon.isBlank()) return null

        val evidence = if (attachEvidence) {
            _uiState.value.messages
                .filterNot { it.isSystem }
                .takeLast(5)
                .map { m -> "${if (m.isMine) "Reporter" else "Reported"}: ${m.text.take(150)}" }
        } else {
            emptyList()
        }

        return ModerationReport(
            reporterUsername = store.username,
            reporterUserId = store.userId,
            reporterDeviceId = store.deviceId,
            reportedUsername = targetU,
            reportedUserId = targetUid,
            reportedDeviceId = targetDid,
            reportedAnonId = peerAnon,
            source = "STRANGER_CHAT",
            reason = reason,
            evidenceLines = evidence
        )
    }

    private fun publishEncryptedSessionOp(sid: String, key: ByteArray, innerJson: String) {
        if (sid.isBlank()) return
        val enc = CryptoManager.encrypt(innerJson, key)
        val wrapper = JSONObject().apply {
            put("from", myAnonId)
            put("enc", enc)
        }.toString()
        onlineTransport.publishStrangerSession(sid, wrapper)
    }

    private fun appendMessage(msg: StrangerMessage) {
        val list = (_uiState.value.messages + msg).takeLast(200)
        _uiState.value = _uiState.value.copy(messages = list)
    }

    private fun teardownSessionOnly(sendLeave: Boolean) {
        searchLoopJob?.cancel()
        searchLoopJob = null
        typingClearJob?.cancel()
        typingClearJob = null
        val sid = activeSessionId
        val key = sessionSharedKey
        if (sendLeave && sid.isNotBlank() && key != null) {
            scope.launch(Dispatchers.IO) {
                val payload = JSONObject().apply { put("op", "LEAVE") }.toString()
                publishEncryptedSessionOp(sid, key, payload)
                onlineTransport.unsubscribeStrangerSession(sid)
            }
        } else if (sid.isNotBlank()) {
            onlineTransport.unsubscribeStrangerSession(sid)
        }
        onlineTransport.unsubscribeStrangerQueue()
        activeSessionId = ""
        sessionSharedKey = null
        currentPeerAnonId = ""
        currentPeerStaffToken = ""
    }
}
