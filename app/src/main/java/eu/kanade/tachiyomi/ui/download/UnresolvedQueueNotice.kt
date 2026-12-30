package eu.kanade.tachiyomi.ui.download

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

/**
 * The queue page when the store holds rows this launch could not resolve - their source is gone, so
 * there is nothing to draw. The page used to go blank here: no empty state, no count, no way to clear
 * it, while the overflow still offered «cancel all». This says how many rows are waiting on a source
 * that is not installed, and clears them from here.
 */
@Composable
fun UnresolvedQueueNotice(
    count: Int,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = stringResource(MR.strings.download_queue_unresolved_rows, count),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(12.dp))
        OutlinedButton(onClick = onClear) {
            Text(text = stringResource(MR.strings.action_clear))
        }
    }
}

/**
 * The same count, as a row above a queue that has rows it can show: the notice below is only reached when
 * the list is empty, so with one resolvable row and two unresolvable ones the page used to show one row and
 * say nothing about the other two. Clear here removes only the rows that could not be resolved.
 */
@Composable
fun UnresolvedRowsRow(
    count: Int,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(MR.strings.download_queue_unresolved_rows, count),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onClear) {
            Text(text = stringResource(MR.strings.action_clear))
        }
    }
}
