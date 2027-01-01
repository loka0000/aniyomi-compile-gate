package eu.kanade.tachiyomi.cloudstream

import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.DubStatus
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
import com.lagradost.cloudstream3.utils.ExtractorLinkType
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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

    /**
     * The site this provider reads, which is what a Cloudflare check has to be asked of.
     *
     * A bridge provider does not override the source's base URL - its pages come from the plugin -
     * so the only place the site is named is the provider itself. Null when it names none, and then
     * the site is simply not checked rather than guessed at.
     */
    val siteUrl: String? get() = runCatching { provider.mainUrl }.getOrNull()?.takeIf { it.isNotBlank() }

    /** The icon the repository states for this plugin, drawn where a source's icon is drawn. */
    val iconUrl: String? get() = plugin.iconUrl

    override val supportsLatest: Boolean = provider.hasMainPage

    /**
     * Why the last video request for this provider came back empty, or null when it produced videos.
     *
     * The player shows one sentence for every source that has nothing, so a provider that threw, a
     * provider that answered with no link, and a link that carried nothing to play all read the same.
     * This is what the screen says beside the provider's name.
     */
    @Volatile
    var lastFailureReason: CloudStreamFailure? = null
        private set

    /** The last opened records, keyed by entry url, so the episode list does not re-request them. */
    private val loaded = ConcurrentHashMap<String, LoadResponse>()

    override suspend fun getPopularAnime(page: Int): AnimesPage = homePage(page)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = homePage(page)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        // A provider that throws is said out loud. Swallowed into an empty page it looked exactly
        // like a provider with nothing to show - the same silence the play path was fixed for - and
        // the screen has a way to say why when it is told.
        val result = try {
            provider.search(query, page)
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "${provider.name}: search failed" }
            throw e
        } ?: return AnimesPage(emptyList(), false)
        return AnimesPage(result.items.map { it.toSAnime() }, result.hasNext)
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val ref = EntryRef.of(anime.url)
        val response = load(ref.url) ?: return anime
        // The marker the entry carried - its season, its audio variant - is what makes its episode
        // list the one he opened. The response's own url carries none, so copying it over dropped
        // the season, and every season's episode numbering started again from the first.
        return response.toSAnime(anime).also { it.url = ref.encode() }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val ref = EntryRef.of(anime.url)
        val response = load(ref.url) ?: return emptyList()
        return response.toSEpisodes(ref.season, ref.variant)
    }

    override suspend fun getAnimeEpisodeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeEpisodeUpdate {
        val ref = EntryRef.of(anime.url)
        val response = load(ref.url)
        val updated = if (fetchDetails && response != null) {
            response.toSAnime(anime).also { it.url = ref.encode() }
        } else {
            anime
        }
        val list = if (fetchEpisodes && response != null) {
            response.toSEpisodes(ref.season, ref.variant)
        } else {
            episodes
        }
        return SAnimeEpisodeUpdate(updated, list)
    }

    /**
     * The seasons and the audio variants of this series, as the entries the page switches between.
     *
     * A CloudStream provider states both in one place: every episode carries its season number, and
     * the lists are kept per audio variant (dubbed, subtitled). Neither reached the page before - it
     * got the one list and no way to choose - so a series with two seasons showed nothing and a
     * series with both versions showed one of them without saying which.
     *
     * What the provider does not state is not invented: a provider with one season and one variant
     * produces no list here, and the page shows no control rather than a control with one option.
     */
    override suspend fun getAnimeSeasonUpdate(
        anime: SAnime,
        seasons: List<SAnime>,
        fetchDetails: Boolean,
        fetchSeasons: Boolean,
    ): SAnimeSeasonUpdate {
        val ref = EntryRef.of(anime.url)
        val response = load(ref.url)
        val updated = if (fetchDetails && response != null) response.toSAnime(anime) else anime
        if (!fetchSeasons || response == null) return SAnimeSeasonUpdate(updated, seasons)

        val numbers = response.seasons()
        val variants = response.variants()
        if (numbers.size <= 1 && variants.size <= 1) return SAnimeSeasonUpdate(updated, seasons)

        val built = buildList {
            numbers.sorted().forEach { season ->
                variants.forEach { variant ->
                    add(
                        SAnime.create().also { entry ->
                            entry.url = EntryRef(ref.url, season, variant).encode()
                            entry.title = titleOf(updated.title, season, variant, numbers.size, variants.size)
                            entry.thumbnail_url = updated.thumbnail_url
                            entry.initialized = false
                        },
                    )
                }
            }
        }
        return SAnimeSeasonUpdate(updated, built)
    }

    /** The name of one season or variant entry: the season when there is more than one, then the audio. */
    private fun titleOf(title: String, season: Int?, variant: String?, manySeasons: Int, manyVariants: Int): String {
        val parts = mutableListOf(title)
        if (manySeasons > 1 && season != null) parts += season.toString()
        if (manyVariants > 1 && variant != null) {
            parts += when (variant) {
                VARIANT_DUB -> "مدبلج"
                else -> "مترجم"
            }
        }
        return parts.joinToString(" · ")
    }

    override suspend fun getRelatedAnimeList(anime: SAnime): List<AnimeRelation> = emptyList()

    /**
     * CloudStream has no hosters: the provider itself is the one server an episode has.
     *
     * The videos are resolved here, not when the player asks for them. This source is not an
     * AnimeHttpSource, and the player's loader takes a hoster with no video list and a source that is
     * not an HTTP source straight to "source not supported" - it never asked this source for its
     * links at all, which is why every plugin played nothing and why no reason was ever recorded.
     */
    override suspend fun getHosterList(episode: SEpisode): List<Hoster> = listOf(
        Hoster(
            hosterUrl = episode.url,
            hosterName = provider.name,
            videoList = videosFor(episode.url),
        ),
    )

    override suspend fun getVideoList(hoster: Hoster): List<Video> =
        hoster.videoList ?: videosFor(hoster.hosterUrl)

    /** One episode's links, as the provider states them, with the reason kept when there are none. */
    private suspend fun videosFor(url: String): List<Video> {
        val links = mutableListOf<ExtractorLink>()
        val subtitles = mutableListOf<Track>()
        var failure: Throwable? = null

        // A provider that answers nothing and a provider that throws used to look the same on the
        // screen - «مفيش فيديوهات متاحة» for both - so the reason is kept for the screen and logged
        // with the provider's own name.
        val answered = runCatching {
            provider.loadLinks(
                url,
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
            .distinctBy { "${it.quality}|${it.url}" }
            .map { it.toVideo(subtitles.toList()) }

        // The reason is a code, not a sentence: it is read on a screen that speaks Arabic, and a
        // sentence built here could never be translated. The log keeps the whole of it.
        lastFailureReason = if (playable.isNotEmpty()) {
            null
        } else {
            val thrown = failure?.let { it.javaClass.simpleName + (it.message?.let { m -> ": $m" } ?: "") }
            logcat(LogPriority.WARN) {
                "${provider.name}: no link for $url (answered=$answered, thrown=$thrown)"
            }
            when {
                thrown != null -> CloudStreamFailure.THREW
                answered -> CloudStreamFailure.NO_LINK
                else -> CloudStreamFailure.NO_ANSWER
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
        val response = try {
            provider.getMainPage(page, MainPageRequest(data.name, data.data, data.horizontalImages))
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "${provider.name}: main page failed" }
            throw e
        } ?: return AnimesPage(emptyList(), false)
        val rows = response.items.flatMap { it.list }.distinctBy { it.url }
        return AnimesPage(rows.map { it.toSAnime() }, response.hasNext)
    }

    private suspend fun load(url: String): LoadResponse? {
        loaded[url]?.let { return it }
        // The same rule as the search: a provider that throws is not a provider with no episodes,
        // and an empty page said the wrong one of the two.
        val response = try {
            provider.load(url)
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "${provider.name}: load failed" }
            throw e
        } ?: return null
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

    /** Every season number the provider states, with the one it leaves unstated counted as season one. */
    private fun LoadResponse.seasons(): Set<Int> {
        if (this !is AnimeLoadResponse) return emptySet()
        return episodes.values.flatten().map { it.season ?: 1 }.toSet()
    }

    /** The audio variants the provider keeps lists for, in the names his app uses. */
    private fun LoadResponse.variants(): Set<String> {
        if (this !is AnimeLoadResponse) return emptySet()
        return episodes.keys.mapNotNull { status ->
            when (status) {
                DubStatus.Dubbed -> VARIANT_DUB
                DubStatus.Subbed -> VARIANT_SUB
                else -> null
            }
        }.toSet()
    }

    /**
     * The episodes of one entry: only the season and the audio variant that entry stands for, each
     * with its own number and its own day, in the provider's own order.
     */
    private fun LoadResponse.toSEpisodes(season: Int?, variant: String?): List<SEpisode> {
        val chosen = when (this) {
            is AnimeLoadResponse ->
                episodes
                    .filterKeys { status ->
                        variant == null ||
                            when (variant) {
                                VARIANT_DUB -> status == DubStatus.Dubbed
                                VARIANT_SUB -> status == DubStatus.Subbed
                                else -> true
                            }
                    }
                    .values.flatten()
            is TvSeriesLoadResponse -> episodes
            is MovieLoadResponse -> singleStream(dataUrl)
            is LiveStreamLoadResponse -> singleStream(dataUrl)
            else -> emptyList()
        }

        return chosen
            .filter { it.data.isNotBlank() }
            .filter { episode -> season == null || (episode.season ?: 1) == season }
            .distinctBy { it.data }
            .sortedWith(compareBy({ it.season ?: 1 }, { it.episode ?: Int.MAX_VALUE }))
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

    /**
     * The row's name: the quality first, then what the link calls itself.
     *
     * Every row in the server sheet used to read «المزوّد - stmruby», so four qualities of the same
     * episode were four identical rows. The quality is what tells them apart, and it is what he picks
     * by.
     */
    private fun ExtractorLink.qualityLabel(): String? = quality.takeIf { it > 0 }?.let { "${it}p" }

    private fun ExtractorLink.toVideo(subtitles: List<Track>): Video {
        val headerBuilder = Headers.Builder()
        headers.forEach { (headerName, value) -> headerBuilder.add(headerName, value) }
        if (referer.isNotBlank() && headers.keys.none { it.equals("referer", ignoreCase = true) }) {
            headerBuilder.add("Referer", referer)
        }

        return Video(
            videoUrl = url,
            videoTitle = listOfNotNull(qualityLabel(), name.takeIf { it.isNotBlank() }).joinToString(" · "),
            resolution = quality.takeIf { it > 0 },
            headers = headerBuilder.build(),
            subtitleTracks = subtitles,
            // The library's own type is the hint the player and the cast read, and it was thrown
            // away here: an HLS or DASH link whose address does not end in .m3u8/.mpd was handed on
            // as a plain file and failed to open. Carried in the memo, which is the field the model
            // already has for data like this - adding a property to Video would change the
            // constructor every installed extension is built against. Only the two manifests are
            // carried: the plain type says "video/mp4" whatever the file really is.
            memo = if (type == ExtractorLinkType.M3U8 || type == ExtractorLinkType.DASH) {
                // The library's own getter, called as a function: it is not a Kotlin property
                // there, so `.mimeType` does not resolve.
                buildJsonObject { put(MIME_TYPE_KEY, type.getMimeType()) }
            } else {
                // The constructor's own default, spelled the way this module's serialization
                // version has it: JsonObject.EMPTY is not in the one the CloudStream library brings.
                JsonObject(emptyMap())
            },
        )
    }

    /**
     * What one of this provider's entries stands for: the provider's own url, and - when the series
     * has more than one - the season and the audio variant the page opened.
     *
     * It lives in the url because that is the only thing the app stores per entry; a season entry is
     * the same provider record seen through one season.
     */
    private data class EntryRef(val url: String, val season: Int? = null, val variant: String? = null) {
        fun encode(): String {
            val marker = listOfNotNull(
                season?.let { "season=$it" },
                variant?.let { "audio=$it" },
            )
            return if (marker.isEmpty()) url else url + MARK + marker.joinToString("&")
        }

        companion object {
            fun of(raw: String): EntryRef {
                val at = raw.lastIndexOf(MARK)
                if (at < 0) return EntryRef(raw)
                val url = raw.substring(0, at)
                val query = raw.substring(at + MARK.length)
                val season = query.split('&')
                    .firstOrNull { it.startsWith("season=") }
                    ?.removePrefix("season=")
                    ?.toIntOrNull()
                val variant = query.split('&')
                    .firstOrNull { it.startsWith("audio=") }
                    ?.removePrefix("audio=")
                return EntryRef(url, season, variant)
            }
        }
    }

    private companion object {
        const val MAX_LOADED = 32
        const val VARIANT_DUB = "DUB"
        const val VARIANT_SUB = "SUB"
        const val MARK = "#cs"

        /**
         * Where a link's own type is written in the video's memo. The app reads it back through
         * `declaredMimeType()`; the two names are one contract.
         */
        const val MIME_TYPE_KEY = "aniyomi:mimeType"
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
