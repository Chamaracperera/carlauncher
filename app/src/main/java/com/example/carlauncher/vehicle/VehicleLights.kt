package com.example.carlauncher.vehicle

import android.content.Context
import android.content.ContextWrapper
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.File

/** Read-only vendor signal access. No CAN commands, root, WRITE_SETTINGS, or hidden-API reflection. */
private class LightSourceReader(context: Context) {
    private val resolver = context.applicationContext.contentResolver

    fun uri(source: LightSource): Uri? = when (source.kind) {
        LightSourceKind.SYSTEM -> Settings.System.getUriFor(source.key)
        LightSourceKind.GLOBAL -> Settings.Global.getUriFor(source.key)
        LightSourceKind.SECURE -> Settings.Secure.getUriFor(source.key)
        else -> null
    }

    // Called only on Dispatchers.IO. Keep the exact observed polarity, including 1/2 or day/night.
    fun read(source: LightSource): LightReading = try {
        val raw = when (source.kind) {
            LightSourceKind.SYSTEM -> Settings.System.getString(resolver, source.key)
            LightSourceKind.GLOBAL -> Settings.Global.getString(resolver, source.key)
            LightSourceKind.SECURE -> Settings.Secure.getString(resolver, source.key)
            LightSourceKind.SYSFS -> {
                require(source.key == VehicleLightCalibration.PANEL_PATH)
                File(source.key).bufferedReader().use { reader ->
                    val buffer = CharArray(128)
                    val count = reader.read(buffer)
                    if (count > 0) String(buffer, 0, count) else null
                }
            }
            LightSourceKind.PROPERTY -> {
                require(source.key == VehicleLightCalibration.THEME_PROPERTY)
                readThemeProperty()
            }
        }?.trim()?.takeIf { it.isNotEmpty() }
        LightReading(raw = raw, detail = if (raw == null) "Absent or unreadable" else "Read OK")
    } catch (e: Exception) {
        LightReading(detail = "Cannot read: ${e.javaClass.simpleName}")
    }

    // A vendor property is not an Android SDK guarantee. Probe as the app UID, never via su.
    // Only this single, documented property is queried; no shell interpolation is used.
    private fun readThemeProperty(): String? {
        val process = ProcessBuilder("/system/bin/getprop", VehicleLightCalibration.THEME_PROPERTY)
            .redirectErrorStream(true).start()
        try {
            val deadline = SystemClock.elapsedRealtime() + 500L
            var exited = false
            while (SystemClock.elapsedRealtime() < deadline) {
                try {
                    process.exitValue()
                    exited = true
                    break
                } catch (_: IllegalThreadStateException) {
                    Thread.sleep(15L)
                }
            }
            if (!exited) throw java.io.IOException("getprop timed out")
            if (process.exitValue() != 0) throw java.io.IOException("getprop failed")
            return process.inputStream.bufferedReader().use { it.readLine() }
        } finally {
            process.destroy()
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
            runCatching { process.outputStream.close() }
        }
    }

    fun snapshot(): LightSnapshot {
        val values = linkedMapOf<LightSource, String>()
        val notes = mutableListOf<String>()
        val tables = listOf(
            LightSourceKind.SYSTEM to Settings.System.CONTENT_URI,
            LightSourceKind.GLOBAL to Settings.Global.CONTENT_URI,
            LightSourceKind.SECURE to Settings.Secure.CONTENT_URI
        )
        for ((kind, table) in tables) {
            try {
                val cursor = resolver.query(table, arrayOf("name", "value"), null, null, null)
                if (cursor == null) {
                    notes += "${kind.name}: no cursor returned"
                    continue
                }
                cursor.use {
                    val nameColumn = it.getColumnIndexOrThrow("name")
                    val valueColumn = it.getColumnIndexOrThrow("value")
                    while (it.moveToNext()) {
                        val name = it.getString(nameColumn) ?: continue
                        if (!VehicleLightCalibration.isCandidateName(name)) continue
                        val value = it.getString(valueColumn)?.trim() ?: continue
                        if (value.isNotEmpty() && value.length <= 64 && '\n' !in value) {
                            values[LightSource(kind, name)] = value
                        }
                    }
                }
            } catch (e: Exception) {
                notes += "${kind.name}: enumeration unavailable (${e.javaClass.simpleName})"
            }
        }
        // A direct lookup may work even when table enumeration is blocked by the ROM.
        val probes = listOf(
            LightSource(LightSourceKind.SYSTEM, "Headlamp"),
            LightSource(LightSourceKind.SYSFS, VehicleLightCalibration.PANEL_PATH),
            LightSource(LightSourceKind.PROPERTY, VehicleLightCalibration.THEME_PROPERTY)
        )
        for (source in probes) {
            val result = read(source)
            if (result.raw != null) values[source] = result.raw
            notes += "${source.label} = ${result.raw ?: "UNKNOWN"} (${result.detail})"
        }
        return LightSnapshot(values.toMap(), notes.toList())
    }
}

@Stable
class VehicleLightsController(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("vehicle_lights_v2", Context.MODE_PRIVATE)
    private val reader = LightSourceReader(app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var worker: Job? = null
    private var observer: ContentObserver? = null
    private var foreground = false
    private var previewJob: Job? = null

    var mapping by mutableStateOf(loadMapping())
        private set
    var reading by mutableStateOf(LightReading())
        private set
    var preview by mutableStateOf<Boolean?>(null)
        private set

    /** UNKNOWN uses an unlit drawing, not a claim that the physical vehicle lights are OFF. */
    val renderedLightsOn: Boolean get() = preview ?: (reading.on == true)

    private fun loadMapping(): LightMapping? = try {
        val kind = prefs.getString("kind", null)
        val key = prefs.getString("key", null)
        val off = prefs.getString("off", null)
        val on = prefs.getString("on", null)
        if (kind == null || key == null || off == null || on == null) null
        else LightMapping(LightSource(LightSourceKind.valueOf(kind), key), off, on)
    } catch (_: Exception) {
        null
    }

    fun useMapping(value: LightMapping) {
        mapping = value
        prefs.edit().putString("kind", value.source.kind.name)
            .putString("key", value.source.key).putString("off", value.offValue)
            .putString("on", value.onValue).apply()
        endPreview()
        restart()
    }

    fun forgetMapping() {
        prefs.edit().clear().apply()
        mapping = null
        endPreview()
        restart()
    }

    fun start() {
        if (foreground) return
        foreground = true
        restart()
    }

    fun stop() {
        foreground = false
        stopWorker()
        endPreview()
        reading = LightReading(detail = "Paused while launcher is not visible; re-read on return.")
    }

    fun dispose() {
        stop()
        scope.cancel()
    }

    private fun stopWorker() {
        worker?.cancel()
        worker = null
        observer?.let { runCatching { app.contentResolver.unregisterContentObserver(it) } }
        observer = null
    }

    private fun restart() {
        stopWorker()
        val selected = mapping
        reading = LightReading(detail = when {
            selected == null -> "Not configured. Run the OFF / ON calibration."
            !foreground -> "Paused while launcher is not visible."
            else -> "Reading ${selected.source.label} ..."
        })
        if (!foreground || selected == null) return

        val events = Channel<Unit>(Channel.CONFLATED)
        val uri = reader.uri(selected.source)
        if (uri != null) {
            val watcher = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) { events.trySend(Unit) }
            }
            try {
                app.contentResolver.registerContentObserver(uri, false, watcher)
                observer = watcher
            } catch (_: Exception) {
                // A slow safety poll below still works on ROMs which reject observers.
            }
        }
        worker = scope.launch {
            // The settings path is event-driven with a backup poll for broken vendor notifications.
            // SYSFS has no Android observer. getprop is opt-in via calibration and slower to poll.
            val period = when (selected.source.kind) {
                LightSourceKind.SYSFS -> 750L
                LightSourceKind.PROPERTY -> 2_000L
                else -> 2_000L
            }
            val ticker = launch {
                while (isActive) {
                    events.trySend(Unit)
                    delay(period)
                }
            }
            try {
                for (event in events) {
                    val result = withContext(Dispatchers.IO) { reader.read(selected.source) }
                    ensureActive()
                    val value = selected.decode(result.raw)
                    reading = result.copy(on = value, detail = when {
                        result.raw == null -> "${selected.source.label}: ${result.detail}"
                        value == null -> "Unexpected value '${result.raw}' from ${selected.source.label}"
                        else -> selected.source.label
                    })
                }
            } finally {
                ticker.cancel()
                events.close()
            }
        }
    }

    suspend fun capture(): LightSnapshot = withContext(Dispatchers.IO) { reader.snapshot() }

    /** Drawing-only test. Never drives a vehicle output or changes a system setting. */
    fun previewImage(on: Boolean) {
        previewJob?.cancel()
        preview = on
        previewJob = scope.launch {
            delay(8_000L)
            preview = null
        }
    }

    fun endPreview() {
        previewJob?.cancel()
        previewJob = null
        preview = null
    }

    fun diagnosticText(captures: List<LightSnapshot>): String = buildString {
        appendLine("CarLauncher illumination diagnostics v2")
        appendLine("Manufacturer=${Build.MANUFACTURER}; model=${Build.MODEL}")
        appendLine("Device=${Build.DEVICE}; board=${Build.BOARD}; hardware=${Build.HARDWARE}")
        appendLine("Android=${Build.VERSION.RELEASE}; SDK=${Build.VERSION.SDK_INT}; build=${Build.DISPLAY}")
        appendLine("Selected=${mapping?.source?.label ?: "NONE"}")
        appendLine("Physical signal=${reading.on ?: "UNKNOWN"}; raw=${reading.raw ?: "absent"}")
        appendLine("Status=${reading.detail}")
        appendLine("Preview=${preview ?: "disabled"}")
        captures.forEachIndexed { index, snap ->
            appendLine("\nCapture ${index + 1} (${if (index % 2 == 0) "OFF" else "ON"})")
            snap.values.toSortedMap(compareBy { it.label }).forEach { (source, raw) ->
                appendLine("${source.label}=$raw")
            }
            snap.notes.forEach { appendLine(it) }
        }
        appendLine("\nRepeated candidates (correlation only; verify on vehicle):")
        VehicleLightCalibration.candidates(captures).forEach {
            appendLine("${it.source.label}: OFF=${it.offValue}; ON=${it.onValue}")
        }
    }
}

private fun Context.lightLifecycleOwner(): LifecycleOwner? {
    var current: Context = this
    repeat(16) {
        if (current is LifecycleOwner) return current as LifecycleOwner
        val base = (current as? ContextWrapper)?.baseContext ?: return null
        if (base === current) return null
        current = base
    }
    return null
}

@Composable
fun rememberVehicleLightsController(): VehicleLightsController {
    val context = LocalContext.current
    val controller = remember(context.applicationContext) {
        VehicleLightsController(context.applicationContext)
    }
    val owner = remember(context) { context.lightLifecycleOwner() }
    DisposableEffect(controller, owner) {
        val lifecycle = owner?.lifecycle
        val listener = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> controller.start()
                Lifecycle.Event.ON_STOP -> controller.stop()
                else -> Unit
            }
        }
        lifecycle?.addObserver(listener)
        if (lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true) controller.start()
        onDispose {
            lifecycle?.removeObserver(listener)
            controller.dispose()
        }
    }
    return controller
}
