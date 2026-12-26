package com.airhybrid.app.ui

import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.airhybrid.app.R
import com.airhybrid.app.core.ChatMessage
import com.airhybrid.app.core.MessageStatus
import com.airhybrid.app.core.PacketType
import java.io.File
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
        bubbleOutTintHex = hex
        notifyDataSetChanged()
    }

    fun setPlaybackSpeed(speed: Float) {
        playbackSpeedLabel = when {
            speed >= 1.9f -> "2x"
            speed >= 1.4f -> "1.5x"
            else -> "1x"
        }
        notifyDataSetChanged()
    }

    fun submitList(messages: List<ChatMessage>) {
        val clean = messages
            .distinctBy { it.id }
            .sortedWith(compareBy({ it.timestamp }, { it.id }))
        val prevLastId = items.lastOrNull()?.id
        items.clear()
        items.addAll(clean)
        val newLastId = items.lastOrNull()?.id
        if (newLastId != null && newLastId != prevLastId && prevLastId != null) {
            lastAnimatedId = newLastId
        }
        notifyDataSetChanged()
    }

    fun addOrUpdate(message: ChatMessage) {
        val idx = items.indexOfFirst { it.id == message.id }
        if (idx >= 0) {
            items[idx] = message
            notifyItemChanged(idx)
        } else {
            items.add(message)
            items.sortWith(compareBy({ it.timestamp }, { it.id }))
            lastAnimatedId = message.id
            notifyDataSetChanged()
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
        playingMessageId = messageId
        notifyDataSetChanged()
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

            // Reply quote preview
            if (msg.replyToPreview.isNotBlank() && !msg.deleted) {
                layoutReplyQuote.visibility = View.VISIBLE
                tvReplyPreview.text = msg.replyToPreview
            } else {
                layoutReplyQuote.visibility = View.GONE
            }

            tvPinBadge.visibility = if (msg.isPinned && !msg.deleted) View.VISIBLE else View.GONE

            // Reaction pill with subtle bounce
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

            // 4-state status tick: Clock (PENDING) -> Single (SENT) -> Double Gray (DELIVERED) -> Blue Double (READ)
            if (ivDelivered != null) {
                if (msg.isOutgoing && !msg.deleted) {
                    ivDelivered.visibility = View.VISIBLE
                    when (msg.deliveryStatus) {
                        MessageStatus.PENDING -> {
                            ivDelivered.setImageResource(R.drawable.ic_clock)
                            ivDelivered.imageTintList = ColorStateList.valueOf(
                                ContextCompat.getColor(itemView.context, R.color.wa_text_secondary)
                            )
                        }
                        MessageStatus.SENT -> {
                            ivDelivered.setImageResource(R.drawable.ic_check)
                            ivDelivered.imageTintList = ColorStateList.valueOf(
                                ContextCompat.getColor(itemView.context, R.color.wa_text_secondary)
                            )
                        }
                        MessageStatus.DELIVERED -> {
                            ivDelivered.setImageResource(R.drawable.ic_double_check)
                            ivDelivered.imageTintList = ColorStateList.valueOf(
                                ContextCompat.getColor(itemView.context, R.color.wa_text_secondary)
                            )
                        }
                        MessageStatus.READ -> {
                            ivDelivered.setImageResource(R.drawable.ic_double_check)
                            ivDelivered.imageTintList = ColorStateList.valueOf(
                                ContextCompat.getColor(itemView.context, R.color.wa_blue_tick)
                            )
                        }
                    }
                } else {
                    ivDelivered.visibility = View.GONE
                }
            }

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
                    val bmp = decodeSampledBitmap(msg.attachmentPath, 440, 320)
                    if (bmp != null) {
                        ivImage.visibility = View.VISIBLE
                        ivImage.setImageBitmap(bmp)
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

    private fun decodeSampledBitmap(path: String, reqWidth: Int, reqHeight: Int): Bitmap? {
        if (path.isBlank()) return null
        val file = File(path)
        if (!file.exists()) return null
        return runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, opts)
            var inSample = 1
            if (opts.outHeight > reqHeight || opts.outWidth > reqWidth) {
                val halfH = opts.outHeight / 2
                val halfW = opts.outWidth / 2
                while (halfH / inSample >= reqHeight && halfW / inSample >= reqWidth) {
                    inSample *= 2
                }
            }
            val finalOpts = BitmapFactory.Options().apply { inSampleSize = inSample }
            BitmapFactory.decodeFile(path, finalOpts)
        }.getOrNull()
    }

    companion object {
        private const val TYPE_OUT = 1
        private const val TYPE_IN = 2
    }
}
