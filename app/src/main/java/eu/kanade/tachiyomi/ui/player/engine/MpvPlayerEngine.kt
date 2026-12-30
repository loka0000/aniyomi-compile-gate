package eu.kanade.tachiyomi.ui.player.engine

import android.view.View
import eu.kanade.tachiyomi.ui.player.AniyomiMPVView
import `is`.xyz.mpv.MPVLib
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * libmpv implementation of [PlayerEngine].
 *
 * The Aniyomi player keeps libmpv for the settings that only it provides (mpv settings, gpu-next,
 * audio delay, video filters, HW+ decoder). Everything else runs on the Media3 engine by default.
 *
 * The player itself drives libmpv directly for the actions it already knew how to send - it loads
 * the file, seeks and adds tracks with [MPVLib] commands of its own - so most of what is below is
 * the interface answered honestly rather than the path playback actually takes. Anything here that
 * is wrong is wrong for whoever routes through it next, so the two commands that used to be wrong
 * are fixed rather than left as a trap.
 */
class MpvPlayerEngine(
    private val mpvView: AniyomiMPVView,
) : PlayerEngine {

    // Off the main thread: the poll reads properties through JNI, each of which takes mpv's core
    // lock, and doing that on Main four times a second competed with drawing the video.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(PlayerEngineState())
    override val state: StateFlow<PlayerEngineState> = _state.asStateFlow()

    override val type: PlayerEngineType = PlayerEngineType.MPV

    override val view: View get() = mpvView

    /**
     * Set in [release] before the poller is cancelled. Cancelling is cooperative and [refreshState]
     * has no suspension point, so without this the 500 ms poller could be inside its property reads
     * while the core is destroyed underneath it.
     */
    @Volatile
    private var released = false

    private var pollJob: Job = scope.launch {
        while (true) {
            refreshState()
            delay(500L)
        }
    }

    // A separate sound stream is not taken here: libmpv is told about every audio track with
    // "audio-add" once the file has loaded, which is where it can still pick between them.
    override fun setMedia(
        uri: String,
        headers: Map<String, String>,
        startPositionMs: Long,
        autoPlay: Boolean,
        audioUri: String?,
        cacheKey: String?,
        // mpv is given these by setupTracks, where they go through sub-add with the file's own
        // tracks; nothing here needs them.
        subtitles: List<SubtitleSource>,
    ) {
        if (headers.isNotEmpty()) {
            val fields = headers.entries.joinToString(",") { (key, value) -> "$key: $value" }
            MPVLib.setPropertyString("http-header-fields", fields)
        }
        // The position goes on as mpv's own "start" option, before the file is opened. A seek issued
        // right after "loadfile" runs before there is anything loaded to seek in, and mpv drops it,
        // so the episode started from the beginning instead of where he stopped.
        MPVLib.setPropertyDouble("start", startPositionMs.coerceAtLeast(0L) / 1000.0)
        MPVLib.command(arrayOf("loadfile", uri, "replace"))
        setPaused(!autoPlay)
        refreshState()
    }

    override fun play() = setPaused(false)

    override fun pause() = setPaused(true)

    override fun togglePlayPause() = setPaused(mpvView.paused != false)

    private fun setPaused(paused: Boolean) {
        MPVLib.setPropertyString("pause", if (paused) "yes" else "no")
        // What was just set is published here; nothing is read back. refreshState reads five
        // properties and each one takes mpv's core lock, on the thread that pressed the button -
        // which is the main thread, at the moment the picture must not stutter. The half-second
        // poller reports everything else, the same way it does after a seek or a speed change.
        _state.update { it.copy(isPlaying = !paused) }
    }

    override fun seekTo(positionMs: Long, exact: Boolean) {
        // No read-back: four blocking property reads on the caller's thread, at the moment the
        // seek is issued, is a main-thread stall right where the stutter is felt.
        val mode = if (exact) "absolute" else "absolute+keyframes"
        MPVLib.command(arrayOf("seek", (positionMs.coerceAtLeast(0L) / 1000.0).toString(), mode))
    }

    override fun seekBy(offsetMs: Long, exact: Boolean) {
        val mode = if (exact) "relative+exact" else "relative+keyframes"
        MPVLib.command(arrayOf("seek", (offsetMs / 1000.0).toString(), mode))
    }

    override fun setPlaybackSpeed(speed: Float) {
        // No read-back here: this runs on the main thread, on the very moment the speed changes,
        // and every property read takes mpv's core lock. The half-second poller reports the change
        // instead, and the speed badge comes from the player's own state, not from mpv.
        MPVLib.setPropertyDouble("speed", speed.coerceIn(0.25f, 4f).toDouble())
    }

    override fun setPitchCorrection(enabled: Boolean) {
        MPVLib.setPropertyBoolean("audio-pitch-correction", enabled)
    }

    override fun setVolume(volume: Float) {
        val level = volume.coerceIn(0f, 1f)
        MPVLib.setPropertyInt("volume", (level * 100f).toInt())
        // What was just set is published here, as in setPaused: a slider drag calls this many times a
        // second, and refreshState reads five properties through JNI, each taking mpv's core lock,
        // on the main thread. The poller reports anything else that changed.
        _state.update { it.copy(volume = level) }
    }

    override fun selectAudioTrack(trackId: String?) {
        if (trackId == null) {
            // The value mpv documents for turning sound off, the same one subtitles use below.
            MPVLib.setPropertyString("aid", "no")
        } else {
            trackId.toIntOrNull()?.let { MPVLib.setPropertyInt("aid", it) }
        }
        // No read-back: the poller reports the track list and the selection, and this runs on the
        // main thread from the track sheet.
    }

    override fun selectSubtitleTrack(trackId: String?) {
        // "no" is the value mpv documents for turning subtitles off; 0 is not a track id and was
        // written here as if it were.
        val id = trackId?.toIntOrNull()
        if (id == null) {
            MPVLib.setPropertyString("sid", "no")
        } else {
            MPVLib.setPropertyInt("sid", id)
        }
    }

    // Not the path a picked file takes: applySubtitle, applyAudio and addSubtitleFile call MPVLib
    // directly with «cached» (PlayerViewModel), and only Media3 goes through the engine method. So
    // these two are the interface's shape and nothing more - do not read «select» here as what the
    // player does, and do not route the calls through them without deciding cached versus select on
    // a device.
    override fun addExternalSubtitle(uri: String, label: String, mimeType: String?) {
        MPVLib.command(arrayOf("sub-add", uri, "select", label))
    }

    override fun addExternalAudio(uri: String, label: String) {
        MPVLib.command(arrayOf("audio-add", uri, "select", label))
    }

    override fun setSubtitleDelay(delayMs: Long) {
        MPVLib.setPropertyDouble("sub-delay", delayMs / 1000.0)
    }

    override fun setSubtitleScale(scale: Float) {
        MPVLib.setPropertyDouble("sub-scale", scale.toDouble())
    }

    override fun setAspectRatio(mode: PlayerEngine.AspectRatioMode) {
        val value = when (mode) {
            PlayerEngine.AspectRatioMode.FIT -> "no"
            // Stretching is keepaspect off, and the override stays off with it: "yes" is not a value
            // video-aspect-override takes, so mpv ignored it and a ratio set earlier stayed on.
            PlayerEngine.AspectRatioMode.STRETCH -> "no"
            PlayerEngine.AspectRatioMode.CROP -> "no"
            PlayerEngine.AspectRatioMode.RATIO_16_9 -> "16:9"
            PlayerEngine.AspectRatioMode.RATIO_4_3 -> "4:3"
            // The other way round, and square, for the vertical series he watches: a ratio is a
            // ratio to mpv, so the same property carries them all.
            PlayerEngine.AspectRatioMode.RATIO_9_16 -> "9:16"
            PlayerEngine.AspectRatioMode.RATIO_1_1 -> "1:1"
        }
        MPVLib.setPropertyString("keepaspect", if (mode == PlayerEngine.AspectRatioMode.STRETCH) "no" else "yes")
        MPVLib.setPropertyString("video-aspect-override", value)
        // Crop fills the screen and cuts what overflows, the same result Media3's zoom resize mode gives.
        MPVLib.setPropertyDouble("panscan", if (mode == PlayerEngine.AspectRatioMode.CROP) 1.0 else 0.0)
    }

    override fun setScreenOrientationLock(orientation: PlayerEngine.ScreenOrientation) = Unit

    override fun release() {
        released = true
        pollJob.cancel()
        MPVLib.command(arrayOf("stop"))
    }

    private fun refreshState() {
        if (released) return
        val durationMs = (mpvView.duration ?: 0) * 1000L
        val positionMs = (mpvView.timePos ?: 0) * 1000L
        _state.update { previous ->
            previous.copy(
                isReady = durationMs > 0L,
                isPlaying = mpvView.paused == false,
                isBuffering = false,
                // A known length is demanded of both branches. mpv's flag can still be true from
                // the file before when a freshly built engine takes its first reading, and on its
                // own that published "ended" for an episode that had barely started; the length is
                // what says a file is actually loaded. No tolerance either: a second of slack
                // marked the episode ended while its last second was still playing.
                hasEnded = durationMs > 0L &&
                    (mpvView.eofReached ?: (positionMs >= durationMs)),
                positionMs = positionMs,
                durationMs = durationMs,
                videoHeight = mpvView.videoH ?: 0,
            )
        }
    }
}
