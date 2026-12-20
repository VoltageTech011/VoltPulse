package com.voltpulse.tracker

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build

/**
 * Starts tracking automatically when the phone disconnects from the configured home Wi-Fi
 * network, and stops it when the phone reconnects at home. Uses ConnectivityManager's
 * PendingIntent-based network callback (API 26+), which the system redelivers on its own even if
 * this app's process isn't running — no separate always-on service needed, unlike a plain
 * registered NetworkCallback which only fires while a process is alive to hold it.
 */
object WifiHomeAutomation {

    private const val ACTION_WIFI_CALLBACK = "com.voltpulse.tracker.action.WIFI_NETWORK_CALLBACK"

    private fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, WifiHomeReceiver::class.java).setAction(ACTION_WIFI_CALLBACK)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        return PendingIntent.getBroadcast(context, 0, intent, flags)
    }

    fun start(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            cm.registerNetworkCallback(request, pendingIntent(context))
            // Seed the current state so the very next change is detected correctly.
            Prefs.setOnHomeWifi(context, isCurrentlyOnHomeWifi(context))
        } catch (_: Exception) {
            // Already registered, or the OS refused it — safe to ignore, this is best-effort.
        }
    }

    fun stop(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.unregisterNetworkCallback(pendingIntent(context))
        } catch (_: Exception) {
            // Wasn't registered — fine.
        }
    }

    fun restartIfEnabled(context: Context) {
        if (Prefs.isWifiAutoTrackEnabled(context) && Prefs.getHomeSsid(context).isNotEmpty()) start(context)
    }

    /** Reads the current connection's SSID, without the surrounding quotes WifiManager returns it with. */
    fun currentSsid(context: Context): String? {
        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val raw = wm.connectionInfo?.ssid ?: return null
            if (raw == "<unknown ssid>" || raw.isEmpty()) null else raw.trim('"')
        } catch (_: Exception) {
            null
        }
    }

    fun isCurrentlyOnHomeWifi(context: Context): Boolean {
        val home = Prefs.getHomeSsid(context)
        if (home.isEmpty()) return false
        return currentSsid(context)?.equals(home, ignoreCase = false) == true
    }

    /** Called from WifiHomeReceiver whenever the system reports a Wi-Fi connectivity change. */
    fun onWifiChanged(context: Context) {
        if (!Prefs.isWifiAutoTrackEnabled(context)) return
        val home = Prefs.getHomeSsid(context)
        if (home.isEmpty()) return

        val nowOnHome = isCurrentlyOnHomeWifi(context)
        val wasOnHome = Prefs.isOnHomeWifi(context)
        if (nowOnHome == wasOnHome) return
        Prefs.setOnHomeWifi(context, nowOnHome)

        val action = if (nowOnHome) {
            // Arrived home: stop tracking (if it was auto-started).
            if (!Prefs.isTracking(context)) return
            TrackerService.ACTION_STOP
        } else {
            // Left home: start tracking.
            if (Prefs.isTracking(context)) return
            TrackerService.ACTION_START
        }
        val svcIntent = Intent(context, TrackerService::class.java).setAction(action)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(svcIntent) else context.startService(svcIntent)
    }
}
