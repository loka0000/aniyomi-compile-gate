package eu.kanade.tachiyomi.data.airday

import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.Instant
import java.time.ZoneId

/**
 * The days an episode actually arrived, as this device saw them.
 *
 * Nothing here comes from a tracker. When a refresh brings episodes the app did not have, the day
 * it saw them is written down, using the episode's own date when the source states one. One entry
 * is a fact about that one drop; two entries on the same weekday are a pattern. Kept per series,
 * newest kept, on this device only.
 */
object EpisodeAirDay {

    private const val MAX_DAYS = 8

    private fun preference(animeId: Long): Preference<String> =
        Injekt.get<PreferenceStore>().getString(Preference.appStateKey("air_days_$animeId"), "")

    /** The days a drop was seen, oldest first, as epoch days. */
    fun days(animeId: Long): List<Long> {
        val raw = preference(animeId).get()
        if (raw.isBlank()) return emptyList()
        return raw.split(',')
            .mapNotNull { it.trim().toLongOrNull() }
    }

    /**
     * Writes down one day for a drop. [dateMillis] is the episode's own date when the source gave
     * one, otherwise the moment the app saw it. A second call on the same day changes nothing.
     */
    fun record(animeId: Long, dateMillis: Long?) {
        val millis = dateMillis?.takeIf { it > 0L } ?: System.currentTimeMillis()
        val day = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDate().toEpochDay()
        val current = days(animeId)
        if (day in current) return
        // Kept in order: a source that states an older date for an episode - a batch that landed
        // late - used to be appended at the end, and the newest day is read from the end of the
        // list. That made the second-to-last day the newer one, and a weekly pattern read as a
        // single drop.
        val next = (current + day).sorted().takeLast(MAX_DAYS)
        preference(animeId).set(next.joinToString(","))
    }
}
