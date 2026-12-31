package com.airhybrid.app

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.airhybrid.app.core.AppStore
import com.airhybrid.app.core.ImageCacheHelper
import com.airhybrid.app.core.MusicCatalogClient
import com.airhybrid.app.core.StoryEntry
import com.airhybrid.app.core.StoryFilterHelper
import com.airhybrid.app.ui.VerifiedBadgeHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Full-screen 24-hour Story viewer (Messenger + Instagram + WhatsApp hybrid).
 * - Syncs progress timer & MediaPlayer audio playback strictly to story.clipDurationMs (15s or 20s).
 * - Own stories show bottom-left `Activity` (viewer & reaction sheet) and bottom-right `+ Add story`.
 * - Top-right Speaker Mute/Unmute + 3-dot Delete/Copy menu.
 */
class StoryViewerActivity : AppCompatActivity() {

    private lateinit var store: AppStore
    private var stories: List<StoryEntry> = emptyList()
    private var currentIndex = 0
    private var progressJob: Job? = null
    private var mediaPlayer: MediaPlayer? = null
    private var isMuted = false
    private var isPaused = false

    private lateinit var rootView: View
    private lateinit var ivImage: ImageView
    private lateinit var tvText: TextView
    private lateinit var tvEmojiOverlay: TextView
    private lateinit var tvAuthor: TextView
    private lateinit var layoutMusicBadge: View
    private lateinit var ivMusicArt: ImageView
    private lateinit var tvMusicBadge: TextView
    private lateinit var btnMute: TextView
    private lateinit var pbProgress: ProgressBar
    private lateinit var etReply: EditText
    private lateinit var layoutReplyBar: View
    private lateinit var layoutOwnBottomBar: View
    private lateinit var tvOwnActivityLabel: TextView

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_story_viewer)
        store = AppStore.getInstance(this)

        rootView = findViewById(R.id.rootStoryViewer)
        ivImage = findViewById(R.id.ivStoryImage)
        tvText = findViewById(R.id.tvStoryText)
        tvEmojiOverlay = findViewById(R.id.tvStoryEmojiOverlay)
        tvAuthor = findViewById(R.id.tvStoryAuthor)
        layoutMusicBadge = findViewById(R.id.layoutStoryMusicBadge)
        ivMusicArt = findViewById(R.id.ivStoryMusicArt)
        tvMusicBadge = findViewById(R.id.tvStoryMusicBadge)
        btnMute = findViewById(R.id.btnStoryMute)
        pbProgress = findViewById(R.id.pbStoryProgress)
        etReply = findViewById(R.id.etStoryReply)
        layoutReplyBar = findViewById(R.id.layoutStoryReplyBar)
        layoutOwnBottomBar = findViewById(R.id.layoutOwnStoryBottomBar)
        tvOwnActivityLabel = findViewById(R.id.tvOwnStoryActivityLabel)

        stories = loadTargetStories()
        val startId = intent.getStringExtra(EXTRA_STORY_ID).orEmpty()
        currentIndex = stories.indexOfFirst { it.id == startId }.coerceAtLeast(0)

        if (stories.isEmpty()) {
            finish()
            return
        }

        findViewById<View>(R.id.btnStoryClose).setOnClickListener { finish() }
        btnMute.setOnClickListener {
            isMuted = !isMuted
            btnMute.text = if (isMuted) "🔇" else "🔊"
            val vol = if (isMuted) 0f else 1f
            runCatching { mediaPlayer?.setVolume(vol, vol) }
        }
        findViewById<View>(R.id.btnStoryMore).setOnClickListener { showStoryMenu(it) }
        findViewById<View>(R.id.btnOwnStoryActivity).setOnClickListener { showActivityDialog() }
        findViewById<View>(R.id.btnOwnStoryAdd).setOnClickListener {
            stopMusicPlayback()
            setResult(RESULT_OK, Intent().putExtra(EXTRA_OPEN_ADD_STORY, true))
            finish()
        }
        findViewById<View>(R.id.btnStoryReplySend).setOnClickListener {
            val reply = etReply.text?.toString()?.trim().orEmpty()
            val cur = stories.getOrNull(currentIndex) ?: return@setOnClickListener
            if (reply.isNotEmpty() && !cur.isMine) {
                val data = Intent().apply {
                    putExtra(EXTRA_REPLY_PEER_KEY, cur.peerKey)
                    putExtra(EXTRA_REPLY_TEXT, "Story reply: $reply")
                }
                setResult(RESULT_OK, data)
                Toast.makeText(this, "Reply sent to ${cur.authorName}", Toast.LENGTH_SHORT).show()
                finish()
            }
        }

        var downY = 0f
        rootView.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downY = ev.rawY
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val dy = ev.rawY - downY
                    if (dy > 180f) {
                        finish()
                    } else if (ev.rawX < v.width * 0.35f) {
                        if (currentIndex > 0) {
                            currentIndex--
                            showStory()
                        }
                    } else {
                        if (currentIndex < stories.lastIndex) {
                            currentIndex++
                            showStory()
                        } else {
                            finish()
                        }
                    }
                    true
                }
                else -> false
            }
        }

        showStory()
    }

    private fun loadTargetStories(): List<StoryEntry> {
        val all = store.getActiveStories()
        val onlyMine = intent.getBooleanExtra(EXTRA_ONLY_MINE, false)
        return if (onlyMine) all.filter { it.isMine } else all
    }

    private fun showStory() {
        val story = stories.getOrNull(currentIndex) ?: run { finish(); return }
        isPaused = false
        stopMusicPlayback()

        if (!story.isMine) {
            store.recordStoryView(story.id, "${store.displayName} (@${store.username})")
        }

        val authorTitle = if (story.isMine) "My Story  (${currentIndex + 1}/${stories.size})" else story.authorName
        val authorRole = if (story.isMine) store.myStaffRole() else store.staffRoleFor("", story.peerKey)
        VerifiedBadgeHelper.bindNameWithBadge(tvAuthor, authorTitle, authorRole)

        if (story.emojiSticker.isNotBlank()) {
            tvEmojiOverlay.text = story.emojiSticker
            tvEmojiOverlay.visibility = View.VISIBLE
        } else {
            tvEmojiOverlay.visibility = View.GONE
        }

        if (story.musicTitle.isNotBlank()) {
            val sec = (story.clipDurationMs / 1000).coerceIn(15, 20)
            // Support Instagram-style "hidden" audio-only mode cleanly
            if (story.musicStyle == "hidden") {
                layoutMusicBadge.visibility = View.GONE
            } else {
                layoutMusicBadge.visibility = View.VISIBLE
                ivMusicArt.visibility = if (story.musicStyle == "badge") View.GONE else View.VISIBLE
                tvMusicBadge.text = when (story.musicStyle) {
                    "badge" -> "♪ ${story.musicTitle}"
                    "large" -> "${story.musicTitle}\n${story.musicArtist} • ${sec}s"
                    else -> "♪ ${story.musicTitle}${if (story.musicArtist.isNotBlank()) " • ${story.musicArtist}" else ""} (${sec}s)"
                }
                ivMusicArt.setImageResource(R.drawable.ic_bubble)
                if (story.musicArtworkUrl.isNotBlank()) {
                    lifecycleScope.launch {
                        val bmp = MusicCatalogClient.loadArtwork(story.musicArtworkUrl, this@StoryViewerActivity)
                        if (bmp != null) ivMusicArt.setImageBitmap(bmp)
                    }
                }
            }
            if (story.musicPreviewUrl.startsWith("https://")) {
                btnMute.visibility = View.VISIBLE
                btnMute.text = if (isMuted) "🔇" else "🔊"
                startMusicClip(story.musicPreviewUrl, story.clipStartMs)
            } else {
                btnMute.visibility = View.GONE
            }
        } else {
            layoutMusicBadge.visibility = View.GONE
            btnMute.visibility = View.GONE
        }

        // Apply saved photo ColorMatrix filter & text highlight
        ivImage.colorFilter = StoryFilterHelper.colorFilterFor(story.filterName)
        if (story.textHighlight) {
            tvText.setBackgroundResource(R.drawable.bg_call_controls)
        } else {
            tvText.background = null
        }

        if (story.isMine) {
            layoutReplyBar.visibility = View.GONE
            layoutOwnBottomBar.visibility = View.VISIBLE
            val count = story.viewers.size
            tvOwnActivityLabel.text = if (count > 0) "👁 Activity  +$count" else "👁 Activity"
        } else {
            layoutReplyBar.visibility = View.VISIBLE
            layoutOwnBottomBar.visibility = View.GONE
        }

        val bg = runCatching { Color.parseColor(story.bgColorHex) }.getOrDefault(Color.parseColor("#103529"))
        rootView.setBackgroundColor(bg)

        val imgFile = story.imagePath.takeIf { it.isNotBlank() }?.let { File(it) }
        if (imgFile != null && imgFile.exists()) {
            ivImage.visibility = View.GONE
            tvText.visibility = if (story.text.isNotBlank()) View.VISIBLE else View.GONE
            tvText.text = story.text
            ImageCacheHelper.loadFileAsync(
                imageView = ivImage,
                fallbackView = null,
                filePath = imgFile.absolutePath,
                reqW = 1080,
                reqH = 1920
            )
        } else {
            ivImage.visibility = View.GONE
            tvText.visibility = View.VISIBLE
            tvText.text = story.text
        }

        // Exact 15s / 20s display timer sync
        val durationMs = story.clipDurationMs.coerceIn(15_000, 20_000).toLong()
        val stepMs = durationMs / 100L
        progressJob?.cancel()
        pbProgress.progress = 0
        progressJob = lifecycleScope.launch {
            for (p in 1..100) {
                while (isPaused && isActive) delay(120)
                if (!isActive) return@launch
                pbProgress.progress = p
                delay(stepMs)
            }
            if (currentIndex < stories.lastIndex) {
                currentIndex++
                showStory()
            } else {
                finish()
            }
        }
    }

    private fun startMusicClip(previewUrl: String, startMs: Int) {
        runCatching {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                setDataSource(previewUrl)
                setOnPreparedListener { player ->
                    val vol = if (isMuted) 0f else 1f
                    player.setVolume(vol, vol)
                    if (startMs > 0) runCatching { player.seekTo(startMs) }
                    if (!isPaused) player.start()
                }
                setOnErrorListener { _, _, _ -> stopMusicPlayback(); true }
                prepareAsync()
            }
            mediaPlayer = mp
        }
    }

    private fun stopMusicPlayback() {
        runCatching { mediaPlayer?.stop() }
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
    }

    private fun showActivityDialog() {
        val story = stories.getOrNull(currentIndex) ?: return
        isPaused = true
        runCatching { if (mediaPlayer?.isPlaying == true) mediaPlayer?.pause() }

        val items = if (story.viewers.isEmpty()) {
            arrayOf("No viewers recorded yet — viewers & reactions appear here while online.")
        } else {
            story.viewers.toTypedArray()
        }
        AlertDialog.Builder(this)
            .setTitle("Story Activity (${story.viewers.size})")
            .setItems(items, null)
            .setPositiveButton("Close", null)
            .setOnDismissListener {
                isPaused = false
                runCatching { mediaPlayer?.start() }
            }
            .show()
    }

    private fun showStoryMenu(anchor: View) {
        val story = stories.getOrNull(currentIndex) ?: return
        isPaused = true
        runCatching { if (mediaPlayer?.isPlaying == true) mediaPlayer?.pause() }

        val popup = PopupMenu(this, anchor)
        if (story.isMine) popup.menu.add(0, 1, 0, "Delete story")
        if (story.text.isNotBlank()) popup.menu.add(0, 2, 1, "Copy story text")
        popup.setOnDismissListener {
            isPaused = false
            runCatching { mediaPlayer?.start() }
        }
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    store.deleteStory(story.id)
                    stories = stories.filterNot { it.id == story.id }
                    Toast.makeText(this, "Story deleted", Toast.LENGTH_SHORT).show()
                    if (stories.isEmpty()) finish() else {
                        currentIndex = currentIndex.coerceAtMost(stories.lastIndex)
                        showStory()
                    }
                    true
                }
                2 -> {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Story text", story.text))
                    Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    override fun onStop() {
        super.onStop()
        isPaused = true
        progressJob?.cancel()
        stopMusicPlayback()
    }

    override fun onDestroy() {
        progressJob?.cancel()
        stopMusicPlayback()
        runCatching {
            ivImage.setImageDrawable(null)
            ivMusicArt.setImageDrawable(null)
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_STORY_ID = "story_id"
        const val EXTRA_ONLY_MINE = "only_mine"
        const val EXTRA_REPLY_PEER_KEY = "reply_peer_key"
        const val EXTRA_REPLY_TEXT = "reply_text"
        const val EXTRA_OPEN_ADD_STORY = "open_add_story"

        fun createIntent(context: Context, storyId: String, onlyMine: Boolean = false): Intent =
            Intent(context, StoryViewerActivity::class.java)
                .putExtra(EXTRA_STORY_ID, storyId)
                .putExtra(EXTRA_ONLY_MINE, onlyMine)
    }
}
