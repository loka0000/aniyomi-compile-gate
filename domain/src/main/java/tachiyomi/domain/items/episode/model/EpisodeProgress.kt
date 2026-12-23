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
fun Episode.isFinished(threshold: Float): Boolean =
    seen || (totalSeconds > 0L && lastSecondSeen >= totalSeconds * threshold.coerceIn(0f, 1f))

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
