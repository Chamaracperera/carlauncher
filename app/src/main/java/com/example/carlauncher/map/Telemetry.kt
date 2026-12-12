package com.example.carlauncher.map

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.roundToInt

class Telemetry(private val ctx: Context) : LocationListener {
    var speed by mutableIntStateOf(0)
    var heading by mutableStateOf("N")
    var tripKm by mutableFloatStateOf(0f)
    var driveMin by mutableIntStateOf(0)
    var latitude by mutableDoubleStateOf(6.9271)
    var longitude by mutableDoubleStateOf(79.8612)

    // The default coordinates above are only the original map viewport fallback.
    // No location arrow is drawn until a real GPS fix has been received.
    var navigationFix by mutableStateOf<NavigationFix?>(null)
        private set

    private var last: Location? = null
    private var lastFix = 0L
    private var started = false
    private var meters = 0f
    private val startMs = System.currentTimeMillis()

    @SuppressLint("MissingPermission")
    fun start() {
        if (started) return
        val lm = ctx.getSystemService(LocationManager::class.java) ?: return
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this)
            started = true
        } catch (_: Exception) { }
    }

    fun stop() {
        try {
            ctx.getSystemService(LocationManager::class.java)?.removeUpdates(this)
        } catch (_: Exception) { }
        started = false
        markFixStale()
    }

    override fun onLocationChanged(l: Location) {
        if (!NavigationMath.validCoordinates(l.latitude, l.longitude)) return
        val now = SystemClock.elapsedRealtime()
        val fixTime = if (l.elapsedRealtimeNanos > 0L) l.elapsedRealtimeNanos / 1_000_000L else now
        // Discard queued, old GPS fixes instead of moving the map back to a stale point.
        if (!NavigationMath.isFresh(now - fixTime) || fixTime < lastFix) return
        lastFix = fixTime
        latitude = l.latitude
        longitude = l.longitude

        // Preserve the existing dashboard speed and trip rules.
        val kmh = if (l.hasSpeed() && l.speed.isFinite()) (l.speed * 3.6f).roundToInt() else 0
        speed = if (kmh < 3) 0 else kmh
        if (l.hasBearing() && l.bearing.isFinite() && speed > 3) heading = compass(l.bearing)
        last?.let { if (speed > 2) meters += it.distanceTo(l) }
        last = Location(l)
        tripKm = meters / 1000f
        driveMin = ((System.currentTimeMillis() - startMs) / 60000).toInt()

        val bearingAccuracy = if (Build.VERSION.SDK_INT >= 26 && l.hasBearingAccuracy()) {
            l.bearingAccuracyDegrees
        } else null
        // At a standstill GPS does not determine the car's physical orientation.
        // Keep its last usable movement course (or a dot if it has never had one).
        val previousCourse = navigationFix?.courseDegrees
        val course = if (NavigationMath.usableCourse(speed, l.hasBearing(), l.bearing, bearingAccuracy)) {
            NavigationMath.smoothBearing(previousCourse, l.bearing)
        } else previousCourse
        navigationFix = NavigationFix(
            latitude = l.latitude,
            longitude = l.longitude,
            courseDegrees = course,
            speedKmh = speed,
            accuracyMeters = if (l.hasAccuracy() && l.accuracy.isFinite() && l.accuracy >= 0f) l.accuracy else null
        )
    }

    /** Preserve the speedometer's four-second timeout; separately mark stale map data. */
    fun checkStale() {
        val age = SystemClock.elapsedRealtime() - lastFix
        if (speed > 0 && age > 4000L) speed = 0
        if (!NavigationMath.isFresh(age)) markFixStale()
    }

    private fun markFixStale() {
        speed = 0
        navigationFix?.let { if (it.fresh) navigationFix = it.copy(fresh = false, speedKmh = 0) }
    }

    override fun onProviderDisabled(provider: String) {
        if (provider == LocationManager.GPS_PROVIDER) markFixStale()
    }

    override fun onProviderEnabled(provider: String) = Unit

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}

    private fun compass(b: Float): String {
        val d = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
        return d[(((NavigationMath.normalizeBearing(b) + 22.5f) / 45f).toInt()) % 8]
    }
}
