package eu.kanade.domain.track.anime.store

import android.content.Context
import androidx.core.content.edit
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

class DelayedAnimeTrackingStore(context: Context) {

    /**
     * Preference file where queued tracking updates are stored.
     */
    private val preferences = context.getSharedPreferences("anime_tracking_queue", Context.MODE_PRIVATE)

    /**
     * The file this queue shared with the manga one before it had a file of its own.
     *
     * Read, never written: an episode queued before the split is still in there under a plain row
     * id, and it has to drain. Nothing is moved out of it - a plain number in that file could be a
     * manga chapter's and moving it would take the chapter with it.
     */
    private val legacyPreferences = context.getSharedPreferences("tracking_queue", Context.MODE_PRIVATE)

    /**
     * Queues one episode for one row.
     *
     * Keyed by the show and the service, not by the row's id: the tracking table is written with
     * INSERT OR REPLACE, so a refresh that replaces a row gives it a new id, and a queue keyed by
     * the old one was dropped at the drain as «row gone» - the episode never reached the service.
     * The entry's own remote id is kept with it, so the number still lands when the row itself is
     * gone by the time it drains.
     */
    fun addAnime(animeId: Long, trackerId: Long, remoteId: Long, lastEpisodeSeen: Double) {
        val key = rowKey(animeId, trackerId)
        val current = decodeShow(key, preferences.getString(key, null))
        if (current != null && lastEpisodeSeen <= current.lastEpisodeSeen) return
        logcat(LogPriority.DEBUG) { "Queuing track item: anime $animeId, tracker $trackerId, episode $lastEpisodeSeen" }
        preferences.edit {
            putString(key, encodeShow(lastEpisodeSeen, remoteId))
        }
    }

    /** A row queued by its id before the key changed: still removable that way. */
    fun removeAnimeItem(trackId: Long) {
        // Both files: a row queued before the split lives in the old one.
        preferences.edit {
            remove(trackId.toString())
        }
        legacyPreferences.edit {
            remove(trackId.toString())
        }
    }

    fun removeAnimeRow(animeId: Long, trackerId: Long) {
        preferences.edit {
            remove(rowKey(animeId, trackerId))
        }
    }

    fun getAnimeItems(): List<DelayedAnimeTrackingItem> {
        return (preferences.all.asSequence() + legacyPreferences.all.asSequence()).mapNotNull {
            val key = it.key
            // The entries linked beside the rows are queued under a negative key and are read by
            // [getExtraAnimeItems] only. Taken for a row here, a negative id would not resolve to a
            // track and the job would delete the queued entry as if its row had been removed.
            if (key.startsWith(ROW_KEY_PREFIX)) {
                return@mapNotNull decodeShow(key, it.value)
            }
            // The shape this queue had before: a plain row id with a float. Read for as long as one
            // can still be there, so an episode queued before the update is not lost by it.
            val trackId = key.toLongOrNull() ?: return@mapNotNull null
            if (trackId <= 0L) return@mapNotNull null
            DelayedAnimeTrackingItem.LegacyRow(
                trackId = trackId,
                lastEpisodeSeen = it.value.toString().toDoubleOrNull() ?: return@mapNotNull null,
            )
        }.toList()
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
        // Moved out of the shared file as it is written: the manga queue must never see it again.
        legacyPreferences.edit {
            remove(extraKey(animeId))
        }
    }

    fun removeAnimeExtra(animeId: Long) {
        preferences.edit {
            remove(extraKey(animeId))
        }
        legacyPreferences.edit {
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
        // Both files: an entry queued before the split is still in the old one.
        return (preferences.all.asSequence() + legacyPreferences.all.asSequence())
            .mapNotNull { decodeExtra(it.key, it.value) }
            .toList()
    }

    fun getExtraAnimeItem(animeId: Long): DelayedExtraAnimeTrackingItem? {
        val key = extraKey(animeId)
        return decodeExtra(key, preferences.getString(key, null))
            ?: decodeExtra(key, legacyPreferences.getString(key, null))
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

    /** One queued episode: a row queued by the show, or one queued by its id before the key changed. */
    sealed interface DelayedAnimeTrackingItem {
        val lastEpisodeSeen: Double

        /** Queued before the key changed: resolved by the row id, and dropped when that row is gone. */
        data class LegacyRow(
            val trackId: Long,
            override val lastEpisodeSeen: Double,
        ) : DelayedAnimeTrackingItem

        /** Queued by the show and the service, with the entry's own remote id as the fallback. */
        data class Show(
            val animeId: Long,
            val trackerId: Long,
            val remoteId: Long,
            override val lastEpisodeSeen: Double,
        ) : DelayedAnimeTrackingItem
    }

    private fun rowKey(animeId: Long, trackerId: Long): String = "$ROW_KEY_PREFIX$animeId:$trackerId"

    private fun encodeShow(lastEpisodeSeen: Double, remoteId: Long): String = "$lastEpisodeSeen|$remoteId"

    private fun decodeShow(key: String, value: Any?): DelayedAnimeTrackingItem.Show? {
        val ids = key.removePrefix(ROW_KEY_PREFIX).split(':')
        val animeId = ids.getOrNull(0)?.toLongOrNull() ?: return null
        val trackerId = ids.getOrNull(1)?.toLongOrNull() ?: return null
        val parts = value?.toString()?.split('|') ?: return null
        val lastEpisodeSeen = parts.getOrNull(0)?.toDoubleOrNull() ?: return null
        return DelayedAnimeTrackingItem.Show(
            animeId = animeId,
            trackerId = trackerId,
            remoteId = parts.getOrNull(1)?.toLongOrNull() ?: 0L,
            lastEpisodeSeen = lastEpisodeSeen,
        )
    }

    /** One queued episode for the series' own entries: the series is the key, there is no row. */
    data class DelayedExtraAnimeTrackingItem(
        val animeId: Long,
        val lastEpisodeSeen: Double,
        val attempts: Int,
    )

    companion object {
        /** How many drains may leave a queued entry where it was before it is given up on. */
        private const val EXTRA_ATTEMPT_LIMIT = 3

        /** Rows queued by show and service carry this; a plain number is a row queued before. */
        private const val ROW_KEY_PREFIX = "r:"
    }
}
