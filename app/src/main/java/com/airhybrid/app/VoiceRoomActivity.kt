package com.airhybrid.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.airhybrid.app.core.AppStore
import com.airhybrid.app.core.CommunityHubItem
import com.airhybrid.app.core.CommunityHubRepository
import com.airhybrid.app.core.CommunityVoiceEngine
import com.airhybrid.app.core.ImageCacheHelper
import com.airhybrid.app.core.StaffRole
import com.airhybrid.app.core.VoiceRoomParticipant
import com.airhybrid.app.ui.VerifiedBadgeHelper
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Full-Screen Dark Discord-Style Voice Room powered by WebRTC + Cloudflare Realtime TURN.
 * Requests RECORD_AUDIO immediately on launch if needed, starts live duplex audio, displays
 * circular avatar cards with green speaking rings, invite/referral banner & bottom dock.
 */
class VoiceRoomActivity : AppCompatActivity() {

    private lateinit var store: AppStore
    private lateinit var voiceEngine: CommunityVoiceEngine

    private var communityId: String = CommunityHubItem.GLOBAL_SERVER_ID
    private var channelId: String = "general_voice"
    private var channelName: String = "General Voice"
    private var currentHub: CommunityHubItem? = null
    private var joinedAtMs: Long = 0L

    private lateinit var tvChannelName: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvServerLabel: TextView
    private lateinit var containerStageGrid: LinearLayout

    private lateinit var btnTopSpeaker: ImageButton
    private lateinit var btnDockCamera: ImageButton
    private lateinit var btnDockMic: ImageButton
    private lateinit var btnDockScreen: ImageButton
    private lateinit var btnDockSpeaker: ImageButton

    private val audioPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            voiceEngine.joinRoom(communityId, channelId)
        } else {
            Toast.makeText(this, "Microphone permission is required for Voice Room", Toast.LENGTH_LONG).show()
            tvStatus.text = "Microphone permission denied"
        }
    }

    private val cameraPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            voiceEngine.setCameraEnabled(!voiceEngine.isCameraOn.value)
        } else {
            Toast.makeText(this, "Camera permission required", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_voice_room)

        store = AppStore.getInstance(this)
        voiceEngine = CommunityVoiceEngine.getInstance(this)

        communityId = intent.getStringExtra(EXTRA_COMMUNITY_ID)
            ?.takeIf { it.isNotBlank() }
            ?: CommunityHubItem.GLOBAL_SERVER_ID
        channelId = intent.getStringExtra(EXTRA_CHANNEL_ID)
            ?.takeIf { it.isNotBlank() }
            ?: "general_voice"
        channelName = intent.getStringExtra(EXTRA_CHANNEL_NAME)
            ?.takeIf { it.isNotBlank() }
            ?: "General Voice"

        bindViews()
        setupListeners()
        observeStreams()

        CommunityHubRepository.startHubListSync(this, store)
        CommunityHubRepository.listenCommunityChannels(this, communityId)

        ensureMicAndJoin()
    }

    private fun bindViews() {
        tvChannelName = findViewById(R.id.tvVoiceRoomChannelName)
        tvStatus = findViewById(R.id.tvVoiceRoomStatus)
        tvServerLabel = findViewById(R.id.tvVoiceRoomServerLabel)
        containerStageGrid = findViewById(R.id.containerVoiceStageGrid)

        btnTopSpeaker = findViewById(R.id.btnVoiceTopSpeaker)
        btnDockCamera = findViewById(R.id.btnDockCamera)
        btnDockMic = findViewById(R.id.btnDockMic)
        btnDockScreen = findViewById(R.id.btnDockScreen)
        btnDockSpeaker = findViewById(R.id.btnDockSpeaker)

        tvChannelName.text = "🔊 | $channelName"
    }

    private fun setupListeners() {
        findViewById<View>(R.id.btnVoiceRoomBack).setOnClickListener {
            finish()
        }
        findViewById<View>(R.id.btnVoiceTopInvite).setOnClickListener {
            showInviteSheet()
        }
        findViewById<View>(R.id.cardVoiceInviteBanner).setOnClickListener {
            showInviteSheet()
        }
        findViewById<View>(R.id.btnVoiceTopChat).setOnClickListener {
            CommunityActivity.start(this, communityId, channelId, autoJoinVoice = false)
        }
        btnTopSpeaker.setOnClickListener { voiceEngine.toggleSpeaker() }
        btnDockSpeaker.setOnClickListener { voiceEngine.toggleSpeaker() }

        btnDockMic.setOnClickListener {
            if (voiceEngine.isForceMuted.value) {
                Toast.makeText(this, "Your mic is force-muted by Moderator", Toast.LENGTH_SHORT).show()
            } else {
                voiceEngine.toggleMute()
            }
        }
        btnDockCamera.setOnClickListener {
            val next = !voiceEngine.isCameraOn.value
            if (next && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED
            ) {
                cameraPermLauncher.launch(Manifest.permission.CAMERA)
                return@setOnClickListener
            }
            voiceEngine.setCameraEnabled(next)
            Toast.makeText(
                this,
                if (next) "Camera ready on stage" else "Camera off",
                Toast.LENGTH_SHORT
            ).show()
        }
        btnDockScreen.setOnClickListener {
            val next = !voiceEngine.isScreenShareOn.value
            voiceEngine.setScreenShareEnabled(next)
            Toast.makeText(
                this,
                if (next) "Stage Audio Broadcast mode ON" else "Standard Voice mode",
                Toast.LENGTH_SHORT
            ).show()
        }
        findViewById<View>(R.id.btnDockHangup).setOnClickListener {
            voiceEngine.leaveRoom()
            finish()
        }
    }

    private fun ensureMicAndJoin() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        voiceEngine.joinRoom(communityId, channelId)
    }

    private fun observeStreams() {
        lifecycleScope.launch {
            CommunityHubRepository.communitiesFlow.collect { list ->
                currentHub = list.firstOrNull { it.id == communityId }
                updateHeaderCount(voiceEngine.participants.value.size)
            }
        }
        lifecycleScope.launch {
            voiceEngine.participants.collect { list ->
                renderParticipantGrid(list)
                updateHeaderCount(list.size)
            }
        }
        lifecycleScope.launch {
            voiceEngine.joinedRoom.collect { room ->
                if (room != null && joinedAtMs == 0L) {
                    joinedAtMs = System.currentTimeMillis()
                }
            }
        }
        lifecycleScope.launch {
            voiceEngine.statusText.collect { txt ->
                tvStatus.text = txt
            }
        }
        lifecycleScope.launch {
            while (isActive) {
                delay(1000L)
                if (joinedAtMs > 0L && voiceEngine.joinedRoom.value != null) {
                    val sec = ((System.currentTimeMillis() - joinedAtMs) / 1000L).coerceAtLeast(0L)
                    val base = voiceEngine.statusText.value
                    if (base.contains("Connected")) {
                        tvStatus.text = "$base • ${sec / 60}:${String.format("%02d", sec % 60)}"
                    }
                }
            }
        }
        lifecycleScope.launch { voiceEngine.isMuted.collect { updateControlDock() } }
        lifecycleScope.launch { voiceEngine.isForceMuted.collect { updateControlDock() } }
        lifecycleScope.launch { voiceEngine.isSpeakerOn.collect { updateControlDock() } }
        lifecycleScope.launch { voiceEngine.isCameraOn.collect { updateControlDock() } }
        lifecycleScope.launch { voiceEngine.isScreenShareOn.collect { updateControlDock() } }
    }

    private fun updateHeaderCount(count: Int) {
        val hubName = currentHub?.name ?: "AM Air Voice"
        tvServerLabel.text = "$hubName • $count in voice"
    }

    private fun updateControlDock() {
        val muted = voiceEngine.isMuted.value || voiceEngine.isForceMuted.value
        val speaker = voiceEngine.isSpeakerOn.value
        val cam = voiceEngine.isCameraOn.value
        val screen = voiceEngine.isScreenShareOn.value

        btnDockMic.setImageResource(if (muted) R.drawable.ic_mic_off else R.drawable.ic_mic)
        btnDockMic.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(
                when {
                    voiceEngine.isForceMuted.value -> "#991B1B"
                    muted -> "#FFFFFF"
                    else -> "#2B2D31"
                }
            )
        )
        btnDockMic.imageTintList = ColorStateList.valueOf(
            if (muted && !voiceEngine.isForceMuted.value) Color.parseColor("#111214") else Color.WHITE
        )

        btnDockSpeaker.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (speaker) "#23A55A" else "#2B2D31")
        )
        btnTopSpeaker.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (speaker) "#23A55A" else "#2B2D31")
        )

        btnDockCamera.setImageResource(if (cam) R.drawable.ic_videocam else R.drawable.ic_videocam_off)
        btnDockCamera.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (cam) "#5865F2" else "#2B2D31")
        )

        btnDockScreen.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (screen) "#5865F2" else "#2B2D31")
        )
    }

    private fun renderParticipantGrid(list: List<VoiceRoomParticipant>) {
        containerStageGrid.removeAllViews()
        val density = resources.displayMetrics.density
        val hub = currentHub
        val myRole = hub?.roleFor(store.username, store.userId, store) ?: store.myStaffRole()

        if (list.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = "🎙 Connecting audio stage via Cloudflare TURN…\nYou will appear here once connected."
                setTextColor(Color.parseColor("#949BA4"))
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(24, (36 * density).toInt(), 24, (24 * density).toInt())
            }
            containerStageGrid.addView(emptyTv)
            return
        }

        // Render clean 2-column participant avatar cards (Discord stage style)
        val rows = list.chunked(2)
        rows.forEach { pair ->
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (10 * density).toInt() }
            }
            pair.forEachIndexed { idx, p ->
                val isSpeaking = !p.effectiveMuted() && (p.speaking || !p.muted)
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#1E1F22"))
                        setStroke(
                            ((if (isSpeaking) 2.5f else 1f) * density).toInt(),
                            Color.parseColor(if (isSpeaking) "#23A55A" else "#2B2D31")
                        )
                        cornerRadius = 16f * density
                    }
                    setPadding((12 * density).toInt(), (18 * density).toInt(), (12 * density).toInt(), (14 * density).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        1f
                    ).apply {
                        if (idx == 0 && pair.size == 2) marginEnd = (10 * density).toInt()
                    }
                    setOnClickListener {
                        if (myRole.rank >= StaffRole.MODERATOR.rank &&
                            !p.username.equals(store.username, true) &&
                            !store.isOwnerAccountPublic(p.userId, p.username)
                        ) {
                            val nextForce = !p.forceMuted
                            CommunityHubRepository.forceMuteVoiceParticipant(
                                this@VoiceRoomActivity,
                                communityId,
                                channelId,
                                p.username,
                                nextForce
                            )
                            Toast.makeText(
                                this@VoiceRoomActivity,
                                if (nextForce) "Force-muted @${p.username}" else "Unmuted @${p.username}",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }

                // Circular Avatar with Green Speaking Ring
                val ringFrame = android.widget.FrameLayout(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setStroke(
                            ((if (isSpeaking) 3f else 1.5f) * density).toInt(),
                            Color.parseColor(if (isSpeaking) "#23A55A" else "#3F4147")
                        )
                    }
                    setPadding((4 * density).toInt(), (4 * density).toInt(), (4 * density).toInt(), (4 * density).toInt())
                    layoutParams = LinearLayout.LayoutParams((76 * density).toInt(), (76 * density).toInt())
                }

                val isMe = p.username.equals(store.username, true)
                val avatarPath = if (isMe) store.profileAvatarPath else store.getPeerByAnyId(p.username)?.avatarPath.orEmpty()
                val tvMono = TextView(this).apply {
                    text = p.displayName.firstOrNull()?.uppercaseChar()?.toString() ?: "U"
                    textSize = 26f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.parseColor(if (isMe) "#5865F2" else "#23A55A"))
                    }
                    layoutParams = android.widget.FrameLayout.LayoutParams(
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                val ivPic = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    visibility = View.GONE
                    clipToOutline = true
                    outlineProvider = object : android.view.ViewOutlineProvider() {
                        override fun getOutline(v: View, outline: android.graphics.Outline) {
                            outline.setOval(0, 0, v.width, v.height)
                        }
                    }
                    layoutParams = android.widget.FrameLayout.LayoutParams(
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                ringFrame.addView(tvMono)
                ringFrame.addView(ivPic)
                ImageCacheHelper.loadFileAsync(ivPic, tvMono, avatarPath, 160, 160)
                card.addView(ringFrame)

                val tvName = TextView(this).apply {
                    val role = store.badgeRoleFor(p.userId, p.username, "")
                    VerifiedBadgeHelper.bindNameWithBadge(this, p.displayName, role)
                    setTextColor(Color.WHITE)
                    textSize = 14f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    gravity = Gravity.CENTER
                    maxLines = 1
                    setPadding(0, (10 * density).toInt(), 0, 0)
                }
                card.addView(tvName)

                val stateLabel = when {
                    p.forceMuted -> "🚫 Force Muted"
                    p.muted -> "🔇 Muted"
                    else -> "🎙 Speaking"
                }
                card.addView(TextView(this).apply {
                    text = "@${p.username} • $stateLabel"
                    setTextColor(Color.parseColor(if (p.effectiveMuted()) "#949BA4" else "#23A55A"))
                    textSize = 11f
                    gravity = Gravity.CENTER
                    maxLines = 1
                    setPadding(0, (2 * density).toInt(), 0, 0)
                })

                rowLayout.addView(card)
            }
            if (pair.size == 1) {
                rowLayout.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = (10 * density).toInt() }
                })
            }
            containerStageGrid.addView(rowLayout)
        }
    }

    private fun showInviteSheet() {
        val hub = currentHub ?: return
        val deepLink = hub.deepLinkUrl(channelId, isVoice = true)
        val shareText = hub.buildShareInviteText(channelId, isVoice = true)
        val sheet = BottomSheetDialog(this)
        val density = resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#1E1F22"))
            setPadding(pad, pad, pad, (26 * density).toInt())
        }
        root.addView(TextView(this).apply {
            text = "Invite People to 🔊 $channelName"
            setTextColor(Color.WHITE)
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "Anyone with AM Air sms opens this Voice Room directly; new users can download the APK from the referral link and auto-join after login!"
            setTextColor(Color.parseColor("#949BA4"))
            textSize = 12f
            setPadding(0, (6 * density).toInt(), 0, (14 * density).toInt())
        })

        fun addBtn(label: String, bgHex: String, textHex: String = "#FFFFFF", onClick: () -> Unit) {
            root.addView(TextView(this).apply {
                text = label
                setTextColor(Color.parseColor(textHex))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(bgHex))
                    cornerRadius = 10f * density
                }
                setPadding(24, 18, 24, 18)
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (10 * density).toInt() }
                setOnClickListener {
                    sheet.dismiss()
                    onClick()
                }
            })
        }

        addBtn("📤 Share Invite + Download Link", "#5865F2") {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, shareText)
            }
            startActivity(Intent.createChooser(send, "Share AM Air sms Invite"))
        }
        addBtn("🔗 Copy Deep Link ($deepLink)", "#2B2D31") {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("AM Air Voice Link", deepLink))
            Toast.makeText(this, "Copied invite link!", Toast.LENGTH_SHORT).show()
        }
        addBtn("👤 Add Friend / @username Directly", "#23A55A", "#0B141A") {
            val friends = store.getPeers().filter { !it.isGroup && it.username.isNotBlank() }
            if (friends.isEmpty()) {
                val input = EditText(this).apply {
                    hint = "Enter @username"
                    setPadding(40, 22, 40, 12)
                }
                AlertDialog.Builder(this)
                    .setTitle("Add @username to ${hub.name}")
                    .setView(input)
                    .setPositiveButton("Add") { _, _ ->
                        val u = input.text?.toString()?.trim().orEmpty()
                        if (u.isNotEmpty()) {
                            CommunityHubRepository.addOrInviteMember(this, hub.id, u)
                            Toast.makeText(this, "Added @$u", Toast.LENGTH_SHORT).show()
                        }
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            } else {
                val names = friends.map { "${it.displayTitle()} (@${it.username})" }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("Tap Friend to Add & Invite")
                    .setItems(names) { _, idx ->
                        val f = friends[idx]
                        CommunityHubRepository.addOrInviteMember(this, hub.id, f.username)
                        Toast.makeText(this, "Added @${f.username} to ${hub.name}", Toast.LENGTH_SHORT).show()
                    }
                    .show()
            }
        }
        sheet.setContentView(root)
        sheet.show()
    }

    companion object {
        private const val EXTRA_COMMUNITY_ID = "extra_community_id"
        private const val EXTRA_CHANNEL_ID = "extra_channel_id"
        private const val EXTRA_CHANNEL_NAME = "extra_channel_name"

        fun start(
            context: Context,
            communityId: String,
            channelId: String,
            channelName: String
        ) {
            context.startActivity(
                Intent(context, VoiceRoomActivity::class.java).apply {
                    putExtra(EXTRA_COMMUNITY_ID, communityId)
                    putExtra(EXTRA_CHANNEL_ID, channelId)
                    putExtra(EXTRA_CHANNEL_NAME, channelName)
                }
            )
        }
    }
}
