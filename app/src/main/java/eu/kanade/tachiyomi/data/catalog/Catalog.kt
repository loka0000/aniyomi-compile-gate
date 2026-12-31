package eu.kanade.tachiyomi.data.catalog

import dev.icerock.moko.resources.StringResource
import tachiyomi.i18n.aniyomi.AYMR
import java.io.Serializable

/** What a catalogue entry is, for the badge on its card and for the page it opens. */
enum class CatalogKind { FILM, SERIES, ANIME }

/**
 * A real entry inside one of his extensions.
 *
 * Some rows cannot come from a tracker at all: no tracker here carries plays, so a play is an
 * extension entry. Holding the source and the url means the page opens the entry itself, with the
 * episodes and the servers it really has, instead of a tracker record that knows nothing about them.
 */
data class CatalogExtensionRef(
    val sourceId: Long,
    val sourceName: String,
    val url: String,
) : Serializable

/**
 * One entry on the «آخر المسلسلات» page.
 *
 * It is usually not an Aniyomi entry: it comes from a tracker, so there is no extension behind it and
 * it has no episodes of its own. Everything the page can show about it without an extension is here;
 * the episodes come later, from searching the extensions for this title.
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
    /** The trailer the tracker gave, ready to open. */
    val trailerUrl: String? = null,
    /** Set when this entry is a real entry in one of his extensions, not a tracker record. */
    val fromExtension: CatalogExtensionRef? = null,
) : Serializable {
    val key: String
        get() = fromExtension?.let { "ext:${it.sourceId}:${it.url}" } ?: "$sourceId:$remoteId"
}

/**
 * One row on the page, in the order he reads them.
 *
 * Every row is a section he named. A row whose content comes from TMDB holds films, series or both;
 * a row whose content is anime comes from AniList and Simkl, because the anime trackers are the ones
 * that know an anime's own dates.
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

/** Why a row came back empty, so the row says the reason instead of one sentence for everything. */
sealed interface CatalogFailure {
    /** The row is read from TMDB and no TMDB key is set, so TMDB was never asked. */
    object MissingTmdbKey : CatalogFailure

    /** A source answered with an error instead of a list. */
    data class Http(val source: String, val code: Int) : CatalogFailure

    /** A key was sent and the source refused it: wrong, expired or revoked. Not a network problem. */
    data class RejectedKey(val source: String) : CatalogFailure

    /** A source could not be reached at all: the exception class is the reason. */
    data class Unreachable(val source: String, val exception: String) : CatalogFailure
}

/** One row's worth of items, and whether the row could be read at all. */
data class CatalogRow(
    val section: CatalogSection,
    val items: List<CatalogItem>,
    /** True when the row is empty because a source failed, rather than because it had nothing. */
    val failed: Boolean = false,
    /** The reason the row is empty, said on the row itself. */
    val reason: CatalogFailure? = null,
)
