package com.example.carlauncher.radio

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.compose.runtime.*

/** Opt-in tests of two published XYAUTO action strings. A send is NOT an acknowledgement.
 * Only the user's explicit confirmation saves a profile. No auto-probing on launch.
 */
@Stable
class XyRadioController(context: Context, private val changed: () -> Unit) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("radio_xy_noadb_v1", Context.MODE_PRIVATE)
    private var selected: String? = null
    private var selectedTag = ""
    private var lastSendAt = -2000L
    private var submitted = emptySet<RadioButton>()

    var targets by mutableStateOf<List<String>>(emptyList()); private set
    var target by mutableStateOf(""); private set
    var profileValid by mutableStateOf(false); private set
    // Keep the observable storage separate from the public command method.
    // A mutable property named "armed" would generate another setArmed(Boolean).
    private var armedState by mutableStateOf(false)
    val armed: Boolean get() = armedState
    var previousConfirmed by mutableStateOf(false); private set
    var nextConfirmed by mutableStateOf(false); private set
    var message by mutableStateOf("No vendor test has been run."); private set

    // Persist permission to use the tested controls, not a claim that FM is playing.
    val ready: Boolean get() = profileValid && armed
    val canEnable: Boolean get() = previousConfirmed && nextConfirmed && armed
    fun wasSubmitted(button: RadioButton): Boolean = button in submitted

    @Suppress("DEPRECATION")
    private fun packageTag(pkg: String): String? = try {
        app.packageManager.getPackageInfo(pkg, 0).let {
            "$pkg:${it.versionCode}:${it.versionName}:${it.lastUpdateTime}"
        }
    } catch (_: PackageManager.NameNotFoundException) { null }
    catch (_: SecurityException) { null }

    private fun currentTag(): String? {
        val pkg = selected ?: return null
        val sourceTag = packageTag(pkg) ?: return null
        val routeTag = if (target == XyRadioRules.SYSTEM_ROUTE) "system" else packageTag(target) ?: return null
        return "${Build.FINGERPRINT}|$sourceTag|$routeTag"
    }

    fun refresh(pkg: String?) {
        val wasValid = profileValid
        val available = (listOfNotNull(pkg) + XyRadioRules.knownPackages).distinct()
            .filter { packageTag(it) != null }
        val tag = pkg?.let { packageTag(it) }.orEmpty()
        val identityChanged = pkg != selected || tag != selectedTag
        if (identityChanged) {
            selected = pkg; selectedTag = tag
            armedState = false
            submitted = emptySet(); previousConfirmed = false; nextConfirmed = false
            target = if (prefs.getString("package", null) == pkg)
                prefs.getString("target", null).orEmpty() else ""
        }
        targets = if (pkg.isNullOrBlank() || tag.isEmpty()) emptyList()
        else available + XyRadioRules.SYSTEM_ROUTE
        if (target !in targets) target = targets.firstOrNull().orEmpty()
        profileValid = XyRadioRules.profileMatches(
            prefs.getBoolean("enabled", false), prefs.getString("package", null), pkg,
            prefs.getString("tag", null), currentTag(), target in targets
        ) && prefs.getString("target", null) == target
        if (profileValid) {
            // Older builds already saved a profile only after both tests were confirmed.
            // Migrate those profiles without asking the owner to repeat the tests.
            armedState = prefs.getBoolean("controls_allowed", true)
            if (!wasValid || identityChanged) {
                previousConfirmed = true
                nextConfirmed = true
                message = if (armed) "Saved seek controls restored. Use only while FM is playing."
                else "Saved profile restored; controls disabled by you."
            }
        } else if (wasValid) {
            // An app/firmware/route mismatch must never silently authorize an untested target.
            armedState = false
            submitted = emptySet(); previousConfirmed = false; nextConfirmed = false
            message = "Saved profile no longer matches. Check the radio app and repeat both tests."
        }
    }

    fun setArmed(value: Boolean) {
        armedState = value
        if (profileValid) prefs.edit().putBoolean("controls_allowed", value).apply()
        changed()
    }
    fun pause() {
        // Only an unfinished test loses its temporary permission. A validated profile
        // keeps its saved preference; RadioState still blocks commands when not visible.
        if (!profileValid) armedState = false
    }
    fun chooseTarget(value: String) {
        if (value !in targets || value == target) return
        prefs.edit().putBoolean("enabled", false).putBoolean("controls_allowed", false).apply()
        target = value; profileValid = false; armedState = false
        submitted = emptySet(); previousConfirmed = false; nextConfirmed = false
        message = "New destination. Open FM, return, then test both directions."
        changed()
    }

    fun test(button: RadioButton) {
        if (!armed) { message = "Confirm you are parked and FM is playing first."; return }
        try {
            send(button)
            submitted = submitted + button
            if (button == RadioButton.PREVIOUS) previousConfirmed = false else nextConfirmed = false
            message = "Request sent; NOT confirmed. Did the actual FM station change in that direction?"
        } catch (e: Exception) {
            submitted = submitted - button
            if (button == RadioButton.PREVIOUS) previousConfirmed = false else nextConfirmed = false
            message = "Test not sent: ${e.message ?: e.javaClass.simpleName}"
        }
    }
    fun confirm(button: RadioButton) {
        if (button !in submitted || !armed) return
        when (button) {
            RadioButton.PREVIOUS -> previousConfirmed = true
            RadioButton.NEXT -> nextConfirmed = true
            else -> return
        }
        message = "User-confirmed station change. This does not supply frequency feedback."
    }
    fun enable() {
        val tag = currentTag() ?: return
        if (!canEnable || selected.isNullOrBlank()) return
        prefs.edit().putBoolean("enabled", true).putString("package", selected)
            .putString("target", target).putString("tag", tag)
            .putBoolean("controls_allowed", true).apply()
        profileValid = true
        message = "Both seek directions confirmed. Settings saved; restored when you return or restart."
        changed()
    }
    fun disable() {
        prefs.edit().putBoolean("enabled", false).putBoolean("controls_allowed", false).apply()
        profileValid = false; armedState = false
        submitted = emptySet(); previousConfirmed = false; nextConfirmed = false
        message = "Vendor controls disabled and saved. Existing Android radio interfaces are unchanged."
        changed()
    }
    fun command(button: RadioButton) {
        check(ready) { "Vendor controls are not enabled/armed" }
        // Recheck the chosen application's version before sending after an update.
        check(prefs.getString("tag", null) == currentTag()) { "Radio/firmware changed; repeat setup" }
        send(button)
        message = "XY seek request sent. No tuner acknowledgement or numeric frequency was received."
    }
    private fun send(button: RadioButton) {
        val action = XyRadioRules.action(button) ?: error("Fine tuning is not supported by this adapter")
        check(target in targets && selected != null) { "Choose a valid destination" }
        val now = SystemClock.elapsedRealtime()
        check(now - lastSendAt >= 800L) { "Wait briefly before another seek" }
        lastSendAt = now
        val intent = Intent(action).addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        if (target != XyRadioRules.SYSTEM_ROUTE) intent.setPackage(target)
        // Exactly one user-requested seek. No retry, autoscan, extras, raw MCU codes or shell.
        app.sendBroadcast(intent)
    }
    fun report(): String = buildString {
        appendLine("XY candidate adapter: user-confirmed=$profileValid; armed=$armed; ready=$ready")
        appendLine("XY destination=$target; installed candidates=${targets.joinToString()}")
        appendLine("XY test confirmations: previous=$previousConfirmed; next=$nextConfirmed")
        appendLine("XY status=$message")
        appendLine("XY seek sends are not tuner acknowledgements. Frequency is supplied separately by the read-only listener.")
    }
}
