package eu.kanade.tachiyomi.data.catalog

import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.simkl.SimklApi
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.net.URLEncoder
import java.time.LocalDate
import java.util.concurrent.TimeUnit

/**
 * Simkl as a catalogue source.
 *
 * What it answers, checked against the live API while this was written:
 *  - `premieres/soon` and `airing` for tv and anime: a global list, each item with its title, year,
 *    date and poster.
 *  - the CDN trending files, one per genre included; the `korean-drama` file is 500 Korean dramas
 *    with their overview, trailer and dates.
 *  - the CDN movie-release calendar: every upcoming film release with its metadata.
 *  - his own lists, with the token the app already stored when he linked Simkl.
 *
 * What it cannot answer: its genre browse endpoint takes a genre and a country in the path, but the
 * live API returns `null` for every genre except `all` and ignores the country, so it cannot build an
 * Arabic or an Indian row. The trending files do carry a country per item, and none of the 500 most
 * watched films or shows is Arabic, so Simkl adds nothing to those rows either.
 *
 * Every request carries his token when there is one, and falls back to an anonymous request when the
 * server refuses it, so an expired token never empties a row.
 */
object CatalogSimkl {

    private const val API = "https://api.simkl.com"
    private const val CDN = "https://data.simkl.in"
    private const val POSTERS = "https://simkl.in/posters/"

    private const val TIMEOUT_SECONDS = 25L
    private const val MAX_ITEMS = 24

    /** The token the tracker stored when he linked Simkl inside the app. */
    private fun token(): String? = runCatching {
        Injekt.get<TrackerManager>().simkl.restoreToken()?.accessToken
    }.getOrNull()

    /** True when Simkl is linked in the app, so his own lists can be read. */
    val isLinked: Boolean get() = token() != null

    /** Shows that have not started yet, from Simkl's own premieres page. */
    suspend fun premieresSoon(type: String): List<CatalogItem> =
        readArray("$API/$type/premieres/soon?" + params(), upcoming = true)

    /** What airs today, from Simkl's calendar. */
    suspend fun airing(type: String): List<CatalogItem> =
        readArray("$API/$type/airing?" + params("date" to "today"), upcoming = false)

    /** The most watched titles of one type this month, from the CDN file. */
    suspend fun trending(type: String): List<CatalogItem> =
        readTrending("$CDN/discover/trending/$type/month_500.json?" + params())

    /** The most watched titles in one genre this month, from the CDN file. */
    suspend fun genre(type: String, slug: String): List<CatalogItem> =
        readTrending("$CDN/discover/trending/$type/genre/${slug}_month_500.json?" + params())

    /** Every film release still ahead of today, from the CDN calendar. */
    suspend fun movieReleases(): List<CatalogItem> {
        val text = getJson("$CDN/calendar/v2/movie_release.json?" + params()) ?: return emptyList()
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList()
        val metadata = root.optJSONObject("metadata") ?: return emptyList()
        val today = LocalDate.now().toString()
        val keys = metadata.keys()
        val items = mutableListOf<CatalogItem>()
        while (keys.hasNext()) {
            val record = metadata.optJSONObject(keys.next()) ?: continue
            val release = record.optString("release_date")
                .takeIf { it.isNotBlank() }
                ?.take(10)
                ?: continue
            if (release < today) continue
            val item = richItem(record) ?: continue
            items += item.copy(airDate = release, upcoming = true)
        }
        return items.sortedBy { it.airDate.orEmpty() }.take(MAX_ITEMS)
    }

    /**
     * One of his own Simkl lists, read with his token.
     *
     * [type] is `shows`, `movies` or `anime`; [status] is `watching`, `plantowatch`, `completed`,
     * `hold` or `dropped`. A filtered call answers one key, so the keys are read in the order the
     * API can use rather than one hard-coded name.
     */
    suspend fun list(type: String, status: String): List<CatalogItem> {
        if (!isLinked) return emptyList()
        val text = getJson("$API/sync/all-items/$type/$status?" + params()) ?: return emptyList()
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList()
        val array = root.optJSONArray("shows")
            ?: root.optJSONArray("tv")
            ?: root.optJSONArray("movies")
            ?: root.optJSONArray("anime")
            ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val entry = array.optJSONObject(index) ?: return@mapNotNull null
            val media = entry.optJSONObject("show")
                ?: entry.optJSONObject("movie")
                ?: entry.optJSONObject("anime")
                ?: return@mapNotNull null
            val id = media.optJSONObject("ids")?.optLong("simkl_id") ?: 0L
            if (id <= 0L) return@mapNotNull null
            val title = media.optString("title").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            CatalogItem(
                sourceId = "simkl",
                remoteId = id,
                kind = when (type) {
                    "movies" -> CatalogKind.FILM
                    "anime" -> CatalogKind.ANIME
                    else -> CatalogKind.SERIES
                },
                title = title,
                posterUrl = poster(media.optString("poster")),
                year = media.optInt("year").takeIf { it > 0 }?.toString(),
                description = media.optString("overview").takeIf { it.isNotBlank() },
                airDate = media.optString("release_date").takeIf { it.isNotBlank() }?.take(10),
                score = entry.optInt("user_rating").takeIf { it > 0 }?.toDouble(),
                upcoming = false,
            )
        }
    }

    // ---- reading ----

    private suspend fun readArray(url: String, upcoming: Boolean): List<CatalogItem> {
        val text = getJson(url) ?: return emptyList()
        val array = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
        return (0 until array.length())
            .mapNotNull { index -> array.optJSONObject(index)?.let { thinItem(it, upcoming) } }
            .take(MAX_ITEMS)
    }

    private suspend fun readTrending(url: String): List<CatalogItem> {
        val text = getJson(url) ?: return emptyList()
        val array = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
        return (0 until array.length())
            .mapNotNull { index -> array.optJSONObject(index)?.let { richItem(it) } }
            .take(MAX_ITEMS)
    }

    /** The shape `premieres` and `airing` answer: title, year, date and poster, nothing more. */
    private fun thinItem(item: JSONObject, upcoming: Boolean): CatalogItem? {
        val id = item.optJSONObject("ids")?.optLong("simkl_id") ?: 0L
        if (id <= 0L) return null
        val title = item.optString("title").takeIf { it.isNotBlank() } ?: return null
        val date = item.optString("date").takeIf { it.isNotBlank() }?.take(10)
        return CatalogItem(
            sourceId = "simkl",
            remoteId = id,
            kind = kindOf(item.optString("url")),
            title = title,
            posterUrl = poster(item.optString("poster")),
            year = item.optInt("year").takeIf { it > 0 }?.toString(),
            description = item.optString("overview").takeIf { it.isNotBlank() },
            airDate = date,
            score = item.optJSONObject("ratings")
                ?.optJSONObject("simkl")
                ?.optDouble("rating")
                ?.takeIf { it > 0.0 },
            upcoming = upcoming,
            trailerUrl = trailerUrl(item.opt("trailer")),
        )
    }

    /** The shape the CDN files answer: the whole record, overview and trailer included. */
    /** A date from the CDN files as ISO, whether it came as MM/DD/YYYY or already as ISO. */
    private fun isoDate(raw: String): String? {
        val value = raw.trim().takeIf { it.isNotEmpty() } ?: return null
        val parts = value.take(10).split('/')
        if (parts.size != 3) return value.take(10).takeIf { it.length == 10 }
        val month = parts[0].toIntOrNull() ?: return null
        val day = parts[1].toIntOrNull() ?: return null
        val year = parts[2].toIntOrNull() ?: return null
        if (month !in 1..12 || day !in 1..31) return null
        return String.format(java.util.Locale.ROOT, "%04d-%02d-%02d", year, month, day)
    }

    private fun richItem(item: JSONObject): CatalogItem? {
        val id = item.optJSONObject("ids")?.optLong("simkl_id") ?: 0L
        if (id <= 0L) return null
        val title = item.optString("title")
            .ifBlank { item.optString("title_romaji") }
            .takeIf { it.isNotBlank() }
            ?: return null
        // The CDN files write MM/DD/YYYY («09/27/2026»), not ISO: read as ISO every Simkl item
        // sorted below every TMDB and AniList one and was cut by the 24 kept per row, so the Simkl
        // half of «أنمي» and the Korean part of «كوري» never reached the screen - and a row that did
        // show printed the raw «09/27/2026». It is handed out as ISO here.
        val release = isoDate(item.optString("release_date"))
        return CatalogItem(
            sourceId = "simkl",
            remoteId = id,
            kind = kindOf(item.optString("url")),
            title = title,
            posterUrl = poster(item.optString("poster")),
            year = release?.take(4)?.takeIf { it.length == 4 },
            description = item.optString("overview").takeIf { it.isNotBlank() },
            airDate = release,
            score = item.optJSONObject("ratings")
                ?.optJSONObject("simkl")
                ?.optDouble("rating")
                ?.takeIf { it > 0.0 },
            upcoming = release != null &&
                runCatching { LocalDate.parse(release).isAfter(LocalDate.now()) }.getOrDefault(false),
            trailerUrl = trailerUrl(item.opt("trailer")),
        )
    }

    private fun kindOf(url: String): CatalogKind = when {
        url.startsWith("/movies") -> CatalogKind.FILM
        url.startsWith("/anime") -> CatalogKind.ANIME
        else -> CatalogKind.SERIES
    }

    private fun poster(path: String): String? =
        path.takeIf { it.isNotBlank() }?.let { POSTERS + it + "_m.webp" }

    /** The trailer is a bare YouTube id in the CDN files and an object in the API answers. */
    private fun trailerUrl(value: Any?): String? {
        val id = when (value) {
            is String -> value
            is JSONObject -> value.optString("youtube")
            is JSONArray -> (0 until value.length())
                .mapNotNull { value.optJSONObject(it)?.optString("youtube") }
                .firstOrNull()
            else -> null
        }
        return id?.takeIf { it.isNotBlank() }?.let { "https://www.youtube.com/watch?v=$it" }
    }

    // ---- requests ----

    private fun params(vararg extra: Pair<String, String>): String {
        val base = "client_id=" + URLEncoder.encode(SimklApi.CLIENT_ID, "UTF-8") +
            "&app-name=aniyomi&app-version=" + URLEncoder.encode(BuildConfig.VERSION_NAME, "UTF-8")
        if (extra.isEmpty()) return base
        return base + "&" + extra.joinToString("&") { (key, value) ->
            URLEncoder.encode(key, "UTF-8") + "=" + URLEncoder.encode(value, "UTF-8")
        }
    }

    private suspend fun getJson(url: String): String? = withContext(Dispatchers.IO) {
        val client = Injekt.get<NetworkHelper>().client
        val linked = token() != null
        fetch(client, url, withToken = linked) ?: if (linked) fetch(client, url, withToken = false) else null
    }

    private fun fetch(client: OkHttpClient, url: String, withToken: Boolean): String? {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", "Aniyomi v${BuildConfig.VERSION_NAME}")
        if (withToken) {
            token()?.let { builder.header("Authorization", "Bearer $it") }
        }
        val call = client.newCall(builder.build())
        call.timeout().timeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        return call.execute().use { response ->
            when {
                response.isSuccessful -> response.body.string()
                // A token the server no longer accepts must not take the row down with it: the
                // catalogue answers without one, so the caller retries anonymously.
                response.code == 401 || response.code == 403 -> null
                else -> throw IOException("Simkl answered ${response.code}")
            }
        }
    }
}
