package eu.kanade.tachiyomi.ui.player.cast.dlna

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.PowerManager
import eu.kanade.tachiyomi.data.cloudflare.AutoCloudflareInterceptor
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.ui.player.engine.PlayerBufferCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * The sound of a single file, taken down on this phone.
 *
 * A set that is loud at its own lowest step has nothing finer to give, and a stream that comes as
 * one file cannot be turned down segment by segment the way [DlnaAudioGain] does it for a playlist:
 * the set asks for the file in byte ranges, and a range is served exactly as it arrived. So a copy
 * is made here instead, once, with the sound already lower in it - the video samples are copied
 * byte for byte (nothing is decoded or re-encoded, so the picture is untouched) and only the audio
 * is decoded, multiplied by the gain and encoded back to AAC.
 *
 * The copy is a normal MP4 with a full index, so the set seeks in it exactly as it seeks in the
 * source. It is made the first time a level is chosen for that link, in the background, and the set
 * is moved onto it when it is ready - a level picked before the copy is ready waits for it rather
 * than being dropped. A copy already made for the same link and level is reused instead of being
 * made twice, and a copy for a level he has moved on from is stopped.
 *
 * Nothing is prepared at cast start, and nothing is thrown away when the cast ends: the copies
 * outlive it, because making one is a full read and a full write of the file. The newest few are
 * kept and the rest are pruned by count, age and the room the whole cache takes.
 *
 * Every failure here is silent by design: the original stream keeps being served and the bar says
 * the level cannot be taken off on this phone.
 */

/** How long a codec is given to answer, in microseconds. */
private const val CODEC_TIMEOUT_US = 10_000L

/**
 * The floor under a copy's deadline: a quarter of the file's own length is added to it.
 *
 * Both copy loops in this file end only when the encoder says it is finished, and it can only say
 * that once the decoder's end-of-stream has reached it. A codec that flushes without that flag left
 * them spinning with two codecs open and the wake lock held, the bar stuck on «preparing», and the
 * only way out was to cancel the cast. A quarter of the length plus two minutes is far more than a
 * decode and an encode of the same file take, and it still ends.
 */
private const val COPY_BASE_TIMEOUT_MS = 120_000L

/** When a copy of [durationUs] must be finished by, on the wall clock. */
private fun copyDeadline(durationUs: Long): Long =
    System.currentTimeMillis() + COPY_BASE_TIMEOUT_MS + durationUs / 4_000L

/** How many blocks are pulled before the muxer is started, while the encoder names its format. */
private const val MAX_START_STEPS = 2_000

/**
 * How far ahead of the picture the encoded sound is kept, in samples. A deep queue costs a few
 * hundred kilobytes and saves a round trip with the codecs at every picture sample.
 */
private const val AUDIO_QUEUE_MAX = 256

/** How many blocks of sound are pulled per picture sample, so neither side starves the other. */
private const val AUDIO_PULLS_PER_STEP = 32

/**
 * How many blocks the decoder is given in one go. Waiting for one free input buffer used to cost a
 * full ten milliseconds at every pull, which is a minute of waiting for every few minutes of
 * picture - that wait is what made the copy crawl.
 */
private const val AUDIO_FEED_PER_PULL = 16

/** Multiplies 16 bit PCM in [buffer] by [gain], clipping instead of wrapping. */
private fun applyGainTo(buffer: ByteBuffer, offset: Int, size: Int, gain: Float) {
    if (gain >= 1f || size < 2) return
    // The view is made over a copy put back to the buffer's start: [offset] counts from there, while
    // asShortBuffer() starts at the buffer's own position. A decoder that hands its output back with
    // a non-zero position would otherwise leave the first offset/2 samples at full volume and shift
    // the rest, which is quiet rather than loud and fails nothing. DlnaAudioGain.attenuate does the
    // same for the playlist path.
    val shorts = buffer.duplicate().apply { position(0) }.order(ByteOrder.nativeOrder()).asShortBuffer()
    val start = offset / 2
    val count = size / 2
    for (i in 0 until count) {
        val index = start + i
        if (index >= shorts.limit()) break
        shorts.put(index, (shorts.get(index) * gain).toInt().coerceIn(-32768, 32767).toShort())
    }
}

/**
 * Feeds one decoded block to the encoder, waiting for a slot rather than dropping it.
 *
 * While it waits it asks the encoder for its own output. Without that, an encoder whose output
 * buffers are all full cannot free an input buffer, and the wait becomes a stall: the copy stops
 * moving and nothing in the log says why.
 */

/** How long a feed may wait for an encoder input buffer before it gives up. */
private const val FEED_STALL_MS = 10_000L

/** The decoder's float samples as 16 bit, scaled by [gain], written into [into]. */
private fun floatsToSixteen(
    source: ByteBuffer,
    offset: Int,
    size: Int,
    gain: Float,
    into: ByteBuffer,
): ByteBuffer {
    // Same as [applyGainTo]: [offset] is measured from the start of the buffer, not from its position.
    val floats = source.duplicate().apply { position(0) }.order(ByteOrder.nativeOrder()).asFloatBuffer()
    val start = offset / 4
    val available = (floats.limit() - start).coerceAtLeast(0)
    val count = minOf(size / 4, available, into.capacity() / 2)
    val shorts = into.order(ByteOrder.nativeOrder()).asShortBuffer()
    for (i in 0 until count) {
        shorts.put(i, (floats.get(start + i) * gain * 32767f).toInt().coerceIn(-32768, 32767).toShort())
    }
    into.position(0)
    into.limit(count * 2)
    return into
}

private fun feedEncoderWith(
    encoder: MediaCodec,
    pcm: ByteBuffer,
    presentationTimeUs: Long,
    onIdle: () -> Unit,
    alive: () -> Boolean = { true },
) {
    var offset = 0
    // The read point is where the block starts plus what has already been taken. It used to be the
    // buffer's own position plus the offset again, and put() had already moved that position, so the
    // second chunk of a split block was read from the wrong place and the bytes in between were
    // never fed. Only a small constant kept that from showing: a block is a few kilobytes and an
    // input buffer is far larger, so the split almost never happens.
    val start = pcm.position()
    val size = pcm.limit() - start
    var waitingSince = 0L
    while (offset < size) {
        // A copy that has been superseded, or an encoder that has stopped taking sound, ends this
        // loop instead of holding the codec and a core for the rest of the copy.
        if (!alive()) return
        val index = encoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
        if (index < 0) {
            onIdle()
            val now = System.currentTimeMillis()
            if (waitingSince == 0L) waitingSince = now
            if (now - waitingSince > FEED_STALL_MS) return
            continue
        }
        waitingSince = 0L
        val input = encoder.getInputBuffer(index) ?: return
        input.clear()
        pcm.position(start + offset)
        val take = minOf(size - offset, input.remaining())
        // An input buffer with no room would leave the offset where it is and spin here forever.
        if (take <= 0) return
        input.put(pcm)
        input.flip()
        encoder.queueInputBuffer(index, 0, take, presentationTimeUs, 0)
        offset += take
    }
}

object ProgressiveAudioGain {

    /** What the bar shows while a copy is being made, or null when nothing is being prepared. */
    @Volatile
    var preparingPercent: Int? = null
        private set

    /** The link whose copy is being made, so a bar only reports the stream it is casting. */
    @Volatile
    var preparingUrl: String? = null
        private set

    /** Short technical note about the last failure, for the log - never shown to him. */
    @Volatile
    var detail: String = ""
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, Job>()

    /** The highest point each copy has reached, so its bar only ever moves forward. */
    private val reached = ConcurrentHashMap<String, Int>()

    /**
     * The copy the bar is following. Two copies can be worked on at once - the one started when the
     * cast opened and the one a press asked for - and without this their two counters would take
     * turns on the same line, which is a number that jumps back and forth.
     */
    @Volatile
    private var publishedKey: String? = null

    /** Which road the last copy took, so a slow one says whether it paid for the fallback twice. */
    @Volatile
    private var road: String = ""

    private const val DIR = "cast-gain"

    /** How much of the source is read at once while copying it. */
    private const val COPY_BUFFER = 256 * 1024

    /** Enough for a 4K key frame; a larger sample than this is refused rather than cut. */
    private const val SAMPLE_BUFFER = 8 * 1024 * 1024

    private const val AUDIO_BUFFER = 512 * 1024

    /** A copy is work the phone has to keep doing with the screen off, and it is never this long. */
    private const val WAKE_LOCK_TIMEOUT_MS = 30 * 60 * 1000L

    /** How long a copy may stand still before it says so in the log. */
    private const val STALL_LOG_MS = 10_000L

    /** How many finished copies are kept between casts, and how long one may stay. */
    private const val KEEP_COPIES = 6
    private const val KEEP_COPY_MS = 3 * 24 * 60 * 60 * 1000L

    /**
     * The most room the copies may take between casts. A copy of a full episode is large, so the
     * count alone is not a bound: the oldest go once this is passed, even if that is the whole cache.
     */
    private const val KEEP_COPY_BYTES = 2L * 1024 * 1024 * 1024
    private const val TIMEOUT_US = 10_000L
    private const val AAC_BITRATE = 128_000

    /**
     * The most the re-encoded sound is given, whatever the source carries. A cast is heard on a
     * television's own speakers, and re-encoding a 640 kbps AC3 track to AAC at the same rate costs
     * five times the encoder work and five times the file for a difference nothing hears.
     */

    private const val CAST_MAX_BITRATE = 160_000

    /**
     * Where the copies live between casts. Not the cache directory: Android is free to empty that
     * whenever it wants room, and a copy is a full read, a full decode and a full write of the
     * episode, so it is kept where only this app's own pruning removes it.
     */
    private fun dir(context: Context): File = File(context.filesDir, DIR).apply { mkdirs() }

    private fun key(url: String, percent: Int, episodeId: Long): String {
        // The address the way the player's own buffer takes it: without the query and without a path
        // segment that is only a signature. Hashing the link as it stands meant a source that signs
        // its links gave a different key on every cast, so the copy made last time was never found
        // and the episode was re-encoded in full every time it was cast.
        val address = PlayerBufferCache.keyOf(url)
        val digest = MessageDigest.getInstance("SHA-1").digest(address.toByteArray())
        val hash = digest.joinToString("") { String.format(java.util.Locale.ROOT, "%02x", it) }.take(16)
        // The episode is part of the name. The cleaned address alone is not an identity: a source
        // that serves single files as /media/<32-hex-token>/video.mp4 - an ordinary signed CDN -
        // has every episode at the same cleaned address, so the copy made for one episode was
        // handed to the set for the next one.
        return "$hash-$percent-$episodeId"
    }

    /** The copy already made for [url] at [percent], or null. */
    fun cachedFile(context: Context, url: String, percent: Int, episodeId: Long): File? {
        val file = File(dir(context), "${key(url, percent, episodeId)}.mp4")
        return file.takeIf { it.length() > 0L }?.also { touch(it) }
    }

    /** Waits for the copy of [url] at [percent], making it now when it is not there yet. */
    suspend fun await(
        context: Context,
        url: String,
        headers: Headers?,
        percent: Int,
        episodeId: Long,
    ): File? {
        cachedFile(context, url, percent, episodeId)?.let { return it }
        val id = key(url, percent, episodeId)
        // The level he just asked for is the one worth the bandwidth: a copy for a level he has
        // moved on from is stopped rather than run beside it.
        jobs.forEach { (otherId, job) -> if (otherId != id) job.cancel() }
        // Looked up and put in one step: `jobs[id] ?: launch { ... }.also { jobs[id] = it }` let two
        // callers - the bar and the notification service - both see no entry and both prepare the
        // same .part and .building files, so a copy could be written from two HTTP bodies at once.
        val job = jobs.computeIfAbsent(id) {
            scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                runCatching { prepare(context, url, headers, percent, episodeId) }
                    .onFailure { logcat(LogPriority.WARN, it) { "cast gain: the copy was not made" } }
                jobs.remove(id)
            }
        }
        // Started after it is in the map: a launch starts on IO at once, and a prepare that failed
        // quickly could remove the entry before this thread put it there - leaving a finished job in
        // the map, so that link and level was never tried again for the life of the process.
        job.start()
        job.join()
        return cachedFile(context, url, percent, episodeId)
    }

    /** Moves one copy's bar forward, never back, and only speaks for the copy being watched. */
    private fun publish(id: String, value: Int) {
        val level = value.coerceIn(0, 99)
        val previous = reached[id] ?: 0
        if (level <= previous) return
        reached[id] = level
        if (publishedKey == null || publishedKey == id) {
            publishedKey = id
            preparingPercent = level
        }
    }

    /**
     * Stops every copy being made, keeping the files already made.
     *
     * The copies run in this object's own scope, not the caller's, so cancelling the session's job
     * only stopped the waiting: a copy for a level he had already turned off kept reading, decoding
     * and writing the whole episode with a wake lock held. The loops check their job now, so this
     * is what actually stops them.
     */
    fun cancelAll() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        preparingPercent = null
        preparingUrl = null
        publishedKey = null
    }

    fun clear(context: Context) {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        preparingPercent = null
        preparingUrl = null
        publishedKey = null
        reached.clear()
        prune(context)
    }

    /**
     * Keeps the newest copies and drops the rest, so the cache never grows without a bound: by count,
     * by age, and by the room the whole cache takes. A copy that is used again moves to the front,
     * so the one he keeps casting is the one that stays.
     */
    private fun prune(context: Context) {
        runCatching {
            val files = dir(context).listFiles()?.sortedByDescending { it.lastModified() } ?: return
            val now = System.currentTimeMillis()
            var kept = 0L
            files.forEachIndexed { index, file ->
                val old = now - file.lastModified() > KEEP_COPY_MS
                val tooMany = index >= KEEP_COPIES
                val tooBig = kept + file.length() > KEEP_COPY_BYTES
                if (old || tooMany || tooBig) {
                    file.delete()
                } else {
                    kept += file.length()
                }
            }
        }
    }

    /** Marks a copy as just used, so pruning keeps it and drops an older one instead. */
    fun touch(file: File) {
        runCatching { file.setLastModified(System.currentTimeMillis()) }
    }

    private suspend fun prepare(
        context: Context,
        url: String,
        headers: Headers?,
        percent: Int,
        episodeId: Long,
    ): File? = withContext(Dispatchers.IO) {
        val id = key(url, percent, episodeId)
        preparingUrl = url
        publishedKey = id
        reached[id] = 0
        preparingPercent = 0
        detail = ""
        // A copy he has moved on from is cancelled, and everything below is blocking codec and
        // muxer work with no suspension point to be cancelled at - cancel() marked the job and
        // the encode ran to the end anyway, so pressing the level twice ran two full passes at
        // once. This is what the loops check.
        val job = coroutineContext[Job]
        val alive: () -> Boolean = { job?.isActive != false }
        // A file already on this phone is read where it is: nothing is pulled down and nothing
        // is copied first, so only the sound is worked on.
        val local = CastStreams.isLocal(url)
        val source = File(dir(context), "$id.part")
        val target = File(dir(context), "$id.mp4")
        // The copy is muxed under a name the cache does not answer for, and renamed into place
        // only once it has passed its own check. A copy killed mid-encode - the app killed in the
        // background, the phone out of room - used to leave a non-empty MP4 at the final name,
        // and cachedFile serves any file with bytes in it: that episode at that level then failed
        // on the set for up to three days, with nothing in the app to clear it.
        val building = File(dir(context), "$id.mp4.building")
        // The copy goes on with the app in the background and the screen off, which is where
        // the work used to freeze: the phone dozed and the codecs stopped being fed. The lock
        // is held for this copy only, and it is never held past it.
        val lock = holdAwake(context)
        var downloadMs = 0L
        try {
            val startedAt = System.currentTimeMillis()
            if (!local && !download(context, url, headers, source, id, alive)) {
                detail = "download failed"
                return@withContext null
            }
            downloadMs = System.currentTimeMillis() - startedAt
            val rebuildStartedAt = System.currentTimeMillis()
            val sourceUri = if (local) Uri.parse(url) else null
            val sourceFile = if (local) null else source
            // A file on this phone has no download half: its bar is the rebuild alone, from the
            // first byte of the file, not from the middle of a download that never happens.
            val floor = if (local) 0 else 50
            if (!remux(context, sourceFile, sourceUri, building, alive) { done ->
                    // The rebuild's own half of the bar, spread over whatever the download left:
                    // nothing of the bar is left over at the end.
                    publish(id, floor + done * (100 - floor) / 100)
                }
            ) {
                return@withContext null
            }
            // The two halves are logged apart: a copy that is slow on a file already on this
            // phone has no download in it, so the numbers say which half to look at. Info, not
            // debug: a log taken from the phone keeps info, and a number nobody can read is a
            // number nobody has.
            // Only a finished copy gets the name the cache answers to.
            if (building.length() <= 0L || !building.renameTo(target)) {
                detail = "the copy could not be put in place"
                return@withContext null
            }
            val rebuildMs = System.currentTimeMillis() - rebuildStartedAt
            val summary = "cast gain: ${target.length()} bytes, local=$local, road=$road, " +
                "download ${downloadMs}ms, rebuild ${rebuildMs}ms, level $percent%, " +
                "bitrate <= ${CAST_MAX_BITRATE / 1000}kbps"
            detail = summary
            logcat(LogPriority.INFO) { summary }
            target.takeIf { it.length() > 0L }
        } finally {
            runCatching { lock?.let { if (it.isHeld) it.release() } }
            runCatching { source.delete() }
            runCatching { building.delete() }
            if (publishedKey == id) {
                preparingPercent = null
                preparingUrl = null
                publishedKey = null
            }
        }
    }

    /** Keeps the processor awake for this copy, so a screen that goes off does not stop it. */
    private fun holdAwake(context: Context): PowerManager.WakeLock? = runCatching {
        (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "aniyomi:cast-gain")
            ?.apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
    }.getOrNull()

    /**
     * The client this copy is fetched with: the app's own, so it carries the cookie jar, the user
     * agent and the challenge handling the source's own requests get.
     *
     * It used to be a bare OkHttpClient, which is why a source behind a challenge answered 403 here
     * while the player's own request for the same link succeeded: the copy failed, and the level
     * fell back to the set's own volume for exactly the sources that need it most. Nothing in the
     * Cloudflare feature is changed by this - the interceptor is only added to this one client.
     */
    private val copyClient: OkHttpClient by lazy {
        Injekt.get<NetworkHelper>().client.newBuilder()
            .addInterceptor(AutoCloudflareInterceptor())
            .build()
    }

    /**
     * Pulls the whole file down, which is what both the extractor and the muxer need: neither can
     * index a stream. The first half of the bar is this, the second half is the rebuild.
     */
    private fun download(
        context: Context,
        url: String,
        headers: Headers?,
        target: File,
        id: String,
        alive: () -> Boolean,
    ): Boolean {
        val request = Request.Builder()
            .url(url)
            .header("Accept-Encoding", "identity")
            .apply { headers?.let { this.headers(it) } }
            .build()
        val client = copyClient
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    detail = "http ${response.code}"
                    return false
                }
                val total = response.body?.contentLength() ?: -1L
                val input = response.body?.byteStream() ?: return false
                input.use {
                    target.outputStream().use { output ->
                        val buffer = ByteArray(COPY_BUFFER)
                        var written = 0L
                        while (true) {
                            // A level he has moved on from stops pulling bytes at once. This was
                            // the one long loop in the file with nothing checking the job, so a
                            // cancelled copy kept the whole episode coming - hundreds of megabytes
                            // on a 4K file - until the last byte.
                            if (!alive()) return false
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            written += read
                            if (total > 0L) publish(id, ((written * 50) / total).toInt().coerceIn(0, 50))
                        }
                    }
                }
            }
        }.onFailure {
            logcat(LogPriority.WARN, it) { "cast gain: the file was not downloaded" }
            detail = it.message.orEmpty()
            return false
        }
        return target.length() > 0L
    }

    /** Video copied, audio decoded, multiplied and encoded again, in one MP4 with a full index. */

    /** One encoded audio sample, copied out of the encoder's buffer so it can wait its turn. */
    private class Sample(val data: ByteArray, val pts: Long, val flags: Int)

    /**
     * The sound of the file, decoded and encoded again a block at a time.
     *
     * It is pulled step by step rather than run to the end, so the new samples are ready while the
     * picture is still being copied: that is what lets the whole file be written in one pass, with
     * nothing written twice and nothing read twice.
     */
    private class AudioRewriter(
        private val extractor: MediaExtractor,
        private val format: MediaFormat,
    ) {
        private var decoder: MediaCodec? = null
        private var encoder: MediaCodec? = null
        private val pending = ArrayDeque<Sample>()
        private var inputDone = false
        private var outputDone = false
        private var decoderEnded = false
        private var eosQueued = false
        private val info = MediaCodec.BufferInfo()

        /**
         * The encoder's own description, kept apart from [info].
         *
         * Draining the encoder runs from inside the decoder's own handling, so with one object the
         * encoder's flags were read where the decoder's end-of-stream was meant to be: it was
         * missed, the encoder was never told the sound ended, and the copy never finished.
         */
        private val encInfo = MediaCodec.BufferInfo()
        private var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
        private val converted = ByteBuffer.allocateDirect(AUDIO_BUFFER)

        /** The encoder's own output format, which the muxer has to be told before it starts. */
        var outputFormat: MediaFormat? = null
            private set

        val pendingCount: Int get() = pending.size
        val isEmpty: Boolean get() = pending.isEmpty()
        val finished: Boolean get() = outputDone && pending.isEmpty()

        fun start(): Boolean {
            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            val decode = MediaCodec.createDecoderByType(mime)
            decoder = decode
            // The gain is arithmetic on 16-bit samples and the encoder is configured for 16-bit, so
            // the decoder is told to answer in 16-bit rather than being left to choose: a decoder
            // that returned float samples would be read as integers, and the television would get
            // noise on time instead of sound.
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            decode.configure(format, null, null, 0)
            decode.start()
            val sampleRate = format.getIntOrZero(MediaFormat.KEY_SAMPLE_RATE).takeIf { it > 0 } ?: 44_100
            val channels = format.getIntOrZero(MediaFormat.KEY_CHANNEL_COUNT).takeIf { it > 0 } ?: 2
            val sourceBitrate = format.getIntOrZero(MediaFormat.KEY_BIT_RATE).takeIf { it > 0 } ?: AAC_BITRATE
            // A cast is heard on a television's own speakers: the source's own rate, capped, is all
            // this copy needs - re-encoding a 640 kbps track to AAC at 640 kbps costs five times the
            // work and five times the file for a difference nothing hears.
            val bitrate = sourceBitrate.coerceAtMost(CAST_MAX_BITRATE)
            val encode = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder = encode
            encode.configure(
                MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
                    setInteger(
                        MediaFormat.KEY_AAC_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AACObjectLC,
                    )
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AUDIO_BUFFER)
                    // Speed over polish: this copy exists to be heard quieter, so the encoder is told
                    // to take its fast path - the highest operating rate and the lowest priority.
                    setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                },
                null,
                null,
                MediaCodec.CONFIGURE_FLAG_ENCODE,
            )
            encode.start()
            return true
        }

        fun peekTime(): Long? = pending.firstOrNull()?.pts

        fun writeNext(muxer: MediaMuxer, track: Int) {
            val sample = pending.removeFirstOrNull() ?: return
            info.set(0, sample.data.size, sample.pts, sample.flags)
            muxer.writeSampleData(track, ByteBuffer.wrap(sample.data), info)
        }

        /**
         * One step: as many blocks of the source in as the decoder will take right now, whatever the
         * encoder has ready out.
         *
         * Nothing here waits for the decoder: a step that cannot feed simply drains what is there
         * and returns, and the caller takes the next step at once. That is the difference between a
         * copy that runs at the speed of the codecs and one that spends its time in ten millisecond
         * timeouts.
         */
        fun pull(gain: Float) {
            val decode = decoder ?: return
            val encode = encoder ?: return
            if (!inputDone) {
                var fed = 0
                while (fed < AUDIO_FEED_PER_PULL) {
                    val index = decode.dequeueInputBuffer(0L)
                    if (index < 0) break
                    val buffer = decode.getInputBuffer(index)
                    if (buffer == null) {
                        decode.queueInputBuffer(index, 0, 0, 0L, 0)
                        break
                    }
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) {
                        decode.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                        break
                    }
                    decode.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                    extractor.advance()
                    fed++
                }
            }
            // The end of the sound is passed on to the encoder until it is taken: a step that finds
            // no free input buffer leaves it for the next one instead of dropping it, because an
            // encoder that is never told the sound ended never says it is finished.
            if (decoderEnded && !eosQueued) {
                val index = encode.dequeueInputBuffer(0L)
                if (index >= 0) {
                    encode.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    eosQueued = true
                }
            }
            while (true) {
                val outIndex = decode.dequeueOutputBuffer(info, 0L)
                if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    // The decoder's own answer, not the request: a decoder that ignores the request
                    // for 16 bit answers in float, and float bytes read as shorts are noise at the
                    // right time. Float is converted below; anything else stops the copy.
                    pcmEncoding = pcmEncodingOf(decode.outputFormat)
                    if (pcmEncoding != AudioFormat.ENCODING_PCM_16BIT &&
                        pcmEncoding != AudioFormat.ENCODING_PCM_FLOAT
                    ) {
                        throw IllegalStateException("the decoder answered in PCM encoding $pcmEncoding")
                    }
                    continue
                }
                if (outIndex < 0) continue
                val pcm = decode.getOutputBuffer(outIndex)
                if (pcm != null && info.size > 0) {
                    if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                        val sixteenBit = toSixteenBit(pcm, info.offset, info.size, gain)
                        feedEncoderWith(
                            encode,
                            sixteenBit,
                            info.presentationTimeUs,
                            onIdle = { drainEncoder(encode) },
                        )
                    } else {
                        applyGainTo(pcm, info.offset, info.size, gain)
                        feedEncoderWith(
                            encode,
                            pcm,
                            info.presentationTimeUs,
                            onIdle = { drainEncoder(encode) },
                        )
                    }
                }
                val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                decode.releaseOutputBuffer(outIndex, false)
                if (end) {
                    decoderEnded = true
                    break
                }
            }
            drainEncoder(encode)
        }

        private fun drainEncoder(encode: MediaCodec) {
            while (true) {
                val index = encode.dequeueOutputBuffer(encInfo, 0L)
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outputFormat = encode.outputFormat
                    continue
                }
                if (index < 0) continue
                val buffer = encode.getOutputBuffer(index)
                if (buffer != null &&
                    encInfo.size > 0 &&
                    encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                ) {
                    val data = ByteArray(encInfo.size)
                    buffer.position(encInfo.offset)
                    buffer.limit(encInfo.offset + encInfo.size)
                    buffer.get(data)
                    pending.addLast(
                        Sample(
                            data,
                            encInfo.presentationTimeUs,
                            encInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME,
                        ),
                    )
                }
                val end = encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                encode.releaseOutputBuffer(index, false)
                if (end) {
                    outputDone = true
                    return
                }
            }
        }

        /**
         * The decoder's float samples as 16 bit, scaled by [gain], in [converted] and ready to feed.
         * What leaves this is always 16 bit, which is what the encoder was configured for.
         */
        private fun toSixteenBit(source: ByteBuffer, offset: Int, size: Int, gain: Float): ByteBuffer {
            // As [applyGainTo]: the view starts at the buffer's start, where [offset] is measured from.
            val floats = source.duplicate().apply { position(0) }.order(ByteOrder.nativeOrder()).asFloatBuffer()
            val start = offset / 4
            val available = (floats.limit() - start).coerceAtLeast(0)
            val count = minOf(size / 4, available, converted.capacity() / 2)
            val shorts = converted.order(ByteOrder.nativeOrder()).asShortBuffer()
            for (i in 0 until count) {
                val value = (floats.get(start + i) * gain * 32767f).toInt().coerceIn(-32768, 32767)
                shorts.put(i, value.toShort())
            }
            converted.position(0)
            converted.limit(count * 2)
            return converted
        }

        fun release() {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            decoder = null
            encoder = null
        }
    }

    /** The first track of [extractor] whose type starts with [prefix], or null. */
    private fun trackOf(extractor: MediaExtractor, prefix: String): Int? =
        (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith(prefix)
        }

    /**
     * The file written in one pass: the picture is copied while the sound is encoded beside it.
     *
     * The old way wrote the sound to a file of its own and then read the whole source again to put
     * the two together - one read of the file too many and one write too many. Here the source is
     * read once and the copy is written once, with the sound kept a few samples ahead of the picture
     * so both go out in the order they play.
     *
     * Returns false at the first thing it cannot do, and the caller then takes the two-pass road:
     * a file this fails on is never served, and the original stream keeps playing.
     */
    private fun rewriteInOnePass(
        context: Context,
        source: File?,
        sourceUri: Uri?,
        target: File,
        durationUs: Long,
        alive: () -> Boolean,
        onProgress: (Int) -> Unit,
    ): Boolean {
        var video: MediaExtractor? = null
        var soundSource: MediaExtractor? = null
        var rewriter: AudioRewriter? = null
        var muxer: MediaMuxer? = null
        try {
            video = openExtractor(context, source, sourceUri)
            soundSource = openExtractor(context, source, sourceUri)
            val videoTrack = trackOf(video, "video/") ?: return false
            val soundTrack = trackOf(soundSource, "audio/") ?: return false
            video.selectTrack(videoTrack)
            soundSource.selectTrack(soundTrack)

            val sound = AudioRewriter(soundSource, soundSource.getTrackFormat(soundTrack))
            rewriter = sound
            if (!sound.start()) return false
            val gain = DlnaAudioGain.gainFactor()

            // The encoder has to name its format before the muxer can be told about the track, so
            // the first blocks are pulled before anything is written.
            var guard = 0
            while (sound.outputFormat == null && !sound.finished && guard < MAX_START_STEPS) {
                sound.pull(gain)
                guard++
            }
            val soundFormat = sound.outputFormat ?: return false

            val out = MediaMuxer(target.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = out
            val videoOut = out.addTrack(video.getTrackFormat(videoTrack))
            val soundOut = out.addTrack(soundFormat)
            out.start()

            val reader = SampleReader(video)
            reader.advance()
            var lastDone = 0
            var lastMoveAt = System.currentTimeMillis()
            // A codec that never says it is finished cannot hold the copy, and the cast with it.
            val deadline = copyDeadline(durationUs)
            while (true) {
                if (!alive()) return false
                if (System.currentTimeMillis() > deadline) {
                    logcat(LogPriority.WARN) {
                        "cast gain: the one-pass copy gave up at $lastDone% after its deadline"
                    }
                    return false
                }
                val videoTime = if (reader.done) Long.MAX_VALUE else reader.time
                val soundTime = sound.peekTime() ?: Long.MAX_VALUE
                if (videoTime == Long.MAX_VALUE && soundTime == Long.MAX_VALUE) {
                    if (sound.finished) break
                    sound.pull(gain)
                    continue
                }
                if (videoTime <= soundTime) {
                    reader.write(out, videoOut)
                    reader.advance()
                    if (durationUs > 0L) {
                        val done = ((videoTime * 100) / durationUs).toInt().coerceIn(0, 100)
                        if (done != lastDone) {
                            lastDone = done
                            lastMoveAt = System.currentTimeMillis()
                            onProgress(done)
                        }
                    }
                } else {
                    sound.writeNext(out, soundOut)
                }
                // The sound is kept a few samples ahead and no further: enough never to wait for it,
                // little enough that it never runs away from the picture in memory.
                var pulls = 0
                while (sound.pendingCount < AUDIO_QUEUE_MAX && !sound.finished && pulls < AUDIO_PULLS_PER_STEP) {
                    sound.pull(gain)
                    pulls++
                }
                // A copy that stops moving says so, once every few seconds, at a priority a log taken
                // from the phone keeps. Without this a stall is a bar that does not move and a log
                // that says nothing at all.
                val idleMs = System.currentTimeMillis() - lastMoveAt
                if (idleMs > STALL_LOG_MS) {
                    lastMoveAt = System.currentTimeMillis()
                    logcat(LogPriority.WARN) {
                        "cast gain: no move for ${idleMs / 1000}s at $lastDone% " +
                            "(sound pending ${sound.pendingCount}, finished ${sound.finished})"
                    }
                }
            }
            return true
        } catch (t: Throwable) {
            logcat(LogPriority.WARN, t) { "cast gain: the one-pass copy failed" }
            detail = t.message.orEmpty()
            return false
        } finally {
            runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            rewriter?.release()
            runCatching { video?.release() }
            runCatching { soundSource?.release() }
        }
    }

    /**
     * Whether the copy that came out is a file worth serving: both tracks, and a length that matches
     * the source. A file that fails this is thrown away and the two-pass road is taken instead.
     */
    private fun verify(target: File, expectedDurationUs: Long): Boolean {
        if (target.length() <= 0L) return false
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(target.absolutePath)
            val formats = (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
            val hasVideo = formats.any { it.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/") }
            val hasSound = formats.any { it.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/") }
            val duration = formats.map { it.getLongOrZero(MediaFormat.KEY_DURATION) }.maxOrNull() ?: 0L
            val lengthOk = expectedDurationUs <= 0L || abs(duration - expectedDurationUs) <= expectedDurationUs / 50
            if (!hasVideo || !hasSound || !lengthOk) {
                detail =
                    "copy failed its own check: video=$hasVideo sound=$hasSound length=$duration/$expectedDurationUs"
            }
            hasVideo && hasSound && lengthOk
        } catch (t: Throwable) {
            detail = t.message.orEmpty()
            false
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun remux(
        context: Context,
        source: File?,
        sourceUri: Uri?,
        target: File,
        alive: () -> Boolean,
        onProgress: (Int) -> Unit,
    ): Boolean {
        val audioOnly = File(target.parentFile, "${target.nameWithoutExtension}.aac.mp4")
        return try {
            val durationUs = durationOf(context, source, sourceUri)
            // One pass first: the picture is copied while the sound is encoded beside it, so the
            // source is read once and the copy written once instead of twice. What comes out is
            // checked - both tracks, and a length that matches the source - and a copy that fails
            // the check is thrown away rather than served.
            val onePass = runCatching {
                rewriteInOnePass(context, source, sourceUri, target, durationUs, alive, onProgress)
            }.getOrDefault(false) &&
                verify(target, durationUs)
            road = if (onePass) "one-pass" else "two-pass"
            if (onePass) return true
            runCatching { target.delete() }
            // The older road, kept as the fallback: the sound is written to a file of its own and
            // then put together with the picture in a second pass. Slower, and it reads the source
            // twice, but it is a path that already ran on his phone.
            if (!encodeAudio(context, source, sourceUri, audioOnly, durationUs, alive) { done ->
                    onProgress(done / 2)
                }
            ) {
                detail = "the sound could not be re-encoded"
                return false
            }
            merge(context, source, sourceUri, audioOnly, target, durationUs, alive) { done ->
                onProgress(50 + done / 2)
            } &&
                verify(target, durationUs)
        } catch (t: Throwable) {
            logcat(LogPriority.ERROR, t) { "cast gain: the copy could not be rebuilt" }
            detail = t.message.orEmpty()
            false
        } finally {
            runCatching { audioOnly.delete() }
        }
    }

    /** Opens the stream being worked on, wherever it is: a downloaded copy or a file on the phone. */
    private fun openExtractor(context: Context, source: File?, sourceUri: Uri?): MediaExtractor {
        val extractor = MediaExtractor()
        if (sourceUri != null) {
            extractor.setDataSource(context, sourceUri, null)
        } else {
            extractor.setDataSource(source?.absolutePath.orEmpty())
        }
        return extractor
    }

    /** The audio track of [source], decoded, taken down by the level and written as its own file. */
    private fun encodeAudio(
        context: Context,
        source: File?,
        sourceUri: Uri?,
        target: File,
        durationUs: Long,
        alive: () -> Boolean,
        onProgress: (Int) -> Unit,
    ): Boolean {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        try {
            if (sourceUri != null) {
                extractor.setDataSource(context, sourceUri, null)
            } else {
                extractor.setDataSource(source?.absolutePath.orEmpty())
            }
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
            } ?: return false
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            val duration = durationUs.takeIf { it > 0L } ?: format.getLongOrZero(MediaFormat.KEY_DURATION)
            extractor.selectTrack(track)

            val decode = MediaCodec.createDecoderByType(mime)
            decoder = decode
            // The gain is arithmetic on 16-bit samples and the encoder is configured for 16-bit, so
            // the decoder is told to answer in 16-bit rather than being left to choose: a decoder
            // that returned float samples would be read as integers, and the television would get
            // noise on time instead of sound.
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            decode.configure(format, null, null, 0)
            decode.start()
            val sampleRate = format.getIntOrZero(MediaFormat.KEY_SAMPLE_RATE).takeIf { it > 0 } ?: 44_100
            val channels = format.getIntOrZero(MediaFormat.KEY_CHANNEL_COUNT).takeIf { it > 0 } ?: 2
            val sourceBitrate = format.getIntOrZero(MediaFormat.KEY_BIT_RATE).takeIf { it > 0 } ?: AAC_BITRATE
            // A cast is heard on a television's own speakers: the source's own rate, capped, is all
            // this copy needs - re-encoding a 640 kbps track to AAC at 640 kbps costs five times the
            // work and five times the file for a difference nothing hears.
            val bitrate = sourceBitrate.coerceAtMost(CAST_MAX_BITRATE)
            val encode = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder = encode
            encode.configure(
                MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
                    setInteger(
                        MediaFormat.KEY_AAC_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AACObjectLC,
                    )
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AUDIO_BUFFER)
                    // Speed over polish: this copy exists to be heard quieter, so the encoder is told
                    // to take its fast path - the highest operating rate and the lowest priority.
                    setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                },
                null,
                null,
                MediaCodec.CONFIGURE_FLAG_ENCODE,
            )
            encode.start()
            val out = MediaMuxer(target.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = out
            val gain = DlnaAudioGain.gainFactor()
            val info = MediaCodec.BufferInfo()
            // The encoder's own description: draining it runs from inside the decoder's handling
            // below, and with one object the encoder overwrote the flags the decoder's
            // end-of-stream was read from - so it was lost, the encoder was never told the sound
            // ended, and this loop spun with two codecs open and the wake lock held.
            val encInfo = MediaCodec.BufferInfo()
            var audioTrackOut = -1
            var muxerStarted = false
            var inputDone = false
            var decoderDone = false
            var outputDone = false
            var lastProgress = 0
            var eosQueued = false
            // What the decoder actually answers in, read from its own format rather than assumed:
            // this road is the fallback the one-pass path takes when it fails, and it used to feed
            // float samples to the encoder as if they were 16-bit integers - noise at the right
            // time. The one-pass path already read this.
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
            val converted = ByteBuffer.allocateDirect(AUDIO_BUFFER * 4).order(ByteOrder.nativeOrder())

            /**
             * Takes whatever the encoder has finished and writes it, so its buffers can be used
             * again. Called from the loop and from the feed's own idle path: an encoder whose output
             * buffers are all full cannot free an input buffer, so waiting without draining is a
             * stall that never ends.
             */
            fun drainEncoder() {
                while (true) {
                    val encIndex = encode.dequeueOutputBuffer(encInfo, 0L)
                    if (encIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    if (encIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        audioTrackOut = out.addTrack(encode.outputFormat)
                        out.start()
                        muxerStarted = true
                        continue
                    }
                    if (encIndex < 0) continue
                    val encoded = encode.getOutputBuffer(encIndex)
                    if (encoded != null && encInfo.size > 0 && muxerStarted) {
                        encoded.position(encInfo.offset)
                        encoded.limit(encInfo.offset + encInfo.size)
                        out.writeSampleData(audioTrackOut, encoded, encInfo)
                        if (duration > 0L) {
                            val done = ((encInfo.presentationTimeUs * 100) / duration).toInt().coerceIn(0, 100)
                            if (done != lastProgress) {
                                lastProgress = done
                                onProgress(done)
                            }
                        }
                    }
                    encode.releaseOutputBuffer(encIndex, false)
                    if (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
            }

            // The same deadline as the one-pass road: these loops end only on the encoder's
            // end-of-stream, which needs the decoder's, and a codec that flushes without the flag
            // left them running for the life of the process.
            val deadline = copyDeadline(duration)
            while (!outputDone) {
                if (!alive()) return false
                if (System.currentTimeMillis() > deadline) {
                    logcat(LogPriority.WARN) { "cast gain: the copy gave up at $lastProgress% after its deadline" }
                    return false
                }
                // The end of the sound is queued from the top of the loop, not only where the
                // decoder's last output happened to arrive: that moment may have no input buffer
                // free, and then the encoder was never told the sound ended, outputDone never
                // became true, and this loop spun for ever.
                if (decoderDone && !eosQueued) {
                    val index = encode.dequeueInputBuffer(0L)
                    if (index >= 0) {
                        encode.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosQueued = true
                    }
                }
                if (!inputDone) {
                    val index = decode.dequeueInputBuffer(TIMEOUT_US)
                    if (index >= 0) {
                        val buffer = decode.getInputBuffer(index) ?: ByteBuffer.allocate(0)
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            decode.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decode.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIndex = decode.dequeueOutputBuffer(info, TIMEOUT_US)
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    pcmEncoding = pcmEncodingOf(decode.outputFormat)
                    if (pcmEncoding != AudioFormat.ENCODING_PCM_16BIT &&
                        pcmEncoding != AudioFormat.ENCODING_PCM_FLOAT
                    ) {
                        throw IllegalStateException("the decoder answered in PCM encoding $pcmEncoding")
                    }
                    continue
                }
                if (outIndex >= 0) {
                    val pcm = decode.getOutputBuffer(outIndex)
                    if (pcm != null && info.size > 0) {
                        if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                            val sixteenBit = floatsToSixteen(pcm, info.offset, info.size, gain, converted)
                            feedEncoder(encode, sixteenBit, info.presentationTimeUs, ::drainEncoder, alive)
                        } else {
                            applyGain(pcm, info.offset, info.size, gain)
                            feedEncoder(encode, pcm, info.presentationTimeUs, ::drainEncoder, alive)
                        }
                    }
                    decode.releaseOutputBuffer(outIndex, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 && !decoderDone) {
                        // The end of the sound is the end of the encoder's input too, and without it
                        // the encoder never says it is finished and the loop below never ends.
                        decoderDone = true
                    }
                }

                drainEncoder()
            }
            return muxerStarted && target.length() > 0L
        } finally {
            runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            extractor.release()
        }
    }

    private fun feedEncoder(
        encoder: MediaCodec,
        pcm: ByteBuffer,
        presentationTimeUs: Long,
        onIdle: () -> Unit,
        alive: () -> Boolean,
    ) = feedEncoderWith(encoder, pcm, presentationTimeUs, onIdle, alive)

    private fun applyGain(buffer: ByteBuffer, offset: Int, size: Int, gain: Float) =
        applyGainTo(buffer, offset, size, gain)

    /** How long the file is, in microseconds, so each half of the bar knows where it is. */
    private fun durationOf(context: Context, source: File?, sourceUri: Uri?): Long {
        val extractor = MediaExtractor()
        return try {
            if (sourceUri != null) {
                extractor.setDataSource(context, sourceUri, null)
            } else {
                extractor.setDataSource(source?.absolutePath.orEmpty())
            }
            (0 until extractor.trackCount)
                .map { extractor.getTrackFormat(it) }
                .map { it.getLongOrZero(MediaFormat.KEY_DURATION) }
                .maxOrNull()
                ?: 0L
        } catch (t: Throwable) {
            0L
        } finally {
            runCatching { extractor.release() }
        }
    }

    /** The copied video samples and the new sound, written in the order they play. */
    private fun merge(
        context: Context,
        source: File?,
        sourceUri: Uri?,
        audioOnly: File,
        target: File,
        durationUs: Long,
        alive: () -> Boolean,
        onProgress: (Int) -> Unit,
    ): Boolean {
        var openedVideo: MediaExtractor? = null
        var openedAudio: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        try {
            val video = openExtractor(context, source, sourceUri).also { openedVideo = it }
            val audio = MediaExtractor().apply { setDataSource(audioOnly.absolutePath) }.also { openedAudio = it }
            val videoTrack = (0 until video.trackCount).firstOrNull {
                video.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/")
            } ?: return false
            val audioTrack = (0 until audio.trackCount).firstOrNull {
                audio.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
            } ?: return false

            val out = MediaMuxer(target.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = out
            val videoOut = out.addTrack(video.getTrackFormat(videoTrack))
            val audioOut = out.addTrack(audio.getTrackFormat(audioTrack))
            out.start()

            video.selectTrack(videoTrack)
            audio.selectTrack(audioTrack)
            val videoReader = SampleReader(video)
            val audioReader = SampleReader(audio)
            videoReader.advance()
            audioReader.advance()
            var lastDone = 0
            while (!videoReader.done || !audioReader.done) {
                if (!alive()) return false
                if (durationUs > 0L && !videoReader.done) {
                    val done = ((videoReader.time * 100) / durationUs).toInt().coerceIn(0, 100)
                    if (done != lastDone) {
                        lastDone = done
                        onProgress(done)
                    }
                }
                val takeVideo = when {
                    videoReader.done -> false
                    audioReader.done -> true
                    else -> videoReader.time <= audioReader.time
                }
                if (takeVideo) {
                    videoReader.write(out, videoOut)
                    videoReader.advance()
                } else {
                    audioReader.write(out, audioOut)
                    audioReader.advance()
                }
            }
            return true
        } finally {
            runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { openedVideo?.release() }
            runCatching { openedAudio?.release() }
        }
    }

    /** Reads one track's samples in order, holding the next one so the two can be interleaved. */
    private class SampleReader(private val extractor: MediaExtractor) {
        private val buffer: ByteBuffer = ByteBuffer.allocateDirect(SAMPLE_BUFFER)
        private val info = MediaCodec.BufferInfo()
        var time: Long = 0L
            private set
        private var size: Int = 0
        private var flags: Int = 0
        var done: Boolean = false
            private set

        fun advance() {
            if (done) return
            buffer.clear()
            val read = extractor.readSampleData(buffer, 0)
            if (read < 0) {
                done = true
                return
            }
            size = read
            time = extractor.sampleTime
            flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                MediaCodec.BUFFER_FLAG_KEY_FRAME
            } else {
                0
            }
            extractor.advance()
        }

        fun write(muxer: MediaMuxer, track: Int) {
            info.set(0, size, time, flags)
            buffer.position(0)
            buffer.limit(size)
            muxer.writeSampleData(track, buffer, info)
        }
    }

    private fun MediaFormat.getIntOrZero(key: String): Int =
        if (containsKey(key)) runCatching { getInteger(key) }.getOrDefault(0) else 0

    private fun MediaFormat.getLongOrZero(key: String): Long =
        if (containsKey(key)) runCatching { getLong(key) }.getOrDefault(0L) else 0L
}

/**
 * The PCM encoding a decoder actually reports, or 16 bit when it says nothing.
 *
 * Asking for 16 bit in the configure format is a request, not a guarantee: a decoder is free to
 * answer in float, and float bytes read as shorts are noise at the right time.
 */
private fun pcmEncodingOf(format: MediaFormat?): Int {
    if (format == null || !format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
        return AudioFormat.ENCODING_PCM_16BIT
    }
    return runCatching { format.getInteger(MediaFormat.KEY_PCM_ENCODING) }
        .getOrDefault(AudioFormat.ENCODING_PCM_16BIT)
}
