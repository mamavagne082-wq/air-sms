package com.airhybrid.app.ui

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

class FriendRequestAdapter(
    private val isIncomingList: Boolean,
    private val onAccept: (FriendRequestEntry) -> Unit = {},
    private val onRejectOrCancel: (FriendRequestEntry) -> Unit
) : RecyclerView.Adapter<FriendRequestAdapter.ReqViewHolder>() {

    private val items = mutableListOf<FriendRequestEntry>()

    fun submitList(list: List<FriendRequestEntry>) {
        val next = list.sortedByDescending { it.timestamp }
        val old = items.toList()
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = old.size
            override fun getNewListSize(): Int = next.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                old[oldPos].id == next[newPos].id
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
        private val btnAccept: TextView = itemView.findViewById(R.id.btnReqAccept)
        private val btnDelete: TextView = itemView.findViewById(R.id.btnReqDelete)

        fun bind(entry: FriendRequestEntry) {
            val label = entry.name.ifBlank { entry.username.ifBlank { entry.peerId.take(8) } }
            tvAvatar.text = label.firstOrNull()?.uppercaseChar()?.toString() ?: "?"
            tvName.text = label

            ImageCacheHelper.loadFileAsync(
                imageView = ivAvatar,
                fallbackView = tvAvatar,
                filePath = entry.avatarPath,
                reqW = 128,
                reqH = 128
            )

            // Strict Telegram-style privacy: show ONLY @username and User ID (never Gmail/phone)
            val metaParts = buildList {
                if (entry.username.isNotBlank()) add("@${entry.username}")
                if (entry.userId.isNotBlank()) add("ID: ${entry.userId}")
                if (!isIncomingList) add("Pending")
            }
            tvSubtitle.text = metaParts.joinToString(" • ").ifBlank { "ID: ${entry.peerId.take(8)}" }

            if (isIncomingList) {
                btnAccept.visibility = View.VISIBLE
                btnAccept.text = "Follow Back"
                btnDelete.text = "Remove"
                btnAccept.setOnClickListener { onAccept(entry) }
                btnDelete.setOnClickListener { onRejectOrCancel(entry) }
            } else {
                btnAccept.visibility = View.GONE
                btnDelete.text = "Following"
                btnDelete.setOnClickListener { onRejectOrCancel(entry) }
            }
        }
    }
}
