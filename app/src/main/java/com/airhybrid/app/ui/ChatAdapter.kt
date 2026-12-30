package com.airhybrid.app.ui

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.airhybrid.app.R
import com.airhybrid.app.core.ChatMessage
import com.airhybrid.app.core.ImageCacheHelper
import com.airhybrid.app.core.MessageStatus
import com.airhybrid.app.core.PacketType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
    private var playbackSpeedLabel: String = "1x"
    private var lastAnimatedId: String? = null
    private var bubbleOutTintHex: String = ""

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
        if (prev == messageId) return
        playingMessageId = messageId
        for (i in items.indices) {
            if (items[i].id == prev || items[i].id == messageId) {
                notifyItemChanged(i)
            }
        }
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
        private val tvVoiceSpeed: TextView = itemView.findViewById(R.id.tvVoiceSpeed)
        private val btnTranscribe: TextView = itemView.findViewById(R.id.btnTranscribeVoice)
        private val tvTranscript: TextView = itemView.findViewById(R.id.tvVoiceTranscript)
        private val ivDelivered: ImageView? = itemView.findViewById(R.id.ivDelivered)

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
            tvTime.text = if (msg.edited && !msg.deleted) "edited • $timeLabel" else timeLabel

            MessageStatusTickHelper.bindTick(
                imageView = ivDelivered,
                status = msg.deliveryStatus,
                isVisible = msg.isOutgoing && !msg.deleted
            )

            ivImage.visibility = View.GONE
            layoutChip.visibility = View.GONE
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
                    val isPlaying = playingMessageId == msg.id
                    ivIcon.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
                    tvAttachmentName.text = if (isPlaying) "▂▄▆ Playing…" else "▂▄▆ Voice note"
                    layoutChip.setOnClickListener { onAttachmentClick(msg) }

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

    companion object {
        private const val TYPE_OUT = 1
        private const val TYPE_IN = 2
    }
}
