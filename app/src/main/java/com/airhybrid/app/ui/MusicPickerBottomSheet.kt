package com.airhybrid.app.ui

import android.graphics.Color
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.airhybrid.app.R
import com.airhybrid.app.core.MusicCatalogClient
import com.airhybrid.app.core.MusicClipSelection
import com.airhybrid.app.core.OnlineTrack
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Full-height Instagram / Facebook / Messenger-style Music Picker BottomSheet.
 * Loads trending songs from the keyless iTunes Search API + unlimited live search +
 * 15s / 20s clip start-time selector with live HTTPS preview streaming.
 */
class MusicPickerBottomSheet(
    private val activity: androidx.appcompat.app.AppCompatActivity,
    private val scope: LifecycleCoroutineScope,
    private val onSelectClip: (MusicClipSelection?) -> Unit
) {
    private var mediaPlayer: MediaPlayer? = null
    private var playingTrackId: Long = -1L
    private var selectedTrack: OnlineTrack? = null
    private var clipDurationSec = 15
    private var clipStartSec = 0
    private var searchJob: Job? = null
    private var clipStopJob: Job? = null

    fun show() {
        val dialog = BottomSheetDialog(activity)
        val view = LayoutInflater.from(activity).inflate(R.layout.sheet_music_picker, null)
        dialog.setContentView(view)

        dialog.setOnShowListener {
            val sheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            sheet?.let {
                it.layoutParams.height = (activity.resources.displayMetrics.heightPixels * 0.88f).toInt()
                BottomSheetBehavior.from(it).apply {
                    state = BottomSheetBehavior.STATE_EXPANDED
                    skipCollapsed = true
                }
            }
        }

        val etSearch = view.findViewById<EditText>(R.id.etMusicSearch)
        val pbLoading = view.findViewById<ProgressBar>(R.id.pbMusicLoading)
        val tvEmpty = view.findViewById<TextView>(R.id.tvMusicEmpty)
        val rvTracks = view.findViewById<RecyclerView>(R.id.rvMusicTracks)
        val layoutClip = view.findViewById<View>(R.id.layoutClipSelector)
        val tvSelectedTitle = view.findViewById<TextView>(R.id.tvSelectedClipTitle)
        val chip15 = view.findViewById<TextView>(R.id.chipDur15)
        val chip20 = view.findViewById<TextView>(R.id.chipDur20)
        val tvClipWindow = view.findViewById<TextView>(R.id.tvClipWindowLabel)
        val seekClip = view.findViewById<SeekBar>(R.id.seekClipStart)
        val btnUseClip = view.findViewById<TextView>(R.id.btnUseMusicClip)

        val genreChips = listOf(
            view.findViewById<TextView>(R.id.chipMusicForYou) to "top hits 2025",
            view.findViewById<TextView>(R.id.chipMusicBangla) to "bangla hits",
            view.findViewById<TextView>(R.id.chipMusicHindi) to "hindi bollywood hits",
            view.findViewById<TextView>(R.id.chipMusicEnglish) to "english pop hits",
            view.findViewById<TextView>(R.id.chipMusicLofi) to "lofi chill beats"
        )

        fun updateClipLabels() {
            val maxStart = (30 - clipDurationSec).coerceAtLeast(0)
            if (clipStartSec > maxStart) clipStartSec = maxStart
            seekClip.max = maxStart
            seekClip.progress = clipStartSec
            tvClipWindow.text = "Clip start: ${clipStartSec}s – ${clipStartSec + clipDurationSec}s (of 30s preview)"

            val activeText = Color.parseColor("#0B141A")
            val idleText = Color.parseColor("#8696A0")
            chip15.setBackgroundResource(if (clipDurationSec == 15) R.drawable.bg_chip_active else R.drawable.bg_chip_inactive)
            chip15.backgroundTintList = if (clipDurationSec == 15) android.content.res.ColorStateList.valueOf(Color.parseColor("#25D366")) else null
            chip15.setTextColor(if (clipDurationSec == 15) activeText else idleText)
            chip20.setBackgroundResource(if (clipDurationSec == 20) R.drawable.bg_chip_active else R.drawable.bg_chip_inactive)
            chip20.backgroundTintList = if (clipDurationSec == 20) android.content.res.ColorStateList.valueOf(Color.parseColor("#25D366")) else null
            chip20.setTextColor(if (clipDurationSec == 20) activeText else idleText)
        }

        val adapter = TrackAdapter(
            isTrackPlaying = { it.trackId == playingTrackId },
            onRowTap = { track ->
                selectedTrack = track
                clipStartSec = 0
                layoutClip.visibility = View.VISIBLE
                tvSelectedTitle.text = "${track.title} • ${track.artist}"
                updateClipLabels()
                playPreview(track, clipStartSec * 1000, clipDurationSec * 1000)
            },
            onPlayToggle = { track, notify ->
                if (playingTrackId == track.trackId) {
                    stopPreview()
                } else {
                    playPreview(track, 0, 30_000)
                }
                notify()
            }
        )
        rvTracks.layoutManager = LinearLayoutManager(activity)
        rvTracks.adapter = adapter

        fun loadQuery(q: String) {
            searchJob?.cancel()
            searchJob = scope.launch {
                pbLoading.visibility = View.VISIBLE
                tvEmpty.visibility = View.GONE
                val list = MusicCatalogClient.searchTracks(q)
                pbLoading.visibility = View.GONE
                adapter.submit(list)
                tvEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            }
        }

        fun highlightGenre(activeView: View) {
            val activeText = ContextCompat.getColor(activity, R.color.wa_chip_active_text)
            val idleText = Color.parseColor("#8696A0")
            genreChips.forEach { (tv, _) ->
                val active = tv == activeView
                tv.setBackgroundResource(if (active) R.drawable.bg_chip_active else R.drawable.bg_chip_inactive)
                tv.setTextColor(if (active) activeText else idleText)
            }
        }

        genreChips.forEach { (chip, presetQuery) ->
            chip.setOnClickListener {
                highlightGenre(chip)
                etSearch.setText("")
                loadQuery(presetQuery)
            }
        }

        etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                loadQuery(etSearch.text?.toString().orEmpty())
                true
            } else false
        }
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString()?.trim().orEmpty()
                if (q.length >= 2) {
                    searchJob?.cancel()
                    searchJob = scope.launch {
                        delay(420)
                        pbLoading.visibility = View.VISIBLE
                        tvEmpty.visibility = View.GONE
                        val list = MusicCatalogClient.searchTracks(q)
                        pbLoading.visibility = View.GONE
                        adapter.submit(list)
                        tvEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                    }
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        chip15.setOnClickListener {
            clipDurationSec = 15
            updateClipLabels()
            selectedTrack?.let { playPreview(it, clipStartSec * 1000, clipDurationSec * 1000) }
        }
        chip20.setOnClickListener {
            clipDurationSec = 20
            updateClipLabels()
            selectedTrack?.let { playPreview(it, clipStartSec * 1000, clipDurationSec * 1000) }
        }
        seekClip.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                clipStartSec = progress
                tvClipWindow.text = "Clip start: ${clipStartSec}s – ${clipStartSec + clipDurationSec}s (of 30s preview)"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                selectedTrack?.let { playPreview(it, clipStartSec * 1000, clipDurationSec * 1000) }
            }
        })

        btnUseClip.setOnClickListener {
            val t = selectedTrack ?: return@setOnClickListener
            stopPreview()
            onSelectClip(
                MusicClipSelection(
                    title = t.title,
                    artist = t.artist,
                    artworkUrl = t.artworkUrl,
                    previewUrl = t.previewUrl,
                    clipStartMs = clipStartSec * 1000,
                    clipDurationMs = clipDurationSec * 1000
                )
            )
            dialog.dismiss()
        }

        view.findViewById<View>(R.id.btnMusicRemove).setOnClickListener {
            stopPreview()
            onSelectClip(null)
            dialog.dismiss()
        }

        dialog.setOnDismissListener {
            searchJob?.cancel()
            stopPreview()
        }

        // Auto-load Trending / For You feed immediately
        loadQuery("top hits 2025")
        dialog.show()
    }

    private fun playPreview(track: OnlineTrack, startMs: Int, durationMs: Int) {
        stopPreview()
        playingTrackId = track.trackId
        runCatching {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                setDataSource(track.previewUrl)
                setOnPreparedListener { player ->
                    if (startMs > 0) runCatching { player.seekTo(startMs) }
                    player.start()
                    clipStopJob?.cancel()
                    clipStopJob = scope.launch {
                        delay(durationMs.toLong())
                        stopPreview()
                    }
                }
                setOnCompletionListener { stopPreview() }
                setOnErrorListener { _, _, _ -> stopPreview(); true }
                prepareAsync()
            }
            mediaPlayer = mp
        }
    }

    private fun stopPreview() {
        clipStopJob?.cancel()
        playingTrackId = -1L
        runCatching { mediaPlayer?.stop() }
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
    }

    private inner class TrackAdapter(
        private val isTrackPlaying: (OnlineTrack) -> Boolean,
        private val onRowTap: (OnlineTrack) -> Unit,
        private val onPlayToggle: (OnlineTrack, () -> Unit) -> Unit
    ) : RecyclerView.Adapter<TrackAdapter.VH>() {

        private val items = mutableListOf<OnlineTrack>()

        fun submit(list: List<OnlineTrack>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val row = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(28, 16, 28, 16)
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT
                )
            }
            val ivArt = ImageView(ctx).apply {
                id = android.R.id.icon
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundResource(R.drawable.bg_input_bar)
                layoutParams = android.widget.LinearLayout.LayoutParams(120, 120)
            }
            val col = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = 24
                    marginEnd = 16
                }
            }
            val tvTitle = TextView(ctx).apply {
                id = android.R.id.text1
                setTextColor(Color.WHITE)
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            val tvArtist = TextView(ctx).apply {
                id = android.R.id.text2
                setTextColor(Color.parseColor("#8696A0"))
                textSize = 12f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            col.addView(tvTitle)
            col.addView(tvArtist)
            val btnPlay = TextView(ctx).apply {
                id = android.R.id.button1
                textSize = 16f
                setTextColor(Color.parseColor("#25D366"))
                setPadding(16, 12, 16, 12)
            }
            row.addView(ivArt)
            row.addView(col)
            row.addView(btnPlay)
            return VH(row, ivArt, tvTitle, tvArtist, btnPlay)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val t = items[position]
            holder.tvTitle.text = t.title
            holder.tvArtist.text = t.artist
            holder.btnPlay.text = if (isTrackPlaying(t)) "⏸" else "▶️"
            holder.ivArt.setImageResource(R.drawable.ic_bubble)
            holder.ivArt.tag = t.artworkUrl
            scope.launch {
                val bmp = MusicCatalogClient.loadArtwork(t.artworkUrl, activity)
                if (bmp != null && holder.ivArt.tag == t.artworkUrl) {
                    holder.ivArt.setImageBitmap(bmp)
                }
            }
            holder.btnPlay.setOnClickListener {
                val pos = holder.adapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onPlayToggle(t) { notifyItemChanged(pos) }
                }
            }
            holder.itemView.setOnClickListener {
                onRowTap(t)
            }
        }

        inner class VH(
            root: View,
            val ivArt: ImageView,
            val tvTitle: TextView,
            val tvArtist: TextView,
            val btnPlay: TextView
        ) : RecyclerView.ViewHolder(root)
    }
}
