package com.example.carlauncher.radio

/** Firmware candidates, NOT a universal tuner API. No scan, reset, CAN or MCU commands. */
object XyRadioRules {
    const val SYSTEM_ROUTE = "__xy_system_receiver__"
    const val PREVIOUS_ID = "xy-tested:seek-prev"
    const val NEXT_ID = "xy-tested:seek-next"
    val knownPackages = listOf(
        "com.acloud.stub.localradio", "com.acloud.stub.extradio", "com.android.fmradio"
    )

    fun action(button: RadioButton): String? = when (button) {
        RadioButton.PREVIOUS -> "xy.android.seek_prev"
        RadioButton.NEXT -> "xy.android.seek_next"
        else -> null // Seek is NOT fine tuning. Never invent a step-frequency command.
    }
    fun id(button: RadioButton): String? = when (button) {
        RadioButton.PREVIOUS -> PREVIOUS_ID
        RadioButton.NEXT -> NEXT_ID
        else -> null
    }
    fun isVendorId(id: String?) = id == PREVIOUS_ID || id == NEXT_ID
    fun permittedMapping(button: RadioButton, id: String) =
        !isVendorId(id) || (button == RadioButton.PREVIOUS || button == RadioButton.NEXT)

    fun profileMatches(enabled: Boolean, savedPackage: String?, currentPackage: String?,
                       savedTag: String?, currentTag: String?, targetInstalled: Boolean): Boolean =
        enabled && !currentPackage.isNullOrBlank() && savedPackage == currentPackage &&
            !currentTag.isNullOrBlank() && savedTag == currentTag && targetInstalled

    fun ready(profileValid: Boolean, target: String, armed: Boolean): Boolean =
        profileValid && (target != SYSTEM_ROUTE || armed)
}
