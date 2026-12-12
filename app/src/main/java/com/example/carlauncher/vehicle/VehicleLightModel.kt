package com.example.carlauncher.vehicle

/** No Android dependencies: calibration and value decoding can be unit-tested on a JVM. */
enum class LightSourceKind { SYSTEM, GLOBAL, SECURE, SYSFS, PROPERTY }

data class LightSource(val kind: LightSourceKind, val key: String) {
    val label: String get() = "${kind.name.lowercase()}:$key"
}

data class LightMapping(val source: LightSource, val offValue: String, val onValue: String) {
    init {
        require(source.key.isNotBlank())
        require(offValue.isNotBlank() && onValue.isNotBlank())
        require(offValue == offValue.trim() && onValue == onValue.trim())
        require(offValue != onValue) { "ON and OFF must be different." }
    }

    /** Missing, denied, and unexpected values are UNKNOWN, never fabricated OFF values. */
    fun decode(raw: String?): Boolean? = when (raw?.trim()) {
        onValue -> true
        offValue -> false
        else -> null
    }
}

data class LightReading(
    val on: Boolean? = null,
    val raw: String? = null,
    val detail: String = "Not configured. Open Settings > Vehicle lights."
)

data class LightSnapshot(
    val values: Map<LightSource, String>,
    val notes: List<String> = emptyList()
)

object VehicleLightCalibration {
    const val PANEL_PATH = "/sys/class/twctrl/panel_lights"
    const val THEME_PROPERTY = "persist.tw.theme.mode"

    // Only inspect lighting-related settings. Do not export unrelated device settings.
    private val lightName = Regex(
        "head|lamp|illum|(^|[_.])ill($|[_.])|panel.*light|light.*panel|day.*night|night.*day|theme.*mode",
        RegexOption.IGNORE_CASE
    )
    private val excluded = Regex(
        "brightness|night_display|ui_night_mode|password|token|secret|android_id|serial|address|color|colour|temperature|schedule|sunrise|sunset",
        RegexOption.IGNORE_CASE
    )

    fun isCandidateName(key: String): Boolean =
        lightName.containsMatchIn(key) && !excluded.containsMatchIn(key)

    /** Four captures must be OFF, ON, OFF, ON, in that order. Missing keys are rejected. */
    fun candidates(captures: List<LightSnapshot>): List<LightMapping> {
        if (captures.size != 4) return emptyList()
        return captures[0].values.mapNotNull { (source, rawOff1) ->
            val off1 = rawOff1.trim()
            val on1 = captures[1].values[source]?.trim() ?: return@mapNotNull null
            val off2 = captures[2].values[source]?.trim() ?: return@mapNotNull null
            val on2 = captures[3].values[source]?.trim() ?: return@mapNotNull null
            if (off1.isBlank() || on1.isBlank() || off1 == on1 || off1 != off2 || on1 != on2) {
                return@mapNotNull null
            }
            LightMapping(source, off1.trim(), on1.trim())
        }.sortedWith(compareBy<LightMapping> {
            when {
                it.source.kind == LightSourceKind.SYSTEM && it.source.key == "Headlamp" -> 0
                it.source.kind == LightSourceKind.SYSFS -> 1
                it.source.kind == LightSourceKind.PROPERTY -> 3
                else -> 2
            }
        }.thenBy { it.source.label })
    }
}
