package com.voltpulse.tracker

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.StatFs
import java.text.DecimalFormat

/**
 * Self-device diagnostics only: this phone's own memory, storage, battery and network state.
 * Deliberately does NOT read other apps' processes or usage — that's a different, far more
 * privacy-sensitive permission this app doesn't ask for.
 */
object SystemMonitor {
    private fun fmtGb(bytes: Long): String = DecimalFormat("#.#").format(bytes / 1073741824.0) + " GB"

    fun ramSummary(ctx: Context): String {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        val freePct = if (info.totalMem > 0) (info.availMem * 100 / info.totalMem) else 0
        return "${fmtGb(info.availMem)} free ($freePct%)" + if (info.lowMemory) " \u2014 low memory" else ""
    }

    fun storageSummary(): String {
        return try {
            val stat = StatFs(android.os.Environment.getDataDirectory().path)
            val free = stat.availableBytes
            val total = stat.totalBytes
            val pct = if (total > 0) (free * 100 / total) else 0
            "${fmtGb(free)} free ($pct%)"
        } catch (_: Exception) { "Unavailable" }
    }

    fun batterySummary(ctx: Context): String {
        return try {
            val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val temp = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
            val health = intent?.getIntExtra(BatteryManager.EXTRA_HEALTH, -1) ?: -1
            val healthStr = when (health) {
                BatteryManager.BATTERY_HEALTH_GOOD -> "Good"
                BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Overheating"
                BatteryManager.BATTERY_HEALTH_DEAD -> "Dead"
                BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "Over-voltage"
                BatteryManager.BATTERY_HEALTH_COLD -> "Cold"
                else -> "Unknown"
            }
            val tempStr = if (temp >= 0) ", ${temp / 10.0}\u00b0C" else ""
            "$healthStr$tempStr"
        } catch (_: Exception) { "Unavailable" }
    }

    fun networkSummary(ctx: Context): String {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork ?: return "No connection"
            val caps = cm.getNetworkCapabilities(net) ?: return "No connection"
            val type = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile data"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
                else -> "Connected"
            }
            val metered = if (cm.isActiveNetworkMetered) " (metered)" else ""
            type + metered
        } catch (_: Exception) { "Unavailable" }
    }

    fun isOnWifi(ctx: Context): Boolean {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        } catch (_: Exception) { false }
    }

    fun isCharging(ctx: Context): Boolean {
        return try {
            val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        } catch (_: Exception) { false }
    }

    fun batteryPercent(ctx: Context): Int {
        return try {
            val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        } catch (_: Exception) { -1 }
    }
}
