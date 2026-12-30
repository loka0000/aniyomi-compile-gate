package eu.kanade.presentation.theme

import androidx.compose.ui.graphics.Color

/**
 * Fixed colours for two elements on the series page, chosen by Mustafa: they have to read the same
 * whatever theme is selected, and they have to be distinguishable from each other.
 *
 * Both values were checked against the app's dark surface (#1B1A1F): the red reaches 4.9:1 and the
 * gold text 8:1 on its own tint, so neither turns muddy in dark mode.
 */
object InstinctColors {

    /** The next episode that has not aired yet: red, in every theme. */
    val UpcomingEpisode = Color(0xFFFF5252)

    /** The availability box: a light gold tint, a gold edge and gold text. */
    val AvailabilityGold = Color(0xFFE0B04A)
    val AvailabilityGoldText = Color(0xFFF0C46B)

    /** The tint the box is filled with, light enough to keep the gold text readable. */
    val AvailabilityGoldSurface = Color(0xFFE0B04A).copy(alpha = 0.14f)

    /** A part that is over: the same gold, dimmed, so it stays readable but stops asking for a look. */
    val AvailabilityGoldDim = Color(0xFF9A8A63)

    /** The edge, so the box reads as its own element on a dark background. */
    val AvailabilityGoldBorder = Color(0xFFE0B04A).copy(alpha = 0.45f)
}
