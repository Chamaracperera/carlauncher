package com.example.carlauncher.media

import com.example.carlauncher.core.CardBox
import com.example.carlauncher.ui.theme.CarTheme
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun LocalMusicSetup(m: MediaState) {
    val ctx = LocalContext.current
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { m.permissionsChanged() }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> uri?.let(m::selectFolder) }
    if (m.setupOpen) AlertDialog(onDismissRequest = m::hideSetup, title = { Text("Music sources") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("${m.sourceLabel} • ${m.trackCount} files")
            Text(m.status)
            if (m.missingPermissions.isNotEmpty()) Button(onClick = { permission.launch(m.missingPermissions.toTypedArray()) }) { Text("Allow music storage access") }
            Button(onClick = { runCatching { folder.launch(null) } }) { Text("Choose USB / music folder") }
            if (m.folderSelected) TextButton(onClick = m::forgetFolder) { Text("Forget selected folder") }
            TextButton(onClick = m::rescan) { Text("Rescan music") }
            TextButton(onClick = m::useLocalMusic) { Text("Use local music") }
            TextButton(onClick = m::useOtherMusicApp) { Text("Use other music app") }
            if (!m.access) TextButton(onClick = { runCatching { ctx.startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")) } }) { Text("Enable external music app access") }
        }
    }, confirmButton = { TextButton(onClick = m::hideSetup) { Text("Done") } })
}

@Composable
fun LocalMusicCard(theme: CarTheme, m: MediaState, modifier: Modifier = Modifier) {
    CardBox(theme, modifier) {
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            val art = m.art
            if (art != null) Image(remember(art) { art.asImageBitmap() }, null, Modifier.size(42.dp))
            else Icon(Icons.Filled.MusicNote, null, tint = theme.accent, modifier = Modifier.size(30.dp))
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f).clickable { m.showSetup() }) {
                Text(m.title, color = theme.text, fontSize = 14.sp, maxLines = 1)
                Text(m.artist, color = theme.subText, fontSize = 11.sp, maxLines = 1)
                Text("${m.sourceLabel} • ${m.position / 1000}s / ${m.duration / 1000}s", color = theme.subText, fontSize = 10.sp, maxLines = 1)
            }
            IconButton(onClick = m::previous, modifier = Modifier.size(36.dp)) { Icon(Icons.Filled.SkipPrevious, "Previous", tint = theme.text) }
            IconButton(onClick = m::toggle, modifier = Modifier.size(40.dp)) { Icon(if (m.playing || m.preparing) Icons.Filled.Pause else Icons.Filled.PlayArrow, "Play or pause", tint = theme.text) }
            IconButton(onClick = m::next, modifier = Modifier.size(36.dp)) { Icon(Icons.Filled.SkipNext, "Next", tint = theme.text) }
        }
    }
}
