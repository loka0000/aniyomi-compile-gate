package eu.kanade.tachiyomi.data.anime

import eu.kanade.tachiyomi.data.track.seasonInTitle
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.track.anime.model.AnimeTrack
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The seasons and the parts of a series as the trackers that know them describe them.
 *
 * A series is not one block of episodes: it is seasons, and a season is often more than one part -
 * two cours that aired apart, each with its own episode count, its own start and, while it is
 * running, its own next episode. AniList and MyAnimeList carry that shape as separate entries tied
 * to each other by sequels and precursors, and this reads it from there.
 *
 * The parts are read from the tracker the series is already tracked on. A series that is only
 * linked on TMDB is looked up by its own name on AniList, which is the same search the tracking
 * screen uses, and TMDB stays the source for anything neither of them has.
 *
 * Nothing here is written to the database, and nothing here is a guess: a part is a part because a
 * tracker says it is, and a series with nothing to say leaves the strip exactly as it was.
 */
object AnimeParts {

    private const val ANILIST_URL = "https://graphql.anilist.co"
    private const val SHIKIMORI_URL = "https://shikimori.one/api"
    private const val KITSU_URL = "https://kitsu.io/api/edge"
    private const val BANGUMI_URL = "https://api.bgm.tv/v0"
    private const val SIMKL_URL = "https://api.simkl.com"
    private const val TMDB_URL = "https://api.themoviedb.org/3"

    /** Shikimori answers with a path; the poster itself lives on the same host. */
    private const val SHIKIMORI_IMAGE = "https://shikimori.one"

    /** Simkl answers with the poster's id alone, and the file sits under this prefix. */
    private const val SIMKL_POSTERS = "https://simkl.in/posters/"

    /** Simkl answers to the client the app already ships with, the same one its own tracker uses. */
    private val simklKey: String get() = eu.kanade.tachiyomi.data.track.simkl.SimklApi.CLIENT_ID

    /** How long one answer is kept: a running part changes its next episode, not its shape. */
    private const val KEEP_MS = 6 * 60 * 60 * 1000L

    /** How long an answer whose extra pass failed is kept: minutes, so the next open asks again. */
    private const val ENRICH_RETRY_MS = 5 * 60 * 1000L

    /** The most entries one chain is followed through, so a long series cannot become a loop. */
    private const val MAX_ENTRIES = 24

    /** How long one answer waits for AniList before it is dropped: the screen never waits on it. */
    private const val TIMEOUT_SECONDS = 8L

    /** How long every linked service is given together before the block is whatever arrived. */
    private const val ANSWERS_DEADLINE_MS = 20_000L

    /** How many neighbours of the series are read at once: a burst is throttled, a queue is slow. */
    private const val NEIGHBOURS_AT_ONCE = 3

    /** The most series kept at once: a season's shape does not change, and a session visits few. */
    private const val MAX_SERIES = 50

    enum class State { FINISHED, AIRING, NOT_YET, UNKNOWN }

    /** One part of a series: a cour, or a whole season that was not split. */
    data class Part(
        val title: String,
        val episodes: Int?,
        val state: State,
        /** The day the part starts, as yyyy-mm-dd, or null when the tracker gives no date. */
        val startDate: String?,
        /** The next episode that has not aired yet, and the day it lands. */
        val nextEpisode: Int?,
        val nextAirDate: String?,
        /**
         * The moment that day's episode lands, when the catalogue states one.
         *
         * [nextAirDate] is the day string every line and dialog draws, and the truncation to a day used
         * to be all that survived: an AniList entry whose episode was 31 hours out counted whole days
         * on the season line and exact hours on the card above it, two answers on one screen. The
         * moment is carried beside the day string rather than inside it, because the day string is
         * compared and formatted as a day in a dozen places.
         */
        val nextAirMillis: Long? = null,
        /** What makes two parts belong to one season: the tracker's own season and year. */
        val seasonKey: String,
        /**
         * The catalogue's own id for the entry this part came from, so the guide can tell which line of a
         * chain is the one he ticked without going by the title - MAL spells the same entry in romaji on
         * the entry and in English in the search row, so a title comparison never matched there.
         */
        val remoteId: Long? = null,
        /** What it is: a part of the series, a film, an OVA, a special or an ONA. */
        val kind: String = "part",
        /**
         * Which part of its season this is, when the catalogue says so: «Part 2» is two whether or
         * not the part before it is known. Null when the title does not name a part, and then the
         * line numbers the parts by the order they come in.
         */
        val partNumber: Int? = null,
        /**
         * How many episodes of this part have aired, when the catalogue dated them one by one.
         *
         * A season that was aired as two cours has no other way to say it: the second cour's episode
         * numbers run on from the first one's, so a count worked out from the next episode would be
         * the number of the whole season rather than of the cour.
         */
        val aired: Int? = null,
    )

    /**
     * What the trackers said: the seasons, and whether the series was found by its name rather than
     * from a link - a name search can land on a series that is not the one on screen.
     */
    data class Answer(
        val seasons: List<Season>,
        val approximate: Boolean = false,
        /**
         * The catalogue this answer came from, as AnimeParts names it («mal», «shikimori», …).
         *
         * The answer is the fullest one of the linked services, and the caller has to know which
         * service's entries these are: MAL, Shikimori and Simkl all number their entries from small
         * integers, so the ids alone cannot tell a chain part from a linked entry on another service.
         */
        val service: String? = null,
        /**
         * True when some entry behind this answer could not be read.
         *
         * A chain cut by failed reads looks exactly like a short series, and the difference matters:
         * it is not kept in the six hour cache and not written to the guide, because a later tap
         * with the catalogue answering would then never be asked.
         */
        val partial: Boolean = false,
    )

    /** A season: one or more parts, in the order they aired. */
    data class Season(val number: Int, val parts: List<Part>) {
        val episodes: Int? get() = parts.mapNotNull { it.episodes }.takeIf { it.isNotEmpty() }?.sum()
    }

    /**
     * A kept answer, and how long it is good for.
     *
     * A complete answer lives the six hours. An answer whose extra pass failed - the AniList lookup
     * that dates MAL's next episode - is kept for a few minutes instead: it is still a good answer and
     * must not be marked partial, but six hours of «no next episode» because one request timed out is
     * how the same missing date came back to him more than once.
     */
    private data class Cached(val at: Long, val answer: Answer, val ttl: Long = KEEP_MS)

    private val cache = object : LinkedHashMap<String, Cached>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Cached>): Boolean =
            size > MAX_SERIES
    }

    /** A linked service, and the entry it holds for the series. */
    data class Linked(val source: String, val remoteId: Long)

    /**
     * Every catalogue the guide asks, in the order its blocks are drawn.
     *
     * All seven, every time: each is searched on its own public catalogue, so a service he is not
     * signed into answers just the same. TMDB is here too and is the one that needs a key before it
     * can be asked - the guide says so instead of leaving it out.
     */
    val GUIDE_SERVICES = listOf("mal", "anilist", "kitsu", "shikimori", "bangumi", "simkl", "tmdb")

    /**
     * The guide's own name for a tracker, or null for a service with no catalogue to read.
     *
     * One place for this map: the tracking sheet, the series page and the strip each carried their
     * own copy of the tracker ids, and a service added to one of them was missing from the others.
     */
    fun keyOf(trackerId: Long): String? = when (trackerId) {
        1L -> "mal"
        2L -> "anilist"
        3L -> "kitsu"
        4L -> "shikimori"
        5L -> "bangumi"
        101L -> "simkl"
        else -> null
    }

    /** Every service linked to this series that can answer with its parts, and its own entry. */
    fun linked(tracks: List<AnimeTrack>): List<Linked> = tracks
        .mapNotNull { track ->
            val source = keyOf(track.trackerId) ?: return@mapNotNull null
            track.remoteId.takeIf { it > 0L }?.let { Linked(source, it) }
        }
        .distinctBy { it.source }

    /**
     * Every linked service asked at once, and the fullest answer so far handed to [onAnswer] the
     * moment it lands.
     *
     * It used to be one service after another, each with its own eight second timeout: six linked
     * services could hold the block blank for a minute while the first one hung. One deadline now
     * covers the whole read, the first answer that arrives is drawn, and a fuller one replaces it -
     * a slow or dead service costs the screen nothing.
     */
    suspend fun answers(
        tracks: List<AnimeTrack>,
        title: String,
        deadlineMs: Long = ANSWERS_DEADLINE_MS,
        onAnswer: (suspend (Answer) -> Unit)? = null,
    ): Answer {
        val services = linked(tracks)
        // A series linked nowhere is looked up by its own name, which is the same guess the strip
        // has always made: there is nothing to run beside it.
        if (services.isEmpty()) {
            // The same deadline the linked services get below. This path had none at all, and the
            // chain AniList is walked through reads its neighbours one request at a time, so an
            // untracked series' strip could hang on it with nothing bounding the wait.
            // A read that never came back is not a series with no parts: marked, so the strip says
            // so and the retry fires.
            val only = withTimeoutOrNull(deadlineMs) { seasons("anilist", null, title) }
                ?.copy(service = "anilist")
                ?: Answer(emptyList(), partial = true)
            onAnswer?.invoke(only)
            return only
        }
        val deadline = System.currentTimeMillis() + deadlineMs
        var best = Answer(emptyList())
        // Whether the caller has been told anything yet: the tail below can reach the same answer
        // the watcher already delivered, and saying it twice breaks the one-call-per-change rule.
        var delivered = false
        // How many services were asked and answered nothing: counted here, because a wholly failed
        // read is indistinguishable from a series no catalogue knows.
        val missed = java.util.concurrent.atomic.AtomicInteger()
        coroutineScope {
            val inbox = Channel<Answer>(Channel.UNLIMITED)
            val jobs = services.map { service ->
                launch {
                    val left = deadline - System.currentTimeMillis()
                    val answer = if (left > 0L) {
                        withTimeoutOrNull(left) { seasons(service.source, service.remoteId, title) }
                            ?.copy(service = service.source)
                    } else {
                        null
                    }
                    if (answer == null) missed.incrementAndGet() else inbox.send(answer)
                }
            }
            val watcher = launch {
                for (answer in inbox) {
                    if (saysMore(answer, best)) {
                        best = answer
                        delivered = true
                        onAnswer?.invoke(answer)
                    }
                }
            }
            jobs.forEach { it.join() }
            inbox.close()
            watcher.join()
        }
        // Nothing at all came back and something was asked: that is a cut read, not an empty series.
        if (best.seasons.isEmpty() && missed.get() > 0) {
            best = Answer(emptyList(), partial = true)
            // Said out loud, the same way the single-service path says it: the caller keeps its own
            // copy of the answer, and without this it stayed on the initial empty one - no note, and
            // no retry, which is the case this flag exists for. Once only: an answer the watcher
            // already delivered is the caller's.
            if (!delivered) onAnswer?.invoke(best)
        }
        return best
    }

    /**
     * Each linked service's own answer, by tracker id.
     *
     * [answers] keeps the single fullest answer, which is right for a block about the series and wrong
     * for the tracking sheet: every other service's chain was read and then thrown away, so the boxes
     * under those services had nothing to open on. Nothing is merged here - a service's answer is its
     * own, and the caller draws each one where it belongs.
     *
     * A service that did not answer inside the deadline is marked partial rather than left out, so its
     * box can say the read was cut instead of looking like a service with no seasons.
     */
    suspend fun answersByService(
        tracks: List<AnimeTrack>,
        title: String,
        deadlineMs: Long = ANSWERS_DEADLINE_MS,
        onAnswer: (suspend (Map<Long, Answer>) -> Unit)? = null,
    ): Map<Long, Answer> {
        val wanted = tracks.mapNotNull { track ->
            val source = keyOf(track.trackerId) ?: return@mapNotNull null
            Triple(track.trackerId, source, track.remoteId.takeIf { it > 0L })
        }
        if (wanted.isEmpty()) return emptyMap()
        val deadline = System.currentTimeMillis() + deadlineMs
        val answers = java.util.concurrent.ConcurrentHashMap<Long, Answer>()
        coroutineScope {
            wanted.map { (trackerId, source, remoteId) ->
                launch {
                    val left = deadline - System.currentTimeMillis()
                    val answer = if (left > 0L) {
                        withTimeoutOrNull(left) { seasons(source, remoteId, title) }
                    } else {
                        null
                    }
                    answers[trackerId] = answer ?: Answer(emptyList(), partial = true)
                    onAnswer?.invoke(answers.toMap())
                }
            }.forEach { it.join() }
        }
        return answers.toMap()
    }

    /** Whether [candidate] knows more of the series than [current]: more parts with a count. */
    private fun saysMore(candidate: Answer, current: Answer): Boolean {
        // The first answer with any shape at all is drawn, even when every count in it is a blank:
        // a line with an ellipsis is still a line, and waiting for a fuller one left the block
        // empty beside a service that had already answered.
        // A partial answer with no seasons is still news: it says the read was cut. Returning only
        // «has seasons» dropped that flag on the floor, so the parts block vanished with no marker
        // and no retry - the marker needs lines and the retry needs partial.
        if (current.seasons.isEmpty()) return candidate.seasons.isNotEmpty() || candidate.partial
        fun parts(answer: Answer) = answer.seasons.sumOf { season -> season.parts.size }
        fun counted(answer: Answer) = answer.seasons.sumOf { season -> season.parts.count { it.episodes != null } }
        // How much the answer says is the number of parts, not the number of parts that happen to
        // carry a count: counting only those let a short answer that counted every one of its parts
        // beat a longer chain with a single uncounted part in it.
        return if (parts(candidate) != parts(current)) {
            parts(candidate) > parts(current)
        } else {
            counted(candidate) > counted(current)
        }
    }

    /**
     * The seasons of this series from [source], or an empty list when there is nothing to say.
     *
     * [source] is "anilist" or "mal" and [remoteId] is the entry on it; a null [remoteId] means the
     * series is not tracked there and is looked up by [title] instead.
     */
    suspend fun seasons(
        source: String,
        remoteId: Long?,
        title: String,
        refresh: Boolean = false,
    ): Answer = readAnswer(source, remoteId, title, refresh, failureAsNull = false) ?: Answer(emptyList())

    /**
     * The same read, with a failure left standing as a failure.
     *
     * Null means the catalogue could not be read at all; an answer with no seasons in it means it was
     * read and had nothing to say. A screen being drawn can treat the two alike, and the guide's
     * confirm cannot: it writes what it read, so it has to know which one it is holding before it
     * decides that an entry has nothing left.
     */
    suspend fun seasonsOrNull(
        source: String,
        remoteId: Long?,
        title: String,
        refresh: Boolean = false,
    ): Answer? = readAnswer(source, remoteId, title, refresh, failureAsNull = true)

    private suspend fun readAnswer(
        source: String,
        remoteId: Long?,
        title: String,
        refresh: Boolean,
        failureAsNull: Boolean,
    ): Answer? {
        val key = "$source|${remoteId ?: title.lowercase().trim()}"
        // A cached answer is good enough for a screen being drawn, and not good enough for a line he
        // just picked: that one is read fresh, so what is stored is what the catalogue says now.
        if (!refresh) {
            synchronized(cache) {
                cache[key]?.let { if (System.currentTimeMillis() - it.at < it.ttl) return it.answer }
            }
        }
        // Every entry that could not be read lands here: the answer is still an answer, but a
        // truncated one, and it must not be cached or written down as if the catalogue had said so.
        val failures = mutableListOf<String>()
        // A pass that only adds detail, and whose failure costs the detail and not the answer. It does
        // not make the answer partial - that would keep the guide from storing a good MAL answer while
        // AniList is down - but it does shorten how long the answer is kept.
        val softFailures = mutableListOf<String>()
        val read = runCatching {
            when (source) {
                "anilist" -> anilistSeasons(remoteId, title, failures)
                "mal" -> malSeasons(remoteId, title, failures, softFailures)
                "shikimori" -> shikimoriSeasons(remoteId, title, failures)
                "kitsu" -> kitsuSeasons(remoteId, title, failures)
                "bangumi" -> bangumiSeasons(remoteId, title, failures)
                "simkl" -> simklSeasons(remoteId, title, failures)
                "tmdb" -> tmdbSeasons(remoteId, title, failures)
                else -> emptyList()
            }
        }.onFailure { logcat(LogPriority.DEBUG, it) { "parts: nothing from $source" } }
        if (read.isFailure && failureAsNull) return null
        val seasons = read.getOrDefault(emptyList())
        // A series that is not linked anywhere is looked up by its name, and a name is a guess.
        val answer = Answer(
            seasons = seasons,
            approximate = remoteId == null && seasons.isNotEmpty(),
            // A read that threw is as cut as a read whose entries failed one by one: with
            // failureAsNull = false the caller gets an empty answer either way, and without this
            // the whole read was reported as a complete «nothing».
            partial = failures.isNotEmpty() || read.isFailure,
        )
        // Only an answer worth having is kept. An empty one used to be kept as well, and then a
        // single slow or throttled lookup answered «nothing» for the next six hours: the guide
        // looked broken because every tap returned the same empty answer without asking again.
        if (seasons.isNotEmpty() && failures.isEmpty()) {
            val ttl = if (softFailures.isEmpty()) KEEP_MS else ENRICH_RETRY_MS
            synchronized(cache) { cache[key] = Cached(System.currentTimeMillis(), answer, ttl) }
        }
        return answer
    }

    /** One entry a tracker offers for a name: what the guide lists before a series is chosen. */
    data class Candidate(
        val id: Long,
        val title: String,
        val episodes: Int?,
        val year: String?,
        /** The poster drawn beside the title, or null when the service gives none. */
        val cover: String? = null,
        /** What the entry is in the service's own words - TV, movie, OVA - or null when it says nothing. */
        val type: String? = null,
        /**
         * What has aired of it, and the day its next episode lands, when the search answer carries them.
         *
         * Filled from the same response the search already paid for, so a row can say what it holds
         * without a second request per row: a ten row search stays one request per service.
         */
        val aired: Int? = null,
        val nextAirDate: String? = null,
        val nextAirMillis: Long? = null,
    )

    /**
     * The entries [source] offers for [query], for the guide he opens from the tracking sheet.
     *
     * Every tracker is searched on its own public catalogue, so a service he has not linked still
     * answers with its parts and its dates; only what the app itself has watched stays out of it.
     */
    suspend fun search(source: String, query: String): List<Candidate> {
        if (query.isBlank()) return emptyList()
        // A failure is thrown, not swallowed: the guide has to tell a service that could not be
        // reached apart from one that answered with nothing, and the two used to look the same.
        return when (source) {
            "anilist" -> anilistCandidates(query)
            "mal" -> malCandidates(query)
            "shikimori" -> shikimoriCandidates(query)
            "kitsu" -> kitsuCandidates(query)
            "bangumi" -> bangumiCandidates(query)
            "simkl" -> simklCandidates(query)
            "tmdb" -> tmdbCandidates(query)
            else -> emptyList()
        }
    }

    private suspend fun anilistCandidates(query: String): List<Candidate> {
        val body = JSONObject()
            .put(
                "query",
                "query(\$q: String) { Page(perPage: 10) { media(search: \$q, type: ANIME) " +
                    "{ id episodes format status nextAiringEpisode { episode airingAt } " +
                    "coverImage { medium } startDate { year } title { romaji english } } } }",
            )
            .put("variables", JSONObject().put("q", query))
            .toString()
        val media = post(body)?.optJSONObject("data")?.optJSONObject("Page")?.optJSONArray("media")
            ?: return emptyList()
        return (0 until media.length()).mapNotNull { index ->
            val item = media.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optLong("id")
            if (id <= 0L) return@mapNotNull null
            val titles = item.optJSONObject("title")
            Candidate(
                id = id,
                title = titles?.optString("english").orEmpty().ifBlank { titles?.optString("romaji").orEmpty() },
                episodes = item.optInt("episodes").takeIf { it > 0 },
                year = item.optJSONObject("startDate")?.optInt("year")?.takeIf { it > 0 }?.toString(),
                cover = item.optJSONObject("coverImage")?.optString("medium")?.takeIf { it.isNotBlank() },
                type = item.optString("format").takeIf { it.isNotBlank() },
                aired = when (item.optString("status")) {
                    "RELEASING" -> item.optJSONObject("nextAiringEpisode")
                        ?.optInt("episode")?.takeIf { it > 1 }?.minus(1)
                    "NOT_YET_RELEASED" -> 0
                    "FINISHED" -> item.optInt("episodes").takeIf { it > 0 }
                    else -> null
                },
                nextAirDate = item.optJSONObject("nextAiringEpisode")?.optLong("airingAt")
                    ?.takeIf { it > 0L }
                    ?.let {
                        java.time.Instant.ofEpochSecond(it)
                            .atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString()
                    },
                nextAirMillis = item.optJSONObject("nextAiringEpisode")?.optLong("airingAt")
                    ?.takeIf { it > 0L }
                    ?.times(1000L),
            )
        }
    }

    private suspend fun malCandidates(query: String): List<Candidate> {
        val url = "https://api.jikan.moe/v4/anime?q=" +
            java.net.URLEncoder.encode(query, "UTF-8") +
            "&limit=10&sfw"
        val data = getObject(url)?.optJSONArray("data") ?: return emptyList()
        return (0 until data.length()).mapNotNull { index ->
            val item = data.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optLong("mal_id")
            if (id <= 0L) return@mapNotNull null
            Candidate(
                id = id,
                title = item.optString("title_english").ifBlank { item.optString("title") },
                episodes = item.optInt("episodes").takeIf { it > 0 },
                year = item.optInt("year").takeIf { it > 0 }?.toString(),
                cover = item.optJSONObject("images")?.let { images ->
                    images.optJSONObject("jpg")?.optString("image_url")
                        ?: images.optJSONObject("webp")?.optString("image_url")
                }?.takeIf { it.isNotBlank() },
                type = item.optString("type").takeIf { it.isNotBlank() },
            )
        }
    }

    private suspend fun shikimoriCandidates(query: String): List<Candidate> {
        val url = "$SHIKIMORI_URL/animes?search=" + java.net.URLEncoder.encode(query, "UTF-8") + "&limit=10"
        val json = getJson(url) ?: return emptyList()
        return (0 until json.length()).mapNotNull { index ->
            val item = json.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optLong("id")
            if (id <= 0L) return@mapNotNull null
            Candidate(
                id = id,
                title = item.optString("name").ifBlank { item.optString("russian") },
                episodes = item.optInt("episodes").takeIf { it > 0 },
                year = item.optString("aired_on").takeIf { it.isNotBlank() }?.take(4),
                cover = item.optJSONObject("image")?.optString("preview")
                    ?.takeIf { it.isNotBlank() }
                    ?.let { if (it.startsWith("http")) it else "$SHIKIMORI_IMAGE$it" },
                type = item.optString("kind").takeIf { it.isNotBlank() },
                aired = item.optInt("episodes_aired").takeIf { it > 0 },
                nextAirDate = item.optString("next_episode_at")
                    .takeIf { it.isNotBlank() }
                    ?.let {
                        runCatching {
                            java.time.OffsetDateTime.parse(it)
                                .atZoneSameInstant(java.time.ZoneId.systemDefault())
                                .toLocalDate().toString()
                        }.getOrNull()
                    },
            )
        }
    }

    private suspend fun kitsuCandidates(query: String): List<Candidate> {
        val url = "$KITSU_URL/anime?filter[text]=" + java.net.URLEncoder.encode(query, "UTF-8") + "&page[limit]=10"
        val data = getObject(url)?.optJSONArray("data") ?: return emptyList()
        return (0 until data.length()).mapNotNull { index ->
            val item = data.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optLong("id")
            if (id <= 0L) return@mapNotNull null
            val attributes = item.optJSONObject("attributes") ?: return@mapNotNull null
            Candidate(
                id = id,
                title = attributes.optString("canonicalTitle"),
                episodes = attributes.optInt("episodeCount").takeIf { it > 0 },
                year = attributes.optString("startDate").takeIf { it.isNotBlank() }?.take(4),
                cover = attributes.optJSONObject("posterImage")?.optString("small")
                    ?.takeIf { it.isNotBlank() },
                type = attributes.optString("subtype").takeIf { it.isNotBlank() },
            )
        }
    }

    private suspend fun bangumiCandidates(query: String): List<Candidate> {
        val body = JSONObject()
            .put("keyword", query)
            .put("filter", JSONObject().put("type", org.json.JSONArray().put(2)))
            .toString()
        val data = postObject("$BANGUMI_URL/search/subjects", body)?.optJSONArray("data") ?: return emptyList()
        return (0 until data.length()).mapNotNull { index ->
            val item = data.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optLong("id")
            if (id <= 0L) return@mapNotNull null
            Candidate(
                id = id,
                title = item.optString("name_cn").ifBlank { item.optString("name") },
                episodes = item.optInt("eps").takeIf { it > 0 },
                year = item.optString("date").takeIf { it.isNotBlank() }?.take(4),
                cover = item.optJSONObject("images")?.optString("common")?.takeIf { it.isNotBlank() },
                type = item.optString("platform").takeIf { it.isNotBlank() },
            )
        }
    }

    private suspend fun simklCandidates(query: String): List<Candidate> {
        val url = "$SIMKL_URL/search/anime?q=" +
            java.net.URLEncoder.encode(query, "UTF-8") +
            "&client_id=$simklKey"
        val json = getJson(url) ?: return emptyList()
        return (0 until json.length()).mapNotNull { index ->
            val item = json.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optJSONObject("ids")?.optLong("simkl_id") ?: return@mapNotNull null
            if (id <= 0L) return@mapNotNull null
            Candidate(
                id = id,
                title = item.optString("title_en").ifBlank { item.optString("title") },
                episodes = null,
                year = item.optInt("year").takeIf { it > 0 }?.toString(),
                cover = item.optString("poster").takeIf { it.isNotBlank() }
                    ?.let { "${SIMKL_POSTERS}$it}_m.webp" },
                type = item.optString("type").takeIf { it.isNotBlank() },
            )
        }
    }

    /**
     * A read that only makes the answer better, not the answer itself: a failed one is recorded as
     * missing and the rest of the answer stands.
     *
     * The trackers' extra passes - episode dates, next-airing lookups, a second batch of entries -
     * used to throw straight out of the tracker and cost the whole service answer, so a failed
     * AniList enrichment threw away a good MAL one.
     */
    private suspend fun <T> enriching(
        label: String,
        block: suspend () -> T,
    ): T? =
        runCatching { block() }
            .onFailure { error ->
                if (error is CancellationException) throw error
                // Logged, and nothing else: an enrichment that fails costs the extra detail and not
                // the answer. Recording it as a missing entry made the whole answer «partial», so it
                // was never cached, every draw re-walked the whole chain, and the guide could never
                // store that series - all because AniList was down while MAL was fine.
                logcat(LogPriority.DEBUG, error) { "parts: $label" }
            }
            .getOrNull()

    /**
     * Reads something the answer itself depends on, recording a failure instead of hiding it.
     *
     * The counterpart of [enriching] for the reads that are the answer and not the extra detail:
     * a chain read that failed makes the answer partial, so it is not cached as complete and the
     * guide cannot write a cut chain over the entry's stored parts.
     */
    private suspend fun <T> reading(
        label: String,
        failures: MutableList<String>,
        block: suspend () -> T,
    ): T? =
        runCatching { block() }
            .onFailure { error ->
                if (error is CancellationException) throw error
                failures.add(label)
                logcat(LogPriority.DEBUG, error) { "parts: $label" }
            }
            .getOrNull()

    /**
     * Reads the entry the chain starts from, and lets it settle when the service says it is gone.
     *
     * A linked tracker entry that was deleted answers 404 on every read, and the failure it recorded
     * kept that service's answer partial for good: never cached, re-read on every draw. A gone entry
     * is struck like a neighbour, and once three separate reads have said so it stops making the
     * answer partial. A timeout, a refused connection or a 429 is still just a failure.
     */
    private suspend fun <T> readingRoot(
        source: String,
        id: Long,
        failures: MutableList<String>,
        block: suspend () -> T?,
    ): T? {
        val result = runCatching { block() }
        val error = result.exceptionOrNull()
        if (error is CancellationException) throw error
        val value = result.getOrNull()
        if (result.isFailure || value == null) {
            if (error != null) logcat(LogPriority.DEBUG, error) { "parts: $source:entry" }
            val gone = error is EntryGone || (result.isSuccess && value == null)
            // strike() answers whether the entry is still worth asking for: a dead one settles.
            if (!gone || strike(source, id)) failures.add("$source:entry")
            return null
        }
        // It answered: whatever was counted against it is not true any more.
        clearStrike(source, id)
        return value
    }

    /**
     * Reads [ids] a few times at a time. One after another was the slow path: a long series asked its
     * neighbours one by one, two requests each, and the block waited on every one of them.
     */
    private suspend fun <T> readNeighbours(
        ids: List<Long>,
        failures: MutableList<String>,
        source: String = "",
        read: suspend (Long) -> T?,
    ): List<T> =
        coroutineScope {
            ids.chunked(NEIGHBOURS_AT_ONCE).flatMap { chunk ->
                // The ids are kept beside their results: awaitAll keeps the order of the deferreds,
                // so chunk[index] is the id whose read produced results[index]. Reading the id from
                // inside the second map was outside the lambda that declared it.
                val results = chunk.map { id ->
                    async {
                        // One entry that answers non-2xx or times out is that entry's problem. An
                        // async that throws cancels the whole scope, and the caller's runCatching
                        // then reported the tracker as having no parts at all - so one flaky sequel
                        // cost every part line of a long series.
                        runCatching { read(id) }
                            .onFailure { error ->
                                // A cancelled read is not a failed entry: it has to stop the walk,
                                // and swallowing it kept walking a chain nobody is waiting for.
                                if (error is CancellationException) throw error
                                logcat(LogPriority.DEBUG, error) { "parts: neighbour $id" }
                            }
                    }
                }.awaitAll()
                results.mapIndexed { index, result ->
                    // Collected here, after the chunk is done: the async blocks run together and a
                    // shared list written from them would need its own lock.
                    // A read that came back empty is a failed read, not a neighbour that is not
                    // there: a 200 with no attributes, or a chain entry the service dropped, looked
                    // like a short series and was cached as one.
                    val id = chunk[index]
                    val gone = result.exceptionOrNull() is EntryGone ||
                        (result.isSuccess && result.getOrNull() == null)
                    if (result.isFailure || result.getOrNull() == null) {
                        // Only an answer that says there is no such entry is a strike: a timeout, a
                        // refused connection or a 429 is the network, and counting it made a
                        // catalogue's bad minute a season that vanished for good. An entry that
                        // really is gone is struck, and three separate reads of that settle it.
                        if (gone) strike(source, id)
                        failures.add("$id")
                    } else {
                        // It answered: whatever was counted against it is not true any more.
                        clearStrike(source, id)
                    }
                    result.getOrNull()
                }.filterNotNull()
            }
        }

    // ---- AniList ----

    private data class Node(
        val id: Long,
        val title: String,
        val episodes: Int?,
        val state: State,
        val startDate: String?,
        val nextEpisode: Int?,
        val nextAirDate: String?,
        val nextAirMillis: Long? = null,
        val seasonKey: String,
        val sequelIds: List<Long>,
        val prequelIds: List<Long>,
        /** "series" for an entry of the series itself, or the kind of what hangs off it. */
        val kind: String = "series",
        /** The cours of an entry that was aired in two halves, or null when it was one run. */
        val cours: List<Part>? = null,
        /**
         * How many episodes of this entry have aired, when the catalogue counts them.
         *
         * Carried for every entry, not only for a split one: the part built from a plain entry used to
         * leave this null, and a running season then had no aired count at all - the line read
         * «aired … of 12» while the catalogue had the number all along.
         */
        val aired: Int? = null,
    )

    private suspend fun anilistSeasons(
        remoteId: Long?,
        title: String,
        failures: MutableList<String> = mutableListOf(),
    ): List<Season> {
        // The entry and its neighbours are the answer, not an enrichment: a 429, a 500 or a timeout
        // used to be recorded nowhere, so the chain was cut at the entry he is on and, because the
        // answer still had seasons in it and no failure, that short answer was cached as complete
        // for six hours and could be written over the entry's stored parts.
        val start = remoteId ?: reading("anilist:search", failures) { anilistSearch(title) }
            ?: return emptyList()
        val nodes = LinkedHashMap<Long, Node>()
        // The root settles like the other five services' roots do: an entry AniList has merged or
        // deleted answers 200 with no media for that id, and the failure recorded here kept the
        // whole answer partial for good - never cached, re-walked on every draw, its cut-read marker
        // and retry left standing. Three separate reads of a gone entry settle it.
        readingRoot("anilist", start, failures) { readAnilist(listOf(start)) }
            ?.forEach { nodes[it.id] = it }
        // The chain is walked both ways from the entry he is on: its precursors back to the first
        // part, then its sequels forward. Two rounds are enough for the neighbours to name the rest.
        // The walk asks twice, so an entry that is missing from both answers would be struck
        // twice by one call: the second strike would stand for a read that never happened.
        val struckNow = mutableSetOf<Long>()
        repeat(2) {
            val known = nodes.keys.toSet()
            val wanted = nodes.values.flatMap { it.sequelIds + it.prequelIds }
                .filterNot { it in known }
                // An entry that failed on read after read is not asked again: it is gone, and a
                // chain that keeps failing on it is never cached and never written down.
                .filterNot { isDead("anilist", it) }
                .distinct()
                .take(MAX_ENTRIES)
            if (wanted.isEmpty()) return@repeat
            // goneWhenMissing = false: this read asks for neighbours, not for one entry whose
            // absence is the catalogue's answer about it. The ids it does not get back are counted
            // here, together, by the two branches below.
            reading("anilist:neighbours", failures) { readAnilist(wanted, goneWhenMissing = false) }
                // Fewer entries than were asked for is a cut chain, and a cut chain must not be
                // cached as the whole series: the guide can write what this answer says over the
                // parts it already holds.
                ?.also { read ->
                    // An answer with nothing in it is no longer a GraphQL error - readAnilist throws
                    // for that - so it is the page answering without any of the ids it was asked
                    // for: the catalogue saying they are gone. Counted exactly like the ids missing
                    // from a partly filled answer, or a merged entry that was the only link of a
                    // two-season chain was asked again on every draw, twice per draw, and kept the
                    // answer partial and out of the cache for good.
                    if (read.isEmpty()) {
                        if (wanted.any { it !in struckNow && strike("anilist", it) }) {
                            failures.add("anilist:neighbours")
                        }
                        struckNow += wanted
                    } else {
                        val got = read.mapTo(mutableSetOf()) { it.id }
                        // Whatever came back is alive: what was counted against it is not true.
                        got.forEach { clearStrike("anilist", it) }
                        // The ones that did not come back are struck, and only a live one makes the
                        // answer partial: an entry AniList has merged away must not pin it for good.
                        val missing = wanted.filterNot { it in got }
                        if (missing.any { it !in struckNow && strike("anilist", it) }) {
                            failures.add("anilist:neighbours")
                        }
                        struckNow += missing
                    }
                }
                ?.forEach { nodes[it.id] = it }
        }
        if (nodes.isEmpty()) return emptyList()
        // A season aired in two cours is one entry here, and only its own episode dates say so.
        val ordered = splitCours(chain(nodes, start)) { node ->
            enriching("anilist:dates:${node.id}") { anilistEpisodeDates(node.id) }
                ?: emptyList()
        }
        // The films, the OVAs and the specials of the series are parts of it too, and they are not
        // on the chain: they are gathered beside it, in the order they came out.
        val extras = nodes.values
            .filter { node -> node.kind != "series" && ordered.none { it.id == node.id } }
            .sortedBy { it.startDate.orEmpty() }
        // A series of a single entry still has one part, and it is answered like any other: the
        // guide and the strip ask every linked tracker what it knows, and a service that answered
        // «nothing» for a one-season series left its block empty beside a tracker that filled its
        // own. Only a lookup that found no entry at all answers nothing.
        return group(ordered, extras)
    }

    /** From the first part to the last, following the sequel and precursor links the trackers give. */
    private fun chain(nodes: Map<Long, Node>, start: Long): List<Node> {
        val ordered = ArrayDeque<Node>()
        val root = nodes[start] ?: return emptyList()
        // Two walks, two marks. One shared set stopped at the series itself: the backward walk had
        // already marked it, so the forward walk never took a single step and a series linked at its
        // first season answered with that season alone - the second and third were never read.
        val behind = mutableSetOf<Long>()
        var current: Node? = root
        while (true) {
            val node = current ?: break
            if (!behind.add(node.id)) break
            ordered.addFirst(node)
            current = seriesBeyond(nodes, node, behind) { it.prequelIds }
        }
        val ahead = behind.toMutableSet()
        var next: Node? = seriesBeyond(nodes, root, ahead) { it.sequelIds }
        while (true) {
            val node = next ?: break
            if (!ahead.add(node.id)) break
            ordered.addLast(node)
            next = seriesBeyond(nodes, node, ahead) { it.sequelIds }
        }
        return ordered.toList()
    }

    /** How many links one walk follows past films and specials before it gives up. */
    private const val MAX_LINK_HOPS = 4

    /**
     * The next television entry in one direction, walking past what is not a season.
     *
     * A catalogue files a film, a recap or an OVA between two seasons: Bangumi's subject 203526 lists
     * the 2020 film as the sequel of the first season and does not list the second season beside it,
     * and MAL and AniList do the same with recap films. Stepping only to a neighbour that is itself a
     * series stopped the walk at the film, so the season behind it was never read - and the film was
     * drawn as the next season instead. The links are the catalogue's own; walking through one is
     * following them, and a film that is passed over is kept as a film, not as a season.
     */
    private fun seriesBeyond(
        nodes: Map<Long, Node>,
        from: Node,
        seen: Set<Long>,
        links: (Node) -> List<Long>,
    ): Node? {
        val queue = ArrayDeque(links(from))
        val visited = seen.toMutableSet()
        var hops = 0
        while (queue.isNotEmpty() && hops < MAX_LINK_HOPS) {
            hops++
            val id = queue.removeFirst()
            if (!visited.add(id)) continue
            val node = nodes[id] ?: continue
            if (node.kind == "series") return node
            // Not a season: the series beyond it is still this one's next entry.
            queue.addAll(links(node))
        }
        return null
    }

    /**
     * The parts folded into seasons.
     *
     * A season is not always one entry: a cour that was split in two is two entries, and they can
     * air a year apart while still being the same season. What says which they are is the name the
     * tracker gives them, not the calendar: a title that calls itself «Part 2» or «Cour 2» is the
     * second part of the season before it, whenever it aired, and a title that names a season of its
     * own - or that is a sequel without being a part - opens the next season. A title that says
     * neither falls back to the tracker's own season and year.
     */
    private fun group(ordered: List<Node>, extras: List<Node> = emptyList()): List<Season> {
        val seasons = mutableListOf<Season>()
        var parts = mutableListOf<Part>()
        var seasonNumber: Int? = null
        var lastKey: String? = null
        var lastStart: String? = null
        ordered.forEach { node ->
            val named = seasonInTitle(node.title)
            val part = partInTitle(node.title)
            // The key alone is the start year for most services, and two seasons of one year share
            // it: two entries of 2021 with titles that name neither a season nor a part were folded
            // into one season, drawn as one box and counted together. The day each started tells
            // them apart.
            val sameKey = lastKey != null && node.seasonKey == lastKey &&
                startsInSameSeason(lastStart, node.startDate)
            val joins = parts.isNotEmpty() &&
                when {
                    // «Part 2» / «Cour 2»: a part of the season it follows, whatever the date.
                    part != null && (named == null || named == seasonNumber) -> true
                    // A title that names another season opens that season, and so does a sequel that is
                    // not a part of anything.
                    named != null -> named == seasonNumber
                    part != null -> false
                    else -> sameKey
                }
            if (parts.isNotEmpty() && !joins) {
                // The season is numbered by its own name when a title gives one: a chain whose first
                // entry calls itself «Season 3» is season three, and drawing it as season one
                // because it happened to be read first is a wrong number stated as a fact. A season
                // no title names keeps the place it came in.
                seasons += Season(seasonNumber ?: nextSeasonNumber(seasons), parts)
                parts = mutableListOf()
                seasonNumber = null
            }
            if (seasonNumber == null) seasonNumber = named ?: nextSeasonNumber(seasons)
            lastKey = node.seasonKey
            lastStart = node.startDate
            // An entry that was aired in two cours is two parts of this season, not one block: the
            // split was worked out from its own episode dates before this.
            parts += node.cours ?: listOf(
                Part(
                    partNumber = part,
                    title = node.title,
                    episodes = node.episodes,
                    state = node.state,
                    startDate = node.startDate,
                    nextEpisode = node.nextEpisode,
                    nextAirDate = node.nextAirDate,
                    nextAirMillis = node.nextAirMillis,
                    seasonKey = node.seasonKey,
                    kind = node.kind,
                    aired = node.aired,
                    remoteId = node.id,
                ),
            )
        }
        if (parts.isNotEmpty()) seasons += Season(seasonNumber ?: nextSeasonNumber(seasons), parts)
        // What is not a season of the series comes last, one line each: a film is not a cour.
        if (extras.isNotEmpty()) {
            // One past the highest season there is, not past how many there are: a chain whose
            // titles name their seasons (1 and 3) has two of them, and the films were numbered 3 -
            // the same number as the season that follows them.
            seasons += Season(
                nextSeasonNumber(seasons),
                extras.map { node ->
                    Part(
                        title = node.title,
                        episodes = node.episodes,
                        state = node.state,
                        startDate = node.startDate,
                        nextEpisode = node.nextEpisode,
                        nextAirDate = node.nextAirDate,
                        nextAirMillis = node.nextAirMillis,
                        seasonKey = node.seasonKey,
                        kind = node.kind,
                        // A film, an OVA or a special is its own entry, and it needs its own id for
                        // the same reason a season's part does.
                        remoteId = node.id,
                    )
                },
            )
        }
        return seasons
    }

    /**
     * The number a season with no number of its own takes: one past the highest used so far.
     *
     * Counting the seasons built so far instead gave a chain whose titles named seasons 1 and 3 a
     * third season also numbered 3, and the guide stored two seasons under one number.
     */
    private fun nextSeasonNumber(seasons: List<Season>): Int =
        (seasons.maxOfOrNull { it.number } ?: 0) + 1

    /** The catalogue's own answer that there is no such entry, as opposed to being busy. */
    private class EntryGone(url: String) : IOException("the catalogue has no entry at $url")

    /** How many separate reads an entry may fail before it counts as gone. */
    private const val DEAD_AFTER = 3

    /**
     * Notes that [source] could not read entry [id], and says whether it still counts as a failure.
     *
     * The first [DEAD_AFTER] - 1 reads count, so a flaky service still reports a partial answer; after
     * that the entry is treated as absent and the answer can be cached and written down.
     */
    private fun strike(source: String, id: Long): Boolean {
        if (source.isEmpty()) return true
        val preferences = runCatching {
            Injekt.get<tachiyomi.domain.library.service.LibraryPreferences>().partsUnreadableNeighbours()
        }.getOrNull() ?: return true
        val stored = preferences.get()
        val key = "$source:$id"
        val strikes = stored.firstOrNull { it.startsWith("$key|") }?.substringAfter('|')?.toIntOrNull() ?: 0
        val next = strikes + 1
        val kept = stored.filterNot { it.startsWith("$key|") }
        preferences.set(kept.toSet() + "$key|$next")
        return next < DEAD_AFTER
    }

    /** Forgets what was counted against an entry that has just answered. */
    private fun clearStrike(source: String, id: Long) {
        if (source.isEmpty()) return
        runCatching {
            val preferences = Injekt.get<tachiyomi.domain.library.service.LibraryPreferences>()
                .partsUnreadableNeighbours()
            val stored = preferences.get()
            val key = "$source:$id"
            if (stored.none { it.startsWith("$key|") }) return
            preferences.set(stored.filterNot { it.startsWith("$key|") }.toSet())
        }
    }

    /** Whether [source] has failed entry [id] often enough that it is treated as gone. */
    private fun isDead(source: String, id: Long): Boolean = runCatching {
        Injekt.get<tachiyomi.domain.library.service.LibraryPreferences>()
            .partsUnreadableNeighbours()
            .get()
            .firstOrNull { it.startsWith("$source:$id|") }
            ?.substringAfter('|')
            ?.toIntOrNull()
            ?.let { it >= DEAD_AFTER } == true
    }.getOrDefault(false)

    /** How many entries of one answer are asked for their episode dates, so the strip stays quick. */
    private const val MAX_SPLIT_LOOKUPS = 4

    /** How many pages of episode dates are read for one entry: a season is never longer than this. */
    private const val MAL_EPISODE_PAGES = 5

    /**
     * How long a break between two episodes has to be before the season counts as split in two.
     *
     * Sixty days, not three weeks: a season that slips a week or two is still one run, and cutting it
     * in half there would be a split that never happened. A real cour break is a season, so it is
     * far past this line.
     */
    /**
     * How far apart two entries of one start year can start and still be the same season.
     *
     * Three months: a season runs about that long, so the next one to start in the same year starts
     * after this line, and a part that slipped a few weeks stays on the near side of it.
     */
    private const val SAME_SEASON_DAYS = 90L

    /**
     * Whether two entries that share a season key started close enough to be one season.
     *
     * A missing day on either side is not evidence of a second season, so it keeps them together:
     * the wrong that matters here is inventing a season break, not missing one.
     */
    private fun startsInSameSeason(first: String?, second: String?): Boolean {
        val before = first?.let { runCatching { java.time.LocalDate.parse(it.take(10)) }.getOrNull() } ?: return true
        val after = second?.let { runCatching { java.time.LocalDate.parse(it.take(10)) }.getOrNull() } ?: return true
        return kotlin.math.abs(java.time.temporal.ChronoUnit.DAYS.between(before, after)) <= SAME_SEASON_DAYS
    }

    /** How short a run can be and still be a cour of its own. */
    private const val MIN_COUR_EPISODES = 2

    private const val COUR_BREAK_DAYS = 60L

    /**
     * Whether an entry is worth asking for its episode dates: only a season long enough to hold two
     * cours is looked at, and only when its title does not already say which part it is.
     */
    private fun worthSplitting(node: Node): Boolean {
        if (node.kind != "series") return false
        val total = node.episodes ?: return false
        return total > 12 && partInTitle(node.title) == null
    }

    /**
     * The cours inside one entry, or null when the entry was aired as one run.
     *
     * A season that was aired in two cours is sometimes a single catalogue entry of 24 episodes, and
     * the entry itself says nothing about the split: only the air dates do, because the second cour
     * starts weeks after the first one ended. A gap of more than [COUR_BREAK_DAYS] between two
     * consecutive episodes is what tells the two halves apart, and each half keeps its own count, its
     * own start and its own aired count instead of being drawn as one block of 24.
     *
     * @param dates every episode the catalogue dated, as its number, its day and its moment when it has
     * one: each half keeps the moment of its own next episode, so the cour's line counts to the same
     * instant as the card above it.
     */
    private fun coursOf(
        title: String,
        total: Int?,
        kind: String,
        seasonKey: String,
        dates: List<EpisodeDate>,
        remoteId: Long? = null,
    ): List<Part>? {
        if (dates.isEmpty()) return null
        val sorted = dates.sortedBy { it.number }
        val runs = mutableListOf<MutableList<EpisodeDate>>()
        var current = mutableListOf<EpisodeDate>()
        var previous: java.time.LocalDate? = null
        sorted.forEach { entry ->
            val date = runCatching { java.time.LocalDate.parse(entry.day.take(10)) }.getOrNull()
            if (previous != null &&
                date != null &&
                java.time.temporal.ChronoUnit.DAYS.between(previous, date) > COUR_BREAK_DAYS
            ) {
                if (current.isNotEmpty()) runs += current
                current = mutableListOf()
            }
            current += entry
            if (date != null) previous = date
        }
        if (current.isNotEmpty()) runs += current
        // One run is one part, and the entry already says what it is: nothing to change.
        if (runs.size < 2) return null
        // A part of one episode is not a part: a delayed episode, or one catalogue date that is
        // wrong, cut the season in two and the guide stored both halves. A real second cour is
        // never a single episode long.
        if (runs.any { it.size < MIN_COUR_EPISODES }) return null
        if (total != null && runs.sumOf { it.size } < total) return null
        val today = java.time.LocalDate.now().toString()
        return runs.mapIndexed { half, run ->
            val days = run.map { it.day }
            val aired = days.count { it <= today }
            val next = run.firstOrNull { it.day > today }
            Part(
                title = title,
                episodes = run.size,
                state = when {
                    aired == 0 -> State.NOT_YET
                    next == null -> State.FINISHED
                    else -> State.AIRING
                },
                startDate = days.first(),
                nextEpisode = next?.number,
                nextAirDate = next?.day,
                nextAirMillis = next?.atMillis,
                seasonKey = seasonKey,
                kind = kind,
                partNumber = half + 1,
                aired = aired,
                // The entry the half came from: an extra linked beside it is the same entry, and
                // without this the half had no identity for the two to be compared by.
                remoteId = remoteId,
            )
        }
    }

    /**
     * [nodes] with the ones that were aired in two cours carrying their halves.
     *
     * Each look costs a request, so no more than [MAX_SPLIT_LOOKUPS] entries are looked at: the
     * chain is read from the first part forward, and a series long enough to have more entries than
     * that has its early seasons read rather than all of them.
     */
    private suspend fun splitCours(
        nodes: List<Node>,
        dates: suspend (Node) -> List<EpisodeDate>,
    ): List<Node> {
        var looked = 0
        return nodes.map { node ->
            if (looked >= MAX_SPLIT_LOOKUPS) return@map node
            if (!worthSplitting(node)) return@map node
            looked++
            val cours = coursOf(
                title = node.title,
                total = node.episodes,
                kind = node.kind,
                seasonKey = node.seasonKey,
                dates = dates(node),
                remoteId = node.id,
            ) ?: return@map node
            node.copy(cours = cours)
        }
    }

    /**
     * One episode a catalogue dated: its number, its day, and the moment that day's episode lands when
     * the catalogue states one.
     *
     * The moment is what a split cour's line counts to. It used to be read here and thrown away, so a
     * 24-episode show aired in two halves counted whole days on the airing cour's line and exact hours
     * on the card above it - the two answers this exists to stop.
     */
    private data class EpisodeDate(val number: Int, val day: String, val atMillis: Long? = null)

    /**
     * An entry with what its own episode days say about it.
     *
     * Bangumi and Simkl both date every episode and both entries state neither how many have aired
     * nor when the next one lands. The state here is the days' own: nothing out yet, some out with
     * more to come, or all out.
     */
    private fun Node.withEpisodeDays(dates: List<EpisodeDate>): Node {
        if (dates.isEmpty()) return this
        val today = java.time.LocalDate.now().toString()
        val aired = dates.count { it.day <= today }
        val next = dates.filter { it.day > today }.minByOrNull { it.number }
        // The state stays the service's own. Worked out from the days it struck an entry through as
        // finished whenever no dated episode was ahead, and a catalogue that has simply not dated
        // its future episodes was called over while it still says it is airing - a season called
        // finished is the kind of wrong that stops him looking for the next episode.
        return copy(
            aired = aired,
            nextEpisode = next?.number,
            nextAirDate = next?.day,
        )
    }

    /** Every episode AniList dates for one entry. */
    private suspend fun anilistEpisodeDates(id: Long): List<EpisodeDate> {
        val body = JSONObject()
            .put(
                "query",
                "query(\$id: Int) { Media(id: \$id, type: ANIME) { airingSchedule(perPage: 100) " +
                    "{ nodes { episode airingAt } } } }",
            )
            .put("variables", JSONObject().put("id", id))
            .toString()
        val nodes = post(body)?.optJSONObject("data")?.optJSONObject("Media")
            ?.optJSONObject("airingSchedule")?.optJSONArray("nodes") ?: return emptyList()
        return (0 until nodes.length()).mapNotNull { index ->
            val node = nodes.optJSONObject(index) ?: return@mapNotNull null
            val episode = node.optInt("episode")
            val at = node.optLong("airingAt")
            if (episode <= 0 || at <= 0L) return@mapNotNull null
            // The system zone, like every other producer here: UTC dated an episode airing at 00:30 in
            // Cairo as the previous day, so the split-cour line and the card disagreed on its date too.
            val day = java.time.Instant.ofEpochSecond(at)
                .atZone(java.time.ZoneId.systemDefault())
                .toLocalDate()
                .toString()
            // airingAt is epoch seconds here; every other producer of nextAirMillis fills milliseconds.
            EpisodeDate(episode, day, at * 1000L)
        }
    }

    /**
     * Every episode Jikan dates for one entry. Jikan states the day and no time of day, so these are
     * day-only and a cour split off them counts in days.
     */
    private suspend fun malEpisodeDates(id: Long): List<EpisodeDate> {
        val out = mutableListOf<EpisodeDate>()
        for (page in 1..MAL_EPISODE_PAGES) {
            val data = getObject("https://api.jikan.moe/v4/anime/$id/episodes?page=$page")
                ?.optJSONArray("data") ?: break
            if (data.length() == 0) break
            for (index in 0 until data.length()) {
                val item = data.optJSONObject(index) ?: continue
                val number = item.optInt("mal_id")
                val aired = item.optString("aired").take(10)
                if (number > 0 && aired.length == 10) out += EpisodeDate(number, aired)
            }
        }
        return out
    }

    /** Every episode Kitsu dates for one entry. Kitsu states the day and no time, so these are day-only. */
    private suspend fun kitsuEpisodeDates(id: Long): List<EpisodeDate> {
        val out = mutableListOf<EpisodeDate>()
        var offset = 0
        repeat(MAL_EPISODE_PAGES) {
            val data = getObject(
                "$KITSU_URL/anime/$id/episodes?page[limit]=20&page[offset]=$offset",
            )?.optJSONArray("data") ?: return@repeat
            if (data.length() == 0) return@repeat
            for (index in 0 until data.length()) {
                val attributes = data.optJSONObject(index)?.optJSONObject("attributes") ?: continue
                val number = attributes.optInt("number")
                val aired = attributes.optString("airdate").take(10)
                if (number > 0 && aired.length == 10) out += EpisodeDate(number, aired)
            }
            offset += data.length()
        }
        return out
    }

    /**
     * Every episode Simkl dates for one entry.
     *
     * Simkl answers one flat list of episodes, each with its number and the day it lands, and no
     * season of its own: an entry is a season there, the way it is on MAL.
     */
    private suspend fun simklEpisodeDates(id: Long): List<EpisodeDate> {
        val data = getJson("$SIMKL_URL/anime/episodes/$id?client_id=$simklKey") ?: return emptyList()
        return (0 until data.length()).mapNotNull { index ->
            val item = data.optJSONObject(index) ?: return@mapNotNull null
            val number = item.optInt("episode")
            val aired = item.optString("date").take(10)
            if (number <= 0 || aired.length != 10) return@mapNotNull null
            EpisodeDate(number, aired)
        }
    }

    /**
     * The episode days of several entries at once, keyed by entry.
     *
     * Read one entry after another inside the answer's deadline, a chain of six entries spent the
     * whole budget on dates and the bar came back with nothing; read together, a slow catalogue costs
     * the slowest entry and not their sum. The cours split below asks for the same days, and is handed
     * these instead of asking again.
     */
    private suspend fun datesOf(
        ids: List<Long>,
        read: suspend (Long) -> List<EpisodeDate>,
    ): Map<Long, List<EpisodeDate>> = coroutineScope {
        val out = LinkedHashMap<Long, List<EpisodeDate>>()
        ids.distinct().chunked(NEIGHBOURS_AT_ONCE).forEach { chunk ->
            val results = chunk.map { id ->
                async {
                    runCatching { read(id) }
                        .onFailure { error ->
                            if (error is CancellationException) throw error
                            logcat(LogPriority.DEBUG, error) { "parts: dates $id" }
                        }
                        .getOrDefault(emptyList())
                }
            }.awaitAll()
            chunk.forEachIndexed { index, id -> out[id] = results[index] }
        }
        out
    }

    /** Every episode Bangumi dates for one entry, as its number and its day. */
    private suspend fun bangumiEpisodeDates(id: Long): List<EpisodeDate> {
        val data = getObject("$BANGUMI_URL/episodes?subject_id=$id&type=0&limit=100")
            ?.optJSONArray("data") ?: return emptyList()
        return (0 until data.length()).mapNotNull { index ->
            val item = data.optJSONObject(index) ?: return@mapNotNull null
            val number = item.optInt("ep")
            val aired = item.optString("airdate").take(10)
            if (number <= 0 || aired.length != 10) return@mapNotNull null
            EpisodeDate(number, aired)
        }
    }

    /** The part a title names: «Part 2», «Cour 3», «2nd Cour», «الجزء ٢». */
    private fun partInTitle(title: String): Int? {
        val text = digitsToLatin(normalise(title))
        // «الجزء ٢» carries the article, and the old pattern required whitespace or the start of
        // the string right before «جزء» - so the Arabic half never matched while the season half,
        // which allows «الموسم», did. The article is optional here the same way.
        Regex("""(?:^|\s)ال?(?:part|cour|جزء)\s*(\d+)""").find(text)?.let {
            return it.groupValues[1].toIntOrNull()
        }
        Regex("""(?:^|\s)(\d+)(?:st|nd|rd|th)\s+cour""").find(text)?.let {
            return it.groupValues[1].toIntOrNull()
        }
        return null
    }

    /**
     * What an entry is, in the words the line uses: a television entry is a part of the series, and
     * anything else keeps the word its tracker gave it.
     */
    private fun kindOf(raw: String): String = when (raw.trim().lowercase()) {
        "", "tv", "tv_short", "tv short", "series" -> "series"
        "movie", "film", "剧场版" -> "movie"
        "ova", "oad" -> "ova"
        "ona", "web" -> "ona"
        "special", "tv_special", "tv special" -> "special"
        else -> raw.trim().lowercase()
    }

    /** Arabic and Persian digits read as the numbers they are, so «الجزء ٢» is part two. */
    private fun digitsToLatin(text: String): String = buildString(text.length) {
        text.forEach { character ->
            append(
                when (character) {
                    in '\u0660'..'\u0669' -> '0' + (character - '\u0660')
                    in '\u06F0'..'\u06F9' -> '0' + (character - '\u06F0')
                    else -> character
                },
            )
        }
    }

    /**
     * Reads [ids] from AniList.
     *
     * [goneWhenMissing] says what the absence of a single asked-for id means. For the entry the chain
     * starts from it is the catalogue saying that entry is gone, and a gone entry settles. For a read
     * of neighbours it is not: the walk counts the ids it did not get back itself, so that one merged
     * neighbour is counted with the others instead of failing the whole read.
     */
    private suspend fun readAnilist(ids: List<Long>, goneWhenMissing: Boolean = true): List<Node> {
        if (ids.isEmpty()) return emptyList()
        val query = """
            query (${'$'}ids: [Int]) {
              Page(perPage: 50) {
                media(id_in: ${'$'}ids, type: ANIME) {
                  id
                  title { romaji english }
                  episodes
                  format
                  status
                  season
                  seasonYear
                  startDate { year month day }
                  nextAiringEpisode { episode airingAt }
                  relations { edges { relationType node { id } } }
                }
              }
            }
        """.trimIndent()
        val body = JSONObject()
            .put("query", query)
            .put("variables", JSONObject().put("ids", ids))
            .toString()
        val json = post(body) ?: return emptyList()
        val media = json.optJSONObject("data")?.optJSONObject("Page")?.optJSONArray("media")
        // A 200 carrying a GraphQL error has no data under it. That is a failed read and it says
        // nothing about the entry, so it is thrown as one: an empty answer here used to be taken for
        // a catalogue with nothing to say, and the caller recorded a failure with no strike.
        if (media == null) {
            val errors = json.optJSONArray("errors")
            throw IOException(if (errors != null) "AniList answered $errors" else "AniList answered no data")
        }
        val nodes = (0 until media.length()).mapNotNull { index -> media.optJSONObject(index)?.toNode() }
        // One id was asked for and the page does not hold it: the catalogue is saying the entry is
        // gone, and a gone entry settles instead of pinning the answer partial. A read of several ids
        // keeps what it got - one merged entry among the neighbours must not fail the rest of them,
        // and that path already compares what it asked for with what came back.
        if (goneWhenMissing && ids.size == 1 && nodes.none { it.id == ids.first() }) {
            throw EntryGone("anilist:${ids.first()}")
        }
        return nodes
    }

    private fun JSONObject.toNode(): Node? {
        val id = optLong("id")
        if (id <= 0L) return null
        val title = optJSONObject("title")?.let { it.optString("english").ifBlank { it.optString("romaji") } }.orEmpty()
        val edges = optJSONObject("relations")?.optJSONArray("edges")
        val sequels = mutableListOf<Long>()
        val prequels = mutableListOf<Long>()
        if (edges != null) {
            for (index in 0 until edges.length()) {
                val edge = edges.optJSONObject(index) ?: continue
                val nodeId = edge.optJSONObject("node")?.optLong("id") ?: continue
                when (edge.optString("relationType")) {
                    "SEQUEL" -> sequels += nodeId
                    "PREQUEL" -> prequels += nodeId
                }
            }
        }
        val start = optJSONObject("startDate")?.let { date ->
            val year = date.optInt("year")
            val month = date.optInt("month")
            val day = date.optInt("day")
            // A year on its own is not a day. It used to be written as 1 January, and a series
            // that has not come out yet then printed that made-up day as the day it lands. A year and
            // a month is what AniList states for a series it has not dated a day for, and that is a
            // date he can use - dropping it left the part he asked about with no date at all.
            when {
                year > 0 && month > 0 && day > 0 ->
                    String.format(java.util.Locale.ROOT, "%04d-%02d-%02d", year, month, day)
                year > 0 && month > 0 -> String.format(java.util.Locale.ROOT, "%04d-%02d", year, month)
                else -> null
            }
        }
        val next = optJSONObject("nextAiringEpisode")
        val nextAt = next?.optLong("airingAt") ?: 0L
        val status = optString("status")
        // What has aired of this entry: the episode before the next one while it runs, none before it
        // starts, and all of it once it is over.
        val aired = when (status) {
            "RELEASING" -> next?.optInt("episode")?.takeIf { it > 1 }?.minus(1)
            "NOT_YET_RELEASED" -> 0
            "FINISHED" -> optInt("episodes").takeIf { it > 0 }
            else -> null
        }
        val seasonName = optString("season")
        val seasonYear = optInt("seasonYear")
        val seasonKey = if (seasonYear > 0) "$seasonName-$seasonYear" else start?.take(4).orEmpty()
        return Node(
            id = id,
            title = title,
            episodes = optInt("episodes").takeIf { it > 0 },
            // Only a show the catalogue calls finished is finished. A hiatus and a cancellation
            // both used to fall into this branch, and a show paused at twelve of twenty-four read
            // «aired 24 of 24, finished» and was struck through - the one wrong that stops him
            // looking for the next episode.
            state = when (status) {
                "RELEASING" -> State.AIRING
                "NOT_YET_RELEASED" -> State.NOT_YET
                "FINISHED" -> State.FINISHED
                else -> State.UNKNOWN
            },
            aired = aired,
            startDate = start,
            nextEpisode = next?.optInt("episode")?.takeIf { it > 0 },
            nextAirDate = if (nextAt > 0L) {
                java.time.Instant.ofEpochSecond(
                    nextAt,
                ).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString()
            } else {
                null
            },
            nextAirMillis = nextAt.takeIf { it > 0L }?.times(1000L),
            seasonKey = seasonKey,
            kind = kindOf(optString("format")),
            sequelIds = sequels,
            prequelIds = prequels,
        )
    }

    /** The AniList entry that carries this name, the way the tracking screen finds it. */
    private suspend fun anilistSearch(title: String): Long? {
        if (title.isBlank()) return null
        val query = """
            query (${'$'}search: String) {
              Page(perPage: 5) { media(search: ${'$'}search, type: ANIME) { id title { romaji english } } }
            }
        """.trimIndent()
        val body = JSONObject()
            .put("query", query)
            .put("variables", JSONObject().put("search", title))
            .toString()
        val json = post(body) ?: return null
        val media = json.optJSONObject("data")?.optJSONObject("Page")?.optJSONArray("media") ?: return null
        val wanted = normalise(title)
        val candidates = (0 until media.length()).mapNotNull { index ->
            val item = media.optJSONObject(index) ?: return@mapNotNull null
            val names = listOfNotNull(
                item.optJSONObject("title")?.optString("romaji"),
                item.optJSONObject("title")?.optString("english"),
            )
            val id = item.optLong("id")
            if (id <= 0L) null else id to names
        }
        // An exact name wins, then a name that starts the same, then the first answer.
        return candidates.firstOrNull { (_, names) -> names.any { normalise(it) == wanted } }?.first
            ?: candidates.firstOrNull { (_, names) -> names.any { normalise(it).startsWith(wanted) } }?.first
            ?: candidates.firstOrNull()?.first
    }

    private fun normalise(text: String): String =
        text.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    /**
     * One answer from AniList, on the IO dispatcher and never longer than [TIMEOUT_SECONDS]: the
     * series screen asks for this while it is being drawn, so a slow answer must not hold it.
     */
    private suspend fun post(body: String): JSONObject? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(ANILIST_URL)
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        val call = Injekt.get<NetworkHelper>().client.newCall(request)
        call.timeout().timeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        call.execute().use { response ->
            // A request that came back with an error, or that did not come back at all, is thrown
            // and not turned into an empty answer: the guide has to tell a service it could not
            // reach from one that answered with nothing, and a swallowed error made the two look
            // exactly the same. Every caller of this sits inside a catch of its own.
            if (response.code == 404 || response.code == 410) throw EntryGone("anilist")
            if (!response.isSuccessful) throw IOException("AniList answered ${response.code}")
            JSONObject(response.body.string())
        }
    }

    /** One JSON object from a plain API, on the IO dispatcher and inside the same short timeout. */
    private suspend fun getObject(url: String): JSONObject? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Aniyomi")
            .build()
        val call = Injekt.get<NetworkHelper>().client.newCall(request)
        call.timeout().timeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        call.execute().use { response ->
            if (response.code == 404 || response.code == 410) throw EntryGone(url)
            if (!response.isSuccessful) throw IOException("$url answered ${response.code}")
            JSONObject(response.body.string())
        }
    }

    /** One JSON object answered to a search body, under the same dispatcher and timeout. */
    private suspend fun postObject(url: String, body: String): JSONObject? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Aniyomi")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        val call = Injekt.get<NetworkHelper>().client.newCall(request)
        call.timeout().timeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        call.execute().use { response ->
            if (response.code == 404 || response.code == 410) throw EntryGone(url)
            if (!response.isSuccessful) throw IOException("$url answered ${response.code}")
            JSONObject(response.body.string())
        }
    }

    /** One answer from a plain JSON API, on the IO dispatcher and inside the same short timeout. */
    private suspend fun getJson(url: String): org.json.JSONArray? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Aniyomi")
            .build()
        val call = Injekt.get<NetworkHelper>().client.newCall(request)
        call.timeout().timeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        call.execute().use { response ->
            if (response.code == 404 || response.code == 410) throw EntryGone(url)
            if (!response.isSuccessful) throw IOException("$url answered ${response.code}")
            org.json.JSONArray(response.body.string())
        }
    }

    // ---- Shikimori ----

    /**
     * Shikimori's own entries. It is a tracker he can link on its own, so a series tracked only
     * there has parts like any other: the entry carries the episode count, how many have aired and
     * when the next one does, and its related entries name the sequels and precursors.
     */
    private suspend fun shikimoriSeasons(
        remoteId: Long?,
        title: String,
        failures: MutableList<String> = mutableListOf(),
    ): List<Season> {
        val start = remoteId ?: shikimoriSearch(title) ?: return emptyList()
        val nodes = LinkedHashMap<Long, Node>()
        // A root read that came back with nothing is a failure, not a series with no parts: MAL
        // and AniList already say so, and these four answered «nothing» as if it were the truth.
        val root = readingRoot("shikimori", start, failures) { readShikimori(start) }
        root?.let { nodes[it.id] = it }
        repeat(2) {
            val known = nodes.keys.toSet()
            val wanted = nodes.values.flatMap { it.sequelIds + it.prequelIds }
                .filterNot { it in known }
                // An entry that failed on read after read is not asked again: it is gone, and a
                // chain that keeps failing on it is never cached and never written down.
                .filterNot { isDead("shikimori", it) }
                .distinct()
                .take(MAX_ENTRIES)
            readNeighbours(wanted, failures, source = "shikimori") { id -> readShikimori(id) }.forEach { nodes[it.id] = it }
        }
        if (nodes.isEmpty()) return emptyList()
        val ordered = chain(nodes, start)
        // The films, the OVAs and the specials of the series are parts of it too, and they are not
        // on the chain: they are gathered beside it, in the order they came out.
        val extras = nodes.values
            .filter { node -> node.kind != "series" && ordered.none { it.id == node.id } }
            .sortedBy { it.startDate.orEmpty() }
        // A series of a single entry still has one part, and it is answered like any other: the
        // guide and the strip ask every linked tracker what it knows, and a service that answered
        // «nothing» for a one-season series left its block empty beside a tracker that filled its
        // own. Only a lookup that found no entry at all answers nothing.
        return group(ordered, extras)
    }

    private suspend fun shikimoriSearch(title: String): Long? {
        if (title.isBlank()) return null
        val url = "$SHIKIMORI_URL/animes?search=" + java.net.URLEncoder.encode(title, "UTF-8") + "&limit=10"
        val json = getJson(url) ?: return null
        val wanted = normalise(title)
        var best: Long? = null
        var bestScore = Int.MIN_VALUE
        for (index in 0 until json.length()) {
            val item = json.optJSONObject(index) ?: continue
            val id = item.optLong("id")
            if (id <= 0L) continue
            val names =
                listOfNotNull(
                    item.optString("name").takeIf {
                        it.isNotBlank()
                    },
                    item.optString("russian").takeIf { it.isNotBlank() },
                )
            val score = when {
                names.any { normalise(it) == wanted } -> 3
                names.any { normalise(it).startsWith(wanted) } -> 2
                else -> 1
            }
            if (score > bestScore) {
                bestScore = score
                best = id
            }
        }
        return best
    }

    private suspend fun readShikimori(id: Long): Node? {
        val details = getObject("$SHIKIMORI_URL/animes/$id") ?: return null
        val relations = getJson("$SHIKIMORI_URL/animes/$id/related")
        val sequels = mutableListOf<Long>()
        val prequels = mutableListOf<Long>()
        if (relations != null) {
            for (index in 0 until relations.length()) {
                val edge = relations.optJSONObject(index) ?: continue
                val nodeId = edge.optJSONObject("anime")?.optLong("id") ?: continue
                // Shikimori answers «Sequel», capitalised, while Kitsu and Simkl answer «sequel»:
                // read as the lowercase spelling alone, every Shikimori-linked series had no
                // neighbour at all and drew one season - in the strip, the guide and the sheet.
                when (edge.optString("relation").lowercase()) {
                    "sequel" -> sequels += nodeId
                    "prequel" -> prequels += nodeId
                }
            }
        }
        val aired = details.optInt("episodes_aired")
        val total = details.optInt("episodes")
        val status = details.optString("status")
        val nextAt = details.optString("next_episode_at")
        val nextDate = runCatching {
            java.time.OffsetDateTime.parse(nextAt).atZoneSameInstant(java.time.ZoneId.systemDefault())
                .toLocalDate().toString()
        }.getOrNull()
        val start = details.optString("aired_on").takeIf { it.isNotBlank() }?.take(10)
        return Node(
            id = id,
            title = details.optString("name").ifBlank { details.optString("russian") },
            episodes = total.takeIf { it > 0 },
            state = when (status) {
                "ongoing" -> State.AIRING
                "anons" -> State.NOT_YET
                else -> State.FINISHED
            },
            startDate = start,
            nextEpisode = if (status == "ongoing" && aired > 0) aired + 1 else null,
            nextAirDate = nextDate,
            nextAirMillis = runCatching {
                java.time.OffsetDateTime.parse(nextAt).toInstant().toEpochMilli()
            }.getOrNull(),
            seasonKey = start?.take(4).orEmpty(),
            sequelIds = sequels,
            prequelIds = prequels,
            kind = kindOf(details.optString("kind")),
            aired = aired.takeIf { it > 0 },
        )
    }

    // ---- Kitsu ----

    /**
     * Kitsu's own entries. It carries the episode count, the day a part starts and its status, and
     * its media relationships name the sequels and the precursors. It carries no count of what has
     * aired and no number for the next episode - only the day it lands - so those stay unknown here
     * rather than being worked out from a guess.
     */
    private suspend fun kitsuSeasons(
        remoteId: Long?,
        title: String,
        failures: MutableList<String> = mutableListOf(),
    ): List<Season> {
        val start = remoteId ?: kitsuSearch(title) ?: return emptyList()
        val nodes = LinkedHashMap<Long, Node>()
        // A root read that came back with nothing is a failure, not a series with no parts: MAL
        // and AniList already say so, and these four answered «nothing» as if it were the truth.
        val root = readingRoot("kitsu", start, failures) { readKitsu(start) }
        root?.let { nodes[it.id] = it }
        repeat(2) {
            val known = nodes.keys.toSet()
            val wanted = nodes.values.flatMap { it.sequelIds + it.prequelIds }
                .filterNot { it in known }
                // An entry that failed on read after read is not asked again: it is gone, and a
                // chain that keeps failing on it is never cached and never written down.
                .filterNot { isDead("kitsu", it) }
                .distinct()
                .take(MAX_ENTRIES)
            readNeighbours(wanted, failures, source = "kitsu") { id -> readKitsu(id) }.forEach { nodes[it.id] = it }
        }
        if (nodes.isEmpty()) return emptyList()
        // A season aired in two cours is one entry here, and only its own episode dates say so.
        val ordered = splitCours(chain(nodes, start)) { node ->
            // Optional detail, not the answer: a 429 or a 500 on the episode dates used to throw out
            // of kitsuSeasons and turn the whole service answer into empty plus partial.
            enriching("kitsu:dates:${node.id}") { kitsuEpisodeDates(node.id) } ?: emptyList()
        }
        // The films, the OVAs and the specials of the series are parts of it too, and they are not
        // on the chain: they are gathered beside it, in the order they came out.
        val extras = nodes.values
            .filter { node -> node.kind != "series" && ordered.none { it.id == node.id } }
            .sortedBy { it.startDate.orEmpty() }
        // A series of a single entry still has one part, and it is answered like any other: the
        // guide and the strip ask every linked tracker what it knows, and a service that answered
        // «nothing» for a one-season series left its block empty beside a tracker that filled its
        // own. Only a lookup that found no entry at all answers nothing.
        return group(ordered, extras)
    }

    private suspend fun kitsuSearch(title: String): Long? {
        if (title.isBlank()) return null
        val url = "$KITSU_URL/anime?filter[text]=" +
            java.net.URLEncoder.encode(title, "UTF-8") +
            "&page[limit]=10"
        val data = getObject(url)?.optJSONArray("data") ?: return null
        val wanted = normalise(title)
        var best: Long? = null
        var bestScore = Int.MIN_VALUE
        for (index in 0 until data.length()) {
            val item = data.optJSONObject(index) ?: continue
            val id = item.optLong("id")
            if (id <= 0L) continue
            val attributes = item.optJSONObject("attributes") ?: continue
            val names = mutableListOf<String>()
            attributes.optString("canonicalTitle").takeIf { it.isNotBlank() }?.let { names += it }
            attributes.optJSONObject("titles")?.let { titles ->
                for (key in titles.keys()) {
                    titles.optString(key).takeIf { it.isNotBlank() }?.let { names += it }
                }
            }
            val score = when {
                names.any { normalise(it) == wanted } -> 3
                names.any { normalise(it).startsWith(wanted) } -> 2
                else -> 1
            }
            if (score > bestScore) {
                bestScore = score
                best = id
            }
        }
        return best
    }

    private suspend fun readKitsu(id: Long): Node? {
        val attributes = getObject("$KITSU_URL/anime/$id")?.optJSONObject("data")?.optJSONObject("attributes")
            ?: return null
        val sequels = mutableListOf<Long>()
        val prequels = mutableListOf<Long>()
        // Kitsu fills a relationship's `data` node only when it is asked for that
            // side: without the include the answer carries links and no destination, every edge
            // was skipped, and the series drew a single season.
            val edges = getObject(
                "$KITSU_URL/anime/$id/media-relationships?page[limit]=20&include=destination",
            )?.optJSONArray("data")
        if (edges != null) {
            for (index in 0 until edges.length()) {
                val edge = edges.optJSONObject(index) ?: continue
                val role = edge.optJSONObject("attributes")?.optString("role").orEmpty()
                val other = edge.optJSONObject("relationships")
                    ?.optJSONObject("destination")
                    ?.optJSONObject("data")
                    ?: continue
                if (other.optString("type") != "anime") continue
                val otherId = other.optLong("id")
                if (otherId <= 0L) continue
                when (role) {
                    "sequel" -> sequels += otherId
                    "prequel" -> prequels += otherId
                }
            }
        }
        val start = attributes.optString("startDate").takeIf { it.isNotBlank() }?.take(10)
        return Node(
            id = id,
            title = attributes.optString("canonicalTitle"),
            episodes = attributes.optInt("episodeCount").takeIf { it > 0 },
            state = when (attributes.optString("status")) {
                "current" -> State.AIRING
                "finished" -> State.FINISHED
                "tba", "upcoming" -> State.NOT_YET
                else -> State.UNKNOWN
            },
            startDate = start,
            // Kitsu says when the next episode lands but never which one it is, and it keeps no
            // count of what has aired: both stay unknown instead of being counted back from a date.
            nextEpisode = null,
            // A day and no moment: Kitsu's nextRelease carries no time, so this part counts in days.
            nextAirDate = attributes.optString("nextRelease").takeIf { it.isNotBlank() }?.take(10),
            seasonKey = start?.take(4).orEmpty(),
            sequelIds = sequels,
            prequelIds = prequels,
            kind = kindOf(attributes.optString("subtype")),
        )
    }

    // ---- Bangumi ----

    /**
     * Bangumi's own entries. It carries the episode count and the day a part starts, and its related
     * subjects name the sequels and the precursors. It carries no airing status and no count of what
     * has aired, so a part whose status cannot be read off its dates stays unknown.
     */
    private suspend fun bangumiSeasons(
        remoteId: Long?,
        title: String,
        failures: MutableList<String> = mutableListOf(),
    ): List<Season> {
        val start = remoteId ?: bangumiSearch(title) ?: return emptyList()
        val nodes = LinkedHashMap<Long, Node>()
        // A root read that came back with nothing is a failure, not a series with no parts: MAL
        // and AniList already say so, and these four answered «nothing» as if it were the truth.
        val root = readingRoot("bangumi", start, failures) { readBangumi(start) }
        root?.let { nodes[it.id] = it }
        repeat(2) {
            val known = nodes.keys.toSet()
            val wanted = nodes.values.flatMap { it.sequelIds + it.prequelIds }
                .filterNot { it in known }
                // An entry that failed on read after read is not asked again: it is gone, and a
                // chain that keeps failing on it is never cached and never written down.
                .filterNot { isDead("bangumi", it) }
                .distinct()
                .take(MAX_ENTRIES)
            readNeighbours(wanted, failures, source = "bangumi") { id -> readBangumi(id) }.forEach { nodes[it.id] = it }
        }
        if (nodes.isEmpty()) return emptyList()
        // Bangumi dates every episode and the entry itself says neither how many have aired nor when
        // the next one lands, so a running season was drawn with no aired count and no next day while
        // the days it needed were one request away. Read together and once: the cours split below
        // needs the same days.
        val days = enriching("bangumi:dates") { datesOf(nodes.keys.toList()) { bangumiEpisodeDates(it) } }
            .orEmpty()
        val dated = nodes.mapValues { (_, node) -> node.withEpisodeDays(days[node.id].orEmpty()) }
        // A season aired in two cours is one entry here, and only its own episode dates say so.
        val ordered = splitCours(chain(dated, start)) { node -> days[node.id].orEmpty() }
        // The films, the OVAs and the specials of the series are parts of it too, and they are not
        // on the chain: they are gathered beside it, in the order they came out.
        val extras = dated.values
            .filter { node -> node.kind != "series" && ordered.none { it.id == node.id } }
            .sortedBy { it.startDate.orEmpty() }
        // A series of a single entry still has one part, and it is answered like any other: the
        // guide and the strip ask every linked tracker what it knows, and a service that answered
        // «nothing» for a one-season series left its block empty beside a tracker that filled its
        // own. Only a lookup that found no entry at all answers nothing.
        return group(ordered, extras)
    }

    private suspend fun bangumiSearch(title: String): Long? {
        if (title.isBlank()) return null
        val body = JSONObject()
            .put("keyword", title)
            .put("filter", JSONObject().put("type", org.json.JSONArray().put(2)))
            .toString()
        val data = postObject("$BANGUMI_URL/search/subjects", body)?.optJSONArray("data") ?: return null
        val wanted = normalise(title)
        var best: Long? = null
        var bestScore = Int.MIN_VALUE
        for (index in 0 until data.length()) {
            val item = data.optJSONObject(index) ?: continue
            val id = item.optLong("id")
            if (id <= 0L) continue
            val names = listOfNotNull(
                item.optString("name").takeIf { it.isNotBlank() },
                item.optString("name_cn").takeIf { it.isNotBlank() },
            )
            val score = when {
                names.any { normalise(it) == wanted } -> 3
                names.any { normalise(it).startsWith(wanted) } -> 2
                else -> 1
            }
            if (score > bestScore) {
                bestScore = score
                best = id
            }
        }
        return best
    }

    private suspend fun readBangumi(id: Long): Node? {
        val subject = getObject("$BANGUMI_URL/subjects/$id") ?: return null
        val sequels = mutableListOf<Long>()
        val prequels = mutableListOf<Long>()
        val related = getJson("$BANGUMI_URL/subjects/$id/subjects")
        if (related != null) {
            for (index in 0 until related.length()) {
                val item = related.optJSONObject(index) ?: continue
                // Only the anime of the group: a game or an art book is not a part of the series.
                if (item.optInt("type") != 2) continue
                val otherId = item.optLong("id")
                if (otherId <= 0L) continue
                when (item.optString("relation")) {
                    "续集" -> sequels += otherId
                    "前传" -> prequels += otherId
                }
            }
        }
        val start = subject.optString("date").takeIf { it.isNotBlank() }?.take(10)
        val end = subject.optJSONArray("infobox")?.let { box ->
            (0 until box.length())
                .mapNotNull { box.optJSONObject(it) }
                .firstOrNull { it.optString("key") == "播放结束" }
                ?.optString("value")
                // Bangumi writes that day as 2022年9月28日. Keeping only the digits and the dashes
                // left «2022928», which is not ten characters long, so the end was always null and
                // a season that was over was never struck through.
                ?.let { dayOf(it) }
        }
        val today = java.time.LocalDate.now().toString()
        val state = when {
            start == null -> State.UNKNOWN
            start > today -> State.NOT_YET
            end != null && end < today -> State.FINISHED
            // A day it started and no day it ended: an entry still running, which is what Bangumi's
            // own fields say. It used to answer «unknown» here, so a running season never reached
            // the state its next episode is drawn from.
            else -> State.AIRING
        }
        val total = subject.optInt("eps").takeIf { it > 0 }
            ?: subject.optInt("total_episodes").takeIf { it > 0 }
        return Node(
            id = id,
            title = subject.optString("name_cn").ifBlank { subject.optString("name") },
            episodes = total,
            state = state,
            startDate = start,
            nextEpisode = null,
            nextAirDate = null,
            seasonKey = start?.take(4).orEmpty(),
            sequelIds = sequels,
            prequelIds = prequels,
            kind = kindOf(subject.optString("platform")),
        )
    }

    /**
     * A date as a catalogue writes it, as yyyy-mm-dd, or as yyyy-mm when the day is the part it does
     * not know, or null when it names nothing.
     */
    private fun partialDay(value: String): String? {
        val text = value.trim()
        if (text.length < 7 || text[4] != '-' || text[5] !in '0'..'9' || text[6] !in '0'..'9') return null
        val year = text.substring(0, 4).toIntOrNull() ?: return null
        val month = text.substring(5, 7).toIntOrNull() ?: return null
        if (year < 1900 || month !in 1..12) return null
        val day = if (text.length >= 10 && text[7] == '-') text.substring(8, 10).toIntOrNull() ?: 0 else 0
        return if (day in 1..31) {
            String.format(java.util.Locale.ROOT, "%04d-%02d-%02d", year, month, day)
        } else {
            String.format(java.util.Locale.ROOT, "%04d-%02d", year, month)
        }
    }

    /**
     * A day as a catalogue writes it, as yyyy-mm-dd, or null when it names no whole day.
     *
     * Bangumi writes dates as 2022年9月28日, MAL and the rest as 2022-09-28: the three numbers are
     * what both have, and a value that does not hold three of them is not a day.
     */
    private fun dayOf(value: String): String? {
        val numbers = Regex("\\d+").findAll(value).map { it.value }.toList()
        if (numbers.size < 3) return null
        val year = numbers[0].toIntOrNull() ?: return null
        val month = numbers[1].toIntOrNull() ?: return null
        val day = numbers[2].toIntOrNull() ?: return null
        if (year < 1900 || month !in 1..12 || day !in 1..31) return null
        return String.format(java.util.Locale.ROOT, "%04d-%02d-%02d", year, month, day)
    }

    // ---- Simkl ----

    /**
     * Simkl's own entries. An entry carries its episode count, its status and the day it started,
     * and its relations name the entries around it. Simkl keeps no count of what has aired and no
     * day for the next episode, so both stay unknown here.
     *
     * Its relations mix a series with its films, its OVAs and its side stories, and a second season
     * can be filed as an alternative setting of the first: only a sequel or a precursor that is a
     * television or a web series is followed, so a film is never read as the next part of a season.
     */
    private suspend fun simklSeasons(
        remoteId: Long?,
        title: String,
        failures: MutableList<String> = mutableListOf(),
    ): List<Season> {
        val start = remoteId ?: simklSearch(title) ?: return emptyList()
        val nodes = LinkedHashMap<Long, Node>()
        // A root read that came back with nothing is a failure, not a series with no parts: MAL
        // and AniList already say so, and these four answered «nothing» as if it were the truth.
        val root = readingRoot("simkl", start, failures) { readSimkl(start) }
        root?.let { nodes[it.id] = it }
        repeat(2) {
            val known = nodes.keys.toSet()
            val wanted = nodes.values.flatMap { it.sequelIds + it.prequelIds }
                .filterNot { it in known }
                // An entry that failed on read after read is not asked again: it is gone, and a
                // chain that keeps failing on it is never cached and never written down.
                .filterNot { isDead("simkl", it) }
                .distinct()
                .take(MAX_ENTRIES)
            readNeighbours(wanted, failures, source = "simkl") { id -> readSimkl(id) }.forEach { nodes[it.id] = it }
        }
        if (nodes.isEmpty()) return emptyList()
        // Simkl dates every episode and states neither how many have aired nor the day of the next
        // one, so a running season was drawn with no aired count and no next day while both were a
        // request away. Read together, not one entry after another inside the answer's deadline.
        val days = enriching("simkl:dates") { datesOf(nodes.keys.toList()) { simklEpisodeDates(it) } }
            .orEmpty()
        val dated = nodes.mapValues { (_, node) -> node.withEpisodeDays(days[node.id].orEmpty()) }
        val ordered = chain(dated, start)
        // The films, the OVAs and the specials of the series are parts of it too, and they are not
        // on the chain: they are gathered beside it, in the order they came out.
        val extras = dated.values
            .filter { node -> node.kind != "series" && ordered.none { it.id == node.id } }
            .sortedBy { it.startDate.orEmpty() }
        // A series of a single entry still has one part, and it is answered like any other: the
        // guide and the strip ask every linked tracker what it knows, and a service that answered
        // «nothing» for a one-season series left its block empty beside a tracker that filled its
        // own. Only a lookup that found no entry at all answers nothing.
        return group(ordered, extras)
    }

    private suspend fun simklSearch(title: String): Long? {
        if (title.isBlank()) return null
        val url = "$SIMKL_URL/search/anime?q=" +
            java.net.URLEncoder.encode(title, "UTF-8") +
            "&client_id=$simklKey"
        val json = getJson(url) ?: return null
        val wanted = normalise(title)
        var best: Long? = null
        var bestScore = Int.MIN_VALUE
        for (index in 0 until json.length()) {
            val item = json.optJSONObject(index) ?: continue
            val id = item.optJSONObject("ids")?.optLong("simkl_id") ?: continue
            if (id <= 0L) continue
            val names = listOfNotNull(
                item.optString("title").takeIf { it.isNotBlank() },
                item.optString("title_en").takeIf { it.isNotBlank() },
                item.optString("title_romaji").takeIf { it.isNotBlank() },
            )
            val score = when {
                names.any { normalise(it) == wanted } -> 3
                names.any { normalise(it).startsWith(wanted) } -> 2
                else -> 1
            }
            if (score > bestScore) {
                bestScore = score
                best = id
            }
        }
        return best
    }

    private suspend fun readSimkl(id: Long): Node? {
        val entry = getObject("$SIMKL_URL/anime/$id?client_id=$simklKey&ext=full") ?: return null
        val sequels = mutableListOf<Long>()
        val prequels = mutableListOf<Long>()
        val relations = entry.optJSONArray("relations")
        if (relations != null) {
            for (index in 0 until relations.length()) {
                val item = relations.optJSONObject(index) ?: continue
                val kind = item.optString("anime_type")
                if (kind != "tv" && kind != "ona") continue
                val otherId = item.optJSONObject("ids")?.optLong("simkl") ?: continue
                if (otherId <= 0L) continue
                when (item.optString("relation_type")) {
                    "sequel" -> sequels += otherId
                    "prequel" -> prequels += otherId
                }
            }
        }
        val start = entry.optString("first_aired").takeIf { it.isNotBlank() }?.take(10)
        return Node(
            id = id,
            title = entry.optString("title_en").ifBlank { entry.optString("title") },
            episodes = entry.optInt("total_episodes").takeIf { it > 0 },
            state = when (entry.optString("status")) {
                "airing" -> State.AIRING
                "ended" -> State.FINISHED
                // Simkl files an entry it has not started yet as «tba»: a day not reached, not a
                // state nobody knows.
                "tba" -> State.NOT_YET
                else -> State.UNKNOWN
            },
            startDate = start,
            nextEpisode = null,
            nextAirDate = null,
            seasonKey = start?.take(4).orEmpty(),
            sequelIds = sequels,
            prequelIds = prequels,
            kind = kindOf(entry.optString("anime_type")),
        )
    }

    // ---- TMDB ----

    /**
     * TMDB's own seasons, when he has put his own key in the settings.
     *
     * A season there is a season: its number, its episode count and the day it started. TMDB keeps
     * no films or OVAs beside a series, so those never come from here.
     */
    private suspend fun tmdbSeasons(
        remoteId: Long?,
        title: String,
        failures: MutableList<String> = mutableListOf(),
    ): List<Season> {
        val key = tmdbKey() ?: return emptyList()
        val id = remoteId ?: tmdbSearch(title, key) ?: return emptyList()
        val show = getObject("$TMDB_URL/tv/$id?api_key=$key&language=en") ?: return emptyList()
        val seasons = show.optJSONArray("seasons") ?: return emptyList()
        val today = java.time.LocalDate.now().toString()
        return (0 until seasons.length()).mapNotNull { index ->
            val season = seasons.optJSONObject(index) ?: return@mapNotNull null
            val number = season.optInt("season_number")
            // Specials are season zero on TMDB, and they are not a season of the series.
            if (number <= 0) return@mapNotNull null
            val episodes = season.optInt("episode_count").takeIf { it > 0 }
            val air = season.optString("air_date").takeIf { it.isNotBlank() }?.take(10)
            val name = season.optString("name").ifBlank { "Season $number" }
            // TMDB states the air date of every episode of the season, so a season that was aired in
            // two cours is read off those dates: the second cour starts weeks after the first ended,
            // and each half keeps its own count and its own aired count.
            // The season's own episode list is read for every season, not only for the ones long
            // enough to split: it is the only place TMDB states the day the next episode lands, and a
            // season built without it left the sheet's red slot empty for every running TMDB series.
            val dated = enriching("tmdb:season:$number") {
                getObject("$TMDB_URL/tv/$id/season/$number?api_key=$key&language=en")
                    ?.optJSONArray("episodes")
            }
            val dates = dated?.let { array ->
                (0 until array.length()).mapNotNull { at ->
                    val episode = array.optJSONObject(at) ?: return@mapNotNull null
                    val numberInSeason = episode.optInt("episode_number")
                    val day = episode.optString("air_date").take(10)
                    if (numberInSeason <= 0 || day.length != 10) {
                        null
                    } else {
                        // TMDB states a day and no time of day, so a cour split off it counts in days.
                        EpisodeDate(numberInSeason, day)
                    }
                }
            }.orEmpty()
            // A day and no time: the moment stays null on purpose, so the count is in days and no row
            // ever invents hours TMDB did not state.
            val nextDay = dates.map { it.day }.filter { day -> day >= today }.minOrNull()
            // What has aired of the season, read off the dates it states for its own episodes.
            val airedDays = dates.count { it.day <= today }
            val cours = if ((episodes ?: 0) > 12) {
                coursOf(name, episodes, "series", air?.take(4).orEmpty(), dates)
            } else {
                null
            }
            Season(
                number = number,
                parts = cours ?: listOf(
                    Part(
                        title = name,
                        episodes = episodes,
                        state = when {
                            air == null -> State.UNKNOWN
                            air > today -> State.NOT_YET
                            // Started, and still an episode ahead: running.
                            nextDay != null -> State.AIRING
                            // Every episode the season has is dated, and all of them are behind us:
                            // it is over, and TMDB said so with those dates. It used to fall to
                            // unknown, so a completed twelve-episode season read «started <date>»
                            // and was never struck through.
                            // Every episode the season numbers is dated: counting dated entries
                            // let a special filed in the season, or a double-numbered episode,
                            // strike through a season whose last numbered episode has not aired.
                            episodes != null && (1..episodes).all { number ->
                                dates.any { it.number == number }
                            } -> State.FINISHED
                            else -> State.UNKNOWN
                        },
                        startDate = air,
                        nextEpisode = null,
                        nextAirDate = nextDay,
                        aired = airedDays.takeIf { dates.isNotEmpty() },
                        seasonKey = air?.take(4).orEmpty(),
                    ),
                ),
            )
        }
    }

    private fun tmdbKey(): String? = runCatching {
        Injekt.get<tachiyomi.domain.tmdb.service.TmdbPreferences>().apiKey().get().takeIf { it.isNotBlank() }
    }.getOrNull()

    private suspend fun tmdbSearch(title: String, key: String): Long? {
        if (title.isBlank()) return null
        val url = "$TMDB_URL/search/tv?api_key=$key&language=en&query=" +
            java.net.URLEncoder.encode(title, "UTF-8")
        val results = getObject(url)?.optJSONArray("results") ?: return null
        val wanted = normalise(title)
        var best: Long? = null
        var bestScore = Int.MIN_VALUE
        for (index in 0 until results.length()) {
            val item = results.optJSONObject(index) ?: continue
            val id = item.optLong("id")
            if (id <= 0L) continue
            val name = item.optString("name").ifBlank { item.optString("original_name") }
            val score = when {
                normalise(name) == wanted -> 3
                normalise(name).startsWith(wanted) -> 2
                else -> 1
            }
            if (score > bestScore) {
                bestScore = score
                best = id
            }
        }
        return best
    }

    private suspend fun tmdbCandidates(query: String): List<Candidate> {
        val key = tmdbKey() ?: return emptyList()
        val url = "$TMDB_URL/search/tv?api_key=$key&language=en&query=" +
            java.net.URLEncoder.encode(query, "UTF-8")
        val results = getObject(url)?.optJSONArray("results") ?: return emptyList()
        return (0 until results.length()).mapNotNull { index ->
            val item = results.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optLong("id")
            if (id <= 0L) return@mapNotNull null
            Candidate(
                id = id,
                title = item.optString("name").ifBlank { item.optString("original_name") },
                episodes = null,
                year = item.optString("first_air_date").takeIf { it.isNotBlank() }?.take(4),
            )
        }
    }

    // ---- MyAnimeList ----

    private suspend fun malSeasons(
        remoteId: Long?,
        title: String,
        failures: MutableList<String> = mutableListOf(),
        softFailures: MutableList<String> = mutableListOf(),
    ): List<Season> {
        val api = runCatching {
            Injekt.get<eu.kanade.tachiyomi.data.track.TrackerManager>().myAnimeList.relationsApi()
        }.getOrNull() ?: return emptyList()
        val start = remoteId ?: api.searchAnime(title).firstOrNull()?.remote_id?.takeIf { it > 0L }
            ?: return emptyList()
        val nodes = LinkedHashMap<Long, Node>()
        // The root of the chain is read under the same net as its neighbours. Outside it, a failure
        // here escaped to readAnswer and the whole service answer was dropped, or - worse for the
        // cache - came back empty with partial = false.
        readingRoot("mal", start, failures) { readMal(api, start) }
            ?.let { nodes[it.id] = it }
        repeat(2) {
            val known = nodes.keys.toSet()
            val wanted = nodes.values.flatMap { it.sequelIds + it.prequelIds }
                .filterNot { it in known }
                // An entry that failed on read after read is not asked again: it is gone, and a
                // chain that keeps failing on it is never cached and never written down.
                .filterNot { isDead("mal", it) }
                .distinct()
                .take(MAX_ENTRIES)
            readNeighbours(wanted, failures, source = "mal") { id -> readMal(api, id) }.forEach { nodes[it.id] = it }
        }
        if (nodes.isEmpty()) return emptyList()
        // MAL carries no date for the next episode; AniList does, and the two entries are tied by
        // the MAL id. One request fills the running part's "next ep" instead of leaving it empty.
        val enriched = enriching("mal:next") { anilistNextEpisodes(nodes.keys.toList()) }
        val next = enriched ?: emptyMap()
        nodes.replaceAll { id, node ->
            val airing = next[id] ?: return@replaceAll node
            // A day and a moment only travel together: an entry that already has its own date takes
            // AniList's moment only when the two dates agree. A day from one record with a count from
            // another is worse than an honest day-only.
            val sameDay = node.nextAirDate == null || node.nextAirDate == airing.date
            node.copy(
                nextEpisode = node.nextEpisode ?: airing.number,
                nextAirDate = node.nextAirDate ?: airing.date,
                nextAirMillis = node.nextAirMillis ?: airing.atMillis.takeIf { sameDay },
            )
        }
        // A season aired in two cours is one entry here, and only its own episode dates say so.
        // The same dates answer the two facts MAL never states - how much has aired and when the next
        // episode lands - so they are recorded as they are fetched: an entry that turns out not to be
        // split still keeps them instead of throwing them away with the split.
        val lookedDates = mutableMapOf<Long, List<EpisodeDate>>()
        val ordered = splitCours(chain(nodes, start)) { node ->
            enriching("mal:dates:${node.id}") { malEpisodeDates(node.id) }
                ?.takeIf { it.isNotEmpty() }
                ?.also { lookedDates[node.id] = it }
                ?: emptyList()
        }.map { node ->
            // The enrichment's moment is applied to the finished parts, cours included: patching
            // node.cours before splitCours built it never fired, so a split entry stayed day-only.
            val airing = next[node.id] ?: return@map node
            fun patch(part: Part): Part =
                if (part.nextAirMillis == null && part.nextAirDate != null && part.nextAirDate == airing.date) {
                    part.copy(nextAirMillis = airing.atMillis)
                } else {
                    part
                }
            node.copy(
                nextAirMillis = node.nextAirMillis
                    ?: airing.atMillis.takeIf { node.nextAirDate == null || node.nextAirDate == airing.date },
                cours = node.cours?.map { patch(it) },
            )
        }
        // What those dates already say, for the entries the AniList pass did not date. No extra
        // request: the count of days that have passed is what has aired, and the first day still ahead
        // is the next episode. MAL knowing this itself is the point - a fact the first service holds
        // should not depend on a second service being up.
        val dated = ordered.map { node ->
            val dates = lookedDates[node.id]
            if (dates == null || node.cours != null || (node.aired != null && node.nextAirDate != null)) {
                return@map node
            }
            val today = java.time.LocalDate.now().toString()
            val upcoming = dates.filter { it.day > today }.minByOrNull { it.day }
            node.copy(
                aired = node.aired ?: dates.count { it.day <= today },
                nextEpisode = node.nextEpisode ?: upcoming?.number,
                nextAirDate = node.nextAirDate ?: upcoming?.day,
            )
        }
        // Still short of the date after both passes: keep this answer for a few minutes, not six
        // hours, so the next open asks again instead of showing the gap until the afternoon.
        if (enriched == null && dated.any { it.aired == null || it.nextAirDate == null }) {
            softFailures.add("mal:next")
        }
        // The films, the OVAs and the specials of the series are parts of it too, and they are not
        // on the chain: they are gathered beside it, in the order they came out.
        val extras = nodes.values
            .filter { node -> node.kind != "series" && ordered.none { it.id == node.id } }
            .sortedBy { it.startDate.orEmpty() }
        // A series of a single entry still has one part, and it is answered like any other: the
        // guide and the strip ask every linked tracker what it knows, and a service that answered
        // «nothing» for a one-season series left its block empty beside a tracker that filled its
        // own. Only a lookup that found no entry at all answers nothing.
        return group(dated, extras)
    }

    /** One episode a catalogue states: its number, its day, and the moment that day's episode lands. */
    private data class NextEpisode(val number: Int?, val date: String?, val atMillis: Long?)

    /**
     * The next episode AniList knows for each MAL entry: the episode number, the day it lands, and the
     * moment it lands - the moment is what the card and the line above it count to, and dropping it here
     * was what left the two counting to different places.
     */
    private suspend fun anilistNextEpisodes(malIds: List<Long>): Map<Long, NextEpisode> {
        if (malIds.isEmpty()) return emptyMap()
        val query = """
            query (${'$'}ids: [Int]) {
              Page(perPage: 50) {
                media(idMal_in: ${'$'}ids, type: ANIME) {
                  idMal
                  nextAiringEpisode { episode airingAt }
                }
              }
            }
        """.trimIndent()
        val body = JSONObject()
            .put("query", query)
            .put("variables", JSONObject().put("ids", malIds.map { it.toInt() }))
            .toString()
        val json = post(body) ?: return emptyMap()
        val media = json.optJSONObject("data")?.optJSONObject("Page")?.optJSONArray("media") ?: return emptyMap()
        val result = mutableMapOf<Long, NextEpisode>()
        for (index in 0 until media.length()) {
            val item = media.optJSONObject(index) ?: continue
            val malId = item.optLong("idMal")
            if (malId <= 0L) continue
            val next = item.optJSONObject("nextAiringEpisode") ?: continue
            val at = next.optLong("airingAt")
            result[malId] = NextEpisode(
                number = next.optInt("episode").takeIf { it > 0 },
                date = if (at > 0L) {
                    java.time.Instant.ofEpochSecond(at)
                        .atZone(java.time.ZoneId.systemDefault())
                        .toLocalDate()
                        .toString()
                } else {
                    null
                },
                atMillis = at.takeIf { it > 0L }?.times(1000L),
            )
        }
        return result
    }

    /**
     * One MAL entry.
     *
     * It throws on a failed read instead of answering null: null here means "this entry says
     * nothing", and a swallowed exception made a chain cut by failures look complete - which kept it
     * in the six hour cache and let the guide save it as the catalogue's last word.
     */
    private suspend fun readMal(
        api: eu.kanade.tachiyomi.data.track.myanimelist.MyAnimeListApi,
        id: Long,
    ): Node? {
        val details = api.getAnimeDetails(id.toInt())
        val relations = api.getAnimeRelations(id)
        // MAL writes a day it does not know as 00 («2027-04-00»): the month and the year are still
        // the date it states, and it used to be taken as ten characters and then refused as a day.
        val start = partialDay(details.start_date)
        return Node(
            id = id,
            title = details.title,
            episodes = details.total_episodes.takeIf { it > 0L }?.toInt(),
            state = when {
                details.publishing_status.contains("not yet", ignoreCase = true) -> State.NOT_YET
                details.publishing_status.contains("currently", ignoreCase = true) -> State.AIRING
                else -> State.FINISHED
            },
            // The format is what says a film or an OVA is not a season of the series: without it
            // every MAL entry was filed as a series, so a film sat in the strip as another season.
            kind = kindOf(details.publishing_type),
            startDate = start,
            nextEpisode = null,
            nextAirDate = null,
            seasonKey = start?.take(4).orEmpty(),
            sequelIds = relations.filter { it.first == "sequel" }.map { it.second },
            prequelIds = relations.filter { it.first == "prequel" }.map { it.second },
        )
    }
}
