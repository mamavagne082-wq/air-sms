package com.airhybrid.app.ui

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.airhybrid.app.R
import com.airhybrid.app.core.AppStore
import com.airhybrid.app.core.ImageCacheHelper
import com.airhybrid.app.core.Peer
import com.airhybrid.app.core.StaffRole
import com.airhybrid.app.core.StoryEntry
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class PeerAdapter(
    private val onClick: (Peer) -> Unit,
    private val onLongClick: (Peer) -> Unit,
    private val onAvatarClick: (Peer) -> Unit = onClick,
    private val staffRoleForPeer: (Peer) -> StaffRole = { StaffRole.USER }
) : RecyclerView.Adapter<PeerAdapter.PeerViewHolder>() {

    private data class PeerRow(
        val peer: Peer,
        val hasStory: Boolean,
        val presenceOnline: Boolean?,
        val staffRole: StaffRole
    )

    private val items = mutableListOf<PeerRow>()
    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dateFormat = SimpleDateFormat("MM/dd/yy", Locale.getDefault())

    companion object {
        private const val PAYLOAD_STATUS_ONLY = "status_only"
    }

    fun submitList(
        peers: List<Peer>,
        online: Boolean = false,
        storiesByKey: Map<String, StoryEntry> = emptyMap(),
        presenceByKey: Map<String, Boolean> = emptyMap()
    ) {
        val sortedPeers = peers.sortedWith(AppStore.CHAT_LIST_COMPARATOR)
        val next = sortedPeers.map { p ->
            val key = p.canonicalConversationKey()
            val hasStory = online && storiesByKey.containsKey(key)
            val explicitOnline = presenceByKey[key]
                ?: presenceByKey[p.username.trim().lowercase().removePrefix("@")]
                ?: presenceByKey[p.userId.trim().lowercase()]
                ?: presenceByKey[p.id.trim().lowercase()]
            PeerRow(p, hasStory, explicitOnline, if (p.isGroup) StaffRole.USER else staffRoleForPeer(p))
        }
        val old = items.toList()
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = old.size
            override fun getNewListSize(): Int = next.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                old[oldPos].peer.canonicalConversationKey() == next[newPos].peer.canonicalConversationKey()
            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                old[oldPos] == next[newPos]
            override fun getChangePayload(oldPos: Int, newPos: Int): Any? {
                val o = old[oldPos]
                val n = next[newPos]
                val sameIdentityAndText = o.peer.displayTitle() == n.peer.displayTitle() &&
                    o.peer.avatarPath == n.peer.avatarPath &&
                    o.peer.isPinned == n.peer.isPinned &&
                    o.peer.emojiStatus == n.peer.emojiStatus &&
                    o.staffRole == n.staffRole
                return if (sameIdentityAndText) PAYLOAD_STATUS_ONLY else null
            }
        })
        items.clear()
        items.addAll(next)
        diff.dispatchUpdatesTo(this)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PeerViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_peer, parent, false)
        return PeerViewHolder(view)
    }

    override fun onBindViewHolder(holder: PeerViewHolder, position: Int) {
        val row = items[position]
        holder.bind(row.peer, row.hasStory, row.presenceOnline, row.staffRole)
    }

    override fun onBindViewHolder(holder: PeerViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(PAYLOAD_STATUS_ONLY)) {
            val row = items[position]
            holder.bindStatusOnly(row.peer, row.hasStory, row.presenceOnline)
        } else {
            onBindViewHolder(holder, position)
        }
    }

    override fun getItemCount(): Int = items.size

    inner class PeerViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val avatarTapWrap: View = itemView.findViewById(R.id.layoutPeerAvatarTap)
        private val storyRing: View = itemView.findViewById(R.id.viewPeerStoryRing)
        private val avatar: TextView = itemView.findViewById(R.id.tvPeerAvatar)
        private val ivAvatar: ImageView = itemView.findViewById(R.id.ivPeerAvatar)
        private val name: TextView = itemView.findViewById(R.id.tvPeerName)
        private val time: TextView = itemView.findViewById(R.id.tvPeerTime)
        private val tick: ImageView = itemView.findViewById(R.id.ivPeerTick)
        private val subtitle: TextView = itemView.findViewById(R.id.tvPeerSubtitle)
        private val dot: View = itemView.findViewById(R.id.viewPeerDot)
        private val unread: TextView = itemView.findViewById(R.id.tvPeerUnread)

        fun bind(peer: Peer, hasStory: Boolean, presenceOnline: Boolean?, staffRole: StaffRole) {
            val ctx = itemView.context
            val displayName = peer.displayTitle()
            avatar.text = com.airhybrid.app.core.DisplayNameUtils.avatarInitial(displayName, peer.username)
            val pinBadge = if (peer.isPinned) "📌" else ""
            val suffix = listOf(pinBadge, peer.emojiStatus.trim()).filter { it.isNotEmpty() }.joinToString(" ")
            VerifiedBadgeHelper.bindNameWithBadge(
                textView = name,
                displayName = displayName,
                role = staffRole,
                suffixText = suffix
            )

            // Cached async downsampled DP load (zero main-thread decode stutter)
            ImageCacheHelper.loadFileAsync(
                imageView = ivAvatar,
                fallbackView = avatar,
                filePath = peer.avatarPath,
                reqW = 128,
                reqH = 128
            )

            bindStatusOnly(peer, hasStory, presenceOnline)

            itemView.alpha = if (peer.isBlocked) 0.55f else 1.0f
            avatarTapWrap.setOnClickListener { onAvatarClick(peer) }
            itemView.setOnClickListener { onClick(peer) }
            itemView.setOnLongClickListener {
                onLongClick(peer)
                true
            }
        }

        fun bindStatusOnly(peer: Peer, hasStory: Boolean, presenceOnline: Boolean?) {
            val ctx = itemView.context
            storyRing.visibility = if (hasStory) View.VISIBLE else View.GONE

            if (peer.isBlocked) {
                dot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.status_danger))
            } else if (presenceOnline == true) {
                dot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, ThemeManager.routeColorRes(com.airhybrid.app.core.RouteMode.ONLINE)))
            } else if (presenceOnline == false) {
                dot.backgroundTintList = ColorStateList.valueOf(android.graphics.Color.parseColor("#64748B"))
            } else {
                dot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, ThemeManager.routeColorRes(peer.route)))
            }

            // Show ONLY real last message timestamp (never lastSeen / presence timestamp).
            val ts = peer.lastMessageTime
            time.text = if (ts > 0L) {
                val now = System.currentTimeMillis()
                if (now - ts < 24 * 60 * 60 * 1000L) timeFormat.format(Date(ts))
                else dateFormat.format(Date(ts))
            } else ""

            val showTick = peer.lastMessageOutgoing && peer.lastMessagePreview.isNotBlank() && !peer.isBlocked
            MessageStatusTickHelper.bindTick(
                imageView = tick,
                status = peer.lastMessageStatus,
                isVisible = showTick
            )

            subtitle.text = when {
                peer.isBlocked -> "Blocked"
                !peer.isAccepted -> "Tap to send request"
                peer.lastMessagePreview.isNotBlank() -> peer.lastMessagePreview
                peer.username.isNotBlank() -> "@${peer.username}"
                peer.userId.isNotBlank() -> "ID: ${peer.userId}"
                else -> "Tap to chat"
            }

            if (peer.unreadCount > 0 && !peer.isBlocked) {
                unread.visibility = View.VISIBLE
                unread.text = if (peer.unreadCount > 99) "99+" else peer.unreadCount.toString()
                time.setTextColor(ContextCompat.getColor(ctx, R.color.wa_fab_green))
            } else {
                unread.visibility = View.GONE
                time.setTextColor(ContextCompat.getColor(ctx, R.color.wa_text_secondary))
            }
        }
    }
}
