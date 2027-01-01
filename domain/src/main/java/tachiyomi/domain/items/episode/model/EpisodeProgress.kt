package tachiyomi.domain.items.episode.model

/**
 * Whether an episode counts as finished.
 *
 * The library card and the continue-watching bar each had their own answer - one asked for a fixed
 * 98% of the file, the other for the very last second - so at 99% the card moved on to the next
 * episode while the bar still showed him inside this one. This is the one definition now.
 *
 * [threshold] is the progress he chose in the player for "mark as watched", passed in by the caller
 * because this module has no business reading his preferences. Marked seen always wins, and an
 * episode of unknown length is never finished by position alone.
 */
fun Episode.isFinished(threshold: Float): Boolean {
    if (seen) return true
    // An episode whose length was never learned has no end to be near, so its position alone cannot
    // say it is over; it stays in the row until the engine reports a length or he marks it watched.
    return reachedEnd(lastSecondSeen, totalSeconds, threshold)
}

/**
 * Whether a position has reached the end of an episode for [threshold] - the one rule every reader
 * uses, so the screens and the player cannot disagree about the same episode.
 *
 * Within a few seconds of the end is the end, whatever the threshold says: the save lands where the
 * player was when he left, and that can be a second or two short of the mark. At a threshold of 100%
 * that difference is the whole thing - the cards said the episode was finished while the player
 * needed the literal last millisecond and never marked it.
 */
fun reachedEnd(lastSecondSeen: Long, totalSeconds: Long, threshold: Float): Boolean {
    if (totalSeconds <= 0L) return false
    val point = totalSeconds * threshold.coerceIn(0f, 1f)
    // Within a few seconds of the end is the end, whatever the threshold says. The save lands where
    // the player was when he left, and that can be a second or two short of the mark - an episode he
    // finished came back to the row as unfinished, with a bar at 99%, because the threshold was
    // higher than the second the save happened to catch.
    // The grace is capped at a twentieth of the file as well: a flat five seconds is a third of a
    // fifteen second clip, and he keeps short clips in the videos folder - a clip he did not finish
    // would be marked watched and its file deleted.
    val grace = minOf(NEAR_END_MS, (totalSeconds / 20L).coerceAtLeast(0L))
    return lastSecondSeen >= point || totalSeconds - lastSecondSeen <= grace
}

/** How close to the end counts as the end, for a save that lands a moment before the file ends. */
private const val NEAR_END_MS = 5_000L

/**
 * The watched position in seconds, for a screen that prints it.
 *
 * The column itself holds milliseconds, because that is what the player and the cast write into it;
 * dividing here keeps every screen from doing its own arithmetic on a unit it cannot see.
 */
val Episode.watchedSeconds: Double
    get() = lastSecondSeen / 1000.0

/** The episode's length in seconds, for a screen that prints it. The column holds milliseconds. */
val Episode.lengthSeconds: Double
    get() = totalSeconds / 1000.0
