package eu.kanade.tachiyomi.ui.player.engine

/** A selectable audio or subtitle track, normalised across engines. */
data class EngineTrack(
    val id: String,
    val label: String,
    val language: String?,
    val isSelected: Boolean,
    val isExternal: Boolean = false,
)

/**
 * What the engine knows about the streams it is playing, for the statistics panel.
 *
 * Engines fill in the fields they can report; anything they cannot is left at its default and the
 * panel skips it.
 */
data class EngineStats(
    val containerMimeType: String? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val frameRate: Float = 0f,
    val videoBitrate: Int = 0,
    val audioBitrate: Int = 0,
    val droppedFrames: Int = 0,
)

/** Everything the player UI needs to render without knowing which engine is behind it. */
data class PlayerEngineState(
    val isReady: Boolean = false,
    /**
     * Which media item this state belongs to: it changes when a new one is opened, and never while
     * the same one plays. A screen that does one-off work per episode keys on this, so a re-buffer
     * mid-playback does not run it again.
     */
    val itemGeneration: Long = 0L,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = true,
    val hasEnded: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val bufferedMs: Long = 0L,
    val playbackSpeed: Float = 1f,
    val volume: Float = 1f,
    val audioTracks: List<EngineTrack> = emptyList(),
    val subtitleTracks: List<EngineTrack> = emptyList(),
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val stats: EngineStats = EngineStats(),
    val errorMessage: String? = null,
)
