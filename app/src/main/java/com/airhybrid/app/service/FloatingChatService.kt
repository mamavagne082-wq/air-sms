package com.airhybrid.app.service

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.airhybrid.app.MainActivity
import com.airhybrid.app.R
import com.airhybrid.app.core.RouteMode
import kotlin.math.abs

/**
 * Optional draggable floating chat-head overlay (SYSTEM_ALERT_WINDOW).
 * Displays a compact bubble with an unread badge and the subtle route status dot.
 */
class FloatingChatService : Service() {

    private var windowManager: WindowManager? = null
    private var bubbleView: View? = null
    private var badgeView: TextView? = null
    private var dotView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        createBubble()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_UPDATE_BADGE -> {
                val count = intent.getIntExtra(EXTRA_COUNT, 0)
                updateBadgeUi(count)
            }
            ACTION_UPDATE_ROUTE -> {
                val routeName = intent.getStringExtra(EXTRA_ROUTE) ?: RouteMode.MESH.name
                val mode = runCatching { RouteMode.valueOf(routeName) }.getOrDefault(RouteMode.MESH)
                updateDotUi(mode)
            }
            ACTION_STOP -> stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        bubbleView?.let { runCatching { windowManager?.removeView(it) } }
        bubbleView = null
        super.onDestroy()
    }

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    private fun createBubble() {
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val view = LayoutInflater.from(this).inflate(R.layout.layout_floating_chat, null)
        badgeView = view.findViewById(R.id.tvFloatingBadge)
        dotView = view.findViewById(R.id.viewFloatingDot)

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 260
        }

        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) moved = true
                    params.x = initialX + dx
                    params.y = initialY + dy
                    runCatching { windowManager?.updateViewLayout(view, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        val open = Intent(this, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        }
                        startActivity(open)
                    }
                    true
                }
                else -> false
            }
        }

        layoutParams = params
        bubbleView = view
        runCatching { windowManager?.addView(view, params) }
    }

    private fun updateBadgeUi(count: Int) {
        val tv = badgeView ?: return
        if (count > 0) {
            tv.visibility = View.VISIBLE
            tv.text = if (count > 99) "99+" else count.toString()
        } else {
            tv.visibility = View.GONE
        }
    }

    private fun updateDotUi(mode: RouteMode) {
        val dot = dotView ?: return
        val colorRes = when (mode) {
            RouteMode.ONLINE -> R.color.status_online
            RouteMode.LAN -> R.color.status_lan
            RouteMode.MESH -> R.color.status_mesh
        }
        dot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))
    }

    companion object {
        private const val ACTION_UPDATE_BADGE = "com.airhybrid.app.UPDATE_BADGE"
        private const val ACTION_UPDATE_ROUTE = "com.airhybrid.app.UPDATE_ROUTE"
        private const val ACTION_STOP = "com.airhybrid.app.STOP_FLOATING"
        private const val EXTRA_COUNT = "count"
        private const val EXTRA_ROUTE = "route"

        fun show(context: Context) {
            if (!Settings.canDrawOverlays(context)) return
            runCatching { context.startService(Intent(context, FloatingChatService::class.java)) }
        }

        fun hide(context: Context) {
            runCatching { context.stopService(Intent(context, FloatingChatService::class.java)) }
        }

        fun updateBadge(context: Context, count: Int) {
            if (!Settings.canDrawOverlays(context)) return
            runCatching {
                val intent = Intent(context, FloatingChatService::class.java).apply {
                    action = ACTION_UPDATE_BADGE
                    putExtra(EXTRA_COUNT, count)
                }
                context.startService(intent)
            }
        }

        fun updateRoute(context: Context, mode: RouteMode) {
            if (!Settings.canDrawOverlays(context)) return
            runCatching {
                val intent = Intent(context, FloatingChatService::class.java).apply {
                    action = ACTION_UPDATE_ROUTE
                    putExtra(EXTRA_ROUTE, mode.name)
                }
                context.startService(intent)
            }
        }
    }
}
