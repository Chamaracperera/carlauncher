package com.example.carlauncher.radio

import com.example.carlauncher.MediaListenerService
import com.example.carlauncher.core.startSafely
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect

/** One instance for ALL dashboard styles. Commands never alter displayed station locally.
 * Public advertised interfaces remain supported. An optional XYAUTO seek adapter is
 * enabled only after on-device user confirmation; it does not invent tuner feedback.
 */
@Stable
class RadioState(context: Context, private val prefs: SharedPreferences) {
    private val app = context.applicationContext
    private val manager = app.getSystemService(MediaSessionManager::class.java)
    private val listenerName = ComponentName(app, MediaListenerService::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var foreground = false
    private var disposed = false
    private var observingSessions = false
    private var controller: MediaController? = null
    private var sessions: List<MediaController> = emptyList()
    private var notificationJob: Job? = null
    private var connectionJob: Job? = null
    private var confirmationJob: Job? = null
    private var notifications: List<RadioNotice> = emptyList()
    private var actions = emptyMap<String, () -> Unit>()
    private var bindings = emptyMap<RadioButton, String>()
    private var lastCommandAt = -1000L
    private var sessionError = ""
    private var lastFingerprint = ""
    val xy = XyRadioController(app) { if (!disposed) refresh() }
    val gala = GalaRadioController(app) { onGalaChanged() }

    private fun onGalaChanged() {
        if (foreground && !disposed) {
            commandStatus = gala.message
            publish()
        }
    }

    var selectedPackage by mutableStateOf(prefs.getString("radio_pkg", null)); private set
    var frequency by mutableStateOf<RadioFrequency?>(null); private set
    var frequencyIsLastKnown by mutableStateOf(false); private set
    var stationTitle by mutableStateOf(""); private set
    var stationText by mutableStateOf(""); private set
    var status by mutableStateOf("Choose radio app"); private set
    var source by mutableStateOf("NONE"); private set
    var commandStatus by mutableStateOf(""); private set
    var access by mutableStateOf(false); private set
    var actionChoices by mutableStateOf<List<RadioActionChoice>>(emptyList()); private set
    var noticeChoices by mutableStateOf<List<RadioNotice>>(emptyList()); private set
    var selectedNoticeId by mutableStateOf<String?>(null); private set
    // A version read makes preference-only binding changes observable by Compose.
    private var bindingVersion by mutableIntStateOf(0)

    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "radio_pkg" || key == "radio_component" || key?.startsWith("radio_v1:") == true) {
            main.post { if (!disposed) refresh() }
        }
    }
    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { list ->
        if (foreground) {
            sessions = list.orEmpty()
            attachSelectedSession()
        }
    }
    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) { if (foreground) publish() }
        override fun onPlaybackStateChanged(state: PlaybackState?) { if (foreground) refresh() }
        override fun onSessionDestroyed() { if (foreground) refresh() }
    }

    init { prefs.registerOnSharedPreferenceChangeListener(preferenceListener) }

    fun start() {
        if (disposed) return
        if (!foreground) {
            foreground = true
            connectionJob = scope.launch {
                RadioNotifications.connected.collect {
                    if (foreground) refresh()
                }
            }
            notificationJob = scope.launch {
                RadioNotifications.notices.collect {
                    notifications = it
                    if (foreground) publish()
                }
            }
        }
        refresh()
    }

    fun stop() {
        foreground = false
        xy.pause()
        gala.pause()
        notificationJob?.cancel(); notificationJob = null
        connectionJob?.cancel(); connectionJob = null
        confirmationJob?.cancel(); confirmationJob = null
        commandStatus = ""
        detach()
        if (observingSessions) runCatching { manager?.removeOnActiveSessionsChangedListener(sessionsListener) }
        observingSessions = false
        sessions = emptyList()
        actions = emptyMap()
        actionChoices = emptyList()
        status = "Launcher paused"
    }

    fun dispose() {
        stop()
        disposed = true
        gala.dispose()
        prefs.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        main.removeCallbacksAndMessages(null)
        scope.cancel()
    }

    fun refresh() {
        if (disposed) return
        val pkg = prefs.getString("radio_pkg", null)
        if (pkg != selectedPackage) {
            detach()
            selectedPackage = pkg
            frequency = null
            frequencyIsLastKnown = false
            stationTitle = ""
            stationText = ""
            commandStatus = ""
            lastFingerprint = ""
            confirmationJob?.cancel()
        }
        xy.refresh(selectedPackage)
        gala.configure(selectedPackage)
        bindings = RadioButton.values().associateWith {
            prefs.getString(bindingKey(it), RadioRules.AUTO) ?: RadioRules.AUTO
        }
        bindingVersion++
        selectedNoticeId = prefs.getString(noticeKey(), null)
        access = NotificationManagerCompat.getEnabledListenerPackages(app).contains(app.packageName)
        if (!foreground) return
        sessionError = ""
        if (!access) {
            detach()
            sessions = emptyList()
            if (observingSessions) runCatching { manager?.removeOnActiveSessionsChangedListener(sessionsListener) }
            observingSessions = false
        } else {
            try {
                if (!observingSessions && manager != null) {
                    manager.addOnActiveSessionsChangedListener(sessionsListener, listenerName, main)
                    observingSessions = true
                }
                sessions = manager?.getActiveSessions(listenerName).orEmpty()
                attachSelectedSession()
            } catch (e: Exception) {
                sessionError = e.javaClass.simpleName
                detach()
                sessions = emptyList()
            }
        }
        RadioNotifications.refresh()
        publish()
    }

    private fun detach() {
        controller?.let { runCatching { it.unregisterCallback(callback) } }
        controller = null
    }

    private fun attachSelectedSession() {
        val index = RadioRules.sessionIndex(selectedPackage, sessions.map { it.packageName },
            sessions.map { runCatching { it.playbackState?.state == PlaybackState.STATE_PLAYING }.getOrDefault(false) })
        val next = index?.let { sessions[it] }
        if (next?.sessionToken != controller?.sessionToken) {
            detach()
            if (next != null) {
                try {
                    next.registerCallback(callback, main)
                    controller = next
                } catch (e: Exception) { sessionError = e.javaClass.simpleName }
            }
        }
        publish()
    }

    private fun publish() {
        if (!foreground || disposed) return
        val choices = mutableListOf<RadioActionChoice>()
        val commands = linkedMapOf<String, () -> Unit>()
        fun add(id: String, label: String, run: () -> Unit) {
            if (commands.putIfAbsent(id, run) == null) choices += RadioActionChoice(id, label)
        }
        val c = controller?.takeIf { access && it.packageName == selectedPackage }
        val m = runCatching { c?.metadata }.getOrNull()
        val p = runCatching { c?.playbackState }.getOrNull()
        if (c != null && p != null) {
            if (p.actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L) {
                add(RadioRules.SESSION_PREVIOUS, "Session: Previous (radio-defined)") {
                    c.transportControls.skipToPrevious()
                }
            }
            if (p.actions and PlaybackState.ACTION_SKIP_TO_NEXT != 0L) {
                add(RadioRules.SESSION_NEXT, "Session: Next (radio-defined)") {
                    c.transportControls.skipToNext()
                }
            }
            p.customActions.orEmpty().forEach { custom ->
                val id = "custom:${custom.action}"
                add(id, "Radio action: ${custom.name}") {
                    // Only an action actually advertised by this selected session, no guessed string.
                    c.transportControls.sendCustomAction(custom.action, null)
                }
            }
        }
        noticeChoices = if (access) notifications.filter { it.packageName == selectedPackage } else emptyList()
        val notice = if (selectedNoticeId != null) noticeChoices.firstOrNull { it.id == selectedNoticeId }
        else noticeChoices.singleOrNull()
        notice?.actions?.forEach { action ->
            add(action.id, "Notification: ${action.label}") { action.intent.send() }
        }
        if (xy.ready) {
            add(XyRadioRules.PREVIOUS_ID, "XY seek previous (user-tested)") {
                xy.command(RadioButton.PREVIOUS)
                gala.awaitSeekFeedback()
            }
            add(XyRadioRules.NEXT_ID, "XY seek next (user-tested)") {
                xy.command(RadioButton.NEXT)
                gala.awaitSeekFeedback()
            }
        }
        actions = commands.toMap()
        actionChoices = choices
        val mediaTexts = listOf(
            m?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
            m?.getString(MediaMetadata.METADATA_KEY_TITLE),
            m?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE),
            m?.getString(MediaMetadata.METADATA_KEY_ARTIST)
        ).mapNotNull { it?.trim()?.takeIf(String::isNotEmpty)?.take(240) }.distinct()
        val noticeTexts = listOfNotNull(notice?.title, notice?.text).filter { it.isNotBlank() }
        // Fresh reports outrank a stored last-known value. Never synthesize a frequency.
        val galaFrequency = gala.frequency
        val liveFrequency = galaFrequency?.takeUnless { gala.lastKnown }
            ?: RadioRules.frequency(mediaTexts) ?: RadioRules.frequency(noticeTexts)
        frequency = liveFrequency ?: galaFrequency
        frequencyIsLastKnown = liveFrequency == null && galaFrequency != null
        stationTitle = mediaTexts.firstOrNull() ?: noticeTexts.firstOrNull().orEmpty()
        stationText = mediaTexts.drop(1).firstOrNull() ?: noticeTexts.drop(1).firstOrNull().orEmpty()
        source = when {
            frequencyIsLastKnown -> "GALA_WIDGET (last known)"
            galaFrequency != null && !gala.lastKnown -> "GALA_WIDGET (radio-reported)"
            c != null && notice != null -> "SESSION + NOTIFICATION"
            c != null -> "SESSION"
            notice != null -> "NOTIFICATION"
            else -> "NONE"
        }
        status = when {
            selectedPackage.isNullOrBlank() -> "Choose radio app"
            gala.waiting -> "Waiting for radio frequency"
            frequencyIsLastKnown -> "Last known station; listening for update"
            galaFrequency != null && !gala.lastKnown -> "GalaRadio frequency received"
            xy.ready -> if (frequency == null) "XY seek enabled; no frequency feedback"
            else "XY seek enabled; app-reported frequency"
            xy.profileValid && !xy.ready -> "Saved radio controls disabled in setup"
            !access -> "Enable notification access"
            source != "NONE" && actions.isEmpty() -> "Station data only; no exposed controls"
            source != "NONE" -> "Radio connected"
            sessionError.isNotEmpty() -> "Session access: $sessionError"
            noticeChoices.size > 1 -> "Choose a radio notification in setup"
            sessions.count { it.packageName == selectedPackage } > 1 -> "Multiple radio sessions; open native radio"
            else -> "No radio interface exposed; open radio / setup"
        }
        val fingerprint = "$selectedPackage|$frequency|$stationTitle|$stationText"
        if (lastFingerprint.isNotEmpty() && fingerprint != lastFingerprint && source != "NONE" &&
            ((frequency != null && !frequencyIsLastKnown) || stationTitle.isNotBlank()) &&
            commandStatus == "Sent; waiting for station update") {
            confirmationJob?.cancel()
            commandStatus = "New radio data received"
        }
        lastFingerprint = fingerprint
    }

    private fun bindingKey(button: RadioButton) = "radio_v1:${selectedPackage.orEmpty()}:${button.name}"
    private fun noticeKey() = "radio_v1:${selectedPackage.orEmpty()}:notice"
    fun mapping(button: RadioButton): String {
        @Suppress("UNUSED_VARIABLE") val version = bindingVersion
        return bindings[button] ?: RadioRules.AUTO
    }
    fun mapButton(button: RadioButton, actionId: String) {
        if (!permittedMapping(button, actionId)) {
            commandStatus = "This mapping is not available. Choose Previous or Next."
            return
        }
        if (actionId != RadioRules.AUTO && actionId != RadioRules.DISABLED && !actions.containsKey(actionId)) {
            commandStatus = "The advertised action changed. Refresh radio setup."
            return
        }
        prefs.edit().putString(bindingKey(button), actionId).apply()
        refresh()
    }
    fun chooseNotice(id: String?) {
        prefs.edit().apply { if (id == null) remove(noticeKey()) else putString(noticeKey(), id) }.apply()
        refresh()
    }
    fun permittedMapping(button: RadioButton, id: String): Boolean =
        XyRadioRules.permittedMapping(button, id) && !id.startsWith("gala:")

    private fun resolvedAction(button: RadioButton, available: Set<String>): String? {
        val saved = mapping(button)
        if (!permittedMapping(button, saved)) return null
        if (saved == RadioRules.AUTO) {
            val vendor = XyRadioRules.id(button)
            if (vendor != null && vendor in available) return vendor
        }
        return RadioRules.actionFor(button, saved, available)
    }
    fun canPress(button: RadioButton): Boolean =
        resolvedAction(button, actionChoices.map { it.id }.toSet()) != null

    fun press(button: RadioButton) {
        if (!foreground || disposed) return
        val id = resolvedAction(button, actions.keys)
        val command = id?.let { actions[it] }
        if (command == null) {
            commandStatus = "This radio action is not available. Open radio setup."
            Toast.makeText(app, commandStatus, Toast.LENGTH_SHORT).show()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastCommandAt < 220L) return
        lastCommandAt = now
        confirmationJob?.cancel()
        try {
            commandStatus = "Sent; waiting for station update"
            command()
            if (XyRadioRules.isVendorId(id)) {
                commandStatus = if (gala.listening) gala.message
                else "XY seek sent; check actual radio (no tuner acknowledgement)"
                return
            }
            confirmationJob = scope.launch {
                delay(3000L)
                if (commandStatus == "Sent; waiting for station update")
                    commandStatus = "No new station data reported; check native radio"
            }
        } catch (e: Exception) {
            commandStatus = "Radio command failed: ${e.javaClass.simpleName}" +
                    e.message?.take(180)?.let { ": $it" }.orEmpty()
            Toast.makeText(app, commandStatus, Toast.LENGTH_LONG).show()
            refresh()
        }
    }

    fun chooseApp(choice: RadioAppChoice) {
        prefs.edit().putString("radio_pkg", choice.packageName)
            .putString("radio_component", choice.component).apply()
        refresh()
    }
    fun openRadio() {
        if (!launchRadio(app, prefs)) Toast.makeText(app, "Choose the native radio app in setup", Toast.LENGTH_LONG).show()
    }
    fun openAccessSettings() { app.startSafely(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }

    /** No unrelated notifications, logs, account data, or artwork are exported. */
    suspend fun report(): String {
        val pkg = selectedPackage
        val observed = buildString {
            appendLine("CarLauncher radio diagnostics v5 — saved seek profile + last known frequency")
            appendLine("Manufacturer=${Build.MANUFACTURER}; model=${Build.MODEL}")
            appendLine("Device=${Build.DEVICE}; board=${Build.BOARD}; hardware=${Build.HARDWARE}")
            appendLine("Android=${Build.VERSION.RELEASE}; SDK=${Build.VERSION.SDK_INT}; build=${Build.DISPLAY}")
            appendLine("Low-RAM flag=${app.getSystemService(android.app.ActivityManager::class.java)?.isLowRamDevice}")
            appendLine("Selected package=$pkg")
            appendLine("Selected component=${prefs.getString("radio_component", null)}")
            appendLine("Notification access=$access; source=$source; status=$status")
            appendLine("Matching sessions=${sessions.count { it.packageName == pkg }}")
            appendLine("Reported title=$stationTitle; text=$stationText; frequency=$frequency; last-known=$frequencyIsLastKnown")
            appendLine("Last command=$commandStatus")
            append(xy.report())
            append(gala.report())
            noticeChoices.forEach { appendLine("Notification ${it.id}: ${it.title} / ${it.text}") }
            actionChoices.forEach { appendLine("Advertised action ${it.id}: ${it.label}") }
            RadioButton.values().forEach { appendLine("Mapping ${it.name}=${mapping(it)}") }
        }
        return withContext(Dispatchers.IO) {
            observed + buildString {
                if (pkg != null) try {
                    @Suppress("DEPRECATION")
                    val info = app.packageManager.getPackageInfo(pkg,
                        PackageManager.GET_SERVICES or PackageManager.GET_RECEIVERS)
                    appendLine("Radio version=${info.versionName}")
                    info.services.orEmpty().take(60).forEach {
                        appendLine("Service=${it.name}; exported=${it.exported}; permission=${it.permission}")
                    }
                    info.receivers.orEmpty().take(60).forEach {
                        appendLine("Receiver=${it.name}; exported=${it.exported}; permission=${it.permission}")
                    }
                } catch (e: Exception) { appendLine("Package inspection=${e.javaClass.simpleName}") }
                appendLine("XY seek unchanged. GalaRadio is read-only: received widget frequency only. No direct frequency commands or synthetic feedback.")
            }
        }
    }
}

private fun Context.radioLifecycleOwner(): LifecycleOwner? {
    var current = this
    repeat(16) {
        if (current is LifecycleOwner) return current as LifecycleOwner
        val next = (current as? ContextWrapper)?.baseContext ?: return null
        if (next === current) return null
        current = next
    }
    return null
}

@Composable
fun rememberRadioState(prefs: SharedPreferences): RadioState {
    val context = LocalContext.current
    val radio = remember(context.applicationContext, prefs) { RadioState(context.applicationContext, prefs) }
    val owner = remember(context) { context.radioLifecycleOwner() }
    DisposableEffect(radio, owner) {
        val lifecycle = owner?.lifecycle
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> radio.start()
                Lifecycle.Event.ON_RESUME -> radio.refresh()
                Lifecycle.Event.ON_STOP -> radio.stop()
                else -> Unit
            }
        }
        lifecycle?.addObserver(observer)
        if (lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true) radio.start()
        onDispose { lifecycle?.removeObserver(observer); radio.dispose() }
    }
    return radio
}
