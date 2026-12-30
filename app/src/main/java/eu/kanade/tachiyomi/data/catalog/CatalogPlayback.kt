package eu.kanade.tachiyomi.data.catalog

import android.content.Context
import eu.kanade.domain.entries.anime.model.toDomainAnime
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.animesource.AnimeCatalogueSource
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.ui.main.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import tachiyomi.domain.entries.anime.interactor.NetworkToLocalAnime
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.repository.EpisodeRepository
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.Locale
import kotlin.math.abs

/**
 * Playing an episode of a catalogue entry, without asking him anything.
 *
 * A catalogue entry is a tracker record, so it has no servers of its own. This is the shape
 * CloudStream plays with, brought over: the search fans out across every extension he has (the way
 * CloudStream's search page does), the answers are ranked so the entry that really is this title
 * comes first, and then each one in turn is asked for the episode's servers and videos until one of
 * them hands back something playable. The first that plays wins; the rest are the fallback the
 * player would otherwise make him pick by hand.
 */
object CatalogPlayback {

    private const val SEARCH_TIMEOUT_MS = 8_000L
    private const val DETAIL_TIMEOUT_MS = 15_000L
    private const val MAX_CANDIDATES = 8
    private const val MAX_HOSTERS = 4

    sealed interface Result {
        data object Started : Result
        data object NoExtension : Result
        data object NoEpisode : Result
        data object NoVideo : Result
    }

    private data class Candidate(
        val source: AnimeCatalogueSource,
        val anime: SAnime,
    )

    private data class Resolved(
        val anime: SAnime,
        val episodes: List<SEpisode>,
        val number: Int,
        val hosters: List<Hoster>,
        val video: Video,
        val hosterIndex: Int,
        val videoIndex: Int,
    )

    suspend fun play(
        context: Context,
        item: CatalogItem,
        episodeNumber: Int,
        externalPlayer: Boolean,
    ): Result = withContext(Dispatchers.IO) {
        val candidates = candidates(item.title)
        if (candidates.isEmpty()) return@withContext Result.NoExtension

        var sawEpisode = false
        for (candidate in candidates) {
            val resolved = resolve(candidate, episodeNumber) ?: continue
            sawEpisode = true
            if (start(context, candidate, resolved, externalPlayer)) {
                return@withContext Result.Started
            }
        }

        if (sawEpisode) Result.NoVideo else Result.NoEpisode
    }

    /**
     * Every extension that has this title, the closest name first.
     *
     * The same fan-out the search screen does, with one extra pass: an entry whose name is exactly
     * this title outranks one that merely contains it, so a play does not land on a spin-off.
     */
    private suspend fun candidates(title: String): List<Candidate> = withContext(Dispatchers.IO) {
        val wanted = normalize(title)
        val sources = enabledSources()
        val found = sources.mapNotNull { source ->
            val page = withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
                runCatching { source.getSearchAnime(1, title, source.getFilterList()) }.getOrNull()
            } ?: return@mapNotNull null
            page.animes.firstOrNull { normalize(it.title) == wanted }?.let { Candidate(source, it) }
                ?: page.animes.firstOrNull()?.let { Candidate(source, it) }
        }

        found.sortedBy { candidate ->
            when {
                normalize(candidate.anime.title) == wanted -> 0
                normalize(candidate.anime.title).startsWith(wanted) -> 1
                else -> 2
            }
        }.take(MAX_CANDIDATES)
    }

    /** The episode's servers and videos, from the first extension that can serve them. */
    private suspend fun resolve(candidate: Candidate, number: Int): Resolved? {
        val detailed = withTimeoutOrNull(DETAIL_TIMEOUT_MS) {
            runCatching { candidate.source.getAnimeDetails(candidate.anime) }.getOrNull()
        } ?: candidate.anime

        val episodes = withTimeoutOrNull(DETAIL_TIMEOUT_MS) {
            runCatching { candidate.source.getEpisodeList(detailed) }.getOrNull()
        } ?: return null
        if (episodes.isEmpty()) return null

        val target = episodes.firstOrNull { abs(it.episode_number.toDouble() - number) < 0.01 }
            ?: episodes.getOrNull(number - 1)
            ?: return null

        val hosters = withTimeoutOrNull(DETAIL_TIMEOUT_MS) {
            runCatching { candidate.source.getHosterList(target) }.getOrNull()
        }.orEmpty()
        if (hosters.isEmpty()) return null

        for (hosterIndex in hosters.indices.take(MAX_HOSTERS)) {
            val videos = withTimeoutOrNull(DETAIL_TIMEOUT_MS) {
                runCatching { candidate.source.getVideoList(hosters[hosterIndex]) }.getOrNull()
            }.orEmpty()
            val playable = videos.withIndex()
                .filter { it.value.videoUrl.isNotBlank() }
                .sortedByDescending { it.value.resolution ?: 0 }
                .firstOrNull()
                ?: continue

            return Resolved(
                anime = detailed,
                episodes = episodes,
                number = target.episode_number.toInt().takeIf { it > 0 } ?: number,
                hosters = hosters,
                video = playable.value,
                hosterIndex = hosterIndex,
                videoIndex = playable.index,
            )
        }

        return null
    }

    /**
     * Puts the entry and its episodes in the database, the way opening it from the extension would,
     * and starts the player on the episode and the video that were already found.
     */
    private suspend fun start(
        context: Context,
        candidate: Candidate,
        resolved: Resolved,
        externalPlayer: Boolean,
    ): Boolean {
        val networkToLocalAnime = Injekt.get<NetworkToLocalAnime>()
        val episodeRepository = Injekt.get<EpisodeRepository>()

        val anime = runCatching {
            networkToLocalAnime.await(resolved.anime.toDomainAnime(candidate.source.id))
        }.getOrNull() ?: return false

        val existing = episodeRepository.getEpisodeByAnimeId(anime.id)
        val target = existing.firstOrNull { matches(it.episodeNumber, resolved.number) }
            ?: insertEpisodes(episodeRepository, anime.id, resolved.episodes)
                .firstOrNull { matches(it.episodeNumber, resolved.number) }
            ?: return false

        MainActivity.startPlayerActivity(
            context = context,
            animeId = anime.id,
            episodeId = target.id,
            extPlayer = externalPlayer,
            sourceId = candidate.source.id,
            video = resolved.video,
            hosterIndex = resolved.hosterIndex,
            videoIndex = resolved.videoIndex,
            hosterList = resolved.hosters,
        )
        return true
    }

    private suspend fun insertEpisodes(
        repository: EpisodeRepository,
        animeId: Long,
        episodes: List<SEpisode>,
    ): List<Episode> {
        val now = System.currentTimeMillis()
        val toAdd = episodes.mapIndexed { index, episode ->
            Episode.create().copy(
                animeId = animeId,
                url = episode.url,
                name = episode.name,
                episodeNumber = episode.episode_number.toDouble(),
                dateUpload = episode.date_upload,
                dateFetch = now + (episodes.size - index),
                sourceOrder = index.toLong(),
                summary = episode.summary,
                previewUrl = episode.preview_url,
            )
        }
        return runCatching { repository.addAllEpisodes(toAdd) }.getOrDefault(emptyList())
    }

    private fun matches(episodeNumber: Double, wanted: Int): Boolean =
        abs(episodeNumber - wanted) < 0.01

    /** Names are compared without case, punctuation or spacing, so a title matches itself. */
    private fun normalize(value: String): String = value
        .lowercase(Locale.ROOT)
        .replace(PUNCTUATION, " ")
        .replace(SPACES, " ")
        .trim()

    private val PUNCTUATION = Regex("[^\\p{L}\\p{N}]+")
    private val SPACES = Regex("\\s+")

    private fun enabledSources(): List<AnimeCatalogueSource> {
        val preferences = Injekt.get<SourcePreferences>()
        val languages = preferences.enabledLanguages().get()
        val disabled = preferences.disabledAnimeSources().get()
        return Injekt.get<AnimeSourceManager>().getAll()
            .filterIsInstance<AnimeCatalogueSource>()
            .filter { it.lang in languages && "${it.id}" !in disabled }
    }
}
