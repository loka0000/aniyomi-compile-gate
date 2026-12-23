package eu.kanade.presentation.entries.anime.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import aniyomi.domain.anime.SeasonAnime
import eu.kanade.presentation.entries.anime.FACT_SEPARATOR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource

/**
 * What a long press on a season card offers: open it, download all of it, or mark all of it
 * watched without going into the season first.
 */
@Composable
fun SeasonCardActionsDialog(
    season: SeasonAnime,
    onOpen: () -> Unit,
    onDownloadAll: () -> Unit,
    onMarkAllSeen: () -> Unit,
    onDismissRequest: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = {
            Text(
                text = stringResource(AYMR.strings.season_actions_title) + FACT_SEPARATOR + season.anime.title,
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                ActionRow(stringResource(AYMR.strings.season_actions_open), onOpen)
                ActionRow(stringResource(AYMR.strings.season_actions_download), onDownloadAll)
                ActionRow(stringResource(AYMR.strings.season_actions_mark_seen), onMarkAllSeen)
            }
        },
        confirmButton = {
            TextButton(onClick = onDismissRequest) {
                Text(text = stringResource(tachiyomi.i18n.MR.strings.action_cancel))
            }
        },
    )
}

@Composable
private fun ActionRow(text: String, onClick: () -> Unit) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyLarge,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = MaterialTheme.padding.medium),
    )
}
