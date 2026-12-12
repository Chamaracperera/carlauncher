package com.example.carlauncher.radio

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/** These are discovery hints only, NOT proof of a supported hardware-control protocol. */
private val KNOWN_RADIO_PACKAGES = setOf(
    "com.android.fmradio", "com.mediatek.fmradio", "com.caf.fmradio", "com.syu.radio",
    "com.syu.carradio", "com.microntek.radio", "com.nwd.radio", "com.ts.MainUI",
    "com.hzbhd.radio", "com.hcn.radio", "com.autochips.radio", "com.android.fmradio.ext"
)

data class RadioAppChoice(val label: String, val packageName: String, val component: String)

suspend fun radioAppChoices(context: Context): List<RadioAppChoice> = withContext(Dispatchers.IO) {
    val app = context.applicationContext
    val pm = app.packageManager
    @Suppress("DEPRECATION")
    val list = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
    list.filter { it.activityInfo.packageName != app.packageName }
        .map { info -> RadioAppChoice(
            info.loadLabel(pm).toString(), info.activityInfo.packageName,
            ComponentName(info.activityInfo.packageName, info.activityInfo.name).flattenToString()
        ) }
        .distinctBy { it.component }
        .sortedWith(compareBy<RadioAppChoice> {
            val name = "${it.label} ${it.packageName}".lowercase(Locale.ROOT)
            if (it.packageName in KNOWN_RADIO_PACKAGES || "radio" in name || Regex("\\bfm\\b").containsMatchIn(name)) 0 else 1
        }.thenBy { it.label.lowercase(Locale.ROOT) })
}

private fun savedRadioIntent(context: Context, prefs: SharedPreferences, pkg: String): Intent? {
    val component = prefs.getString("radio_component", null)?.let(ComponentName::unflattenFromString)
    if (component?.packageName == pkg) return Intent(Intent.ACTION_MAIN)
        .addCategory(Intent.CATEGORY_LAUNCHER).setComponent(component)
    return context.packageManager.getLaunchIntentForPackage(pkg)
}

/** A saved app wins. Otherwise only one unambiguous radio candidate may be selected. */
fun findRadioPackage(ctx: Context, prefs: SharedPreferences): String? {
    prefs.getString("radio_pkg", null)?.takeIf { it.isNotBlank() }?.let { return it }
    val pm = ctx.packageManager
    @Suppress("DEPRECATION")
    val candidates = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        .filter {
            val name = it.loadLabel(pm).toString().lowercase(Locale.ROOT)
            it.activityInfo.packageName != ctx.packageName &&
                    (it.activityInfo.packageName in KNOWN_RADIO_PACKAGES || name.contains("radio") || Regex("\\bfm\\b").containsMatchIn(name))
        }.map { it.activityInfo.packageName }.distinct()
    return candidates.singleOrNull()
}

fun launchRadio(ctx: Context, prefs: SharedPreferences): Boolean {
    val pkg = findRadioPackage(ctx, prefs) ?: return false
    val intent = savedRadioIntent(ctx, prefs, pkg) ?: return false
    return try {
        ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        // The observed package MUST be the same app that was actually opened.
        if (prefs.getString("radio_pkg", null) != pkg) prefs.edit().putString("radio_pkg", pkg).apply()
        true
    } catch (_: Exception) { false }
}
