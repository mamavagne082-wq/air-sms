package com.airhybrid.app.ui

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.airhybrid.app.R
import com.airhybrid.app.core.Peer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class PeerAdapter(
    private val onClick: (Peer) -> Unit,
    private val onLongClick: (Peer) -> Unit
) : RecyclerView.Adapter<PeerAdapter.PeerViewHolder>() {

    private val items = mutableListOf<Peer>()
    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())

    fun submitList(peers: List<Peer>) {
        items.clear()
        items.addAll(peers)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PeerViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_peer, parent, false)
        return PeerViewHolder(view)
    }

    override fun onBindViewHolder(holder: PeerViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class PeerViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val avatar: TextView = itemView.findViewById(R.id.tvPeerAvatar)
        private val name: TextView = itemView.findViewById(R.id.tvPeerName)
        private val time: TextView = itemView.findViewById(R.id.tvPeerTime)
        private val subtitle: TextView = itemView.findViewById(R.id.tvPeerSubtitle)
        private val dot: View = itemView.findViewById(R.id.viewPeerDot)
        private val unread: TextView = itemView.findViewById(R.id.tvPeerUnread)

        fun bind(peer: Peer) {
            val ctx = itemView.context
            val displayName = peer.name.ifBlank { peer.id.take(8) }
            avatar.text = displayName.firstOrNull()?.uppercaseChar()?.toString() ?: "?"
            name.text = displayName

            val colorRes = if (peer.isBlocked) R.color.status_danger else ThemeManager.routeColorRes(peer.route)
            dot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, colorRes))

            val ts = maxOf(peer.lastMessageTime, peer.lastSeen)
            time.text = if (ts > 0L) timeFormat.format(Date(ts)) else ""

            subtitle.text = when {
                peer.isBlocked -> "Blocked"
                peer.lastMessagePreview.isNotBlank() -> peer.lastMessagePreview
                peer.email.isNotBlank() -> peer.email
                else -> "Tap to chat"
            }

            if (peer.unreadCount > 0 && !peer.isBlocked) {
                unread.visibility = View.VISIBLE
                unread.text = if (peer.unreadCount > 99) "99+" else peer.unreadCount.toString()
            } else {
                unread.visibility = View.GONE
            }

            itemView.alpha = if (peer.isBlocked) 0.55f else 1.0f
            itemView.setOnClickListener { onClick(peer) }
            itemView.setOnLongClickListener {
                onLongClick(peer)
                true
            }
        }
    }
}
