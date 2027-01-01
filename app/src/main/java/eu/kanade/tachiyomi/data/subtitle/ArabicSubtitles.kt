package eu.kanade.tachiyomi.data.subtitle

import android.content.Context
import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.ui.player.settings.SubtitlePreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import logcat.LogPriority
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File

/**
 * An Arabic subtitle for an episode, from OpenSubtitles, found by the series' name and the episode.
 *
 * He watches in Arabic, so the language is not a question and not a setting: it is Arabic, the
 * search asks for Arabic only, and the best Arabic match is the one taken. The result is kept on the
 * phone as an ordinary subtitle file, which is what the player opens and what a downloaded episode
 * keeps beside it so it still works with no connection.
 *
 * Everything here fails quietly. A missing key, a series the site does not know, a download that
 * comes back empty - the episode plays exactly as it would have without this, with no subtitle.
 */
object ArabicSubtitles {

    /** The only language this searches for: Arabic, which is what he watches in. */
    private const val ARABIC = "ar"

    private const val API = "https://api.opensubtitles.com/api/v1"

    /** The app's own name and version, which the site asks for on every call. */
    // The app's own version, not a number left behind: the site asks who is calling, and a stale
    // one is a lie told on every request.
    private const val USER_AGENT = "AniyomiInstinct v" + BuildConfig.VERSION_NAME

    private val client: OkHttpClient by lazy { Injekt.get() }
    private val json: Json by lazy { Injekt.get() }

    /**
     * The Arabic subtitle for this episode, written to a file, or null when there is none to be had.
     *
     * [seriesName] is the name the site knows the series by, [season] and [episode] its numbers, and
     * [videoUrl] is what the file is named after so the same episode never fetches twice.
     */
    suspend fun fetch(
        context: Context,
        preferences: SubtitlePreferences,
        seriesName: String,
        season: Int?,
        episode: Int,
        videoUrl: String,
        episodeId: Long,
    ): File? = withContext(Dispatchers.IO) {
        val key = preferences.openSubtitlesApiKey().get().trim()
        if (key.isEmpty()) return@withContext null
        // One subtitle per episode, kept: a second visit opens the file instead of asking again.
        val target = preferences.arabicSubtitleFile(videoUrl, episodeId)
        if (target.length() > 0L) {
            // Kept only if it is a subtitle. An older build wrote whatever the host answered into
            // this file, so an error page from then is still here and would be handed over for good.
            if (looksLikeSubtitle(target.readBytes())) return@withContext target
            runCatching { target.delete() }
        }
        try {
            val query = buildString {
                append("query=").append(encode(seriesName))
                append("&languages=").append(ARABIC)
                if (season != null && season > 0) append("&season_number=").append(season)
                // The episode number, which the query never carried: without it the site answered
                // with the first Arabic subtitle for the series, whatever episode it belonged to,
                // and that file was then kept against this episode's video for good.
                append("&episode_number=").append(episode)
                append("&type=episode")
            }
            val search = get("$API/subtitles?$query", key) ?: return@withContext null
            val fileId = bestFileId(search, episode, season) ?: return@withContext null
            val body = download(fileId, key) ?: return@withContext null
            if (body.isEmpty()) return@withContext null
            target.writeBytes(body)
            preferences.pruneArabicSubtitles()
            target
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Arabic subtitle: nothing fetched" }
            null
        }
    }

    /**
     * Whether the site accepts this key. It runs the same Arabic search the player runs, so a yes
     * here is a yes for the searches that follow. The account endpoint is not used: it wants a user
     * token, and it answered "no token in request" for keys that were perfectly good.
     */
    suspend fun testKey(key: String): Boolean? = withContext(Dispatchers.IO) {
        if (key.isBlank()) return@withContext false
        runCatching {
            val request = Request.Builder()
                .url("$API/subtitles?query=attack&languages=$ARABIC&type=episode")
                .header("Api-Key", key.trim())
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .build()
            client.newCall(request).execute().use { response ->
                when (response.code) {
                    200 -> true
                    401, 403 -> false
                    else -> null
                }
            }
        }.getOrNull()
    }

    /**
     * The first Arabic file that is verifiably this episode, or null when the answer holds none.
     *
     * It used to take the first Arabic hit whatever it was, so every episode of a series could be
     * given the same subtitle and that file was then kept for good. A hit is only used when the
     * answer itself says it is the episode being played; a hit that cannot be checked is not used,
     * and returning null means nothing is cached, so the next visit asks again.
     */
    private fun bestFileId(response: String, episode: Int, season: Int?): Int? = runCatching {
        val data = json.parseToJsonElement(response).jsonObject["data"]?.jsonArray ?: return null
        data.forEach { entry ->
            val attributes = entry.jsonObject["attributes"]?.jsonObject ?: return@forEach
            val language = attributes["language"]?.jsonPrimitive?.content
            if (!language.equals(ARABIC, ignoreCase = true)) return@forEach
            val details = attributes["feature_details"]?.jsonObject ?: return@forEach
            val hitEpisode = details["episode_number"]?.jsonPrimitive?.content?.toIntOrNull()
                ?: return@forEach
            if (hitEpisode != episode) return@forEach
            val hitSeason = details["season_number"]?.jsonPrimitive?.content?.toIntOrNull()
            if (season != null && season > 0 && hitSeason != null && hitSeason != season) return@forEach
            val files = attributes["files"]?.jsonArray ?: return@forEach
            val id = files.firstOrNull()?.jsonObject?.get("file_id")?.jsonPrimitive?.content
            if (id != null) return id.toIntOrNull()
        }
        null
    }.getOrNull()

    /** The subtitle's own bytes, from the link the site hands out for the file. */
    private fun download(fileId: Int, key: String): ByteArray? {
        val request = Request.Builder()
            .url("$API/download")
            .header("Api-Key", key)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .post(
                okhttp3.RequestBody.create(
                    "application/json".toMediaType(),
                    """{"file_id":$fileId,"sub_format":"srt"}""",
                ),
            )
            .build()
        val link = client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            json.parseToJsonElement(text).jsonObject["link"]?.jsonPrimitive?.content
        } ?: return null
        val fileRequest = Request.Builder().url(link).header("User-Agent", USER_AGENT).build()
        return client.newCall(fileRequest).execute().use { response ->
            // The file host answers a 429 or a 403 with an HTML page, and the body of that page used
            // to be written as this episode's subtitle for good: the track drew nothing and the app
            // never asked the site again.
            if (!response.isSuccessful) return null
            val body = response.body?.bytes() ?: return null
            if (!looksLikeSubtitle(body)) return null
            body
        }
    }

    /**
     * Whether [body] is a subtitle at all, rather than the page a refused or throttled download
     * answers with.
     *
     * A subtitle opens with its own marks - a cue's arrow, or a WebVTT header - and an error page
     * opens with a tag. Both are cheap to tell apart on the first few hundred bytes.
     */
    private fun looksLikeSubtitle(body: ByteArray): Boolean {
        if (body.isEmpty()) return false
        val head = String(body, 0, minOf(body.size, 512), Charsets.UTF_8).trimStart()
        if (head.isEmpty() || head.startsWith("<")) return false
        return head.contains("-->") || head.contains("WEBVTT", ignoreCase = true)
    }

    private fun get(url: String, key: String): String? {
        val request = Request.Builder()
            .url(url)
            .header("Api-Key", key)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            response.body?.string()
        }
    }

    private fun encode(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8")
}
