package eu.kanade.tachiyomi.ui.player.cast.dlna

import android.content.Context
import android.net.Uri
import eu.kanade.tachiyomi.animesource.model.Video
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.io.File

/**
 * The one owner of the stream this phone makes for the set.
 *
 * That stream's lifetime used to be spread over three files. [DlnaSession] held the stream, the link
 * the set was given for it, the second it started at, the level it was made at and whether the last
 * switch was refused; [LiveCastGain] held the folder a sweep must not delete; CastController read all
 * of it through the session. Every fix then moved the defect into the field the fix did not touch: a
 * folder was protected by one field and deleted on behalf of another, a position was shifted by a
 * second nobody had reset, and a level was reported by a number nothing had applied.
 *
 * Here the stream is one object with one truth per question: what the set is playing ([current]),
 * what is being made for it ([building]), the level that is really in the sound ([level]), and
 * whether the last switch was refused ([refused]). A folder can only be kept by the owner naming the
 * stream that is playing, so the field that protects a folder and the field that says what the set is
 * reading cannot disagree - they are the same field.
 *
 * Nothing outside may stop, delete or replace a stream: the transitions below are the only way in,
 * and each of them is called under [locked] - the same lock a press holds from its first byte to the
 * bar, so a seek, a press, a recovery and the end of the cast cannot drive the set at the same time.
 *
 * Every transition does its file work on IO. A stream's folder can hold a whole episode, and the
 * callers are on the main thread.
 */
class PhoneStream(
    private val context: Context,
    private val relay: () -> DlnaRelay?,
) {

    /** A stream the set is playing: the folder it reads, the link it was given, and where it starts. */
    private class Stream(
        val live: LiveCastGain.Live,
        val url: String,
        /** The second that was asked for, used until the producer has read its first sample. */
        val requestedStartMs: Long,
    ) {
        /**
         * The second of the episode this stream really begins at.
         *
         * The producer seeks to the sync frame at or before the requested second, so the stream starts
         * there and not at the second asked for: everything that maps a position in the stream to a
         * position in the episode adds this, and adding the requested one put the bar, the saved
         * progress and the end test up to a keyframe interval ahead of the picture.
         */
        val startMs: Long get() = if (live.startKnown) live.startMs else requestedStartMs
    }

    /** A stream that has been made and not yet given to the set, so it can still be dropped whole. */
    class Building internal constructor(
        val live: LiveCastGain.Live,
        val url: String,
        val level: Int,
        val positionMs: Long,
    )

    /**
     * One thing at a time on this stream.
     *
     * He taps twice precisely because a first press looks dead, and two presses running together
     * made two streams at once. Everything that touches the stream, the folder or the set's link
     * takes this lock, so a second press waits for the first and then answers itself - usually by
     * finding the level it asked for already playing.
     */
    private val press = Mutex()

    /** What the set is playing right now, if it is playing a stream this phone made. */
    @Volatile
    private var current: Stream? = null

    /** What is being made right now, if anything. */
    @Volatile
    private var building: Building? = null

    /** The level asked for on the roads that move the set's own volume, or 100. */
    @Volatile
    private var requested: Int = 100

    /** True when the last switch was refused and the set is back on its own link at 100%. */
    @Volatile
    private var refused: Boolean = false

    /**
     * Runs [block] with the one press held.
     *
     * The whole of a press is one block: deciding what to do, making the stream, moving the set onto
     * it, and putting the set back when it will not play. Split any part of that out and the parts
     * run against each other, which is exactly what a second press and a poll-driven recovery did.
     */
    suspend fun <T> locked(block: suspend () -> T): T = press.withLock { block() }

    /** True while the set is playing a stream this phone is making as it plays. */
    val streaming: Boolean get() = current != null

    /** The link the set was given for the stream it is playing, so it can be handed back to it. */
    val url: String? get() = current?.url

    /** The level that is really in the sound the set is playing. The bar reads this and nothing else. */
    val level: Int get() = requested

    /**
     * Which stream this is, counted from the session's first.
     *
     * A new stream is a new producer, and a figure read off it says nothing about the one before: the
     * poll compares "how much has been written" to its own last reading, and without this a stream
     * that starts on a segment boundary could inherit the previous one's answer and look stalled at
     * once.
     */
    @Volatile
    var generation: Int = 0
        private set

    /** The second of the episode the stream playing now starts at; 0 when there is no stream. */
    val startMs: Long get() = current?.startMs ?: 0L

    /** How much of the episode the producer has written, in the episode's own timeline. */
    val writtenMs: Long get() = current?.let { it.startMs + it.live.writtenMs } ?: 0L

    /**
     * How much the producer itself has written, in the stream's own timeline.
     *
     * Zero until the first sample, and it only moves when the producer is producing: it is what says
     * a stream has stopped advancing, whatever the set reports about its own transport.
     */
    val producedMs: Long get() = current?.live?.writtenMs ?: 0L

    /** How many times the set has asked for a segment the stream no longer has. */
    val missedSegments: Int get() = current?.live?.missed ?: 0

    /** True once the stream playing now has written its last segment and closed the playlist. */
    val finished: Boolean get() = current?.live?.settled() == true

    /** True once the producer of the stream playing now has read every sample of the file. */
    val producerDone: Boolean get() = current?.live?.reachedEnd == true

    /** True when the stream playing now died before the end of the episode. */
    val failedBeforeEnd: Boolean get() = current?.live?.let { it.failed != null && !it.reachedEnd } == true

    /** True when the last switch was refused: the set is on its own link, and the level is not on. */
    val wasRefused: Boolean get() = refused

    /**
     * When the producer was last told to run again, or 0 if it never was.
     *
     * Stamped by the owner of the stream, wherever the resume came from - the poll, the bar, the
     * notification or the player. A reader uses it to start its own clock again, so a pause it never
     * saw the start of cannot be counted as time the producer was stuck.
     */
    @Volatile
    var resumedAt: Long = 0L
        private set

    /**
     * Says whether the set is playing, so the stream being made produces only while it is read.
     *
     * A pause pressed on the television's own remote never comes through this app, and a producer
     * that kept writing through it filled the cache for a set that was not reading.
     */
    fun notePlaying(playing: Boolean) {
        current?.live?.paused = !playing
        if (playing) resumedAt = System.currentTimeMillis()
    }

    /**
     * True when the set would not say the level it holds.
     *
     * A read that failed is not a refusal and it is not a level: nothing was written and the set
     * never said where it is, so the bar has no number to put there and says it does not know instead
     * of showing 100% over a television that is still quiet.
     */
    var levelUnknown: Boolean = false
        private set

    /** The set did not answer its own level, so the bar has nothing honest to show. */
    fun noteLevelUnknown() {
        levelUnknown = true
    }

    /** The level asked for on a road that moves the set's own volume, which is where it is applied. */
    fun setRequested(level: Int) {
        requested = level.coerceIn(1, 100)
        levelUnknown = false
    }

    /**
     * How far into the stream the set has played, in the stream's own timeline.
     *
     * The producer paces itself against this, not against the wall clock: a set that says it is
     * playing over a picture that is not moving reads nothing, and a producer on the clock alone then
     * writes the whole rest of the episode into cache for nobody.
     */
    fun notePlayhead(ms: Long) {
        current?.live?.playheadMs = ms
    }

    /** The level goes back to 100% on the set's own link, and the bar says why. */
    fun refuse() {
        requested = 100
        refused = true
        levelUnknown = false
    }

    /**
     * The level is in the sound again.
     *
     * A press that worked clears a refusal from an earlier one: without this the refusal outlived the
     * road it came from - only a commit or a clear ever reset it - and the bar went on saying "cannot
     * be turned down" beside a level that was really applied.
     */
    fun accept() {
        refused = false
        levelUnknown = false
    }

    /**
     * Makes a stream at [level] from [positionMs], leaving what the set is playing untouched.
     *
     * Null when no stream could be made: the file has no picture a television will take, a codec
     * would not start, or the relay has nowhere to serve it from. The caller then leaves the set
     * exactly as it is, which is the whole point of building beside the stream that is playing
     * instead of stopping it first.
     *
     * The folder of the stream the set is playing is named here, as [keep], and it is the only folder
     * the sweep in [LiveCastGain.start] spares. It is the same field that says what the set is
     * reading, so a sweep can never protect a dead folder and delete the live one.
     */
    suspend fun build(video: Video, level: Int, positionMs: Long): Building? {
        val server = relay() ?: return null
        val live = LiveCastGain.start(
            context = context,
            uri = Uri.parse(video.videoUrl),
            level = level,
            startMs = positionMs,
            keep = current?.live?.dir,
            headers = video.headers,
        ) ?: return null
        val url = server.publishLive(live) ?: run {
            stopNow(live)
            return null
        }
        // Nothing is said to the set until the stream has something behind it: the set used to be
        // handed the address the moment it was published, and for the first seconds the relay
        // answered "not ready" - a renderer told to play that stops, does not retry, and the cast
        // died on the television. [LiveCastGain.start] has already given it eight seconds, so this is
        // a check and not a second wait: a stream with no segment at all is not shown to anybody.
        if (live.ready < 1) {
            logcat(LogPriority.INFO) { "cast gain: the stream did not start, the set keeps what it was playing" }
            stopNow(live)
            server.forgetLive(url)
            return null
        }
        val built = Building(live, url, level, positionMs)
        building = built
        return built
    }

    /**
     * Says the set is playing [built] now, and lets go of the stream it was playing before.
     *
     * The old stream is stopped here, after the set has been moved: stopping it first took its
     * segments out from under a set that was still reading them, which is what a set shows as a cast
     * that disconnects and comes back. Its folder goes with it, on IO.
     */
    suspend fun commit(built: Building) {
        val previous = current
        current = Stream(built.live, built.url, built.positionMs)
        building = null
        requested = built.level
        refused = false
        generation += 1
        if (previous != null && previous.live !== built.live) {
            withContext(NonCancellable + Dispatchers.IO) { previous.live.stop(deleteFiles = true) }
            relay()?.forgetLive(previous.url)
        }
        logcat(LogPriority.INFO) {
            "cast gain: the set is playing the stream from ${built.positionMs}ms at ${built.level}%"
        }
    }

    /** Drops the stream that was being made: the set never took it, so nothing of it is kept. */
    suspend fun abandon() {
        val built = building ?: return
        building = null
        stopNow(built.live)
        relay()?.forgetLive(built.url)
    }

    /**
     * Drops everything: what was being made and what the set is playing.
     *
     * Called when the level goes back to 100%, when the cast ends, and when the set had to be put
     * back on its own link. The stream the set was playing is stopped with its folder, because the
     * set is no longer reading it and nothing else will.
     */
    suspend fun clear() {
        abandon()
        val played = current
        current = null
        requested = 100
        refused = false
        withContext(NonCancellable + Dispatchers.IO) {
            played?.live?.stop(deleteFiles = true)
            played?.let { relay()?.forgetLive(it.url) }
            // Anything still published is a stream nobody named - a publish that failed after the
            // map was written - and it must not keep encoding for a set that is gone.
            relay()?.stopLive()
        }
    }

    /**
     * Deletes every stream folder there is, played or not.
     *
     * For the end of a cast: the folders of a process that was killed are only swept by the next
     * live start, and a cast that never makes another stream would leave the whole episode it wrote
     * in cache for good.
     */
    suspend fun purge() {
        withContext(NonCancellable + Dispatchers.IO) {
            runCatching { File(context.cacheDir, LIVE_ROOT).deleteRecursively() }
        }
    }

    /**
     * Deletes the segments the set has already played, so a cast does not keep the whole episode.
     *
     * The producer copies the picture untouched, so a twenty-four minute 1080p episode is about nine
     * hundred megabytes of cache - and two of those exist across an episode change. A segment is only
     * dropped once the set is [KEEP_BEHIND_MS] past the end of it, which leaves the window a set
     * re-reads after a small backward seek.
     *
     * Not under [locked]: it is called from the poll that reads the set's position, which also runs
     * while a press holds the lock, and it touches only the stream that is playing - never the one
     * being made - so it cannot race a switch into a wrong folder.
     */
    suspend fun trimPlayedSegments(playheadMs: Long) {
        val played = current ?: return
        withContext(Dispatchers.IO) {
            played.live.trimBehind(playheadMs - played.startMs, KEEP_BEHIND_MS)
        }
    }

    /** Stops a stream this object never took, on IO, with its folder. */
    private suspend fun stopNow(live: LiveCastGain.Live) {
        // NonCancellable: this is the cleanup of a press that may itself have been cancelled, and a
        // stream nobody stops keeps two codecs and a folder for the rest of the cast.
        withContext(NonCancellable + Dispatchers.IO) { live.stop(deleteFiles = true) }
    }
}

/** The folder every stream of this phone is written into, under the app's cache. */
internal const val LIVE_ROOT = "cast-live"

/** How much of the stream is kept behind the set before its segments are deleted.
 *
 * Five minutes, because a real television does more than play: he pauses it, he winds it back a
 * little on the set's own remote, and a set that buffers re-reads a segment it already had. At three
 * seconds a segment that is a hundred of them, about a hundred and ninety megabytes of picture at a
 * 1080p source bitrate - a fine ceiling for the phone, and enough that nothing a person does with a
 * pause button falls off the back of the window. It is still what stops a cast from keeping the
 * whole re-encoded episode (about nine hundred megabytes) in cache and leaving it there.
 */
private const val KEEP_BEHIND_MS = 300_000L
