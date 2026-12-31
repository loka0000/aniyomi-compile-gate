package eu.kanade.tachiyomi.data.trailer

import eu.kanade.tachiyomi.data.tmdb.TmdbClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * The two things the trailer popup needs: the YouTube search it opens on, and the trailer a tracker
 * already lists for the title as a second choice.
 *
 * The search is the primary route, because it is the only one that does not depend on a tracker
 * having the title or on him having typed a TMDB key. It is a plain YouTube search page in the
 * popup's own window: he picks the video, and nothing plays until he taps it.
 */
object TrailerFinder {

    /** A trailer a tracker lists for a title: the YouTube id, which tracker, and the title it matched. */
    data class Trailer(
        val youtubeId: String,
        val source: String,
        val matchedTitle: String?,
    )

    /** The mobile site, so the results fit the small window instead of the desktop layout. */
    private const val YOUTUBE_SEARCH = "https://m.youtube.com/results?search_query="
    const val YOUTUBE_EMBED = "https://www.youtube.com/embed/"

    /** The player's own address, so a caller can tell an embed from a page. */
    const val EMBED_PREFIX = YOUTUBE_EMBED

    /** A YouTube video id is eleven characters of this alphabet and nothing else. */
    private val VIDEO_ID = Regex("[A-Za-z0-9_-]{11}")

    private const val ANILIST_URL = "https://graphql.anilist.co"

    private const val ANILIST_QUERY =
        "query(\$search: String) { Media(search: \$search, type: ANIME) " +
            "{ title { romaji } trailer { id site } } }"

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    /** The search the popup opens on: the title on screen, plus the word trailer. */
    fun searchUrl(title: String): String =
        YOUTUBE_SEARCH + URLEncoder.encode("${title.trim()} trailer", "UTF-8")

    /** A video he picked, played inside the popup's window rather than on a page of its own. */
    fun embedUrl(videoId: String): String =
        "$YOUTUBE_EMBED$videoId?autoplay=1&rel=0&playsinline=1&modestbranding=1&fs=1"

    /**
     * The video id in a YouTube link, or null when the link is not a video (a channel, a playlist,
     * a search page, another site). Only the shapes that carry one video are read.
     */
    fun videoIdFromUrl(url: String): String? {
        val uri = try {
            URI(url)
        } catch (e: Exception) {
            return null
        }
        val host = uri.host?.lowercase() ?: return null
        if (!isYoutube(host)) return null

        val path = uri.path.orEmpty()
        val candidate = when {
            host == "youtu.be" || host.endsWith(".youtu.be") ->
                path.trim('/').substringBefore('/')

            path == "/watch" || path.startsWith("/watch/") ->
                queryValue(uri.rawQuery, "v")

            path.startsWith("/shorts/") ->
                path.removePrefix("/shorts/").substringBefore('/')

            path.startsWith("/embed/") ->
                path.removePrefix("/embed/").substringBefore('/')

            path.startsWith("/v/") ->
                path.removePrefix("/v/").substringBefore('/')

            else -> null
        }
        return candidate?.trim()?.takeIf { VIDEO_ID.matches(it) }
    }

    private fun isYoutube(host: String): Boolean =
        host == "youtube.com" ||
            host.endsWith(".youtube.com") ||
            host == "youtu.be" ||
            host.endsWith(".youtu.be")

    private fun queryValue(rawQuery: String?, key: String): String? =
        rawQuery.orEmpty()
            .split('&')
            .mapNotNull { part -> part.split('=', limit = 2).takeIf { it.size == 2 } }
            .firstOrNull { it[0] == key }
            ?.let { decode(it[1]) }

    private fun decode(value: String): String? {
        return try {
            URLDecoder.decode(value, "UTF-8")
        } catch (e: Exception) {
            null
        }
    }

    /**
     * The trailer a tracker lists for [title], offered as the second choice and never played on its
     * own. AniList answers without a key or an account; TMDB answers only with the key he saved.
     */
    suspend fun findTracker(title: String, tmdbKey: String): Trailer? = withContext(Dispatchers.IO) {
        if (title.isBlank()) return@withContext null
        anilist(title) ?: tmdb(title, tmdbKey)
    }

    /** The trailer AniList lists for the best match of [title]. No key and no account involved. */
    suspend fun anilist(title: String): Trailer? = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("query", ANILIST_QUERY)
            .put("variables", JSONObject().put("search", title))
            .toString()
        val request = Request.Builder()
            .url(ANILIST_URL)
            .post(payload.toRequestBody("application/json".toMediaType()))
            .header("Accept", "application/json")
            .build()
        val body = try {
            http.newCall(request).execute().use { response ->
                if (response.isSuccessful) response.body?.string() else null
            }
        } catch (e: Exception) {
            null
        }
        parseAnilist(body.orEmpty())
    }

    /** The trailer TMDB lists for [title], which needs the key he typed in settings. */
    suspend fun tmdb(title: String, tmdbKey: String): Trailer? = withContext(Dispatchers.IO) {
        if (tmdbKey.isBlank()) return@withContext null
        val show = TmdbClient.find(tmdbKey, title) ?: return@withContext null
        val key = TmdbClient.trailerKey(tmdbKey, show.kind, show.id) ?: return@withContext null
        Trailer(key, "TMDB", show.name)
    }

    /**
     * Reads an AniList answer. A trailer hosted anywhere but YouTube is not one this app can play,
     * an answer without a trailer is no match, and anything unreadable is no match either.
     */
    fun parseAnilist(body: String): Trailer? {
        val media = try {
            JSONObject(body).optJSONObject("data")?.optJSONObject("Media")
        } catch (e: Exception) {
            null
        } ?: return null
        val trailer = media.optJSONObject("trailer") ?: return null
        if (!trailer.optString("site").equals("youtube", ignoreCase = true)) return null
        val id = trailer.optString("id").trim()
        if (!VIDEO_ID.matches(id)) return null
        val matched = media.optJSONObject("title")?.optString("romaji")?.takeIf { it.isNotBlank() }
        return Trailer(id, "AniList", matched)
    }
}
