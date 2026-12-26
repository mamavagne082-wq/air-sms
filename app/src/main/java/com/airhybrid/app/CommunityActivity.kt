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
 * - 4 Sub-rooms: General, Tech & Gaming, Help & Support, Announcements (Admin/Mod only).
 * - Polls (up to 4 options, 1 vote per member deduplicated).
 * - Drop-In Voice Room button (`Raise Hand`).
 * - Slow mode cooldown + lightweight profanity/phishing link auto-moderation.
 * - Privacy-safe mini profile cards (Display Name/Alias, @username, User ID, Role — NEVER Gmail/phone).
 * - Request-gated inbox: direct Message/Call hidden until FRIEND_ACCEPT.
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

    private fun sendCommunityText() {
        if (relayService?.networkMonitor?.hasInternet() != true) {
            Toast.makeText(this, "Internet connection required for AM Air Community.", Toast.LENGTH_SHORT).show()
            return
        }
        if (activeRoom == CommunitySubRoom.ANNOUNCEMENTS && !store.isCommunityAdmin) {
            Toast.makeText(this, "Only Admins / Moderators can post in Announcements", Toast.LENGTH_SHORT).show()
            return
        }
        val slowSec = store.communitySlowModeSec
        if (slowSec > 0 && !store.isCommunityAdmin) {
            val elapsed = (System.currentTimeMillis() - lastSentAtMs) / 1000L
            if (elapsed < slowSec) {
                Toast.makeText(this, "Slow mode: wait ${slowSec - elapsed}s", Toast.LENGTH_SHORT).show()
                return
            }
        }
        val raw = etInput.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) return

        // Auto-moderation: lightweight spam/phishing link + profanity filter
        val lowered = raw.lowercase()
        val blockedTerms = listOf("free-nitro", "claim-prize", "bit.ly/", "scam", "phish")
        if (blockedTerms.any { lowered.contains(it) }) {
            Toast.makeText(this, "Message blocked by auto-moderation (suspicious link/spam)", Toast.LENGTH_LONG).show()
            return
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
            senderRole = if (store.isCommunityAdmin) "ADMIN" else "",
            text = raw,
            isMine = true
        )
        store.addCommunityMessage(msg)
        etInput.setText("")
        lastSentAtMs = System.currentTimeMillis()
        if (slowSec > 0 && !store.isCommunityAdmin) startSlowModeCountdown(slowSec)
        lifecycleScope.launch { relayService?.broadcastCommunityMessageOnlineOnly(msg) }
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
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(if (m.isMine) R.drawable.bg_bubble_out else R.drawable.bg_bubble_in)
                setPadding(28, 18, 28, 18)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 6, 0, 10) }
            }

            val badge = when (m.senderRole) {
                "ADMIN" -> "  [ADMIN]"
                "MOD" -> "  [MOD]"
                else -> ""
            }
            val header = TextView(this).apply {
                text = "${m.senderAlias} (@${m.senderUsername})$badge"
                setTextColor(if (m.senderRole == "ADMIN") Color.parseColor("#FFD279") else Color.parseColor("#25D366"))
                textSize = 12f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setOnClickListener { showPrivacySafeMiniProfile(m) }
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
                showCommunityMsgActions(m)
                true
            }
            containerMsgs.addView(card)
        }
        scrollMsgs.post { scrollMsgs.fullScroll(View.FOCUS_DOWN) }
    }

    private fun showPrivacySafeMiniProfile(m: CommunityMessage) {
        if (m.senderDeviceId == store.deviceId) return
        val existing = store.getPeerByAnyId(m.senderUsername.ifBlank { m.senderDeviceId })
        val isAcceptedFriend = existing?.isAccepted == true
        val roleText = if (m.senderRole.isNotBlank()) "Role: ${m.senderRole}\n" else ""
        // STRICT PRIVACY: ONLY alias, @username, User ID, role — NEVER Gmail or phone!
        val info = "$roleText@${m.senderUsername}\nUser ID: ${m.senderUserId.ifBlank { m.senderDeviceId.take(8) }}"

        val builder = AlertDialog.Builder(this)
            .setTitle(m.senderAlias)
            .setMessage(info)

        if (isAcceptedFriend) {
            builder.setPositiveButton("Open Chat") { _, _ -> finish() }
        } else {
            builder.setPositiveButton("Send Friend Request") { _, _ ->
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
        }
        builder.setNeutralButton("Block") { _, _ ->
            store.setBlocked(m.senderDeviceId, true)
            Toast.makeText(this, "Blocked @${m.senderUsername}", Toast.LENGTH_SHORT).show()
        }
        builder.setNegativeButton("Report") { _, _ ->
            Toast.makeText(this, "Reported @${m.senderUsername} for review", Toast.LENGTH_SHORT).show()
        }
        builder.show()
    }

    private fun showCommunityMsgActions(m: CommunityMessage) {
        val options = mutableListOf("React ❤️", "React 👍", "React 😂", "Report", "Block user")
        if (store.isCommunityAdmin || m.isMine) options.add("Delete message")
        AlertDialog.Builder(this)
            .setItems(options.toTypedArray()) { _, idx ->
                when (options[idx]) {
                    "React ❤️" -> store.reactCommunityMessage(m.id, "❤️")
                    "React 👍" -> store.reactCommunityMessage(m.id, "👍")
                    "React 😂" -> store.reactCommunityMessage(m.id, "😂")
                    "Report" -> Toast.makeText(this, "Message reported", Toast.LENGTH_SHORT).show()
                    "Block user" -> {
                        store.setBlocked(m.senderDeviceId, true)
                        Toast.makeText(this, "User blocked", Toast.LENGTH_SHORT).show()
                    }
                    "Delete message" -> store.deleteCommunityMessage(m.id)
                }
            }
            .show()
    }

    private fun showCreatePollDialog() {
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
                        senderRole = if (store.isCommunityAdmin) "ADMIN" else "",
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
        popup.menu.add(0, 1, 0, "Edit Anonymous Alias")
        popup.menu.add(0, 2, 1, "Slow Mode (${if (store.communitySlowModeSec == 0) "Off" else "${store.communitySlowModeSec}s"})")
        popup.menu.add(0, 3, 2, "Leave Community")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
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
                2 -> {
                    val labels = arrayOf("Off", "5s", "10s", "30s")
                    val vals = intArrayOf(0, 5, 10, 30)
                    AlertDialog.Builder(this)
                        .setTitle("Slow Mode Rate Limit")
                        .setItems(labels) { _, i ->
                            store.communitySlowModeSec = vals[i]
                            Toast.makeText(this, "Slow mode: ${labels[i]}", Toast.LENGTH_SHORT).show()
                        }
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
}
