package eu.kanade.tachiyomi.data.download.anime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Dispatcher
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import logcat.LogPriority
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import tachiyomi.core.common.util.system.logcat

/**
 * One media playlist, split into the pieces that have to be fetched.
 */
data class HlsPlan(
    val segments: List<String>,
    val initSegment: String?,
)

/**
 * Downloads an HLS stream segment by segment, so an interrupted download carries on from the last
 * segment it finished instead of starting the stream again.
 *
 * ffmpeg cannot do that: it opens the playlist and pulls everything in one go, so a failure at the
 * end of a long episode throws the whole transfer away. This downloader keeps each segment as its
 * own file next to the partial state, then joins them into one file for the muxer.
 *
 * Only plain playlists are handled. An encrypted playlist (EXT-X-KEY), byte ranges, or a master
 * that keeps audio in a separate rendition returns null so the caller falls back to ffmpeg, which
 * handles those correctly even though it cannot resume.
 */
class HlsDownloader(client: OkHttpClient) {

    private val downloadClient: OkHttpClient = client.newBuilder()
        .cache(null)
        .dispatcher(dispatcher)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    /**
     * Reads the playlist and works out the segments, or returns null when ffmpeg should do it.
     *
     * [wantedHeight] is the quality he picked. A master playlist offers several renditions, and the
     * tallest was always the one taken whatever the row said: the biggest file, and the one most
     * likely to be too much for the phone.
     */
    suspend fun plan(url: String, headers: Headers, wantedHeight: Int? = null): HlsPlan? =
        withContext(Dispatchers.IO) {
        try {
            val (mediaUrl, text) = fetchPlaylist(url, headers, wantedHeight) ?: return@withContext null
            parseMedia(text, mediaUrl)
        } catch (e: LinkExpiredException) {
            throw e
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            null
        }
    }

    /**
     * Downloads every segment into [dir], skipping the ones [resume] says are done, then joins them
     * into [target].
     *
     * @param connections how many segments are fetched at once. A playlist is a long row of small
     * files and one connection leaves the line idle between them, which is what made a playlist
     * download crawl next to a plain file. One connection keeps the old path exactly as it was.
     */
    suspend fun download(
        plan: HlsPlan,
        headers: Headers,
        dir: File,
        target: File,
        resume: PartialDownloadState?,
        fingerprint: String,
        connections: Int = 1,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
        onState: (PartialDownloadState) -> Unit,
    ): PartialDownloadState = withContext(Dispatchers.IO) {
        dir.mkdirs()
        // A resume is only the same download when the fingerprint matches *and* the state describes
        // this playlist: a re-served playlist with a different segment count used to be joined from
        // the old segments, and the episode came out complete-looking with the wrong pieces in it.
        // The state is tied to this playlist and not only to the video: the same video with a
        // different list of segments - a re-served playlist, another rendition, a shifted window - is
        // a different download, and joining the old bytes behind the new list gave a file that
        // looked complete with the wrong pieces in it. The count alone was no evidence at all.
        val playlistHash = plan.segments.joinToString(",").hashCode()
        val resumed = resume?.takeIf {
            it.fingerprint == fingerprint &&
                it.playlistHash == playlistHash &&
                it.segments.isNotEmpty() &&
                it.totalBytes == plan.segments.size.toLong()
        }
        // A partial made from another rendition is not continued: its segments and its init segment
        // belong to a different playlist, and the init file was reused whatever happened, so a
        // download paused at 1080p and started again at 720p was joined behind the 1080p
        // initialisation segment - a mux that either failed (and paid for the transfer twice) or
        // played wrong. The fingerprint already refused the state; the files it describes go too.
        if (resumed == null) {
            // Cleared whether there was a state to refuse or none at all: a segment or an init file
            // left in this folder by an earlier attempt is not part of this plan, and the init file
            // was reused whenever it happened to exist.
            dir.listFiles()?.forEach { it.delete() }
        }
        var state = resumed ?: PartialDownloadState(
            fingerprint = fingerprint,
            playlistHash = playlistHash,
            totalBytes = plan.segments.size.toLong(),
        )
        onState(state)

        plan.initSegment?.let { initUrl ->
            val initFile = File(dir, INIT_FILE)
            if (!initFile.exists() || initFile.length() == 0L) {
                fetch(initUrl, headers, initFile)
            }
        }

        var doneBytes = state.segments.sumOf { File(dir, segmentName(it)).length() }
        val totalCount = plan.segments.size
        report(doneBytes, state.segments.size, totalCount, onProgress)

        // What is left to fetch, in the playlist's own order. A segment that is already on disk is
        // not fetched again, and a file that came out empty is fetched again rather than trusted.
        val pending = plan.segments.indices.filter { index ->
            index !in state.segments || File(dir, segmentName(index)).length() <= 0L
        }
        // One segment, or one connection asked for, is the plain walk it always was. Everything
        // else takes a pool: a playlist of small files spends most of its time waiting, and the
        // line stays busy when several are in flight at once.
        val workers = connections.coerceIn(1, MAX_CONNECTIONS).coerceAtMost(pending.size.coerceAtLeast(1))
        if (workers <= 1) {
            pending.forEach { index ->
                // The job is cancelled when he pauses or stops the queue, and `fetch` blocks in
                // execute() with no suspension on a healthy transfer: without this the loop walked
                // the rest of the playlist after the row already said PAUSED.
                coroutineContext.ensureActive()
                val file = File(dir, segmentName(index))
                fetch(plan.segments[index], headers, file)
                doneBytes += file.length()
                state = state.withSegment(index)
                onState(state)
                report(doneBytes, state.segments.size, totalCount, onProgress)
            }
        } else {
            // One counter hands out the next segment to whichever worker is free, so no two of them
            // take the same one. The state and the figures are written under one lock: a segment
            // that finished is recorded once, and the saved state is never written by two threads
            // at the same time.
            val lock = Any()
            val next = AtomicInteger(0)
            coroutineScope {
                repeat(workers) {
                    launch(Dispatchers.IO) {
                        while (true) {
                            // The same check as the single-connection walk: a pool of twelve
                            // workers kept pulling every remaining segment of a paused download.
                            coroutineContext.ensureActive()
                            val position = next.getAndIncrement()
                            if (position >= pending.size) break
                            val index = pending[position]
                            val file = File(dir, segmentName(index))
                            fetch(plan.segments[index], headers, file)
                            synchronized(lock) {
                                doneBytes += file.length()
                                state = state.withSegment(index)
                                onState(state)
                                report(doneBytes, state.segments.size, totalCount, onProgress)
                            }
                        }
                    }
                }
            }
        }

        coroutineContext.ensureActive()
        join(plan, dir, target)
        onProgress(target.length(), target.length())
        state
    }

    /**
     * Progress is reported in bytes, so the speed stays meaningful. The size of the whole stream is
     * not known up front, so it is estimated from the segments that have already arrived.
     */
    private fun report(
        bytes: Long,
        doneSegments: Int,
        totalSegments: Int,
        onProgress: (Long, Long) -> Unit,
    ) {
        // The size of the stream is estimated from the segments that have arrived, and the estimate
        // is measured once, from the first segment that finishes: recomputing it every time made
        // «12 MB / 340 MB» grow and shrink through the transfer as segments came in at different
        // sizes. It is never allowed under what has really been written.
        if (doneSegments > 0 && segmentEstimate == 0L) {
            segmentEstimate = bytes / doneSegments
        }
        val estimate = (segmentEstimate * totalSegments).coerceAtLeast(bytes)
        onProgress(bytes, estimate)
    }

    /** The size of one segment as measured from the first one that finished, or 0 before that. */
    @Volatile private var segmentEstimate = 0L


    /** One rendition a master playlist offers. */
    private data class Variant(val bandwidth: Int, val height: Int?, val url: String)

    /**
     * Returns the media playlist and its URL, following a master playlist to the variant he picked
     * when that is what the link points at, and to the tallest one otherwise.
     */
    private suspend fun fetchPlaylist(
        url: String,
        headers: Headers,
        wantedHeight: Int?,
    ): Pair<String, String>? {
        val text = fetchText(url, headers)
        if (!text.contains("#EXT-X-STREAM-INF")) return url to text

        // A separate audio rendition would be lost by joining the video segments alone.
        if (text.lineSequence().any { it.startsWith("#EXT-X-MEDIA:") && it.contains("URI=") }) return null

        val variants = mutableListOf<Variant>()
        var pending: Variant? = null
        text.lineSequence().forEach { raw ->
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-STREAM-INF:") -> {
                    pending = Variant(
                        bandwidth = BANDWIDTH.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0,
                        height = HEIGHT.find(line)?.groupValues?.get(1)?.toIntOrNull(),
                        url = "",
                    )
                }
                line.isEmpty() || line.startsWith("#") -> Unit
                pending != null -> {
                    variants += pending!!.copy(url = line)
                    pending = null
                }
            }
        }
        if (variants.isEmpty()) return null

        // The quality he picked, honoured: the tallest rendition at or below it, or the smallest one
        // when every rendition is above it. Without a pick, the tallest, as before.
        val chosen = if (wantedHeight != null) {
            val named = variants.filter { it.height != null }
            named.filter { it.height!! <= wantedHeight }.maxByOrNull { it.height!! }
                // Every rendition is above the pick: the smallest of them is the closest to it.
                ?: named.minByOrNull { it.height!! }
                // No rendition names a height at all, so the pick cannot be matched: the largest is
                // taken by bandwidth. The first in the list - usually the smallest - was taken
                // before, while the row still said the height he picked.
                ?: variants.maxByOrNull { it.bandwidth }
        } else {
            variants.maxByOrNull { it.bandwidth }
        } ?: return null
        // Said plainly which one was taken: the row could only say «غير معروف» for a master link.
        logcat(LogPriority.INFO) {
            "master playlist: taking ${chosen.height?.let { "${it}p" } ?: "an unnamed rendition"} " +
                "(${chosen.bandwidth} bps) of ${variants.size} offered" +
                if (wantedHeight != null) ", for the ${wantedHeight}p he picked" else ""
        }
        val mediaUrl = resolve(url, chosen.url) ?: return null
        return mediaUrl to fetchText(mediaUrl, headers)
    }

    /** Reads a media playlist, or returns null when it is not something this downloader can join. */
    private fun parseMedia(text: String, playlistUrl: String): HlsPlan? {
        if (!text.contains("#EXTINF")) return null
        // A live playlist has no end: downloading its current window and calling it a finished
        // episode cut the episode short at whatever was published when he pressed.
        if (!text.lineSequence().any { it.trim() == "#EXT-X-ENDLIST" }) return null
        if (text.contains("#EXT-X-BYTERANGE")) return null
        if (text.lineSequence().any { it.startsWith("#EXT-X-KEY:") && !it.contains("METHOD=NONE") }) return null

        // A stream that re-initialises part way through - a discontinuity, an ad break, a source
        // that rotates - cannot be joined behind one init segment: the fragments after the change
        // decode against the wrong initialisation, so the mux either failed (and the episode was
        // paid for twice through ffmpeg) or played wrong from there on. ffmpeg handles those.
        val maps = text.lineSequence().filter { it.startsWith("#EXT-X-MAP:") }.toList()
        if (maps.size > 1) return null
        // A map that is a byte range inside a bigger file would be fetched whole here, which is not
        // the initialisation segment at all. ffmpeg reads the range.
        if (maps.singleOrNull()?.contains("BYTERANGE") == true) return null

        val initSegment = maps.firstOrNull()
            ?.let { MAP_URI.find(it)?.groupValues?.get(1) }
            ?.let { resolve(playlistUrl, it) }

        val segments = mutableListOf<String>()
        var expectUri = false
        text.lineSequence().forEach { raw ->
            val line = raw.trim()
            when {
                line.isEmpty() -> Unit
                line.startsWith("#EXTINF") -> expectUri = true
                line.startsWith("#") -> Unit
                expectUri -> {
                    resolve(playlistUrl, line)?.let { segments += it }
                    expectUri = false
                }
            }
        }

        if (segments.isEmpty()) return null
        return HlsPlan(segments = segments, initSegment = initSegment)
    }

    private fun resolve(base: String, reference: String): String? {
        val baseUrl = base.toHttpUrlOrNull() ?: return null
        return baseUrl.resolve(reference)?.toString()
    }

    private suspend fun fetchText(url: String, headers: Headers): String {
        val request = Request.Builder().url(url).headers(headers).build()
        return downloadClient.newCall(request).execute().use { response ->
            throwIfExpired(response.code)
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            response.body.string()
        }
    }

    /** One segment, retried on its own with a growing delay before it gives up. */
    private suspend fun fetch(url: String, headers: Headers, target: File) {
        var attempt = 0
        while (true) {
            try {
                val request = Request.Builder().url(url).headers(headers).build()
                downloadClient.newCall(request).execute().use { response ->
                    throwIfExpired(response.code)
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                    // A source that answers 200 with a challenge page, a login form or an error
                    // document used to have that written straight into the segment: the episode was
                    // then complete by every count and broken where it mattered. The type, the
                    // length and the first bytes are all checked, and a segment that is not media is
                    // a failed segment, so it is retried and then reported.
                    val type = response.header("Content-Type").orEmpty().lowercase()
                    if (type.contains("text/") || type.contains("json") || type.contains("xml")) {
                        throw IOException("segment answered as $type")
                    }
                    val declared = response.header("Content-Length")?.toLongOrNull()
                    var written = 0L
                    var first = -1
                    target.outputStream().use { output ->
                        response.body.byteStream().use { input ->
                            val buffer = ByteArray(BUFFER_BYTES)
                            while (true) {
                                val read = input.read(buffer)
                                if (read <= 0) break
                                if (first < 0) first = buffer[0].toInt() and 0xFF
                                output.write(buffer, 0, read)
                                written += read
                            }
                        }
                    }
                    if (written <= 0L) throw IOException("empty segment")
                    if (declared != null && declared > 0L && written != declared) {
                        throw IOException("segment is $written of $declared bytes")
                    }
                    if (!looksLikeMedia(first)) throw IOException("segment does not begin like media")
                }
                return
            } catch (e: LinkExpiredException) {
                throw e
            } catch (e: Exception) {
                if (e is CancellationException) {
                    // A cancelled segment is a half-written file, and the resume path trusts any
                    // segment file with bytes in it: the truncated segment was joined into the
                    // episode, so the mux either failed and fell back to a full re-download or
                    // produced a file with a corrupt stretch. It is removed before the throw.
                    target.delete()
                    throw e
                }
                target.delete()
                attempt++
                if (attempt > MAX_RETRIES) throw e
                delay(backoffMillis(attempt))
            }
        }
    }

    /**
     * Whether the first byte of a segment looks like media rather than a document.
     *
     * A transport stream starts with its sync byte 0x47, a fragmented MP4 with a box length, and a
     * WebVTT or subtitle segment with text the muxer reads anyway. What is refused is what a refused
     * request actually answers with: markup and JSON.
     */
    private fun looksLikeMedia(firstByte: Int): Boolean = when (firstByte) {
        -1 -> false
        '<'.code, '{'.code, '['.code -> false
        else -> true
    }

    /** Joins the init segment (if any) and every segment into one file, in order. */
    private fun join(plan: HlsPlan, dir: File, target: File) {
        target.delete()
        target.parentFile?.mkdirs()
        target.outputStream().use { output ->
            if (plan.initSegment != null) {
                File(dir, INIT_FILE).inputStream().use { it.copyTo(output) }
            }
            plan.segments.indices.forEach { index ->
                File(dir, segmentName(index)).inputStream().use { it.copyTo(output) }
            }
        }
    }

    private fun throwIfExpired(code: Int) {
        if (code == 401 || code == 403 || code == 410) throw LinkExpiredException(code)
    }

    private fun backoffMillis(attempt: Int): Long = (1L shl (attempt - 1).coerceAtMost(4)) * 1000L

    private companion object {
        /** How much of a segment is read at a time. */
        const val BUFFER_BYTES = 64 * 1024

        const val MAX_RETRIES = 4

        /** The most segments fetched at once, whatever the setting says. */
        const val MAX_CONNECTIONS = 20
        const val READ_TIMEOUT_SECONDS = 60L
        const val INIT_FILE = "init"
        val BANDWIDTH = Regex("BANDWIDTH=(\\d+)")
        val HEIGHT = Regex("RESOLUTION=\\d+x(\\d+)")
        val MAP_URI = Regex("URI=\"([^\"]+)\"")

        fun segmentName(index: Int): String = "seg-$index"

        val dispatcher = Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 32
        }
    }
}
