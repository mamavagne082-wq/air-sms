package com.airhybrid.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.os.IBinder
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.airhybrid.app.core.AppStore
import com.airhybrid.app.core.CommunityHubItem
import com.airhybrid.app.core.CommunityHubRepository
import com.airhybrid.app.core.FirebaseSyncManager
import com.airhybrid.app.core.FriendRequestEntry
import com.airhybrid.app.core.ImageCacheHelper
import com.airhybrid.app.core.ModerationReport
import com.airhybrid.app.core.Peer
import com.airhybrid.app.core.RouteMode
import com.airhybrid.app.core.StaffRole
import com.airhybrid.app.core.UserSocialProfile
import com.airhybrid.app.core.VerifiedPlan
import com.airhybrid.app.service.RelayService
import com.airhybrid.app.ui.ThemeManager
import com.airhybrid.app.ui.VerifiedBadgeHelper
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Authentic Discord-style + Messenger/WhatsApp/Telegram User Profile Card.
 * Real-time Firestore social stats, Mutual Friends/Servers, Main (Bio, Member Since,
 * Friends Since, Personal Note) & Activity (Voice & Shared Hubs) tabs.
 * Strictly enforces @username / ID privacy (NEVER exposes Gmail or phone numbers).
 */
class UserProfileActivity : AppCompatActivity() {

    private lateinit var store: AppStore
    private var relayService: RelayService? = null
    private var bound = false
    private var liveRegs: List<ListenerRegistration> = emptyList()

    private var targetUsername: String = ""
    private var targetUserId: String = ""
    private var targetDeviceId: String = ""
    private var targetName: String = ""
    private var targetBio: String = ""
    private var targetAvatarPath: String = ""
    private var targetPublicKey: String = ""
    private var loadedProfile: UserSocialProfile? = null

    private var liveFriendsCount: Int? = null
    private var liveFollowersCount: Int? = null
    private var liveFollowingCount: Int? = null
    private var liveFriendKeys: List<String> = emptyList()
    private var liveCreatedAtMs: Long = 0L
    private var liveLastSeenMs: Long = 0L
    private var currentPersonalNote: String = ""

    private lateinit var viewProfileBanner: View
    private lateinit var btnFriendIcon: ImageButton
    private lateinit var tvLargeAvatar: TextView
    private lateinit var ivLargeAvatar: ImageView
    private lateinit var viewActiveDot: View
    private lateinit var tvDisplayName: TextView
    private lateinit var tvHandleMeta: TextView
    private lateinit var tvActiveStatus: TextView
    private lateinit var tvBio: TextView
    private lateinit var tvMemberSince: TextView
    private lateinit var layoutFriendsSinceBlock: View
    private lateinit var tvFriendsSince: TextView
    private lateinit var tvPersonalNoteValue: TextView
    private lateinit var tvStatFriends: TextView
    private lateinit var tvStatFollowers: TextView
    private lateinit var tvStatFollowing: TextView
    private lateinit var tvMutualFriends: TextView
    private lateinit var btnPrimary: TextView
    private lateinit var btnSecondary: TextView
    private lateinit var btnMessage: TextView
    private lateinit var btnCall: TextView
    private lateinit var btnBlockToggle: TextView
    private lateinit var layoutDirectActions: View
    private lateinit var layoutSocialActions: View
    private lateinit var tvTabMain: TextView
    private lateinit var tvTabActivity: TextView
    private lateinit var indTabMain: View
    private lateinit var indTabActivity: View
    private lateinit var layoutTabMain: View
    private lateinit var layoutTabActivity: View
    private lateinit var tvVoiceActivity: TextView
    private lateinit var tvMutualServersHeader: TextView
    private lateinit var containerMutualServers: LinearLayout

    private val dateFmt = SimpleDateFormat("MMM d, yyyy", Locale.getDefault())

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? RelayService.LocalBinder ?: return
            relayService = binder.getService()
            bound = true
            renderState()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            relayService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        store = AppStore.getInstance(this)
        ThemeManager.applyTheme(this, store.currentTheme)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_user_profile)

        targetUsername = intent.getStringExtra(EXTRA_USERNAME).orEmpty().trim().lowercase().removePrefix("@")
        targetUserId = intent.getStringExtra(EXTRA_USER_ID).orEmpty().trim()
        targetDeviceId = intent.getStringExtra(EXTRA_DEVICE_ID).orEmpty().trim()
        targetName = intent.getStringExtra(EXTRA_DISPLAY_NAME).orEmpty().trim()
        targetBio = intent.getStringExtra(EXTRA_BIO).orEmpty().trim()
        targetAvatarPath = intent.getStringExtra(EXTRA_AVATAR_PATH).orEmpty().trim()
        targetPublicKey = intent.getStringExtra(EXTRA_PUBLIC_KEY).orEmpty().trim()

        bindViews()
        setupListeners()
        hydrateLocalDefaults()
        renderState()
        bindService(Intent(this, RelayService::class.java), conn, Context.BIND_AUTO_CREATE)
        CommunityHubRepository.startHubListSync(this, store)
        loadRemoteProfileAndLiveListeners()
        observeStoreChanges()
    }

    private fun bindViews() {
        viewProfileBanner = findViewById(R.id.viewProfileBanner)
        btnFriendIcon = findViewById(R.id.btnUserProfileFriendIcon)
        tvLargeAvatar = findViewById(R.id.tvProfileLargeAvatar)
        ivLargeAvatar = findViewById(R.id.ivProfileLargeAvatar)
        viewActiveDot = findViewById(R.id.viewProfileLargeActiveDot)
        tvDisplayName = findViewById(R.id.tvProfileDisplayName)
        tvHandleMeta = findViewById(R.id.tvProfileHandleMeta)
        tvActiveStatus = findViewById(R.id.tvProfileActiveStatus)
        tvBio = findViewById(R.id.tvProfileBioText)
        tvMemberSince = findViewById(R.id.tvProfileMemberSince)
        layoutFriendsSinceBlock = findViewById(R.id.layoutFriendsSinceBlock)
        tvFriendsSince = findViewById(R.id.tvProfileFriendsSince)
        tvPersonalNoteValue = findViewById(R.id.tvProfilePersonalNoteValue)
        tvStatFriends = findViewById(R.id.tvStatFriendsCount)
        tvStatFollowers = findViewById(R.id.tvStatFollowersCount)
        tvStatFollowing = findViewById(R.id.tvStatFollowingCount)
        tvMutualFriends = findViewById(R.id.tvProfileMutualFriends)
        btnPrimary = findViewById(R.id.btnProfilePrimaryAction)
        btnSecondary = findViewById(R.id.btnProfileSecondaryAction)
        btnMessage = findViewById(R.id.btnProfileMessageAction)
        btnCall = findViewById(R.id.btnProfileCallAction)
        btnBlockToggle = findViewById(R.id.btnProfileBlockToggle)
        layoutDirectActions = findViewById(R.id.layoutProfileDirectActions)
        layoutSocialActions = findViewById(R.id.layoutProfileSocialActions)
        tvTabMain = findViewById(R.id.tvTabProfileMain)
        tvTabActivity = findViewById(R.id.tvTabProfileActivity)
        indTabMain = findViewById(R.id.indTabProfileMain)
        indTabActivity = findViewById(R.id.indTabProfileActivity)
        layoutTabMain = findViewById(R.id.layoutProfileTabMain)
        layoutTabActivity = findViewById(R.id.layoutProfileTabActivity)
        tvVoiceActivity = findViewById(R.id.tvProfileVoiceActivity)
        tvMutualServersHeader = findViewById(R.id.tvProfileMutualServersHeader)
        containerMutualServers = findViewById(R.id.containerProfileMutualServers)
    }

    private fun setupListeners() {
        findViewById<View>(R.id.btnUserProfileBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnUserProfileMore).setOnClickListener { showMoreMenu() }
        btnFriendIcon.setOnClickListener { btnPrimary.performClick() }
        btnBlockToggle.setOnClickListener { toggleBlock() }
        findViewById<View>(R.id.cardProfilePersonalNote).setOnClickListener { showEditPersonalNoteDialog() }
        findViewById<View>(R.id.tabProfileMainBtn).setOnClickListener { selectProfileTab(isMain = true) }
        findViewById<View>(R.id.tabProfileActivityBtn).setOnClickListener { selectProfileTab(isMain = false) }
        tvMutualFriends.setOnClickListener { selectProfileTab(isMain = false) }
    }

    private fun selectProfileTab(isMain: Boolean) {
        layoutTabMain.visibility = if (isMain) View.VISIBLE else View.GONE
        layoutTabActivity.visibility = if (isMain) View.GONE else View.VISIBLE
        indTabMain.visibility = if (isMain) View.VISIBLE else View.INVISIBLE
        indTabActivity.visibility = if (isMain) View.INVISIBLE else View.VISIBLE
        tvTabMain.setTextColor(Color.parseColor(if (isMain) "#FFFFFF" else "#949BA4"))
        tvTabActivity.setTextColor(Color.parseColor(if (isMain) "#949BA4" else "#FFFFFF"))
    }

    override fun onDestroy() {
        liveRegs.forEach { runCatching { it.remove() } }
        liveRegs = emptyList()
        if (bound) {
            runCatching { unbindService(conn) }
            bound = false
        }
        super.onDestroy()
    }

    private fun canonicalKey(): String =
        store.resolveConversationKey(targetUsername.ifBlank { targetUserId.ifBlank { targetDeviceId } })

    private fun hydrateLocalDefaults() {
        val k = canonicalKey()
        val existingPeer = store.getPeerByAnyId(k)
            ?: targetDeviceId.takeIf { it.isNotBlank() }?.let { store.getPeerByAnyId(it) }
        val disc = store.getDiscoverUsers().firstOrNull {
            (targetUsername.isNotBlank() && it.username.equals(targetUsername, true)) ||
                (targetUserId.isNotBlank() && it.userId == targetUserId) ||
                (targetDeviceId.isNotBlank() && it.deviceId == targetDeviceId)
        }
        if (targetUsername.isBlank()) {
            targetUsername = existingPeer?.username?.ifBlank { disc?.username.orEmpty() }
                ?: disc?.username.orEmpty()
        }
        if (targetUserId.isBlank()) {
            targetUserId = existingPeer?.userId?.ifBlank { disc?.userId.orEmpty() }
                ?: disc?.userId.orEmpty()
        }
        if (targetDeviceId.isBlank()) {
            targetDeviceId = existingPeer?.id?.ifBlank { disc?.deviceId.orEmpty() }
                ?: disc?.deviceId.orEmpty().ifBlank { canonicalKey() }
        }
        if (targetName.isBlank() || targetName.startsWith("@")) {
            targetName = com.airhybrid.app.core.DisplayNameUtils.resolveDisplayTitle(
                existingPeer?.nickname.orEmpty(),
                existingPeer?.name.orEmpty().ifBlank { disc?.name.orEmpty() },
                targetUsername,
                targetDeviceId
            )
        }
        if (targetBio.isBlank()) {
            targetBio = existingPeer?.bio?.ifBlank { disc?.bio.orEmpty() } ?: disc?.bio.orEmpty()
        }
        if (targetAvatarPath.isBlank()) {
            targetAvatarPath = existingPeer?.avatarPath.orEmpty()
        }
        if (targetPublicKey.isBlank()) {
            targetPublicKey = existingPeer?.publicKeyBase64?.ifBlank { disc?.publicKey.orEmpty() }
                ?: disc?.publicKey.orEmpty()
        }
        if (disc != null && disc.createdAt > 0L) {
            liveCreatedAtMs = disc.createdAt
        }
        currentPersonalNote = store.getUserNote(canonicalKey())
    }

    private fun loadRemoteProfileAndLiveListeners() {
        val ck = targetUsername.ifBlank { canonicalKey() }
        lifecycleScope.launch {
            currentPersonalNote = FirebaseSyncManager.loadPrivateUserNote(this@UserProfileActivity, store, ck)
            val snap = FirebaseSyncManager.fetchUserSocialProfile(
                context = this@UserProfileActivity,
                store = store,
                targetUsernameRaw = ck,
                targetUserId = targetUserId,
                targetDeviceId = targetDeviceId
            )
            if (snap != null) {
                loadedProfile = snap
                if (snap.username.isNotBlank()) targetUsername = snap.username
                if (snap.userId.isNotBlank()) targetUserId = snap.userId
                if (snap.deviceId.isNotBlank()) targetDeviceId = snap.deviceId
                if (snap.name.isNotBlank()) {
                    targetName = com.airhybrid.app.core.DisplayNameUtils.pickBetterDisplayName(
                        targetName,
                        snap.name,
                        targetUsername
                    )
                }
                if (snap.bio.isNotBlank()) targetBio = snap.bio
                if (snap.publicKey.isNotBlank()) targetPublicKey = snap.publicKey
                if (snap.createdAt > 0L) liveCreatedAtMs = snap.createdAt
                if (snap.lastSeen > 0L) liveLastSeenMs = snap.lastSeen
                if (snap.friendKeys.isNotEmpty()) liveFriendKeys = snap.friendKeys
                liveFriendsCount = snap.friendsCount
                liveFollowersCount = snap.followersCount
                liveFollowingCount = snap.followingCount
                attachLiveListeners(snap.username.ifBlank { ck })
            } else {
                attachLiveListeners(ck)
            }
            renderState()
        }
    }

    private fun attachLiveListeners(key: String) {
        liveRegs.forEach { runCatching { it.remove() } }
        liveRegs = FirebaseSyncManager.listenUserSocialCountsLive(
            context = this,
            targetKeyRaw = key,
            onUserIdChanged = { liveUid ->
                if (AppStore.isValidSequentialUid(liveUid) && liveUid != targetUserId) {
                    targetUserId = liveUid
                    runOnUiThread { renderState() }
                }
            }
        ) { fr, flw, flwing, fKeys, bio, createdAt, lastSeen ->
            var changed = false
            if (fr != null && fr != liveFriendsCount) {
                liveFriendsCount = fr
                changed = true
            }
            if (flw != null && flw != liveFollowersCount) {
                liveFollowersCount = flw
                changed = true
            }
            if (flwing != null && flwing != liveFollowingCount) {
                liveFollowingCount = flwing
                changed = true
            }
            if (fKeys != null) {
                liveFriendKeys = fKeys
                changed = true
            }
            if (!bio.isNullOrBlank() && bio != targetBio) {
                targetBio = bio
                changed = true
            }
            if (createdAt != null && createdAt > 0L && createdAt != liveCreatedAtMs) {
                liveCreatedAtMs = createdAt
                changed = true
            }
            if (lastSeen != null && lastSeen > liveLastSeenMs) {
                liveLastSeenMs = lastSeen
                changed = true
            }
            if (changed) runOnUiThread { renderState() }
        }
    }

    private fun observeStoreChanges() {
        lifecycleScope.launch { store.peersFlow.collect { renderState() } }
        lifecycleScope.launch { store.incomingRequestsFlow.collect { renderState() } }
        lifecycleScope.launch { store.outgoingRequestsFlow.collect { renderState() } }
        lifecycleScope.launch { store.followersFlow.collect { renderState() } }
        lifecycleScope.launch { store.followingKeysFlow.collect { renderState() } }
        lifecycleScope.launch { CommunityHubRepository.communitiesFlow.collect { renderState() } }
        lifecycleScope.launch { CommunityHubRepository.voiceParticipantsByChannelFlow.collect { renderState() } }
    }

    private fun buildPeerModel(accepted: Boolean): Peer = Peer(
        id = targetDeviceId.ifBlank { canonicalKey() },
        name = targetName.ifBlank { "@${targetUsername.ifBlank { canonicalKey() }}" },
        username = targetUsername.ifBlank { canonicalKey() },
        userId = targetUserId,
        avatarPath = targetAvatarPath,
        publicKeyBase64 = targetPublicKey,
        bio = targetBio,
        lastSeen = maxOf(loadedProfile?.lastSeen ?: 0L, liveLastSeenMs, System.currentTimeMillis()),
        route = RouteMode.ONLINE,
        isAccepted = accepted
    )

    private fun renderState() {
        val convKey = canonicalKey()
        val peerObj = store.getPeerByAnyId(convKey)
            ?: targetDeviceId.takeIf { it.isNotBlank() }?.let { store.getPeerByAnyId(it) }
        val isFriend = peerObj?.isAccepted == true
        val isBlocked = store.isBlocked(convKey)
        val hasIncomingReq = store.getIncomingRequests().any { it.id == convKey }
        val hasOutgoingReq = store.getOutgoingRequests().any { it.id == convKey }
        val isFollowerOfMe = store.getFollowers().any { it.id == convKey }
        val isFollowingThem = store.isFollowingKey(targetUsername.ifBlank { convKey })
        val isSelf = targetUsername.equals(store.username, true) || targetDeviceId == store.deviceId

        val handle = targetUsername.ifBlank { convKey }
        val displayTitle = com.airhybrid.app.core.DisplayNameUtils.resolveDisplayTitle(
            peerObj?.nickname.orEmpty(),
            com.airhybrid.app.core.DisplayNameUtils.pickBetterDisplayName(peerObj?.name.orEmpty(), targetName, handle),
            handle,
            targetDeviceId
        )
        findViewById<TextView>(R.id.tvUserProfileTopHandle).text = if (handle.isNotBlank()) "@$handle" else displayTitle

        val role = store.badgeRoleFor(targetUserId, handle, targetDeviceId)
        VerifiedBadgeHelper.bindNameWithBadge(tvDisplayName, displayTitle, role)

        // Dynamic subtle Discord banner hue by role / handle
        val bannerHex = when (role) {
            StaffRole.OWNER -> "#3B2F18"
            StaffRole.ADMIN -> "#1D2C4D"
            StaffRole.MODERATOR -> "#18363B"
            StaffRole.USER -> "#232738"
        }
        viewProfileBanner.setBackgroundColor(Color.parseColor(bannerHex))

        tvLargeAvatar.text = com.airhybrid.app.core.DisplayNameUtils.avatarInitial(displayTitle, handle)
        val effectiveAvatar = if (isSelf) store.profileAvatarPath else (peerObj?.avatarPath?.ifBlank { targetAvatarPath } ?: targetAvatarPath)
        ImageCacheHelper.loadFileAsync(
            imageView = ivLargeAvatar,
            fallbackView = tvLargeAvatar,
            filePath = effectiveAvatar,
            reqW = 240,
            reqH = 240
        )

        val metaParts = buildList {
            if (handle.isNotBlank()) add("@$handle")
            if (targetUserId.isNotBlank()) add("ID: $targetUserId")
        }
        tvHandleMeta.text = metaParts.joinToString(" • ")
        tvHandleMeta.setOnClickListener {
            val idVal = targetUserId.ifBlank { handle }
            if (idVal.isNotBlank()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("User ID", idVal))
                Toast.makeText(this, "Copied ID: $idVal", Toast.LENGTH_SHORT).show()
            }
        }
        tvHandleMeta.setOnLongClickListener {
            if (handle.isNotBlank()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Username", "@$handle"))
                Toast.makeText(this, "Copied @$handle", Toast.LENGTH_SHORT).show()
                true
            } else false
        }

        tvBio.text = targetBio.ifBlank { "No bio added yet." }
        tvBio.setTextColor(Color.parseColor(if (targetBio.isBlank()) "#949BA4" else "#FFFFFF"))

        // Presence dot: Green = Online, Grey = Offline
        val pMap = relayService?.peerPresenceFlow?.value.orEmpty()
        val pres = pMap[convKey] ?: pMap[handle] ?: pMap[targetDeviceId.lowercase()]
        val lastSeenTs = maxOf(pres?.lastSeenMs ?: 0L, liveLastSeenMs, loadedProfile?.lastSeen ?: 0L)
        val isOnline = isSelf || pres?.online == true ||
            (lastSeenTs > 0L && System.currentTimeMillis() - lastSeenTs < 120_000L)
        viewActiveDot.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (isOnline) "#23A55A" else "#80848E")
        )
        if (isOnline) {
            tvActiveStatus.visibility = View.VISIBLE
            tvActiveStatus.text = "● Active now"
            tvActiveStatus.setTextColor(Color.parseColor("#23A55A"))
        } else if (lastSeenTs > 0L) {
            tvActiveStatus.visibility = View.VISIBLE
            val ago = ((System.currentTimeMillis() - lastSeenTs) / 1000L).coerceAtLeast(0L)
            tvActiveStatus.text = when {
                ago < 3600 -> "• Last seen ${ago / 60}m ago"
                ago < 86400 -> "• Last seen ${ago / 3600}h ago"
                else -> "• Last seen ${SimpleDateFormat("dd MMM", Locale.getDefault()).format(Date(lastSeenTs))}"
            }
            tvActiveStatus.setTextColor(Color.parseColor("#949BA4"))
        } else {
            tvActiveStatus.visibility = View.GONE
        }

        // Accurate real-time counts
        val selfFriendsCount = store.getMyFriendKeys().size
        val prof = loadedProfile
        val dispFriends = when {
            isSelf -> maxOf(liveFriendsCount ?: 0, prof?.friendsCount ?: 0, selfFriendsCount)
            else -> maxOf(liveFriendsCount ?: 0, prof?.friendsCount ?: 0, if (isFriend) 1 else 0)
        }
        val dispFollowers = when {
            isSelf -> maxOf(liveFollowersCount ?: 0, prof?.followersCount ?: 0, store.getFollowers().size)
            else -> maxOf(liveFollowersCount ?: 0, prof?.followersCount ?: 0, if (isFollowerOfMe) 1 else 0)
        }
        val dispFollowing = when {
            isSelf -> maxOf(liveFollowingCount ?: 0, prof?.followingCount ?: 0, store.getFollowingKeys().size)
            else -> maxOf(liveFollowingCount ?: 0, prof?.followingCount ?: 0, if (isFollowingThem) 1 else 0)
        }
        tvStatFriends.text = dispFriends.toString()
        tvStatFollowers.text = dispFollowers.toString()
        tvStatFollowing.text = dispFollowing.toString()

        // Mutual Friends & Mutual Servers
        val myFriends = store.getMyFriendKeys()
        val mutualFriendCnt = if (isSelf) 0 else {
            if (liveFriendKeys.isNotEmpty()) liveFriendKeys.count { it in myFriends && it != convKey }
            else prof?.mutualFriendsCount ?: 0
        }
        val sharedHubs = computeSharedHubs(handle, isSelf)
        val mutualParts = buildList {
            if (!isSelf && mutualFriendCnt > 0) {
                add("🤝 $mutualFriendCnt Mutual Friend${if (mutualFriendCnt == 1) "" else "s"}")
            }
            if (sharedHubs.isNotEmpty()) {
                add("🏰 ${sharedHubs.size} Mutual Server${if (sharedHubs.size == 1) "" else "s"}")
            }
        }
        if (mutualParts.isNotEmpty()) {
            tvMutualFriends.visibility = View.VISIBLE
            tvMutualFriends.text = mutualParts.joinToString("  •  ")
        } else {
            tvMutualFriends.visibility = View.GONE
        }

        // Member Since & Friends Since
        val memberTs = when {
            isSelf -> store.accountCreatedAtMs
            liveCreatedAtMs > 0L -> liveCreatedAtMs
            (prof?.createdAt ?: 0L) > 0L -> prof!!.createdAt
            else -> 0L
        }
        tvMemberSince.text = if (memberTs > 0L) {
            "🌐  ${dateFmt.format(Date(memberTs))}"
        } else {
            "🌐  AM Air sms Member"
        }

        val friendsTs = (prof?.friendsSinceMs ?: 0L).takeIf { it > 0L } ?: (peerObj?.lastSeen ?: 0L)
        if (!isSelf && isFriend && friendsTs > 0L) {
            layoutFriendsSinceBlock.visibility = View.VISIBLE
            tvFriendsSince.text = "🤝  ${dateFmt.format(Date(friendsTs))}"
        } else {
            layoutFriendsSinceBlock.visibility = View.GONE
        }

        // Private Note
        if (currentPersonalNote.isNotBlank()) {
            tvPersonalNoteValue.text = currentPersonalNote
            tvPersonalNoteValue.setTextColor(Color.WHITE)
        } else {
            tvPersonalNoteValue.text = "Tap to add a private note…"
            tvPersonalNoteValue.setTextColor(Color.parseColor("#949BA4"))
        }

        // Activity Tab (Voice Status + Shared Hubs)
        val voiceMap = CommunityHubRepository.voiceParticipantsByChannelFlow.value
        val activeVoiceEntry = voiceMap.entries.firstOrNull { (_, list) ->
            list.any { it.username.equals(handle, true) }
        }
        tvVoiceActivity.text = if (activeVoiceEntry != null) {
            "🔊 Currently in Voice Channel: ${activeVoiceEntry.key}"
        } else if (isOnline) {
            "🟢 Online on AM Air sms"
        } else {
            "No active voice session right now."
        }
        renderMutualServersList(sharedHubs)

        btnBlockToggle.text = if (isBlocked) "Unblock User" else "Block User"
        btnBlockToggle.visibility = if (isSelf) View.GONE else View.VISIBLE

        if (isSelf) {
            btnFriendIcon.visibility = View.GONE
            layoutDirectActions.visibility = View.GONE
            layoutSocialActions.visibility = View.GONE
            return
        }

        btnFriendIcon.visibility = View.VISIBLE
        layoutDirectActions.visibility = View.VISIBLE
        layoutSocialActions.visibility = View.VISIBLE

        when {
            isFriend -> {
                btnPrimary.text = "Friends ✓"
                btnPrimary.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#143A26"))
                btnPrimary.setTextColor(Color.parseColor("#23A55A"))
                btnPrimary.setOnClickListener { confirmUnfriend(peerObj ?: buildPeerModel(true)) }

                btnSecondary.text = if (isFollowingThem) "Following" else "Follow"
                btnSecondary.setOnClickListener { toggleFollow() }
            }
            hasIncomingReq -> {
                btnPrimary.text = "Confirm"
                btnPrimary.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#23A55A"))
                btnPrimary.setTextColor(Color.parseColor("#0B141A"))
                btnPrimary.setOnClickListener { confirmIncomingFriend() }

                btnSecondary.text = "Delete"
                btnSecondary.setOnClickListener { deleteIncomingFriend() }
            }
            isFollowerOfMe && !isFollowingThem -> {
                btnPrimary.text = "Follow Back"
                btnPrimary.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#5865F2"))
                btnPrimary.setTextColor(Color.WHITE)
                btnPrimary.setOnClickListener { toggleFollow() }

                btnSecondary.text = if (hasOutgoingReq) "Requested" else "Add Friend"
                btnSecondary.setOnClickListener { toggleFriendRequest() }
            }
            else -> {
                btnPrimary.text = if (hasOutgoingReq) "Requested" else "Add Friend"
                btnPrimary.backgroundTintList = ColorStateList.valueOf(
                    Color.parseColor(if (hasOutgoingReq) "#2B2D31" else "#5865F2")
                )
                btnPrimary.setTextColor(Color.WHITE)
                btnPrimary.setOnClickListener { toggleFriendRequest() }

                btnSecondary.text = if (isFollowingThem) "Following" else "Follow"
                btnSecondary.setOnClickListener { toggleFollow() }
            }
        }

        btnCall.setOnClickListener {
            showCallPicker(peerObj ?: buildPeerModel(isFriend))
        }

        btnMessage.setOnClickListener {
            val openTarget = peerObj ?: buildPeerModel(accepted = false)
            if (!isFriend) {
                store.upsertKnownPeerOnly(openTarget)
            }
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    putExtra(MainActivity.EXTRA_OPEN_PEER_ID, openTarget.canonicalConversationKey())
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
            )
            finish()
        }
    }

    private fun computeSharedHubs(handle: String, isSelf: Boolean): List<CommunityHubItem> {
        val myU = CommunityHubItem.cleanHandle(store.username)
        val targetU = CommunityHubItem.cleanHandle(handle)
        val all = CommunityHubRepository.communitiesFlow.value
        return if (isSelf) {
            all.filter { it.isMember(myU) || !it.isPrivate }
        } else {
            all.filter { hub ->
                (hub.isMember(myU) || !hub.isPrivate) && (hub.isMember(targetU) || !hub.isPrivate)
            }
        }
    }

    private fun renderMutualServersList(hubs: List<CommunityHubItem>) {
        tvMutualServersHeader.text = "Shared Servers & Communities (${hubs.size})"
        containerMutualServers.removeAllViews()
        val density = resources.displayMetrics.density
        if (hubs.isEmpty()) {
            containerMutualServers.addView(TextView(this).apply {
                text = "No shared communities yet."
                setTextColor(Color.parseColor("#949BA4"))
                textSize = 13f
            })
            return
        }
        hubs.forEach { h ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (8 * density).toInt(), 0, (8 * density).toInt())
                setOnClickListener {
                    CommunityActivity.start(this@UserProfileActivity, h.id)
                }
            }
            row.addView(TextView(this).apply {
                text = h.iconEmoji.ifBlank { "💬" }
                textSize = 18f
                gravity = Gravity.CENTER
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(Color.parseColor("#2B2D31"))
                    cornerRadius = 12f * density
                }
                layoutParams = LinearLayout.LayoutParams((38 * density).toInt(), (38 * density).toInt())
            })
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginStart = (10 * density).toInt() }
            }
            col.addView(TextView(this).apply {
                text = h.name
                setTextColor(Color.WHITE)
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
            })
            col.addView(TextView(this).apply {
                text = "${h.type.badgeLabel} • ${h.subscriberCount} members"
                setTextColor(Color.parseColor("#949BA4"))
                textSize = 11.5f
            })
            row.addView(col)
            containerMutualServers.addView(row)
        }
    }

    private fun showEditPersonalNoteDialog() {
        val inp = EditText(this).apply {
            setText(currentPersonalNote)
            hint = "Write a personal note (only visible to you)"
            setPadding(44, 24, 44, 16)
        }
        AlertDialog.Builder(this)
            .setTitle("Note (only visible to you)")
            .setView(inp)
            .setPositiveButton(R.string.save) { _, _ ->
                val clean = inp.text?.toString()?.trim().orEmpty()
                currentPersonalNote = clean
                FirebaseSyncManager.savePrivateUserNote(this, store, canonicalKey(), clean)
                renderState()
                Toast.makeText(this, "Note saved privately", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun toggleFriendRequest() {
        val svc = relayService ?: return
        val convKey = canonicalKey()
        val existingOut = store.getOutgoingRequests().firstOrNull { it.id == convKey }
        if (existingOut != null) {
            lifecycleScope.launch {
                svc.cancelOutgoingRequest(existingOut)
                Toast.makeText(this@UserProfileActivity, "Friend request cancelled", Toast.LENGTH_SHORT).show()
                renderState()
            }
            return
        }
        val peer = buildPeerModel(accepted = false)
        lifecycleScope.launch {
            val res = svc.sendFriendRequest(peer)
            if (res.isFailure) {
                Toast.makeText(
                    this@UserProfileActivity,
                    res.exceptionOrNull()?.message ?: "Friend request rejected by Firestore",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                Toast.makeText(this@UserProfileActivity, "Friend request sent!", Toast.LENGTH_SHORT).show()
            }
            renderState()
        }
    }

    private fun toggleFollow() {
        val svc = relayService ?: return
        val convKey = canonicalKey()
        val key = targetUsername.ifBlank { convKey }
        if (store.isFollowingKey(key)) {
            lifecycleScope.launch {
                svc.unfollowUser(key)
                Toast.makeText(this@UserProfileActivity, "Unfollowed @$key", Toast.LENGTH_SHORT).show()
                renderState()
                loadRemoteProfileAndLiveListeners()
            }
            return
        }
        val peer = buildPeerModel(accepted = store.getPeerByAnyId(convKey)?.isAccepted == true)
        lifecycleScope.launch {
            val res = svc.followUser(peer)
            if (res.isFailure) {
                Toast.makeText(
                    this@UserProfileActivity,
                    res.exceptionOrNull()?.message ?: "Could not follow",
                    Toast.LENGTH_SHORT
                ).show()
            } else if (res.getOrNull() != null) {
                Toast.makeText(this@UserProfileActivity, "Mutual follow! You are now Friends", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@UserProfileActivity, "Following @$key", Toast.LENGTH_SHORT).show()
            }
            renderState()
            loadRemoteProfileAndLiveListeners()
        }
    }

    private fun confirmIncomingFriend() {
        val svc = relayService ?: return
        val convKey = canonicalKey()
        val inc = store.getIncomingRequests().firstOrNull { it.id == convKey }
            ?: FriendRequestEntry(
                id = convKey,
                peerId = targetDeviceId.ifBlank { convKey },
                userId = targetUserId,
                name = targetName,
                username = targetUsername.ifBlank { convKey },
                avatarPath = targetAvatarPath
            )
        lifecycleScope.launch {
            val res = svc.acceptFriendRequestResult(inc)
            res.onSuccess {
                Toast.makeText(this@UserProfileActivity, "Friend confirmed!", Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                Toast.makeText(
                    this@UserProfileActivity,
                    err.message ?: "Could not confirm friend",
                    Toast.LENGTH_LONG
                ).show()
            }
            renderState()
            loadRemoteProfileAndLiveListeners()
        }
    }

    private fun deleteIncomingFriend() {
        val svc = relayService ?: return
        val convKey = canonicalKey()
        val inc = store.getIncomingRequests().firstOrNull { it.id == convKey } ?: return
        lifecycleScope.launch {
            svc.rejectFriendRequest(inc)
            Toast.makeText(this@UserProfileActivity, "Request deleted", Toast.LENGTH_SHORT).show()
            renderState()
        }
    }

    private fun confirmUnfriend(peer: Peer) {
        AlertDialog.Builder(this)
            .setTitle("Unfriend ${peer.displayTitle()}?")
            .setMessage("Remove @${peer.username.ifBlank { peer.canonicalConversationKey() }} from your friends list?")
            .setPositiveButton("Unfriend") { _, _ ->
                lifecycleScope.launch {
                    relayService?.unfriendPeer(peer) ?: store.unfriendPeer(peer.canonicalConversationKey())
                    Toast.makeText(this@UserProfileActivity, "Unfriended", Toast.LENGTH_SHORT).show()
                    renderState()
                    loadRemoteProfileAndLiveListeners()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showCallPicker(peer: Peer) {
        if (!peer.isAccepted) {
            Toast.makeText(this, "Confirm friendship first before calling", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Call ${peer.displayTitle()}")
            .setItems(arrayOf("Voice Call", "Video Call")) { _, idx ->
                CallActivity.start(
                    this,
                    peer.id,
                    peer.displayTitle(),
                    isVideo = idx == 1,
                    isIncoming = false
                )
            }
            .show()
    }

    private fun toggleBlock() {
        val convKey = canonicalKey()
        val next = !store.isBlocked(convKey)
        store.setBlocked(convKey, next)
        Toast.makeText(this, if (next) "Blocked user" else "Unblocked user", Toast.LENGTH_SHORT).show()
        renderState()
    }

    private fun showMoreMenu() {
        val handle = targetUsername.ifBlank { canonicalKey() }
        val isSelf = handle.equals(store.username, true) || targetDeviceId == store.deviceId
        val opts = mutableListOf(
            "Copy @$handle",
            if (targetUserId.isNotBlank()) "Copy ID ($targetUserId)" else "Copy ID",
            "Share Profile"
        )
        if (!isSelf) {
            opts.add(if (store.isBlocked(canonicalKey())) "Unblock User" else "Block User")
            opts.add("Report User")
        }
        if (!isSelf && store.isOwner) {
            opts.add("✓ Grant Verified Badge (1M / 1Y / Lifetime)")
        }
        if (!isSelf && store.hasStaffAccess && !store.isOwnerAccountPublic(targetUserId, handle)) {
            opts.add("🛡 Moderate in Admin Dashboard")
        }

        AlertDialog.Builder(this)
            .setItems(opts.toTypedArray()) { _, idx ->
                val choice = opts[idx]
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                when {
                    choice.startsWith("Copy @") -> {
                        cm.setPrimaryClip(ClipData.newPlainText("Username", "@$handle"))
                        Toast.makeText(this, "Copied @$handle", Toast.LENGTH_SHORT).show()
                    }
                    choice.startsWith("Copy ID") -> {
                        val idVal = targetUserId.ifBlank { targetDeviceId }
                        cm.setPrimaryClip(ClipData.newPlainText("User ID", idVal))
                        Toast.makeText(this, "Copied ID: $idVal", Toast.LENGTH_SHORT).show()
                    }
                    choice == "Share Profile" -> {
                        val text = "Connect with $targetName (@$handle${if (targetUserId.isNotBlank()) " • ID: $targetUserId" else ""}) on AM Air sms!\n📥 Download: ${CommunityHubItem.SHARE_DOWNLOAD_URL}"
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, text)
                        }
                        startActivity(Intent.createChooser(send, "Share Profile"))
                    }
                    choice == "Block User" || choice == "Unblock User" -> toggleBlock()
                    choice == "Report User" -> showReportDialog(handle)
                    choice.startsWith("✓ Grant Verified") -> showQuickVerifyDialog(handle)
                    choice.startsWith("🛡 Moderate") -> AdminDashboardActivity.start(this, handle)
                }
            }
            .show()
    }

    private fun showReportDialog(handle: String) {
        val svc = relayService ?: return
        val reasons = arrayOf("Spam", "Harassment", "Impersonation", "Inappropriate Content")
        AlertDialog.Builder(this)
            .setTitle("Report @$handle")
            .setItems(reasons) { _, which ->
                val rep = ModerationReport(
                    reporterUsername = store.username,
                    reporterUserId = store.userId,
                    reporterDeviceId = store.deviceId,
                    reportedUsername = handle,
                    reportedUserId = targetUserId,
                    reportedDeviceId = targetDeviceId,
                    source = "PROFILE",
                    reason = reasons[which]
                )
                svc.submitModerationReport(rep)
                Toast.makeText(this, "Report sent to AM Air Trust & Safety", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showQuickVerifyDialog(handle: String) {
        val svc = relayService ?: return
        if (!store.isOwner) return
        val plans = arrayOf("1 Month Verified", "1 Year Verified", "Lifetime Verified", "Remove Badge")
        AlertDialog.Builder(this)
            .setTitle("Verify @$handle")
            .setItems(plans) { _, i ->
                val plan = when (i) {
                    0 -> VerifiedPlan.ONE_MONTH
                    1 -> VerifiedPlan.ONE_YEAR
                    2 -> VerifiedPlan.LIFETIME
                    else -> VerifiedPlan.MANUAL
                }
                svc.publishOwnerVerifiedGrant(handle, targetUserId, targetDeviceId, plan, customDays = 0)
                renderState()
                Toast.makeText(this, "Updated verification for @$handle", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    companion object {
        private const val EXTRA_USERNAME = "extra_username"
        private const val EXTRA_USER_ID = "extra_user_id"
        private const val EXTRA_DEVICE_ID = "extra_device_id"
        private const val EXTRA_DISPLAY_NAME = "extra_display_name"
        private const val EXTRA_BIO = "extra_bio"
        private const val EXTRA_AVATAR_PATH = "extra_avatar_path"
        private const val EXTRA_PUBLIC_KEY = "extra_public_key"

        fun start(
            context: Context,
            username: String,
            userId: String = "",
            deviceId: String = "",
            displayName: String = "",
            bio: String = "",
            avatarPath: String = "",
            publicKey: String = ""
        ) {
            context.startActivity(
                Intent(context, UserProfileActivity::class.java).apply {
                    putExtra(EXTRA_USERNAME, username)
                    putExtra(EXTRA_USER_ID, userId)
                    putExtra(EXTRA_DEVICE_ID, deviceId)
                    putExtra(EXTRA_DISPLAY_NAME, displayName)
                    putExtra(EXTRA_BIO, bio)
                    putExtra(EXTRA_AVATAR_PATH, avatarPath)
                    putExtra(EXTRA_PUBLIC_KEY, publicKey)
                }
            )
        }
    }
}
