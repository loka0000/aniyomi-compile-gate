package eu.kanade.tachiyomi.cloudstream

import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.EpisodeResponse
import com.lagradost.cloudstream3.LiveStreamLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.utils.ExtractorLink
import eu.kanade.tachiyomi.animesource.AnimeCatalogueSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeRelation
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SAnimeEpisodeUpdate
import eu.kanade.tachiyomi.animesource.model.SAnimeSeasonUpdate
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import logcat.LogPriority
import okhttp3.Headers
import rx.Observable
import tachiyomi.core.common.util.system.logcat
import java.util.concurrent.ConcurrentHashMap

/**
 * One CloudStream provider, seen as one Aniyomi source.
 *
 * A CloudStream plugin answers in its own model: a search returns search rows, opening one returns
 * a record that may hold episodes or a single stream, and asking for links returns extractor links.
 * This maps that onto the source API the rest of the app already speaks, so the provider behaves
 * like any other source: it browses, searches, opens, lists episodes, plays, and can be favourited,
 * tracked and downloaded.
 *
 * Nothing is cached on disk: the provider is the source of truth, and a link is asked for when it
 * is played. The one thing kept is the last few opened records, because the episode list follows
 * the details request for the same entry.
 */
class CloudStreamSource(
    private val plugin: InstalledCloudStreamPlugin,
    private val provider: MainAPI,
) : AnimeCatalogueSource {

    override val id: Long = stableId(plugin.internalName, provider.name)

    override val name: String = provider.name

    /**
     * The provider's own name wherever the app prints a source: the page's source line was showing
     * `eu.kanade.tachiyomi.cloudstream.CloudStreamSource@3e41fc8`, which is this object and not a
     * source.
     */
    override fun toString(): String = provider.name

    override val lang: String = plugin.language.ifBlank { "ar" }

    override val supportsLatest: Boolean = provider.hasMainPage

    /**
     * Why the last video request for this provider came back empty, or null when it produced videos.
     *
     * The player shows one sentence for every source that has nothing, so a provider that threw, a
     * provider that answered with no link, and a link that carried nothing to play all read the same.
     * This is what the screen says beside the provider's name.
     */
    @Volatile
    var lastFailureReason: String? = null
        private set

    /** The last opened records, keyed by entry url, so the episode list does not re-request them. */
    private val loaded = ConcurrentHashMap<String, LoadResponse>()

    override suspend fun getPopularAnime(page: Int): AnimesPage = homePage(page)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = homePage(page)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val result = runCatching { provider.search(query, page) }.getOrNull()
            ?: return AnimesPage(emptyList(), false)
        return AnimesPage(result.items.map { it.toSAnime() }, result.hasNext)
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val response = load(anime.url) ?: return anime
        return response.toSAnime(anime)
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val response = load(anime.url) ?: return emptyList()
        return response.toSEpisodes()
    }

    override suspend fun getAnimeEpisodeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeEpisodeUpdate {
        val response = load(anime.url)
        val updated = if (fetchDetails && response != null) response.toSAnime(anime) else anime
        val list = if (fetchEpisodes && response != null) response.toSEpisodes() else episodes
        return SAnimeEpisodeUpdate(updated, list)
    }

    override suspend fun getAnimeSeasonUpdate(
        anime: SAnime,
        seasons: List<SAnime>,
        fetchDetails: Boolean,
        fetchSeasons: Boolean,
    ): SAnimeSeasonUpdate {
        val updated = if (fetchDetails) load(anime.url)?.toSAnime(anime) ?: anime else anime
        return SAnimeSeasonUpdate(updated, seasons)
    }

    override suspend fun getRelatedAnimeList(anime: SAnime): List<AnimeRelation> = emptyList()

    /** CloudStream has no hosters: the provider itself is the one server an episode has. */
    override suspend fun getHosterList(episode: SEpisode): List<Hoster> =
        listOf(Hoster(hosterUrl = episode.url, hosterName = provider.name))

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val links = mutableListOf<ExtractorLink>()
        val subtitles = mutableListOf<Track>()
        var failure: Throwable? = null

        // A provider that answers nothing and a provider that throws used to look the same on the
        // screen - «مفيش فيديوهات متاحة» for both - so the reason is kept for the screen and logged
        // with the provider's own name.
        val answered = runCatching {
            provider.loadLinks(
                hoster.hosterUrl,
                false,
                { subtitle -> subtitles += Track(url = subtitle.url, lang = subtitle.lang) },
                { link -> links += link },
            )
        }.onFailure { throwable ->
            failure = throwable
            logcat(LogPriority.ERROR, throwable) { "${provider.name}: loadLinks failed" }
        }.getOrDefault(false)

        // A playlist link carries its items and no url of its own; a link with nothing to play is not
        // a video, and handing it to the player is what "no videos" looked like.
        val playable = links
            .filter { it.url.isNotBlank() }
            .map { it.toVideo(subtitles.toList()) }

        lastFailureReason = if (playable.isNotEmpty()) {
            null
        } else {
            val thrown = failure?.let { it.javaClass.simpleName + (it.message?.let { m -> ": $m" } ?: "") }
            logcat(LogPriority.WARN) {
                "${provider.name}: no link for ${hoster.hosterUrl} (answered=$answered, thrown=$thrown)"
            }
            when {
                thrown != null -> thrown
                answered -> "no link in the provider's answer"
                else -> "the provider did not answer"
            }
        }

        return playable
    }

    // The app speaks the suspend API; these exist because the interface still declares them.

    override fun fetchPopularAnime(page: Int): Observable<AnimesPage> =
        Observable.just(AnimesPage(emptyList(), false))

    override fun fetchLatestUpdates(page: Int): Observable<AnimesPage> =
        Observable.just(AnimesPage(emptyList(), false))

    override fun fetchSearchAnime(page: Int, query: String, filters: AnimeFilterList): Observable<AnimesPage> =
        Observable.just(AnimesPage(emptyList(), false))

    private suspend fun homePage(page: Int): AnimesPage {
        if (!provider.hasMainPage) return AnimesPage(emptyList(), false)
        val data = provider.mainPage.firstOrNull() ?: return AnimesPage(emptyList(), false)
        val response = runCatching {
            provider.getMainPage(page, MainPageRequest(data.name, data.data, data.horizontalImages))
        }.getOrNull() ?: return AnimesPage(emptyList(), false)
        val rows = response.items.flatMap { it.list }.distinctBy { it.url }
        return AnimesPage(rows.map { it.toSAnime() }, response.hasNext)
    }

    private suspend fun load(url: String): LoadResponse? {
        loaded[url]?.let { return it }
        val response = runCatching { provider.load(url) }.getOrNull() ?: return null
        if (loaded.size > MAX_LOADED) loaded.clear()
        loaded[url] = response
        return response
    }

    private fun SearchResponse.toSAnime(): SAnime = SAnime.create().also { anime ->
        anime.url = url
        anime.title = name
        // The provider is where this entry comes from, so the page says its name and not «مجھول».
        anime.author = provider.name
        anime.thumbnail_url = posterUrl
        anime.initialized = false
    }

    private fun LoadResponse.toSAnime(base: SAnime): SAnime = base.copy().also { anime ->
        anime.url = url
        anime.title = name.ifBlank { base.title }
        anime.author = provider.name
        anime.thumbnail_url = posterUrl ?: base.thumbnail_url
        anime.background_url = backgroundPosterUrl ?: base.background_url
        anime.description = plot?.takeIf { it.isNotBlank() } ?: base.description
        anime.genre = tags?.joinToString(", ")?.takeIf { it.isNotBlank() } ?: base.genre
        anime.status = when ((this as? EpisodeResponse)?.showStatus) {
            ShowStatus.Completed -> SAnime.COMPLETED
            ShowStatus.Ongoing -> SAnime.ONGOING
            else -> base.status
        }
        anime.initialized = true
    }

    /**
     * The episodes a record holds.
     *
     * A series keeps its episodes in one list, an anime keeps them per dub, and a film or a live
     * stream is a single thing to play. Each of those becomes episodes here, in the order the
     * provider gave them.
     */
    private fun LoadResponse.toSEpisodes(): List<SEpisode> {
        val episodes = when (this) {
            is AnimeLoadResponse -> episodes.values.flatten()
            is TvSeriesLoadResponse -> episodes
            is MovieLoadResponse -> singleStream(dataUrl)
            is LiveStreamLoadResponse -> singleStream(dataUrl)
            else -> emptyList()
        }

        return episodes
            .filter { it.data.isNotBlank() }
            .distinctBy { it.data }
            .mapIndexed { index, episode -> episode.toSEpisode(index) }
    }

    private fun LoadResponse.singleStream(dataUrl: String): List<Episode> {
        if (dataUrl.isBlank()) return emptyList()
        val title = name
        return listOf(provider.newEpisode(dataUrl) { name = title })
    }

    private fun Episode.toSEpisode(index: Int): SEpisode = SEpisode.create().also { episode ->
        val number = this.episode ?: (index + 1)
        episode.url = data
        episode.name = name?.takeIf { it.isNotBlank() } ?: number.toString()
        episode.episode_number = number.toFloat()
        episode.date_upload = date ?: 0L
        episode.summary = description
        episode.preview_url = posterUrl
    }

    private fun ExtractorLink.toVideo(subtitles: List<Track>): Video {
        val headerBuilder = Headers.Builder()
        headers.forEach { (headerName, value) -> headerBuilder.add(headerName, value) }
        if (referer.isNotBlank() && headers.keys.none { it.equals("referer", ignoreCase = true) }) {
            headerBuilder.add("Referer", referer)
        }

        return Video(
            videoUrl = url,
            videoTitle = name,
            resolution = quality.takeIf { it > 0 },
            headers = headerBuilder.build(),
            subtitleTracks = subtitles,
        )
    }

    private companion object {
        const val MAX_LOADED = 32
    }
}

/**
 * The id a provider is known by, stable across launches and below every other source's.
 *
 * The app stores what it knows per source id, so the same provider has to land on the same id every
 * time; the range is negative and far from the local and video sources so a bridge source can never
 * be mistaken for one of them or for an installed extension.
 */
private fun stableId(plugin: String, provider: String): Long {
    var hash = -0x340d631b7bdddcdbL
    for (character in "$plugin\u0000$provider") {
        hash = hash xor character.code.toLong()
        hash *= 0x100000001b3L
    }
    val positive = hash and 0x7FFFFFFFFFFFFFFFL
    return -1_000_000L - (positive % 900_000_000_000L)
}
