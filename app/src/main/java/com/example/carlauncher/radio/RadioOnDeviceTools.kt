package com.example.carlauncher.radio

import com.example.carlauncher.ui.theme.CarTheme
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Runs inside the existing Radio setup dialog; nothing changes the light or map modules. */
@Composable
fun RadioOnDeviceTools(theme: CarTheme, radio: RadioState) {
    val xy = radio.xy
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var targetMenu by remember { mutableStateOf(false) }
    var includePrograms by rememberSaveable { mutableStateOf(true) }
    var saving by rememberSaveable { mutableStateOf(false) }
    var pendingReport by rememberSaveable { mutableStateOf("") }
    var pendingPackage by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingPrograms by rememberSaveable { mutableStateOf(true) }
    var exportStatus by rememberSaveable { mutableStateOf("") }
    val saveFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri == null) {
            saving = false
            exportStatus = "Save cancelled; nothing was exported."
        } else scope.launch {
            saving = true
            try {
                val result = RadioSupportExport.save(context, uri, pendingPackage, pendingReport, pendingPrograms)
                exportStatus = "Saved ZIP: ${result.apkCount} APK(s), ${result.libraryCount} library file(s). " +
                        if (result.apkCount == 0 && pendingPrograms)
                            "No readable radio APKs; share the report inside the ZIP instead." else "Transfer this ZIP to your phone/computer."
                Toast.makeText(context, "Radio support ZIP saved", Toast.LENGTH_LONG).show()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                exportStatus = "Export failed: ${e.javaClass.simpleName}. Delete any incomplete ZIP and try another folder."
            } finally { saving = false }
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("YD / XYAUTO — no cable tools", color = theme.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Text("Tested seek commands are saved for this radio and firmware. Configure while parked, at low volume. " +
                "A successful send does not mean the tuner accepted it. The frequency will NOT be invented.",
            color = theme.subText, fontSize = 12.sp)
        Box {
            OutlinedButton(enabled = xy.targets.isNotEmpty(), onClick = { targetMenu = true }) {
                Text(if (xy.target == XyRadioRules.SYSTEM_ROUTE) "Destination: XYAUTO system receiver"
                else "Destination: ${xy.target.ifBlank { "Choose radio first" }}", color = theme.accent, fontSize = 12.sp)
            }
            DropdownMenu(expanded = targetMenu, onDismissRequest = { targetMenu = false }) {
                xy.targets.forEach { target ->
                    DropdownMenuItem(text = {
                        Text(if (target == XyRadioRules.SYSTEM_ROUTE) "System receiver — last resort; may affect active media" else target)
                    }, onClick = { xy.chooseTarget(target); targetMenu = false })
                }
            }
        }
        if (xy.target == XyRadioRules.SYSTEM_ROUTE) {
            Text("Unscoped vendor broadcast: use ONLY with FM playing, not Music/Bluetooth. " +
                    "Your confirmed profile and permission are saved when you leave or restart the launcher. Prefer a package-specific destination.",
                color = theme.subText, fontSize = 12.sp)
        }
        Row {
            Checkbox(checked = xy.armed, onCheckedChange = xy::setArmed)
            Text("Allow seek controls (use only while factory FM is playing)", color = theme.text,
                fontSize = 12.sp, modifier = Modifier.padding(top = 12.dp).weight(1f))
        }
        listOf(RadioButton.PREVIOUS, RadioButton.NEXT).forEach { button ->
            val confirmed = if (button == RadioButton.PREVIOUS) xy.previousConfirmed else xy.nextConfirmed
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(enabled = xy.armed && xy.targets.isNotEmpty(), onClick = { xy.test(button) }) {
                    Text(if (button == RadioButton.PREVIOUS) "Test seek previous" else "Test seek next", color = theme.accent)
                }
                TextButton(enabled = xy.armed && xy.wasSubmitted(button), onClick = { xy.confirm(button) }) {
                    Text(if (confirmed) "Confirmed by you" else "It changed the station", color = theme.accent)
                }
            }
        }
        Text(xy.message, color = theme.subText, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled = xy.canEnable, onClick = xy::enable) {
                Text(if (xy.profileValid) "Settings saved" else "Save tested controls", color = theme.accent)
            }
            TextButton(onClick = xy::disable) { Text("Disable", color = theme.accent) }
        }
        Text("Vendor controls: ${if (xy.ready) "enabled (user-confirmed)" else if (xy.profileValid) "saved; controls disabled above" else "not enabled"}. " +
                "No seek is sent on resume or startup. Frequency updates are read-only.",
            color = theme.subText, fontSize = 12.sp)

        Text("Save radio files without ADB", color = theme.text, fontWeight = FontWeight.Bold)
        Text("Save a ZIP on this player, a USB drive, or an available document provider. It includes a report and, " +
                "when readable, the installed factory radio's program files. It does not copy private app data. " +
                "Review and share privately; nothing is uploaded automatically.", color = theme.subText, fontSize = 12.sp)
        Row {
            Checkbox(checked = includePrograms, onCheckedChange = { includePrograms = it }, enabled = !saving)
            Text("Include installed radio APKs / declared radio libraries", color = theme.text,
                fontSize = 12.sp, modifier = Modifier.padding(top = 12.dp).weight(1f))
        }
        OutlinedButton(enabled = !saving, onClick = {
            scope.launch {
                saving = true
                try {
                    // Capture while foreground. Opening the system save picker pauses RadioState.
                    pendingReport = radio.report()
                    pendingPackage = radio.selectedPackage
                    pendingPrograms = includePrograms
                    saveFile.launch("YD_Radio_Support.zip")
                } catch (e: CancellationException) { saving = false; throw e }
                catch (e: Exception) {
                    saving = false
                    exportStatus = "Cannot open Save dialog: ${e.javaClass.simpleName}. " +
                            "This firmware may not include a document picker. Use a local APK-export app instead."
                }
            }
        }) { Text(if (saving) "Saving / choose location…" else "Save radio support ZIP", color = theme.accent) }
        if (exportStatus.isNotBlank()) Text(exportStatus, color = theme.subText, fontSize = 12.sp)
    }
}
