package com.voltpulse.tracker

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Fires once a day and posts a local notification with this device's trip summary so far
 * (AI-written if the server has GROQ_API_KEY/ANTHROPIC_API_KEY set, otherwise the same
 * rule-based summary the Stats tab shows). Uses an inexact alarm — a daily digest doesn't need
 * to-the-minute precision, so no SCHEDULE_EXACT_ALARM permission is needed, and it keeps working
 * fine under Doze.
 */
class DailySummaryReceiver : BroadcastReceiver() {

    companion object {
        private const val CHANNEL_ID = "daily_summary"
        private const val NOTIF_ID = 1001
        private const val ACTION_FIRE = "com.voltpulse.tracker.DAILY_SUMMARY"

        private fun pendingIntent(ctx: Context): PendingIntent {
            val intent = Intent(ctx, DailySummaryReceiver::class.java).setAction(ACTION_FIRE)
            return PendingIntent.getBroadcast(
                ctx, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        fun schedule(ctx: Context) {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val hour = Prefs.getSummaryHour(ctx)
            val now = Calendar.getInstance()
            val next = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                if (!after(now)) add(Calendar.DAY_OF_YEAR, 1)
            }
            try {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.timeInMillis, pendingIntent(ctx))
            } catch (_: Exception) { /* best-effort — a missed digest isn't worth crashing over */ }
        }

        fun cancel(ctx: Context) {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            am.cancel(pendingIntent(ctx))
        }

        private fun ensureChannel(ctx: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID, "Daily trip summary", NotificationManager.IMPORTANCE_DEFAULT
                ).apply { description = "One notification a day with this device's trip summary" }
                (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (!Prefs.isDailySummaryEnabled(context)) return

        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        if (Prefs.getLastSummaryDay(context) == today) {
            // Already posted today (e.g. a second boot-time reschedule landed on the same day) —
            // just make sure tomorrow's alarm is still lined up.
            schedule(context)
            return
        }

        val pending = goAsync()
        DeviceApi.execute {
            try {
                val res = DeviceApi.fetchSummary(context)
                val text = res?.optString("summary")?.takeIf { it.isNotBlank() }
                    ?: "Open VoltPulse to see today's trip summary."
                postNotification(context, text)
                Prefs.setLastSummaryDay(context, today)
            } catch (_: Exception) {
                // Best-effort — tomorrow's alarm still gets set in the finally block below.
            } finally {
                schedule(context)
                pending.finish()
            }
        }
    }

    private fun postNotification(context: Context, text: String) {
        ensureChannel(context)
        val openIntent = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle("Your day with VoltPulse")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(NOTIF_ID, notif)
        } catch (_: SecurityException) {
            // Notification permission was revoked after the switch was turned on — nothing to do.
        }
    }
}
