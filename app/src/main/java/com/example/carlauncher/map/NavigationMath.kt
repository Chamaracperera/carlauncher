package com.example.carlauncher.map

import kotlin.math.abs

/** The map uses true-north GPS course, not the 8-point compass label. */
internal object NavigationMath {
    fun normalizeBearing(degrees: Float): Float = ((degrees % 360f) + 360f) % 360f

    fun signedBearingDelta(from: Float, to: Float): Float =
        normalizeBearing(to - from + 180f) - 180f

    fun smoothBearing(previous: Float?, measured: Float): Float {
        val next = normalizeBearing(measured)
        if (previous == null) return next
        val delta = signedBearingDelta(previous, next)
        // Suppress small GPS fluctuations without delaying an actual turn excessively.
        return if (abs(delta) < 2f) previous
        else normalizeBearing(previous + delta * if (abs(delta) > 35f) 0.8f else 0.55f)
    }

    fun validCoordinates(lat: Double, lon: Double): Boolean =
        lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0

    fun isFresh(ageMs: Long): Boolean = ageMs in 0L..8_000L

    fun usableCourse(speedKmh: Int, hasBearing: Boolean, bearing: Float, accuracy: Float?): Boolean =
        speedKmh > 3 && hasBearing && bearing.isFinite() &&
            (accuracy == null || (accuracy.isFinite() && accuracy in 0f..45f))

    fun topPaddingPx(height: Int): Int = if (height >= 140) (height * 0.24f).toInt() else 0
}

/** One atomic Compose state for the map, so a fix cannot mix coordinates from different callbacks. */
data class NavigationFix(
    val latitude: Double,
    val longitude: Double,
    val courseDegrees: Float?,
    val speedKmh: Int,
    val accuracyMeters: Float?,
    val fresh: Boolean = true
)
