package com.example.carlauncher.media

import java.util.Locale

/** Pure playlist decisions. No scan result ever implies permission to autoplay. */
internal object MusicLibraryRules {
    private val extensions = setOf("mp3", "mp4", "m4a", "m4b", "m4v", "aac", "wav", "flac", "ogg", "oga", "opus", "amr", "3gp", "3gpp", "webm", "mkv", "wma", "aiff", "aif", "ape", "alac", "mid", "midi", "ts")
    fun supported(name: String, mime: String? = null): Boolean {
        val type = mime.orEmpty().lowercase(Locale.ROOT)
        return type.startsWith("audio/") || name.substringAfterLast('.', "").lowercase(Locale.ROOT) in extensions
    }
    fun isVideo(name: String, mime: String? = null) = mime.orEmpty().startsWith("video/", true) ||
        name.substringAfterLast('.', "").lowercase(Locale.ROOT) in setOf("mp4", "m4v", "mkv", "webm", "3gp", "3gpp", "ts")
    fun under(path: String, root: String): Boolean = path == root || path.startsWith(root.trimEnd('/') + "/")
    fun step(index: Int, count: Int, delta: Int): Int = if (count <= 0) -1 else Math.floorMod(index + delta, count)
    fun clean(value: String?): String = value.orEmpty().trim().take(180).takeUnless {
        it.equals("<unknown>", true) || it.equals("unknown", true)
    }.orEmpty()
    fun title(name: String): String = clean(name.substringBeforeLast('.', name)).ifBlank { "Untitled track" }
    /** Return a newly discovered removable source, not a newly added track on an old source. */
    fun newSource(old: Set<String>, current: List<String>): String? = current.firstOrNull { it !in old }
}
