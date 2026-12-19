package com.voltpulse.tracker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.View
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.tan

/**
 * A small, dependency-free live-position preview: fetches the handful of OpenStreetMap raster
 * tiles around the device's last fix and draws them with a center marker. Not pan/zoomable —
 * just a quick "where am I" glance inside the app, so no maps SDK or API key is needed.
 */
class MapPreviewView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    // ConcurrentHashMap: a background executor thread writes tiles into this while onDraw()
    // iterates it on the main thread — a plain HashMap would throw ConcurrentModificationException.
    private val tileCache = ConcurrentHashMap<String, Bitmap>()
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FF8B5CF6") }
    private val dotRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val placeholderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#332A2140") }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#99FFFFFF")
        textSize = 30f
        textAlign = Paint.Align.CENTER
    }

    private var lat: Double? = null
    private var lon: Double? = null
    private var zoom = 15
    private var requestedKey: String? = null

    fun setLocation(latitude: Double, longitude: Double) {
        lat = latitude
        lon = longitude
        val key = "$latitude,$longitude,$zoom"
        if (key != requestedKey && width > 0) {
            requestedKey = key
            loadTiles()
        }
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (lat != null && lon != null) loadTiles()
    }

    private fun lonToTileX(lonDeg: Double, z: Int): Double = (lonDeg + 180.0) / 360.0 * (1 shl z)
    private fun latToTileY(latDeg: Double, z: Int): Double {
        val latRad = Math.toRadians(latDeg)
        return (1.0 - ln(tan(latRad) + 1.0 / Math.cos(latRad)) / Math.PI) / 2.0 * (1 shl z)
    }

    private fun loadTiles() {
        val la = lat ?: return
        val lo = lon ?: return
        val w = width.takeIf { it > 0 } ?: 400
        val h = height.takeIf { it > 0 } ?: 300
        executor.execute {
            try {
                val cx = lonToTileX(lo, zoom)
                val cy = latToTileY(la, zoom)
                val tilesWide = ceil(w / 256.0).toInt() + 1
                val tilesHigh = ceil(h / 256.0).toInt() + 1
                val x0 = floor(cx).toInt() - tilesWide / 2
                val y0 = floor(cy).toInt() - tilesHigh / 2
                val maxTile = (1 shl zoom) - 1
                for (dx in 0..tilesWide) {
                    for (dy in 0..tilesHigh) {
                        val tx = max(0, min(maxTile, x0 + dx))
                        val ty = max(0, min(maxTile, y0 + dy))
                        val key = "$zoom/$tx/$ty"
                        if (tileCache.containsKey(key)) continue
                        val bmp = fetchTile(zoom, tx, ty) ?: continue
                        tileCache[key] = bmp
                        mainHandler.post { invalidate() }
                    }
                }
            } catch (_: Exception) {
                // Best-effort preview; silently leave the placeholder if tiles can't be fetched.
            }
        }
    }

    private fun fetchTile(z: Int, x: Int, y: Int): Bitmap? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL("https://tile.openstreetmap.org/$z/$x/$y.png").openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.setRequestProperty("User-Agent", "VoltPulseTracker/1.1 (Android; self-hosted tracker app)")
            if (conn.responseCode != 200) return null
            BitmapFactory.decodeStream(conn.inputStream)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val la = lat
        val lo = lon
        if (la == null || lo == null) {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), placeholderPaint)
            canvas.drawText("Waiting for a fix\u2026", width / 2f, height / 2f, textPaint)
            return
        }

        val cx = lonToTileX(lo, zoom)
        val cy = latToTileY(la, zoom)
        val originPxX = cx * 256.0
        val originPxY = cy * 256.0
        val leftPx = originPxX - width / 2.0
        val topPx = originPxY - height / 2.0

        var drewAny = false
        for ((key, bmp) in tileCache) {
            val parts = key.split("/")
            if (parts.size != 3) continue
            val tz = parts[0].toIntOrNull() ?: continue
            if (tz != zoom) continue
            val tx = parts[1].toIntOrNull() ?: continue
            val ty = parts[2].toIntOrNull() ?: continue
            val screenX = (tx * 256.0 - leftPx).toFloat()
            val screenY = (ty * 256.0 - topPx).toFloat()
            canvas.drawBitmap(bmp, screenX, screenY, null)
            drewAny = true
        }
        if (!drewAny) {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), placeholderPaint)
            canvas.drawText("Loading map\u2026", width / 2f, height / 2f, textPaint)
        }

        val markerX = width / 2f
        val markerY = height / 2f
        canvas.drawCircle(markerX, markerY, 9f, dotPaint)
        canvas.drawCircle(markerX, markerY, 9f, dotRingPaint)
    }
}
