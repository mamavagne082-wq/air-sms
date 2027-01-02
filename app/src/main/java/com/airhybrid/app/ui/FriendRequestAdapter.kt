package com.airhybrid.app.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.airhybrid.app.R
import com.airhybrid.app.core.FriendRequestEntry
import com.airhybrid.app.core.ImageCacheHelper
import com.airhybrid.app.core.StaffRole

class FriendRequestAdapter(
    private val mode: Mode = Mode.FRIEND_REQUEST,
    private val onProfileClick: (FriendRequestEntry) -> Unit = {},
    private val onAccept: (FriendRequestEntry) -> Unit = {},
    private val onRejectOrCancel: (FriendRequestEntry) -> Unit = {},
    private val onThirdAction: (FriendRequestEntry) -> Unit = {},
    private val isFollowingEntry: (FriendRequestEntry) -> Boolean = { false },
    private val isAlreadyFriendEntry: (FriendRequestEntry) -> Boolean = { false },
    private val previewForEntry: (FriendRequestEntry) -> String = { "" },
    private val staffRoleForEntry: (FriendRequestEntry) -> StaffRole = { StaffRole.USER }
) : RecyclerView.Adapter<FriendRequestAdapter.ReqViewHolder>() {

    enum class Mode {
        FRIEND_REQUEST,
        FOLLOWER,
        MESSAGE_REQUEST,
        OUTGOING
    }

    data class Row(
        val entry: FriendRequestEntry,
        val following: Boolean,
        val isFriend: Boolean,
        val preview: String,
        val staffRole: StaffRole
    )

    private val items = mutableListOf<Row>()

    fun submitList(list: List<FriendRequestEntry>) {
        val next = list.sortedByDescending { it.timestamp }.map { entry ->
            Row(
                entry = entry,
                following = isFollowingEntry(entry),
                isFriend = isAlreadyFriendEntry(entry),
                preview = previewForEntry(entry),
                staffRole = staffRoleForEntry(entry)
            )
        }
        val old = items.toList()
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = old.size
            override fun getNewListSize(): Int = next.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                old[oldPos].entry.id == next[newPos].entry.id
            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                old[oldPos] == next[newPos]
        })
        items.clear()
        items.addAll(next)
        diff.dispatchUpdatesTo(this)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ReqViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_friend_request, parent, false)
        return ReqViewHolder(view)
    }

    override fun onBindViewHolder(holder: ReqViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class ReqViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val cardAvatar: View = itemView.findViewById(R.id.cardReqAvatar)
        private val tvAvatar: TextView = itemView.findViewById(R.id.tvReqAvatar)
        private val ivAvatar: ImageView = itemView.findViewById(R.id.ivReqAvatar)
        private val layoutText: View = itemView.findViewById(R.id.layoutReqText)
        private val tvName: TextView = itemView.findViewById(R.id.tvReqName)
        private val tvSubtitle: TextView = itemView.findViewById(R.id.tvReqSubtitle)
        private val tvPreview: TextView = itemView.findViewById(R.id.tvReqPreview)
        private val layoutFollowerInline: View = itemView.findViewById(R.id.layoutFollowerInline)
        private val btnFollowerAction: TextView = itemView.findViewById(R.id.btnFollowerInlineAction)
        private val btnFollowerDismiss: ImageButton = itemView.findViewById(R.id.btnFollowerInlineDismiss)
        private val layoutActions: View = itemView.findViewById(R.id.layoutReqActions)
        private val btnAccept: TextView = itemView.findViewById(R.id.btnReqAccept)
        private val btnDelete: TextView = itemView.findViewById(R.id.btnReqDelete)
        private val btnBlock: TextView = itemView.findViewById(R.id.btnReqBlock)

        fun bind(row: Row) {
            val entry = row.entry
            val handle = entry.username.ifBlank { entry.id }
            val label = com.airhybrid.app.core.DisplayNameUtils.resolveDisplayTitle("", entry.name, handle, entry.peerId)

            tvAvatar.text = com.airhybrid.app.core.DisplayNameUtils.avatarInitial(label, handle)
            ImageCacheHelper.loadFileAsync(
                imageView = ivAvatar,
                fallbackView = tvAvatar,
                filePath = entry.avatarPath,
                reqW = 128,
                reqH = 128
            )

            // Strict privacy: show ONLY Display Name + @username / timestamp (NEVER Gmail or phone)
            val ago = formatAgo(entry.timestamp)
            when (mode) {
                Mode.FOLLOWER -> {
                    VerifiedBadgeHelper.bindNameWithBadge(tvName, label, row.staffRole)
                    tvSubtitle.text = buildString {
                        if (handle.isNotBlank()) append("@$handle")
                        if (ago.isNotBlank()) {
                            if (isNotEmpty()) append(" • ")
                            append(ago)
                        }
                    }
                }
                else -> {
                    VerifiedBadgeHelper.bindNameWithBadge(tvName, label, row.staffRole)
                    val metaParts = buildList {
                        if (handle.isNotBlank()) add("@$handle")
                        if (mode == Mode.OUTGOING) add("Pending") else if (ago.isNotBlank()) add(ago)
                    }
                    tvSubtitle.text = metaParts.joinToString(" • ").ifBlank { "ID: ${entry.peerId.take(8)}" }
                }
            }

            if (mode == Mode.MESSAGE_REQUEST && row.preview.isNotBlank()) {
                tvPreview.visibility = View.VISIBLE
                tvPreview.text = "💬 ${row.preview}"
            } else {
                tvPreview.visibility = View.GONE
            }

            val openProfile = View.OnClickListener { onProfileClick(entry) }
            cardAvatar.setOnClickListener(openProfile)
            layoutText.setOnClickListener(openProfile)
            tvName.setOnClickListener(openProfile)
            tvSubtitle.setOnClickListener(openProfile)

            when (mode) {
                Mode.FRIEND_REQUEST -> {
                    layoutFollowerInline.visibility = View.GONE
                    layoutActions.visibility = View.VISIBLE
                    btnAccept.visibility = View.VISIBLE
                    btnAccept.text = "Confirm"
                    btnAccept.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#1877F2"))
                    btnAccept.setTextColor(Color.WHITE)
                    btnDelete.visibility = View.VISIBLE
                    btnDelete.text = "Delete"
                    btnBlock.visibility = View.GONE
                }
                Mode.FOLLOWER -> {
                    layoutActions.visibility = View.GONE
                    layoutFollowerInline.visibility = View.VISIBLE
                    if (row.isFriend || row.following) {
                        btnFollowerAction.text = "Message"
                        btnFollowerAction.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#2A3942"))
                        btnFollowerAction.setTextColor(Color.WHITE)
                        btnFollowerAction.setOnClickListener { onRejectOrCancel(entry) }
                    } else {
                        btnFollowerAction.text = "Follow Back"
                        btnFollowerAction.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#1877F2"))
                        btnFollowerAction.setTextColor(Color.WHITE)
                        btnFollowerAction.setOnClickListener { onAccept(entry) }
                    }
                    btnFollowerDismiss.setOnClickListener { onThirdAction(entry) }
                }
                Mode.MESSAGE_REQUEST -> {
                    layoutFollowerInline.visibility = View.GONE
                    layoutActions.visibility = View.VISIBLE
                    btnAccept.visibility = View.VISIBLE
                    btnAccept.text = "Accept"
                    btnAccept.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#25D366"))
                    btnAccept.setTextColor(Color.parseColor("#0B141A"))
                    btnDelete.visibility = View.VISIBLE
                    btnDelete.text = "Delete"
                    btnBlock.visibility = View.VISIBLE
                    btnBlock.text = "Block"
                }
                Mode.OUTGOING -> {
                    layoutFollowerInline.visibility = View.GONE
                    layoutActions.visibility = View.VISIBLE
                    btnAccept.visibility = View.GONE
                    btnDelete.visibility = View.VISIBLE
                    btnDelete.text = "Cancel"
                    btnBlock.visibility = View.GONE
                }
            }

            btnAccept.setOnClickListener { onAccept(entry) }
            btnDelete.setOnClickListener { onRejectOrCancel(entry) }
            btnBlock.setOnClickListener { onThirdAction(entry) }
        }

        private fun formatAgo(tsMs: Long): String {
            if (tsMs <= 0L) return ""
            val diffSec = ((System.currentTimeMillis() - tsMs) / 1000L).coerceAtLeast(0L)
            return when {
                diffSec < 60 -> "Just now"
                diffSec < 3600 -> "${diffSec / 60}m"
                diffSec < 86400 -> "${diffSec / 3600}h"
                diffSec < 604800 -> "${diffSec / 86400}d"
                else -> "${diffSec / 604800}w"
            }
        }
    }
}
