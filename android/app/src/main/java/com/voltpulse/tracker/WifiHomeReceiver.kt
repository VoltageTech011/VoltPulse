package com.voltpulse.tracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Receives the PendingIntent-based network callback registered by WifiHomeAutomation. */
class WifiHomeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        WifiHomeAutomation.onWifiChanged(context)
    }
}
