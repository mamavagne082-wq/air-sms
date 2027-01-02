package com.airhybrid.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.os.Bundle
import android.os.IBinder
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.airhybrid.app.core.AppStore
import com.airhybrid.app.core.StrangerMatchEngine
import com.airhybrid.app.core.StrangerMessage
import com.airhybrid.app.service.RelayService
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 100% Anonymous Stranger Chat screen (`amairsms/v1/stranger/queue` + `session/<id>`).
 * - Header strictly shows ONLY "You are chatting with Stranger" while anonymous.
 * - Bottom-left `Next ⇄` button disconnects immediately and matches a new stranger.
 * - Optional `Reveal` reveals identity & adds friend ONLY when both users mutually accept.
 * - `Report` lets users flag abuse (with optional last 5 messages evidence) to Owner/Admin/Mod.
 */
class StrangerChatActivity : AppCompatActivity() {

    private lateinit var store: AppStore
    private var relayService: RelayService? = null
    private var bound = false
    private var uiCollectJob: Job? = null
    private var searchStarted = false
    private var lastTypingSentAt = 0L

    private lateinit var tvHeaderTitle: TextView
    private lateinit var tvHeaderSub: TextView
    private lateinit var btnReveal: TextView
    private lateinit var btnReport: TextView
    private lateinit var layoutSearching: View
    private lateinit var tvSearchBanner: TextView
    private lateinit var layoutRevealPrompt: View
    private lateinit var scrollMsgs: ScrollView
    private lateinit var containerMsgs: LinearLayout
    private lateinit var etInput: EditText

    private val timeFmt = SimpleDateFormat("hh:mm a", Locale.getDefault())

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as? RelayService.LocalBinder)?.getService() ?: return
            relayService = svc
            bound = true
            observeUi(svc)
            if (!searchStarted) {
                searchStarted = true
                val g = intent.getStringExtra(EXTRA_MY_GENDER).orEmpty().ifBlank { store.strangerMyGender }
                val w = intent.getStringExtra(EXTRA_WANT_GENDER).orEmpty().ifBlank { store.strangerInterestedIn }
                val tags = intent.getStringArrayListExtra(EXTRA_INTERESTS)?.toList()
                    ?: store.strangerInterests.toList()
                svc.strangerEngine.startSearch(g, w, tags)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            uiCollectJob?.cancel()
            relayService = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_stranger_chat)
        store = AppStore.getInstance(this)

        if (store.isAccountRestricted()) {
            Toast.makeText(this, "Your account is currently suspended.", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        tvHeaderTitle = findViewById(R.id.tvStrangerHeaderTitle)
        tvHeaderSub = findViewById(R.id.tvStrangerHeaderSub)
        btnReveal = findViewById(R.id.btnStrangerReveal)
        btnReport = findViewById(R.id.btnStrangerReport)
        layoutSearching = findViewById(R.id.layoutStrangerSearching)
        tvSearchBanner = findViewById(R.id.tvStrangerSearchBanner)
        layoutRevealPrompt = findViewById(R.id.layoutStrangerRevealPrompt)
        scrollMsgs = findViewById(R.id.scrollStrangerMsgs)
        containerMsgs = findViewById(R.id.containerStrangerMsgs)
        etInput = findViewById(R.id.etStrangerInput)

        findViewById<View>(R.id.btnStrangerBack).setOnClickListener { confirmExit() }
        findViewById<View>(R.id.btnStrangerCancelSearch).setOnClickListener {
            relayService?.strangerEngine?.stopChat(sendLeave = true)
            finish()
        }
        findViewById<View>(R.id.btnStrangerNext).setOnClickListener {
            relayService?.strangerEngine?.nextStranger()
        }
        findViewById<View>(R.id.btnStrangerSend).setOnClickListener { sendCurrentText() }
        findViewById<View>(R.id.btnStrangerAcceptReveal).setOnClickListener {
            relayService?.strangerEngine?.requestOrAcceptReveal()
        }
        findViewById<View>(R.id.btnStrangerDeclineReveal).setOnClickListener {
            relayService?.strangerEngine?.declineReveal()
        }
        btnReveal.setOnClickListener { showRevealConfirmDialog() }
        btnReport.setOnClickListener { showReportDialog() }

        etInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendCurrentText()
                true
            } else false
        }
        etInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val now = System.currentTimeMillis()
                val hasText = !s.isNullOrBlank()
                if (hasText && now - lastTypingSentAt > 2000L) {
                    lastTypingSentAt = now
                    relayService?.strangerEngine?.sendTyping(true)
                } else if (!hasText && lastTypingSentAt > 0L) {
                    lastTypingSentAt = 0L
                    relayService?.strangerEngine?.sendTyping(false)
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                confirmExit()
            }
        })

        lifecycleScope.launch {
            store.myEnforcementFlow.collect { enf ->
                if (enf != null && enf.isActiveRestriction()) {
                    relayService?.strangerEngine?.stopChat(sendLeave = true)
                    Toast.makeText(
                        this@StrangerChatActivity,
                        "Your account has been suspended by AM Air Admin.",
                        Toast.LENGTH_LONG
                    ).show()
                    finish()
                }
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

    override fun onDestroy() {
        if (isFinishing) {
            relayService?.strangerEngine?.stopChat(sendLeave = true)
        }
        super.onDestroy()
    }

    private fun observeUi(svc: RelayService) {
        uiCollectJob?.cancel()
        uiCollectJob = lifecycleScope.launch {
            svc.strangerEngine.uiState.collect { st ->
                // Strict identity hiding unless both users explicitly mutually revealed
                tvHeaderTitle.text = if (st.revealedPeerUsername.isNotBlank()) {
                    "${st.revealedPeerName} (@${st.revealedPeerUsername})"
                } else {
                    "You are chatting with Stranger"
                }
                tvHeaderSub.text = when {
                    st.strangerTyping -> "typing…"
                    else -> st.statusHint
                }
                layoutSearching.visibility =
                    if (st.state == StrangerMatchEngine.MatchState.SEARCHING) View.VISIBLE else View.GONE
                tvSearchBanner.text = st.statusHint
                layoutRevealPrompt.visibility =
                    if (st.revealRequestedByPeer && st.revealedPeerUsername.isBlank()) View.VISIBLE else View.GONE

                val connected = st.state == StrangerMatchEngine.MatchState.CONNECTED
                etInput.isEnabled = connected
                btnReveal.visibility =
                    if (connected && st.revealedPeerUsername.isBlank()) View.VISIBLE else View.GONE
                btnReveal.text = if (st.revealRequestedByMe) "Sent ✓" else "Reveal"
                btnReveal.isEnabled = !st.revealRequestedByMe
                btnReport.visibility = if (st.canReport) View.VISIBLE else View.GONE

                renderMessages(st.messages)
            }
        }
    }

    private fun sendCurrentText() {
        val text = etInput.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        relayService?.strangerEngine?.sendChatMessage(text)
        etInput.setText("")
        lastTypingSentAt = 0L
    }

    private fun showRevealConfirmDialog() {
        val engine = relayService?.strangerEngine ?: return
        val st = engine.uiState.value
        if (st.revealRequestedByPeer) {
            engine.requestOrAcceptReveal()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Reveal Identity & Add Friend?")
            .setMessage("Your @username and Display Name will ONLY be revealed if Stranger also agrees.")
            .setPositiveButton("Send Reveal Request") { _, _ ->
                engine.requestOrAcceptReveal()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showReportDialog() {
        val svc = relayService ?: return
        val reasons = arrayOf("Spam", "Harassment", "Abuse", "Inappropriate Content", "Fake Account")
        var selected = 0
        val cbEvidence = CheckBox(this).apply {
            text = "Attach last 5 messages as evidence for Staff review"
            isChecked = true
            setTextColor(Color.WHITE)
            setPadding(40, 20, 40, 8)
        }
        AlertDialog.Builder(this)
            .setTitle("Report Stranger")
            .setSingleChoiceItems(reasons, 0) { _, which -> selected = which }
            .setView(cbEvidence)
            .setPositiveButton("Submit Report") { _, _ ->
                val rep = svc.strangerEngine.buildReportForCurrentStranger(
                    reason = reasons[selected],
                    attachEvidence = cbEvidence.isChecked
                )
                if (rep != null) {
                    svc.submitModerationReport(rep)
                    Toast.makeText(this, "Report sent to AM Air Trust & Safety.", Toast.LENGTH_SHORT).show()
                    svc.strangerEngine.nextStranger()
                } else {
                    Toast.makeText(this, "Unable to submit report for this session.", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmExit() {
        val st = relayService?.strangerEngine?.uiState?.value
        if (st == null || st.state != StrangerMatchEngine.MatchState.CONNECTED) {
            relayService?.strangerEngine?.stopChat(sendLeave = true)
            finish()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Leave Stranger Chat?")
            .setMessage("Disconnect from this stranger chat or match with someone new?")
            .setPositiveButton("Leave") { _, _ ->
                relayService?.strangerEngine?.stopChat(sendLeave = true)
                finish()
            }
            .setNeutralButton("Next Stranger") { _, _ ->
                relayService?.strangerEngine?.nextStranger()
            }
            .setNegativeButton("Stay", null)
            .show()
    }

    private fun renderMessages(list: List<StrangerMessage>) {
        containerMsgs.removeAllViews()
        list.forEach { m ->
            if (m.isSystem) {
                val tv = TextView(this).apply {
                    text = m.text
                    setTextColor(Color.parseColor("#CBD5E1"))
                    textSize = 12f
                    gravity = Gravity.CENTER
                    setBackgroundResource(R.drawable.bg_date_chip)
                    setPadding(24, 12, 24, 12)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(12, 6, 12, 10) }
                }
                containerMsgs.addView(tv)
                return@forEach
            }

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = if (m.isMine) Gravity.END else Gravity.START
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 4, 0, 6) }
            }
            val bubble = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(if (m.isMine) R.drawable.bg_bubble_out else R.drawable.bg_bubble_in)
                setPadding(24, 14, 24, 14)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            val tvMsg = TextView(this).apply {
                text = m.text
                setTextColor(Color.WHITE)
                textSize = 15f
                maxWidth = (resources.displayMetrics.widthPixels * 0.74f).toInt()
            }
            val tvTs = TextView(this).apply {
                text = timeFmt.format(Date(m.timestamp))
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 10f
                gravity = Gravity.END
                setPadding(0, 4, 0, 0)
            }
            bubble.addView(tvMsg)
            bubble.addView(tvTs)
            row.addView(bubble)
            containerMsgs.addView(row)
        }
        scrollMsgs.post { scrollMsgs.fullScroll(View.FOCUS_DOWN) }
    }

    companion object {
        const val EXTRA_MY_GENDER = "my_gender"
        const val EXTRA_WANT_GENDER = "want_gender"
        const val EXTRA_INTERESTS = "interests"

        fun start(
            context: Context,
            myGender: String,
            wantGender: String,
            interests: ArrayList<String>
        ) {
            val intent = Intent(context, StrangerChatActivity::class.java).apply {
                putExtra(EXTRA_MY_GENDER, myGender)
                putExtra(EXTRA_WANT_GENDER, wantGender)
                putStringArrayListExtra(EXTRA_INTERESTS, interests)
            }
            context.startActivity(intent)
        }
    }
}
