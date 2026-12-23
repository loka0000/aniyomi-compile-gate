package eu.kanade.tachiyomi.ui.player

/**
 * Where an episode starts, in one place.
 *
 * The player has had this rule for a while: an episode that is at its end starts again from the
 * beginning, and the "preserve watching position" setting overrides even that. The cast road passed
 * the stored second straight through, so an episode that was already finished was sent to the set
 * at its last second, the set reported the end at once and the cast advanced - walking forward
 * through watched episodes instead of playing the one that was sent.
 *
 * One helper for the phone, the cast and the external players, so the three cannot disagree again.
 * The position is in the unit it is given, which is milliseconds on every road here.
 */
object EpisodeResume {
    /** Whether [lastSecondSeen] is at or past the end of an episode that is [totalSeconds] long. */
    fun atTheEnd(lastSecondSeen: Long, totalSeconds: Long): Boolean =
        totalSeconds > 0L && lastSecondSeen.toDouble() >= totalSeconds * END_OF_EPISODE_FRACTION

    /** The position an episode starts at, honouring the "preserve watching position" setting. */
    fun positionMs(
        lastSecondSeen: Long,
        totalSeconds: Long,
        preserveWatchingPosition: Boolean,
    ): Long = if (atTheEnd(lastSecondSeen, totalSeconds) && !preserveWatchingPosition) {
        0L
    } else {
        lastSecondSeen
    }
}
