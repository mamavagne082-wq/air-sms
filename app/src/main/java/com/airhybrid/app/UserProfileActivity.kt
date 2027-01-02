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
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.airhybrid.app.core.AppStore
import com.airhybrid.app.core.FirebaseSyncManager
import com.airhybrid.app.core.FriendRequestEntry
import com.airhybrid.app.core.ImageCacheHelper
import com.airhybrid.app.core.Peer
import com.airhybrid.app.core.RouteMode
import com.airhybrid.app.core.UserSocialProfile
import com.airhybrid.app.service.RelayService
import com.airhybrid.app.ui.ThemeManager
import com.airhybrid.app.ui.VerifiedBadgeHelper
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Full Facebook Lite + Instagram hybrid user profile page.
 * Strictly enforces @username / User ID privacy (NEVER shows Gmail or phone numbers).
 */
class UserProfileActivity : AppCompatActivity() {

    private lateinit var store: AppStore
    private var relayService: RelayService? = null
    private var bound = false

    private var targetUsername: String = ""
    private var targetUserId: String = ""
    private var targetDeviceId: String = ""
    private var targetName: String = ""
    private var targetBio: String = ""
    private var targetAvatarPath: String = ""
    private var targetPublicKey: String = ""
    private var loadedProfile: UserSocialProfile? = null

    private lateinit var tvTopHandle: TextView
    private lateinit var tvLargeAvatar: TextView
    private lateinit var ivLargeAvatar: ImageView
    private lateinit var viewActiveDot: View
    private lateinit var tvDisplayName: TextView
    private lateinit var tvHandleMeta: TextView
    private lateinit var tvActiveStatus: TextView
    private lateinit var tvBio: TextView
    private lateinit var tvStatFriends: TextView
    private lateinit var tvStatFollowers: TextView
    private lateinit var tvStatFollowing: TextView
    private lateinit var tvMutualFriends: TextView
    private lateinit var btnPrimary: TextView
    private lateinit var btnSecondary: TextView
    private lateinit var btnMessage: TextView
    private lateinit var btnCall: TextView
    private lateinit var btnBlockToggle: TextView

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

        tvTopHandle = findViewById(R.id.tvUserProfileTopHandle)
        tvLargeAvatar = findViewById(R.id.tvProfileLargeAvatar)
        ivLargeAvatar = findViewById(R.id.ivProfileLargeAvatar)
        viewActiveDot = findViewById(R.id.viewProfileLargeActiveDot)
        tvDisplayName = findViewById(R.id.tvProfileDisplayName)
        tvHandleMeta = findViewById(R.id.tvProfileHandleMeta)
        tvActiveStatus = findViewById(R.id.tvProfileActiveStatus)
        tvBio = findViewById(R.id.tvProfileBioText)
        tvStatFriends = findViewById(R.id.tvStatFriendsCount)
        tvStatFollowers = findViewById(R.id.tvStatFollowersCount)
        tvStatFollowing = findViewById(R.id.tvStatFollowingCount)
        tvMutualFriends = findViewById(R.id.tvProfileMutualFriends)
        btnPrimary = findViewById(R.id.btnProfilePrimaryAction)
        btnSecondary = findViewById(R.id.btnProfileSecondaryAction)
        btnMessage = findViewById(R.id.btnProfileMessageAction)
        btnCall = findViewById(R.id.btnProfileCallAction)
        btnBlockToggle = findViewById(R.id.btnProfileBlockToggle)

        findViewById<View>(R.id.btnUserProfileBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnUserProfileMore).setOnClickListener { showMoreMenu() }
        btnBlockToggle.setOnClickListener { toggleBlock() }

        hydrateLocalDefaults()
        renderState()
        bindService(Intent(this, RelayService::class.java), conn, Context.BIND_AUTO_CREATE)
        loadRemoteProfile()
        observeStoreChanges()
    }

    override fun onDestroy() {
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
        if (targetName.isBlank()) {
            targetName = existingPeer?.displayTitle()?.takeIf { it.isNotBlank() }
                ?: disc?.displayTitle()?.takeIf { it.isNotBlank() }
                ?: if (targetUsername.isNotBlank()) "@$targetUsername" else "AM Air User"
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
    }

    private fun loadRemoteProfile() {
        lifecycleScope.launch {
            val snap = FirebaseSyncManager.fetchUserSocialProfile(
                context = this@UserProfileActivity,
                store = store,
                targetUsernameRaw = targetUsername.ifBlank { canonicalKey() },
                targetUserId = targetUserId,
                targetDeviceId = targetDeviceId
            ) ?: return@launch
            loadedProfile = snap
            if (snap.username.isNotBlank()) targetUsername = snap.username
            if (snap.userId.isNotBlank()) targetUserId = snap.userId
            if (snap.deviceId.isNotBlank()) targetDeviceId = snap.deviceId
            if (snap.name.isNotBlank()) targetName = snap.name
            if (snap.bio.isNotBlank()) targetBio = snap.bio
            if (snap.publicKey.isNotBlank()) targetPublicKey = snap.publicKey
            renderState()
        }
    }

    private fun observeStoreChanges() {
        lifecycleScope.launch { store.peersFlow.collect { renderState() } }
        lifecycleScope.launch { store.incomingRequestsFlow.collect { renderState() } }
        lifecycleScope.launch { store.outgoingRequestsFlow.collect { renderState() } }
        lifecycleScope.launch { store.followersFlow.collect { renderState() } }
        lifecycleScope.launch { store.followingKeysFlow.collect { renderState() } }
    }

    private fun buildPeerModel(accepted: Boolean): Peer = Peer(
        id = targetDeviceId.ifBlank { canonicalKey() },
        name = targetName.ifBlank { "@${targetUsername.ifBlank { canonicalKey() }}" },
        username = targetUsername.ifBlank { canonicalKey() },
        userId = targetUserId,
        avatarPath = targetAvatarPath,
        publicKeyBase64 = targetPublicKey,
        bio = targetBio,
        lastSeen = loadedProfile?.lastSeen ?: System.currentTimeMillis(),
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

        val displayTitle = targetName.ifBlank { peerObj?.displayTitle() ?: "@${targetUsername.ifBlank { convKey }}" }
        val handle = targetUsername.ifBlank { convKey }
        tvTopHandle.text = if (handle.isNotBlank()) "@$handle" else displayTitle

        val role = store.badgeRoleFor(targetUserId, handle, targetDeviceId)
        VerifiedBadgeHelper.bindNameWithBadge(tvDisplayName, displayTitle, role)

        tvLargeAvatar.text = displayTitle.firstOrNull()?.uppercaseChar()?.toString() ?: "?"
        ImageCacheHelper.loadFileAsync(
            imageView = ivLargeAvatar,
            fallbackView = tvLargeAvatar,
            filePath = peerObj?.avatarPath?.ifBlank { targetAvatarPath } ?: targetAvatarPath,
            reqW = 240,
            reqH = 240
        )

        val metaParts = buildList {
            if (handle.isNotBlank()) add("@$handle")
            if (targetUserId.isNotBlank()) add("ID: $targetUserId")
        }
        tvHandleMeta.text = metaParts.joinToString(" • ")

        if (targetBio.isNotBlank()) {
            tvBio.visibility = View.VISIBLE
            tvBio.text = targetBio
        } else {
            tvBio.visibility = View.GONE
        }

        val pMap = relayService?.peerPresenceFlow?.value.orEmpty()
        val pres = pMap[convKey] ?: pMap[handle] ?: pMap[targetDeviceId.lowercase()]
        val isOnline = pres?.online == true ||
            ((loadedProfile?.lastSeen ?: 0L) > 0L &&
                System.currentTimeMillis() - (loadedProfile?.lastSeen ?: 0L) < 120_000L)
        viewActiveDot.visibility = if (isOnline) View.VISIBLE else View.GONE
        val lastSeenTs = pres?.lastSeenMs ?: loadedProfile?.lastSeen ?: 0L
        if (isOnline) {
            tvActiveStatus.visibility = View.VISIBLE
            tvActiveStatus.text = "● Active now"
            tvActiveStatus.setTextColor(Color.parseColor("#25D366"))
        } else if (lastSeenTs > 0L) {
            tvActiveStatus.visibility = View.VISIBLE
            val ago = ((System.currentTimeMillis() - lastSeenTs) / 1000L).coerceAtLeast(0L)
            tvActiveStatus.text = when {
                ago < 3600 -> "Last seen ${ago / 60}m ago"
                ago < 86400 -> "Last seen ${ago / 3600}h ago"
                else -> "Last seen ${SimpleDateFormat("dd MMM", Locale.getDefault()).format(Date(lastSeenTs))}"
            }
            tvActiveStatus.setTextColor(Color.parseColor("#8696A0"))
        } else {
            tvActiveStatus.visibility = View.GONE
        }

        val prof = loadedProfile
        tvStatFriends.text = (prof?.friendsCount ?: if (isFriend) 1 else 0).toString()
        tvStatFollowers.text = (prof?.followersCount ?: if (isFollowerOfMe) 1 else 0).toString()
        tvStatFollowing.text = (prof?.followingCount ?: if (isFollowingThem) 1 else 0).toString()

        if ((prof?.mutualFriendsCount ?: 0) > 0 && !isSelf) {
            tvMutualFriends.visibility = View.VISIBLE
            val m = prof!!.mutualFriendsCount
            tvMutualFriends.text = "🤝 $m mutual friend${if (m == 1) "" else "s"}"
        } else {
            tvMutualFriends.visibility = View.GONE
        }

        btnBlockToggle.text = if (isBlocked) "Unblock User" else "Block User"
        btnBlockToggle.visibility = if (isSelf) View.GONE else View.VISIBLE

        if (isSelf) {
            btnPrimary.visibility = View.GONE
            btnSecondary.visibility = View.GONE
            btnMessage.visibility = View.GONE
            btnCall.visibility = View.GONE
            return
        }

        btnPrimary.visibility = View.VISIBLE
        btnSecondary.visibility = View.VISIBLE
        btnMessage.visibility = View.VISIBLE

        when {
            isFriend -> {
                btnPrimary.text = "Friends ✓"
                btnPrimary.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#1F2C34"))
                btnPrimary.setTextColor(Color.parseColor("#25D366"))
                btnPrimary.setOnClickListener { confirmUnfriend(peerObj ?: buildPeerModel(true)) }

                btnSecondary.text = if (isFollowingThem) "Following" else "Follow"
                btnSecondary.setOnClickListener { toggleFollow() }

                btnCall.visibility = View.VISIBLE
                btnCall.setOnClickListener { showCallPicker(peerObj ?: buildPeerModel(true)) }
            }
            hasIncomingReq -> {
                btnPrimary.text = "Confirm"
                btnPrimary.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#25D366"))
                btnPrimary.setTextColor(Color.parseColor("#0B141A"))
                btnPrimary.setOnClickListener { confirmIncomingFriend() }

                btnSecondary.text = "Delete"
                btnSecondary.setOnClickListener { deleteIncomingFriend() }
                btnCall.visibility = View.GONE
            }
            isFollowerOfMe && !isFollowingThem -> {
                btnPrimary.text = "Follow Back"
                btnPrimary.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#25D366"))
                btnPrimary.setTextColor(Color.parseColor("#0B141A"))
                btnPrimary.setOnClickListener { toggleFollow() }

                btnSecondary.text = if (hasOutgoingReq) "Requested" else "Add Friend"
                btnSecondary.setOnClickListener { toggleFriendRequest() }
                btnCall.visibility = View.GONE
            }
            else -> {
                btnPrimary.text = if (hasOutgoingReq) "Requested" else "Add Friend"
                btnPrimary.backgroundTintList = ColorStateList.valueOf(
                    Color.parseColor(if (hasOutgoingReq) "#2A3942" else "#25D366")
                )
                btnPrimary.setTextColor(if (hasOutgoingReq) Color.WHITE else Color.parseColor("#0B141A"))
                btnPrimary.setOnClickListener { toggleFriendRequest() }

                btnSecondary.text = if (isFollowingThem) "Following" else "Follow"
                btnSecondary.setOnClickListener { toggleFollow() }
                btnCall.visibility = View.GONE
            }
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
                    res.exceptionOrNull()?.message ?: "Could not send request",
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
                loadRemoteProfile()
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
            loadRemoteProfile()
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
            svc.acceptFriendRequest(inc)
            Toast.makeText(this@UserProfileActivity, "Friend confirmed!", Toast.LENGTH_SHORT).show()
            renderState()
            loadRemoteProfile()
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
                    loadRemoteProfile()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showCallPicker(peer: Peer) {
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
        val opts = arrayOf(
            "Copy @$handle",
            if (targetUserId.isNotBlank()) "Copy User ID ($targetUserId)" else "Copy ID",
            if (store.isBlocked(canonicalKey())) "Unblock User" else "Block User"
        )
        AlertDialog.Builder(this)
            .setItems(opts) { _, idx ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                when (idx) {
                    0 -> {
                        cm.setPrimaryClip(ClipData.newPlainText("Username", "@$handle"))
                        Toast.makeText(this, "Copied @$handle", Toast.LENGTH_SHORT).show()
                    }
                    1 -> {
                        val idVal = targetUserId.ifBlank { targetDeviceId }
                        cm.setPrimaryClip(ClipData.newPlainText("User ID", idVal))
                        Toast.makeText(this, "Copied ID: $idVal", Toast.LENGTH_SHORT).show()
                    }
                    2 -> toggleBlock()
                }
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
