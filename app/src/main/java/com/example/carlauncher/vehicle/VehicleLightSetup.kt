package com.example.carlauncher.vehicle

import com.example.carlauncher.ui.components.CarImage
import com.example.carlauncher.ui.theme.CarTheme
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Setup is deliberately explicit: a readable value alone is not proof of an illumination signal. */
@Composable
fun VehicleLightSetupDialog(
    theme: CarTheme,
    controller: VehicleLightsController,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var captures by remember { mutableStateOf<List<LightSnapshot>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val candidates = remember(captures) { VehicleLightCalibration.candidates(captures) }
    val physical = when (controller.reading.on) {
        true -> "ON"
        false -> "OFF"
        null -> "UNKNOWN"
    }
    DisposableEffect(controller) { onDispose { controller.endPreview() } }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            Modifier.fillMaxWidth(0.94f).fillMaxHeight(0.92f)
                .clip(RoundedCornerShape(20.dp)).background(theme.card).padding(16.dp)
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Vehicle lights", color = theme.text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                LightSetupButton("Close", theme, onClick = onClose)
            }
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Set up while parked. This changes only the car illustration.", color = theme.subText, fontSize = 13.sp)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text("Signal: $physical", color = theme.accent, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                        Text("Raw value: ${controller.reading.raw ?: "unavailable"}", color = theme.text, fontSize = 12.sp)
                        Text(controller.reading.detail, color = theme.subText, fontSize = 12.sp)
                        controller.preview?.let {
                            Text("IMAGE TEST: ${if (it) "ON" else "OFF"} (8 seconds)", color = theme.accent, fontSize = 12.sp)
                        }
                    }
                    CarImage(
                        theme = theme,
                        modifier = Modifier.width(230.dp).height(100.dp),
                        lightsOn = controller.renderedLightsOn,
                        animating = false,
                        gpsSpeed = { 0 }
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LightSetupButton("Test image ON", theme) { controller.previewImage(true) }
                    LightSetupButton("Test image OFF", theme) { controller.previewImage(false) }
                    LightSetupButton("End test", theme) { controller.endPreview() }
                }
                Text(
                    "First verify both image glows with the test buttons. These buttons do not test hardware detection.",
                    color = theme.subText, fontSize = 12.sp
                )

                Text("Learn the illumination signal", color = theme.text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                Text(
                    "Keep this launcher open. Use the physical lights or panel-light switch you want to follow. " +
                        "Do not change screen brightness, launcher theme, or other settings during calibration. " +
                        "Capture OFF, ON, OFF, ON; pause briefly after each switch change.",
                    color = theme.subText, fontSize = 13.sp
                )
                if (captures.size < 4) {
                    val target = if (captures.size % 2 == 0) "OFF" else "ON"
                    Text("Step ${captures.size + 1} / 4: turn lights $target", color = theme.text, fontWeight = FontWeight.Bold)
                    LightSetupButton(
                        if (busy) "Reading..." else "Capture $target",
                        theme, enabled = !busy
                    ) {
                        scope.launch {
                            busy = true
                            message = ""
                            controller.endPreview()
                            try {
                                delay(500L)
                                captures = captures + controller.capture()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                message = "Capture failed: ${e.javaClass.simpleName}"
                            } finally {
                                busy = false
                            }
                        }
                    }
                } else if (candidates.isEmpty()) {
                    Text(
                        "No readable signal repeated OFF / ON / OFF / ON. Nothing has been guessed or selected. " +
                            "Copy the report. A private vendor broadcast/service may need a firmware-specific adapter.",
                        color = theme.text, fontSize = 13.sp
                    )
                } else {
                    Text(
                        "Matching sources found. Select a lamp/panel source; prefer Headlamp or panel_lights " +
                            "over a theme property. Then toggle lights again and watch Signal and the image above. " +
                            "Reject a source that also changes with manual theme/brightness while physical lights stay fixed.",
                        color = theme.subText, fontSize = 13.sp
                    )
                    candidates.forEach { candidate ->
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(candidate.source.label, color = theme.text, fontSize = 13.sp)
                            Text("OFF = ${candidate.offValue}; ON = ${candidate.onValue}", color = theme.subText, fontSize = 12.sp)
                            LightSetupButton(
                                if (candidate == controller.mapping) "Selected" else "Use this source",
                                theme
                            ) {
                                controller.useMapping(candidate)
                                message = "Saved. Toggle the real lights and check the live signal. Test again after restarting the launcher."
                            }
                        }
                    }
                }
                if (captures.isNotEmpty()) {
                    Text("Captured: ${captures.size} / 4", color = theme.subText, fontSize = 12.sp)
                    LightSetupButton("Restart calibration", theme, enabled = !busy) {
                        captures = emptyList()
                        message = "Previous mapping remains active until you select a replacement."
                    }
                }
                controller.mapping?.let {
                    Text("Saved source: ${it.source.label}", color = theme.text, fontSize = 12.sp)
                    LightSetupButton("Forget saved source", theme, enabled = !busy) {
                        controller.forgetMapping()
                        captures = emptyList()
                        message = "Source removed. UNKNOWN is not the same as physical lights OFF."
                    }
                }
                LightSetupButton("Copy diagnostic report", theme, enabled = !busy) {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText(
                        "CarLauncher illumination", controller.diagnosticText(captures)
                    ))
                    message = "Report copied. Review it before sharing; it includes device/build details and lighting-related values."
                }
                if (message.isNotEmpty()) Text(message, color = theme.accent, fontSize = 13.sp)
                Text(
                    "No Android dark-mode fallback. Missing, blocked, or unexpected values remain UNKNOWN. " +
                        "For UNKNOWN the image is unlit. No vehicle outputs are controlled.",
                    color = theme.subText, fontSize = 12.sp
                )
            }
        }
    }
}

@Composable
private fun LightSetupButton(
    label: String,
    theme: CarTheme,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        colors = ButtonDefaults.buttonColors(containerColor = theme.accent.copy(alpha = 0.22f), contentColor = theme.text)
    ) {
        Text(label, fontSize = 12.sp)
    }
}
