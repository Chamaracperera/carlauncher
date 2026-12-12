package com.example.carlauncher.radio

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** GalaRadio protocol candidate observed in a different XYAuto firmware.
 * Constants are grounded in the reference recorded in SOURCES.md, not guessed.
 * Read-only frequency feedback. No direct tuning commands or synthetic station values.
 */
object GalaRadioProtocol {
    const val PACKAGE = "com.acloud.stub.extradio"
    const val FREQUENCY_EVENT = "com.android.radio.widget.freq_volue" // firmware spelling
    const val UI_SYNC_EVENT = "xy.update.freq" // UI sync; NOT independent tuner feedback
    const val MIN_KHZ = 87_500
    const val MAX_KHZ = 108_000

    fun mhz(khz: Int): String = String.format(Locale.US, "%.2f", khz / 1000.0)

    private fun integralKhz(value: Double): Int? {
        if (!value.isFinite()) return null
        val n = value.roundToInt()
        return n.takeIf { it in MIN_KHZ..MAX_KHZ && abs(value - n) < 0.02 }
    }
    private fun boundedText(value: Any?): String? = when (value) {
        is CharSequence -> if (value.length <= 64) value.toString().trim() else null
        else -> null
    }
    private val decimalMhz = Regex("(?i)^(?:FM[1-3]?\\s*[:=-]?\\s*)?([0-9]{2,3}(?:[.,][0-9]{1,3})?)\\s*(?:MHz)?$")
    private val rawKhzText = Regex("(?i)^([0-9]{5,6})\\s*(?:kHz)?$")

    /** No arbitrary song-title parsing or rounding of 0.05 MHz stations into 0.1 MHz. */
    private fun textKhz(raw: String): Int? {
        rawKhzText.matchEntire(raw)?.let { return integralKhz(it.groupValues[1].toDouble()) }
        val match = decimalMhz.matchEntire(raw) ?: return null
        return integralKhz(match.groupValues[1].replace(',', '.').toDouble() * 1000.0)
    }
    private fun numericKhz(raw: Any?, explicitFm: Boolean): Int? {
        val number = when (raw) {
            is Int, is Long, is Short, is Float, is Double -> (raw as Number).toDouble()
            is String -> {
                if (raw.length > 64) return null
                textKhz(raw.trim())?.let { return it }
                raw.trim().replace(',', '.').toDoubleOrNull() ?: return null
            }
            else -> return null
        }
        if (!number.isFinite()) return null
        return when {
            number in 87_500.0..108_000.0 -> integralKhz(number)
            number in 87.5..108.0 -> integralKhz(number * 1000.0)
            // Short integer representations are accepted only with an explicit FM band.
            explicitFm && number in 875.0..1080.0 -> integralKhz(number * 100.0)
            explicitFm && number in 8750.0..10800.0 -> integralKhz(number * 10.0)
            else -> null
        }
    }
    fun parseWidgetFrequency(band: Any?, freqText: Any?, frequency: Any?, value: Any?): Int? {
        val b = boundedText(band)?.uppercase(Locale.ROOT).orEmpty()
        if (band != null && b.isEmpty()) return null
        if (b.isNotEmpty() && !Regex("FM[1-3]?").matches(b)) return null
        val explicitFm = b.isNotEmpty()
        val text = boundedText(freqText)
        if (freqText != null && text == null) return null
        // Conflicting fields are ambiguous: reject instead of selecting a convenient value.
        val found = linkedSetOf<Int>()
        if (!text.isNullOrEmpty()) {
            val parsed = textKhz(text) ?: return null
            found += parsed
        }
        if (frequency != null) {
            val parsed = numericKhz(frequency, explicitFm) ?: return null
            found += parsed
        }
        // "value" is a fallback field, not a second source when freq/freqstr exists.
        if (found.isEmpty() && value != null) numericKhz(value, explicitFm)?.let { found += it }
        return found.singleOrNull()
    }
}
