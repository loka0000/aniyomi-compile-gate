package eu.kanade.tachiyomi.ui.player.controls

import kotlinx.coroutines.flow.MutableStateFlow

/** What the cast device is doing right now, for the bar on the series page and in the library. */
data class CastStatus(
    val deviceName: String,
    val title: String,
    val subtitle: String,
    val positionMs: Long,
    val durationMs: Long,
    val playing: Boolean,
    val volume: Float,
    /**
     * Whether there is a queue to move through. The queue belongs to the player that started the
     * cast and is dropped when that player closes, and the bar's next and previous then did nothing
     * at all while still looking pressable.
     */
    val canSwitch: Boolean = false,
    /** The set's own mute, so silence is shown as silence and not as a volume of zero. */
    val muted: Boolean = false,
    /**
     * Whether the set has a volume this phone can drive at all. A DLNA set with no RenderingControl
     * service answers nothing about its volume, and the bar drew a slider and a mute for it that did
     * nothing: every press was dropped because the bar only shows what the set reports back.
     */
    val volumeSupported: Boolean = true,
    /** The set's volume under its own steps, in 1/256 dB, when it has one. */
    val volumeDb: Int? = null,
    /** The range that volume may take. Both null: the set has no volume under its steps. */
    val volumeDbMin: Int? = null,
    val volumeDbMax: Int? = null,
    val posterUrl: String? = null,
    /** The set is still connected but has stopped reporting a position; the numbers are the last good ones. */
    val lost: Boolean = false,
    /** How far the sound is taken down before the set plays it; 100 is the stream as it came. */
    val gainPercent: Int = 100,
    /** How that is being done: OFF, DB, FLOOR, or PHONE when this phone re-encodes the audio. */
    val gainMode: String = "OFF",
    /** The phone cannot re-encode this stream, so nothing below the set's steps is possible. */
    val gainUnsupported: Boolean = false,
    /**
     * Whether a level below the set's own floor can be asked for at all. A Chromecast fetches the
     * link itself, so the bytes never pass through this phone and nothing here can be re-encoded:
     * the row was still drawn, moved a number that did nothing and published it on every tick.
     */
    val gainAvailable: Boolean = true,
    /** How far a copy of a single-file stream has got, or null when none is being made. */
    val gainPreparing: Int? = null,
    /**
     * The episode the set is on, so a player can tell whether this status is about what it is
     * showing. The cast can move on - the TV reaching the end of an episode, a press of next - while
     * the phone's player stays where it was, and feeding that player the new episode's position and
     * length put one episode's clock on another episode's screen.
     */
    val episodeId: Long = -1L,
)

/**
 * Filled by [eu.kanade.tachiyomi.ui.player.cast.CastController], which owns the cast session for the
 * whole app; null when nothing is being cast.
 */
object CastStatusHolder {
    val state = MutableStateFlow<CastStatus?>(null)

    /** Set while a TV is being picked or connected; empty while its name is not known yet. */
    val connecting = MutableStateFlow<String?>(null)
}
