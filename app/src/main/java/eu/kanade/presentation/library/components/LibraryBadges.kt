package eu.kanade.presentation.library.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.PreviewLightDark
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.theme.InstinctAccents
import eu.kanade.presentation.theme.TachiyomiPreviewTheme
import tachiyomi.presentation.core.components.Badge

@Composable
internal fun DownloadsBadge(count: Long) {
    if (count > 0) {
        Badge(
            text = "$count",
            color = InstinctAccents.downloaded,
            textColor = InstinctAccents.onDownloaded,
        )
    }
}

@Composable
internal fun UnviewedBadge(count: Long) {
    if (count > 0) {
        Badge(
            text = "$count",
            color = InstinctAccents.unread,
            textColor = InstinctAccents.onUnread,
        )
    }
}

@Composable
internal fun LanguageBadge(
    isLocal: Boolean,
    sourceLanguage: String,
) {
    if (isLocal) {
        Badge(
            imageVector = Icons.Outlined.Folder,
            color = MaterialTheme.colorScheme.tertiary,
            iconColor = MaterialTheme.colorScheme.onTertiary,
        )
    } else if (sourceLanguage.isNotEmpty()) {
        Badge(
            text = sourceLanguage.uppercase(),
            color = MaterialTheme.colorScheme.tertiary,
            textColor = MaterialTheme.colorScheme.onTertiary,
        )
    }
}

/** The extension a series came from, so a poster says where it is saved from. */
@Composable
internal fun SourceNameBadge(name: String) {
    if (name.isNotBlank()) {
        Badge(
            text = name,
            color = MaterialTheme.colorScheme.secondaryContainer,
            textColor = MaterialTheme.colorScheme.onSecondaryContainer,
            // A long source name grew past the cover it is pinned to; it is cut with an ellipsis
            // inside this width instead.
            modifier = Modifier.widthIn(max = SOURCE_BADGE_MAX_WIDTH),
        )
    }
}

@PreviewLightDark
@Composable
private fun BadgePreview() {
    TachiyomiPreviewTheme {
        Column {
            DownloadsBadge(count = 10)
            UnviewedBadge(count = 10)
            LanguageBadge(isLocal = true, sourceLanguage = "EN")
            LanguageBadge(isLocal = false, sourceLanguage = "EN")
        }
    }
}

/** How wide the source name badge may get before it is cut. */
private val SOURCE_BADGE_MAX_WIDTH = 120.dp
