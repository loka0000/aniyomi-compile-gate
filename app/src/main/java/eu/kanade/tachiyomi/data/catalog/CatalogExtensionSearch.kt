package eu.kanade.tachiyomi.data.catalog

import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.animesource.AnimeCatalogueSource
import eu.kanade.tachiyomi.animesource.model.SAnime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * The extension side of the «آخر المسلسلات» page.
 *
 * Two things the trackers cannot answer live in the extensions: a recorded play is only ever an
 * extension entry (no tracker here has a «play» genre), and an entry's episodes and servers are the
 * extension's. This searches every installed extension the way the global search screen does, so a
 * row built here holds the same entries a search would, and opening one opens the real entry.
 */
object CatalogExtensionSearch {

    private const val SEARCH_TIMEOUT_MS = 8_000L
    private const val MAX_ITEMS = 24

    /** The words an Arabic extension lists a recorded play under. */
    private val PLAY_QUERIES = listOf("مسرحيات", "مسرحية")

    /**
     * What a title has to carry to be a play.
     *
     * A source's search answers what it thinks matches the word, and a source that ignores the query
     * answers its own front page: the row then shows whatever that source carries, under a title that
     * says plays. Keeping only the titles that name a play is what makes the row mean what it says.
     */
    private val PLAY_TITLE = Regex("مسرح")

    /** Plays, as his extensions have them. */
    suspend fun plays(): List<CatalogItem> = search(PLAY_QUERIES)

    private suspend fun search(queries: List<String>): List<CatalogItem> = coroutineScope {
        val sources = sources()
        if (sources.isEmpty()) return@coroutineScope emptyList()

        val found = sources.map { source ->
            async {
                queries.flatMap { query ->
                    runCatching {
                        // A source that does not answer in time is a source without plays, not a row
                        // that never loads.
                        withTimeout(SEARCH_TIMEOUT_MS) {
                            withContext(Dispatchers.IO) {
                                source.getSearchAnime(1, query, source.getFilterList()).animes
                            }
                        }
                    }.getOrElse { emptyList() }
                }.mapNotNull { anime -> item(source, anime) }
            }
        }.awaitAll().flatten()

        // The same play sits in several extensions; the row shows it once.
        found
            .filter { PLAY_TITLE.containsMatchIn(it.title) }
            .distinctBy { it.title.trim().lowercase() }
            .take(MAX_ITEMS)
    }

    private fun item(source: AnimeCatalogueSource, anime: SAnime): CatalogItem? {
        val title = anime.title.takeIf { it.isNotBlank() } ?: return null
        return CatalogItem(
            sourceId = "extension",
            remoteId = source.id,
            kind = CatalogKind.SERIES,
            title = title,
            posterUrl = anime.thumbnail_url?.takeIf { it.isNotBlank() },
            year = null,
            description = anime.description?.takeIf { it.isNotBlank() },
            airDate = null,
            score = null,
            fromExtension = CatalogExtensionRef(source.id, source.name, anime.url),
        )
    }

    /** The extensions he has enabled, in the same order the search screen uses. */
    private fun sources(): List<AnimeCatalogueSource> {
        val preferences = Injekt.get<SourcePreferences>()
        val languages = preferences.enabledLanguages().get()
        val disabled = preferences.disabledAnimeSources().get()
        return Injekt.get<AnimeSourceManager>().getAll()
            .filterNot { CatalogSource.isCatalog(it.id) }
            .filterIsInstance<AnimeCatalogueSource>()
            .filter { it.lang in languages && "${it.id}" !in disabled }
    }
}
