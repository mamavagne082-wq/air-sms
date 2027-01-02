package com.airhybrid.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.airhybrid.app.core.AppStore

/**
 * Restarts RelayService after device reboot or app update ONLY if the user explicitly enabled
 * Sticky Background Mode. When OFF (default), FCM handles background wakeups without any sticky notification.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "com.airhybrid.app.RESTART_RELAY"
        ) {
            val store = AppStore.getInstance(context)
            if (store.isSignedIn && store.stickyBackgroundEnabled) {
                RelayService.start(context)
            }
        }
    }
}
