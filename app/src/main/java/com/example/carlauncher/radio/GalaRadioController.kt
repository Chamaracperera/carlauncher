package com.example.carlauncher.radio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat

/** Read-only listener for GalaRadio frequency broadcasts.
 * No service commands, shell, MCU writes, fabricated events or auto-retries.
 * The exported vendor broadcasts are unauthenticated, app-reported data; never safety telemetry.
 */
@Stable
class GalaRadioController(context: Context, private val changed: () -> Unit) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("radio_gala_v1", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private var selected: String? = null
    private var disposed = false
    private var registered by mutableStateOf(false)
    // Cache is bound to the selected app, GalaRadio version and firmware.
    private var cacheTag: String? = null
    private var lastObservedKhz: Int? = null
    private var lastObservedAt = 0L
    private val events = mutableListOf<String>()

    var enabled by mutableStateOf(prefs.getBoolean("enabled", false)); private set
    var installed by mutableStateOf(false); private set
    var frequencyKhz by mutableStateOf<Int?>(null); private set
    var lastKnown by mutableStateOf(false); private set
    var waiting by mutableStateOf(false); private set
    var message by mutableStateOf("Enable the GalaRadio bridge to listen for frequency updates."); private set
    var widgetEvents by mutableIntStateOf(0); private set
    var acceptedEvents by mutableIntStateOf(0); private set
    var uiSyncEvents by mutableIntStateOf(0); private set

    val listening: Boolean get() = registered
    val frequency: RadioFrequency? get() = if (enabled && registered)
        frequencyKhz?.let { RadioFrequency("FM", it) } else null

    private val deadline = Runnable {
        if (waiting) {
            waiting = false
            message = if (frequencyKhz != null) "Last known frequency; no new update received."
            else "No matching radio frequency update. Use a working seek or open the native radio."
            changed()
        }
    }
    private fun small(value: Any?): String = when (value) {
        null -> "null"
        is CharSequence -> value.take(64).toString().replace('\n', ' ')
        is Number, is Boolean -> value.toString().take(64)
        else -> "<non-primitive>"
    }
    private val receiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!registered || disposed || !enabled || intent == null) return
            try {
                val action = intent.action ?: return
                if (action != GalaRadioProtocol.FREQUENCY_EVENT && action != GalaRadioProtocol.UI_SYNC_EVENT) return
                val extras = intent.extras
                val band = extras?.get("fmoram")
                val text = extras?.get("freqstr")
                val freq = extras?.get("freq")
                val value = extras?.get("value")
                events.add("$action: fmoram=${small(band)}; freqstr=${small(text)}; freq=${small(freq)}; value=${small(value)}")
                while (events.size > 8) events.removeAt(0)
                if (action == GalaRadioProtocol.UI_SYNC_EVENT) {
                    uiSyncEvents++
                    if (frequencyKhz == null && !waiting)
                        message = "UI-sync event received; still waiting for the radio's widget frequency report."
                    // xy.update.freq can be a UI instruction. Never accept our requested value as feedback.
                    changed()
                    return
                }
                widgetEvents++
                val khz = GalaRadioProtocol.parseWidgetFrequency(band, text, freq, value)
                if (khz == null) {
                    // Explicit AM is not FM. Forget its obsolete FM cache. A malformed
                    // event alone does not erase a legitimate last reported station.
                    val isAm = (band as? CharSequence)?.let {
                        it.length <= 16 && Regex("(?i)AM[1-3]?").matches(it.toString().trim())
                    } == true
                    if (isAm) clearCache() else lastKnown = frequencyKhz != null
                    message = if (isAm) "AM selected; no FM frequency to display."
                    else "Unknown/ambiguous radio update; retaining last known FM if available."
                    changed()
                    return
                }
                acceptedEvents++
                lastObservedKhz = khz
                lastObservedAt = SystemClock.elapsedRealtime()
                frequencyKhz = khz
                lastKnown = false
                saveCache(khz)
                main.removeCallbacks(deadline)
                waiting = false
                message = "Radio-reported FM ${GalaRadioProtocol.mhz(khz)} MHz"
                changed()
            } catch (e: Exception) {
                lastKnown = frequencyKhz != null
                message = "Unreadable radio event: ${e.javaClass.simpleName}"
                changed()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun packageTag(pkg: String): String? = try {
        app.packageManager.getPackageInfo(pkg, 0).let {
            "$pkg:${it.versionCode}:${it.versionName}:${it.lastUpdateTime}"
        }
    } catch (_: Exception) { null }

    private fun probe() {
        val galaTag = packageTag(GalaRadioProtocol.PACKAGE)
        installed = galaTag != null
        val pkg = selected
        val selectedTag = if (pkg != null && pkg in XyRadioRules.knownPackages)
            if (pkg == GalaRadioProtocol.PACKAGE) galaTag else packageTag(pkg) else null
        val tag = if (galaTag != null && selectedTag != null)
            "${Build.FINGERPRINT}|$selectedTag|$galaTag" else null
        if (tag == cacheTag) return
        cacheTag = tag
        cancelWaiting()
        frequencyKhz = null; lastKnown = false
        lastObservedKhz = null; lastObservedAt = 0L
        events.clear()
        widgetEvents = 0; acceptedEvents = 0; uiSyncEvents = 0
        if (tag != null && prefs.getString("last_fm_tag", null) == tag) {
            val saved = prefs.getInt("last_fm_khz", 0)
            if (saved in GalaRadioProtocol.MIN_KHZ..GalaRadioProtocol.MAX_KHZ) {
                frequencyKhz = saved
                lastObservedKhz = saved
                lastKnown = true // Restored storage is never presented as fresh tuner data.
            }
        }
    }
    private fun saveCache(khz: Int) {
        val tag = cacheTag ?: return
        // Avoid a disk write for repeated identical widget broadcasts.
        if (prefs.getString("last_fm_tag", null) != tag || prefs.getInt("last_fm_khz", 0) != khz) {
            prefs.edit().putString("last_fm_tag", tag).putInt("last_fm_khz", khz).apply()
        }
    }
    private fun clearCache() {
        cancelWaiting()
        frequencyKhz = null; lastKnown = false
        lastObservedKhz = null; lastObservedAt = 0L
        if (cacheTag != null && prefs.getString("last_fm_tag", null) == cacheTag) {
            prefs.edit().remove("last_fm_tag").remove("last_fm_khz").apply()
        }
    }
    fun configure(pkg: String?) {
        if (disposed) return
        selected = pkg
        probe()
        updateRegistration()
    }
    private fun updateRegistration() {
        val wanted = enabled && installed && cacheTag != null && !disposed
        if (!wanted && registered) {
            runCatching { app.unregisterReceiver(receiver) }
            registered = false
            lastKnown = frequencyKhz != null
            cancelWaiting()
        } else if (wanted && !registered) {
            try {
                val filter = IntentFilter().apply {
                    addAction(GalaRadioProtocol.FREQUENCY_EVENT)
                    addAction(GalaRadioProtocol.UI_SYNC_EVENT)
                }
                // Remains registered while the launcher Activity exists, so opening native FM can be observed.
                // No polling or background service. dispose() unregisters it.
                ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
                registered = true
                message = if (frequencyKhz != null) "Restored last known FM; listening for new radio updates."
                else "Listening. Press your working Previous/Next button to trigger a frequency update."
            } catch (e: Exception) {
                registered = false
                message = "Frequency receiver failed: ${e.javaClass.simpleName}"
            }
        }
    }
    fun changeEnabled(value: Boolean) {
        enabled = value
        prefs.edit().putBoolean("enabled", value).apply()
        probe()
        updateRegistration()
        if (!value) message = "GalaRadio bridge disabled; existing XY seek controls are unchanged."
        changed()
    }
    fun awaitSeekFeedback() {
        if (!registered || !enabled) return
        // Keep the previous confirmed value visible but label it as last known.
        lastKnown = frequencyKhz != null
        waiting = true
        main.removeCallbacks(deadline)
        main.postDelayed(deadline, 4500L)
        message = "Seek sent; waiting for radio frequency."
        changed()
    }
    private fun cancelWaiting() {
        main.removeCallbacks(deadline)
        waiting = false
    }
    fun pause() {
        cancelWaiting()
        lastKnown = frequencyKhz != null
        if (lastKnown) message = "Last known FM; listening for new radio updates."
        // Receiver stays read-only so changes made in the native radio can be received.
    }
    fun dispose() {
        disposed = true
        cancelWaiting()
        updateRegistration()
        main.removeCallbacksAndMessages(null)
    }
    fun report(): String = buildString {
        appendLine("Gala read-only frequency: enabled=$enabled; listening=$registered; installed=$installed")
        appendLine("Gala events: widget=$widgetEvents; accepted=$acceptedEvents; ui-sync-only=$uiSyncEvents")
        appendLine("Gala frequency kHz=$frequencyKhz; last-reported=$lastObservedKhz; age-ms=" +
                if (lastObservedAt == 0L) "unknown" else (SystemClock.elapsedRealtime() - lastObservedAt).toString())
        appendLine("Gala waiting=$waiting; last-known=$lastKnown; status=$message")
        events.forEach { appendLine("Gala event $it") }
        appendLine("Gala data is unauthenticated radio-widget data; UI-sync events are diagnostic only.")
    }
}
