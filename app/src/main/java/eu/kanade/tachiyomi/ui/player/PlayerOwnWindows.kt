package eu.kanade.tachiyomi.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect

/**
 * How many windows of the player's own are on screen.
 *
 * Every dialog the player shows is a window of its own, and a window takes the focus from the
 * activity: the player pauses when its window loses focus, for the notifications shade and for
 * another app's floating window, so without this count it would pause for its own dialogs too - and
 * one of them, the subtitle search, is open while the video is being watched on purpose.
 */
object PlayerOwnWindows {
    @Volatile
    var open: Int = 0
        private set

    fun opened() {
        open++
    }

    fun closed() {
        if (open > 0) open--
    }
}

/**
 * Counts one of the player's dropdowns as one of its own windows while it is open.
 *
 * A Compose DropdownMenu is a focusable Popup, so it takes the focus exactly as a dialog does: with
 * only the dialogs counted, opening the hide menu, the eye in the qualities sheet, the delay type or
 * one of the two style menus paused the video and closing it resumed it.
 */
@Composable
fun PlayerOwnDropdown(expanded: Boolean) {
    if (expanded) PlayerOwnWindow()
}

/** Marks the calling composable as one of the player's own windows, for as long as it is composed. */
@Composable
fun PlayerOwnWindow() {
    DisposableEffect(Unit) {
        PlayerOwnWindows.opened()
        onDispose { PlayerOwnWindows.closed() }
    }
}
