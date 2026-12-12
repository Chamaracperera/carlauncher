package com.example.carlauncher.radio

import com.example.carlauncher.MediaListenerService
import android.app.PendingIntent
import kotlinx.coroutines.flow.MutableStateFlow
import java.lang.ref.WeakReference

/** Small snapshots: no artwork and no unrelated applications' notifications. */
data class RadioNoticeAction(val id: String, val label: String, val intent: PendingIntent)
data class RadioNotice(
    val id: String,
    val packageName: String,
    val title: String,
    val text: String,
    val actions: List<RadioNoticeAction>
)

internal object RadioNotifications {
    val connected = MutableStateFlow(false)
    val notices = MutableStateFlow<List<RadioNotice>>(emptyList())
    var listener: WeakReference<MediaListenerService>? = null
    fun refresh() { listener?.get()?.refreshRadioNotifications() }
}
