package com.voltpulse.tracker

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import androidx.core.content.ContextCompat

/**
 * Home-screen widget: shows whether tracking is on and the last known fix, with Track/SOS
 * buttons that reuse the exact same TrackerService actions as the in-app controls and the
 * tracking notification — no separate code path to keep in sync.
 */
class VoltPulseWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) appWidgetManager.updateAppWidget(id, buildViews(context))
    }

    companion object {
        /** Call after anything that changes tracking state or the last known fix. */
        fun pushUpdate(context: Context) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, VoltPulseWidgetProvider::class.java))
            if (ids.isNotEmpty()) mgr.updateAppWidget(ids, buildViews(context))
        }

        private fun buildViews(context: Context): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_voltpulse)
            val tracking = Prefs.isTracking(context)

            views.setTextViewText(R.id.widgetStatus, if (tracking) "\u25CF Tracking" else "\u25CB Not tracking")
            views.setTextColor(
                R.id.widgetStatus,
                ContextCompat.getColor(context, if (tracking) R.color.good else R.color.muted)
            )

            val lat = Prefs.getLastLat(context)
            val lng = Prefs.getLastLng(context)
            if (lat != null && lng != null) {
                views.setTextViewText(R.id.widgetLocation, "%.5f, %.5f".format(lat, lng))
                views.setTextViewText(R.id.widgetMeta, "Last fix ${timeAgo(Prefs.getLastFixAt(context))}")
            } else {
                views.setTextViewText(R.id.widgetLocation, "No location yet")
                views.setTextViewText(R.id.widgetMeta, "Open VoltPulse to start tracking")
            }

            views.setTextViewText(R.id.widgetTrackBtn, if (tracking) "Stop" else "Track")
            views.setOnClickPendingIntent(R.id.widgetTrackBtn, servicePendingIntent(context, if (tracking) TrackerService.ACTION_STOP else TrackerService.ACTION_START, 10))
            views.setOnClickPendingIntent(R.id.widgetSosBtn, servicePendingIntent(context, TrackerService.ACTION_SOS, 11))

            val openIntent = PendingIntent.getActivity(
                context, 12, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widgetBrand, openIntent)
            return views
        }

        private fun servicePendingIntent(context: Context, action: String, requestCode: Int): PendingIntent {
            val intent = Intent(context, TrackerService::class.java).setAction(action)
            return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O)
                PendingIntent.getForegroundService(context, requestCode, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            else
                PendingIntent.getService(context, requestCode, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }

        private fun timeAgo(ts: Long): String {
            if (ts <= 0L) return "never"
            val diffMin = (System.currentTimeMillis() - ts) / 60000
            return when {
                diffMin < 1 -> "just now"
                diffMin < 60 -> "${diffMin}m ago"
                diffMin < 1440 -> "${diffMin / 60}h ago"
                else -> "${diffMin / 1440}d ago"
            }
        }
    }
}
