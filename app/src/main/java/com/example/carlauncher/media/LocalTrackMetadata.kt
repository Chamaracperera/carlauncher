package com.example.carlauncher.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class LocalDetails(val title: String, val artist: String, val album: String, val duration: Long, val art: Bitmap?, val noAudio: Boolean = false)

/** Only the selected file gets decoded. No thumbnails or tags are loaded for the entire library. */
internal class LocalTrackMetadata(private val app: Context) {
    private val lock = Mutex()
    suspend fun read(track: LocalTrack): LocalDetails = withContext(Dispatchers.IO) {
        lock.withLock {
            val fallback = LocalDetails(track.titleHint.ifBlank { MusicLibraryRules.title(track.name) }, track.artistHint, "", track.durationHint, null)
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(app, track.uri)
                fun tag(key: Int) = MusicLibraryRules.clean(retriever.extractMetadata(key))
                val title = tag(MediaMetadataRetriever.METADATA_KEY_TITLE).ifBlank { fallback.title }
                val artist = tag(MediaMetadataRetriever.METADATA_KEY_ARTIST).ifBlank {
                    tag(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST).ifBlank { fallback.artist }
                }
                val album = tag(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.coerceAtLeast(0L) ?: fallback.duration
                val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO).equals("yes", true)
                val hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)
                // Only an explicit negative is rejected here; some old extractors omit this tag.
                val noAudio = hasVideo && (hasAudio.equals("no", true) || hasAudio == "0")
                val bytes = runCatching { retriever.embeddedPicture }.getOrNull()
                val picture = if (bytes != null && bytes.isNotEmpty() && bytes.size <= 8 * 1024 * 1024) decodeArt(bytes) else null
                LocalDetails(title, artist, album, duration, picture, noAudio)
            } catch (_: Exception) { fallback }
            finally { runCatching { retriever.release() } }
        }
    }
    private fun decodeArt(bytes: ByteArray): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) null else {
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 512 && sample < 65536) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.let { original ->
                val small = compactMusicArt(original)
                if (small !== original) original.recycle()
                small
            }
        }
    } catch (_: Exception) { null }
}

internal fun compactMusicArt(bitmap: Bitmap): Bitmap {
    val largest = maxOf(bitmap.width, bitmap.height)
    if (largest <= 256) return bitmap
    val factor = 256f / largest
    return Bitmap.createScaledBitmap(bitmap, (bitmap.width * factor).toInt().coerceAtLeast(1),
        (bitmap.height * factor).toInt().coerceAtLeast(1), true)
}
