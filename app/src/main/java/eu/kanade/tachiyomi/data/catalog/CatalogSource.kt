package eu.kanade.tachiyomi.data.catalog

import eu.kanade.tachiyomi.animesource.AnimeCatalogueSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeRelation
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SAnimeEpisodeUpdate
import eu.kanade.tachiyomi.animesource.model.SAnimeSeasonUpdate
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.data.tmdb.TmdbClient
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.util.AppLocale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import rx.Observable
import tachiyomi.domain.tmdb.service.TmdbPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * One entry of «آخر المسلسلات», seen as a source.
 *
 * The page that opens from a card has to be the ordinary series page - the one with the library
 * button, the trackers, the trailer and the episode list - and that page is only ever opened for an
 * entry that has a source. A card that came from a tracker had none, which is why it opened a page of
 * its own that only looked like one.
 *
 * This is that source. It is not a catalogue: it is hidden from browse, from the source picker and
 * from every extension search, and it answers only for the entries that already exist - details and
 * the episode list of the one title it was asked about. What it holds is what the tracker states: the
 * episodes with their air dates, numbered and ordered the way a source numbers them, so the ordinary
 * episode rows draw them the ordinary way.
 */
class CatalogSource : AnimeCatalogueSource {

    override val id: Long = ID

    override val name: String = NAME

    override val lang: String = "ar"

    override val supportsLatest: Boolean = false

    // Nothing is browsed through this source: it is reached only by an entry that already exists.
    override suspend fun getPopularAnime(page: Int): AnimesPage = AnimesPage(emptyList(), false)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = AnimesPage(emptyList(), false)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage =
        AnimesPage(emptyList(), false)

    /** The entry carries what the tracker stated when it was opened; nothing here can go stale. */
    override suspend fun getAnimeDetails(anime: SAnime): SAnime = anime.also { it.initialized = true }

    /**
     * The title's episodes as TMDB states them: each with its own number, its own day, and nothing
     * drawn twice. The list is ordered by season and then by episode, which is the order the
     * ordinary page draws and the order the page of its own never had.
     */
    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> = withContext(Dispatchers.IO) {
        val ref = Ref.parse(anime.url) ?: return@withContext emptyList()
        val key = tmdbKey() ?: return@withContext emptyList()
        val id = ref.tmdbId ?: searchTmdb(key, anime.title) ?: return@withContext emptyList()

        if (ref.kind == KIND_MOVIE) {
            val movie =
                getJson("$TMDB/movie/$id?api_key=$key&language=${language()}", key) ?: return@withContext emptyList()
            val day = movie.optString("release_date").take(10)
            return@withContext listOf(
                SEpisode.create().also { episode ->
                    episode.url = "${ref.kind}/$id/0"
                    episode.name = movie.optString("title").ifBlank { anime.title }
                    episode.episode_number = 1f
                    episode.date_upload = dayMillis(day)
                    episode.summary = movie.optString("overview").takeIf { it.isNotBlank() }
                },
            )
        }

        val show = getJson("$TMDB/tv/$id?api_key=$key&language=${language()}", key) ?: return@withContext emptyList()
        val seasons = show.optJSONArray("seasons") ?: return@withContext emptyList()
        val numbers = (0 until seasons.length()).mapNotNull { index ->
            val season = seasons.optJSONObject(index) ?: return@mapNotNull null
            val number = season.optInt("season_number")
            // Specials are season zero on TMDB and are not a season of the series.
            if (number <= 0) null else number
        }.sorted()

        val episodes = mutableListOf<SEpisode>()
        var next = 1
        numbers.forEach { season ->
            val list = getJson("$TMDB/tv/$id/season/$season?api_key=$key&language=${language()}", key)
                ?.optJSONArray("episodes")
                ?: return@forEach
            val inSeason = (0 until list.length()).mapNotNull { at -> list.optJSONObject(at) }
                .filter { it.optInt("episode_number") > 0 }
                .sortedBy { it.optInt("episode_number") }
            inSeason.forEach { episode ->
                val numberInSeason = episode.optInt("episode_number")
                val day = episode.optString("air_date").take(10)
                val title = episode.optString("name").takeIf { it.isNotBlank() }
                episodes += SEpisode.create().also { out ->
                    out.url = "${ref.kind}/$id/$season/$numberInSeason"
                    // The number is the entry's own count, the way every source counts: a series
                    // whose second season starts again at one still reads as one list.
                    out.episode_number = next.toFloat()
                    out.name = title ?: numberInSeason.toString()
                    out.date_upload = dayMillis(day)
                    out.summary = episode.optString("overview").takeIf { it.isNotBlank() }
                }
                next++
            }
        }
        episodes
    }

    override suspend fun getAnimeEpisodeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeEpisodeUpdate = SAnimeEpisodeUpdate(
        if (fetchDetails) getAnimeDetails(anime) else anime,
        if (fetchEpisodes) getEpisodeList(anime) else episodes,
    )

    override suspend fun getAnimeSeasonUpdate(
        anime: SAnime,
        seasons: List<SAnime>,
        fetchDetails: Boolean,
        fetchSeasons: Boolean,
    ): SAnimeSeasonUpdate = SAnimeSeasonUpdate(
        if (fetchDetails) getAnimeDetails(anime) else anime,
        seasons,
    )

    override suspend fun getRelatedAnimeList(anime: SAnime): List<AnimeRelation> = emptyList()

    /** The entry is a tracker's record: it has no server of its own until it is bound to one. */
    override suspend fun getHosterList(episode: SEpisode): List<Hoster> = emptyList()

    override suspend fun getVideoList(hoster: Hoster): List<Video> = emptyList()

    // The app speaks the suspend API; these exist because the interface still declares them.
    override fun fetchPopularAnime(page: Int): Observable<AnimesPage> = Observable.just(AnimesPage(emptyList(), false))

    override fun fetchLatestUpdates(page: Int): Observable<AnimesPage> = Observable.just(AnimesPage(emptyList(), false))

    override fun fetchSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): Observable<AnimesPage> = Observable.just(AnimesPage(emptyList(), false))

    // ---- the tracker's own record ----

    private fun tmdbKey(): String? = runCatching {
        Injekt.get<TmdbPreferences>().apiKey().get().trim().takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun language(): String = AppLocale.language()

    private suspend fun searchTmdb(key: String, title: String): Long? {
        val query = URLEncoder.encode(title, "UTF-8")
        val json = getJson("$TMDB/search/tv?api_key=$key&language=${language()}&query=$query", key) ?: return null
        return json.optJSONArray("results")
            ?.optJSONObject(0)
            ?.optInt("id")
            ?.takeIf { it > 0 }
            ?.toLong()
    }

    private suspend fun getJson(url: String, key: String): JSONObject? = runCatching {
        val builder = Request.Builder().url(url).header("User-Agent", USER_AGENT)
        // A v4 read token travels as a bearer token; a v3 key travels in the URL.
        if (TmdbClient.isReadToken(key)) {
            builder.header("Authorization", "Bearer $key")
        }
        Injekt.get<NetworkHelper>().client.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) return@runCatching null
            response.body.string().takeIf { it.isNotBlank() }?.let { JSONObject(it) }
        }
    }.getOrNull()

    /** A day TMDB states, as the millis the ordinary episode row reads. */
    private fun dayMillis(day: String): Long = runCatching {
        java.time.LocalDate.parse(day.take(10))
            .atStartOfDay(java.time.ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
    }.getOrDefault(0L)

    /** What one entry is: which tracker record it came from, and its id there when it has one. */
    private data class Ref(val kind: String, val tmdbId: Long?) {
        companion object {
            fun parse(url: String): Ref? {
                val parts = url.removePrefix(PREFIX).split('/')
                if (parts.size < 2) return null
                val kind = parts[0].takeIf { it == KIND_TV || it == KIND_MOVIE } ?: return null
                // An entry written without a TMDB id carries 0, and 0 is not an id: it has to read as
                // "none", or the title search that stands in for it never runs and TMDB is asked for
                // tv/0. Every AniList and Simkl entry was opened that way, with no episodes at all.
                return Ref(kind, parts[1].toLongOrNull()?.takeIf { it > 0L })
            }
        }
    }

    companion object {
        /**
         * The id this source is known by.
         *
         * Far below every other range: the bridge's providers live between -1,000,000 and -901,000,000,
         * the local source is 0 and the videos source is above 9,000,000,000. An entry that is stored
         * against this id can never be mistaken for one of them.
         */
        const val ID: Long = -9_000_000_000_001L

        const val NAME = "آخر المسلسلات"

        /** The prefix every entry of this source carries in its url, so it reads back exactly. */
        const val PREFIX = "catalog://"

        private const val KIND_TV = "tv"
        private const val KIND_MOVIE = "movie"

        private const val TMDB = "https://api.themoviedb.org/3"
        private const val USER_AGENT = "Aniyomi"

        /** The url an entry of this source is stored under. */
        fun url(kind: String, remoteId: Long): String = "$PREFIX$kind/$remoteId"

        /** Whether an entry belongs to this source: the one thing every screen asks before hiding it. */
        fun isCatalog(sourceId: Long): Boolean = sourceId == ID

        /**
         * The catalogue entry a stored anime row stands for, or null when it cannot be named.
         *
         * A series he saved from «آخر التحديثات» before the cards opened the item page is stored
         * against this source, which has no servers of its own: its page can never play it. This is
         * how that page finds the item page it should have opened, when the row carries an id.
         */
        fun storedItem(
            url: String,
            title: String,
            posterUrl: String?,
            description: String?,
        ): CatalogItem? {
            val ref = Ref.parse(url) ?: return null
            val id = ref.tmdbId ?: return null
            return CatalogItem(
                sourceId = "tmdb",
                remoteId = id,
                kind = if (ref.kind == KIND_MOVIE) CatalogKind.FILM else CatalogKind.SERIES,
                title = title,
                posterUrl = posterUrl,
                year = null,
                description = description,
                airDate = null,
                score = null,
            )
        }
    }
}
