package com.example.carlauncher.radio

import com.example.carlauncher.ui.dashboard.DashboardEnv
import com.example.carlauncher.ui.theme.CarTheme
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Both styles use exactly the same state and callbacks; no local frequency or presets. */
@Composable
fun RadioCardContent(theme: CarTheme, env: DashboardEnv, modifier: Modifier = Modifier) {
    val radio = env.radio
    val open by rememberUpdatedState(env.onRadio)
    val setup by rememberUpdatedState(env.onRadioSetup)
    Column(modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("RADIO${radio.frequency?.let { " · ${it.band}" }.orEmpty()}",
                color = theme.subText, fontSize = 9.sp, lineHeight = 11.sp, modifier = Modifier.weight(1f))
            Icon(Icons.Filled.Settings, "Radio setup", tint = theme.accent,
                modifier = Modifier.size(20.dp).clip(CircleShape).clickable { setup() }.padding(2.dp))
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            RadioCardButton(theme, radio, RadioButton.PREVIOUS, Icons.Filled.SkipPrevious)
            Column(
                Modifier.weight(1f).heightIn(min = 32.dp).pointerInput(Unit) {
                    detectTapGestures(onTap = { open() }, onLongPress = { setup() })
                }, horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                val freq = radio.frequency
                Text(freq?.number ?: radio.stationTitle.ifBlank { "—" },
                    color = theme.text, fontSize = if (freq != null) 22.sp else 13.sp,
                    fontWeight = FontWeight.Medium, lineHeight = if (freq != null) 24.sp else 16.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center)
                if (freq != null) Text(if (radio.frequencyIsLastKnown) "${freq.unit} · last known" else freq.unit,
                    color = theme.subText, fontSize = 9.sp, lineHeight = 10.sp, maxLines = 1)
            }
            RadioCardButton(theme, radio, RadioButton.NEXT, Icons.Filled.SkipNext)
        }
        Text(if (radio.commandStatus.isNotBlank()) radio.commandStatus else radio.status,
            color = theme.subText, fontSize = 9.sp, lineHeight = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
    }
}

@Composable
private fun RadioCardButton(theme: CarTheme, radio: RadioState, button: RadioButton,
                            icon: ImageVector) {
    val enabled = radio.canPress(button)
    Box(Modifier.width(44.dp).height(36.dp)
        .clip(RoundedCornerShape(8.dp))
        .clickable(enabled = enabled) { radio.press(button) }, contentAlignment = Alignment.Center) {
        Icon(icon, button.label, tint = if (enabled) theme.text else theme.subText.copy(alpha = 0.30f),
            modifier = Modifier.size(28.dp))
    }
}

@Composable
fun RadioSetupDialog(theme: CarTheme, radio: RadioState, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var apps by remember { mutableStateOf<List<RadioAppChoice>>(emptyList()) }
    var showApps by remember { mutableStateOf(false) }
    var appError by remember { mutableStateOf("") }
    var loadingApps by remember { mutableStateOf(false) }
    var reportBusy by remember { mutableStateOf(false) }
    var noticeMenu by remember { mutableStateOf(false) }

    LaunchedEffect(showApps) {
        if (showApps) {
            loadingApps = true
            appError = ""
            try { apps = radioAppChoices(context) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { appError = "Cannot list apps: ${e.javaClass.simpleName}" }
            finally { loadingApps = false }
        }
    }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxWidth(0.92f).heightIn(max = 440.dp)
            .clip(RoundedCornerShape(20.dp)).background(theme.card)
            .border(1.dp, theme.track, RoundedCornerShape(20.dp))
            .padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Radio setup", color = theme.text, fontSize = 20.sp,
                    fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                TextButton(onClick = onClose) { Text("Done", color = theme.accent) }
            }
            Text("Configure while parked. Tested seek settings and reported FM frequency are saved automatically. Only use seek while FM is playing.",
                color = theme.subText, fontSize = 12.sp)
            Text("App: ${radio.selectedPackage ?: "Not selected"}\nStatus: ${radio.status}\nSource: ${radio.source}",
                color = theme.text, fontSize = 13.sp)
            Text("Reported: ${radio.stationTitle.ifBlank { "No station data" }} ${radio.stationText}",
                color = theme.subText, fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { showApps = !showApps }) { Text("Choose radio", color = theme.accent) }
                OutlinedButton(onClick = radio::openRadio) { Text("Open radio", color = theme.accent) }
                TextButton(onClick = radio::refresh) { Text("Refresh", color = theme.accent) }
            }
            if (!radio.access) {
                Text("Notification access allows Android to expose another app's media session and notification controls. It does not unlock a private MCU service.",
                    color = theme.subText, fontSize = 12.sp)
                OutlinedButton(onClick = radio::openAccessSettings) {
                    Text("Enable notification access", color = theme.accent)
                }
            }
            if (showApps) {
                Text("Select the factory FM radio app, not Music or Bluetooth. Open it once and return here.",
                    color = theme.subText, fontSize = 12.sp)
                if (loadingApps) Text("Reading installed launchable apps…", color = theme.subText)
                if (appError.isNotBlank()) Text(appError, color = theme.subText)
                // This list exists only while setup is expanded; no icon bitmaps are decoded.
                apps.forEach { app ->
                    Text("${app.label}\n${app.component}", color = theme.text, fontSize = 12.sp,
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                            .clickable { radio.chooseApp(app); showApps = false }.padding(8.dp))
                }
            }
            if (radio.noticeChoices.size > 1 || radio.selectedNoticeId != null) {
                Box {
                    OutlinedButton(onClick = { noticeMenu = true }) { Text("Choose radio notification", color = theme.accent) }
                    DropdownMenu(expanded = noticeMenu, onDismissRequest = { noticeMenu = false }) {
                        DropdownMenuItem(text = { Text("Automatic — only when one exists") },
                            onClick = { radio.chooseNotice(null); noticeMenu = false })
                        radio.noticeChoices.forEach { notice ->
                            DropdownMenuItem(text = { Text("${notice.title} (${notice.id})") },
                                onClick = { radio.chooseNotice(notice.id); noticeMenu = false })
                        }
                    }
                }
            }
            GalaRadioTools(theme, radio)
            RadioOnDeviceTools(theme, radio)
            Text("Button mapping", color = theme.text, fontWeight = FontWeight.Bold)
            Text("Automatic uses your enabled, tested XY seek profile, otherwise the radio's advertised Previous/Next commands. Keep your working mappings. The frequency is read from the radio, not calculated from button presses.",
                color = theme.subText, fontSize = 12.sp)
            RadioButton.values().forEach { button -> RadioMappingRow(theme, radio, button) }
            if (radio.actionChoices.isEmpty()) {
                Text("No controls enabled. Use the on-device tools above to test candidate seek commands or save the factory radio program files. If you already saved a profile, check whether controls are disabled or the radio app changed.",
                    color = theme.subText, fontSize = 12.sp)
            }
            if (radio.commandStatus.isNotBlank()) Text(radio.commandStatus, color = theme.text, fontSize = 12.sp)
            OutlinedButton(enabled = !reportBusy, onClick = {
                scope.launch {
                    reportBusy = true
                    try {
                        val report = radio.report()
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("Radio diagnostics", report))
                        Toast.makeText(context, "Radio report copied", Toast.LENGTH_SHORT).show()
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        Toast.makeText(context, "Report failed: ${e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
                    } finally { reportBusy = false }
                }
            }) { Text(if (reportBusy) "Preparing report…" else "Copy radio report", color = theme.accent) }
        }
    }
}

@Composable
private fun RadioMappingRow(theme: CarTheme, radio: RadioState, button: RadioButton) {
    var menu by remember { mutableStateOf(false) }
    val saved = radio.mapping(button)
    val label = when (saved) {
        RadioRules.AUTO -> "Automatic"
        RadioRules.DISABLED -> "Disabled"
        else -> radio.actionChoices.firstOrNull { it.id == saved }?.label ?: "Mapped action is not available"
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(button.label, color = theme.text, fontSize = 13.sp)
            Text(label, color = theme.subText, fontSize = 11.sp, maxLines = 2)
        }
        Box {
            TextButton(onClick = { menu = true }) { Text("Change", color = theme.accent) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false },
                modifier = Modifier.heightIn(max = 280.dp)) {
                DropdownMenuItem(text = { Text("Automatic") }, onClick = {
                    radio.mapButton(button, RadioRules.AUTO); menu = false
                })
                DropdownMenuItem(text = { Text("Disabled") }, onClick = {
                    radio.mapButton(button, RadioRules.DISABLED); menu = false
                })
                radio.actionChoices.filter { radio.permittedMapping(button, it.id) }.forEach { action ->
                    DropdownMenuItem(text = { Text(action.label) }, onClick = {
                        radio.mapButton(button, action.id); menu = false
                    })
                }
            }
        }
        TextButton(enabled = radio.canPress(button), onClick = { radio.press(button) }) {
            Text("Test", color = if (radio.canPress(button)) theme.accent else theme.subText)
        }
    }
}
