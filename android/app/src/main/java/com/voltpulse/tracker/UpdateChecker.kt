package com.voltpulse.tracker

import android.app.AlertDialog
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Checks the configured server for a newer published build and, if the user accepts, installs it
 * via the PackageInstaller session API — one system "Install update?" confirmation and it's done,
 * rather than downloading to the Downloads folder, waiting for a notification, tapping it, and
 * picking an app to open the file with.
 */
object UpdateChecker {
    private val executor = Executors.newSingleThreadExecutor()

    fun checkForUpdate(activity: MainActivity, manual: Boolean = false) {
        val server = Prefs.getServerUrl(activity).trimEnd('/')
        if (server.isEmpty() || !server.startsWith("https://")) {
            if (manual) Toast.makeText(activity, "Set a server URL on the Home tab first", Toast.LENGTH_SHORT).show()
            return
        }

        executor.execute {
            try {
                val conn = URL("$server/api/app/version").openConnection() as HttpURLConnection
                conn.connectTimeout = 10000
                conn.readTimeout = 10000
                val code = conn.responseCode
                if (code !in 200..299) {
                    conn.disconnect()
                    if (manual) activity.runOnUiThread { Toast.makeText(activity, "Couldn't check for updates right now", Toast.LENGTH_SHORT).show() }
                    return@execute
                }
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

                val isNewer = latestCode > installedCode && apkUrl.isNotEmpty()
                val stillDismissed = !manual && Prefs.getDismissedUpdateVersion(activity) >= latestCode
                if (isNewer && !stillDismissed) {
                    activity.runOnUiThread { promptUpdate(activity, latestCode, latestName, apkUrl, notes) }
                } else if (manual) {
                    activity.runOnUiThread { Toast.makeText(activity, "You're on the latest version", Toast.LENGTH_SHORT).show() }
                }
            } catch (_: Exception) {
                if (manual) activity.runOnUiThread { Toast.makeText(activity, "Couldn't check for updates \u2014 check your connection", Toast.LENGTH_SHORT).show() }
                // Otherwise: this is a background courtesy check, never block or nag the app over it.
            }
        }
    }

    private fun promptUpdate(activity: MainActivity, versionCode: Int, versionName: String, apkUrl: String, notes: String) {
        if (activity.isFinishing) return
        val message = if (notes.isNotEmpty()) "Version $versionName is available.\n\n$notes" else "Version $versionName is available."
        AlertDialog.Builder(activity)
            .setTitle("Update available")
            .setMessage(message)
            .setPositiveButton("Update now") { _, _ -> downloadAndInstall(activity, apkUrl) }
            .setNegativeButton("Later") { _, _ -> Prefs.setDismissedUpdateVersion(activity, versionCode) }
            .setCancelable(true)
            .show()
    }

    private fun downloadAndInstall(activity: MainActivity, apkUrl: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(activity, "Allow VoltPulse to install updates, then tap Update again", Toast.LENGTH_LONG).show()
            val i = Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
            try { activity.startActivity(i) } catch (_: Exception) { }
            return
        }

        Toast.makeText(activity, "Downloading and installing the update\u2026", Toast.LENGTH_SHORT).show()
        val appContext = activity.applicationContext
        executor.execute {
            var session: PackageInstaller.Session? = null
            try {
                val conn = URL(apkUrl).openConnection() as HttpURLConnection
                conn.connectTimeout = 15000
                conn.readTimeout = 30000
                if (conn.responseCode !in 200..299) throw java.io.IOException("server returned ${conn.responseCode}")

                val installer = appContext.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                val sessionId = installer.createSession(params)
                session = installer.openSession(sessionId)
                session.openWrite("voltpulse_update", 0, -1).use { out ->
                    conn.inputStream.use { input -> input.copyTo(out) }
                    session.fsync(out)
                }
                conn.disconnect()

                val statusIntent = Intent(appContext, UpdateInstallReceiver::class.java).setAction(UpdateInstallReceiver.ACTION_INSTALL_STATUS)
                val pendingIntent = PendingIntent.getBroadcast(
                    appContext, 1001, statusIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                )
                session.commit(pendingIntent.intentSender)
            } catch (e: Exception) {
                try { session?.abandon() } catch (_: Exception) {}
                activity.runOnUiThread { Toast.makeText(activity, "Update failed \u2014 try again later", Toast.LENGTH_LONG).show() }
            } finally {
                try { session?.close() } catch (_: Exception) {}
            }
        }
    }
}
