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
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.airhybrid.app.core.AppStore
import com.airhybrid.app.core.NoteEntry
import java.io.File
import java.util.UUID

/**
 * Full-screen Instagram / Messenger-style `New note` composer (replaces plain dialog).
 * Includes live floating thought-bubble preview above the user's avatar + local `Add music` tag picker.
 */
class NoteComposerActivity : AppCompatActivity() {

    private lateinit var store: AppStore
    private lateinit var etNote: EditText
    private lateinit var tvMusicChip: TextView
    private lateinit var tvCharCount: TextView
    private var selectedMusicTitle = ""
    private var selectedMusicArtist = ""
    private var selectedMusicUri = ""

    private val audioPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val fileName = runCatching {
                contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (c.moveToFirst() && idx >= 0) c.getString(idx) else null
                }
            }.getOrNull().orEmpty().substringBeforeLast(".").take(26).ifBlank { "Selected track" }
            selectedMusicTitle = fileName
            selectedMusicArtist = "Local Audio"
            selectedMusicUri = uri.toString()
            renderMusicChip()
        }
    }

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

        // Pre-fill existing active note if any
        val existing = store.getActiveNotes().firstOrNull { it.isMine }
        if (existing != null) {
            etNote.setText(existing.text)
            etNote.setSelection(existing.text.length)
            selectedMusicTitle = existing.musicTitle
            selectedMusicArtist = existing.musicArtist
            selectedMusicUri = existing.musicUri
            renderMusicChip()
            btnDelete.visibility = View.VISIBLE
        }

        tvCharCount.text = "${etNote.text.length}/60"
        etNote.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                tvCharCount.text = "${s?.length ?: 0}/60"
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        findViewById<View>(R.id.btnNoteClose).setOnClickListener { finish() }
        findViewById<View>(R.id.btnNoteAddMusic).setOnClickListener { showMusicPicker() }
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
                musicUri = selectedMusicUri
            )
            store.upsertNote(note)
            setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_NOTE_JSON, note.toJson().toString()))
            Toast.makeText(this, "Note shared for 24h", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun showMusicPicker() {
        val options = arrayOf(
            "🎧 Pick audio file from phone",
            "🎶 Midnight Lo-Fi — Chill Beats",
            "🎶 Acoustic Breeze — Studio",
            "🎶 City Lights — Synthwave",
            "Remove music"
        )
        AlertDialog.Builder(this)
            .setTitle("Add music to Note")
            .setItems(options) { _, idx ->
                when (idx) {
                    0 -> runCatching { audioPickerLauncher.launch(arrayOf("audio/*")) }
                    1 -> { selectedMusicTitle = "Midnight Lo-Fi"; selectedMusicArtist = "Chill Beats"; renderMusicChip() }
                    2 -> { selectedMusicTitle = "Acoustic Breeze"; selectedMusicArtist = "Studio"; renderMusicChip() }
                    3 -> { selectedMusicTitle = "City Lights"; selectedMusicArtist = "Synthwave"; renderMusicChip() }
                    4 -> { selectedMusicTitle = ""; selectedMusicArtist = ""; selectedMusicUri = ""; renderMusicChip() }
                }
            }
            .show()
    }

    private fun renderMusicChip() {
        if (selectedMusicTitle.isNotBlank()) {
            tvMusicChip.visibility = View.VISIBLE
            tvMusicChip.text = "♪ $selectedMusicTitle${if (selectedMusicArtist.isNotBlank()) " • $selectedMusicArtist" else ""}"
        } else {
            tvMusicChip.visibility = View.GONE
        }
    }

    companion object {
        const val EXTRA_NOTE_JSON = "note_json"
        const val EXTRA_NOTE_DELETED = "note_deleted"
    }
}
