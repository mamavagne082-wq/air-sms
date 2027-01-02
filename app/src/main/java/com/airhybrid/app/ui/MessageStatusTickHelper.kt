package com.airhybrid.app.ui

import android.content.res.ColorStateList
import android.view.View
import android.widget.ImageView
import androidx.core.content.ContextCompat
import com.airhybrid.app.R
import com.airhybrid.app.core.MessageStatus

/**
 * Single Source of Truth for message delivery ticks used identically in BOTH
 * the Home `Chats` list preview row (`PeerAdapter`) and inside `ChatScreen` (`ChatAdapter`).
 *
 * - PENDING   -> Clock icon (grey)
 * - SENT      -> Single tick (grey)
 * - DELIVERED -> Double tick (grey)
 * - READ      -> Double tick (blue/cyan)
 */
object MessageStatusTickHelper {

    fun bindTick(
        imageView: ImageView?,
        status: MessageStatus,
        isVisible: Boolean
    ) {
        if (imageView == null) return
        if (!isVisible) {
            imageView.visibility = View.GONE
            return
        }
        val ctx = imageView.context
        imageView.visibility = View.VISIBLE
        when (status) {
            MessageStatus.PENDING -> {
                imageView.setImageResource(R.drawable.ic_clock)
                imageView.imageTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(ctx, R.color.wa_text_secondary)
                )
            }
            MessageStatus.PENDING_MESH -> {
                imageView.setImageResource(R.drawable.ic_clock)
                imageView.imageTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(ctx, R.color.status_mesh)
                )
            }
            MessageStatus.SENT -> {
                imageView.setImageResource(R.drawable.ic_check)
                imageView.imageTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(ctx, R.color.wa_text_secondary)
                )
            }
            MessageStatus.DELIVERED -> {
                imageView.setImageResource(R.drawable.ic_double_check)
                imageView.imageTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(ctx, R.color.wa_text_secondary)
                )
            }
            MessageStatus.READ -> {
                imageView.setImageResource(R.drawable.ic_double_check)
                imageView.imageTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(ctx, R.color.wa_blue_tick)
                )
            }
        }
    }
}
