package com.airhybrid.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.airhybrid.app.R
import com.airhybrid.app.core.ChatMessage
import com.airhybrid.app.core.PacketType
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ChatAdapter(
    private val onAttachmentClick: (ChatMessage) -> Unit
) : RecyclerView.Adapter<ChatAdapter.MessageViewHolder>() {

    private val items = mutableListOf<ChatMessage>()
    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private var playingMessageId: String? = null

    fun submitList(messages: List<ChatMessage>) {
        items.clear()
        items.addAll(messages)
        notifyDataSetChanged()
    }

    fun addOrUpdate(message: ChatMessage) {
        val idx = items.indexOfFirst { it.id == message.id }
        if (idx >= 0) {
            items[idx] = message
            notifyItemChanged(idx)
        } else {
            items.add(message)
            notifyItemInserted(items.size - 1)
        }
    }

    fun markDelivered(messageId: String) {
        val idx = items.indexOfFirst { it.id == messageId }
        if (idx >= 0) {
            items[idx] = items[idx].copy(delivered = true)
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
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class MessageViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvText: TextView = itemView.findViewById(R.id.tvMessageText)
        private val tvTime: TextView = itemView.findViewById(R.id.tvMessageTime)
        private val ivImage: ImageView = itemView.findViewById(R.id.ivMessageImage)
        private val layoutChip: View = itemView.findViewById(R.id.layoutAttachmentChip)
        private val ivIcon: ImageView = itemView.findViewById(R.id.ivAttachmentIcon)
        private val tvAttachmentName: TextView = itemView.findViewById(R.id.tvAttachmentName)
        private val ivDelivered: ImageView? = itemView.findViewById(R.id.ivDelivered)

        fun bind(msg: ChatMessage) {
            tvTime.text = timeFormat.format(Date(msg.timestamp))
            ivDelivered?.visibility = if (msg.isOutgoing && msg.delivered) View.VISIBLE else View.GONE

            ivImage.visibility = View.GONE
            layoutChip.visibility = View.GONE
            tvText.visibility = View.GONE
            itemView.setOnClickListener(null)

            when (msg.type) {
                PacketType.IMAGE -> {
                    val bmp = decodeSampledBitmap(msg.attachmentPath, 440, 320)
                    if (bmp != null) {
                        ivImage.visibility = View.VISIBLE
                        ivImage.setImageBitmap(bmp)
                        ivImage.setOnClickListener { onAttachmentClick(msg) }
                    } else {
                        layoutChip.visibility = View.VISIBLE
                        ivIcon.setImageResource(R.drawable.ic_file)
                        tvAttachmentName.text = msg.attachmentName.ifBlank { "Image" }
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
