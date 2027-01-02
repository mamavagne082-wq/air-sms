package com.airhybrid.app.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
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
    private val onAccept: (FriendRequestEntry) -> Unit = {},
    private val onRejectOrCancel: (FriendRequestEntry) -> Unit = {},
    private val onThirdAction: (FriendRequestEntry) -> Unit = {},
    private val isFollowingEntry: (FriendRequestEntry) -> Boolean = { false },
    private val previewForEntry: (FriendRequestEntry) -> String = { "" },
    private val staffRoleForEntry: (FriendRequestEntry) -> StaffRole = { StaffRole.USER }
) : RecyclerView.Adapter<FriendRequestAdapter.ReqViewHolder>() {

    enum class Mode {
        FRIEND_REQUEST,
        FOLLOWER,
        MESSAGE_REQUEST,
        FRIEND,
        OUTGOING
    }

    private data class Row(
        val entry: FriendRequestEntry,
        val following: Boolean,
        val preview: String,
        val staffRole: StaffRole
    )

    private val items = mutableListOf<Row>()

    fun submitList(list: List<FriendRequestEntry>) {
        val next = list.sortedByDescending { it.timestamp }.map { entry ->
            Row(
                entry = entry,
                following = isFollowingEntry(entry),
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
        private val tvAvatar: TextView = itemView.findViewById(R.id.tvReqAvatar)
        private val ivAvatar: ImageView = itemView.findViewById(R.id.ivReqAvatar)
        private val tvName: TextView = itemView.findViewById(R.id.tvReqName)
        private val tvSubtitle: TextView = itemView.findViewById(R.id.tvReqSubtitle)
        private val tvPreview: TextView = itemView.findViewById(R.id.tvReqPreview)
        private val btnAccept: TextView = itemView.findViewById(R.id.btnReqAccept)
        private val btnDelete: TextView = itemView.findViewById(R.id.btnReqDelete)
        private val btnBlock: TextView = itemView.findViewById(R.id.btnReqBlock)

        fun bind(row: Row) {
            val entry = row.entry
            val label = entry.name.ifBlank { entry.username.ifBlank { entry.peerId.take(8) } }
            tvAvatar.text = label.firstOrNull()?.uppercaseChar()?.toString() ?: "?"
            VerifiedBadgeHelper.bindNameWithBadge(tvName, label, row.staffRole)

            ImageCacheHelper.loadFileAsync(
                imageView = ivAvatar,
                fallbackView = tvAvatar,
                filePath = entry.avatarPath,
                reqW = 128,
                reqH = 128
            )

            // Strict privacy: show ONLY @username and User ID (never Gmail/phone)
            val metaParts = buildList {
                if (entry.username.isNotBlank()) add("@${entry.username}")
                if (entry.userId.isNotBlank()) add("ID: ${entry.userId}")
                if (mode == Mode.OUTGOING) add("Pending")
            }
            tvSubtitle.text = metaParts.joinToString(" • ").ifBlank { "ID: ${entry.peerId.take(8)}" }

            if (mode == Mode.MESSAGE_REQUEST && row.preview.isNotBlank()) {
                tvPreview.visibility = View.VISIBLE
                tvPreview.text = "💬 ${row.preview}"
            } else {
                tvPreview.visibility = View.GONE
            }

            when (mode) {
                Mode.FRIEND_REQUEST -> {
                    btnAccept.visibility = View.VISIBLE
                    btnAccept.text = "Confirm"
                    btnAccept.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#25D366"))
                    btnAccept.setTextColor(Color.parseColor("#0B141A"))
                    btnDelete.visibility = View.VISIBLE
                    btnDelete.text = "Delete"
                    btnBlock.visibility = View.GONE
                }
                Mode.FOLLOWER -> {
                    btnAccept.visibility = View.VISIBLE
                    if (row.following) {
                        btnAccept.text = "Following"
                        btnAccept.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#1F2C34"))
                        btnAccept.setTextColor(Color.parseColor("#25D366"))
                    } else {
                        btnAccept.text = "Follow Back"
                        btnAccept.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#25D366"))
                        btnAccept.setTextColor(Color.parseColor("#0B141A"))
                    }
                    btnDelete.visibility = View.VISIBLE
                    btnDelete.text = "Message"
                    btnBlock.visibility = View.GONE
                }
                Mode.MESSAGE_REQUEST -> {
                    btnAccept.visibility = View.VISIBLE
                    btnAccept.text = "Accept"
                    btnAccept.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#25D366"))
                    btnAccept.setTextColor(Color.parseColor("#0B141A"))
                    btnDelete.visibility = View.VISIBLE
                    btnDelete.text = "Delete"
                    btnBlock.visibility = View.VISIBLE
                    btnBlock.text = "Block"
                }
                Mode.FRIEND -> {
                    btnAccept.visibility = View.VISIBLE
                    btnAccept.text = "Message"
                    btnAccept.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#25D366"))
                    btnAccept.setTextColor(Color.parseColor("#0B141A"))
                    btnDelete.visibility = View.VISIBLE
                    btnDelete.text = "Call"
                    btnBlock.visibility = View.VISIBLE
                    btnBlock.text = "Unfriend"
                }
                Mode.OUTGOING -> {
                    btnAccept.visibility = View.GONE
                    btnDelete.visibility = View.VISIBLE
                    btnDelete.text = "Cancel Request"
                    btnBlock.visibility = View.GONE
                }
            }

            btnAccept.setOnClickListener { onAccept(entry) }
            btnDelete.setOnClickListener { onRejectOrCancel(entry) }
            btnBlock.setOnClickListener { onThirdAction(entry) }
        }
    }
}
