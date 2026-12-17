package com.voltpulse.tracker

import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Checks the configured server for a newer published build and, if the user accepts, downloads
 * and launches the installer for it — so an already-installed app can prompt its own update
 * instead of the user having to notice and re-download a new APK manually.
 */
object UpdateChecker {
    private val executor = Executors.newSingleThreadExecutor()
    private var downloadId: Long = -1L
    private var receiver: BroadcastReceiver? = null

    fun checkForUpdate(activity: MainActivity) {
        val server = Prefs.getServerUrl(activity).trimEnd('/')
        if (server.isEmpty() || !server.startsWith("https://")) return

        executor.execute {
            try {
                val conn = URL("$server/api/app/version").openConnection() as HttpURLConnection
                conn.connectTimeout = 10000
                conn.readTimeout = 10000
                val code = conn.responseCode
                if (code !in 200..299) { conn.disconnect(); return@execute }
                val body = conn.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
                conn.disconnect()
                val json = JSONObject(body)
                val latestCode = json.optInt("versionCode", 0)
                val latestName = json.optString("versionName", "")
                val apkUrl = json.optString("apkUrl", "")
                val notes = json.optString("notes", "")

                val installedCode = try {
                    val info = activity.packageManager.getPackageInfo(activity.packageName, 0)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode.toInt() else @Suppress("DEPRECATION") info.versionCode
                } catch (_: Exception) { Int.MAX_VALUE }

                if (latestCode > installedCode && apkUrl.isNotEmpty() &&
                    Prefs.getDismissedUpdateVersion(activity) < latestCode
                ) {
                    activity.runOnUiThread { promptUpdate(activity, latestCode, latestName, apkUrl, notes) }
                }
            } catch (_: Exception) {
                // No connectivity or the check failed — this is a courtesy check, never block the app.
            }
        }
    }

    private fun promptUpdate(activity: MainActivity, versionCode: Int, versionName: String, apkUrl: String, notes: String) {
        if (activity.isFinishing) return
        val message = if (notes.isNotEmpty()) "Version $versionName is available.\n\n$notes" else "Version $versionName is available."
        AlertDialog.Builder(activity)
            .setTitle("Update available")
            .setMessage(message)
            .setPositiveButton("Update now") { _, _ -> startDownload(activity, apkUrl) }
            .setNegativeButton("Later") { _, _ -> Prefs.setDismissedUpdateVersion(activity, versionCode) }
            .setCancelable(true)
            .show()
    }

    private fun startDownload(activity: MainActivity, apkUrl: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(activity, "Allow VoltPulse to install updates, then tap Update again", Toast.LENGTH_LONG).show()
            val i = Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
            try { activity.startActivity(i) } catch (_: Exception) { }
            return
        }

        Toast.makeText(activity, "Downloading update\u2026", Toast.LENGTH_SHORT).show()
        val dm = activity.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val request = DownloadManager.Request(Uri.parse(apkUrl))
            .setTitle("VoltPulse update")
            .setDestinationInExternalFilesDir(activity, Environment.DIRECTORY_DOWNLOADS, "voltpulse-update.apk")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setMimeType("application/vnd.android.package-archive")

        registerReceiver(activity, dm)
        downloadId = dm.enqueue(request)
    }

    private fun registerReceiver(activity: MainActivity, dm: DownloadManager) {
        unregisterReceiver(activity)
        receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
                if (id != downloadId) return
                val uri = try { dm.getUriForDownloadedFile(id) } catch (_: Exception) { null }
                if (uri != null) launchInstall(context, uri)
                unregisterReceiver(activity)
            }
        }
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            activity.registerReceiver(receiver, filter)
        }
    }

    fun unregisterReceiver(activity: MainActivity) {
        receiver?.let { try { activity.unregisterReceiver(it) } catch (_: Exception) { } }
        receiver = null
    }

    private fun launchInstall(context: Context, downloadUri: Uri) {
        try {
            // DownloadManager already hands back a content:// URI for files it placed in app-scoped
            // storage, so no extra FileProvider wrapping is needed here.
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(downloadUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(installIntent)
        } catch (_: Exception) {
            Toast.makeText(context, "Couldn't open the installer \u2014 open the downloaded file from Downloads", Toast.LENGTH_LONG).show()
        }
    }
}
