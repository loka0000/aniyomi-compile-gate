package eu.kanade.tachiyomi.data.download.anime

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import tachiyomi.domain.feature.service.FeaturePreferences
import tachiyomi.domain.items.episode.repository.EpisodeRepository
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile

/**
 * The episode being downloaded, played from what is already on this phone.
 *
 * A download writes the file where it belongs in the file itself: the bytes of a chunk go to their
 * own offset, so the part already fetched is a real file that can be read from the first byte. This
 * serves that file over the loopback address, with `Range` and a body that waits at the edge of what
 * has arrived instead of ending there, so the player follows the download as it grows.
 *
 * It is only ever used when it is safe: the feature's switch on, the whole length known, the first
 * megabyte here, and the file's index already at the start - a file written for streaming carries
 * it there, and one that keeps it at the end is left to the stream until that end arrives. Anything
 * else falls back to the stream, so a normal episode, an unsupported download or a failure here
 * changes nothing about playback.
 */
object PartialStreamServer {

    /**
     * Whether the file's index is already in the part that is here.
     *
     * An MP4 keeps its index in a `moov` box, and a file written for streaming puts that box before
     * the picture. Reading the first megabytes for those four bytes is enough to know which kind of
     * file this is, and it costs one read instead of a player left buffering at nothing.
     */
    private fun indexInHead(file: File, available: Long): Boolean = runCatching {
        val limit = minOf(available, MOOV_SCAN_BYTES).toInt()
        if (limit < 8) return@runCatching false
        file.inputStream().use { input ->
            val bytes = ByteArray(limit)
            var read = 0
            while (read < limit) {
                val step = input.read(bytes, read, limit - read)
                if (step <= 0) break
                read += step
            }
            var i = 0
            while (i + 3 < read) {
                if (bytes[i] == 'm'.code.toByte() &&
                    bytes[i + 1] == 'o'.code.toByte() &&
                    bytes[i + 2] == 'o'.code.toByte() &&
                    bytes[i + 3] == 'v'.code.toByte()
                ) {
                    return@runCatching true
                }
                i += 1
            }
            false
        }
    }.getOrDefault(false)

    /** How much of the start is searched for the index: every file that streams has it in here. */
    private const val MOOV_SCAN_BYTES = 2L * 1024 * 1024

    /** How much of the start of the file has to be there before it is worth serving. */
    private const val HEAD_BYTES = 1L * 1024 * 1024

    /** How long a read waits at the edge of the download before it gives up. */
    private const val WAIT_MS = 60_000L

    /** How many episodes' fallback links are kept before the map is emptied. */
    private const val ONLINE_KEEP = 32

    private var server: Server? = null

    /** The stream each episode would be played from if it were not being downloaded. */
    private val online = java.util.concurrent.ConcurrentHashMap<Long, String>()

    @Volatile
    private var port = 0

    /**
     * The address to play [episodeId] from, or null when it is not being downloaded, not enough of it
     * is on the phone, or the switch is off - in which case the caller plays the stream as always.
     */
    fun urlFor(context: Context, episodeId: Long, onlineUrl: String, videoTitle: String): String? {
        return runCatching {
            if (!Injekt.get<FeaturePreferences>().downloadWhileWatching().get()) {
                logcat(LogPriority.INFO) { "partial stream: the switch is off" }
                return null
            }
            val store = PartialDownloadStore(context)
            val key = episodeId.toString()
            val state = store.load(key)
            if (state == null) {
                logcat(LogPriority.INFO) { "partial stream: nothing downloaded yet for $episodeId" }
                return null
            }
            // The bytes on disk belong to one stream: a particular source's particular quality. The
            // lookup was by episode id alone, so choosing another quality of the same episode
            // played the download that was already here - the wrong file, from the wrong source -
            // and only then noticed. A fingerprint that does not match this video is no partial.
            val expected = partialFingerprint(videoTitle, onlineUrl)
            if (state.fingerprint.isNotEmpty() && state.fingerprint != expected) {
                logcat(LogPriority.INFO) { "partial stream: the download here is another stream" }
                return null
            }
            val total = state.totalBytes
            val have = state.coversFrom(0L)
            if (total <= 0L || !store.dataFile(key).exists()) {
                logcat(LogPriority.INFO) { "partial stream: no file on disk for $episodeId" }
                return null
            }
            // Only the start matters. The end used to be required as well, on the reasoning that an
            // MP4 whose index sits at its end cannot be opened without it - but that is true of the
            // whole file and it is exactly what made this useless while a download is still running:
            // the last bytes are the last thing to arrive. The item is offered as soon as there is
            // something to play, and if it cannot be opened the player falls back to the stream.
            if (have < minOf(total, HEAD_BYTES)) {
                logcat(LogPriority.INFO) { "partial stream: only $have of $total for $episodeId, not yet" }
                return null
            }
            // The file is only worth serving if the player can open it: an MP4 whose index sits at
            // the end cannot be read until that end arrives, and serving it anyway is a player that
            // buffers for nothing and then falls back to the stream. A file written for streaming
            // carries its index at the start, and that is the one this reads for.
            if (!indexInHead(store.dataFile(key), have)) {
                logcat(LogPriority.INFO) { "partial stream: the index is not at the start yet for $episodeId" }
                return null
            }
            val started = ensureStarted(context) ?: run {
                logcat(LogPriority.INFO) { "partial stream: the server did not start" }
                return null
            }
            registerOnline(episodeId, onlineUrl)
            logcat(LogPriority.INFO) { "partial stream: playing $episodeId from the phone, $have of $total" }
            "http://127.0.0.1:$started/p/$episodeId"
        }.onFailure {
            logcat(LogPriority.WARN, it) { "partial stream: could not be offered" }
        }.getOrNull()
    }

    /** How much of [episodeId] is on the phone right now, so a slow download is not called a stall. */
    fun downloadedBytes(context: Context, episodeId: Long): Long =
        runCatching {
            // How far the file is fetched without a gap, not how big it is on disk: the downloader
            // preallocates the whole file, so its length is the episode's full size from the first
            // second and a stalled download was reported as progress - the player never gave up on
            // it, and never fell back to the stream.
            PartialDownloadStore(context).load(episodeId.toString())?.coversFrom(0L) ?: 0L
        }.getOrDefault(0L)

    /** The stream to fall back to for [episodeId]: a partial file and a playlist both use this. */
    fun registerOnline(episodeId: Long, onlineUrl: String) {
        // One entry per episode played from a partial, and nothing removed them: a long session of
        // episodes kept every address it had ever served.
        if (online.size > ONLINE_KEEP) online.clear()
        online[episodeId] = onlineUrl
    }

    /**
     * Whether [url] is one of this server's addresses, so a failure on it is ours to handle.
     *
     * The port is part of the test, and the server's own port at that: another program's loopback
     * address, or an extension's, matched the bare prefix and its last path segment was then
     * answered with whatever episode carried that number. With the server stopped there is no
     * address of ours at all.
     */
    fun isServing(url: String?): Boolean {
        val listening = port
        return listening > 0 && url != null && url.startsWith("http://127.0.0.1:$listening/")
    }

    /**
     * The stream to fall back to when a partial one fails, so a failure here costs a restart of the
     * item and not the episode: null when this address is not ours or nothing is known about it.
     */
    fun onlineFor(url: String?): String? {
        if (!isServing(url)) return null
        val name = url?.substringAfterLast('/')?.substringBefore('?') ?: return null
        // A partial file is /p/<id>, a playlist is /h/<id>.m3u8: both answer with the episode.
        val id = name.substringBefore('.').toLongOrNull() ?: return null
        return online[id]
    }

    /**
     * Stops the loopback server and forgets its port.
     *
     * Idempotent, and safe to call when nothing was ever started: the socket, the file handle behind
     * it and the addresses remembered for it all go with the playback that needed them instead of
     * living for the rest of the process.
     */
    @Synchronized
    fun stop() {
        val running = server ?: return
        server = null
        port = 0
        online.clear()
        runCatching { running.stop() }
    }

    /** The port the server is on, started if need be, for the HLS playlist to point at. */
    fun portFor(context: Context): Int? = ensureStarted(context)

    @Synchronized
    private fun ensureStarted(context: Context): Int? {
        server?.let { if (port > 0) return port }
        return runCatching {
            val created = Server(context)
            created.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            server = created
            port = created.listeningPort
            port.takeIf { it > 0 }
        }.onFailure {
            logcat(LogPriority.WARN, it) { "partial stream: the server did not start" }
        }.getOrNull()
    }

    private class Server(private val context: Context) : NanoHTTPD("127.0.0.1", 0) {

        override fun serve(session: IHTTPSession): Response {
            val path = session.uri.substringBefore('?')
            if (path.startsWith("/h/")) return servePlaylist(session)
            if (path.startsWith("/s/")) return serveSegment(session)
            val id = session.uri.substringAfterLast('/').substringBefore('?').toLongOrNull()
                ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "no")
            val store = PartialDownloadStore(context)
            val key = id.toString()
            val state = store.load(key)
            if (state == null) {
                // The download finished under the player and its bytes were moved into the downloads
                // folder, or it was cancelled and cleared. A finished episode is answered from that
                // file: a seek in a fully downloaded episode must not need the network - he may be on
                // a train with no signal - and a redirect would not do it, because the player's http
                // source cannot follow one out of http.
                joinedFile(id)?.let { return serveLocal(session, it) }
                // Nothing local to play: the source's own address, which is what the segment path
                // answers with, and a 404 when even that is unknown.
                val remote = online[id]
                    ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "no")
                return newFixedLengthResponse(Response.Status.REDIRECT, MIME_PLAINTEXT, "").apply {
                    addHeader("Location", remote)
                }
            }
            val total = state.totalBytes
            val file = store.dataFile(key)
            if (total <= 0L || !file.exists()) {
                return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "no")
            }
            val range = session.headers["range"]
            // A multi-range request ("bytes=0-99,200-299") is answered with its first range: this
            // server sends one body, and reading the whole spec as one range answered the whole
            // file.
            val spec = range?.substringAfter("bytes=", "")?.substringBefore(',')
            val start = spec?.substringBefore('-')?.toLongOrNull() ?: 0L
            val requestedEnd = spec?.substringAfter('-', "")?.toLongOrNull()
            // "bytes=-500" asks for the last five hundred bytes, not for the first five hundred and
            // one: a suffix range has no start, and reading the missing number as zero answered a
            // legal request with the wrong bytes.
            val suffix = spec != null && spec.startsWith("-") && requestedEnd != null
            val from = if (suffix) {
                (total - requestedEnd!!).coerceIn(0L, (total - 1).coerceAtLeast(0L))
            } else {
                start
            }
            // A range that starts at or past the end is not a byte of the file. Clamping it to the
            // last byte answered 206 with that one byte, and a client that trusts Content-Range then
            // asked for the same byte again - an endless request loop against this server. 416 with
            // the real length is what a range past the end is answered with.
            if (from >= total) {
                val past = newFixedLengthResponse(
                    Response.Status.RANGE_NOT_SATISFIABLE,
                    MIME_PLAINTEXT,
                    "",
                )
                past.addHeader("Content-Range", "bytes */$total")
                return past
            }
            // A range has two ends. Only the first was read, so a player asking for the first
            // megabyte was answered with the whole rest of the file: an index read pulled gigabytes
            // through the phone and the player waited for bytes it never asked for.
            // A suffix range's number is a length, not an end: "bytes=-500" of a 100000-byte file
            // starts at 99500 and ends at 99999, not at 500. Reading it as an end answered the last
            // byte only - and a set reading an MP4's index from the tail asks exactly this way.
            var to = (if (suffix) total - 1 else requestedEnd ?: (total - 1)).coerceIn(from, total - 1)
            // A suffix read is answered from what has already arrived, so its end has to be inside
            // that: promising the whole tail and stopping at the download's edge is a truncated
            // response, which is worse than the wait it replaced. A tail that is not here yet is
            // answered as unsatisfiable, and the player asks again when more has landed.
            if (suffix) {
                val have = state.coversFrom(0L)
                if (from >= have) {
                    val unsatisfiable = newFixedLengthResponse(
                        Response.Status.RANGE_NOT_SATISFIABLE,
                        MIME_PLAINTEXT,
                        "",
                    )
                    unsatisfiable.addHeader("Content-Range", "bytes */$total")
                    return unsatisfiable
                }
                to = to.coerceAtMost(have - 1).coerceIn(from, total - 1)
            }
            val response = newFixedLengthResponse(
                if (range != null) Response.Status.PARTIAL_CONTENT else Response.Status.OK,
                "video/mp4",
                // A request for the tail of a file that is still arriving is answered with what is
                // there: waiting for the whole download inside the body would hold the set's index
                // read until the last byte landed.
                PartialInputStream(store, key, file, from, total, waitForGrowth = !suffix),
                to - from + 1,
            )
            if (range != null) response.addHeader("Content-Range", "bytes $from-$to/$total")
            response.addHeader("Accept-Ranges", "bytes")
            return response
        }

        /** Finished downloads by episode, so a seek does not ask the database on every request. */
        private val joined = java.util.concurrent.ConcurrentHashMap<Long, UniFile>()

        /**
         * The joined file of [id] when it is a finished download, or null when it is not one.
         *
         * The positive answer is kept: a file does not stop being a finished download while the
         * episode is open. A no is not kept, so a download that finishes while the player waits for
         * it is still found by the next request.
         */
        private fun joinedFile(id: Long): UniFile? {
            joined[id]?.let { return it }
            val found = runCatching {
                val episode = runBlocking { Injekt.get<EpisodeRepository>().getEpisodeById(id) }
                    ?: return@runCatching null
                val anime = runBlocking { Injekt.get<AnimeRepository>().getAnimeById(episode.animeId) }
                val downloaded = Injekt.get<AnimeDownloadManager>().isEpisodeDownloaded(
                    episode.name,
                    episode.scanlator,
                    anime.title,
                    anime.source,
                )
                if (!downloaded) return@runCatching null
                val source = Injekt.get<AnimeSourceManager>().getOrStub(anime.source)
                Injekt.get<AnimeDownloadProvider>()
                    .findEpisodeDir(episode.name, episode.scanlator, anime.title, source)
                    ?.listFiles()
                    ?.firstOrNull { "video" in it.type.orEmpty() }
            }.getOrNull() ?: return null
            joined[id] = found
            return found
        }

        /**
         * One finished download, answered from the phone's own file.
         *
         * The same range rules the partial path follows, over a file that is complete: nothing is
         * waited for, because nothing more is coming.
         */
        private fun serveLocal(session: IHTTPSession, file: UniFile): Response {
            val length = file.length()
            if (length <= 0L) return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "no")
            val spec = session.headers["range"]?.substringAfter("bytes=", "")?.substringBefore(',')
            val start = spec?.substringBefore('-')?.toLongOrNull() ?: 0L
            val requestedEnd = spec?.substringAfter('-', "")?.toLongOrNull()
            val suffix = spec != null && spec.startsWith("-") && requestedEnd != null
            val from = if (suffix) {
                (length - requestedEnd!!).coerceIn(0L, (length - 1).coerceAtLeast(0L))
            } else {
                start
            }
            if (from >= length) {
                val past = newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, MIME_PLAINTEXT, "")
                past.addHeader("Content-Range", "bytes */$length")
                return past
            }
            val to = (if (suffix) length - 1 else requestedEnd ?: (length - 1)).coerceIn(from, length - 1)
            val stream = runCatching { file.openInputStream() }.getOrNull()
                ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "no")
            // The file opens at its start and the player asks from an offset: the bytes before it are
            // read past, and a file that cannot give them is not a file to answer with.
            if (!skipTo(stream, from)) {
                runCatching { stream.close() }
                return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "no")
            }
            val response = newFixedLengthResponse(
                if (spec != null) Response.Status.PARTIAL_CONTENT else Response.Status.OK,
                typeOf(file.name.orEmpty()),
                stream,
                to - from + 1,
            )
            if (spec != null) response.addHeader("Content-Range", "bytes $from-$to/$length")
            response.addHeader("Accept-Ranges", "bytes")
            return response
        }

        /** [stream] with the first [count] bytes read past, or false when they are not all there. */
        private fun skipTo(stream: InputStream, count: Long): Boolean {
            var left = count
            val scratch = ByteArray(64 * 1024)
            while (left > 0) {
                val step = runCatching { stream.skip(left) }.getOrDefault(0L)
                if (step > 0) {
                    left -= step
                    continue
                }
                val read = runCatching { stream.read(scratch, 0, minOf(left, scratch.size.toLong()).toInt()) }
                    .getOrDefault(-1)
                if (read <= 0) return false
                left -= read
            }
            return true
        }

        /** The container the joined file is in: the app stores an episode as MP4 or as Matroska. */
        private fun typeOf(name: String): String =
            when (name.substringAfterLast('.', "").lowercase()) {
                "mkv" -> "video/x-matroska"
                "webm" -> "video/webm"
                else -> "video/mp4"
            }

        /** The playlist as it stands at this moment, so each segment that lands is picked up. */
        private fun servePlaylist(session: IHTTPSession): Response {
            val id = session.uri.substringAfter("/h/").substringBefore('.').toLongOrNull()
                ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "no")
            val store = PartialDownloadStore(context)
            val key = id.toString()
            // No state means the download finished and its segments were joined into the file that
            // is now in the downloads folder: the playlist is then the source's own, so the player
            // carries on from where it is instead of stopping on the last local segment.
            val state = store.load(key) ?: PartialDownloadState()
            val body = HybridHls.buildPlaylist(id, store.dir(key), state, listeningPort)
                ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "no")
            return newFixedLengthResponse(
                Response.Status.OK,
                "application/vnd.apple.mpegurl",
                body,
            )
        }

        /** One segment of an HLS download, as the file it already is on this phone. */
        private fun serveSegment(session: IHTTPSession): Response {
            val parts = session.uri.substringBefore('?').removePrefix("/s/").split('/')
            val id = parts.getOrNull(0)?.toLongOrNull()
                ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "no")
            val name = parts.getOrNull(1)
                ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "no")
            if (name.contains("..") || name.contains('/')) {
                return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "no")
            }
            val file = java.io.File(PartialDownloadStore(context).dir(id.toString()), name)
            if (!file.exists()) {
                // The download finished and its segments were joined into the file that is now in
                // the downloads folder, so the rest of the episode is played from the source: the
                // player follows this redirect and carries on from where it is.
                val remote = HybridHls.remoteSegment(id, name)
                    ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "no")
                return newFixedLengthResponse(Response.Status.REDIRECT, MIME_PLAINTEXT, "").apply {
                    addHeader("Location", remote)
                }
            }
            // The type follows the segment's own container. An fMP4 playlist names its fragments
            // .m4s through EXT-X-MAP, and calling those video/mp2t is a type the fragment does not
            // have - the player only survives it by sniffing. An init segment is the header of the
            // stream, not a piece of it, and it is always MP4.
            val extension = name.substringAfterLast('.', "").lowercase()
            val type = when {
                name == "init" -> "video/mp4"
                extension in MP4_SEGMENT_EXTENSIONS -> "video/mp4"
                else -> "video/mp2t"
            }
            return newFixedLengthResponse(Response.Status.OK, type, file.inputStream(), file.length())
        }
    }

    /**
     * The bytes from [from] on, and a wait instead of an end when it reaches the edge of what has
     * been fetched. The wait is over when more arrives, or when the download has stood still for
     * long enough that waiting is no longer honest.
     */
    private class PartialInputStream(
        private val store: PartialDownloadStore,
        private val key: String,
        private val file: File,
        private var position: Long,
        private val total: Long,
        /** False for a read of the file's tail, which is answered with what is already here. */
        private val waitForGrowth: Boolean = true,
    ) : InputStream() {

        private val access = RandomAccessFile(file, "r")
        private var buffer = ByteArray(0)
        private var bufferStart = 0
        private var bufferEnd = 0
        private var lastFrontier = -1L
        private var idleSince = System.currentTimeMillis()

        override fun read(): Int {
            val one = ByteArray(1)
            val read = read(one, 0, 1)
            return if (read <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len <= 0) return 0
            if (position >= total) return -1
            var available = frontier()
            if (available <= position) {
                if (!waitForGrowth) return -1
                available = awaitFrontier()
                if (available <= position) {
                    // The download stood still and the episode is not over. That is a stall, not an
                    // end: a clean end of stream here made the player treat a paused download as a
                    // finished episode - marked watched, and the next one sent - instead of falling
                    // back to the online stream the way it does for any other read error.
                    if (position < total) throw IOException("the download is not moving")
                    return -1
                }
            }
            val want = minOf(len.toLong(), available - position).toInt()
            fillBuffer(want)
            if (bufferEnd <= bufferStart) return -1
            val take = minOf(len, bufferEnd - bufferStart)
            System.arraycopy(buffer, bufferStart, b, off, take)
            bufferStart += take
            position += take
            return take
        }

        /**
         * Whether this episode is a finished download and not a cancelled one.
         *
         * A state file that is gone means one of two things, and they must not be answered alike:
         * the download finished and its bytes were moved into the downloads folder, where this
         * stream's open handle still reads them, or it was cancelled and the partial directory was
         * cleared under it, where the same handle reads the zeros the downloader preallocated up to
         * the whole length. Asked only while the answer is no: a stream that has found out it is
         * finished does not ask again.
         */
        private var finishedOnDisk = false

        private fun downloadIsFinished(): Boolean = runCatching {
            val episodeId = key.toLongOrNull() ?: return@runCatching false
            val episode = runBlocking { Injekt.get<EpisodeRepository>().getEpisodeById(episodeId) }
                ?: return@runCatching false
            val anime = runBlocking { Injekt.get<AnimeRepository>().getAnimeById(episode.animeId) }
            Injekt.get<AnimeDownloadManager>().isEpisodeDownloaded(
                episode.name,
                episode.scanlator,
                anime.title,
                anime.source,
            )
        }.getOrDefault(false)

        /** How far the file is fetched without a gap from [position]. */
        private fun frontier(): Long {
            val state = store.load(key)
            if (state != null) return state.coversFrom(position)
            // No state file means the download's own bookkeeping is gone, and the two reasons for
            // that read completely differently through this handle. A finished download moved its
            // bytes into the downloads folder and the handle still reads them, so the whole length
            // is the file's own. A cancelled one had its partial directory cleared under the handle,
            // which then reads the zeros the downloader preallocated up to the whole length: claiming
            // `total` served those zeros to the end of the episode with a matching Content-Length,
            // so the picture froze and the audio went silent with no error and no stall to fall back
            // on, while the position kept moving and downloadedBytes read zero. Answering the
            // position instead sends the read into awaitFrontier, which sees a download that is no
            // longer held and throws into the stream fallback where he stands.
            if (!finishedOnDisk) finishedOnDisk = downloadIsFinished()
            return if (finishedOnDisk) total else position
        }

        /** Waits for the download to move, and gives up when it has not moved for a long time. */
        private fun awaitFrontier(): Long {
            while (true) {
                val now = frontier()
                if (now > position) {
                    lastFrontier = now
                    idleSince = System.currentTimeMillis()
                    return now
                }
                if (now != lastFrontier) {
                    lastFrontier = now
                    idleSince = System.currentTimeMillis()
                }
                // A download that is paused or gone is not going to move, whatever the timeout says:
                // waiting the full minute there is a minute of spinner in front of a fallback that
                // was already decided. The player's own stall check takes another twenty seconds
                // after this returns, so every second held here is a second he watches a circle.
                if (downloadIsHeld()) return now
                if (System.currentTimeMillis() - idleSince > WAIT_MS) return now
                runBlocking { delay(200L) }
            }
        }

        /**
         * Whether the downloader is not fetching this episode at all right now - paused, stopped,
         * failed, or no longer in the queue - so the frontier cannot move.
         */
        private fun downloadIsHeld(): Boolean = runCatching {
            val entry = Injekt.get<AnimeDownloadManager>().queueState.value
                .firstOrNull { it.episode.id.toString() == key }
            when (entry?.status) {
                AnimeDownload.State.QUEUE, AnimeDownload.State.DOWNLOADING -> false
                else -> true
            }
        }.getOrDefault(false)

        private fun fillBuffer(size: Int) {
            if (buffer.size < size) buffer = ByteArray(maxOf(size, 64 * 1024))
            bufferStart = 0
            bufferEnd = runCatching {
                access.seek(position)
                access.read(buffer, 0, size)
            }.getOrDefault(0)
        }

        override fun close() {
            runCatching { access.close() }
            super.close()
        }
    }
}

/** Segment extensions that carry an MP4 fragment rather than a transport stream packet. */
private val MP4_SEGMENT_EXTENSIONS = setOf("mp4", "m4s", "m4v", "m4a")
