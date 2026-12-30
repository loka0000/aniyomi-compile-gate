package eu.kanade.tachiyomi.ui.player.engine

import logcat.LogPriority
import okhttp3.OkHttpClient
import okhttp3.Request
import tachiyomi.core.common.util.system.logcat
import java.util.concurrent.ConcurrentHashMap

/**
 * Whether a link answers with a playlist rather than with a file.
 *
 * An HLS playlist is a short text file that starts with `#EXTM3U`, and it is the one thing that
 * must never be kept: a cached playlist is handed back unchanged on every refresh, so a live stream
 * freezes at the moment it was first read. A link that ends in `.m3u8` says so by itself; one that
 * names no file at all does not, and that is the case this reads the first bytes for.
 *
 * The answer is kept per link, so a playlist is asked about once and not on every segment.
 */
object PlaylistSniffer {

    private const val PEEK_BYTES = 64

    private val answers = ConcurrentHashMap<String, Boolean>()

    /**
     * The probe runs on the way to the player, before the item reaches the engine, so its cost is
     * time between the tap and the picture: five seconds to connect and five to read was up to ten
     * seconds of nothing on a link that never answers. A link that is slow to answer is not the
     * playlist this looks for - a playlist is a few bytes of text - so the whole call is capped.
     */
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(2, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(2, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    /** True when the link answers with a playlist. A link that cannot be read is not one. */
    fun isPlaylist(url: String, headers: Map<String, String> = emptyMap()): Boolean {
        val key = PlayerBufferCache.keyOf(url)
        answers[key]?.let { return it }
        val answer = runCatching {
            val request = Request.Builder()
                .url(url)
                .header("Range", "bytes=0-${PEEK_BYTES - 1}")
                .apply { headers.forEach { (name, value) -> header(name, value) } }
                .build()
            client.newCall(request).execute().use { response ->
                val head = response.body?.byteStream()?.let { stream ->
                    val bytes = ByteArray(PEEK_BYTES)
                    val read = stream.read(bytes)
                    if (read <= 0) "" else String(bytes, 0, read)
                }.orEmpty()
                head.trimStart().startsWith("#EXTM3U")
            }
        }.getOrDefault(false)
        answers[key] = answer
        if (answer) logcat(LogPriority.INFO) { "player buffer: a playlist, left on the network: $key" }
        return answer
    }
}
