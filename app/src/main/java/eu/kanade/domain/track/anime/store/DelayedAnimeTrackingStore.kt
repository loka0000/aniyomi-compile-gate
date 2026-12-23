package eu.kanade.domain.track.anime.store

import android.content.Context
import androidx.core.content.edit
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

class DelayedAnimeTrackingStore(context: Context) {

    /**
     * Preference file where queued tracking updates are stored.
     */
    private val preferences = context.getSharedPreferences("tracking_queue", Context.MODE_PRIVATE)

    fun addAnime(trackId: Long, lastEpisodeSeen: Double) {
        val previousLastEpisodeSeen = preferences.getFloat(trackId.toString(), 0f)
        if (lastEpisodeSeen > previousLastEpisodeSeen) {
            logcat(LogPriority.DEBUG) { "Queuing track item: $trackId, last episode seen: $lastEpisodeSeen" }
            preferences.edit {
                putFloat(trackId.toString(), lastEpisodeSeen.toFloat())
            }
        }
    }

    fun removeAnimeItem(trackId: Long) {
        preferences.edit {
            remove(trackId.toString())
        }
    }

    fun getAnimeItems(): List<DelayedAnimeTrackingItem> {
        return preferences.all.mapNotNull {
            // The entries linked beside the rows are queued under a negative key and are read by
            // [getExtraAnimeItems] only. Taken for a row here, a negative id would not resolve to a
            // track and the job would delete the queued entry as if its row had been removed.
            val trackId = it.key.toLongOrNull() ?: return@mapNotNull null
            if (trackId <= 0L) return@mapNotNull null
            DelayedAnimeTrackingItem(
                trackId = trackId,
                lastEpisodeSeen = it.value.toString().toFloat(),
            )
        }
    }

    /**
     * Queues one episode for the entries linked beside the rows, for a series that has no row to be
     * keyed by: the series itself is the key, negated so it can never meet a row id.
     */
    fun addAnimeExtra(animeId: Long, lastEpisodeSeen: Double) {
        val current = getExtraAnimeItem(animeId)
        if (current != null && lastEpisodeSeen <= current.lastEpisodeSeen) return
        logcat(LogPriority.DEBUG) { "Queuing track entry: anime $animeId, last episode seen: $lastEpisodeSeen" }
        // The attempts already spent on this series are kept: writing zero gave an entry the service
        // will never take three fresh drains for every new episode, so it was dropped, re-queued and
        // retried for ever - one failed read per drain, which is what the bound exists to stop.
        preferences.edit {
            putString(extraKey(animeId), encodeExtra(lastEpisodeSeen, current?.attempts ?: 0))
        }
    }

    fun removeAnimeExtra(animeId: Long) {
        preferences.edit {
            remove(extraKey(animeId))
        }
    }

    /**
     * Counts one drain that left the entry where it was. A number that keeps failing is given up on
     * once it has been tried [EXTRA_ATTEMPT_LIMIT] times, so one the service will never take costs
     * nothing after that; a transient failure still replays across app launches before then.
     *
     * @return true when the item was dropped.
     */
    fun failAnimeExtra(animeId: Long): Boolean {
        val current = getExtraAnimeItem(animeId) ?: return true
        val attempts = current.attempts + 1
        if (attempts >= EXTRA_ATTEMPT_LIMIT) {
            logcat(LogPriority.WARN) {
                "Dropping queued track entry after $attempts attempts: anime $animeId, " +
                    "last episode seen ${current.lastEpisodeSeen}"
            }
            removeAnimeExtra(animeId)
            return true
        }
        preferences.edit {
            putString(extraKey(animeId), encodeExtra(current.lastEpisodeSeen, attempts))
        }
        return false
    }

    fun getExtraAnimeItems(): List<DelayedExtraAnimeTrackingItem> {
        return preferences.all.mapNotNull { decodeExtra(it.key, it.value) }
    }

    fun getExtraAnimeItem(animeId: Long): DelayedExtraAnimeTrackingItem? {
        return decodeExtra(extraKey(animeId), preferences.getString(extraKey(animeId), null))
    }

    /** A row id is positive, so the entries are keyed by the negated series id. */
    private fun extraKey(animeId: Long): String = (-animeId).toString()

    private fun encodeExtra(lastEpisodeSeen: Double, attempts: Int): String = "$lastEpisodeSeen|$attempts"

    private fun decodeExtra(key: String, value: Any?): DelayedExtraAnimeTrackingItem? {
        val animeId = key.toLongOrNull()?.takeIf { it < 0L }?.let { -it } ?: return null
        val parts = value?.toString()?.split('|') ?: return null
        val lastEpisodeSeen = parts.getOrNull(0)?.toDoubleOrNull() ?: return null
        return DelayedExtraAnimeTrackingItem(
            animeId = animeId,
            lastEpisodeSeen = lastEpisodeSeen,
            attempts = parts.getOrNull(1)?.toIntOrNull() ?: 0,
        )
    }

    data class DelayedAnimeTrackingItem(
        val trackId: Long,
        val lastEpisodeSeen: Float,
    )

    /** One queued episode for the series' own entries: the series is the key, there is no row. */
    data class DelayedExtraAnimeTrackingItem(
        val animeId: Long,
        val lastEpisodeSeen: Double,
        val attempts: Int,
    )

    companion object {
        /** How many drains may leave a queued entry where it was before it is given up on. */
        private const val EXTRA_ATTEMPT_LIMIT = 3
    }
}
