package eu.kanade.tachiyomi.data.catalog

/** One episode the tracker knows about. It carries no servers: those come from the extensions. */
data class CatalogEpisode(
    val number: Int,
    val season: Int?,
    val title: String?,
    val airDate: String?,
    val description: String?,
)

/**
 * Everything the item's own page shows about one catalogue entry.
 *
 * The row only had a card's worth of it. This is what the tracker knows when asked about the title
 * itself: the whole description, the dates, the trailer and the episode list.
 */
data class CatalogDetail(
    val title: String,
    val posterUrl: String?,
    val description: String?,
    val startDate: String?,
    val endDate: String?,
    val status: String?,
    val genres: List<String>,
    val runtimeMinutes: Int?,
    val trailerUrl: String?,
    val episodes: List<CatalogEpisode>,
    /**
     * How many seasons the episode list covers, when the tracker had more than the page reads.
     *
     * The page asks TMDB for at most five seasons so it opens in a moment; when a series has more,
     * the page says how far the list goes instead of quietly stopping.
     */
    val seasonsShown: Int? = null,
    /** True when the tracker could not be asked; the page then shows only what the row knew. */
    val failed: Boolean = false,
    /** Why the page is what it is, so it can say it instead of standing empty. */
    val failure: CatalogFailure? = null,
)
