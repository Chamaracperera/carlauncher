package com.example.carlauncher

import com.example.carlauncher.radio.RadioNotice
import com.example.carlauncher.radio.RadioNoticeAction
import com.example.carlauncher.radio.RadioNotifications
import android.app.Notification
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.lang.ref.WeakReference
import java.security.MessageDigest

/** Preserves music-session access; observes only the chosen radio, without keeping artwork. */
class MediaListenerService : NotificationListenerService() {
    private val main = Handler(Looper.getMainLooper())
    private var connected = false
    private lateinit var prefs: SharedPreferences
    private val snapshots = linkedMapOf<String, RadioNotice>()
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "radio_pkg") refreshRadioNotifications()
    }

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences("launcher", Context.MODE_PRIVATE)
        prefs.registerOnSharedPreferenceChangeListener(preferenceListener)
        RadioNotifications.listener = WeakReference(this)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = true
        RadioNotifications.connected.value = true
        refreshRadioNotifications()
    }

    override fun onListenerDisconnected() {
        connected = false
        snapshots.clear()
        publish()
        RadioNotifications.connected.value = false
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (!connected || sbn == null || sbn.packageName != prefs.getString("radio_pkg", null)) return
        // Incremental updates: do not fetch every app's notifications on each radio event.
        val snapshot = snapshot(sbn)
        if (snapshot == null) snapshots.remove(sbn.key) else snapshots[sbn.key] = snapshot
        while (snapshots.size > 16) snapshots.remove(snapshots.keys.first())
        publish()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn != null && snapshots.remove(sbn.key) != null) publish()
    }

    private fun publish() { RadioNotifications.notices.value = snapshots.values.toList() }

    private fun snapshot(sbn: StatusBarNotification): RadioNotice? = runCatching {
        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return@runCatching null
        val noticeId = "${sbn.id}:${sbn.tag.orEmpty()}"
        val title = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().take(160)
        val text = (n.extras.getCharSequence(Notification.EXTRA_TEXT)
            ?: n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT))?.toString().orEmpty().take(240)
        val actions = n.actions.orEmpty().mapIndexedNotNull { index, action ->
            val pi = action.actionIntent ?: return@mapIndexedNotNull null
            // A vendor's cross-package pending intent needs a verified adapter, not blind trust.
            if (pi.creatorPackage != sbn.packageName || !action.remoteInputs.isNullOrEmpty())
                return@mapIndexedNotNull null
            val label = action.title?.toString().orEmpty().trim().take(100)
            if (label.isEmpty()) return@mapIndexedNotNull null
            val identity = "${sbn.packageName}|$noticeId|$index|$label"
            val hash = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            RadioNoticeAction("notification:$hash", label, pi)
        }
        RadioNotice(noticeId, sbn.packageName, title, text, actions)
    }.getOrNull()

    internal fun refreshRadioNotifications() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { refreshRadioNotifications() }
            return
        }
        snapshots.clear()
        val selected = prefs.getString("radio_pkg", null)
        if (connected && !selected.isNullOrBlank()) {
            try {
                activeNotifications.orEmpty().filter { it.packageName == selected }.take(16).forEach { sbn ->
                    snapshot(sbn)?.let { snapshots[sbn.key] = it }
                }
            } catch (_: Exception) { /* Disconnection/revoked access: publish no stale controls. */ }
        }
        publish()
    }

    override fun onDestroy() {
        connected = false
        if (::prefs.isInitialized) prefs.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        if (RadioNotifications.listener?.get() === this) {
            RadioNotifications.listener = null
            RadioNotifications.connected.value = false
            snapshots.clear()
            publish()
        }
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
