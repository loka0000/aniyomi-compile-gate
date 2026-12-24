package eu.kanade.tachiyomi.ui.player

import eu.kanade.tachiyomi.ui.player.settings.AudioChannels
import `is`.xyz.mpv.MPVLib

/**
 * The audio filter chain, in one place, because more than one screen writes it.
 *
 * The time-stretcher is kept in the chain from the start rather than being inserted when the speed
 * leaves 1x. Inserting it is a rebuild of the whole audio chain, which is the gap in the sound and
 * the hiccup in the picture at both ends of a held speed boost. With it already there, a speed
 * change only changes its rate, the way ExoPlayer changes a running audio processor. At normal
 * speed it passes the sound through untouched.
 */
object AudioChain {

    /** mpv's time-stretcher: keeps the voice natural while the rate moves. */
    private const val TIME_STRETCH = "scaletempo2"

    /**
     * Writes the chain for the chosen channel mode, keeping the stretcher in it while pitch
     * correction is on. With it off the sound is meant to follow the rate, so the stretcher is
     * left out and mpv resamples instead, which also needs no rebuild at a speed change.
     */
    fun apply(channels: AudioChannels, pitchCorrection: Boolean) {
        val reversed = channels.property == "af"
        if (reversed) {
            // Reversing the channels is itself a filter, so the channel mode goes back to its
            // default and the two live together in the chain. That default is the safe one: it
            // downmixes to a layout the output can take, where plain "auto" asks for the source's
            // own layout and can leave a 7.1 stream with no sound at all.
            MPVLib.setPropertyString(AudioChannels.AutoSafe.property, AudioChannels.AutoSafe.value)
        } else {
            MPVLib.setPropertyString(channels.property, channels.value)
        }
        val filters = buildList {
            if (pitchCorrection) add(TIME_STRETCH)
            if (reversed) add(channels.value)
        }
        MPVLib.setPropertyString("af", filters.joinToString(","))
    }
}
