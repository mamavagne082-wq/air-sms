package com.airhybrid.app.ui

import android.content.res.ColorStateList
import android.media.MediaMetadataRetriever
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.airhybrid.app.R
import com.airhybrid.app.core.ChatMessage
import com.airhybrid.app.core.ImageCacheHelper
import com.airhybrid.app.core.MessageStatus
import com.airhybrid.app.core.PacketType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class ChatAdapter(
    private val onAttachmentClick: (ChatMessage) -> Unit,
    private val onMessageLongClick: (ChatMessage) -> Unit = {},
    private val onVoiceSpeedClick: () -> Float = { 1.0f },
    private val onTranscribeClick: (ChatMessage) -> Unit = {}
) : RecyclerView.Adapter<ChatAdapter.MessageViewHolder>() {

    private val items = mutableListOf<ChatMessage>()
    private val timeFormat = SimpleDateFormat("h:mm a", Locale.getDefault())
    private val dateFormat = SimpleDateFormat("d MMMM yyyy", Locale.getDefault())
    private var playingMessageId: String? = null
    private var playingPositionMs: Int = 0
    private var playingDurationMs: Int = 0
    private var playbackSpeedLabel: String = "1x"
    private var lastAnimatedId: String? = null
    private var bubbleOutTintHex: String = ""

    private val durationCache = ConcurrentHashMap<String, Int>()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun getItemAt(position: Int): ChatMessage? = items.getOrNull(position)

    fun setBubbleAccentColor(hex: String) {
        if (bubbleOutTintHex == hex) return
        bubbleOutTintHex = hex
        for (i in items.indices) {
            if (items[i].isOutgoing) notifyItemChanged(i)
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        val next = when {
            speed >= 1.9f -> "2x"
            speed >= 1.4f -> "1.5x"
            else -> "1x"
        }
        if (playbackSpeedLabel == next) return
        playbackSpeedLabel = next
        for (i in items.indices) {
            if (items[i].type == PacketType.VOICE) notifyItemChanged(i)
        }
    }

    fun submitList(messages: List<ChatMessage>) {
        val clean = messages
            .distinctBy { it.id }
            .sortedWith(compareBy({ it.timestamp }, { it.id }))
        val prevLastId = items.lastOrNull()?.id
        val newLastId = clean.lastOrNull()?.id
        if (newLastId != null && newLastId != prevLastId && prevLastId != null) {
            lastAnimatedId = newLastId
        }
        val old = items.toList()
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = old.size
            override fun getNewListSize(): Int = clean.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                old[oldPos].id == clean[newPos].id
            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                old[oldPos] == clean[newPos]
        })
        items.clear()
        items.addAll(clean)
        diff.dispatchUpdatesTo(this)
    }

    fun addOrUpdate(message: ChatMessage) {
        val idx = items.indexOfFirst { it.id == message.id }
        if (idx >= 0) {
            if (items[idx] != message) {
                items[idx] = message
                notifyItemChanged(idx)
            }
        } else {
            val next = (items + message).distinctBy { it.id }.sortedWith(compareBy({ it.timestamp }, { it.id }))
            lastAnimatedId = message.id
            submitList(next)
        }
    }

    fun markDelivered(messageId: String) {
        val idx = items.indexOfFirst { it.id == messageId }
        if (idx >= 0 && items[idx].deliveryStatus != MessageStatus.READ) {
            items[idx] = items[idx].copy(delivered = true, deliveryStatus = MessageStatus.DELIVERED)
            notifyItemChanged(idx)
        }
    }

    fun setPlayingMessage(messageId: String?) {
        val prev = playingMessageId
        if (prev == messageId && messageId != null) return
        playingMessageId = messageId
        if (messageId == null) {
            playingPositionMs = 0
            playingDurationMs = 0
        }
        for (i in items.indices) {
            if (items[i].id == prev || items[i].id == messageId) {
                notifyItemChanged(i)
            }
        }
    }

    fun updatePlaybackProgress(messageId: String, posMs: Int, durMs: Int) {
        if (playingMessageId != messageId) return
        playingPositionMs = posMs
        playingDurationMs = durMs
        val idx = items.indexOfFirst { it.id == messageId }
        if (idx >= 0) notifyItemChanged(idx, PAYLOAD_PROGRESS)
    }

    override fun getItemViewType(position: Int): Int =
        if (items[position].isOutgoing) TYPE_OUT else TYPE_IN

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MessageViewHolder {
        val layout = if (viewType == TYPE_OUT) {
            R.layout.item_message_outgoing
        } else {
            R.layout.item_message_incoming
        }
        val view = LayoutInflater.from(parent.context).inflate(layout, parent, false)
        return MessageViewHolder(view)
    }

    override fun onBindViewHolder(holder: MessageViewHolder, position: Int) {
        val msg = items[position]
        val dateLabel = dateFormat.format(Date(msg.timestamp))
        val prevLabel = if (position > 0) dateFormat.format(Date(items[position - 1].timestamp)) else null
        holder.bind(msg, if (dateLabel != prevLabel) dateLabel else null)
        if (msg.id == lastAnimatedId) {
            lastAnimatedId = null
            holder.itemView.alpha = 0f
            holder.itemView.translationY = 22f
            holder.itemView.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(180)
                .setInterpolator(OvershootInterpolator(0.9f))
                .start()
        }
    }

    override fun onBindViewHolder(holder: MessageViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(PAYLOAD_PROGRESS)) {
            holder.bindVoiceProgressOnly(items[position])
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    override fun getItemCount(): Int = items.size

    inner class MessageViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvDateChip: TextView = itemView.findViewById(R.id.tvDateChip)
        private val layoutBubbleBody: View = itemView.findViewById(R.id.layoutBubbleBody)
        private val layoutReplyQuote: View = itemView.findViewById(R.id.layoutReplyQuote)
        private val tvReplyPreview: TextView = itemView.findViewById(R.id.tvReplyPreview)
        private val tvText: TextView = itemView.findViewById(R.id.tvMessageText)
        private val tvTime: TextView = itemView.findViewById(R.id.tvMessageTime)
        private val tvPinBadge: TextView = itemView.findViewById(R.id.tvPinBadge)
        private val tvReactionPill: TextView = itemView.findViewById(R.id.tvReactionPill)
        private val ivImage: ImageView = itemView.findViewById(R.id.ivMessageImage)
        private val layoutChip: View = itemView.findViewById(R.id.layoutAttachmentChip)
        private val ivIcon: ImageView = itemView.findViewById(R.id.ivAttachmentIcon)
        private val tvAttachmentName: TextView = itemView.findViewById(R.id.tvAttachmentName)
        private val pbVoiceProgress: ProgressBar = itemView.findViewById(R.id.pbVoiceProgress)
        private val tvVoiceDuration: TextView = itemView.findViewById(R.id.tvVoiceDuration)
        private val tvVoiceSpeed: TextView = itemView.findViewById(R.id.tvVoiceSpeed)
        private val btnTranscribe: TextView = itemView.findViewById(R.id.btnTranscribeVoice)
        private val tvTranscript: TextView = itemView.findViewById(R.id.tvVoiceTranscript)
        private val ivDelivered: ImageView? = itemView.findViewById(R.id.ivDelivered)

        fun bindVoiceProgressOnly(msg: ChatMessage) {
            if (msg.type != PacketType.VOICE) return
            val isPlaying = playingMessageId == msg.id
            val totalMs = if (isPlaying && playingDurationMs > 0) playingDurationMs
            else durationCache[msg.attachmentPath] ?: parseHintDurationMs(msg.attachmentName)
            if (isPlaying && totalMs > 0) {
                pbVoiceProgress.progress = ((playingPositionMs * 1000L) / totalMs).toInt().coerceIn(0, 1000)
                tvVoiceDuration.text = "${formatSec(playingPositionMs / 1000)} / ${formatSec(totalMs / 1000)}"
            } else {
                pbVoiceProgress.progress = 0
                tvVoiceDuration.text = if (totalMs > 0) formatSec(totalMs / 1000) else "Voice note"
            }
        }

        fun bind(msg: ChatMessage, dateHeader: String?) {
            if (msg.isOutgoing && bubbleOutTintHex.isNotBlank()) {
                runCatching {
                    layoutBubbleBody.backgroundTintList =
                        ColorStateList.valueOf(android.graphics.Color.parseColor(bubbleOutTintHex))
                }
            } else if (msg.isOutgoing) {
                layoutBubbleBody.backgroundTintList = null
            }

            if (dateHeader != null) {
                tvDateChip.visibility = View.VISIBLE
                tvDateChip.text = dateHeader
            } else {
                tvDateChip.visibility = View.GONE
            }

            if (msg.replyToPreview.isNotBlank() && !msg.deleted) {
                layoutReplyQuote.visibility = View.VISIBLE
                tvReplyPreview.text = msg.replyToPreview
            } else {
                layoutReplyQuote.visibility = View.GONE
            }

            tvPinBadge.visibility = if (msg.isPinned && !msg.deleted) View.VISIBLE else View.GONE

            val prevReaction = tvReactionPill.tag as? String
            if (msg.reaction.isNotBlank() && !msg.deleted) {
                tvReactionPill.visibility = View.VISIBLE
                tvReactionPill.text = msg.reaction
                if (prevReaction != msg.reaction && prevReaction != null) {
                    tvReactionPill.scaleX = 0.5f
                    tvReactionPill.scaleY = 0.5f
                    tvReactionPill.animate()
                        .scaleX(1f).scaleY(1f)
                        .setDuration(220)
                        .setInterpolator(OvershootInterpolator(2.0f))
                        .start()
                }
                tvReactionPill.tag = msg.reaction
            } else {
                tvReactionPill.visibility = View.GONE
                tvReactionPill.tag = ""
            }

            val timeLabel = timeFormat.format(Date(msg.timestamp))
            val isMediaSending = msg.isOutgoing && !msg.deleted &&
                (msg.type == PacketType.IMAGE || msg.type == PacketType.VOICE || msg.type == PacketType.FILE)
            tvTime.text = when {
                msg.edited && !msg.deleted -> "edited • $timeLabel"
                isMediaSending && msg.deliveryStatus == MessageStatus.PENDING -> "Sending… • $timeLabel"
                isMediaSending && msg.deliveryStatus == MessageStatus.PENDING_MESH -> "Queued • $timeLabel"
                else -> timeLabel
            }

            MessageStatusTickHelper.bindTick(
                imageView = ivDelivered,
                status = msg.deliveryStatus,
                isVisible = msg.isOutgoing && !msg.deleted
            )

            ivImage.visibility = View.GONE
            layoutChip.visibility = View.GONE
            pbVoiceProgress.visibility = View.GONE
            tvVoiceDuration.visibility = View.GONE
            tvVoiceSpeed.visibility = View.GONE
            btnTranscribe.visibility = View.GONE
            tvTranscript.visibility = View.GONE
            tvText.visibility = View.GONE
            tvText.alpha = if (msg.deleted) 0.65f else 1.0f
            tvText.setTypeface(null, if (msg.deleted) android.graphics.Typeface.ITALIC else android.graphics.Typeface.NORMAL)

            val longClickListener = View.OnLongClickListener {
                onMessageLongClick(msg)
                true
            }
            itemView.setOnLongClickListener(longClickListener)
            layoutBubbleBody.setOnLongClickListener(longClickListener)

            if (msg.deleted) {
                tvText.visibility = View.VISIBLE
                tvText.text = msg.text.ifBlank { "This message was deleted" }
                return
            }

            when (msg.type) {
                PacketType.IMAGE -> {
                    val f = java.io.File(msg.attachmentPath)
                    if (msg.attachmentPath.isNotBlank() && f.exists()) {
                        ImageCacheHelper.loadFileAsync(
                            imageView = ivImage,
                            fallbackView = null,
                            filePath = msg.attachmentPath,
                            reqW = 440,
                            reqH = 320
                        )
                        ivImage.visibility = View.VISIBLE
                        ivImage.setOnClickListener { onAttachmentClick(msg) }
                        ivImage.setOnLongClickListener(longClickListener)
                    } else {
                        layoutChip.visibility = View.VISIBLE
                        ivIcon.setImageResource(R.drawable.ic_file)
                        tvAttachmentName.text = msg.attachmentName.ifBlank { "Photo" }
                        layoutChip.setOnClickListener { onAttachmentClick(msg) }
                    }
                }

                PacketType.VOICE -> {
                    layoutChip.visibility = View.VISIBLE
                    pbVoiceProgress.visibility = View.VISIBLE
                    tvVoiceDuration.visibility = View.VISIBLE
                    val isPlaying = playingMessageId == msg.id
                    ivIcon.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
                    tvAttachmentName.text = if (isPlaying) "Playing voice message" else "Voice message"
                    layoutChip.setOnClickListener { onAttachmentClick(msg) }

                    bindVoiceProgressOnly(msg)
                    val path = msg.attachmentPath
                    if (path.isNotBlank() && !durationCache.containsKey(path)) {
                        tvVoiceDuration.tag = path
                        ioScope.launch {
                            val durMs = readAudioDurationMs(path)
                            if (durMs > 0) {
                                durationCache[path] = durMs
                                withContext(Dispatchers.Main) {
                                    if (tvVoiceDuration.tag == path && playingMessageId != msg.id) {
                                        tvVoiceDuration.text = formatSec(durMs / 1000)
                                    }
                                }
                            }
                        }
                    }

                    tvVoiceSpeed.visibility = View.VISIBLE
                    tvVoiceSpeed.text = playbackSpeedLabel
                    tvVoiceSpeed.setOnClickListener {
                        val next = onVoiceSpeedClick()
                        setPlaybackSpeed(next)
                    }

                    btnTranscribe.visibility = View.VISIBLE
                    btnTranscribe.setOnClickListener { onTranscribeClick(msg) }

                    if (msg.transcript.isNotBlank()) {
                        tvTranscript.visibility = View.VISIBLE
                        tvTranscript.text = msg.transcript
                    }
                }

                PacketType.LOCATION -> {
                    val obj = runCatching { org.json.JSONObject(msg.text) }.getOrNull()
                    val lat = obj?.optDouble("lat", 0.0) ?: 0.0
                    val lng = obj?.optDouble("lng", 0.0) ?: 0.0
                    val label = obj?.optString("label").orEmpty().ifBlank { "Shared Location" }
                    layoutChip.visibility = View.VISIBLE
                    ivIcon.setImageResource(R.drawable.ic_lock)
                    tvAttachmentName.text = "📍 $label (${String.format(Locale.US, "%.4f, %.4f", lat, lng)})"
                    layoutChip.setOnClickListener { onAttachmentClick(msg) }
                }

                PacketType.CONTACT_CARD -> {
                    val obj = runCatching { org.json.JSONObject(msg.text) }.getOrNull()
                    val name = obj?.optString("name", "Contact").orEmpty()
                    val user = obj?.optString("username").orEmpty()
                    val uid = obj?.optString("userId").orEmpty()
                    layoutChip.visibility = View.VISIBLE
                    ivIcon.setImageResource(R.drawable.ic_person_add)
                    tvAttachmentName.text = buildString {
                        append("👤 ").append(name)
                        if (user.isNotBlank()) append(" (@$user)")
                        if (uid.isNotBlank()) append(" • ID:$uid")
                    }
                    layoutChip.setOnClickListener { onAttachmentClick(msg) }
                }

                PacketType.FILE -> {
                    layoutChip.visibility = View.VISIBLE
                    ivIcon.setImageResource(R.drawable.ic_file)
                    tvAttachmentName.text = msg.attachmentName.ifBlank { "Attachment" }
                    layoutChip.setOnClickListener { onAttachmentClick(msg) }
                }

                else -> {
                    tvText.visibility = View.VISIBLE
                    tvText.text = msg.text
                }
            }
        }
    }

    private fun parseHintDurationMs(fileName: String): Int {
        val m = Regex("""_(\d+)s_""").find(fileName) ?: return 0
        return (m.groupValues[1].toIntOrNull() ?: 0) * 1000
    }

    private fun readAudioDurationMs(path: String): Int {
        val f = java.io.File(path)
        if (!f.exists() || f.length() <= 0L) return 0
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(path)
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toIntOrNull() ?: 0
        } catch (_: Exception) {
            0
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun formatSec(totalSec: Int): String {
        val s = totalSec.coerceAtLeast(0)
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60)
    }

    companion object {
        private const val TYPE_OUT = 1
        private const val TYPE_IN = 2
        private const val PAYLOAD_PROGRESS = "progress"
    }
}
