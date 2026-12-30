package eu.kanade.domain.track.manga.store

import android.content.Context
import androidx.core.content.edit
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

class DelayedMangaTrackingStore(context: Context) {

    /**
     * Preference file where queued tracking updates are stored.
     */
    private val preferences = context.getSharedPreferences("tracking_queue", Context.MODE_PRIVATE)

    fun addManga(trackId: Long, lastChapterRead: Double) {
        // Read the way getMangaItems reads: the file is shared with the anime queue, so this key can
        // hold a String - "12|3456" for instance - and getFloat on it throws ClassCastException.
        // TrackChapter swallowed that, so the chapter was silently never queued.
        val key = trackId.toString()
        val previousLastChapterRead = preferences.all[key]?.toString()?.toFloatOrNull() ?: 0f
        if (lastChapterRead > previousLastChapterRead) {
            logcat(LogPriority.DEBUG) { "Queuing track item: $trackId, last chapter read: $lastChapterRead" }
            preferences.edit {
                putFloat(key, lastChapterRead.toFloat())
            }
        }
    }

    fun removeMangaItem(trackId: Long) {
        preferences.edit {
            remove(trackId.toString())
        }
    }

    fun getMangaItems(): List<DelayedTrackingItem> {
        return preferences.all.mapNotNull {
            // Only a plain row id with a plain number is a manga chapter. The file is shared with
            // the anime queue, which writes "r:<animeId>:<trackerId>" keys and "<episode>|<remoteId>"
            // values for its rows and negative keys for the entries he linked: unguarded, the first
            // anime item queued made every manga drain throw and no chapter read offline ever
            // reached the service again.
            val trackId = it.key.toLongOrNull() ?: return@mapNotNull null
            if (trackId <= 0L) return@mapNotNull null
            DelayedTrackingItem(
                trackId = trackId,
                lastChapterRead = it.value.toString().toFloatOrNull() ?: return@mapNotNull null,
            )
        }
    }

    data class DelayedTrackingItem(
        val trackId: Long,
        val lastChapterRead: Float,
    )
}
