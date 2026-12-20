package com.voltpulse.tracker

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast

/**
 * Invisible trampoline for launcher (long-press) shortcuts. Fires the matching TrackerService
 * action directly — same code path as the widget and the Quick Settings tile — and finishes
 * immediately, without going through the app-lock screen, so a shortcut acts instantly like a
 * physical button instead of opening the full app.
 */
class ShortcutActionActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val label = when (intent.getStringExtra(EXTRA_ACTION)) {
            ACTION_TOGGLE_TRACKING -> {
                val startingNow = !Prefs.isTracking(this)
                fireService(if (startingNow) TrackerService.ACTION_START else TrackerService.ACTION_STOP)
                if (startingNow) "Tracking started" else "Tracking stopped"
            }
            ACTION_SOS -> {
                fireService(TrackerService.ACTION_SOS)
                "SOS sent"
            }
            else -> null
        }
        if (label != null) Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun fireService(action: String) {
        val svcIntent = Intent(this, TrackerService::class.java).setAction(action)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svcIntent) else startService(svcIntent)
    }

    companion object {
        const val EXTRA_ACTION = "voltpulse.shortcut_action"
        const val ACTION_TOGGLE_TRACKING = "toggle_tracking"
        const val ACTION_SOS = "send_sos"
    }
}
