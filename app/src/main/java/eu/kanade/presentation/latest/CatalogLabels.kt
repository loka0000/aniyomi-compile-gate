package eu.kanade.presentation.latest

import androidx.compose.runtime.Composable
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource

/**
 * A catalogue source's name as the page says it.
 *
 * The failure carries the id the row was read under - «tmdb», «simkl», «extensions» - and that id was
 * printed as it stood, in lowercase, in an Arabic sentence.
 */
@Composable
fun sourceLabel(source: String): String = when (source.lowercase()) {
    "tmdb" -> "TMDB"
    "simkl" -> "Simkl"
    "anilist" -> "AniList"
    "extensions" -> stringResource(AYMR.strings.latest_source_extensions)
    else -> source
}

/**
 * A series' status in the app's words, or null when the tracker's own word is not one this knows.
 *
 * TMDB answers «Returning Series» and AniList «RELEASING»: those were printed as they came, in
 * English, in the middle of an Arabic page. An unknown word is left off rather than shown raw.
 */
@Composable
fun statusLabel(status: String): String? {
    val key = status.trim().uppercase()
    val res = when (key) {
        "RETURNING SERIES", "RELEASING", "ONGOING" -> AYMR.strings.latest_status_ongoing
        "ENDED", "FINISHED", "COMPLETED" -> AYMR.strings.latest_status_finished
        "CANCELED", "CANCELLED" -> AYMR.strings.latest_status_cancelled
        "IN PRODUCTION", "UPCOMING" -> AYMR.strings.latest_status_in_production
        "PLANNED", "NOT YET RELEASED", "NOT_YET_RELEASED" -> AYMR.strings.latest_status_planned
        "HIATUS" -> AYMR.strings.latest_status_hiatus
        "RELEASED" -> AYMR.strings.latest_status_released
        else -> return null
    }
    return stringResource(res)
}
