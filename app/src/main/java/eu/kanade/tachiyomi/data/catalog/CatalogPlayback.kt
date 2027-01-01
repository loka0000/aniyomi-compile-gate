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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
 * CloudStream's search page does, all at once rather than one after another), the answers are ranked
 * so the entry that really is this title comes first, and then each one in turn is asked for the
 * episode's servers and videos until one of them hands back something playable.
 *
 * The whole search runs against one deadline: a press always ends, with a play or with the reason it
 * could not, and never sits on a spinner because one extension never answered.
 */
object CatalogPlayback {

    private const val SEARCH_TIMEOUT_MS = 8_000L
    private const val DETAIL_TIMEOUT_MS = 15_000L

    /** How long a press may spend looking before it says it could not find anything in time. */
    private const val PLAY_DEADLINE_MS = 90_000L

    private const val MAX_CANDIDATES = 8
    private const val MAX_HOSTERS = 4

    sealed interface Result {
        data object Started : Result
        data object NoExtension : Result
        data object NoEpisode : Result
        data object NoServer : Result
        data object NoVideo : Result
        data object TookTooLong : Result

        /** More than one episode carries this number and nothing says which season it belongs to. */
        data object SeasonUnclear : Result
    }

    private data class Candidate(
        val source: AnimeCatalogueSource,
        val anime: SAnime,
    )

    private data class Resolved(
        val anime: SAnime,
        val episodes: List<SEpisode>,
        val number: Int,
        /** The row the season picked, by its own address: the local row is matched on it, not the
         *  number alone, which is the same in every season. */
        val episodeUrl: String,
        val hosters: List<Hoster>,
        val video: Video,
        val hosterIndex: Int,
        val videoIndex: Int,
    )

    /** What one extension said when it was asked for the episode. */
    private sealed interface Attempt {
        data class Ready(val resolved: Resolved) : Attempt
        data object NoEpisode : Attempt
        data object NoServer : Attempt
        data object NoVideo : Attempt

        /** This extension's list holds more than one episode with that number, and none of them
         *  says which season it is: playing one of them would be a guess. */
        data object SeasonUnclear : Attempt
    }

    /** What the search found, or why it found nothing. */
    private sealed interface Lookup {
        data class Found(val candidate: Candidate, val resolved: Resolved) : Lookup
        data class None(val reason: Result) : Lookup
        data object TimedOut : Lookup
    }

    suspend fun play(
        context: Context,
        item: CatalogItem,
        episodeNumber: Int,
        episodeSeason: Int? = null,
        /** The episode's place in the detail's list, for a list that numbers a series straight through. */
        episodeRunningNumber: Int? = null,
        externalPlayer: Boolean,
    ): Result {
        // One deadline for the whole search. Starting the player is outside it, so a slow extension
        // can cost the press its time but can never cancel the play it was about to hand over.
        val lookup = withTimeoutOrNull(PLAY_DEADLINE_MS) {
            find(item.title, episodeNumber, episodeSeason, episodeRunningNumber)
        }
            ?: Lookup.TimedOut

        return when (lookup) {
            is Lookup.None -> lookup.reason
            Lookup.TimedOut -> Result.TookTooLong
            is Lookup.Found -> {
                if (start(context, lookup.candidate, lookup.resolved, externalPlayer)) {
                    Result.Started
                } else {
                    Result.NoVideo
                }
            }
        }
    }

    private suspend fun find(title: String, number: Int, season: Int?, runningNumber: Int?): Lookup {
        val candidates = candidates(title)
        if (candidates.isEmpty()) return Lookup.None(Result.NoExtension)

        // The reason reported is the most useful one any extension gave: servers but no playable
        // video beats servers that answered nothing, which beats an extension without the episode.
        var reason: Result = Result.NoEpisode
        for (candidate in candidates) {
            when (val attempt = resolve(candidate, number, season, runningNumber)) {
                is Attempt.Ready -> return Lookup.Found(candidate, attempt.resolved)
                Attempt.NoEpisode -> Unit
                Attempt.SeasonUnclear -> if (reason == Result.NoEpisode) reason = Result.SeasonUnclear
                Attempt.NoServer -> if (reason == Result.NoEpisode || reason == Result.SeasonUnclear) {
                    reason = Result.NoServer
                }
                Attempt.NoVideo -> reason = Result.NoVideo
            }
        }
        return Lookup.None(reason)
    }

    /**
     * Every extension that has this title, the closest name first.
     *
     * All of them are asked at once, the same way the plays row asks them: one extension that never
     * answers costs the press its own timeout, not its turn in a queue.
     */
    private suspend fun candidates(title: String): List<Candidate> = withContext(Dispatchers.IO) {
        val wanted = normalize(title)
        // The tracker's title carries what an extension's search does not look for: a year in
        // brackets, the season, the «الفيلم» or «الموسم» word. Both forms are asked, the clean one
        // first, and the answers are ranked against the tracker's own title.
        val queries = listOf(searchTitle(title), title).map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
        val sources = enabledSources()

        val found = coroutineScope {
            sources.map { source ->
                async {
                    val answers = queries.mapNotNull { query ->
                        withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
                            runCatching { source.getSearchAnime(1, query, source.getFilterList()) }.getOrNull()
                        }?.animes.orEmpty()
                    }.flatten()
                    // Only an answer that is this title. Taking the first answer whatever it was let
                    // an extension that ignores the query and hands back its front page win, and the
                    // episode was then played from that stranger: press episode 5, get episode 5 of
                    // something else.
                    answers.filter { isThisTitle(wanted, it.title) }
                        .minByOrNull { distance(wanted, it.title) }
                        ?.let { Candidate(source, it) }
                }
            }.awaitAll().filterNotNull()
        }

        found.sortedBy { candidate ->
            when {
                normalize(candidate.anime.title) == wanted -> 0
                normalize(candidate.anime.title).startsWith(wanted) -> 1
                else -> 2
            }
        }.take(MAX_CANDIDATES)
    }

    /**
     * Whether an answer's title is the one that was searched for.
     *
     * Exact, or one of the two begins with the other: a tracker writes «اسم العمل» and an extension
     * may carry «اسم العمل الموسم الثاني», which is the same series. Anything looser lets a source
     * that answers its own front page through, and a press then plays a different series' episode.
     */
    private fun isThisTitle(wanted: String, answer: String): Boolean {
        val other = normalize(answer)
        if (other.isEmpty()) return false
        if (other == wanted) return true
        if (wanted.length < 4 || other.length < 4) return false
        return other.startsWith(wanted) || wanted.startsWith(other)
    }

    /** How far an answer's title is from the one searched for, for ranking the ones that match. */
    private fun distance(wanted: String, answer: String): Int {
        val other = normalize(answer)
        return if (other == wanted) 0 else kotlin.math.abs(other.length - wanted.length) + 1
    }

    /**
     * The season an episode's own name states, or null when it states none.
     *
     * Only what is written in the name: «S2E5», «Season 2», «2x05». Reading it anywhere else would
     * be the same guess this replaces.
     */
    private fun seasonInName(name: String): Int? {
        for (pattern in SEASON_IN_NAME) {
            pattern.find(name)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        }
        return null
    }

    private val SEASON_IN_NAME = listOf(
        Regex("""(?i)\bS(\d{1,2})\s*[.\-_ ]?E\d{1,4}\b"""),
        Regex("""(?i)\bseason\s*(\d{1,2})\b"""),
        Regex("""\b(\d{1,2})x\d{1,4}\b"""),
    )

    /** The episode's servers and videos, from this extension. */
    private suspend fun resolve(
        candidate: Candidate,
        number: Int,
        season: Int?,
        runningNumber: Int?,
    ): Attempt {
        val detailed = withTimeoutOrNull(DETAIL_TIMEOUT_MS) {
            runCatching { candidate.source.getAnimeDetails(candidate.anime) }.getOrNull()
        } ?: candidate.anime

        val episodes = withTimeoutOrNull(DETAIL_TIMEOUT_MS) {
            runCatching { candidate.source.getEpisodeList(detailed) }.getOrNull()
        } ?: return Attempt.NoEpisode
        if (episodes.isEmpty()) return Attempt.NoEpisode

        // The episode with that number, not the row in that place: an episode list can run newest
        // first, and reading it by position handed him a different episode than the one he pressed.
        //
        // Several seasons of one series all number their episodes from one, so the number alone can
        // land on another season's episode. Which row is the right one is read from the row's own
        // name where it says so («S2E5», «Season 2», «2x05»); when it does not, a number that only
        // one episode carries is that episode, and a number several carry is reported instead of
        // played - the count of how many rows carry it said nothing about which season came first,
        // and every way of guessing it played a different episode than the one he pressed.
        val sameNumber = episodes.filter { abs(it.episode_number.toDouble() - number) < 0.01 }
        // Whether this extension lists the whole series as one run of numbers. Its own order says so:
        // a continuous list counts 1, 2, 3 … straight through, while a list that starts again at one
        // for every season does not. Only then is a running number the row's own number.
        val continuous = episodes.withIndex().all { (index, row) ->
            abs(row.episode_number.toDouble() - (index + 1)) < 0.01
        }
        // The row of a continuous list that is this episode: «season two, episode five» of a series
        // numbered straight through is that list's episode seventeen, and the row carrying five there
        // is season one's fifth.
        val running = runningNumber
            ?.takeIf { continuous && season != null && it != number }
            ?.let { place -> episodes.firstOrNull { abs(it.episode_number.toDouble() - place) < 0.01 } }
        val named = if (season != null) {
            sameNumber.firstOrNull { seasonInName(it.name) == season }
        } else {
            null
        }
        val target = when {
            // A row that states the season in its own name is that season's, whatever the list does.
            named != null -> named
            running != null -> running
            sameNumber.size == 1 -> sameNumber.first()
            sameNumber.isNotEmpty() -> return Attempt.SeasonUnclear
            else -> episodes.minByOrNull { abs(it.episode_number.toDouble() - number) }
                ?.takeIf { abs(it.episode_number.toDouble() - number) <= 0.51 }
                ?: return Attempt.NoEpisode
        }

        val hosters = withTimeoutOrNull(DETAIL_TIMEOUT_MS) {
            runCatching { candidate.source.getHosterList(target) }.getOrNull()
        }.orEmpty()
        if (hosters.isEmpty()) return Attempt.NoServer

        var answeredWithVideos = false
        for (hosterIndex in hosters.indices.take(MAX_HOSTERS)) {
            val videos = withTimeoutOrNull(DETAIL_TIMEOUT_MS) {
                runCatching { candidate.source.getVideoList(hosters[hosterIndex]) }.getOrNull()
            }.orEmpty()
            if (videos.isNotEmpty()) answeredWithVideos = true

            val playable = videos.withIndex()
                .filter { it.value.videoUrl.isNotBlank() }
                .sortedByDescending { it.value.resolution ?: 0 }
                .firstOrNull()
                ?: continue

            return Attempt.Ready(
                Resolved(
                    anime = detailed,
                    episodes = episodes,
                    number = target.episode_number.toInt().takeIf { it > 0 } ?: number,
                    episodeUrl = target.url,
                    hosters = hosters,
                    video = playable.value,
                    hosterIndex = hosterIndex,
                    videoIndex = playable.index,
                ),
            )
        }

        return if (answeredWithVideos) Attempt.NoVideo else Attempt.NoServer
    }

    /**
     * Puts the entry in the database the way opening it from the extension would, and starts the
     * player on the episode and the video that were already found.
     *
     * Episodes are added only when this entry has none at all, or only for the episodes whose url is
     * not already there: a series he already opened keeps the episode rows it has, and a second full
     * set of rows is never written beside the first.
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
        val target = if (existing.isEmpty()) {
            insertEpisodes(episodeRepository, anime.id, resolved.episodes).rowFor(resolved)
        } else {
            existing.rowFor(resolved)
                ?: run {
                    val knownUrls = existing.map { it.url }.toSet()
                    val missing = resolved.episodes.filterNot { it.url in knownUrls }
                    if (missing.isEmpty()) {
                        null
                    } else {
                        (existing + insertEpisodes(episodeRepository, anime.id, missing)).rowFor(resolved)
                    }
                }
        } ?: return false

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

    /**
     * The local row for the episode this cast resolved.
     *
     * Its own address first: the season picked the stream, and matching the row on the number alone
     * put a two-season series' stream under season one's row - the progress was saved on S1E5, «next»
     * went to S1E6, and S1E5 could be marked watched. The number is the fallback for an extension
     * whose episode addresses change between calls.
     */
    private fun List<Episode>.rowFor(resolved: Resolved): Episode? =
        firstOrNull { resolved.episodeUrl.isNotBlank() && it.url == resolved.episodeUrl }
            ?: firstOrNull { matches(it.episodeNumber, resolved.number) }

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
            .filterNot { CatalogSource.isCatalog(it.id) }
            .filterIsInstance<AnimeCatalogueSource>()
            .filter { it.lang in languages && "${it.id}" !in disabled }
    }

    /**
     * The title as an extension's search wants it: the year and the season words taken off.
     *
     * A tracker writes «اسم العمل (2024)» or «اسم العمل Season 2»; an extension indexes the name
     * alone, and asked for the whole string it answers nothing.
     */
    private fun searchTitle(title: String): String {
        var clean = title
        clean = clean.replace(Regex("""\s*[\(\[]\s*(19|20)\d{2}\s*[\)\]]\s*"""), " ")
        clean = clean.replace(Regex("""\s*[-–]\s*(19|20)\d{2}\s*$"""), " ")
        clean = clean.replace(Regex("""(?i)\s*(season|part|الموسم|الجزء)\s*\d+\s*$"""), " ")
        return clean.replace(Regex("""\s+"""), " ").trim().ifBlank { title }
    }
}
