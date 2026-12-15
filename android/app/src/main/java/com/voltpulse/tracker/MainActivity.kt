package com.voltpulse.tracker

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var keyField: EditText
    private lateinit var urlField: EditText
    private lateinit var toggleBtn: Button
    private lateinit var statusView: TextView

    private val requestPerms = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result.values.all { it }) requestBackgroundThenStart()
        else statusView.text = "Status: location permission denied"
    }

    private val requestBackground = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { actuallyStart() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        keyField = findViewById(R.id.deviceKey)
        urlField = findViewById(R.id.serverUrl)
        toggleBtn = findViewById(R.id.toggleBtn)
        statusView = findViewById(R.id.status)
        val sosBtn = findViewById<Button>(R.id.sosBtn)

        keyField.setText(Prefs.getDeviceKey(this))
        urlField.setText(Prefs.getServerUrl(this))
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
    }

    private fun beginStartFlow() {
        val key = keyField.text.toString().trim()
        val url = urlField.text.toString().trim()
        if (key.isEmpty() || url.isEmpty()) {
            statusView.text = "Status: enter a device key and server URL"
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
        if (missing.isNotEmpty()) requestPerms.launch(missing.toTypedArray())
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
        ContextCompat.startForegroundService(this, Intent(this, TrackerService::class.java))
        updateToggleLabel()
        statusView.text = "Status: tracking started"

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            try {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                )
            } catch (_: Exception) { }
        }
    }

    private fun stopTracking() {
        Prefs.setTracking(this, false)
        stopService(Intent(this, TrackerService::class.java))
        updateToggleLabel()
        statusView.text = "Status: stopped"
    }

    private fun updateToggleLabel() {
        toggleBtn.text = if (Prefs.isTracking(this)) "Stop tracking" else "Start tracking"
    }
}
