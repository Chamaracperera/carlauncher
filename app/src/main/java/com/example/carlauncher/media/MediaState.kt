package com.example.carlauncher.media

import com.example.carlauncher.MediaListenerService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.graphics.Bitmap
import android.hardware.usb.UsbManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** Shared by every dashboard. All public methods and player callbacks run on the main thread.
 * Local playback is independent of notification access. No storage event starts playback.
 */
@Stable
class MediaState(private val ctx: Context) {
    private val app = ctx.applicationContext
    private val prefs = app.getSharedPreferences("launcher", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val library = LocalMusicLibrary(app)
    private val metadata = LocalTrackMetadata(app)
    private val playerOpenLock = Mutex()
    private var scope: CoroutineScope? = null
    private var scanJob: Job? = null
    private var retryJob: Job? = null
    private var probeJob: Job? = null
    private var detailJob: Job? = null
    private var openJob: Job? = null
    private var generation = 0L
    private var mountSignature: String? = null
    private var lastProbeAt = 0L
    private val mountHints = linkedSetOf<String>()
    private val blocked = linkedSetOf<String>()
    private var playlist = emptyList<LocalTrack>()
    private var removableSources = emptySet<String>()
    private var chosen: LocalTrack? = null
    private var folder: Uri? = prefs.getString("music_tree_v1", null)?.let(Uri::parse)
    private var forceFolder = false
    private var externalRequested = false
    private var player: MediaPlayer? = null
    private var prepared = false
    private var wantPlay = false
    private var knownNoAudio = false
    private var focusHeld = false
    private var focusRequest: AudioFocusRequest? = null
    private val audio = app.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()

    var title by mutableStateOf("Looking for music…"); private set
    var artist by mutableStateOf(""); private set
    var album by mutableStateOf(""); private set
    var playing by mutableStateOf(false); private set
    var position by mutableLongStateOf(0L); private set
    var duration by mutableLongStateOf(0L); private set
    var art by mutableStateOf<Bitmap?>(null); private set
    var access by mutableStateOf(false); private set
    var sourceLabel by mutableStateOf("MUSIC"); private set
    var status by mutableStateOf("Waiting for storage scan"); private set
    var trackCount by mutableIntStateOf(0); private set
    var trackNumber by mutableIntStateOf(0); private set
    var scanning by mutableStateOf(false); private set
    var localMode by mutableStateOf(false); private set
    var hasTrack by mutableStateOf(false); private set
    var preparing by mutableStateOf(false); private set
    var missingPermissions by mutableStateOf(MusicPermissions.missing(app).toList()); private set
    var folderSelected by mutableStateOf(folder != null); private set
    var setupOpen by mutableStateOf(false); private set
    fun showSetup() { setupOpen = true }
    fun hideSetup() { setupOpen = false }

    private var storageRegistered = false
    private var usbRegistered = false
    private var noisyRegistered = false
    private var observerRegistered = false
    private var started = false
    private val storageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!started) return
            val raw = intent.data?.path
            val root = raw?.let { canonicalPath(it) }
            when (intent.action) {
                Intent.ACTION_MEDIA_EJECT, Intent.ACTION_MEDIA_UNMOUNTED, Intent.ACTION_MEDIA_REMOVED, Intent.ACTION_MEDIA_BAD_REMOVAL -> {
                    if (root != null) {
                        blocked.add(root); blocked.add(raw)
                        mountHints.removeAll { MusicLibraryRules.under(it, root) || MusicLibraryRules.under(root, it) }
                        val current = chosen
                        if (current != null && belongsTo(current, root)) {
                            // Eject before I/O completes; no attempt to resume the old track.
                            clearLocal()
                        }
                        // Drop cached entries immediately, and suppress stale MediaStore rows.
                        playlist = playlist.filterNot { belongsTo(it, root) }
                        trackCount = playlist.size
                        removableSources = playlist.filter { it.removable }.map { it.sourceId }.toSet()
                    } else if (chosen?.removable == true) clearLocal()
                    scheduleMountScan()
                }
                Intent.ACTION_MEDIA_MOUNTED -> {
                    if (root != null) {
                        blocked.removeAll { MusicLibraryRules.under(it, root) || MusicLibraryRules.under(root, it) }
                        blocked.remove(raw)
                        mountHints.add(root)
                    }
                    scheduleMountScan()
                }
                Intent.ACTION_MEDIA_CHECKING -> scheduleMountScan()
                Intent.ACTION_MEDIA_SCANNER_FINISHED -> requestScan(350L)
            }
        }
    }
    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { if (started) scheduleMountScan() }
    }
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pauseLocal() }
    }
    private val mediaObserver = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) { if (started) requestScan(700L) }
    }
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ||
            change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            main.post { if (started && localMode && (focusHeld || wantPlay)) pauseLocal() }
        }
        // No automatic resume: the user decides when local playback starts again.
    }

    private fun canonicalPath(path: String): String = runCatching { File(path).canonicalPath }.getOrDefault(path)
    private fun belongsTo(track: LocalTrack, root: String): Boolean {
        if (track.path?.let { MusicLibraryRules.under(it, root) } == true || MusicLibraryRules.under(track.sourceId, root)) return true
        val leaf = root.substringAfterLast('/')
        if (leaf.isBlank()) return false
        if (track.sourceId.equals("volume:$leaf", true)) return true
        val treeId = runCatching { DocumentsContract.getTreeDocumentId(track.uri) }.getOrNull()
        return track.removable && treeId?.substringBefore(':')?.equals(leaf, true) == true
    }

    fun start() {
        if (started) return
        started = true
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        missingPermissions = MusicPermissions.missing(app).toList()
        val storageFilter = IntentFilter().apply {
            listOf(Intent.ACTION_MEDIA_MOUNTED, Intent.ACTION_MEDIA_CHECKING, Intent.ACTION_MEDIA_EJECT,
                Intent.ACTION_MEDIA_UNMOUNTED, Intent.ACTION_MEDIA_REMOVED, Intent.ACTION_MEDIA_BAD_REMOVAL,
                Intent.ACTION_MEDIA_SCANNER_FINISHED).forEach(::addAction)
            addDataScheme("file")
        }
        try { ContextCompat.registerReceiver(app, storageReceiver, storageFilter, ContextCompat.RECEIVER_EXPORTED); storageRegistered = true }
        catch (_: Exception) { /* MediaStore + mount topology probe remain available. */ }
        try {
            ContextCompat.registerReceiver(app, usbReceiver, IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED); addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }, ContextCompat.RECEIVER_EXPORTED); usbRegistered = true
        } catch (_: Exception) { }
        try { ContextCompat.registerReceiver(app, noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_EXPORTED); noisyRegistered = true }
        catch (_: Exception) { }
        try {
            app.contentResolver.registerContentObserver(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true, mediaObserver)
            observerRegistered = true
            app.contentResolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, mediaObserver)
        } catch (_: Exception) { }
        refreshSessions()
        requestScan()
    }

    fun stop() {
        if (!started) return
        started = false
        clearLocal()
        scope?.cancel(); scope = null
        scanJob = null; retryJob = null; probeJob = null; scanning = false
        if (storageRegistered) runCatching { app.unregisterReceiver(storageReceiver) }
        if (usbRegistered) runCatching { app.unregisterReceiver(usbReceiver) }
        if (noisyRegistered) runCatching { app.unregisterReceiver(noisyReceiver) }
        if (observerRegistered) runCatching { app.contentResolver.unregisterContentObserver(mediaObserver) }
        storageRegistered = false; usbRegistered = false; noisyRegistered = false; observerRegistered = false
        detachSessions()
        main.removeCallbacksAndMessages(null)
        playlist = emptyList(); removableSources = emptySet(); trackCount = 0
        mountHints.clear(); blocked.clear(); mountSignature = null; lastProbeAt = 0L
        title = "Nothing playing"; artist = ""; status = "Music player stopped"
    }

    /** Called after the Android permission dialog, or the manual rescan button. */
    fun permissionsChanged() {
        missingPermissions = MusicPermissions.missing(app).toList()
        requestScan()
    }
    fun rescan() { if (!started) start(); requestScan() }
    fun selectFolder(uri: Uri) {
        val old = folder
        val persisted = runCatching { app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }.isSuccess
        folder = uri; folderSelected = true; forceFolder = true; externalRequested = false
        if (persisted) {
            prefs.edit().putString("music_tree_v1", uri.toString()).apply()
            if (old != null && old != uri) runCatching { app.contentResolver.releasePersistableUriPermission(old, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        } else status = "Folder access is temporary on this player"
        requestScan()
    }
    fun forgetFolder() {
        folder?.let { runCatching { app.contentResolver.releasePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
        folder = null; folderSelected = false; forceFolder = false
        prefs.edit().remove("music_tree_v1").apply()
        requestScan()
    }
    private fun scheduleMountScan() {
        requestScan(250L)
        retryJob?.cancel()
        retryJob = scope?.launch {
            delay(2200L); requestScan(0L, cancelRunning = false)
            delay(5000L); requestScan(0L, cancelRunning = false)
        }
    }
    private fun requestScan(delayMs: Long = 0L, cancelRunning: Boolean = true) {
        val owner = scope ?: return
        if (!cancelRunning && scanJob?.isActive == true) return
        scanJob?.cancel()
        scanJob = owner.launch {
            if (delayMs > 0L) delay(delayMs)
            scanning = true
            try {
                val found = library.scan(mountHints.toSet(), blocked.toSet(), folder)
                ensureActive()
                applyScan(found)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { status = "Music scan failed: ${e.javaClass.simpleName}" }
            finally { scanning = false }
        }
    }
    private fun applyScan(result: MusicScan) {
        val tracks = result.tracks
        val newSource = MusicLibraryRules.newSource(removableSources, tracks.filter { it.removable }.map { it.sourceId }.distinct())
        removableSources = tracks.filter { it.removable }.map { it.sourceId }.toSet()
        playlist = tracks; trackCount = tracks.size
        val old = chosen
        val matching = old?.let { t -> tracks.firstOrNull { it.key == t.key } }
        val explicitFolder = if (forceFolder) tracks.firstOrNull { it.rank == 0 } else null
        forceFolder = false
        val inserted = newSource?.let { s -> tracks.firstOrNull { it.sourceId == s } }
        val preferred = explicitFolder ?: inserted
        if (preferred != null && (preferred.key != old?.key || !localMode)) {
            externalRequested = false
            selectTrack(preferred, false)
        } else if (localMode && matching != null) {
            chosen = matching; trackNumber = tracks.indexOf(matching) + 1
            // A library refresh is not a playback transition; keep its existing player and position.
        } else if (tracks.isNotEmpty() && !externalRequested) {
            selectTrack(tracks.first(), false)
        } else if (localMode || tracks.isEmpty()) {
            clearLocal(); publishExternal()
        } else publishExternal()
        if (result.folderError) status = "Selected folder unavailable — reconnect USB or choose folder again"
        else if (result.limited) status = "Library capped at 6,000 tracks / 50,000 entries; choose a smaller folder"
        else if (tracks.isEmpty() && !hasTrack) status = if (missingPermissions.isNotEmpty()) "Allow music storage access or select a folder" else "No music found — connect USB or select a folder"
        else if (localMode && !playing && !preparing && status.startsWith("Looking")) status = "Ready — press Play"
    }

    fun useLocalMusic() {
        externalRequested = false
        if (playlist.isNotEmpty()) {
            if (!localMode) selectTrack(playlist.first(), false)
        } else { clearLocal(); publishExternal(); requestScan() }
    }
    fun useOtherMusicApp() { externalRequested = true; clearLocal(); refreshSessions(); publishExternal() }

    private fun selectTrack(track: LocalTrack, autoplay: Boolean) {
        releasePlayer()
        detailJob?.cancel()
        generation++
        val id = generation
        chosen = track; localMode = true; hasTrack = true
        trackNumber = playlist.indexOfFirst { it.key == track.key } + 1
        sourceLabel = track.sourceLabel
        title = track.titleHint.ifBlank { MusicLibraryRules.title(track.name) }
        artist = track.artistHint.ifBlank { "Unknown artist" }; album = ""; art = null
        position = 0L; duration = track.durationHint; knownNoAudio = false
        playing = false; preparing = false
        status = "Ready — press Play"
        detailJob = scope?.launch {
            val details = metadata.read(track)
            ensureActive()
            if (generation != id || chosen?.key != track.key || !localMode) return@launch
            title = details.title; artist = details.artist.ifBlank { "Unknown artist" }; album = details.album
            if (!prepared && details.duration > 0L) duration = details.duration
            art = details.art; knownNoAudio = details.noAudio
            if (knownNoAudio) { pauseLocal(); status = "This video has no audio — choose Next" }
        }
        if (autoplay) playLocal()
    }
    private fun clearLocal() {
        generation++; detailJob?.cancel(); detailJob = null
        releasePlayer()
        chosen = null; localMode = false; hasTrack = false; knownNoAudio = false
        title = "Nothing playing"; artist = ""; album = ""; sourceLabel = "MUSIC"
        art = null; position = 0L; duration = 0L; trackNumber = 0
    }

    @Suppress("DEPRECATION")
    private fun gainFocus(): Boolean {
        if (focusHeld) return true
        val manager = audio ?: return false
        val result = runCatching {
            if (Build.VERSION.SDK_INT >= 26) {
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(attributes)
                    .setOnAudioFocusChangeListener(focusListener, main).setWillPauseWhenDucked(true).build()
                focusRequest = request
                manager.requestAudioFocus(request)
            } else manager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        focusHeld = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (!focusHeld) { focusRequest = null; status = "Audio focus unavailable — stop other audio and press Play" }
        return focusHeld
    }
    @Suppress("DEPRECATION")
    private fun abandonFocus() {
        val request = focusRequest; focusRequest = null
        if (focusHeld) runCatching {
            if (Build.VERSION.SDK_INT >= 26 && request != null) audio?.abandonAudioFocusRequest(request)
            else audio?.abandonAudioFocus(focusListener)
        }
        focusHeld = false
    }
    private fun releasePlayer() {
        wantPlay = false; preparing = false; playing = false; prepared = false
        openJob?.cancel(); openJob = null
        val old = player; player = null
        runCatching { old?.release() }
        abandonFocus()
    }
    private fun failPlayer(message: String) {
        releasePlayer(); position = 0L
        status = message
    }

    private fun playLocal() {
        val track = chosen ?: return
        if (knownNoAudio) { status = "This file has no audio — choose Next"; return }
        if (!gainFocus()) return
        wantPlay = true
        val existing = player
        if (prepared && existing != null) { startPrepared(existing); return }
        if (preparing) return
        preparing = true; status = "Preparing music…"
        val id = generation
        // Opening a slow USB/content URI is I/O. Ownership transfers on the main thread;
        // a cancelled or superseded open always releases its temporary decoder.
        openJob = scope?.launch {
            var temporary: MediaPlayer? = null
            var adopted = false
            try {
                val candidate = MediaPlayer()
                temporary = candidate
                val p = withContext(Dispatchers.IO) {
                    playerOpenLock.withLock {
                        ensureActive()
                        candidate.setAudioAttributes(attributes)
                        candidate.setDataSource(app, track.uri)
                        candidate
                    }
                }
                ensureActive()
                if (generation != id || chosen?.key != track.key || !wantPlay || !localMode) return@launch
                player = p; adopted = true
                p.setOnPreparedListener { ready ->
                    if (player !== ready || generation != id) return@setOnPreparedListener
                    prepared = true; preparing = false
                    duration = runCatching { ready.duration.toLong().coerceAtLeast(0L) }.getOrDefault(duration)
                    if (MusicLibraryRules.isVideo(track.name, track.mime)) {
                        val info = runCatching { ready.trackInfo }.getOrNull()
                        if (!info.isNullOrEmpty() && info.none { it.trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO }) {
                            knownNoAudio = true; failPlayer("This video has no audio — choose Next"); return@setOnPreparedListener
                        }
                    }
                    if (wantPlay && focusHeld) startPrepared(ready) else status = "Ready — press Play"
                }
                p.setOnCompletionListener { finished ->
                    if (player === finished && generation == id) {
                        val i = playlist.indexOfFirst { it.key == track.key }
                        if (wantPlay && i >= 0 && i + 1 < playlist.size) selectTrack(playlist[i + 1], true)
                        else {
                            // At the end of the playlist, stop; pressing Play restarts the last file.
                            releasePlayer(); position = 0L; status = "Playlist finished — press Play"
                        }
                    }
                }
                p.setOnErrorListener { failed, what, extra ->
                    if (player === failed && generation == id) failPlayer("Cannot play this file ($what/$extra) — choose Next or rescan")
                    true
                }
                // No surface is attached: MP4 is used as an audio source only.
                p.prepareAsync()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == id && localMode && wantPlay) failPlayer("Cannot open music: ${e.javaClass.simpleName} — try Next or rescan") }
            finally { if (!adopted) runCatching { temporary?.release() } }
        }
    }
    private fun startPrepared(p: MediaPlayer) {
        if (!wantPlay || !focusHeld || player !== p) return
        try { p.start(); playing = true; preparing = false; status = "Playing" }
        catch (e: Exception) { failPlayer("Cannot start music: ${e.javaClass.simpleName}") }
    }
    /** Also safe to call before opening the factory radio. Never sends radio commands. */
    fun pauseLocal() {
        if (!localMode) return
        wantPlay = false
        if (preparing || !prepared) { releasePlayer() }
        else {
            try { player?.pause() } catch (_: Exception) { releasePlayer() }
            playing = false; preparing = false; abandonFocus()
        }
        status = "Paused — press Play"
    }
    fun toggle() {
        if (localMode) {
            if (playing || wantPlay || preparing) pauseLocal() else playLocal()
        } else {
            val c = controller
            if (c == null) { if (playlist.isNotEmpty()) useLocalMusic() else showSetup(); return }
            runCatching { if (playing) c.transportControls.pause() else c.transportControls.play() }
                .onFailure { status = "Music app control failed: ${it.javaClass.simpleName}" }
        }
    }
    fun next() = move(1)
    fun previous() = move(-1)
    private fun move(delta: Int) {
        if (localMode) {
            val i = playlist.indexOfFirst { it.key == chosen?.key }
            if (i < 0 || playlist.isEmpty()) { requestScan(); return }
            val autoplay = playing || wantPlay
            selectTrack(playlist[MusicLibraryRules.step(i, playlist.size, delta)], autoplay)
        } else {
            val c = controller ?: return
            runCatching { if (delta > 0) c.transportControls.skipToNext() else c.transportControls.skipToPrevious() }
                .onFailure { status = "Music app control failed: ${it.javaClass.simpleName}" }
        }
    }

    // Keep the pre-existing external music integration, but never attach to the factory FM radio.
    private val msm = app.getSystemService(MediaSessionManager::class.java)
    private val cn = ComponentName(app, MediaListenerService::class.java)
    private var observingSessions = false
    private var controller: MediaController? = null
    private var lastSessionCheck = 0L
    private var externalArtSource: Bitmap? = null
    private var externalArt: Bitmap? = null
    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) { if (started && !localMode) publishExternal() }
        override fun onPlaybackStateChanged(state: PlaybackState?) { if (started && !localMode) publishExternal() }
        override fun onSessionDestroyed() { if (started) refreshSessions() }
    }
    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { list -> if (started) attach(list) }
    fun hasAccess(): Boolean = NotificationManagerCompat.getEnabledListenerPackages(app).contains(app.packageName)
    private fun isRadioPackage(pkg: String): Boolean = pkg == prefs.getString("radio_pkg", null) ||
            pkg in setOf("com.acloud.stub.localradio", "com.acloud.stub.extradio", "com.android.fmradio", "com.mediatek.fmradio", "com.caf.fmradio", "com.syu.radio", "com.microntek.radio", "com.nwd.radio")
    private fun attach(list: List<MediaController>?) {
        val eligible = list.orEmpty().filter { it.packageName != app.packageName && !isRadioPackage(it.packageName) }
        val picked = eligible.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: eligible.firstOrNull()
        if (picked?.sessionToken != controller?.sessionToken) {
            runCatching { controller?.unregisterCallback(callback) }
            controller = picked; externalArt = null; externalArtSource = null
            runCatching { picked?.registerCallback(callback, main) }
        }
        if (!localMode) publishExternal()
    }
    private fun refreshSessions() {
        access = hasAccess()
        if (!access || msm == null) { detachSessions(); if (!localMode) publishExternal(); return }
        try {
            if (!observingSessions) { msm.addOnActiveSessionsChangedListener(sessionsListener, cn, main); observingSessions = true }
            attach(msm.getActiveSessions(cn))
        } catch (_: Exception) { detachSessions(); if (!localMode) publishExternal() }
    }
    private fun detachSessions() {
        if (observingSessions) runCatching { msm?.removeOnActiveSessionsChangedListener(sessionsListener) }
        observingSessions = false; runCatching { controller?.unregisterCallback(callback) }
        controller = null; externalArt = null; externalArtSource = null
    }
    private fun publishExternal() {
        if (localMode) return
        val c = controller
        if (c == null) {
            hasTrack = false; playing = false; preparing = false; position = 0L; duration = 0L; art = null; album = ""
            title = if (scanning) "Looking for music…" else if (missingPermissions.isNotEmpty()) "Allow music access" else "No music selected"
            artist = if (missingPermissions.isNotEmpty()) "Tap to enable storage or choose USB folder" else "Connect USB or tap to choose a source"
            sourceLabel = "MUSIC"; return
        }
        try {
            val m = c.metadata
            hasTrack = true; sourceLabel = "Music app"
            title = MusicLibraryRules.clean(m?.getString(MediaMetadata.METADATA_KEY_TITLE)).ifBlank { "Unknown track" }
            artist = MusicLibraryRules.clean(m?.getString(MediaMetadata.METADATA_KEY_ARTIST))
            album = MusicLibraryRules.clean(m?.getString(MediaMetadata.METADATA_KEY_ALBUM))
            duration = (m?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L).coerceAtLeast(0L)
            val image = m?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: m?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            if (image !== externalArtSource) { externalArtSource = image; externalArt = image?.let { compactMusicArt(it) } }
            art = externalArt
            updateExternalPosition(c.playbackState)
            status = if (playing) "Playing in music app" else "Music app connected"
        } catch (_: Exception) { status = "Music app metadata unavailable" }
    }
    private fun updateExternalPosition(s: PlaybackState?) {
        playing = s?.state == PlaybackState.STATE_PLAYING
        preparing = s?.state == PlaybackState.STATE_BUFFERING
        val base = (s?.position ?: 0L).coerceAtLeast(0L)
        val extra = if (playing && s != null && s.lastPositionUpdateTime > 0L)
            ((SystemClock.elapsedRealtime() - s.lastPositionUpdateTime).coerceAtLeast(0L) * s.playbackSpeed).toLong() else 0L
        position = (base + extra).coerceAtLeast(0L).let { if (duration > 0) it.coerceAtMost(duration) else it }
    }

    /** Existing LauncherApp already calls this once a second; no per-frame work. */
    fun tick() {
        if (!started) start()
        val now = SystemClock.elapsedRealtime()
        val missing = MusicPermissions.missing(app).toList()
        if (missing != missingPermissions) { missingPermissions = missing; requestScan() }
        if (now - lastSessionCheck >= 5000L) { lastSessionCheck = now; refreshSessions() }
        if (localMode && prepared && player != null) {
            try { position = player!!.currentPosition.toLong().coerceAtLeast(0L); playing = player!!.isPlaying }
            catch (_: Exception) { failPlayer("Music file disconnected — rescan or choose Next"); requestScan() }
        } else if (!localMode) runCatching { updateExternalPosition(controller?.playbackState) }
        if (Build.VERSION.SDK_INT <= 28 && now - lastProbeAt >= 10000L && probeJob?.isActive != true) {
            lastProbeAt = now
            probeJob = scope?.launch {
                val signature = library.mountSignature(mountHints.toSet(), blocked.toSet())
                if (mountSignature != null && mountSignature != signature) requestScan(200L)
                mountSignature = signature
            }
        }
    }
}
