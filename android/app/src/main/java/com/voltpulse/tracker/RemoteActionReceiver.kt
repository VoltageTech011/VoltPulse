package com.voltpulse.tracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * Lets automation apps (Tasker, Automate, MacroDroid, etc.) trigger VoltPulse actions by
 * sending an explicit broadcast to this receiver (package com.voltpulse.tracker, class
 * RemoteActionReceiver) with one of the actions below. Exported so any app can address it, which
 * is why it's gated behind a Settings toggle that defaults to OFF — see Prefs.isRemoteActionsEnabled.
 *
 * Supported actions:
 *   com.voltpulse.tracker.action.START_TRACKING
 *   com.voltpulse.tracker.action.STOP_TRACKING
 *   com.voltpulse.tracker.action.SEND_SOS
 */
class RemoteActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (!Prefs.isRemoteActionsEnabled(context)) return

        val serviceAction = when (intent.action) {
            ACTION_START_TRACKING -> TrackerService.ACTION_START
            ACTION_STOP_TRACKING -> TrackerService.ACTION_STOP
            ACTION_SEND_SOS -> TrackerService.ACTION_SOS
            else -> return
        }
        val svcIntent = Intent(context, TrackerService::class.java).setAction(serviceAction)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(svcIntent) else context.startService(svcIntent)
    }

    companion object {
        const val ACTION_START_TRACKING = "com.voltpulse.tracker.action.START_TRACKING"
        const val ACTION_STOP_TRACKING = "com.voltpulse.tracker.action.STOP_TRACKING"
        const val ACTION_SEND_SOS = "com.voltpulse.tracker.action.SEND_SOS"
    }
}
