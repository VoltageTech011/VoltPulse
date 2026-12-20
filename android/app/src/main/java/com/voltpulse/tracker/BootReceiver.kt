package com.voltpulse.tracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (Prefs.isTracking(context)) {
            val i = Intent(context, TrackerService::class.java).setAction(TrackerService.ACTION_START)
            ContextCompat.startForegroundService(context, i)
        }
        // Alarms set with AlarmManager don't survive a reboot, so re-arm the daily summary here.
        if (Prefs.isDailySummaryEnabled(context)) {
            DailySummaryReceiver.schedule(context)
        }
        // Network callbacks don't survive a reboot either — re-register if the user enabled this.
        WifiHomeAutomation.restartIfEnabled(context)
    }
}
