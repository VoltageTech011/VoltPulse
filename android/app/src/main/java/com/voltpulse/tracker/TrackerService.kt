package com.voltpulse.tracker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class TrackerService : Service(), LocationListener {

    companion object {
        const val CHANNEL_ID = "voltpulse_tracking"
        const val NOTIF_ID = 1
        const val ACTION_START = "com.voltpulse.tracker.START"
        const val ACTION_STOP = "com.voltpulse.tracker.STOP"
        const val ACTION_SOS = "com.voltpulse.tracker.SOS"
        private const val WAKELOCK_RENEW_MS = 55 * 60 * 1000L // renew well before Android's 1h cap matters
        private const val FRESH_FIX_TIMEOUT_MS = 8000L
        const val ACTION_FIX = "com.voltpulse.tracker.FIX"
        const val EXTRA_LAT = "lat"
        const val EXTRA_LNG = "lng"
    }

    private lateinit var locationManager: LocationManager
    private var wakeLock: PowerManager.WakeLock? = null
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastSentAt = 0L
    private var running = false

    override fun onCreate() {
        super.onCreate()
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        createChannel()
        // Android requires startForeground() within seconds of any service start, tracking or not.
        startForeground(NOTIF_ID, buildNotification("Starting\u2026"))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                Prefs.setTracking(this, false)
                stopTracking()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SOS -> {
                handleSos()
                // If we weren't already tracking, this was a one-shot SOS call — don't linger as a
                // phantom "tracking" notification once it's sent.
                if (!running && !Prefs.isTracking(this)) {
                    mainHandler.postDelayed({ if (!running) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() } }, 12000)
                }
                return START_STICKY
            }
            ACTION_START -> startTracking()
            null -> {
                // System-restarted the process. Only resume if the user actually had tracking on.
                if (Prefs.isTracking(this)) startTracking() else { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return START_NOT_STICKY }
            }
        }
        return START_STICKY
    }

    private fun startTracking() {
        if (running) return
        running = true
        acquireWakeLock()
        requestUpdates()
        fetchInitialFix()
        flushQueue()
        updateNotification("Waiting for a location fix\u2026")
        VoltPulseWidgetProvider.pushUpdate(this)
    }

    private fun stopTracking() {
        running = false
        try { locationManager.removeUpdates(this) } catch (_: Exception) {}
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        VoltPulseWidgetProvider.pushUpdate(this)
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VoltPulse::Tracking").apply {
            setReferenceCounted(false)
            acquire(WAKELOCK_RENEW_MS + 60000L)
        }
        // Renew periodically instead of relying on one long-lived lock, so a fix taken hours into
        // a trip doesn't silently lose CPU wakeups near the end of the hold.
        mainHandler.postDelayed({ if (running) acquireWakeLock() }, WAKELOCK_RENEW_MS)
    }

    private fun requestUpdates() {
        try {
            val intervalMs = Prefs.getIntervalMs(this)
            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, intervalMs, 0f, this, Looper.getMainLooper())
            }
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, intervalMs, 0f, this, Looper.getMainLooper())
            }
        } catch (_: SecurityException) {
            // Permission not granted yet; MainActivity requests it before starting this service.
        }
    }

    private fun fetchInitialFix() {
        // Don't leave the dashboard blank until the first periodic callback arrives.
        try {
            val last = bestLastKnown()
            if (last != null) { sendLocation(last, sos = false); updateNotification(last) }
        } catch (_: SecurityException) { /* no permission yet */ }
    }

    private fun bestLastKnown(): Location? = try {
        val gps = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
        val net = locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
        when {
            gps != null && net != null -> if (gps.time >= net.time) gps else net
            gps != null -> gps
            else -> net
        }
    } catch (_: SecurityException) { null }

    override fun onLocationChanged(location: Location) {
        sendLocation(location, sos = false)
        updateNotification(location)
    }

    private fun updateNotification(location: Location) {
        val text = "Last update: ${"%.5f".format(location.latitude)}, ${"%.5f".format(location.longitude)}"
        updateNotification(text)
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    /** Requests a single fresh fix with a timeout, falling back to the best cached fix, never silently dropping. */
    private fun handleSos() {
        var resolved = false
        val timeoutRunnable = Runnable {
            if (resolved) return@Runnable
            resolved = true
            try { locationManager.removeUpdates(sosListener) } catch (_: Exception) {}
            val fallback = bestLastKnown()
            if (fallback != null) sendLocation(fallback, sos = true, stale = true)
            else sendSosWithoutLocation()
        }
        try {
            locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0L, 0f, sosListener, Looper.getMainLooper())
            locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 0L, 0f, sosListener, Looper.getMainLooper())
            mainHandler.postDelayed(timeoutRunnable, FRESH_FIX_TIMEOUT_MS)
        } catch (_: SecurityException) {
            sendSosWithoutLocation()
        }
    }

    private val sosListener = object : LocationListener {
        private var done = false
        override fun onLocationChanged(location: Location) {
            if (done) return
            done = true
            try { locationManager.removeUpdates(this) } catch (_: Exception) {}
            sendLocation(location, sos = true)
        }
    }

    private fun sendSosWithoutLocation() {
        updateNotification("SOS: no location fix available yet \u2014 will retry")
        val body = JSONObject().apply { put("sos", true); put("ts", System.currentTimeMillis()); put("noFix", true) }
        dispatch(body)
    }

    /** The user-picked interval, stretched out automatically on low battery when smart mode is on. */
    private fun effectiveIntervalMs(): Long {
        val base = Prefs.getIntervalMs(this)
        if (!Prefs.isSmartBatteryMode(this) || SystemMonitor.isCharging(this)) return base
        val pct = SystemMonitor.batteryPercent(this)
        return when {
            pct in 0..15 -> (base * 6).coerceAtMost(300000L)
            pct in 16..30 -> base * 3
            else -> base
        }
    }

    private fun broadcastFix(location: Location) {
        try {
            val i = Intent(ACTION_FIX).setPackage(packageName)
                .putExtra(EXTRA_LAT, location.latitude)
                .putExtra(EXTRA_LNG, location.longitude)
            sendBroadcast(i)
        } catch (_: Exception) { }
    }

    private fun sendLocation(location: Location, sos: Boolean, stale: Boolean = false) {
        broadcastFix(location)
        val now = System.currentTimeMillis()
        Prefs.setLastLocation(this, location.latitude, location.longitude, now)
        VoltPulseWidgetProvider.pushUpdate(this)
        val intervalMs = effectiveIntervalMs()
        if (!sos && now - lastSentAt < intervalMs) return
        lastSentAt = now

        val body = JSONObject().apply {
            put("lat", location.latitude)
            put("lng", location.longitude)
            put("acc", location.accuracy.toDouble())
            if (location.hasSpeed()) put("spd", location.speed.toDouble())
            if (location.hasBearing()) put("hdg", location.bearing.toDouble())
            if (location.hasAltitude()) put("alt", location.altitude)
            put("batt", batteryPercent())
            put("ts", now)
            if (sos) put("sos", true)
            if (stale) put("stale", true)
        }
        dispatch(body)
    }

    /** Sends one body now; on any failure (offline, bad response) it's queued for the next flush. */
    private fun dispatch(body: JSONObject) {
        val key = Prefs.getDeviceKey(this)
        val server = Prefs.getServerUrl(this).trimEnd('/')
        if (key.isEmpty() || server.isEmpty()) return
        if (!server.startsWith("https://")) {
            updateNotification("Server URL must start with https:// \u2014 edit it in the app")
            return
        }
        if (Prefs.isWifiOnlyMode(this) && !SystemMonitor.isOnWifi(this)) {
            Prefs.queueAdd(this, body.toString())
            updateNotification("Waiting for Wi-Fi to sync \u2014 ${Prefs.queueSize(this)} queued")
            return
        }

        executor.execute {
            val ok = postPing(server, key, body)
            Prefs.setLastSyncAt(this, System.currentTimeMillis())
            Prefs.setLastSyncOk(this, ok)
            if (!ok) Prefs.queueAdd(this, body.toString()) else flushQueue()
        }
    }

    private fun postPing(server: String, key: String, body: JSONObject): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL("$server/api/ping").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("x-device-key", key)
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            if (code in 200..299) {
                conn.inputStream.use { it.readBytes() }
                true
            } else {
                conn.errorStream?.use { it.readBytes() }
                // a bad device key or bad request will never succeed by retrying — drop those,
                // keep retrying anything that looks like a transient server issue
                code != 401 && code != 400
            }
        } catch (_: Exception) {
            false
        } finally {
            conn?.disconnect()
        }
    }

    /** Retries anything that failed to upload earlier, oldest first; stops at the first failure. */
    private fun flushQueue() {
        executor.execute {
            val key = Prefs.getDeviceKey(this)
            val server = Prefs.getServerUrl(this).trimEnd('/')
            if (key.isEmpty() || server.isEmpty() || !server.startsWith("https://")) return@execute
            val arr = Prefs.queueAll(this)
            var i = 0
            while (i < arr.length()) {
                val item = arr.getJSONObject(i)
                if (!postPing(server, key, item)) break
                i++
            }
            if (i > 0) {
                val remaining = org.json.JSONArray()
                for (j in i until arr.length()) remaining.put(arr.getJSONObject(j))
                Prefs.queueSet(this, remaining)
            }
        }
    }

    private fun batteryPercent(): Int {
        val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "VoltPulse tracking", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Shows that VoltPulse is sharing this device's location" }
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, TrackerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val sosIntent = PendingIntent.getService(
            this, 2, Intent(this, TrackerService::class.java).setAction(ACTION_SOS),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val pending = Prefs.queueSize(this)
        val fullText = if (pending > 0) "$text \u00b7 $pending queued" else text
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("VoltPulse is tracking this device")
            .setContentText(fullText)
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop tracking", stopIntent)
            .addAction(0, "Send SOS", sosIntent)
            .build()
    }

    override fun onDestroy() {
        stopTracking()
        mainHandler.removeCallbacksAndMessages(null)
        executor.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
