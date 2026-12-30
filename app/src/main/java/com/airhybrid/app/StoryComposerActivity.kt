package com.airhybrid.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.airhybrid.app.core.AppStore
import com.airhybrid.app.core.ImageCacheHelper
import com.airhybrid.app.core.MediaSaveHelper
import com.airhybrid.app.core.MusicCatalogClient
import com.airhybrid.app.core.StoryEntry
import com.airhybrid.app.core.StoryFilterHelper
import com.airhybrid.app.ui.MusicPickerBottomSheet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Full Instagram-Style 9:16 Vertical Story Editor:
 * - 7 live ColorMatrix photo filters (`Normal`, `Warm`, `Cool`, `B&W`, `Vintage`, `Vivid`, `Moody Dark`).
 * - Draggable Music Sticker with 4 styles: Large Card -> Compact Pill -> Small Badge -> Hidden (Audio Only).
 * - Draggable `Aa` text (with highlight toggle) & draggable Emoji Stickers.
 * - Online iTunes 15s / 20s audio clip selection.
 */
class StoryComposerActivity : AppCompatActivity() {

    private lateinit var store: AppStore
    private lateinit var rootView: View
    private lateinit var ivImage: ImageView
    private lateinit var etText: EditText
    private lateinit var layoutMusicSticker: View
    private lateinit var ivMusicArt: ImageView
    private lateinit var tvMusicSticker: TextView
    private lateinit var tvAudioOnlyIndicator: TextView
    private lateinit var btnMusicStyle: TextView
    private lateinit var tvEmojiSticker: TextView
    private lateinit var scrollFilters: View
    private lateinit var containerFilters: LinearLayout

    private val bgColors = listOf("#103529", "#1E3A8A", "#6B21A8", "#9F1239", "#0F172A", "#0E7490")
    private val stickerStyles = listOf("large", "pill", "badge", "hidden")
    private var bgIdx = 0
    private var fontIdx = 0
    private var textHighlight = false
    private var filterName = "normal"
    private var musicStyleIdx = 1 // "pill" default
    private var musicPosX = -1f
    private var musicPosY = -1f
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
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@runCatching null
                    val compressed = MediaSaveHelper.compressStoryImage(bytes, 1080, 75)
                    val saved = store.saveOwnMediaFile("story_${System.currentTimeMillis()}.webp", compressed)
                    val bmp = ImageCacheHelper.decodeSampledFile(saved.absolutePath, 1080, 1920)
                    saved.absolutePath to bmp
                }.getOrNull()
            }
            if (result != null) {
                savedPhotoPath = result.first
                val bmp = result.second
                if (bmp != null) {
                    ivImage.setImageBitmap(bmp)
                    ivImage.visibility = View.VISIBLE
                    scrollFilters.visibility = View.VISIBLE
                    applyPhotoFilter(filterName)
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
        tvAudioOnlyIndicator = findViewById(R.id.tvStoryAudioOnlyIndicator)
        btnMusicStyle = findViewById(R.id.btnStoryMusicStyle)
        tvEmojiSticker = findViewById(R.id.tvStoryCompEmojiSticker)
        scrollFilters = findViewById(R.id.scrollStoryFilters)
        containerFilters = findViewById(R.id.containerStoryFilters)

        rootView.setBackgroundColor(Color.parseColor(bgColors[bgIdx]))
        setupFilterChips()
        makeDraggable(layoutMusicSticker, saveFractions = true)
        makeDraggable(tvEmojiSticker, saveFractions = false)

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
        findViewById<View>(R.id.btnStoryTextBg).setOnClickListener {
            textHighlight = !textHighlight
            if (textHighlight) {
                etText.setBackgroundResource(R.drawable.bg_call_controls)
            } else {
                etText.background = null
            }
        }
        findViewById<View>(R.id.btnStoryMusic).setOnClickListener { openMusicPicker() }
        btnMusicStyle.setOnClickListener { cycleMusicStickerStyle() }
        tvAudioOnlyIndicator.setOnClickListener { cycleMusicStickerStyle() }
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
                emojiSticker = selectedEmojiSticker,
                filterName = filterName,
                musicStyle = stickerStyles[musicStyleIdx],
                musicPosX = musicPosX,
                musicPosY = musicPosY,
                textHighlight = textHighlight
            )
            store.upsertStory(story)
            setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_STORY_JSON, story.toJson().toString()))
            Toast.makeText(this, "Story shared for 24h", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun setupFilterChips() {
        containerFilters.removeAllViews()
        StoryFilterHelper.FILTERS.forEach { f ->
            val chip = TextView(this).apply {
                text = f.label
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(if (f.id == filterName) Color.parseColor("#0B141A") else Color.WHITE)
                setBackgroundResource(if (f.id == filterName) R.drawable.bg_chip_active else R.drawable.bg_call_controls)
                if (f.id == filterName) backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#25D366"))
                setPadding(28, 12, 28, 12)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, 14, 0) }
                setOnClickListener {
                    filterName = f.id
                    applyPhotoFilter(f.id)
                    setupFilterChips()
                }
            }
            containerFilters.addView(chip)
        }
    }

    private fun applyPhotoFilter(id: String) {
        ivImage.colorFilter = StoryFilterHelper.colorFilterFor(id)
    }

    private fun cycleMusicStickerStyle() {
        if (selectedMusicTitle.isBlank()) return
        musicStyleIdx = (musicStyleIdx + 1) % stickerStyles.size
        renderMusicSticker()
        val label = when (stickerStyles[musicStyleIdx]) {
            "large" -> "Large Card"
            "pill" -> "Compact Pill"
            "badge" -> "Small Badge"
            else -> "Hidden (Audio Only)"
        }
        Toast.makeText(this, "Music style: $label", Toast.LENGTH_SHORT).show()
    }

    private fun renderMusicSticker() {
        if (selectedMusicTitle.isBlank()) {
            layoutMusicSticker.visibility = View.GONE
            tvAudioOnlyIndicator.visibility = View.GONE
            btnMusicStyle.visibility = View.GONE
            return
        }
        btnMusicStyle.visibility = View.VISIBLE
        val style = stickerStyles[musicStyleIdx]
        val sec = (clipDurationMs / 1000).coerceIn(15, 20)
        when (style) {
            "hidden" -> {
                layoutMusicSticker.visibility = View.GONE
                tvAudioOnlyIndicator.visibility = View.VISIBLE
            }
            "badge" -> {
                tvAudioOnlyIndicator.visibility = View.GONE
                layoutMusicSticker.visibility = View.VISIBLE
                ivMusicArt.visibility = View.GONE
                tvMusicSticker.text = "♪ $selectedMusicTitle"
                tvMusicSticker.textSize = 11f
            }
            "large" -> {
                tvAudioOnlyIndicator.visibility = View.GONE
                layoutMusicSticker.visibility = View.VISIBLE
                ivMusicArt.visibility = View.VISIBLE
                ivMusicArt.layoutParams = ivMusicArt.layoutParams.apply { width = 128; height = 128 }
                tvMusicSticker.text = "$selectedMusicTitle\n$selectedMusicArtist • ${sec}s"
                tvMusicSticker.textSize = 14f
            }
            else -> {
                tvAudioOnlyIndicator.visibility = View.GONE
                layoutMusicSticker.visibility = View.VISIBLE
                ivMusicArt.visibility = View.VISIBLE
                ivMusicArt.layoutParams = ivMusicArt.layoutParams.apply { width = 88; height = 88 }
                tvMusicSticker.text = "♪ $selectedMusicTitle • $selectedMusicArtist (${sec}s)"
                tvMusicSticker.textSize = 12f
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun makeDraggable(target: View, saveFractions: Boolean) {
        var dX = 0f
        var dY = 0f
        var startX = 0f
        var startY = 0f
        var moved = false
        target.setOnTouchListener { v, ev ->
            val parent = v.parent as? View ?: return@setOnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dX = v.x - ev.rawX
                    dY = v.y - ev.rawY
                    startX = ev.rawX
                    startY = ev.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (kotlin.math.abs(ev.rawX - startX) > 8 || kotlin.math.abs(ev.rawY - startY) > 8) {
                        moved = true
                    }
                    val nx = (ev.rawX + dX).coerceIn(16f, (parent.width - v.width - 16f).coerceAtLeast(16f))
                    val ny = (ev.rawY + dY).coerceIn(120f, (parent.height - v.height - 160f).coerceAtLeast(120f))
                    v.x = nx
                    v.y = ny
                    if (saveFractions && parent.width > 0 && parent.height > 0) {
                        musicPosX = nx / parent.width.toFloat()
                        musicPosY = ny / parent.height.toFloat()
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved && saveFractions) cycleMusicStickerStyle()
                    true
                }
                else -> false
            }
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
                renderMusicSticker()
            } else {
                selectedMusicTitle = clip.title
                selectedMusicArtist = clip.artist
                selectedArtworkUrl = clip.artworkUrl
                selectedPreviewUrl = clip.previewUrl
                clipStartMs = clip.clipStartMs
                clipDurationMs = clip.clipDurationMs
                renderMusicSticker()
                lifecycleScope.launch {
                    val bmp = MusicCatalogClient.loadArtwork(clip.artworkUrl, this@StoryComposerActivity)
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
