package com.airhybrid.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import com.airhybrid.app.CallActivity
import com.airhybrid.app.MainActivity
import com.airhybrid.app.R
import com.airhybrid.app.core.AppStore
import com.airhybrid.app.core.ChatMessage
import com.airhybrid.app.core.CryptoManager
import com.airhybrid.app.core.DtnRelayBuffer
import com.airhybrid.app.core.FirebaseSyncManager
import com.airhybrid.app.core.FriendRequestEntry
import com.airhybrid.app.core.HybridPacket
import com.airhybrid.app.core.PacketType
import com.airhybrid.app.core.Peer
import com.airhybrid.app.core.RouteMode
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/**
 * Silent FCM Push Wakeup Service.
 *
 * Works with ZERO persistent sticky background notification:
 * - Wakes up on high-priority data pushes even after Android Doze or app swipe-close.
 * - Pulls encrypted Cloud Mailbox envelopes from Firestore, decrypts messages/calls locally,
 *   saves into AppStore, and fires normal message / request / full-screen incoming call alerts.
 */
class AmAirFcmService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        val store = AppStore.getInstance(applicationContext)
        store.fcmToken = token
        if (store.isSignedIn) {
            FirebaseSyncManager.syncProfileToCloud(applicationContext, store)
            FirebaseSyncManager.subscribeUserTopics(applicationContext, store)
        }
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        super.onMessageReceived(remoteMessage)
        val store = AppStore.getInstance(applicationContext)
        if (!store.isSignedIn) return

        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = runCatching {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AMAirSms::FcmWake")?.apply {
                setReferenceCounted(false)
                acquire(15_000L)
            }
        }.getOrNull()

        try {
            val runningSvc = RelayService.activeInstance
            val packetJson = remoteMessage.data["packet"].orEmpty()
            val pushType = remoteMessage.data["type"].orEmpty().uppercase()

            if (pushType == "INCOMING_CALL" || pushType == "CALL_OFFER") {
                val callId = remoteMessage.data["callId"].orEmpty()
                val callerKey = store.resolveConversationKey(
                    remoteMessage.data["callerKey"].orEmpty()
                        .ifBlank { remoteMessage.data["senderId"].orEmpty() }
                )
                val callerName = remoteMessage.data["callerName"].orEmpty().ifBlank { callerKey }
                val isVideo = remoteMessage.data["video"].equals("true", ignoreCase = true)
                var offerSdp = remoteMessage.data["offerSdp"].orEmpty()
                if (offerSdp.isBlank() && callId.isNotBlank()) {
                    val snap = runBlocking {
                        runCatching { FirebaseSyncManager.fetchFirestoreCallDoc(applicationContext, callId) }.getOrNull()
                    }
                    if (snap != null) {
                        if (snap.status.equals("ended", true) ||
                            snap.status.equals("declined", true) ||
                            snap.status.equals("rejected", true)
                        ) {
                            return
                        }
                        offerSdp = snap.offerSdp
                    }
                }
                if (callerKey.isNotBlank() && !store.isBlocked(callerKey)) {
                    if (runningSvc != null) {
                        runningSvc.handleIncomingCloudCallNotification(
                            callId = callId,
                            callerKey = callerKey,
                            callerName = callerName,
                            isVideo = isVideo,
                            offerSdp = offerSdp
                        )
                    } else {
                        ensureWakeupNotificationChannels()
                        if (callId.isNotBlank()) {
                            FirebaseSyncManager.publishFirestoreCallStatus(applicationContext, callId, "ringing")
                        }
                        val known = store.getPeerByAnyId(callerKey)
                        val displayTitle = known?.displayTitle() ?: callerName
                        val wireId = known?.id ?: callerKey
                        notifyIncomingCall(
                            wirePeerId = wireId,
                            convKey = callerKey,
                            peerName = displayTitle,
                            isVideo = isVideo,
                            callId = callId,
                            avatarPath = known?.avatarPath.orEmpty(),
                            offerSdp = offerSdp
                        )
                        // Start RelayService foreground ringing + live Firestore/MQTT call signaling immediately
                        runCatching {
                            ContextCompat.startForegroundService(
                                applicationContext,
                                Intent(applicationContext, RelayService::class.java).apply {
                                    action = RelayService.ACTION_INCOMING_CALL_WAKEUP
                                    putExtra(CallActivity.EXTRA_PEER_ID, wireId)
                                    putExtra(CallActivity.EXTRA_CONV_KEY, callerKey)
                                    putExtra(CallActivity.EXTRA_CALL_ID, callId)
                                    putExtra(CallActivity.EXTRA_PEER_NAME, displayTitle)
                                    putExtra(CallActivity.EXTRA_IS_VIDEO, isVideo)
                                    if (offerSdp.isNotBlank()) putExtra(CallActivity.EXTRA_OFFER_SDP, offerSdp)
                                }
                            )
                        }
                    }
                }
            }

            if (runningSvc != null) {
                if (packetJson.isNotBlank()) {
                    HybridPacket.fromJson(packetJson)?.let { pkt ->
                        runningSvc.onCloudMailboxPacket(pkt)
                    }
                }
                runningSvc.onlineTransport.triggerReconnect()
                runBlocking {
                    runCatching {
                        FirebaseSyncManager.pullCloudMailboxNow(applicationContext, store) { pkt, isDirect ->
                            runningSvc.onCloudMailboxPacket(pkt, isDirect)
                        }
                    }
                }
                return
            }

            // App process was asleep with sticky notification OFF: process packet + Firestore mailbox directly
            val dtn = DtnRelayBuffer(applicationContext)
            if (packetJson.isNotBlank()) {
                HybridPacket.fromJson(packetJson)?.let { pkt ->
                    processWakeupPacketOfflineService(store, dtn, pkt)
                }
            }
            runBlocking {
                runCatching {
                    FirebaseSyncManager.pullCloudMailboxNow(applicationContext, store) { pkt, _ ->
                        processWakeupPacketOfflineService(store, dtn, pkt)
                    }
                }
            }

            // If user opted in to sticky background service, wake RelayService
            if (store.stickyBackgroundEnabled) {
                RelayService.start(applicationContext)
            }
        } finally {
            runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
        }
    }

    private fun processWakeupPacketOfflineService(
        store: AppStore,
        dtn: DtnRelayBuffer,
        packet: HybridPacket
    ) {
        if (packet.senderId == store.deviceId) return
        if (dtn.hasSeen(packet.messageId)) return
        dtn.markSeen(packet.messageId)
        if (store.isBlocked(packet.senderId)) return

        val myU = store.username.trim().lowercase().removePrefix("@").replace(Regex("[^a-z0-9._]"), "")
        val myUid = store.userId.trim().lowercase()
        val candidateKeys = buildList {
            if (packet.usesEcdh) add(store.deriveSessionKey(packet.senderId, packet.senderPublicKey))
            add(CryptoManager.deriveBootstrapKey(packet.senderId, packet.receiverId))
            add(CryptoManager.deriveBootstrapKey(store.deviceId, packet.senderId))
            if (myU.isNotEmpty()) add(CryptoManager.deriveBootstrapKey(packet.senderId, myU))
            if (myUid.isNotEmpty()) add(CryptoManager.deriveBootstrapKey(packet.senderId, myUid))
            if (!packet.usesEcdh) add(store.deriveSessionKey(packet.senderId, packet.senderPublicKey))
        }

        var decryptedBytes: ByteArray? = null
        for (key in candidateKeys) {
            decryptedBytes = runCatching {
                when (packet.type) {
                    PacketType.IMAGE, PacketType.VOICE, PacketType.FILE, PacketType.AVATAR_SYNC ->
                        CryptoManager.decryptBytes(CryptoManager.decodeBase64(packet.encryptedPayload), key)
                    else ->
                        CryptoManager.decrypt(packet.encryptedPayload, key).toByteArray(Charsets.UTF_8)
                }
            }.getOrNull()
            if (decryptedBytes != null) break
        }
        val plainBytes = decryptedBytes ?: return

        val existing = store.getPeerByAnyId(packet.senderId)
            ?: packet.senderUsername.takeIf { it.isNotBlank() }?.let { store.getPeerByAnyId(it) }
            ?: packet.senderUserId.takeIf { it.isNotBlank() }?.let { store.getPeerByAnyId(it) }

        val peer = Peer(
            id = packet.senderId,
            name = packet.senderName.ifBlank { existing?.name ?: packet.senderId.take(8) },
            username = packet.senderUsername.ifBlank { existing?.username.orEmpty() },
            userId = packet.senderUserId.ifBlank { existing?.userId.orEmpty() },
            lastSeen = System.currentTimeMillis(),
            route = RouteMode.ONLINE,
            publicKeyBase64 = packet.senderPublicKey,
            avatarPath = existing?.avatarPath.orEmpty(),
            isAccepted = existing?.isAccepted == true ||
                packet.type == PacketType.FRIEND_ACCEPT
        )
        if (peer.isAccepted) store.upsertPeer(peer) else store.upsertKnownPeerOnly(peer)
        val convKey = store.resolveConversationKey(peer.username.ifBlank { packet.senderId })
        store.registerPeerAliases(peer, convKey)
        val isFriend = peer.isAccepted || convKey == com.airhybrid.app.core.AppStore.SAVED_MESSAGES_KEY

        ensureWakeupNotificationChannels()
        when (packet.type) {
            PacketType.TEXT -> {
                if (!isFriend && !allowsMessageRequest(store, convKey)) return
                val text = String(plainBytes, Charsets.UTF_8)
                store.appendMessage(
                    ChatMessage(
                        id = packet.messageId,
                        peerId = convKey,
                        senderId = packet.senderId,
                        isOutgoing = false,
                        type = PacketType.TEXT,
                        text = text,
                        timestamp = packet.timestamp,
                        routeMode = RouteMode.ONLINE,
                        delivered = true
                    )
                )
                if (isFriend) {
                    store.incrementUnread(convKey)
                    notifyMessage(convKey, peer.displayTitle(), text)
                } else {
                    store.upsertMessageRequest(
                        com.airhybrid.app.core.MessageRequestEntry(
                            id = convKey,
                            peerId = packet.senderId,
                            userId = peer.userId,
                            name = peer.displayTitle(),
                            username = peer.username,
                            preview = text.take(100),
                            avatarPath = peer.avatarPath,
                            timestamp = packet.timestamp
                        )
                    )
                    notifyRequest("msgreq_$convKey", "Message Request from ${peer.displayTitle()}", text.take(80))
                }
            }
            PacketType.IMAGE -> {
                if (!isFriend && !allowsMessageRequest(store, convKey)) return
                val file = store.saveOwnMediaFile(
                    packet.fileName.ifBlank { "img_${packet.messageId.take(8)}.jpg" },
                    plainBytes
                )
                store.appendMessage(
                    ChatMessage(
                        id = packet.messageId,
                        peerId = convKey,
                        senderId = packet.senderId,
                        isOutgoing = false,
                        type = PacketType.IMAGE,
                        text = "[Photo]",
                        attachmentPath = file.absolutePath,
                        attachmentName = packet.fileName,
                        mimeType = packet.mimeType,
                        timestamp = packet.timestamp,
                        routeMode = RouteMode.ONLINE,
                        delivered = true
                    )
                )
                if (isFriend) {
                    store.incrementUnread(convKey)
                    notifyMessage(convKey, peer.displayTitle(), "Sent a photo")
                } else {
                    store.upsertMessageRequest(
                        com.airhybrid.app.core.MessageRequestEntry(
                            id = convKey,
                            peerId = packet.senderId,
                            userId = peer.userId,
                            name = peer.displayTitle(),
                            username = peer.username,
                            preview = "Sent a photo",
                            avatarPath = peer.avatarPath,
                            timestamp = packet.timestamp
                        )
                    )
                    notifyRequest("msgreq_$convKey", "Message Request from ${peer.displayTitle()}", "Sent a photo")
                }
            }
            PacketType.VOICE -> {
                if (!isFriend && !allowsMessageRequest(store, convKey)) return
                val file = store.saveOwnMediaFile(
                    packet.fileName.ifBlank { "voice_${packet.messageId.take(8)}.m4a" },
                    plainBytes
                )
                store.appendMessage(
                    ChatMessage(
                        id = packet.messageId,
                        peerId = convKey,
                        senderId = packet.senderId,
                        isOutgoing = false,
                        type = PacketType.VOICE,
                        text = "[Voice message]",
                        attachmentPath = file.absolutePath,
                        attachmentName = packet.fileName,
                        mimeType = packet.mimeType,
                        timestamp = packet.timestamp,
                        routeMode = RouteMode.ONLINE,
                        delivered = true
                    )
                )
                if (isFriend) {
                    store.incrementUnread(convKey)
                    notifyMessage(convKey, peer.displayTitle(), "Sent a voice message")
                } else {
                    store.upsertMessageRequest(
                        com.airhybrid.app.core.MessageRequestEntry(
                            id = convKey,
                            peerId = packet.senderId,
                            userId = peer.userId,
                            name = peer.displayTitle(),
                            username = peer.username,
                            preview = "Sent a voice message",
                            avatarPath = peer.avatarPath,
                            timestamp = packet.timestamp
                        )
                    )
                    notifyRequest("msgreq_$convKey", "Message Request from ${peer.displayTitle()}", "Sent a voice message")
                }
            }
            PacketType.FRIEND_REQUEST, PacketType.FOLLOW_EVENT -> {
                val obj = runCatching { JSONObject(String(plainBytes, Charsets.UTF_8)) }.getOrNull()
                val action = obj?.optString("action").orEmpty()
                val senderName = obj?.optString("name").orEmpty().ifBlank { peer.displayTitle() }
                val senderUser = obj?.optString("username").orEmpty().ifBlank { peer.username }
                val senderUid = obj?.optString("userId").orEmpty().ifBlank { peer.userId }
                val entry = FriendRequestEntry(
                    id = convKey,
                    peerId = packet.senderId,
                    userId = senderUid,
                    name = senderName,
                    username = senderUser,
                    avatarPath = existing?.avatarPath.orEmpty(),
                    timestamp = packet.timestamp,
                    isIncoming = true,
                    route = RouteMode.ONLINE
                )
                if (action == "FOLLOW") {
                    store.upsertFollower(entry)
                    notifyRequest("follow_$convKey", "New Follower", "$senderName (@${senderUser.ifBlank { convKey }}) started following you")
                } else {
                    val existingPeer = store.getPeerByAnyId(convKey)
                    if (existingPeer?.isAccepted != true && allowsMessageRequest(store, convKey)) {
                        store.upsertIncomingRequest(entry)
                        notifyRequest(convKey, "New Friend Request", "$senderName (@${senderUser.ifBlank { convKey }}) sent you a friend request")
                    }
                }
            }
            PacketType.CALL_SIGNAL -> {
                val obj = runCatching { JSONObject(String(plainBytes, Charsets.UTF_8)) }.getOrNull() ?: return
                val action = obj.optString("action")
                val callId = obj.optString("callId")
                when (action) {
                    "invite", "CALL_INVITE", "CALL_OFFER" -> {
                        if (store.isBlocked(convKey) || store.isAccountRestricted()) return
                        val isVideo = obj.optBoolean("video", false)
                        var offerSdp = obj.optString("sdp")
                        if (offerSdp.isBlank() && callId.isNotBlank()) {
                            offerSdp = runBlocking {
                                runCatching {
                                    FirebaseSyncManager.fetchFirestoreCallDoc(applicationContext, callId)?.offerSdp.orEmpty()
                                }.getOrNull().orEmpty()
                            }
                        }
                        notifyIncomingCall(
                            wirePeerId = packet.senderId,
                            convKey = convKey,
                            peerName = peer.displayTitle(),
                            isVideo = isVideo,
                            callId = callId,
                            avatarPath = peer.avatarPath,
                            offerSdp = offerSdp
                        )
                    }
                    "hangup", "reject", "CALL_END", "CALL_REJECT" -> {
                        (getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.cancel(2001)
                    }
                }
            }
            else -> Unit
        }
    }

    private fun ensureWakeupNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel("airhybrid_messages") == null) {
            nm.createNotificationChannel(
                NotificationChannel("airhybrid_messages", "Messages", NotificationManager.IMPORTANCE_HIGH)
            )
        }
        if (nm.getNotificationChannel("airhybrid_requests") == null) {
            nm.createNotificationChannel(
                NotificationChannel("airhybrid_requests", "Friend Requests", NotificationManager.IMPORTANCE_HIGH)
            )
        }
        if (nm.getNotificationChannel("airhybrid_calls_v2") == null) {
            val callSound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            nm.createNotificationChannel(
                NotificationChannel("airhybrid_calls_v2", "Incoming Calls", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Full-screen ringing alerts for incoming audio and video calls"
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 700, 500, 700)
                    setSound(
                        callSound,
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                }
            )
        }
    }

    private fun notifyMessage(convKey: String, senderName: String, preview: String) {
        val openIntent = PendingIntent.getActivity(
            this,
            convKey.hashCode(),
            Intent(this, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_OPEN_PEER_ID, convKey)
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(this, "airhybrid_messages")
            .setSmallIcon(R.drawable.ic_bubble)
            .setContentTitle(senderName)
            .setContentText(preview.take(80))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openIntent)
            .build()
        (getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.notify(convKey.hashCode(), n)
    }

    private fun notifyRequest(convKey: String, title: String, body: String) {
        val pi = PendingIntent.getActivity(
            this,
            3000 + (convKey.hashCode() and 0x0FFF),
            Intent(this, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_OPEN_TAB, "requests")
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(this, "airhybrid_requests")
            .setSmallIcon(R.drawable.ic_person_add)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pi)
            .build()
        (getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
            ?.notify(3000 + (convKey.hashCode() and 0x0FFF), n)
    }

    private fun notifyIncomingCall(
        wirePeerId: String,
        convKey: String,
        peerName: String,
        isVideo: Boolean,
        callId: String,
        avatarPath: String,
        offerSdp: String = ""
    ) {
        val displayCaller = peerName.ifBlank { convKey.ifBlank { "AM Air sms Call" } }
        val callIntent = Intent(this, CallActivity::class.java).apply {
            putExtra(CallActivity.EXTRA_PEER_ID, wirePeerId)
            putExtra(CallActivity.EXTRA_CONV_KEY, convKey)
            putExtra(CallActivity.EXTRA_CALL_ID, callId)
            putExtra(CallActivity.EXTRA_PEER_NAME, displayCaller)
            putExtra(CallActivity.EXTRA_PEER_AVATAR_PATH, avatarPath)
            putExtra(CallActivity.EXTRA_IS_VIDEO, isVideo)
            putExtra(CallActivity.EXTRA_IS_INCOMING, true)
            putExtra(CallActivity.EXTRA_AUTO_ANSWER, false)
            putExtra(CallActivity.EXTRA_FROM_NOTIFICATION, true)
            if (offerSdp.isNotBlank()) putExtra(CallActivity.EXTRA_OFFER_SDP, offerSdp)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val fullScreenPi = PendingIntent.getActivity(
            this,
            2001,
            callIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val acceptPi = PendingIntent.getService(
            this,
            2002,
            Intent(this, RelayService::class.java).apply {
                action = RelayService.ACTION_ACCEPT_CALL
                putExtra(CallActivity.EXTRA_PEER_ID, wirePeerId)
                putExtra(CallActivity.EXTRA_CONV_KEY, convKey)
                putExtra(CallActivity.EXTRA_CALL_ID, callId)
                putExtra(CallActivity.EXTRA_PEER_NAME, displayCaller)
                putExtra(CallActivity.EXTRA_PEER_AVATAR_PATH, avatarPath)
                putExtra(CallActivity.EXTRA_IS_VIDEO, isVideo)
                if (offerSdp.isNotBlank()) putExtra(CallActivity.EXTRA_OFFER_SDP, offerSdp)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val declinePi = PendingIntent.getService(
            this,
            2003,
            Intent(this, RelayService::class.java).apply {
                action = RelayService.ACTION_DECLINE_CALL
                putExtra(CallActivity.EXTRA_PEER_ID, wirePeerId)
                putExtra(CallActivity.EXTRA_CONV_KEY, convKey)
                putExtra(CallActivity.EXTRA_CALL_ID, callId)
                putExtra(CallActivity.EXTRA_IS_VIDEO, isVideo)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            @Suppress("DEPRECATION")
            val screenWake = pm?.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "AMAirSms::FcmCallScreenWake"
            )
            screenWake?.setReferenceCounted(false)
            screenWake?.acquire(8_000L)
        }
        val label = if (isVideo) "Incoming video call" else "Incoming voice call"
        val builder = NotificationCompat.Builder(this, "airhybrid_calls_v2")
            .setSmallIcon(R.drawable.ic_call)
            .setContentTitle(displayCaller)
            .setContentText(label)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(true)
            .setTimeoutAfter(60_000L)
            .setContentIntent(fullScreenPi)
            .setFullScreenIntent(fullScreenPi, true)

        val callerPerson = Person.Builder()
            .setName(displayCaller)
            .setImportant(true)
            .build()
        val callStyleApplied = runCatching {
            builder.setStyle(
                NotificationCompat.CallStyle.forIncomingCall(callerPerson, declinePi, acceptPi)
            )
            true
        }.getOrDefault(false)
        if (!callStyleApplied) {
            builder
                .addAction(R.drawable.ic_call_end, "Decline", declinePi)
                .addAction(R.drawable.ic_call, "Answer", acceptPi)
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        runCatching { nm?.notify(2001, builder.build()) }
        val canFullScreen = Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
            (nm?.canUseFullScreenIntent() ?: true)
        if (canFullScreen) {
            runCatching { startActivity(callIntent) }
        }
    }

    private fun allowsMessageRequest(store: AppStore, convKey: String): Boolean =
        when (store.requestPrivacy) {
            com.airhybrid.app.core.RequestPrivacy.EVERYONE -> true
            com.airhybrid.app.core.RequestPrivacy.FOLLOWERS_ONLY -> store.isFollowerOrFollowing(convKey)
            com.airhybrid.app.core.RequestPrivacy.NO_ONE -> false
        }
}
