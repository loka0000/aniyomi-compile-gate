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
        // The attempts already spent on this row are kept, for the same reason the entries keep
        // theirs: writing zero gave a row the service will never take a fresh set of drains for every
        // new episode, so it was dropped, re-queued and retried for ever.
        preferences.edit {
            putString(key, encodeShow(lastEpisodeSeen, remoteId, current?.attempts ?: 0))
        }
    }

    fun removeAnimeRow(animeId: Long, trackerId: Long) {
        preferences.edit {
            remove(rowKey(animeId, trackerId))
        }
    }

    /**
     * Counts one drain that left a row where it was, and gives up on it once it has been tried
     * [ATTEMPT_LIMIT] times - the same bound the entries have. Without it a row whose remote id no
     * longer resolves, or a service that keeps refusing it, was read again on every enqueue for ever.
     *
     * @return true when the item was dropped.
     */
    fun failAnimeRow(animeId: Long, trackerId: Long): Boolean {
        val key = rowKey(animeId, trackerId)
        val current = decodeShow(key, preferences.getString(key, null)) ?: return true
        val attempts = current.attempts + 1
        if (attempts >= ATTEMPT_LIMIT) {
            logcat(LogPriority.WARN) {
                "Dropping queued track item after $attempts attempts: anime $animeId, " +
                    "tracker $trackerId, last episode seen ${current.lastEpisodeSeen}"
            }
            removeAnimeRow(animeId, trackerId)
            return true
        }
        preferences.edit {
            putString(key, encodeShow(current.lastEpisodeSeen, current.remoteId, attempts))
        }
        return false
    }

    fun getAnimeItems(): List<DelayedAnimeTrackingItem> {
        return preferences.all.mapNotNull { decodeShow(it.key, it.value) }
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
    }

    fun removeAnimeExtra(animeId: Long) {
        preferences.edit {
            remove(extraKey(animeId))
        }
    }

    /**
     * Counts one drain that left the entry where it was. A number that keeps failing is given up on
     * once it has been tried [ATTEMPT_LIMIT] times, so one the service will never take costs
     * nothing after that; a transient failure still replays across app launches before then.
     *
     * @return true when the item was dropped.
     */
    fun failAnimeExtra(animeId: Long): Boolean {
        val current = getExtraAnimeItem(animeId) ?: return true
        val attempts = current.attempts + 1
        if (attempts >= ATTEMPT_LIMIT) {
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
        val key = extraKey(animeId)
        return decodeExtra(key, preferences.getString(key, null))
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

    /** One queued episode, queued by the show and the service it belongs to. */
    data class DelayedAnimeTrackingItem(
        val animeId: Long,
        val trackerId: Long,
        val remoteId: Long,
        val lastEpisodeSeen: Double,
        val attempts: Int = 0,
    )

    private fun rowKey(animeId: Long, trackerId: Long): String = "$ROW_KEY_PREFIX$animeId:$trackerId"

    private fun encodeShow(lastEpisodeSeen: Double, remoteId: Long, attempts: Int): String =
        "$lastEpisodeSeen|$remoteId|$attempts"

    private fun decodeShow(key: String, value: Any?): DelayedAnimeTrackingItem? {
        val ids = key.removePrefix(ROW_KEY_PREFIX).split(':')
        val animeId = ids.getOrNull(0)?.toLongOrNull() ?: return null
        val trackerId = ids.getOrNull(1)?.toLongOrNull() ?: return null
        val parts = value?.toString()?.split('|') ?: return null
        val lastEpisodeSeen = parts.getOrNull(0)?.toDoubleOrNull() ?: return null
        return DelayedAnimeTrackingItem(
            animeId = animeId,
            trackerId = trackerId,
            remoteId = parts.getOrNull(1)?.toLongOrNull() ?: 0L,
            lastEpisodeSeen = lastEpisodeSeen,
            // A line queued before the attempts were kept has none, which is zero spent.
            attempts = parts.getOrNull(2)?.toIntOrNull() ?: 0,
        )
    }

    /** One queued episode for the series' own entries: the series is the key, there is no row. */
    data class DelayedExtraAnimeTrackingItem(
        val animeId: Long,
        val lastEpisodeSeen: Double,
        val attempts: Int,
    )

    companion object {
        /** How many drains may leave a queued item where it was before it is given up on. */
        private const val ATTEMPT_LIMIT = 3

        /** Rows queued by show and service carry this; a plain number is a row queued before. */
        private const val ROW_KEY_PREFIX = "r:"
    }
}
