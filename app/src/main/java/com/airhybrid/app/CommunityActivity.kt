package com.airhybrid.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.util.Base64
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.airhybrid.app.core.AppStore
import com.airhybrid.app.core.ChannelCategory
import com.airhybrid.app.core.ChannelKind
import com.airhybrid.app.core.ChannelPost
import com.airhybrid.app.core.CommunityChannel
import com.airhybrid.app.core.CommunityHubItem
import com.airhybrid.app.core.CommunityHubRepository
import com.airhybrid.app.core.CommunityHubType
import com.airhybrid.app.core.CommunityVoiceEngine
import com.airhybrid.app.core.DisplayNameUtils
import com.airhybrid.app.core.MediaSaveHelper
import com.airhybrid.app.core.StaffRole
import com.airhybrid.app.core.VoiceDictationHelper
import com.airhybrid.app.core.VoiceRoomParticipant
import com.airhybrid.app.media.MediaEngine
import com.airhybrid.app.ui.InviteFriendSheetHelper
import com.airhybrid.app.ui.VerifiedBadgeHelper
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Unified Community Hub Room (Discord Server + Telegram Broadcast Channel + WhatsApp/Messenger Group).
 *
 * - Persistent real-time Firestore messages (`communities/{cid}/channels/{chid}/messages`).
 * - Expandable Discord channel categories (Announcements, Text Channels, Voice Rooms).
 * - Low-latency WebRTC + Cloudflare TURN Voice Room with Force-Mute Mic moderation.
 * - Creator/Owner + promoted Admin/Moderator RBAC controls (Global OWNER @alaminislam3829 | 0000000001 retains master oversight).
 * - Zero Gmail/phone exposure: strictly Display Name + @username + Blue Verified Checkmark (✓).
 */
class CommunityActivity : AppCompatActivity() {

    private lateinit var store: AppStore
    private lateinit var mediaEngine: MediaEngine
    private lateinit var voiceEngine: CommunityVoiceEngine

    private var communityId: String = CommunityHubItem.GLOBAL_SERVER_ID
    private var requestedChannelId: String = ""
    private var autoJoinVoice: Boolean = false
    private var currentHub: CommunityHubItem? = null
    private var channels: List<CommunityChannel> = emptyList()
    private var activeChannel: CommunityChannel? = null
    private var categoryExpandedState = mutableMapOf(
        ChannelCategory.WELCOME to true,
        ChannelCategory.ENTRANCE to true,
        ChannelCategory.CHAT to true,
        ChannelCategory.VOICE to true
    )

    private var replyTarget: ChannelPost? = null
    private var lastSentAtMs = 0L
    private var isRecordingVoice = false
    private var pendingVoiceChannelId: String? = null

    private lateinit var tvCommHeaderIcon: TextView
    private lateinit var tvCommTitle: TextView
    private lateinit var tvCommSubtitle: TextView
    private lateinit var btnCommChannelDrawer: TextView
    private lateinit var containerChannelStrip: LinearLayout
    private lateinit var panelCategoryDrawer: View
    private lateinit var containerCategoryDrawer: LinearLayout

    private lateinit var layoutPinnedBanner: View
    private lateinit var tvPinnedText: TextView
    private lateinit var btnUnpin: View

    private lateinit var layoutVoiceStage: View
    private lateinit var tvVoiceStageTitle: TextView
    private lateinit var tvVoiceStageStatus: TextView
    private lateinit var containerVoiceParticipants: LinearLayout
    private lateinit var btnVoiceJoinLeave: TextView
    private lateinit var btnVoiceMute: TextView
    private lateinit var btnVoiceSpeaker: TextView

    private lateinit var scrollMsgs: ScrollView
    private lateinit var containerMsgs: LinearLayout
    private lateinit var layoutReplyBar: View
    private lateinit var tvReplyPreview: TextView
    private lateinit var tvReadOnlyBanner: TextView
    private lateinit var layoutComposer: View
    private lateinit var etInput: EditText
    private lateinit var btnVoiceNote: View
    private lateinit var btnDictate: View
    private lateinit var btnSend: TextView
    private lateinit var dictationHelper: VoiceDictationHelper

    private val timeFmt = SimpleDateFormat("h:mm a", Locale.getDefault())

    private val dictatePermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            dictationHelper.start()
        } else {
            Toast.makeText(this, "Microphone permission is required for Voice-to-Text", Toast.LENGTH_SHORT).show()
        }
    }

    private val audioPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val voiceChId = pendingVoiceChannelId
        pendingVoiceChannelId = null
        if (granted && voiceChId != null) {
            voiceEngine.joinRoom(communityId, voiceChId)
        } else if (!granted) {
            Toast.makeText(this, "Microphone permission is needed for audio", Toast.LENGTH_SHORT).show()
        }
    }

    private val pickPhotoLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) sendImageFromUri(uri)
    }

    private val pickAudioLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) sendVoiceFromUri(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_community)
        store = AppStore.getInstance(this)
        mediaEngine = MediaEngine(this)
        voiceEngine = CommunityVoiceEngine.getInstance(this)

        communityId = intent.getStringExtra(EXTRA_COMMUNITY_ID)
            ?.takeIf { it.isNotBlank() }
            ?: CommunityHubItem.GLOBAL_SERVER_ID
        requestedChannelId = intent.getStringExtra(EXTRA_CHANNEL_ID).orEmpty()
        autoJoinVoice = intent.getBooleanExtra(EXTRA_AUTO_JOIN_VOICE, false)

        bindViews()
        setupListeners()
        observeHubStreams()

        CommunityHubRepository.startHubListSync(this, store)
        CommunityHubRepository.listenCommunityChannels(this, communityId)
    }

    override fun onDestroy() {
        dictationHelper.destroy()
        mediaEngine.release()
        CommunityHubRepository.stopRoomListeners()
        super.onDestroy()
    }

    private fun bindViews() {
        tvCommHeaderIcon = findViewById(R.id.tvCommHeaderIcon)
        tvCommTitle = findViewById(R.id.tvCommTitle)
        tvCommSubtitle = findViewById(R.id.tvCommSubtitle)
        btnCommChannelDrawer = findViewById(R.id.btnCommChannelDrawer)
        containerChannelStrip = findViewById(R.id.containerCommChannelStrip)
        panelCategoryDrawer = findViewById(R.id.panelCommCategoryDrawer)
        containerCategoryDrawer = findViewById(R.id.containerCommCategoryDrawer)

        layoutPinnedBanner = findViewById(R.id.layoutCommPinnedBanner)
        tvPinnedText = findViewById(R.id.tvCommPinnedText)
        btnUnpin = findViewById(R.id.btnCommUnpin)

        layoutVoiceStage = findViewById(R.id.layoutCommVoiceStage)
        tvVoiceStageTitle = findViewById(R.id.tvVoiceStageTitle)
        tvVoiceStageStatus = findViewById(R.id.tvVoiceStageStatus)
        containerVoiceParticipants = findViewById(R.id.containerVoiceParticipants)
        btnVoiceJoinLeave = findViewById(R.id.btnVoiceJoinLeave)
        btnVoiceMute = findViewById(R.id.btnVoiceMute)
        btnVoiceSpeaker = findViewById(R.id.btnVoiceSpeaker)

        scrollMsgs = findViewById(R.id.scrollCommMsgs)
        containerMsgs = findViewById(R.id.containerCommMsgs)
        layoutReplyBar = findViewById(R.id.layoutCommReplyBar)
        tvReplyPreview = findViewById(R.id.tvCommReplyPreview)
        tvReadOnlyBanner = findViewById(R.id.tvCommReadOnlyBanner)
        layoutComposer = findViewById(R.id.layoutCommComposer)
        etInput = findViewById(R.id.etCommInput)
        btnVoiceNote = findViewById(R.id.btnCommVoice)
        btnDictate = findViewById(R.id.btnCommDictate)
        btnSend = findViewById(R.id.btnCommSend)
        dictationHelper = VoiceDictationHelper(
            context = this,
            targetEditText = etInput,
            statusBar = findViewById(R.id.layoutCommDictationBar),
            statusDot = findViewById(R.id.viewCommDictateDot),
            statusText = findViewById(R.id.tvCommDictateStatus),
            langButton = findViewById(R.id.btnCommDictateLang),
            stopButton = findViewById(R.id.btnCommDictateStop),
            onNeedAudioPermission = { dictatePermLauncher.launch(Manifest.permission.RECORD_AUDIO) }
        )
    }

    private fun setupListeners() {
        findViewById<View>(R.id.btnCommBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnCommMenu).setOnClickListener { showRoomOverflowMenu(it) }
        findViewById<View>(R.id.layoutCommHeaderTitle).setOnClickListener { showSettingsAndModerationSheet() }
        btnCommChannelDrawer.setOnClickListener {
            val open = panelCategoryDrawer.visibility == View.VISIBLE
            panelCategoryDrawer.visibility = if (open) View.GONE else View.VISIBLE
        }
        findViewById<View>(R.id.btnCommVoiceRoom).setOnClickListener {
            val voiceCh = channels.firstOrNull { it.kind == ChannelKind.VOICE }
            if (voiceCh != null) {
                VoiceRoomActivity.start(this, communityId, voiceCh.id, voiceCh.name)
            } else if (myHubRole().rank >= StaffRole.ADMIN.rank) {
                showCreateChannelDialog(ChannelKind.VOICE)
            } else {
                Toast.makeText(this, "No Voice Room in this hub yet", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<View>(R.id.btnCommCancelReply).setOnClickListener { clearReply() }
        findViewById<View>(R.id.btnCommPhoto).setOnClickListener {
            if (canPostInCurrentChannel()) pickPhotoLauncher.launch("image/*")
        }
        btnVoiceNote.setOnClickListener {
            dictationHelper.stop()
            handleVoiceNoteTap()
        }
        btnDictate.setOnClickListener {
            if (isRecordingVoice) {
                Toast.makeText(this, "Finish or stop voice note first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (canPostInCurrentChannel()) {
                dictationHelper.toggle()
            }
        }
        btnSend.setOnClickListener {
            dictationHelper.stop()
            sendTextMessage()
        }

        btnVoiceJoinLeave.setOnClickListener {
            val joined = voiceEngine.joinedRoom.value
            val voiceCh = activeChannel?.takeIf { it.kind == ChannelKind.VOICE }
                ?: channels.firstOrNull { it.kind == ChannelKind.VOICE }
            if (voiceCh == null) return@setOnClickListener
            if (joined != null && joined.second == voiceCh.id) {
                voiceEngine.leaveRoom()
            } else {
                requestMicAndJoinVoice(voiceCh)
            }
        }
        btnVoiceMute.setOnClickListener {
            if (voiceEngine.isForceMuted.value) {
                Toast.makeText(this, "Your mic is force-muted by Admin/Mod", Toast.LENGTH_SHORT).show()
            } else {
                voiceEngine.toggleMute()
            }
        }
        btnVoiceSpeaker.setOnClickListener { voiceEngine.toggleSpeaker() }
    }

    private fun observeHubStreams() {
        lifecycleScope.launch {
            CommunityHubRepository.communitiesFlow.collect { list ->
                val hub = list.firstOrNull { it.id == communityId }
                    ?: currentHub
                    ?: list.firstOrNull()
                if (hub != null) {
                    val firstBind = currentHub == null
                    currentHub = hub
                    if (firstBind) {
                        lifecycleScope.launch {
                            CommunityHubRepository.ensureMemberJoined(this@CommunityActivity, store, hub)
                        }
                    }
                    renderHubHeader(hub)
                    updateComposerPermissions()
                }
            }
        }

        lifecycleScope.launch {
            CommunityHubRepository.channelsFlow.collect { chList ->
                channels = chList
                if (chList.isNotEmpty()) {
                    val targetId = if (activeChannel == null && requestedChannelId.isNotBlank()) {
                        requestedChannelId
                    } else {
                        activeChannel?.id
                    }
                    val matched = chList.firstOrNull { it.id == targetId }
                        ?: chList.firstOrNull { it.kind == ChannelKind.TEXT }
                        ?: chList.first()
                    if (activeChannel?.id != matched.id) {
                        val shouldLaunchVoice = matched.kind == ChannelKind.VOICE &&
                            (autoJoinVoice || requestedChannelId == matched.id)
                        autoJoinVoice = false
                        selectChannel(matched, joinVoiceIfRoom = shouldLaunchVoice)
                    } else {
                        activeChannel = matched
                        updateComposerPermissions()
                    }
                }
                renderChannelControls()
            }
        }

        lifecycleScope.launch {
            CommunityHubRepository.messagesFlow.collect { posts ->
                renderPinnedBanner(posts)
                renderMessages(posts)
            }
        }

        lifecycleScope.launch {
            voiceEngine.participants.collect { renderVoiceParticipants(it) }
        }
        lifecycleScope.launch {
            voiceEngine.joinedRoom.collect { updateVoiceStageButtons() }
        }
        lifecycleScope.launch {
            voiceEngine.isMuted.collect { updateVoiceStageButtons() }
        }
        lifecycleScope.launch {
            voiceEngine.isForceMuted.collect { updateVoiceStageButtons() }
        }
        lifecycleScope.launch {
            voiceEngine.isSpeakerOn.collect { updateVoiceStageButtons() }
        }
        lifecycleScope.launch {
            voiceEngine.statusText.collect { tvVoiceStageStatus.text = it }
        }
    }

    private fun renderHubHeader(hub: CommunityHubItem) {
        tvCommHeaderIcon.text = hub.iconEmoji.ifBlank { "🌐" }
        val verifiedBadge = if (hub.verified) StaffRole.ADMIN else StaffRole.USER
        VerifiedBadgeHelper.bindNameWithBadge(tvCommTitle, hub.name, verifiedBadge)

        val ch = activeChannel
        val countLabel = if (hub.type == CommunityHubType.CHANNEL) {
            "${hub.subscriberCount} subscribers"
        } else {
            "${hub.subscriberCount} members"
        }
        val lockTag = if (hub.isLocked || ch?.locked == true) " • 🔒 Locked" else ""
        tvCommSubtitle.text = "${ch?.displayTitle() ?: hub.type.badgeLabel} • $countLabel$lockTag"
        btnCommChannelDrawer.visibility = if (hub.type == CommunityHubType.SERVER) View.VISIBLE else View.GONE
    }

    private fun renderChannelControls() {
        val hub = currentHub
        val activeId = activeChannel?.id
        containerChannelStrip.removeAllViews()
        channels.forEach { ch ->
            val selected = ch.id == activeId
            val pill = TextView(this).apply {
                text = if (ch.locked) "${ch.displayTitle()} 🔒" else ch.displayTitle()
                setTextColor(Color.parseColor(if (selected) "#0B141A" else "#94A3B8"))
                setBackgroundResource(if (selected) R.drawable.bg_chip_active else R.drawable.bg_chip_inactive)
                setPadding(24, 12, 24, 12)
                textSize = 12f
                setTypeface(null, android.graphics.Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 10 }
                setOnClickListener {
                    if (ch.kind == ChannelKind.VOICE) {
                        VoiceRoomActivity.start(this@CommunityActivity, communityId, ch.id, ch.name)
                    } else {
                        selectChannel(ch)
                    }
                }
            }
            containerChannelStrip.addView(pill)
        }

        if (hub?.type == CommunityHubType.CHANNEL && channels.size <= 1) {
            findViewById<View>(R.id.scrollCommChannelStrip).visibility = View.GONE
        } else {
            findViewById<View>(R.id.scrollCommChannelStrip).visibility = View.VISIBLE
        }

        // Expandable Discord Categories Drawer (built-in + custom categories with full Creator control)
        containerCategoryDrawer.removeAllViews()
        val myRole = myHubRole()
        val customCats = hub?.customCategories.orEmpty()

        fun renderCategoryBlock(
            title: String,
            catEnum: ChannelCategory,
            customTitle: String?,
            listForCat: List<CommunityChannel>,
            defaultKind: ChannelKind
        ) {
            val stateKey = customTitle?.let { ChannelCategory.CHAT } ?: catEnum
            val expanded = categoryExpandedState[stateKey] != false
            val catHeader = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(8, 12, 8, 8)
            }
            val titleTv = TextView(this).apply {
                text = "$title  ${if (expanded) "⌄" else "›"}"
                setTextColor(Color.parseColor("#949BA4"))
                textSize = 11.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    categoryExpandedState[stateKey] = !expanded
                    renderChannelControls()
                }
                setOnLongClickListener {
                    if (myRole.rank >= StaffRole.ADMIN.rank && hub != null) {
                        showCategoryModerationDialog(hub, catEnum, customTitle, title)
                    }
                    true
                }
            }
            catHeader.addView(titleTv)
            if (myRole.rank >= StaffRole.ADMIN.rank) {
                val addBtn = TextView(this).apply {
                    text = "+ Add"
                    setTextColor(Color.parseColor("#23A55A"))
                    textSize = 11f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setPadding(16, 4, 8, 4)
                    setOnClickListener { showCreateChannelDialog(defaultKind, catEnum, customTitle.orEmpty()) }
                }
                catHeader.addView(addBtn)
            }
            containerCategoryDrawer.addView(catHeader)

            if (expanded) {
                listForCat.forEach { ch ->
                    val isSel = ch.id == activeId
                    val row = TextView(this).apply {
                        text = if (ch.locked) "   ${ch.displayTitle()}  🔒" else "   ${ch.displayTitle()}"
                        setTextColor(Color.parseColor(if (isSel) "#FFFFFF" else "#B5BAC1"))
                        setBackgroundResource(if (isSel) R.drawable.bg_input_bar else 0)
                        setPadding(16, 14, 16, 14)
                        textSize = 13.5f
                        setOnClickListener {
                            panelCategoryDrawer.visibility = View.GONE
                            if (ch.kind == ChannelKind.VOICE) {
                                VoiceRoomActivity.start(this@CommunityActivity, communityId, ch.id, ch.name)
                            } else {
                                selectChannel(ch)
                            }
                        }
                        setOnLongClickListener {
                            if (myRole.rank >= StaffRole.ADMIN.rank) {
                                showChannelModerationMenu(ch)
                            }
                            true
                        }
                    }
                    containerCategoryDrawer.addView(row)
                }
            }
        }

        ChannelCategory.entries.forEach { cat ->
            val listForCat = channels.filter { it.categoryTitle.isBlank() && it.category == cat }
            if (listForCat.isEmpty() && myRole.rank < StaffRole.ADMIN.rank) return@forEach
            val defaultKind = when (cat) {
                ChannelCategory.ENTRANCE -> ChannelKind.ANNOUNCEMENT
                ChannelCategory.VOICE -> ChannelKind.VOICE
                else -> ChannelKind.TEXT
            }
            val label = hub?.resolveCategoryLabel(cat) ?: cat.headerTitle
            renderCategoryBlock(label, cat, null, listForCat, defaultKind)
        }
        customCats.forEach { cTitle ->
            val listForCat = channels.filter { it.categoryTitle.equals(cTitle, true) }
            renderCategoryBlock(cTitle, ChannelCategory.CHAT, cTitle, listForCat, ChannelKind.TEXT)
        }
    }

    private fun selectChannel(ch: CommunityChannel, joinVoiceIfRoom: Boolean = ch.kind == ChannelKind.VOICE) {
        if (ch.kind == ChannelKind.VOICE && joinVoiceIfRoom) {
            VoiceRoomActivity.start(this, communityId, ch.id, ch.name)
            return
        }
        dictationHelper.stop()
        activeChannel = ch
        requestedChannelId = ch.id
        renderChannelControls()
        currentHub?.let { renderHubHeader(it) }
        updateComposerPermissions()

        if (ch.kind == ChannelKind.VOICE) {
            layoutVoiceStage.visibility = View.VISIBLE
            tvVoiceStageTitle.text = "🔊 ${ch.name} • Cloudflare TURN"
        } else {
            if (voiceEngine.joinedRoom.value == null) {
                layoutVoiceStage.visibility = View.GONE
            }
        }
        CommunityHubRepository.listenChannelMessages(this, communityId, ch.id)
    }

    private fun myHubRole(): StaffRole {
        val hub = currentHub ?: return store.myStaffRole()
        return hub.roleFor(store.username, store.userId, store)
    }

    private fun canPostInCurrentChannel(): Boolean {
        val hub = currentHub ?: return false
        val ch = activeChannel ?: return false
        if (hub.isBanned(store.username, store.userId, store)) {
            Toast.makeText(this, "You are banned from this community", Toast.LENGTH_SHORT).show()
            return false
        }
        if (hub.isMuted(store.username, store.userId, store)) {
            Toast.makeText(this, "You are muted by Moderator", Toast.LENGTH_SHORT).show()
            return false
        }
        if (!hub.canPost(ch, store.username, store.userId, store)) {
            Toast.makeText(this, "Posting is locked / restricted to Admins in this channel", Toast.LENGTH_SHORT).show()
            return false
        }
        val slow = hub.slowModeSec
        if (slow > 0 && myHubRole().rank < StaffRole.MODERATOR.rank) {
            val elapsed = (System.currentTimeMillis() - lastSentAtMs) / 1000L
            if (elapsed < slow) {
                Toast.makeText(this, "Slow mode: wait ${slow - elapsed}s", Toast.LENGTH_SHORT).show()
                return false
            }
        }
        return true
    }

    private fun updateComposerPermissions() {
        val hub = currentHub ?: return
        val ch = activeChannel ?: return
        val canPost = hub.canPost(ch, store.username, store.userId, store)
        val isBanned = hub.isBanned(store.username, store.userId, store)
        val isMuted = hub.isMuted(store.username, store.userId, store)
        if (canPost && !isBanned && !isMuted) {
            layoutComposer.visibility = View.VISIBLE
            tvReadOnlyBanner.visibility = View.GONE
            etInput.hint = "Message ${ch.displayTitle()}…"
        } else {
            dictationHelper.stop()
            layoutComposer.visibility = View.GONE
            tvReadOnlyBanner.visibility = View.VISIBLE
            tvReadOnlyBanner.text = when {
                isBanned -> "🚫 You are banned from this hub"
                isMuted -> "🔇 You are muted in this hub"
                hub.isLocked || ch.locked -> "🔒 Chat locked by Admin/Moderator"
                hub.type == CommunityHubType.CHANNEL -> "📢 Broadcast Channel • Read & react with emojis"
                else -> "📢 Announcements • Only Owner / Admins / Mods can post"
            }
        }
    }

    private fun sendTextMessage() {
        if (!canPostInCurrentChannel()) return
        val hub = currentHub ?: return
        val ch = activeChannel ?: return
        val raw = etInput.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) return

        val anonOn = store.communityAnonymousMode && myHubRole() == StaffRole.USER
        val reply = replyTarget
        val post = ChannelPost(
            id = UUID.randomUUID().toString(),
            communityId = hub.id,
            channelId = ch.id,
            senderUsername = if (anonOn) store.anonAlias().lowercase() else store.username,
            senderUserId = if (anonOn) "" else store.userId,
            senderName = if (anonOn) "🎭 ${store.anonAlias()}" else store.displayName,
            senderDeviceId = if (anonOn) "" else store.deviceId,
            text = raw,
            replyToId = reply?.id.orEmpty(),
            replyPreview = reply?.let { "@${it.senderUsername}: ${it.text.take(45)}" }.orEmpty(),
            timestampMs = System.currentTimeMillis()
        )
        etInput.setText("")
        clearReply()
        lastSentAtMs = System.currentTimeMillis()
        lifecycleScope.launch {
            val ok = CommunityHubRepository.sendPost(this@CommunityActivity, post)
            if (!ok) {
                Toast.makeText(this@CommunityActivity, "Message saved locally; will sync when connected", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun sendImageFromUri(uri: android.net.Uri) {
        val hub = currentHub ?: return
        val ch = activeChannel ?: return
        lifecycleScope.launch {
            val b64 = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@runCatching null
                    val compressed = MediaSaveHelper.compressImageForOffline(bytes, 640, 58)
                    if (compressed.size > 380 * 1024) return@runCatching null
                    Base64.encodeToString(compressed, Base64.NO_WRAP)
                }.getOrNull()
            }
            if (b64 == null) {
                Toast.makeText(this@CommunityActivity, "Image too large (keep under 350 KB compressed)", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val post = ChannelPost(
                communityId = hub.id,
                channelId = ch.id,
                senderUsername = store.username,
                senderUserId = store.userId,
                senderName = store.displayName,
                senderDeviceId = store.deviceId,
                text = "Photo",
                mediaType = "IMAGE",
                mediaBase64 = b64,
                mediaName = "photo_${System.currentTimeMillis()}.jpg"
            )
            CommunityHubRepository.sendPost(this@CommunityActivity, post)
        }
    }

    private fun handleVoiceNoteTap() {
        if (!canPostInCurrentChannel()) return
        if (isRecordingVoice) {
            isRecordingVoice = false
            etInput.hint = "Message ${activeChannel?.displayTitle().orEmpty()}…"
            val res = mediaEngine.stopVoiceNote()
            if (res == null) {
                Toast.makeText(this, "Hold/record longer for a voice note", Toast.LENGTH_SHORT).show()
                return
            }
            val (file, durMs) = res
            lifecycleScope.launch { sendVoiceFile(file, durMs) }
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        val outFile = store.createVoiceNoteFile()
        if (mediaEngine.startVoiceNote(outFile)) {
            isRecordingVoice = true
            etInput.hint = "🎙 Recording… tap Mic again to send"
            Toast.makeText(this, "Recording voice note — tap Mic again to send", Toast.LENGTH_SHORT).show()
        }
    }

    private fun sendVoiceFromUri(uri: android.net.Uri) {
        lifecycleScope.launch {
            val bytes = withContext(Dispatchers.IO) {
                contentResolver.openInputStream(uri)?.use { it.readBytes() }
            } ?: return@launch
            if (bytes.size > 380 * 1024) {
                Toast.makeText(this@CommunityActivity, "Audio file must be under 380 KB", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val tmp = store.saveOwnMediaFile("voice_${System.currentTimeMillis()}.m4a", bytes)
            sendVoiceFile(tmp, 10_000L)
        }
    }

    private suspend fun sendVoiceFile(file: File, durMs: Long) {
        val hub = currentHub ?: return
        val ch = activeChannel ?: return
        val b64 = withContext(Dispatchers.IO) {
            val bytes = file.readBytes()
            if (bytes.size > 380 * 1024) null else Base64.encodeToString(bytes, Base64.NO_WRAP)
        }
        if (b64 == null) {
            Toast.makeText(this, "Voice note too long for cloud sync (keep under 35s)", Toast.LENGTH_SHORT).show()
            return
        }
        val sec = (durMs / 1000L).coerceAtLeast(1L)
        val post = ChannelPost(
            communityId = hub.id,
            channelId = ch.id,
            senderUsername = store.username,
            senderUserId = store.userId,
            senderName = store.displayName,
            senderDeviceId = store.deviceId,
            text = "🎤 Voice note (${sec}s)",
            mediaType = "VOICE",
            mediaBase64 = b64,
            mediaName = "voice_${sec}s.m4a"
        )
        CommunityHubRepository.sendPost(this, post)
    }

    private fun renderPinnedBanner(posts: List<ChannelPost>) {
        val pinned = posts.lastOrNull { it.pinned && !it.deleted }
        if (pinned == null) {
            layoutPinnedBanner.visibility = View.GONE
            return
        }
        layoutPinnedBanner.visibility = View.VISIBLE
        tvPinnedText.text = "📌 @${pinned.senderUsername}: ${pinned.text.take(80)}"
        val canMod = myHubRole().rank >= StaffRole.MODERATOR.rank
        btnUnpin.visibility = if (canMod) View.VISIBLE else View.GONE
        btnUnpin.setOnClickListener {
            CommunityHubRepository.pinOrUnpinPost(this, pinned, pinned = false)
        }
    }

    private fun renderMessages(posts: List<ChannelPost>) {
        containerMsgs.removeAllViews()
        val hub = currentHub
        if (posts.isEmpty()) {
            val empty = TextView(this).apply {
                text = "Welcome to ${activeChannel?.displayTitle() ?: "this channel"}!\n" +
                    "Instant Firestore messaging — type below or share a voice note/photo."
                setTextColor(Color.parseColor("#8696A0"))
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(24, 96, 24, 24)
            }
            containerMsgs.addView(empty)
            return
        }

        val myU = CommunityHubItem.cleanHandle(store.username)
        posts.forEach { p ->
            val isMine = p.senderUsername.equals(myU, ignoreCase = true) || p.senderDeviceId == store.deviceId
            val senderHubRole = hub?.roleFor(p.senderUsername, p.senderUserId, store) ?: StaffRole.USER
            val visualBadge = if (senderHubRole != StaffRole.USER) {
                senderHubRole
            } else {
                store.badgeRoleFor(p.senderUserId, p.senderUsername, p.senderDeviceId)
            }

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(if (isMine) R.drawable.bg_bubble_out else R.drawable.bg_bubble_in)
                setPadding(26, 16, 26, 16)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 6, 0, 8) }
            }

            // Header: Name + ✓ badge + @username + role + time (ZERO Gmail/phone!)
            val roleLabel = if (senderHubRole != StaffRole.USER) "[${senderHubRole.badge}]" else ""
            val headerTv = TextView(this).apply {
                val baseName = DisplayNameUtils.resolveDisplayTitle("", p.senderName, p.senderUsername)
                VerifiedBadgeHelper.bindNameWithBadge(
                    this,
                    baseName,
                    visualBadge,
                    "@${p.senderUsername} $roleLabel • ${timeFmt.format(Date(p.timestampMs))}".trim()
                )
                setTextColor(
                    when (senderHubRole) {
                        StaffRole.OWNER -> Color.parseColor("#FFD279")
                        StaffRole.ADMIN -> Color.parseColor("#60A5FA")
                        StaffRole.MODERATOR -> Color.parseColor("#4DD0E1")
                        StaffRole.USER -> Color.parseColor("#25D366")
                    }
                )
                textSize = 12f
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            card.addView(headerTv)

            if (p.replyPreview.isNotBlank() && !p.deleted) {
                val rep = TextView(this).apply {
                    text = "↩ ${p.replyPreview}"
                    setTextColor(Color.parseColor("#94A3B8"))
                    setBackgroundColor(Color.parseColor("#101D24"))
                    setPadding(14, 8, 14, 8)
                    textSize = 11.5f
                }
                card.addView(rep)
            }

            if (p.mediaType == "IMAGE" && p.mediaBase64.isNotBlank() && !p.deleted) {
                val bytes = runCatching { Base64.decode(p.mediaBase64, Base64.DEFAULT) }.getOrNull()
                if (bytes != null) {
                    val bmp = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
                    if (bmp != null) {
                        val iv = ImageView(this).apply {
                            setImageBitmap(bmp)
                            adjustViewBounds = true
                            maxHeight = (240 * resources.displayMetrics.density).toInt()
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            setPadding(0, 10, 0, 6)
                            setOnClickListener {
                                val f = store.saveOwnMediaFile(p.mediaName.ifBlank { "${p.id}.jpg" }, bytes)
                                PhotoViewerActivity.start(this@CommunityActivity, f.absolutePath, "Photo by @${p.senderUsername}")
                            }
                        }
                        card.addView(iv)
                    }
                }
            } else if (p.mediaType == "VOICE" && p.mediaBase64.isNotBlank() && !p.deleted) {
                val btnPlay = TextView(this).apply {
                    text = "▶  ${p.text.ifBlank { "Play Voice Note" }}"
                    setTextColor(Color.parseColor("#53BDEB"))
                    setBackgroundResource(R.drawable.bg_date_chip)
                    setPadding(18, 12, 18, 12)
                    textSize = 13f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setOnClickListener {
                        val bytes = runCatching { Base64.decode(p.mediaBase64, Base64.DEFAULT) }.getOrNull() ?: return@setOnClickListener
                        val file = store.saveOwnMediaFile(p.mediaName.ifBlank { "${p.id}.m4a" }, bytes)
                        val playing = mediaEngine.togglePlayVoiceNote(file.absolutePath) {}
                        text = if (playing) "⏸  Playing…" else "▶  ${p.text}"
                    }
                }
                card.addView(btnPlay)
            } else {
                val bodyTv = TextView(this).apply {
                    text = p.text
                    setTextColor(if (p.deleted) Color.parseColor("#8696A0") else Color.WHITE)
                    textSize = 15f
                    setPadding(0, 6, 0, 0)
                }
                card.addView(bodyTv)
            }

            // Emoji Reaction Pills (Instagram / Telegram / Discord style)
            if (!p.deleted) {
                val reactRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, 10, 0, 0)
                }
                p.reactions.forEach { (emoji, voters) ->
                    val reactedByMe = voters.contains(myU)
                    val pill = TextView(this).apply {
                        text = "$emoji ${voters.size}"
                        textSize = 12f
                        setTextColor(Color.parseColor(if (reactedByMe) "#25D366" else "#E2E8F0"))
                        setBackgroundResource(if (reactedByMe) R.drawable.bg_chip_active else R.drawable.bg_chip_inactive)
                        setPadding(14, 4, 14, 4)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { marginEnd = 8 }
                        setOnClickListener {
                            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            CommunityHubRepository.toggleReaction(this@CommunityActivity, p, emoji, store.username)
                        }
                    }
                    reactRow.addView(pill)
                }
                val addReact = TextView(this).apply {
                    text = "＋"
                    textSize = 12f
                    setTextColor(Color.parseColor("#8696A0"))
                    setBackgroundResource(R.drawable.bg_chip_inactive)
                    setPadding(12, 4, 12, 4)
                    setOnClickListener { showQuickReactionPicker(p) }
                }
                reactRow.addView(addReact)
                card.addView(reactRow)
            }

            card.setOnLongClickListener {
                showPostModerationMenu(p, isMine, senderHubRole)
                true
            }
            containerMsgs.addView(card)
        }
        scrollMsgs.post { scrollMsgs.fullScroll(View.FOCUS_DOWN) }
    }

    private fun showQuickReactionPicker(post: ChannelPost) {
        val emojis = arrayOf("❤️", "👍", "🔥", "😂", "😮", "🎉")
        AlertDialog.Builder(this)
            .setTitle("React")
            .setItems(emojis) { _, i ->
                CommunityHubRepository.toggleReaction(this, post, emojis[i], store.username)
            }
            .show()
    }

    private fun showPostModerationMenu(post: ChannelPost, isMine: Boolean, targetRole: StaffRole) {
        val myRole = myHubRole()
        val options = mutableListOf("React ❤️", "React 👍", "React 🔥", "Reply")
        if (myRole.rank >= StaffRole.MODERATOR.rank && !post.deleted) {
            options.add(if (post.pinned) "Unpin Message" else "Pin Important Message")
        }
        if ((myRole.rank >= StaffRole.MODERATOR.rank || isMine) && !post.deleted) {
            options.add("Delete Message")
        }
        if (myRole.rank >= StaffRole.MODERATOR.rank && !isMine && targetRole.rank < myRole.rank &&
            !store.isOwnerAccountPublic(post.senderUserId, post.senderUsername)
        ) {
            options.add("Mute @${post.senderUsername}")
            options.add("Ban @${post.senderUsername}")
        }
        AlertDialog.Builder(this)
            .setItems(options.toTypedArray()) { _, i ->
                val choice = options[i]
                when {
                    choice == "React ❤️" -> CommunityHubRepository.toggleReaction(this, post, "❤️", store.username)
                    choice == "React 👍" -> CommunityHubRepository.toggleReaction(this, post, "👍", store.username)
                    choice == "React 🔥" -> CommunityHubRepository.toggleReaction(this, post, "🔥", store.username)
                    choice == "Reply" -> {
                        replyTarget = post
                        layoutReplyBar.visibility = View.VISIBLE
                        tvReplyPreview.text = "Replying to @${post.senderUsername}: ${post.text.take(50)}"
                    }
                    choice == "Pin Important Message" -> CommunityHubRepository.pinOrUnpinPost(this, post, true)
                    choice == "Unpin Message" -> CommunityHubRepository.pinOrUnpinPost(this, post, false)
                    choice == "Delete Message" -> CommunityHubRepository.deletePost(this, post)
                    choice.startsWith("Mute ") -> {
                        CommunityHubRepository.muteOrUnmuteMember(this, communityId, post.senderUsername, true)
                        Toast.makeText(this, "Muted @${post.senderUsername}", Toast.LENGTH_SHORT).show()
                    }
                    choice.startsWith("Ban ") -> {
                        CommunityHubRepository.banOrUnbanMember(this, communityId, post.senderUsername, true)
                        Toast.makeText(this, "Banned @${post.senderUsername}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    private fun clearReply() {
        replyTarget = null
        layoutReplyBar.visibility = View.GONE
    }

    // ==================== LIVE WEBRTC VOICE STAGE ====================

    private fun requestMicAndJoinVoice(ch: CommunityChannel) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            pendingVoiceChannelId = ch.id
            audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        voiceEngine.joinRoom(communityId, ch.id)
    }

    private fun renderVoiceParticipants(list: List<VoiceRoomParticipant>) {
        containerVoiceParticipants.removeAllViews()
        if (list.isEmpty()) {
            val tv = TextView(this).apply {
                text = "Room empty — tap Join Voice to start speaking"
                setTextColor(Color.parseColor("#8696A0"))
                textSize = 12f
            }
            containerVoiceParticipants.addView(tv)
            return
        }
        val myRole = myHubRole()
        val chId = activeChannel?.id ?: voiceEngine.joinedRoom.value?.second.orEmpty()
        list.forEach { p ->
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setBackgroundResource(R.drawable.bg_input_bar)
                setPadding(20, 12, 20, 12)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 10 }
                setOnClickListener {
                    if (myRole.rank >= StaffRole.MODERATOR.rank &&
                        !p.username.equals(store.username, true) &&
                        !store.isOwnerAccountPublic(p.userId, p.username) &&
                        chId.isNotEmpty()
                    ) {
                        val nextForce = !p.forceMuted
                        CommunityHubRepository.forceMuteVoiceParticipant(this@CommunityActivity, communityId, chId, p.username, nextForce)
                        Toast.makeText(
                            this@CommunityActivity,
                            if (nextForce) "Force-muted @${p.username}" else "Allowed mic for @${p.username}",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
            val iconState = when {
                p.forceMuted -> "🚫"
                p.muted -> "🔇"
                else -> "🎙"
            }
            val nameTv = TextView(this).apply {
                val roleBadge = store.badgeRoleFor(p.userId, p.username, "")
                VerifiedBadgeHelper.bindNameWithBadge(this, "$iconState ${p.displayName}", roleBadge)
                setTextColor(if (p.effectiveMuted()) Color.parseColor("#94A3B8") else Color.parseColor("#25D366"))
                textSize = 12f
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            val handleTv = TextView(this).apply {
                text = if (p.forceMuted) "@${p.username} • Force Muted" else "@${p.username}"
                setTextColor(Color.parseColor("#8696A0"))
                textSize = 10f
            }
            chip.addView(nameTv)
            chip.addView(handleTv)
            containerVoiceParticipants.addView(chip)
        }
    }

    private fun updateVoiceStageButtons() {
        val joined = voiceEngine.joinedRoom.value
        val curCh = activeChannel
        val isHere = joined != null && (curCh == null || joined.second == curCh.id)
        btnVoiceJoinLeave.text = if (isHere) "Leave Voice" else "Join Voice"
        btnVoiceJoinLeave.backgroundTintList = android.content.res.ColorStateList.valueOf(
            Color.parseColor(if (isHere) "#EF4444" else "#25D366")
        )
        btnVoiceJoinLeave.setTextColor(Color.parseColor(if (isHere) "#FFFFFF" else "#0B141A"))

        val muted = voiceEngine.isMuted.value || voiceEngine.isForceMuted.value
        btnVoiceMute.text = when {
            voiceEngine.isForceMuted.value -> "🚫 Force-Muted"
            muted -> "🔇 Unmute"
            else -> "🎙 Mute"
        }
        btnVoiceSpeaker.text = if (voiceEngine.isSpeakerOn.value) "🔈 Speaker ON" else "🎧 Earpiece"
    }

    // ==================== MODERATION & SETTINGS SHEET ====================

    private fun showRoomOverflowMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, "Settings & Manage")
        popup.menu.add(0, 2, 1, "Share Invite & Download Link")
        popup.menu.add(0, 3, 2, "View Members (${currentHub?.members?.size ?: 0})")
        if (myHubRole().rank >= StaffRole.ADMIN.rank && currentHub?.type == CommunityHubType.SERVER) {
            popup.menu.add(0, 4, 3, "+ Create Channel")
            popup.menu.add(0, 5, 4, "+ Create Category")
        }
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> { showSettingsAndModerationSheet(); true }
                2 -> { shareInviteLink(); true }
                3 -> { showMembersDialog(); true }
                4 -> { showCreateChannelDialog(ChannelKind.TEXT); true }
                5 -> { showCreateCategoryDialog(); true }
                else -> false
            }
        }
        popup.show()
    }

    private fun copyInviteCode() {
        val hub = currentHub ?: return
        val deepLink = hub.deepLinkUrl(activeChannel?.id.orEmpty(), activeChannel?.kind == ChannelKind.VOICE)
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("AM Air Invite", "$deepLink\nCode: ${hub.inviteCode}"))
        Toast.makeText(this, "Copied Invite Link & Code: ${hub.inviteCode}", Toast.LENGTH_LONG).show()
    }

    private fun shareInviteLink() {
        val hub = currentHub ?: return
        val ch = activeChannel
        InviteFriendSheetHelper.show(
            activity = this,
            store = store,
            relayService = com.airhybrid.app.service.RelayService.activeInstance,
            hub = hub,
            channelId = ch?.id.orEmpty(),
            channelName = ch?.name.orEmpty(),
            isVoice = ch?.kind == ChannelKind.VOICE
        )
    }

    private fun showMembersDialog() {
        val hub = currentHub ?: return
        val myRole = myHubRole()
        val list = (hub.members + hub.admins + hub.moderators + hub.ownerUsername)
            .map(CommunityHubItem::cleanHandle)
            .filter { it.isNotEmpty() }
            .distinct()
        val labels = list.map { u ->
            val r = hub.roleFor(u, "", store)
            val mutedTag = if (hub.mutedMembers.contains(u)) " [MUTED]" else ""
            "@$u • ${r.badge}$mutedTag"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Members (${list.size})")
            .setItems(labels) { _, idx ->
                val target = list[idx]
                if (myRole.rank >= StaffRole.MODERATOR.rank &&
                    !target.equals(store.username, true) &&
                    !store.isOwnerAccountPublic(target, target)
                ) {
                    showMemberModerationActions(target, hub)
                }
            }
            .setPositiveButton("Invite / Add") { _, _ -> showAddMemberDialog() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showMemberModerationActions(target: String, hub: CommunityHubItem) {
        val myRole = myHubRole()
        val opts = mutableListOf(
            if (hub.mutedMembers.contains(target)) "Unmute Member" else "Mute Member",
            "Kick from Hub",
            "Ban Permanently"
        )
        if (myRole == StaffRole.OWNER || store.isOwner) {
            opts.add("Make Admin")
            opts.add("Make Moderator")
            opts.add("Remove Staff Role")
        }
        AlertDialog.Builder(this)
            .setTitle("Manage @$target")
            .setItems(opts.toTypedArray()) { _, i ->
                when (opts[i]) {
                    "Mute Member" -> CommunityHubRepository.muteOrUnmuteMember(this, hub.id, target, true)
                    "Unmute Member" -> CommunityHubRepository.muteOrUnmuteMember(this, hub.id, target, false)
                    "Kick from Hub" -> CommunityHubRepository.kickMember(this, hub.id, target)
                    "Ban Permanently" -> CommunityHubRepository.banOrUnbanMember(this, hub.id, target, true)
                    "Make Admin" -> CommunityHubRepository.setMemberRole(this, hub.id, target, StaffRole.ADMIN)
                    "Make Moderator" -> CommunityHubRepository.setMemberRole(this, hub.id, target, StaffRole.MODERATOR)
                    "Remove Staff Role" -> CommunityHubRepository.setMemberRole(this, hub.id, target, StaffRole.USER)
                }
                Toast.makeText(this, "Updated @$target", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showAddMemberDialog() {
        val hub = currentHub ?: return
        val input = EditText(this).apply {
            hint = "Enter @username"
            setPadding(44, 24, 44, 12)
        }
        AlertDialog.Builder(this)
            .setTitle("Add / Invite Member")
            .setView(input)
            .setPositiveButton("Add") { _, _ ->
                val raw = input.text?.toString()?.trim().orEmpty()
                if (raw.isNotEmpty()) {
                    CommunityHubRepository.addOrInviteMember(this, hub.id, raw)
                    Toast.makeText(this, "Added @$raw", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showCreateChannelDialog(
        defaultKind: ChannelKind,
        category: ChannelCategory? = null,
        categoryTitle: String = ""
    ) {
        val hub = currentHub ?: return
        val input = EditText(this).apply {
            hint = "Channel name (e.g. memes, Public-Vc)"
            setPadding(44, 24, 44, 12)
        }
        val kinds = arrayOf("💬 Text Channel (#)", "📢 Announcement Channel", "🔊 Voice Channel")
        var selectedKind = defaultKind
        val checkedIdx = when (defaultKind) {
            ChannelKind.TEXT -> 0
            ChannelKind.ANNOUNCEMENT -> 1
            ChannelKind.VOICE -> 2
        }
        AlertDialog.Builder(this)
            .setTitle("Create Channel")
            .setSingleChoiceItems(kinds, checkedIdx) { _, which ->
                selectedKind = when (which) {
                    1 -> ChannelKind.ANNOUNCEMENT
                    2 -> ChannelKind.VOICE
                    else -> ChannelKind.TEXT
                }
            }
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isNotEmpty()) {
                    CommunityHubRepository.createChannel(this, hub.id, name, selectedKind, category, categoryTitle)
                    Toast.makeText(this, "Created ${selectedKind.prefix}$name", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showCreateCategoryDialog() {
        val hub = currentHub ?: return
        val input = EditText(this).apply {
            hint = "Category name (e.g. 💎 VIP LOUNGE)"
            setPadding(44, 24, 44, 12)
        }
        AlertDialog.Builder(this)
            .setTitle("Create Category")
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isNotEmpty()) {
                    CommunityHubRepository.createCategory(this, hub.id, name)
                    Toast.makeText(this, "Created category $name", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showCategoryModerationDialog(
        hub: CommunityHubItem,
        catEnum: ChannelCategory,
        customTitle: String?,
        currentLabel: String
    ) {
        val opts = if (customTitle != null) {
            arrayOf("Rename Category", "+ Add Channel Here", "Delete Category")
        } else {
            arrayOf("Rename Category", "+ Add Channel Here")
        }
        AlertDialog.Builder(this)
            .setTitle(currentLabel)
            .setItems(opts) { _, which ->
                when (which) {
                    0 -> {
                        val inp = EditText(this).apply { setText(currentLabel); setPadding(44, 24, 44, 12) }
                        AlertDialog.Builder(this)
                            .setTitle("Rename Category")
                            .setView(inp)
                            .setPositiveButton("Save") { _, _ ->
                                val n = inp.text?.toString()?.trim().orEmpty()
                                if (n.isNotEmpty()) {
                                    CommunityHubRepository.renameCategory(this, hub.id, catEnum, customTitle, n)
                                }
                            }
                            .setNegativeButton(R.string.cancel, null)
                            .show()
                    }
                    1 -> showCreateChannelDialog(ChannelKind.TEXT, catEnum, customTitle.orEmpty())
                    2 -> if (customTitle != null) {
                        CommunityHubRepository.deleteCategory(this, hub.id, customTitle)
                    }
                }
            }
            .show()
    }

    private fun showChannelModerationMenu(ch: CommunityChannel) {
        val lockText = if (ch.locked) "Unlock Channel" else "Lock Channel (Read-Only)"
        AlertDialog.Builder(this)
            .setTitle(ch.displayTitle())
            .setItems(arrayOf("Rename Channel", lockText, "Delete Channel")) { _, i ->
                when (i) {
                    0 -> {
                        val inp = EditText(this).apply { setText(ch.name); setPadding(44, 24, 44, 12) }
                        AlertDialog.Builder(this)
                            .setTitle("Rename Channel")
                            .setView(inp)
                            .setPositiveButton("Save") { _, _ ->
                                val n = inp.text?.toString()?.trim().orEmpty()
                                if (n.isNotEmpty()) {
                                    CommunityHubRepository.renameChannel(this, communityId, ch.id, n)
                                }
                            }
                            .setNegativeButton(R.string.cancel, null)
                            .show()
                    }
                    1 -> CommunityHubRepository.setChannelLocked(this, communityId, ch.id, !ch.locked)
                    2 -> CommunityHubRepository.deleteChannel(this, communityId, ch.id)
                }
            }
            .show()
    }

    private fun showEditHubDetailsDialog(hub: CommunityHubItem) {
        val etName = EditText(this).apply { hint = "Name"; setText(hub.name); setPadding(40, 20, 40, 12) }
        val etIcon = EditText(this).apply { hint = "Icon emoji"; setText(hub.iconEmoji); setPadding(40, 12, 40, 12) }
        val etDesc = EditText(this).apply { hint = "Description"; setText(hub.description); setPadding(40, 12, 40, 12) }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(etName); addView(etIcon); addView(etDesc)
        }
        AlertDialog.Builder(this)
            .setTitle("Edit ${hub.type.badgeLabel}")
            .setView(wrap)
            .setPositiveButton("Save") { _, _ ->
                val n = etName.text?.toString()?.trim().orEmpty()
                if (n.isNotEmpty()) {
                    CommunityHubRepository.updateHubDetails(
                        this,
                        hub.id,
                        n,
                        etIcon.text?.toString().orEmpty(),
                        etDesc.text?.toString().orEmpty()
                    )
                    Toast.makeText(this, "Updated ${hub.type.badgeLabel}", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showSettingsAndModerationSheet() {
        val hub = currentHub ?: return
        val ch = activeChannel
        val myRole = myHubRole()
        val sheet = BottomSheetDialog(this)
        val density = resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#111B21"))
            setPadding(pad, pad, pad, (28 * density).toInt())
        }

        val header = TextView(this).apply {
            VerifiedBadgeHelper.bindNameWithBadge(
                this,
                "${hub.iconEmoji} ${hub.name}",
                if (hub.verified) StaffRole.ADMIN else StaffRole.USER,
                "[${hub.type.badgeLabel} • Role: ${myRole.badge}]"
            )
            setTextColor(Color.WHITE)
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        root.addView(header)

        val inviteRow = TextView(this).apply {
            text = "🔗 Share Invite Link & Referral Code (${hub.inviteCode})"
            setTextColor(Color.parseColor("#60A5FA"))
            textSize = 13f
            setPadding(0, (12 * density).toInt(), 0, (12 * density).toInt())
            setOnClickListener { shareInviteLink() }
        }
        root.addView(inviteRow)

        if (myRole == StaffRole.USER) {
            val anonSwitch = SwitchCompat(this).apply {
                text = "🎭 Anonymous Mode (Hide real name in chat)"
                setTextColor(Color.WHITE)
                isChecked = store.communityAnonymousMode
                setOnCheckedChangeListener { _, isChecked ->
                    store.communityAnonymousMode = isChecked
                    Toast.makeText(
                        this@CommunityActivity,
                        if (isChecked) "Anonymous Mode ON (${store.anonAlias()})" else "Public profile visible again",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            root.addView(anonSwitch)
        }

        if (myRole.rank >= StaffRole.MODERATOR.rank) {
            val lockHubSwitch = SwitchCompat(this).apply {
                text = "🔒 Lock Entire ${hub.type.badgeLabel} Chat"
                setTextColor(Color.WHITE)
                isChecked = hub.isLocked
                setOnCheckedChangeListener { _, isChecked ->
                    CommunityHubRepository.setCommunityLocked(this@CommunityActivity, hub.id, isChecked)
                }
            }
            root.addView(lockHubSwitch)

            if (ch != null && ch.kind != ChannelKind.VOICE) {
                val lockChSwitch = SwitchCompat(this).apply {
                    text = "🔇 Lock Active Channel (${ch.displayTitle()})"
                    setTextColor(Color.WHITE)
                    isChecked = ch.locked
                    setOnCheckedChangeListener { _, isChecked ->
                        CommunityHubRepository.setChannelLocked(this@CommunityActivity, hub.id, ch.id, isChecked)
                    }
                }
                root.addView(lockChSwitch)
            }
        }

        fun addSheetButton(label: String, colorHex: String = "#E2E8F0", onClick: () -> Unit) {
            val tv = TextView(this).apply {
                text = label
                setTextColor(Color.parseColor(colorHex))
                setBackgroundResource(R.drawable.bg_input_bar)
                setPadding(24, 18, 24, 18)
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (10 * density).toInt() }
                setOnClickListener {
                    sheet.dismiss()
                    onClick()
                }
            }
            root.addView(tv)
        }

        addSheetButton("👥 Manage / Add / Moderate Members (${hub.members.size})") { showMembersDialog() }
        if (myRole.rank >= StaffRole.ADMIN.rank) {
            addSheetButton("✏ Edit ${hub.type.badgeLabel} Name & Icon") { showEditHubDetailsDialog(hub) }
            addSheetButton("➕ Create Channel (Text / Announcement / Voice)", "#25D366") {
                showCreateChannelDialog(ChannelKind.TEXT)
            }
            if (hub.type == CommunityHubType.SERVER) {
                addSheetButton("📁 Create Category") { showCreateCategoryDialog() }
            }
        }
        if (store.isOwner) {
            val toggleTxt = if (hub.verified) "✕ Remove Verified Badge ✓" else "✓ Verify Hub (Blue Checkmark)"
            addSheetButton(toggleTxt, "#60A5FA") {
                CommunityHubRepository.setHubVerifiedByGlobalOwner(this, store, hub.id, !hub.verified)
            }
        }
        if (hub.bannedMembers.isNotEmpty() && myRole.rank >= StaffRole.MODERATOR.rank) {
            addSheetButton("🔓 Unban Members (${hub.bannedMembers.size})", "#FBBF24") {
                val arr = hub.bannedMembers.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("Tap to Unban")
                    .setItems(arr) { _, i ->
                        CommunityHubRepository.banOrUnbanMember(this, hub.id, arr[i], false)
                    }
                    .show()
            }
        }
        val canDeleteHub = (myRole == StaffRole.OWNER || store.isOwner) &&
            (hub.id != CommunityHubItem.GLOBAL_SERVER_ID || store.isOwner)
        if (canDeleteHub) {
            addSheetButton("🗑 Delete ${hub.type.badgeLabel} Permanently", "#EF4444") {
                AlertDialog.Builder(this)
                    .setTitle("Delete ${hub.name}?")
                    .setMessage("This will permanently delete this ${hub.type.badgeLabel.lowercase()} for all members.")
                    .setPositiveButton("Delete") { _, _ ->
                        CommunityHubRepository.deleteCommunityHub(this, store, hub.id)
                        Toast.makeText(this, "Deleted ${hub.name}", Toast.LENGTH_SHORT).show()
                        finish()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
        }

        sheet.setContentView(root)
        sheet.show()
    }

    companion object {
        const val EXTRA_COMMUNITY_ID = "community_id"
        const val EXTRA_CHANNEL_ID = "channel_id"
        const val EXTRA_AUTO_JOIN_VOICE = "auto_join_voice"

        fun start(
            context: Context,
            communityId: String = CommunityHubItem.GLOBAL_SERVER_ID,
            channelId: String = "",
            autoJoinVoice: Boolean = false
        ) {
            val intent = Intent(context, CommunityActivity::class.java).apply {
                putExtra(EXTRA_COMMUNITY_ID, communityId)
                if (channelId.isNotBlank()) putExtra(EXTRA_CHANNEL_ID, channelId)
                if (autoJoinVoice) putExtra(EXTRA_AUTO_JOIN_VOICE, true)
            }
            context.startActivity(intent)
        }
    }
}
