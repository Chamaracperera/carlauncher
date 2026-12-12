package com.example.carlauncher.map

import com.example.carlauncher.core.startSafely
import com.example.carlauncher.ui.components.Glass
import com.example.carlauncher.ui.theme.CarTheme
import android.content.ComponentCallbacks
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint
import android.graphics.Path
import android.location.Location
import android.os.Bundle
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.MapView
import com.google.android.gms.maps.model.BitmapDescriptor
import com.google.android.gms.maps.model.BitmapDescriptorFactory
import com.google.android.gms.maps.model.CameraPosition
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.MapStyleOptions
import com.google.android.gms.maps.model.Marker
import com.google.android.gms.maps.model.MarkerOptions
import kotlinx.coroutines.flow.collect
import kotlin.math.abs
import kotlin.math.roundToInt

/** A live GPS driving view. Destination search still opens an external maps app. */
@Composable
internal fun CockpitWhereTo(theme: CarTheme, telemetry: Telemetry, modifier: Modifier) {
    val ctx = LocalContext.current
    val owner = remember(ctx) { ctx.mapLifecycleOwner() }
    val mapView = remember(ctx) { MapView(ctx) }
    var map by remember(mapView) { mutableStateOf<GoogleMap?>(null) }
    var mapError by remember(mapView) { mutableStateOf(false) }
    var active by remember(mapView) { mutableStateOf(false) }
    var follow by remember(mapView) { mutableStateOf(true) }
    var recenter by remember(mapView) { mutableIntStateOf(0) }
    var mapHeight by remember(mapView) { mutableIntStateOf(0) }

    // One native MapView for the lifetime of this card. Pause rendering when Home
    // loses focus, and release it when a different dashboard style is selected.
    DisposableEffect(mapView, owner) {
        val bridge = DrivingMapLifecycle(mapView) { mapError = true }
        var alive = true
        val lifecycle = owner?.lifecycle
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> bridge.start()
                Lifecycle.Event.ON_RESUME -> { bridge.resume(); active = bridge.resumed }
                Lifecycle.Event.ON_PAUSE -> {
                    active = false
                    runCatching { map?.stopAnimation() }
                    bridge.pause()
                }
                Lifecycle.Event.ON_STOP -> { active = false; bridge.stop() }
                Lifecycle.Event.ON_DESTROY -> { active = false; bridge.destroy() }
                else -> Unit
            }
        }
        val memoryCallback = object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) = Unit
            override fun onLowMemory() { bridge.lowMemory() }
        }
        val app = ctx.applicationContext
        val memoryRegistered = runCatching { app.registerComponentCallbacks(memoryCallback) }.isSuccess
        bridge.create()
        if (bridge.created) {
            if (lifecycle != null) lifecycle.addObserver(observer)
            else { bridge.start(); bridge.resume(); active = bridge.resumed }
            try {
                mapView.getMapAsync { m ->
                    if (alive && !bridge.destroyed) {
                        try {
                            m.uiSettings.isZoomControlsEnabled = false
                            m.uiSettings.isCompassEnabled = false
                            m.uiSettings.isMyLocationButtonEnabled = false
                            m.uiSettings.isMapToolbarEnabled = false
                            m.isMyLocationEnabled = false // our GPS arrow replaces the stock dot
                            m.isBuildingsEnabled = false // keep the 2GB head unit lightweight
                            m.setIndoorEnabled(false)
                            m.setOnCameraMoveStartedListener { reason ->
                                if (reason == GoogleMap.OnCameraMoveStartedListener.REASON_GESTURE) follow = false
                            }
                            m.setOnMarkerClickListener { true }
                            // Original regional viewport only; never a fake vehicle position.
                            if (telemetry.navigationFix == null) {
                                m.moveCamera(CameraUpdateFactory.newLatLngZoom(
                                    LatLng(telemetry.latitude, telemetry.longitude), 11f))
                            }
                            map = m
                        } catch (_: Exception) { mapError = true }
                    }
                }
            } catch (_: Exception) { mapError = true }
        }
        onDispose {
            alive = false
            active = false
            lifecycle?.removeObserver(observer)
            if (memoryRegistered) runCatching { app.unregisterComponentCallbacks(memoryCallback) }
            runCatching { map?.setOnCameraMoveStartedListener(null) }
            runCatching { map?.setOnMarkerClickListener(null) }
            bridge.destroy()
        }
    }

    // A subtle road-map night palette; the DAY style uses Google's normal map.
    // No network request or extra bitmap is made for a theme change.
    LaunchedEffect(map, theme.name) {
        val m = map ?: return@LaunchedEffect
        runCatching { m.setMapStyle(if (theme.name == "NIGHT") MapStyleOptions(NIGHT_MAP_STYLE) else null) }
    }

    // GPS samples update a native marker/camera, not the whole dashboard. The
    // renderer creates at most one marker and two small cached icon bitmaps.
    LaunchedEffect(map) {
        val m = map ?: return@LaunchedEffect
        val renderer = try { DrivingMapRenderer(m, ctx.resources.displayMetrics.density) }
        catch (_: Exception) { mapError = true; return@LaunchedEffect }
        try {
            snapshotFlow { DrivingFrame(telemetry.navigationFix, active, follow, recenter, mapHeight) }
                .collect { frame ->
                    try { renderer.render(frame) }
                    catch (_: Exception) { mapError = true }
                }
        } finally { renderer.close() }
    }

    Glass(theme, modifier, pad = 8.dp) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Live driving map", color = theme.text, fontSize = 14.sp,
                    fontWeight = FontWeight.Bold, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Icon(Icons.Filled.Navigation, null, tint = theme.accent, modifier = Modifier.size(16.dp))
            }
            Spacer(Modifier.height(4.dp))
            Box(
                Modifier.fillMaxWidth().weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .border(1.dp, theme.track, RoundedCornerShape(10.dp))
                    .onSizeChanged { mapHeight = it.height }
            ) {
                AndroidView(factory = { mapView }, modifier = Modifier.fillMaxSize())
                DrivingMapStatus(telemetry, map != null, mapError, follow,
                    Modifier.align(Alignment.TopStart).padding(5.dp))
                // Avoid covering the map provider's logo/attribution at the bottom.
                Box(
                    Modifier.align(Alignment.TopEnd).padding(5.dp).size(36.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xF5FFFFFF))
                        .clickable(enabled = map != null) { follow = true; recenter++ },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Filled.MyLocation, contentDescription = "Recenter on vehicle",
                        tint = if (follow) Color(0xFF1769E8) else Color(0xFF536273),
                        modifier = Modifier.size(21.dp))
                }
            }
            Spacer(Modifier.height(5.dp))
            Row(Modifier.fillMaxWidth().height(32.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                // These retain the original external search actions. Home/Work
                // are search labels, not coordinates or an embedded route.
                DestButton(theme, "Home", Icons.Filled.Home, Modifier.weight(1f)) {
                    ctx.startSafely(Intent(Intent.ACTION_VIEW, "geo:0,0?q=Home".toUri()))
                }
                DestButton(theme, "Work", Icons.Filled.Work, Modifier.weight(1f)) {
                    ctx.startSafely(Intent(Intent.ACTION_VIEW, "geo:0,0?q=Work".toUri()))
                }
                DestButton(theme, "Search", Icons.Filled.Search, Modifier.weight(1f)) {
                    ctx.startSafely(Intent(Intent.ACTION_VIEW, "geo:0,0?q=".toUri()))
                }
            }
        }
    }
}

@Composable
private fun DrivingMapStatus(telemetry: Telemetry, mapReady: Boolean, error: Boolean,
                             follow: Boolean, modifier: Modifier) {
    val fix = telemetry.navigationFix
    val label = when {
        error -> "Map unavailable"
        !mapReady -> "Loading map"
        fix == null -> "Waiting for GPS"
        !fix.fresh -> "Last GPS position"
        !follow -> "Map browsing"
        fix.accuracyMeters != null && fix.accuracyMeters > 50f -> "Weak GPS"
        fix.courseDegrees == null -> "GPS • heading pending"
        fix.speedKmh == 0 -> "GPS • stopped"
        else -> "GPS • ${fix.speedKmh} km/h"
    }
    Text(label, color = Color(0xFF192331), fontSize = 10.sp,
        fontWeight = FontWeight.Medium, maxLines = 1,
        modifier = modifier.clip(RoundedCornerShape(7.dp))
            .background(Color(0xF5FFFFFF)).padding(horizontal = 7.dp, vertical = 5.dp))
}

@Composable
private fun DestButton(theme: CarTheme, label: String, icon: ImageVector, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Row(modifier.fillMaxHeight().clip(shape)
        .background(theme.accent.copy(alpha = 0.22f))
        .border(1.dp, theme.accent.copy(alpha = 0.35f), shape).clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        Icon(icon, null, tint = theme.text, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(4.dp))
        Text(label, color = theme.text, fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

private data class DrivingFrame(val fix: NavigationFix?, val active: Boolean, val follow: Boolean,
                                val recenter: Int, val height: Int)

/** All map mutation runs on the Compose/main dispatcher; one marker, no per-frame allocation loop. */
private class DrivingMapRenderer(private val map: GoogleMap, density: Float) {
    private val arrow = makeVehicleIcon(density, true)
    private val dot = makeVehicleIcon(density, false)
    private var marker: Marker? = null
    private var wasArrow = false
    private var lastCameraFix: NavigationFix? = null
    private var lastRecenter = -1
    private var lastPadding = -1
    private val distance = FloatArray(1)

    fun render(frame: DrivingFrame) {
        if (!frame.active) {
            lastCameraFix = null
            return
        }
        val padding = NavigationMath.topPaddingPx(frame.height)
        val paddingChanged = padding != lastPadding
        if (paddingChanged) {
            map.setPadding(0, padding, 0, 0)
            lastPadding = padding
        }
        val fix = frame.fix
        if (fix == null) {
            marker?.isVisible = false
            lastCameraFix = null
            return
        }
        val pos = LatLng(fix.latitude, fix.longitude)
        val course = fix.courseDegrees
        val isArrow = course != null
        val existing = marker
        if (existing == null) {
            marker = map.addMarker(MarkerOptions().position(pos)
                .icon(if (isArrow) arrow else dot).anchor(0.5f, 0.5f)
                .flat(true).rotation(course ?: 0f).zIndex(10f))
            wasArrow = isArrow
        } else {
            if (isArrow != wasArrow) {
                existing.setIcon(if (isArrow) arrow else dot)
                wasArrow = isArrow
            }
            existing.position = pos
            existing.rotation = course ?: 0f
        }
        marker?.isVisible = true
        marker?.alpha = if (fix.fresh) 1f else 0.45f

        if (!frame.follow || !fix.fresh) {
            // Do not pull the camera away when the user explores the map, or
            // present a stale fix as current movement.
            lastCameraFix = null
            return
        }
        val old = lastCameraFix
        val recentered = frame.recenter != lastRecenter
        val immediate = old == null || recentered || paddingChanged
        if (!immediate && old != null) {
            Location.distanceBetween(old.latitude, old.longitude, fix.latitude, fix.longitude, distance)
            val changedHeading = (old.courseDegrees == null) != (course == null) ||
                    abs(NavigationMath.signedBearingDelta(old.courseDegrees ?: 0f, course ?: 0f)) >= 3f
            val minMovement = if (fix.speedKmh == 0) 5f else 2f
            if (distance[0] < minMovement && !changedHeading) return
        }
        val camera = CameraPosition.Builder().target(pos).zoom(17.3f)
            .bearing(course ?: 0f).tilt(if (course == null) 0f else 32f).build()
        val update = CameraUpdateFactory.newCameraPosition(camera)
        // At 1 GPS update/s a 600ms animation finishes before the next fix.
        if (immediate) map.moveCamera(update) else map.animateCamera(update, 600, null)
        lastCameraFix = fix
        lastRecenter = frame.recenter
    }

    fun close() {
        runCatching { map.stopAnimation() }
        runCatching { marker?.remove() }
        marker = null
    }
}

private fun makeVehicleIcon(density: Float, directional: Boolean): BitmapDescriptor {
    // A small original icon: white circular surround and Google-style blue arrow.
    val size = (44f * density).roundToInt().coerceIn(44, 100)
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = AndroidCanvas(bmp)
    canvas.scale(size / 64f, size / 64f)
    val p = Paint(Paint.ANTI_ALIAS_FLAG)
    p.color = 0x22000000
    canvas.drawCircle(32f, 34f, 28f, p)
    p.color = AndroidColor.WHITE
    canvas.drawCircle(32f, 32f, 27f, p)
    p.color = AndroidColor.rgb(213, 231, 255)
    canvas.drawCircle(32f, 32f, 22f, p)
    if (directional) {
        val path = Path().apply {
            moveTo(32f, 10f); lineTo(50f, 49f); lineTo(32f, 40f); lineTo(14f, 49f); close()
        }
        p.color = AndroidColor.WHITE
        p.style = Paint.Style.STROKE; p.strokeWidth = 3f; p.strokeJoin = Paint.Join.ROUND
        canvas.drawPath(path, p)
        p.color = AndroidColor.rgb(32, 108, 232); p.style = Paint.Style.FILL
        canvas.drawPath(path, p)
    } else {
        p.color = AndroidColor.rgb(32, 108, 232)
        canvas.drawCircle(32f, 32f, 12f, p)
    }
    return BitmapDescriptorFactory.fromBitmap(bmp)
}

private fun Context.mapLifecycleOwner(): LifecycleOwner? {
    var current = this
    repeat(16) {
        if (current is LifecycleOwner) return current as LifecycleOwner
        val next = (current as? ContextWrapper)?.baseContext ?: return null
        if (next === current) return null
        current = next
    }
    return null
}

/** Idempotent lifecycle forwarding for the embedded MapView. */
private class DrivingMapLifecycle(private val view: MapView, private val onError: () -> Unit) {
    var created = false; private set
    var resumed = false; private set
    var destroyed = false; private set
    private var started = false

    fun create() {
        if (created || destroyed) return
        try { view.onCreate(Bundle()); created = true } catch (_: Exception) { onError() }
    }
    fun start() {
        if (!created || started || destroyed) return
        try { view.onStart(); started = true } catch (_: Exception) { onError() }
    }
    fun resume() {
        if (!started || resumed || destroyed) return
        try { view.onResume(); resumed = true } catch (_: Exception) { onError() }
    }
    fun pause() {
        if (!resumed) return
        resumed = false
        runCatching { view.onPause() }
    }
    fun stop() {
        pause()
        if (!started) return
        started = false
        runCatching { view.onStop() }
    }
    fun lowMemory() {
        if (created && !destroyed) runCatching { view.onLowMemory() }
    }
    fun destroy() {
        if (destroyed) return
        stop()
        destroyed = true
        if (created) runCatching { view.onDestroy() }
        created = false
    }
}

private const val NIGHT_MAP_STYLE = """[
 {"elementType":"geometry","stylers":[{"color":"#202937"}]},
 {"elementType":"labels.text.fill","stylers":[{"color":"#aebbd0"}]},
 {"elementType":"labels.text.stroke","stylers":[{"color":"#202937"}]},
 {"featureType":"road","elementType":"geometry","stylers":[{"color":"#45576a"}]},
 {"featureType":"road.highway","elementType":"geometry","stylers":[{"color":"#70839a"}]},
 {"featureType":"water","elementType":"geometry","stylers":[{"color":"#101d30"}]},
 {"featureType":"poi.park","elementType":"geometry","stylers":[{"color":"#1c3b38"}]}
]"""
