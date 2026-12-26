package com.airhybrid.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.os.Bundle
import android.os.IBinder
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.airhybrid.app.core.AppStore
import com.airhybrid.app.core.CommunityMessage
import com.airhybrid.app.core.CommunitySubRoom
import com.airhybrid.app.core.Peer
import com.airhybrid.app.service.RelayService
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Strictly Online-Only, Opt-In Global Community ("AM Air Community").
 * - Permanent OWNER / ADMIN badge & full powers for @alaminislam3829 (ID: 985487).
 * - Strictly @username-only privacy (NEVER displays or broadcasts Gmail/phone).
 * - 4 Sub-rooms: General, Tech & Gaming, Help & Support, Announcements (Owner/Admin/Mod only).
 * - Supports text, polls, photo posts, and voice note posts (including in Announcements).
 * - In-app `Admin Controls` sheet inside 3-dot menu (visible strictly when isAdmin == true).
 */
class CommunityActivity : AppCompatActivity() {

    private lateinit var store: AppStore
    private var relayService: RelayService? = null
    private var bound = false
    private var activeRoom = CommunitySubRoom.GENERAL
    private var lastSentAtMs = 0L
    private var isHandRaised = false

    private lateinit var scrollMsgs: ScrollView
    private lateinit var containerMsgs: LinearLayout
    private lateinit var etInput: EditText
    private lateinit var btnSend: TextView
    private lateinit var btnMute: ImageButton

    private val pickPhotoLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) {
                val label = uri.lastPathSegment?.substringAfterLast("/")?.take(40).orEmpty().ifBlank { "photo.jpg" }
                postCommunityMedia("PHOTO", "📷 Photo shared: $label")
            }
        }

    private val pickVoiceLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) {
                val label = uri.lastPathSegment?.substringAfterLast("/")?.take(40).orEmpty().ifBlank { "voice-note.m4a" }
                postCommunityMedia("VOICE", "🎤 Voice note: $label")
            }
        }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            relayService = (binder as? RelayService.LocalBinder)?.getService()
            bound = true
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            relayService = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_community)
        store = AppStore.getInstance(this)

        scrollMsgs = findViewById(R.id.scrollCommMsgs)
        containerMsgs = findViewById(R.id.containerCommMsgs)
        etInput = findViewById(R.id.etCommInput)
        btnSend = findViewById(R.id.btnCommSend)
        btnMute = findViewById(R.id.btnCommMute)

        updateMuteIcon()

        findViewById<View>(R.id.btnCommBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnCommMute).setOnClickListener {
            store.isCommunityMuted = !store.isCommunityMuted
            updateMuteIcon()
            Toast.makeText(
                this,
                if (store.isCommunityMuted) "Community muted (mentions still notify)" else "Community unmuted",
                Toast.LENGTH_SHORT
            ).show()
        }
        findViewById<View>(R.id.btnCommVoiceRoom).setOnClickListener { showVoiceLoungeDialog() }
        findViewById<View>(R.id.btnCommMenu).setOnClickListener { showCommunityOverflow(it) }
        findViewById<View>(R.id.btnCommPoll).setOnClickListener { showCreatePollDialog() }
        findViewById<View>(R.id.btnCommPhoto).setOnClickListener {
            if (canPostHere()) pickPhotoLauncher.launch("image/*")
        }
        findViewById<View>(R.id.btnCommVoice).setOnClickListener {
            if (canPostHere()) showVoicePostDialog()
        }
        btnSend.setOnClickListener { sendCommunityText() }

        val chips = listOf(
            R.id.chipRoomGeneral to CommunitySubRoom.GENERAL,
            R.id.chipRoomTech to CommunitySubRoom.TECH,
            R.id.chipRoomHelp to CommunitySubRoom.HELP,
            R.id.chipRoomAnnounce to CommunitySubRoom.ANNOUNCEMENTS
        )
        chips.forEach { (id, room) ->
            findViewById<View>(id).setOnClickListener {
                activeRoom = room
                updateRoomChips(chips)
                renderMessages(store.getCommunityMessages())
            }
        }

        lifecycleScope.launch {
            store.communityMessagesFlow.collect { list ->
                renderMessages(list)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, RelayService::class.java), conn, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        super.onStop()
        if (bound) {
            unbindService(conn)
            bound = false
        }
    }

    private fun updateMuteIcon() {
        btnMute.alpha = if (store.isCommunityMuted) 0.45f else 1.0f
    }

    private fun updateRoomChips(chips: List<Pair<Int, CommunitySubRoom>>) {
        val activeColor = ContextCompat.getColor(this, R.color.wa_chip_active_text)
        val idleColor = Color.parseColor("#8696A0")
        chips.forEach { (id, room) ->
            val tv = findViewById<TextView>(id)
            val selected = room == activeRoom
            tv.setBackgroundResource(if (selected) R.drawable.bg_chip_active else R.drawable.bg_chip_inactive)
            tv.setTextColor(if (selected) activeColor else idleColor)
        }
    }

    private fun canPostHere(): Boolean {
        if (relayService?.networkMonitor?.hasInternet() != true) {
            Toast.makeText(this, "Internet connection required for AM Air Community.", Toast.LENGTH_SHORT).show()
            return false
        }
        if (store.isCommunityUserBanned(store.username, store.userId)) {
            Toast.makeText(this, "You are banned from posting in AM Air Community.", Toast.LENGTH_SHORT).show()
            return false
        }
        if (store.isCommunityUserMuted(store.username, store.userId)) {
            Toast.makeText(this, "You are muted in AM Air Community.", Toast.LENGTH_SHORT).show()
            return false
        }
        if (activeRoom == CommunitySubRoom.ANNOUNCEMENTS && !store.isModerator) {
            Toast.makeText(this, "Only Admins / Moderators can post in Announcements", Toast.LENGTH_SHORT).show()
            return false
        }
        val slowSec = store.communitySlowModeSec
        if (slowSec > 0 && !store.isModerator) {
            val elapsed = (System.currentTimeMillis() - lastSentAtMs) / 1000L
            if (elapsed < slowSec) {
                Toast.makeText(this, "Slow mode: wait ${slowSec - elapsed}s", Toast.LENGTH_SHORT).show()
                return false
            }
        }
        return true
    }

    private fun sendCommunityText() {
        if (!canPostHere()) return
        val raw = etInput.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) return

        // Auto-moderation: lightweight spam/phishing link + profanity filter (Owner/Mods bypass)
        if (!store.isModerator) {
            val lowered = raw.lowercase()
            val blockedTerms = listOf("free-nitro", "claim-prize", "bit.ly/", "scam", "phish")
            if (blockedTerms.any { lowered.contains(it) }) {
                Toast.makeText(this, "Message blocked by auto-moderation (suspicious link/spam)", Toast.LENGTH_LONG).show()
                return
            }
        }

        val alias = store.communityAlias.ifBlank { store.displayName }
        val msg = CommunityMessage(
            id = UUID.randomUUID().toString(),
            roomId = activeRoom.id,
            senderPeerKey = store.username,
            senderDeviceId = store.deviceId,
            senderAlias = alias,
            senderUsername = store.username,
            senderUserId = store.userId,
            senderRole = store.myCommunityRole,
            text = raw,
            isMine = true
        )
        store.addCommunityMessage(msg)
        etInput.setText("")
        lastSentAtMs = System.currentTimeMillis()
        if (store.communitySlowModeSec > 0 && !store.isModerator) {
            startSlowModeCountdown(store.communitySlowModeSec)
        }
        lifecycleScope.launch { relayService?.broadcastCommunityMessageOnlineOnly(msg) }
    }

    private fun postCommunityMedia(mediaType: String, caption: String) {
        if (!canPostHere()) return
        val msg = CommunityMessage(
            id = UUID.randomUUID().toString(),
            roomId = activeRoom.id,
            senderPeerKey = store.username,
            senderDeviceId = store.deviceId,
            senderAlias = store.communityAlias.ifBlank { store.displayName },
            senderUsername = store.username,
            senderUserId = store.userId,
            senderRole = store.myCommunityRole,
            text = caption,
            isMine = true,
            mediaType = mediaType,
            mediaCaption = caption
        )
        store.addCommunityMessage(msg)
        lastSentAtMs = System.currentTimeMillis()
        lifecycleScope.launch { relayService?.broadcastCommunityMessageOnlineOnly(msg) }
        Toast.makeText(this, "Posted to ${activeRoom.label}", Toast.LENGTH_SHORT).show()
    }

    private fun showVoicePostDialog() {
        val input = EditText(this).apply {
            hint = "Voice note caption (or pick an audio file)"
            setPadding(40, 24, 40, 12)
        }
        AlertDialog.Builder(this)
            .setTitle("Post Voice Note")
            .setView(input)
            .setPositiveButton("Post Note") { _, _ ->
                val txt = input.text?.toString()?.trim().orEmpty().ifBlank { "Announcement voice note" }
                postCommunityMedia("VOICE", "🎤 Voice note: $txt")
            }
            .setNeutralButton("Pick Audio File") { _, _ ->
                pickVoiceLauncher.launch("audio/*")
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun startSlowModeCountdown(seconds: Int) {
        lifecycleScope.launch {
            for (left in seconds downTo 1) {
                btnSend.text = "${left}s"
                delay(1000)
            }
            btnSend.text = "Send"
        }
    }

    private fun roleBadgeText(role: String): String = when (role.uppercase()) {
        "OWNER", "ADMIN" -> "  •  OWNER / ADMIN"
        "MOD" -> "  •  MOD"
        else -> ""
    }

    private fun roleBadgeColor(role: String): Int = when (role.uppercase()) {
        "OWNER", "ADMIN" -> Color.parseColor("#FFD279")
        "MOD" -> Color.parseColor("#4DD0E1")
        else -> Color.parseColor("#25D366")
    }

    private fun renderMessages(all: List<CommunityMessage>) {
        val roomMsgs = all.filter { it.roomId == activeRoom.id }
        containerMsgs.removeAllViews()
        if (roomMsgs.isEmpty()) {
            val empty = TextView(this).apply {
                text = "Welcome to ${activeRoom.label}!\nNo messages yet. Stay respectful & never share private info."
                setTextColor(Color.parseColor("#8696A0"))
                textSize = 13f
                gravity = android.view.Gravity.CENTER
                setPadding(24, 96, 24, 24)
            }
            containerMsgs.addView(empty)
            return
        }

        val myMention = "@${store.username}".lowercase()
        roomMsgs.forEach { m ->
            val resolvedRole = store.resolveCommunityRole(m.senderUserId, m.senderUsername, m.senderRole)
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(if (m.isMine) R.drawable.bg_bubble_out else R.drawable.bg_bubble_in)
                setPadding(28, 18, 28, 18)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 6, 0, 10) }
            }

            // STRICT PRIVACY: ONLY alias/name, @username, role badge — NEVER Gmail or phone!
            val header = TextView(this).apply {
                text = "${m.senderAlias} (@${m.senderUsername})${roleBadgeText(resolvedRole)}"
                setTextColor(roleBadgeColor(resolvedRole))
                textSize = 12f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setOnClickListener { showPrivacySafeMiniProfile(m, resolvedRole) }
            }
            card.addView(header)

            if (m.isPoll && !m.deleted) {
                val q = TextView(this).apply {
                    text = "📊 ${m.text}"
                    setTextColor(Color.WHITE)
                    textSize = 15f
                    setPadding(0, 8, 0, 6)
                }
                card.addView(q)
                val totalVotes = m.pollVotes.size.coerceAtLeast(1)
                m.pollOptions.forEachIndexed { idx, opt ->
                    val count = m.pollVotes.values.count { it == idx }
                    val pct = (count * 100) / totalVotes
                    val optTv = TextView(this).apply {
                        text = "• $opt  —  $count vote${if (count == 1) "" else "s"} ($pct%)"
                        setTextColor(Color.parseColor("#E9EDEF"))
                        setBackgroundResource(R.drawable.bg_date_chip)
                        setPadding(18, 10, 18, 10)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { setMargins(0, 4, 0, 4) }
                        setOnClickListener {
                            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            store.voteCommunityPoll(m.id, store.username, idx)
                            lifecycleScope.launch { relayService?.broadcastCommunityPollVoteOnlineOnly(m.id, idx) }
                        }
                    }
                    card.addView(optTv)
                }
            } else {
                val body = TextView(this).apply {
                    text = m.text
                    setTextColor(
                        if (m.deleted) Color.parseColor("#8696A0")
                        else if (m.text.lowercase().contains(myMention)) Color.parseColor("#FFD279")
                        else Color.WHITE
                    )
                    textSize = 15f
                    setPadding(0, 6, 0, 0)
                }
                card.addView(body)
            }

            if (m.reaction.isNotBlank() && !m.deleted) {
                val reactTv = TextView(this).apply {
                    text = m.reaction
                    textSize = 13f
                    setPadding(0, 4, 0, 0)
                }
                card.addView(reactTv)
            }

            card.setOnLongClickListener {
                showCommunityMsgActions(m, resolvedRole)
                true
            }
            containerMsgs.addView(card)
        }
        scrollMsgs.post { scrollMsgs.fullScroll(View.FOCUS_DOWN) }
    }

    private fun showPrivacySafeMiniProfile(m: CommunityMessage, resolvedRole: String) {
        val isSelf = m.senderDeviceId == store.deviceId ||
            m.senderUsername.equals(store.username, ignoreCase = true)
        val roleLine = when (resolvedRole.uppercase()) {
            "OWNER", "ADMIN" -> "Role: OWNER / ADMIN\n"
            "MOD" -> "Role: MODERATOR\n"
            else -> "Role: Member\n"
        }
        // STRICT PRIVACY: ONLY alias, @username, User ID, role — NEVER Gmail or phone!
        val info = "$roleLine@${m.senderUsername}\nUser ID: ${m.senderUserId.ifBlank { m.senderDeviceId.take(8) }}"

        val options = mutableListOf<String>()
        if (!isSelf) {
            val existing = store.getPeerByAnyId(m.senderUsername.ifBlank { m.senderDeviceId })
            if (existing?.isAccepted == true) {
                options.add("Open Chat")
            } else {
                options.add("Send Friend Request")
            }
            if (store.isAdmin && !store.isOwnerAccountPublic(m.senderUserId, m.senderUsername)) {
                val isMod = store.isCommunityModerator(m.senderUsername, m.senderUserId)
                val isMuted = store.isCommunityUserMuted(m.senderUsername, m.senderUserId)
                val isBanned = store.isCommunityUserBanned(m.senderUsername, m.senderUserId)
                options.add(if (isMod) "Remove Moderator" else "Make Moderator")
                options.add(if (isMuted) "Unmute User" else "Mute User")
                options.add(if (isBanned) "Unban User" else "Ban User")
            }
            options.add("Block")
            options.add("Report")
        }

        val builder = AlertDialog.Builder(this)
            .setTitle("${m.senderAlias}${if (resolvedRole == "OWNER" || resolvedRole == "ADMIN") "  [OWNER / ADMIN]" else if (resolvedRole == "MOD") "  [MOD]" else ""}")
            .setMessage(info)

        if (options.isEmpty()) {
            builder.setPositiveButton("OK", null).show()
            return
        }

        builder.setItems(options.toTypedArray()) { _, idx ->
            val targetKey = m.senderUsername.ifBlank { m.senderUserId }.trim().lowercase().removePrefix("@")
            when (options[idx]) {
                "Open Chat" -> finish()
                "Send Friend Request" -> {
                    val target = Peer(
                        id = m.senderDeviceId,
                        name = m.senderAlias,
                        username = m.senderUsername,
                        userId = m.senderUserId,
                        isAccepted = false
                    )
                    relayService?.let { svc -> lifecycleScope.launch { svc.sendFriendRequest(target) } }
                    Toast.makeText(this, "Friend request sent to @${m.senderUsername}", Toast.LENGTH_SHORT).show()
                }
                "Make Moderator" -> {
                    store.addCommunityModerator(targetKey)
                    lifecycleScope.launch { relayService?.broadcastCommunityAdminActionOnlineOnly("SET_MOD", targetKey) }
                    renderMessages(store.getCommunityMessages())
                    Toast.makeText(this, "@$targetKey promoted to MOD", Toast.LENGTH_SHORT).show()
                }
                "Remove Moderator" -> {
                    store.removeCommunityModerator(targetKey)
                    lifecycleScope.launch { relayService?.broadcastCommunityAdminActionOnlineOnly("REMOVE_MOD", targetKey) }
                    renderMessages(store.getCommunityMessages())
                    Toast.makeText(this, "Removed MOD role from @$targetKey", Toast.LENGTH_SHORT).show()
                }
                "Mute User" -> {
                    store.muteCommunityUser(targetKey)
                    lifecycleScope.launch { relayService?.broadcastCommunityAdminActionOnlineOnly("MUTE_USER", targetKey) }
                    Toast.makeText(this, "Muted @$targetKey in Community", Toast.LENGTH_SHORT).show()
                }
                "Unmute User" -> {
                    store.unmuteCommunityUser(targetKey)
                    lifecycleScope.launch { relayService?.broadcastCommunityAdminActionOnlineOnly("UNMUTE_USER", targetKey) }
                    Toast.makeText(this, "Unmuted @$targetKey", Toast.LENGTH_SHORT).show()
                }
                "Ban User" -> {
                    store.banCommunityUser(targetKey)
                    lifecycleScope.launch { relayService?.broadcastCommunityAdminActionOnlineOnly("BAN_USER", targetKey) }
                    Toast.makeText(this, "Banned @$targetKey from Community", Toast.LENGTH_SHORT).show()
                }
                "Unban User" -> {
                    store.unbanCommunityUser(targetKey)
                    lifecycleScope.launch { relayService?.broadcastCommunityAdminActionOnlineOnly("UNBAN_USER", targetKey) }
                    Toast.makeText(this, "Unbanned @$targetKey", Toast.LENGTH_SHORT).show()
                }
                "Block" -> {
                    store.setBlocked(m.senderDeviceId, true)
                    Toast.makeText(this, "Blocked @${m.senderUsername}", Toast.LENGTH_SHORT).show()
                }
                "Report" -> {
                    Toast.makeText(this, "Reported @${m.senderUsername} for review", Toast.LENGTH_SHORT).show()
                }
            }
        }
        builder.setNegativeButton("Close", null).show()
    }

    private fun showCommunityMsgActions(m: CommunityMessage, resolvedRole: String) {
        val options = mutableListOf("React ❤️", "React 👍", "React 😂", "View profile", "Report", "Block user")
        if (store.isModerator || m.isMine) options.add("Delete message for everyone")
        if (store.isAdmin && !m.isMine && !store.isOwnerAccountPublic(m.senderUserId, m.senderUsername)) {
            options.add("Mute @${m.senderUsername}")
            options.add("Ban @${m.senderUsername}")
        }
        val targetKey = m.senderUsername.ifBlank { m.senderUserId }.trim().lowercase().removePrefix("@")
        AlertDialog.Builder(this)
            .setItems(options.toTypedArray()) { _, idx ->
                when (val choice = options[idx]) {
                    "React ❤️" -> store.reactCommunityMessage(m.id, "❤️")
                    "React 👍" -> store.reactCommunityMessage(m.id, "👍")
                    "React 😂" -> store.reactCommunityMessage(m.id, "😂")
                    "View profile" -> showPrivacySafeMiniProfile(m, resolvedRole)
                    "Report" -> Toast.makeText(this, "Message reported", Toast.LENGTH_SHORT).show()
                    "Block user" -> {
                        store.setBlocked(m.senderDeviceId, true)
                        Toast.makeText(this, "User blocked", Toast.LENGTH_SHORT).show()
                    }
                    "Delete message for everyone" -> {
                        store.deleteCommunityMessage(m.id)
                        lifecycleScope.launch { relayService?.broadcastCommunityAdminActionOnlineOnly("DELETE_MSG", m.id) }
                        Toast.makeText(this, "Message removed", Toast.LENGTH_SHORT).show()
                    }
                    else -> {
                        if (choice.startsWith("Mute ")) {
                            store.muteCommunityUser(targetKey)
                            lifecycleScope.launch { relayService?.broadcastCommunityAdminActionOnlineOnly("MUTE_USER", targetKey) }
                            Toast.makeText(this, "Muted @$targetKey", Toast.LENGTH_SHORT).show()
                        } else if (choice.startsWith("Ban ")) {
                            store.banCommunityUser(targetKey)
                            lifecycleScope.launch { relayService?.broadcastCommunityAdminActionOnlineOnly("BAN_USER", targetKey) }
                            Toast.makeText(this, "Banned @$targetKey", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .show()
    }

    private fun showCreatePollDialog() {
        if (!canPostHere()) return
        val qInput = EditText(this).apply { hint = "Poll question"; setPadding(40, 24, 40, 12) }
        val o1 = EditText(this).apply { hint = "Option 1"; setPadding(40, 12, 40, 12) }
        val o2 = EditText(this).apply { hint = "Option 2"; setPadding(40, 12, 40, 12) }
        val o3 = EditText(this).apply { hint = "Option 3 (optional)"; setPadding(40, 12, 40, 12) }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(qInput); addView(o1); addView(o2); addView(o3)
        }
        AlertDialog.Builder(this)
            .setTitle("Create Community Poll")
            .setView(wrap)
            .setPositiveButton("Post Poll") { _, _ ->
                val q = qInput.text?.toString()?.trim().orEmpty()
                val opts = listOf(o1, o2, o3).mapNotNull { it.text?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
                if (q.isNotEmpty() && opts.size >= 2) {
                    val msg = CommunityMessage(
                        id = UUID.randomUUID().toString(),
                        roomId = activeRoom.id,
                        senderPeerKey = store.username,
                        senderDeviceId = store.deviceId,
                        senderAlias = store.communityAlias.ifBlank { store.displayName },
                        senderUsername = store.username,
                        senderUserId = store.userId,
                        senderRole = store.myCommunityRole,
                        text = q,
                        isMine = true,
                        isPoll = true,
                        pollOptions = opts
                    )
                    store.addCommunityMessage(msg)
                    lifecycleScope.launch { relayService?.broadcastCommunityMessageOnlineOnly(msg) }
                } else {
                    Toast.makeText(this, "Enter a question and at least 2 options", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showVoiceLoungeDialog() {
        val label = if (isHandRaised) "Lower Hand" else "✋ Raise Hand to Speak"
        AlertDialog.Builder(this)
            .setTitle("🎙 Community Voice Lounge")
            .setMessage(
                "Active Room: ${activeRoom.label}\n" +
                    "Online-only drop-in audio lounge.\n" +
                    "Your status: ${if (isHandRaised) "Hand raised (waiting for Admin/Mod)" else "Listening"}"
            )
            .setPositiveButton(label) { _, _ ->
                isHandRaised = !isHandRaised
                Toast.makeText(
                    this,
                    if (isHandRaised) "✋ Hand raised!" else "Hand lowered",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showCommunityOverflow(anchor: View) {
        val popup = PopupMenu(this, anchor)
        // Strictly visible ONLY to Owner/Admin (`isAdmin == true`)
        if (store.isAdmin) {
            popup.menu.add(0, 100, 0, "Admin Controls")
        }
        popup.menu.add(0, 1, 1, "Members")
        popup.menu.add(0, 2, 2, "Edit Anonymous Alias")
        popup.menu.add(0, 3, 3, "Leave Community")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                100 -> {
                    if (store.isAdmin) showAdminControlsDialog()
                    true
                }
                1 -> {
                    showPrivacySafeMemberList()
                    true
                }
                2 -> {
                    val input = EditText(this).apply {
                        setText(store.communityAlias)
                        hint = "Optional anonymous alias"
                        setPadding(48, 28, 48, 12)
                    }
                    AlertDialog.Builder(this)
                        .setTitle("Community Display Alias")
                        .setView(input)
                        .setPositiveButton(R.string.save) { _, _ ->
                            store.communityAlias = input.text?.toString().orEmpty()
                            Toast.makeText(this, "Alias updated", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                    true
                }
                3 -> {
                    AlertDialog.Builder(this)
                        .setTitle("Leave AM Air Community?")
                        .setMessage("Your profile and alias will be removed immediately and you will stop receiving all community messages.")
                        .setPositiveButton("Leave & Clear") { _, _ ->
                            store.leaveCommunity(clearHistory = true)
                            Toast.makeText(this, "Left AM Air Community", Toast.LENGTH_SHORT).show()
                            finish()
                        }
                        .setNeutralButton("Leave") { _, _ ->
                            store.leaveCommunity(clearHistory = false)
                            finish()
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun showPrivacySafeMemberList() {
        val seen = linkedMapOf<String, String>()
        // Include self strictly without email/phone
        val selfRole = store.myCommunityRole.let { if (it.isBlank()) "" else " [$it]" }
        seen[store.username.lowercase()] = "${store.communityAlias.ifBlank { store.displayName }} (@${store.username} • ID: ${store.userId})$selfRole"
        store.getCommunityMessages().forEach { m ->
            val key = m.senderUsername.ifBlank { m.senderDeviceId }.lowercase()
            if (!seen.containsKey(key)) {
                val r = store.resolveCommunityRole(m.senderUserId, m.senderUsername, m.senderRole)
                val badge = when (r) {
                    "OWNER", "ADMIN" -> " [OWNER / ADMIN]"
                    "MOD" -> " [MOD]"
                    else -> ""
                }
                seen[key] = "${m.senderAlias} (@${m.senderUsername} • ID: ${m.senderUserId.ifBlank { m.senderDeviceId.take(6) }})$badge"
            }
        }
        AlertDialog.Builder(this)
            .setTitle("AM Air Community Members (${seen.size})")
            .setItems(seen.values.toTypedArray(), null)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun showAdminControlsDialog() {
        val slowLabel = if (store.communitySlowModeSec == 0) "Off" else "${store.communitySlowModeSec}s"
        val retLabel = when (store.communityRetentionHours) {
            0 -> "Off"
            24 -> "24 hours"
            else -> "7 days"
        }
        val modsCount = store.getCommunityModerators().size
        val mutedCount = store.getCommunityMutedUsers().size
        val bannedCount = store.getCommunityBannedUsers().size

        val items = arrayOf(
            "Slow Mode: $slowLabel",
            "Auto-Delete Retention: $retLabel",
            "Moderators List ($modsCount)",
            "Muted Users ($mutedCount)",
            "Banned Users ($bannedCount)"
        )
        AlertDialog.Builder(this)
            .setTitle("Admin Controls • OWNER / ADMIN")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showSlowModePicker()
                    1 -> showRetentionPicker()
                    2 -> showModeratorsManager()
                    3 -> showUserModerationList(isBanList = false)
                    4 -> showUserModerationList(isBanList = true)
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showSlowModePicker() {
        val labels = arrayOf("Off", "5s", "10s", "30s")
        val vals = intArrayOf(0, 5, 10, 30)
        AlertDialog.Builder(this)
            .setTitle("Slow Mode")
            .setItems(labels) { _, i ->
                store.communitySlowModeSec = vals[i]
                lifecycleScope.launch {
                    relayService?.broadcastCommunityAdminActionOnlineOnly("SLOW_MODE", "", vals[i].toString())
                }
                Toast.makeText(this, "Slow mode: ${labels[i]}", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showRetentionPicker() {
        val labels = arrayOf("24 hours", "7 days", "Off")
        val vals = intArrayOf(24, 168, 0)
        AlertDialog.Builder(this)
            .setTitle("Auto-Delete Retention")
            .setItems(labels) { _, i ->
                store.communityRetentionHours = vals[i]
                lifecycleScope.launch {
                    relayService?.broadcastCommunityAdminActionOnlineOnly("RETENTION", "", vals[i].toString())
                }
                Toast.makeText(this, "Auto-delete retention: ${labels[i]}", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showModeratorsManager() {
        val mods = store.getCommunityModerators().toList().sorted()
        val display = if (mods.isEmpty()) arrayOf("No extra moderators yet (tap Add MOD)") else mods.map { "@$it  (tap to remove)" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Moderators List")
            .setItems(display) { _, idx ->
                if (mods.isNotEmpty()) {
                    val target = mods[idx]
                    store.removeCommunityModerator(target)
                    lifecycleScope.launch {
                        relayService?.broadcastCommunityAdminActionOnlineOnly("REMOVE_MOD", target)
                    }
                    Toast.makeText(this, "Removed MOD @$target", Toast.LENGTH_SHORT).show()
                    renderMessages(store.getCommunityMessages())
                }
            }
            .setPositiveButton("Add MOD") { _, _ ->
                val input = EditText(this).apply {
                    hint = "@username or 6-digit User ID"
                    setPadding(40, 24, 40, 12)
                }
                AlertDialog.Builder(this)
                    .setTitle("Add Moderator")
                    .setView(input)
                    .setPositiveButton("Promote") { _, _ ->
                        val raw = input.text?.toString()?.trim()?.lowercase()?.removePrefix("@").orEmpty()
                        if (raw.isNotEmpty()) {
                            store.addCommunityModerator(raw)
                            lifecycleScope.launch {
                                relayService?.broadcastCommunityAdminActionOnlineOnly("SET_MOD", raw)
                            }
                            Toast.makeText(this, "Promoted @$raw to MOD", Toast.LENGTH_SHORT).show()
                            renderMessages(store.getCommunityMessages())
                        }
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showUserModerationList(isBanList: Boolean) {
        val list = (if (isBanList) store.getCommunityBannedUsers() else store.getCommunityMutedUsers()).toList().sorted()
        val title = if (isBanList) "Banned Users (tap to unban)" else "Muted Users (tap to unmute)"
        val emptyMsg = if (isBanList) "No banned users." else "No muted users."
        val display = if (list.isEmpty()) arrayOf(emptyMsg) else list.map { "@$it" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(display) { _, idx ->
                if (list.isNotEmpty()) {
                    val target = list[idx]
                    if (isBanList) {
                        store.unbanCommunityUser(target)
                        lifecycleScope.launch { relayService?.broadcastCommunityAdminActionOnlineOnly("UNBAN_USER", target) }
                        Toast.makeText(this, "Unbanned @$target", Toast.LENGTH_SHORT).show()
                    } else {
                        store.unmuteCommunityUser(target)
                        lifecycleScope.launch { relayService?.broadcastCommunityAdminActionOnlineOnly("UNMUTE_USER", target) }
                        Toast.makeText(this, "Unmuted @$target", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setPositiveButton("Close", null)
            .show()
    }
}
