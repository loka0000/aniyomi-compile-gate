package eu.kanade.presentation.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color

/**
 * The two colours of the library badges, pinned: the count of episodes he has not watched yet and
 * the count he has downloaded keep the app's own blue and green whatever theme is chosen, and only
 * the dark and the light mode pick a different pair.
 *
 * They are the values of the default theme in each mode (#B0C6FF and #7ADC77 in the dark, #0058CA
 * and #006E1B in the light), so nothing about the look he already knows changes - what changes is
 * that choosing Cloudflare or Nord no longer repaints them.
 *
 * The surfaces, the text and every other element still come from [androidx.compose.material3.MaterialTheme],
 * so a theme keeps its own look, and pure black only moves the surfaces it always moved.
 */
object InstinctAccents {

    /** The unseen-episode count on a cover. */
    val unread: Color
        @Composable
        @ReadOnlyComposable
        get() = if (isSystemInDarkTheme()) Color(0xFFB0C6FF) else Color(0xFF0058CA)

    val onUnread: Color
        @Composable
        @ReadOnlyComposable
        get() = if (isSystemInDarkTheme()) Color(0xFF002D6E) else Color(0xFFFFFFFF)

    /** The download count on a cover. */
    val downloaded: Color
        @Composable
        @ReadOnlyComposable
        get() = if (isSystemInDarkTheme()) Color(0xFF7ADC77) else Color(0xFF006E1B)

    val onDownloaded: Color
        @Composable
        @ReadOnlyComposable
        get() = if (isSystemInDarkTheme()) Color(0xFF003909) else Color(0xFFFFFFFF)
}
