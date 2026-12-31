package eu.kanade.tachiyomi.ui.player.cast.dlna

import android.content.Context
import android.net.Uri
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.ui.player.declaredMimeType
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import logcat.LogPriority
import okhttp3.Headers
import okhttp3.OkHttpClient
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.feature.service.FeaturePreferences
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow

/**
 * A set's volume under its own volume steps: the floor it states for its volume, and the range of
 * the dB volume that sits under it, both in the set's own units (the dB one in 1/256 dB).
 */
data class DlnaVolumeSupport(val floor: Int, val dbMin: Int, val dbMax: Int)

/**
 * One episode on one DLNA TV: the stream handed to the set, and everything the bar asks it.
 *
 * A link the set can fetch itself is sent as it is. A link that needs the app's own headers goes
 * through [DlnaRelay], so the TV never receives a link it would fail on.
 */
class DlnaSession(
    private val context: Context,
    val device: DlnaDevice,
    private val client: OkHttpClient,
) {

    private val renderer = DlnaRenderer(device, client)
    private var relay: DlnaRelay? = null
    private var lastVolume: Float? = null
    private var lastMuted: Boolean? = null

    /** Where a copy of a single-file stream is worked on, and which copy the set is playing. */
    private val copyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var copyJob: Job? = null
    private var servedCopy: File? = null

    /** Set once the session is closed: nothing new is started on the copy scope after that. */
    @Volatile
    private var closed = false

    /**
     * The stream this phone makes for the set: the one owner of its lifetime.
     *
     * The link the set was given, the second it starts at, the level that is in its sound, the folder
     * it writes to and whether the last switch was refused all live in that one object. Held here as
     * separate fields, each fix moved the defect into the field the fix did not touch.
     */
    private val phone = PhoneStream(context) { relay }

    /**
     * The last position the set gave, for the moments it gives none.
     *
     * A set that does not report RelTime answers nothing, and the switches below used to fall back
     * to zero: lowering the volume on such a set restarted the episode from the beginning.
     */
    private var lastReportedMs: Long = 0L
    private var pendingSeekMs: Long? = null

    /**
     * True when the set is paused by him, on its own remote or from the bar.
     *
     * A switch hands the set another link and starts it with play, so without this a press on the
     * level resumed an episode he had paused. Only a set that answers PAUSED counts: one that is
     * loading, or has no media, answers something else and that is not a pause he made.
     */
    @Volatile
    private var pausedOnSet = false

    /** The link the set was given before this phone started making one, so it can be put back. */
    private var originalUrl: String? = null
    private var originalMime: String? = null
    private var originalLength: Long? = null

    /** True when he paused the cast, from the bar or on the set's own remote. */
    val pausedByUser: Boolean get() = pausedOnSet

    /** True while a press is being worked on and nothing has been said to the set yet. */
    @Volatile
    private var preparingGain: Boolean = false

    /**
     * Which press is the newest, so the ones behind it can step aside.
     *
     * Counted from the bar's own thread, which is the only place a press is made; read from the press
     * coroutine, which is why it is volatile.
     */
    @Volatile
    private var pressTicket: Int = 0

    /**
     * True while the set is being moved onto a copy. Its answers in that moment are about a link
     * that is not playing yet - a zero position, a length read before the file is open - so the
     * bar keeps the numbers it has until the copy is playing.
     */
    @Volatile
    var switching: Boolean = false
        private set
    private var currentTitle: String = ""
    private var currentVideo: Video? = null

    /**
     * Which episode this session is on.
     *
     * Part of the name of every copy this phone makes: the address a source signs is not an identity
     * - two episodes can share the same cleaned address - and a copy made for one was handed to the
     * set for the other.
     */
    private var currentEpisodeId: Long = 0L

    /** What the set said about the volume under its own floor, once it has answered. */
    private var support: DlnaVolumeSupport? = null

    /** How many times the set has been asked, so a set that never answers is not asked for ever. */
    private var supportAsks = 0

    val deviceName: String get() = device.friendlyName

    /** Why the last start failed, in the set's own words where it gave any. Null when it went out. */
    var lastFailure: String? = null

    /**
     * True when the set never said it was playing within the wait, rather than refusing the link.
     *
     * A slow set that is still loading answered nothing, and reporting that as a refusal put «رفض
     * التلفزيون» on a television that had not refused anything.
     */
    @Volatile
    var lastFailureTimedOut: Boolean = false
        private set

    /** True when the last failure was this phone's, false when it was the set refusing. */
    var lastFailureIsLocal: Boolean = false
        private set

    /** Hands [video] to the TV and starts it. False when the set refused the stream. */
    suspend fun start(video: Video, title: String, startMs: Long, episodeId: Long): Boolean =
        phone.locked { startLocked(video, title, startMs, episodeId) }

    private suspend fun startLocked(video: Video, title: String, startMs: Long, episodeId: Long): Boolean {
        // A closed session is not a set any more: its relay is null, so streamUrl would build a new
        // one, and the TV would be handed a URL from a server nobody owns and nobody stops. The copy
        // launcher already honours this; the hand-over paths did not.
        if (closed) return false
        lastFailure = null
        lastFailureIsLocal = false
        lastFailureTimedOut = false
        // A level taken off the set's own volume belongs to the cast that took it. The next episode
        // on the same set starts from the volume he set the television to, not from six decibels
        // under it - which is what a set left turned down played at, with the bar reading 100%,
        // because only taking the level back to 100% ever put it back.
        // The folders a killed process left behind are swept once, here, and not only at close: a cast
        // that is killed leaves up to a whole episode of segments in cache, and the next sweep only
        // happens when he presses the level - which may be never. Once per session, because a later
        // start is an episode change and the stream the set is reading must not be swept from under it.
        if (!sweptStaleStreams) {
            sweptStaleStreams = true
            phone.purge()
        }
        // A process that died during a cast never reached closeLocked, so the level this app took is
        // still in the set with nothing in memory to remember it: the television stayed turned down for
        // good while every later cast read 100%. The pair is kept on disk for exactly that, and put
        // back here before anything else is done with the set.
        loadPersistedSetVolume()
        restoreSetVolume()
        quiet = null
        // A new episode is a new stream: what the last one was - segmented, MPEG-TS, unprobeable -
        // says nothing about this one, and a press routed by it ended in a refusal on a playlist the
        // phone can rebuild perfectly well.
        DlnaAudioGain.resetStream()
        val file = if (CastStreams.isLocal(video.videoUrl)) {
            CastStreams.fileInfo(context, video.videoUrl)
        } else {
            null
        }
        val url = streamUrl(video, file) ?: run {
            lastFailureIsLocal = true
            return false
        }
        // A downloaded file is served from this phone, so it is read here first: a file the relay
        // cannot hand out must not reach the screen as a TV that refused the stream.
        if (file != null && relay?.probe(url) != true) {
            lastFailureIsLocal = true
            return false
        }
        // The subtitle is burned before the set is handed a link, not after it started playing one.
        // A set takes a link and nothing else, so the only way to carry a subtitle is to burn it in -
        // and burning it once the episode was already playing left him watching a stretch with no
        // subtitles, then watching the picture stop and start again on a copy that had been
        // re-encoded under him. The wait is named while it happens; a burn that fails starts the
        // cast without the subtitle and says so, rather than starting it and switching later.
        val subtitleWanted = castSubtitleFor(video) != null
        // The episode this cast is for, set before the burn and not after it: the burn keys its cache
        // on the episode id, so the first cast of a session burned under 0 and every later one under
        // the previous episode - going back and forth handed the set the other episode's burned copy,
        // and re-casting the same episode never found its cache.
        currentEpisodeId = episodeId
        val burned = burnForStart(video)
        // He pressed stop while the burn ran: the session is closed, and the set is not handed a link
        // after that. The check at the top of this function was the only one, and a burn takes long
        // enough for a stop to land inside it.
        if (closed) return false
        val burnedLink = burned?.let { copy ->
            relay?.publishFile(Uri.fromFile(copy), "video/mp4")
        }
        // Said for a burn that failed as well as for a copy the set could not be handed: a burn
        // that comes back empty - no ffmpeg, a subtitle with nothing to draw, a failed encode - used
        // to start the cast in silence, and a subtitle he had picked then simply was not there.
        if (subtitleWanted && (burned == null || burnedLink == null)) {
            context.toast(context.stringResource(AYMR.strings.cast_subtitle_not_carried))
        }
        // Read before the link is chosen: a copy is served as video/mp4 and the original keeps
        // whatever this source served.
        // What the source said the link is comes before what its address says: an extension-less
        // HLS or DASH link is a manifest, and the set was told video/mp4 for it.
        val mimeType = file?.mimeType ?: video.declaredMimeType() ?: CastStreams.mimeOf(video.videoUrl)
        val playUrl = burnedLink ?: url
        val playMime = if (burnedLink != null) "video/mp4" else mimeType
        val playLength = if (burnedLink != null) burned?.length() else file?.sizeBytes
        currentTitle = title
        currentVideo = video
        // A new episode is a new file: whatever copy the last one was playing is not this one.
        servedCopy = null
        pendingSeekMs = null
        copyJob?.cancel()
        copyJob = null
        // The stream the last episode was making is not this one's either. It was never stopped
        // here, so its encode kept running into cache/cast-live for a television that had stopped
        // reading it, and its start offset kept being added to every position the set reported for
        // the new episode: the bar started at the old episode's second, that second was written into
        // the new episode's record, and the shifted position passed the new episode's length almost
        // at once - so the cast walked forward through episodes by itself.
        //
        // The object drops the stream and its folder, and forgets the level with it: a new episode
        // starts at the stream as it came, on the link it was given. Cleared after the set is handed
        // the new link, not before: the clear deletes the folder on IO and drops the relay's token for
        // the old URL, and a set still reading that URL spends the whole of a deleteRecursively asking
        // a relay that has forgotten it. The level-off road below has always had this order.
        // The last position the set gave was the last episode's. Kept, the first level press on the
        // next episode resumed it at the previous episode's second - and that second is what got
        // written into the new episode's record.
        lastReportedMs = 0L
        // A level he set before casting is in the stream from its first link, so nothing is swapped
        // under the set while it plays. A single file cannot be turned down as it is served, so the
        // set is given the stream this phone makes at that level from the start; a set that will not
        // take it keeps the plain link, and the level then comes from its own volume.
        // What the set is given when nothing else is happening, kept before anything is tried: a
        // stream this phone makes can then always be undone, including the one this cast may start
        // on. The level is only ever taken off here, and a set that will not play the phone's stream
        // gets this back.
        originalUrl = playUrl
        originalMime = playMime
        originalLength = playLength
        // A cast always starts at the stream as it came: the level belongs to the cast that set it,
        // and every caller resets it before it gets here. The branch that started a cast already
        // turned down was therefore never taken - it asked for a stream this phone makes before the
        // set had been given the link it can fall back to - so it is gone rather than kept as code
        // that reads like a feature.
        // The set is stopped on its way onto the link, and while it loads the new one it answers
        // STOPPED and nothing else. Without this the poll counted those answers as a set that had
        // gone and ended the whole cast - record, session and relay - a few seconds into every
        // episode change on a connected set.
        switching = true
        val started = try {
            val accepted = renderer.setStream(playUrl, playMime, title, playLength)
            // The set is on the new link now - it stopped the old one to take it - so the stream the
            // last episode was making belongs to nobody and goes with its folder.
            phone.clear()
            if (!accepted) {
                // Only the set's own words are carried; with none, the screen says it refused.
                lastFailure = renderer.lastError
                false
            } else {
                // A set takes the link and then loads it, and while it loads it refuses both the
                // seek and the play: the episode started at the beginning, or sat still until play
                // was pressed on the phone. It is given the time to finish loading before it is
                // asked for either.
                awaitReady()
                if (startMs > 0L) {
                    renderer.seekTo(startMs)
                    // A seek that was still dropped leaves the set at the beginning, so the position
                    // it reports is read and the seek asked for once more.
                    if (!reached(startMs)) renderer.seekTo(startMs)
                }
                if (!renderer.play()) {
                    lastFailure = renderer.lastError
                    false
                } else {
                    // The same for the play: a set that was still loading takes it later, so a set
                    // that is not playing a moment later is asked again.
                    if (!playing()) renderer.play()
                    // Accepted is not started. A set can answer Play and never begin, and this
                    // reported a successful cast with the phone's copy paused and the television on
                    // a still frame. The start is believed only once the set says it is playing,
                    // within the same bound the copy switch waits.
                    if (!playingWithin(READY_TIMEOUT_MS)) {
                        lastFailure = renderer.lastError
                        // Nothing was refused: the set simply had not started inside the wait.
                        lastFailureTimedOut = true
                        false
                    } else {
                        true
                    }
                }
            }
        } finally {
            switching = false
        }
        if (!started) return false
        return true
    }

    /**
     * Burns the selected subtitle into a copy before the cast starts, and returns it.
     *
     * Nothing happens when the switch is off, when nothing is selected, or when the selection is for
     * another video. The wait is named while it runs: a burn reads and re-encodes the whole episode,
     * so it is minutes on a long one, and a screen that said nothing would look like a cast that
     * never started.
     */
    private suspend fun burnForStart(video: Video): File? {
        if (!Injekt.get<FeaturePreferences>().castSubtitles().get()) return null
        val subtitle = castSubtitleFor(video) ?: return null
        context.toast(context.stringResource(AYMR.strings.cast_subtitle_burning))
        return SubtitleBurn.await(
            context,
            subtitle,
            video.headers,
            DlnaAudioGain.percent,
            currentEpisodeId,
            // A stop during the burn ends it here rather than waiting for the whole episode to be
            // re-encoded: this runs under the session's lock, so the stop was queued behind it.
            isCancelled = { closed },
        )
    }

    /** The subtitle selected for this video, when there is one this cast can carry. */
    private fun castSubtitleFor(video: Video): CastSubtitle? {
        if (!Injekt.get<FeaturePreferences>().castSubtitles().get()) return null
        return CastSubtitleSource.current
            ?.takeIf { it.videoUrl == video.videoUrl && it.hasSomething }
    }

    /** Waits for the set to stop loading the link it was handed. */
    private suspend fun awaitReady() {
        val deadline = System.currentTimeMillis() + READY_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val state = renderer.transport()
            if (state != DlnaTransport.TRANSITIONING) return
            delay(POLL_MS)
        }
    }

    /** Whether the set reports the position it was asked to start at. */
    private suspend fun reached(startMs: Long): Boolean {
        repeat(SEEK_CHECKS) {
            val position = position()?.positionMs
            if (position != null && abs(position - startMs) <= SEEK_TOLERANCE_MS) return true
            delay(POLL_MS)
        }
        return false
    }

    /**
     * The same, for a position in the timeline of the link the set is on.
     *
     * [position] adds the start offset of a stream this phone is making, which is right for the
     * episode's own timeline and wrong for a link the set fetched itself - the copy, the original
     * link, the stream being put back. Read the set's own answer instead: compared the other way,
     * every one of those seeks "did not take" and every restore sent a second Seek, spending over a
     * second on a set that had just been handed a link.
     */
    private suspend fun reachedInLink(ms: Long): Boolean {
        repeat(SEEK_CHECKS) {
            val held = renderer.position()?.positionMs
            if (held != null && abs(held - ms) <= SEEK_TOLERANCE_MS) return true
            delay(POLL_MS)
        }
        return false
    }

    /** Whether the set is playing by now. */
    private suspend fun playing(): Boolean {
        repeat(PLAY_CHECKS) {
            if (renderer.transport() == DlnaTransport.PLAYING) return true
            delay(POLL_MS)
        }
        return false
    }

    /**
     * Whether the set is playing within [withinMs].
     *
     * A set given a playlist has to fetch it and its first segment before it reports anything, so
     * the short check above is not enough to tell a slow start from a link it will not play.
     */
    private suspend fun playingWithin(withinMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + withinMs
        while (System.currentTimeMillis() < deadline) {
            if (renderer.transport() == DlnaTransport.PLAYING) return true
            delay(POLL_MS)
        }
        return false
    }

    /** Suspend because it asks the source's answer what the stream is when its address does not say. */
    private suspend fun streamUrl(video: Video, file: CastFile?): String? {
        val url = video.videoUrl
        // A downloaded episode is served from the phone, so the TV plays the file, not the stream.
        if (file != null) {
            val server = relay ?: DlnaRelay(context.applicationContext, client).also { relay = it }
            // A file on this phone is handed over whole and asked for in ranges, so nothing of it is
            // rebuilt here either.
            server.noteStream(false)
            return server.publishFile(Uri.parse(url), file.mimeType)
        }
        // Every stream is served from the phone, not only the ones that need the extension's
        // headers: the bytes passing through here are what lets the sound be taken down under the
        // set's own lowest step. A link the relay cannot serve is handed to the set as it is.
        val server = relay ?: DlnaRelay(context.applicationContext, client).also { relay = it }
        // A link this phone serves to itself - the episode being watched as it downloads - is
        // published by the relay too: handing the set 127.0.0.1 makes it ask its own loopback.
        // The source's own type is published with the link: it decides the extension the set sees
        // and the Content-Type it is served with.
        val declared = video.declaredMimeType()
        val published = if (CastStreams.isLoopback(url)) {
            server.publishOwn(url, video.headers, declared)
        } else {
            server.publish(url, video.headers, declared)
        } ?: return url
        // Only a playlist comes as segments the phone can rebuild. One file is asked for in ranges,
        // and a range goes through untouched, so the level is not looked for there. An address whose
        // name does not say - a playlist behind …/master or a query, a link with no extension, the
        // phone's own partial download - is settled by asking the answer itself once: leaving it
        // open meant setPercent picked "ready", setQuiet answered "the phone is doing it", and the
        // bar showed a level nothing applied while the set played at full volume.
        val fromAddress = if (declared?.contains("mpegurl", ignoreCase = true) == true ||
            CastStreams.mimeOf(url) == HLS_MIME
        ) {
            true
        } else {
            null
        }
        val probed = if (fromAddress == null) server.probeType(published) else null
        val segmented = fromAddress ?: when (val type = probed) {
            null -> null
            else -> when {
                type.contains("mpegurl") -> true
                type.startsWith("video/") || type.startsWith("audio/") -> false
                type == "application/octet-stream" -> false
                else -> null
            }
        }
        server.noteStream(segmented)
        // What the answer itself said the stream is, so a link whose address has no extension is
        // served as what it really is instead of the video/mp4 the address falls back to.
        server.noteType(url, declared ?: probed)
        return published
    }

    /** True while the set is playing a stream this phone is making as it plays. */
    val liveStream: Boolean get() = phone.streaming

    /**
     * True once the stream this phone is making has written its last segment and closed the
     * playlist.
     *
     * This is the only end a live cast has: the set's own length is a growing playlist, and the
     * phone's copy of the episode's length is often unknown - so without this the set stopping at
     * the end of a finished stream looked like a set that had gone, and the cast ended there
     * instead of the episode being marked and the next one sent.
     */
    val liveFinished: Boolean get() = phone.finished

    /**
     * How much of the episode the producer has written, in the episode's own timeline, or 0 when
     * this cast is not a live one.
     *
     * [LiveCastGain.Live.writtenMs] counts from the first sample the stream wrote, which is the
     * second the stream was started at; [position] adds that same second to what the set reports. The
     * shift is applied here, once, so the number the end test compares is in the same timeline as
     * the set's own position - comparing the two raw figures made the test pass from the first poll
     * of any cast whose stream did not start at zero.
     */
    val liveWrittenMs: Long get() = phone.writtenMs

    /**
     * What the set itself is doing, from the cast's own poll.
     *
     * A pause pressed on the television's remote never comes through this app's play/pause, so the
     * stream being made kept encoding at real time for the whole pause: this is how it hears it.
     */
    fun notePlaying(playing: Boolean) {
        phone.notePlaying(playing)
    }

    /**
     * Says whether the set is paused by him, so a switch onto another link can leave it paused.
     *
     * The poll knows the transport state and this does not: a set that is loading, or has no media,
     * is not a set he paused, and treating it as one paused the episode after every switch.
     */
    fun notePaused(paused: Boolean) {
        pausedOnSet = paused
    }

    /**
     * Says the cast is ending now.
     *
     * [stop] and [close] both need the lock, and a press can hold it for the whole of a switch. The
     * press checks this at its next step and lets go, so pressing X during a press ends the cast now
     * rather than leaving the relay serving and the set playing for however long the switch had left.
     */
    fun end() {
        closed = true
    }

    /**
     * Transport from the bar, under the same lock a press holds.
     *
     * Without it a scrub during a press was lost against a set that was being moved, and a pause
     * during a press made the switch's own "is it playing" check see PAUSED - so the press gave up
     * after ten seconds and the set was moved twice for one press.
     */
    suspend fun play(): Boolean = phone.locked {
        renderer.play().also { started ->
            // A stream this phone is making produces only while the set is playing.
            if (started) {
                pausedOnSet = false
                phone.notePlaying(true)
            }
        }
    }

    suspend fun pause(): Boolean = phone.locked {
        renderer.pause().also { paused ->
            if (paused) {
                pausedOnSet = true
                phone.notePlaying(false)
            }
        }
    }

    suspend fun stop() = phone.locked {
        runCatching { renderer.stop() }
    }

    suspend fun seekTo(positionMs: Long): Boolean = phone.locked { seekToLocked(positionMs) }

    private suspend fun seekToLocked(positionMs: Long): Boolean {
        // A stream being made has no index to seek in: it is stopped and made again from the new
        // position, which is what a transport stream's own seek would have to do anyway.
        if (phone.streaming) {
            val video = currentVideo ?: return false
            val level = phone.level
            // The stream that is playing keeps playing while the next one is made from the new
            // position. Stopping it first left the set on a URL the relay answered 404 for, for the
            // whole of the next stream's start - up to eight seconds of STOPPED, and five of those
            // end the cast. Seeking during a live cast used to kill it.
            //
            // Under the lock the caller already holds: a seek during a press used to run two
            // startLiveGain calls at once, and the two of them take the same folder and open two
            // muxers on one seg0.ts, each sweep deleting the other's folder.
            val switched = startLiveGain(video, level, positionMs)
            // PLAYING: the set is on the new stream. NOT_STARTED and NOT_TAKEN both leave it on what
            // it had, and the object's own state says what that is - there is no number to put back.
            return switched == LiveSwitch.PLAYING
        }
        if (switching) {
            // A set drops a seek while it loads a new link, so the press is kept and asked for once
            // the copy is playing instead of being lost against a stream that is not open yet.
            pendingSeekMs = positionMs
            return true
        }
        return renderer.seekTo(positionMs)
    }

    /** What the set is doing, in the words this app branches on, or null when it did not answer. */
    suspend fun transport(): DlnaTransport? = renderer.transport()

    /** Where the set is and what it is playing, in the episode's own timeline. */
    suspend fun position(): DlnaPosition? {
        val reported = renderer.position() ?: return null
        if (!phone.streaming) {
            reported.positionMs?.let { lastReportedMs = it }
            return reported
        }
        val start = phone.startMs
        val shifted = DlnaPosition(
            positionMs = reported.positionMs?.let { it + start },
            durationMs = reported.durationMs?.let { it + start },
        )
        // Only while the set is not being moved. During a switch its answers are about a link that is
        // not playing yet: a position read then would let the producer free-run (the playhead it paces
        // against would be stale) or trim segments the set has not read.
        if (!switching) {
            shifted.positionMs?.let {
                lastReportedMs = it
                // Where the set really is, for the producer: it paces itself against this, so a set that
                // says it is playing over a frozen picture cannot have the whole episode written for it.
                phone.notePlayhead(it - phone.startMs)
                // The set has played this much of the stream, so the segments behind it are deleted: the
                // folder used to keep the whole re-encoded episode, about nine hundred megabytes for a
                // twenty-four minute one, and it stayed in cache after the cast.
                phone.trimPlayedSegments(it)
            }
        }
        return shifted
    }

    suspend fun volume(): Float? = renderer.volume()?.also { lastVolume = it }

    fun cachedVolume(): Float? = lastVolume

    /** Whether the set has a volume service at all; false means every volume call answers nothing. */
    val hasVolume: Boolean get() = renderer.hasVolume

    suspend fun muted(): Boolean? = renderer.muted()?.also { lastMuted = it }

    fun cachedMuted(): Boolean? = lastMuted

    /**
     * Mutes the set and reads back what it took, so the bar shows the set's own state.
     *
     * A set that takes the mute but does not answer the question about it is taken at its word, and
     * the answer is kept, so the next poll cannot flip the button back to a state the set accepted.
     */
    suspend fun setMuted(muted: Boolean): Boolean? {
        // Nothing is remembered here: a mute from the bar is his, and it stays until he undoes it.
        // It used to be recorded as "the mute the level took off the set" and put back by
        // restoreSetVolume, so the next episode - or the end of the cast - unmuted a television he
        // had muted himself.
        if (!renderer.setMuted(muted)) return null
        lastMuted = muted() ?: muted
        return lastMuted
    }

    /**
     * Asks the set whether it has a volume under its own steps, and keeps the answer.
     *
     * A failure is not an answer, so it is asked again rather than kept - a set whose description
     * fetch failed once lost the dB buttons for the whole cast when a failure was kept as a no. But
     * a set that answers "no" and a set that never answers look the same from here, so the asking is
     * bounded: [SUPPORT_ASKS] tries per cast, then it is left alone. The answer only decides whether
     * two extra buttons exist, and the poll used to ask a set with no dB volume one more SOAP round
     * trip every four seconds for the whole episode, on the same socket as the transport poll.
     */
    suspend fun volumeSupport(): DlnaVolumeSupport? {
        support?.let { return it }
        if (supportAsks >= SUPPORT_ASKS) return null
        supportAsks += 1
        val answer = runCatching { renderer.volumeSupport() }.getOrNull()
        if (answer != null) support = answer
        return answer
    }

    /** The set's dB volume right now, or null when it has none. */
    suspend fun volumeDb(): Int? = renderer.volumeDb()

    /** How the sound under the set's own lowest step is being taken off, once it is known. */
    enum class Quiet {
        /** Nothing is taken off. */
        OFF,

        /** The set's own dB volume, under its whole steps. */
        DB,

        /** The set reports a volume but no dB one: its own steps are all it has, so the level is refused. */
        FLOOR,

        /** The set reports no volume at all: there is no road on the set, so the level is refused. */
        PHONE,
    }

    private var quiet: Quiet? = null

    /** True when a press to 100% was turned down because the subtitle is burned in at this level. */
    private var copyHoldsLevel = false

    /** True once the folders a killed process left have been swept, so a later start does not sweep. */
    private var sweptStaleStreams = false

    /**
     * The set's own dB level, kept the first time this session turns it down, so 100% can put it back.
     *
     * Without it a level of 100% cleared the phone-side gain and left the set quiet: the bar read
     * 100% while the television was still turned down. Only the road that really moves the set records
     * this, and only while the set is still on the value this app left it at: he can move the
     * television himself during a cast, and that is his level, not something to undo.
     */
    private var volumeDbBeforeQuiet: Int? = null

    /** The dB level this app itself last wrote, so a restore knows whether the set is still on it. */
    private var volumeDbSetByUs: Int? = null

    /** How much of the stream the producer itself has written, in the stream's own timeline. */
    val liveProducedMs: Long get() = phone.producedMs

    /** Which stream this is, so a reader can tell a new producer from the one before it. */
    val liveGeneration: Int get() = phone.generation

    /** When the producer was last told to run again, or 0 if it never was. */
    val liveResumedAt: Long get() = phone.resumedAt

    /** How many times the set has asked for a segment the stream it is playing no longer has. */
    val liveMissedSegments: Int get() = phone.missedSegments

    /** True once the producer has written every sample of the file, settled or not. */
    val liveProducerDone: Boolean get() = phone.producerDone

    /** True when the stream this phone was making died before the end of the episode. */
    fun liveFailed(): Boolean = phone.failedBeforeEnd

    /**
     * Puts the set back on the link it was given at the start of the cast, after the phone's stream
     * died part way through.
     *
     * A codec that gives up at minute three leaves a stream that simply stops growing: the set plays
     * out what exists and then says it has stopped, which the cast's poll reads as a set that has
     * gone and ends the whole cast. The rest of the episode is still on the source, so the set is put
     * back on its own link at the second it is at and the cast keeps running at 100%.
     */
    suspend fun recoverFromLiveFailure(position: Long): Boolean = phone.locked {
        if (!phone.streaming) return@locked false
        // The stream is dropped whole, with its folder, right after the set is moved - the set first,
        // because the clear deletes the folder it is still reading from - and it has to be dropped:
        // kept, the object went on adding that stream's start offset to every position the set
        // reported for the original link, so the bar jumped forward by it and the end test read the
        // shifted second as past the episode's length, marking the episode watched and sending the
        // next one.
        relay?.setGain(100)
        val wasSwitching = switching
        switching = true
        val restored = try {
            backToOriginalLink(position)
        } finally {
            switching = wasSwitching
        }
        logcat(LogPriority.INFO) {
            "cast gain: the stream this phone was making died before the end of the episode; " +
                if (restored) {
                    "the set is back on its own link at ${position}ms"
                } else {
                    "nothing could be put back on the set"
                }
        }
        restored
    }

    /**
     * The level that is really in the sound the set is playing, which is what the bar shows.
     *
     * A stream this phone makes has its own level baked in, so that is the number; on the roads that
     * turn the set's own volume down it is the level that was asked for, because the set is doing it.
     */
    fun appliedLevel(): Int {
        // No stream of ours and no copy: the level can only be in the relay's own rebuild, and a relay
        // that says it cannot rebuild this stream served the original bytes. Saying 40% over a stream
        // served at 100% is the complaint this feature exists to answer, with the sign flipped. It
        // also covers the press that lands before the first playlist has been rewritten: READY accepts
        // it, the first non-TS segment turns the mode UNSUPPORTED, and the stored number would go on
        // being published as a level nothing is applying.
        if (!phone.streaming && servedCopy == null) {
            when (DlnaAudioGain.mode) {
                DlnaAudioGain.Mode.FAILED, DlnaAudioGain.Mode.UNSUPPORTED -> return 100
                // READY: below 100% and not one segment has been rebuilt yet, so the sound the set is
                // playing is still the original. A press while the cast is paused is exactly this -
                // nothing is fetched, nothing is rebuilt - and the bar used to show the new number
                // over untouched sound until the set resumed.
                DlnaAudioGain.Mode.READY -> return 100
                else -> Unit
            }
        }
        return phone.level
    }

    /**
     * Re-reads the level the set is really holding, for the roads that live on the set itself.
     *
     * The dB road computed its number once, from the read right after the write: if he moved the
     * television afterwards - its own remote, or the bar's slider - the attenuation was gone and the
     * bar went on showing the old percentage. Every other road asks again on each tick, and this is
     * that tick for this one.
     */
    suspend fun refreshAppliedLevel() {
        if (quiet != Quiet.DB || phone.streaming || servedCopy != null) return
        val reference = volumeDbBeforeQuiet ?: return
        val held = renderer.volumeDb() ?: return
        phone.setRequested(percentFor(held - reference))
    }

    /**
     * How the level is going, in the four words the bar draws.
     *
     * PREPARING while the stream is being written and the set has not been told anything, SWITCHING
     * while it is being moved onto it, APPLIED once it is playing it, and UNSUPPORTED when it would
     * not play it and the set's own volume is the only way down. Anything else - the set's own dB
     * volume, its lowest step, the relay's segment rebuild - keeps its own name.
     */
    fun gainStage(): String = when {
        // A press that asked for the level off and did not get it, because taking it off would take
        // the burned subtitle with it: the bar says which of the two he is keeping.
        copyHoldsLevel -> STAGE_SUBTITLES
        // The press in flight is what is happening, even after an earlier one was refused: read the
        // other way round, one refusal made every later press say "cannot be turned down" while it
        // was being prepared, including the ones that then worked.
        preparingGain -> STAGE_PREPARING
        // The set would not state the level it holds, so there is no number to show and nothing was
        // written: said as unknown, not as 100% and not as "cannot be turned down".
        phone.levelUnknown && !phone.streaming && servedCopy == null -> STAGE_UNKNOWN
        phone.wasRefused -> STAGE_UNSUPPORTED
        switching -> STAGE_SWITCHING
        phone.streaming || servedCopy != null -> STAGE_APPLIED
        // The relay's own names are the level being rebuilt into the segments: it has not touched
        // one yet (READY), or it is doing it (REMUX). Said as they are, the bar had no branch for
        // either and a working playlist cast never said the level was applied at all.
        else -> when (val relay = quiet?.name ?: DlnaAudioGain.mode.name) {
            "READY" -> STAGE_PREPARING
            "REMUX" -> STAGE_APPLIED
            // The stream is being gained, but this one segment was served as it came: the level is
            // applied to what is playing around it, and this says which segment is not.
            "PARTIAL" -> STAGE_PARTIAL
            // The set's own dB volume is the level that is really in the sound, so it is applied.
            // Left as its own name the bar had no line for it, and the road that had just made the
            // television quieter showed 100% with the toggle off and no text at all.
            "DB" -> STAGE_APPLIED
            // The relay tried to rebuild a segment and could not, so the original bytes went through:
            // the level is not in the sound, and the bar says so instead of drawing a name it has no
            // branch for (which is what left «40%» over a stream served at 100%).
            "FAILED" -> STAGE_UNSUPPORTED
            // The same for a stream the relay cannot rebuild at all. This is most sources now - an
            // HLS with fMP4 segments - and the name went to the bar as a word it has no branch for,
            // so a press in the first seconds of a cast drew a percentage with no line under it.
            "UNSUPPORTED" -> STAGE_UNSUPPORTED
            // And the same for the set: no volume under its own steps (FLOOR, which is refused rather
            // than applied), and no volume at all (PHONE, where there is no road on the set). Both
            // went to the bar as their own words, which it has no branch for.
            "FLOOR", "PHONE" -> STAGE_UNSUPPORTED
            else -> relay
        }
    }

    /**
     * Whether this phone has stopped being able to take the level off the stream.
     *
     * The relay's own mode is not the answer. A single file is deliberately not rebuilt there - it
     * is asked for in ranges, and a range goes through untouched - because a copy or a stream of
     * this phone's own is made for it instead. Reading that mode as a failure is what put "use the
     * TV's volume" on the bar for the whole of a cast that was working, and on a single-file stream
     * it is never anything but unsupported. Only a real failure counts: the set would not play what
     * this phone made, a segment could not be rebuilt, or the phone was asked for the level and had
     * nothing left to try.
     */
    fun gainGivenUp(): Boolean {
        if (phone.wasRefused) return true
        // What the set is playing came from this phone, so the level is already in it.
        if (phone.streaming || servedCopy != null) return false
        return DlnaAudioGain.mode == DlnaAudioGain.Mode.FAILED ||
            DlnaAudioGain.mode == DlnaAudioGain.Mode.UNSUPPORTED ||
            quiet == Quiet.PHONE ||
            quiet == Quiet.FLOOR
    }

    /** The feature's own switch, read where the copy is started: off means no copy is ever made. */
    private fun castGainProgressive(): Boolean = runCatching {
        Injekt.get<tachiyomi.domain.feature.service.FeaturePreferences>().castGainProgressive().get()
    }.getOrDefault(false)

    /**
     * Takes [percent] of the sound off before the set plays it.
     *
     * The bytes pass through this phone, so the level is taken off here first: on a playlist segment
     * by segment, and on a single file by serving a copy with the level already in it. The set's own
     * volume is left where he put it, because a set can report a volume change it never actually
     * makes. Only a stream this phone cannot take the level off at all falls back to the set.
     */
    suspend fun setQuiet(percent: Int): Quiet {
        // A newer press makes this one pointless, and the newest press is the one he wants. He taps
        // again precisely because the first press looks dead, so three quick presses used to queue
        // three switches in turn - the set moved three times for a level he asked for once. The
        // ticket is read after the lock is ours: a press that has not started yet steps aside, and a
        // press already inside is never interrupted (a switch cannot be cut in half).
        val ticket = ++pressTicket
        return phone.locked {
            if (ticket != pressTicket) return@locked quiet ?: Quiet.OFF
            setQuietLocked(percent)
        }
    }

    private suspend fun setQuietLocked(percent: Int): Quiet {
        val level = percent.coerceIn(1, 100)
        // A new level is a new press, and the line about the burned subtitle belongs to the one that
        // was turned down.
        copyHoldsLevel = false
        if (level >= 100) {
            restoreSetVolume()
            quiet = null
            // A copy already being made for a level he has since turned off is cancelled: it would
            // otherwise finish after the switch and move the set onto a quieter file while the bar
            // read 100%.
            copyJob?.cancel()
            copyJob = null
            // A stream this phone is making has the level in its own sound - it was baked in when
            // the stream was made - so turning the relay's level off changes nothing on the
            // television: it played on quiet while the bar read 100% and off. The set is put back on
            // the link it had, at the second it is at, the same way back the failed switch takes.
            //
            // Not through backToOriginalLink: turning the level off is not a refusal, so the bar must
            // read 100% with no "cannot be turned down" line beside it, and that function marks the
            // level refused.
            // A copy that carries a burned level is undone the same way a stream is: the set goes back
            // to the link this cast started with, where the level was not baked in. It used to stay on
            // the copy for ever, so 100% was refused on that set until the next episode started.
            if (servedCopy != null) {
                val position = pendingSeekMs ?: position()?.positionMs ?: lastReportedMs
                switching = true
                val restored = try {
                    restoreOriginalLink(position)
                } finally {
                    switching = false
                    pendingSeekMs = null
                }
                if (!restored) {
                    // The set would not take the original link back. Stopping now would leave the cast
                    // dead, so it stays on the copy and the bar says the level is in its sound.
                    logcat(LogPriority.INFO) {
                        "cast gain: the level is on a burned copy and the original link was not taken back"
                    }
                    copyHoldsLevel = true
                    return Quiet.PHONE
                }
                servedCopy = null
                phone.clear()
            } else if (phone.streaming) {
                val position = pendingSeekMs ?: position()?.positionMs ?: lastReportedMs
                switching = true
                val restored = try {
                    restoreOriginalLink(position)
                } finally {
                    switching = false
                    pendingSeekMs = null
                }
                if (!restored) {
                    // Nothing to go back to, or the set would not take it: stopping the stream now
                    // would leave the cast dead, so it is left playing at the level it has - and the
                    // bar keeps that level, because 100% over a television still at 40% is the
                    // complaint this whole feature exists to answer, with the sign flipped.
                    logcat(LogPriority.INFO) {
                        "cast gain: the level is off but the phone's stream could not be undone"
                    }
                    return Quiet.PHONE
                }
                phone.clear()
                servedCopy = null
            }
            // Only now is the level really off: the set is on the link it had, with nothing of this
            // phone's in its sound.
            relay?.setGain(100)
            phone.setRequested(100)
            // Nothing is being refused any more: the level is off and the sound is the set's own.
            phone.accept()
            return Quiet.OFF
        }
        // A burned copy is the picture he asked for: a stream made from the original file would take
        // the subtitle away with the level, silently - and the copy that is playing is at a fixed
        // level, so the sound cannot follow the press without a new burn. The level is burned in
        // again at the number he just pressed; the set keeps what it has until the new copy lands.
        // (The press to 100% is answered above, where the copy cannot be re-burned at all.)
        if (servedCopy != null || copyJob?.isActive == true) {
            DlnaAudioGain.setPercent(level)
            CastSubtitleSource.current?.let { subtitle ->
                currentVideo?.let { video -> prepareBurnedCopy(subtitle, video.headers) }
            }
            return Quiet.PHONE
        }
        // The bytes pass through this phone, so the level is taken off here first: it is the one
        // place it is certain to be heard, and the set's own volume is left exactly where he put it.
        // The other way round - asking the set and trusting the number it reports back - was what
        // left the sound untouched: a set can report a volume it never actually applies.
        relay?.setGain(level)
        val gainMode = DlnaAudioGain.mode
        // Not only "the mode is not a failure": READY is also what a stream nothing could say anything
        // about looks like, and a single file served in ranges has no segment rebuilt at all. Answered
        // there, the press stored a level, the bar said "preparing" for the rest of the cast and the
        // sound never moved. The phone's own road is taken only when a segment is really going to be
        // rebuilt; otherwise the press steps out of the way and the set is asked below.
        if (gainMode != DlnaAudioGain.Mode.UNSUPPORTED &&
            gainMode != DlnaAudioGain.Mode.FAILED &&
            DlnaAudioGain.canRebuild()
        ) {
            // The level really is applied - the relay is rebuilding the segments with it - so it is
            // recorded before anything is returned. Without this, appliedLevel() fell back to the
            // last level asked for (100), and the bar snapped back to 100% with the toggle off while
            // the sound was quieter: his original complaint, on the commonest kind of source.
            phone.setRequested(level)
            phone.accept()
            return Quiet.PHONE
        }
        val video = currentVideo
        // Only a stream known to be one file takes the phone's own road: an address that says nothing
        // about itself used to be treated as a file, and a playlist then fell in here, failed, and
        // left the bar reporting a level the set never had.
        if (video != null && DlnaAudioGain.isSegmented() == false && castGainProgressive()) {
            // The same level pressed again is not a reason to move the set again. A press used to
            // look like a cast that kept dropping and coming back, and the level that is already in
            // the sound is the answer to it. (The old stream is NOT deleted before the next is made
            // any more: it is kept until the new one is ready - see startLiveGain.)
            if (phone.level == level && phone.streaming) return Quiet.PHONE
            if (phone.wasRefused) {
                // The set has already refused a playlist from this phone. Running the whole cycle
                // again stops the television, waits out the ten seconds and puts the link back - his
                // "reconnects repeatedly before settling" complaint once per press. Answered from what
                // is already known.
                giveUpGain()
                return Quiet.PHONE
            }
            // A stream this phone makes as it plays: no preparation at all, the level is in the
            // sound from the first second. The copy below is only for what cannot be streamed.
            // One road for a single file: a stream this phone makes as it plays, with the level
            // already in its sound. It is the only one - the copy this used to fall back to made a
            // second full episode on flash and dropped the cast when the set would not take it, and
            // that fallback is what he saw as a session that kept dying.
            //
            // The number the bar shows does not move here: it is the level really in the sound, and
            // the object moves it when the set is playing the stream, not when the press is made.
            preparingGain = true
            val outcome = try {
                startLiveGain(video, level)
            } finally {
                preparingGain = false
            }
            if (outcome == LiveSwitch.PLAYING) return Quiet.PHONE
            // A stream this phone was already making is still playing, at the level it had: the
            // press changed nothing and the bar keeps that number instead of claiming a level
            // nothing applied, or telling him the set cannot do it when it just did.
            if (phone.streaming) return Quiet.PHONE
            giveUpGain()
            return Quiet.PHONE
        }
        // This stream cannot be rebuilt here, so this stage steps out of the way and the set is
        // asked for the level instead: the level is taken off once, not twice.
        relay?.setGain(100)
        val mode = quiet ?: probeQuiet().also { quiet = it }
        when (mode) {
            Quiet.DB -> {
                // A move, never an absolute number. dbFor(40) is -2037 units, about -8 dB, and sent as
                // an absolute volume it made a set sitting at -30 dB about 22 dB LOUDER: he pressed the
                // quiet button and the room got loud while the bar read 40%. The reference is where the
                // set was before this app first touched it, so a second press does not compound, and
                // the result is clamped inside the set's own range and never above that reference.
                // Two reads before giving up on it: one SOAP timeout is ordinary on a set that is
                // busy starting a stream, and the level is only unknown if the second one fails too.
                var now = renderer.volumeDb() ?: renderer.volumeDb()
                if (now == null) {
                    // A read that failed is not a refusal. One SOAP timeout mid-cast used to set the
                    // level back to 100% and say the set cannot be turned down, while the set was still
                    // turned down and the end-of-cast restore still worked: a level he set vanished
                    // from the bar and the television stayed quiet. The bar keeps the last level it
                    // knew and the next press asks the set again.
                    logcat(LogPriority.INFO) {
                        "cast gain: the set did not answer its own level; keeping the one on the bar"
                    }
                    // Nothing was written and the set never said where it is: the bar says the level
                    // is unknown rather than showing a percentage nothing put there.
                    phone.noteLevelUnknown()
                    return Quiet.DB
                }
                val range = support ?: volumeSupport()
                val reference = volumeDbBeforeQuiet ?: now
                if (range == null) {
                    // The road really does not exist: a set that states no range cannot be clamped, and
                    // a level that cannot be clamped must not be written.
                    phone.refuse()
                } else {
                    val target = (reference + dbFor(level))
                        .coerceIn(range.dbMin, range.dbMax)
                        .coerceAtMost(reference)
                    if (target == now) {
                        // Already where the level asks for: nothing to write, and the number is the one
                        // that is really in the sound.
                        phone.setRequested(percentFor(now - reference))
                        phone.accept()
                    } else if (renderer.setVolumeDb(target)) {
                        // What goes back at the end of the cast is the level he had before this app
                        // first touched the set - recorded here and not in the probe, because this is
                        // the only road that changes anything, and recorded once, so a second press
                        // does not overwrite it with a value this app itself wrote.
                        if (volumeDbBeforeQuiet == null) volumeDbBeforeQuiet = reference
                        rememberSetVolume(reference, target)
                        // The intent, not the echo: a set answers the write before it applies it, and a
                        // restore that compared against that stale read decided the set was no longer
                        // on the app's value and left the television quiet after the cast.
                        volumeDbSetByUs = target
                        // A short settle, then what the set really holds: the bar shows the attenuation
                        // that is in the sound, not the one that was asked for.
                        delay(DB_SETTLE_MS)
                        val held = renderer.volumeDb() ?: target
                        phone.setRequested(percentFor(held - reference))
                        // A press that worked clears a refusal from an earlier one, or the bar goes on
                        // saying "cannot be turned down" beside a level that is really applied.
                        phone.accept()
                    } else {
                        // Nothing was written, so nothing is put back: the set is where he left it and
                        // the bar says the level cannot be taken off it.
                        phone.refuse()
                    }
                }
            }
            Quiet.FLOOR -> {
                // The set has a volume but only its own steps, so the only thing it could be told is
                // «your lowest» - and that is not forty per cent of anything. On most televisions it
                // is silence, and every later press landed on the same 0f. A refusal is this app
                // saying it cannot do this, not this app doing it badly: the set is not touched at
                // all, and the bar says the level is the television's own.
                phone.refuse()
            }
            else -> Unit
        }
        return mode
    }

    /**
     * Asks the set what it can do, by reading it and never by moving it.
     *
     * A set that reports a dB volume has the service and takes a number; one that reports a plain
     * volume has the service and only its own steps; one that reports nothing has no road at all.
     * The older probe asked by turning the level down and reading the result, and a set that dropped
     * the restore was left silent at a volume he never chose: a probe that changes the television is
     * worse than no probe.
     */
    private suspend fun probeQuiet(): Quiet {
        // Read, never written. A probe that takes the television to zero to find out whether it can be
        // taken to zero is the defect this whole road is about: the press silenced the set, and a set
        // that dropped the restore left it silent at a volume he never chose. What the set reports is
        // the answer - a dB volume means it has the service and takes a number, a plain volume means
        // it has the service but only its own steps, and neither means there is no road on the set.
        if (renderer.volumeDb() != null) return Quiet.DB
        if (renderer.volume() != null) return Quiet.FLOOR
        return Quiet.PHONE
    }

    /**
     * Puts the set back where it was before this session turned it down.
     *
     * A set that never reported a level is not touched: there is nothing to put back, and a guess at
     * what it was is exactly what leaves it somewhere he did not put it.
     */
    private suspend fun restoreSetVolume() {
        val before = volumeDbBeforeQuiet
        val ours = volumeDbSetByUs
        volumeDbBeforeQuiet = null
        volumeDbSetByUs = null
        // Whatever happens below, the pair has been answered for: nothing is left on disk for a later
        // cast to restore.
        forgetSetVolume()
        if (before == null || ours == null) return
        // The set ends every cast exactly as he left it, and his own hand outranks this app's: what is
        // put back is only the level this app took, never one he set himself during the cast. The
        // comparison window comes from the set's own step, because a set quantizes what it was given
        // and a value that never matches exactly is not a value he changed.
        val step = support?.let { ((it.dbMax - it.dbMin) / DB_STEPS_ACROSS_RANGE).coerceAtLeast(1) }
            ?: DB_RESTORE_STEP
        val held = renderer.volumeDb()
        if (held == null) {
            // Nothing to compare against. Leaving the television quiet is the worse of the two, so the
            // pre-app level goes back once and the cast is not held up for a second read.
            renderer.setVolumeDb(before)
            return
        }
        // He moved it himself: it stays exactly where he left it, and nothing is recorded for a later
        // cast to restore either.
        if (abs(held - ours) > step) {
            logcat(LogPriority.INFO) { "cast gain: the set's level was moved by hand; leaving it there" }
            return
        }
        if (!renderer.setVolumeDb(before)) {
            logcat(LogPriority.INFO) { "cast gain: the set did not take its own level back" }
            return
        }
        // Read once more: a set that applies the write a moment later is not a set that refused it.
        val after = renderer.volumeDb()
        if (after == null || abs(after - before) > step) renderer.setVolumeDb(before)
    }

    /**
     * Writes the pair this app changed, so a process killed mid-cast can still put the set back.
     *
     * Kept on disk and not in memory: the restore that matters most is the one after a kill, and a
     * field does not survive one.
     */
    private fun rememberSetVolume(before: Int, ours: Int) {
        context.getSharedPreferences(CAST_GAIN_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_DB_BEFORE, before)
            .putInt(KEY_DB_OURS, ours)
            .apply()
    }

    /** Reads back what a killed process left, so the next cast can put the set where he had it. */
    private fun loadPersistedSetVolume() {
        val prefs = context.getSharedPreferences(CAST_GAIN_PREFS, Context.MODE_PRIVATE)
        val before = prefs.getInt(KEY_DB_BEFORE, NOT_RECORDED)
        val ours = prefs.getInt(KEY_DB_OURS, NOT_RECORDED)
        if (before == NOT_RECORDED || ours == NOT_RECORDED) return
        volumeDbBeforeQuiet = before
        volumeDbSetByUs = ours
    }

    private fun forgetSetVolume() {
        context.getSharedPreferences(CAST_GAIN_PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }

    /** A percentage of the set's own level as the dB volume that means the same thing. */
    private fun dbFor(percent: Int): Int =
        (20.0 * log10(percent.coerceIn(1, 100) / 100.0) * 256.0).toInt()

    /** The percentage a dB attenuation means, so the bar can show what the set really holds. */
    private fun percentFor(db: Int): Int =
        (100.0 * 10.0.pow(db / (20.0 * 256.0))).toInt().coerceIn(1, 100)

    /**
     * One press on the dB buttons: the volume under the set's own floor, stepped inside the range
     * the set stated. Null when there is no such volume or the set did not take the change.
     */
    suspend fun stepVolumeDb(direction: Int): Int? {
        val known = support ?: return null
        val current = renderer.volumeDb() ?: return null
        val span = known.dbMax - known.dbMin
        val step = (span / DB_STEPS_ACROSS_RANGE).coerceAtLeast(1)
        val target = (current + direction * step).coerceIn(known.dbMin, known.dbMax)
        if (target == current) return current
        if (!renderer.setVolumeDb(target)) return null
        return renderer.volumeDb() ?: target
    }

    /** Sets the set's own volume and reads back what it actually took, so the bar shows its number. */
    suspend fun setVolume(volume: Float): Float? {
        if (!renderer.setVolume(volume)) return null
        return volume()
    }

    // A copy is made only when he asks for a level the set cannot give: preparing one at the level
    // the button opens with meant twenty minutes of encoding in the background for a cast that may
    // never need it, with the bar reporting work nobody asked for.

    /** What became of a switch onto a stream this phone makes. */
    private enum class LiveSwitch {
        /** The set is playing the stream. */
        PLAYING,

        /** Nothing was said to the set: it still has the link it had, and a copy is tried instead. */
        NOT_STARTED,

        /** The set took the playlist and did not play it: its own link was put back. */
        NOT_TAKEN,
    }

    /**
     * Points the set at a stream this phone makes as it plays, with the level already in its sound.
     *
     * [LiveSwitch.NOT_STARTED] when the stream cannot be made and the set is left exactly as it is,
     * [LiveSwitch.NOT_TAKEN] when the set was moved onto it and did not play it - the link it had is
     * put back at the second it was at, and the level is left to the set's own volume.
     *
     * Called under [PhoneStream.locked], from a press, a seek and the recovery path alike: the whole
     * of it is one thing happening to one set, and two of them at once is what a set shows as a cast
     * that keeps reconnecting.
     */
    private suspend fun startLiveGain(video: Video, level: Int, atMs: Long? = null): LiveSwitch {
        // Read before anything is made: that stream numbers its own timeline from the second it was
        // started at, and position() is what puts that second back.
        val position = atMs ?: pendingSeekMs ?: position()?.positionMs ?: lastReportedMs
        // What the set is playing right now is left alone until the new stream is ready to take its
        // place: the object names its folder, so the sweep in the new start spares it. It used to be
        // stopped first, which took its segments out from under a set that was still reading them -
        // the connect/disconnect/connect he saw - and left the cast on nothing for however long the
        // next stream took to make.
        val built = phone.build(video, level, position) ?: return LiveSwitch.NOT_STARTED
        // The cast ended while this press was making a stream. Nothing is said to a set that is no
        // longer ours, and the stream goes with its folder - a press can hold the lock for the whole
        // of a switch, so this is the point where it lets go.
        if (closed) {
            phone.abandon()
            return LiveSwitch.NOT_TAKEN
        }
        // Read after the build, not before it: a build can take the whole eight seconds the first
        // segment is given, and the poll writes pausedOnSet throughout - read before, a pause he made
        // on the remote while the stream was being prepared was overwritten and the set started
        // playing the moment the new stream committed.
        val wasPaused = pausedOnSet
        // Where the set has got to while the stream was being made, in the episode's own timeline. It
        // kept playing its own stream through the build - that is the point of building beside it - so
        // it is past the second the new stream was made from. Read before the set is moved, because
        // after the move its answers are about a link that has not started yet.
        val playedToMs = this.position()?.positionMs
        var committed = false
        try {
            // The flag goes up BEFORE the set is touched, not after: setStream stops the set first, and
            // while it stops it answers STOPPED. Two calls at six seconds each is twelve seconds of
            // STOPPED, the poll counts five as a set that has gone, and on a slow set the first press
            // ended the whole cast - the complaint this feature exists to answer.
            switching = true
            val accepted = try {
                renderer.setStream(built.url, HLS_MIME, currentTitle, null)
            } catch (t: Throwable) {
                switching = false
                throw t
            }
            if (!accepted) {
                switching = false
                // The set is stopped before it is handed another link, so a set that refuses the
                // playlist is left stopped with nothing playing. What it had goes back before anything
                // else is decided.
                logcat(LogPriority.INFO) { "cast gain: the set refused hls, putting its link back" }
                // Where the set had got to while this stream was being made, not the second it was
                // asked for: the set played on through the build, and restoring to the pre-build
                // second rewound the picture by the build time right after a press that failed.
                restoreAfterFailedSwitch(playedToMs ?: position)
                return LiveSwitch.NOT_TAKEN
            }
            logcat(LogPriority.INFO) { "cast gain: hls accepted by the set" }
            val playing = try {
                renderer.play()
                // The set took the address; that is not the same as playing it. A set that stops on the
                // playlist used to leave the cast dead on the television with nothing to bring it back,
                // so it is given the time a link is given, and then the link it had is put back.
                playingWithin(READY_TIMEOUT_MS).also {
                    if (it) pendingSeekMs = null
                }
            } finally {
                switching = false
            }
            if (!playing) {
                logcat(LogPriority.INFO) { "cast gain: the set did not play the stream, putting its link back" }
                restoreAfterFailedSwitch(playedToMs ?: position)
                return LiveSwitch.NOT_TAKEN
            }
            // The set is playing it, so it becomes the stream the set is on - and the one it replaced is
            // stopped, with its folder, by the object that owns both. There is no folder to protect by
            // hand any more: the field that says what the set is playing is the field the sweep spares.
            // He had it paused, so it is paused again where he left it: a link is started with play.
            // Before the commit, not after it: the commit deletes the previous stream's folder on IO,
            // and a pause after that left a cast he had paused playing for a second or three.
            if (wasPaused) renderer.pause()
            phone.commit(built)
            committed = true
            // The build took its seconds and the set played on through them, so the new stream starts
            // behind where the set had got to: a press used to rewind the episode by however long the
            // build took. The new stream begins at built.positionMs of the episode, so the set's own
            // second on it is the difference between the two.
            // Only for a press. When this came from a seek, [position] is where he asked to go and
            // playedToMs is where the set still is, so "the set is ahead" is true of every backward
            // seek - and the set was then sent past everything the new stream had written. A seek
            // already puts the set where it belongs; there is nothing to correct.
            if (atMs == null && playedToMs != null && playedToMs > position + SEEK_TOLERANCE_MS) {
                // The stream starts at the sync frame the producer found, not at the second it was
                // asked for, so the offset taken off is the stream's own start.
                val target = (playedToMs - phone.startMs).coerceAtLeast(0L)
                renderer.seekTo(target)
                // A set drops a seek while it is still loading the new link, and this one is the only
                // thing standing between the press and a rewind to the start of the new stream: it is
                // read back and asked for once more, like every other seek in this file.
                if (!reached(playedToMs)) renderer.seekTo(target)
            }
            return LiveSwitch.PLAYING
        } finally {
            // A stream that was built and never committed has no owner. A cancellation, or a throw out
            // of the renderer, used to leave it producing to the end of the file with two codecs held,
            // and its folder waiting for the next live build to sweep it.
            if (!committed) phone.abandon()
        }
    }

    /**
     * Puts back what the set was playing, and stops claiming a level when nothing could be put back.
     *
     * The stream the set had before this press is still the one the object names - nothing was
     * committed - so putting it back is handing the set its address again. With none, the set goes
     * back to the link it was given at the start of the cast.
     *
     * A restore that fails leaves the set on nothing: the session must not go on reporting the level
     * as applied over a television showing nothing, so the stream it thought was playing is dropped
     * and the bar says the level is not on. The cast itself is left to the poll, which ends it the
     * way it ends any cast whose set has gone.
     */
    private suspend fun restoreAfterFailedSwitch(position: Long) {
        if (restorePreviousStream(position)) return
        logcat(LogPriority.INFO) {
            "cast gain: nothing could be put back on the set after the switch failed"
        }
        phone.clear()
        phone.refuse()
    }

    /**
     * Puts back what the set was playing before this press, after a stream that did not take.
     *
     * The set goes back on the stream this phone was already making, at the second it was at, and
     * keeps playing at the level it had. With no such stream, it goes back to the link it was given
     * at the start of the cast - and the object lets go of the stream in the same breath, so that no
     * position is ever shifted by a start offset that is no longer there.
     */
    private suspend fun restorePreviousStream(position: Long): Boolean {
        // The same marking as restoreOriginalLink: the set is loading a link, and the poll must not
        // read that as a set that has gone.
        val wasSwitching = switching
        switching = true
        try {
            val previous = phone.url
            if (previous != null && renderer.setStream(previous, HLS_MIME, currentTitle, null)) {
                awaitReady()
                // Both of these are in the stream's own timeline, which starts where it was built:
                // the set is seeking inside the stream, not inside the episode.
                val intoStream = (position - phone.startMs).coerceAtLeast(0L)
                if (intoStream > 0L) {
                    renderer.seekTo(intoStream)
                    if (!reachedInLink(intoStream)) renderer.seekTo(intoStream)
                }
                if (!playing()) renderer.play()
                if (pausedOnSet) renderer.pause()
                return true
            }
            // The stream it had is not coming back either, so the set's own link is all that is left.
            return backToOriginalLink(position)
        } finally {
            switching = wasSwitching
        }
    }

    /**
     * Puts the set back on the link it was given before this phone made one, at [position].
     *
     * False when there is no such link yet, which is the case while a cast is still starting: the
     * caller then hands the set its own link itself.
     */
    private suspend fun restoreOriginalLink(position: Long): Boolean {
        val url = originalUrl ?: return false
        val mime = originalMime ?: return false
        // A set answers STOPPED while it loads a link, and the cast's poll counts a run of those as a
        // set that has gone. Putting a link back is a load like any other, so it is marked as a
        // switch: without this, a restore that took a few seconds on a slow set ended the cast it was
        // trying to save.
        val wasSwitching = switching
        switching = true
        return try {
            if (!renderer.setStream(url, mime, currentTitle, originalLength)) return false
            awaitReady()
            renderer.seekTo(position)
            if (!reachedInLink(position)) renderer.seekTo(position)
            if (!playing()) renderer.play()
            if (pausedOnSet) renderer.pause()
            true
        } finally {
            switching = wasSwitching
        }
    }

    /**
     * Puts the set on the link the cast started with, and tells the owner the phone's stream is over
     * in the same breath.
     *
     * Every path that moves the set off a stream of ours comes through here, because forgetting the
     * second half is exactly how the bar came to report a level over a link that had none: the stream
     * stayed "playing" in the owner's eyes for the rest of the episode, so every position the set
     * reported was shifted by its start offset, the end test read the shifted second as past the
     * length, and the episode was marked watched with the next one sent.
     */
    private suspend fun backToOriginalLink(position: Long): Boolean {
        // The set first, then the clear: the clear deletes the playing stream's folder on IO and drops
        // the relay's token for its URL, and a set still reading that URL spends the whole of the
        // delete asking a relay that has forgotten it - the connect/disconnect this design exists to
        // avoid, in a new place.
        val restored = restoreOriginalLink(position)
        // Only when the set really moved off it: a restore that failed leaves the set on the stream
        // this phone is making, and clearing then deletes the folder it is still reading. The caller
        // ends the cast on a failed restore, which is what takes the stream down.
        if (restored) phone.clear()
        // Only when the road is really gone. A restore that worked leaves the set on its own link at
        // 100%, so a later press still applies through its own volume - marking it refused made the row
        // say the stream cannot be turned down for a level that would have worked.
        if (!restored) phone.refuse()
        return restored
    }

    /**
     * The set would not play the stream this phone made, so the level is given up rather than kept.
     *
     * The set is already back on the link it had, at 100% - [startLiveGain] puts it back before it
     * returns - so this is what makes the bar tell the truth: the level is not applied, and the
     * set's own volume is the only way down. The cast is never dropped for it.
     */
    private fun giveUpGain() {
        phone.refuse()
        relay?.setGain(100)
        // One line, at a priority a log taken from the phone keeps, that says which of the three
        // happened - the stream was never made, the set refused the link, or the set took it and
        // never played it. startLiveGain has already logged the one that applies; this is the
        // sentence he can be shown, and it is the only place that says the level is over.
        logcat(LogPriority.INFO) {
            "cast gain: the level is not applied on this set (${DlnaAudioGain.mode.name}); " +
                "it is back at 100% on the link the set had, and the cast is still running"
        }
    }

    /**
     * Burns the subtitle into a copy, then moves the set onto it.
     *
     * The headers are the ones the player sends this video: the burn reads the same link the set is
     * playing, and a source that asks for a Referer or a cookie asks it of ffmpeg too.
     */
    private fun prepareBurnedCopy(subtitle: CastSubtitle, headers: Headers?) {
        copyJob?.cancel()
        copyJob = copyScope.launch {
            // The level is handed to the burn, so the copy carries the sound he set as well as the
            // subtitle: the set moves onto this file and off the stream this phone was making.
            //
            // Read once and used for both, because the copy really is at this level: the bar used to
            // keep the number it had while the burn took whatever the level was when it started, so a
            // copy burned at 100 was announced as 50%.
            val burnedLevel = DlnaAudioGain.percent
            val copy = SubtitleBurn.await(
                context,
                subtitle,
                headers,
                burnedLevel,
                currentEpisodeId,
            )
            // A burn that fails leaves the cast exactly as it is. There was a note kept here for a
            // bar that never read it, in English; the cast already reports a failed start through
            // lastFailure, and a burn is not that, so nothing is claimed rather than claimed wrongly.
            if (copy == null) return@launch
            if (currentVideo?.videoUrl != subtitle.videoUrl) return@launch
            // The burn took minutes and the level may have moved while it did. A copy at the level it
            // started with is not put on the set: the sound would go back up with no press, which is
            // the one thing a press must never do. It is burned again at the level he is on now.
            if (burnedLevel != DlnaAudioGain.percent) {
                prepareBurnedCopy(subtitle, headers)
                return@launch
            }
            switchToCopy(copy, burnedLevel)
        }
    }

    /**
     * Moves the set onto the copy, at the second it was at.
     *
     * The copy carries the same timeline as the source, so the position it was watching is the same
     * position in it. The set is given the new link, waited for, put back where it was, and started:
     * a set that drops a seek while it loads is asked for it once more.
     */
    private suspend fun switchToCopy(copy: File, level: Int) = phone.locked {
        val link = relay?.publishFile(Uri.fromFile(copy), "video/mp4") ?: return@locked
        // Where he is, taken before the set is touched: the copy carries the same timeline, so the
        // second he was at is the second to come back to.
        val position = pendingSeekMs ?: position()?.positionMs ?: lastReportedMs
        val wasPaused = pausedOnSet
        switching = true
        val playing = try {
            // A set that will not take the link is a set that has already stopped what it was
            // playing - setStream stops it first - so this is not a place to return from: it fell
            // through here and left the television on nothing, with the original link never put
            // back. It is answered as "not playing" and the restore below does its work.
            if (renderer.setStream(link, "video/mp4", currentTitle, copy.length())) {
                awaitReady()
                renderer.seekTo(position)
                if (!reachedInLink(position)) renderer.seekTo(position)
                if (!playing()) renderer.play()
                // The same guard the stream gets: a set that took the link and never played it is
                // not left on a copy it will not open, with the cast dead on the television.
                playingWithin(READY_TIMEOUT_MS).also {
                    if (it) servedCopy = copy
                }
            } else {
                false
            }
        } finally {
            switching = false
            pendingSeekMs = null
        }
        if (!playing) {
            logcat(LogPriority.INFO) { "cast gain: the set did not play the copy, putting its link back" }
            backToOriginalLink(position)
        } else {
            // The set is on the copy now, so a stream this phone was making for it is serving nobody:
            // it was still encoding a segment every few seconds for a television that had moved on,
            // and its folder is deleted with it. The copy carries the level the burn was given, so
            // that is the number the bar shows from here. Paused before the clear, because the clear
            // stops the stream on IO.
            if (wasPaused) renderer.pause()
            phone.clear()
            // The copy carries the level in its own sound, so the set's own volume goes back to where
            // he had it: with the dB road applied, the set stayed down AND the copy was quiet - the
            // level taken off twice while the bar showed it once.
            restoreSetVolume()
            quiet = null
            phone.setRequested(level)
        }
    }

    suspend fun close() {
        // Marked before the lock is taken. A press can hold the lock for the whole of a switch, and
        // this is the one place that cannot wait for it to finish: the press checks the flag at its
        // next step and lets go, so the cast ends now rather than half a minute from now.
        closed = true
        phone.locked { closeLocked() }
    }

    private suspend fun closeLocked() {
        // The gain stage's decoder and encoder are this cast's, and a session that closes without
        // releasing them leaves two codecs allocated for the life of the process - and hands the
        // next cast the last stream's priming and carried frames.
        DlnaAudioGain.releaseStage()
        // The set is given its own volume back on the way out: a cast that ends with it turned down
        // would leave the television quieter than he set it, long after the app is done with it.
        restoreSetVolume()
        quiet = null
        copyHoldsLevel = false
        closed = true
        // The stream and its folder go with the cast, and so does every folder a killed process left
        // behind: nothing keeps encoding for a set that is gone, and nothing keeps a whole episode in
        // cache for a cast that will never make another stream.
        phone.clear()
        phone.purge()
        copyJob?.cancel()
        copyJob = null
        // The scope itself, not only the job it last held: a switch started a moment before this
        // call was never in that field, and it outlived the session.
        copyScope.cancel()
        servedCopy = null
        relay?.stop()
        relay?.clear()
        relay = null
    }
}

/** The type a link has to have to arrive as segments this phone can rebuild. */
private const val HLS_MIME = "application/vnd.apple.mpegurl"

/** The four states a level press can be in, as the bar reads them. */
private const val STAGE_PREPARING = "PREPARING"
private const val STAGE_SWITCHING = "SWITCHING"
private const val STAGE_APPLIED = "APPLIED"
private const val STAGE_PARTIAL = "PARTIAL"
private const val STAGE_UNSUPPORTED = "UNSUPPORTED"
private const val STAGE_SUBTITLES = "SUBTITLES"
private const val STAGE_UNKNOWN = "UNKNOWN"

/** How many presses the dB range is worth, so a narrow range still moves in visible steps. */
private const val DB_STEPS_ACROSS_RANGE = 20

/** How long a set is given to apply a dB write before the value is read back for the bar. */
private const val DB_SETTLE_MS = 150L

/** The window a set's own quantization is allowed when it never stated its range: one decibel. */
private const val DB_RESTORE_STEP = 256

/** Where the level this app took off the set is kept across a process. */
private const val CAST_GAIN_PREFS = "cast-gain"

private const val KEY_DB_BEFORE = "db-before"

private const val KEY_DB_OURS = "db-ours"

/** What a preference that was never written comes back as. */
private const val NOT_RECORDED = Int.MIN_VALUE

/** How many times a set is asked for its dB volume before it is taken to have none. */
private const val SUPPORT_ASKS = 3

/** How long a set is given to load the link it was handed. */

/**
 * How long a set is given to load a link and start playing it.
 *
 * Ten seconds was reported as a refusal on sets that were still loading; a set that is slow is not a
 * set that said no.
 */
private const val READY_TIMEOUT_MS = 25_000L

/** How often the set is asked what it is doing while it settles. */
private const val POLL_MS = 300L

/** How many times the position is read back before the seek counts as dropped. */
private const val SEEK_CHECKS = 4

/** A position within this of the one asked for counts as the set having taken it. */
private const val SEEK_TOLERANCE_MS = 1_500L

/** How many times the set is asked what it is doing before play is pressed again. */
private const val PLAY_CHECKS = 6
