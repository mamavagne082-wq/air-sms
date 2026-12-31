package com.airhybrid.app.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ImageSpan
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.airhybrid.app.R
import com.airhybrid.app.core.StaffRole

/**
 * Reusable Facebook/Instagram-style Verified Checkmark Badge renderer:
 * - OWNER: Royal Gold verified badge
 * - ADMIN: Classic Facebook/Instagram Blue Verified Checkmark (#1877F2 + white ✓)
 * - MODERATOR: Teal shield checkmark
 * - USER: Clean plain Display Name (no badge)
 *
 * Strictly NEVER invoked in Anonymous Stranger Chat so identities stay hidden there.
 */
object VerifiedBadgeHelper {

    fun bindNameWithBadge(
        textView: TextView,
        displayName: String,
        role: StaffRole,
        suffixText: String = ""
    ) {
        if (role == StaffRole.USER) {
            textView.text = if (suffixText.isNotEmpty()) "$displayName $suffixText" else displayName
            return
        }
        val sb = SpannableStringBuilder(displayName)
        appendBadgeSpan(sb, textView, role)
        if (suffixText.isNotEmpty()) {
            sb.append(" ").append(suffixText)
        }
        textView.text = sb
    }

    fun appendBadgeSpan(
        sb: SpannableStringBuilder,
        textView: TextView,
        role: StaffRole
    ) {
        val drawable = buildSizedBadgeDrawable(textView, role) ?: return
        sb.append("  ")
        val spanStart = sb.length - 1
        sb.setSpan(CenteredImageSpan(drawable), spanStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun buildSizedBadgeDrawable(textView: TextView, role: StaffRole): Drawable? {
        if (role == StaffRole.USER) return null
        val iconRes = when (role) {
            StaffRole.OWNER -> R.drawable.ic_verified_owner
            StaffRole.ADMIN -> R.drawable.ic_verified_admin
            StaffRole.MODERATOR -> R.drawable.ic_verified_mod
            StaffRole.USER -> 0
        }
        val drawable = if (iconRes != 0) ContextCompat.getDrawable(textView.context, iconRes)?.mutate() else null
            ?: return null
        val density = textView.resources.displayMetrics.density
        val sizePx = (textView.textSize * 0.92f).toInt().coerceIn((14 * density).toInt(), (24 * density).toInt())
        drawable.setBounds(0, 0, sizePx, sizePx)
        return drawable
    }

    private class CenteredImageSpan(drawable: Drawable) : ImageSpan(drawable) {
        override fun draw(
            canvas: Canvas,
            text: CharSequence,
            start: Int,
            end: Int,
            x: Float,
            top: Int,
            y: Int,
            bottom: Int,
            paint: Paint
        ) {
            val b = drawable
            val fm = paint.fontMetricsInt
            val transY = y + (fm.descent + fm.ascent) / 2 - b.bounds.height() / 2
            canvas.save()
            canvas.translate(x, transY.toFloat())
            b.draw(canvas)
            canvas.restore()
        }
    }
}
