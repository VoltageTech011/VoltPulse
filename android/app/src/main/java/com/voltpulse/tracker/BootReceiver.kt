package com.voltpulse.tracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && Prefs.isTracking(context)) {
            val i = Intent(context, TrackerService::class.java).setAction(TrackerService.ACTION_START)
            ContextCompat.startForegroundService(context, i)
        }
    }
}
