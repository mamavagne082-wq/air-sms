package com.airhybrid.app.ui

import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.airhybrid.app.R
import com.airhybrid.app.core.FriendRequestEntry
import java.io.File

class FriendRequestAdapter(
    private val isIncomingList: Boolean,
    private val onAccept: (FriendRequestEntry) -> Unit = {},
    private val onRejectOrCancel: (FriendRequestEntry) -> Unit
) : RecyclerView.Adapter<FriendRequestAdapter.ReqViewHolder>() {

    private val items = mutableListOf<FriendRequestEntry>()

    fun submitList(list: List<FriendRequestEntry>) {
        items.clear()
        items.addAll(list.sortedByDescending { it.timestamp })
        notifyDataSetChanged()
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

            val avatarFile = entry.avatarPath.takeIf { it.isNotBlank() }?.let { File(it) }
            if (avatarFile != null && avatarFile.exists() && avatarFile.length() > 0L) {
                val bmp = runCatching { BitmapFactory.decodeFile(avatarFile.absolutePath) }.getOrNull()
                if (bmp != null) {
                    ivAvatar.setImageBitmap(bmp)
                    ivAvatar.visibility = View.VISIBLE
                    tvAvatar.visibility = View.GONE
                } else {
                    ivAvatar.visibility = View.GONE
                    tvAvatar.visibility = View.VISIBLE
                }
            } else {
                ivAvatar.visibility = View.GONE
                tvAvatar.visibility = View.VISIBLE
            }

            // Strict Telegram-style privacy: show ONLY @username and User ID (never Gmail/phone)
            val metaParts = buildList {
                if (entry.username.isNotBlank()) add("@${entry.username}")
                if (entry.userId.isNotBlank()) add("ID: ${entry.userId}")
                if (!isIncomingList) add("Pending")
            }
            tvSubtitle.text = metaParts.joinToString(" • ").ifBlank { "ID: ${entry.peerId.take(8)}" }

            if (isIncomingList) {
                btnAccept.visibility = View.VISIBLE
                btnAccept.text = "Confirm"
                btnDelete.text = "Delete"
                btnAccept.setOnClickListener { onAccept(entry) }
                btnDelete.setOnClickListener { onRejectOrCancel(entry) }
            } else {
                btnAccept.visibility = View.GONE
                btnDelete.text = "Cancel request"
                btnDelete.setOnClickListener { onRejectOrCancel(entry) }
            }
        }
    }
}
