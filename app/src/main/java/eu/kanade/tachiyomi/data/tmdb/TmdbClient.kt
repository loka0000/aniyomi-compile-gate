package eu.kanade.tachiyomi.data.tmdb

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * TMDB lookups: the details card on a title page and the episode titles in the player. Every call
 * uses the key the user typed in settings; the app ships with no key of its own.
 */
object TmdbClient {

    private const val BASE = "https://api.themoviedb.org/3"
    private const val POSTER_BASE = "https://image.tmdb.org/t/p/w500"

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    /**
     * The key to call TMDB with: the one the user saved in settings. Nothing is bundled in the app,
     * because anything inside an APK can be read out of it.
     */
    fun key(fromSettings: String): String = fromSettings.trim()

    /**
     * True when the stored value is a v4 read token rather than a v3 API key.
     *
     * TMDB's site hands out both, one under the other, and a read token sent as `api_key=` answers
     * 401 on every call while looking perfectly fine in settings. The two are told apart by their
     * shape: a read token is a JWT and starts with `eyJ`.
     */
    fun isReadToken(key: String): Boolean = key.trim().startsWith("eyJ")

    /**
     * Why a value cannot be a key at all, or null when it is shaped like one.
     *
     * A key is printable ASCII with no spaces and no quotes; a quote or a zero-width mark pasted
     * along with it survives trimming and makes every request fail while the value still reads as
     * "set" in settings.
     */
    fun keyProblem(stored: String): KeyProblem? {
        val key = stored.trim()
        if (key.isEmpty()) return null
        if (key.any { it == '"' || it == '\'' || it.code < 0x21 || it.code > 0x7E }) return KeyProblem.InvalidCharacter
        if (key.length < 20) return KeyProblem.TooShort
        return null
    }

    /** Why a typed value cannot be stored as a key. */
    enum class KeyProblem { InvalidCharacter, TooShort }

    /** What TMDB itself says about a stored key. */
    sealed interface KeyState {
        /** TMDB accepted the key. */
        object Ok : KeyState

        /** The value cannot be a key at all, so TMDB was never asked. */
        data class Malformed(val problem: KeyProblem) : KeyState

        /** TMDB answered an error code. */
        data class Rejected(val code: Int) : KeyState

        /** TMDB could not be reached: the exception class is the reason. */
        data class Unreachable(val exception: String) : KeyState
    }

    /**
     * Asks TMDB whether a stored key works.
     *
     * A label that only says "something is stored" is how a dead key looks healthy; this asks the
     * one endpoint that answers for both kinds of key, and the settings row says its answer.
     */
    suspend fun checkKey(stored: String): KeyState = withContext(Dispatchers.IO) {
        val key = stored.trim()
        if (key.isEmpty()) return@withContext KeyState.Malformed(KeyProblem.TooShort)
        keyProblem(key)?.let { return@withContext KeyState.Malformed(it) }

        val builder = Request.Builder().url(signed("configuration", key))
        if (isReadToken(key)) builder.header("Authorization", "Bearer $key")
        try {
            http.newCall(builder.build()).execute().use { response ->
                if (response.isSuccessful) KeyState.Ok else KeyState.Rejected(response.code)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (throwable: Throwable) {
            KeyState.Unreachable(throwable.javaClass.simpleName)
        }
    }

    /** The URL for a path, with the key attached the way this key has to be attached. */
    private fun signed(path: String, key: String): String {
        if (isReadToken(key)) return "$BASE/$path"
        val separator = if ('?' in path) "&" else "?"
        return "$BASE/$path$separator" + "api_key=" + URLEncoder.encode(key, "UTF-8")
    }

    /** One series or film as TMDB describes it. */
    data class Title(
        val kind: String,
        val id: Int,
        val name: String,
        val posterUrl: String?,
        val year: String?,
        val rating: Double?,
        val overview: String?,
        val status: String?,
        val seasons: Int?,
        val episodes: Int?,
        /** Episodes TMDB lists for each season number, specials (season 0) left out. */
        val seasonCounts: Map<Int, Int> = emptyMap(),
        /** The air date TMDB states for each season number, as it writes it (yyyy-mm-dd). */
        val seasonAiring: Map<Int, String> = emptyMap(),
        /** The name TMDB gives each season number, such as «Season 2 Part 2». */
        val seasonNames: Map<Int, String> = emptyMap(),
        /** The next episode TMDB has an air date for, and that date. TMDB gives no time of day. */
        val nextEpisodeNumber: Int? = null,
        val nextEpisodeAirDate: String? = null,
    )

    /** One episode of a series. */
    data class Episode(
        val season: Int,
        val number: Int,
        val name: String,
        val overview: String?,
        val airDate: String?,
    )

    /** The best match for a title, or null when the key is missing or nothing comes back. */
    suspend fun find(apiKey: String, query: String): Title? = withContext(Dispatchers.IO) {
        if (apiKey.isBlank() || query.isBlank()) return@withContext null
        val tv = search("tv", apiKey, query)
        val movie = if (tv == null) search("movie", apiKey, query) else null
        val match = tv ?: movie ?: return@withContext null
        details(apiKey, match.first, match.second)
    }

    /** Series or film details by TMDB id. */
    suspend fun details(apiKey: String, kind: String, id: Int): Title? = withContext(Dispatchers.IO) {
        val json = get(signed("$kind/$id", apiKey), apiKey) ?: return@withContext null
        val name = json.optString("name").ifBlank { json.optString("title") }
        val date = json.optString("first_air_date").ifBlank { json.optString("release_date") }
        Title(
            kind = kind,
            id = id,
            name = name,
            posterUrl = json.optString("poster_path").takeIf { it.isNotBlank() }?.let { POSTER_BASE + it },
            year = date.take(4).takeIf { it.length == 4 },
            rating = json.optDouble("vote_average", 0.0).takeIf { it > 0.0 },
            overview = json.optString("overview").takeIf { it.isNotBlank() },
            status = json.optString("status").takeIf { it.isNotBlank() },
            seasons = if (kind == "tv") json.optInt("number_of_seasons", 0).takeIf { it > 0 } else null,
            episodes = if (kind == "tv") json.optInt("number_of_episodes", 0).takeIf { it > 0 } else null,
            seasonCounts = json.optJSONArray("seasons")?.let { array ->
                (0 until array.length())
                    .mapNotNull { array.optJSONObject(it) }
                    .mapNotNull { season ->
                        val number = season.optInt("season_number", 0)
                        val count = season.optInt("episode_count", 0)
                        if (number > 0 && count > 0) number to count else null
                    }
                    .toMap()
            }.orEmpty(),
            seasonAiring = json.optJSONArray("seasons")?.let { array ->
                (0 until array.length())
                    .mapNotNull { array.optJSONObject(it) }
                    .mapNotNull { season ->
                        val number = season.optInt("season_number", 0)
                        val airDate = season.optString("air_date").takeIf { it.isNotBlank() }
                        if (number > 0 && airDate != null) number to airDate else null
                    }
                    .toMap()
            }.orEmpty(),
            seasonNames = json.optJSONArray("seasons")?.let { array ->
                (0 until array.length())
                    .mapNotNull { array.optJSONObject(it) }
                    .mapNotNull { season ->
                        val number = season.optInt("season_number", 0)
                        val name = season.optString("name").takeIf { it.isNotBlank() }
                        if (number > 0 && name != null) number to name else null
                    }
                    .toMap()
            }.orEmpty(),
            nextEpisodeNumber = json.optJSONObject("next_episode_to_air")
                ?.optInt("episode_number", 0)
                ?.takeIf { it > 0 },
            nextEpisodeAirDate = json.optJSONObject("next_episode_to_air")
                ?.optString("air_date")
                ?.takeIf { it.isNotBlank() },
        )
    }

    /** The episodes of one season, in order. */
    suspend fun season(apiKey: String, id: Int, season: Int): List<Episode> = withContext(Dispatchers.IO) {
        val json = get(signed("tv/$id/season/$season", apiKey), apiKey) ?: return@withContext emptyList()
        val list = json.optJSONArray("episodes") ?: return@withContext emptyList()
        (0 until list.length()).mapNotNull { index ->
            val episode = list.optJSONObject(index) ?: return@mapNotNull null
            Episode(
                season = episode.optInt("season_number", season),
                number = episode.optInt("episode_number", 0),
                name = episode.optString("name"),
                overview = episode.optString("overview").takeIf { it.isNotBlank() },
                airDate = episode.optString("air_date").takeIf { it.isNotBlank() },
            )
        }
    }

    /** The YouTube key of the trailer TMDB has for a series or film, or null when it has none. */
    suspend fun trailerKey(apiKey: String, kind: String, id: Int): String? = withContext(Dispatchers.IO) {
        val json = get(signed("$kind/$id/videos", apiKey), apiKey) ?: return@withContext null
        val results = json.optJSONArray("results") ?: return@withContext null
        val videos = (0 until results.length())
            .mapNotNull { results.optJSONObject(it) }
            .filter { it.optString("site").equals("YouTube", ignoreCase = true) }
        val trailer = videos.firstOrNull {
            it.optString("type").equals("Trailer", ignoreCase = true) && it.optBoolean("official", false)
        } ?: videos.firstOrNull { it.optString("type").equals("Trailer", ignoreCase = true) }
            ?: videos.firstOrNull { it.optString("type").equals("Teaser", ignoreCase = true) }
        trailer?.optString("key")?.takeIf { it.isNotBlank() }
    }

    /**
     * The TMDB name of one episode of a series, in [seasonNumber] when the app knows it.
     *
     * The season used to be hardcoded to 1, so season 2 episode 5 was titled with season 1 episode
     * 5's name - the wrong line in the player header for every season past the first. The first
     * season is still the fallback, for a series the app has not numbered.
     */
    suspend fun episodeName(apiKey: String, seriesTitle: String, seasonNumber: Int?, number: Float): String? {
        val show = find(apiKey, seriesTitle) ?: return null
        if (show.kind != "tv") return null
        val wanted = number.toInt()
        val season = seasonNumber?.takeIf { it > 0 } ?: 1
        season(apiKey, show.id, season)
            .firstOrNull { it.number == wanted }
            ?.name
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        if (season == 1) return null
        return season(apiKey, show.id, 1)
            .firstOrNull { it.number == wanted }
            ?.name
            ?.takeIf { it.isNotBlank() }
    }

    /**
     * One result of a TMDB search, as he sees it in the picker.
     *
     * [posterUrl] is what tells two series of the same name apart at a glance, which is the whole
     * point of the picker: a list of bare names leaves him guessing which one he is linking.
     */
    data class SearchResult(
        val kind: String,
        val id: Int,
        val name: String,
        val year: String?,
        val posterUrl: String? = null,
    )

    /**
     * Every result for [query], series first then films, for him to pick from - or null when the
     * catalogue could not be asked at all.
     *
     * An empty list and a failed request are different things, and the picker used to show both as
     * «no results»: a mistyped or expired key told him the title did not exist.
     */
    suspend fun search(apiKey: String, query: String): List<SearchResult>? = withContext(Dispatchers.IO) {
        if (apiKey.isBlank() || query.isBlank()) return@withContext emptyList()
        val found = mutableListOf<SearchResult>()
        var answered = false
        for (kind in listOf("tv", "movie")) {
            val json = get(signed("search/$kind?query=${query.encoded()}", apiKey), apiKey) ?: continue
            answered = true
            val results = json.optJSONArray("results") ?: continue
            for (index in 0 until minOf(results.length(), 10)) {
                val item = results.optJSONObject(index) ?: continue
                val id = item.optInt("id", 0)
                val name = item.optString("name").ifBlank { item.optString("title") }
                if (id <= 0 || name.isBlank()) continue
                val date = item.optString("first_air_date").ifBlank { item.optString("release_date") }
                val poster = item.optString("poster_path")
                    .takeIf { it.isNotBlank() }
                    ?.let { POSTER_BASE + it }
                found += SearchResult(kind, id, name, date.take(4).takeIf { it.length == 4 }, poster)
            }
        }
        found.takeIf { answered }
    }

    /** The first result of a search, as a kind/id pair. */
    private fun search(kind: String, apiKey: String, query: String): Pair<String, Int>? {
        val json = get(signed("search/$kind?query=${query.encoded()}", apiKey), apiKey) ?: return null
        val results = json.optJSONArray("results") ?: return null
        val first = (0 until results.length())
            .mapNotNull { results.optJSONObject(it) }
            .firstOrNull { it.optInt("id", 0) > 0 } ?: return null
        return kind to first.optInt("id")
    }

    private fun get(url: String, key: String = ""): JSONObject? = try {
        val builder = Request.Builder().url(url)
        if (isReadToken(key)) builder.header("Authorization", "Bearer $key")
        http.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) return null
            JSONObject(response.body?.string().orEmpty())
        }
    } catch (e: Exception) {
        null
    }

    private fun String.encoded(): String = java.net.URLEncoder.encode(this, "UTF-8")
}
