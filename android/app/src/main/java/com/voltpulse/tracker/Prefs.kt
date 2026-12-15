package com.voltpulse.tracker

import android.content.Context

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
}
