package eu.kanade.tachiyomi.data.download.anime

import android.content.Context
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import logcat.LogPriority
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.feature.service.FeaturePreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * An HLS episode that is being downloaded, played from the segments already on the phone.
 *
 * An HLS download keeps every segment as its own file, so the part that has arrived is not a file
 * to stream but a playlist to write: the segments that are here are served from this phone, the
 * ones that are not yet keep their own address, and the playlist is written again on every request
 * so the player picks up each segment as it lands. `#EXT-X-ENDLIST` is kept exactly as the origin
 * wrote it: every segment is listed either way - the ones that are here are served from this phone
 * and the rest from the source - so dropping it would tell the player the episode is live and leave
 * it waiting at the end for segments that will never be listed.
 *
 * Everything else is left exactly as it was: no switch, no download, a playlist that cannot be read
 * or a segment that cannot be served all fall back to the stream the source gave.
 */
object HybridHls {

    /**
     * [text] is the media playlist itself, [baseUrl] the address it was read from, and
     * [requestedUrl] the address the player asked about, which may be a master that points at it.
     */
    private data class Source(val text: String, val baseUrl: String, val requestedUrl: String)

    private val sources = ConcurrentHashMap<Long, Source>()

    /**
     * The local playlist address for [episodeId], or null when this episode is not an HLS download
     * that can be served - in which case the caller plays the stream as always.
     */
    suspend fun urlFor(
        context: Context,
        episodeId: Long,
        playlistUrl: String,
        headers: Headers?,
        videoTitle: String,
    ): String? = withContext(Dispatchers.IO) {
        runCatching {
            if (!Injekt.get<FeaturePreferences>().hybridHls().get()) return@runCatching null
            if (!playlistUrl.substringBefore('?').lowercase().endsWith(".m3u8")) return@runCatching null
            val store = PartialDownloadStore(context)
            val key = episodeId.toString()
            val state = store.load(key) ?: return@runCatching null
            if (state.segments.isEmpty()) return@runCatching null
            // The segments here belong to one rendition of one source. Serving them for another
            // quality would mix that quality's playlist with these bytes - and the init segment of
            // one with the fragments of another is a file no decoder can open.
            val expected = partialFingerprint(videoTitle, playlistUrl)
            if (state.fingerprint.isNotEmpty() && state.fingerprint != expected) {
                logcat(LogPriority.INFO) { "hls: the download here is another rendition" }
                return@runCatching null
            }
            val source = sources[episodeId]?.takeIf { it.requestedUrl == playlistUrl }
                ?: load(playlistUrl, headers) ?: return@runCatching null
            sources[episodeId] = source
            // The list the bytes were saved against, not just the address: a re-served playlist or a
            // shifted window has the same address and a different order, and this serves segment N
            // of the new list with the bytes of segment N of the old one. The downloader refuses to
            // resume in exactly that case, from the same hash, so the two agree here as well.
            val stored = state.playlistHash
            if (stored != null && segmentHash(source) != stored) {
                logcat(LogPriority.INFO) { "hls: the playlist here is not the one the download saved" }
                return@runCatching null
            }
            // One playlist is kept for the episode being played and no more: the text is not small,
            // and an episode that is not on screen is not being asked about.
            if (sources.size > MAX_CACHED) sources.keys.removeIf { it != episodeId }
            val port = PartialStreamServer.portFor(context) ?: return@runCatching null
            PartialStreamServer.registerOnline(episodeId, playlistUrl)
            "http://127.0.0.1:$port/h/$episodeId.m3u8"
        }.onFailure {
            logcat(LogPriority.WARN, it) { "hls: the local playlist was not offered" }
        }.getOrNull()
    }

    fun forget(episodeId: Long) {
        sources.remove(episodeId)
    }

    /**
     * The address of the segment the downloader saved as [name], as the source hands it out, so a
     * file that has already been moved away can still be played from where it came from.
     */
    fun remoteSegment(episodeId: Long, name: String): String? {
        val source = sources[episodeId] ?: return null
        val base = source.baseUrl.toHttpUrlOrNull() ?: return null
        val index = name.removePrefix(SEGMENT_PREFIX).toIntOrNull() ?: return null
        val line = source.text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .elementAtOrNull(index)
            ?: return null
        return absolute(line, base.toString())
    }

    /**
     * Reads the playlist the player was given. A master is followed to the rendition with the most
     * bandwidth, which is the one the downloader saved, so the segments it kept are the ones this
     * playlist names.
     */
    private suspend fun load(url: String, headers: Headers?): Source? {
        var current = url
        repeat(2) {
            val text = fetch(current, headers) ?: return null
            if (text.contains("#EXTINF")) return Source(text, current, url)
            val next = bestVariant(text, current) ?: return null
            current = next
        }
        return null
    }

    /**
     * The hash the downloader stores for a playlist: its segment list, resolved and in order.
     *
     * Read the same way the downloader reads it - a URI line after each #EXTINF, made absolute
     * against the media playlist - so the two numbers describe the same list.
     */
    private fun segmentHash(source: Source): Int? {
        val base = source.baseUrl.toHttpUrlOrNull() ?: return null
        val segments = mutableListOf<String>()
        var expect = false
        source.text.lineSequence().forEach { raw ->
            val line = raw.trim()
            when {
                line.isEmpty() -> Unit
                line.startsWith("#EXTINF") -> expect = true
                line.startsWith("#") -> Unit
                expect -> {
                    base.resolve(line)?.let { segments += it.toString() }
                    expect = false
                }
            }
        }
        return if (segments.isEmpty()) null else segments.joinToString(",").hashCode()
    }

    private fun bestVariant(text: String, playlistUrl: String): String? {
        var pending: Long? = null
        var best: Pair<Long, String>? = null
        text.lineSequence().forEach { raw ->
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-STREAM-INF") -> {
                    pending = BANDWIDTH.find(line)?.groupValues?.get(1)?.toLongOrNull()
                }
                line.isNotEmpty() && !line.startsWith("#") && pending != null -> {
                    val bandwidth = pending ?: 0L
                    pending = null
                    val currentBest = best
                    if (currentBest == null || bandwidth > currentBest.first) best = bandwidth to line
                }
            }
        }
        val chosen = best?.second ?: return null
        return absolute(chosen, playlistUrl)
    }

    private fun fetch(url: String, headers: Headers?): String? {
        val request = Request.Builder()
            .url(url)
            .apply { headers?.let { this.headers(it) } }
            .build()
        return runCatching {
            Injekt.get<NetworkHelper>().client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                response.body.string()
            }
        }.onFailure {
            logcat(LogPriority.WARN, it) { "hls: the playlist could not be read" }
        }.getOrNull()
    }

    /**
     * The playlist as it stands now: each segment that is on the phone points at this server, each
     * one that is not keeps its own address, and every other line is passed through with its
     * addresses made absolute so a relative one still resolves from the player's side. Keys and
     * other URI carrying tags are passed through the same way, so an encrypted playlist keeps
     * working from where it came from.
     */
    fun buildPlaylist(episodeId: Long, dir: File, state: PartialDownloadState, port: Int): String? {
        val source = sources[episodeId] ?: return null
        val base = source.baseUrl.toHttpUrlOrNull() ?: return null
        val out = StringBuilder()
        var index = 0
        source.text.lineSequence().forEach { raw ->
            val line = raw.trim()
            when {
                line.isEmpty() -> out.append('\n')
                line.startsWith("#EXT-X-ENDLIST") -> {
                    // The end marker is the origin's own, and it stays: every segment is listed here
                    // either way - the ones that are here are served from this phone and the rest
                    // from the source - so a playlist without it says the episode is live, and a
                    // player waits at the end for segments that will never be listed. Where the
                    // bytes come from must not change where the episode starts or ends.
                    out.append(line).append('\n')
                }
                line.startsWith("#EXT-X-MAP") -> {
                    out.append(
                        withUri(line, base.toString()) { uri ->
                            val init = File(dir, INIT_NAME)
                            if (init.exists()) local(port, episodeId, init.name) else absolute(uri, base.toString())
                        },
                    ).append('\n')
                }
                line.startsWith("#") -> out.append(
                    withUri(line, base.toString()) { uri ->
                        absolute(uri, base.toString())
                    },
                ).append('\n')
                else -> {
                    val here = index++
                    val file = File(dir, "$SEGMENT_PREFIX$here")
                    val target = if (here in state.segments && file.exists()) {
                        local(port, episodeId, file.name)
                    } else {
                        absolute(line, base.toString())
                    }
                    out.append(target).append('\n')
                }
            }
        }
        return out.toString()
    }

    /** The names the downloader gives the files it keeps: an init segment and one per segment. */
    private const val SEGMENT_PREFIX = "seg-"
    private const val INIT_NAME = "init"

    private val BANDWIDTH = Regex("BANDWIDTH=(\\d+)")

    /** How many playlists are held in memory at once. */
    private const val MAX_CACHED = 4

    private fun local(port: Int, episodeId: Long, name: String): String =
        "http://127.0.0.1:$port/s/$episodeId/$name"

    private fun absolute(uri: String, base: String): String {
        if (uri.startsWith("http://") || uri.startsWith("https://")) return uri
        val resolved = base.toHttpUrlOrNull()?.resolve(uri)
        return resolved?.toString() ?: uri
    }

    /** Rewrites the URI of an `#EXT-X-...:URI="..."` line and leaves the rest of it alone. */
    private fun withUri(line: String, base: String, replace: (String) -> String): String {
        val key = "URI=\""
        val start = line.indexOf(key)
        if (start < 0) return line
        val end = line.indexOf('"', start + key.length)
        if (end < 0) return line
        val uri = line.substring(start + key.length, end)
        return line.substring(0, start + key.length) + replace(uri) + line.substring(end)
    }
}
