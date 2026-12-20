package com.voltpulse.tracker

import android.content.Context
import org.json.JSONArray

object Prefs {
    private const val NAME = "voltpulse_prefs"
    private fun prefs(ctx: Context) = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun getDeviceKey(ctx: Context): String = prefs(ctx).getString("device_key", "") ?: ""
    fun setDeviceKey(ctx: Context, v: String) { prefs(ctx).edit().putString("device_key", v).apply() }

    fun getServerUrl(ctx: Context): String =
        prefs(ctx).getString("server_url", "https://voltpulse-xroo.onrender.com") ?: ""
    fun setServerUrl(ctx: Context, v: String) { prefs(ctx).edit().putString("server_url", v).apply() }

    fun isTracking(ctx: Context): Boolean = prefs(ctx).getBoolean("tracking", false)
    fun setTracking(ctx: Context, v: Boolean) { prefs(ctx).edit().putBoolean("tracking", v).apply() }

    // ping interval in ms, selectable in the app (5s / 15s / 30s / 60s)
    fun getIntervalMs(ctx: Context): Long = prefs(ctx).getLong("interval_ms", 5000L)
    fun setIntervalMs(ctx: Context, v: Long) { prefs(ctx).edit().putLong("interval_ms", v).apply() }

    fun getLastSyncAt(ctx: Context): Long = prefs(ctx).getLong("last_sync_at", 0L)
    fun setLastSyncAt(ctx: Context, v: Long) { prefs(ctx).edit().putLong("last_sync_at", v).apply() }
    fun getLastSyncOk(ctx: Context): Boolean = prefs(ctx).getBoolean("last_sync_ok", false)
    fun setLastSyncOk(ctx: Context, v: Boolean) { prefs(ctx).edit().putBoolean("last_sync_ok", v).apply() }

    // ---- small offline queue: pings that failed to upload, retried on the next attempt ----
    private const val MAX_QUEUE = 200
    @Synchronized
    fun queueAdd(ctx: Context, json: String) {
        val arr = queueAll(ctx)
        arr.put(org.json.JSONObject(json))
        while (arr.length() > MAX_QUEUE) arr.remove(0)
        prefs(ctx).edit().putString("pending_queue", arr.toString()).apply()
    }
    @Synchronized
    fun queueAll(ctx: Context): JSONArray {
        val raw = prefs(ctx).getString("pending_queue", "[]") ?: "[]"
        return try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
    }
    @Synchronized
    fun queueSet(ctx: Context, arr: JSONArray) {
        prefs(ctx).edit().putString("pending_queue", arr.toString()).apply()
    }
    fun queueSize(ctx: Context): Int = queueAll(ctx).length()

    // version code the user tapped "Later" on, so we don't nag again for the same build
    fun getDismissedUpdateVersion(ctx: Context): Int = prefs(ctx).getInt("dismissed_update_version", 0)
    fun setDismissedUpdateVersion(ctx: Context, v: Int) { prefs(ctx).edit().putInt("dismissed_update_version", v).apply() }

    // ---- v1.2 settings ----
    // dark mode override: 0 = follow system, 1 = light, 2 = dark
    fun getDarkMode(ctx: Context): Int = prefs(ctx).getInt("dark_mode", 0)
    fun setDarkMode(ctx: Context, v: Int) { prefs(ctx).edit().putInt("dark_mode", v).apply() }

    fun isAppLockEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean("app_lock", false)
    fun setAppLockEnabled(ctx: Context, v: Boolean) { prefs(ctx).edit().putBoolean("app_lock", v).apply() }

    fun isSmartBatteryMode(ctx: Context): Boolean = prefs(ctx).getBoolean("smart_battery", true)
    fun setSmartBatteryMode(ctx: Context, v: Boolean) { prefs(ctx).edit().putBoolean("smart_battery", v).apply() }

    fun isWifiOnlyMode(ctx: Context): Boolean = prefs(ctx).getBoolean("wifi_only", false)
    fun setWifiOnlyMode(ctx: Context, v: Boolean) { prefs(ctx).edit().putBoolean("wifi_only", v).apply() }

    fun hasSeenTutorial(ctx: Context): Boolean = prefs(ctx).getBoolean("seen_tutorial", false)
    fun setSeenTutorial(ctx: Context, v: Boolean) { prefs(ctx).edit().putBoolean("seen_tutorial", v).apply() }

    fun getLastSummaryDay(ctx: Context): String = prefs(ctx).getString("last_summary_day", "") ?: ""
    fun setLastSummaryDay(ctx: Context, v: String) { prefs(ctx).edit().putString("last_summary_day", v).apply() }

    fun isDailySummaryEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean("daily_summary", false)
    fun setDailySummaryEnabled(ctx: Context, v: Boolean) { prefs(ctx).edit().putBoolean("daily_summary", v).apply() }

    // hour of day (0-23, local time) the daily summary notification fires at; default 8pm
    fun getSummaryHour(ctx: Context): Int = prefs(ctx).getInt("summary_hour", 20)
    fun setSummaryHour(ctx: Context, v: Int) { prefs(ctx).edit().putInt("summary_hour", v).apply() }

    // ---- last known fix, persisted so the home-screen widget can show it without the app open ----
    fun setLastLocation(ctx: Context, lat: Double, lng: Double, ts: Long) {
        prefs(ctx).edit()
            .putFloat("last_lat", lat.toFloat())
            .putFloat("last_lng", lng.toFloat())
            .putLong("last_fix_at", ts)
            .apply()
    }
    fun getLastLat(ctx: Context): Double? =
        if (prefs(ctx).contains("last_lat")) prefs(ctx).getFloat("last_lat", 0f).toDouble() else null
    fun getLastLng(ctx: Context): Double? =
        if (prefs(ctx).contains("last_lng")) prefs(ctx).getFloat("last_lng", 0f).toDouble() else null
    fun getLastFixAt(ctx: Context): Long = prefs(ctx).getLong("last_fix_at", 0L)

    // ---- v1.5: Wi-Fi home automation (auto-track when leaving/arriving home Wi-Fi) ----
    fun isWifiAutoTrackEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean("wifi_auto_track", false)
    fun setWifiAutoTrackEnabled(ctx: Context, v: Boolean) { prefs(ctx).edit().putBoolean("wifi_auto_track", v).apply() }

    // SSID without surrounding quotes
    fun getHomeSsid(ctx: Context): String = prefs(ctx).getString("home_ssid", "") ?: ""
    fun setHomeSsid(ctx: Context, v: String) { prefs(ctx).edit().putString("home_ssid", v).apply() }

    // whether the last Wi-Fi check found us connected to the home network (to detect the transition)
    fun isOnHomeWifi(ctx: Context): Boolean = prefs(ctx).getBoolean("on_home_wifi", false)
    fun setOnHomeWifi(ctx: Context, v: Boolean) { prefs(ctx).edit().putBoolean("on_home_wifi", v).apply() }

    // ---- v1.5: Tasker/Automate-style remote broadcast intents (off by default: see RemoteActionReceiver) ----
    fun isRemoteActionsEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean("remote_actions", false)
    fun setRemoteActionsEnabled(ctx: Context, v: Boolean) { prefs(ctx).edit().putBoolean("remote_actions", v).apply() }
}
