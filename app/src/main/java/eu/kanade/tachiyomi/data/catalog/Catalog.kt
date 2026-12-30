package eu.kanade.tachiyomi.data.catalog

import dev.icerock.moko.resources.StringResource
import tachiyomi.i18n.aniyomi.AYMR

/** What a catalogue entry is, for the badge on its card and for the page it opens. */
enum class CatalogKind { FILM, SERIES, ANIME }

/**
 * One entry on the «آخر المسلسلات» page.
 *
 * It is not an Aniyomi entry: it comes from a tracker, so there is no extension behind it and it has
 * no episodes of its own. Everything the page can show about it without an extension is here; the
 * episodes come later, from searching the extensions for this title.
 *
 * [key] is how the page, the cache and the item's own page agree that they mean the same thing.
 */
data class CatalogItem(
    val sourceId: String,
    val remoteId: Long,
    val kind: CatalogKind,
    val title: String,
    val posterUrl: String?,
    val year: String?,
    val description: String?,
    /** The date the tracker states: the next episode, or the release of something not out yet. */
    val airDate: String?,
    val score: Double?,
    /** True when the tracker says this has not been released yet. */
    val upcoming: Boolean = false,
) {
    val key: String get() = "$sourceId:$remoteId"
}

/**
 * One row on the page, in the order he reads them.
 *
 * Every row is a section he named. A row whose content comes from TMDB holds films, series or both;
 * a row whose content is anime comes from AniList, because the anime trackers are the ones that know
 * an anime's own dates.
 */
enum class CatalogSection(
    val key: String,
    val label: StringResource,
) {
    ARABIC("arabic", AYMR.strings.latest_section_arabic),
    KOREAN("korean", AYMR.strings.latest_section_korean),
    ASIAN("asian", AYMR.strings.latest_section_asian),
    ANIME("anime", AYMR.strings.latest_section_anime),
    INDIAN("indian", AYMR.strings.latest_section_indian),
    PLAYS("plays", AYMR.strings.latest_section_plays),
    EGYPTIAN_PROGRAMS("egyptian-programs", AYMR.strings.latest_section_egyptian_programs),
    ARABIC_PROGRAMS("arabic-programs", AYMR.strings.latest_section_arabic_programs),
    SOON_FILMS("soon-films", AYMR.strings.latest_section_soon_films),
    SOON_SERIES("soon-series", AYMR.strings.latest_section_soon_series),
    SOON_ANIME("soon-anime", AYMR.strings.latest_section_soon_anime),
    ;

    companion object {
        /** The order a fresh install starts with: his list, in his order. */
        val DEFAULT_ORDER: List<CatalogSection> = entries.toList()

        /** Turns a stored order into a usable one: unknown keys dropped, new sections appended. */
        fun orderFrom(stored: String): List<CatalogSection> {
            val known = entries.associateBy { it.key }
            val picked = stored.split(',')
                .mapNotNull { known[it.trim()] }
                .distinct()
            return picked + entries.filterNot { it in picked }
        }

        fun orderToString(order: List<CatalogSection>): String = order.joinToString(",") { it.key }
    }
}

/** One row's worth of items, and whether the row could be read at all. */
data class CatalogRow(
    val section: CatalogSection,
    val items: List<CatalogItem>,
    /** True when the tracker answered nothing or could not be reached, so the row can say so. */
    val failed: Boolean = false,
)
