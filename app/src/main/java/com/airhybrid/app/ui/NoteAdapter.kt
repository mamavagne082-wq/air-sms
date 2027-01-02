package com.airhybrid.app.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.airhybrid.app.R
import com.airhybrid.app.core.ImageCacheHelper
import com.airhybrid.app.core.NoteEntry
import com.airhybrid.app.core.Peer
import com.airhybrid.app.core.RouteMode
import com.airhybrid.app.core.StoryEntry

/**
 * Messenger-style horizontal top strip on Chats screen with DiffUtil + cached async avatars.
 */
class NoteAdapter(
    private val onMyNoteBubbleClick: () -> Unit,
    private val onMyStoryAvatarClick: () -> Unit,
    private val onPeerStoryOrNoteClick: (Peer, StoryEntry?, NoteEntry?, Boolean) -> Unit
) : RecyclerView.Adapter<NoteAdapter.NoteVH>() {

    data class StripFriend(
        val peer: Peer,
        val story: StoryEntry?,
        val note: NoteEntry?
    )

    sealed class StripRow {
        data class Mine(
            val online: Boolean,
            val displayName: String,
            val emoji: String,
            val avatarPath: String,
            val noteText: String,
            val hasStory: Boolean
        ) : StripRow()

        data class Friend(val item: StripFriend) : StripRow()
    }

    private val rows = mutableListOf<StripRow>()

    fun submit(
        online: Boolean,
        myName: String,
        myEmojiStatus: String,
        myAvatar: String,
        myNote: NoteEntry?,
        myStory: StoryEntry?,
        activeFriends: List<Peer>,
        otherNotes: List<NoteEntry>,
        otherStories: List<StoryEntry>
    ) {
        val next = mutableListOf<StripRow>()
        next.add(
            StripRow.Mine(
                online = online,
                displayName = myName,
                emoji = myEmojiStatus,
                avatarPath = myAvatar,
                noteText = if (online) myNote?.text.orEmpty() else "",
                hasStory = online && myStory != null
            )
        )
        if (online) {
            activeFriends.map { p ->
                val ck = p.canonicalConversationKey()
                val st = otherStories.firstOrNull { it.peerKey == ck }
                val nt = otherNotes.firstOrNull { it.peerKey == ck }
                StripFriend(p, st, nt)
            }.sortedWith(
                compareByDescending<StripFriend> { it.peer.route == RouteMode.ONLINE }
                    .thenByDescending { it.story != null }
                    .thenByDescending { it.note != null }
                    .thenByDescending { it.peer.lastSeen }
            ).forEach { next.add(StripRow.Friend(it)) }
        }

        val old = rows.toList()
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = old.size
            override fun getNewListSize(): Int = next.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean {
                val o = old[oldPos]
                val n = next[newPos]
                return when {
                    o is StripRow.Mine && n is StripRow.Mine -> true
                    o is StripRow.Friend && n is StripRow.Friend ->
                        o.item.peer.canonicalConversationKey() == n.item.peer.canonicalConversationKey()
                    else -> false
                }
            }

            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean = old[oldPos] == next[newPos]
        })
        rows.clear()
        rows.addAll(next)
        diff.dispatchUpdatesTo(this)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): NoteVH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_note_bubble, parent, false)
        return NoteVH(v)
    }

    override fun getItemCount(): Int = rows.size

    override fun onBindViewHolder(holder: NoteVH, position: Int) {
        when (val row = rows[position]) {
            is StripRow.Mine -> holder.bindMine(row)
            is StripRow.Friend -> holder.bindFriend(row.item)
        }
    }

    inner class NoteVH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvBubble: TextView = itemView.findViewById(R.id.tvNoteBubble)
        private val frameAvatar: View = itemView.findViewById(R.id.frameNoteAvatar)
        private val ringView: View = itemView.findViewById(R.id.viewStoryRing)
        private val tvAvatar: TextView = itemView.findViewById(R.id.tvNoteAvatar)
        private val ivAvatar: ImageView = itemView.findViewById(R.id.ivNoteAvatar)
        private val tvBadge: TextView = itemView.findViewById(R.id.tvNoteBadge)
        private val tvName: TextView = itemView.findViewById(R.id.tvNoteName)

        fun bindMine(m: StripRow.Mine) {
            tvBubble.visibility = View.VISIBLE
            tvBubble.text = m.noteText.ifBlank { if (m.online) "Note…" else "Offline" }
            tvBubble.alpha = if (m.noteText.isNotBlank()) 1f else 0.78f
            tvName.text = "Your story"
            tvBadge.visibility = if (m.hasStory) View.GONE else View.VISIBLE
            tvBadge.text = "+"
            tvBadge.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#25D366"))
            tvBadge.setTextColor(Color.parseColor("#0B141A"))
            ringView.backgroundTintList = ColorStateList.valueOf(
                Color.parseColor(if (m.hasStory) "#25D366" else "#2A3942")
            )
            bindAvatar(m.displayName, m.avatarPath)

            tvBubble.setOnClickListener { onMyNoteBubbleClick() }
            frameAvatar.setOnClickListener { onMyStoryAvatarClick() }
            tvName.setOnClickListener { onMyStoryAvatarClick() }
            itemView.setOnClickListener { onMyStoryAvatarClick() }
        }

        fun bindFriend(item: StripFriend) {
            val p = item.peer
            val hasNote = item.note != null
            val hasStory = item.story != null
            tvBubble.text = item.note?.text.orEmpty()
            tvBubble.visibility = if (hasNote) View.VISIBLE else View.INVISIBLE
            val displayLabel = p.displayTitle()
            tvName.text = displayLabel.substringBefore(" ")

            val onlineNow = p.route == RouteMode.ONLINE
            if (onlineNow) {
                tvBadge.visibility = View.VISIBLE
                tvBadge.text = ""
                tvBadge.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(itemView.context, R.color.status_online)
                )
            } else {
                val mins = ((System.currentTimeMillis() - p.lastSeen) / 60_000L).coerceAtLeast(1)
                if (mins < 60 && p.lastSeen > 0L) {
                    tvBadge.visibility = View.VISIBLE
                    tvBadge.text = "${mins}m"
                    tvBadge.setTextColor(Color.WHITE)
                    tvBadge.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#1F2C34"))
                } else {
                    tvBadge.visibility = View.GONE
                }
            }

            ringView.backgroundTintList = ColorStateList.valueOf(
                Color.parseColor(if (hasStory) "#25D366" else "#00000000")
            )
            bindAvatar(displayLabel, p.avatarPath, p.username)

            tvBubble.setOnClickListener {
                if (hasNote) onPeerStoryOrNoteClick(p, item.story, item.note, true)
                else onPeerStoryOrNoteClick(p, item.story, item.note, false)
            }
            frameAvatar.setOnClickListener { onPeerStoryOrNoteClick(p, item.story, item.note, false) }
            tvName.setOnClickListener { onPeerStoryOrNoteClick(p, item.story, item.note, false) }
            itemView.setOnClickListener { onPeerStoryOrNoteClick(p, item.story, item.note, false) }
        }

        private fun bindAvatar(name: String, path: String, fallbackUsername: String = "") {
            tvAvatar.text = com.airhybrid.app.core.DisplayNameUtils.avatarInitial(name, fallbackUsername)
            ImageCacheHelper.loadFileAsync(
                imageView = ivAvatar,
                fallbackView = tvAvatar,
                filePath = path,
                reqW = 128,
                reqH = 128
            )
        }
    }
}
