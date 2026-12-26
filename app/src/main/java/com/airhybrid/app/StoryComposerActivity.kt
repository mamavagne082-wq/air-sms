package com.airhybrid.app

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.airhybrid.app.core.AppStore
import com.airhybrid.app.core.MediaSaveHelper
import com.airhybrid.app.core.MusicCatalogClient
import com.airhybrid.app.core.StoryEntry
import com.airhybrid.app.ui.MusicPickerBottomSheet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Full-screen Instagram / Facebook-style 9:16 vertical Story composer.
 * Features photo/text toggle, font style switcher, gradient colors,
 * trending iTunes 15s/20s Music Stickers, Emoji Stickers, and Share to Story.
 */
class StoryComposerActivity : AppCompatActivity() {

    private lateinit var store: AppStore
    private lateinit var rootView: View
    private lateinit var ivImage: ImageView
    private lateinit var etText: EditText
    private lateinit var layoutMusicSticker: View
    private lateinit var ivMusicArt: ImageView
    private lateinit var tvMusicSticker: TextView
    private lateinit var tvEmojiSticker: TextView

    private val bgColors = listOf("#103529", "#1E3A8A", "#6B21A8", "#9F1239", "#0F172A", "#0E7490")
    private var bgIdx = 0
    private var fontIdx = 0
    private var savedPhotoPath = ""
    private var selectedMusicTitle = ""
    private var selectedMusicArtist = ""
    private var selectedArtworkUrl = ""
    private var selectedPreviewUrl = ""
    private var clipStartMs = 0
    private var clipDurationMs = 15_000
    private var selectedEmojiSticker = ""

    private val photoPickerLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@runCatching null
                    val compressed = MediaSaveHelper.compressImageForOffline(bytes, 1080, 74)
                    store.saveOwnMediaFile("story_${System.currentTimeMillis()}.jpg", compressed)
                }.getOrNull()
            }
            if (saved != null) {
                savedPhotoPath = saved.absolutePath
                val bmp = runCatching { BitmapFactory.decodeFile(saved.absolutePath) }.getOrNull()
                if (bmp != null) {
                    ivImage.setImageBitmap(bmp)
                    ivImage.visibility = View.VISIBLE
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_story_composer)
        store = AppStore.getInstance(this)

        rootView = findViewById(R.id.rootStoryComposer)
        ivImage = findViewById(R.id.ivStoryCompImage)
        etText = findViewById(R.id.etStoryCompText)
        layoutMusicSticker = findViewById(R.id.layoutStoryCompMusicSticker)
        ivMusicArt = findViewById(R.id.ivStoryCompMusicArt)
        tvMusicSticker = findViewById(R.id.tvStoryCompMusicSticker)
        tvEmojiSticker = findViewById(R.id.tvStoryCompEmojiSticker)
        rootView.setBackgroundColor(Color.parseColor(bgColors[bgIdx]))

        findViewById<View>(R.id.btnStoryCompClose).setOnClickListener { finish() }
        findViewById<View>(R.id.btnStoryColor).setOnClickListener {
            bgIdx = (bgIdx + 1) % bgColors.size
            rootView.setBackgroundColor(Color.parseColor(bgColors[bgIdx]))
        }
        findViewById<View>(R.id.btnStoryFont).setOnClickListener {
            fontIdx = (fontIdx + 1) % 3
            when (fontIdx) {
                0 -> { etText.setTypeface(Typeface.DEFAULT, Typeface.BOLD); etText.textSize = 28f }
                1 -> { etText.setTypeface(Typeface.SERIF, Typeface.ITALIC); etText.textSize = 26f }
                else -> { etText.setTypeface(Typeface.MONOSPACE, Typeface.BOLD); etText.textSize = 22f }
            }
        }
        findViewById<View>(R.id.btnStoryMusic).setOnClickListener { openMusicPicker() }
        layoutMusicSticker.setOnClickListener { openMusicPicker() }
        findViewById<View>(R.id.btnStoryEmoji).setOnClickListener { showEmojiStickerPicker() }
        findViewById<View>(R.id.btnStoryPickPhoto).setOnClickListener {
            photoPickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        findViewById<View>(R.id.btnStoryPublish).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val text = etText.text?.toString()?.trim().orEmpty()
            if (text.isEmpty() && savedPhotoPath.isEmpty() && selectedEmojiSticker.isEmpty()) {
                Toast.makeText(this, "Add a photo, sticker, or type something for your story", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val fontName = when (fontIdx) { 1 -> "serif"; 2 -> "mono"; else -> "bold" }
            val story = StoryEntry(
                id = UUID.randomUUID().toString(),
                peerKey = store.username,
                authorName = store.displayName,
                authorUsername = store.username,
                text = text,
                bgColorHex = bgColors[bgIdx],
                imagePath = savedPhotoPath,
                isMine = true,
                musicTitle = selectedMusicTitle,
                musicArtist = selectedMusicArtist,
                fontStyle = fontName,
                musicArtworkUrl = selectedArtworkUrl,
                musicPreviewUrl = selectedPreviewUrl,
                clipStartMs = clipStartMs,
                clipDurationMs = clipDurationMs,
                emojiSticker = selectedEmojiSticker
            )
            store.upsertStory(story)
            setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_STORY_JSON, story.toJson().toString()))
            Toast.makeText(this, "Story shared for 24h", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun openMusicPicker() {
        MusicPickerBottomSheet(this, lifecycleScope) { clip ->
            if (clip == null) {
                selectedMusicTitle = ""
                selectedMusicArtist = ""
                selectedArtworkUrl = ""
                selectedPreviewUrl = ""
                clipStartMs = 0
                clipDurationMs = 15_000
                layoutMusicSticker.visibility = View.GONE
            } else {
                selectedMusicTitle = clip.title
                selectedMusicArtist = clip.artist
                selectedArtworkUrl = clip.artworkUrl
                selectedPreviewUrl = clip.previewUrl
                clipStartMs = clip.clipStartMs
                clipDurationMs = clip.clipDurationMs
                layoutMusicSticker.visibility = View.VISIBLE
                tvMusicSticker.text = "♪ ${clip.title} • ${clip.artist} (${clip.clipDurationMs / 1000}s)"
                lifecycleScope.launch {
                    val bmp = MusicCatalogClient.loadArtwork(clip.artworkUrl)
                    if (bmp != null) ivMusicArt.setImageBitmap(bmp)
                }
            }
        }.show()
    }

    private fun showEmojiStickerPicker() {
        val emojis = arrayOf("🔥", "❤️", "😂", "✨", "😍", "🥳", "😎", "💯", "🎶", "🙏", "Remove sticker")
        AlertDialog.Builder(this)
            .setTitle("Add Emoji Sticker")
            .setItems(emojis) { _, idx ->
                selectedEmojiSticker = if (idx == emojis.lastIndex) "" else emojis[idx]
                if (selectedEmojiSticker.isNotBlank()) {
                    tvEmojiSticker.text = selectedEmojiSticker
                    tvEmojiSticker.visibility = View.VISIBLE
                } else {
                    tvEmojiSticker.visibility = View.GONE
                }
            }
            .show()
    }

    companion object {
        const val EXTRA_STORY_JSON = "story_json"
    }
}
