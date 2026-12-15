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
import android.os.IBinder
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
        const val MIN_INTERVAL_MS = 5000L
        const val ACTION_SOS = "com.voltpulse.tracker.SOS"
    }

    private lateinit var locationManager: LocationManager
    private var wakeLock: PowerManager.WakeLock? = null
    private val executor = Executors.newSingleThreadExecutor()
    private var lastSentAt = 0L

    override fun onCreate() {
        super.onCreate()
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        createChannel()
        startForeground(NOTIF_ID, buildNotification("Waiting for location…"))

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VoltPulse::Tracking").apply {
            setReferenceCounted(false)
            acquire(10 * 60 * 60 * 1000L)
        }
        requestUpdates()
    }

    private fun requestUpdates() {
        try {
            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, MIN_INTERVAL_MS, 0f, this)
            }
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, MIN_INTERVAL_MS, 0f, this)
            }
        } catch (_: SecurityException) {
            // Permission not granted yet; MainActivity requests it before starting this service.
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_SOS) {
            val last = try {
                locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                    ?: locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            } catch (_: SecurityException) { null }
            last?.let { sendLocation(it, sos = true) }
        }
        return START_STICKY
    }

    override fun onLocationChanged(location: Location) {
        sendLocation(location, sos = false)
        updateNotification(location)
    }

    private fun updateNotification(location: Location) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val text = "Last update: ${"%.5f".format(location.latitude)}, ${"%.5f".format(location.longitude)}"
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun sendLocation(location: Location, sos: Boolean) {
        val now = System.currentTimeMillis()
        if (!sos && now - lastSentAt < MIN_INTERVAL_MS) return
        lastSentAt = now

        val key = Prefs.getDeviceKey(this)
        val server = Prefs.getServerUrl(this).trimEnd('/')
        if (key.isEmpty() || server.isEmpty()) return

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
        }

        executor.execute {
            try {
                val conn = URL("$server/api/ping").openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.connectTimeout = 15000
                conn.readTimeout = 15000
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("x-device-key", key)
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
                conn.inputStream.use { it.readBytes() }
                conn.disconnect()
            } catch (_: Exception) {
                // Offline — the next location fix will simply try again.
            }
        }
    }

    private fun batteryPercent(): Int {
        val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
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
        val pendingIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("VoltPulse is tracking this device")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .build()
    }

    override fun onDestroy() {
        try { locationManager.removeUpdates(this) } catch (_: Exception) {}
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
