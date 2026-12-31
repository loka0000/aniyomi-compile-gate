package eu.kanade.tachiyomi.ui.player.cast.dlna

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import okhttp3.Response as OkResponse

/**
 * Serves one stream to the TV from the phone.
 *
 * A TV fetches a link itself, so it can only play what the link gives anyone who asks. The servers
 * that refuse a request without their own referer or cookie would answer the TV with an error, and
 * the set would sit on a black screen. This relay asks for the stream the way the player does, with
 * those headers, and hands the bytes to the TV from the phone's own address on the network.
 *
 * It also rewrites a playlist's own links, so a stream split into segments keeps going through the
 * phone instead of sending the TV back to the server for each piece.
 *
 * It answers on every address this phone has and serves only what this cast published under a random
 * token, so the set finds it whichever network the phone is on, and no other path here reaches the
 * phone. A published link is fetched from the internet with the app's own headers; a published FILE
 * is a download on this phone, served so the TV plays the download instead of asking the source for
 * the episode again.
 */
class DlnaRelay(
    private val context: Context,
    private val client: OkHttpClient,
) : NanoHTTPD(0) {

    private data class Target(
        val url: String,
        val headers: Headers?,
        val mimeType: String? = null,
        /** The player wrote this playlist itself, so its own loopback links are ours to publish. */
        val own: Boolean = false,
    )

    init {
    }

    private val targets = ConcurrentHashMap<String, Target>()

    /** The tokens in the order they were published, so the oldest can be dropped first. */
    private val order = java.util.concurrent.ConcurrentLinkedQueue<String>()

    /** Guards [order], [inOrder] and the eviction: NanoHTTPD serves on several threads at once. */
    private val orderLock = Any()

    /**
     * The same tokens as [order], for an O(1) "is this already published".
     *
     * Asking the queue itself is a linear scan, and a playlist rewrite asks once per segment: a
     * three-thousand-segment playlist cost millions of string comparisons on the HTTP thread while
     * the set waited for its playlist.
     */
    private val inOrder = HashSet<String>()

    /**
     * What the source itself said each published link is, by token.
     *
     * An address cannot say: a link with no extension - a stream behind .../master, or a query - is
     * announced as video/mp4 by the address alone, and the answer said something else.
     */
    private val types = ConcurrentHashMap<String, String>()

    /**
     * How many links are kept: the cap, raised to fit the largest playlist served.
     *
     * A playlist longer than the cap publishes more links than the cap holds, and those are exactly
     * the ones the set asks for next. The pin only covers the response being built, so the publish
     * after it trimmed back to 512 and dropped the first segments of a playlist that was still being
     * played. The cap grows with the largest playlist the relay has served and never shrinks.
     */
    @Volatile
    private var cap = KEEP_TARGETS

    /** Streams this phone is still making: the file grows while the set reads it. */
    private val lives = ConcurrentHashMap<String, LiveCastGain.Live>()

    /** What a set is told a playlist is: the type Apple named, which is what players ask for. */
    private val hlsMime = "application/vnd.apple.mpegurl"

    /** One path per link, so a playlist that repeats its own segments does not grow the map. */
    private val tokens = ConcurrentHashMap<String, String>()

    /** The address the TV can reach this phone on, or null when the phone is not on a network. */
    fun lanAddress(): String? = lanAddressOf(context)

    fun ensureStarted(): Boolean {
        if (isAlive) return true
        return runCatching { start(SOCKET_READ_TIMEOUT, false) }.isSuccess
    }

    /** How far the sound is taken down on its way to the set; 100 leaves the stream untouched. */
    fun setGain(percent: Int) = DlnaAudioGain.setPercent(percent)

    /** Tells the gain stage what kind of stream it is about to serve. */
    fun noteStream(isSegmented: Boolean?) = DlnaAudioGain.noteStream(isSegmented)

    /** Records the type the source answered with for [url], when it said one. */
    fun noteType(url: String, type: String?) {
        val clean = type?.substringBefore(';')?.trim()?.lowercase()
        if (clean.isNullOrEmpty()) return
        val token = tokens[url] ?: return
        types[token] = clean
    }

    fun gainMode(): DlnaAudioGain.Mode = DlnaAudioGain.mode

    /** A path the TV can open for [url], fetched with [headers]. Null when the relay cannot serve it. */
    fun publish(url: String, headers: Headers?, declaredType: String? = null): String? =
        publish(url, headers, own = false, declaredType = declaredType)

    /**
     * The same for a link this phone serves to itself - the download being watched as it grows, and
     * the playlist made for an HLS download.
     *
     * [publish] refuses every loopback address on purpose, so a playlist from a hostile source
     * cannot use the relay to read this phone's own services. That refusal also caught the player's
     * own links, and the receiver was handed 127.0.0.1 and played nothing. This one is called only
     * with an address the player itself produced, and it is still this relay that fetches it.
     */
    fun publishOwn(url: String, headers: Headers?, declaredType: String? = null): String? =
        publish(url, headers, own = true, declaredType = declaredType)

    private fun publish(
        url: String,
        headers: Headers?,
        own: Boolean = false,
        pinned: MutableSet<String>? = null,
        // What the source said the link is, when it said. The address is not evidence: an
        // extension-less HLS link was published as .../s/<token>.mp4 and a set that picks its
        // pipeline from the extension was told to read a manifest as a file.
        declaredType: String? = null,
    ): String? {
        if (!own && !isRelayable(url)) return null
        val host = lanAddress() ?: return null
        if (!ensureStarted()) return null
        val token = tokens[url] ?: UUID.randomUUID().toString().replace("-", "").also { tokens[url] = it }
        // A link the player published stays the player's own, whichever way it is published again:
        // the fact travels with the link so the playlist's rewrite knows its 127.0.0.1 lines are ours.
        val wasOwn = targets[token]?.own == true
        targets[token] = Target(url, headers, own = own || wasOwn)
        val declared = declaredType?.substringBefore(';')?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        // Kept in step with the link, not only added to: a token published again with no declared
        // type used to be served with the type, the Content-Type and the playlist decision of the
        // link that held it before.
        if (declared != null) types[token] = declared else types.remove(token)
        pinned?.add(token)
        trimPublished(token, pinned ?: emptySet())
        return "http://$host:$listeningPort/s/$token.${CastStreams.extensionOf(declared ?: CastStreams.mimeOf(url))}"
    }

    /**
     * Keeps the published links bounded, oldest first, and never one a response still needs.
     *
     * A long live cast publishes a segment per refresh and nothing removed them, so both maps grew
     * for the whole cast. Emptying them when they got big was worse: it dropped the links the set
     * was playing from, and the copy a level had just published. The oldest go, the newest stay.
     *
     * [pinned] is every token the playlist being built right now names. A playlist longer than the
     * cap publishes more links than the cap holds, and those are exactly the ones the set asks for
     * next: trimming them evicted the response's own first segments, and the set 404'd a few
     * seconds into the episode. While a response is being built the cap gives way; the next publish
     * that is not part of it trims back.
     */
    private fun trimPublished(keep: String, pinned: Set<String>) {
        synchronized(orderLock) {
            // A playlist fetched a second time publishes the same links again: without this the
            // order grew a second copy of every line and the cap evicted the ones the first fetch
            // handed out.
            if (inOrder.add(keep)) order.add(keep)
            var excess = order.size - cap
            if (excess <= 0) return
            val stillNeeded = ArrayList<String>()
            while (excess > 0) {
                val oldest = order.poll() ?: break
                inOrder.remove(oldest)
                if (oldest == keep || oldest in pinned) {
                    stillNeeded.add(oldest)
                    continue
                }
                drop(oldest)
                excess -= 1
            }
            for (token in stillNeeded) {
                order.add(token)
                inOrder.add(token)
            }
        }
    }

    /** Forgets a published link: the set that asks for it now gets a 404. */
    private fun drop(token: String) {
        targets.remove(token)
        types.remove(token)
        for (url in tokens.keys.toList()) {
            if (tokens[url] == token) tokens.remove(url)
        }
    }

    /**
     * Serves a file that is already on this phone. A downloaded episode is played from the download
     * on the TV too, so the source is never asked for it a second time.
     */
    fun publishFile(uri: Uri, mimeType: String): String? {
        val host = lanAddress() ?: return null
        if (!ensureStarted()) return null
        val key = uri.toString()
        val token = tokens[key] ?: UUID.randomUUID().toString().replace("-", "").also { tokens[key] = it }
        targets[token] = Target(key, null, mimeType)
        trimPublished(token, emptySet())
        // The path ends in the file's own extension: a set picks its decoder from the link it is
        // given, and a link with no extension is one many sets will not take at all.
        return "http://$host:$listeningPort/s/$token.${CastStreams.extensionOf(mimeType)}"
    }

    /**
     * Publishes a stream that is being made as it is played. The set is given a playlist: each
     * segment it names is a closed MP4 with an index of its own, so the set plays what exists while
     * the rest is still being made.
     */
    fun publishLive(live: LiveCastGain.Live): String? {
        val host = lanAddress() ?: return null
        if (!ensureStarted()) return null
        val token = UUID.randomUUID().toString().replace("-", "")
        lives[token] = live
        return "http://$host:$listeningPort/l/$token/${live.playlist.name}"
    }

    /** Forgets one stream this relay published, so a set that asks for it now gets a 404. */
    fun forgetLive(url: String) {
        lives.remove(url.substringAfter("/l/", "").substringBefore('/'))
    }

    /** Stops every stream this relay was serving, so none of them keeps encoding in the background. */
    fun stopLive() {
        lives.values.forEach { it.stop(deleteFiles = true) }
        lives.clear()
    }

    /**
     * Asks this phone for the first byte of a link it published, so a file that cannot be served is
     * found here instead of reaching the screen as a TV that refused the stream.
     */
    suspend fun probe(url: String): Boolean = withContext(Dispatchers.IO) {
        val host = lanAddress()
        val local = if (host == null) url else url.replaceFirst("//$host", "//127.0.0.1")
        val request = Request.Builder().url(local).header("Range", "bytes=0-0").build()
        runCatching {
            client.newCall(request).execute().use { it.code == 200 || it.code == 206 }
        }.getOrDefault(false)
    }

    /**
     * The content type [url] answers with, or null when it cannot be read.
     *
     * An address cannot say what a stream is - a playlist served from …/master or behind a query has
     * no .m3u8 on it - so the answer is asked once, before the set is given the link and before the
     * level is offered. A range of two bytes keeps a video from being pulled down for the question.
     */
    suspend fun probeType(url: String): String? = withContext(Dispatchers.IO) {
        val host = lanAddress()
        val local = if (host == null) url else url.replaceFirst("//$host", "//127.0.0.1")
        val request = Request.Builder()
            .url(local)
            .header("Range", "bytes=0-1")
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
            }
        }.getOrNull()
    }

    /**
     * True while this relay has something to hand out: a file, a link, or a stream it is making.
     *
     * A cast that goes out over Google Cast can still be served by this phone - a downloaded
     * episode, a header-only link, an episode being watched as it downloads - and the phone has to
     * stay awake for that exactly as it does for a DLNA set.
     */
    val isServing: Boolean
        get() = targets.isNotEmpty() || lives.isNotEmpty()

    fun clear() {
        synchronized(orderLock) {
            targets.clear()
            tokens.clear()
            types.clear()
            order.clear()
            inOrder.clear()
        }
    }

    private fun serveLive(session: IHTTPSession): Response {
        val rest = session.uri.substringBefore('?').removePrefix("/l/")
        val token = rest.substringBefore('/')
        val name = rest.substringAfter('/', "")
        val live = lives[token]
            ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "not found")
        if (name.isEmpty() || name == live.playlist.name) {
            val playlist = live.playlist
            if (!playlist.exists()) {
                return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "not ready")
            }
            val text = runCatching { playlist.readText() }.getOrDefault("")
            // The set has just re-read the list, so whatever it asked for that was not there is
            // behind it: the counter only ever means "asks since the set last read the playlist".
            live.missed = 0
            return newFixedLengthResponse(Response.Status.OK, hlsMime, text)
        }
        // The name is the whole of what a set may ask for, and it is only ever a segment file this
        // phone wrote: one plain name, no directory part, no "..", and it has to resolve inside the
        // stream's own folder. A name was taken straight from the request URI - percent-decoded by
        // the server - so "seg../../../../sdcard/Download/other.ts" started with seg, ended with
        // .ts, and was served: any file the app could read went out over the LAN, and this relay
        // answers on every interface over plain HTTP.
        val plain = name.isNotEmpty() &&
            !name.contains('/') &&
            !name.contains('\\') &&
            !name.contains("..")
        val segment = if (plain) File(live.dir, name) else null
        val inside = segment != null &&
            runCatching {
                segment.canonicalPath.startsWith(live.dir.canonicalPath + File.separator)
            }.getOrDefault(false)
        // A segment is only named in the playlist once it is closed, so a file that exists is whole.
        if (segment == null || !inside || !name.startsWith("seg") || !name.endsWith(".ts") || !segment.exists()) {
            // A name this stream once had and no longer does is the one way a trim can be seen from
            // the set's side: it is asking for a segment the window has moved past. Counted here,
            // because nothing in the producer can see it.
            if (segment != null && inside && !segment.exists()) live.missed += 1
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "not found")
        }
        return newFixedLengthResponse(
            Response.Status.OK,
            "video/mp2t",
            FileInputStream(segment),
            segment.length(),
        )
    }

    override fun serve(session: IHTTPSession): Response {
        if (session.method == Method.OPTIONS) {
            // A preflight from a Cast receiver: the answer is the headers below and no body.
            return withCastCors(
                newFixedLengthResponse(Response.Status.OK, "text/plain", ByteArrayInputStream(ByteArray(0)), 0L),
            )
        }
        return withCastCors(answer(session))
    }

    /**
     * Adds the headers a Cast receiver needs to every answer this relay gives.
     *
     * Google Cast fetches media through CORS: an adaptive stream, a media item that carries tracks
     * and a subtitle file are all refused unless the answer names the origin, the methods and the
     * headers. The track is attached to the load itself, so a subtitle the receiver will not read is
     * a cast with no subtitles. A DLNA set ignores these headers and is served exactly as before.
     */
    private fun withCastCors(response: Response): Response {
        response.addHeader("Access-Control-Allow-Origin", "*")
        response.addHeader("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS")
        response.addHeader(
            "Access-Control-Allow-Headers",
            "Range, Content-Type, Accept, Origin, If-Modified-Since, If-None-Match",
        )
        response.addHeader(
            "Access-Control-Expose-Headers",
            "Content-Length, Content-Range, Accept-Ranges, Content-Type",
        )
        return response
    }

    private fun answer(session: IHTTPSession): Response {
        if (session.uri.substringBefore('?').startsWith("/l/")) {
            return serveLive(session)
        }
        // The path is /s/<token>.<extension>; the token is what names the stream.
        val token = session.uri.substringAfterLast('/').substringBefore('.')
        val target = targets[token]
            ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "not found")
        if (CastStreams.isLocal(target.url)) {
            return serveFile(session, target)
        }

        val request = Request.Builder()
            .url(target.url)
            .header("Accept-Encoding", "identity")
            .apply {
                target.headers?.let { headers(it) }
                session.headers["range"]?.let { header("Range", it) }
            }
            .apply { if (session.method == Method.HEAD) head() else get() }
            .build()

        val response = try {
            client.newCall(request).execute()
        } catch (e: Exception) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "upstream failed")
        }

        val upstreamType = response.header("Content-Type") ?: "video/mp4"
        // What the set is told the bytes are. A source that labels its fragments
        // application/octet-stream would hand that label on, and the link the relay published ends in
        // the fragment's own extension - the two have to agree, so a missing or generic type is read
        // off the address instead.
        val contentType = types[token]
            ?: if (upstreamType.isGenericType()) CastStreams.mimeOf(target.url) else upstreamType
        val status = when (response.code) {
            206 -> Response.Status.PARTIAL_CONTENT
            200 -> Response.Status.OK
            else -> {
                response.close()
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "upstream ${response.code}")
            }
        }

        if (isPlaylist(target.url, contentType)) {
            val text = runCatching { response.peekBody(PLAYLIST_BYTES).string() }.getOrNull()
            response.close()
            if (text.isNullOrEmpty()) {
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "playlist failed")
            }
            val rewritten = rewrite(text, target.url, target.headers, own = target.own)
            if (session.method == Method.HEAD) {
                // A playlist asked for with HEAD is a length and a type, not a body, exactly like a
                // file asked for with HEAD.
                return newFixedLengthResponse(
                    status,
                    "application/vnd.apple.mpegurl",
                    ByteArrayInputStream(ByteArray(0)),
                    rewritten.toByteArray().size.toLong(),
                )
            }
            return newFixedLengthResponse(status, "application/vnd.apple.mpegurl", rewritten)
        }

        // A set that is still too loud at its own lowest step is turned down here instead: the
        // segment's audio is re-encoded quieter before it is handed over, and the video, the PIDs
        // and the timeline stay the source's own. Only whole segments are touched - a Range request
        // is a seek and goes through as it is - and a segment that cannot be rebuilt is served
        // exactly as it arrived.
        // «bytes=0-» is the whole file, not a seek: a set that sends it on every GET was treated as
        // seeking on every segment, so nothing was ever rebuilt, the mode stayed READY, the bar sat
        // on PREPARING for the whole episode and the television played at full volume.
        val rangeHeader = session.headers["range"]
        val wholeFile = rangeHeader == null || rangeHeader.trim().equals("bytes=0-", ignoreCase = true)
        val segment = session.method == Method.GET &&
            wholeFile &&
            (
                session.uri.substringBefore('?').endsWith(".ts", ignoreCase = true) ||
                    target.url.substringBefore('?').endsWith(".ts", ignoreCase = true)
                )
        if (segment && DlnaAudioGain.active()) {
            val original = runCatching { response.body?.bytes() }.getOrNull()
            response.close()
            if (original != null && original.isNotEmpty()) {
                val rebuilt = DlnaAudioGain.rebuild(original)
                val body = rebuilt ?: original
                return newFixedLengthResponse(
                    Response.Status.OK,
                    if (rebuilt != null) "video/mp2t" else contentType,
                    ByteArrayInputStream(body),
                    body.size.toLong(),
                )
            }
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "empty")
        }
        if (DlnaAudioGain.active() && rangeHeader != null && !wholeFile) {
            // A seek: this segment is handed over as it came, and the bar says so instead of claiming
            // the level is in the sound it is hearing.
            DlnaAudioGain.noteServedUntouched()
        }

        val length = response.header("Content-Length")?.toLongOrNull() ?: -1L
        if (session.method == Method.HEAD) {
            // A HEAD is answered from the headers alone: the length the source gave, and no stream
            // kept open behind it. Handing the server the upstream's empty body with that length on
            // it left the set waiting for bytes that were never coming.
            val contentRange = response.header("Content-Range")
            response.close()
            val head = if (length >= 0L) {
                newFixedLengthResponse(status, contentType, ByteArrayInputStream(ByteArray(0)), length)
            } else {
                newChunkedResponse(status, contentType, ByteArrayInputStream(ByteArray(0)))
            }
            contentRange?.let { head.addHeader("Content-Range", it) }
            head.addHeader("Accept-Ranges", "bytes")
            return head
        }
        val stream = response.body?.byteStream()
            ?: run {
                response.close()
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "empty")
            }
        val body = ClosingStream(response, stream)
        val answer = if (length >= 0L) {
            newFixedLengthResponse(status, contentType, body, length)
        } else {
            newChunkedResponse(status, contentType, body)
        }
        response.header("Content-Range")?.let { answer.addHeader("Content-Range", it) }
        answer.addHeader("Accept-Ranges", "bytes")
        return answer
    }

    /** Serves a file from the phone, honouring the byte ranges a player asks for when it seeks. */
    private fun serveFile(session: IHTTPSession, target: Target): Response {
        val uri = Uri.parse(target.url)
        val mimeType = target.mimeType ?: "video/mp4"
        val size = runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }?.takeIf { it > 0L }
                ?: context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }?.takeIf { it > 0L }
        }.getOrNull() ?: -1L

        var start = 0L
        var end = if (size > 0L) size - 1L else -1L
        val range = session.headers["range"]
        if (range != null && size > 0L) {
            val spec = range.substringAfter("bytes=", "").substringBefore(',')
            val first = spec.substringBefore('-').trim()
            val last = spec.substringAfter('-', "").trim()
            if (first.isEmpty() && last.isNotEmpty()) {
                // "bytes=-500" asks for the last 500 bytes, not for the first 500: it used to be read
                // as a range from zero, so a set asking for the tail was handed the head of the file.
                val tail = last.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                if (tail > 0L) {
                    start = (size - tail).coerceAtLeast(0L)
                    end = size - 1L
                }
            } else {
                start = first.toLongOrNull() ?: 0L
                last.toLongOrNull()?.let { end = it.coerceAtMost(size - 1L) }
            }
            // A range that cannot be met is answered as such. Handing over the whole file instead
            // told the set it had been given the bytes it asked for, and it played from the wrong
            // place or gave up without a reason.
            if (start > end || start >= size) {
                val refused = newFixedLengthResponse(
                    Response.Status.RANGE_NOT_SATISFIABLE,
                    mimeType,
                    ByteArrayInputStream(ByteArray(0)),
                    0L,
                )
                refused.addHeader("Content-Range", "bytes */$size")
                refused.addHeader("Accept-Ranges", "bytes")
                return refused
            }
        }
        // A range that cannot be mapped because the size could not be read is answered as a refusal,
        // not by starting from the beginning: the set believed it had the bytes it asked for and
        // played from the wrong place. «bytes=0-» needs no size, and is served whole.
        if (range != null && size <= 0L && !range.trim().equals("bytes=0-", ignoreCase = true)) {
            val refused = newFixedLengthResponse(
                Response.Status.RANGE_NOT_SATISFIABLE,
                mimeType,
                ByteArrayInputStream(ByteArray(0)),
                0L,
            )
            refused.addHeader("Content-Range", "bytes */*")
            refused.addHeader("Accept-Ranges", "bytes")
            return refused
        }
        val partial = range != null && size > 0L
        val status = if (partial) Response.Status.PARTIAL_CONTENT else Response.Status.OK
        val length = if (size > 0L) end - start + 1L else -1L

        if (session.method == Method.HEAD) {
            // A set asks how big the stream is before it takes it. Answering zero for a file whose
            // size could not be read says the file is empty, which is a refusal in itself; with no
            // size to give, the answer says nothing about the length instead of something untrue.
            val answer = if (length >= 0L) {
                newFixedLengthResponse(status, mimeType, ByteArrayInputStream(ByteArray(0)), length)
            } else {
                newChunkedResponse(status, mimeType, ByteArrayInputStream(ByteArray(0)))
            }
            if (partial) answer.addHeader("Content-Range", "bytes $start-$end/$size")
            answer.addHeader("Accept-Ranges", "bytes")
            return answer
        }

        val stream = runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()
            ?: return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "missing file")
        var skipped = 0L
        while (skipped < start) {
            val step = runCatching { stream.skip(start - skipped) }.getOrDefault(0L)
            if (step <= 0L) break
            skipped += step
        }
        // The range actually served, not the one asked for. skip() is allowed to stop early, and the
        // header used to claim the requested range anyway, so the set was told it had received bytes
        // that this stream does not start at, and played from the wrong place.
        val servedStart = if (skipped < start) skipped else start
        val servedLength = if (size > 0L) (end - servedStart + 1L).coerceAtLeast(0L) else -1L
        val answer = if (servedLength >= 0L) {
            newFixedLengthResponse(status, mimeType, stream, servedLength)
        } else {
            newChunkedResponse(status, mimeType, stream)
        }
        if (partial) answer.addHeader("Content-Range", "bytes $servedStart-$end/$size")
        answer.addHeader("Accept-Ranges", "bytes")
        return answer
    }

    /** True for a type that says nothing about the container: anything could be behind it. */
    private fun String.isGenericType(): Boolean {
        val base = substringBefore(';').trim().lowercase()
        return base.isEmpty() ||
            base == "application/octet-stream" ||
            base == "binary/octet-stream" ||
            base == "application/binary" ||
            base == "application/x-binary"
    }

    private fun isPlaylist(url: String, contentType: String): Boolean =
        contentType.contains("mpegurl", ignoreCase = true) ||
            url.substringBefore('?').lowercase().endsWith(".m3u8")

    /** Points every link inside a playlist back at the relay, so segments keep the same headers. */
    private fun rewrite(text: String, baseUrl: String, headers: Headers?, own: Boolean = false): String {
        var segments = 0
        var allTransportStream = true
        // Every link this response names, so the cap cannot evict one of them while it is built.
        val pinned = HashSet<String>()
        val rewritten = text
            .lineSequence()
            .joinToString("\n") { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty()) {
                    line
                } else if (trimmed.startsWith("#")) {
                    // A tag can carry a link of its own: EXT-X-MAP names the init segment of an fMP4
                    // playlist and EXT-X-KEY names its key. Those were passed through untouched, so
                    // they resolved against this relay and answered 404 - an fMP4 playlist played
                    // nothing at all, and the television sat on a black screen. They are published
                    // and pointed back here, the same way the segments are.
                    rewriteTag(trimmed, baseUrl, headers, pinned, own)
                } else {
                    val absolute = runCatching { URL(URL(baseUrl), trimmed).toString() }.getOrNull()
                    if (absolute != null) {
                        // What the playlist names is what the gain stage will be asked to rebuild,
                        // and only MPEG-TS can be. An fMP4 fragment is a different container, so the
                        // playlist is read here, where its segments are visible, and the stage is
                        // told: without this it kept saying it could, and the level was reported as
                        // applied while every byte went through untouched.
                        segments += 1
                        if (!absolute.substringBefore('?').endsWith(".ts", ignoreCase = true)) {
                            allTransportStream = false
                        }
                        // publish answers with the link the set can fetch, or with nothing when the
                        // segment cannot be served: the line itself is kept then, instead of the
                        // word "null" being written into the playlist where a link should be.
                        // The refusal of loopback and private addresses is right for a playlist a
                        // source wrote; it is wrong for one this app wrote. A downloading HLS episode
                        // is served from a playlist whose segment lines are the phone's own
                        // 127.0.0.1, and those were refused and written back unchanged, so the set
                        // was handed this phone's loopback and showed nothing while the phone played
                        // fine.
                        publish(absolute, headers, own = own, pinned = pinned) ?: line
                    } else {
                        line
                    }
                }
            }
        if (segments > 0) DlnaAudioGain.noteSegments(allTransportStream)
        // The whole response's links are kept until they are replaced by newer ones: a playlist is
        // fetched again and again while it plays, and it must not lose its own first segments to the
        // cap in between.
        if (pinned.size + KEEP_TARGETS > cap) cap = pinned.size + KEEP_TARGETS
        return rewritten
    }

    /**
     * Points the URI= attribute of a playlist tag back at this relay, when it carries one.
     *
     * A tag with no URI is returned as it came; so is one whose link cannot be published, so the
     * playlist keeps a line rather than gaining the word "null".
     */
    private fun rewriteTag(
        line: String,
        baseUrl: String,
        headers: Headers?,
        pinned: MutableSet<String>,
        own: Boolean,
    ): String {
        val key = "URI=\""
        val start = line.indexOf(key)
        if (start < 0) return line
        val end = line.indexOf('"', start + key.length)
        if (end < 0) return line
        val uri = line.substring(start + key.length, end)
        val absolute = runCatching { URL(URL(baseUrl), uri).toString() }.getOrNull() ?: return line
        val published = publish(absolute, headers, own = own, pinned = pinned) ?: return line
        return line.substring(0, start + key.length) + published + line.substring(end)
    }

    /** Closes the upstream answer when the TV is done with the stream. */
    private class ClosingStream(private val response: OkResponse, stream: InputStream) : FilterInputStream(stream) {
        override fun close() {
            runCatching { super.close() }
            runCatching { response.close() }
        }
    }

    private companion object {
        /** How many published links are kept before the maps are emptied. */
        const val KEEP_TARGETS = 512

        const val PLAYLIST_BYTES = 2L * 1024L * 1024L
    }
}

/**
 * The phone's own address on the local network, or null when it is not on one.
 *
 * Shared with the cast screens, so a phone with no address is said before a TV is picked rather
 * than after the TV was chosen and nothing arrived on it.
 */
internal fun lanAddressOf(context: Context): String? {
    val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
    // The TV is on the Wi-Fi network, so the Wi-Fi address is the one to publish. The phone's
    // default network is not always that one: with mobile data preferred, or a VPN up, the address
    // published on it is an address the set can never fetch from.
    val wifi = manager.allNetworks.firstOrNull { network ->
        val capabilities = manager.getNetworkCapabilities(network) ?: return@firstOrNull false
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }
    return addressOf(manager, wifi)
        ?: manager.allNetworks
            .filterNot { network ->
                manager.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
            }
            .firstNotNullOfOrNull { addressOf(manager, it) }
}

private fun addressOf(manager: ConnectivityManager, network: Network?): String? {
    val properties = network?.let { manager.getLinkProperties(it) } ?: return null
    return properties.linkAddresses
        .map { it.address }
        .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
        ?.hostAddress
}

/**
 * True for a link a TV could fetch from the internet, false for this phone's own addresses and for
 * the network it sits on.
 *
 * The relay fetches whatever a playlist names and hands it to the set, so a playlist written by
 * someone else could make this phone read his router's page or a file server on the same wifi and
 * put it on the television. Loopback was already refused; the private ranges are refused for the
 * same reason - nothing on this phone's own network is a video the set should be given.
 */
private fun isRelayable(url: String): Boolean = runCatching {
    val parsed = URL(url)
    val scheme = parsed.protocol.lowercase()
    val host = parsed.host.orEmpty().lowercase().trim('[', ']')
    (scheme == "http" || scheme == "https") &&
        host.isNotEmpty() &&
        host != "localhost" &&
        host != "::1" &&
        host != "0.0.0.0" &&
        !isThisNetwork(host)
}.getOrDefault(false)

/** How long a resolved name is trusted before it is asked again: a name can be pointed elsewhere. */
private const val RESOLVED_TTL_MS = 10L * 60 * 1000

/** Resolved names, so a playlist that names the same host on every line costs one lookup. */
private val resolvedHosts =
    java.util.concurrent.ConcurrentHashMap<String, Pair<Boolean, Long>>()

/**
 * True for a host that is this phone or the network it sits on.
 *
 * Every spelling counts, because a playlist is written by someone else: 127.0.0.1, an IPv4-mapped
 * IPv6 address (::ffff:192.168.1.1), the integer and hex forms of the same address (3232235777,
 * 0xC0A80001), and a plain name that resolves to a private address. The name is resolved once and
 * remembered; a name that cannot be resolved is not refused, because the fetch will fail on its own.
 */
private fun isThisNetwork(host: String): Boolean {
    if (host.isEmpty()) return true
    if (host.startsWith("127.")) return true
    val literal = ipv4Literal(host)
    if (literal != null) return isPrivateAddress(literal)
    if (host.contains(':')) return isPrivateAddress(host)
    // Not an address at all: a name. Anything it resolves to decides, and the answer is kept for a
    // while rather than for the life of the process: a name that points at the internet now and at
    // the router later is the whole point of the check, and a cached answer never asked again.
    val now = System.currentTimeMillis()
    resolvedHosts[host]?.let { (local, at) -> if (now - at < RESOLVED_TTL_MS) return local }
    val local = runCatching {
        java.net.InetAddress.getAllByName(host).any { address ->
            isPrivateAddress(address.hostAddress.orEmpty().trim('[', ']'))
        }
    }.getOrDefault(false)
    resolvedHosts[host] = local to now
    return local
}

/**
 * The IPv4 address carried inside an IPv6 one, as dotted text, or null when there is none.
 *
 * ::ffff:192.168.1.1 is the usual spelling, but the same address is written ::ffff:c0a8:101 and, in
 * full, 0:0:0:0:0:ffff:c0a8:101: the last two groups are the four bytes.
 */
private fun mappedIpv4(host: String): String? {
    val groups = host.split(':')
    if (groups.size < 2) return null
    val head = groups.dropLast(2).filter { it.isNotEmpty() }
    if (head.lastOrNull() != "ffff" || head.dropLast(1).any { it != "0" }) return null
    val high = groups[groups.size - 2].toLongOrNull(16) ?: return null
    val low = groups.last().toLongOrNull(16) ?: return null
    if (high !in 0L..0xFFFFL || low !in 0L..0xFFFFL) return null
    val value = (high shl 16) or low
    return "${(value shr 24) and 0xFF}.${(value shr 16) and 0xFF}.${(value shr 8) and 0xFF}.${value and 0xFF}"
}

/**
 * The dotted form of an address written as an integer or in hex, or null when [host] is neither.
 *
 * A URL may carry http://3232235777/ for 192.168.0.1, and http://0xC0A80001/ for the same thing.
 */
private fun ipv4Literal(host: String): String? {
    val number = when {
        host.startsWith("0x") -> host.substring(2).toLongOrNull(16)
        host.all { it.isDigit() } -> host.toLongOrNull()
        else -> null
    }
    if (number != null) {
        if (number !in 0L..0xFFFFFFFFL) return null
        return "${(number shr 24) and 0xFF}.${(number shr 16) and 0xFF}.${(number shr 8) and 0xFF}.${number and 0xFF}"
    }
    // Four numeric labels are the dotted form. Four labels that are not numbers are a name with four
    // parts - router.home.arpa.lan - and are resolved like any other name rather than read as an
    // address that is not private.
    val parts = host.split('.')
    if (parts.size == 4 && parts.all { part -> part.isNotEmpty() && part.all(Char::isDigit) }) return host
    return null
}

/** True for a private or link-local address: this phone's own network, not the internet. */
private fun isPrivateAddress(host: String): Boolean {
    if (host.contains(':')) {
        val lower = host.lowercase()
        // An IPv4 address carried inside IPv6 is the same address: ::ffff:192.168.1.1.
        val mapped = lower.substringAfterLast(':', "")
        if (mapped.contains('.')) return isPrivateAddress(mapped)
        // The same address written in hex: ::ffff:7f00:1 is ::ffff:127.0.0.1.
        mappedIpv4(lower)?.let { return isPrivateAddress(it) }
        // Link-local, the unique-local range, and the unspecified address.
        return lower.startsWith("fe80:") ||
            lower.startsWith("fc") ||
            lower.startsWith("fd") ||
            lower == "::" ||
            lower == "::1"
    }
    val parts = host.split('.')
    if (parts.size != 4) return false
    val octets = parts.map { it.toIntOrNull() ?: return false }
    if (octets.any { it !in 0..255 }) return false
    val a = octets[0]
    val b = octets[1]
    return when {
        // «This network» and loopback: 0.0.0.0/8 and 127.0.0.0/8 are this phone, whichever way they
        // are written - 0, 0.0.0.1, ::ffff:7f00:1.
        a == 0 || a == 127 -> true
        a == 10 -> true
        a == 172 && b in 16..31 -> true
        a == 192 && b == 168 -> true
        a == 169 && b == 254 -> true
        else -> false
    }
}
