package eu.kanade.tachiyomi.data.catalog

import eu.kanade.tachiyomi.data.tmdb.TmdbClient
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.net.URLEncoder
import java.time.LocalDate
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

/**
 * The rows of the «آخر المسلسلات» page.
 *
 * Three of his sources can serve a feed and they cover different ground: TMDB discovers films and
 * series by language, country and genre; AniList is the only one that knows an anime's own airing
 * dates; and Simkl adds what neither has, the Korean drama catalogue, the premieres that have not
 * started yet, and the upcoming film releases. The anime-only trackers (MAL, Kitsu, Shikimori,
 * Bangumi) repeat what AniList already answers, so a row is read from the source that owns its kind
 * rather than from all of them at once.
 *
 * Two rows are partly extension work: no tracker here carries plays, so the plays row is TMDB's
 * recorded-play genre plus whatever his extensions list under the play words.
 *
 * Nothing here is a per-title lookup: every call is a discovery call, and every answer is a list.
 */
object CatalogFeeds {

    private const val TMDB = "https://api.themoviedb.org/3"
    private const val TMDB_POSTER = "https://image.tmdb.org/t/p/w342"
    private const val ANILIST = "https://graphql.anilist.co"

    private const val TIMEOUT_SECONDS = 20L

    /** Today, written the way AniList writes a date: yyyymmdd. */
    private fun anilistToday(): Int {
        val now = LocalDate.now()
        return now.year * 10000 + now.monthValue * 100 + now.dayOfMonth
    }

    /** The rows that are about what has not come out yet. */
    private val SOON_SECTIONS = setOf(
        CatalogSection.SOON_FILMS,
        CatalogSection.SOON_SERIES,
        CatalogSection.SOON_ANIME,
    )

    /** How many entries one row shows. */
    private const val MAX_ROW = 24

    /** How long one row's answer is reused before it is read again. */
    private const val KEEP_MS = 30 * 60 * 1000L

    private data class Cached(val at: Long, val row: CatalogRow)

    private val cache = mutableMapOf<String, Cached>()

    /**
     * Reads one row.
     *
     * A tracker that cannot be reached answers a row that says so rather than an empty row: an empty
     * section and a broken one look the same on the page otherwise, and he would have no way to tell
     * which one he is looking at.
     */
    suspend fun row(section: CatalogSection, tmdbKey: String, fresh: Boolean = false): CatalogRow {
        // The key is part of the cache key: a row read before he entered his TMDB key used to sit
        // there for half an hour and keep answering nothing.
        val cacheKey = section.key + "|" + tmdbKey.trim()
        synchronized(cache) {
            val kept = cache[cacheKey]
            if (!fresh && kept != null && System.currentTimeMillis() - kept.at < KEEP_MS) return kept.row
        }
        val row = try {
            read(section, tmdbKey.trim())
        } catch (cancelled: CancellationException) {
            // A cancelled read is not a failed one. runCatching caught this too, so a refresh - which
            // cancels the job before it - turned its in-flight reads into failed rows and cleared the
            // spinner while the new job was still reading.
            throw cancelled
        } catch (throwable: Throwable) {
            CatalogRow(section, emptyList(), failed = true)
        }
        // Only a row that was actually read is kept. A row that failed - the network was down, a key
        // was refused, a tracker answered an error - used to be cached like a good one and served
        // for half an hour after the reason was gone, so opening the page again showed the same
        // failure while the same request would have worked.
        if (!row.failed) {
            synchronized(cache) { cache[cacheKey] = Cached(System.currentTimeMillis(), row) }
        }
        return row
    }

    fun forget() {
        synchronized(cache) { cache.clear() }
    }

    /** Why one row's reads failed, so an empty row can say the reason instead of one sentence. */
    private class Reads {
        var failure: CatalogFailure? = null

        fun note(cause: CatalogFailure) {
            if (failure == null) failure = cause
        }
    }

    /** A source answered with an error code rather than a list. */
    private class HttpStatus(val source: String, val code: Int) : IOException("$source answered $code")

    private suspend fun read(section: CatalogSection, key: String): CatalogRow {
        val reads = Reads()
        val items = when (section) {
            CatalogSection.ARABIC ->
                quiet(reads, "TMDB") {
                    tmdb(
                        reads,
                        key,
                        "/discover/movie",
                        "with_original_language=ar&sort_by=primary_release_date.desc",
                        CatalogKind.FILM,
                        pages = 2,
                    )
                } +
                    quiet(reads, "TMDB") {
                        tmdb(
                            reads,
                            key,
                            "/discover/tv",
                            "with_original_language=ar&sort_by=first_air_date.desc",
                            CatalogKind.SERIES,
                            pages = 2,
                        )
                    }

            // Simkl's Korean drama catalogue is 500 titles deep and carries an overview and a
            // trailer for each; TMDB answers what is newest, which is what this page is about.
            CatalogSection.KOREAN ->
                quiet(reads, "TMDB") {
                    tmdb(
                        reads,
                        key,
                        "/discover/tv",
                        "with_original_language=ko&sort_by=first_air_date.desc",
                        CatalogKind.SERIES,
                    )
                } +
                    // A TMDB call, so a failure blames TMDB: labelled «Simkl» it sent him to the
                    // wrong source, which he had not asked and which had not answered.
                    quiet(reads, "TMDB") {
                        tmdb(
                            reads,
                            key,
                            "/discover/movie",
                            "with_original_language=ko&sort_by=primary_release_date.desc",
                            CatalogKind.FILM,
                            pages = 2,
                        )
                    } +
                    quiet(reads, "Simkl") { CatalogSimkl.genre("tv", "korean-drama") }

            CatalogSection.ASIAN ->
                quiet(reads, "TMDB") {
                    tmdb(
                        reads,
                        key,
                        "/discover/tv",
                        "with_original_language=zh&sort_by=first_air_date.desc",
                        CatalogKind.SERIES,
                    )
                } +
                    quiet(reads, "TMDB") {
                        tmdb(
                            reads,
                            key,
                            "/discover/tv",
                            "with_original_language=th&sort_by=first_air_date.desc",
                            CatalogKind.SERIES,
                            pages = 2,
                        )
                    } +
                    quiet(reads, "TMDB") {
                        tmdb(
                            reads,
                            key,
                            "/discover/movie",
                            "with_original_language=zh&sort_by=primary_release_date.desc",
                            CatalogKind.FILM,
                            pages = 2,
                        )
                    }

            CatalogSection.INDIAN ->
                quiet(reads, "TMDB") {
                    tmdb(
                        reads,
                        key,
                        "/discover/movie",
                        "with_original_language=hi&sort_by=primary_release_date.desc",
                        CatalogKind.FILM,
                    )
                } +
                    quiet(reads, "TMDB") {
                        tmdb(
                            reads,
                            key,
                            "/discover/tv",
                            "with_original_language=hi&sort_by=first_air_date.desc",
                            CatalogKind.SERIES,
                            pages = 2,
                        )
                    }

            // A recorded play is a television film to TMDB, which is the nearest thing a tracker has:
            // there is no «play» genre anywhere. The extensions are where plays really live, so the
            // row is both, and a play an extension has opens as the entry it is.
            CatalogSection.PLAYS ->
                quiet(reads, "TMDB") {
                    tmdb(
                        reads,
                        key,
                        "/discover/tv",
                        "with_original_language=ar&with_genres=10770&sort_by=first_air_date.desc",
                        CatalogKind.SERIES,
                    )
                } +
                    quiet(reads, "extensions") { CatalogExtensionSearch.plays() }

            // Programmes are the television genres: talk, news and reality.
            CatalogSection.EGYPTIAN_PROGRAMS ->
                quiet(reads, "TMDB") {
                    tmdb(
                        reads,
                        key,
                        "/discover/tv",
                        "with_origin_country=EG&with_genres=10767%7C10763%7C10764&sort_by=first_air_date.desc",
                        CatalogKind.SERIES,
                    )
                }

            CatalogSection.ARABIC_PROGRAMS ->
                quiet(reads, "TMDB") {
                    tmdb(
                        reads,
                        key,
                        "/discover/tv",
                        "with_original_language=ar&with_genres=10767%7C10763%7C10764&sort_by=first_air_date.desc",
                        CatalogKind.SERIES,
                    )
                }

            // Both lists are "what is popular now", so they are woven rather than stacked: a row
            // that put one source's twenty above the other's would never show the second at all.
            CatalogSection.ANIME -> interleave(
                listOf(
                    quiet(reads, "AniList") { anilist(ANILIST_AIRING, upcoming = false) },
                    quiet(reads, "Simkl") { CatalogSimkl.trending("anime") },
                ),
            )

            CatalogSection.SOON_FILMS -> interleave(
                listOf(
                    quiet(reads, "TMDB") { tmdb(reads, key, "/movie/upcoming", "", CatalogKind.FILM, upcoming = true) },
                    quiet(reads, "Simkl") { CatalogSimkl.movieReleases() },
                ),
            )

            CatalogSection.SOON_SERIES -> interleave(
                listOf(
                    quiet(reads, "TMDB") {
                        tmdb(
                            reads,
                            key,
                            "/discover/tv",
                            "sort_by=popularity.desc&first_air_date.gte=" + LocalDate.now().toString(),
                            CatalogKind.SERIES,
                            upcoming = true,
                        )
                    },
                    quiet(reads, "Simkl") { CatalogSimkl.premieresSoon("tv") },
                ),
            )

            CatalogSection.SOON_ANIME -> interleave(
                listOf(
                    quiet(reads, "AniList") {
                        anilist(ANILIST_UPCOMING, upcoming = true, today = anilistToday())
                    },
                    quiet(reads, "Simkl") { CatalogSimkl.premieresSoon("anime") },
                ),
            )
        }

        // A «قريبًا» row holds only what is still ahead: a date that has passed is not soon, however
        // the tracker sorted it, and the film window TMDB answers includes what is already out.
        val today = LocalDate.now().toString()
        val thisYear = LocalDate.now().year
        val dated = if (section in SOON_SECTIONS) {
            items.filter { item ->
                if (item.airDate != null) {
                    // A date that has gone is not soon, whatever the tracker's list says.
                    item.airDate >= today
                } else {
                    // Nothing but a year: a year that has gone is not soon either, and an entry with
                    // neither a date nor a year would sit in «قريبًا» for ever.
                    (item.year?.toIntOrNull() ?: 0) >= thisYear
                }
            }
        } else {
            // The ordinary rows are discovery calls sorted by date with no upper bound, so they
            // opened on titles that are not out yet - often with no poster, because a poster for an
            // unreleased title is often not there either. A release date ahead of today is not new.
            // AniList's date is a next-episode date, which is ahead for a series that is airing, so
            // it is left alone: only the sources whose date is a release date are filtered.
            items.filter { item ->
                val releaseDated = item.sourceId == "tmdb" || item.sourceId == "simkl"
                !releaseDated || item.airDate == null || item.airDate <= today
            }
        }
        val distinct = dated
            .distinctBy { it.key }
            // TMDB and Simkl both carry the same title; the row shows it once, from whichever
            // source answered first, which is the one that owns the row's kind.
            .distinctBy { it.title.trim().lowercase() }
            // By the date the row is about, not by the order a source happened to answer in: the
            // newest twenty-four are the newest, not the most popular of one page.
            .sortedWith(
                if (section in SOON_SECTIONS) {
                    compareBy { it.airDate ?: "9999-99-99" }
                } else {
                    compareByDescending { it.airDate ?: "" }
                },
            )
            .take(MAX_ROW)
        // A row is only broken when nothing at all came back: one source failing is not the row.
        val reason = reads.failure.takeIf { distinct.isEmpty() }
        return CatalogRow(section, distinct, failed = reason != null, reason = reason)
    }

    /**
     * Two sources' answers woven into one row, first from one, first from the other, and so on.
     *
     * Stacking them would mean the second source never appears: a tracker answers twenty and the row
     * holds twenty-four, so the whole of the second list would be cut off the end.
     */
    private fun interleave(lists: List<List<CatalogItem>>): List<CatalogItem> {
        val longest = lists.maxOfOrNull { it.size } ?: 0
        val out = mutableListOf<CatalogItem>()
        for (index in 0 until longest) {
            lists.forEach { list -> list.getOrNull(index)?.let { out += it } }
        }
        return out
    }

    /**
     * One source failing is not the row failing: the row keeps what the other sources answered, and
     * the failure is only counted so a row that ends up empty can say it was broken rather than
     * merely empty.
     */
    private suspend fun quiet(reads: Reads, source: String, block: suspend () -> List<CatalogItem>): List<CatalogItem> =
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (status: HttpStatus) {
            reads.note(CatalogFailure.Http(status.source, status.code))
            emptyList()
        } catch (throwable: Throwable) {
            reads.note(CatalogFailure.Unreachable(source, throwable.javaClass.simpleName))
            emptyList()
        }

    // ---- TMDB ----

    private suspend fun tmdb(
        reads: Reads,
        key: String,
        path: String,
        query: String,
        kind: CatalogKind,
        upcoming: Boolean = false,
        pages: Int = 1,
    ): List<CatalogItem> {
        if (key.isBlank()) {
            reads.note(CatalogFailure.MissingTmdbKey)
            return emptyList()
        }
        val url = buildString {
            append(TMDB).append(path)
            append("?")
            // A v4 read token is a bearer token, not a parameter: sent as api_key it answers 401.
            if (!TmdbClient.isReadToken(key)) {
                append("api_key=").append(URLEncoder.encode(key, "UTF-8")).append("&")
            }
            append("language=").append(appLanguage())
            if (query.isNotEmpty()) append("&").append(query)
        }
        // One page holds twenty entries and a busy week has more: the row read one page, so its
        // twenty-fourth release was the last one he could ever see.
        return (1..pages.coerceAtLeast(1)).flatMap { page ->
            val json = getJson(url + "&page=" + page, "TMDB", key) ?: return@flatMap emptyList()
            readTmdbPage(json, kind, upcoming)
        }
    }

    private fun readTmdbPage(json: JSONObject, kind: CatalogKind, upcoming: Boolean): List<CatalogItem> {
        val results = json.optJSONArray("results") ?: return emptyList()
        return (0 until results.length()).mapNotNull { index ->
            val item = results.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optInt("id").toLong()
            if (id <= 0L) return@mapNotNull null
            val title = item.optString("title")
                .ifBlank { item.optString("name") }
                .ifBlank { item.optString("original_title") }
                .ifBlank { item.optString("original_name") }
            if (title.isBlank()) return@mapNotNull null
            CatalogItem(
                sourceId = "tmdb",
                remoteId = id,
                kind = kind,
                title = title,
                posterUrl = item.optString("poster_path")
                    .takeIf { it.isNotBlank() && it != "null" }
                    ?.let { TMDB_POSTER + it },
                year = (item.optString("release_date").ifBlank { item.optString("first_air_date") })
                    .take(4)
                    .takeIf { it.length == 4 },
                description = item.optString("overview").takeIf { it.isNotBlank() },
                airDate = item.optString("release_date").ifBlank { item.optString("first_air_date") }
                    .takeIf { it.isNotBlank() },
                score = item.optDouble("vote_average").takeIf { !it.isNaN() && it > 0.0 },
                upcoming = upcoming,
            )
        }
    }

    // ---- AniList ----

    private suspend fun anilist(
        query: String,
        upcoming: Boolean,
        pages: Int = 1,
        /** Today as AniList writes a date (yyyymmdd), for the query that asks what is still ahead. */
        today: Int? = null,
    ): List<CatalogItem> = (1..pages.coerceAtLeast(1)).flatMap { page ->
        anilistPage(query, upcoming, page, today)
    }

    private suspend fun anilistPage(query: String, upcoming: Boolean, page: Int, today: Int?): List<CatalogItem> {
        val variables = JSONObject().put("page", page).put("perPage", 24)
        // A query that declares the variable is given it, and one that does not is not: GraphQL
        // refuses a variable the query never uses.
        today?.let { variables.put("today", it) }
        val body = JSONObject()
            .put("query", query)
            .put("variables", variables)
            .toString()
        val request = Request.Builder()
            .url(ANILIST)
            .header("User-Agent", "Aniyomi")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        val json = withContext(Dispatchers.IO) {
            val call = Injekt.get<NetworkHelper>().client.newCall(request)
            call.timeout().timeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            call.execute().use { response ->
                if (!response.isSuccessful) throw HttpStatus("AniList", response.code)
                JSONObject(response.body.string())
            }
        }
        val media = json.optJSONObject("data")
            ?.optJSONObject("Page")
            ?.optJSONArray("media")
            ?: return emptyList()
        return (0 until media.length()).mapNotNull { index ->
            val item = media.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optLong("id")
            if (id <= 0L) return@mapNotNull null
            val title = item.optJSONObject("title")
                ?.let { it.optString("english").ifBlank { it.optString("romaji") } }
                .orEmpty()
            if (title.isBlank()) return@mapNotNull null
            val start = item.optJSONObject("startDate")
            val year = start?.optInt("year")?.takeIf { it > 0 }?.toString()
            val month = start?.optInt("month") ?: 0
            val day = start?.optInt("day") ?: 0
            val date = if (year != null && month > 0 && day > 0) {
                // Locale.ROOT: with the app in Arabic the default locale writes Arabic-Indic digits,
                // and this date is compared and parsed as a date everywhere else in the app.
                String.format(java.util.Locale.ROOT, "%04d-%02d-%02d", year.toInt(), month, day)
            } else {
                null
            }
            CatalogItem(
                sourceId = "anilist",
                remoteId = id,
                kind = CatalogKind.ANIME,
                title = title,
                posterUrl = item.optJSONObject("coverImage")?.optString("large")?.takeIf { it.isNotBlank() },
                year = year,
                description = item.optString("description")
                    .replace(TAG, "")
                    .replace(BREAK, " ")
                    .takeIf { it.isNotBlank() },
                airDate = item.optJSONObject("nextAiringEpisode")?.optLong("airingAt")
                    ?.takeIf { it > 0L }
                    ?.let {
                        java.time.Instant.ofEpochSecond(
                            it,
                        ).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString()
                    }
                    ?: date,
                score = item.optInt("averageScore").takeIf { it > 0 }?.div(10.0),
                upcoming = upcoming,
            )
        }
    }

    /**
     * The language TMDB is asked in: the app's own, so an Arabic app gets Arabic titles and
     * descriptions where TMDB has them. A field TMDB has no translation for comes back empty, and
     * the detail page asks again in English for that one title.
     */
    private fun appLanguage(): String = Locale.getDefault().language.ifBlank { "en" }

    private val TAG = Regex("<[^>]*>")
    private val BREAK = Regex("\\s+")

    private suspend fun getJson(url: String, source: String, key: String? = null): JSONObject? =
        withContext(Dispatchers.IO) {
            val builder = Request.Builder()
                .url(url)
                .header("User-Agent", "Aniyomi")
            // A v4 read token travels as a bearer token; a v3 key travels in the URL.
            if (key != null && TmdbClient.isReadToken(key)) {
                builder.header("Authorization", "Bearer ${key.trim()}")
            }
            val call = Injekt.get<NetworkHelper>().client.newCall(builder.build())
            call.timeout().timeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            call.execute().use { response ->
                if (!response.isSuccessful) throw HttpStatus(source, response.code)
                JSONObject(response.body.string())
            }
        }

    private val ANILIST_AIRING = """
        query (${'$'}page: Int, ${'$'}perPage: Int) {
          Page(page: ${'$'}page, perPage: ${'$'}perPage) {
            media(type: ANIME, sort: TRENDING_DESC, isAdult: false) {
              id
              title { romaji english }
              coverImage { large }
              description
              startDate { year month day }
              averageScore
              nextAiringEpisode { airingAt }
            }
          }
        }
    """.trimIndent()

    private val ANILIST_UPCOMING = """
        query (${'$'}page: Int, ${'$'}perPage: Int, ${'$'}today: FuzzyDateInt) {
          Page(page: ${'$'}page, perPage: ${'$'}perPage) {
            media(type: ANIME, status: NOT_YET_RELEASED, sort: START_DATE, isAdult: false, startDate_greater: ${'$'}today) {
              id
              title { romaji english }
              coverImage { large }
              description
              startDate { year month day }
              averageScore
            }
          }
        }
    """.trimIndent()
}
