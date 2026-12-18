package com.voltpulse.tracker

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Talks to this device's own read endpoints (such as /api/device/stats) using the device key as
 * the only credential — the same key the app already uses to push location, just reading that
 * same device's own data back. Never touches any other device or account.
 */
object DeviceApi {
    private val executor = Executors.newSingleThreadExecutor()

    fun execute(block: () -> Unit) = executor.execute(block)

    private fun server(ctx: Context) = Prefs.getServerUrl(ctx).trimEnd('/')
    private fun key(ctx: Context) = Prefs.getDeviceKey(ctx)

    fun fetchStats(ctx: Context): JSONObject? = getJson(ctx, "/api/device/stats")
    fun fetchEvents(ctx: Context): JSONObject? = getJson(ctx, "/api/device/events")
    fun fetchSummary(ctx: Context): JSONObject? = getJson(ctx, "/api/device/summary")

    fun askChat(ctx: Context, question: String): JSONObject? {
        val s = server(ctx)
        val k = key(ctx)
        if (s.isEmpty() || k.isEmpty() || !s.startsWith("https://")) return null
        var conn: HttpURLConnection? = null
        return try {
            conn = URL("$s/api/device/chat").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 20000
            conn.readTimeout = 25000
            conn.setRequestProperty("Content-Type", "application/json")
            val payload = JSONObject().put("key", k).put("question", question).toString()
            (conn.outputStream as OutputStream).use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { it.readBytes() }?.toString(Charsets.UTF_8) ?: return null
            JSONObject(text)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun getJson(ctx: Context, path: String): JSONObject? {
        val s = server(ctx)
        val k = key(ctx)
        if (s.isEmpty() || k.isEmpty() || !s.startsWith("https://")) return null
        var conn: HttpURLConnection? = null
        return try {
            val u = Uri.parse("$s$path").buildUpon().appendQueryParameter("key", k).build()
            conn = URL(u.toString()).openConnection() as HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { it.readBytes() }?.toString(Charsets.UTF_8) ?: return null
            JSONObject(text)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
