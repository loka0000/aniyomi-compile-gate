package eu.kanade.tachiyomi.data.download.anime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Dispatcher
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.coroutines.coroutineContext

/** The link the source handed us has expired; ask it for a fresh one before carrying on. */
class LinkExpiredException(val code: Int) : IOException("HTTP $code: the download link expired")

/** The server answered a byte range with the whole file; ranges cannot be used for this download. */
class RangeNotSupportedException : IOException("The server stopped serving byte ranges")

/** The server is asking for fewer requests for a while; the same range is worth repeating later. */
class BackPressureException(val code: Int, val retryAfterMillis: Long? = null) :
    IOException("HTTP $code: the server asked us to slow down")

/**
 * How many requests this download may have in flight at once.
 *
 * A fresh download starts with one or two connections, the way the single-connection path it
 * replaced behaved, and asks for more only while the server keeps answering: one more connection
 * every five seconds of clean transfer, up to the number in the settings. A server that answers 503
 * or 429 is pushing back, so the number is halved and the climb waits for a quiet spell. That way
 * the transfer opens with what any server will take and only reaches twelve where twelve are
 * welcome, instead of starting at twelve and being refused.
 */
private class ConnectionGate(private val maximum: Int) {

    private val limit = AtomicInteger(minOf(START_CONNECTIONS, maximum).coerceAtLeast(1))
    private val active = AtomicInteger(0)
    private val lastRejection = AtomicLong(0)
    private val lastGrowth = AtomicLong(0)

    suspend fun acquire() {
        while (true) {
            if (active.incrementAndGet() <= limit.get()) return
            active.decrementAndGet()
            delay(GATE_POLL_MS)
        }
    }

    fun release() {
        active.decrementAndGet()
    }

    /** The server pushed back: use half the connections, and wait for a quiet spell again. */
    fun rejected() {
        lastRejection.set(System.currentTimeMillis())
        while (true) {
            val current = limit.get()
            val next = maxOf(1, current / 2)
            if (current == next || limit.compareAndSet(current, next)) return
        }
    }

    /** A range came through. After a quiet spell one more connection is asked for, up to the setting. */
    fun accepted() {
        val now = System.currentTimeMillis()
        if (now - lastRejection.get() < RECOVERY_QUIET_MS) return
        if (now - lastGrowth.get() < GROWTH_INTERVAL_MS) return
        while (true) {
            val current = limit.get()
            val next = minOf(maximum.coerceAtLeast(1), current + 1)
            if (current == next) return
            if (limit.compareAndSet(current, next)) {
                lastGrowth.set(now)
                return
            }
        }
    }

    private companion object {
        const val GATE_POLL_MS = 200L
        const val RECOVERY_QUIET_MS = 20_000L
        const val GROWTH_INTERVAL_MS = 5_000L

        /** How many connections a fresh download opens with, whatever the setting allows. */
        const val START_CONNECTIONS = 2
    }
}

data class DownloadProbe(
    val size: Long,
    val supportsRanges: Boolean,
    val etag: String?,
    val lastModified: String?,
)

/**
 * Downloads a direct video file over several connections at once, and carries on from where it
 * stopped instead of starting the file again.
 *
 * CloudStream downloads with a pool of parallel connections, which is what makes a slow server
 * tolerable. Aniyomi handed every video to ffmpeg, which uses a single connection for a plain HTTP
 * file, so this downloader splits the file into ranges and fetches them side by side.
 *
 * What is on disk is written down through [PartialDownloadState] while the transfer runs, not only
 * when a range finishes, so a dropped connection, a pause or an app restart costs the last couple of
 * seconds and nothing more. Each range is retried on its own with a growing delay, and a range that
 * stops halfway is picked up from the byte it reached.
 *
 * It is only used for plain HTTP(S) files. Playlists go to [HlsDownloader] or ffmpeg, and torrents
 * to the torrent server.
 */
class ParallelVideoDownloader(client: OkHttpClient) {

    /**
     * The client used for the transfer itself. The source client caps a whole call at two minutes
     * (NetworkHelper), which kills any range that takes longer than that and takes the file with
     * it, so the cap is removed here and only the read timeout is kept.
     */
    private val downloadClient: OkHttpClient = client.newBuilder()
        .cache(null)
        .dispatcher(sharedDispatcher)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    /**
     * Asks the server for the file size and whether it can serve byte ranges. The same probe also
     * reports the validators, so a resumed file is only continued when it is still the same file.
     */
    suspend fun probe(url: String, headers: Headers): DownloadProbe = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .headers(headers)
            .header("Accept-Encoding", "identity")
            .header("Range", "bytes=0-0")
            .build()

        downloadClient.newCall(request).execute().use { response ->
            throwIfExpired(response.code)
            throwIfBusy(response.code, response.header("Retry-After"))
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")

            val contentRange = response.header("Content-Range")
            val total = contentRange?.substringAfterLast('/')?.trim()?.toLongOrNull()
            DownloadProbe(
                // A 206 that does not say how long the file is answers with one byte: its body's
                // length is the range, not the file. Reading it as the size declared the download
                // complete after that one byte.
                size = total ?: if (response.code == 206) 0L else response.body.contentLength(),
                supportsRanges = response.code == 206 && total != null,
                etag = response.header("ETag"),
                lastModified = response.header("Last-Modified"),
            )
        }
    }

    /**
     * Downloads [url] into [target], resuming from [resume] when it belongs to the same file.
     *
     * @param target a random access file the bytes are written to.
     * @param resume what a previous attempt already wrote, or null to start from the beginning.
     * @param fingerprint identifies the file the bytes belong to; a different one discards [resume].
     * @param ensureSpace called with the file size once it is known, and throws when there is no room.
     * @param onProgress called with the bytes on disk and the total size.
     * @param onState called as the transfer advances so the caller can persist what is on disk.
     * @param isOnline whether the phone has a connection right now; the transfer waits for one.
     * @param onWaiting called with true while the transfer sits out a delay, so the caller can show
     * that it is still going instead of reporting a failure.
     */
    suspend fun download(
        url: String,
        headers: Headers,
        target: File,
        connections: Int,
        resume: PartialDownloadState?,
        fingerprint: String,
        isOnline: () -> Boolean,
        ensureSpace: (internalBytes: Long, externalBytes: Long) -> Unit,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
        onState: (PartialDownloadState) -> Unit,
        onWaiting: (Boolean) -> Unit = {},
    ): PartialDownloadState = withContext(Dispatchers.IO) {
        val probe = probeWithRetry(url, headers, isOnline, onWaiting)
        val total = probe.size

        val resumed = resume?.takeIf {
            it.canResume(probe, fingerprint) &&
                target.exists() &&
                (probe.size <= 0 || target.length() == probe.size)
        }
        if (resumed == null) target.delete()
        val state = resumed ?: PartialDownloadState(
            fingerprint = fingerprint,
            totalBytes = total,
            etag = probe.etag,
            lastModified = probe.lastModified,
        )

        target.parentFile?.mkdirs()
        if (!target.exists()) target.createNewFile()
        if (total > 0) {
            // What is still to be fetched, not the whole file again: a resumed download already has
            // most of it on disk, and asking for the full length twice failed a resume with
            // "insufficient space" on a device where the remaining bytes would have fit.
            val remaining = (total - state.completedBytes()).coerceAtLeast(0L)
            ensureSpace(remaining, remaining)
            RandomAccessFile(target, "rw").use { it.setLength(total) }
        }

        onProgress(state.completedBytes(), total)

        val chunks = if (probe.supportsRanges && total > 0 && connections > 1) {
            chunkRanges(total, connections)
        } else {
            emptyList()
        }

        if (chunks.isEmpty()) {
            return@withContext downloadWhole(
                url = url,
                headers = headers,
                target = target,
                total = total,
                state = state,
                isOnline = isOnline,
                onProgress = onProgress,
                onState = onState,
                onWaiting = onWaiting,
            )
        }

        // Where each connection is now. The bytes before it are good bytes, so they are written
        // down as the transfer runs and a drop, a pause or a retry carries on from there.
        val positions = AtomicLongArray(chunks.size)
        chunks.forEachIndexed { index, chunk -> positions.set(index, chunk.first) }
        val starts = chunks.map { state.coversFrom(it.first) }
        val done = AtomicLong(state.completedBytes())
        val lastReport = AtomicLong(0)
        val lock = Mutex()
        val gate = ConnectionGate(connections)
        var current = state

        suspend fun save(finished: Int = -1) {
            lock.withLock {
                if (finished >= 0) {
                    current = current.withRange(chunks[finished].first, chunks[finished].last)
                }
                chunks.indices.forEach { index ->
                    val reached = positions.get(index) - 1
                    if (reached >= chunks[index].first) {
                        current = current.withRange(chunks[index].first, reached)
                    }
                }
                onState(current)
            }
        }

        try {
            coroutineScope {
                val saver = launch {
                    while (true) {
                        delay(PERSIST_INTERVAL_MS)
                        save()
                    }
                }
                try {
                    chunks.indices.map { index ->
                        val chunk = chunks[index]
                        val from = starts[index]
                        async {
                            if (from <= chunk.last) {
                                downloadRange(
                                    url = url,
                                    headers = headers,
                                    target = target,
                                    from = from,
                                    to = chunk.last,
                                    totalSize = total,
                                    positions = positions,
                                    index = index,
                                    gate = gate,
                                    isOnline = isOnline,
                                    onWaiting = onWaiting,
                                    onBytes = { count ->
                                        report(done.addAndGet(count), total, lastReport, onProgress)
                                    },
                                )
                            }
                            save(index)
                        }
                    }.awaitAll()
                } finally {
                    saver.cancel()
                    // A pause or a stop lands here too, so what is on disk is never lost.
                    withContext(NonCancellable) { save() }
                }
            }
        } catch (e: RangeNotSupportedException) {
            // The server answered a range with the whole file. Start over on one connection.
            val fresh = current.copy(ranges = emptyList())
            onState(fresh)
            return@withContext downloadWhole(
                url = url,
                headers = headers,
                target = target,
                total = total,
                state = fresh,
                isOnline = isOnline,
                onProgress = onProgress,
                onState = onState,
                onWaiting = onWaiting,
            )
        }

        onProgress(total, total)
        current
    }

    /**
     * Downloads the file on a single connection, for servers that cannot serve ranges. What a
     * previous attempt wrote is continued from, and the position is written down as it goes.
     */
    private suspend fun downloadWhole(
        url: String,
        headers: Headers,
        target: File,
        total: Long,
        state: PartialDownloadState,
        isOnline: () -> Boolean,
        onProgress: (Long, Long) -> Unit,
        onState: (PartialDownloadState) -> Unit,
        onWaiting: (Boolean) -> Unit,
    ): PartialDownloadState {
        var current = state
        var saved = state.completedBytes()
        var start = if (total > 0) state.coversFrom(0).coerceAtMost(total) else 0L

        // The file is already on disk in full, only the copy into the download folder is left.
        if (total > 0L && start >= total) {
            val finished = current.withRange(0, total - 1)
            onState(finished)
            onProgress(total, total)
            return finished
        }

        // Nothing to continue when the bytes the record speaks of are not on disk any more.
        if (start > 0L && (!target.exists() || target.length() < start)) {
            current = current.copy(ranges = emptyList())
            saved = 0L
            start = 0L
        }

        if (start <= 0L) {
            // The file starts again from zero, so no span of the deleted file may be trusted later.
            if (current.ranges.isNotEmpty()) {
                current = current.copy(ranges = emptyList())
                saved = 0L
                onState(current)
            }
            target.delete()
        }
        target.parentFile?.mkdirs()
        if (!target.exists()) target.createNewFile()
        onProgress(start, total)

        downloadSingle(
            url = url,
            headers = headers,
            target = target,
            startAt = start,
            total = total,
            isOnline = isOnline,
            onWaiting = onWaiting,
        ) { position ->
            onProgress(position, total)
            when {
                // The server sent the whole file again instead of the rest of it.
                position < saved -> {
                    saved = 0L
                    current = current.copy(ranges = emptyList())
                    onState(current)
                }
                position - saved >= SAVE_INTERVAL_BYTES || position == total -> {
                    saved = position
                    current = if (position > 0L) current.withRange(0, position - 1) else current
                    onState(current)
                }
            }
        }

        val finished = if (total > 0) current.withRange(0, total - 1) else current
        onState(finished)
        onProgress(total, total)
        return finished
    }

    /**
     * Reports progress at most a few times a second. Twelve connections reporting every buffer would
     * make the speed figure jump around, because it is worked out from the gap between two reports.
     */
    private fun report(
        done: Long,
        total: Long,
        lastReport: AtomicLong,
        onProgress: (Long, Long) -> Unit,
    ) {
        if (done < total) {
            val now = System.currentTimeMillis()
            if (now - lastReport.get() < PROGRESS_INTERVAL_MS) return
            lastReport.set(now)
        }
        onProgress(done, total)
    }

    /** A file may only be continued when it is still the same file and nothing about it changed. */
    private fun PartialDownloadState.canResume(probe: DownloadProbe, fingerprint: String): Boolean {
        if (this.fingerprint != fingerprint) return false
        if (probe.size > 0 && totalBytes != probe.size) return false
        if (probe.etag != null && etag != null && probe.etag != etag) return false
        if (probe.lastModified != null && lastModified != null && probe.lastModified != lastModified) return false
        return true
    }

    /**
     * One connection, straight copy, for servers that cannot serve ranges. A partly written file is
     * continued from [startAt] when the server honours the offset, and only started again when it
     * sends the whole file instead.
     */
    private suspend fun downloadSingle(
        url: String,
        headers: Headers,
        target: File,
        startAt: Long,
        total: Long,
        isOnline: () -> Boolean,
        onWaiting: (Boolean) -> Unit,
        onPosition: (Long) -> Unit,
    ) {
        var failures = 0
        var refusals = 0
        var position = startAt

        while (true) {
            waitForNetwork(isOnline, onWaiting)
            val before = position
            try {
                val request = Request.Builder()
                    .url(url)
                    .headers(headers)
                    .header("Accept-Encoding", "identity")
                    .apply { if (position > 0L) header("Range", "bytes=$position-") }
                    .build()
                downloadClient.newCall(request).execute().use { response ->
                    throwIfExpired(response.code)
                    throwIfBusy(response.code, response.header("Retry-After"))
                    // A resume of a file whose length the server never declared asks for the byte
                    // after the last one written. When that is the end of the file the server
                    // refuses the range with 416, and what is on disk is already whole: read as a
                    // failure it was retried to the attempt limit and a finished download was lost.
                    if (response.code == 416 && total <= 0L && position > 0L) return
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code}")

                    if (response.code == 206) {
                        val contentRange = response.header("Content-Range")
                        val start = contentRange
                            ?.substringAfter('=', "")
                            ?.substringBefore('-')
                            ?.trim()
                            ?.toLongOrNull()
                        if (start != null && start != position) {
                            throw IOException("The server sent the wrong range: $contentRange")
                        }
                    } else if (position > 0L) {
                        // The offset was ignored: what is on disk has to go.
                        position = 0L
                        onPosition(0L)
                    }

                    RandomAccessFile(target, "rw").use { file ->
                        file.seek(position)
                        response.body.byteStream().use { input ->
                            val buffer = ByteArray(BUFFER_SIZE)
                            while (true) {
                                coroutineContext.ensureActive()
                                val count = input.read(buffer)
                                if (count == -1) break
                                file.write(buffer, 0, count)
                                position += count
                                onPosition(position)
                            }
                        }
                    }
                }
                when {
                    total > 0L && position < total -> throw IOException("The connection closed early")
                    // The server never said how long the file is, so where the body ended says
                    // nothing about where the file ends: a connection that closed mid-file looks
                    // exactly like a finished one. The server is asked for the byte after the last
                    // one written; a short read throws, and the retry above carries on from the
                    // position it reached instead of keeping a cut file.
                    total <= 0L && hasBytesAfter(url, headers, position) ->
                        throw IOException("The connection closed early")
                }
                return
            } catch (e: LinkExpiredException) {
                throw e
            } catch (e: BackPressureException) {
                refusals = if (position > before) 0 else refusals + 1
                if (refusals > MAX_REFUSALS) throw e
                waitForRetry(e.retryAfterMillis ?: backoffMillis(refusals), onWaiting)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                failures = if (position > before) 0 else failures + 1
                if (failures > MAX_STALLED_ATTEMPTS) throw e
                waitForRetry(backoffMillis(failures), onWaiting)
            }
        }
    }

    /**
     * One range of the file, written at its own offset. A range that fails is retried from the byte
     * it reached, so a dropped connection in the middle of a range costs only that part of it.
     */
    private suspend fun downloadRange(
        url: String,
        headers: Headers,
        target: File,
        from: Long,
        to: Long,
        totalSize: Long,
        positions: AtomicLongArray,
        index: Int,
        gate: ConnectionGate,
        isOnline: () -> Boolean,
        onWaiting: (Boolean) -> Unit,
        onBytes: (Long) -> Unit,
    ) {
        var position = from
        var failures = 0
        var refusals = 0
        var lastBump = 0L
        positions.set(index, position)

        while (position <= to) {
            waitForNetwork(isOnline, onWaiting)
            gate.acquire()
            val before = position
            try {
                val request = Request.Builder()
                    .url(url)
                    .headers(headers)
                    .header("Accept-Encoding", "identity")
                    .header("Range", "bytes=$position-$to")
                    .build()

                downloadClient.newCall(request).execute().use { response ->
                    throwIfExpired(response.code)
                    throwIfBusy(response.code, response.header("Retry-After"))
                    if (response.code == 200) throw RangeNotSupportedException()
                    if (response.code != 206) throw IOException("HTTP ${response.code}")

                    val contentRange = response.header("Content-Range")
                    val start = contentRange
                        ?.substringAfter('=', "")
                        ?.substringBefore('-')
                        ?.trim()
                        ?.toLongOrNull()
                    val size = contentRange?.substringAfterLast('/')?.trim()?.toLongOrNull()
                    if (start != null && start != position) {
                        throw IOException("The server sent the wrong range: $contentRange")
                    }
                    if (size != null && totalSize > 0 && size != totalSize) {
                        throw IOException("The file changed size during the download")
                    }

                    RandomAccessFile(target, "rw").use { file ->
                        file.seek(position)
                        response.body.byteStream().use { input ->
                            val buffer = ByteArray(BUFFER_SIZE)
                            while (position <= to) {
                                coroutineContext.ensureActive()
                                val count = input.read(buffer)
                                if (count == -1) break
                                val writable = minOf(count.toLong(), to - position + 1).toInt()
                                file.write(buffer, 0, writable)
                                position += writable
                                positions.set(index, position)
                                onBytes(writable.toLong())
                                // A connection that keeps delivering lets the gate ask for one
                                // more connection every few seconds, up to the setting.
                                if (System.currentTimeMillis() - lastBump >= GATE_BUMP_MS) {
                                    lastBump = System.currentTimeMillis()
                                    gate.accepted()
                                }
                            }
                        }
                    }
                    // A 206 whose body ends before a single byte is not progress: without this the
                    // outer loop asked again from the same position with no failure counted and no
                    // delay, so a proxy answering empty ranges became a tight request loop.
                    if (position == before) throw IOException("The connection sent no bytes")
                }
            } catch (e: LinkExpiredException) {
                throw e
            } catch (e: RangeNotSupportedException) {
                throw e
            } catch (e: BackPressureException) {
                // Not a failure: the server wants fewer requests, and this range comes back later.
                gate.rejected()
                refusals = if (position > before) 0 else refusals + 1
                if (refusals > MAX_REFUSALS) throw e
                waitForRetry(e.retryAfterMillis ?: backoffMillis(refusals), onWaiting)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // A connection that died halfway still left good bytes behind: only a range that
                // stopped where it started counts against the download.
                failures = if (position > before) 0 else failures + 1
                if (failures > MAX_STALLED_ATTEMPTS) throw e
                waitForRetry(backoffMillis(failures), onWaiting)
            } finally {
                gate.release()
            }
        }
    }

    /**
     * Whether the file has anything after [position], for a server that never declared its length.
     *
     * A range that starts at the end of the file is refused with 416, and one that still has bytes
     * answers 206. A server that ignores the range answers 200 with the whole file: there is no way
     * to check the end of it without reading it all again, so it is taken as finished - the same as
     * before - rather than failing a download that may be whole.
     */
    private fun hasBytesAfter(url: String, headers: Headers, position: Long): Boolean {
        val request = Request.Builder()
            .url(url)
            .headers(headers)
            .header("Accept-Encoding", "identity")
            .header("Range", "bytes=$position-")
            .build()
        downloadClient.newCall(request).execute().use { response ->
            throwIfExpired(response.code)
            throwIfBusy(response.code, response.header("Retry-After"))
            return when (response.code) {
                416 -> false
                206 -> true
                // A 200 is the server ignoring the range: the end of the file cannot be checked
                // without reading all of it again, so it stands as finished, as it did before.
                200 -> false
                // Anything else is the server failing to answer the question rather than an answer.
                // A 500 here used to read as «the file is whole» and kept a cut file.
                else -> throw IOException("HTTP ${response.code}")
            }
        }
    }

    private fun throwIfExpired(code: Int) {
        if (code == 401 || code == 403 || code == 410) throw LinkExpiredException(code)
    }

    /**
     * 503 and 429 mean «not now», not «never»: the server is refusing the requests it is being
     * sent, so the download slows down and comes back instead of ending the episode.
     */
    private fun throwIfBusy(code: Int, retryAfter: String?) {
        if (code == 429 || code == 502 || code == 503 || code == 504) {
            throw BackPressureException(code, retryAfterMillis(retryAfter))
        }
    }

    /** The server's own «come back in n seconds», kept within reason. */
    private fun retryAfterMillis(value: String?): Long? {
        val seconds = value?.trim()?.toLongOrNull() ?: return null
        return (seconds * 1000L).coerceIn(0L, MAX_RETRY_AFTER_MS)
    }

    /** Marks the download as waiting instead of failed while it sits out a delay. */
    private suspend fun waitForRetry(millis: Long, onWaiting: (Boolean) -> Unit) {
        onWaiting(true)
        try {
            delay(millis)
        } finally {
            onWaiting(false)
        }
    }

    /** A transfer waits for the connection to come back instead of ending the episode. */
    private suspend fun waitForNetwork(isOnline: () -> Boolean, onWaiting: (Boolean) -> Unit) {
        if (isOnline()) return
        onWaiting(true)
        try {
            while (!isOnline()) {
                coroutineContext.ensureActive()
                delay(NETWORK_POLL_MS)
            }
        } finally {
            onWaiting(false)
        }
    }

    /**
     * Asks the server for the file size, and keeps asking while it is busy or the phone is offline.
     * Only a link that expired ends it: that is the caller's cue to get a fresh one.
     */
    private suspend fun probeWithRetry(
        url: String,
        headers: Headers,
        isOnline: () -> Boolean,
        onWaiting: (Boolean) -> Unit,
    ): DownloadProbe {
        var failures = 0
        while (true) {
            waitForNetwork(isOnline, onWaiting)
            try {
                return probe(url, headers)
            } catch (e: LinkExpiredException) {
                throw e
            } catch (e: BackPressureException) {
                failures++
                if (failures > MAX_REFUSALS) throw e
                waitForRetry(e.retryAfterMillis ?: backoffMillis(failures), onWaiting)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                failures++
                if (failures > MAX_STALLED_ATTEMPTS) throw e
                waitForRetry(backoffMillis(failures), onWaiting)
            }
        }
    }

    /** Splits the file into ranges, keeping each one large enough to be worth a connection. */
    private fun chunkRanges(size: Long, connections: Int): List<LongRange> {
        if (size <= 0L) return emptyList()
        val usable = minOf(connections, (size / MIN_CHUNK_BYTES).toInt()).coerceAtLeast(1)
        if (usable <= 1) return emptyList()
        val perChunk = size / usable
        return (0 until usable).map { index ->
            val start = index * perChunk
            val end = if (index == usable - 1) size - 1 else start + perChunk - 1
            start..end
        }
    }

    private fun backoffMillis(attempt: Int): Long = (1L shl (attempt - 1).coerceAtMost(5)) * 1000L

    private companion object {
        /** How many attempts in a row may make no progress at all before the episode gives up. */
        const val MAX_STALLED_ATTEMPTS = 8

        /** How often the phone's connection is checked while a transfer waits for it. */
        const val NETWORK_POLL_MS = 5_000L

        /** The longest wait a server may ask for with «Retry-After». */
        const val MAX_RETRY_AFTER_MS = 60_000L

        /** How often a connection that keeps delivering gives the gate a slot back. */
        const val GATE_BUMP_MS = 5_000L

        /** How many refusals in a row are sat out before the episode is called failed. */
        const val MAX_REFUSALS = 60

        const val MIN_CHUNK_BYTES = 256 * 1024L
        const val BUFFER_SIZE = 64 * 1024
        const val READ_TIMEOUT_SECONDS = 60L
        const val PROGRESS_INTERVAL_MS = 250L

        /** How often what is on disk is written down while a transfer is running. */
        const val PERSIST_INTERVAL_MS = 2_000L

        /** How much a single connection may write before its position is written down. */
        const val SAVE_INTERVAL_BYTES = 2L * 1024 * 1024

        /**
         * OkHttp allows five requests per host by default, which would leave most of the
         * connections setting unused. One dispatcher is shared by every download so no threads are
         * left behind per download.
         */
        val sharedDispatcher = Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 32
        }
    }
}
