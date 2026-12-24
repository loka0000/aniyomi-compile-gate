package eu.kanade.presentation.util

import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.ui.Modifier

// https://issuetracker.google.com/352584409
// Same contradiction as above: wrapping this declaration trips modifier-list-spacing.
@Suppress("ktlint:standard:context-receiver-list-wrapping")
context(itemScope: LazyItemScope) fun Modifier.animateItemFastScroll() = with(itemScope) {
    this@animateItemFastScroll.animateItem(fadeInSpec = null, fadeOutSpec = null)
}
