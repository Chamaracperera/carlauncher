package com.example.carlauncher.radio

import java.util.Locale
import kotlin.math.roundToInt

/** Commands describe buttons, not assumed MCU operation codes. */
enum class RadioButton(val label: String) {
    PREVIOUS("Previous station"), NEXT("Next station")
}

data class RadioActionChoice(val id: String, val label: String)
data class RadioFrequency(val band: String, val khz: Int) {
    val unit: String get() = if (band == "FM") "MHz" else "kHz"
    val number: String get() = if (band == "FM")
        String.format(Locale.US, "%.2f", khz / 1000.0).trimEnd('0').trimEnd('.')
    else khz.toString()
}

/** Pure functions shared with JVM tests. Never fabricate a station from a button press. */
object RadioRules {
    const val SESSION_PREVIOUS = "session:previous"
    const val SESSION_NEXT = "session:next"
    const val AUTO = "auto"
    const val DISABLED = "disabled"

    fun actionFor(button: RadioButton, saved: String?, available: Set<String>): String? {
        val id = when (saved ?: AUTO) {
            DISABLED -> return null
            AUTO -> when (button) {
                RadioButton.PREVIOUS -> SESSION_PREVIOUS
                RadioButton.NEXT -> SESSION_NEXT
            }
            else -> saved!!
        }
        return id.takeIf { it in available }
    }

    /** Returns an index in the input lists; never select another package's session. */
    fun sessionIndex(selectedPackage: String?, packages: List<String>, playing: List<Boolean>): Int? {
        if (selectedPackage.isNullOrBlank() || packages.size != playing.size) return null
        val matching = packages.indices.filter { packages[it] == selectedPackage }
        val active = matching.filter { playing[it] }
        return when {
            active.size == 1 -> active.single()
            matching.size == 1 -> matching.single()
            else -> null // Multiple sessions are ambiguous, not a reason to use the music app.
        }
    }

    private val mhz = Regex("(?i)(?<![\\d.])([0-9]{2,3}(?:[.,][0-9]{1,3})?)\\s*MHz\\b")
    private val fm = Regex("(?i)\\bFM\\s*[:=-]?\\s*([0-9]{2,3}(?:[.,][0-9]{1,3})?)(?![\\d.,])")
    private val khz = Regex("(?i)(?<![\\d.])([0-9]{3,4})\\s*kHz\\b")
    private val am = Regex("(?i)\\bAM\\s*[:=-]?\\s*([0-9]{3,4})(?![\\d.])")

    /** Only explicit band/unit text. Bare song-title numbers are not tuner telemetry. */
    fun frequency(texts: List<String>): RadioFrequency? {
        val found = linkedSetOf<RadioFrequency>()
        for (text in texts) {
            for (pattern in listOf(mhz, fm)) {
                for (m in pattern.findAll(text)) {
                    val value = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: continue
                    if (value in 64.0..108.0) found += RadioFrequency("FM", (value * 1000).roundToInt())
                }
            }
            for (pattern in listOf(khz, am)) {
                for (m in pattern.findAll(text)) {
                    val value = m.groupValues[1].toIntOrNull() ?: continue
                    if (value in 150..30000) found += RadioFrequency("AM", value)
                }
            }
        }
        return found.singleOrNull() // Conflicting reported frequencies remain unparsed.
    }
}
