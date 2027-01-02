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
import android.location.LocationManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.TextWatcher
import android.util.Patterns
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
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
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.airhybrid.app.core.AccountEnforcement
import com.airhybrid.app.core.AppStore
import com.airhybrid.app.core.AppTheme
import com.airhybrid.app.core.AppUpdater
import com.airhybrid.app.core.CallLogEntry
import com.airhybrid.app.core.ChannelCategory
import com.airhybrid.app.core.ChannelKind
import com.airhybrid.app.core.ChatMessage
import com.airhybrid.app.core.CommunityChannel
import com.airhybrid.app.core.CommunityHubItem
import com.airhybrid.app.core.CommunityHubRepository
import com.airhybrid.app.core.CommunityHubType
import com.airhybrid.app.core.CryptoManager
import com.airhybrid.app.core.VoiceRoomParticipant
import com.airhybrid.app.core.DiscoverUser
import com.airhybrid.app.core.DriveBackupManager
import com.airhybrid.app.core.DriveOpResult
import com.airhybrid.app.core.EnforcementAction
import com.airhybrid.app.core.FirebaseSyncManager
import com.airhybrid.app.core.ImageCacheHelper
import com.airhybrid.app.core.MediaSaveHelper
import com.airhybrid.app.core.MessageStatus
import com.airhybrid.app.core.ModerationReport
import com.airhybrid.app.core.NoteEntry
import com.airhybrid.app.core.OtpAuthManager
import com.airhybrid.app.core.PacketType
import com.airhybrid.app.core.Peer
import com.airhybrid.app.core.QrHelper
import com.airhybrid.app.core.ReleaseInfo
import com.airhybrid.app.core.RequestPrivacy
import com.airhybrid.app.core.MessageRequestEntry
import com.airhybrid.app.core.SecurityGuard
import com.airhybrid.app.core.StaffRole
import com.airhybrid.app.core.RouteMode
import com.airhybrid.app.core.StoryEntry
import com.airhybrid.app.core.UpdateCheckResult
import com.airhybrid.app.media.MediaEngine
import com.airhybrid.app.service.RelayService
import com.airhybrid.app.ui.ChatAdapter
import com.airhybrid.app.ui.DiscoverUserAdapter
import com.airhybrid.app.ui.FriendAdapter
import com.airhybrid.app.ui.FriendRequestAdapter
import com.airhybrid.app.ui.InviteFriendSheetHelper
import com.airhybrid.app.ui.NoteAdapter
import com.airhybrid.app.ui.PeerAdapter
import com.airhybrid.app.ui.ThemeManager
import com.airhybrid.app.ui.VerifiedBadgeHelper
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private enum class ChatFilter { ALL, UNREAD, ONLINE, MESH, FAVORITES, GROUPS }
    private enum class HomeTab { CHATS, COMMUNITY, REQUESTS, CALLS }
    private enum class RequestsFilter { SUGGESTIONS, YOUR_FRIENDS, FOLLOWERS, ALL_MEMBERS }

    private lateinit var store: AppStore
    private lateinit var mediaEngine: MediaEngine

    private var relayService: RelayService? = null
    private var serviceBound = false
    private var serviceCollectJobs = mutableListOf<Job>()

    // Top-level screens
    private lateinit var layoutAuthScreen: View
    private lateinit var layoutAuthStep1: View
    private lateinit var layoutAuthStep2: View
    private lateinit var layoutPeersScreen: View
    private lateinit var layoutChatScreen: View
    private lateinit var layoutProfileScreen: View

    // Auth views
    private lateinit var etAuthEmail: EditText
    private lateinit var etAuthName: EditText
    private lateinit var etAuthUsername: EditText
    private lateinit var etOtpCode: EditText
    private lateinit var tvOtpSentTo: TextView
    private lateinit var pbAuthSend: ProgressBar
    private lateinit var pbAuthVerify: ProgressBar
    private lateinit var btnAuthContinue: View
    private lateinit var btnVerifyOtp: View
    private lateinit var btnResendOtp: TextView
    private var pendingAuthEmail = ""
    private var pendingAuthName = ""
    private var pendingAuthUsername = ""
    private var resendTimerJob: Job? = null
    private var resendSecondsLeft = 0
    private var autoUidMigrationStarted = false

    // Home views
    private lateinit var tvHomeTitle: TextView
    private lateinit var btnHomeCamera: ImageButton
    private lateinit var btnHomeSearch: ImageButton
    private lateinit var viewPeersStatusDot: View
    private lateinit var etSearchChats: EditText
    private lateinit var btnClearSearch: ImageButton
    private lateinit var rvPeers: RecyclerView
    private lateinit var layoutEmptyPeers: View
    private lateinit var tvScanStatus: TextView
    private lateinit var tvNavChatsBadge: TextView
    private lateinit var tabChats: View
    private lateinit var tabCommunity: View
    private lateinit var tabRequests: View
    private lateinit var tabCalls: View
    private lateinit var pillChats: View
    private lateinit var pillCommunity: View
    private lateinit var pillRequests: View
    private lateinit var pillCalls: View
    private lateinit var labelChats: TextView
    private lateinit var labelCommunity: TextView
    private lateinit var labelRequests: TextView
    private lateinit var labelCalls: TextView
    private lateinit var tvNavRequestsBadge: TextView
    private lateinit var layoutFriendsSearchBar: View
    private lateinit var etFriendsSearch: EditText
    private lateinit var btnClearFriendsSearch: ImageButton
    private lateinit var layoutFriendsSearchResults: View
    private lateinit var tvFriendsSearchCount: TextView
    private lateinit var tvEmptyFriendsSearch: TextView
    private lateinit var rvFriendsSearchResults: RecyclerView
    private lateinit var searchDirectoryAdapter: DiscoverUserAdapter
    private lateinit var tvDiscoverTitle: TextView
    private lateinit var tvDiscoverUsersCount: TextView
    private lateinit var tvEmptyDiscoverUsers: TextView
    private lateinit var rvDiscoverUsers: RecyclerView
    private lateinit var discoverAdapter: DiscoverUserAdapter
    private lateinit var tvIncomingReqCount: TextView
    private lateinit var tvFriendRequestsSeeAll: TextView
    private lateinit var tvEmptyIncomingRequests: TextView
    private lateinit var rvIncomingRequests: RecyclerView
    private lateinit var layoutSentRequestsSection: View
    private lateinit var rvOutgoingRequests: RecyclerView
    private lateinit var incomingReqAdapter: FriendRequestAdapter
    private lateinit var outgoingReqAdapter: FriendRequestAdapter
    private lateinit var chipReqSuggestions: TextView
    private lateinit var chipReqFriends: TextView
    private lateinit var chipReqFollowers: TextView
    private lateinit var chipReqAllMembers: TextView
    private lateinit var layoutSectionFriendRequests: View
    private lateinit var layoutSectionFollowers: View
    private lateinit var layoutSectionMessageRequests: View
    private lateinit var layoutSectionDiscover: View
    private lateinit var layoutSectionFriends: View
    private lateinit var tvFollowersCount: TextView
    private lateinit var tvEmptyFollowers: TextView
    private lateinit var rvFollowers: RecyclerView
    private lateinit var followersAdapter: FriendRequestAdapter
    private lateinit var tvMsgRequestsCount: TextView
    private lateinit var tvEmptyMsgRequests: TextView
    private lateinit var rvMessageRequests: RecyclerView
    private lateinit var messageReqAdapter: FriendRequestAdapter
    private lateinit var tvFriendsCountHeader: TextView
    private lateinit var tvFriendsActiveCount: TextView
    private lateinit var tvEmptyFriends: TextView
    private lateinit var rvFriendsList: RecyclerView
    private lateinit var friendsListAdapter: FriendAdapter
    private var currentReqFilter: RequestsFilter = RequestsFilter.SUGGESTIONS
    private var showAllFriendRequests = false
    private var friendsSearchQuery = ""
    private var friendsSearchJob: Job? = null
    private var latestMsgRequestPreviews: Map<String, String> = emptyMap()
    private var lastUpdateLaterAtMs = 0L
    private var updateCheckInFlight = false
    private lateinit var chipAll: TextView
    private lateinit var chipUnread: TextView
    private lateinit var chipOnline: TextView
    private lateinit var chipMesh: TextView
    private lateinit var chipFavorites: TextView
    private lateinit var chipGroups: TextView
    private lateinit var rvNotesStrip: RecyclerView
    private lateinit var noteAdapter: NoteAdapter
    private lateinit var tvCallLogsContent: TextView
    private lateinit var tvSettingBackupSub: TextView

    // Chat views
    private lateinit var rvMessages: RecyclerView
    private lateinit var layoutPinnedBanner: View
    private lateinit var tvPinnedText: TextView
    private lateinit var layoutQuickWave: View
    private lateinit var layoutTypingIndicator: View
    private lateinit var tvTypingDot1: TextView
    private lateinit var tvTypingDot2: TextView
    private lateinit var tvTypingDot3: TextView
    private lateinit var layoutReplyBar: View
    private lateinit var tvReplyBarText: TextView
    private var pendingReplyMsg: ChatMessage? = null
    private var typingDotJob: Job? = null
    private var lastTypingSentMs = 0L
    private var pendingTranscribeMsg: ChatMessage? = null
    private lateinit var tvChatAvatar: TextView
    private lateinit var ivChatAvatar: android.widget.ImageView
    private lateinit var tvChatPeerName: TextView
    private lateinit var tvChatSubtitle: TextView
    private lateinit var viewChatStatusDot: View
    private lateinit var tvBlockedBanner: TextView
    private lateinit var tvRequestGateBanner: TextView
    private lateinit var layoutChatInputRow: View
    private lateinit var etMessage: EditText
    private lateinit var btnVoice: ImageButton
    private lateinit var btnChatDictate: ImageButton
    private lateinit var btnSend: ImageButton
    private lateinit var layoutRecordingBar: View
    private lateinit var tvRecordingTimer: TextView
    private lateinit var chatDictationHelper: com.airhybrid.app.core.VoiceDictationHelper

    // Contact Info Screen views
    private lateinit var layoutContactInfoScreen: View
    private lateinit var tvContactInfoAvatar: TextView
    private lateinit var ivContactInfoAvatar: android.widget.ImageView
    private lateinit var viewContactInfoDot: View
    private lateinit var tvContactInfoName: TextView
    private lateinit var tvContactInfoHandle: TextView
    private lateinit var tvContactInfoRoute: TextView
    private lateinit var tvInfoNicknameSub: TextView
    private lateinit var tvInfoMediaSub: TextView
    private lateinit var tvInfoDisappearSub: TextView
    private lateinit var tvInfoBlockLabel: TextView
    private lateinit var rowInfoAdminMod: View
    private lateinit var tvSettingUpdatesSub: TextView
    private lateinit var rowSettingAdminDashboard: View
    private lateinit var tvSettingAdminSub: TextView

    // Suspension lock overlay
    private lateinit var layoutSuspendedLock: View
    private lateinit var tvSuspendedTitle: TextView
    private lateinit var tvSuspendedMessage: TextView
    private lateinit var tvSuspendedDetails: TextView

    // Authentic Discord 2-Column Community Hub
    private lateinit var layoutHomeTopBar: View
    private lateinit var pillDiscordHomeActive: View
    private lateinit var btnDiscordHome: TextView
    private lateinit var containerDiscordServerRail: android.widget.LinearLayout
    private lateinit var panelDiscordRightMain: View
    private lateinit var layoutDiscordServerPanel: View
    private lateinit var tvDiscordServerName: TextView
    private lateinit var etDiscordChannelSearch: EditText
    private lateinit var containerDiscordChannelTree: android.widget.LinearLayout
    private lateinit var layoutDiscordMessagesPanel: View
    private lateinit var btnDiscordMsgRequests: TextView
    private lateinit var etDiscordMsgSearch: EditText
    private lateinit var chipHubAll: TextView
    private lateinit var chipHubChannels: TextView
    private lateinit var chipHubGroups: TextView
    private lateinit var containerCommunityHubs: android.widget.LinearLayout
    private lateinit var tvCommMiniAvatar: TextView
    private lateinit var ivCommMiniAvatar: android.widget.ImageView
    private lateinit var tvCommMiniName: TextView
    private lateinit var tvCommMiniSub: TextView
    private lateinit var btnCommunityAnonymous: TextView
    private lateinit var btnFabNewChat: ImageButton

    private var hubFilterType: CommunityHubType? = null
    private var allHubItems: List<CommunityHubItem> = emptyList()
    private var discordSelectedServerId: String? = CommunityHubItem.GLOBAL_SERVER_ID
    private var discordPreviewChannels: List<CommunityChannel> =
        CommunityHubRepository.defaultChannelsForSeed(CommunityHubItem.GLOBAL_SERVER_ID)
    private var discordVoiceParticipantsByChannel: Map<String, List<VoiceRoomParticipant>> = emptyMap()
    private var discordActiveVoiceServers: Set<String> = emptySet()
    private var discordCategoryExpanded = mutableMapOf(
        ChannelCategory.WELCOME to true,
        ChannelCategory.ENTRANCE to true,
        ChannelCategory.CHAT to true,
        ChannelCategory.VOICE to true
    )
    private var discordChannelQuery: String = ""
    private var discordMsgQuery: String = ""

    // App Lock views
    private lateinit var layoutAppLockScreen: View
    private lateinit var etAppLockPin: EditText
    private var lastBackgroundAtMs = 0L
    private var appUnlocked = false

    // Profile views
    private lateinit var tvProfileStatusBubble: TextView
    private lateinit var tvProfileBioBody: TextView
    private lateinit var tvProfileAvatar: TextView
    private lateinit var ivProfileAvatar: android.widget.ImageView
    private lateinit var tvProfileName: TextView
    private lateinit var tvProfileUsername: TextView
    private lateinit var tvSettingNetworkSub: TextView
    private lateinit var tvSettingDeviceSub: TextView
    private lateinit var tvSettingAccountSub: TextView

    // In-app mini call bar (NOT FloatingChatService)
    private lateinit var layoutMiniCallBar: View
    private lateinit var tvMiniCallLabel: TextView
    private var incomingCallDialog: AlertDialog? = null
    private var incomingCallPeerId: String? = null
    private var pendingSaveImage: Pair<File, String>? = null
    private var pendingAvatarCamUri: Uri? = null

    private lateinit var peerAdapter: PeerAdapter
    private lateinit var chatAdapter: ChatAdapter

    private var currentFilter = ChatFilter.ALL
    private var currentTab = HomeTab.CHATS
    private var searchQuery = ""
    private var currentPeer: Peer? = null
    private var currentConversationKey: String? = null
    private var chatMessagesJob: Job? = null
    private var peersFlowJob: Job? = null
    private var isRecordingVoice = false
    private var isVoiceLocked = false
    private var recordingTimerJob: Job? = null
    private var voiceProgressJob: Job? = null
    private var radioPromptedOnce = false
    private var pendingUpdateApk: File? = null
    private var offlineQuickShareDialog: BottomSheetDialog? = null
    private var offlineEnablePendingSettings = false
    private var offlineSheetDismissedThisSession = false

    private val storyViewerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            if (result.data?.getBooleanExtra(StoryViewerActivity.EXTRA_OPEN_ADD_STORY, false) == true) {
                storyComposerLauncher.launch(Intent(this, StoryComposerActivity::class.java))
                return@registerForActivityResult
            }
            val peerKey = result.data?.getStringExtra(StoryViewerActivity.EXTRA_REPLY_PEER_KEY).orEmpty()
            val text = result.data?.getStringExtra(StoryViewerActivity.EXTRA_REPLY_TEXT).orEmpty()
            if (peerKey.isNotBlank() && text.isNotBlank()) {
                val svc = relayService
                if (svc != null) {
                    lifecycleScope.launch { svc.sendText(peerKey, text) }
                }
            }
        }
        renderNotesStrip(store.getActiveNotes())
        refreshPeersList()
    }

    private val driveRestoreConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val pickedEmail = res.data?.getStringExtra(android.accounts.AccountManager.KEY_ACCOUNT_NAME).orEmpty().trim()
        if (pickedEmail.contains("@")) {
            store.driveAccountEmail = pickedEmail
        }
        if (res.resultCode == Activity.RESULT_OK) {
            store.driveBackupConnected = true
            runPostLoginDriveRestore(isRetryAfterConsent = true)
        } else {
            finishPostLoginFlow(offerBackupSetup = true)
        }
    }

    private val noteComposerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val jsonStr = result.data?.getStringExtra(NoteComposerActivity.EXTRA_NOTE_JSON).orEmpty()
            val note = jsonStr.takeIf { it.isNotBlank() }?.let {
                runCatching { NoteEntry.fromJson(JSONObject(it)) }.getOrNull()
            }
            if (note != null) {
                lifecycleScope.launch { relayService?.broadcastNoteOnlineOnly(note) }
            }
            renderNotesStrip(store.getActiveNotes())
        }
    }

    private val storyComposerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val jsonStr = result.data?.getStringExtra(StoryComposerActivity.EXTRA_STORY_JSON).orEmpty()
            val story = jsonStr.takeIf { it.isNotBlank() }?.let {
                runCatching { StoryEntry.fromJson(JSONObject(it)) }.getOrNull()
            }
            if (story != null) {
                lifecycleScope.launch { relayService?.broadcastStoryOnlineOnly(story) }
            }
            renderNotesStrip(store.getActiveNotes())
            refreshPeersList()
        }
    }

    private val customWallpaperLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        if (uri != null) saveCustomWallpaperFromUri(uri)
    }

    private val deviceUnlockLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            appUnlocked = true
            layoutAppLockScreen.visibility = View.GONE
            etAppLockPin.setText("")
        }
    }

    private val transcribeLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val msg = pendingTranscribeMsg
        pendingTranscribeMsg = null
        if (result.resultCode == Activity.RESULT_OK && msg != null) {
            val matches = result.data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)
            val text = matches?.firstOrNull().orEmpty()
            if (text.isNotBlank()) {
                store.setMessageTranscript(msg.peerId, msg.id, "“$text”")
            }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as? RelayService.LocalBinder)?.getService() ?: return
            relayService = svc
            serviceBound = true
            svc.activeChatPeerId = currentConversationKey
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
                if (etAuthUsername.text.isNullOrBlank()) {
                    etAuthUsername.setText(
                        email.substringBefore("@").lowercase().replace(Regex("[^a-z0-9._]"), "")
                    )
                }
            }
        }
    }

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        if (offlineEnablePendingSettings) {
            offlineEnablePendingSettings = false
            completeOfflineModeActivation()
        } else if (store.offlineModeEnabled) {
            relayService?.triggerFindNearby()
        }
    }

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) handlePickedAttachment(uri)
    }

    private val avatarGalleryLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        if (uri != null) saveAvatarFromUri(uri)
    }

    private val avatarCameraLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success ->
        val uri = pendingAvatarCamUri
        pendingAvatarCamUri = null
        if (success && uri != null) saveAvatarFromUri(uri)
    }

    private val legacySavePermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val pair = pendingSaveImage
        pendingSaveImage = null
        if (granted && pair != null) {
            val ok = MediaSaveHelper.saveImageToGallery(this, pair.first, pair.second)
            Toast.makeText(
                this,
                if (ok) "Saved to Gallery" else "Failed to save image",
                Toast.LENGTH_SHORT
            ).show()
        } else if (!granted) {
            Toast.makeText(this, "Storage permission required to save", Toast.LENGTH_SHORT).show()
        }
    }

    private val cameraLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        // Camera shortcut opens system camera cleanly without heavy CameraX dependency
    }

    private val dictatePermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            chatDictationHelper.start()
        } else {
            Toast.makeText(this, "Microphone permission is needed for Voice-to-Text", Toast.LENGTH_SHORT).show()
        }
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
        if (!SecurityGuard.verifyAppIntegrity(this)) {
            Toast.makeText(this, "App integrity check failed. Install official AM Air sms APK.", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        store = AppStore.getInstance(this)
        store.runStartupMigrationIfNeeded()
        if (store.blockScreenshots) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }
        ThemeManager.applyTheme(this, store.currentTheme)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        mediaEngine = MediaEngine(this)

        bindViews()
        setupAdapters()
        setupListeners()
        setupBackNavigation()
        observeStorePeers()

        if (store.isSignedIn) {
            showHomeScreen()
            if (store.appLockEnabled) {
                showAppLockOverlay()
            } else {
                appUnlocked = true
            }
            // ZERO startup permission/toggle popups: Firebase + MQTT + Cloudflare TURN initialize silently
            FirebaseSyncManager.fetchAndRegisterFcmToken(this, store)
            startRelayAnchor()
            checkForAppUpdateSilently()
        } else {
            showAuthScreen()
        }

        updateStatusDots(RouteMode.ONLINE)
        handleOpenChatIntent(intent)
        if (intent?.data == null && store.isSignedIn && store.pendingInviteCode.isNotBlank()) {
            resolveAndOpenPendingInvite(store.pendingInviteCode)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOpenChatIntent(intent)
    }

    private fun handleOpenChatIntent(intent: Intent?) {
        val dataUri = intent?.data
        if (dataUri != null && dataUri.scheme.equals("amairsms", true) && dataUri.host.equals("join", true)) {
            intent.data = null
            val rawLink = dataUri.toString()
            if (!store.isSignedIn) {
                store.pendingInviteCode = rawLink
                Toast.makeText(this, "Sign in to join invited AM Air community", Toast.LENGTH_LONG).show()
                return
            }
            resolveAndOpenPendingInvite(rawLink)
            return
        }
        val openTab = intent?.getStringExtra(EXTRA_OPEN_TAB)?.takeIf { it.isNotBlank() }
        if (openTab != null) {
            intent.removeExtra(EXTRA_OPEN_TAB)
            if (store.isSignedIn && openTab == "requests") {
                showHomeScreen()
                selectTab(HomeTab.REQUESTS)
            }
        }
        val rawId = intent?.getStringExtra(EXTRA_OPEN_PEER_ID)?.takeIf { it.isNotBlank() } ?: return
        intent.removeExtra(EXTRA_OPEN_PEER_ID)
        if (!store.isSignedIn) return
        val convKey = store.resolveConversationKey(rawId)
        val peer = store.getPeerByAnyId(convKey) ?: store.getPeerByAnyId(rawId)
        if (peer != null) {
            openChat(peer)
        } else {
            openChat(Peer(id = rawId, name = rawId.take(16), isAccepted = true))
        }
    }

    private fun resolveAndOpenPendingInvite(rawLink: String) {
        if (rawLink.isBlank() || !store.isSignedIn) return
        lifecycleScope.launch {
            val res = CommunityHubRepository.joinByInviteOrDeepLink(this@MainActivity, store, rawLink)
            store.pendingInviteCode = ""
            if (res == null) {
                Toast.makeText(this@MainActivity, "Invite link expired or restricted", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val (hub, chId, isVoiceLink) = res
            showHomeScreen()
            selectTab(HomeTab.COMMUNITY)
            if (isVoiceLink && chId.isNotBlank()) {
                VoiceRoomActivity.start(this@MainActivity, hub.id, chId, chId)
            } else if (hub.type == CommunityHubType.SERVER) {
                selectDiscordServer(hub.id)
                if (chId.isNotBlank()) {
                    CommunityActivity.start(this@MainActivity, hub.id, chId, autoJoinVoice = false)
                }
            } else {
                CommunityActivity.start(this@MainActivity, hub.id, chId, autoJoinVoice = false)
            }
        }
    }

    private fun observeStorePeers() {
        peersFlowJob?.cancel()
        peersFlowJob = lifecycleScope.launch {
            store.peersFlow.collect {
                if (store.isSignedIn) {
                    refreshPeersList()
                    refreshFriendsSection()
                    refreshDiscoverDirectory(store.getDiscoverUsers())
                    val convKey = currentConversationKey
                    if (convKey != null) {
                        val refreshed = store.getPeerByAnyId(convKey)
                        if (refreshed != null) {
                            currentPeer = refreshed
                            renderPeerAvatarInto(refreshed, tvChatAvatar, ivChatAvatar)
                            bindPeerNameWithBadge(tvChatPeerName, refreshed, convKey)
                            updateChatGateState(refreshed, convKey)
                        }
                    }
                }
            }
        }
        lifecycleScope.launch {
            store.discoverUsersFlow.collect {
                store.healPeerDisplayNamesFromCache()
                refreshPeersList()
                refreshFriendsSection()
                refreshDiscoverDirectory(it)
                if (friendsSearchQuery.isNotBlank()) {
                    renderFriendsSearchResults(friendsSearchQuery, it)
                }
            }
        }
        lifecycleScope.launch {
            store.incomingRequestsFlow.collect { list ->
                renderFriendRequestsSection(list)
                updateRequestsBadgeCount()
                refreshDiscoverDirectory(store.getDiscoverUsers())
            }
        }
        lifecycleScope.launch {
            store.followersFlow.collect { list ->
                followersAdapter.submitList(list)
                val count = list.size
                tvFollowersCount.text = count.toString()
                tvEmptyFollowers.visibility = if (count == 0) View.VISIBLE else View.GONE
                rvFollowers.visibility = if (count == 0) View.GONE else View.VISIBLE
                refreshDiscoverDirectory(store.getDiscoverUsers())
            }
        }
        lifecycleScope.launch {
            store.followingKeysFlow.collect {
                followersAdapter.submitList(store.getFollowers())
                refreshDiscoverDirectory(store.getDiscoverUsers())
                if (friendsSearchQuery.isNotBlank()) {
                    renderFriendsSearchResults(friendsSearchQuery, store.getDiscoverUsers())
                }
            }
        }
        lifecycleScope.launch {
            store.messageRequestsFlow.collect { list ->
                latestMsgRequestPreviews = list.associate { it.id to it.preview }
                val mapped = list.map { m ->
                    com.airhybrid.app.core.FriendRequestEntry(
                        id = m.id,
                        peerId = m.peerId,
                        userId = m.userId,
                        name = m.displayTitle(),
                        username = m.username,
                        avatarPath = m.avatarPath,
                        timestamp = m.timestamp,
                        isIncoming = true,
                        route = RouteMode.ONLINE
                    )
                }
                messageReqAdapter.submitList(mapped)
                val count = mapped.size
                tvMsgRequestsCount.text = count.toString()
                tvEmptyMsgRequests.visibility = if (count == 0) View.VISIBLE else View.GONE
                rvMessageRequests.visibility = if (count == 0) View.GONE else View.VISIBLE
                updateRequestsBadgeCount()
            }
        }
        lifecycleScope.launch {
            store.outgoingRequestsFlow.collect { list ->
                outgoingReqAdapter.submitList(list)
                layoutSentRequestsSection.visibility =
                    if (list.isEmpty() || currentReqFilter != RequestsFilter.SUGGESTIONS) {
                        View.GONE
                    } else {
                        View.VISIBLE
                    }
                refreshDiscoverDirectory(store.getDiscoverUsers())
                if (friendsSearchQuery.isNotBlank()) {
                    renderFriendsSearchResults(friendsSearchQuery, store.getDiscoverUsers())
                }
            }
        }
        lifecycleScope.launch {
            store.notesFlow.collect { renderNotesStrip(it) }
        }
        lifecycleScope.launch {
            store.storiesFlow.collect {
                renderNotesStrip(store.getActiveNotes())
                refreshPeersList()
            }
        }
        lifecycleScope.launch {
            CommunityHubRepository.communitiesFlow.collect { list ->
                allHubItems = list
                val servers = list.filter { it.type == CommunityHubType.SERVER }
                if (discordSelectedServerId != null && servers.none { it.id == discordSelectedServerId }) {
                    discordSelectedServerId = servers.firstOrNull()?.id
                    discordSelectedServerId?.let {
                        CommunityHubRepository.listenCommunityChannels(this@MainActivity, it)
                    }
                }
                renderDiscordCommunityUi()
            }
        }
        lifecycleScope.launch {
            CommunityHubRepository.channelsFlow.collect { chList ->
                discordPreviewChannels = chList
                renderDiscordRightPanel()
            }
        }
        lifecycleScope.launch {
            CommunityHubRepository.voiceParticipantsByChannelFlow.collect { map ->
                discordVoiceParticipantsByChannel = map
                renderDiscordRightPanel()
            }
        }
        lifecycleScope.launch {
            CommunityHubRepository.activeVoiceServersFlow.collect { set ->
                discordActiveVoiceServers = set
                renderDiscordServerRail()
            }
        }
        lifecycleScope.launch {
            store.myEnforcementFlow.collect { enf -> updateSuspensionLockUi(enf) }
        }
        lifecycleScope.launch {
            store.pendingWarningsFlow.collect { list ->
                val w = list.firstOrNull() ?: return@collect
                store.consumePendingWarning(w.id)
                if (!isFinishing && store.isSignedIn) {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("⚠️ Official Warning from AM Air Admin")
                        .setMessage(
                            "Reason: ${w.reason}\n\n" +
                                "Issued by: ${w.actorRole.badge} (@${w.actorUsername})\n" +
                                "Repeated violations may lead to account suspension or permanent ban."
                        )
                        .setPositiveButton("I Understand", null)
                        .show()
                }
            }
        }
        lifecycleScope.launch {
            store.staffRosterFlow.collect {
                refreshOwnProfileRoleUi()
                if (store.isSignedIn && ::peerAdapter.isInitialized) {
                    refreshPeersList()
                    refreshFriendsSection()
                    refreshDiscoverDirectory(store.getDiscoverUsers())
                    if (friendsSearchQuery.isNotBlank()) renderFriendsSearchResults(friendsSearchQuery, store.getDiscoverUsers())
                    renderFriendRequestsSection(store.getIncomingRequests())
                    followersAdapter.submitList(store.getFollowers())
                    outgoingReqAdapter.submitList(store.getOutgoingRequests())
                    renderCallLogs()
                    val activePeer = currentPeer
                    val activeConvKey = currentConversationKey
                    if (activePeer != null && activeConvKey != null && ::tvChatPeerName.isInitialized) {
                        bindPeerNameWithBadge(tvChatPeerName, activePeer, activeConvKey)
                    }
                    if (activePeer != null && ::layoutContactInfoScreen.isInitialized &&
                        layoutContactInfoScreen.visibility == View.VISIBLE
                    ) {
                        bindPeerNameWithBadge(tvContactInfoName, activePeer)
                    }
                }
            }
        }
        lifecycleScope.launch {
            store.verifiedGrantsFlow.collect {
                refreshOwnProfileRoleUi()
                if (store.isSignedIn && ::peerAdapter.isInitialized) {
                    refreshPeersList()
                    refreshFriendsSection()
                    refreshDiscoverDirectory(store.getDiscoverUsers())
                    if (friendsSearchQuery.isNotBlank()) renderFriendsSearchResults(friendsSearchQuery, store.getDiscoverUsers())
                    renderFriendRequestsSection(store.getIncomingRequests())
                    followersAdapter.submitList(store.getFollowers())
                    outgoingReqAdapter.submitList(store.getOutgoingRequests())
                    renderCallLogs()
                    val activePeer = currentPeer
                    val activeConvKey = currentConversationKey
                    if (activePeer != null && activeConvKey != null && ::tvChatPeerName.isInitialized) {
                        bindPeerNameWithBadge(tvChatPeerName, activePeer, activeConvKey)
                    }
                    if (activePeer != null && ::layoutContactInfoScreen.isInitialized &&
                        layoutContactInfoScreen.visibility == View.VISIBLE
                    ) {
                        bindPeerNameWithBadge(tvContactInfoName, activePeer)
                    }
                }
            }
        }
    }

    private fun setHubFilter(type: CommunityHubType?) {
        hubFilterType = type
        listOf(
            chipHubAll to null,
            chipHubChannels to CommunityHubType.CHANNEL,
            chipHubGroups to CommunityHubType.GROUP
        ).forEach { (tv, t) ->
            val sel = t == type
            tv.setBackgroundResource(if (sel) R.drawable.bg_chip_active else R.drawable.bg_chip_inactive)
            tv.backgroundTintList = ColorStateList.valueOf(
                android.graphics.Color.parseColor(if (sel) "#5865F2" else "#1E1F22")
            )
            tv.setTextColor(android.graphics.Color.parseColor(if (sel) "#FFFFFF" else "#B5BAC1"))
        }
        renderDiscordMessagesList()
    }

    private fun renderDiscordCommunityUi() {
        renderDiscordServerRail()
        renderDiscordRightPanel()
        refreshCommunityBottomBar()
    }

    private fun refreshCommunityBottomBar() {
        if (!::tvCommMiniName.isInitialized) return
        val anon = store.communityAnonymousMode
        tvCommMiniAvatar.text = if (anon) "🎭" else com.airhybrid.app.core.DisplayNameUtils.avatarInitial(store.displayName, store.username)
        if (anon) {
            ivCommMiniAvatar.visibility = View.GONE
            tvCommMiniAvatar.visibility = View.VISIBLE
            tvCommMiniName.text = store.anonAlias()
            tvCommMiniSub.text = "🎭 Anonymous Mode ON"
            btnCommunityAnonymous.backgroundTintList = ColorStateList.valueOf(android.graphics.Color.parseColor("#5865F2"))
            btnCommunityAnonymous.setTextColor(android.graphics.Color.WHITE)
        } else {
            ImageCacheHelper.loadFileAsync(ivCommMiniAvatar, tvCommMiniAvatar, store.profileAvatarPath, 96, 96)
            tvCommMiniName.text = store.displayName
            tvCommMiniSub.text = "@${store.username} • Online"
            btnCommunityAnonymous.backgroundTintList = ColorStateList.valueOf(android.graphics.Color.parseColor("#2B2D31"))
            btnCommunityAnonymous.setTextColor(android.graphics.Color.parseColor("#E2E8F0"))
        }
    }

    private fun makeDiscordPanelBg(): android.graphics.drawable.GradientDrawable {
        val r = 16f * resources.displayMetrics.density
        return android.graphics.drawable.GradientDrawable().apply {
            setColor(android.graphics.Color.parseColor("#2B2D31"))
            cornerRadii = floatArrayOf(r, r, 0f, 0f, 0f, 0f, 0f, 0f)
        }
    }

    private fun selectDiscordHomeMode() {
        discordSelectedServerId = null
        renderDiscordCommunityUi()
    }

    private fun selectDiscordServer(serverId: String) {
        discordSelectedServerId = serverId
        discordChannelQuery = ""
        getSharedPreferences("am_hub_read", Context.MODE_PRIVATE)
            .edit().putLong("srv_$serverId", System.currentTimeMillis()).apply()
        if (::etDiscordChannelSearch.isInitialized) etDiscordChannelSearch.setText("")
        discordPreviewChannels = CommunityHubRepository.defaultChannelsForSeed(serverId)
        CommunityHubRepository.listenCommunityChannels(this, serverId)
        renderDiscordCommunityUi()
    }

    private fun renderDiscordServerRail() {
        if (!::containerDiscordServerRail.isInitialized || !::btnDiscordHome.isInitialized) return
        val density = resources.displayMetrics.density
        val homeActive = discordSelectedServerId == null

        pillDiscordHomeActive.visibility = if (homeActive) View.VISIBLE else View.GONE
        btnDiscordHome.background = android.graphics.drawable.GradientDrawable().apply {
            setColor(android.graphics.Color.parseColor(if (homeActive) "#5865F2" else "#313338"))
            cornerRadius = (if (homeActive) 15f else 24f) * density
        }

        containerDiscordServerRail.removeAllViews()
        val servers = allHubItems.filter { it.type == CommunityHubType.SERVER }
        servers.forEach { srv ->
            val selected = srv.id == discordSelectedServerId
            val isPinnedGlobal = srv.pinned || srv.id == CommunityHubItem.GLOBAL_SERVER_ID
            val hasVoice = discordActiveVoiceServers.contains(srv.id)

            val rowFrame = android.widget.FrameLayout(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    (56 * density).toInt()
                )
                setOnClickListener { selectDiscordServer(srv.id) }
            }

            if (selected) {
                val pill = View(this).apply {
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(android.graphics.Color.WHITE)
                        val pr = 4f * density
                        cornerRadii = floatArrayOf(0f, 0f, pr, pr, pr, pr, 0f, 0f)
                    }
                    layoutParams = android.widget.FrameLayout.LayoutParams(
                        (4 * density).toInt(),
                        (36 * density).toInt(),
                        android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START
                    )
                }
                rowFrame.addView(pill)
            }

            val iconBgColor = when {
                selected -> "#5865F2"
                isPinnedGlobal -> "#23A55A"
                else -> "#313338"
            }
            val iconTv = TextView(this).apply {
                text = srv.iconEmoji.ifBlank { srv.name.take(1).uppercase() }
                gravity = android.view.Gravity.CENTER
                textSize = 21f
                setTextColor(android.graphics.Color.WHITE)
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(android.graphics.Color.parseColor(iconBgColor))
                    cornerRadius = (if (selected) 15f else 24f) * density
                }
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    (48 * density).toInt(),
                    (48 * density).toInt(),
                    android.view.Gravity.CENTER
                )
            }
            rowFrame.addView(iconTv)

            if (hasVoice) {
                val voiceBadge = TextView(this).apply {
                    text = "🔊"
                    textSize = 9f
                    gravity = android.view.Gravity.CENTER
                    setTextColor(android.graphics.Color.WHITE)
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(android.graphics.Color.parseColor("#1E1F22"))
                        setStroke((2 * density).toInt(), android.graphics.Color.parseColor("#23A55A"))
                        cornerRadius = 99f * density
                    }
                    layoutParams = android.widget.FrameLayout.LayoutParams(
                        (20 * density).toInt(),
                        (20 * density).toInt(),
                        android.view.Gravity.TOP or android.view.Gravity.END
                    ).apply {
                        topMargin = (2 * density).toInt()
                        marginEnd = (6 * density).toInt()
                    }
                }
                rowFrame.addView(voiceBadge)
            }

            val seenAt = getSharedPreferences("am_hub_read", Context.MODE_PRIVATE)
                .getLong("srv_${srv.id}", 0L)
            val unreadCnt = if (!selected && srv.lastActivityMs > seenAt) 1 else 0
            if (unreadCnt > 0 || srv.verified) {
                val badge = TextView(this).apply {
                    text = if (unreadCnt > 0) unreadCnt.toString() else "✓"
                    textSize = 9.5f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    gravity = android.view.Gravity.CENTER
                    setTextColor(android.graphics.Color.WHITE)
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(android.graphics.Color.parseColor(if (unreadCnt > 0) "#DA373C" else "#1877F2"))
                        setStroke((2 * density).toInt(), android.graphics.Color.parseColor("#1E1F22"))
                        cornerRadius = 99f * density
                    }
                    layoutParams = android.widget.FrameLayout.LayoutParams(
                        (18 * density).toInt(),
                        (18 * density).toInt(),
                        android.view.Gravity.BOTTOM or android.view.Gravity.END
                    ).apply {
                        bottomMargin = (2 * density).toInt()
                        marginEnd = (6 * density).toInt()
                    }
                }
                rowFrame.addView(badge)
            }

            containerDiscordServerRail.addView(rowFrame)
        }
    }

    private fun renderDiscordRightPanel() {
        if (!::layoutDiscordServerPanel.isInitialized || !::layoutDiscordMessagesPanel.isInitialized) return
        val serverId = discordSelectedServerId
        val selectedServer = if (serverId != null) {
            allHubItems.firstOrNull { it.id == serverId && it.type == CommunityHubType.SERVER }
        } else null

        if (selectedServer == null) {
            layoutDiscordServerPanel.visibility = View.GONE
            layoutDiscordMessagesPanel.visibility = View.VISIBLE
            renderDiscordMessagesList()
        } else {
            layoutDiscordMessagesPanel.visibility = View.GONE
            layoutDiscordServerPanel.visibility = View.VISIBLE
            renderDiscordServerChannelTree(selectedServer)
        }
    }

    private fun renderDiscordServerChannelTree(server: CommunityHubItem) {
        if (!::tvDiscordServerName.isInitialized || !::containerDiscordChannelTree.isInitialized) return
        val density = resources.displayMetrics.density
        val badgeRole = if (server.verified) StaffRole.ADMIN else StaffRole.USER
        val crownPrefix = if (server.pinned || server.id == CommunityHubItem.GLOBAL_SERVER_ID) "👑 " else ""
        VerifiedBadgeHelper.bindNameWithBadge(tvDiscordServerName, "$crownPrefix${server.name}", badgeRole)

        containerDiscordChannelTree.removeAllViews()
        val query = discordChannelQuery.trim().lowercase()
        val myHubRole = server.roleFor(store.username, store.userId, store)
        val channelsList = discordPreviewChannels.ifEmpty {
            CommunityHubRepository.defaultChannelsForSeed(server.id)
        }

        val customCats = server.customCategories

        fun renderCatGroup(
            headerTitle: String,
            catEnum: ChannelCategory,
            customTitle: String?,
            rawCatChannels: List<CommunityChannel>,
            defaultKind: ChannelKind
        ) {
            val filteredChannels = if (query.isEmpty()) rawCatChannels else {
                rawCatChannels.filter { it.name.contains(query, ignoreCase = true) }
            }
            if (filteredChannels.isEmpty() && query.isNotEmpty()) return
            if (filteredChannels.isEmpty() && myHubRole.rank < StaffRole.ADMIN.rank) return

            val expanded = if (query.isNotEmpty()) true else (discordCategoryExpanded[catEnum] != false)
            val catRow = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding((8 * density).toInt(), (14 * density).toInt(), (8 * density).toInt(), (6 * density).toInt())
                setOnClickListener {
                    discordCategoryExpanded[catEnum] = !expanded
                    renderDiscordServerChannelTree(server)
                }
                setOnLongClickListener {
                    if (myHubRole.rank >= StaffRole.ADMIN.rank) {
                        showDiscordCategoryQuickDialog(server, catEnum, customTitle, headerTitle)
                    }
                    true
                }
            }
            catRow.addView(TextView(this).apply {
                text = "$headerTitle  ${if (expanded) "⌄" else "›"}"
                setTextColor(android.graphics.Color.parseColor("#949BA4"))
                textSize = 11.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
            })
            if (myHubRole.rank >= StaffRole.ADMIN.rank) {
                catRow.addView(TextView(this).apply {
                    text = "＋"
                    setTextColor(android.graphics.Color.parseColor("#B5BAC1"))
                    textSize = 15f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setPadding((10 * density).toInt(), 0, (4 * density).toInt(), 0)
                    setOnClickListener { showQuickCreateChannelInServer(server, catEnum, customTitle.orEmpty(), defaultKind) }
                })
            }
            containerDiscordChannelTree.addView(catRow)

            if (expanded) {
                filteredChannels.forEach { ch ->
                    val isFirstDefault = ch.id == "welcome" || ch.id == "general"
                    val row = android.widget.LinearLayout(this).apply {
                        orientation = android.widget.LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        if (isFirstDefault) {
                            background = android.graphics.drawable.GradientDrawable().apply {
                                setColor(android.graphics.Color.parseColor("#35373C"))
                                cornerRadius = 8f * density
                            }
                        }
                        setPadding((10 * density).toInt(), (10 * density).toInt(), (10 * density).toInt(), (10 * density).toInt())
                        layoutParams = android.widget.LinearLayout.LayoutParams(
                            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = (2 * density).toInt() }
                        setOnClickListener {
                            if (server.isBanned(store.username, store.userId, store)) {
                                Toast.makeText(this@MainActivity, "You are banned from ${server.name}", Toast.LENGTH_SHORT).show()
                                return@setOnClickListener
                            }
                            getSharedPreferences("am_hub_read", Context.MODE_PRIVATE).edit()
                                .putLong("srv_${server.id}", System.currentTimeMillis())
                                .putLong("ch_${server.id}_${ch.id}", System.currentTimeMillis())
                                .apply()
                            renderDiscordRightPanel()
                            if (ch.kind == ChannelKind.VOICE) {
                                VoiceRoomActivity.start(
                                    context = this@MainActivity,
                                    communityId = server.id,
                                    channelId = ch.id,
                                    channelName = ch.name
                                )
                            } else {
                                CommunityActivity.start(
                                    context = this@MainActivity,
                                    communityId = server.id,
                                    channelId = ch.id,
                                    autoJoinVoice = false
                                )
                            }
                        }
                        setOnLongClickListener {
                            if (myHubRole.rank >= StaffRole.ADMIN.rank) {
                                showChannelQuickActionsDialog(server, ch)
                            }
                            true
                        }
                    }

                    val prefixStr = when (ch.kind) {
                        ChannelKind.VOICE -> "🔊"
                        ChannelKind.ANNOUNCEMENT -> "#"
                        ChannelKind.TEXT -> "#"
                    }
                    row.addView(TextView(this).apply {
                        text = prefixStr
                        setTextColor(android.graphics.Color.parseColor("#80848E"))
                        textSize = if (ch.kind == ChannelKind.VOICE) 15f else 18f
                        setTypeface(null, android.graphics.Typeface.BOLD)
                        layoutParams = android.widget.LinearLayout.LayoutParams(
                            (22 * density).toInt(),
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                    })

                    val emojiLead = if (ch.iconEmoji.isNotBlank() && ch.kind != ChannelKind.VOICE) {
                        "${ch.iconEmoji} | "
                    } else ""
                    val lockSuffix = if (ch.locked || server.isLocked) " 🔒" else ""
                    val titleLabel = if (ch.kind == ChannelKind.VOICE) ch.name else ch.name.uppercase(Locale.getDefault())
                    row.addView(TextView(this).apply {
                        text = "$emojiLead$titleLabel$lockSuffix"
                        setTextColor(android.graphics.Color.parseColor(if (isFirstDefault) "#FFFFFF" else "#DBDEE1"))
                        textSize = 14f
                        setTypeface(null, android.graphics.Typeface.BOLD)
                        maxLines = 1
                        layoutParams = android.widget.LinearLayout.LayoutParams(
                            0,
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                            1f
                        )
                    })

                    if (ch.kind == ChannelKind.ANNOUNCEMENT || ch.id == "welcome") {
                        val chSeenAt = getSharedPreferences("am_hub_read", Context.MODE_PRIVATE)
                            .getLong("ch_${server.id}_${ch.id}", 0L)
                        val badgeNum = if (ch.unreadCount > 0) {
                            ch.unreadCount
                        } else if (server.lastActivityMs > chSeenAt) {
                            1
                        } else 0
                        if (badgeNum > 0) {
                            row.addView(TextView(this).apply {
                                text = badgeNum.toString()
                                textSize = 10.5f
                                setTypeface(null, android.graphics.Typeface.BOLD)
                                setTextColor(android.graphics.Color.WHITE)
                                gravity = android.view.Gravity.CENTER
                                background = android.graphics.drawable.GradientDrawable().apply {
                                    setColor(android.graphics.Color.parseColor("#DA373C"))
                                    cornerRadius = 99f * density
                                }
                                setPadding((7 * density).toInt(), (2 * density).toInt(), (7 * density).toInt(), (2 * density).toInt())
                            })
                        }
                    }

                    containerDiscordChannelTree.addView(row)

                    // Show active live speakers directly underneath Voice Rooms (Discord style)
                    if (ch.kind == ChannelKind.VOICE) {
                        val speakers = discordVoiceParticipantsByChannel[ch.id].orEmpty()
                        speakers.forEach { sp ->
                            val spRow = android.widget.LinearLayout(this).apply {
                                orientation = android.widget.LinearLayout.HORIZONTAL
                                gravity = android.view.Gravity.CENTER_VERTICAL
                                setPadding((30 * density).toInt(), (5 * density).toInt(), (10 * density).toInt(), (5 * density).toInt())
                                setOnClickListener {
                                    VoiceRoomActivity.start(
                                        context = this@MainActivity,
                                        communityId = server.id,
                                        channelId = ch.id,
                                        channelName = ch.name
                                    )
                                }
                            }
                            spRow.addView(TextView(this).apply {
                                val resolvedSpName = com.airhybrid.app.core.DisplayNameUtils.resolveDisplayTitle("", sp.displayName, sp.username)
                                text = com.airhybrid.app.core.DisplayNameUtils.avatarInitial(resolvedSpName, sp.username)
                                textSize = 10.5f
                                setTypeface(null, android.graphics.Typeface.BOLD)
                                setTextColor(android.graphics.Color.WHITE)
                                gravity = android.view.Gravity.CENTER
                                background = android.graphics.drawable.GradientDrawable().apply {
                                    setColor(android.graphics.Color.parseColor("#5865F2"))
                                    cornerRadius = 99f * density
                                }
                                layoutParams = android.widget.LinearLayout.LayoutParams(
                                    (22 * density).toInt(),
                                    (22 * density).toInt()
                                )
                            })
                            spRow.addView(TextView(this).apply {
                                val badgeR = store.badgeRoleFor(sp.userId, sp.username, "")
                                val micIcon = if (sp.effectiveMuted()) "🔇" else "🎙"
                                VerifiedBadgeHelper.bindNameWithBadge(this, " ${sp.displayName} $micIcon", badgeR)
                                setTextColor(android.graphics.Color.parseColor(if (sp.effectiveMuted()) "#949BA4" else "#23A55A"))
                                textSize = 12.5f
                                layoutParams = android.widget.LinearLayout.LayoutParams(
                                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                                ).apply { marginStart = (6 * density).toInt() }
                            })
                            containerDiscordChannelTree.addView(spRow)
                        }
                    }
                }
            }
        }

        ChannelCategory.entries.forEach { cat ->
            val defaultKind = when (cat) {
                ChannelCategory.ENTRANCE -> ChannelKind.ANNOUNCEMENT
                ChannelCategory.VOICE -> ChannelKind.VOICE
                else -> ChannelKind.TEXT
            }
            val listForCat = channelsList.filter { it.categoryTitle.isBlank() && it.category == cat }
            renderCatGroup(server.resolveCategoryLabel(cat), cat, null, listForCat, defaultKind)
        }
        customCats.forEach { cTitle ->
            val listForCat = channelsList.filter { it.categoryTitle.equals(cTitle, true) }
            renderCatGroup(cTitle, ChannelCategory.CHAT, cTitle, listForCat, ChannelKind.TEXT)
        }
    }

    private fun renderDiscordMessagesList() {
        if (!::containerCommunityHubs.isInitialized) return
        val items = allHubItems.filter { it.type != CommunityHubType.SERVER }
            .let { list ->
                val f = hubFilterType
                if (f == null) list else list.filter { it.type == f }
            }
            .let { list ->
                val q = discordMsgQuery.trim()
                if (q.isEmpty()) list else list.filter {
                    it.name.contains(q, ignoreCase = true) ||
                        it.description.contains(q, ignoreCase = true) ||
                        it.lastMessagePreview.contains(q, ignoreCase = true)
                }
            }

        containerCommunityHubs.removeAllViews()
        val density = resources.displayMetrics.density
        if (items.isEmpty()) {
            containerCommunityHubs.addView(TextView(this).apply {
                text = "No Broadcast Channels or Group Chats match.\nTap ＋ above or in the left rail to create one!"
                setTextColor(android.graphics.Color.parseColor("#949BA4"))
                textSize = 13f
                gravity = android.view.Gravity.CENTER
                setPadding(24, (48 * density).toInt(), 24, 24)
            })
            return
        }

        items.forEach { hub ->
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding((8 * density).toInt(), (10 * density).toInt(), (8 * density).toInt(), (10 * density).toInt())
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (2 * density).toInt() }
                setOnClickListener {
                    if (hub.isBanned(store.username, store.userId, store)) {
                        Toast.makeText(this@MainActivity, "You are banned from ${hub.name}", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    CommunityActivity.start(this@MainActivity, hub.id)
                }
            }

            val avatarBox = android.widget.FrameLayout(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    (46 * density).toInt(),
                    (46 * density).toInt()
                )
            }
            avatarBox.addView(TextView(this).apply {
                text = hub.iconEmoji.ifBlank { "💬" }
                textSize = 20f
                gravity = android.view.Gravity.CENTER
                setTextColor(android.graphics.Color.WHITE)
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(
                        android.graphics.Color.parseColor(
                            if (hub.type == CommunityHubType.CHANNEL) "#5865F2" else "#23A55A"
                        )
                    )
                    cornerRadius = 99f * density
                }
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    (44 * density).toInt(),
                    (44 * density).toInt()
                )
            })
            avatarBox.addView(View(this).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(android.graphics.Color.parseColor("#23A55A"))
                    setStroke((2 * density).toInt(), android.graphics.Color.parseColor("#2B2D31"))
                    cornerRadius = 99f * density
                }
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    (12 * density).toInt(),
                    (12 * density).toInt(),
                    android.view.Gravity.BOTTOM or android.view.Gravity.END
                )
            })
            row.addView(avatarBox)

            val col = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply { marginStart = (10 * density).toInt() }
            }
            val topLine = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            topLine.addView(TextView(this).apply {
                val badgeRole = if (hub.verified) StaffRole.ADMIN else StaffRole.USER
                VerifiedBadgeHelper.bindNameWithBadge(this, hub.name, badgeRole)
                setTextColor(android.graphics.Color.WHITE)
                textSize = 14.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                maxLines = 1
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
            })
            topLine.addView(TextView(this).apply {
                text = formatRelativeShort(hub.lastActivityMs)
                setTextColor(android.graphics.Color.parseColor("#949BA4"))
                textSize = 11f
            })
            col.addView(topLine)

            val countWord = if (hub.type == CommunityHubType.CHANNEL) {
                "${hub.subscriberCount} subs"
            } else {
                "${hub.subscriberCount} members"
            }
            col.addView(TextView(this).apply {
                val msgPreview = hub.lastMessagePreview.ifBlank { hub.description }.ifBlank { "Tap to open" }
                text = "${hub.type.badgeLabel} ($countWord) • $msgPreview"
                setTextColor(android.graphics.Color.parseColor("#949BA4"))
                textSize = 12f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, (2 * density).toInt(), 0, 0)
            })
            row.addView(col)

            containerCommunityHubs.addView(row)
        }
    }

    private fun formatRelativeShort(ts: Long): String {
        val diff = (System.currentTimeMillis() - ts).coerceAtLeast(0L)
        return when {
            diff < 60_000L -> "now"
            diff < 3_600_000L -> "${diff / 60_000L}m"
            diff < 86_400_000L -> "${diff / 3_600_000L}h"
            else -> "${diff / 86_400_000L}d"
        }
    }

    private fun showDiscordServerSettingsSheet() {
        val srvId = discordSelectedServerId ?: return
        val server = allHubItems.firstOrNull { it.id == srvId } ?: return
        val myRole = server.roleFor(store.username, store.userId, store)
        val sheet = BottomSheetDialog(this)
        val density = resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val sheetBg = android.graphics.drawable.GradientDrawable().apply {
            setColor(android.graphics.Color.parseColor("#2B2D31"))
            val r = 20f * density
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            background = sheetBg
            setPadding(pad, (16 * density).toInt(), pad, (26 * density).toInt())
        }
        root.addView(TextView(this).apply {
            VerifiedBadgeHelper.bindNameWithBadge(
                this,
                "${server.iconEmoji} ${server.name}",
                if (server.verified) StaffRole.ADMIN else StaffRole.USER,
                "[${myRole.badge}]"
            )
            setTextColor(android.graphics.Color.WHITE)
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "Invite Code: ${server.inviteCode} (Tap to copy)"
            setTextColor(android.graphics.Color.parseColor("#5865F2"))
            textSize = 13f
            setPadding(0, (8 * density).toInt(), 0, (14 * density).toInt())
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("AM Air Invite", server.inviteCode))
                Toast.makeText(this@MainActivity, "Copied Invite Code: ${server.inviteCode}", Toast.LENGTH_SHORT).show()
            }
        })

        fun addBtn(label: String, textColorHex: String = "#FFFFFF", bgHex: String = "#1E1F22", onClick: () -> Unit) {
            root.addView(TextView(this).apply {
                text = label
                setTextColor(android.graphics.Color.parseColor(textColorHex))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(android.graphics.Color.parseColor(bgHex))
                    cornerRadius = 10f * density
                }
                setPadding(24, 18, 24, 18)
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * density).toInt() }
                setOnClickListener {
                    sheet.dismiss()
                    onClick()
                }
            })
        }

        if (myRole.rank >= StaffRole.ADMIN.rank) {
            addBtn("＋ Create Channel (Text / Announcement / Voice)", "#FFFFFF", "#23A55A") {
                showQuickCreateChannelInServer(server)
            }
            addBtn("📁 Create Category") {
                showQuickCreateCategoryInServer(server)
            }
            addBtn("✏ Edit Server Name & Icon") {
                showEditDiscordServerDialog(server)
            }
        }
        addBtn("📤 Invite a Friend & Share Link", "#FFFFFF", "#5865F2") {
            InviteFriendSheetHelper.show(
                activity = this,
                store = store,
                relayService = relayService,
                hub = server
            )
        }
        addBtn("⚙ Open Server Settings & Moderation") {
            CommunityActivity.start(this, server.id)
        }
        addBtn("＋ Create New Server / Channel / Group") {
            showCreateCommunityBottomSheet()
        }
        val canDelete = (myRole == StaffRole.OWNER || store.isOwner) &&
            (server.id != CommunityHubItem.GLOBAL_SERVER_ID || store.isOwner)
        if (canDelete) {
            addBtn("🗑 Delete ${server.name} Permanently", "#F87171", "#3B1A1E") {
                AlertDialog.Builder(this)
                    .setTitle("Delete ${server.name}?")
                    .setMessage("This will permanently delete this server and its channels.")
                    .setPositiveButton("Delete") { _, _ ->
                        CommunityHubRepository.deleteCommunityHub(this, store, server.id)
                        Toast.makeText(this, "Deleted ${server.name}", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
        }
        sheet.setContentView(root)
        sheet.show()
    }

    private fun showQuickCreateCategoryInServer(server: CommunityHubItem) {
        val input = EditText(this).apply {
            hint = "Category name (e.g. 🔥 VIP CHAT)"
            setPadding(44, 24, 44, 12)
        }
        AlertDialog.Builder(this)
            .setTitle("Create Category in ${server.name}")
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isNotEmpty()) {
                    CommunityHubRepository.createCategory(this, server.id, name)
                    Toast.makeText(this, "Created category $name", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showEditDiscordServerDialog(server: CommunityHubItem) {
        val etName = EditText(this).apply { hint = "Server Name"; setText(server.name); setPadding(40, 20, 40, 12) }
        val etIcon = EditText(this).apply { hint = "Icon emoji"; setText(server.iconEmoji); setPadding(40, 12, 40, 12) }
        val etDesc = EditText(this).apply { hint = "Description"; setText(server.description); setPadding(40, 12, 40, 12) }
        val wrap = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(etName); addView(etIcon); addView(etDesc)
        }
        AlertDialog.Builder(this)
            .setTitle("Edit Server Details")
            .setView(wrap)
            .setPositiveButton("Save") { _, _ ->
                val n = etName.text?.toString()?.trim().orEmpty()
                if (n.isNotEmpty()) {
                    CommunityHubRepository.updateHubDetails(
                        this,
                        server.id,
                        n,
                        etIcon.text?.toString().orEmpty(),
                        etDesc.text?.toString().orEmpty()
                    )
                    Toast.makeText(this, "Server updated", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showDiscordCategoryQuickDialog(
        server: CommunityHubItem,
        cat: ChannelCategory,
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
                                    CommunityHubRepository.renameCategory(this, server.id, cat, customTitle, n)
                                }
                            }
                            .setNegativeButton(R.string.cancel, null)
                            .show()
                    }
                    1 -> showQuickCreateChannelInServer(server, cat, customTitle.orEmpty(), ChannelKind.TEXT)
                    2 -> if (customTitle != null) {
                        CommunityHubRepository.deleteCategory(this, server.id, customTitle)
                    }
                }
            }
            .show()
    }

    private fun showQuickCreateChannelInServer(
        server: CommunityHubItem,
        category: ChannelCategory? = null,
        categoryTitle: String = "",
        defaultKind: ChannelKind = ChannelKind.TEXT
    ) {
        val input = EditText(this).apply {
            hint = "Channel name (e.g. memes, Public-Vc)"
            setPadding(44, 24, 44, 12)
        }
        val kinds = arrayOf("💬 Text Channel (#)", "📢 Announcement Channel (Read-Only)", "🔊 Voice Room (Cloudflare TURN)")
        var chosenKind = defaultKind
        val defaultIdx = when (defaultKind) {
            ChannelKind.ANNOUNCEMENT -> 1
            ChannelKind.VOICE -> 2
            else -> 0
        }
        AlertDialog.Builder(this)
            .setTitle("Create Channel in ${server.name}")
            .setSingleChoiceItems(kinds, defaultIdx) { _, idx ->
                chosenKind = when (idx) {
                    1 -> ChannelKind.ANNOUNCEMENT
                    2 -> ChannelKind.VOICE
                    else -> ChannelKind.TEXT
                }
            }
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isNotEmpty()) {
                    CommunityHubRepository.createChannel(this, server.id, name, chosenKind, category, categoryTitle)
                    Toast.makeText(this, "Created ${chosenKind.prefix} $name", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showChannelQuickActionsDialog(server: CommunityHubItem, ch: CommunityChannel) {
        val lockTxt = if (ch.locked) "Unlock Channel" else "Lock / Mute Channel"
        AlertDialog.Builder(this)
            .setTitle(ch.displayTitle())
            .setItems(arrayOf("Rename Channel", lockTxt, "Delete Channel")) { _, which ->
                when (which) {
                    0 -> {
                        val inp = EditText(this).apply { setText(ch.name); setPadding(44, 24, 44, 12) }
                        AlertDialog.Builder(this)
                            .setTitle("Rename Channel")
                            .setView(inp)
                            .setPositiveButton("Save") { _, _ ->
                                val n = inp.text?.toString()?.trim().orEmpty()
                                if (n.isNotEmpty()) {
                                    CommunityHubRepository.renameChannel(this, server.id, ch.id, n)
                                }
                            }
                            .setNegativeButton(R.string.cancel, null)
                            .show()
                    }
                    1 -> CommunityHubRepository.setChannelLocked(this, server.id, ch.id, !ch.locked)
                    2 -> CommunityHubRepository.deleteChannel(this, server.id, ch.id)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showCreateCommunityBottomSheet() {
        if (!isCurrentlyOnline()) {
            Toast.makeText(this, "Internet connection required to create a Server, Channel, or Group.", Toast.LENGTH_LONG).show()
            return
        }
        val sheet = BottomSheetDialog(this)
        val density = resources.displayMetrics.density
        val pad = (22 * density).toInt()
        val sheetBg = android.graphics.drawable.GradientDrawable().apply {
            setColor(android.graphics.Color.parseColor("#2B2D31"))
            val r = 22f * density
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            background = sheetBg
            setPadding(pad, (14 * density).toInt(), pad, (26 * density).toInt())
        }
        root.addView(TextView(this).apply {
            text = "Create or Join"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 19f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, 6, 0, (14 * density).toInt())
        })

        fun addOptionCard(emoji: String, title: String, subtitle: String, accentHex: String, onTap: () -> Unit) {
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(android.graphics.Color.parseColor("#1E1F22"))
                    cornerRadius = 12f * density
                }
                setPadding((14 * density).toInt(), (13 * density).toInt(), (14 * density).toInt(), (13 * density).toInt())
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (10 * density).toInt() }
                setOnClickListener {
                    sheet.dismiss()
                    onTap()
                }
            }
            val icon = TextView(this).apply {
                text = emoji
                textSize = 20f
                gravity = android.view.Gravity.CENTER
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(android.graphics.Color.parseColor(accentHex))
                    cornerRadius = 99f * density
                }
                layoutParams = android.widget.LinearLayout.LayoutParams((42 * density).toInt(), (42 * density).toInt())
            }
            val textCol = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginStart = (12 * density).toInt() }
            }
            textCol.addView(TextView(this).apply {
                text = title
                setTextColor(android.graphics.Color.WHITE)
                textSize = 14.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
            })
            textCol.addView(TextView(this).apply {
                text = subtitle
                setTextColor(android.graphics.Color.parseColor("#949BA4"))
                textSize = 11.5f
                setPadding(0, 3, 0, 0)
            })
            row.addView(icon)
            row.addView(textCol)
            root.addView(row)
        }

        addOptionCard(
            "🏰",
            "Create Community Server (Discord-style)",
            "Multi-channel hub with Welcome, Announcements, #general & Live Voice Rooms",
            "#5865F2"
        ) { showCreateServerOrChannelDialog(CommunityHubType.SERVER) }

        addOptionCard(
            "📣",
            "Create Broadcast Channel (Telegram-style)",
            "Admin-only posting where members read, react & view subscriber count",
            "#1877F2"
        ) { showCreateServerOrChannelDialog(CommunityHubType.CHANNEL) }

        addOptionCard(
            "👥",
            "Create Group Chat (WhatsApp / Messenger-style)",
            "Pick friends from contacts, set group icon & name, and chat immediately",
            "#23A55A"
        ) { showCreatePrivateGroupDialog() }

        addOptionCard(
            "🔗",
            "Join with Invite Link / Code",
            "Enter a Server or Group Invite Code (e.g. AMGLOBAL)",
            "#313338"
        ) { showJoinByInviteCodeDialog() }

        sheet.setContentView(root)
        sheet.show()
    }

    private fun showCreateServerOrChannelDialog(type: CommunityHubType) {
        val label = if (type == CommunityHubType.SERVER) "Community Server" else "Broadcast Channel"
        val etName = EditText(this).apply {
            hint = "$label name"
            setPadding(40, 22, 40, 12)
        }
        val etEmoji = EditText(this).apply {
            hint = "Icon emoji (e.g. ${if (type == CommunityHubType.SERVER) "🏰" else "📣"})"
            setText(if (type == CommunityHubType.SERVER) "🏰" else "📣")
            setPadding(40, 12, 40, 12)
        }
        val etDesc = EditText(this).apply {
            hint = "Short description"
            setPadding(40, 12, 40, 12)
        }
        val cbPrivate = android.widget.CheckBox(this).apply {
            text = "Private (Invite code only)"
            setTextColor(android.graphics.Color.WHITE)
        }
        val wrap = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(etName); addView(etEmoji); addView(etDesc); addView(cbPrivate)
        }
        AlertDialog.Builder(this)
            .setTitle("New $label")
            .setView(wrap)
            .setPositiveButton("Create") { _, _ ->
                val name = etName.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) {
                    Toast.makeText(this, "Enter a name", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                lifecycleScope.launch {
                    val created = CommunityHubRepository.createCommunityHub(
                        context = this@MainActivity,
                        store = store,
                        name = name,
                        description = etDesc.text?.toString().orEmpty(),
                        iconEmoji = etEmoji.text?.toString()?.trim().orEmpty(),
                        type = type,
                        isPrivate = cbPrivate.isChecked,
                        invitedUsernames = emptyList()
                    )
                    if (created != null) {
                        if (created.type == CommunityHubType.SERVER) {
                            selectDiscordServer(created.id)
                        } else {
                            CommunityActivity.start(this@MainActivity, created.id)
                        }
                    } else {
                        Toast.makeText(this@MainActivity, "Failed to create $label (check internet)", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showCreatePrivateGroupDialog() {
        val contacts = store.getPeers()
            .filter { it.id != AppStore.SAVED_MESSAGES_KEY && !it.isGroup && it.username.isNotBlank() }
        val checked = BooleanArray(contacts.size)
        val etName = EditText(this).apply {
            hint = "Group name"
            setPadding(40, 22, 40, 12)
        }
        val etEmoji = EditText(this).apply {
            hint = "Group icon emoji (e.g. 👥)"
            setText("👥")
            setPadding(40, 12, 40, 12)
        }
        val wrap = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(etName); addView(etEmoji)
        }
        val builder = AlertDialog.Builder(this)
            .setTitle("New Group Chat")
            .setView(wrap)
        if (contacts.isNotEmpty()) {
            val labels = contacts.map { "${it.displayTitle()} (@${it.username})" }.toTypedArray()
            builder.setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
        }
        builder.setPositiveButton("Create Group") { _, _ ->
            val name = etName.text?.toString()?.trim().orEmpty()
            if (name.isEmpty()) {
                Toast.makeText(this, "Enter a group name", Toast.LENGTH_SHORT).show()
                return@setPositiveButton
            }
            val selectedUsers = contacts.filterIndexed { i, _ -> checked[i] }.map { it.username }
            lifecycleScope.launch {
                val created = CommunityHubRepository.createCommunityHub(
                    context = this@MainActivity,
                    store = store,
                    name = name,
                    description = "Group Chat (${selectedUsers.size + 1} members)",
                    iconEmoji = etEmoji.text?.toString()?.trim().orEmpty().ifBlank { "👥" },
                    type = CommunityHubType.GROUP,
                    isPrivate = true,
                    invitedUsernames = selectedUsers
                )
                if (created != null) {
                    CommunityActivity.start(this@MainActivity, created.id)
                } else {
                    Toast.makeText(this@MainActivity, "Failed to create group", Toast.LENGTH_SHORT).show()
                }
            }
        }
        builder.setNegativeButton(R.string.cancel, null).show()
    }

    private fun showJoinByInviteCodeDialog() {
        val input = EditText(this).apply {
            hint = "Enter Invite Link (amairsms://join/...) or Code"
            setPadding(44, 24, 44, 12)
        }
        AlertDialog.Builder(this)
            .setTitle("Join Server, Channel or Group")
            .setView(input)
            .setPositiveButton("Join") { _, _ ->
                val raw = input.text?.toString()?.trim().orEmpty()
                lifecycleScope.launch {
                    val res = CommunityHubRepository.joinByInviteOrDeepLink(this@MainActivity, store, raw)
                    if (res != null) {
                        val (hub, chId, isVoiceLink) = res
                        if (isVoiceLink && chId.isNotBlank()) {
                            VoiceRoomActivity.start(this@MainActivity, hub.id, chId, chId)
                        } else if (hub.type == CommunityHubType.SERVER) {
                            selectDiscordServer(hub.id)
                            if (chId.isNotBlank()) CommunityActivity.start(this@MainActivity, hub.id, chId)
                        } else {
                            CommunityActivity.start(this@MainActivity, hub.id, chId)
                        }
                    } else {
                        Toast.makeText(this@MainActivity, "Invite link or code not found", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun renderNotesStrip(notes: List<NoteEntry>) {
        val online = isCurrentlyOnline()
        val myNote = notes.firstOrNull { it.isMine }
        val others = if (online) notes.filterNot { it.isMine } else emptyList()
        val allStories = if (online) store.getActiveStories() else emptyList()
        val myStory = allStories.firstOrNull { it.isMine }
        val otherStories = allStories.filterNot { it.isMine }
        val activeFriends = if (online) {
            store.getPeers().filter { it.id != AppStore.SAVED_MESSAGES_KEY && !it.isGroup }
        } else emptyList()

        noteAdapter.submit(
            online = online,
            myName = store.displayName,
            myEmojiStatus = store.emojiStatus,
            myAvatar = store.profileAvatarPath,
            myNote = myNote,
            myStory = myStory,
            activeFriends = activeFriends,
            otherNotes = others,
            otherStories = otherStories
        )
    }

    override fun onStart() {
        super.onStart()
        if (store.isSignedIn) {
            if (store.stickyBackgroundEnabled) {
                RelayService.start(applicationContext)
            }
            bindRelayServiceIfNeeded()
        }
    }

    private fun bindRelayServiceIfNeeded() {
        if (!serviceBound) {
            bindService(Intent(this, RelayService::class.java), serviceConnection, Context.BIND_AUTO_CREATE)
        }
    }

    private fun stopAndUnbindRelayService() {
        if (serviceBound) {
            relayService?.activeChatPeerId = null
            cancelServiceFlows()
            runCatching { unbindService(serviceConnection) }
            relayService = null
            serviceBound = false
        }
        runCatching { stopService(Intent(this, RelayService::class.java)) }
    }

    override fun onResume() {
        super.onResume()
        val apk = pendingUpdateApk
        if (apk != null && apk.exists() && AppUpdater.canInstallPackages(this)) {
            pendingUpdateApk = null
            AppUpdater.launchApkInstaller(this, apk)
        }
        if (store.isSignedIn) {
            if (store.appLockEnabled && !appUnlocked) {
                showAppLockOverlay()
            } else if (store.appLockEnabled && lastBackgroundAtMs > 0L) {
                val elapsed = System.currentTimeMillis() - lastBackgroundAtMs
                if (elapsed >= store.appLockTimeoutMs) {
                    appUnlocked = false
                    showAppLockOverlay()
                }
            }
            relayService?.setUiForeground(true)
            relayService?.triggerFindNearby()
            renderNotesStrip(store.getActiveNotes())
            checkForAppUpdateSilently()
        }
    }

    override fun onStop() {
        super.onStop()
        lastBackgroundAtMs = System.currentTimeMillis()
        if (serviceBound) {
            relayService?.setUiForeground(false)
            relayService?.activeChatPeerId = null
            cancelServiceFlows()
            unbindService(serviceConnection)
            serviceBound = false
        }
    }

    override fun onDestroy() {
        chatMessagesJob?.cancel()
        peersFlowJob?.cancel()
        resendTimerJob?.cancel()
        recordingTimerJob?.cancel()
        if (::chatDictationHelper.isInitialized) {
            chatDictationHelper.destroy()
        }
        mediaEngine.release()
        super.onDestroy()
    }

    private fun bindViews() {
        layoutAuthScreen = findViewById(R.id.layoutAuthScreen)
        layoutAuthStep1 = findViewById(R.id.layoutAuthStep1)
        layoutAuthStep2 = findViewById(R.id.layoutAuthStep2)
        layoutPeersScreen = findViewById(R.id.layoutPeersScreen)
        layoutChatScreen = findViewById(R.id.layoutChatScreen)
        layoutProfileScreen = findViewById(R.id.layoutProfileScreen)

        etAuthEmail = findViewById(R.id.etAuthEmail)
        etAuthName = findViewById(R.id.etAuthName)
        etAuthUsername = findViewById(R.id.etAuthUsername)
        etOtpCode = findViewById(R.id.etOtpCode)
        tvOtpSentTo = findViewById(R.id.tvOtpSentTo)
        pbAuthSend = findViewById(R.id.pbAuthSend)
        pbAuthVerify = findViewById(R.id.pbAuthVerify)
        btnAuthContinue = findViewById(R.id.btnAuthContinue)
        btnVerifyOtp = findViewById(R.id.btnVerifyOtp)
        btnResendOtp = findViewById(R.id.btnResendOtp)

        tvHomeTitle = findViewById(R.id.tvHomeTitle)
        btnHomeCamera = findViewById(R.id.btnHomeCamera)
        btnHomeSearch = findViewById(R.id.btnHomeSearch)
        viewPeersStatusDot = findViewById(R.id.viewPeersStatusDot)
        etSearchChats = findViewById(R.id.etSearchChats)
        btnClearSearch = findViewById(R.id.btnClearSearch)
        rvPeers = findViewById(R.id.rvPeers)
        layoutEmptyPeers = findViewById(R.id.layoutEmptyPeers)
        tvScanStatus = findViewById(R.id.tvScanStatus)
        tvNavChatsBadge = findViewById(R.id.tvNavChatsBadge)

        tabChats = findViewById(R.id.tabChats)
        tabCommunity = findViewById(R.id.tabCommunity)
        tabRequests = findViewById(R.id.tabRequests)
        tabCalls = findViewById(R.id.tabCalls)
        pillChats = findViewById(R.id.pillChats)
        pillCommunity = findViewById(R.id.pillCommunity)
        pillRequests = findViewById(R.id.pillRequests)
        pillCalls = findViewById(R.id.pillCalls)
        labelChats = findViewById(R.id.labelChats)
        labelCommunity = findViewById(R.id.labelCommunity)
        labelRequests = findViewById(R.id.labelRequests)
        labelCalls = findViewById(R.id.labelCalls)
        tvNavRequestsBadge = findViewById(R.id.tvNavRequestsBadge)
        layoutFriendsSearchBar = findViewById(R.id.layoutFriendsSearchBar)
        etFriendsSearch = findViewById(R.id.etFriendsSearch)
        btnClearFriendsSearch = findViewById(R.id.btnClearFriendsSearch)
        layoutFriendsSearchResults = findViewById(R.id.layoutFriendsSearchResults)
        tvFriendsSearchCount = findViewById(R.id.tvFriendsSearchCount)
        tvEmptyFriendsSearch = findViewById(R.id.tvEmptyFriendsSearch)
        rvFriendsSearchResults = findViewById(R.id.rvFriendsSearchResults)
        chipReqSuggestions = findViewById(R.id.chipReqSuggestions)
        chipReqFriends = findViewById(R.id.chipReqFriends)
        chipReqFollowers = findViewById(R.id.chipReqFollowers)
        chipReqAllMembers = findViewById(R.id.chipReqAllMembers)
        layoutSectionFriendRequests = findViewById(R.id.layoutSectionFriendRequests)
        layoutSectionFollowers = findViewById(R.id.layoutSectionFollowers)
        layoutSectionMessageRequests = findViewById(R.id.layoutSectionMessageRequests)
        layoutSectionDiscover = findViewById(R.id.layoutSectionDiscover)
        layoutSectionFriends = findViewById(R.id.layoutSectionFriends)
        tvDiscoverTitle = findViewById(R.id.tvDiscoverTitle)
        tvDiscoverUsersCount = findViewById(R.id.tvDiscoverUsersCount)
        tvEmptyDiscoverUsers = findViewById(R.id.tvEmptyDiscoverUsers)
        rvDiscoverUsers = findViewById(R.id.rvDiscoverUsers)
        tvIncomingReqCount = findViewById(R.id.tvIncomingReqCount)
        tvFriendRequestsSeeAll = findViewById(R.id.tvFriendRequestsSeeAll)
        tvEmptyIncomingRequests = findViewById(R.id.tvEmptyIncomingRequests)
        rvIncomingRequests = findViewById(R.id.rvIncomingRequests)
        tvFollowersCount = findViewById(R.id.tvFollowersCount)
        tvEmptyFollowers = findViewById(R.id.tvEmptyFollowers)
        rvFollowers = findViewById(R.id.rvFollowers)
        tvMsgRequestsCount = findViewById(R.id.tvMsgRequestsCount)
        tvEmptyMsgRequests = findViewById(R.id.tvEmptyMsgRequests)
        rvMessageRequests = findViewById(R.id.rvMessageRequests)
        tvFriendsCountHeader = findViewById(R.id.tvFriendsCountHeader)
        tvFriendsActiveCount = findViewById(R.id.tvFriendsActiveCount)
        tvEmptyFriends = findViewById(R.id.tvEmptyFriends)
        rvFriendsList = findViewById(R.id.rvFriendsList)
        layoutSentRequestsSection = findViewById(R.id.layoutSentRequestsSection)
        rvOutgoingRequests = findViewById(R.id.rvOutgoingRequests)

        chipAll = findViewById(R.id.chipAll)
        chipUnread = findViewById(R.id.chipUnread)
        chipOnline = findViewById(R.id.chipOnline)
        chipMesh = findViewById(R.id.chipMesh)
        chipFavorites = findViewById(R.id.chipFavorites)
        chipGroups = findViewById(R.id.chipGroups)
        rvNotesStrip = findViewById(R.id.rvNotesStrip)
        tvCallLogsContent = findViewById(R.id.tvCallLogsContent)
        tvSettingBackupSub = findViewById(R.id.tvSettingBackupSub)

        rvMessages = findViewById(R.id.rvMessages)
        layoutPinnedBanner = findViewById(R.id.layoutPinnedBanner)
        tvPinnedText = findViewById(R.id.tvPinnedText)
        layoutQuickWave = findViewById(R.id.layoutQuickWave)
        layoutTypingIndicator = findViewById(R.id.layoutTypingIndicator)
        tvTypingDot1 = findViewById(R.id.tvTypingDot1)
        tvTypingDot2 = findViewById(R.id.tvTypingDot2)
        tvTypingDot3 = findViewById(R.id.tvTypingDot3)
        layoutReplyBar = findViewById(R.id.layoutReplyBar)
        tvReplyBarText = findViewById(R.id.tvReplyBarText)
        tvChatAvatar = findViewById(R.id.tvChatAvatar)
        ivChatAvatar = findViewById(R.id.ivChatAvatar)
        tvChatPeerName = findViewById(R.id.tvChatPeerName)
        tvChatSubtitle = findViewById(R.id.tvChatSubtitle)
        viewChatStatusDot = findViewById(R.id.viewChatStatusDot)
        tvBlockedBanner = findViewById(R.id.tvBlockedBanner)
        tvRequestGateBanner = findViewById(R.id.tvRequestGateBanner)
        layoutChatInputRow = findViewById(R.id.layoutChatInputRow)
        etMessage = findViewById(R.id.etMessage)
        btnVoice = findViewById(R.id.btnVoice)
        btnChatDictate = findViewById(R.id.btnChatDictate)
        btnSend = findViewById(R.id.btnSend)
        layoutRecordingBar = findViewById(R.id.layoutRecordingBar)
        tvRecordingTimer = findViewById(R.id.tvRecordingTimer)
        chatDictationHelper = com.airhybrid.app.core.VoiceDictationHelper(
            context = this,
            targetEditText = etMessage,
            statusBar = findViewById(R.id.layoutChatDictationBar),
            statusDot = findViewById(R.id.viewChatDictateDot),
            statusText = findViewById(R.id.tvChatDictateStatus),
            langButton = findViewById(R.id.btnChatDictateLang),
            stopButton = findViewById(R.id.btnChatDictateStop),
            onNeedAudioPermission = { dictatePermLauncher.launch(Manifest.permission.RECORD_AUDIO) }
        )

        layoutContactInfoScreen = findViewById(R.id.layoutContactInfoScreen)
        tvContactInfoAvatar = findViewById(R.id.tvContactInfoAvatar)
        ivContactInfoAvatar = findViewById(R.id.ivContactInfoAvatar)
        viewContactInfoDot = findViewById(R.id.viewContactInfoDot)
        tvContactInfoName = findViewById(R.id.tvContactInfoName)
        tvContactInfoHandle = findViewById(R.id.tvContactInfoHandle)
        tvContactInfoRoute = findViewById(R.id.tvContactInfoRoute)
        tvInfoNicknameSub = findViewById(R.id.tvInfoNicknameSub)
        tvInfoMediaSub = findViewById(R.id.tvInfoMediaSub)
        tvInfoDisappearSub = findViewById(R.id.tvInfoDisappearSub)
        tvInfoBlockLabel = findViewById(R.id.tvInfoBlockLabel)
        rowInfoAdminMod = findViewById(R.id.rowInfoAdminMod)
        tvSettingUpdatesSub = findViewById(R.id.tvSettingUpdatesSub)
        rowSettingAdminDashboard = findViewById(R.id.rowSettingAdminDashboard)
        tvSettingAdminSub = findViewById(R.id.tvSettingAdminSub)

        layoutSuspendedLock = findViewById(R.id.layoutSuspendedLock)
        tvSuspendedTitle = findViewById(R.id.tvSuspendedTitle)
        tvSuspendedMessage = findViewById(R.id.tvSuspendedMessage)
        tvSuspendedDetails = findViewById(R.id.tvSuspendedDetails)

        layoutHomeTopBar = findViewById(R.id.layoutHomeTopBar)
        pillDiscordHomeActive = findViewById(R.id.pillDiscordHomeActive)
        btnDiscordHome = findViewById(R.id.btnDiscordHome)
        containerDiscordServerRail = findViewById(R.id.containerDiscordServerRail)
        panelDiscordRightMain = findViewById(R.id.panelDiscordRightMain)
        layoutDiscordServerPanel = findViewById(R.id.layoutDiscordServerPanel)
        tvDiscordServerName = findViewById(R.id.tvDiscordServerName)
        etDiscordChannelSearch = findViewById(R.id.etDiscordChannelSearch)
        containerDiscordChannelTree = findViewById(R.id.containerDiscordChannelTree)
        layoutDiscordMessagesPanel = findViewById(R.id.layoutDiscordMessagesPanel)
        btnDiscordMsgRequests = findViewById(R.id.btnDiscordMsgRequests)
        etDiscordMsgSearch = findViewById(R.id.etDiscordMsgSearch)
        chipHubAll = findViewById(R.id.chipHubAll)
        chipHubChannels = findViewById(R.id.chipHubChannels)
        chipHubGroups = findViewById(R.id.chipHubGroups)
        containerCommunityHubs = findViewById(R.id.containerCommunityHubs)
        tvCommMiniAvatar = findViewById(R.id.tvCommMiniAvatar)
        ivCommMiniAvatar = findViewById(R.id.ivCommMiniAvatar)
        tvCommMiniName = findViewById(R.id.tvCommMiniName)
        tvCommMiniSub = findViewById(R.id.tvCommMiniSub)
        btnCommunityAnonymous = findViewById(R.id.btnCommunityAnonymous)
        btnFabNewChat = findViewById(R.id.btnFabNewChat)
        panelDiscordRightMain.background = makeDiscordPanelBg()

        layoutAppLockScreen = findViewById(R.id.layoutAppLockScreen)
        etAppLockPin = findViewById(R.id.etAppLockPin)

        tvProfileStatusBubble = findViewById(R.id.tvProfileStatusBubble)
        tvProfileBioBody = findViewById(R.id.tvProfileBioBody)
        tvProfileAvatar = findViewById(R.id.tvProfileAvatar)
        ivProfileAvatar = findViewById(R.id.ivProfileAvatar)
        tvProfileName = findViewById(R.id.tvProfileName)
        tvProfileUsername = findViewById(R.id.tvProfileUsername)
        tvSettingNetworkSub = findViewById(R.id.tvSettingNetworkSub)
        tvSettingDeviceSub = findViewById(R.id.tvSettingDeviceSub)
        tvSettingAccountSub = findViewById(R.id.tvSettingAccountSub)

        layoutMiniCallBar = findViewById(R.id.layoutMiniCallBar)
        tvMiniCallLabel = findViewById(R.id.tvMiniCallLabel)
    }

    private fun setupAdapters() {
        peerAdapter = PeerAdapter(
            onClick = { peer ->
                if (!peer.isAccepted) {
                    val info = buildList {
                        if (peer.username.isNotBlank()) add("@${peer.username}")
                        if (peer.userId.isNotBlank()) add("ID: ${peer.userId}")
                    }.joinToString(" • ")
                    AlertDialog.Builder(this)
                        .setTitle("Connect with ${peer.displayTitle()}?")
                        .setMessage("${info.ifBlank { "ID: ${peer.id.take(8)}" }}\n\nSend a friend request so they can accept and chat with you.")
                        .setPositiveButton("Send Request") { _, _ ->
                            val svc = relayService
                            if (svc != null) {
                                lifecycleScope.launch {
                                    val res = svc.sendFriendRequest(peer)
                                    if (res.isFailure) {
                                        Toast.makeText(
                                            this@MainActivity,
                                            res.exceptionOrNull()?.message ?: "Request failed",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    } else {
                                        Toast.makeText(
                                            this@MainActivity,
                                            "Friend request sent to ${peer.displayTitle()}",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                        selectTab(HomeTab.REQUESTS)
                                    }
                                }
                            }
                        }
                        .setNeutralButton("Add directly") { _, _ ->
                            val accepted = peer.copy(isAccepted = true)
                            store.upsertPeer(accepted)
                            refreshPeersList()
                            openChat(accepted)
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                } else {
                    openChat(peer)
                }
            },
            onLongClick = { peer -> showPeerQuickDialog(peer) },
            onAvatarClick = { peer ->
                if (!peer.isAccepted) {
                    openChat(peer)
                } else if (isCurrentlyOnline()) {
                    val ck = peer.canonicalConversationKey()
                    val story = store.getActiveStories().firstOrNull { !it.isMine && it.peerKey == ck }
                    val note = store.getActiveNotes().firstOrNull { !it.isMine && it.peerKey == ck }
                    if (story != null) {
                        storyViewerLauncher.launch(StoryViewerActivity.createIntent(this, story.id))
                    } else if (note != null) {
                        showPeerNoteViewCard(peer, note)
                    } else {
                        openChat(peer)
                    }
                } else {
                    openChat(peer)
                }
            },
            staffRoleForPeer = { p -> store.badgeRoleFor(p.userId, p.username, p.id) }
        )
        rvPeers.layoutManager = LinearLayoutManager(this)
        rvPeers.adapter = peerAdapter

        fun makeDirectoryAdapter(): DiscoverUserAdapter = DiscoverUserAdapter(
            isAlreadyFriend = { u ->
                val p = store.getPeerByAnyId(u.username) ?: store.getPeerByAnyId(u.deviceId)
                p?.isAccepted == true
            },
            isRequestSent = { u ->
                store.getOutgoingRequests().any {
                    it.username.equals(u.username, ignoreCase = true) || it.peerId == u.deviceId
                }
            },
            isIncomingRequest = { u ->
                store.getIncomingRequests().any {
                    it.username.equals(u.username, ignoreCase = true) || it.peerId == u.deviceId
                }
            },
            isFollowing = { u ->
                store.isFollowingKey(u.username.ifBlank { u.deviceId })
            },
            isFollowerOfMe = { u ->
                store.getFollowers().any {
                    it.username.equals(u.username, ignoreCase = true) || it.peerId == u.deviceId
                }
            },
            avatarPathForUser = { u ->
                store.getPeerByAnyId(u.username)?.avatarPath?.ifBlank {
                    store.getPeerByAnyId(u.deviceId)?.avatarPath.orEmpty()
                } ?: store.getPeerByAnyId(u.deviceId)?.avatarPath.orEmpty()
            },
            staffRoleForUser = { u -> store.badgeRoleFor(u.userId, u.username, u.deviceId) },
            onProfileClick = { u -> openDiscoverUserProfile(u) },
            onAddFriendClick = { u -> handleDiscoverAddFriendTap(u) },
            onFollowClick = { u -> handleDiscoverFollowTap(u) }
        )

        discoverAdapter = makeDirectoryAdapter()
        rvDiscoverUsers.layoutManager = LinearLayoutManager(this)
        rvDiscoverUsers.adapter = discoverAdapter
        refreshDiscoverDirectory(store.getDiscoverUsers())

        searchDirectoryAdapter = makeDirectoryAdapter()
        rvFriendsSearchResults.layoutManager = LinearLayoutManager(this)
        rvFriendsSearchResults.adapter = searchDirectoryAdapter

        incomingReqAdapter = FriendRequestAdapter(
            mode = FriendRequestAdapter.Mode.FRIEND_REQUEST,
            onProfileClick = { entry -> openEntryUserProfile(entry) },
            onAccept = { entry ->
                val svc = relayService ?: return@FriendRequestAdapter
                lifecycleScope.launch {
                    val res = svc.acceptFriendRequestResult(entry)
                    res.onSuccess { peer ->
                        Toast.makeText(this@MainActivity, "You and ${peer.displayTitle()} are now friends!", Toast.LENGTH_SHORT).show()
                    }.onFailure { err ->
                        Toast.makeText(
                            this@MainActivity,
                            err.message ?: "Could not confirm friend request",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            },
            onRejectOrCancel = { entry ->
                val svc = relayService ?: return@FriendRequestAdapter
                lifecycleScope.launch {
                    val res = svc.rejectFriendRequest(entry)
                    res.onSuccess {
                        Toast.makeText(this@MainActivity, "Request deleted", Toast.LENGTH_SHORT).show()
                    }.onFailure { err ->
                        Toast.makeText(
                            this@MainActivity,
                            err.message ?: "Could not delete request",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            },
            staffRoleForEntry = { entry -> store.badgeRoleFor(entry.userId, entry.username, entry.peerId) }
        )
        rvIncomingRequests.layoutManager = LinearLayoutManager(this)
        rvIncomingRequests.adapter = incomingReqAdapter

        followersAdapter = FriendRequestAdapter(
            mode = FriendRequestAdapter.Mode.FOLLOWER,
            isFollowingEntry = { entry ->
                store.isFollowingKey(entry.username.ifBlank { entry.id })
            },
            isAlreadyFriendEntry = { entry ->
                store.getPeerByAnyId(entry.username.ifBlank { entry.id })?.isAccepted == true
            },
            onProfileClick = { entry -> openEntryUserProfile(entry) },
            onAccept = { entry -> handleFollowerFollowBackTap(entry) },
            onRejectOrCancel = { entry ->
                val existing = store.getPeerByAnyId(entry.id)
                    ?: store.getPeerByAnyId(entry.username)
                    ?: store.getPeerByAnyId(entry.peerId)
                if (existing?.isAccepted == true) {
                    openChat(existing)
                } else {
                    val target = existing ?: Peer(
                        id = entry.peerId,
                        name = entry.name,
                        username = entry.username,
                        userId = entry.userId,
                        avatarPath = entry.avatarPath,
                        route = RouteMode.ONLINE,
                        isAccepted = false
                    )
                    openChat(target)
                }
            },
            onThirdAction = { entry ->
                val svc = relayService ?: return@FriendRequestAdapter
                lifecycleScope.launch {
                    svc.removeFollowerFromMe(entry)
                    Toast.makeText(this@MainActivity, "Removed follower", Toast.LENGTH_SHORT).show()
                }
            },
            staffRoleForEntry = { entry -> store.badgeRoleFor(entry.userId, entry.username, entry.peerId) }
        )
        rvFollowers.layoutManager = LinearLayoutManager(this)
        rvFollowers.adapter = followersAdapter

        messageReqAdapter = FriendRequestAdapter(
            mode = FriendRequestAdapter.Mode.MESSAGE_REQUEST,
            previewForEntry = { entry -> latestMsgRequestPreviews[entry.id].orEmpty() },
            onProfileClick = { entry -> openEntryUserProfile(entry) },
            onAccept = { entry ->
                val svc = relayService ?: return@FriendRequestAdapter
                val mr = MessageRequestEntry(
                    id = entry.id,
                    peerId = entry.peerId,
                    userId = entry.userId,
                    name = entry.name,
                    username = entry.username,
                    preview = latestMsgRequestPreviews[entry.id].orEmpty(),
                    avatarPath = entry.avatarPath,
                    timestamp = entry.timestamp
                )
                lifecycleScope.launch {
                    val peer = svc.acceptMessageRequest(mr)
                    Toast.makeText(this@MainActivity, "Accepted chat with ${peer.displayTitle()}", Toast.LENGTH_SHORT).show()
                    openChat(peer)
                }
            },
            onRejectOrCancel = { entry ->
                val svc = relayService ?: return@FriendRequestAdapter
                val mr = MessageRequestEntry(
                    id = entry.id,
                    peerId = entry.peerId,
                    userId = entry.userId,
                    name = entry.name,
                    username = entry.username,
                    timestamp = entry.timestamp
                )
                lifecycleScope.launch {
                    svc.deleteMessageRequest(mr)
                    Toast.makeText(this@MainActivity, "Message request deleted", Toast.LENGTH_SHORT).show()
                }
            },
            onThirdAction = { entry ->
                val svc = relayService
                store.setBlocked(entry.id, true)
                svc?.let {
                    lifecycleScope.launch {
                        it.deleteMessageRequest(
                            MessageRequestEntry(
                                id = entry.id,
                                peerId = entry.peerId,
                                userId = entry.userId,
                                name = entry.name,
                                username = entry.username
                            )
                        )
                    }
                }
                Toast.makeText(this, "Blocked @${entry.username.ifBlank { entry.name }}", Toast.LENGTH_SHORT).show()
            },
            staffRoleForEntry = { entry -> store.badgeRoleFor(entry.userId, entry.username, entry.peerId) }
        )
        rvMessageRequests.layoutManager = LinearLayoutManager(this)
        rvMessageRequests.adapter = messageReqAdapter

        friendsListAdapter = FriendAdapter(
            staffRoleForPeer = { p -> store.badgeRoleFor(p.userId, p.username, p.id) },
            isPeerOnline = { p -> isPeerActiveOnline(p) },
            onProfileClick = { p -> openPeerUserProfile(p) },
            onMessageClick = { p -> openChat(p) },
            onMoreClick = { p -> showFriendOptionsBottomSheet(p) }
        )
        rvFriendsList.layoutManager = LinearLayoutManager(this)
        rvFriendsList.adapter = friendsListAdapter

        outgoingReqAdapter = FriendRequestAdapter(
            mode = FriendRequestAdapter.Mode.OUTGOING,
            onProfileClick = { entry -> openEntryUserProfile(entry) },
            onRejectOrCancel = { entry ->
                val svc = relayService ?: return@FriendRequestAdapter
                lifecycleScope.launch {
                    val res = svc.cancelOutgoingRequest(entry)
                    res.onSuccess {
                        Toast.makeText(this@MainActivity, "Request cancelled", Toast.LENGTH_SHORT).show()
                    }.onFailure { err ->
                        Toast.makeText(
                            this@MainActivity,
                            err.message ?: "Could not cancel request",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            },
            staffRoleForEntry = { entry -> store.badgeRoleFor(entry.userId, entry.username, entry.peerId) }
        )
        rvOutgoingRequests.layoutManager = LinearLayoutManager(this)
        rvOutgoingRequests.adapter = outgoingReqAdapter

        chatAdapter = ChatAdapter(
            onAttachmentClick = { msg -> handleAttachmentClick(msg) },
            onMessageLongClick = { msg ->
                rvMessages.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                showMessageActionsMenu(msg)
            },
            onVoiceSpeedClick = { mediaEngine.cyclePlaybackSpeed() },
            onTranscribeClick = { msg -> startVoiceTranscription(msg) }
        )
        if (store.accentBubbleHex.isNotBlank()) {
            chatAdapter.setBubbleAccentColor(store.accentBubbleHex)
        }
        val lm = LinearLayoutManager(this).apply { stackFromEnd = true }
        rvMessages.layoutManager = lm
        rvMessages.adapter = chatAdapter

        // Telegram-style Swipe-to-Reply with haptic tick
        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.RIGHT) {
            override fun onMove(rv: RecyclerView, vh: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder) = false
            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {
                val pos = vh.adapterPosition
                val msg = chatAdapter.getItemAt(pos)
                chatAdapter.notifyItemChanged(pos)
                if (msg != null && !msg.deleted) {
                    rvMessages.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    startReplyingTo(msg)
                }
            }
        }).attachToRecyclerView(rvMessages)

        noteAdapter = NoteAdapter(
            onMyNoteBubbleClick = { openMyNoteComposer() },
            onMyStoryAvatarClick = { openMyStoryOrComposer() },
            onPeerStoryOrNoteClick = { peer, story, note, bubbleTapped ->
                if (!isCurrentlyOnline()) {
                    openChat(peer)
                } else if (bubbleTapped && note != null) {
                    showPeerNoteViewCard(peer, note)
                } else if (story != null) {
                    storyViewerLauncher.launch(StoryViewerActivity.createIntent(this, story.id))
                } else if (note != null) {
                    showPeerNoteViewCard(peer, note)
                } else {
                    openChat(peer)
                }
            }
        )
        rvNotesStrip.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        rvNotesStrip.adapter = noteAdapter
        renderNotesStrip(store.getActiveNotes())
    }

    private fun setupListeners() {
        // --- 2-Step Gmail OTP Auth ---
        findViewById<View>(R.id.btnPickGmailAccount).setOnClickListener { launchGmailAccountPicker() }
        btnAuthContinue.setOnClickListener { requestGmailOtp() }
        btnVerifyOtp.setOnClickListener { submitOtpVerification() }
        btnResendOtp.setOnClickListener {
            if (resendSecondsLeft <= 0) sendOtpRequest(pendingAuthEmail, isResend = true)
        }
        findViewById<View>(R.id.btnOtpChangeEmail).setOnClickListener {
            resendTimerJob?.cancel()
            layoutAuthStep2.visibility = View.GONE
            layoutAuthStep1.visibility = View.VISIBLE
        }

        // --- Home Header & Overflow Menu ---
        btnHomeCamera.setOnClickListener { openCameraShortcut() }
        btnHomeSearch.setOnClickListener { toggleFriendsSearchBar() }
        findViewById<View>(R.id.btnHomeMenu).setOnClickListener { showHomeOverflowMenu(it) }
        etFriendsSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString()?.trim().orEmpty()
                friendsSearchQuery = q
                btnClearFriendsSearch.visibility = if (q.isNotEmpty()) View.VISIBLE else View.GONE
                handleLiveFriendsSearch(q)
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        btnClearFriendsSearch.setOnClickListener { etFriendsSearch.setText("") }
        tvFriendRequestsSeeAll.setOnClickListener {
            showAllFriendRequests = !showAllFriendRequests
            renderFriendRequestsSection(store.getIncomingRequests())
        }
        findViewById<View>(R.id.cardProfileBio).setOnClickListener { showEditStatusDialog() }
        btnFabNewChat.setOnClickListener { showAddContactDialog(isGroup = false) }

        // --- Authentic Discord 2-Column Community Listeners ---
        findViewById<View>(R.id.rowDiscordHomeItem).setOnClickListener { selectDiscordHomeMode() }
        findViewById<View>(R.id.btnDiscordRailAdd).setOnClickListener { showCreateCommunityBottomSheet() }
        findViewById<View>(R.id.btnDiscordRailJoin).setOnClickListener { showJoinByInviteCodeDialog() }
        findViewById<View>(R.id.btnDiscordRailAnon).setOnClickListener { showAnonymousModeSheet() }
        findViewById<View>(R.id.layoutCommMiniProfile).setOnClickListener {
            UserProfileActivity.start(
                context = this,
                username = store.username,
                userId = store.userId,
                deviceId = store.deviceId,
                displayName = store.displayName,
                bio = store.aboutStatus,
                avatarPath = store.profileAvatarPath,
                publicKey = store.publicKeyBase64
            )
        }
        btnCommunityAnonymous.setOnClickListener { showAnonymousModeSheet() }
        findViewById<View>(R.id.btnCommunityAllSettings).setOnClickListener { showAllSettingsBottomSheet() }
        findViewById<View>(R.id.rowDiscordServerHeader).setOnClickListener { showDiscordServerSettingsSheet() }
        findViewById<View>(R.id.btnDiscordServerInvite).setOnClickListener {
            val srv = allHubItems.firstOrNull { it.id == discordSelectedServerId } ?: return@setOnClickListener
            InviteFriendSheetHelper.show(
                activity = this,
                store = store,
                relayService = relayService,
                hub = srv
            )
        }
        findViewById<View>(R.id.btnDiscordServerAdd).setOnClickListener { showCreateCommunityBottomSheet() }
        findViewById<View>(R.id.btnDiscordMsgCreate).setOnClickListener { showCreateCommunityBottomSheet() }
        findViewById<View>(R.id.btnDiscordAddFriend).setOnClickListener { showAddContactDialog(isGroup = false) }
        btnDiscordMsgRequests.setOnClickListener { selectTab(HomeTab.REQUESTS) }
        findViewById<View>(R.id.btnDiscordMsgSearchToggle).setOnClickListener {
            val next = if (etDiscordMsgSearch.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            etDiscordMsgSearch.visibility = next
            if (next == View.GONE) {
                discordMsgQuery = ""
                etDiscordMsgSearch.setText("")
            }
        }
        etDiscordChannelSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                discordChannelQuery = s?.toString().orEmpty()
                renderDiscordRightPanel()
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        etDiscordMsgSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                discordMsgQuery = s?.toString().orEmpty()
                renderDiscordMessagesList()
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        chipHubAll.setOnClickListener { setHubFilter(null) }
        chipHubChannels.setOnClickListener { setHubFilter(CommunityHubType.CHANNEL) }
        chipHubGroups.setOnClickListener { setHubFilter(CommunityHubType.GROUP) }
        findViewById<View>(R.id.btnJoinInviteCode).setOnClickListener { showJoinByInviteCodeDialog() }

        // --- Search bar ---
        etSearchChats.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString()?.trim().orEmpty()
                btnClearSearch.visibility = if (searchQuery.isNotEmpty()) View.VISIBLE else View.GONE
                refreshPeersList()
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        btnClearSearch.setOnClickListener { etSearchChats.setText("") }

        // --- Filter Chips ---
        chipAll.setOnClickListener { selectFilter(ChatFilter.ALL) }
        chipUnread.setOnClickListener { selectFilter(ChatFilter.UNREAD) }
        chipOnline.setOnClickListener { selectFilter(ChatFilter.ONLINE) }
        chipMesh.setOnClickListener { selectFilter(ChatFilter.MESH) }
        chipFavorites.setOnClickListener { selectFilter(ChatFilter.FAVORITES) }
        chipGroups.setOnClickListener { selectFilter(ChatFilter.GROUPS) }
        chipReqSuggestions.setOnClickListener { selectRequestsFilter(RequestsFilter.SUGGESTIONS) }
        chipReqFriends.setOnClickListener { selectRequestsFilter(RequestsFilter.YOUR_FRIENDS) }
        chipReqFollowers.setOnClickListener { selectRequestsFilter(RequestsFilter.FOLLOWERS) }
        chipReqAllMembers.setOnClickListener { selectRequestsFilter(RequestsFilter.ALL_MEMBERS) }
        findViewById<View>(R.id.chipAdd).setOnClickListener { showAddContactDialog(isGroup = false) }
        tvRequestGateBanner.setOnClickListener {
            val peer = currentPeer ?: return@setOnClickListener
            val svc = relayService ?: return@setOnClickListener
            val convKey = currentConversationKey ?: peer.canonicalConversationKey()
            val msgReq = store.getMessageRequests().firstOrNull { it.id == convKey }
            if (msgReq != null) {
                lifecycleScope.launch {
                    val accepted = svc.acceptMessageRequest(msgReq)
                    Toast.makeText(this@MainActivity, "Accepted chat with ${accepted.displayTitle()}", Toast.LENGTH_SHORT).show()
                    openChat(accepted)
                }
                return@setOnClickListener
            }
            val incReq = store.getIncomingRequests().firstOrNull { it.id == convKey }
            if (incReq != null) {
                lifecycleScope.launch {
                    val res = svc.acceptFriendRequestResult(incReq)
                    res.onSuccess { accepted ->
                        Toast.makeText(this@MainActivity, "Confirmed friend ${accepted.displayTitle()}", Toast.LENGTH_SHORT).show()
                        openChat(accepted)
                    }.onFailure { err ->
                        Toast.makeText(this@MainActivity, err.message ?: "Could not confirm friend", Toast.LENGTH_LONG).show()
                    }
                }
                return@setOnClickListener
            }
            lifecycleScope.launch {
                val res = svc.sendFriendRequest(peer)
                if (res.isFailure) {
                    Toast.makeText(this@MainActivity, res.exceptionOrNull()?.message ?: "Cannot send request", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this@MainActivity, "Friend request sent to ${peer.displayTitle()}", Toast.LENGTH_SHORT).show()
                }
            }
        }
        findViewById<View>(R.id.btnCancelReply).setOnClickListener { clearReplyBar() }
        findViewById<View>(R.id.btnUnpinBanner).setOnClickListener {
            val convKey = currentConversationKey ?: return@setOnClickListener
            val pinned = store.getPinnedMessage(convKey) ?: return@setOnClickListener
            store.togglePinMessage(convKey, pinned.id)
            relayService?.sendPinMessageAsync(convKey, pinned.id, false)
            refreshPinnedBanner(convKey)
        }
        layoutQuickWave.setOnClickListener {
            val convKey = currentConversationKey ?: return@setOnClickListener
            layoutQuickWave.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val svc = relayService ?: return@setOnClickListener
            lifecycleScope.launch { svc.sendText(convKey, "👋") }
        }

        // --- 4 Bottom Navigation Tabs (Chats, Community, Requests, Calls) ---
        findViewById<View>(R.id.navChats).setOnClickListener { selectTab(HomeTab.CHATS) }
        findViewById<View>(R.id.navCommunity).setOnClickListener {
            selectTab(HomeTab.COMMUNITY)
        }
        findViewById<View>(R.id.navRequests).setOnClickListener { selectTab(HomeTab.REQUESTS) }
        findViewById<View>(R.id.navCalls).setOnClickListener { selectTab(HomeTab.CALLS) }

        // --- Chat Screen ---
        findViewById<View>(R.id.btnChatBack).setOnClickListener { closeChat() }
        findViewById<View>(R.id.rowChatHeaderProfile).setOnClickListener { openContactInfoScreen() }
        tvBlockedBanner.setOnClickListener { toggleBlockCurrentPeer() }

        // --- Contact Info Screen ---
        findViewById<View>(R.id.btnContactInfoBack).setOnClickListener { closeContactInfoScreen() }
        findViewById<View>(R.id.btnInfoAudioCall).setOnClickListener {
            currentPeer?.let { startLocalCall(it, isVideo = false) }
        }
        findViewById<View>(R.id.btnInfoVideoCall).setOnClickListener {
            currentPeer?.let { startLocalCall(it, isVideo = true) }
        }
        findViewById<View>(R.id.btnInfoSearchChat).setOnClickListener {
            closeContactInfoScreen()
            closeChat()
            etSearchChats.requestFocus()
        }
        findViewById<View>(R.id.rowInfoNickname).setOnClickListener { showSetNicknameDialog() }
        findViewById<View>(R.id.rowInfoMedia).setOnClickListener { showMediaSummaryDialog() }
        findViewById<View>(R.id.rowInfoDisappear).setOnClickListener { showDisappearingTimerDialog() }
        findViewById<View>(R.id.rowInfoBlock).setOnClickListener { toggleBlockCurrentPeer() }
        findViewById<View>(R.id.rowInfoReport).setOnClickListener {
            currentPeer?.let { showReportDirectUserDialog(it, "PROFILE") }
        }
        rowInfoAdminMod.setOnClickListener {
            val p = currentPeer ?: return@setOnClickListener
            if (store.hasStaffAccess) {
                AdminDashboardActivity.start(this, p.username.ifBlank { p.userId })
            }
        }
        findViewById<View>(R.id.btnSuspendedLogout).setOnClickListener {
            resendTimerJob?.cancel()
            store.signOut()
            stopAndUnbindRelayService()
            currentPeer = null
            layoutSuspendedLock.visibility = View.GONE
            showAuthScreen()
        }
        findViewById<View>(R.id.btnAppLockUnlock).setOnClickListener { verifyAppLockInput() }
        findViewById<View>(R.id.btnAppLockBiometric).setOnClickListener { launchDeviceCredentialUnlock() }
        findViewById<View>(R.id.rowInfoClearChat).setOnClickListener {
            val peer = currentPeer ?: return@setOnClickListener
            store.clearChat(peer.id)
            chatAdapter.submitList(emptyList())
            openContactInfoScreen()
            Toast.makeText(this, "Chat cleared", Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.rowInfoDeleteChat).setOnClickListener {
            val peer = currentPeer ?: return@setOnClickListener
            AlertDialog.Builder(this)
                .setTitle("Delete chat?")
                .setMessage("Remove ${peer.displayTitle()} and all message history?")
                .setPositiveButton("Delete") { _, _ ->
                    store.removeContact(peer.id)
                    closeContactInfoScreen()
                    closeChat()
                    refreshPeersList()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
        findViewById<View>(R.id.btnAudioCall).setOnClickListener {
            currentPeer?.let { startLocalCall(it, isVideo = false) }
        }
        findViewById<View>(R.id.btnVideoCall).setOnClickListener {
            currentPeer?.let { startLocalCall(it, isVideo = true) }
        }
        findViewById<View>(R.id.btnChatMenu).setOnClickListener { showChatOverflowMenu(it) }
        findViewById<View>(R.id.btnAttach).setOnClickListener { showAttachmentBottomSheet() }
        findViewById<View>(R.id.btnChatCamera).setOnClickListener { openCameraShortcut() }
        btnChatDictate.setOnClickListener {
            if (isRecordingVoice) {
                Toast.makeText(this, "Finish voice note recording first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            chatDictationHelper.toggle()
        }
        findViewById<View>(R.id.btnEmoji).setOnClickListener {
            etMessage.append("😊")
            etMessage.setSelection(etMessage.text.length)
        }

        etMessage.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val hasText = !s.isNullOrBlank()
                btnSend.visibility = if (hasText && !isRecordingVoice) View.VISIBLE else View.GONE
                btnVoice.visibility = if (hasText && !isRecordingVoice) View.GONE else View.VISIBLE
                val convKey = currentConversationKey
                if (convKey != null && convKey != AppStore.SAVED_MESSAGES_KEY) {
                    val now = System.currentTimeMillis()
                    if (hasText && now - lastTypingSentMs > 2200L) {
                        lastTypingSentMs = now
                        relayService?.sendTypingAsync(convKey, true)
                    } else if (!hasText && lastTypingSentMs > 0L) {
                        lastTypingSentMs = 0L
                        relayService?.sendTypingAsync(convKey, false)
                    }
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        btnSend.setOnClickListener { sendCurrentText() }
        setupVoiceMicTouchAndTap()
        findViewById<View>(R.id.btnCancelRecording).setOnClickListener { cancelVoiceRecording() }
        findViewById<View>(R.id.btnSendRecording).setOnClickListener { finishAndSendVoiceNote() }

        // --- Profile & Settings Screen ---
        findViewById<View>(R.id.btnProfileBack).setOnClickListener { closeProfileScreen() }
        findViewById<View>(R.id.btnProfileSearch).setOnClickListener {
            closeProfileScreen()
            etSearchChats.requestFocus()
        }
        findViewById<View>(R.id.btnProfileQr).setOnClickListener { showQrIdDialog() }
        findViewById<View>(R.id.btnProfileEdit).setOnClickListener { showProfilePhotoSheet() }
        findViewById<View>(R.id.layoutProfileAvatarWrap).setOnClickListener { showProfilePhotoSheet() }
        findViewById<View>(R.id.rowProfileName).setOnClickListener { showEditProfileDialog() }
        tvProfileStatusBubble.setOnClickListener { showEditStatusDialog() }

        layoutMiniCallBar.setOnClickListener {
            val active = relayService?.activeCall?.value ?: return@setOnClickListener
            if (active.callId.isNotBlank()) {
                CallActivity.start(
                    this,
                    active.peerId,
                    active.peerName,
                    active.isVideo,
                    active.isIncoming,
                    callId = active.callId
                )
            } else {
                CallActivity.start(this, active.peerId, active.peerName, active.isVideo, active.isIncoming)
            }
        }
        findViewById<View>(R.id.btnMiniCallEnd).setOnClickListener {
            val svc = relayService ?: return@setOnClickListener
            val active = svc.activeCall.value ?: return@setOnClickListener
            lifecycleScope.launch {
                svc.sendCallControlAllTransports(active.peerId, "CALL_END", active.isVideo)
            }
            svc.setActiveCall(null)
        }

        findViewById<View>(R.id.rowSettingNetwork).setOnClickListener { showNetworkStatusDialog() }
        findViewById<View>(R.id.rowSettingDevices).setOnClickListener { showQrIdDialog() }
        findViewById<View>(R.id.rowSettingAccount).setOnClickListener { showAccountDialog() }
        findViewById<View>(R.id.rowSettingPrivacy).setOnClickListener { showPrivacyDialog() }
        findViewById<View>(R.id.rowSettingLists).setOnClickListener {
            closeProfileScreen()
            selectFilter(ChatFilter.FAVORITES)
        }
        findViewById<View>(R.id.rowSettingChats).setOnClickListener { showThemePicker() }
        findViewById<View>(R.id.rowSettingNotifications).setOnClickListener {
            showNotificationsAndWakeupDialog()
        }
        findViewById<View>(R.id.rowSettingBackup).setOnClickListener {
            startActivity(Intent(this, ChatBackupActivity::class.java))
        }
        findViewById<View>(R.id.rowSettingStorage).setOnClickListener {
            val mediaBytes = File(filesDir, "media").walkTopDown().filter { it.isFile }.sumOf { it.length() }
            val mb = String.format(Locale.US, "%.2f MB", mediaBytes / (1024f * 1024f))
            AlertDialog.Builder(this)
                .setTitle("Storage and data")
                .setMessage("Local media used: $mb\nBlind relay packets use 0 bytes of permanent storage.")
                .setPositiveButton("OK", null)
                .show()
        }
        findViewById<View>(R.id.rowSettingBattery).setOnClickListener {
            checkBatteryOptimization(forceSettings = true)
        }
        findViewById<View>(R.id.rowSettingUpdates).setOnClickListener {
            checkForAppUpdateManually()
        }
        rowSettingAdminDashboard.setOnClickListener {
            if (store.hasStaffAccess) {
                AdminDashboardActivity.start(this)
            }
        }
    }

    private fun showAnonymousModeSheet() {
        val sheet = BottomSheetDialog(this)
        val density = resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#2B2D31"))
                val r = 22f * density
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            setPadding(pad, (14 * density).toInt(), pad, (26 * density).toInt())
        }
        root.addView(TextView(this).apply {
            text = "🎭 Anonymous Mode"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "Chat 1-on-1 anonymously with new people OR hide your name/avatar behind an alias when browsing & chatting in Community."
            setTextColor(android.graphics.Color.parseColor("#949BA4"))
            textSize = 12.5f
            setPadding(0, (6 * density).toInt(), 0, (14 * density).toInt())
        })

        val swAnonMask = androidx.appcompat.widget.SwitchCompat(this).apply {
            text = "Hide Identity in Community (${store.anonAlias()})"
            setTextColor(android.graphics.Color.WHITE)
            isChecked = store.communityAnonymousMode
            setPadding(0, 8, 0, (14 * density).toInt())
            setOnCheckedChangeListener { _, isChecked ->
                store.communityAnonymousMode = isChecked
                refreshCommunityBottomBar()
                Toast.makeText(
                    this@MainActivity,
                    if (isChecked) "Anonymous Mask ON (${store.anonAlias()})" else "Public profile visible",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        root.addView(swAnonMask)

        val genders = arrayOf("Male", "Female", "Anonymous")
        val wantOpts = arrayOf("Anyone", "Male", "Female")
        var chosenMe = store.strangerMyGender
        var chosenWant = store.strangerInterestedIn

        root.addView(TextView(this).apply {
            text = "Anonymous 1-on-1 Match Preferences"
            setTextColor(android.graphics.Color.parseColor("#DBDEE1"))
            textSize = 13f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, 4, 0, (8 * density).toInt())
        })

        fun addChipSelector(title: String, options: Array<String>, initial: String, onPick: (String) -> Unit) {
            root.addView(TextView(this).apply {
                text = title
                setTextColor(android.graphics.Color.parseColor("#949BA4"))
                textSize = 11.5f
                setPadding(0, 4, 0, (4 * density).toInt())
            })
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (10 * density).toInt() }
            }
            val pills = mutableListOf<TextView>()
            fun refresh(sel: String) {
                pills.forEachIndexed { idx, tv ->
                    val on = options[idx].equals(sel, true)
                    tv.setBackgroundResource(if (on) R.drawable.bg_chip_active else R.drawable.bg_chip_inactive)
                    tv.backgroundTintList = ColorStateList.valueOf(
                        android.graphics.Color.parseColor(if (on) "#5865F2" else "#1E1F22")
                    )
                    tv.setTextColor(android.graphics.Color.WHITE)
                }
            }
            options.forEach { opt ->
                val pill = TextView(this).apply {
                    text = opt
                    textSize = 12.5f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    gravity = android.view.Gravity.CENTER
                    setPadding((14 * density).toInt(), (8 * density).toInt(), (14 * density).toInt(), (8 * density).toInt())
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        0,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                        1f
                    ).apply { marginEnd = (6 * density).toInt() }
                    setOnClickListener {
                        onPick(opt)
                        refresh(opt)
                    }
                }
                pills.add(pill)
                row.addView(pill)
            }
            refresh(initial)
            root.addView(row)
        }

        addChipSelector("I am", genders, chosenMe) { chosenMe = it; store.strangerMyGender = it }
        addChipSelector("Interested in", wantOpts, chosenWant) { chosenWant = it; store.strangerInterestedIn = it }

        root.addView(TextView(this).apply {
            text = "💬 Start 1-on-1 Anonymous Chat"
            setTextColor(android.graphics.Color.parseColor("#0B141A"))
            textSize = 14.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = android.view.Gravity.CENTER
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#23A55A"))
                cornerRadius = 12f * density
            }
            setPadding(24, (13 * density).toInt(), 24, (13 * density).toInt())
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (6 * density).toInt() }
            setOnClickListener {
                sheet.dismiss()
                if (!isCurrentlyOnline()) {
                    Toast.makeText(this@MainActivity, "Internet connection required for Anonymous 1-on-1 Chat", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                StrangerChatActivity.start(
                    this@MainActivity,
                    chosenMe,
                    chosenWant,
                    ArrayList(store.strangerInterests)
                )
            }
        })

        sheet.setContentView(root)
        sheet.show()
    }

    private fun showAllSettingsBottomSheet() {
        val sheet = BottomSheetDialog(this)
        val density = resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#2B2D31"))
                val r = 22f * density
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            setPadding(pad, (14 * density).toInt(), pad, (24 * density).toInt())
        }
        val myRole = store.myStaffRole()
        root.addView(TextView(this).apply {
            VerifiedBadgeHelper.bindNameWithBadge(
                this,
                store.displayName,
                store.myBadgeRole(),
                "• All Settings"
            )
            setTextColor(android.graphics.Color.WHITE)
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "@${store.username} • ID: ${store.userId}${if (myRole != StaffRole.USER) " [${myRole.badge}]" else ""}"
            setTextColor(android.graphics.Color.parseColor("#949BA4"))
            textSize = 12f
            setPadding(0, (4 * density).toInt(), 0, (14 * density).toInt())
        })

        fun addItem(label: String, textHex: String = "#FFFFFF", bgHex: String = "#1E1F22", onClick: () -> Unit) {
            root.addView(TextView(this).apply {
                text = label
                setTextColor(android.graphics.Color.parseColor(textHex))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(android.graphics.Color.parseColor(bgHex))
                    cornerRadius = 10f * density
                }
                setPadding(24, 18, 24, 18)
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * density).toInt() }
                setOnClickListener {
                    sheet.dismiss()
                    onClick()
                }
            })
        }

        addItem("🔒 Privacy & Request Controls (${store.requestPrivacy.label})") { showPrivacyDialog() }
        addItem("🔔 Notifications & Cloud Wakeup") { showNotificationsAndWakeupDialog() }
        addItem("📶 Network Mode & Offline Wi-Fi/LAN Mesh") { showNetworkStatusDialog() }
        addItem("☁ Google Drive & Local Chat Backup") {
            startActivity(Intent(this, ChatBackupActivity::class.java))
        }
        addItem("🎭 Anonymous Mode & 1v1 Stranger Chat") { showAnonymousModeSheet() }
        addItem("👤 Full Profile, Theme & Updates", "#FFFFFF", "#5865F2") { openProfileScreen() }
        if (store.hasStaffAccess) {
            addItem("🛡 Owner / Admin Dashboard", "#FBBF24", "#2B2212") {
                AdminDashboardActivity.start(this)
            }
        }
        sheet.setContentView(root)
        sheet.show()
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    layoutAuthScreen.visibility == View.VISIBLE -> {
                        if (layoutAuthStep2.visibility == View.VISIBLE) {
                            resendTimerJob?.cancel()
                            layoutAuthStep2.visibility = View.GONE
                            layoutAuthStep1.visibility = View.VISIBLE
                        } else {
                            // Strictly block bypassing auth screen into app
                            finish()
                        }
                    }
                    layoutContactInfoScreen.visibility == View.VISIBLE -> closeContactInfoScreen()
                    layoutProfileScreen.visibility == View.VISIBLE -> closeProfileScreen()
                    layoutChatScreen.visibility == View.VISIBLE -> closeChat()
                    currentTab != HomeTab.CHATS -> selectTab(HomeTab.CHATS)
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    // ==================== AUTH (GOOGLE APPS SCRIPT GMAIL OTP) ====================

    private fun showAuthScreen() {
        layoutAuthScreen.visibility = View.VISIBLE
        layoutAuthStep1.visibility = View.VISIBLE
        layoutAuthStep2.visibility = View.GONE
        layoutPeersScreen.visibility = View.GONE
        layoutChatScreen.visibility = View.GONE
        layoutProfileScreen.visibility = View.GONE
    }

    private fun launchGmailAccountPicker() {
        runCatching {
            val intent = AccountManager.newChooseAccountIntent(
                null, null, arrayOf("com.google"), null, null, null, null
            )
            gmailPickerLauncher.launch(intent)
        }.onFailure {
            Toast.makeText(this, "Enter your Gmail address below", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestGmailOtp() {
        val email = etAuthEmail.text?.toString()?.trim()?.lowercase().orEmpty()
        val rawName = etAuthName.text?.toString()?.trim().orEmpty()
        val user = etAuthUsername.text?.toString()?.trim()?.lowercase()?.removePrefix("@").orEmpty()

        if (!Patterns.EMAIL_ADDRESS.matcher(email).matches() || !email.endsWith("@gmail.com")) {
            etAuthEmail.error = "Enter a valid @gmail.com address"
            etAuthEmail.requestFocus()
            return
        }
        val name = rawName.ifBlank {
            email.substringBefore("@").replaceFirstChar { it.uppercaseChar() }.ifEmpty { "User" }
        }
        pendingAuthEmail = email
        pendingAuthName = name
        pendingAuthUsername = user
        sendOtpRequest(email, isResend = false)
    }

    private fun sendOtpRequest(email: String, isResend: Boolean) {
        if (!OtpAuthManager.isConfigured()) {
            AlertDialog.Builder(this)
                .setTitle("Google Apps Script URL Required")
                .setMessage(
                    "Set your deployed script.google.com Web App URL inside OtpAuthManager.kt:\n\n" +
                        "OTP_SCRIPT_URL = \"https://script.google.com/macros/s/.../exec\"\n\n" +
                        "Then rebuild to send real 6-digit OTP emails."
                )
                .setPositiveButton("OK", null)
                .show()
            return
        }

        pbAuthSend.visibility = View.VISIBLE
        btnAuthContinue.isEnabled = false
        lifecycleScope.launch {
            val res = OtpAuthManager.sendOtp(email)
            pbAuthSend.visibility = View.GONE
            btnAuthContinue.isEnabled = true

            if (res.success) {
                if (!isResend) {
                    layoutAuthStep1.visibility = View.GONE
                    layoutAuthStep2.visibility = View.VISIBLE
                    tvOtpSentTo.text =
                        "A 6-digit verification code was sent to $email\n(Check Spam/Updates folder if you don't see it)"
                    etOtpCode.setText("")
                }
                startResendCountdown()
                Toast.makeText(this@MainActivity, "OTP sent to $email", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@MainActivity, res.message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun startResendCountdown() {
        resendTimerJob?.cancel()
        resendSecondsLeft = 60
        resendTimerJob = lifecycleScope.launch {
            while (isActive && resendSecondsLeft > 0) {
                btnResendOtp.text = "Resend in ${resendSecondsLeft}s"
                btnResendOtp.alpha = 0.5f
                delay(1000)
                resendSecondsLeft--
            }
            btnResendOtp.text = getString(R.string.otp_resend)
            btnResendOtp.alpha = 1.0f
        }
    }

    private fun submitOtpVerification() {
        val code = etOtpCode.text?.toString()?.trim().orEmpty()
        if (code.length != 6) {
            etOtpCode.error = "Enter the 6-digit OTP code"
            return
        }

        pbAuthVerify.visibility = View.VISIBLE
        btnVerifyOtp.isEnabled = false
        lifecycleScope.launch {
            val res = OtpAuthManager.verifyOtp(pendingAuthEmail, code)
            pbAuthVerify.visibility = View.GONE
            btnVerifyOtp.isEnabled = true

            if (res.success) {
                resendTimerJob?.cancel()
                store.signInWithGmail(pendingAuthEmail, pendingAuthName, pendingAuthUsername)
                FirebaseSyncManager.ensureSequentialUserIdAllocated(this@MainActivity, store)
                if (store.isOwner) {
                    FirebaseSyncManager.migrateExistingUsersToSequentialIds(
                        this@MainActivity,
                        store,
                        onlyIfNeeded = true
                    )
                }
                FirebaseSyncManager.fetchAndRegisterFcmToken(this@MainActivity, store)
                relayService?.onlineTransport?.updateSubscriptions()
                relayService?.startFirebaseCloudSync()
                runPostLoginDriveRestore(isRetryAfterConsent = false)
            } else {
                etOtpCode.error = res.message
                Toast.makeText(this@MainActivity, res.message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun runPostLoginDriveRestore(isRetryAfterConsent: Boolean) {
        val bar = ProgressBar(this).apply { isIndeterminate = true; setPadding(0, 24, 0, 12) }
        val progressDlg = AlertDialog.Builder(this)
            .setTitle("Restoring your chats from Google Drive…")
            .setMessage("Checking your private Drive appDataFolder for an encrypted backup…")
            .setView(bar)
            .setCancelable(false)
            .show()

        lifecycleScope.launch {
            val res = DriveBackupManager.restoreFromGoogleDrive(
                this@MainActivity,
                store,
                allowConsentPrompt = !isRetryAfterConsent
            )
            progressDlg.dismiss()
            when (res) {
                is DriveOpResult.Success -> {
                    Toast.makeText(this@MainActivity, res.message, Toast.LENGTH_LONG).show()
                    finishPostLoginFlow(offerBackupSetup = false)
                }
                is DriveOpResult.NeedsConsent -> {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Restore from Google Drive?")
                        .setMessage("Check your private Google Drive appDataFolder for an existing AM Air sms chat backup?")
                        .setPositiveButton("Connect Google Drive") { _, _ ->
                            driveRestoreConsentLauncher.launch(res.consentIntent)
                        }
                        .setNegativeButton("Skip for now") { _, _ ->
                            finishPostLoginFlow(offerBackupSetup = true)
                        }
                        .setCancelable(false)
                        .show()
                }
                is DriveOpResult.Failure -> {
                    finishPostLoginFlow(offerBackupSetup = !store.backupPromptShown)
                }
            }
        }
    }

    private fun finishPostLoginFlow(offerBackupSetup: Boolean) {
        showHomeScreen()
        // ZERO startup permission/toggle popups after login
        FirebaseSyncManager.fetchAndRegisterFcmToken(this, store)
        startRelayAnchor()
        checkForAppUpdateSilently()
        if (offerBackupSetup && !store.backupPromptShown) {
            store.backupPromptShown = true
        }
        val pendingInvite = store.pendingInviteCode
        if (pendingInvite.isNotBlank()) {
            resolveAndOpenPendingInvite(pendingInvite)
        }
    }

    // ==================== HOME / TABS / FILTERS ====================

    private fun showHomeScreen() {
        layoutAuthScreen.visibility = View.GONE
        layoutPeersScreen.visibility = View.VISIBLE
        layoutChatScreen.visibility = View.GONE
        layoutProfileScreen.visibility = View.GONE
        selectTab(currentTab)
        refreshPeersList()
        refreshCommunityBottomBar()
        CommunityHubRepository.startHubListSync(this, store)
        updateSuspensionLockUi(store.getMyActiveRestriction())
        store.healPeerDisplayNamesFromCache()
        FirebaseSyncManager.syncMissingPeerDisplayNames(this, store)
        if (!autoUidMigrationStarted) {
            autoUidMigrationStarted = true
            lifecycleScope.launch {
                FirebaseSyncManager.ensureSequentialUserIdAllocated(this@MainActivity, store)
                if (store.isOwner) {
                    val migRes = FirebaseSyncManager.migrateExistingUsersToSequentialIds(
                        this@MainActivity,
                        store,
                        onlyIfNeeded = true
                    )
                    migRes.onSuccess { summary ->
                        if (summary.migratedCount > 0) {
                            Toast.makeText(this@MainActivity, summary.summaryText(), Toast.LENGTH_LONG).show()
                            refreshPeersList()
                            refreshFriendsSection()
                            refreshDiscoverDirectory(store.getDiscoverUsers())
                        }
                    }
                }
                refreshOwnProfileRoleUi()
            }
        }
        if (DriveBackupManager.shouldRunAutoBackup(this, store)) {
            lifecycleScope.launch {
                DriveBackupManager.backupToGoogleDrive(this@MainActivity, store)
            }
        }
    }

    private fun selectTab(tab: HomeTab) {
        currentTab = tab
        tabChats.visibility = if (tab == HomeTab.CHATS) View.VISIBLE else View.GONE
        tabCommunity.visibility = if (tab == HomeTab.COMMUNITY) View.VISIBLE else View.GONE
        tabRequests.visibility = if (tab == HomeTab.REQUESTS) View.VISIBLE else View.GONE
        tabCalls.visibility = if (tab == HomeTab.CALLS) View.VISIBLE else View.GONE

        pillChats.visibility = if (tab == HomeTab.CHATS) View.VISIBLE else View.INVISIBLE
        pillCommunity.visibility = if (tab == HomeTab.COMMUNITY) View.VISIBLE else View.INVISIBLE
        pillRequests.visibility = if (tab == HomeTab.REQUESTS) View.VISIBLE else View.INVISIBLE
        pillCalls.visibility = if (tab == HomeTab.CALLS) View.VISIBLE else View.INVISIBLE

        val activeColor = ContextCompat.getColor(this, R.color.wa_text_primary)
        val idleColor = ContextCompat.getColor(this, R.color.wa_text_secondary)
        labelChats.setTextColor(if (tab == HomeTab.CHATS) activeColor else idleColor)
        labelCommunity.setTextColor(if (tab == HomeTab.COMMUNITY) activeColor else idleColor)
        labelRequests.setTextColor(if (tab == HomeTab.REQUESTS) activeColor else idleColor)
        labelCalls.setTextColor(if (tab == HomeTab.CALLS) activeColor else idleColor)

        tvHomeTitle.text = when (tab) {
            HomeTab.CHATS -> getString(R.string.app_name)
            HomeTab.COMMUNITY -> "Community"
            HomeTab.REQUESTS -> "Friends"
            HomeTab.CALLS -> "Calls"
        }

        layoutHomeTopBar.visibility = if (tab == HomeTab.COMMUNITY) View.GONE else View.VISIBLE
        btnHomeCamera.visibility = if (tab == HomeTab.REQUESTS) View.GONE else View.VISIBLE
        btnHomeSearch.visibility = if (tab == HomeTab.REQUESTS) View.VISIBLE else View.GONE
        btnFabNewChat.visibility = if (tab == HomeTab.CHATS) View.VISIBLE else View.GONE
        if (tab == HomeTab.COMMUNITY) {
            CommunityHubRepository.startHubListSync(this, store)
            val srvId = discordSelectedServerId
            if (srvId != null) {
                CommunityHubRepository.listenCommunityChannels(this, srvId)
            }
            renderDiscordCommunityUi()
        }
        if (tab == HomeTab.REQUESTS) {
            relayService?.onlineTransport?.publishDirectoryPresenceNow()
            renderFriendRequestsSection(store.getIncomingRequests())
            refreshFriendsSection()
            refreshDiscoverDirectory(store.getDiscoverUsers())
            selectRequestsFilter(currentReqFilter)
        }
        if (tab == HomeTab.CALLS) renderCallLogs()
    }

    private fun toggleFriendsSearchBar() {
        val nextShow = layoutFriendsSearchBar.visibility != View.VISIBLE
        layoutFriendsSearchBar.visibility = if (nextShow) View.VISIBLE else View.GONE
        if (nextShow) {
            etFriendsSearch.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            imm?.showSoftInput(etFriendsSearch, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        } else {
            etFriendsSearch.setText("")
            friendsSearchQuery = ""
            layoutFriendsSearchResults.visibility = View.GONE
        }
    }

    private fun handleLiveFriendsSearch(rawQuery: String) {
        if (rawQuery.isBlank()) {
            friendsSearchJob?.cancel()
            layoutFriendsSearchResults.visibility = View.GONE
            return
        }
        layoutFriendsSearchResults.visibility = View.VISIBLE
        renderFriendsSearchResults(rawQuery, store.getDiscoverUsers())
        friendsSearchJob?.cancel()
        friendsSearchJob = lifecycleScope.launch {
            delay(180L)
            val hits = FirebaseSyncManager.searchUsersInFirestore(this@MainActivity, store, rawQuery)
            if (friendsSearchQuery == rawQuery) {
                val merged = (hits + store.getDiscoverUsers())
                    .distinctBy { it.username.lowercase().ifBlank { it.deviceId } }
                renderFriendsSearchResults(rawQuery, merged)
            }
        }
    }

    private fun renderFriendsSearchResults(rawQuery: String, source: List<DiscoverUser>) {
        val q = rawQuery.trim().removePrefix("@").lowercase()
        if (q.isEmpty()) {
            layoutFriendsSearchResults.visibility = View.GONE
            return
        }
        val paddedQueryUid = AppStore.normalizeUidQuery(q)
        val matches = source.filter { u ->
            if (u.deviceId == store.deviceId || u.username.equals(store.username, ignoreCase = true)) {
                return@filter false
            }
            if (store.isBlocked(u.username)) return@filter false
            u.name.lowercase().contains(q) ||
                u.username.lowercase().contains(q) ||
                u.userId.lowercase().contains(q) ||
                (paddedQueryUid.isNotEmpty() && AppStore.normalizeUidQuery(u.userId) == paddedQueryUid)
        }.sortedByDescending { u ->
            when {
                u.username.equals(q, true) ||
                    u.userId.equals(q, true) ||
                    (paddedQueryUid.isNotEmpty() && AppStore.normalizeUidQuery(u.userId) == paddedQueryUid) -> 3
                u.username.startsWith(q, true) || u.name.startsWith(q, true) -> 2
                else -> 1
            }
        }
        searchDirectoryAdapter.submitList(matches)
        tvFriendsSearchCount.text = matches.size.toString()
        tvEmptyFriendsSearch.visibility = if (matches.isEmpty()) View.VISIBLE else View.GONE
        if (matches.isEmpty()) {
            tvEmptyFriendsSearch.text = "No AM Air sms account matching \"$rawQuery\""
        }
        rvFriendsSearchResults.visibility = if (matches.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun renderFriendRequestsSection(list: List<com.airhybrid.app.core.FriendRequestEntry>) {
        val count = list.size
        tvIncomingReqCount.text = "($count)"
        val visible = if (showAllFriendRequests || count <= 3) list else list.take(3)
        incomingReqAdapter.submitList(visible)
        tvFriendRequestsSeeAll.visibility = if (count > 3) View.VISIBLE else View.GONE
        tvFriendRequestsSeeAll.text = if (showAllFriendRequests) "Show Less" else "See All ($count)"
        tvEmptyIncomingRequests.visibility = if (count == 0) View.VISIBLE else View.GONE
        rvIncomingRequests.visibility = if (count == 0) View.GONE else View.VISIBLE
    }

    private fun updateRequestsBadgeCount() {
        val incCount = store.getIncomingRequests().size
        val msgCount = store.getMessageRequests().size
        val total = incCount + msgCount
        if (total > 0) {
            tvNavRequestsBadge.visibility = View.VISIBLE
            tvNavRequestsBadge.text = if (total > 99) "99+" else total.toString()
        } else {
            tvNavRequestsBadge.visibility = View.GONE
        }
        if (::btnDiscordMsgRequests.isInitialized) {
            btnDiscordMsgRequests.text = "✉ $total"
        }
    }

    private fun selectRequestsFilter(filter: RequestsFilter) {
        currentReqFilter = filter
        val chips = listOf(
            chipReqSuggestions to RequestsFilter.SUGGESTIONS,
            chipReqFriends to RequestsFilter.YOUR_FRIENDS,
            chipReqFollowers to RequestsFilter.FOLLOWERS,
            chipReqAllMembers to RequestsFilter.ALL_MEMBERS
        )
        val activeText = ContextCompat.getColor(this, R.color.wa_chip_active_text)
        val idleText = ContextCompat.getColor(this, R.color.wa_text_secondary)
        chips.forEach { (view, f) ->
            val sel = f == filter
            view.setBackgroundResource(if (sel) R.drawable.bg_chip_active else R.drawable.bg_chip_inactive)
            view.setTextColor(if (sel) activeText else idleText)
        }
        layoutSectionFriendRequests.visibility =
            if (filter == RequestsFilter.SUGGESTIONS) View.VISIBLE else View.GONE
        layoutSectionFriends.visibility =
            if (filter == RequestsFilter.YOUR_FRIENDS) View.VISIBLE else View.GONE
        layoutSectionFollowers.visibility =
            if (filter == RequestsFilter.FOLLOWERS) View.VISIBLE else View.GONE
        val showMsgReqs = filter == RequestsFilter.FOLLOWERS ||
            (filter == RequestsFilter.SUGGESTIONS && store.getMessageRequests().isNotEmpty())
        layoutSectionMessageRequests.visibility = if (showMsgReqs) View.VISIBLE else View.GONE
        layoutSectionDiscover.visibility =
            if (filter == RequestsFilter.SUGGESTIONS || filter == RequestsFilter.ALL_MEMBERS) View.VISIBLE else View.GONE
        tvDiscoverTitle.text =
            if (filter == RequestsFilter.ALL_MEMBERS) "All members" else "People you may know"
        layoutSentRequestsSection.visibility =
            if (filter == RequestsFilter.SUGGESTIONS && store.getOutgoingRequests().isNotEmpty()) {
                View.VISIBLE
            } else {
                View.GONE
            }
        refreshDiscoverDirectory(store.getDiscoverUsers())
        if (filter == RequestsFilter.YOUR_FRIENDS) refreshFriendsSection()
    }

    private fun isPeerActiveOnline(p: Peer): Boolean {
        val pMap = relayService?.peerPresenceFlow?.value.orEmpty()
        val convKey = p.canonicalConversationKey()
        val pres = pMap[convKey]
            ?: pMap[p.username.trim().lowercase().removePrefix("@")]
            ?: pMap[p.userId.trim().lowercase()]
            ?: pMap[p.id.trim().lowercase()]
        if (pres?.online == true) return true
        return p.lastSeen > 0L && (System.currentTimeMillis() - p.lastSeen) < 120_000L
    }

    private fun refreshFriendsSection() {
        val friends = store.getPeers()
            .filter { !it.isGroup && it.canonicalConversationKey() != AppStore.SAVED_MESSAGES_KEY }
        friendsListAdapter.submitList(friends)
        val count = friends.size
        val activeCount = friends.count { isPeerActiveOnline(it) }
        tvFriendsCountHeader.text = "$count friend${if (count == 1) "" else "s"}"
        tvFriendsActiveCount.text = "$activeCount active"
        tvEmptyFriends.visibility = if (friends.isEmpty()) View.VISIBLE else View.GONE
        rvFriendsList.visibility = if (friends.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun showFriendOptionsBottomSheet(peer: Peer) {
        val sheet = BottomSheetDialog(this)
        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(24, 24, 24, 28)
            setBackgroundColor(android.graphics.Color.parseColor("#111B21"))
        }
        val title = TextView(this).apply {
            text = "${peer.displayTitle()} (@${peer.username.ifBlank { peer.canonicalConversationKey() }})"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(16, 8, 16, 18)
        }
        root.addView(title)

        val options = listOf(
            "View Profile" to {
                sheet.dismiss()
                openPeerUserProfile(peer)
            },
            "Message" to {
                sheet.dismiss()
                openChat(peer)
            },
            "Unfriend" to {
                sheet.dismiss()
                val svc = relayService
                if (svc != null) {
                    lifecycleScope.launch { svc.unfriendPeer(peer) }
                } else {
                    store.unfriendPeer(peer.canonicalConversationKey())
                }
                Toast.makeText(this, "Unfriended ${peer.displayTitle()}", Toast.LENGTH_SHORT).show()
            },
            "Unfollow" to {
                sheet.dismiss()
                val svc = relayService
                if (svc != null) {
                    lifecycleScope.launch { svc.unfollowUser(peer.canonicalConversationKey()) }
                } else {
                    store.removeFollowingKey(peer.canonicalConversationKey())
                }
                Toast.makeText(this, "Unfollowed @${peer.username.ifBlank { peer.displayTitle() }}", Toast.LENGTH_SHORT).show()
            },
            "Block" to {
                sheet.dismiss()
                store.setBlocked(peer.canonicalConversationKey(), true)
                refreshPeersList()
                refreshFriendsSection()
                Toast.makeText(this, "Blocked ${peer.displayTitle()}", Toast.LENGTH_SHORT).show()
            }
        )
        options.forEach { (label, onTap) ->
            val tv = TextView(this).apply {
                text = label
                setTextColor(if (label == "Block") android.graphics.Color.parseColor("#F87171") else android.graphics.Color.WHITE)
                textSize = 15f
                setPadding(16, 22, 16, 22)
                setOnClickListener { onTap() }
            }
            root.addView(tv)
        }
        sheet.setContentView(root)
        sheet.show()
    }

    private fun openDiscoverUserProfile(u: DiscoverUser) {
        val peer = store.getPeerByAnyId(u.username) ?: store.getPeerByAnyId(u.deviceId)
        UserProfileActivity.start(
            context = this,
            username = u.username,
            userId = u.userId,
            deviceId = u.deviceId,
            displayName = u.displayTitle(),
            bio = u.bio,
            avatarPath = peer?.avatarPath.orEmpty(),
            publicKey = u.publicKey
        )
    }

    private fun openPeerUserProfile(p: Peer) {
        UserProfileActivity.start(
            context = this,
            username = p.username.ifBlank { p.canonicalConversationKey() },
            userId = p.userId,
            deviceId = p.id,
            displayName = p.displayTitle(),
            bio = p.bio,
            avatarPath = p.avatarPath,
            publicKey = p.publicKeyBase64
        )
    }

    private fun openEntryUserProfile(entry: com.airhybrid.app.core.FriendRequestEntry) {
        val disc = store.getDiscoverUsers().firstOrNull {
            it.username.equals(entry.username, true) || it.deviceId == entry.peerId
        }
        UserProfileActivity.start(
            context = this,
            username = entry.username.ifBlank { entry.id },
            userId = entry.userId,
            deviceId = entry.peerId,
            displayName = entry.name,
            bio = disc?.bio.orEmpty(),
            avatarPath = entry.avatarPath,
            publicKey = disc?.publicKey.orEmpty()
        )
    }

    private fun refreshDiscoverDirectory(users: List<DiscoverUser>) {
        val includeFriends = currentReqFilter == RequestsFilter.ALL_MEMBERS
        val visible = users.filter { u ->
            if (u.deviceId == store.deviceId || u.username.equals(store.username, ignoreCase = true)) {
                return@filter false
            }
            if (store.isBlocked(u.username)) return@filter false
            if (includeFriends) true else {
                val p = store.getPeerByAnyId(u.username) ?: store.getPeerByAnyId(u.deviceId)
                p?.isAccepted != true
            }
        }.sortedByDescending { it.createdAt }
        discoverAdapter.submitList(visible)
        tvDiscoverUsersCount.text = visible.size.toString()
        tvEmptyDiscoverUsers.visibility = if (visible.isEmpty()) View.VISIBLE else View.GONE
        rvDiscoverUsers.visibility = if (visible.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun handleDiscoverAddFriendTap(u: DiscoverUser) {
        val existingPeer = store.getPeerByAnyId(u.username) ?: store.getPeerByAnyId(u.deviceId)
        if (existingPeer?.isAccepted == true) {
            openChat(existingPeer)
            return
        }
        val svc = relayService ?: return
        val incoming = store.getIncomingRequests().firstOrNull {
            it.username.equals(u.username, ignoreCase = true) || it.peerId == u.deviceId
        }
        if (incoming != null) {
            lifecycleScope.launch {
                val peer = svc.acceptFriendRequest(incoming)
                Toast.makeText(this@MainActivity, "Confirmed! You and ${peer.displayTitle()} are now friends", Toast.LENGTH_SHORT).show()
            }
            return
        }
        val outgoing = store.getOutgoingRequests().firstOrNull {
            it.username.equals(u.username, ignoreCase = true) || it.peerId == u.deviceId
        }
        if (outgoing != null) {
            lifecycleScope.launch {
                svc.cancelOutgoingRequest(outgoing)
                Toast.makeText(this@MainActivity, "Cancelled friend request to @${u.username}", Toast.LENGTH_SHORT).show()
            }
            return
        }
        val target = Peer(
            id = u.deviceId,
            name = u.displayTitle(),
            username = u.username,
            userId = u.userId,
            publicKeyBase64 = u.publicKey,
            bio = u.bio,
            route = RouteMode.ONLINE,
            isAccepted = false
        )
        lifecycleScope.launch {
            val res = svc.sendFriendRequest(target)
            if (res.isFailure) {
                Toast.makeText(
                    this@MainActivity,
                    res.exceptionOrNull()?.message ?: "Could not send friend request",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                Toast.makeText(this@MainActivity, "Friend request sent to @${u.username}", Toast.LENGTH_SHORT).show()
            }
            refreshDiscoverDirectory(store.getDiscoverUsers())
        }
    }

    private fun handleDiscoverFollowTap(u: DiscoverUser) {
        val svc = relayService ?: return
        val targetKey = u.username.ifBlank { u.deviceId }
        if (store.isFollowingKey(targetKey)) {
            lifecycleScope.launch {
                svc.unfollowUser(targetKey)
                Toast.makeText(this@MainActivity, "Unfollowed @${u.username}", Toast.LENGTH_SHORT).show()
            }
            return
        }
        val target = Peer(
            id = u.deviceId,
            name = u.displayTitle(),
            username = u.username,
            userId = u.userId,
            publicKeyBase64 = u.publicKey,
            bio = u.bio,
            route = RouteMode.ONLINE,
            isAccepted = false
        )
        lifecycleScope.launch {
            val res = svc.followUser(target)
            if (res.isFailure) {
                Toast.makeText(this@MainActivity, res.exceptionOrNull()?.message ?: "Follow failed", Toast.LENGTH_SHORT).show()
            } else if (res.getOrNull() != null) {
                Toast.makeText(this@MainActivity, "Mutual follow! Connected as Friends with @${u.username}", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@MainActivity, "Following @${u.username}", Toast.LENGTH_SHORT).show()
            }
            refreshDiscoverDirectory(store.getDiscoverUsers())
        }
    }

    private fun handleFollowerFollowBackTap(entry: com.airhybrid.app.core.FriendRequestEntry) {
        val svc = relayService ?: return
        val key = entry.username.ifBlank { entry.id }
        if (store.isFollowingKey(key)) {
            lifecycleScope.launch {
                svc.unfollowUser(key)
                Toast.makeText(this@MainActivity, "Unfollowed @$key", Toast.LENGTH_SHORT).show()
            }
            return
        }
        val target = Peer(
            id = entry.peerId,
            name = entry.name,
            username = entry.username,
            userId = entry.userId,
            avatarPath = entry.avatarPath,
            route = RouteMode.ONLINE,
            isAccepted = store.getPeerByAnyId(key)?.isAccepted == true
        )
        lifecycleScope.launch {
            val res = svc.followUser(target)
            if (res.isFailure) {
                Toast.makeText(this@MainActivity, res.exceptionOrNull()?.message ?: "Follow failed", Toast.LENGTH_SHORT).show()
            } else if (res.getOrNull() != null) {
                Toast.makeText(this@MainActivity, "Followed back! You and @$key are now Friends", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@MainActivity, "Followed back @$key", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun selectFilter(filter: ChatFilter) {
        currentFilter = filter
        val chips = listOf(
            chipAll to ChatFilter.ALL,
            chipUnread to ChatFilter.UNREAD,
            chipOnline to ChatFilter.ONLINE,
            chipMesh to ChatFilter.MESH,
            chipFavorites to ChatFilter.FAVORITES,
            chipGroups to ChatFilter.GROUPS
        )
        val activeText = ContextCompat.getColor(this, R.color.wa_chip_active_text)
        val idleText = ContextCompat.getColor(this, R.color.wa_text_secondary)
        chips.forEach { (view, f) ->
            val selected = f == filter
            view.setBackgroundResource(if (selected) R.drawable.bg_chip_active else R.drawable.bg_chip_inactive)
            view.setTextColor(if (selected) activeText else idleText)
        }
        refreshPeersList()
    }

    private fun renderCallLogs() {
        val logs = store.getCallLogs()
        if (logs.isEmpty()) {
            tvCallLogsContent.text = "No recent calls yet."
            return
        }
        val fmt = SimpleDateFormat("MMM d, h:mm a", Locale.getDefault())
        val sb = SpannableStringBuilder()
        logs.forEachIndexed { idx, entry ->
            if (idx > 0) sb.append("\n\n")
            val kind = if (entry.isVideo) "Video call" else "Voice call"
            val dir = if (entry.isOutgoing) "↗" else "↙"
            val peer = store.getPeerByAnyId(entry.peerId) ?: store.getPeerByAnyId(entry.peerName)
            val displayTitle = peer?.displayTitle()
                ?: com.airhybrid.app.core.DisplayNameUtils.resolveDisplayTitle("", entry.peerName, entry.peerId)
            val role = if (peer != null && !peer.isGroup) {
                store.badgeRoleFor(peer.userId, peer.username, peer.id)
            } else {
                store.badgeRoleFor(entry.peerId, entry.peerName, entry.peerId)
            }
            sb.append("$dir  ").append(displayTitle)
            VerifiedBadgeHelper.appendBadgeSpan(sb, tvCallLogsContent, role)
            sb.append("\n     $kind • ${fmt.format(Date(entry.timestamp))}")
        }
        tvCallLogsContent.text = sb
    }

    private fun showHomeOverflowMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menuInflater.inflate(R.menu.menu_home, popup.menu)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.home_saved_messages -> {
                    openChat(store.getOrCreateSavedMessagesPeer())
                    true
                }
                R.id.home_new_group -> { showCreateGroupDialog(); true }
                R.id.home_sos_broadcast -> { showSosConfirmDialog(); true }
                R.id.home_linked_devices -> { showQrIdDialog(); true }
                R.id.home_starred -> { selectFilter(ChatFilter.FAVORITES); true }
                R.id.home_read_all -> {
                    store.markAllRead()
                    refreshPeersList()
                    true
                }
                R.id.home_appearance -> {
                    showChatAppearanceDialog()
                    true
                }
                R.id.home_mesh_radar -> {
                    showMeshRadarDialog()
                    true
                }
                R.id.home_settings -> { openProfileScreen(); true }
                else -> false
            }
        }
        popup.show()
    }

    // ==================== PROFILE & SETTINGS ====================

    private fun bindPeerNameWithBadge(
        target: TextView,
        peer: Peer,
        convKey: String = peer.canonicalConversationKey()
    ) {
        val role = if (convKey == AppStore.SAVED_MESSAGES_KEY || peer.isGroup) {
            StaffRole.USER
        } else {
            store.badgeRoleFor(peer.userId, peer.username, peer.id)
        }
        VerifiedBadgeHelper.bindNameWithBadge(target, peer.displayTitle(), role)
    }

    private fun refreshOwnProfileRoleUi() {
        if (!::tvProfileName.isInitialized || !::rowSettingAdminDashboard.isInitialized) return
        val myStaff = store.myStaffRole()
        val myBadge = store.myBadgeRole()
        val paidGrant = store.getActiveVerifiedGrant(store.username, store.userId, store.deviceId)
        val suffix = when {
            myStaff != StaffRole.USER -> "•  ${myStaff.badge}"
            paidGrant != null -> "•  VERIFIED (${paidGrant.planCode})"
            else -> ""
        }
        VerifiedBadgeHelper.bindNameWithBadge(tvProfileName, store.displayName, myBadge, suffix)
        val roleSuffix = when (myStaff) {
            StaffRole.OWNER -> "  •  OWNER / ADMIN"
            StaffRole.ADMIN -> "  •  ADMIN"
            StaffRole.MODERATOR -> "  •  MODERATOR"
            StaffRole.USER -> when {
                paidGrant != null -> "  •  VERIFIED (${paidGrant.planCode})"
                store.isModerator -> "  •  MOD"
                else -> ""
            }
        }
        tvProfileUsername.text = "${store.emojiStatus} @${store.username}  •  ID: ${store.userId}$roleSuffix"
        // Strict Staff-only entry point: View.GONE for all regular & paid verified users
        rowSettingAdminDashboard.visibility = if (store.hasStaffAccess) View.VISIBLE else View.GONE
        tvSettingAdminSub.text = "Trust & Safety Moderation • Role: ${myStaff.badge}"
    }

    private fun openProfileScreen() {
        tvProfileStatusBubble.text = "${store.emojiStatus} ${store.aboutStatus}"
        tvProfileBioBody.text = store.aboutStatus.ifBlank { "Tap to write your bio…" }
        renderProfileAvatar()
        refreshOwnProfileRoleUi()

        // Style settings rows as premium grouped rounded cards
        val rowIds = listOf(
            R.id.rowSettingNetwork, R.id.rowSettingDevices, R.id.rowSettingAccount,
            R.id.rowSettingPrivacy, R.id.rowSettingLists, R.id.rowSettingChats,
            R.id.rowSettingNotifications, R.id.rowSettingBackup, R.id.rowSettingStorage,
            R.id.rowSettingBattery, R.id.rowSettingUpdates, R.id.rowSettingAdminDashboard
        )
        rowIds.forEach { rid ->
            findViewById<View?>(rid)?.let { row ->
                row.setBackgroundResource(R.drawable.bg_input_bar)
                row.backgroundTintList = ColorStateList.valueOf(android.graphics.Color.parseColor("#162026"))
                (row.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.let { lp ->
                    lp.bottomMargin = 10
                    row.layoutParams = lp
                }
            }
        }
        tvProfileUsername.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("AM Air sms ID", "@${store.username} | ID: ${store.userId}"))
            Toast.makeText(this, "Copied @${store.username} & ID: ${store.userId}", Toast.LENGTH_SHORT).show()
        }
        val mode = relayService?.activeRoute?.value ?: RouteMode.ONLINE
        val modeText = if (!store.offlineModeEnabled) {
            "🟢 Online Mode (Fast • Offline Radio Off)"
        } else {
            when (mode) {
                RouteMode.ONLINE -> "🟢 Online (Internet) + Offline Ready"
                RouteMode.LAN -> "🔵 Local Router / LAN"
                RouteMode.MESH -> "🟠 Offline E2EE Mesh"
            }
        }
        tvSettingNetworkSub.text = modeText
        tvSettingDeviceSub.text = "ID: ${store.userId} (${store.deviceId})"
        tvSettingAccountSub.text = store.userEmail.ifBlank { "Security notifications, Gmail" }
        val lastBak = store.lastBackupAtMs
        tvSettingBackupSub.text = if (lastBak > 0L) {
            val fmt = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault()).format(Date(lastBak))
            "Last backup: $fmt • Google Drive & .ambak"
        } else {
            "Google Drive cloud backup & local .ambak"
        }
        val curVer = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "2.2.0"
        }.getOrDefault("2.2.0")
        tvSettingUpdatesSub.text = "Current version: v$curVer"

        layoutPeersScreen.visibility = View.GONE
        layoutChatScreen.visibility = View.GONE
        layoutProfileScreen.visibility = View.VISIBLE
    }

    private fun closeProfileScreen() {
        layoutProfileScreen.visibility = View.GONE
        layoutPeersScreen.visibility = View.VISIBLE
    }

    private fun showEditProfileDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_edit_profile, null)
        val l1 = view.findViewById<TextView>(R.id.tvDialogLabel1)
        val e1 = view.findViewById<EditText>(R.id.etDialogInput1)
        val l2 = view.findViewById<TextView>(R.id.tvDialogLabel2)
        val e2 = view.findViewById<EditText>(R.id.etDialogInput2)
        l1.text = "Display name"
        e1.setText(store.displayName)
        l2.text = "@username"
        e2.setText(store.username)

        AlertDialog.Builder(this)
            .setTitle("Edit profile")
            .setView(view)
            .setPositiveButton(R.string.save) { _, _ ->
                val newName = e1.text?.toString()?.trim().orEmpty()
                if (newName.isNotEmpty() && newName != store.displayName) {
                    if (!store.canChangeDisplayNameNow()) {
                        val minsLeft = (store.displayNameCooldownRemainingMs() / 60_000L).coerceAtLeast(1)
                        val hrs = minsLeft / 60
                        val mins = minsLeft % 60
                        Toast.makeText(
                            this,
                            "Display Name can only be changed once every 24h (wait ${hrs}h ${mins}m).",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        store.displayName = newName
                        store.lastDisplayNameChangeAt = System.currentTimeMillis()
                    }
                }
                store.username = e2.text?.toString().orEmpty()
                relayService?.onlineTransport?.updateSubscriptions()
                openProfileScreen()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showEditStatusDialog() {
        val emojis = arrayOf("🟢", "🎧", "🎮", "💤", "🔥", "⭐", "💼", "✈️")
        val input = EditText(this).apply {
            setText(store.aboutStatus)
            hint = "Short bio / status"
            setPadding(48, 32, 48, 16)
        }
        AlertDialog.Builder(this)
            .setTitle("Edit Bio & Emoji Status")
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                store.aboutStatus = input.text?.toString().orEmpty()
                tvProfileStatusBubble.text = "${store.emojiStatus} ${store.aboutStatus}"
                tvProfileBioBody.text = store.aboutStatus
                relayService?.onlineTransport?.publishDirectoryPresenceNow()
                lifecycleScope.launch { relayService?.syncMyBioOnlineOnly() }
            }
            .setNeutralButton("Emoji") { _, _ ->
                AlertDialog.Builder(this)
                    .setTitle("Pick status emoji")
                    .setItems(emojis) { _, idx ->
                        store.emojiStatus = emojis[idx]
                        tvProfileStatusBubble.text = "${store.emojiStatus} ${store.aboutStatus}"
                        lifecycleScope.launch { relayService?.syncMyBioOnlineOnly() }
                        renderNotesStrip(store.getActiveNotes())
                    }
                    .show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showQrIdDialog() {
        val qrJson = QrHelper.buildUserQrPayload(
            deviceId = store.deviceId,
            username = store.username,
            displayName = store.displayName,
            email = store.userEmail,
            userId = store.userId
        )
        val qrBmp = QrHelper.generateQrBitmap(qrJson, 520)
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            setPadding(48, 32, 48, 16)
        }
        if (qrBmp != null) {
            val iv = android.widget.ImageView(this).apply {
                setImageBitmap(qrBmp)
                layoutParams = android.widget.LinearLayout.LayoutParams(520, 520)
            }
            container.addView(iv)
        }
        val info = TextView(this).apply {
            text = "${store.displayName}  •  @${store.username}\nUser ID: ${store.userId}\nDevice: ${store.deviceId}"
            gravity = android.view.Gravity.CENTER
            setPadding(0, 20, 0, 0)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.wa_text_secondary))
        }
        container.addView(info)

        AlertDialog.Builder(this)
            .setTitle("Your AM Air sms QR Code")
            .setView(container)
            .setPositiveButton("Add QR code") { _, _ ->
                showImportQrDialog()
            }
            .setNeutralButton("Copy QR") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("AM Air sms QR", qrJson))
                Toast.makeText(this, "QR payload copied", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showImportQrDialog() {
        val input = EditText(this).apply {
            hint = "Paste scanned QR text or JSON"
            setPadding(48, 32, 48, 16)
        }
        AlertDialog.Builder(this)
            .setTitle("Add friend from QR")
            .setView(input)
            .setPositiveButton("Add") { _, _ ->
                val peer = QrHelper.parseUserQrPayload(input.text?.toString().orEmpty())
                if (peer != null && peer.id != store.deviceId) {
                    store.upsertPeer(peer)
                    refreshPeersList()
                    openChat(peer)
                    Toast.makeText(this, "Added ${peer.displayTitle()}", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Invalid QR payload", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showNetworkStatusDialog() {
        val svc = relayService
        val offlineOn = store.offlineModeEnabled
        val mode = svc?.activeRoute?.value ?: RouteMode.ONLINE
        val desc = if (!offlineOn) {
            "🟢 Pure Online Mode (Firebase + WSS + Cloudflare TURN) — Zero startup popups, zero Bluetooth"
        } else {
            when (mode) {
                RouteMode.ONLINE -> "🟢 Online Mode — Internet validated (Wi-Fi/LAN Bridge standing by)"
                RouteMode.LAN -> "🔵 Local Router / Hotspot LAN — NSD subnet direct link"
                RouteMode.MESH -> "🟠 Offline E2EE Mesh — Wi-Fi Direct / LAN Bridge (max 4 hops)"
            }
        }
        val meshCount = svc?.meshRelayManager?.neighborCount() ?: 0
        val dtnCount = (svc?.dtnBuffer?.getAllIds()?.size ?: 0) + (svc?.meshRelayManager?.bufferedRelayCount() ?: 0)
        val toggleLabel = if (offlineOn) "Disable Offline Mode" else "Enable Offline Mode (Wi-Fi Mesh)"
        AlertDialog.Builder(this)
            .setTitle("Network Mode")
            .setMessage(
                "$desc\n\n" +
                    "• Cloud Sync & Wakeup (Firebase + FCM): Active\n" +
                    "• Background Call Service: ${if (store.stickyBackgroundEnabled) "ON (Always-On Calls)" else "OFF"}\n" +
                    "• Offline Wi-Fi/LAN Mesh: ${if (offlineOn) "ON" else "OFF (Auto-prompts only when offline)"}\n" +
                    "• Nearby Wi-Fi/LAN relay nodes: $meshCount\n" +
                    "• Pending queue / Mesh buffer: $dtnCount packets\n\n" +
                    "FCM wakes AM Air sms silently for new messages & calls without any sticky notification bar icon."
            )
            .setPositiveButton("OK", null)
            .setNeutralButton(toggleLabel) { _, _ ->
                val next = !offlineOn
                svc?.setOfflineModeEnabled(next) ?: run { store.offlineModeEnabled = next }
                if (next) {
                    radioPromptedOnce = false
                    requestOfflineMeshPermissions()
                    ensureOfflineRadiosEnabled(promptLocation = true)
                    Toast.makeText(this, "Offline Wi-Fi / LAN Mesh enabled", Toast.LENGTH_SHORT).show()
                } else {
                    updateStatusDots(RouteMode.ONLINE)
                    Toast.makeText(this, "Pure Online Mode active (Offline disabled)", Toast.LENGTH_SHORT).show()
                }
                tvSettingNetworkSub.text = if (next) "🟠 Hybrid Online + Wi-Fi/LAN Mesh" else "🟢 Online Mode (Fast • Zero Popups)"
            }
            .show()
    }

    private fun showNotificationsAndWakeupDialog() {
        val stickySwitch = androidx.appcompat.widget.SwitchCompat(this).apply {
            text = "Sticky Background Notification (Always-On)"
            isChecked = store.stickyBackgroundEnabled
            setPadding(0, 12, 0, 8)
            setOnCheckedChangeListener { _, isChecked ->
                val svc = relayService
                if (svc != null) {
                    svc.applyStickyBackgroundEnabled(isChecked)
                } else {
                    store.stickyBackgroundEnabled = isChecked
                    if (isChecked) RelayService.start(this@MainActivity)
                }
                Toast.makeText(
                    this@MainActivity,
                    if (isChecked) "Sticky background service enabled" else "Sticky notification OFF (FCM wakeup active)",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        val fcmState = if (store.fcmToken.isNotBlank()) "Registered & Ready" else "Syncing…"
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(52, 24, 52, 12)
            addView(TextView(this@MainActivity).apply {
                text = "Personal messages, friend requests, and calls alert you immediately even when the app is minimized or screen-locked.\n\n" +
                    "• FCM Wakeup: $fcmState\n" +
                    "• Always-On Background Calls: ${if (store.stickyBackgroundEnabled) "ON" else "OFF"}\n"
                textSize = 14f
            })
            addView(stickySwitch)
        }
        AlertDialog.Builder(this)
            .setTitle("Notifications & Cloud Wakeup")
            .setView(box)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun showAccountDialog() {
        AlertDialog.Builder(this)
            .setTitle("Account")
            .setMessage("Name: ${store.displayName}\nGmail: ${store.userEmail}\nUsername: @${store.username}\nUser ID: ${store.userId}\nDevice: ${store.deviceId}")
            .setNegativeButton("Log Out") { _, _ ->
                AlertDialog.Builder(this)
                    .setTitle("Log Out")
                    .setMessage("Are you sure you want to log out? You will need a Gmail OTP code to sign in again.")
                    .setPositiveButton("Log Out") { _, _ ->
                        resendTimerJob?.cancel()
                        FirebaseSyncManager.stopListeners()
                        store.signOut()
                        stopAndUnbindRelayService()
                        currentPeer = null
                        showAuthScreen()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
            .setPositiveButton("Close", null)
            .show()
    }

    private fun showPrivacyDialog() {
        val blockedCount = store.getBlockedPeerIds().size
        val lockState = if (store.appLockEnabled) "ON" else "OFF"
        val shotState = if (store.blockScreenshots) "ON" else "OFF"
        val reqPrivState = store.requestPrivacy.label
        val options = arrayOf(
            "Who can send me requests?: $reqPrivState",
            "App Lock (PIN / Fingerprint): $lockState",
            "App Lock Timeout",
            "Block Screenshots (FLAG_SECURE): $shotState",
            "Mesh Radar Diagnostics",
            "Encryption Info ($blockedCount blocked)"
        )
        AlertDialog.Builder(this)
            .setTitle("Privacy & Security")
            .setItems(options) { _, idx ->
                when (idx) {
                    0 -> showRequestPrivacyDialog()
                    1 -> toggleOrSetupAppLock()
                    2 -> showAppLockTimeoutDialog()
                    3 -> {
                        val next = !store.blockScreenshots
                        store.blockScreenshots = next
                        if (next) {
                            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                        } else {
                            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                        }
                        Toast.makeText(this, if (next) "Screenshots blocked" else "Screenshots allowed", Toast.LENGTH_SHORT).show()
                    }
                    4 -> showMeshRadarDialog()
                    5 -> AlertDialog.Builder(this)
                        .setTitle("Privacy & Encryption")
                        .setMessage("End-to-end encryption: AES-256-GCM + ECDH (secp256r1)\nBlocked accounts: $blockedCount\nBlind relay cache: RAM only")
                        .setPositiveButton("OK", null)
                        .show()
                }
            }
            .show()
    }

    private fun showRequestPrivacyDialog() {
        val modes = RequestPrivacy.entries.toTypedArray()
        val labels = modes.map { it.label }.toTypedArray()
        val checkedIdx = modes.indexOf(store.requestPrivacy).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Who can send me requests?")
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val selected = modes[which]
                store.requestPrivacy = selected
                FirebaseSyncManager.syncProfileToCloud(this, store)
                Toast.makeText(this, "Request privacy: ${selected.label}", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun toggleOrSetupAppLock() {
        if (store.appLockEnabled) {
            store.appLockEnabled = false
            appUnlocked = true
            Toast.makeText(this, "App Lock disabled", Toast.LENGTH_SHORT).show()
            return
        }
        val input = EditText(this).apply {
            hint = "Enter 4-digit PIN"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(android.text.InputFilter.LengthFilter(4))
            setPadding(48, 32, 48, 16)
        }
        AlertDialog.Builder(this)
            .setTitle("Set 4-Digit App Lock PIN")
            .setView(input)
            .setPositiveButton("Enable") { _, _ ->
                val pin = input.text?.toString().orEmpty()
                if (pin.length == 4) {
                    store.setAppLockPin(pin)
                    store.appLockEnabled = true
                    appUnlocked = true
                    Toast.makeText(this, "App Lock enabled", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Enter exactly 4 digits", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showAppLockTimeoutDialog() {
        val labels = arrayOf("Immediately", "After 1 minute", "After 5 minutes")
        val vals = longArrayOf(0L, 60_000L, 300_000L)
        AlertDialog.Builder(this)
            .setTitle("App Lock Timeout")
            .setItems(labels) { _, idx ->
                store.appLockTimeoutMs = vals[idx]
                Toast.makeText(this, "Lock timeout: ${labels[idx]}", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showAppLockOverlay() {
        layoutAppLockScreen.visibility = View.VISIBLE
        etAppLockPin.setText("")
    }

    private fun verifyAppLockInput() {
        val entered = etAppLockPin.text?.toString().orEmpty()
        if (store.verifyAppLockPin(entered)) {
            appUnlocked = true
            layoutAppLockScreen.visibility = View.GONE
            etAppLockPin.setText("")
        } else {
            etAppLockPin.error = "Wrong PIN"
            etAppLockPin.setText("")
        }
    }

    @Suppress("DEPRECATION")
    private fun launchDeviceCredentialUnlock() {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager ?: return
        val intent = km.createConfirmDeviceCredentialIntent("Unlock AM Air sms", "Confirm your screen lock")
        if (intent != null) {
            runCatching { deviceUnlockLauncher.launch(intent) }
        } else {
            Toast.makeText(this, "No screen lock configured — use your 4-digit PIN", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showMeshRadarDialog() {
        val stats = relayService?.meshRadarStats() ?: "Relay service starting…"
        AlertDialog.Builder(this)
            .setTitle("Mesh Radar Diagnostics")
            .setMessage(stats)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun showSosConfirmDialog() {
        val input = EditText(this).apply {
            setText("Emergency! I need help.")
            setPadding(48, 32, 48, 16)
        }
        AlertDialog.Builder(this)
            .setTitle("🚨 SOS Emergency Broadcast")
            .setMessage("Broadcasts your Name, ID, message & GPS coordinates to ALL nearby devices (LAN + Offline Mesh, TTL = 25) even without internet or SIM signal.")
            .setView(input)
            .setPositiveButton("SEND SOS NOW") { _, _ ->
                val svc = relayService ?: return@setPositiveButton
                val loc = getLastBestLocation()
                val text = input.text?.toString()?.trim().orEmpty().ifBlank { "Emergency! I need help." }
                lifecycleScope.launch {
                    svc.sendSosBroadcast(text, loc?.latitude, loc?.longitude)
                    Toast.makeText(this@MainActivity, "🚨 SOS Broadcast sent across Mesh & LAN!", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun openMyNoteComposer() {
        if (!isCurrentlyOnline()) {
            Toast.makeText(
                this,
                "Internet connection required to view or post Notes. Offline mode supports SMS & Calls only.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        noteComposerLauncher.launch(Intent(this, NoteComposerActivity::class.java))
    }

    private fun openMyStoryOrComposer() {
        if (!isCurrentlyOnline()) {
            Toast.makeText(
                this,
                "Internet connection required to view or post Stories. Offline mode supports SMS & Calls only.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val myStories = store.getActiveStories().filter { it.isMine }
        if (myStories.isNotEmpty()) {
            storyViewerLauncher.launch(
                StoryViewerActivity.createIntent(this, myStories.first().id, onlyMine = true)
            )
        } else {
            storyComposerLauncher.launch(Intent(this, StoryComposerActivity::class.java))
        }
    }

    private fun showPeerNoteViewCard(peer: Peer, note: NoteEntry) {
        val wrap = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 20, 48, 12)
        }
        val tvNoteBody = TextView(this).apply {
            text = note.text
            setTextColor(android.graphics.Color.WHITE)
            textSize = 15f
            setPadding(0, 0, 0, 16)
        }
        wrap.addView(tvNoteBody)

        var notePlayer: android.media.MediaPlayer? = null
        var isPlaying = false
        fun stopNoteAudio() {
            isPlaying = false
            runCatching { notePlayer?.stop() }
            runCatching { notePlayer?.release() }
            notePlayer = null
        }

        if (note.musicTitle.isNotBlank()) {
            val sec = (note.clipDurationMs / 1000).coerceIn(15, 20)
            val hasStream = note.musicPreviewUrl.startsWith("https://")
            val btnMusic = TextView(this).apply {
                text = if (hasStream) "▶️  ♪ ${note.musicTitle} • ${note.musicArtist} (${sec}s)" else "♪ ${note.musicTitle} • ${note.musicArtist}"
                setTextColor(android.graphics.Color.parseColor("#53BDEB"))
                setBackgroundResource(R.drawable.bg_input_bar)
                setPadding(24, 16, 24, 16)
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            if (hasStream) {
                btnMusic.setOnClickListener {
                    if (isPlaying) {
                        stopNoteAudio()
                        btnMusic.text = "▶️  ♪ ${note.musicTitle} • ${note.musicArtist} (${sec}s)"
                    } else {
                        stopNoteAudio()
                        isPlaying = true
                        btnMusic.text = "⏸  ♪ ${note.musicTitle} • ${note.musicArtist} (${sec}s)"
                        runCatching {
                            notePlayer = android.media.MediaPlayer().apply {
                                setAudioAttributes(
                                    android.media.AudioAttributes.Builder()
                                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                                        .build()
                                )
                                setDataSource(note.musicPreviewUrl)
                                setOnPreparedListener { p ->
                                    if (note.clipStartMs > 0) runCatching { p.seekTo(note.clipStartMs) }
                                    p.start()
                                    lifecycleScope.launch {
                                        delay(note.clipDurationMs.coerceIn(5_000, 30_000).toLong())
                                        if (isPlaying) {
                                            stopNoteAudio()
                                            btnMusic.text = "▶️  ♪ ${note.musicTitle} • ${note.musicArtist} (${sec}s)"
                                        }
                                    }
                                }
                                setOnErrorListener { _, _, _ -> stopNoteAudio(); true }
                                prepareAsync()
                            }
                        }
                    }
                }
            }
            wrap.addView(btnMusic)
        }

        // Quick reaction emojis
        val reactRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            setPadding(0, 16, 0, 12)
        }
        val dlgHolder = arrayOfNulls<AlertDialog>(1)
        listOf("❤️", "😂", "🔥", "👏").forEach { emoji ->
            val tvE = TextView(this).apply {
                text = emoji
                textSize = 22f
                setPadding(18, 8, 18, 8)
                setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    store.reactToNote(note.id, "@${store.username}: $emoji")
                    lifecycleScope.launch {
                        relayService?.sendText(peer.canonicalConversationKey(), "Reacted $emoji to your note")
                    }
                    Toast.makeText(this@MainActivity, "Sent $emoji", Toast.LENGTH_SHORT).show()
                    dlgHolder[0]?.dismiss()
                }
            }
            reactRow.addView(tvE)
        }
        wrap.addView(reactRow)

        val replyInput = EditText(this).apply {
            hint = "Reply to ${peer.displayTitle()}'s note…"
            setPadding(24, 18, 24, 14)
        }
        wrap.addView(replyInput)

        val dialog = AlertDialog.Builder(this)
            .setTitle("💭 ${peer.displayTitle()}'s Note")
            .setView(wrap)
            .setPositiveButton("Send Reply") { _, _ ->
                val txt = replyInput.text?.toString()?.trim().orEmpty()
                if (txt.isNotEmpty()) {
                    store.reactToNote(note.id, "@${store.username}: $txt")
                    lifecycleScope.launch {
                        relayService?.sendText(peer.canonicalConversationKey(), "Note reply: $txt")
                    }
                    openChat(peer)
                }
            }
            .setNeutralButton("Open Chat") { _, _ -> openChat(peer) }
            .setNegativeButton("Close", null)
            .setOnDismissListener { stopNoteAudio() }
            .create()
        dlgHolder[0] = dialog
        dialog.show()
    }

    private fun showAttachmentBottomSheet() {
        val options = arrayOf(
            "📍 Share Location (GPS)",
            "🖼 Photo / Document / File",
            "👤 Share Contact Card"
        )
        AlertDialog.Builder(this)
            .setTitle("Share")
            .setItems(options) { _, idx ->
                when (idx) {
                    0 -> shareCurrentLocation()
                    1 -> filePickerLauncher.launch(arrayOf("*/*"))
                    2 -> showShareContactCardPicker()
                }
            }
            .show()
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun getLastBestLocation(): android.location.Location? {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return null
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        return listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
            .maxByOrNull { it.time }
    }

    private fun shareCurrentLocation() {
        val peer = currentPeer ?: return
        val convKey = currentConversationKey ?: store.resolveConversationKey(peer.id)
        if (::chatDictationHelper.isInitialized) {
            chatDictationHelper.stop()
        }
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            permissionsLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION))
            return
        }
        val loc = getLastBestLocation()
        if (loc == null) {
            Toast.makeText(this, "Turn on Location (GPS) to share your coordinates", Toast.LENGTH_SHORT).show()
            return
        }
        val svc = relayService ?: return
        lifecycleScope.launch {
            svc.sendLocation(convKey, loc.latitude, loc.longitude, "My Location")
        }
    }

    private fun showShareContactCardPicker() {
        val peer = currentPeer ?: return
        val convKey = currentConversationKey ?: store.resolveConversationKey(peer.id)
        if (::chatDictationHelper.isInitialized) {
            chatDictationHelper.stop()
        }
        val contacts = store.getPeers().filter { it.id != AppStore.SAVED_MESSAGES_KEY && !it.isGroup }
        if (contacts.isEmpty()) {
            Toast.makeText(this, "No contacts to share yet", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = contacts.map { "${it.displayTitle()} (@${it.username.ifBlank { it.id.take(6) }})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Share Contact Card")
            .setItems(labels) { _, idx ->
                val svc = relayService ?: return@setItems
                lifecycleScope.launch { svc.sendContactCard(convKey, contacts[idx]) }
            }
            .show()
    }

    private fun showCreateGroupDialog() {
        val contacts = store.getPeers().filter { it.id != AppStore.SAVED_MESSAGES_KEY && !it.isGroup }
        val checked = BooleanArray(contacts.size)
        val nameInput = EditText(this).apply {
            hint = "Group name (e.g. Friends Mesh)"
            setPadding(48, 28, 48, 16)
        }
        if (contacts.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("New Group")
                .setView(nameInput)
                .setPositiveButton("Create") { _, _ ->
                    val grp = store.createGroupChat(nameInput.text?.toString().orEmpty(), emptyList())
                    refreshPeersList()
                    openChat(grp)
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return
        }
        val labels = contacts.map { it.displayTitle() }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("New Group — Select Members")
            .setView(nameInput)
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("Create") { _, _ ->
                val selected = contacts.filterIndexed { i, _ -> checked[i] }
                val grp = store.createGroupChat(nameInput.text?.toString().orEmpty(), selected)
                refreshPeersList()
                openChat(grp)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showDisappearingTimerDialog() {
        val peer = currentPeer ?: return
        val labels = arrayOf("Off", "24 hours", "7 days")
        val durations = longArrayOf(0L, 24L * 60 * 60 * 1000, 7L * 24 * 60 * 60 * 1000)
        AlertDialog.Builder(this)
            .setTitle("Disappearing messages")
            .setItems(labels) { _, idx ->
                store.setDisappearingTimer(peer.id, durations[idx])
                tvInfoDisappearSub.text = labels[idx]
                Toast.makeText(this, "Disappearing timer: ${labels[idx]}", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    // ==================== SERVICE FLOWS & PEER LIST ====================

    private fun startRelayAnchor() {
        RelayService.start(this)
        bindRelayServiceIfNeeded()
    }

    private fun bindServiceFlows(svc: RelayService) {
        cancelServiceFlows()

        serviceCollectJobs += lifecycleScope.launch {
            svc.activeRoute.collect { mode -> updateStatusDots(mode) }
        }
        serviceCollectJobs += lifecycleScope.launch {
            svc.networkMonitor.state.collect { snap ->
                if (snap.hasValidatedInternet) {
                    offlineSheetDismissedThisSession = false
                    dismissOfflineQuickShareSheet()
                } else if (store.isSignedIn && !offlineSheetDismissedThisSession) {
                    maybeShowOfflineQuickShareBottomSheet(force = false)
                }
            }
        }
        serviceCollectJobs += lifecycleScope.launch {
            svc.peerPresenceFlow.collect {
                refreshChatHeaderSubtitle()
                refreshPeersList()
                refreshFriendsSection()
            }
        }
        serviceCollectJobs += lifecycleScope.launch {
            svc.roleAppointedEvents.collect { role ->
                val msg = when (role) {
                    StaffRole.ADMIN -> "Congratulations! You are now a verified AM Air Admin."
                    StaffRole.MODERATOR -> "You have been appointed as AM Air Moderator."
                    else -> return@collect
                }
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
            }
        }
        svc.setUiForeground(true)
        serviceCollectJobs += lifecycleScope.launch {
            svc.callSignals.collect { (peerId, jsonStr) -> handleIncomingCallSignal(peerId, jsonStr) }
        }
        serviceCollectJobs += lifecycleScope.launch {
            svc.activeCall.collect { state ->
                if (state != null) {
                    layoutMiniCallBar.visibility = View.VISIBLE
                    val kind = if (state.isVideo) "Video call" else "Voice call"
                    tvMiniCallLabel.text = "$kind with ${state.peerName} • Tap to return"
                } else {
                    layoutMiniCallBar.visibility = View.GONE
                }
            }
        }
        serviceCollectJobs += lifecycleScope.launch {
            svc.typingPeers.collect { map ->
                val convKey = currentConversationKey
                val isTyping = convKey != null && map[convKey] == true
                updateTypingIndicator(isTyping)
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
        refreshChatHeaderSubtitle()
    }

    private fun refreshChatHeaderSubtitle() {
        val svc = relayService
        val mode = svc?.activeRoute?.value ?: RouteMode.ONLINE
        val convKey = currentConversationKey
        val p = currentPeer
        val pMap = svc?.peerPresenceFlow?.value.orEmpty()
        val presence = if (p != null) {
            pMap[convKey.orEmpty()]
                ?: pMap[p.canonicalConversationKey()]
                ?: pMap[p.username.trim().lowercase().removePrefix("@")]
                ?: pMap[p.userId.trim().lowercase()]
                ?: pMap[p.id.trim().lowercase()]
        } else null

        val onlineGreen = ContextCompat.getColor(this, ThemeManager.routeColorRes(RouteMode.ONLINE))
        val routeColor = ContextCompat.getColor(this, ThemeManager.routeColorRes(mode))
        if (presence != null) {
            if (presence.online) {
                viewChatStatusDot.backgroundTintList = ColorStateList.valueOf(onlineGreen)
                tvChatSubtitle.text = "online"
            } else {
                viewChatStatusDot.backgroundTintList = ColorStateList.valueOf(android.graphics.Color.parseColor("#64748B"))
                val agoSec = ((System.currentTimeMillis() - presence.lastSeenMs) / 1000L).coerceAtLeast(0L)
                tvChatSubtitle.text = when {
                    agoSec < 60 -> "last seen just now"
                    agoSec < 3600 -> "last seen ${agoSec / 60}m ago"
                    agoSec < 86400 -> "last seen ${agoSec / 3600}h ago"
                    else -> "last seen ${SimpleDateFormat("dd MMM", Locale.getDefault()).format(Date(presence.lastSeenMs))}"
                }
            }
            return
        }

        viewChatStatusDot.backgroundTintList = ColorStateList.valueOf(routeColor)
        tvChatSubtitle.text = when (mode) {
            RouteMode.ONLINE -> "online"
            RouteMode.LAN -> "connected via local router"
            RouteMode.MESH -> "offline mesh active"
        }
    }

    private fun refreshPeersList() {
        val allPeers = store.getPeers()
        val totalUnread = store.getTotalUnread()
        if (totalUnread > 0) {
            tvNavChatsBadge.visibility = View.VISIBLE
            tvNavChatsBadge.text = if (totalUnread > 99) "99+" else totalUnread.toString()
        } else {
            tvNavChatsBadge.visibility = View.GONE
        }

        val byFilter = when (currentFilter) {
            ChatFilter.ALL -> allPeers
            ChatFilter.UNREAD -> allPeers.filter { it.unreadCount > 0 && !it.isBlocked }
            ChatFilter.ONLINE -> allPeers.filter { it.route == RouteMode.ONLINE }
            ChatFilter.MESH -> allPeers.filter { it.route == RouteMode.MESH || it.route == RouteMode.LAN }
            ChatFilter.FAVORITES -> allPeers.filter { it.isFavorite }
            ChatFilter.GROUPS -> allPeers.filter { it.isGroup }
        }

        val filtered = if (searchQuery.isEmpty()) {
            byFilter
        } else {
            val q = searchQuery.removePrefix("@")
            val paddedQueryUid = AppStore.normalizeUidQuery(q)
            val acceptedMatches = byFilter.filter { p ->
                p.name.contains(q, ignoreCase = true) ||
                    p.username.contains(q, ignoreCase = true) ||
                    p.userId.contains(q, ignoreCase = true) ||
                    (paddedQueryUid.isNotEmpty() && AppStore.normalizeUidQuery(p.userId) == paddedQueryUid) ||
                    p.email.contains(q, ignoreCase = true) ||
                    p.id.contains(q, ignoreCase = true) ||
                    p.lastMessagePreview.contains(q, ignoreCase = true)
            }
            // Show unaccepted discovered peers on @username, exact User ID, email, or name search
            val exactHidden = store.searchKnownPeersByExactQuery(searchQuery)
                .filter { kp -> acceptedMatches.none { it.canonicalKey() == kp.canonicalKey() } }
            acceptedMatches + exactHidden
        }

        val sortedFiltered = filtered.sortedWith(AppStore.CHAT_LIST_COMPARATOR)
        val online = isCurrentlyOnline()
        val storiesByKey = if (online) {
            store.getActiveStories().filterNot { it.isMine }.associateBy { it.peerKey }
        } else emptyMap()
        val presenceBoolMap = relayService?.peerPresenceFlow?.value
            ?.mapValues { it.value.online }
            .orEmpty()
        peerAdapter.submitList(
            sortedFiltered,
            online = online,
            storiesByKey = storiesByKey,
            presenceByKey = presenceBoolMap
        )
        layoutEmptyPeers.visibility = if (sortedFiltered.isEmpty()) View.VISIBLE else View.GONE
        rvPeers.visibility = if (sortedFiltered.isEmpty()) View.GONE else View.VISIBLE
    }

    // ==================== 1-TO-1 CHAT ====================

    private fun openChat(peer: Peer) {
        if (peer.id.startsWith("p2p_") && peer.address.contains(":")) {
            relayService?.connectDirectPeer(peer.address)
        }
        val convKey = store.resolveConversationKey(
            peer.username.ifBlank { peer.email.ifBlank { peer.id } }
        )
        val resolvedPeer = store.getPeerByAnyId(convKey) ?: store.getPeerByAnyId(peer.id) ?: peer
        currentPeer = resolvedPeer
        currentConversationKey = convKey
        relayService?.activeChatPeerId = convKey
        store.clearUnread(convKey)

        // Cancel Android notification for this unified conversation thread
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
        runCatching {
            nm?.cancel(convKey.hashCode())
            nm?.cancel(peer.id.hashCode())
            nm?.cancel(resolvedPeer.id.hashCode())
        }

        renderPeerAvatarInto(resolvedPeer, tvChatAvatar, ivChatAvatar)
        bindPeerNameWithBadge(tvChatPeerName, resolvedPeer, convKey)
        updateChatGateState(resolvedPeer, convKey)
        refreshChatHeaderSubtitle()

        // Prune disappearing messages + emit read receipt
        store.pruneDisappearingMessages(convKey)
        clearReplyBar()
        refreshPinnedBanner(convKey)
        applySavedChatWallpaper()
        relayService?.sendReadReceiptAsync(convKey)

        chatMessagesJob?.cancel()
        var lastCount = -1
        chatMessagesJob = lifecycleScope.launch {
            store.messagesFlow(convKey).collect { msgs ->
                chatAdapter.submitList(msgs)
                layoutQuickWave.visibility = if (msgs.isEmpty() && convKey != AppStore.SAVED_MESSAGES_KEY) View.VISIBLE else View.GONE
                refreshPinnedBanner(convKey)
                if (msgs.isNotEmpty() && msgs.size != lastCount) {
                    rvMessages.scrollToPosition(msgs.size - 1)
                    if (lastCount >= 0 && !msgs.last().isOutgoing) {
                        relayService?.sendReadReceiptAsync(convKey)
                    }
                }
                lastCount = msgs.size
            }
        }

        // Sync our current DP photo quietly so both sides always see profile photos
        relayService?.syncMyAvatarToPeerAsync(resolvedPeer.id)

        layoutPeersScreen.visibility = View.GONE
        layoutProfileScreen.visibility = View.GONE
        layoutContactInfoScreen.visibility = View.GONE
        layoutChatScreen.visibility = View.VISIBLE
        refreshPeersList()
    }

    private fun renderPeerAvatarInto(peer: Peer, fallback: TextView, imageView: android.widget.ImageView) {
        val label = peer.displayTitle()
        fallback.text = com.airhybrid.app.core.DisplayNameUtils.avatarInitial(label, peer.username)
        ImageCacheHelper.loadFileAsync(
            imageView = imageView,
            fallbackView = fallback,
            filePath = peer.avatarPath,
            reqW = 128,
            reqH = 128
        )
    }

    private fun updateChatGateState(peer: Peer, convKey: String) {
        val blocked = store.isBlocked(convKey)
        tvBlockedBanner.visibility = if (blocked) View.VISIBLE else View.GONE
        val isSelfSaved = convKey == AppStore.SAVED_MESSAGES_KEY
        val unaccepted = !isSelfSaved && !peer.isGroup && !peer.isAccepted
        if (unaccepted) {
            val hasMsgReq = store.getMessageRequests().any { it.id == convKey }
            val hasIncReq = store.getIncomingRequests().any { it.id == convKey }
            tvRequestGateBanner.text = when {
                hasMsgReq -> "Message request from ${peer.displayTitle()}. Tap here to Accept and reply."
                hasIncReq -> "${peer.displayTitle()} sent a friend request. Tap here to Confirm."
                else -> "Tap here to send a friend request (or wait for them to confirm) to chat."
            }
            tvRequestGateBanner.visibility = View.VISIBLE
            layoutChatInputRow.visibility = View.GONE
        } else {
            tvRequestGateBanner.visibility = View.GONE
            layoutChatInputRow.visibility = View.VISIBLE
        }
    }

    private fun openContactInfoScreen() {
        val peer = currentPeer?.let { store.getPeer(it.id) ?: it } ?: return
        currentPeer = peer
        renderPeerAvatarInto(peer, tvContactInfoAvatar, ivContactInfoAvatar)
        val dotColor = if (store.isBlocked(peer.id)) R.color.status_danger else ThemeManager.routeColorRes(peer.route)
        viewContactInfoDot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, dotColor))

        bindPeerNameWithBadge(tvContactInfoName, peer)
        fun bindContactHandleText(p: Peer) {
            // Strict Telegram-style privacy: show ONLY @username (and bio/User ID) — NEVER Gmail or phone!
            val handleParts = buildList {
                if (p.username.isNotBlank()) add("@${p.username}")
                if (p.userId.isNotBlank()) add("ID: ${p.userId}")
                if (isEmpty()) add("ID: ${p.id.take(8)}")
            }
            val bioLine = p.bio.takeIf { it.isNotBlank() }?.let { "\n$it" }.orEmpty()
            tvContactInfoHandle.text = handleParts.joinToString(" • ") + bioLine
        }
        bindContactHandleText(peer)
        tvContactInfoHandle.setOnClickListener {
            val latest = currentPeer?.let { store.getPeer(it.id) ?: it } ?: peer
            val idVal = latest.userId.ifBlank { latest.username }
            if (idVal.isNotBlank()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("AM Air sms ID", idVal))
                Toast.makeText(this, "Copied ID: $idVal", Toast.LENGTH_SHORT).show()
            }
        }
        tvContactInfoHandle.setOnLongClickListener {
            val latest = currentPeer?.let { store.getPeer(it.id) ?: it } ?: peer
            val handleVal = latest.username.takeIf { it.isNotBlank() }?.let { "@$it" }.orEmpty()
            if (handleVal.isNotBlank()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Username", handleVal))
                Toast.makeText(this, "Copied $handleVal", Toast.LENGTH_SHORT).show()
                true
            } else false
        }
        // Always sync live displayId / bio from Firestore when opening Contact info
        if (!peer.isGroup && peer.canonicalConversationKey() != AppStore.SAVED_MESSAGES_KEY) {
            val targetConvKey = peer.canonicalConversationKey()
            lifecycleScope.launch {
                val snap = FirebaseSyncManager.fetchUserSocialProfile(
                    context = this@MainActivity,
                    store = store,
                    targetUsernameRaw = peer.username.ifBlank { targetConvKey },
                    targetUserId = peer.userId,
                    targetDeviceId = peer.id
                ) ?: return@launch
                val refreshed = store.getPeerByAnyId(targetConvKey) ?: peer
                val upgraded = refreshed.copy(
                    userId = AppStore.preferSequentialUid(refreshed.userId, snap.userId),
                    bio = snap.bio.ifBlank { refreshed.bio },
                    name = snap.name.ifBlank { refreshed.name }
                )
                if (upgraded.isAccepted) store.upsertPeer(upgraded) else store.upsertKnownPeerOnly(upgraded)
                if (layoutContactInfoScreen.visibility == View.VISIBLE &&
                    currentPeer?.canonicalConversationKey() == targetConvKey
                ) {
                    currentPeer = upgraded
                    bindPeerNameWithBadge(tvContactInfoName, upgraded)
                    bindContactHandleText(upgraded)
                }
            }
        }
        tvContactInfoRoute.text = when (peer.route) {
            RouteMode.ONLINE -> "🟢 Online (Internet)"
            RouteMode.LAN -> "🔵 Local Router / LAN"
            RouteMode.MESH -> "🟠 Offline E2EE Mesh"
        }
        tvInfoNicknameSub.text = peer.nickname.ifBlank { "Tap to set local nickname" }
        val photoCount = store.getMessages(peer.id).count { it.type == PacketType.IMAGE && !it.deleted }
        tvInfoMediaSub.text = "$photoCount photo${if (photoCount == 1) "" else "s"}"
        tvInfoDisappearSub.text = when (peer.disappearMs) {
            24L * 60 * 60 * 1000 -> "24 hours"
            7L * 24 * 60 * 60 * 1000 -> "7 days"
            else -> "Off"
        }
        tvInfoBlockLabel.text = if (store.isBlocked(peer.id)) "Unblock contact" else "Block contact"
        val canModeratePeer = store.hasStaffAccess &&
            store.canActOn(
                store.myStaffRole(),
                store.staffRoleFor(peer.userId, peer.username, peer.id),
                EnforcementAction.WARN
            )
        rowInfoAdminMod.visibility = if (canModeratePeer) View.VISIBLE else View.GONE

        layoutChatScreen.visibility = View.GONE
        layoutContactInfoScreen.visibility = View.VISIBLE
    }

    private fun closeContactInfoScreen() {
        layoutContactInfoScreen.visibility = View.GONE
        layoutChatScreen.visibility = View.VISIBLE
        currentPeer?.let {
            val refreshed = store.getPeer(it.id) ?: it
            currentPeer = refreshed
            tvChatPeerName.text = refreshed.displayTitle()
            tvBlockedBanner.visibility = if (store.isBlocked(refreshed.id)) View.VISIBLE else View.GONE
        }
    }

    private fun showSetNicknameDialog() {
        val peer = currentPeer ?: return
        val input = EditText(this).apply {
            hint = "Nickname (leave empty to reset)"
            setText(peer.nickname)
            setPadding(48, 32, 48, 16)
        }
        AlertDialog.Builder(this)
            .setTitle("Set nickname for ${peer.name}")
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                store.setPeerNickname(peer.id, input.text?.toString().orEmpty())
                openContactInfoScreen()
                refreshPeersList()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showMediaSummaryDialog() {
        val peer = currentPeer ?: return
        val photos = store.getMessages(peer.id).filter { it.type == PacketType.IMAGE && !it.deleted }
        if (photos.isEmpty()) {
            Toast.makeText(this, "No photos shared in this chat yet", Toast.LENGTH_SHORT).show()
            return
        }
        val names = photos.map { it.attachmentName.ifBlank { "Photo" } }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Shared photos (${photos.size})")
            .setItems(names) { _, which ->
                val m = photos[which]
                if (m.attachmentPath.isNotBlank()) {
                    PhotoViewerActivity.start(this, m.attachmentPath, m.attachmentName.ifBlank { "Photo" })
                }
            }
            .show()
    }

    private fun toggleBlockCurrentPeer() {
        val peer = currentPeer ?: return
        val nextBlocked = !store.isBlocked(peer.id)
        store.setBlocked(peer.id, nextBlocked)
        tvBlockedBanner.visibility = if (nextBlocked) View.VISIBLE else View.GONE
        tvInfoBlockLabel.text = if (nextBlocked) "Unblock contact" else "Block contact"
        refreshPeersList()
        Toast.makeText(
            this,
            if (nextBlocked) "Contact blocked" else "Contact unblocked",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showMessageActionsMenu(msg: ChatMessage) {
        if (msg.deleted) return
        val quickEmojis = arrayOf("❤️", "👍", "😂", "😮", "😢", "🙏", "+ More")
        val options = mutableListOf("Reply", if (msg.isPinned) "Unpin" else "Pin")
        if (msg.type == PacketType.TEXT && msg.text.isNotBlank()) options.add("Copy")
        if (msg.isOutgoing && msg.type == PacketType.TEXT) options.add("Edit")
        if (msg.type == PacketType.IMAGE && msg.attachmentPath.isNotBlank()) options.add("Save to Gallery")
        options.add("Delete for me")
        if (msg.isOutgoing) options.add("Delete for everyone")

        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(24, 20, 24, 4)
        }
        val reactionRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
            setPadding(0, 0, 0, 14)
        }
        var dialogRef: AlertDialog? = null
        quickEmojis.forEach { em ->
            val tv = TextView(this).apply {
                text = em
                textSize = if (em.startsWith("+")) 12f else 21f
                setPadding(12, 8, 12, 8)
                setOnClickListener {
                    performHapticClockTick(this)
                    dialogRef?.dismiss()
                    if (em.startsWith("+")) {
                        showCustomEmojiReactionDialog(msg)
                    } else {
                        applyReaction(msg, em)
                    }
                }
            }
            reactionRow.addView(tv)
        }
        container.addView(reactionRow)

        dialogRef = AlertDialog.Builder(this)
            .setCustomTitle(container)
            .setItems(options.toTypedArray()) { _, which ->
                when (options[which]) {
                    "Reply" -> startReplyingTo(msg)
                    "Pin", "Unpin" -> {
                        val pinned = store.togglePinMessage(msg.peerId, msg.id)
                        relayService?.sendPinMessageAsync(msg.peerId, msg.id, pinned != null)
                        refreshPinnedBanner(msg.peerId)
                    }
                    "Copy" -> {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Message", msg.text))
                        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
                    }
                    "Edit" -> showEditMessageDialog(msg)
                    "Save to Gallery" -> saveImageExplicitly(msg)
                    "Delete for me" -> {
                        store.deleteMessageForMe(msg.peerId, msg.id)
                        chatAdapter.submitList(store.getMessages(msg.peerId))
                    }
                    "Delete for everyone" -> {
                        store.markMessageDeletedForEveryone(msg.peerId, msg.id, byMe = true)
                        chatAdapter.submitList(store.getMessages(msg.peerId))
                        lifecycleScope.launch {
                            relayService?.sendMessageDelete(msg.peerId, msg.id)
                        }
                    }
                }
            }
            .show()
    }

    private fun showCustomEmojiReactionDialog(msg: ChatMessage) {
        val extra = arrayOf("🔥", "🎉", "💯", "😍", "👏", "🤝", "🚀", "😎", "🥳", "💪", "✨", "🤩")
        AlertDialog.Builder(this)
            .setTitle("Pick reaction")
            .setItems(extra) { _, idx -> applyReaction(msg, extra[idx]) }
            .show()
    }

    private fun applyReaction(msg: ChatMessage, emoji: String) {
        val next = if (msg.reaction == emoji) "" else emoji
        store.setMessageReaction(msg.peerId, msg.id, next)
        relayService?.sendReactionAsync(msg.peerId, msg.id, next)
    }

    private fun startReplyingTo(msg: ChatMessage) {
        pendingReplyMsg = msg
        val preview = when (msg.type) {
            PacketType.VOICE -> "Voice note"
            PacketType.IMAGE -> "Photo"
            PacketType.FILE -> msg.attachmentName.ifBlank { "File" }
            else -> msg.text.take(60)
        }
        tvReplyBarText.text = "Replying: $preview"
        layoutReplyBar.visibility = View.VISIBLE
        etMessage.requestFocus()
    }

    private fun clearReplyBar() {
        pendingReplyMsg = null
        layoutReplyBar.visibility = View.GONE
    }

    private fun refreshPinnedBanner(convKey: String) {
        val pinned = store.getPinnedMessage(convKey)
        if (pinned != null) {
            layoutPinnedBanner.visibility = View.VISIBLE
            tvPinnedText.text = when (pinned.type) {
                PacketType.IMAGE -> "Pinned Photo"
                PacketType.VOICE -> "Pinned Voice note"
                else -> pinned.text.take(70)
            }
        } else {
            layoutPinnedBanner.visibility = View.GONE
        }
    }

    private fun updateTypingIndicator(isTyping: Boolean) {
        typingDotJob?.cancel()
        if (!isTyping) {
            layoutTypingIndicator.visibility = View.GONE
            return
        }
        layoutTypingIndicator.visibility = View.VISIBLE
        typingDotJob = lifecycleScope.launch {
            val dots = listOf(tvTypingDot1, tvTypingDot2, tvTypingDot3)
            var step = 0
            while (isActive) {
                dots.forEachIndexed { idx, tv ->
                    tv.alpha = if (idx == step % 3) 1.0f else 0.35f
                }
                step++
                delay(280)
            }
        }
    }

    private fun performHapticClockTick(view: View) {
        runCatching { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
    }

    private fun startVoiceTranscription(msg: ChatMessage) {
        pendingTranscribeMsg = msg
        val intent = Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, "Speak or verify voice transcript")
        }
        runCatching {
            transcribeLauncher.launch(intent)
        }.onFailure {
            pendingTranscribeMsg = null
            Toast.makeText(this, "On-device speech recognizer unavailable on this phone", Toast.LENGTH_SHORT).show()
        }
    }

    private fun isCurrentlyOnline(): Boolean =
        relayService?.networkMonitor?.hasInternet() == true

    private fun showChatAppearanceDialog() {
        val options = arrayOf(
            "Accent: Emerald Green (WhatsApp)",
            "Accent: Electric Indigo (Messenger)",
            "Accent: Sky Cyan (Telegram)",
            "Accent: Midnight Gold",
            "Wallpaper: Classic Doodle",
            "Wallpaper: Deep Slate",
            "Wallpaper: Pure AMOLED Black",
            "Wallpaper: Choose from Gallery"
        )
        AlertDialog.Builder(this)
            .setTitle("Chat Appearance")
            .setItems(options) { _, idx ->
                when (idx) {
                    0 -> { store.accentBubbleHex = "#005C4B"; chatAdapter.setBubbleAccentColor("#005C4B") }
                    1 -> { store.accentBubbleHex = "#4F46E5"; chatAdapter.setBubbleAccentColor("#4F46E5") }
                    2 -> { store.accentBubbleHex = "#0284C7"; chatAdapter.setBubbleAccentColor("#0284C7") }
                    3 -> { store.accentBubbleHex = "#92400E"; chatAdapter.setBubbleAccentColor("#92400E") }
                    4 -> { store.chatWallpaperId = "doodle"; store.customWallpaperPath = ""; applySavedChatWallpaper() }
                    5 -> { store.chatWallpaperId = "slate"; store.customWallpaperPath = ""; applySavedChatWallpaper() }
                    6 -> { store.chatWallpaperId = "amoled"; store.customWallpaperPath = ""; applySavedChatWallpaper() }
                    7 -> customWallpaperLauncher.launch(
                        androidx.activity.result.PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                }
            }
            .show()
    }

    private fun saveCustomWallpaperFromUri(uri: Uri) {
        lifecycleScope.launch {
            val path = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@runCatching ""
                    val file = store.saveOwnMediaFile("chat_wall.jpg", bytes)
                    file.absolutePath
                }.getOrDefault("")
            }
            if (path.isNotBlank()) {
                store.chatWallpaperId = "custom"
                store.customWallpaperPath = path
                applySavedChatWallpaper()
                Toast.makeText(this@MainActivity, "Wallpaper updated", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun applySavedChatWallpaper() {
        when (store.chatWallpaperId) {
            "slate" -> rvMessages.setBackgroundColor(android.graphics.Color.parseColor("#0F172A"))
            "amoled" -> rvMessages.setBackgroundColor(android.graphics.Color.BLACK)
            "custom" -> {
                val path = store.customWallpaperPath.takeIf { it.isNotBlank() }
                if (path != null) {
                    lifecycleScope.launch {
                        val bmp = withContext(Dispatchers.IO) {
                            ImageCacheHelper.decodeSampledFile(path, 1080, 1920)
                        }
                        if (bmp != null && store.chatWallpaperId == "custom") {
                            rvMessages.background = android.graphics.drawable.BitmapDrawable(resources, bmp)
                        } else if (store.chatWallpaperId == "custom") {
                            rvMessages.setBackgroundResource(R.drawable.bg_chat_wallpaper)
                        }
                    }
                    return
                }
                rvMessages.setBackgroundResource(R.drawable.bg_chat_wallpaper)
            }
            else -> rvMessages.setBackgroundResource(R.drawable.bg_chat_wallpaper)
        }
    }

    private fun showEditMessageDialog(msg: ChatMessage) {
        val input = EditText(this).apply {
            setText(msg.text)
            setSelection(msg.text.length)
            setPadding(48, 32, 48, 16)
        }
        AlertDialog.Builder(this)
            .setTitle("Edit message")
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                val newText = input.text?.toString()?.trim().orEmpty()
                if (newText.isNotEmpty() && newText != msg.text) {
                    store.editMessage(msg.peerId, msg.id, newText)
                    chatAdapter.submitList(store.getMessages(msg.peerId))
                    lifecycleScope.launch {
                        relayService?.sendMessageEdit(msg.peerId, msg.id, newText)
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun saveImageExplicitly(msg: ChatMessage) {
        val file = File(msg.attachmentPath)
        if (!file.exists()) return
        val name = msg.attachmentName.ifBlank { "photo_${msg.timestamp}.jpg" }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            pendingSaveImage = file to name
            legacySavePermLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            val ok = MediaSaveHelper.saveImageToGallery(this, file, name)
            Toast.makeText(
                this,
                if (ok) "Saved to Gallery" else "Failed to save image",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun closeChat() {
        chatMessagesJob?.cancel()
        chatMessagesJob = null
        voiceProgressJob?.cancel()
        voiceProgressJob = null
        if (::chatDictationHelper.isInitialized) {
            chatDictationHelper.stop()
        }
        if (isRecordingVoice) cancelVoiceRecording()
        mediaEngine.stopPlayback()
        chatAdapter.setPlayingMessage(null)
        currentPeer = null
        currentConversationKey = null
        relayService?.activeChatPeerId = null
        layoutChatScreen.visibility = View.GONE
        layoutPeersScreen.visibility = View.VISIBLE
        refreshPeersList()
    }

    private fun sendCurrentText() {
        if (store.isAccountRestricted()) {
            Toast.makeText(this, "Your account is currently suspended.", Toast.LENGTH_LONG).show()
            return
        }
        val peer = currentPeer ?: return
        val convKey = currentConversationKey ?: store.resolveConversationKey(peer.id)
        if (::chatDictationHelper.isInitialized) {
            chatDictationHelper.stop()
        }
        if (convKey != AppStore.SAVED_MESSAGES_KEY && !peer.isGroup && !peer.isAccepted) {
            Toast.makeText(this, "Wait for them to confirm your friend request first", Toast.LENGTH_SHORT).show()
            return
        }
        val text = etMessage.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        if (store.isBlocked(convKey)) {
            Toast.makeText(this, "Unblock user to send messages", Toast.LENGTH_SHORT).show()
            return
        }
        val svc = relayService ?: return
        val reply = pendingReplyMsg
        val replyId = reply?.id.orEmpty()
        val replyPrev = if (reply != null) {
            when (reply.type) {
                PacketType.IMAGE -> "Photo"
                PacketType.VOICE -> "Voice note"
                else -> reply.text.take(60)
            }
        } else ""
        etMessage.setText("")
        clearReplyBar()
        lastTypingSentMs = 0L
        svc.sendTypingAsync(convKey, false)

        lifecycleScope.launch {
            val sent = svc.sendText(convKey, text, replyId, replyPrev)
            if (convKey != AppStore.SAVED_MESSAGES_KEY &&
                sent.deliveryStatus == MessageStatus.PENDING_MESH &&
                svc.networkMonitor.hasInternet() != true
            ) {
                maybeShowOfflineQuickShareBottomSheet(force = true)
            }
        }
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun setupVoiceMicTouchAndTap() {
        var downX = 0f
        var downAtMs = 0L
        var holdCancelled = false
        btnVoice.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    if (isRecordingVoice) {
                        // Already locked: tap stops & sends
                        finishAndSendVoiceNote()
                        return@setOnTouchListener true
                    }
                    downX = ev.rawX
                    downAtMs = System.currentTimeMillis()
                    holdCancelled = false
                    startVoiceRecordingSession(locked = false)
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (isRecordingVoice && !isVoiceLocked && !holdCancelled) {
                        val dx = ev.rawX - downX
                        val cancelThreshold = -90f * resources.displayMetrics.density
                        if (dx <= cancelThreshold) {
                            holdCancelled = true
                            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            cancelVoiceRecording()
                            Toast.makeText(this, "Voice recording cancelled", Toast.LENGTH_SHORT).show()
                        }
                    }
                    true
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    if (holdCancelled) return@setOnTouchListener true
                    val heldMs = System.currentTimeMillis() - downAtMs
                    if (isRecordingVoice) {
                        if (ev.actionMasked == android.view.MotionEvent.ACTION_CANCEL) {
                            cancelVoiceRecording()
                        } else if (heldMs >= 450L) {
                            // Released after hold -> auto send (WhatsApp / Messenger style)
                            finishAndSendVoiceNote()
                        } else {
                            // Quick tap -> lock recording mode with Send / Cancel controls
                            isVoiceLocked = true
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun startVoiceRecordingSession(locked: Boolean) {
        if (store.isAccountRestricted()) {
            Toast.makeText(this, "Your account is currently suspended.", Toast.LENGTH_LONG).show()
            return
        }
        if (currentPeer == null) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            permissionsLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            return
        }
        val outFile = store.createVoiceNoteFile()
        if (mediaEngine.startVoiceNote(outFile)) {
            isRecordingVoice = true
            isVoiceLocked = locked
            btnVoice.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            layoutRecordingBar.visibility = View.VISIBLE
            btnVoice.setImageResource(R.drawable.ic_stop)
            btnSend.visibility = View.GONE
            val start = System.currentTimeMillis()
            recordingTimerJob?.cancel()
            recordingTimerJob = lifecycleScope.launch {
                while (isActive && isRecordingVoice) {
                    val sec = ((System.currentTimeMillis() - start) / 1000L).toInt()
                    val hint = if (isVoiceLocked) "Recording… (Tap Send ✓)" else "◀ Slide left to cancel"
                    tvRecordingTimer.text = String.format(Locale.US, "%02d:%02d • %s", sec / 60, sec % 60, hint)
                    delay(250)
                }
            }
        }
    }

    private fun finishAndSendVoiceNote() {
        val peer = currentPeer ?: return
        if (!isRecordingVoice) return
        isRecordingVoice = false
        isVoiceLocked = false
        recordingTimerJob?.cancel()
        layoutRecordingBar.visibility = View.GONE
        btnVoice.setImageResource(R.drawable.ic_mic)
        val result = mediaEngine.stopVoiceNote() ?: run {
            Toast.makeText(this, "Hold longer to record a voice note", Toast.LENGTH_SHORT).show()
            return
        }
        val (file, durationMs) = result
        val svc = relayService ?: return
        val convKey = currentConversationKey ?: store.resolveConversationKey(peer.id)
        if (::chatDictationHelper.isInitialized) {
            chatDictationHelper.stop()
        }
        val sec = (durationMs / 1000L).coerceAtLeast(1L)
        val taggedFile = File(file.parentFile, "voice_${sec}s_${System.currentTimeMillis()}.m4a")
        val finalFile = if (file.renameTo(taggedFile)) taggedFile else file
        // Optimistic voice bubble immediately in chat before IO read & network dispatch
        val staged = svc.stageOptimisticAttachment(
            peerId = convKey,
            type = PacketType.VOICE,
            mimeType = "audio/mp4",
            fileName = finalFile.name,
            localPath = finalFile.absolutePath
        )
        lifecycleScope.launch {
            val bytes = withContext(Dispatchers.IO) { finalFile.readBytes() }
            val sent = svc.sendAttachment(
                peerId = convKey,
                rawBytes = bytes,
                type = PacketType.VOICE,
                mimeType = "audio/mp4",
                fileName = finalFile.name,
                localPath = finalFile.absolutePath,
                existingMessageId = staged.id
            )
            if (sent.deliveryStatus == MessageStatus.PENDING_MESH && svc.networkMonitor.hasInternet() != true) {
                maybeShowOfflineQuickShareBottomSheet(force = true)
            }
        }
    }

    private fun cancelVoiceRecording() {
        isRecordingVoice = false
        isVoiceLocked = false
        recordingTimerJob?.cancel()
        layoutRecordingBar.visibility = View.GONE
        btnVoice.setImageResource(R.drawable.ic_mic)
        mediaEngine.cancelVoiceNote()
    }

    private fun handlePickedAttachment(uri: Uri) {
        val peer = currentPeer ?: return
        val svc = relayService ?: return
        val convKey = currentConversationKey ?: store.resolveConversationKey(peer.id)
        if (::chatDictationHelper.isInitialized) {
            chatDictationHelper.stop()
        }
        lifecycleScope.launch {
            var tooLarge = false
            val stagedInfo = withContext(Dispatchers.IO) {
                runCatching {
                    val mime = contentResolver.getType(uri) ?: "application/octet-stream"
                    val name = queryFileName(uri) ?: "file_${System.currentTimeMillis()}"
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@runCatching null
                    if (bytes.size > MAX_ATTACHMENT_BYTES) {
                        tooLarge = true
                        return@runCatching null
                    }
                    val type = if (mime.startsWith("image/")) PacketType.IMAGE else PacketType.FILE
                    val saved = store.saveOwnMediaFile(name, bytes)
                    Triple(saved, type, Pair(name, mime)) to bytes
                }.getOrNull()
            }

            if (tooLarge) {
                Toast.makeText(this@MainActivity, "File must be under 8 MB", Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (stagedInfo == null) return@launch
            val (metaTriple, rawBytes) = stagedInfo
            val (file, type, meta) = metaTriple
            // Optimistic photo/file bubble appears right away while background compression & upload run
            val staged = svc.stageOptimisticAttachment(
                peerId = convKey,
                type = type,
                mimeType = meta.second,
                fileName = meta.first,
                localPath = file.absolutePath
            )
            val sent = withContext(Dispatchers.IO) {
                svc.sendAttachment(
                    peerId = convKey,
                    rawBytes = rawBytes,
                    type = type,
                    mimeType = meta.second,
                    fileName = meta.first,
                    localPath = file.absolutePath,
                    existingMessageId = staged.id
                )
            }
            if (sent.deliveryStatus == MessageStatus.PENDING_MESH && svc.networkMonitor.hasInternet() != true) {
                maybeShowOfflineQuickShareBottomSheet(force = true)
            }
        }
    }

    private fun handleAttachmentClick(msg: ChatMessage) {
        if (msg.type == PacketType.LOCATION) {
            val obj = runCatching { JSONObject(msg.text) }.getOrNull() ?: return
            val lat = obj.optDouble("lat", 0.0)
            val lng = obj.optDouble("lng", 0.0)
            val label = obj.optString("label", "Shared Location")
            val uri = Uri.parse("geo:$lat,$lng?q=$lat,$lng($label)")
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                .onFailure { Toast.makeText(this, "No map app found ($lat, $lng)", Toast.LENGTH_SHORT).show() }
            return
        }
        if (msg.type == PacketType.CONTACT_CARD) {
            val obj = runCatching { JSONObject(msg.text) }.getOrNull() ?: return
            val id = obj.optString("id").ifBlank { return }
            val peer = Peer(
                id = id,
                name = obj.optString("name", "Contact"),
                username = obj.optString("username"),
                userId = obj.optString("userId"),
                isAccepted = true
            )
            store.upsertPeer(peer)
            openChat(peer)
            return
        }
        if (msg.attachmentPath.isBlank()) return
        val file = File(msg.attachmentPath)
        if (!file.exists()) {
            Toast.makeText(this, "File unavailable", Toast.LENGTH_SHORT).show()
            return
        }
        if (msg.type == PacketType.IMAGE) {
            PhotoViewerActivity.start(this, file.absolutePath, msg.attachmentName.ifBlank { "Photo" })
            return
        }
        if (msg.type == PacketType.VOICE) {
            voiceProgressJob?.cancel()
            val nowPlaying = mediaEngine.togglePlayVoiceNote(msg.attachmentPath) {
                runOnUiThread {
                    voiceProgressJob?.cancel()
                    chatAdapter.setPlayingMessage(null)
                }
            }
            chatAdapter.setPlayingMessage(if (nowPlaying) msg.id else null)
            if (nowPlaying) {
                voiceProgressJob = lifecycleScope.launch {
                    while (isActive && mediaEngine.isPlaying()) {
                        chatAdapter.updatePlaybackProgress(
                            msg.id,
                            mediaEngine.getPlaybackPositionMs(),
                            mediaEngine.getPlaybackDurationMs()
                        )
                        delay(120)
                    }
                }
            }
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

    private fun openCameraShortcut() {
        runCatching { cameraLauncher.launch(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)) }
            .onFailure { Toast.makeText(this, "Camera unavailable", Toast.LENGTH_SHORT).show() }
    }

    // ==================== CALLS & OFFLINE RADIO FLOW ====================

    private fun startLocalCall(peer: Peer, isVideo: Boolean) {
        if (store.isAccountRestricted()) {
            Toast.makeText(this, "Your account is currently suspended.", Toast.LENGTH_LONG).show()
            return
        }
        if (!peer.isGroup && !peer.isAccepted && peer.id != AppStore.SAVED_MESSAGES_KEY) {
            Toast.makeText(this, "Friend request must be confirmed before calling", Toast.LENGTH_SHORT).show()
            return
        }
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.MODIFY_AUDIO_SETTINGS)
        if (isVideo) needed.add(Manifest.permission.CAMERA)
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionsLauncher.launch(missing.toTypedArray())
            return
        }

        val hasInternet = relayService?.networkMonitor?.hasInternet() == true
        if (!hasInternet) {
            if (!store.offlineModeEnabled || !areOfflineRadiosReady()) {
                maybeShowOfflineQuickShareBottomSheet(force = true)
                return
            }
        }

        val route = relayService?.activeRoute?.value ?: RouteMode.MESH
        val callPeerTitle = peer.displayTitle()
        store.addCallLog(
            CallLogEntry(
                id = java.util.UUID.randomUUID().toString(),
                peerId = peer.id,
                peerName = callPeerTitle,
                isVideo = isVideo,
                isOutgoing = true,
                routeMode = route
            )
        )
        store.recordCallActivityTimestamp(peer.canonicalConversationKey(), isVideo = isVideo, isOutgoing = true)
        CallActivity.start(this, peer.id, callPeerTitle, isVideo = isVideo, isIncoming = false)
    }

    private fun handleIncomingCallSignal(peerId: String, jsonStr: String) {
        val obj = runCatching { JSONObject(jsonStr) }.getOrNull() ?: return
        val action = obj.optString("action")
        if (action == "hangup" || action == "reject" || action == "CALL_END" || action == "CALL_REJECT") {
            if (incomingCallPeerId == peerId) {
                incomingCallDialog?.dismiss()
                incomingCallDialog = null
                incomingCallPeerId = null
            }
            return
        }

        if (action == "invite" || action == "CALL_OFFER") {
            // Full-screen incoming call notification + ringtone is fired by RelayService!
            return
        }
    }

    private fun renderProfileAvatar() {
        tvProfileAvatar.text = com.airhybrid.app.core.DisplayNameUtils.avatarInitial(store.displayName, store.username)
        ImageCacheHelper.loadFileAsync(
            imageView = ivProfileAvatar,
            fallbackView = tvProfileAvatar,
            filePath = store.getProfileAvatarFile().absolutePath,
            reqW = 256,
            reqH = 256
        )
    }

    private fun showProfilePhotoSheet() {
        val options = arrayOf("Choose from Gallery", "Take Photo", "Remove Photo")
        AlertDialog.Builder(this)
            .setTitle("Profile photo")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> avatarGalleryLauncher.launch(
                        androidx.activity.result.PickVisualMediaRequest(
                            ActivityResultContracts.PickVisualMedia.ImageOnly
                        )
                    )
                    1 -> launchAvatarCamera()
                    2 -> {
                        ImageCacheHelper.invalidatePath(store.getProfileAvatarFile().absolutePath)
                        store.clearProfileAvatar()
                        renderProfileAvatar()
                        relayService?.syncMyAvatarToAllPeersAsync()
                        Toast.makeText(this, "Profile photo removed", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    private fun launchAvatarCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            permissionsLauncher.launch(arrayOf(Manifest.permission.CAMERA))
            return
        }
        runCatching {
            val dir = File(cacheDir, "camera").apply { mkdirs() }
            val tmpFile = File(dir, "avatar_capture.jpg")
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", tmpFile)
            pendingAvatarCamUri = uri
            avatarCameraLauncher.launch(uri)
        }.onFailure {
            Toast.makeText(this, "Camera unavailable", Toast.LENGTH_SHORT).show()
        }
    }

    private fun saveAvatarFromUri(uri: Uri) {
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: return@runCatching false
                    val target = store.getProfileAvatarFile()
                    val saved = MediaSaveHelper.saveResizedAvatar(bytes, target, 512)
                    if (saved) store.profileAvatarPath = target.absolutePath
                    saved
                }.getOrDefault(false)
            }
            if (ok) {
                ImageCacheHelper.invalidatePath(store.getProfileAvatarFile().absolutePath)
                renderProfileAvatar()
                refreshCommunityBottomBar()
                relayService?.syncMyAvatarToAllPeersAsync()
                Toast.makeText(this@MainActivity, "Profile photo updated", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@MainActivity, "Failed to update photo", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showImageSaveMenu(msg: ChatMessage) {
        val file = File(msg.attachmentPath)
        if (!file.exists()) return
        val name = msg.attachmentName.ifBlank { "photo_${msg.timestamp}.jpg" }
        AlertDialog.Builder(this)
            .setItems(arrayOf("Save to Gallery")) { _, _ ->
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                    ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    pendingSaveImage = file to name
                    legacySavePermLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                } else {
                    val ok = MediaSaveHelper.saveImageToGallery(this, file, name)
                    Toast.makeText(
                        this,
                        if (ok) "Saved to Gallery" else "Failed to save image",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            .show()
    }

    // Quick Share / SHAREit-style Offline-Only Bottom Sheet + Wi-Fi/Location Helpers (ZERO Bluetooth)

    private fun hasOfflineWifiLocationPermissions(): Boolean {
        val locOk = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val nearbyOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.NEARBY_WIFI_DEVICES) ==
                PackageManager.PERMISSION_GRANTED
        } else true
        return locOk || nearbyOk
    }

    private fun maybeShowOfflineQuickShareBottomSheet(force: Boolean) {
        if (isFinishing || isDestroyed || !store.isSignedIn) return
        if (relayService?.networkMonitor?.hasInternet() == true) {
            dismissOfflineQuickShareSheet()
            return
        }
        if (!force && (offlineSheetDismissedThisSession || offlineQuickShareDialog?.isShowing == true)) return
        if (offlineQuickShareDialog?.isShowing == true) return

        val dialog = BottomSheetDialog(this)
        val density = resources.displayMetrics.density
        val pad = (22 * density).toInt()
        val sheetBg = android.graphics.drawable.GradientDrawable().apply {
            setColor(android.graphics.Color.parseColor("#111B21"))
            val r = 22f * density
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }

        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            background = sheetBg
            setPadding(pad, (14 * density).toInt(), pad, (26 * density).toInt())
        }

        // Top drag handle pill
        val handle = View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#3B4A54"))
                cornerRadius = 4f * density
            }
            layoutParams = android.widget.LinearLayout.LayoutParams(
                (44 * density).toInt(),
                (4 * density).toInt()
            ).apply {
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                bottomMargin = (18 * density).toInt()
            }
        }
        root.addView(handle)

        val badgePill = TextView(this).apply {
            text = "📡  OFFLINE MESH READY"
            setTextColor(android.graphics.Color.parseColor("#F59E0B"))
            textSize = 11f
            setTypeface(null, android.graphics.Typeface.BOLD)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#2A2112"))
                cornerRadius = 99f * density
            }
            setPadding((14 * density).toInt(), (6 * density).toInt(), (14 * density).toInt(), (6 * density).toInt())
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (12 * density).toInt() }
        }
        root.addView(badgePill)

        val title = TextView(this).apply {
            text = "No Internet Connection"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 19f
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        root.addView(title)

        val body = TextView(this).apply {
            text = "No Internet Connection — Turn on Wi-Fi & Location to send via Offline Mode / Nearby Mesh.\n\n" +
                "Your messages are queued safely with E2E encryption and will hop over Wi-Fi Direct / LAN (max 4 hops) " +
                "to nearby AM Air sms users or any phone with internet."
            setTextColor(android.graphics.Color.parseColor("#94A3B8"))
            textSize = 13.5f
            setPadding(0, (8 * density).toInt(), 0, (20 * density).toInt())
        }
        root.addView(body)

        val btnEnable = TextView(this).apply {
            text = "Enable Offline Mode"
            setTextColor(android.graphics.Color.parseColor("#0B141A"))
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = android.view.Gravity.CENTER
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#25D366"))
                cornerRadius = 14f * density
            }
            setPadding((18 * density).toInt(), (14 * density).toInt(), (18 * density).toInt(), (14 * density).toInt())
            setOnClickListener {
                dialog.dismiss()
                activateOfflineQuickShareOneTap()
            }
        }
        root.addView(btnEnable)

        val btnKeepQueued = TextView(this).apply {
            text = "Keep Queued"
            setTextColor(android.graphics.Color.parseColor("#8696A0"))
            textSize = 13f
            gravity = android.view.Gravity.CENTER
            setPadding(0, (14 * density).toInt(), 0, (4 * density).toInt())
            setOnClickListener {
                offlineSheetDismissedThisSession = true
                dialog.dismiss()
            }
        }
        root.addView(btnKeepQueued)

        dialog.setOnDismissListener {
            offlineSheetDismissedThisSession = true
            if (offlineQuickShareDialog === dialog) offlineQuickShareDialog = null
        }
        dialog.setContentView(root)
        offlineQuickShareDialog = dialog
        runCatching { dialog.show() }
    }

    private fun dismissOfflineQuickShareSheet() {
        runCatching { offlineQuickShareDialog?.dismiss() }
        offlineQuickShareDialog = null
    }

    private fun activateOfflineQuickShareOneTap() {
        relayService?.setOfflineModeEnabled(true) ?: run { store.offlineModeEnabled = true }
        if (::tvSettingNetworkSub.isInitialized) {
            tvSettingNetworkSub.text = "🟠 Hybrid Online + Wi-Fi/LAN Mesh"
        }
        val missing = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.NEARBY_WIFI_DEVICES)
            != PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }
        if (missing.isNotEmpty()) {
            offlineEnablePendingSettings = true
            permissionsLauncher.launch(missing.toTypedArray())
        } else {
            completeOfflineModeActivation()
        }
    }

    private fun completeOfflineModeActivation() {
        relayService?.triggerFindNearby()
        val wifiMgr = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val wifiOn = wifiMgr == null || wifiMgr.isWifiEnabled
        val locMgr = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val locOn = locMgr == null ||
            locMgr.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
            locMgr.isProviderEnabled(LocationManager.NETWORK_PROVIDER)

        if (!wifiOn) {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Intent(Settings.Panel.ACTION_WIFI)
            } else {
                Intent(Settings.ACTION_WIFI_SETTINGS)
            }
            runCatching { startActivity(intent) }
        } else if (!locOn) {
            runCatching { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
        } else {
            Toast.makeText(
                this,
                "Offline Wi-Fi / Location Mesh active — scanning nearby AM Air sms devices",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun areOfflineRadiosReady(): Boolean {
        val wifiMgr = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val wifiOn = wifiMgr == null || wifiMgr.isWifiEnabled
        val locMgr = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val locOn = locMgr == null ||
            locMgr.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
            locMgr.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        return wifiOn && locOn && hasOfflineWifiLocationPermissions()
    }

    private fun ensureOfflineRadiosEnabled(promptLocation: Boolean) {
        if (radioPromptedOnce && !promptLocation) return
        radioPromptedOnce = true

        val wifiMgr = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifiMgr != null && !wifiMgr.isWifiEnabled) {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Intent(Settings.Panel.ACTION_WIFI)
            } else {
                Intent(Settings.ACTION_WIFI_SETTINGS)
            }
            runCatching { startActivity(intent) }
            return
        }

        if (promptLocation) {
            val locMgr = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            val locOn = locMgr != null && (
                locMgr.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                    locMgr.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
                )
            if (!locOn) {
                runCatching { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
            }
        }
    }

    private fun showOfflineRadioPromptDialog(peer: Peer, isVideo: Boolean) {
        maybeShowOfflineQuickShareBottomSheet(force = true)
    }

    private fun showChatOverflowMenu(anchor: View) {
        val peer = currentPeer ?: return
        val popup = PopupMenu(this, anchor)
        popup.menuInflater.inflate(R.menu.menu_chat, popup.menu)
        val blocked = store.isBlocked(peer.id)
        popup.menu.findItem(R.id.action_toggle_block)?.title =
            getString(if (blocked) R.string.menu_unblock_user else R.string.menu_block_user)
        popup.menu.findItem(R.id.action_toggle_favorite)?.title =
            if (peer.isFavorite) "Remove from Favorites" else "Add to Favorites"

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_view_contact -> {
                    openContactInfoScreen()
                    true
                }
                R.id.action_toggle_favorite -> {
                    store.toggleFavorite(peer.id)
                    currentPeer = store.getPeer(peer.id)
                    refreshPeersList()
                    true
                }
                R.id.action_screen_share -> {
                    mediaEngine.createScreenCaptureIntent()?.let { screenShareLauncher.launch(it) }
                    true
                }
                R.id.action_toggle_block -> {
                    val nextBlocked = !store.isBlocked(peer.id)
                    store.setBlocked(peer.id, nextBlocked)
                    tvBlockedBanner.visibility = if (nextBlocked) View.VISIBLE else View.GONE
                    refreshPeersList()
                    true
                }
                R.id.action_report_user -> {
                    showReportDirectUserDialog(peer, "DIRECT_CHAT")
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
            if (peer.isPinned) "Unpin chat" else "Pin chat",
            if (peer.isFavorite) "Remove from Favorites" else "Add to Favorites",
            if (blocked) "Unblock user" else "Block user",
            "Clear chat"
        )
        AlertDialog.Builder(this)
            .setTitle(peer.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        val pinned = store.togglePinChat(peer.id)
                        refreshPeersList()
                        Toast.makeText(
                            this,
                            if (pinned) "Pinned ${peer.displayTitle()}" else "Unpinned ${peer.displayTitle()}",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    1 -> { store.toggleFavorite(peer.id); refreshPeersList() }
                    2 -> { store.setBlocked(peer.id, !blocked); refreshPeersList() }
                    3 -> { store.clearChat(peer.id); refreshPeersList() }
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

    private fun showAddContactDialog(isGroup: Boolean) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_edit_profile, null)
        val l1 = view.findViewById<TextView>(R.id.tvDialogLabel1)
        val e1 = view.findViewById<EditText>(R.id.etDialogInput1)
        val l2 = view.findViewById<TextView>(R.id.tvDialogLabel2)
        val e2 = view.findViewById<EditText>(R.id.etDialogInput2)

        l1.text = if (isGroup) "Group name" else "Name"
        e1.hint = if (isGroup) "Friends Mesh" else "Friend"
        l2.text = if (isGroup) "Group ID" else "@username, User ID, or Gmail"
        e2.hint = if (isGroup) "e.g. group01" else "@alamin3829, 0000000051, or friend@gmail.com"

        AlertDialog.Builder(this)
            .setTitle(if (isGroup) "New group" else "Follow / Find People")
            .setView(view)
            .setPositiveButton(if (isGroup) "Create" else "Follow") { _, _ ->
                val raw = e2.text?.toString()?.trim().orEmpty()
                val paddedQueryUid = AppStore.normalizeUidQuery(raw)
                if (raw.isNotEmpty() &&
                    raw != store.deviceId &&
                    raw != store.userId &&
                    (paddedQueryUid.isEmpty() || paddedQueryUid != store.userId)
                ) {
                    val isEmail = Patterns.EMAIL_ADDRESS.matcher(raw).matches()
                    val isNumericUid = raw.all { it.isDigit() } && raw.length in 1..10
                    val isHandle = raw.startsWith("@") || (!isEmail && !isNumericUid && raw.length <= 24)
                    val normalized = raw.lowercase().removePrefix("@")
                    val existing = store.getPeerByAnyId(normalized)
                        ?: paddedQueryUid.takeIf { it.isNotEmpty() }?.let { store.getPeerByAnyId(it) }
                    if (existing != null) {
                        if (existing.isAccepted || isGroup) {
                            val accepted = existing.copy(isAccepted = true, isGroup = isGroup || existing.isGroup)
                            store.upsertPeer(accepted)
                            refreshPeersList()
                            if (!isGroup) openChat(accepted)
                        } else {
                            relayService?.let { svc -> lifecycleScope.launch { svc.sendFriendRequest(existing) } }
                            Toast.makeText(this, "Following ${existing.displayTitle()}", Toast.LENGTH_SHORT).show()
                            selectTab(HomeTab.REQUESTS)
                        }
                        return@setPositiveButton
                    }
                    val cachedDisc = if (!isGroup) {
                        store.getDiscoverUsers().firstOrNull {
                            it.username.equals(normalized, true) ||
                                it.userId == normalized ||
                                (paddedQueryUid.isNotEmpty() && AppStore.normalizeUidQuery(it.userId) == paddedQueryUid) ||
                                it.deviceId.equals(normalized, true)
                        }
                    } else null
                    val targetUidFallback = paddedQueryUid.ifBlank { normalized }
                    if (isGroup) {
                        val id = if (isEmail || isHandle || isNumericUid) AppStore.hashHandle(normalized) else raw
                        if (id == store.deviceId) return@setPositiveButton
                        val name = e1.text?.toString()?.trim().orEmpty().ifEmpty {
                            raw.removePrefix("@")
                        }
                        store.upsertPeer(
                            Peer(
                                id = id,
                                name = name,
                                lastSeen = System.currentTimeMillis(),
                                publicKeyBase64 = "",
                                email = if (isEmail) raw.lowercase() else "",
                                username = if (isHandle && !isNumericUid) normalized else "",
                                userId = if (isNumericUid) targetUidFallback else "",
                                isGroup = true,
                                isAccepted = true
                            )
                        )
                        refreshPeersList()
                    } else {
                        lifecycleScope.launch {
                            val disc = cachedDisc ?: if (isNumericUid || isHandle) {
                                FirebaseSyncManager.searchUsersInFirestore(
                                    this@MainActivity,
                                    store,
                                    if (isNumericUid) targetUidFallback else normalized
                                ).firstOrNull {
                                    it.username.equals(normalized, true) ||
                                        (paddedQueryUid.isNotEmpty() && AppStore.normalizeUidQuery(it.userId) == paddedQueryUid)
                                }
                            } else null
                            val id = disc?.deviceId ?: if (isEmail || isHandle || isNumericUid) {
                                AppStore.hashHandle(disc?.username ?: normalized)
                            } else raw
                            if (id == store.deviceId) return@launch
                            val name = e1.text?.toString()?.trim().orEmpty().ifEmpty {
                                disc?.displayTitle()?.takeIf { it.isNotBlank() } ?: when {
                                    isEmail -> raw.substringBefore("@").replaceFirstChar { it.uppercaseChar() }
                                    isNumericUid -> "User $targetUidFallback"
                                    else -> raw.removePrefix("@")
                                }
                            }
                            val peer = Peer(
                                id = id,
                                name = name,
                                lastSeen = System.currentTimeMillis(),
                                publicKeyBase64 = disc?.publicKey.orEmpty(),
                                email = if (isEmail) raw.lowercase() else "",
                                username = disc?.username?.ifBlank { normalized } ?: if (isHandle && !isNumericUid) normalized else "",
                                userId = disc?.userId?.ifBlank { if (isNumericUid) targetUidFallback else "" }
                                    ?: if (isNumericUid) targetUidFallback else "",
                                bio = disc?.bio.orEmpty(),
                                isGroup = false,
                                isAccepted = false
                            )
                            val svc = relayService
                            if (svc != null) {
                                val res = svc.sendFriendRequest(peer)
                                if (res.isFailure) {
                                    Toast.makeText(
                                        this@MainActivity,
                                        res.exceptionOrNull()?.message ?: "Request rejected",
                                        Toast.LENGTH_LONG
                                    ).show()
                                } else {
                                    Toast.makeText(this@MainActivity, "Friend request sent to $name", Toast.LENGTH_SHORT).show()
                                }
                            } else {
                                store.upsertOutgoingRequest(
                                    com.airhybrid.app.core.FriendRequestEntry(
                                        id = peer.canonicalConversationKey(),
                                        peerId = peer.id,
                                        userId = peer.userId,
                                        name = name,
                                        username = peer.username,
                                        email = peer.email,
                                        isIncoming = false
                                    )
                                )
                                store.upsertKnownPeerOnly(peer.copy(isAccepted = false))
                                Toast.makeText(this@MainActivity, "Friend request queued for $name", Toast.LENGTH_SHORT).show()
                            }
                            selectTab(HomeTab.REQUESTS)
                        }
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ==================== PERMISSIONS, BATTERY & AUTO-UPDATER ====================

    private fun getAppVersionPair(): Pair<String, Int> = runCatching {
        val pi = packageManager.getPackageInfo(packageName, 0)
        val verCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode.toInt() else @Suppress("DEPRECATION") pi.versionCode
        (pi.versionName ?: "1.0.0") to verCode
    }.getOrDefault("1.0.0" to 0)

    private fun checkForAppUpdateManually() {
        val (currentVersion, currentCode) = getAppVersionPair()
        tvSettingUpdatesSub.text = "Checking for updates…"
        Toast.makeText(this, "Checking for updates…", Toast.LENGTH_SHORT).show()

        lifecycleScope.launch {
            when (val result = AppUpdater.checkForUpdateDetailed(currentVersion, currentCode)) {
                is UpdateCheckResult.UpdateAvailable -> {
                    store.lastUpdateCheckAtMs = System.currentTimeMillis()
                    tvSettingUpdatesSub.text = "Update available: v${result.release.versionName}"
                    showUpdateAvailableDialog(result.release)
                }
                is UpdateCheckResult.UpToDate -> {
                    store.lastUpdateCheckAtMs = System.currentTimeMillis()
                    tvSettingUpdatesSub.text = "Up to date (v${result.currentVersion})"
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("You're up to date")
                        .setMessage("Current version: v${result.currentVersion}\nLatest release: v${result.latestVersion}")
                        .setPositiveButton("OK", null)
                        .show()
                }
                is UpdateCheckResult.Error -> {
                    tvSettingUpdatesSub.text = "Current version: v$currentVersion"
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Update check failed")
                        .setMessage(result.message)
                        .setPositiveButton("OK", null)
                        .show()
                }
            }
        }
    }

    private fun checkForAppUpdateSilently() {
        if (updateCheckInFlight) return
        val now = System.currentTimeMillis()
        // 5-minute snooze if user tapped "Later"
        if (lastUpdateLaterAtMs > 0L && now - lastUpdateLaterAtMs < 5 * 60 * 1000L) {
            return
        }
        // 6-hour client-side cache/cooldown after a successful check
        if (store.lastUpdateCheckAtMs > 0L && now - store.lastUpdateCheckAtMs < AppUpdater.AUTO_CHECK_INTERVAL_MS) {
            return
        }
        val (currentVersion, currentCode) = getAppVersionPair()

        updateCheckInFlight = true
        lifecycleScope.launch {
            try {
                val res = AppUpdater.checkForUpdateDetailed(currentVersion, currentCode)
                if (res is UpdateCheckResult.UpdateAvailable || res is UpdateCheckResult.UpToDate) {
                    store.lastUpdateCheckAtMs = System.currentTimeMillis()
                }
                if (res is UpdateCheckResult.UpdateAvailable && !isFinishing && !isDestroyed) {
                    showUpdateAvailableDialog(res.release)
                }
            } finally {
                updateCheckInFlight = false
            }
        }
    }

    private fun showUpdateAvailableDialog(release: ReleaseInfo) {
        val sizeText = if (release.apkSizeBytes > 0) {
            String.format(Locale.US, " (%.2f MB)", release.apkSizeBytes / (1024f * 1024f))
        } else ""
        AlertDialog.Builder(this)
            .setTitle("Update available: v${release.versionName}$sizeText")
            .setMessage(release.releaseNotes.ifBlank { "Bug fixes and performance improvements." })
            .setPositiveButton("Update now") { _, _ ->
                lastUpdateLaterAtMs = 0L
                startApkUpdateDownload(release)
            }
            .setNegativeButton("Later") { _, _ ->
                lastUpdateLaterAtMs = System.currentTimeMillis()
            }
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
                AppUpdater.openInstallPermissionSettings(this@MainActivity)
            } else {
                AppUpdater.launchApkInstaller(this@MainActivity, apkFile)
            }
        }
    }

    @SuppressLint("BatteryLife")
    private fun checkBatteryOptimization(forceSettings: Boolean = false) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                runCatching {
                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    })
                }.onFailure {
                    if (forceSettings) {
                        runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                    }
                }
            } else if (forceSettings) {
                Toast.makeText(this, "Battery optimization is already disabled", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun requestOfflineMeshPermissions() {
        val perms = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            offlineEnablePendingSettings = true
            permissionsLauncher.launch(missing.toTypedArray())
        }
    }

    // ==================== MODERATION & ENFORCEMENT ====================

    private fun updateSuspensionLockUi(enf: AccountEnforcement?) {
        val active = store.isSignedIn && !store.isOwner && enf != null && enf.isActiveRestriction()
        layoutSuspendedLock.visibility = if (active) View.VISIBLE else View.GONE
        if (!active || enf == null) return

        val isPerm = enf.action == EnforcementAction.BAN
        tvSuspendedTitle.text = if (isPerm) "Account Banned" else "Account Suspended"
        tvSuspendedMessage.text = if (isPerm) {
            "Your account has been banned by AM Air Admin"
        } else {
            "Your account has been suspended by AM Air Admin"
        }
        val expLine = if (isPerm || enf.expiresAtMs <= 0L) {
            "Duration: Permanent"
        } else {
            "Expires: ${SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault()).format(Date(enf.expiresAtMs))}"
        }
        tvSuspendedDetails.text = "User ID: ${store.userId} (@${store.username})\n" +
            "Reason: ${enf.reason.ifBlank { "Community policy violation" }}\n" +
            expLine
    }

    private fun showReportDirectUserDialog(peer: Peer, source: String) {
        val svc = relayService ?: return
        val reasons = arrayOf("Spam", "Harassment", "Abuse", "Inappropriate Content", "Fake Account")
        var selected = 0
        val cbEvidence = android.widget.CheckBox(this).apply {
            text = "Attach last 5 messages as evidence for Staff review"
            isChecked = true
            setTextColor(android.graphics.Color.WHITE)
            setPadding(44, 20, 44, 8)
        }
        AlertDialog.Builder(this)
            .setTitle("Report ${peer.displayTitle()}")
            .setSingleChoiceItems(reasons, 0) { _, which -> selected = which }
            .setView(cbEvidence)
            .setPositiveButton("Submit Report") { _, _ ->
                val convKey = peer.canonicalConversationKey()
                val evidence = if (cbEvidence.isChecked) {
                    store.getMessages(convKey)
                        .filterNot { it.deleted }
                        .takeLast(5)
                        .map { m ->
                            val who = if (m.isOutgoing) "Reporter" else "Reported"
                            val body = when (m.type) {
                                PacketType.IMAGE -> "[Photo]"
                                PacketType.VOICE -> "[Voice note]"
                                PacketType.FILE -> "[File: ${m.attachmentName}]"
                                else -> m.text.take(150)
                            }
                            "$who: $body"
                        }
                } else emptyList()

                val report = ModerationReport(
                    reporterUsername = store.username,
                    reporterUserId = store.userId,
                    reporterDeviceId = store.deviceId,
                    reportedUsername = peer.username,
                    reportedUserId = peer.userId,
                    reportedDeviceId = peer.id,
                    source = source,
                    reason = reasons[selected],
                    evidenceLines = evidence
                )
                svc.submitModerationReport(report)
                Toast.makeText(this, "Report sent to AM Air Trust & Safety.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    companion object {
        const val EXTRA_OPEN_PEER_ID = "open_peer_id"
        const val EXTRA_OPEN_TAB = "open_tab"
        private const val MAX_ATTACHMENT_BYTES = 8 * 1024 * 1024
    }
}
