package eu.kanade.tachiyomi.ui.player.engine

import android.view.View
import kotlinx.coroutines.flow.StateFlow

/**
 * The surface the player UI drives, independent of the playback library underneath it.
 *
 * Implementations own their player object and translate between it and [PlayerEngineState], so the
 * Compose controls, gestures and settings never touch libmpv or Media3 directly.
 */
interface PlayerEngine {

    val type: PlayerEngineType

    val state: StateFlow<PlayerEngineState>

    /** The view that renders video; attach it to the player container. */
    val view: View

    /**
     * @param audioUri a sound stream that comes apart from the picture, for a source that hands its
     * sound separately. Engines that add tracks after the file loads leave it to that path.
     */
    fun setMedia(
        uri: String,
        headers: Map<String, String> = emptyMap(),
        startPositionMs: Long = 0L,
        autoPlay: Boolean = true,
        audioUri: String? = null,
        cacheKey: String? = null,
        subtitles: List<SubtitleSource> = emptyList(),
    )

    /**
     * Tells the engine that [uri] answers with a playlist rather than a file, so nothing about it is
     * kept: a kept playlist is handed back unchanged on every refresh. An engine that keeps nothing
     * has nothing to do here.
     */
    fun markPlaylist(uri: String, mimeType: String? = null) = Unit

    /**
     * Tells the engine that [uri] is a file again, whatever an earlier link under its key was: a
     * remembered playlist is never kept, so a plain episode that shares a key with a manifest one
     * was played from the network on every open and the buffer setting did nothing for it.
     */
    fun markFile(uri: String) = Unit

    fun play()

    fun pause()

    fun togglePlayPause()

    /**
     * @param exact land on the requested frame rather than the nearest keyframe. Slower, because
     * the decoder has to walk forward from the keyframe before it; smooth seeking leaves it false.
     */
    fun seekTo(positionMs: Long, exact: Boolean = false)

    fun seekBy(offsetMs: Long, exact: Boolean = false)

    fun setPlaybackSpeed(speed: Float)

    /** Keeps the audio pitch natural while the speed changes. */
    fun setPitchCorrection(enabled: Boolean)

    fun setVolume(volume: Float)

    /**
     * Selects a sound track, or turns sound off when [trackId] is null.
     *
     * Nullable for the same reason as [selectSubtitleTrack]: the sheet offers «Off» first, and a
     * non-null parameter had no way to express it.
     */
    fun selectAudioTrack(trackId: String?)

    fun selectSubtitleTrack(trackId: String?)

    /**
     * @param mimeType the subtitle format the caller already knows, from the file's own name. A
     * picked file's address has no extension, so the address alone cannot say what it holds.
     */
    fun addExternalSubtitle(uri: String, label: String, mimeType: String? = null)

    fun addExternalAudio(uri: String, label: String)

    fun setSubtitleDelay(delayMs: Long)

    fun setSubtitleScale(scale: Float)

    fun setAspectRatio(mode: AspectRatioMode)

    fun setScreenOrientationLock(orientation: ScreenOrientation)

    fun release()

    enum class AspectRatioMode { FIT, STRETCH, CROP, RATIO_16_9, RATIO_4_3, RATIO_9_16, RATIO_1_1 }

    enum class ScreenOrientation { FREE, PORTRAIT, LANDSCAPE, REVERSE_LANDSCAPE }
}

/**
 * A subtitle the episode brought with it: where the file is, and the name the sheet shows for it.
 *
 * The engine is handed these with the picture, the way it is handed the episode's own sound, so a
 * source that offers subtitles has them on the engine that plays and not only on libmpv.
 */
data class SubtitleSource(val uri: String, val label: String)
