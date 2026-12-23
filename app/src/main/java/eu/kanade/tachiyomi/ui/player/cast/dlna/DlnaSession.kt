package eu.kanade.tachiyomi.ui.player.cast.dlna

import android.content.Context
import android.net.Uri
import eu.kanade.tachiyomi.animesource.model.Video
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import okhttp3.Headers
import okhttp3.OkHttpClient
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.feature.service.FeaturePreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import kotlin.math.abs
import kotlin.math.log10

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
    private var closed = false

    /** The stream this phone is making for the set right now, if any. */
    private var liveGain: LiveCastGain.Live? = null

    /**
     * The second of the episode the stream this phone is making starts at.
     *
     * The stream is built from that second and numbers its own timeline from zero, so everything the
     * set reports about it is shifted back by this before it leaves the session. Without the shift
     * the bar showed 0:0x of a twenty-four minute episode, one press of "+10" sent the TV to ten
     * seconds, and the position written to the episode every five seconds was a few seconds - which
     * is where continue-watching restarted from.
     */
    private var liveStartMs: Long = 0L

    /**
     * The last position the set gave, for the moments it gives none.
     *
     * A set that does not report RelTime answers nothing, and the switches below used to fall back
     * to zero: lowering the volume on such a set restarted the episode from the beginning.
     */
    private var lastReportedMs: Long = 0L
    private var requestedLevel: Int = 100
    private var pendingSeekMs: Long? = null

    /** The link the set was given before this phone started making one, so it can be put back. */
    private var originalUrl: String? = null
    private var originalMime: String? = null
    private var originalLength: Long? = null

    /**
     * True once the set took a stream this phone made and then did not play it: the cast was put back
     * on the link it had, and the level comes from the set's own volume. The bar says so instead of
     * leaving a percentage that nothing is applying.
     */
    @Volatile
    var gainFellBack: Boolean = false
        private set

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
        private set

    /** True when the last failure was this phone's, false when it was the set refusing. */
    var lastFailureIsLocal: Boolean = false
        private set

    /** Hands [video] to the TV and starts it. False when the set refused the stream. */
    suspend fun start(video: Video, title: String, startMs: Long, episodeId: Long): Boolean {
        // A closed session is not a set any more: its relay is null, so streamUrl would build a new
        // one, and the TV would be handed a URL from a server nobody owns and nobody stops. The copy
        // launcher already honours this; the hand-over paths did not.
        if (closed) return false
        lastFailure = null
        lastFailureIsLocal = false
        // A level taken off the set's own volume belongs to the cast that took it. The next episode
        // on the same set starts from the volume he set the television to, not from six decibels
        // under it - which is what a set left turned down played at, with the bar reading 100%,
        // because only taking the level back to 100% ever put it back.
        restoreSetVolume()
        quiet = null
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
        currentTitle = title
        currentVideo = video
        currentEpisodeId = episodeId
        // A new episode is a new file: whatever copy the last one was playing is not this one.
        servedCopy = null
        pendingSeekMs = null
        copyJob?.cancel()
        copyJob = null
        // The stream the last episode was making is not this one's either. It was never stopped
        // here, so its encode kept running into cache/cast-live for a television that had stopped
        // reading it, and liveStartMs kept being added to every position the set reported for the
        // new episode: the bar started at the old episode's second, that second was written into
        // the new episode's record, and the shifted position passed the new episode's length almost
        // at once - so the cast walked forward through episodes by itself.
        stopLiveGain()
        requestedLevel = 100
        // The last position the set gave was the last episode's. Kept, the first level press on the
        // next episode resumed it at the previous episode's second - and that second is what got
        // written into the new episode's record.
        lastReportedMs = 0L
        val mimeType = file?.mimeType ?: CastStreams.mimeOf(video.videoUrl)
        // A level he set before casting is in the stream from its first link, so nothing is swapped
        // under the set while it plays. A single file cannot be turned down as it is served, so the
        // set is given the stream this phone makes at that level from the start; a set that will not
        // take it keeps the plain link, and the level then comes from its own volume.
        gainFellBack = false
        // What the set is given when nothing else is happening, kept before anything is tried: a
        // stream this phone makes can then always be undone, including the one this cast may start
        // on. The level is only ever taken off here, and a set that will not play the phone's stream
        // gets this back.
        originalUrl = url
        originalMime = mimeType
        originalLength = file?.sizeBytes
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
            if (!renderer.setStream(url, mimeType, title, file?.sizeBytes)) {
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
        // A set takes a link and nothing else, so a subtitle can only reach it burned into the
        // picture. That is a copy of its own, made while the episode plays, and the set is moved onto
        // it when it is ready; a burn that fails leaves the cast exactly as it is and says so.
        carrySubtitle(video)
        // Nothing is copied here: a copy is made when the level is asked for, and a burn only when a
        // subtitle is carried. This comment used to describe a copy started at cast time, which the
        // code no longer does - the wait it described was a wait on every cast, for a level he may
        // never ask for.
        return true
    }

    /**
     * Asks for the copy the set needs to carry the subtitle it cannot read itself.
     *
     * A set takes a link and nothing else, so a subtitle reaches it burned into the picture. Nothing
     * happens when the switch is off or nothing is selected, and a burn that fails leaves the cast
     * exactly as it is.
     */
    private fun carrySubtitle(video: Video) {
        if (!Injekt.get<FeaturePreferences>().castSubtitles().get()) return
        CastSubtitleSource.current
            ?.takeIf { it.videoUrl == video.videoUrl && it.hasSomething }
            ?.let { prepareBurnedCopy(it, video.headers) }
    }

    /** Waits for the set to stop loading the link it was handed. */
    private suspend fun awaitReady() {
        val deadline = System.currentTimeMillis() + READY_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val state = renderer.transportState()
            if (state != TRANSITIONING) return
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

    /** Whether the set is playing by now. */
    private suspend fun playing(): Boolean {
        repeat(PLAY_CHECKS) {
            if (renderer.transportState() == PLAYING) return true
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
            if (renderer.transportState() == PLAYING) return true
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
        val published = if (CastStreams.isLoopback(url)) {
            server.publishOwn(url, video.headers)
        } else {
            server.publish(url, video.headers)
        } ?: return url
        // Only a playlist comes as segments the phone can rebuild. One file is asked for in ranges,
        // and a range goes through untouched, so the level is not looked for there. An address whose
        // name does not say - a playlist behind …/master or a query, a link with no extension, the
        // phone's own partial download - is settled by asking the answer itself once: leaving it
        // open meant setPercent picked "ready", setQuiet answered "the phone is doing it", and the
        // bar showed a level nothing applied while the set played at full volume.
        val fromAddress = if (CastStreams.mimeOf(url) == HLS_MIME) true else null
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
        server.noteType(url, probed)
        return published
    }

    /** True while the set is playing a stream this phone is making as it plays. */
    val liveStream: Boolean get() = liveGain != null

    /**
     * True once the stream this phone is making has written its last segment and closed the
     * playlist.
     *
     * This is the only end a live cast has: the set's own length is a growing playlist, and the
     * phone's copy of the episode's length is often unknown - so without this the set stopping at
     * the end of a finished stream looked like a set that had gone, and the cast ended there
     * instead of the episode being marked and the next one sent.
     */
    val liveFinished: Boolean get() = liveGain?.settled() == true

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
    val liveWrittenMs: Long get() = liveGain?.let { liveStartMs + it.writtenMs } ?: 0L

    /**
     * What the set itself is doing, from the cast's own poll.
     *
     * A pause pressed on the television's remote never comes through this app's play/pause, so the
     * stream being made kept encoding at real time for the whole pause: this is how it hears it.
     */
    fun notePlaying(playing: Boolean) {
        liveGain?.paused = !playing
    }

    suspend fun play(): Boolean = renderer.play().also { started ->
        // A stream this phone is making produces only while the set is playing.
        if (started) liveGain?.paused = false
    }

    suspend fun pause(): Boolean = renderer.pause().also { paused ->
        if (paused) liveGain?.paused = true
    }

    suspend fun stop() {
        runCatching { renderer.stop() }
    }

    suspend fun seekTo(positionMs: Long): Boolean {
        // A stream being made has no index to seek in: it is stopped and made again from the new
        // position, which is what a transport stream's own seek would have to do anyway.
        if (liveGain != null) {
            val video = currentVideo ?: return false
            val level = requestedLevel
            stopLiveGain()
            val switched = startLiveGain(video, level, positionMs)
            if (switched == LiveSwitch.PLAYING) return true
            // The stream the set was playing was stopped to make this one, so a switch that never
            // got that far leaves it on a link that no longer answers: it goes back to its own link,
            // at the second he asked for.
            if (switched == LiveSwitch.NOT_STARTED && restoreOriginalLink(positionMs)) return true
        }
        if (switching) {
            // A set drops a seek while it loads a new link, so the press is kept and asked for once
            // the copy is playing instead of being lost against a stream that is not open yet.
            pendingSeekMs = positionMs
            return true
        }
        return renderer.seekTo(positionMs)
    }

    suspend fun transportState(): String? = renderer.transportState()

    /** Where the set is and what it is playing, in the episode's own timeline. */
    suspend fun position(): DlnaPosition? {
        val reported = renderer.position() ?: return null
        val start = liveStartMs.takeIf { liveGain != null } ?: return reported.also {
            it.positionMs?.let { position -> lastReportedMs = position }
        }
        return DlnaPosition(
            positionMs = reported.positionMs?.let { it + start },
            durationMs = reported.durationMs?.let { it + start },
        ).also { lastReportedMs = it.positionMs ?: lastReportedMs }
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

        /** The set takes a volume under its lowest step. */
        FLOOR,

        /** The set has neither, so the phone re-encodes the segment's audio quieter. */
        PHONE,
    }

    private var quiet: Quiet? = null

    /**
     * The set's own level, kept the first time this session turns it down, so 100% can put it back.
     *
     * Without it a level of 100% cleared the phone-side gain and left the set quiet: the bar read
     * 100% while the television was still turned down.
     */
    private var volumeBeforeQuiet: Float? = null

    private var volumeDbBeforeQuiet: Int? = null

    /** What the set turned out to accept, or null before anything was asked of it. */
    fun quietMode(): Quiet? = quiet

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
        if (gainFellBack) return true
        // What the set is playing came from this phone, so the level is already in it.
        if (liveGain != null || servedCopy != null) return false
        return DlnaAudioGain.mode == DlnaAudioGain.Mode.FAILED || quiet == Quiet.PHONE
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
        val level = percent.coerceIn(1, 100)
        if (level >= 100) {
            relay?.setGain(100)
            restoreSetVolume()
            quiet = null
            // A copy already being made for a level he has since turned off is cancelled, and the
            // level it was made for is forgotten: it finished after the switch and passed the check
            // in prepareCopy, so the set was moved onto a quieter file while the bar read 100%.
            requestedLevel = 100
            copyJob?.cancel()
            copyJob = null
            // The copy itself lives in the gain object's own scope: cancelling the waiting job above
            // left the encode reading and writing the whole episode for a level he had turned off.
            ProgressiveAudioGain.cancelAll()
            // A stream this phone is making has the level in its own sound - it was baked in when
            // the stream was made - so turning the relay's level off changes nothing on the
            // television: it played on quiet while the bar read 100% and off. The set is put back on
            // the link it had, at the second it is at, the same way back the failed switch takes.
            if (liveGain != null || servedCopy != null) {
                val position = pendingSeekMs ?: position()?.positionMs ?: lastReportedMs
                switching = true
                val restored = try {
                    restoreOriginalLink(position)
                } finally {
                    switching = false
                    pendingSeekMs = null
                }
                if (restored) {
                    stopLiveGain()
                    servedCopy = null
                    gainFellBack = false
                } else {
                    // Nothing to go back to, or the set would not take it: stopping the stream now
                    // would leave the cast dead, so it is left playing at the level it has and the
                    // log says why the bar and the television disagree.
                    logcat(LogPriority.INFO) {
                        "cast gain: the level is off but the phone's stream could not be undone"
                    }
                }
            }
            return Quiet.OFF
        }
        // The bytes pass through this phone, so the level is taken off here first: it is the one
        // place it is certain to be heard, and the set's own volume is left exactly where he put it.
        // The other way round - asking the set and trusting the number it reports back - was what
        // left the sound untouched: a set can report a volume it never actually applies.
        relay?.setGain(level)
        val gainMode = DlnaAudioGain.mode
        if (gainMode != DlnaAudioGain.Mode.UNSUPPORTED && gainMode != DlnaAudioGain.Mode.FAILED) {
            return Quiet.PHONE
        }
        // A single file cannot be turned down as it is served, so the level goes into a copy of it
        // made here. A copy already made is played at once; one that is not is made now, and the
        // set is moved onto it the second it is ready. The bar shows how far that has got.
        val video = currentVideo
        // Only a stream known to be one file takes the copy road: an address that says nothing about
        // itself used to be treated as a file, and a playlist then fell in here, failed to copy and
        // left the bar reporting a level the set never had.
        if (video != null && DlnaAudioGain.isSegmented() == false && castGainProgressive()) {
            requestedLevel = level
            // A stream this phone makes as it plays: no preparation at all, the level is in the
            // sound from the first second. The copy below is only for what cannot be streamed.
            when (startLiveGain(video, level)) {
                LiveSwitch.PLAYING -> return Quiet.PHONE
                LiveSwitch.NOT_TAKEN -> Unit
                LiveSwitch.NOT_STARTED -> {
                    // The stream this phone was making was stopped on the way here, so the set is
                    // left on a playlist that no longer answers. It gets the link it had before,
                    // at the second it is at, while the copy below is being made.
                    restoreOriginalLink(pendingSeekMs ?: position()?.positionMs ?: lastReportedMs)
                    val copy = copyFor(level)
                    if (copy != null) {
                        launchCopy { switchToCopy(copy) }
                    } else {
                        prepareCopy(level)
                    }
                    return Quiet.PHONE
                }
            }
        }
        // This stream cannot be rebuilt here, so this stage steps out of the way and the set is
        // asked for the level instead: the level is taken off once, not twice.
        relay?.setGain(100)
        val mode = quiet ?: probeQuiet().also { quiet = it }
        when (mode) {
            Quiet.DB -> {
                if (volumeDbBeforeQuiet == null) volumeDbBeforeQuiet = renderer.volumeDb()
                renderer.setVolumeDb(dbFor(level))
            }
            Quiet.FLOOR -> {
                if (volumeBeforeQuiet == null) volumeBeforeQuiet = renderer.volume()
                renderer.setVolume(0f)
            }
            else -> Unit
        }
        return mode
    }

    /**
     * Asks the set by result which of the three it accepts.
     *
     * Nothing is changed unless the level it is at now can be read first. The old probe changed the
     * level and then restored it only when the set reported what it had before, so a set that
     * reports nothing was left at the probe's own level, or at zero, at a volume he never chose.
     * Probing by turning it down and hoping is worse than not probing: a set that will not say where
     * it is keeps its volume and the level comes from somewhere else.
     */
    private suspend fun probeQuiet(): Quiet {
        val dbBefore = renderer.volumeDb()
        if (dbBefore != null && renderer.setVolumeDb(dbFor(80))) {
            val dbAfter = renderer.volumeDb()
            if (dbAfter != null && dbAfter < dbBefore) return Quiet.DB
            // The set took the command and stayed where it was: the level it had is put back, so a
            // set that cannot do it is not left quieter than he set it.
            renderer.setVolumeDb(dbBefore)
        }
        val floorBefore = renderer.volume()
        if (floorBefore != null && renderer.setVolume(0f)) {
            val floorAfter = renderer.volume()
            if (floorAfter != null && floorAfter < floorBefore) return Quiet.FLOOR
            renderer.setVolume(floorBefore)
        }
        return Quiet.PHONE
    }

    /**
     * Puts the set back where it was before this session turned it down.
     *
     * A set that never reported a level is not touched: there is nothing to put back, and a guess at
     * what it was is exactly what leaves it somewhere he did not put it.
     */
    private suspend fun restoreSetVolume() {
        volumeDbBeforeQuiet?.let { db ->
            volumeDbBeforeQuiet = null
            renderer.setVolumeDb(db)
        }
        volumeBeforeQuiet?.let { volume ->
            volumeBeforeQuiet = null
            renderer.setVolume(volume)
        }
    }

    /** A percentage of the set's own level as the dB volume that means the same thing. */
    private fun dbFor(percent: Int): Int =
        (20.0 * log10(percent.coerceIn(1, 100) / 100.0) * 256.0).toInt()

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
     * [LiveSwitch.NOT_STARTED] when the stream cannot be made and the caller falls back to a copy,
     * [LiveSwitch.NOT_TAKEN] when the set was moved onto it and did not play it - the link it had is
     * put back at the second it was at, and the level is left to the set's own volume.
     */
    private suspend fun startLiveGain(video: Video, level: Int, atMs: Long? = null): LiveSwitch {
        val relay = relay ?: return LiveSwitch.NOT_STARTED
        // Read before the stream it is playing is stopped: that stream numbers its own timeline from
        // the second it was started at, and position() is what puts that second back.
        val position = atMs ?: pendingSeekMs ?: position()?.positionMs ?: lastReportedMs
        stopLiveGain()
        val live = LiveCastGain.start(context, Uri.parse(video.videoUrl), level, position, video.headers)
            ?: return LiveSwitch.NOT_STARTED
        val url = relay.publishLive(live) ?: run {
            live.stop()
            return LiveSwitch.NOT_STARTED
        }
        liveGain = live
        liveStartMs = position
        // Nothing is said to the set until the stream has something behind it. The set used to be
        // handed the address the moment it was published, and for the first seconds the relay
        // answered "not ready": a renderer told to play that stops, does not retry, and the cast
        // died on the TV. If the first segment does not close, the set is never touched at all and
        // the copy path takes over.
        val started = withTimeoutOrNull(LIVE_READY_TIMEOUT_MS) {
            while (live.ready < 1 && live.failed == null) delay(100)
            live.failed == null
        } ?: false
        if (!started) {
            logcat(LogPriority.INFO) {
                "cast gain: the stream did not start, the set keeps the original link"
            }
            stopLiveGain()
            return LiveSwitch.NOT_STARTED
        }
        // The set is given a playlist, not a file: it plays each closed segment while the next is
        // still being made, and a length would be a promise this phone cannot keep.
        val accepted = renderer.setStream(url, HLS_MIME, currentTitle, null)
        if (!accepted) {
            // The set is stopped before it is handed another link, so a set that refuses the
            // playlist is left stopped with nothing playing: the cast drops off the television while
            // the app still shows it as casting. Its own link is put back first, and only then does
            // the copy below get its turn - a set that will not take a playlist often takes a file.
            logcat(LogPriority.INFO) { "cast gain: the set refused hls, putting its link back" }
            restoreOriginalLink(position)
            stopLiveGain()
            return LiveSwitch.NOT_STARTED
        }
        logcat(LogPriority.INFO) { "cast gain: hls accepted by the set" }
        switching = true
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
        if (playing) {
            // The set is playing the stream this phone made, at the level: whatever an earlier
            // attempt ended in, the level is being applied now and the bar must not keep saying it
            // cannot be - which sent him to the television's own volume and left him with both.
            gainFellBack = false
            return LiveSwitch.PLAYING
        }
        logcat(LogPriority.INFO) { "cast gain: the set did not play the stream, putting its link back" }
        // Put back before the stream is stopped: the link is what the set is being moved off.
        val restored = restoreOriginalLink(position)
        stopLiveGain()
        gainFellBack = true
        if (!restored) {
            logcat(LogPriority.INFO) { "cast gain: there was no earlier link to put back" }
        }
        return LiveSwitch.NOT_TAKEN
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
        if (!renderer.setStream(url, mime, currentTitle, originalLength)) return false
        awaitReady()
        renderer.seekTo(position)
        if (!reached(position)) renderer.seekTo(position)
        if (!playing()) renderer.play()
        return true
    }

    /** Stops the stream being made, if there is one: nothing keeps encoding for nobody. */
    private fun stopLiveGain() {
        liveGain?.stop()
        liveGain = null
        liveStartMs = 0L
        relay?.stopLive()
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
            val copy = SubtitleBurn.await(
                context,
                subtitle,
                headers,
                DlnaAudioGain.percent,
                currentEpisodeId,
            )
            // A burn that fails leaves the cast exactly as it is. There was a note kept here for a
            // bar that never read it, in English; the cast already reports a failed start through
            // lastFailure, and a burn is not that, so nothing is claimed rather than claimed wrongly.
            if (copy == null) return@launch
            if (currentVideo?.videoUrl != subtitle.videoUrl) return@launch
            switchToCopy(copy)
        }
    }

    /** Whether a copy for [level] is already there, or is being made right now. */
    private fun copyFor(level: Int): File? {
        val video = currentVideo ?: return null
        return ProgressiveAudioGain.cachedFile(context, video.videoUrl, level, currentEpisodeId)
    }

    /**
     * Starts work on the copy scope and keeps the job, so close() can end it.
     *
     * The job of a switch onto a copy that was already made was dropped: the scope was never
     * cancelled, so the switch went on running after the session closed, and the only thing that
     * kept it away from the set was the relay it looked up being null by then. Nothing is started
     * here after close either.
     */
    private fun launchCopy(block: suspend () -> Unit) {
        if (closed) return
        copyJob = copyScope.launch { block() }
    }

    /** Asks for the copy at [level], and points the set at it the moment it is ready. */
    private fun prepareCopy(level: Int) {
        val video = currentVideo ?: return
        if (copyJob?.isActive == true) return
        val headers = video.headers
        copyJob = copyScope.launch {
            val copy = ProgressiveAudioGain.await(context, video.videoUrl, headers, level, currentEpisodeId)
            if (copy == null) {
                // Nothing took the level off: not the relay, not a stream from this phone, and not a
                // copy. Without this the bar went on showing a level the set never had, with no word
                // about it - gainGivenUp() is what puts "use the TV's volume" there.
                if (requestedLevel == level) gainFellBack = true
                return@launch
            }
            // A level he has already moved on from is not the one the set is put on.
            if (requestedLevel != level) return@launch
            if (servedCopy?.path == copy.path) return@launch
            switchToCopy(copy)
        }
    }

    /**
     * Moves the set onto the copy, at the second it was at.
     *
     * The copy carries the same timeline as the source, so the position it was watching is the same
     * position in it. The set is given the new link, waited for, put back where it was, and started:
     * a set that drops a seek while it loads is asked for it once more.
     */
    private suspend fun switchToCopy(copy: File) {
        val link = relay?.publishFile(Uri.fromFile(copy), "video/mp4") ?: return
        // Where he is, taken before the set is touched: the copy carries the same timeline, so the
        // second he was at is the second to come back to.
        val position = pendingSeekMs ?: position()?.positionMs ?: lastReportedMs
        switching = true
        val playing = try {
            // A set that will not take the link is a set that has already stopped what it was
            // playing - setStream stops it first - so this is not a place to return from: it fell
            // through here and left the television on nothing, with the original link never put
            // back. It is answered as "not playing" and the restore below does its work.
            if (renderer.setStream(link, "video/mp4", currentTitle, copy.length())) {
                awaitReady()
                renderer.seekTo(position)
                if (!reached(position)) renderer.seekTo(position)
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
            restoreOriginalLink(position)
            gainFellBack = true
        } else {
            // The set is on the copy now, so a stream this phone was making for it is serving nobody:
            // it was still encoding a segment every few seconds for a television that had moved on.
            stopLiveGain()
            // A copy is the level applied: an earlier refusal is not this cast's answer any more.
            gainFellBack = false
        }
    }

    suspend fun close() {
        // The set is given its own volume back on the way out: a cast that ends with it turned down
        // would leave the television quieter than he set it, long after the app is done with it.
        restoreSetVolume()
        quiet = null
        closed = true
        stopLiveGain()
        copyJob?.cancel()
        copyJob = null
        // The scope itself, not only the job it last held: a switch started a moment before this
        // call was never in that field, and it outlived the session.
        copyScope.cancel()
        servedCopy = null
        ProgressiveAudioGain.clear(context)
        relay?.stop()
        relay?.clear()
        relay = null
    }
}

/** The type a link has to have to arrive as segments this phone can rebuild. */
private const val HLS_MIME = "application/vnd.apple.mpegurl"

/** How many presses the dB range is worth, so a narrow range still moves in visible steps. */
private const val DB_STEPS_ACROSS_RANGE = 20

/** How many times a set is asked for its dB volume before it is taken to have none. */
private const val SUPPORT_ASKS = 3

/** How long a set is given to load the link it was handed. */
private const val READY_TIMEOUT_MS = 10_000L

/** How long the first segment of a live-gain stream is given before the set is left alone. */
private const val LIVE_READY_TIMEOUT_MS = 8_000L

/** How often the set is asked what it is doing while it settles. */
private const val POLL_MS = 300L

/** How many times the position is read back before the seek counts as dropped. */
private const val SEEK_CHECKS = 4

/** A position within this of the one asked for counts as the set having taken it. */
private const val SEEK_TOLERANCE_MS = 1_500L

/** How many times the set is asked what it is doing before play is pressed again. */
private const val PLAY_CHECKS = 6

private const val TRANSITIONING = "TRANSITIONING"
private const val PLAYING = "PLAYING"
