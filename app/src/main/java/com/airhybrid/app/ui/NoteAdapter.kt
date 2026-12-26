package com.airhybrid.app.ui

import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.airhybrid.app.R
import com.airhybrid.app.core.NoteEntry
import com.airhybrid.app.core.Peer
import com.airhybrid.app.core.RouteMode
import com.airhybrid.app.core.StoryEntry
import java.io.File

/**
 * Messenger-style horizontal top strip on Chats screen:
 * - First item (`Your story`): split tap targets!
 *   • Tapping `tvNoteBubble` (`Note…`) opens NoteComposerActivity directly (up to 200 chars, reactions, music).
 *   • Tapping circular avatar / `Your story` opens StoryViewerActivity (if story exists, with Activity + Add story)
 *     OR opens StoryComposerActivity directly (if no active story).
 * - Friend items (STRICTLY ONLINE ONLY): colored Story ring + floating Note bubble + green dot.
 *   • Tapping friend Note bubble opens Note view card with music playback + reactions.
 *   • Tapping friend Avatar / Name opens their Story (if active) or Note or Chat.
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

    private val friends = mutableListOf<StripFriend>()
    private var myDisplayName: String = "You"
    private var myEmoji: String = ""
    private var myAvatarPath: String = ""
    private var myNoteText: String = ""
    private var myHasStory: Boolean = false
    private var isOnlineMode: Boolean = false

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
        isOnlineMode = online
        myDisplayName = myName
        myEmoji = myEmojiStatus
        myAvatarPath = myAvatar
        myNoteText = if (online) myNote?.text.orEmpty() else ""
        myHasStory = online && myStory != null

        friends.clear()
        if (online) {
            val mapped = activeFriends.map { p ->
                val ck = p.canonicalConversationKey()
                val st = otherStories.firstOrNull { it.peerKey == ck }
                val nt = otherNotes.firstOrNull { it.peerKey == ck }
                StripFriend(p, st, nt)
            }.sortedWith(
                compareByDescending<StripFriend> { it.peer.route == RouteMode.ONLINE }
                    .thenByDescending { it.story != null }
                    .thenByDescending { it.note != null }
                    .thenByDescending { it.peer.lastSeen }
            )
            friends.addAll(mapped)
        }
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): NoteVH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_note_bubble, parent, false)
        return NoteVH(v)
    }

    override fun getItemCount(): Int = 1 + friends.size

    override fun onBindViewHolder(holder: NoteVH, position: Int) {
        if (position == 0) holder.bindMine() else holder.bindFriend(friends[position - 1])
    }

    inner class NoteVH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvBubble: TextView = itemView.findViewById(R.id.tvNoteBubble)
        private val frameAvatar: View = itemView.findViewById(R.id.frameNoteAvatar)
        private val ringView: View = itemView.findViewById(R.id.viewStoryRing)
        private val tvAvatar: TextView = itemView.findViewById(R.id.tvNoteAvatar)
        private val ivAvatar: ImageView = itemView.findViewById(R.id.ivNoteAvatar)
        private val tvBadge: TextView = itemView.findViewById(R.id.tvNoteBadge)
        private val tvName: TextView = itemView.findViewById(R.id.tvNoteName)

        fun bindMine() {
            tvBubble.visibility = View.VISIBLE
            tvBubble.text = myNoteText.ifBlank { if (isOnlineMode) "Note…" else "Offline" }
            tvBubble.alpha = if (myNoteText.isNotBlank()) 1f else 0.78f
            tvName.text = "Your story"
            tvBadge.visibility = if (myHasStory) View.GONE else View.VISIBLE
            tvBadge.text = "+"
            tvBadge.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#25D366"))
            tvBadge.setTextColor(Color.parseColor("#0B141A"))
            ringView.backgroundTintList = ColorStateList.valueOf(
                Color.parseColor(if (myHasStory) "#25D366" else "#2A3942")
            )
            bindAvatar(myDisplayName, myAvatarPath)

            // Split tap targets matching Facebook Messenger UX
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
            tvName.text = p.displayTitle().substringBefore(" ")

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
            bindAvatar(p.displayTitle(), p.avatarPath)

            tvBubble.setOnClickListener {
                if (hasNote) onPeerStoryOrNoteClick(p, item.story, item.note, true)
                else onPeerStoryOrNoteClick(p, item.story, item.note, false)
            }
            frameAvatar.setOnClickListener { onPeerStoryOrNoteClick(p, item.story, item.note, false) }
            tvName.setOnClickListener { onPeerStoryOrNoteClick(p, item.story, item.note, false) }
            itemView.setOnClickListener { onPeerStoryOrNoteClick(p, item.story, item.note, false) }
        }

        private fun bindAvatar(name: String, path: String) {
            tvAvatar.text = name.firstOrNull()?.uppercaseChar()?.toString() ?: "A"
            val f = path.takeIf { it.isNotBlank() }?.let { File(it) }
            if (f != null && f.exists() && f.length() > 0L) {
                val bmp = runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
                if (bmp != null) {
                    ivAvatar.setImageBitmap(bmp)
                    ivAvatar.visibility = View.VISIBLE
                    tvAvatar.visibility = View.GONE
                    return
                }
            }
            ivAvatar.visibility = View.GONE
            tvAvatar.visibility = View.VISIBLE
        }
    }
}
