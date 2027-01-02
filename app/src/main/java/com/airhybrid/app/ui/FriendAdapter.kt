package com.airhybrid.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.airhybrid.app.R
import com.airhybrid.app.core.ImageCacheHelper
import com.airhybrid.app.core.Peer
import com.airhybrid.app.core.StaffRole

/**
 * Clean Facebook Lite style row for "Your friends":
 * Circular DP (+ active green dot), Name + Blue Verified checkmark, mutual/username subtitle,
 * clean circular Message icon button, and 3-dot overflow menu button.
 */
class FriendAdapter(
    private val staffRoleForPeer: (Peer) -> StaffRole = { StaffRole.USER },
    private val isPeerOnline: (Peer) -> Boolean = { false },
    private val mutualCountForPeer: (Peer) -> Int = { 0 },
    private val onProfileClick: (Peer) -> Unit,
    private val onMessageClick: (Peer) -> Unit,
    private val onMoreClick: (Peer) -> Unit
) : RecyclerView.Adapter<FriendAdapter.FriendVH>() {

    data class FriendRow(
        val peer: Peer,
        val role: StaffRole,
        val online: Boolean,
        val mutualCount: Int
    )

    private val items = mutableListOf<FriendRow>()

    fun submitList(peers: List<Peer>) {
        val next = peers.map { p ->
            FriendRow(
                peer = p,
                role = staffRoleForPeer(p),
                online = isPeerOnline(p),
                mutualCount = mutualCountForPeer(p)
            )
        }.sortedWith(compareByDescending<FriendRow> { it.online }.thenByDescending { maxOf(it.peer.lastMessageTime, it.peer.lastSeen) })

        val old = items.toList()
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = old.size
            override fun getNewListSize(): Int = next.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                old[oldPos].peer.canonicalConversationKey() == next[newPos].peer.canonicalConversationKey()
            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                old[oldPos] == next[newPos]
        })
        items.clear()
        items.addAll(next)
        diff.dispatchUpdatesTo(this)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FriendVH {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_friend_row, parent, false)
        return FriendVH(view)
    }

    override fun onBindViewHolder(holder: FriendVH, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class FriendVH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val layoutAvatar: View = itemView.findViewById(R.id.layoutFriendAvatar)
        private val tvAvatar: TextView = itemView.findViewById(R.id.tvFriendAvatar)
        private val ivAvatar: ImageView = itemView.findViewById(R.id.ivFriendAvatar)
        private val viewActiveDot: View = itemView.findViewById(R.id.viewFriendActiveDot)
        private val layoutText: View = itemView.findViewById(R.id.layoutFriendText)
        private val tvName: TextView = itemView.findViewById(R.id.tvFriendName)
        private val tvSubtitle: TextView = itemView.findViewById(R.id.tvFriendSubtitle)
        private val btnMessage: ImageButton = itemView.findViewById(R.id.btnFriendMessage)
        private val btnMore: ImageButton = itemView.findViewById(R.id.btnFriendMore)

        fun bind(row: FriendRow) {
            val peer = row.peer
            val title = peer.displayTitle()
            tvAvatar.text = com.airhybrid.app.core.DisplayNameUtils.avatarInitial(title, peer.username)
            VerifiedBadgeHelper.bindNameWithBadge(tvName, title, row.role)

            ImageCacheHelper.loadFileAsync(
                imageView = ivAvatar,
                fallbackView = tvAvatar,
                filePath = peer.avatarPath,
                reqW = 128,
                reqH = 128
            )

            viewActiveDot.visibility = if (row.online) View.VISIBLE else View.GONE

            // Strict privacy: show ONLY @username / mutual friends / active state — NEVER Gmail or phone
            val parts = buildList {
                if (peer.username.isNotBlank()) add("@${peer.username}")
                if (row.mutualCount > 0) {
                    add("${row.mutualCount} mutual friend${if (row.mutualCount == 1) "" else "s"}")
                } else if (row.online) {
                    add("Active now")
                }
            }
            tvSubtitle.text = parts.joinToString(" • ").ifBlank { "Friend" }

            val openProfile = View.OnClickListener { onProfileClick(peer) }
            layoutAvatar.setOnClickListener(openProfile)
            layoutText.setOnClickListener(openProfile)
            tvName.setOnClickListener(openProfile)
            tvSubtitle.setOnClickListener(openProfile)

            btnMessage.setOnClickListener { onMessageClick(peer) }
            btnMore.setOnClickListener { onMoreClick(peer) }
        }
    }
}
