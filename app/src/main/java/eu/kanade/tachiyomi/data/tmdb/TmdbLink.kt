package eu.kanade.tachiyomi.data.tmdb

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * The TMDB title he picked for one anime, and the season of it the card counts, kept on this device
 * only.
 *
 * Nothing is written by matching a title: the value exists only after he chose a result himself, and
 * the season only after he chose a season. It is read back to show what he picked and to give the
 * availability card its total, the same way a linked tracker does.
 */
object TmdbLink {

    /**
     * The exact TMDB title he chose: which catalogue it is in, its id, the name he saw, and the
     * season he is counting. The season is null for a title linked before seasons were a step, and
     * for a film, which has none.
     */
    data class Choice(
        val kind: String,
        val id: Int,
        val title: String,
        /** The seasons of this title he counts, in any order. Empty for a film, or before he chose. */
        val seasons: Set<Int> = emptySet(),
    ) {
        /** The first season he counts, for the places that still speak of one season. */
        val season: Int? get() = seasons.minOrNull()

        constructor(kind: String, id: Int, title: String, season: Int?) : this(
            kind = kind,
            id = id,
            title = title,
            seasons = setOfNotNull(season),
        )
    }

    private val revisionFlow = MutableStateFlow(0)

    /** Changes whenever a link does, so a page that is already open picks the change up. */
    val revision: StateFlow<Int> = revisionFlow.asStateFlow()

    private fun preference(animeId: Long): Preference<String> =
        Injekt.get<PreferenceStore>().getString(Preference.appStateKey("tmdb_link_$animeId"), "")

    fun get(animeId: Long): Choice? {
        val raw = preference(animeId).get()
        if (raw.isBlank()) return null

        val parts = raw.split('|', limit = 4)
        val id = parts.getOrNull(1)?.toIntOrNull() ?: return null
        if (parts[0].isBlank() || id <= 0) return null

        if (parts.size == 4) {
            val seasonPart = parts[2]
            // "kind|id|season|title". A title that itself contains '|' makes a four part line out of
            // the older "kind|id|title" shape, so the season slot has to look like one to count.
            // "kind|id|1,2,3|title" is this shape; a single number is one season, which is what every
            // link written before several seasons were allowed holds.
            if (seasonPart.isEmpty() || seasonPart.split(',').all { it.toIntOrNull() != null }) {
                return Choice(parts[0], id, parts[3], parseSeasons(seasonPart))
            }
            return Choice(parts[0], id, "${parts[2]}|${parts[3]}", null)
        }

        if (parts.size == 3) {
            // Written before the season step existed: the title is known and the season is not.
            return Choice(parts[0], id, parts[2], null)
        }
        return null
    }

    fun set(animeId: Long, choice: Choice) {
        val seasons = choice.seasons.sorted().joinToString(",")
        preference(animeId).set("${choice.kind}|${choice.id}|$seasons|${choice.title}")
        revisionFlow.value++
    }

    /** Keeps the title and changes only the seasons he counts. */
    fun setSeasons(animeId: Long, seasons: Set<Int>) {
        val current = get(animeId) ?: return
        set(animeId, current.copy(seasons = seasons))
    }

    /** One season at a time, kept for the places that still speak of a single season. */
    fun setSeason(animeId: Long, season: Int?) = setSeasons(animeId, setOfNotNull(season))

    /** «1,2,3» as the seasons it names; anything that is not a number is left out. */
    private fun parseSeasons(raw: String): Set<Int> =
        raw.split(',').mapNotNull { it.trim().toIntOrNull() }.filter { it > 0 }.toSet()

    fun clear(animeId: Long) {
        preference(animeId).delete()
        revisionFlow.value++
    }
}
