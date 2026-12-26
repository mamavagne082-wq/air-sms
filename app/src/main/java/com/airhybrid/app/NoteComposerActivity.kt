package com.airhybrid.app

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.airhybrid.app.core.AppStore
import com.airhybrid.app.core.NoteEntry
import com.airhybrid.app.ui.MusicPickerBottomSheet
import java.util.UUID

/**
 * Full-screen Instagram / Messenger-style `New note` composer.
 * Supports up to 200 chars (~40-60 words), live character/word counter,
 * active note reactions list, edit/delete, and online iTunes 15s/20s clip picker.
 */
class NoteComposerActivity : AppCompatActivity() {

    private lateinit var store: AppStore
    private lateinit var etNote: EditText
    private lateinit var tvMusicChip: TextView
    private lateinit var tvCharCount: TextView

    private var selectedMusicTitle = ""
    private var selectedMusicArtist = ""
    private var selectedArtworkUrl = ""
    private var selectedPreviewUrl = ""
    private var clipStartMs = 0
    private var clipDurationMs = 15_000

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_note_composer)
        store = AppStore.getInstance(this)

        etNote = findViewById(R.id.etNoteComposer)
        tvMusicChip = findViewById(R.id.tvNoteMusicChip)
        tvCharCount = findViewById(R.id.tvNoteCharCount)
        val tvAvatar = findViewById<TextView>(R.id.tvNoteCompAvatar)
        val ivAvatar = findViewById<ImageView>(R.id.ivNoteCompAvatar)
        val btnDelete = findViewById<View>(R.id.btnNoteDelete)
        val layoutReactions = findViewById<View>(R.id.layoutNoteReactions)
        val tvReactionsList = findViewById<TextView>(R.id.tvNoteReactionsList)

        tvAvatar.text = store.displayName.firstOrNull()?.uppercaseChar()?.toString() ?: "A"
        val avatarFile = store.getProfileAvatarFile()
        if (avatarFile.exists() && avatarFile.length() > 0L) {
            val bmp = runCatching { BitmapFactory.decodeFile(avatarFile.absolutePath) }.getOrNull()
            if (bmp != null) {
                ivAvatar.setImageBitmap(bmp)
                ivAvatar.visibility = View.VISIBLE
                tvAvatar.visibility = View.GONE
            }
        }

        // Pre-fill existing active note & show its reactions if any
        val existing = store.getActiveNotes().firstOrNull { it.isMine }
        if (existing != null) {
            etNote.setText(existing.text)
            etNote.setSelection(existing.text.length)
            selectedMusicTitle = existing.musicTitle
            selectedMusicArtist = existing.musicArtist
            selectedArtworkUrl = existing.musicArtworkUrl
            selectedPreviewUrl = existing.musicPreviewUrl
            clipStartMs = existing.clipStartMs
            clipDurationMs = existing.clipDurationMs
            renderMusicChip()
            btnDelete.visibility = View.VISIBLE
            layoutReactions.visibility = View.VISIBLE
            tvReactionsList.text = if (existing.reactions.isEmpty()) {
                "No reactions yet — friends can react or reply to your 24h note."
            } else {
                existing.reactions.joinToString("\n")
            }
        }

        updateCounter(etNote.text?.toString().orEmpty())
        etNote.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                updateCounter(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        findViewById<View>(R.id.btnNoteClose).setOnClickListener { finish() }
        findViewById<View>(R.id.btnNoteAddMusic).setOnClickListener {
            MusicPickerBottomSheet(this, lifecycleScope) { clip ->
                if (clip == null) {
                    selectedMusicTitle = ""
                    selectedMusicArtist = ""
                    selectedArtworkUrl = ""
                    selectedPreviewUrl = ""
                    clipStartMs = 0
                    clipDurationMs = 15_000
                } else {
                    selectedMusicTitle = clip.title
                    selectedMusicArtist = clip.artist
                    selectedArtworkUrl = clip.artworkUrl
                    selectedPreviewUrl = clip.previewUrl
                    clipStartMs = clip.clipStartMs
                    clipDurationMs = clip.clipDurationMs
                }
                renderMusicChip()
            }.show()
        }
        btnDelete.setOnClickListener {
            store.deleteMyNote()
            Toast.makeText(this, "Note deleted", Toast.LENGTH_SHORT).show()
            setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_NOTE_DELETED, true))
            finish()
        }
        findViewById<View>(R.id.btnNoteShare).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val text = etNote.text?.toString()?.trim().orEmpty()
            if (text.isEmpty() && selectedMusicTitle.isEmpty()) {
                Toast.makeText(this, "Write a note or add music first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val note = NoteEntry(
                id = UUID.randomUUID().toString(),
                peerKey = store.username,
                authorName = store.displayName,
                authorUsername = store.username,
                emojiStatus = store.emojiStatus,
                text = text.ifBlank { "Listening to $selectedMusicTitle" },
                avatarPath = store.profileAvatarPath,
                isMine = true,
                musicTitle = selectedMusicTitle,
                musicArtist = selectedMusicArtist,
                musicArtworkUrl = selectedArtworkUrl,
                musicPreviewUrl = selectedPreviewUrl,
                clipStartMs = clipStartMs,
                clipDurationMs = clipDurationMs,
                reactions = existing?.reactions.orEmpty()
            )
            store.upsertNote(note)
            setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_NOTE_JSON, note.toJson().toString()))
            Toast.makeText(this, "Note shared for 24h", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun updateCounter(raw: String) {
        val words = if (raw.isBlank()) 0 else raw.trim().split(Regex("\\s+")).size
        tvCharCount.text = "${raw.length}/200 • $words word${if (words == 1) "" else "s"}"
    }

    private fun renderMusicChip() {
        if (selectedMusicTitle.isNotBlank()) {
            val sec = (clipDurationMs / 1000).coerceIn(15, 20)
            tvMusicChip.visibility = View.VISIBLE
            tvMusicChip.text = "♪ $selectedMusicTitle • $selectedMusicArtist (${sec}s)"
        } else {
            tvMusicChip.visibility = View.GONE
        }
    }

    companion object {
        const val EXTRA_NOTE_JSON = "note_json"
        const val EXTRA_NOTE_DELETED = "note_deleted"
    }
}
