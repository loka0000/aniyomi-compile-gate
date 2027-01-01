package eu.kanade.tachiyomi.data.catalog

import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.data.tmdb.TmdbClient
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.simkl.SimklApi
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.util.AppLocale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import tachiyomi.domain.tmdb.service.TmdbPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * The item page's data: one title, asked about by name.
 *
 * Simkl answers with the richest record of the three (overview, dates, status, genres, trailer and
 * the whole episode list), TMDB answers for the films and series it discovered, and AniList answers
 * for anime with its dates and its episode count. A tracker that cannot be reached leaves the page
 * with what the card already had rather than an empty screen.
 */
object CatalogDetailLoader {

    private const val TMDB = "https://api.themoviedb.org/3"
    private const val TMDB_POSTER = "https://image.tmdb.org/t/p/w342"
    private const val ANILIST = "https://graphql.anilist.co"
    private const val SIMKL_API = "https://api.simkl.com"
    private const val SIMKL_POSTERS = "https://simkl.in/posters/"

    private const val TIMEOUT_SECONDS = 25L
    private const val MAX_EPISODES = 300

    /** How many seasons of a series the page reads: enough for the page to open in a moment. */
    private const val TMDB_SEASON_LIMIT = 5

    suspend fun load(item: CatalogItem): CatalogDetail = when (item.sourceId) {
        "simkl" -> runCatching { simkl(item) }
        "tmdb" -> runCatching { tmdb(item) }
        "anilist" -> runCatching { anilist(item) }
        else -> Result.failure(IOException("no source"))
    }.getOrElse { throwable ->
        // The page says why it is empty. A missing TMDB key left it blank with nothing at all, while
        // the rows above it already said «القسم ده محتاج مفتاح TMDB من الإعدادات».
        fallback(item).copy(
            failure = when {
                throwable is MissingTmdbKey -> CatalogFailure.MissingTmdbKey
                // A key the source refused is not the source being out of reach: saying so sent him
                // to check his network for a key that was wrong or revoked.
                throwable is RejectedKey -> CatalogFailure.RejectedKey(throwable.source)
                // A 500 or a 429 is the tracker answering, not the tracker being out of reach: it
                // used to become a plain IOException, so the page said «مش قادر أوصل» for both.
                throwable is HttpStatus -> CatalogFailure.Http(throwable.source, throwable.code)
                else -> CatalogFailure.Unreachable(item.sourceId, throwable.javaClass.simpleName)
            },
        )
    }

    /** The TMDB key is not set, which is a different thing from TMDB being unreachable. */
    private class MissingTmdbKey : IOException("no TMDB key")

    /** A key was sent and the source refused it, which is not the same as being out of reach. */
    private class RejectedKey(val source: String) : IOException("$source refused the key")

    /** A source answered with an error status, which is not the same as being out of reach. */
    private class HttpStatus(val source: String, val code: Int) : IOException("$source answered $code")

    /** What the page can still say when the tracker could not be asked. */
    private fun fallback(item: CatalogItem) = CatalogDetail(
        title = item.title,
        posterUrl = item.posterUrl,
        description = item.description,
        startDate = item.airDate,
        endDate = null,
        status = null,
        genres = emptyList(),
        runtimeMinutes = null,
        trailerUrl = item.trailerUrl,
        episodes = emptyList(),
        failed = true,
    )

    // ---- Simkl ----

    private suspend fun simkl(item: CatalogItem): CatalogDetail {
        val type = when (item.kind) {
            CatalogKind.FILM -> "movies"
            CatalogKind.ANIME -> "anime"
            CatalogKind.SERIES -> "tv"
        }
        val root = JSONObject(get("$SIMKL_API/$type/${item.remoteId}?${simklParams()}", withSimklToken = true))
        val trailers = root.optJSONArray("trailers")
        val episodes = if (type == "movies") {
            emptyList()
        } else {
            val array = runCatching {
                JSONArray(get("$SIMKL_API/$type/episodes/${item.remoteId}?${simklParams()}", true))
            }
                .getOrNull()
            readSimklEpisodes(array)
        }

        return CatalogDetail(
            title = root.optString("title").ifBlank { item.title },
            posterUrl = root.optString("poster").takeIf { it.isNotBlank() }?.let { SIMKL_POSTERS + it + "_m.webp" }
                ?: item.posterUrl,
            description = root.optString("overview").takeIf { it.isNotBlank() } ?: item.description,
            startDate = root.optString("first_aired").takeIf { it.isNotBlank() }?.take(10),
            endDate = root.optString("last_aired").takeIf { it.isNotBlank() }?.take(10),
            status = root.optString("status").takeIf { it.isNotBlank() },
            genres = readStrings(root.optJSONArray("genres")),
            runtimeMinutes = root.optInt("runtime").takeIf { it > 0 },
            trailerUrl = youtube(trailers) ?: item.trailerUrl,
            episodes = episodes,
        )
    }

    private fun readSimklEpisodes(array: JSONArray?): List<CatalogEpisode> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val episode = array.optJSONObject(index) ?: return@mapNotNull null
            val number = episode.optInt("episode")
            if (number <= 0) return@mapNotNull null
            CatalogEpisode(
                number = number,
                season = episode.optInt("season").takeIf { it > 0 },
                title = episode.optString("title").takeIf { it.isNotBlank() },
                airDate = episode.optString("date").takeIf { it.isNotBlank() }?.take(10),
                description = episode.optString("description").takeIf { it.isNotBlank() },
            )
        }.take(MAX_EPISODES)
    }

    private fun youtube(trailers: JSONArray?): String? {
        if (trailers == null) return null
        val keys = (0 until trailers.length()).mapNotNull { index ->
            trailers.optJSONObject(index)?.optString("youtube")?.takeIf { it.isNotBlank() }
        }
        return keys.firstOrNull()?.let { "https://www.youtube.com/watch?v=$it" }
    }

    // ---- TMDB ----

    private suspend fun tmdb(item: CatalogItem): CatalogDetail {
        val key = Injekt.get<TmdbPreferences>().apiKey().get()
        if (key.isBlank()) throw MissingTmdbKey()
        val path = if (item.kind == CatalogKind.FILM) "movie" else "tv"
        val language = AppLocale.language()
        var root = JSONObject(
            get(
                "$TMDB/$path/${item.remoteId}?${keyParam(key)}language=$language&append_to_response=videos",
                bearer = bearerOf(key),
            ),
        )
        // TMDB has no Arabic text for everything: when it answers without one, the page asks again
        // in English for this one title rather than showing a card with no description at all.
        if (language != "en" && root.optString("overview").isBlank()) {
            root = JSONObject(
                get(
                    "$TMDB/$path/${item.remoteId}?${keyParam(key)}language=en&append_to_response=videos",
                    bearer = bearerOf(key),
                ),
            )
        }
        val videos = root.optJSONObject("videos")?.optJSONArray("results")
        val trailer = videos?.let { list ->
            (0 until list.length())
                .mapNotNull { list.optJSONObject(it) }
                .firstOrNull {
                    it.optString("site").equals("YouTube", true) &&
                        it.optString("type").equals("Trailer", true)
                }
                ?.optString("key")
                ?.takeIf { it.isNotBlank() }
        }?.let { "https://www.youtube.com/watch?v=$it" }

        val seasons = root.optInt("number_of_seasons")
        val episodes = if (item.kind == CatalogKind.FILM) {
            emptyList()
        } else {
            tmdbEpisodes(item.remoteId, key, seasons)
        }

        val runtime = if (item.kind == CatalogKind.FILM) {
            root.optInt("runtime").takeIf { it > 0 }
        } else {
            root.optJSONArray("episode_run_time")?.let { array ->
                (0 until array.length()).map { array.optInt(it) }.firstOrNull { it > 0 }
            }
        }

        return CatalogDetail(
            title = root.optString("title").ifBlank { root.optString("name") }.ifBlank { item.title },
            posterUrl = root.optString("poster_path").takeIf { it.isNotBlank() }?.let { TMDB_POSTER + it }
                ?: item.posterUrl,
            description = root.optString("overview").takeIf { it.isNotBlank() } ?: item.description,
            startDate = root.optString("release_date").ifBlank { root.optString("first_air_date") }
                .takeIf { it.isNotBlank() },
            endDate = root.optString("last_air_date").takeIf { it.isNotBlank() },
            status = root.optString("status").takeIf { it.isNotBlank() },
            genres = readStrings(
                root.optJSONArray("genres")?.let { array ->
                    JSONArray((0 until array.length()).mapNotNull { array.optJSONObject(it)?.optString("name") })
                },
            ),
            runtimeMinutes = runtime,
            trailerUrl = trailer ?: item.trailerUrl,
            episodes = episodes,
            // The page reads at most this many seasons; when there are more it says so.
            seasonsShown = if (item.kind != CatalogKind.FILM &&
                seasons > TMDB_SEASON_LIMIT
            ) {
                TMDB_SEASON_LIMIT
            } else {
                null
            },
        )
    }

    private suspend fun tmdbEpisodes(tvId: Long, key: String, seasons: Int): List<CatalogEpisode> {
        if (seasons <= 0) return emptyList()
        val out = mutableListOf<CatalogEpisode>()
        // A page with two hundred episodes is a page nobody scrolls; the seasons are capped so the
        // screen opens in a moment instead of after twenty calls. The page says how far it goes.
        for (season in 1..minOf(seasons, TMDB_SEASON_LIMIT)) {
            val root = runCatching {
                JSONObject(
                    get(
                        "$TMDB/tv/$tvId/season/$season?${keyParam(key)}language=en",
                        bearer = bearerOf(key),
                    ),
                )
            }.getOrNull() ?: continue
            val array = root.optJSONArray("episodes") ?: continue
            for (index in 0 until array.length()) {
                val episode = array.optJSONObject(index) ?: continue
                val number = episode.optInt("episode_number")
                if (number <= 0) continue
                out += CatalogEpisode(
                    number = number,
                    season = season,
                    title = episode.optString("name").takeIf { it.isNotBlank() },
                    airDate = episode.optString("air_date").takeIf { it.isNotBlank() },
                    description = episode.optString("overview").takeIf { it.isNotBlank() },
                )
            }
            if (out.size >= MAX_EPISODES) break
        }
        return out.take(MAX_EPISODES)
    }

    // ---- AniList ----

    private suspend fun anilist(item: CatalogItem): CatalogDetail {
        val body = JSONObject()
            .put("query", ANILIST_QUERY)
            .put("variables", JSONObject().put("id", item.remoteId))
            .toString()
        val root = JSONObject(
            post(ANILIST, body),
        ).optJSONObject("data")?.optJSONObject("Media") ?: throw IOException("AniList answered nothing")

        val start = root.optJSONObject("startDate")
        val end = root.optJSONObject("endDate")
        val trailer = root.optJSONObject("trailer")
        val total = root.optInt("episodes")
        val episodes = if (total > 0) {
            (1..minOf(total, MAX_EPISODES)).map { number ->
                CatalogEpisode(number = number, season = null, title = null, airDate = null, description = null)
            }
        } else {
            emptyList()
        }

        return CatalogDetail(
            title = root.optJSONObject("title")
                ?.let { it.optString("english").ifBlank { it.optString("romaji") } }
                .orEmpty()
                .ifBlank { item.title },
            posterUrl = root.optJSONObject("coverImage")?.optString("large")?.takeIf { it.isNotBlank() }
                ?: item.posterUrl,
            description = root.optString("description").takeIf { it.isNotBlank() } ?: item.description,
            startDate = anilistDate(start),
            endDate = anilistDate(end),
            status = root.optString("status").takeIf { it.isNotBlank() },
            genres = readStrings(root.optJSONArray("genres")),
            runtimeMinutes = root.optInt("duration").takeIf { it > 0 },
            trailerUrl = trailer?.takeIf { it.optString("site").equals("YouTube", true) }
                ?.optString("id")
                ?.takeIf { it.isNotBlank() }
                ?.let { "https://www.youtube.com/watch?v=$it" }
                ?: item.trailerUrl,
            episodes = episodes,
        )
    }

    private fun anilistDate(date: JSONObject?): String? {
        if (date == null) return null
        val year = date.optInt("year")
        val month = date.optInt("month")
        val day = date.optInt("day")
        if (year <= 0 || month <= 0 || day <= 0) return null
        // Locale.ROOT: the app in Arabic would write Arabic-Indic digits into a date the rest of the
        // app parses as a date.
        return String.format(Locale.ROOT, "%04d-%02d-%02d", year, month, day)
    }

    // ---- shared ----

    private fun readStrings(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { array.optString(it).takeIf { value -> value.isNotBlank() } }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun simklParams(): String =
        "client_id=" +
            encode(SimklApi.CLIENT_ID) +
            "&app-name=aniyomi&app-version=" +
            encode(BuildConfig.VERSION_NAME)

    /** The key as a query parameter, or nothing when the key is a read token. */
    private fun keyParam(key: String): String =
        if (TmdbClient.isReadToken(key)) "" else "api_key=${encode(key)}&"

    /** The same key as the header a read token goes in, or null for an ordinary one. */
    private fun bearerOf(key: String): String? = key.takeIf { TmdbClient.isReadToken(it) }

    /**
     * Which source a request was for, as the name the page prints when it fails.
     *
     * The failure used to carry the request URL, and a TMDB or Simkl request carries his key in it:
     * the key was printed in the middle of an Arabic sentence, and in any screenshot he sent. The rows
     * above the page already name their source; the item page names it the same way.
     */
    private fun sourceName(url: String): String = when {
        url.startsWith(ANILIST) -> "anilist"
        url.startsWith(SIMKL_API) -> "simkl"
        else -> "tmdb"
    }

    private suspend fun get(
        url: String,
        withSimklToken: Boolean = false,
        bearer: String? = null,
    ): String = withContext(Dispatchers.IO) {
        val body = fetch(url, withSimklToken, bearer)
        // A token the server no longer accepts must not empty the page: the catalogue answers
        // without one, so the call is made again anonymously, the same way the rows do it.
        if (body == null && withSimklToken) fetch(url, withToken = false, bearer = bearer) else body
    } ?: throw RejectedKey(if (withSimklToken) "simkl" else "tmdb")

    private fun fetch(url: String, withToken: Boolean, bearer: String? = null): String? {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", "Aniyomi v${BuildConfig.VERSION_NAME}")
        // A v4 read token is a bearer token, not a parameter: sent as api_key it answers 401, so
        // the rows loaded and every item page said the tracker could not be reached.
        bearer?.let { builder.header("Authorization", "Bearer $it") }
        if (withToken) {
            runCatching { Injekt.get<TrackerManager>().simkl.restoreToken()?.accessToken }
                .getOrNull()
                ?.let { builder.header("Authorization", "Bearer $it") }
        }
        val call = Injekt.get<NetworkHelper>().client.newCall(builder.build())
        call.timeout().timeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        return call.execute().use { response ->
            when {
                response.isSuccessful -> response.body.string()
                response.code == 401 || response.code == 403 -> null
                else -> throw HttpStatus(sourceName(url), response.code)
            }
        }
    }

    private suspend fun post(url: String, body: String): String = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Aniyomi v${BuildConfig.VERSION_NAME}")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        val call = Injekt.get<NetworkHelper>().client.newCall(request)
        call.timeout().timeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        call.execute().use { response ->
            if (!response.isSuccessful) throw HttpStatus(sourceName(url), response.code)
            response.body.string()
        }
    }

    private val ANILIST_QUERY = """
        query (${'$'}id: Int) {
          Media(id: ${'$'}id) {
            title { romaji english }
            description
            startDate { year month day }
            endDate { year month day }
            status
            genres
            duration
            episodes
            trailer { site id }
            coverImage { large }
          }
        }
    """.trimIndent()
}
