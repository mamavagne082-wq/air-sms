package com.airhybrid.app

import android.Manifest
import android.accounts.AccountManager
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.Patterns
import android.view.LayoutInflater
import android.view.SurfaceView
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.airhybrid.app.core.AppStore
import com.airhybrid.app.core.AppTheme
import com.airhybrid.app.core.AppUpdater
import com.airhybrid.app.core.ChatMessage
import com.airhybrid.app.core.PacketType
import com.airhybrid.app.core.Peer
import com.airhybrid.app.core.ReleaseInfo
import com.airhybrid.app.core.RouteMode
import com.airhybrid.app.media.MediaEngine
import com.airhybrid.app.service.FloatingChatService
import com.airhybrid.app.service.RelayService
import com.airhybrid.app.ui.ChatAdapter
import com.airhybrid.app.ui.PeerAdapter
import com.airhybrid.app.ui.ThemeManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var store: AppStore
    private lateinit var mediaEngine: MediaEngine

    private var relayService: RelayService? = null
    private var serviceBound = false
    private var serviceCollectJobs = mutableListOf<Job>()

    // Screens
    private lateinit var layoutAuthScreen: View
    private lateinit var layoutPeersScreen: View
    private lateinit var layoutChatScreen: View
    private lateinit var layoutEmptyPeers: View
    private lateinit var rvPeers: RecyclerView
    private lateinit var rvMessages: RecyclerView
    private lateinit var tvScanStatus: TextView
    private lateinit var etAuthEmail: EditText
    private lateinit var etAuthName: EditText
    private lateinit var etSearchChats: EditText
    private lateinit var btnClearSearch: ImageButton
    private var searchQuery: String = ""

    // Status dots (the ONLY auto-routing indicator in UI)
    private lateinit var viewPeersStatusDot: View
    private lateinit var viewChatStatusDot: View

    // Chat header & composer
    private lateinit var tvChatAvatar: TextView
    private lateinit var tvChatPeerName: TextView
    private lateinit var tvBlockedBanner: TextView
    private lateinit var etMessage: EditText
    private lateinit var btnVoice: ImageButton
    private lateinit var btnSend: ImageButton
    private lateinit var layoutRecordingBar: View
    private lateinit var tvRecordingTimer: TextView

    private lateinit var peerAdapter: PeerAdapter
    private lateinit var chatAdapter: ChatAdapter

    private var currentPeer: Peer? = null
    private var isRecordingVoice = false
    private var recordingTimerJob: Job? = null
    private var activeCallDialog: AlertDialog? = null
    private var activeCallPeerId: String? = null
    private var updateCheckDone = false
    private var pendingUpdateApk: File? = null

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as? RelayService.LocalBinder)?.getService() ?: return
            relayService = svc
            serviceBound = true
            svc.activeChatPeerId = currentPeer?.id
            bindServiceFlows(svc)
            refreshPeersList()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            cancelServiceFlows()
            relayService = null
            serviceBound = false
        }
    }

    private val gmailPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val email = result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME).orEmpty()
            if (email.isNotBlank()) {
                etAuthEmail.setText(email)
                if (etAuthName.text.isNullOrBlank()) {
                    etAuthName.setText(
                        email.substringBefore("@")
                            .replace('.', ' ')
                            .replace('_', ' ')
                            .split(" ")
                            .joinToString(" ") { w -> w.replaceFirstChar { it.uppercaseChar() } }
                    )
                }
            }
        }
    }

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        relayService?.triggerFindNearby()
    }

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) handlePickedAttachment(uri)
    }

    private val screenShareLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val ok = mediaEngine.startScreenShareHook(result.resultCode, result.data!!)
            Toast.makeText(
                this,
                if (ok) "Screen sharing active" else "Unable to start screen share",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        store = AppStore(this)
        ThemeManager.applyTheme(this, store.currentTheme)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        mediaEngine = MediaEngine(this)

        bindViews()
        setupAdapters()
        setupListeners()
        setupBackNavigation()

        if (store.isSignedIn) {
            showHomeScreen()
            requestRuntimePermissions()
            checkBatteryOptimization()
            startRelayAnchor()
            checkForAppUpdateSilently()
        } else {
            showAuthScreen()
        }

        updateStatusDots(RouteMode.MESH)

        intent?.getStringExtra(EXTRA_OPEN_PEER_ID)?.let { peerId ->
            if (store.isSignedIn) {
                store.getPeer(peerId)?.let { openChat(it) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_OPEN_PEER_ID)?.let { peerId ->
            store.getPeer(peerId)?.let { openChat(it) }
        }
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, RelayService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onResume() {
        super.onResume()
        val apk = pendingUpdateApk
        if (apk != null && apk.exists() && AppUpdater.canInstallPackages(this)) {
            pendingUpdateApk = null
            AppUpdater.launchApkInstaller(this, apk)
        }
    }

    override fun onStop() {
        super.onStop()
        if (serviceBound) {
            relayService?.activeChatPeerId = null
            cancelServiceFlows()
            unbindService(serviceConnection)
            serviceBound = false
        }
    }

    override fun onDestroy() {
        recordingTimerJob?.cancel()
        activeCallDialog?.dismiss()
        mediaEngine.release()
        super.onDestroy()
    }

    private fun bindViews() {
        layoutAuthScreen = findViewById(R.id.layoutAuthScreen)
        layoutPeersScreen = findViewById(R.id.layoutPeersScreen)
        layoutChatScreen = findViewById(R.id.layoutChatScreen)
        layoutEmptyPeers = findViewById(R.id.layoutEmptyPeers)
        rvPeers = findViewById(R.id.rvPeers)
        rvMessages = findViewById(R.id.rvMessages)
        tvScanStatus = findViewById(R.id.tvScanStatus)
        etAuthEmail = findViewById(R.id.etAuthEmail)
        etAuthName = findViewById(R.id.etAuthName)
        etSearchChats = findViewById(R.id.etSearchChats)
        btnClearSearch = findViewById(R.id.btnClearSearch)

        viewPeersStatusDot = findViewById(R.id.viewPeersStatusDot)
        viewChatStatusDot = findViewById(R.id.viewChatStatusDot)

        tvChatAvatar = findViewById(R.id.tvChatAvatar)
        tvChatPeerName = findViewById(R.id.tvChatPeerName)
        tvBlockedBanner = findViewById(R.id.tvBlockedBanner)
        etMessage = findViewById(R.id.etMessage)
        btnVoice = findViewById(R.id.btnVoice)
        btnSend = findViewById(R.id.btnSend)
        layoutRecordingBar = findViewById(R.id.layoutRecordingBar)
        tvRecordingTimer = findViewById(R.id.tvRecordingTimer)
    }

    private fun setupAdapters() {
        peerAdapter = PeerAdapter(
            onClick = { peer -> openChat(peer) },
            onLongClick = { peer -> showPeerQuickDialog(peer) }
        )
        rvPeers.layoutManager = LinearLayoutManager(this)
        rvPeers.adapter = peerAdapter

        chatAdapter = ChatAdapter(
            onAttachmentClick = { msg -> handleAttachmentClick(msg) }
        )
        val lm = LinearLayoutManager(this).apply { stackFromEnd = true }
        rvMessages.layoutManager = lm
        rvMessages.adapter = chatAdapter
    }

    private fun setupListeners() {
        // Gmail authentication flow
        findViewById<View>(R.id.btnPickGmailAccount).setOnClickListener { launchGmailAccountPicker() }
        findViewById<View>(R.id.btnAuthContinue).setOnClickListener { completeGmailSignIn() }

        // Theme toggle (quick dark/light switch) + full 4-theme picker
        findViewById<View>(R.id.btnThemeToggle).setOnClickListener { toggleDarkLightMode() }
        findViewById<View>(R.id.btnTheme).setOnClickListener { showThemePicker() }
        findViewById<View>(R.id.btnProfile).setOnClickListener { showProfileDialog() }
        findViewById<View>(R.id.btnFloatingToggle).setOnClickListener { toggleFloatingChatHead() }
        findViewById<View>(R.id.btnAddPeer).setOnClickListener { showAddContactDialog() }

        // Live searchable chats & contacts
        etSearchChats.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString()?.trim().orEmpty()
                btnClearSearch.visibility = if (searchQuery.isNotEmpty()) View.VISIBLE else View.GONE
                refreshPeersList()
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        btnClearSearch.setOnClickListener {
            etSearchChats.setText("")
        }

        findViewById<View>(R.id.btnFindPeers).setOnClickListener {
            tvScanStatus.visibility = View.VISIBLE
            tvScanStatus.text = "Scanning…"
            relayService?.triggerFindNearby()
            lifecycleScope.launch {
                delay(4000)
                if (tvScanStatus.text == "Scanning…") {
                    tvScanStatus.visibility = View.GONE
                }
            }
        }

        findViewById<View>(R.id.btnChatBack).setOnClickListener { closeChat() }
        findViewById<View>(R.id.btnAudioCall).setOnClickListener {
            currentPeer?.let { startLocalCall(it, isVideo = false) }
        }
        findViewById<View>(R.id.btnVideoCall).setOnClickListener {
            currentPeer?.let { startLocalCall(it, isVideo = true) }
        }
        findViewById<View>(R.id.btnChatMenu).setOnClickListener { anchor ->
            showChatOverflowMenu(anchor)
        }

        findViewById<View>(R.id.btnAttach).setOnClickListener {
            filePickerLauncher.launch(arrayOf("*/*"))
        }

        etMessage.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val hasText = !s.isNullOrBlank()
                btnSend.visibility = if (hasText && !isRecordingVoice) View.VISIBLE else View.GONE
                btnVoice.visibility = if (hasText && !isRecordingVoice) View.GONE else View.VISIBLE
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        btnSend.setOnClickListener { sendCurrentText() }
        btnVoice.setOnClickListener { toggleVoiceRecording() }
        findViewById<View>(R.id.btnCancelRecording).setOnClickListener { cancelVoiceRecording() }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (layoutChatScreen.visibility == View.VISIBLE) {
                    closeChat()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun bindServiceFlows(svc: RelayService) {
        cancelServiceFlows()

        serviceCollectJobs += lifecycleScope.launch {
            svc.activeRoute.collect { mode ->
                updateStatusDots(mode)
                FloatingChatService.updateRoute(this@MainActivity, mode)
            }
        }

        serviceCollectJobs += lifecycleScope.launch {
            svc.peerUpdates.collect {
                refreshPeersList()
            }
        }

        serviceCollectJobs += lifecycleScope.launch {
            svc.incomingMessages.collect { msg ->
                refreshPeersList()
                if (currentPeer?.id == msg.peerId) {
                    chatAdapter.addOrUpdate(msg)
                    rvMessages.scrollToPosition((chatAdapter.itemCount - 1).coerceAtLeast(0))
                }
            }
        }

        serviceCollectJobs += lifecycleScope.launch {
            svc.deliveryAcks.collect { (peerId, msgId) ->
                if (currentPeer?.id == peerId) {
                    chatAdapter.markDelivered(msgId)
                }
            }
        }

        serviceCollectJobs += lifecycleScope.launch {
            svc.scanStatus.collect { status ->
                tvScanStatus.visibility = View.VISIBLE
                tvScanStatus.text = status
            }
        }

        serviceCollectJobs += lifecycleScope.launch {
            svc.callSignals.collect { (peerId, jsonStr) ->
                handleIncomingCallSignal(peerId, jsonStr)
            }
        }
    }

    private fun cancelServiceFlows() {
        serviceCollectJobs.forEach { it.cancel() }
        serviceCollectJobs.clear()
    }

    private fun updateStatusDots(mode: RouteMode) {
        val color = ContextCompat.getColor(this, ThemeManager.routeColorRes(mode))
        val tint = ColorStateList.valueOf(color)
        viewPeersStatusDot.backgroundTintList = tint
        viewChatStatusDot.backgroundTintList = tint
    }

    private fun refreshPeersList() {
        val allPeers = store.getPeers()
        val filtered = if (searchQuery.isEmpty()) {
            allPeers
        } else {
            allPeers.filter { p ->
                p.name.contains(searchQuery, ignoreCase = true) ||
                    p.email.contains(searchQuery, ignoreCase = true) ||
                    p.id.contains(searchQuery, ignoreCase = true) ||
                    p.lastMessagePreview.contains(searchQuery, ignoreCase = true)
            }
        }
        peerAdapter.submitList(filtered)
        layoutEmptyPeers.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        rvPeers.visibility = if (filtered.isEmpty()) View.GONE else View.VISIBLE
        FloatingChatService.updateBadge(this, store.getTotalUnread())
    }

    private fun showAuthScreen() {
        layoutAuthScreen.visibility = View.VISIBLE
        layoutPeersScreen.visibility = View.GONE
        layoutChatScreen.visibility = View.GONE
    }

    private fun showHomeScreen() {
        layoutAuthScreen.visibility = View.GONE
        layoutPeersScreen.visibility = View.VISIBLE
        layoutChatScreen.visibility = View.GONE
        refreshPeersList()
    }

    private fun startRelayAnchor() {
        RelayService.start(this)
        if (store.floatingHeadEnabled && Settings.canDrawOverlays(this)) {
            FloatingChatService.show(this)
        }
    }

    private fun launchGmailAccountPicker() {
        runCatching {
            val intent = AccountManager.newChooseAccountIntent(
                null,
                null,
                arrayOf("com.google"),
                null,
                null,
                null,
                null
            )
            gmailPickerLauncher.launch(intent)
        }.onFailure {
            Toast.makeText(this, "Enter your Gmail address below", Toast.LENGTH_SHORT).show()
        }
    }

    private fun completeGmailSignIn() {
        val email = etAuthEmail.text?.toString()?.trim()?.lowercase().orEmpty()
        val name = etAuthName.text?.toString()?.trim().orEmpty()
        if (!Patterns.EMAIL_ADDRESS.matcher(email).matches() || !email.endsWith("@gmail.com")) {
            etAuthEmail.error = "Enter a valid @gmail.com address"
            return
        }
        store.signInWithGmail(email, name)
        showHomeScreen()
        requestRuntimePermissions()
        checkBatteryOptimization()
        startRelayAnchor()
        checkForAppUpdateSilently()
    }

    private fun checkForAppUpdateSilently() {
        if (updateCheckDone) return
        updateCheckDone = true
        val currentVersion = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0.0"
        }.getOrDefault("1.0.0")

        lifecycleScope.launch {
            delay(2500)
            val release = AppUpdater.checkForUpdate(currentVersion) ?: return@launch
            if (!isFinishing && !isDestroyed) {
                showUpdateAvailableDialog(release)
            }
        }
    }

    private fun showUpdateAvailableDialog(release: ReleaseInfo) {
        val sizeText = if (release.apkSizeBytes > 0) {
            String.format(Locale.US, " (%.2f MB)", release.apkSizeBytes / (1024f * 1024f))
        } else ""
        val notes = release.releaseNotes.ifBlank { "Bug fixes and performance improvements." }

        AlertDialog.Builder(this)
            .setTitle("Update available: v${release.versionName}$sizeText")
            .setMessage(notes)
            .setPositiveButton("Update now") { _, _ ->
                startApkUpdateDownload(release)
            }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun startApkUpdateDownload(release: ReleaseInfo) {
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            setPadding(48, 36, 48, 16)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Downloading v${release.versionName}…")
            .setMessage("0%")
            .setView(progressBar)
            .setCancelable(false)
            .create()
        dialog.show()

        lifecycleScope.launch {
            val apkFile = AppUpdater.downloadApk(this@MainActivity, release) { pct ->
                progressBar.progress = pct
                dialog.setMessage("$pct%")
            }
            dialog.dismiss()

            if (apkFile == null) {
                Toast.makeText(this@MainActivity, "Update download failed", Toast.LENGTH_SHORT).show()
                return@launch
            }

            if (!AppUpdater.canInstallPackages(this@MainActivity)) {
                pendingUpdateApk = apkFile
                Toast.makeText(
                    this@MainActivity,
                    "Allow installing updates to continue",
                    Toast.LENGTH_LONG
                ).show()
                AppUpdater.openInstallPermissionSettings(this@MainActivity)
            } else {
                AppUpdater.launchApkInstaller(this@MainActivity, apkFile)
            }
        }
    }

    private fun toggleDarkLightMode() {
        val next = if (store.currentTheme == AppTheme.ARCTIC) AppTheme.MIDNIGHT else AppTheme.ARCTIC
        store.currentTheme = next
        recreate()
    }

    @SuppressLint("BatteryLife")
    private fun checkBatteryOptimization() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                runCatching {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                }.onFailure {
                    runCatching {
                        startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    }
                }
            }
        }
    }

    private fun openChat(peer: Peer) {
        if (peer.id.startsWith("p2p_") && peer.address.contains(":")) {
            relayService?.connectDirectPeer(peer.address)
        }
        currentPeer = store.getPeer(peer.id) ?: peer
        relayService?.activeChatPeerId = peer.id
        store.clearUnread(peer.id)
        FloatingChatService.updateBadge(this, store.getTotalUnread())

        val displayName = currentPeer!!.name.ifBlank { currentPeer!!.id.take(8) }
        tvChatAvatar.text = displayName.firstOrNull()?.uppercaseChar()?.toString() ?: "?"
        tvChatPeerName.text = displayName
        tvBlockedBanner.visibility = if (store.isBlocked(peer.id)) View.VISIBLE else View.GONE

        val msgs = store.getMessages(peer.id)
        chatAdapter.submitList(msgs)
        if (msgs.isNotEmpty()) {
            rvMessages.scrollToPosition(msgs.size - 1)
        }

        layoutPeersScreen.visibility = View.GONE
        layoutChatScreen.visibility = View.VISIBLE
        refreshPeersList()
    }

    private fun closeChat() {
        if (isRecordingVoice) cancelVoiceRecording()
        mediaEngine.stopPlayback()
        chatAdapter.setPlayingMessage(null)
        currentPeer = null
        relayService?.activeChatPeerId = null
        layoutChatScreen.visibility = View.GONE
        layoutPeersScreen.visibility = View.VISIBLE
        refreshPeersList()
    }

    private fun sendCurrentText() {
        val peer = currentPeer ?: return
        val text = etMessage.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        if (store.isBlocked(peer.id)) {
            Toast.makeText(this, "Unblock user to send messages", Toast.LENGTH_SHORT).show()
            return
        }
        val svc = relayService ?: return
        etMessage.setText("")

        lifecycleScope.launch {
            val sent = svc.sendText(peer.id, text)
            chatAdapter.addOrUpdate(sent)
            rvMessages.scrollToPosition((chatAdapter.itemCount - 1).coerceAtLeast(0))
        }
    }

    private fun toggleVoiceRecording() {
        val peer = currentPeer ?: return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            permissionsLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            return
        }

        if (!isRecordingVoice) {
            val outFile = store.createVoiceNoteFile()
            if (mediaEngine.startVoiceNote(outFile)) {
                isRecordingVoice = true
                layoutRecordingBar.visibility = View.VISIBLE
                btnVoice.setImageResource(R.drawable.ic_stop)
                btnSend.visibility = View.GONE
                val start = System.currentTimeMillis()
                recordingTimerJob = lifecycleScope.launch {
                    while (isActive && isRecordingVoice) {
                        val sec = ((System.currentTimeMillis() - start) / 1000L).toInt()
                        tvRecordingTimer.text = String.format(Locale.US, "Recording… %02d:%02d", sec / 60, sec % 60)
                        delay(500)
                    }
                }
            }
        } else {
            isRecordingVoice = false
            recordingTimerJob?.cancel()
            layoutRecordingBar.visibility = View.GONE
            btnVoice.setImageResource(R.drawable.ic_mic)
            val result = mediaEngine.stopVoiceNote() ?: return
            val (file, _) = result
            val svc = relayService ?: return
            lifecycleScope.launch {
                val bytes = withContext(Dispatchers.IO) { file.readBytes() }
                val msg = svc.sendAttachment(
                    peerId = peer.id,
                    rawBytes = bytes,
                    type = PacketType.VOICE,
                    mimeType = "audio/mp4",
                    fileName = file.name,
                    localPath = file.absolutePath
                )
                chatAdapter.addOrUpdate(msg)
                rvMessages.scrollToPosition((chatAdapter.itemCount - 1).coerceAtLeast(0))
            }
        }
    }

    private fun cancelVoiceRecording() {
        isRecordingVoice = false
        recordingTimerJob?.cancel()
        layoutRecordingBar.visibility = View.GONE
        btnVoice.setImageResource(R.drawable.ic_mic)
        mediaEngine.cancelVoiceNote()
    }

    private fun handlePickedAttachment(uri: Uri) {
        val peer = currentPeer ?: return
        val svc = relayService ?: return
        lifecycleScope.launch {
            var tooLarge = false
            val triple = withContext(Dispatchers.IO) {
                runCatching {
                    val mime = contentResolver.getType(uri) ?: "application/octet-stream"
                    val name = queryFileName(uri) ?: "file_${System.currentTimeMillis()}"
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@runCatching null
                    if (bytes.size > MAX_ATTACHMENT_BYTES) {
                        tooLarge = true
                        return@runCatching null
                    }
                    val saved = store.saveOwnMediaFile(name, bytes)
                    val type = if (mime.startsWith("image/")) PacketType.IMAGE else PacketType.FILE
                    Triple(saved, type, Pair(name, mime))
                }.getOrNull()
            }

            if (tooLarge) {
                Toast.makeText(this@MainActivity, "File must be under 8 MB", Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (triple == null) return@launch
            val (file, type, meta) = triple
            val bytes = withContext(Dispatchers.IO) { file.readBytes() }
            val msg = svc.sendAttachment(
                peerId = peer.id,
                rawBytes = bytes,
                type = type,
                mimeType = meta.second,
                fileName = meta.first,
                localPath = file.absolutePath
            )
            chatAdapter.addOrUpdate(msg)
            rvMessages.scrollToPosition((chatAdapter.itemCount - 1).coerceAtLeast(0))
        }
    }

    private fun handleAttachmentClick(msg: ChatMessage) {
        if (msg.attachmentPath.isBlank()) return
        val file = File(msg.attachmentPath)
        if (!file.exists()) {
            Toast.makeText(this, "File unavailable", Toast.LENGTH_SHORT).show()
            return
        }

        if (msg.type == PacketType.VOICE) {
            val nowPlaying = mediaEngine.togglePlayVoiceNote(msg.attachmentPath) {
                runOnUiThread { chatAdapter.setPlayingMessage(null) }
            }
            chatAdapter.setPlayingMessage(if (nowPlaying) msg.id else null)
            return
        }

        runCatching {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, msg.mimeType.ifBlank { "*/*" })
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        }.onFailure {
            Toast.makeText(this, "No app available to open file", Toast.LENGTH_SHORT).show()
        }
    }

    private fun queryFileName(uri: Uri): String? {
        return runCatching {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && idx >= 0) cursor.getString(idx) else null
            }
        }.getOrNull()
    }

    private fun startLocalCall(peer: Peer, isVideo: Boolean) {
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (isVideo) needed.add(Manifest.permission.CAMERA)
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionsLauncher.launch(missing.toTypedArray())
            return
        }

        lifecycleScope.launch {
            val signal = JSONObject().apply {
                put("action", "invite")
                put("video", isVideo)
            }.toString()
            relayService?.sendCallSignal(peer.id, signal)
        }

        showCallDialog(peer, isVideo, incoming = false)
    }

    private fun handleIncomingCallSignal(peerId: String, jsonStr: String) {
        val obj = runCatching { JSONObject(jsonStr) }.getOrNull() ?: return
        val action = obj.optString("action")
        val isVideo = obj.optBoolean("video", false)
        val peer = store.getPeer(peerId) ?: Peer(id = peerId, name = peerId.take(8))

        when (action) {
            "invite" -> {
                AlertDialog.Builder(this)
                    .setTitle(if (isVideo) "Incoming video call" else "Incoming audio call")
                    .setMessage(peer.name)
                    .setPositiveButton("Answer") { _, _ ->
                        lifecycleScope.launch {
                            relayService?.sendCallSignal(
                                peer.id,
                                JSONObject().put("action", "accept").toString()
                            )
                        }
                        showCallDialog(peer, isVideo, incoming = true)
                    }
                    .setNegativeButton("Decline") { _, _ ->
                        lifecycleScope.launch {
                            relayService?.sendCallSignal(
                                peer.id,
                                JSONObject().put("action", "hangup").toString()
                            )
                        }
                    }
                    .show()
            }
            "hangup" -> {
                if (activeCallPeerId == peerId) {
                    mediaEngine.endCall()
                    activeCallDialog?.dismiss()
                    activeCallDialog = null
                    activeCallPeerId = null
                }
            }
        }
    }

    private fun showCallDialog(peer: Peer, isVideo: Boolean, incoming: Boolean) {
        activeCallDialog?.dismiss()
        activeCallPeerId = peer.id

        val view = LayoutInflater.from(this).inflate(R.layout.dialog_call, null)
        val tvName = view.findViewById<TextView>(R.id.tvCallPeerName)
        val tvState = view.findViewById<TextView>(R.id.tvCallState)
        val surface = view.findViewById<SurfaceView>(R.id.surfaceCallVideo)
        val btnMute = view.findViewById<ImageButton>(R.id.btnCallMute)
        val btnSpeaker = view.findViewById<ImageButton>(R.id.btnCallSpeaker)
        val btnShare = view.findViewById<ImageButton>(R.id.btnCallShare)
        val btnEnd = view.findViewById<ImageButton>(R.id.btnCallEnd)

        tvName.text = peer.name
        tvState.setText(if (incoming) R.string.call_active else R.string.call_connecting)
        surface.visibility = if (isVideo) View.VISIBLE else View.GONE

        var speakerOn = isVideo
        val remoteIp = relayService?.resolveLanAddress(peer.id) ?: peer.address.takeIf { it.contains('.') }
        mediaEngine.startAudioCall(lifecycleScope, remoteIp, speakerOn)

        val dialog = AlertDialog.Builder(this)
            .setView(view)
            .setCancelable(false)
            .create()

        btnMute.setOnClickListener {
            val next = !mediaEngine.isMuted()
            mediaEngine.setMuted(next)
            btnMute.setImageResource(if (next) R.drawable.ic_mic_off else R.drawable.ic_mic)
        }

        btnSpeaker.setOnClickListener {
            speakerOn = !speakerOn
            mediaEngine.setSpeaker(speakerOn)
            btnSpeaker.alpha = if (speakerOn) 1.0f else 0.55f
        }

        btnShare.setOnClickListener {
            requestScreenShare()
        }

        btnEnd.setOnClickListener {
            mediaEngine.endCall()
            lifecycleScope.launch {
                relayService?.sendCallSignal(
                    peer.id,
                    JSONObject().put("action", "hangup").toString()
                )
            }
            dialog.dismiss()
            activeCallDialog = null
            activeCallPeerId = null
        }

        activeCallDialog = dialog
        dialog.show()
    }

    private fun requestScreenShare() {
        val intent = mediaEngine.createScreenCaptureIntent()
        if (intent != null) {
            screenShareLauncher.launch(intent)
        }
    }

    private fun showChatOverflowMenu(anchor: View) {
        val peer = currentPeer ?: return
        val popup = PopupMenu(this, anchor)
        popup.menuInflater.inflate(R.menu.menu_chat, popup.menu)
        val blocked = store.isBlocked(peer.id)
        popup.menu.findItem(R.id.action_toggle_block)?.title =
            getString(if (blocked) R.string.menu_unblock_user else R.string.menu_block_user)

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_screen_share -> {
                    requestScreenShare()
                    true
                }
                R.id.action_floating_head -> {
                    toggleFloatingChatHead()
                    true
                }
                R.id.action_toggle_block -> {
                    val nextBlocked = !store.isBlocked(peer.id)
                    store.setBlocked(peer.id, nextBlocked)
                    tvBlockedBanner.visibility = if (nextBlocked) View.VISIBLE else View.GONE
                    refreshPeersList()
                    Toast.makeText(
                        this,
                        if (nextBlocked) "User blocked" else "User unblocked",
                        Toast.LENGTH_SHORT
                    ).show()
                    true
                }
                R.id.action_clear_chat -> {
                    store.clearChat(peer.id)
                    chatAdapter.submitList(emptyList())
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun showPeerQuickDialog(peer: Peer) {
        val blocked = store.isBlocked(peer.id)
        val options = arrayOf(
            if (blocked) "Unblock user" else "Block user",
            "Clear chat"
        )
        AlertDialog.Builder(this)
            .setTitle(peer.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        store.setBlocked(peer.id, !blocked)
                        refreshPeersList()
                    }
                    1 -> {
                        store.clearChat(peer.id)
                    }
                }
            }
            .show()
    }

    private fun showThemePicker() {
        val themes = AppTheme.values()
        val names = themes.map { it.label }.toTypedArray()
        val currentIdx = themes.indexOf(store.currentTheme).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Theme")
            .setSingleChoiceItems(names, currentIdx) { dialog, which ->
                val chosen = themes[which]
                if (chosen != store.currentTheme) {
                    store.currentTheme = chosen
                    dialog.dismiss()
                    recreate()
                } else {
                    dialog.dismiss()
                }
            }
            .show()
    }

    private fun showProfileDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_edit_profile, null)
        val l1 = view.findViewById<TextView>(R.id.tvDialogLabel1)
        val e1 = view.findViewById<EditText>(R.id.etDialogInput1)
        val l2 = view.findViewById<TextView>(R.id.tvDialogLabel2)
        val e2 = view.findViewById<EditText>(R.id.etDialogInput2)

        l1.text = "Display name"
        e1.setText(store.displayName)
        val emailLine = store.userEmail.ifBlank { "Not signed in" }
        l2.text = "Gmail: $emailLine  •  ID"
        e2.setText(store.deviceId)
        e2.isFocusable = false

        AlertDialog.Builder(this)
            .setTitle(R.string.profile_title)
            .setView(view)
            .setPositiveButton(R.string.save) { _, _ ->
                store.displayName = e1.text?.toString().orEmpty()
            }
            .setNeutralButton("Copy ID") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("AirHybrid ID", store.deviceId))
                Toast.makeText(this, "ID copied", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.sign_out) { _, _ ->
                store.signOut()
                closeChat()
                showAuthScreen()
            }
            .show()
    }

    private fun showAddContactDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_edit_profile, null)
        val l1 = view.findViewById<TextView>(R.id.tvDialogLabel1)
        val e1 = view.findViewById<EditText>(R.id.etDialogInput1)
        val l2 = view.findViewById<TextView>(R.id.tvDialogLabel2)
        val e2 = view.findViewById<EditText>(R.id.etDialogInput2)

        l1.text = "Name"
        e1.hint = "Friend"
        l2.text = "Contact ID or Gmail"
        e2.hint = "Paste ID or friend@gmail.com"

        AlertDialog.Builder(this)
            .setTitle(R.string.add_contact_title)
            .setView(view)
            .setPositiveButton(R.string.save) { _, _ ->
                val raw = e2.text?.toString()?.trim().orEmpty()
                if (raw.isNotEmpty() && raw != store.deviceId) {
                    val isEmail = Patterns.EMAIL_ADDRESS.matcher(raw).matches()
                    val id = if (isEmail) {
                        com.airhybrid.app.core.CryptoManager.sha256(raw.lowercase().toByteArray(Charsets.UTF_8))
                            .take(8).joinToString("") { "%02x".format(it) }
                    } else raw
                    if (id == store.deviceId) return@setPositiveButton
                    val name = e1.text?.toString()?.trim().orEmpty().ifEmpty {
                        if (isEmail) raw.substringBefore("@").replaceFirstChar { it.uppercaseChar() } else id.take(8)
                    }
                    val peer = Peer(
                        id = id,
                        name = name,
                        lastSeen = System.currentTimeMillis(),
                        email = if (isEmail) raw.lowercase() else ""
                    )
                    store.upsertPeer(peer)
                    refreshPeersList()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun toggleFloatingChatHead() {
        if (!Settings.canDrawOverlays(this)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            Toast.makeText(this, "Allow overlay permission for chat head", Toast.LENGTH_SHORT).show()
            return
        }
        val next = !store.floatingHeadEnabled
        store.floatingHeadEnabled = next
        if (next) {
            FloatingChatService.show(this)
            FloatingChatService.updateBadge(this, store.getTotalUnread())
            relayService?.activeRoute?.value?.let { FloatingChatService.updateRoute(this, it) }
            Toast.makeText(this, "Chat head enabled", Toast.LENGTH_SHORT).show()
        } else {
            FloatingChatService.hide(this)
            Toast.makeText(this, "Chat head disabled", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestRuntimePermissions() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
            perms.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionsLauncher.launch(missing.toTypedArray())
        }
    }

    companion object {
        const val EXTRA_OPEN_PEER_ID = "open_peer_id"
        private const val MAX_ATTACHMENT_BYTES = 8 * 1024 * 1024
    }
}
