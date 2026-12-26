package com.airhybrid.app.ui

import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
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
    private val onMessageLongClick: (ChatMessage) -> Unit = {}
) : RecyclerView.Adapter<ChatAdapter.MessageViewHolder>() {

    private val items = mutableListOf<ChatMessage>()
    private val timeFormat = SimpleDateFormat("h:mm a", Locale.getDefault())
    private val dateFormat = SimpleDateFormat("d MMMM yyyy", Locale.getDefault())
    private var playingMessageId: String? = null

    fun submitList(messages: List<ChatMessage>) {
        val clean = messages
            .distinctBy { it.id }
            .sortedWith(compareBy({ it.timestamp }, { it.id }))
        items.clear()
        items.addAll(clean)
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
            notifyDataSetChanged()
        }
    }

    fun markDelivered(messageId: String) {
        val idx = items.indexOfFirst { it.id == messageId }
        if (idx >= 0) {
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
    }

    override fun getItemCount(): Int = items.size

    inner class MessageViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvDateChip: TextView = itemView.findViewById(R.id.tvDateChip)
        private val tvText: TextView = itemView.findViewById(R.id.tvMessageText)
        private val tvTime: TextView = itemView.findViewById(R.id.tvMessageTime)
        private val ivImage: ImageView = itemView.findViewById(R.id.ivMessageImage)
        private val layoutChip: View = itemView.findViewById(R.id.layoutAttachmentChip)
        private val ivIcon: ImageView = itemView.findViewById(R.id.ivAttachmentIcon)
        private val tvAttachmentName: TextView = itemView.findViewById(R.id.tvAttachmentName)
        private val ivDelivered: ImageView? = itemView.findViewById(R.id.ivDelivered)

        fun bind(msg: ChatMessage, dateHeader: String?) {
            if (dateHeader != null) {
                tvDateChip.visibility = View.VISIBLE
                tvDateChip.text = dateHeader
            } else {
                tvDateChip.visibility = View.GONE
            }

            val timeLabel = timeFormat.format(Date(msg.timestamp))
            tvTime.text = if (msg.edited && !msg.deleted) "edited • $timeLabel" else timeLabel
            if (ivDelivered != null) {
                if (msg.isOutgoing && !msg.deleted) {
                    ivDelivered.visibility = View.VISIBLE
                    when (msg.deliveryStatus) {
                        MessageStatus.PENDING -> {
                            ivDelivered.setImageResource(R.drawable.ic_clock)
                            ivDelivered.imageTintList =
                                ColorStateList.valueOf(ContextCompat.getColor(itemView.context, R.color.wa_text_secondary))
                        }
                        MessageStatus.SENT -> {
                            ivDelivered.setImageResource(R.drawable.ic_check)
                            ivDelivered.imageTintList =
                                ColorStateList.valueOf(ContextCompat.getColor(itemView.context, R.color.wa_text_secondary))
                        }
                        MessageStatus.DELIVERED -> {
                            ivDelivered.setImageResource(R.drawable.ic_double_check)
                            ivDelivered.imageTintList =
                                ColorStateList.valueOf(ContextCompat.getColor(itemView.context, R.color.wa_blue_tick))
                        }
                    }
                } else {
                    ivDelivered.visibility = View.GONE
                }
            }

            ivImage.visibility = View.GONE
            layoutChip.visibility = View.GONE
            tvText.visibility = View.GONE
            tvText.alpha = if (msg.deleted) 0.65f else 1.0f
            tvText.setTypeface(null, if (msg.deleted) android.graphics.Typeface.ITALIC else android.graphics.Typeface.NORMAL)
            itemView.setOnClickListener(null)
            val longClickListener = View.OnLongClickListener {
                onMessageLongClick(msg)
                true
            }
            itemView.setOnLongClickListener(longClickListener)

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
                    tvAttachmentName.text = if (isPlaying) "Playing voice note…" else "Voice note"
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
