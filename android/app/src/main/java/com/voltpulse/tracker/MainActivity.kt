package com.voltpulse.tracker

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.text.DateFormat
import java.util.Date

class MainActivity : AppCompatActivity() {

    private lateinit var keyField: EditText
    private lateinit var urlField: EditText
    private lateinit var toggleBtn: Button
    private lateinit var statusView: TextView
    private lateinit var syncInfoView: TextView
    private lateinit var intervalGroup: RadioGroup
    private val uiHandler = Handler(Looper.getMainLooper())
    private var refreshing = false

    private val requestLocationPerms = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val locationGranted = (result[Manifest.permission.ACCESS_FINE_LOCATION] == true) ||
            (result[Manifest.permission.ACCESS_COARSE_LOCATION] == true)
        // Notification permission is independent of location on Android 13+: a "no" there
        // shouldn't block tracking, it just means the required foreground notification may be
        // less visible. We request it alongside for convenience but never gate on it.
        if (locationGranted) requestBackgroundThenStart()
        else statusView.text = "Status: location permission denied \u2014 tracking needs it to work"
    }

    private val requestBackground = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            statusView.text = "Status: background location denied \u2014 tracking will pause once the app is closed.\n" +
                "You can allow \u201cAll the time\u201d later from Android Settings \u2192 Apps \u2192 VoltPulse \u2192 Permissions."
        }
        actuallyStart()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        keyField = findViewById(R.id.deviceKey)
        urlField = findViewById(R.id.serverUrl)
        toggleBtn = findViewById(R.id.toggleBtn)
        statusView = findViewById(R.id.status)
        syncInfoView = findViewById(R.id.syncInfo)
        intervalGroup = findViewById(R.id.intervalGroup)
        val sosBtn = findViewById<Button>(R.id.sosBtn)

        keyField.setText(Prefs.getDeviceKey(this))
        urlField.setText(Prefs.getServerUrl(this))
        selectIntervalRadio(Prefs.getIntervalMs(this))
        intervalGroup.setOnCheckedChangeListener { _, checkedId ->
            val ms = when (checkedId) {
                R.id.int5 -> 5000L
                R.id.int15 -> 15000L
                R.id.int30 -> 30000L
                R.id.int60 -> 60000L
                else -> 5000L
            }
            Prefs.setIntervalMs(this, ms)
        }
        updateToggleLabel()

        toggleBtn.setOnClickListener {
            if (Prefs.isTracking(this)) stopTracking() else beginStartFlow()
        }
        sosBtn.setOnClickListener {
            Prefs.setDeviceKey(this, keyField.text.toString().trim())
            Prefs.setServerUrl(this, urlField.text.toString().trim())
            val i = Intent(this, TrackerService::class.java).setAction(TrackerService.ACTION_SOS)
            ContextCompat.startForegroundService(this, i)
            statusView.text = "Status: SOS sent"
        }

        UpdateChecker.checkForUpdate(this)
    }

    override fun onDestroy() {
        super.onDestroy()
        UpdateChecker.unregisterReceiver(this)
    }

    override fun onResume() {
        super.onResume()
        refreshing = true
        refreshSyncInfo()
    }

    override fun onPause() {
        super.onPause()
        refreshing = false
    }

    private fun refreshSyncInfo() {
        if (!refreshing) return
        val last = Prefs.getLastSyncAt(this)
        val pending = Prefs.queueSize(this)
        val lines = mutableListOf<String>()
        if (last > 0) {
            val ok = Prefs.getLastSyncOk(this)
            val when_ = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(last))
            lines.add(if (ok) "Last upload: $when_ (ok)" else "Last upload attempt: $when_ (failed, will retry)")
        }
        if (pending > 0) lines.add("$pending location${if (pending == 1) "" else "s"} queued offline")
        syncInfoView.text = lines.joinToString("\n")
        uiHandler.postDelayed({ refreshSyncInfo() }, 4000)
    }

    private fun selectIntervalRadio(ms: Long) {
        intervalGroup.check(
            when (ms) {
                15000L -> R.id.int15
                30000L -> R.id.int30
                60000L -> R.id.int60
                else -> R.id.int5
            }
        )
    }

    private fun beginStartFlow() {
        val key = keyField.text.toString().trim()
        val url = urlField.text.toString().trim()
        if (key.isEmpty() || url.isEmpty()) {
            statusView.text = "Status: enter a device key and server URL"
            return
        }
        if (!url.startsWith("https://")) {
            statusView.text = "Status: server URL must start with https:// to protect your device key"
            return
        }
        Prefs.setDeviceKey(this, key)
        Prefs.setServerUrl(this, url)

        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) requestLocationPerms.launch(missing.toTypedArray())
        else requestBackgroundThenStart()
    }

    private fun requestBackgroundThenStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestBackground.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        } else {
            actuallyStart()
        }
    }

    @SuppressLint("BatteryLife")
    private fun actuallyStart() {
        Prefs.setTracking(this, true)
        val i = Intent(this, TrackerService::class.java).setAction(TrackerService.ACTION_START)
        ContextCompat.startForegroundService(this, i)
        updateToggleLabel()
        statusView.text = "Status: tracking started"
        refreshSyncInfo()

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            statusView.text = "Status: tracking started. Next, allow VoltPulse to ignore battery " +
                "optimization so Android doesn't stop it in the background."
            uiHandler.postDelayed({
                try {
                    startActivity(
                        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                    )
                } catch (_: Exception) { }
            }, 1200)
        }
    }

    private fun stopTracking() {
        Prefs.setTracking(this, false)
        val i = Intent(this, TrackerService::class.java).setAction(TrackerService.ACTION_STOP)
        ContextCompat.startForegroundService(this, i)
        updateToggleLabel()
        statusView.text = "Status: stopped"
    }

    private fun updateToggleLabel() {
        toggleBtn.text = if (Prefs.isTracking(this)) "Stop tracking" else "Start tracking"
    }
}
