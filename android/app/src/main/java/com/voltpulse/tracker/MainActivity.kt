package com.voltpulse.tracker

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.speech.RecognizerIntent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.switchmaterial.SwitchMaterial
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

class MainActivity : AppCompatActivity() {

    private lateinit var keyField: EditText
    private lateinit var urlBtn: Button
    private lateinit var toggleBtn: Button
    private lateinit var statusView: TextView
    private lateinit var syncInfoView: TextView
    private lateinit var intervalGroup: RadioGroup
    private lateinit var mapPreview: MapPreviewView
    private lateinit var mapCoords: TextView
    private lateinit var headerStatus: TextView

    private lateinit var sectionHome: View
    private lateinit var sectionAssistant: View
    private lateinit var sectionStats: View
    private lateinit var sectionSettings: View
    private lateinit var assistantLog: LinearLayout
    private lateinit var assistantInput: EditText

    private val uiHandler = Handler(Looper.getMainLooper())
    private var refreshing = false
    private var fixReceiver: BroadcastReceiver? = null

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        if (result.contents != null) handlePairingText(result.contents)
    }

    private val speechLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val text = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (!text.isNullOrBlank()) {
            assistantInput.setText(text)
            handleAssistantInput(text)
        }
    }

    private val requestLocationPerms = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val locationGranted = (result[Manifest.permission.ACCESS_FINE_LOCATION] == true) ||
            (result[Manifest.permission.ACCESS_COARSE_LOCATION] == true)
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

    private val requestNotifPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            Prefs.setDailySummaryEnabled(this, true)
            DailySummaryReceiver.schedule(this)
        } else {
            Toast.makeText(this, "Notification permission denied \u2014 the daily summary can't be shown", Toast.LENGTH_LONG).show()
            findViewById<SwitchMaterial>(R.id.dailySummarySwitch).isChecked = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppCompatDelegate.setDefaultNightMode(
            if (Prefs.getDarkMode(this) == 2) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        )
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        initUi()
        checkAppLockThenReveal()
        if (!Prefs.hasSeenTutorial(this)) showTutorial()
        UpdateChecker.checkForUpdate(this)
    }

    private fun initUi() {
        sectionHome = findViewById(R.id.sectionHome)
        sectionAssistant = findViewById(R.id.sectionAssistant)
        sectionStats = findViewById(R.id.sectionStats)
        sectionSettings = findViewById(R.id.sectionSettings)
        headerStatus = findViewById(R.id.headerStatus)

        keyField = findViewById(R.id.deviceKey)
        urlBtn = findViewById(R.id.serverUrlBtn)
        toggleBtn = findViewById(R.id.toggleBtn)
        statusView = findViewById(R.id.status)
        syncInfoView = findViewById(R.id.syncInfo)
        intervalGroup = findViewById(R.id.intervalGroup)
        mapPreview = findViewById(R.id.mapPreview)
        mapCoords = findViewById(R.id.mapCoords)
        val sosBtn = findViewById<Button>(R.id.sosBtn)
        val scanQrBtn = findViewById<Button>(R.id.scanQrBtn)
        val smartBatterySwitch = findViewById<SwitchMaterial>(R.id.smartBatterySwitch)
        val wifiOnlySwitch = findViewById<SwitchMaterial>(R.id.wifiOnlySwitch)

        keyField.setText(Prefs.getDeviceKey(this))
        urlBtn.text = Prefs.getServerUrl(this)
        urlBtn.setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Prefs.getServerUrl(this))))
            } catch (_: Exception) {
                Toast.makeText(this, "Couldn't open the website", Toast.LENGTH_SHORT).show()
            }
        }
        selectIntervalRadio(Prefs.getIntervalMs(this))
        intervalGroup.setOnCheckedChangeListener { _, checkedId ->
            val ms = when (checkedId) {
                R.id.int15 -> 15000L
                R.id.int30 -> 30000L
                R.id.int60 -> 60000L
                else -> 5000L
            }
            Prefs.setIntervalMs(this, ms)
        }
        smartBatterySwitch.isChecked = Prefs.isSmartBatteryMode(this)
        smartBatterySwitch.setOnCheckedChangeListener { _, checked -> Prefs.setSmartBatteryMode(this, checked) }
        wifiOnlySwitch.isChecked = Prefs.isWifiOnlyMode(this)
        wifiOnlySwitch.setOnCheckedChangeListener { _, checked -> Prefs.setWifiOnlyMode(this, checked) }
        updateToggleLabel()

        toggleBtn.setOnClickListener {
            if (Prefs.isTracking(this)) stopTracking() else beginStartFlow()
        }
        sosBtn.setOnClickListener {
            Prefs.setDeviceKey(this, keyField.text.toString().trim())
            val i = Intent(this, TrackerService::class.java).setAction(TrackerService.ACTION_SOS)
            ContextCompat.startForegroundService(this, i)
            statusView.text = "Status: SOS sent"
        }
        scanQrBtn.setOnClickListener {
            qrScanLauncher.launch(
                ScanOptions()
                    .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    .setPrompt("Scan the pairing QR code shown on the VoltPulse website")
                    .setBeepEnabled(false)
            )
        }

        setupBottomNav()
        setupAssistantTab()
        setupSettingsTab()
    }

    private fun setupBottomNav() {
        val nav = findViewById<BottomNavigationView>(R.id.bottomNav)
        nav.setOnItemSelectedListener { item ->
            showSection(item.itemId)
            true
        }
        showSection(R.id.nav_home)
    }

    private fun showSection(navId: Int) {
        sectionHome.visibility = if (navId == R.id.nav_home) View.VISIBLE else View.GONE
        sectionAssistant.visibility = if (navId == R.id.nav_assistant) View.VISIBLE else View.GONE
        sectionStats.visibility = if (navId == R.id.nav_stats) View.VISIBLE else View.GONE
        sectionSettings.visibility = if (navId == R.id.nav_settings) View.VISIBLE else View.GONE
        if (navId == R.id.nav_stats) refreshStatsTab()
    }

    // ---------------- Assistant ----------------

    private fun setupAssistantTab() {
        assistantLog = findViewById(R.id.assistantLog)
        assistantInput = findViewById(R.id.assistantInput)
        val micBtn = findViewById<ImageButton>(R.id.micBtn)
        val sendBtn = findViewById<Button>(R.id.assistantSendBtn)

        addChatBubble("Hi! I can answer questions about this device, or you can tell me to start tracking, stop tracking, send an SOS, or show your stats.", fromUser = false)

        sendBtn.setOnClickListener {
            val text = assistantInput.text.toString().trim()
            if (text.isNotEmpty()) { handleAssistantInput(text); assistantInput.setText("") }
        }
        micBtn.setOnClickListener {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Ask VoltPulse something\u2026")
            }
            if (intent.resolveActivity(packageManager) != null) {
                try { speechLauncher.launch(intent) } catch (_: Exception) {
                    Toast.makeText(this, "Voice input isn't available on this device", Toast.LENGTH_SHORT).show()
                }
            } else {
                Toast.makeText(this, "No speech recognition app found on this device", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun addChatBubble(text: String, fromUser: Boolean) {
        val tv = TextView(this)
        tv.text = text
        tv.setTextColor(ContextCompat.getColor(this, if (fromUser) R.color.onAccent else R.color.text))
        tv.setBackgroundResource(if (fromUser) R.drawable.bg_pill_soft else R.drawable.bg_card)
        tv.setPadding(28, 20, 28, 20)
        tv.textSize = 14f
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.topMargin = 10
        lp.bottomMargin = 10
        lp.gravity = if (fromUser) android.view.Gravity.END else android.view.Gravity.START
        tv.layoutParams = lp
        assistantLog.addView(tv)
        uiHandler.post {
            (assistantLog.parent as? android.widget.ScrollView)?.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun handleAssistantInput(raw: String) {
        addChatBubble(raw, fromUser = true)
        val text = raw.lowercase()
        when {
            text.contains("start") && text.contains("track") -> {
                beginStartFlow()
                addChatBubble("Starting tracking.", fromUser = false)
            }
            text.contains("stop") && text.contains("track") -> {
                stopTracking()
                addChatBubble("Stopped tracking.", fromUser = false)
            }
            text.contains("sos") || text.contains("help me") || text.contains("emergency") -> {
                val i = Intent(this, TrackerService::class.java).setAction(TrackerService.ACTION_SOS)
                ContextCompat.startForegroundService(this, i)
                addChatBubble("SOS sent with your current location.", fromUser = false)
            }
            text.contains("stat") || text.contains("distance") || text.contains("speed") -> {
                addChatBubble("Here are your stats.", fromUser = false)
                findViewById<BottomNavigationView>(R.id.bottomNav).selectedItemId = R.id.nav_stats
            }
            text.contains("dark mode") || text.contains("theme") -> {
                val toDark = !text.contains("light")
                Prefs.setDarkMode(this, if (toDark) 2 else 0)
                addChatBubble(if (toDark) "Switched to dark mode." else "Following your phone's theme.", fromUser = false)
                recreate()
            }
            else -> {
                val thinking = "Thinking\u2026"
                addChatBubble(thinking, fromUser = false)
                DeviceApi.execute {
                    val res = DeviceApi.askChat(this, raw)
                    val reply = res?.optString("message")
                        ?: "I couldn't reach the server \u2014 check your device key and server URL on the Home tab."
                    uiHandler.post {
                        assistantLog.removeViewAt(assistantLog.childCount - 1)
                        addChatBubble(reply, fromUser = false)
                    }
                }
            }
        }
    }

    // ---------------- Stats ----------------

    private fun refreshStatsTab() {
        val statsBody = findViewById<TextView>(R.id.statsBody)
        val historyBody = findViewById<TextView>(R.id.historyBody)
        val monitorRam = findViewById<TextView>(R.id.monitorRam)
        val monitorStorage = findViewById<TextView>(R.id.monitorStorage)
        val monitorBattery = findViewById<TextView>(R.id.monitorBattery)
        val monitorNetwork = findViewById<TextView>(R.id.monitorNetwork)

        monitorRam.text = SystemMonitor.ramSummary(this)
        monitorStorage.text = SystemMonitor.storageSummary()
        monitorBattery.text = SystemMonitor.batterySummary(this)
        monitorNetwork.text = SystemMonitor.networkSummary(this)

        DeviceApi.execute {
            val stats = DeviceApi.fetchStats(this)
            val events = DeviceApi.fetchEvents(this)
            uiHandler.post {
                statsBody.text = if (stats != null) {
                    "Distance: ${stats.optDouble("distanceKm", 0.0)} km\n" +
                        "Top speed: ${stats.optDouble("maxSpeedKmh", 0.0)} km/h\n" +
                        "Active days: ${stats.optInt("activeDays", 0)}\n" +
                        "Points logged: ${stats.optInt("points", 0)}"
                } else "Pair and start tracking on the Home tab to see your stats here."

                val arr = events?.optJSONArray("events")
                historyBody.text = if (arr != null && arr.length() > 0) {
                    (0 until minOf(arr.length(), 10)).joinToString("\n") { i ->
                        val e = arr.getJSONObject(i)
                        val ts = e.optLong("ts", 0L)
                        val time = if (ts > 0) DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(ts)) else "?"
                        "$time \u2014 ${e.optString("message", e.optString("type", "event"))}"
                    }
                } else "Nothing yet."
            }
        }

        // Network speed estimate folded into the same network line \u2014 best-effort, never blocks the UI.
        DeviceApi.execute {
            val server = Prefs.getServerUrl(this).trimEnd('/')
            if (server.startsWith("https://")) {
                try {
                    val url = java.net.URL("$server/api/speedtest")
                    val conn = url.openConnection() as java.net.HttpURLConnection
                    conn.connectTimeout = 6000
                    conn.readTimeout = 8000
                    val start = System.nanoTime()
                    val bytes = conn.inputStream.use { it.readBytes() }
                    val seconds = (System.nanoTime() - start) / 1_000_000_000.0
                    conn.disconnect()
                    if (seconds > 0) {
                        val mbps = (bytes.size * 8 / 1_000_000.0) / seconds
                        uiHandler.post { monitorNetwork.text = "${SystemMonitor.networkSummary(this)} \u00b7 %.1f Mbps".format(mbps) }
                    }
                } catch (_: Exception) { }
            }
        }
    }

    // ---------------- Settings ----------------

    private fun setupSettingsTab() {
        val darkModeSwitch = findViewById<SwitchMaterial>(R.id.darkModeSwitch)
        val appLockSwitch = findViewById<SwitchMaterial>(R.id.appLockSwitch)
        val replayBtn = findViewById<Button>(R.id.replayTutorialBtn)
        val checkUpdateBtn = findViewById<Button>(R.id.checkUpdateBtn)
        val aboutText = findViewById<TextView>(R.id.aboutText)

        darkModeSwitch.isChecked = Prefs.getDarkMode(this) == 2
        darkModeSwitch.setOnCheckedChangeListener { _, checked ->
            Prefs.setDarkMode(this, if (checked) 2 else 0)
            recreate()
        }

        appLockSwitch.isChecked = Prefs.isAppLockEnabled(this)
        appLockSwitch.setOnCheckedChangeListener { _, checked ->
            if (checked) {
                val can = BiometricManager.from(this)
                    .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                if (can != BiometricManager.BIOMETRIC_SUCCESS) {
                    Toast.makeText(this, "Set up a fingerprint, face unlock or screen lock in Android Settings first", Toast.LENGTH_LONG).show()
                    appLockSwitch.isChecked = false
                    return@setOnCheckedChangeListener
                }
            }
            Prefs.setAppLockEnabled(this, checked)
        }

        val dailySummarySwitch = findViewById<SwitchMaterial>(R.id.dailySummarySwitch)
        val dailySummaryTimeBtn = findViewById<TextView>(R.id.dailySummaryTimeBtn)

        fun timeLabel(): String {
            val h = Prefs.getSummaryHour(this)
            val h12 = when { h == 0 -> 12; h > 12 -> h - 12; else -> h }
            return "Change time (currently $h12:00 ${if (h < 12) "AM" else "PM"})"
        }
        dailySummaryTimeBtn.text = timeLabel()

        dailySummarySwitch.isChecked = Prefs.isDailySummaryEnabled(this)
        dailySummarySwitch.setOnCheckedChangeListener { _, checked ->
            if (checked) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    requestNotifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
                    return@setOnCheckedChangeListener
                }
                Prefs.setDailySummaryEnabled(this, true)
                DailySummaryReceiver.schedule(this)
            } else {
                Prefs.setDailySummaryEnabled(this, false)
                DailySummaryReceiver.cancel(this)
            }
        }
        dailySummaryTimeBtn.setOnClickListener {
            val current = Prefs.getSummaryHour(this)
            TimePickerDialog(this, { _, hourOfDay, _ ->
                Prefs.setSummaryHour(this, hourOfDay)
                dailySummaryTimeBtn.text = timeLabel()
                if (Prefs.isDailySummaryEnabled(this)) DailySummaryReceiver.schedule(this)
            }, current, 0, false).show()
        }

        replayBtn.setOnClickListener { showTutorial() }
        checkUpdateBtn.setOnClickListener {
            Toast.makeText(this, "Checking for updates\u2026", Toast.LENGTH_SHORT).show()
            UpdateChecker.checkForUpdate(this, manual = true)
        }

        // ---- Wi-Fi home automation ----
        val wifiAutoTrackSwitch = findViewById<SwitchMaterial>(R.id.wifiAutoTrackSwitch)
        val homeWifiText = findViewById<TextView>(R.id.homeWifiText)
        val setHomeWifiBtn = findViewById<TextView>(R.id.setHomeWifiBtn)

        fun refreshHomeWifiLabel() {
            val ssid = Prefs.getHomeSsid(this)
            homeWifiText.text = if (ssid.isEmpty()) "Home network: not set" else "Home network: $ssid"
        }
        refreshHomeWifiLabel()

        wifiAutoTrackSwitch.isChecked = Prefs.isWifiAutoTrackEnabled(this)
        wifiAutoTrackSwitch.setOnCheckedChangeListener { _, checked ->
            if (checked && Prefs.getHomeSsid(this).isEmpty()) {
                Toast.makeText(this, "Set your home Wi\u2011Fi first", Toast.LENGTH_SHORT).show()
                wifiAutoTrackSwitch.isChecked = false
                return@setOnCheckedChangeListener
            }
            Prefs.setWifiAutoTrackEnabled(this, checked)
            if (checked) WifiHomeAutomation.start(this) else WifiHomeAutomation.stop(this)
        }
        setHomeWifiBtn.setOnClickListener {
            val ssid = WifiHomeAutomation.currentSsid(this)
            if (ssid == null) {
                Toast.makeText(this, "Connect to your home Wi\u2011Fi first, then tap this again", Toast.LENGTH_LONG).show()
            } else {
                Prefs.setHomeSsid(this, ssid)
                refreshHomeWifiLabel()
                Toast.makeText(this, "Home network set to $ssid", Toast.LENGTH_SHORT).show()
                if (wifiAutoTrackSwitch.isChecked) WifiHomeAutomation.start(this)
            }
        }

        // ---- Tasker/automation remote actions ----
        val remoteActionsSwitch = findViewById<SwitchMaterial>(R.id.remoteActionsSwitch)
        remoteActionsSwitch.isChecked = Prefs.isRemoteActionsEnabled(this)
        remoteActionsSwitch.setOnCheckedChangeListener { _, checked -> Prefs.setRemoteActionsEnabled(this, checked) }

        val pInfo = try { packageManager.getPackageInfo(packageName, 0) } catch (_: Exception) { null }
        aboutText.text = "VoltPulse Tracker" + (pInfo?.versionName?.let { " v$it" } ?: "") +
            "\nBuilt by Voltage Lord (Odunayo Ayinla)"
    }

    // ---------------- App lock ----------------

    private fun checkAppLockThenReveal() {
        if (!Prefs.isAppLockEnabled(this)) return
        val can = BiometricManager.from(this)
            .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
        if (can != BiometricManager.BIOMETRIC_SUCCESS) return
        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(this, executor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) { finish() }
        })
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock VoltPulse")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
            .build()
        prompt.authenticate(info)
    }

    // ---------------- Tutorial ----------------

    private fun showTutorial() {
        val steps = listOf(
            "Welcome to VoltPulse" to "This app shares one phone's live location with your own VoltPulse website. Nothing here reads your messages, camera or other apps.",
            "Pair this device" to "Paste the device key and server URL from your dashboard, or tap \u201cScan QR to pair\u201d once the website shows a pairing code.",
            "Start tracking" to "Tap \u201cStart tracking\u201d. Allow location access, and allow battery optimization to be ignored so Android doesn't stop it in the background.",
            "SOS" to "The red button instantly sends your current location flagged as urgent, even if tracking is off.",
            "Assistant" to "Ask about this device's own history, or just say \u201cstart tracking\u201d, \u201csend SOS\u201d or \u201cshow my stats\u201d.",
            "Settings" to "Turn on dark mode, require your fingerprint/PIN to open the app, or replay this tutorial any time."
        )
        var i = 0
        fun showStep() {
            if (i >= steps.size) { Prefs.setSeenTutorial(this, true); return }
            val (title, msg) = steps[i]
            val isLast = i == steps.size - 1
            AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(msg)
                .setCancelable(false)
                .setPositiveButton(if (isLast) "Got it" else "Next") { _, _ -> i++; showStep() }
                .show()
        }
        showStep()
    }

    // ---------------- QR pairing ----------------

    private fun handlePairingText(text: String) {
        try {
            val uri = Uri.parse(text)
            val key = uri.getQueryParameter("key")
            val server = uri.getQueryParameter("server")
            if (!key.isNullOrBlank() && !server.isNullOrBlank()) {
                keyField.setText(key)
                urlBtn.text = server
                Prefs.setDeviceKey(this, key)
                Prefs.setServerUrl(this, server)
                Toast.makeText(this, "Paired! Tap Start tracking.", Toast.LENGTH_LONG).show()
                return
            }
        } catch (_: Exception) { }
        Toast.makeText(this, "That QR code isn't a VoltPulse pairing code", Toast.LENGTH_SHORT).show()
    }

    // ---------------- Lifecycle ----------------

    override fun onDestroy() {
        super.onDestroy()
        fixReceiver?.let { try { unregisterReceiver(it) } catch (_: Exception) {} }
    }

    override fun onResume() {
        super.onResume()
        refreshing = true
        refreshSyncInfo()
        registerFixReceiver()
    }

    override fun onPause() {
        super.onPause()
        refreshing = false
        fixReceiver?.let { try { unregisterReceiver(it) } catch (_: Exception) {} }
        fixReceiver = null
    }

    private fun registerFixReceiver() {
        fixReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val lat = intent.getDoubleExtra(TrackerService.EXTRA_LAT, Double.NaN)
                val lng = intent.getDoubleExtra(TrackerService.EXTRA_LNG, Double.NaN)
                if (!lat.isNaN() && !lng.isNaN()) {
                    mapPreview.setLocation(lat, lng)
                    mapCoords.text = "%.5f, %.5f".format(lat, lng)
                    headerStatus.text = "Live"
                }
            }
        }
        val filter = IntentFilter(TrackerService.ACTION_FIX)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(fixReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(fixReceiver, filter)
        }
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
            headerStatus.text = if (ok) "Live" else "Reconnecting\u2026"
        } else {
            headerStatus.text = if (Prefs.isTracking(this)) "Starting\u2026" else "Idle"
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
        val url = Prefs.getServerUrl(this).trim()
        if (key.isEmpty() || url.isEmpty()) {
            statusView.text = "Status: enter a device key"
            return
        }
        if (!url.startsWith("https://")) {
            statusView.text = "Status: server URL must start with https:// to protect your device key"
            return
        }
        Prefs.setDeviceKey(this, key)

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
