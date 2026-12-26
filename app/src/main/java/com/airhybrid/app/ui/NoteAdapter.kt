package com.airhybrid.app.ui

import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.airhybrid.app.R
import com.airhybrid.app.core.NoteEntry
import java.io.File

class NoteAdapter(
    private val onMyNoteClick: () -> Unit,
    private val onPeerNoteClick: (NoteEntry) -> Unit
) : RecyclerView.Adapter<NoteAdapter.NoteVH>() {

    private val items = mutableListOf<NoteEntry>()
    private var myDisplayName: String = "You"
    private var myEmoji: String = ""
    private var myAvatarPath: String = ""
    private var myNoteText: String = ""

    fun submit(
        myName: String,
        myEmojiStatus: String,
        myAvatar: String,
        myNote: NoteEntry?,
        otherNotes: List<NoteEntry>
    ) {
        myDisplayName = myName
        myEmoji = myEmojiStatus
        myAvatarPath = myAvatar
        myNoteText = myNote?.text.orEmpty()
        items.clear()
        items.addAll(otherNotes)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): NoteVH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_note_bubble, parent, false)
        return NoteVH(v)
    }

    override fun getItemCount(): Int = 1 + items.size

    override fun onBindViewHolder(holder: NoteVH, position: Int) {
        if (position == 0) {
            holder.bindMine()
        } else {
            holder.bindPeer(items[position - 1])
        }
    }

    inner class NoteVH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvBubble: TextView = itemView.findViewById(R.id.tvNoteBubble)
        private val tvAvatar: TextView = itemView.findViewById(R.id.tvNoteAvatar)
        private val ivAvatar: ImageView = itemView.findViewById(R.id.ivNoteAvatar)
        private val tvBadge: TextView = itemView.findViewById(R.id.tvNoteBadge)
        private val tvName: TextView = itemView.findViewById(R.id.tvNoteName)

        fun bindMine() {
            tvBubble.text = myNoteText.ifBlank { "Note…" }
            tvName.text = "Your Note"
            tvBadge.text = myEmoji.ifBlank { "+" }
            bindAvatar(myDisplayName, myAvatarPath)
            itemView.setOnClickListener { onMyNoteClick() }
        }

        fun bindPeer(note: NoteEntry) {
            tvBubble.text = note.text
            tvName.text = note.authorName.substringBefore(" ")
            tvBadge.text = note.emojiStatus.ifBlank { "●" }
            bindAvatar(note.authorName, note.avatarPath)
            itemView.setOnClickListener { onPeerNoteClick(note) }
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
