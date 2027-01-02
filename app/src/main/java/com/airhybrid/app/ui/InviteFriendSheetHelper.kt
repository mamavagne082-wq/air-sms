package com.airhybrid.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.airhybrid.app.R
import com.airhybrid.app.core.AppStore
import com.airhybrid.app.core.CommunityHubItem
import com.airhybrid.app.core.CommunityHubRepository
import com.airhybrid.app.core.ImageCacheHelper
import com.airhybrid.app.core.QrHelper
import com.airhybrid.app.core.StaffRole
import com.airhybrid.app.service.RelayService
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.launch

/**
 * Authentic Discord-style `Invite a friend` Bottom Sheet shared across Servers,
 * Channels, Groups, and Voice Rooms.
 */
object InviteFriendSheetHelper {

    private data class InvitableFriend(
        val convKey: String,
        val username: String,
        val userId: String,
        val deviceId: String,
        val displayName: String,
        val avatarPath: String
    )

    fun show(
        activity: AppCompatActivity,
        store: AppStore,
        relayService: RelayService?,
        hub: CommunityHubItem,
        channelId: String = "",
        channelName: String = "",
        isVoice: Boolean = false
    ) {
        val deepLink = hub.deepLinkUrl(channelId, isVoice)
        val shareText = hub.buildShareInviteText(channelId, isVoice)
        val targetTitle = if (isVoice && channelName.isNotBlank()) channelName else hub.name

        val density = activity.resources.displayMetrics.density
        val sheet = BottomSheetDialog(activity)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2B2D31"))
                val r = 22f * density
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            setPadding((16 * density).toInt(), (10 * density).toInt(), (16 * density).toInt(), (20 * density).toInt())
        }

        // Top drag pill handle
        root.addView(View(activity).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#4E5058"))
                cornerRadius = 99f * density
            }
            layoutParams = LinearLayout.LayoutParams((40 * density).toInt(), (4 * density).toInt()).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = (12 * density).toInt()
            }
        })

        // Centered Title
        root.addView(TextView(activity).apply {
            text = "Invite a friend"
            setTextColor(Color.WHITE)
            textSize = 19f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        })

        root.addView(TextView(activity).apply {
            text = "${hub.iconEmoji} ${hub.name}" +
                (if (channelName.isNotBlank()) " • 🔊 $channelName" else "") +
                (if (hub.inviteCode.isNotBlank()) " • Code: ${hub.inviteCode}" else "")
            setTextColor(Color.parseColor("#949BA4"))
            textSize = 11.5f
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(0, (3 * density).toInt(), 0, (14 * density).toInt())
        })

        // Top Horizontal Scrollable Share Bar (Share Invite | Copy Link | QR Code | Messages | Email)
        val shareScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (14 * density).toInt() }
        }
        val shareRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        fun addShareTile(label: String, iconRes: Int, bgHex: String = "#1E1F22", onTap: () -> Unit) {
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    (72 * density).toInt(),
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (6 * density).toInt() }
                setOnClickListener { onTap() }
            }
            val iconTile = FrameLayout(activity).apply {
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(bgHex))
                    cornerRadius = 16f * density
                }
                layoutParams = LinearLayout.LayoutParams((54 * density).toInt(), (54 * density).toInt())
            }
            iconTile.addView(ImageView(activity).apply {
                setImageResource(iconRes)
                setColorFilter(Color.WHITE)
                layoutParams = FrameLayout.LayoutParams(
                    (24 * density).toInt(),
                    (24 * density).toInt(),
                    Gravity.CENTER
                )
            })
            col.addView(iconTile)
            col.addView(TextView(activity).apply {
                text = label
                setTextColor(Color.parseColor("#DBDEE1"))
                textSize = 11f
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding(0, (6 * density).toInt(), 0, 0)
            })
            shareRow.addView(col)
        }

        addShareTile("Share Invite", R.drawable.ic_share, "#5865F2") {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, shareText)
            }
            activity.startActivity(Intent.createChooser(send, "Share AM Air sms Invite"))
        }
        addShareTile("Copy Link", R.drawable.ic_link) {
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("AM Air Invite Link", deepLink))
            Toast.makeText(activity, "Invite link copied!", Toast.LENGTH_SHORT).show()
        }
        addShareTile("QR Code", R.drawable.ic_qr) {
            showInviteQrDialog(activity, hub, deepLink)
        }
        addShareTile("Messages", R.drawable.ic_bubble) {
            runCatching {
                val smsIntent = Intent(Intent.ACTION_VIEW, Uri.parse("sms:")).apply {
                    putExtra("sms_body", shareText)
                }
                activity.startActivity(smsIntent)
            }.onFailure {
                val fallback = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, shareText)
                }
                activity.startActivity(Intent.createChooser(fallback, "Send via Messages"))
            }
        }
        addShareTile("Email", R.drawable.ic_mail) {
            runCatching {
                val emailIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")).apply {
                    putExtra(Intent.EXTRA_SUBJECT, "Join ${hub.name} on AM Air sms")
                    putExtra(Intent.EXTRA_TEXT, shareText)
                }
                activity.startActivity(Intent.createChooser(emailIntent, "Share via Email"))
            }.onFailure {
                Toast.makeText(activity, "No email app available", Toast.LENGTH_SHORT).show()
            }
        }

        shareScroll.addView(shareRow)
        root.addView(shareScroll)

        // Search Bar: "Invite friends to {targetTitle}"
        val searchBox = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E1F22"))
                cornerRadius = 10f * density
            }
            setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (42 * density).toInt()
            ).apply { bottomMargin = (10 * density).toInt() }
        }
        searchBox.addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_search)
            setColorFilter(Color.parseColor("#949BA4"))
            layoutParams = LinearLayout.LayoutParams((18 * density).toInt(), (18 * density).toInt())
        })
        val etSearch = EditText(activity).apply {
            hint = "Invite friends to $targetTitle"
            setHintTextColor(Color.parseColor("#949BA4"))
            setTextColor(Color.WHITE)
            textSize = 13.5f
            background = null
            isSingleLine = true
            setPadding((10 * density).toInt(), 0, (6 * density).toInt(), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        searchBox.addView(etSearch)
        root.addView(searchBox)

        // Scrollable Friends List
        val listScroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (310 * density).toInt()
            )
        }
        val listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        listScroll.addView(listContainer)
        root.addView(listScroll)

        // Build candidate pool: accepted friends first + discover directory users
        val myU = store.username.trim().lowercase().removePrefix("@")
        val byKey = linkedMapOf<String, InvitableFriend>()
        store.getPeers()
            .filter { !it.isGroup && it.id != AppStore.SAVED_MESSAGES_KEY && !it.username.equals(myU, true) }
            .forEach { p ->
                val ck = p.canonicalConversationKey()
                val uname = p.username.ifBlank { ck }
                byKey[ck] = InvitableFriend(
                    convKey = ck,
                    username = uname,
                    userId = p.userId,
                    deviceId = p.id,
                    displayName = p.displayTitle(),
                    avatarPath = p.avatarPath
                )
            }
        store.getDiscoverUsers()
            .filter { !it.username.equals(myU, true) && it.deviceId != store.deviceId }
            .forEach { u ->
                val ck = store.resolveConversationKey(u.username)
                if (!byKey.containsKey(ck)) {
                    val peerAvatar = store.getPeerByAnyId(ck)?.avatarPath.orEmpty()
                    byKey[ck] = InvitableFriend(
                        convKey = ck,
                        username = u.username,
                        userId = u.userId,
                        deviceId = u.deviceId,
                        displayName = u.displayTitle(),
                        avatarPath = peerAvatar
                    )
                }
            }
        val allCandidates = byKey.values.toList()
        val invitedSet = mutableSetOf<String>()

        fun renderFiltered(queryRaw: String) {
            listContainer.removeAllViews()
            val q = queryRaw.trim().lowercase().removePrefix("@")
            val paddedUid = AppStore.normalizeUidQuery(q)
            val filtered = if (q.isEmpty()) allCandidates else {
                allCandidates.filter {
                    it.displayName.lowercase().contains(q) ||
                        it.username.lowercase().contains(q) ||
                        it.userId.contains(q) ||
                        (paddedUid.isNotEmpty() && AppStore.normalizeUidQuery(it.userId) == paddedUid)
                }
            }
            if (filtered.isEmpty()) {
                listContainer.addView(TextView(activity).apply {
                    text = if (q.isEmpty()) {
                        "No friends found yet — use Share Invite or Copy Link above!"
                    } else {
                        "No friends matching \"$queryRaw\"."
                    }
                    setTextColor(Color.parseColor("#949BA4"))
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setPadding(16, (36 * density).toInt(), 16, (24 * density).toInt())
                })
                return
            }

            filtered.forEach { friend ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding((4 * density).toInt(), (8 * density).toInt(), (4 * density).toInt(), (8 * density).toInt())
                }

                // Circular Avatar
                val avFrame = FrameLayout(activity).apply {
                    layoutParams = LinearLayout.LayoutParams((42 * density).toInt(), (42 * density).toInt())
                }
                val tvMono = TextView(activity).apply {
                    text = com.airhybrid.app.core.DisplayNameUtils.avatarInitial(friend.displayName, friend.username)
                    textSize = 16f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.parseColor("#5865F2"))
                    }
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                val ivPic = ImageView(activity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    visibility = View.GONE
                    clipToOutline = true
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(v: View, outline: Outline) {
                            outline.setOval(0, 0, v.width, v.height)
                        }
                    }
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                avFrame.addView(tvMono)
                avFrame.addView(ivPic)
                ImageCacheHelper.loadFileAsync(ivPic, tvMono, friend.avatarPath, 96, 96)
                row.addView(avFrame)

                // Name + Verified Badge + @username
                val nameCol = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        .apply { marginStart = (12 * density).toInt(); marginEnd = (10 * density).toInt() }
                }
                val tvName = TextView(activity).apply {
                    val role = store.badgeRoleFor(friend.userId, friend.username, friend.deviceId)
                    VerifiedBadgeHelper.bindNameWithBadge(this, friend.displayName, role)
                    setTextColor(Color.WHITE)
                    textSize = 14.5f
                    setTypeface(null, Typeface.BOLD)
                    maxLines = 1
                }
                val tvSub = TextView(activity).apply {
                    text = "@${friend.username}"
                    setTextColor(Color.parseColor("#949BA4"))
                    textSize = 11.5f
                    maxLines = 1
                }
                nameCol.addView(tvName)
                nameCol.addView(tvSub)
                row.addView(nameCol)

                // Right-aligned Invite / Invited ✓ Pill Button
                val already = invitedSet.contains(friend.convKey)
                val btnInvite = TextView(activity).apply {
                    fun applyBtnStyle(sent: Boolean) {
                        text = if (sent) "Invited ✓" else "Invite"
                        setTextColor(Color.parseColor(if (sent) "#23A55A" else "#FFFFFF"))
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor(if (sent) "#143A26" else "#383A40"))
                            cornerRadius = 17f * density
                        }
                    }
                    applyBtnStyle(already)
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    minWidth = (76 * density).toInt()
                    setPadding((16 * density).toInt(), (7 * density).toInt(), (16 * density).toInt(), (7 * density).toInt())
                    setOnClickListener {
                        if (!invitedSet.add(friend.convKey)) return@setOnClickListener
                        applyBtnStyle(true)
                        CommunityHubRepository.addOrInviteMember(activity, hub.id, friend.username)
                        if (relayService != null) {
                            activity.lifecycleScope.launch {
                                val inviteMsg = buildString {
                                    append("🎟 @${store.username} invited you to ${hub.iconEmoji} ${hub.name}")
                                    if (isVoice && channelName.isNotBlank()) append(" (🔊 $channelName)")
                                    append("\n🔗 Open: $deepLink")
                                    if (hub.inviteCode.isNotBlank()) append("\n🔑 Code: ${hub.inviteCode}")
                                    append("\n📥 App: ${CommunityHubItem.SHARE_DOWNLOAD_URL}")
                                }
                                relayService.sendText(friend.convKey, inviteMsg)
                            }
                        }
                        Toast.makeText(activity, "Invited @${friend.username} to $targetTitle", Toast.LENGTH_SHORT).show()
                    }
                }
                row.addView(btnInvite)
                listContainer.addView(row)
            }
        }

        renderFiltered("")
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                renderFiltered(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        sheet.setContentView(root)
        sheet.show()
    }

    private fun showInviteQrDialog(context: Context, hub: CommunityHubItem, deepLink: String) {
        val qrBmp = QrHelper.generateQrBitmap(deepLink, 520)
        val wrap = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(48, 32, 48, 16)
        }
        if (qrBmp != null) {
            wrap.addView(ImageView(context).apply {
                setImageBitmap(qrBmp)
                layoutParams = LinearLayout.LayoutParams(520, 520)
            })
        }
        wrap.addView(TextView(context).apply {
            text = "${hub.iconEmoji} ${hub.name}\nCode: ${hub.inviteCode}\n$deepLink"
            gravity = Gravity.CENTER
            setPadding(0, 18, 0, 0)
            textSize = 12.5f
        })
        AlertDialog.Builder(context)
            .setTitle("Scan to Join")
            .setView(wrap)
            .setPositiveButton("Share Link") { _, _ ->
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, hub.buildShareInviteText())
                }
                context.startActivity(Intent.createChooser(send, "Share Invite"))
            }
            .setNeutralButton("Copy Link") { _, _ ->
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("AM Air Invite", deepLink))
                Toast.makeText(context, "Copied!", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
