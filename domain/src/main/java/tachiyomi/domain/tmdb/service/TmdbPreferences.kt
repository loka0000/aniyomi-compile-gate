package tachiyomi.domain.tmdb.service

import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

/**
 * TMDB settings. The API key is the user's own: it is typed on the device and never shipped with
 * the app.
 */
class TmdbPreferences(
    private val preferenceStore: PreferenceStore,
) {

    /** Private, so it is never written into a backup file. */
    fun apiKey() = preferenceStore.getString(Preference.privateKey("pref_tmdb_api_key"), "")

    /** Whether the TMDB card is shown on a title page at all. */
    fun enabled() = preferenceStore.getBoolean("pref_tmdb_enabled", true)

    /** The season the user picked on a series page, kept per series. */
    fun selectedSeason(animeId: Long): Int? = seasonSelections()[animeId]

    /** Remembers the season for one series without touching the other series. */
    fun setSelectedSeason(animeId: Long, season: Int) {
        val selections = seasonSelections().toMutableMap()
        selections[animeId] = season
        seasonsPreference.set(
            selections.entries.joinToString(SEASON_SEPARATOR) { "${it.key}$ENTRY_SEPARATOR${it.value}" },
        )
    }

    private val seasonsPreference
        get() = preferenceStore.getString("pref_selected_seasons", "")

    private fun seasonSelections(): Map<Long, Int> = seasonsPreference.get()
        .split(SEASON_SEPARATOR)
        .mapNotNull { entry ->
            val parts = entry.split(ENTRY_SEPARATOR)
            if (parts.size != 2) {
                null
            } else {
                val id = parts[0].toLongOrNull()
                val season = parts[1].toIntOrNull()
                if (id != null && season != null) id to season else null
            }
        }
        .toMap()

    private companion object {
        const val SEASON_SEPARATOR = ";"
        const val ENTRY_SEPARATOR = "="
    }
}
