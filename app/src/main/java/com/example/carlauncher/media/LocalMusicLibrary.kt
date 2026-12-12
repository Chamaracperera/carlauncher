package com.example.carlauncher.media

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.BaseColumns
import android.provider.DocumentsContract
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

internal data class LocalTrack(
    val key: String,
    val uri: Uri,
    val name: String,
    val sourceId: String,
    val sourceLabel: String,
    val removable: Boolean,
    val path: String? = null,
    val mime: String? = null,
    val titleHint: String = "",
    val artistHint: String = "",
    val durationHint: Long = 0L,
    val rank: Int = if (removable) 1 else 2
)

internal data class MusicScan(val tracks: List<LocalTrack>, val limited: Boolean, val folderError: Boolean)

internal object MusicPermissions {
    fun required(): Array<String> = if (Build.VERSION.SDK_INT >= 33)
        arrayOf(Manifest.permission.READ_MEDIA_AUDIO, Manifest.permission.READ_MEDIA_VIDEO)
    else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    private fun granted(ctx: Context, permission: String) = ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    fun missing(ctx: Context) = required().filterNot { granted(ctx, it) }.toTypedArray()
    fun audio(ctx: Context) = granted(ctx, if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE)
    fun video(ctx: Context) = granted(ctx, if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE)
}

/** Uses MediaStore on all versions, plus readable filesystem roots on legacy head units.
 * SAF is a user-granted fallback. Never scans private application directories or writes files.
 */
internal class LocalMusicLibrary(private val app: Context) {
    private data class Root(val file: File, val removable: Boolean)
    private val limit = 6000
    private val visitLimit = 50000
    private fun canonical(file: File): File = runCatching { file.canonicalFile }.getOrDefault(file.absoluteFile)
    private fun path(file: File) = canonical(file).path
    private fun excluded(path: String, blocked: Set<String>) = blocked.any { MusicLibraryRules.under(path, it) }
    private fun relativePrivate(path: String) = path.split('/').any { it.equals("Android", true) || it.startsWith('.') }
    private fun isPrimary(path: String, primary: String) = MusicLibraryRules.under(path, primary) ||
        MusicLibraryRules.under(path, "/storage/emulated") || MusicLibraryRules.under(path, "/data/media")

    private fun roots(hints: Set<String>, blocked: Set<String>): List<Root> {
        val primary = canonical(Environment.getExternalStorageDirectory())
        val roots = linkedMapOf<String, Root>()
        fun add(file: File, forceRemovable: Boolean? = null) {
            val f = canonical(file)
            if (f.path == "/" || f.path == "/mnt" || f.path == "/storage" || excluded(f.path, blocked)) return
            if (!f.isDirectory || !f.canRead() || relativePrivate(f.path)) return
            val removable = forceRemovable ?: if (isPrimary(f.path, primary.path)) false else
                runCatching { Environment.isExternalStorageRemovable(f) }.getOrDefault(true)
            roots.putIfAbsent(f.path, Root(f, removable))
        }
        add(primary, false)
        runCatching {
            app.getExternalFilesDirs(null).filterNotNull().forEach { dir ->
                var current: File? = dir
                while (current != null && current.name != "Android") current = current.parentFile
                current?.parentFile?.let { add(it) }
            }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            runCatching { app.getSystemService(StorageManager::class.java)?.storageVolumes?.forEach { volume ->
                if (volume.state == Environment.MEDIA_MOUNTED || volume.state == Environment.MEDIA_MOUNTED_READ_ONLY)
                    volume.directory?.let { add(it, volume.isRemovable) }
            } }
        }
        // Android 8.1 aftermarket firmware sometimes mounts U-disks outside MediaStore.
        if (Build.VERSION.SDK_INT <= 28) {
            hints.forEach { add(File(it)) }
            File("/storage").listFiles()?.filter { it.name !in setOf("emulated", "self", "enc_emulated") }?.forEach { add(it) }
            File("/mnt/media_rw").listFiles()?.forEach { add(it, true) }
            File("/mnt").listFiles()?.filter { f ->
                val n = f.name.lowercase(Locale.ROOT)
                n.startsWith("usb") || n.startsWith("udisk") || n == "extsd" || n == "external_sd"
            }?.forEach { add(it, true) }
            listOf("/storage/usb", "/storage/udisk", "/mnt/extsd", "/mnt/external_sd").forEach { add(File(it), true) }
        }
        // Prefer the most specific mounted path for classification; avoid scanning nested aliases twice.
        return roots.values.sortedWith(compareBy<Root> { if (it.removable) 0 else 1 }.thenBy { it.file.path.length }.thenBy { it.file.path })
    }

    // Cheap mount topology check for older players whose firmware misses MEDIA_MOUNTED.
    // It does not walk the music folders or read metadata.
    suspend fun mountSignature(hints: Set<String>, blocked: Set<String>): String = withContext(Dispatchers.IO) {
        roots(hints, blocked).joinToString("|") { r ->
            val f = r.file
            val state = runCatching { Environment.getExternalStorageState(f) }.getOrDefault("?")
            "${f.path}:$state:${f.lastModified()}:${f.totalSpace}"
        }
    }

    suspend fun scan(hints: Set<String>, blocked: Set<String>, tree: Uri?): MusicScan = withContext(Dispatchers.IO) {
        val tracks = linkedMapOf<String, LocalTrack>()
        var limited = false
        var folderError = false
        var visits = 0
        val roots = roots(hints, blocked)
        val primary = path(Environment.getExternalStorageDirectory())
        fun rootFor(p: String): Root? = roots.filter { MusicLibraryRules.under(p, it.file.path) }.maxByOrNull { it.file.path.length }
        fun put(t: LocalTrack) {
            if (t.key in tracks) return
            if (tracks.size >= limit) { limited = true; return }
            tracks[t.key] = t
        }
        // The persisted folder is explicit user selection; scan it first, and deduplicate
        // standard Android documents by path when the underlying mount is known.
        if (tree != null) {
            try {
                val rootId = DocumentsContract.getTreeDocumentId(tree)
                val volume = rootId.substringBefore(':', "")
                val relative = rootId.substringAfter(':', "")
                val baseRoot = if (volume.equals("primary", true)) File(primary) else roots.firstOrNull {
                    it.file.name.equals(volume, true)
                }?.file
                val removable = baseRoot?.let { !isPrimary(it.path, primary) } ?: !volume.equals("primary", true)
                val rootPath = baseRoot?.let { path(File(it, relative)) }
                val projection = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE)
                val queue = ArrayDeque<Pair<String, Int>>()
                val seen = hashSetOf<String>()
                if (rootPath == null || !excluded(rootPath, blocked)) queue.add(rootId to 0)
                else folderError = true
                while (queue.isNotEmpty() && tracks.size < limit && visits < visitLimit) {
                    currentCoroutineContext().ensureActive()
                    val (id, depth) = queue.removeFirst()
                    if (!seen.add(id) || depth > 20) continue
                    val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
                    val cursor = app.contentResolver.query(children, projection, null, null, null)
                    if (cursor == null) { folderError = true; continue }
                    cursor.use { c ->
                        while (c.moveToNext() && tracks.size < limit && visits < visitLimit) {
                            currentCoroutineContext().ensureActive(); visits++
                            val child = c.getString(0) ?: continue
                            val name = c.getString(1) ?: continue
                            val mime = c.getString(2)
                            if (name.startsWith('.') || name.equals("Android", true)) continue
                            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) { queue.add(child to depth + 1); continue }
                            if (!MusicLibraryRules.supported(name, mime)) continue
                            val doc = DocumentsContract.buildDocumentUriUsingTree(tree, child)
                            val p = if (baseRoot != null && child.startsWith("$volume:")) path(File(baseRoot, child.substringAfter(':'))) else null
                            if (p != null && (excluded(p, blocked) || !MusicLibraryRules.under(p, baseRoot!!.path))) continue
                            val r = p?.let(::rootFor)
                            put(LocalTrack(p ?: doc.toString(), doc, name, r?.file?.path ?: "folder:$rootId", "Selected folder", removable, p, mime, rank = 0))
                        }
                    }
                }
                if (queue.isNotEmpty() || tracks.size >= limit || visits >= visitLimit) limited = true
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { folderError = true }
        }
        // Legacy direct scanning finds music before the vendor's MediaStore has indexed it.
        if (Build.VERSION.SDK_INT <= 28 && (MusicPermissions.audio(app) || MusicPermissions.video(app))) {
            val seenDirs = hashSetOf<String>()
            for (root in roots) {
                currentCoroutineContext().ensureActive()
                val pending = ArrayDeque<Pair<File, Int>>()
                pending.add(root.file to 0)
                while (pending.isNotEmpty() && tracks.size < limit && visits < visitLimit) {
                    currentCoroutineContext().ensureActive()
                    val (dir, depth) = pending.removeFirst()
                    val p = path(dir)
                    if (depth > 20 || !seenDirs.add(p) || !MusicLibraryRules.under(p, root.file.path) || excluded(p, blocked)) continue
                    val files = runCatching { dir.listFiles() }.getOrNull() ?: continue
                    for (f in files.sortedBy { it.name.lowercase(Locale.ROOT) }) {
                        currentCoroutineContext().ensureActive()
                        if (++visits > visitLimit || tracks.size >= limit) { limited = true; break }
                        if (f.name.startsWith('.') || f.name.equals("Android", true) || f.name.equals("lost+found", true)) continue
                        val real = canonical(f)
                        if (!MusicLibraryRules.under(real.path, root.file.path) || excluded(real.path, blocked) || relativePrivate(real.path)) continue
                        if (f.isDirectory) { pending.add(real to depth + 1); continue }
                        if (!f.isFile || !f.canRead() || !MusicLibraryRules.supported(f.name)) continue
                        val actual = rootFor(real.path) ?: root
                        put(LocalTrack(real.path, Uri.fromFile(real), f.name, actual.file.path, if (actual.removable) "USB / SD" else "Internal storage", actual.removable, real.path))
                    }
                }
                if (pending.isNotEmpty()) limited = true
            }
        }
        // MediaStore covers indexed files and modern scoped-storage devices.
        val volumes = if (Build.VERSION.SDK_INT >= 29) runCatching { MediaStore.getExternalVolumeNames(app).sorted() }.getOrDefault(emptyList())
            else listOf("external")
        for (volume in volumes) for (video in listOf(false, true)) {
            currentCoroutineContext().ensureActive()
            if (tracks.size >= limit) { limited = true; break }
            if (video && !MusicPermissions.video(app) || !video && !MusicPermissions.audio(app)) continue
            val uri = if (video) MediaStore.Video.Media.getContentUri(volume) else MediaStore.Audio.Media.getContentUri(volume)
            val cols = mutableListOf(BaseColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.TITLE, MediaStore.MediaColumns.DATA,
                if (video) MediaStore.Video.VideoColumns.DURATION else MediaStore.Audio.AudioColumns.DURATION)
            if (!video) cols.add(MediaStore.Audio.AudioColumns.ARTIST)
            try {
                app.contentResolver.query(uri, cols.toTypedArray(), null, null, MediaStore.MediaColumns.DISPLAY_NAME + " ASC")?.use { c ->
                    while (c.moveToNext()) {
                        currentCoroutineContext().ensureActive()
                        if (tracks.size >= limit) { limited = true; break }
                        val id = c.getLong(0)
                        val raw = c.getString(4)
                        val p = raw?.takeIf { it.startsWith('/') }?.let { if (Build.VERSION.SDK_INT <= 28) path(File(it)) else it }
                        val name = c.getString(1) ?: p?.substringAfterLast('/') ?: "Track $id"
                        val mime = c.getString(2)
                        if (!MusicLibraryRules.supported(name, mime) || p != null && (excluded(p, blocked) || relativePrivate(p))) continue
                        val r = p?.let(::rootFor)
                        val removable = r?.removable ?: if (volume != "external" && volume != "external_primary") true else p?.let { !isPrimary(it, primary) } ?: false
                        // On the legacy device, stale entries from an ejected disk should not resurrect.
                        if (Build.VERSION.SDK_INT <= 28 && p != null && removable && !File(p).exists()) continue
                        val item = ContentUris.withAppendedId(uri, id)
                        put(LocalTrack(p ?: item.toString(), item, name, r?.file?.path ?: if (volume != "external") "volume:$volume" else if (removable) "legacy-removable" else primary,
                            if (removable) "USB / SD" else "Internal storage", removable, p, mime,
                            MusicLibraryRules.clean(c.getString(3)), if (video) "" else MusicLibraryRules.clean(c.getString(6)), c.getLong(5).coerceAtLeast(0L)))
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { /* Some vendor providers do not support the requested columns. */ }
        }
        MusicScan(tracks.values.sortedWith(compareBy<LocalTrack> { it.rank }.thenBy { it.name.lowercase(Locale.ROOT) }.thenBy { it.key }), limited, folderError)
    }
}
