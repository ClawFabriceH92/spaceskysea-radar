package com.fabrice.spaceskysea.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Redémarre le suivi GPS après un reboot si l'option est active. Sans ce
 * receiver, l'interrupteur restait ON avec un service mort (rapport §2.8).
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        TrackingService.startIfEnabled(context)
    }
}
