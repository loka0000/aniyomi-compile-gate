package eu.kanade.tachiyomi.data.download.anime

import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.ConcurrentHashMap

/**
 * How big the file behind a [Video] is.
 *
 * Extensions do not report a size, so it has to be asked for. One small request per quality: a HEAD
 * first, and for the servers that refuse HEAD a one byte range request, which still answers with the
 * full length in Content-Range. Both are a few hundred bytes of traffic and no download.
 *
 * Answers are kept for the session, keyed by URL, so reopening a sheet does not ask again. A server
 * that answers neither way leaves the size unknown, and the sheet shows nothing for it.
 */
object VideoSizeResolver {

    private val cache = ConcurrentHashMap<String, Long>()

    fun cached(video: Video): Long? = cache[video.videoUrl]

    /** A playlist or a manifest: it lists the pieces, so its own length is not the episode's. */
    private val MANIFEST = Regex("\\.(m3u8|mpd)(\\?|#|$)", RegexOption.IGNORE_CASE)

    suspend fun resolve(source: AnimeSource?, video: Video): Long? = withContext(Dispatchers.IO) {
        val url = video.videoUrl
        if (!url.startsWith("http")) return@withContext null
        // «٢٧ كيلوبايت» for an episode is the length of its playlist, and a size that cannot be
        // trusted is worse than none: a manifest answers unknown, and the row says so.
        if (MANIFEST.containsMatchIn(url)) return@withContext null
        cache[url]?.let { return@withContext it }

        val client = (source as? AnimeHttpSource)?.client ?: Injekt.get<NetworkHelper>().client
        val size = runCatching { head(client, url, video.headers) }.getOrNull()
            ?: runCatching { oneByteRange(client, url, video.headers) }.getOrNull()

        size?.takeIf { it > 0L }?.also { cache[url] = it }
    }

    private fun head(client: OkHttpClient, url: String, extraHeaders: Headers?): Long? {
        val request = Request.Builder()
            .url(url)
            .head()
            .apply { extraHeaders?.let { headers(it) } }
            .build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val type = response.header("Content-Type").orEmpty()
            if (type.contains("mpegurl", true) || type.contains("dash+xml", true)) return null
            response.header("Content-Length")?.toLongOrNull()
        }
    }

    private fun oneByteRange(client: OkHttpClient, url: String, extraHeaders: Headers?): Long? {
        val request = Request.Builder()
            .url(url)
            .header("Accept-Encoding", "identity")
            .header("Range", "bytes=0-0")
            .apply { extraHeaders?.let { headers(it) } }
            .build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val contentRange = response.header("Content-Range")
            contentRange?.substringAfterLast('/')?.trim()?.toLongOrNull()
                ?: if (response.code == 200) response.header("Content-Length")?.toLongOrNull() else null
        }
    }
}
