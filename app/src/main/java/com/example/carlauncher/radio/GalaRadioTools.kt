package com.example.carlauncher.radio

import com.example.carlauncher.ui.theme.CarTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Adds setup inside the existing dialog. Does not touch XY route, light settings or styles. */
@Composable
fun GalaRadioTools(theme: CarTheme, radio: RadioState) {
    val gala = radio.gala
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Text("Radio frequency display", color = theme.text,
            fontWeight = FontWeight.Bold, fontSize = 16.sp)
        Text("Read-only GalaRadio widget updates. " +
                "Keep your working XY seek destination and mappings unchanged.", color = theme.subText, fontSize = 12.sp)
        Row {
            Checkbox(checked = gala.enabled, onCheckedChange = gala::changeEnabled)
            Text("Enable GalaRadio frequency display", color = theme.text, fontSize = 13.sp,
                modifier = Modifier.weight(1f).padding(top = 12.dp))
        }
        Text(if (gala.listening) "Listening for radio updates" else if (gala.installed) "Frequency listener not active" else "GalaRadio package not visible or not installed", color = theme.subText, fontSize = 12.sp)
        Text("Frequency: ${gala.frequency?.let { "${it.number} ${it.unit}" + if (gala.lastKnown) " (last known)" else "" } ?: "Not received"}\n" +
                "Widget events: ${gala.widgetEvents}; valid FM: ${gala.acceptedEvents}; UI-sync only: ${gala.uiSyncEvents}",
            color = theme.text, fontSize = 13.sp)
        Text("After enabling, press the working seek Previous/Next below while factory FM is playing. " +
                "A saved number is marked last known until fresh feedback arrives. Only received FM values are saved.",
            color = theme.subText, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled = radio.canPress(RadioButton.PREVIOUS),
                onClick = { radio.press(RadioButton.PREVIOUS) }) { Text("Seek previous", color = theme.accent) }
            OutlinedButton(enabled = radio.canPress(RadioButton.NEXT),
                onClick = { radio.press(RadioButton.NEXT) }) { Text("Seek next", color = theme.accent) }
        }
        Text(gala.message, color = theme.subText, fontSize = 12.sp)
        Text("If no frequency is received, use Save radio support ZIP below. " +
                "UI-sync events alone are not treated as tuner feedback. Previous/Next controls remain unchanged.",
            color = theme.subText, fontSize = 12.sp)
    }
}
