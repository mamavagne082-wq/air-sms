package com.airhybrid.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.airhybrid.app.core.AppStore

/**
 * Restarts the silent RelayService background call & message listener after device reboot
 * or app update — only when the user is already signed in.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == "android.intent.action.QUICKBOOT_POWERON"
        ) {
            val store = AppStore.getInstance(context)
            if (store.isSignedIn) {
                RelayService.start(context)
            }
        }
    }
}
