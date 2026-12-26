package com.airhybrid.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.airhybrid.app.core.AppStore
import com.airhybrid.app.core.StoryEntry
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * Full-screen 24-hour Story viewer (WhatsApp / Telegram / Messenger feel).
 * Supports tap left/right navigation, swipe-down to close, and quick reply straight
 * into the author's unified canonicalPeerId chat.
 */
class StoryViewerActivity : AppCompatActivity() {

    private var stories: List<StoryEntry> = emptyList()
    private var currentIndex = 0
    private var progressJob: Job? = null

    private lateinit var rootView: View
    private lateinit var ivImage: ImageView
    private lateinit var tvText: TextView
    private lateinit var tvAuthor: TextView
    private lateinit var tvMusicBadge: TextView
    private lateinit var pbProgress: ProgressBar
    private lateinit var etReply: EditText
    private lateinit var layoutReplyBar: View

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_story_viewer)

        rootView = findViewById(R.id.rootStoryViewer)
        ivImage = findViewById(R.id.ivStoryImage)
        tvText = findViewById(R.id.tvStoryText)
        tvAuthor = findViewById(R.id.tvStoryAuthor)
        tvMusicBadge = findViewById(R.id.tvStoryMusicBadge)
        pbProgress = findViewById(R.id.pbStoryProgress)
        etReply = findViewById(R.id.etStoryReply)
        layoutReplyBar = findViewById(R.id.layoutStoryReplyBar)

        val store = AppStore.getInstance(this)
        stories = store.getActiveStories()
        val startId = intent.getStringExtra(EXTRA_STORY_ID).orEmpty()
        currentIndex = stories.indexOfFirst { it.id == startId }.coerceAtLeast(0)

        if (stories.isEmpty()) {
            finish()
            return
        }

        findViewById<View>(R.id.btnStoryClose).setOnClickListener { finish() }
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
        var downX = 0f
        rootView.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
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

    private fun showStory() {
        val story = stories.getOrNull(currentIndex) ?: run { finish(); return }
        tvAuthor.text = if (story.isMine) "My Story" else story.authorName
        if (story.musicTitle.isNotBlank()) {
            tvMusicBadge.visibility = View.VISIBLE
            tvMusicBadge.text = "♪ ${story.musicTitle}${if (story.musicArtist.isNotBlank()) " • ${story.musicArtist}" else ""}"
        } else {
            tvMusicBadge.visibility = View.GONE
        }
        layoutReplyBar.visibility = if (story.isMine) View.GONE else View.VISIBLE

        val bg = runCatching { Color.parseColor(story.bgColorHex) }.getOrDefault(Color.parseColor("#103529"))
        rootView.setBackgroundColor(bg)

        val imgFile = story.imagePath.takeIf { it.isNotBlank() }?.let { File(it) }
        if (imgFile != null && imgFile.exists()) {
            val bmp = runCatching { BitmapFactory.decodeFile(imgFile.absolutePath) }.getOrNull()
            if (bmp != null) {
                ivImage.setImageBitmap(bmp)
                ivImage.visibility = View.VISIBLE
                tvText.visibility = if (story.text.isNotBlank()) View.VISIBLE else View.GONE
                tvText.text = story.text
            } else {
                ivImage.visibility = View.GONE
                tvText.visibility = View.VISIBLE
                tvText.text = story.text
            }
        } else {
            ivImage.visibility = View.GONE
            tvText.visibility = View.VISIBLE
            tvText.text = story.text
        }

        progressJob?.cancel()
        pbProgress.progress = 0
        progressJob = lifecycleScope.launch {
            for (p in 1..100) {
                if (!isActive) return@launch
                pbProgress.progress = p
                delay(55)
            }
            if (currentIndex < stories.lastIndex) {
                currentIndex++
                showStory()
            } else {
                finish()
            }
        }
    }

    override fun onDestroy() {
        progressJob?.cancel()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_STORY_ID = "story_id"
        const val EXTRA_REPLY_PEER_KEY = "reply_peer_key"
        const val EXTRA_REPLY_TEXT = "reply_text"

        fun createIntent(context: Context, storyId: String): Intent =
            Intent(context, StoryViewerActivity::class.java).putExtra(EXTRA_STORY_ID, storyId)
    }
}
