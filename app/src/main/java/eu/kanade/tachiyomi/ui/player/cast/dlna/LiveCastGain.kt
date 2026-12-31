package eu.kanade.tachiyomi.ui.player.cast.dlna

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import okhttp3.Headers
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The sound of a cast file, taken down as it is played instead of before.
 *
 * A set that is loud at its own lowest step leaves nothing to ask it for, and a file served whole
 * cannot be turned down byte by byte. The old answer was to re-encode the whole file first, which
 * costs sixteen minutes on a two hour episode and is spent before the first picture appears. This
 * pipeline reads the file from where he is, copies the picture untouched, decodes the sound,
 * multiplies it by the level and encodes it again, and writes both into short MP4 segments, each
 * closed and named in a playlist the moment it is full - so a set plays what exists while the rest
 * is still being made. It runs at the speed it is watched, not at the speed the phone can encode:
 * a television reads three seconds ahead, and producing the whole episode into flash in the first
 * minutes cost about a gigabyte of writes and a pinned core for a file nobody would read.
 *
 * One instance is one stream from one position. A seek stops it and starts another.
 */
object LiveCastGain {

    /** A segment's length: short enough that the set starts soon, long enough to keep it fed. */
    private const val SEGMENT_US = 3_000_000L
    private const val SEGMENT_SECONDS = 3

    private const val PLAYLIST = "index.m3u8"

    /** How far ahead of the picture the sound is written, in microseconds. */
    private const val AUDIO_LEAD_US = 500_000L

    /** The longest a codec is given to answer, in microseconds. */
    private const val CODEC_TIMEOUT_US = 10_000L

    /** How long the first segment is given before the stream is handed over regardless. */
    private const val FIRST_SEGMENT_TIMEOUT_MS = 8_000L

    /** How often the first segment is looked for. */
    private const val SEGMENT_POLL_MS = 100L

    /** The sound is re-encoded for a television's speakers, not for a shelf. */
    private const val MAX_BITRATE = 160_000
    private const val DEFAULT_BITRATE = 128_000

    private const val VIDEO_BUFFER_SIZE = 2 * 1024 * 1024

    /** How long the sound may wait for an encoder input buffer before the stream gives up. */
    private const val FEED_STALL_MS = 10_000L

    /** How many sound pumps a segment cut may wait for the sound to catch up with the picture. */
    private const val SOUND_CATCHUP_STEPS = 200

    /**
     * How far ahead of real time the stream may be made.
     *
     * A set reads a few seconds ahead and plays in real time, so everything produced past that lead
     * is written to flash and read minutes later - the whole rest of the episode, in the first
     * minutes, on a phone with a wake lock held. Twenty seconds is enough for a slow set to refill.
     */
    private const val LEAD_MS = 20_000L

    private const val LEAD_SECONDS = LEAD_MS / 1000.0

    /** How long the sound stage is given to name its format before the stream gives up. */
    private const val FORMAT_TIMEOUT_MS = 15_000L

    /** How long the producer sleeps when it is ahead of the lead. */
    private const val PACE_SLEEP_MS = 150L

    /**
     * How long the live stream may produce nothing at all before it is given up on.
     *
     * Long enough to cover a set that stops reading for a while - the loop waits for it, and those
     * waits reset the clock - and short enough that a codec which never says it is finished cannot
     * hold the cast for the rest of the episode.
     */
    private const val LIVE_STALL_TIMEOUT_MS = 90_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** One live stream: the folder of segments that grows as it is played, and the job filling it. */
    class Live internal constructor(val dir: File) {
        /**
         * True once the producer has read and written every sample of the file.
         *
         * This is the end of the episode, and it is recorded the moment the producer loop ends - not
         * after the flush. A stream that wrote everything and then failed while closing its last
         * segment is still a stream that reached the end of the file, and it used to be
         * indistinguishable from one that died at minute three.
         */
        @Volatile
        var reachedEnd = false

        /** When [reachedEnd] was set, or 0 while it has not been. */
        @Volatile
        var finishedAtMs = 0L

        /** What went wrong, when the stream stopped before the end of the file. */
        @Volatile
        var failed: String? = null

        /** The playlist the set reads: it names the segments that are closed and ready. */
        val playlist: File get() = File(dir, PLAYLIST)

        /** How many segments are finished and named in the playlist. */
        @Volatile
        var ready: Int = 0

        /**
         * How much of the episode has been written, in the stream's own timeline, in milliseconds.
         *
         * The set's position is on the same timeline, so "the set has reached what exists" is the
         * end of the episode - and it needs no clock: a cast paused at 90 % for ten minutes is
         * still 90 % when it is stopped, however long the pause lasted.
         */
        @Volatile
        var writtenMs: Long = 0L

        /**
         * The second of the episode this stream begins at: the sync frame the seek landed on.
         *
         * Zero until the producer has read its first sample, and the requested second until then.
         * The stream's own timeline starts here, so this is the offset every reader adds.
         */
        @Volatile
        var startMs: Long = 0L

        /**
         * Whether [startMs] has been named yet.
         *
         * Zero is a real start - the sync frame at the head of the file, which is where a press at
         * three seconds on a file with ten-second keyframes lands - so it cannot double as "not known
         * yet": a reader that fell back to the requested second then put the bar, the saved progress
         * and the end test a keyframe interval ahead of the picture.
         */
        @Volatile
        var startKnown: Boolean = false

        /** How long each finished segment actually is, in seconds, in the order it was written. */
        val durations = ArrayList<Double>()

        internal var job: Job? = null

        /**
         * Set the moment the cast is stopped.
         *
         * `job.cancel()` alone does nothing here: the work inside is blocking codec and muxer calls
         * with no suspension point to be cancelled at, so the flag is what the loops check.
         */
        @Volatile
        var stopped = false

        /**
         * Set while the television is paused.
         *
         * Nothing is reading the stream then, so nothing should be made: the producer used to keep
         * writing three-second segments at real time for the whole pause, which is the same unbounded
         * cache growth the pacing was added to stop, just spread over the pause.
         */
        @Volatile
        var paused = false

        /**
         * True when this stream ended by writing its last sample, and the set has had the time to
         * play the lead out.
         *
         * Two things the flag alone could not say. A stream whose codec died at minute three also
         * leaves the producer loop, and the cast treats this as the episode's end - it marked the
         * episode watched and sent the next one from wherever the producer died. And the producer
         * runs [LEAD_MS] ahead of the set, so it writes its last sample that much before the set
         * reaches the end: a stop inside that window is a stop, not the end of the episode.
         */
        fun settled(): Boolean =
            reachedEnd &&
                finishedAtMs > 0L &&
                System.currentTimeMillis() - finishedAtMs >= LEAD_MS

        /**
         * Stops the stream: the flag the loops check, and the job.
         *
         * This is the action, not the answer to whether the episode ended ([settled]). The flag it
         * sets is what run(), Sound.start() and feed() read, so it is the only way a cast stopped
         * from the bar ends the producer at all.
         */
        fun stop(deleteFiles: Boolean) {
            stopped = true
            job?.cancel()
            // Whether the folder is still being read is the caller's answer, never a guess made here.
            // The stream the set is playing is deleted by the owner of that stream ([PhoneStream]),
            // the only thing that knows when the set has moved off it; a stream that was made and
            // never taken is deleted by whoever drops it. This runs on the caller's thread, so every
            // caller is on IO: the folder can hold a whole episode.
            if (deleteFiles) runCatching { dir.deleteRecursively() }
            // The gain stage's decoder and encoder belong to this stream, not to a segment: they go
            // with it, and the next cast builds its own pair.
            DlnaAudioGain.releaseStage()
        }

        fun segment(index: Int): File = File(dir, "seg$index.ts")

        /** The index of the oldest segment still on disk, once the played ones have been dropped. */
        @Volatile
        var first: Int = 0

        /**
         * How far into the stream the set has played, in the stream's own timeline.
         *
         * -1 until the session has read a position off the set. The producer paces itself against
         * this and not against the wall clock: a set that answers PLAYING over a frozen picture reads
         * nothing, and a producer on the clock alone wrote the whole rest of the episode into cache
         * for it - the nine hundred megabytes the trim exists to prevent, and no stall to see it by.
         */
        @Volatile
        var playheadMs: Long = -1L

        /** The longest segment written so far, so the playlist's target never shrinks. */
        @Volatile
        var maxDuration: Double = 0.0

        /**
         * How many times the set has asked for a segment this stream no longer has.
         *
         * Counted by the relay where the request lands, because nothing in the producer can see it:
         * the segments the set has played are deleted behind it, so a set that winds back past the
         * window - or re-reads a playlist older than the trim - asks for a name that is gone and gets
         * a 404. It is reset every time the set fetches the playlist, so it only ever counts the asks
         * since the set last read the list: two of those are the set insisting, and a cast that runs
         * for twenty-four minutes cannot add them up into a false alarm.
         */
        @Volatile
        var missed: Int = 0

        /** The range of segments the playlist has stopped naming but the files of which are still here. */
        private var pendingDelete: IntRange? = null

        /**
         * How much of the stream every closed segment adds up to, in microseconds.
         *
         * Kept apart from [durations] because that list is trimmed: the segments the set has played
         * are taken off its front, so summing it after the last sample would count only the window
         * still on disk - and the end of the episode is read from that sum.
         */
        @Volatile
        var totalUs: Long = 0L

        /**
         * Deletes the segments the set has played, keeping [keepMs] of them behind [playedMs].
         *
         * The producer copies the picture untouched, so a twenty-four minute 1080p episode is about
         * nine hundred megabytes: held, the folder grows to the whole episode and is still in cache
         * after the cast. A segment goes only once the set is [keepMs] past its end, so the window a
         * set re-reads after a small backward seek is still there.
         *
         * The playlist is rewritten with the window's first segment as its media sequence, which is
         * how a set is told the segments before it are gone rather than that they never existed.
         * Returns how many were deleted.
         */
        fun trimBehind(playedMs: Long, keepMs: Long): Int = synchronized(this) {
            val horizon = playedMs - keepMs
            if (horizon <= 0L || first >= ready) return 0
            var end = 0.0
            var last = first - 1
            var index = first
            while (index < ready) {
                val duration = durations.getOrNull(index - first) ?: break
                end += duration * 1000.0
                if (end > horizon) break
                last = index
                index += 1
            }
            if (last < first) return 0
            val oldFirst = first
            first = last + 1
            // The durations go with the window: they are indexed from the first segment still named,
            // and a list that kept the dropped ones would put every later duration on the wrong
            // segment.
            repeat(first - oldFirst) { if (durations.isNotEmpty()) durations.removeAt(0) }
            // The playlist stops naming them first, and only then do the files go. Deleting first
            // left the served playlist naming files that were already gone, and every set that asked
            // for one got a 404 it could do nothing about - a trim every few seconds, so the window
            // was hit over and over.
            writePlaylist(this, ready, finished = reachedEnd)
            // And what stopped being named a trim ago goes now: a set that fetched the previous
            // playlist a second before this one still holds those names.
            pendingDelete?.let { gone -> for (index in gone) runCatching { segment(index).delete() } }
            pendingDelete = oldFirst until first
            first - oldFirst
        }
    }

    private val counter = java.util.concurrent.atomic.AtomicInteger()

    /**
     * Starts the stream of [uri] at [startMs], with the sound at [level] per cent of the original.
     * Null when this file cannot be streamed this way - no picture, a picture a television will not
     * take, or a codec that would not start - and the caller then uses a copy.
     *
     * All of that is decided inside the coroutine, after this function used to have returned, so the
     * answer was always the same: a stream. The first segment is waited for here, and a stream that
     * failed before it is null, which is what the caller has always been told it would get.
     */
    suspend fun start(
        context: Context,
        uri: Uri,
        level: Int,
        startMs: Long,
        keep: File? = null,
        headers: Headers? = null,
    ): Live? = withContext(Dispatchers.IO) {
        val root = File(context.cacheDir, LIVE_ROOT).apply { mkdirs() }
        // The clock is in the name, not just a counter: a counter starts again at zero in every
        // process, so after a restart live-0 was reused with the last process's segments still in it,
        // and the relay would answer a segN.ts the new playlist never named.
        val dir = File(root, "live-${System.currentTimeMillis()}-${counter.getAndIncrement()}").apply { mkdirs() }
        // The folder of the stream the set is playing is left alone: it is still reading it while
        // this one is made, and a press of a new level must not take the segments out from under it -
        // that is what a set sees as a cast that disconnects and comes back. Every other folder goes,
        // so there are never more than these two on disk. [keep] is named by the owner of the stream
        // ([PhoneStream]) and it is the same field that says what the set is reading, so this sweep
        // cannot spare a folder nobody is playing and delete the one the set is on.
        root.listFiles()?.forEach { folder ->
            if (folder != keep && folder != dir) folder.deleteRecursively()
        }
        val live = Live(dir)
        // Written before the stream is published, so the address the set is given already answers
        // with a valid playlist that has no segments yet, instead of a 404 for the few seconds
        // before the first segment closes. A renderer told to play a 404 stops and does not retry.
        runCatching { writePlaylist(live, 0, finished = false) }
        live.job = scope.launch {
            var wroteEverything = false
            try {
                run(context, uri, level, startMs, live, headers)
                wroteEverything = true
            } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                live.failed = e.message.orEmpty()
                logcat(LogPriority.WARN, e) { "cast live: the stream stopped" }
            } finally {
                // The playlist says the stream is over, so a set that is still reading ends by itself.
                runCatching { writePlaylist(live, live.ready, finished = true) }
                // Nothing is recorded here: [Live.reachedEnd] is set by the producer the moment its
                // loop ends, which is the only place that knows the file was walked to its end. This
                // block runs on every way out, including a codec that died and a cast that was
                // stopped, and "the loop exited" is not "the episode ended".
                if (wroteEverything && live.failed != null) {
                    logcat(LogPriority.INFO) { "cast live: the stream finished but reported ${live.failed}" }
                }
            }
        }
        val deadline = System.currentTimeMillis() + FIRST_SEGMENT_TIMEOUT_MS
        while (live.ready < 1 && live.failed == null && System.currentTimeMillis() < deadline) {
            delay(SEGMENT_POLL_MS)
        }
        // A stream that has said why it stopped, before writing anything, is no stream at all.
        if (live.failed != null && live.ready < 1) {
            // A stream that never produced a segment is not the one the set is reading, so its folder
            // goes with it and nothing is left for a later sweep to protect.
            live.stop(deleteFiles = true)
            return@withContext null
        }
        return@withContext live
    }

    /**
     * Cuts the file into segments as it is played.
     *
     * A single MP4 that is still being written is no use to a set: an MP4 carries its index at the
     * end, so nothing plays until the file is closed. Each segment here is closed the moment it is
     * full, which gives it an index of its own, and the playlist names it at that moment - so the
     * set plays segment by segment while the rest is still being made.
     */
    private fun run(
        context: Context,
        uri: Uri,
        level: Int,
        startMs: Long,
        live: Live,
        headers: Headers?,
    ) {
        val startUs = startMs * 1000L
        val video = MediaExtractor()
        val audio = MediaExtractor()

        // Everything up to the loop can fail on a file this phone cannot stream, and an MKV with no
        // AVC picture is the ordinary case: the two extractors and the sound stage were opened
        // before the try that releases them, so each of those failures left two extractors and
        // their file descriptors open - and a codec when the decoder had already started. Casting
        // again leaked again, until Android's ~32 codec instances ran out and no cast of any kind
        // could start. They are opened and closed here instead.
        var sound: Sound? = null
        var encoderFormat: MediaFormat? = null
        var pictureFormat: MediaFormat? = null
        // The source's own headers, the same ones the copy path and the player use. Opened without
        // them, every source behind a referer or a cookie check failed this path - which is most
        // extension sources - and the cast fell back to the full copy this feature exists to avoid.
        val sourceHeaders: Map<String, String>? = headers
            ?.toMultimap()
            ?.mapValues { (_, values) -> values.firstOrNull().orEmpty() }
        // Where the stream really begins: the sync frame at or before the one that was asked for.
        // Held outside the try because the muxer and the bar both need it.
        var baseUs = startUs
        try {
            video.setDataSource(context, uri, sourceHeaders)
            audio.setDataSource(context, uri, sourceHeaders)

            val videoTrack = (0 until video.trackCount).firstOrNull { index ->
                video.getTrackFormat(index).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/")
            } ?: error("no picture track")
            val audioTrack = (0 until audio.trackCount).firstOrNull { index ->
                audio.getTrackFormat(index).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
            } ?: error("no sound track")

            val videoFormat = video.getTrackFormat(videoTrack)
            pictureFormat = videoFormat
            val audioFormat = audio.getTrackFormat(audioTrack)
            val videoMime = videoFormat.getString(MediaFormat.KEY_MIME).orEmpty()
            if (videoMime != MediaFormat.MIMETYPE_VIDEO_AVC) error("picture is $videoMime, not avc")

            video.selectTrack(videoTrack)
            video.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            audio.selectTrack(audioTrack)
            // The sound starts where the picture does, not where it was asked to: the picture can
            // only begin at a sync frame, which is earlier, so seeking the sound to the asked second
            // left up to a keyframe interval of silent picture after every cast, every seek and every
            // level press - and his sources often have five to ten second keyframe intervals.
            baseUs = video.sampleTime.takeIf { it >= 0L } ?: startUs
            audio.seekTo(baseUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            sound = Sound(audioFormat, level) { live.stopped }
            encoderFormat = sound.start(audio)
        } catch (e: Throwable) {
            runCatching { sound?.release() }
            runCatching { video.release() }
            runCatching { audio.release() }
            throw e
        }
        val gain = sound ?: error("the sound stage did not start")
        val soundFormat = encoderFormat ?: error("the encoder named no format")
        val videoFormat = pictureFormat ?: error("no picture format")
        // The second the stream really begins at: the sync frame at or before the one that was asked
        // for, which is where both extractors seeked to. Every reader adds this to a position in the
        // stream's own timeline, so it is the figure that has to be carried - the requested second
        // made the bar, the saved progress and the end test run up to a keyframe interval ahead, and
        // every level press rewind the picture by the same amount.
        live.startMs = baseUs / 1_000L
        live.startKnown = true

        val info = MediaCodec.BufferInfo()
        // A sample larger than the buffer makes readSampleData throw, and the throw ends the whole
        // live stream mid-episode: the cast drops back to a full copy and starts again. The track
        // says how large its largest sample can be, so the buffer is that size when it says it, and
        // the old 2 MB when it does not.
        val declared = videoFormat.takeIf { it.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE) }
            ?.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            ?: 0
        val buffer = java.nio.ByteBuffer.allocateDirect(maxOf(VIDEO_BUFFER_SIZE, declared))
        var pictureDone = false
        var soundDone = false

        var lastSoundUs = -1L
        var index = 0
        var segmentStartUs = 0L
        // Where the sound and the picture of the open segment have reached. The length of a segment
        // is not the constant the playlist used to claim: a segment is cut at the first keyframe at
        // or after three seconds, so a file whose keyframes are five seconds apart has five-second
        // segments, and a playlist that says three puts the set's whole timeline out by that much.
        var segmentLastUs = 0L
        var samplesInSegment = 0
        var muxer: TsSegment? = null

        fun openSegment() {
            // MPEG-TS, written by [TsSegment]. An HLS playlist is TS segments or fMP4 fragments with an
            // EXT-X-MAP init segment, and nothing else: MediaMuxer writes a whole MP4 per segment - its
            // index at the end, no init segment - which a set that demuxes segments as fMP4 cannot open
            // at all. The playlist below names these files .ts and declares no EXT-X-MAP, and TS is also
            // the one container the relay's own rebuild stage can take apart.
            muxer = TsSegment(live.segment(index), videoFormat, soundFormat)
            samplesInSegment = 0
            segmentLastUs = segmentStartUs
        }

        /**
         * Closes the open segment, which ends at [endUs] - the start of the next one, or one sample
         * past the last one written.
         *
         * The duration used to be the PTS of the last sample in the segment, which is that sample's
         * start, not its end: every segment was declared one frame short, about 1.4% of a three
         * second segment. The set's clock then ran slow against the content and seeks landed late -
         * twenty seconds out by the end of a twenty-four minute episode.
         */
        fun closeSegment(endUs: Long = -1L) {
            val target = muxer ?: return
            muxer = null
            // Closing flushes and closes the file: until this line the segment is not whole.
            runCatching { target.close() }
            if (samplesInSegment == 0) {
                live.segment(index).delete()
                return
            }
            val end = if (endUs > 0L) {
                endUs
            } else {
                // The last segment has no next one to end it: one sample past the last written, from
                // the spacing of the samples in this segment.
                val step = if (samplesInSegment > 1) {
                    (segmentLastUs - segmentStartUs) / (samplesInSegment - 1)
                } else {
                    0L
                }
                segmentLastUs + step
            }
            synchronized(live) {
                val duration = ((end - segmentStartUs) / 1_000_000.0).coerceAtLeast(0.001)
                live.durations += duration
                if (duration > live.maxDuration) live.maxDuration = duration
                live.totalUs += (end - segmentStartUs).coerceAtLeast(0L)
                index += 1
                live.ready = index
                writePlaylist(live, index, finished = false)
            }
        }

        /**
         * Writes one finished sound sample into the open segment, at its own time within it.
         *
         * A sample that belongs before the segment started is not written: the cut is made at a
         * picture keyframe, and the sound is deliberately held behind the picture, so the samples
         * between the two belong to the segment that is being closed - they are pumped there before
         * the cut (see below) rather than clamped to zero, which collapsed half a second of sound
         * onto one instant at every cut.
         */
        fun writeSound(sample: ByteArray, sampleInfo: MediaCodec.BufferInfo) {
            lastSoundUs = sampleInfo.presentationTimeUs
            if (muxer == null) openSegment()
            val relative = sampleInfo.presentationTimeUs - segmentStartUs
            if (relative >= 0L) {
                sampleInfo.presentationTimeUs = relative
                muxer?.writeAudio(sample, sampleInfo)
                samplesInSegment += 1
            }
            if (lastSoundUs > segmentLastUs) segmentLastUs = lastSoundUs
        }

        // Time the television has actually played, not wall clock: a pause stops the clock, so
        // resuming does not make the producer catch up in a burst either.
        var playedMs = 0L
        var lastTick = System.currentTimeMillis()
        var firstMediaUs = -1L
        // The loop ends only when the picture and the sound are both done, and the sound's «done»
        // needs the decoder's end-of-stream to reach the encoder. A stream that produces nothing and
        // is not waiting for the set is not going to finish: held open, this was two codecs and the
        // open segment for the life of the process, with no ENDLIST and no watched mark.
        var lastAdvanceAt = System.currentTimeMillis()
        var lastAdvanceUs = -1L

        try {
            while (!pictureDone || !soundDone) {
                // A cast stopped from the bar has nothing to write anywhere: the loops here are
                // blocking codec calls, so this flag is the only way out of them.
                if (live.stopped) throw kotlinx.coroutines.CancellationException("the cast was stopped")
                if (System.currentTimeMillis() - lastAdvanceAt > LIVE_STALL_TIMEOUT_MS) {
                    throw IllegalStateException("the live stream stopped advancing")
                }
                // The stream is made at the speed it is watched, not at the speed the phone can
                // encode: without this the rest of the episode was muxed into flash in the first
                // minutes, for a television reading three seconds ahead of the picture.
                val now = System.currentTimeMillis()
                if (firstMediaUs >= 0L) {
                    if (live.paused) {
                        // A pause is not a stall: the clock waits for him, not for a codec.
                        lastTick = now
                        lastAdvanceAt = now
                        Thread.sleep(PACE_SLEEP_MS)
                        continue
                    }
                    playedMs += now - lastTick
                    val produced = (segmentLastUs - firstMediaUs) / 1_000_000.0
                    // How far the set has really played, when it has said: the clock alone kept the
                    // producer writing at real time for a set that was reading nothing.
                    val played = if (live.playheadMs >= 0L) live.playheadMs else playedMs
                    if (produced > played / 1000.0 + LEAD_SECONDS) {
                        // Waiting for the set to read is not a stall either.
                        lastTick = now
                        lastAdvanceAt = now
                        Thread.sleep(PACE_SLEEP_MS)
                        continue
                    }
                }
                lastTick = now
                // The picture is written whenever it is not more than a lead ahead of the sound, so
                // the two stay interleaved and the set keeps them in step.
                val pictureFirst =
                    !pictureDone && (soundDone || video.sampleTime - baseUs <= lastSoundUs + AUDIO_LEAD_US)
                if (pictureFirst) {
                    val size = video.readSampleData(buffer, 0)
                    if (size < 0) {
                        pictureDone = true
                        continue
                    }
                    val pts = video.sampleTime - baseUs
                    val key = video.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                    // A segment starts on a key frame: a picture with no key frame before it is a
                    // segment a set will not draw.
                    if (muxer == null) openSegment()
                    if (key && samplesInSegment > 0 && pts - segmentStartUs >= SEGMENT_US) {
                        // The sound is up to AUDIO_LEAD_US behind the picture, so the samples that
                        // belong to the end of this segment have not been written yet. They are
                        // pumped here, into the segment they belong to, before the cut - the video
                        // sample in hand is already read and the extractor has not moved, so nothing
                        // is lost or reordered by doing this first.
                        var catchUp = 0
                        while (lastSoundUs < pts && !soundDone && catchUp < SOUND_CATCHUP_STEPS) {
                            if (live.stopped) throw kotlinx.coroutines.CancellationException("stopped")
                            soundDone = !gain.pump(baseUs, ::writeSound)
                            catchUp++
                        }
                        // The segment ends where the next one starts, so the playlist adds up to the
                        // length of the file instead of losing a frame per segment.
                        closeSegment(pts)
                        segmentStartUs = pts
                        openSegment()
                    }
                    info.set(
                        0,
                        size,
                        pts - segmentStartUs,
                        if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
                    )
                    buffer.position(0)
                    buffer.limit(size)
                    muxer?.writeVideo(buffer, info)
                    samplesInSegment += 1
                    if (pts > segmentLastUs) segmentLastUs = pts
                    video.advance()
                } else {
                    soundDone = !gain.pump(baseUs, ::writeSound)
                }
                // Where the media itself starts, which is what the lead is measured against: the
                // clock begins when the first segment has something in it, not when the codecs
                // were opened.
                if (firstMediaUs < 0L && samplesInSegment > 0) {
                    firstMediaUs = segmentStartUs
                    // The clock starts with the first sample, not with the codecs opening.
                    playedMs = 0L
                    lastTick = System.currentTimeMillis()
                }
                if (firstMediaUs >= 0L) {
                    live.writtenMs = ((segmentLastUs - firstMediaUs) / 1_000L).coerceAtLeast(0L)
                }
                // Anything actually produced is progress, whatever the codecs say about finishing.
                if (segmentLastUs != lastAdvanceUs) {
                    lastAdvanceUs = segmentLastUs
                    lastAdvanceAt = System.currentTimeMillis()
                }
            }
            // The loop ends only when the picture and the sound are both done: every sample of the
            // file has been read and written. That is the end of the episode, recorded before the
            // flush, so a failure while closing the last segment cannot turn it into a stream that
            // stopped early.
            live.reachedEnd = true
            live.finishedAtMs = System.currentTimeMillis()
            closeSegment()
            // The playlist's own total, so the published figure includes the last frame: the loop's
            // last write came from the last sample's start, one frame short of where the segment
            // closes, and this is the number the cast's end test reads.
            live.writtenMs = (live.totalUs / 1_000L).coerceAtLeast(0L)
        } finally {
            runCatching { muxer?.close() }
            muxer = null
            runCatching { gain.release() }
            runCatching { video.release() }
            runCatching { audio.release() }
        }
        logcat(LogPriority.INFO) {
            "cast live: hls with ${live.ready} segments at level $level% from ${startMs}ms"
        }
    }

    /**
     * Writes the playlist the set reads. It is written beside the real one and moved over it, so a
     * set that asks while it is being written gets the last whole playlist instead of half of one.
     */
    private fun writePlaylist(live: Live, segments: Int, finished: Boolean) = synchronized(live) {
        // The playlist now describes the segments that were written rather than the three seconds
        // they were aimed at. TARGETDURATION is the longest of them rounded up, because a set uses
        // it to size its buffer and a number smaller than a segment it is handed makes it fetch the
        // next one before it is there.
        //
        // The window moves: [Live.trimBehind] takes the played segments off the front of both the
        // durations and the file list, so this is written under the stream's own lock and starts at
        // the first segment still on disk, which is also the media sequence a set counts from.
        val first = live.first
        val durations = live.durations
        // The longest segment ever written, not the longest still on disk: a set sizes its buffer
        // from this, and a number that shrank as the window moved would make it fetch the next
        // segment before it was there.
        val target = Math.ceil(live.maxDuration).toInt().coerceAtLeast(SEGMENT_SECONDS)
        val text = buildString {
            append("#EXTM3U\n")
            append("#EXT-X-VERSION:3\n")
            append("#EXT-X-TARGETDURATION:").append(target).append('\n')
            append("#EXT-X-MEDIA-SEQUENCE:").append(first).append('\n')
            // No PLAYLIST-TYPE at all, which is the plain sliding-window form. EVENT says the list only
            // grows, and this one does not: trimBehind takes the played segments off the front and
            // advances the media sequence. A set that believed EVENT read the list once and never
            // again, so five minutes in the segment it wanted had been trimmed, it asked twice, the
            // 404 counter tripped and the recovery put the set back on the source link at 100% - the
            // level turning itself off mid-episode with nothing said. A list that slides is a list a
            // set has to re-read.
            for (i in first until segments) {
                val duration = durations.getOrNull(i - first) ?: SEGMENT_SECONDS.toDouble()
                append("#EXTINF:")
                append(String.format(java.util.Locale.US, "%.3f", duration))
                append(",\n")
                append("seg").append(i).append(".ts\n")
            }
            if (finished) append("#EXT-X-ENDLIST\n")
        }
        runCatching {
            val temp = File(live.dir, "$PLAYLIST.tmp")
            temp.writeText(text)
            if (!temp.renameTo(live.playlist)) {
                live.playlist.writeText(text)
                temp.delete()
            }
        }
    }

    /**
     * The sound of one file: decoded, multiplied by the level and encoded again, a block at a time.
     * [pump] moves as much of it forward as it can and hands every finished sample to the muxer; it
     * answers false once the file's sound is done.
     */
    private class Sound(
        private val format: MediaFormat,
        level: Int,
        /** True once the cast has been stopped, so a blocked loop can give up. */
        private val isStopped: () -> Boolean = { false },
    ) {
        private val gain = level.coerceIn(1, 100) / 100f
        private var decoder: MediaCodec? = null
        private var encoder: MediaCodec? = null
        private val info = MediaCodec.BufferInfo()

        /**
         * The encoder's own description, kept apart from [info].
         *
         * [feed] drains the encoder from inside the decoder's own handling when the encoder is full,
         * so with one object the encoder overwrote the flags the decoder's end-of-stream is read
         * from. Missed, the sound never reported itself done and the producer loop had no exit but
         * the user cancelling the cast.
         */
        private val encInfo = MediaCodec.BufferInfo()
        private var inputDone = false

        /** Set when the decoder's own output carried the end of the file. */
        private var decoderDone = false

        /** Set once the encoder has been told the sound ended. */
        private var encoderEosQueued = false
        private var outputDone = false
        private var lastWrittenUs = -1L
        private var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

        /** What the decoder answers with, which is what the encoder is built at. */
        private var outputRate = 0
        private var outputChannels = 0
        private var bitrate = DEFAULT_BITRATE

        /** Runs the encoder until it names its format, which the muxer has to be told before it starts. */
        fun start(extractor: MediaExtractor): MediaFormat {
            source = extractor
            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            val decode = MediaCodec.createDecoderByType(mime)
            decoder = decode
            // The gain is arithmetic on 16-bit samples, so the decoder is told to answer in 16-bit
            // rather than being left to choose: a decoder returning float samples would be read as
            // integers and the television would get noise on time instead of sound.
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            decode.configure(format, null, null, 0)
            decode.start()

            bitrate = (format.getIntOrZero(MediaFormat.KEY_BIT_RATE).takeIf { it > 0 } ?: DEFAULT_BITRATE)
                .coerceAtMost(MAX_BITRATE)

            // The encoder is not built here. It is built from what the decoder answers, because an
            // HE-AAC stream names half its real rate in the container and the decoder then hands back
            // twice the samples per frame at twice the rate: built from the header, the encoder took
            // those samples at the wrong rate and the set played the sound at half speed with the
            // timeline intact. It is the same fault the segment stage had, in the path a single file
            // takes - and it was fixed there and not carried here.
            //
            // A few frames of sound are run through before the muxer starts, so its own format is
            // known: it is the encoder that decides the sample rate and the profile of the output.
            // Bounded, not open: a track that yields no samples never gives the encoder an input, so
            // it never names its format, and this loop would wait for ever. The callers have their
            // own deadlines, but a stage that cannot finish should say so itself.
            val formatDeadline = System.currentTimeMillis() + FORMAT_TIMEOUT_MS
            while (true) {
                if (isStopped()) throw kotlinx.coroutines.CancellationException("the cast was stopped")
                if (System.currentTimeMillis() > formatDeadline) {
                    error("the encoder named no format in ${FORMAT_TIMEOUT_MS / 1000}s")
                }
                // The decoder's first answer builds the encoder, so there is one to drain after it.
                pumpDecoder(extractor)
                val encode = encoder ?: continue
                val index = encode.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    return encode.outputFormat
                }
                if (index >= 0) encode.releaseOutputBuffer(index, false)
            }
        }

        /**
         * Builds the encoder at the rate and the channels the decoder actually answers with.
         *
         * The first answer builds it, and that answer always comes before any output buffer does, so
         * no sample is ever fed to an encoder that does not exist yet. A later answer that names a
         * different rate means the stream changed shape under the timeline already written: that file
         * goes out untouched rather than resampled, which is the caller's own fallback to the copy.
         */
        private fun configureEncoder(output: MediaFormat?) {
            val answer = output ?: return
            val rate = answer.getIntOrZero(MediaFormat.KEY_SAMPLE_RATE)
            if (rate <= 0) return
            val channelCount = answer.getIntOrZero(MediaFormat.KEY_CHANNEL_COUNT).takeIf { it > 0 } ?: 2
            if (encoder != null) {
                if (rate != outputRate || channelCount != outputChannels) {
                    error("the decoder's output changed rate mid-stream")
                }
                return
            }
            val encode = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder = encode
            encode.configure(
                MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channelCount).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
                    setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                },
                null,
                null,
                MediaCodec.CONFIGURE_FLAG_ENCODE,
            )
            encode.start()
            outputRate = rate
            outputChannels = channelCount
        }

        /** Feeds the decoder from the file and hands its output to the encoder. */
        private fun pumpDecoder(extractor: MediaExtractor) {
            val decode = decoder ?: return
            // Not gated on the encoder: this call is what builds one. The decoder's first answer -
            // its output format - is what creates the encoder, and it only ever arrives from here, so
            // waiting for an encoder before pumping waited for ever. That is why the level never
            // worked on a single file or on a downloaded episode: the bar said PREPARING with a core
            // spinning for the whole deadline, then «مش قادر أقللها», and the sound never moved.
            // feed() is quiet while there is no encoder, and no decoded frame arrives before the
            // format answer that builds it.
            if (!inputDone) {
                val input = decode.dequeueInputBuffer(CODEC_TIMEOUT_US)
                if (input >= 0) {
                    val target = decode.getInputBuffer(input)
                    val size = if (target == null) -1 else extractor.readSampleData(target, 0)
                    if (size < 0) {
                        decode.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        decode.queueInputBuffer(input, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            var index = decode.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)
            while (index != MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    // The decoder's own answer, not the request: a decoder that ignores the request
                    // for 16 bit answers in float, and float bytes read as shorts are noise at the
                    // right time. Float is converted below; anything else stops the stream rather
                    // than being sent to the set.
                    configureEncoder(decode.outputFormat)
                    pcmEncoding = pcmEncodingOf(decode.outputFormat)
                    if (pcmEncoding != AudioFormat.ENCODING_PCM_16BIT &&
                        pcmEncoding != AudioFormat.ENCODING_PCM_FLOAT
                    ) {
                        throw IllegalStateException("the decoder answered in PCM encoding $pcmEncoding")
                    }
                    index = decode.dequeueOutputBuffer(info, 0)
                    continue
                }
                if (index < 0) {
                    index = decode.dequeueOutputBuffer(info, 0)
                    continue
                }
                val pcm = decode.getOutputBuffer(index)
                if (pcm != null && info.size > 0) {
                    pcm.position(info.offset)
                    pcm.limit(info.offset + info.size)
                    val raw = ByteArray(info.size)
                    pcm.get(raw)
                    val samples = if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                        floatsToSixteenBit(raw)
                    } else {
                        raw
                    }
                    multiply(samples)
                    feed(samples, info.presentationTimeUs)
                }
                decode.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                    decoderDone = true
                    break
                }
                index = decode.dequeueOutputBuffer(info, 0)
            }
        }

        /**
         * Writes what the encoder finished while its input buffers were being waited for.
         *
         * In order, and before anything newer: they are the same samples the encoder would have
         * handed over itself.
         */
        private fun flushDrained(baseUs: Long, write: (ByteArray, MediaCodec.BufferInfo) -> Unit) {
            while (drained.isNotEmpty()) {
                val (sample, queued) = drained.removeFirst()
                val pts = (queued.presentationTimeUs - baseUs).coerceAtLeast(lastWrittenUs + 1)
                lastWrittenUs = pts
                write(
                    sample,
                    MediaCodec.BufferInfo().apply {
                        set(0, sample.size, pts, queued.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    },
                )
            }
        }

        /**
         * Tells the encoder that the sound has ended, once the decoder has said so.
         *
         * Nothing ever did. The decoder's end-of-stream stopped [pumpDecoder], the encoder was never
         * told, and its own end-of-stream - the only thing that sets [outputDone] - never arrived.
         * [pump] then answered "there is more" for ever, so the producer loop never ended: no
         * #EXT-X-ENDLIST, no watched mark, no next episode, and two codecs held for the whole cast.
         * False when no input buffer was free; the next pump tries again.
         */
        private fun finishEncoder(): Boolean {
            if (encoderEosQueued) return true
            val encode = encoder ?: return true
            val input = encode.dequeueInputBuffer(CODEC_TIMEOUT_US)
            if (input < 0) {
                drainEncoder()
                return false
            }
            encode.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            encoderEosQueued = true
            return true
        }

        /** Moves the sound forward and hands finished samples over. False when there is no more. */
        fun pump(baseUs: Long, write: (ByteArray, MediaCodec.BufferInfo) -> Unit): Boolean {
            flushDrained(baseUs, write)
            val extractor = source ?: return false
            pumpDecoder(extractor)
            val encode = encoder ?: return false
            var index = encode.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)
            while (index >= 0) {
                val buffer = encode.getOutputBuffer(index)
                if (buffer != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val sample = ByteArray(info.size)
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    buffer.get(sample)
                    val pts = (info.presentationTimeUs - baseUs).coerceAtLeast(lastWrittenUs + 1)
                    lastWrittenUs = pts
                    write(
                        sample,
                        MediaCodec.BufferInfo().apply {
                            set(
                                0,
                                sample.size,
                                pts,
                                if (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) {
                                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                                } else {
                                    0
                                },
                            )
                        },
                    )
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                encode.releaseOutputBuffer(index, false)
                index = encode.dequeueOutputBuffer(info, 0)
            }
            // The decoder has delivered its end: the encoder is told, and what it still holds -
            // including its own end-of-stream - is taken and written before the answer is given, so
            // the last samples are not lost when the answer becomes "no more".
            if (inputDone && decoderDone && !encoderEosQueued) finishEncoder()
            drainEncoder()
            flushDrained(baseUs, write)
            return !(inputDone && decoderDone && outputDone)
        }

        /** The file the sound is read from, handed over by [start]. */
        var source: MediaExtractor? = null

        /**
         * The decoder's float samples as 16 bit bytes. Float is what a decoder sends when it ignores
         * the request for 16 bit, and reading those bytes as shorts is what puts noise on the set.
         */
        private fun floatsToSixteenBit(source: ByteArray): ByteArray {
            val floats = ByteBuffer.wrap(source).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val out = ByteBuffer.allocate(floats.limit() * 2).order(ByteOrder.nativeOrder())
            val shorts = out.asShortBuffer()
            for (i in 0 until floats.limit()) {
                shorts.put(i, (floats.get(i) * 32767f).toInt().coerceIn(-32768, 32767).toShort())
            }
            return out.array()
        }

        /** The level, applied to 16 bit samples with clipping instead of wrapping. */
        private fun multiply(samples: ByteArray) {
            if (gain >= 1f) return
            var i = 0
            while (i + 1 < samples.size) {
                val value = ((samples[i + 1].toInt() shl 8) or (samples[i].toInt() and 0xFF)).toShort().toInt()
                val scaled = (value * gain).toInt().coerceIn(-32768, 32767)
                samples[i] = (scaled and 0xFF).toByte()
                samples[i + 1] = ((scaled shr 8) and 0xFF).toByte()
                i += 2
            }
        }

        /**
         * Encoder output taken while waiting for an input buffer, waiting to be written.
         *
         * The muxer is only written from [pump], so what is drained here is queued and written at
         * the top of the next [pump]: the point of draining is to free an input buffer, not to write.
         */
        private val drained = ArrayDeque<Pair<ByteArray, MediaCodec.BufferInfo>>()

        /** Takes whatever the encoder has finished, so its buffers can be used again. */
        private fun drainEncoder() {
            val encode = encoder ?: return
            var index = encode.dequeueOutputBuffer(encInfo, 0)
            while (index >= 0) {
                val buffer = encode.getOutputBuffer(index)
                if (buffer != null &&
                    encInfo.size > 0 &&
                    encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                ) {
                    val sample = ByteArray(encInfo.size)
                    buffer.position(encInfo.offset)
                    buffer.limit(encInfo.offset + encInfo.size)
                    buffer.get(sample)
                    drained.addLast(
                        sample to MediaCodec.BufferInfo().apply {
                            set(0, sample.size, encInfo.presentationTimeUs, encInfo.flags)
                        },
                    )
                }
                if (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                encode.releaseOutputBuffer(index, false)
                index = encode.dequeueOutputBuffer(encInfo, 0)
            }
        }

        /**
         * Hands PCM to the encoder, waiting for a buffer when the codec is busy.
         *
         * The wait drains the encoder's own output, the way [feedEncoderWith] does for the copy path
         * and for the same reason: an encoder whose output buffers are all full cannot free an input
         * buffer, so waiting without draining is a stall that never ends. It also gives up: a stall
         * that outlasts [FEED_STALL_MS] or a cast that has been stopped ends the stream instead of
         * holding the codec and a core for the rest of the episode.
         */
        private fun feed(samples: ByteArray, presentationTimeUs: Long) {
            val encode = encoder ?: return
            var offset = 0
            var waitingSince = 0L
            while (offset < samples.size) {
                if (isStopped()) throw kotlinx.coroutines.CancellationException("the cast was stopped")
                val input = encode.dequeueInputBuffer(CODEC_TIMEOUT_US)
                if (input < 0) {
                    drainEncoder()
                    val now = System.currentTimeMillis()
                    if (waitingSince == 0L) waitingSince = now
                    if (now - waitingSince > FEED_STALL_MS) {
                        error("the encoder stopped taking sound")
                    }
                    continue
                }
                waitingSince = 0L
                val buffer = encode.getInputBuffer(input) ?: return
                buffer.clear()
                val size = minOf(buffer.remaining(), samples.size - offset)
                if (size <= 0) return
                buffer.put(samples, offset, size)
                encode.queueInputBuffer(input, 0, size, presentationTimeUs, 0)
                offset += size
            }
        }

        fun release() {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
        }
    }

    private fun MediaFormat.getIntOrZero(key: String): Int =
        if (containsKey(key)) getInteger(key) else 0
}

/**
 * The PCM encoding a decoder actually reports, or 16 bit when it says nothing.
 *
 * Asking for 16 bit in the configure format is a request, not a guarantee: a decoder is free to
 * answer in float, and float bytes read as shorts are noise at the right time.
 */
