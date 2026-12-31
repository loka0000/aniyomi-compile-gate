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

    /** The heights the manifests named, by url: a playlist says the height of what it lists. */
    private val heights = ConcurrentHashMap<String, Int>()

    fun cached(video: Video): Long? = cache[video.videoUrl]

    fun cachedQuality(video: Video): String? = heights[video.videoUrl]?.let { "${it}p" }

    /** A playlist or a manifest: it lists the pieces, so its own length is not the episode's. */
    private val MANIFEST = Regex("\\.(m3u8|mpd)(\\?|#|$)", RegexOption.IGNORE_CASE)

    /** How much of a playlist is read to find its RESOLUTION line. */
    private const val MANIFEST_READ_BYTES = 64L * 1024L

    suspend fun resolve(source: AnimeSource?, video: Video): Long? = withContext(Dispatchers.IO) {
        val url = video.videoUrl
        if (!url.startsWith("http")) return@withContext null
        // «٢٧ كيلوبايت» for an episode is the length of its playlist, and a size that cannot be
        // trusted is worse than none: a manifest answers unknown, and the row says so. Its own text
        // is still worth reading, because it names the height of the pieces it lists.
        if (MANIFEST.containsMatchIn(url)) {
            val client = (source as? AnimeHttpSource)?.client ?: Injekt.get<NetworkHelper>().client
            runCatching { manifestHeight(client, url, video.headers) }.getOrNull()
                ?.let { heights[url] = it }
            return@withContext null
        }
        cache[url]?.let { return@withContext it }

        val client = (source as? AnimeHttpSource)?.client ?: Injekt.get<NetworkHelper>().client
        // A HEAD that answers 200 with no length is not an answer: it used to come back as 0, which
        // is not null, so the one byte range was never tried and the row said unknown for a server
        // that would have answered.
        val size = runCatching { head(client, url, video.headers) }.getOrNull()?.takeIf { it > 0L }
            ?: runCatching { oneByteRange(client, url, video.headers) }.getOrNull()

        size?.takeIf { it > 0L }?.also { cache[url] = it }
    }

    /**
     * The height a playlist names for what it lists, from its RESOLUTION attribute.
     *
     * A master playlist names one per variant, and the downloader takes the highest BANDWIDTH, so
     * the height reported is that variant's: the first RESOLUTION in the file belonged to whichever
     * variant happened to be listed first, and the row then said nothing about the file he would
     * really get.
     */
    private fun manifestHeight(client: OkHttpClient, url: String, extraHeaders: Headers?): Int? {
        val request = Request.Builder()
            .url(url)
            .apply { extraHeaders?.let { headers(it) } }
            .build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            // A master playlist is a few hundred bytes; reading the head of it is enough and keeps a
            // large media playlist from being pulled down for one number.
            val text = response.body.source().let { source ->
                source.request(MANIFEST_READ_BYTES)
                source.buffer.snapshot().utf8()
            }
            if (!text.contains("#EXT-X-STREAM-INF")) {
                return HEIGHT.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
            }
            var bestBandwidth = 0
            var bestHeight: Int? = null
            text.lineSequence().forEach { line ->
                if (line.startsWith("#EXT-X-STREAM-INF:")) {
                    val bandwidth = BANDWIDTH.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                    if (bandwidth > bestBandwidth) {
                        bestBandwidth = bandwidth
                        bestHeight = HEIGHT.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    }
                }
            }
            bestHeight
        }
    }

    private val HEIGHT = Regex("""RESOLUTION=\d+x(\d+)""")
    private val BANDWIDTH = Regex("""BANDWIDTH=(\d+)""")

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
            // A playlist served from a URL that does not end in .m3u8 or .mpd: its own length is not
            // the episode's, and caching it said «٢٧ كيلوبايت» for a whole episode.
            val type = response.header("Content-Type").orEmpty()
            if (type.contains("mpegurl", true) || type.contains("dash+xml", true)) return null
            val contentRange = response.header("Content-Range")
            contentRange?.substringAfterLast('/')?.trim()?.toLongOrNull()
                ?: if (response.code == 200) response.header("Content-Length")?.toLongOrNull() else null
        }
    }
}
