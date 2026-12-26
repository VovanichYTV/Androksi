package com.androksi

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restarts the proxy after a device reboot if the user enabled auto-start. */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != "android.intent.action.QUICKBOOT_POWERON"
        ) return

        val prefs = Prefs(context)
        if (!prefs.autoStart) return

        runCatching { ProxyService.start(context) }
    }
}