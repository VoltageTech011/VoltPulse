package com.voltpulse.tracker

import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tile: one tap from the notification shade sends an SOS, exactly like the
 * in-app button and the tracking notification's "Send SOS" action — same TrackerService.ACTION_SOS
 * path, no separate logic to keep correct.
 */
class SosTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refresh()
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, TrackerService::class.java).setAction(TrackerService.ACTION_SOS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
        // Brief visual confirmation that the tap registered, then settle back to the resting state.
        qsTile?.let {
            it.state = Tile.STATE_ACTIVE
            it.label = "SOS sent"
            it.updateTile()
        }
        qsTile?.let { tile ->
            android.os.Handler(mainLooper).postDelayed({
                tile.state = Tile.STATE_INACTIVE
                tile.label = "VoltPulse SOS"
                tile.updateTile()
            }, 2500)
        }
    }

    private fun refresh() {
        qsTile?.let {
            it.label = "VoltPulse SOS"
            it.icon = Icon.createWithResource(this, R.drawable.ic_notification)
            it.state = Tile.STATE_INACTIVE
            it.updateTile()
        }
    }
}
