package com.airhybrid.app.ui

import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.airhybrid.app.R
import com.airhybrid.app.core.Peer
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class PeerAdapter(
    private val onClick: (Peer) -> Unit,
    private val onLongClick: (Peer) -> Unit
) : RecyclerView.Adapter<PeerAdapter.PeerViewHolder>() {

    private val items = mutableListOf<Peer>()
    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dateFormat = SimpleDateFormat("MM/dd/yy", Locale.getDefault())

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
        private val ivAvatar: ImageView = itemView.findViewById(R.id.ivPeerAvatar)
        private val name: TextView = itemView.findViewById(R.id.tvPeerName)
        private val time: TextView = itemView.findViewById(R.id.tvPeerTime)
        private val tick: ImageView = itemView.findViewById(R.id.ivPeerTick)
        private val subtitle: TextView = itemView.findViewById(R.id.tvPeerSubtitle)
        private val dot: View = itemView.findViewById(R.id.viewPeerDot)
        private val unread: TextView = itemView.findViewById(R.id.tvPeerUnread)

        fun bind(peer: Peer) {
            val ctx = itemView.context
            val displayName = peer.displayTitle()
            avatar.text = displayName.firstOrNull()?.uppercaseChar()?.toString() ?: "?"
            name.text = displayName

            // Render synced peer DP photo if available
            val avatarFile = peer.avatarPath.takeIf { it.isNotBlank() }?.let { File(it) }
            if (avatarFile != null && avatarFile.exists() && avatarFile.length() > 0L) {
                val bmp = runCatching { BitmapFactory.decodeFile(avatarFile.absolutePath) }.getOrNull()
                if (bmp != null) {
                    ivAvatar.setImageBitmap(bmp)
                    ivAvatar.visibility = View.VISIBLE
                    avatar.visibility = View.GONE
                } else {
                    ivAvatar.visibility = View.GONE
                    avatar.visibility = View.VISIBLE
                }
            } else {
                ivAvatar.visibility = View.GONE
                avatar.visibility = View.VISIBLE
            }

            val colorRes = if (peer.isBlocked) R.color.status_danger else ThemeManager.routeColorRes(peer.route)
            dot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, colorRes))

            val ts = maxOf(peer.lastMessageTime, peer.lastSeen)
            time.text = if (ts > 0L) {
                val now = System.currentTimeMillis()
                if (now - ts < 24 * 60 * 60 * 1000L) timeFormat.format(Date(ts))
                else dateFormat.format(Date(ts))
            } else ""

            val showTick = peer.lastMessageOutgoing && peer.lastMessagePreview.isNotBlank() && !peer.isBlocked
            tick.visibility = if (showTick) View.VISIBLE else View.GONE
            if (showTick) {
                val tickColor = if (peer.lastMessageDelivered) R.color.wa_blue_tick else R.color.wa_text_secondary
                tick.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, tickColor))
            }

            subtitle.text = when {
                peer.isBlocked -> "Blocked"
                !peer.isAccepted -> "Tap to add contact"
                peer.lastMessagePreview.isNotBlank() -> peer.lastMessagePreview
                peer.username.isNotBlank() -> "@${peer.username}"
                peer.email.isNotBlank() -> peer.email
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

            itemView.alpha = if (peer.isBlocked) 0.55f else 1.0f
            itemView.setOnClickListener { onClick(peer) }
            itemView.setOnLongClickListener {
                onLongClick(peer)
                true
            }
        }
    }
}
