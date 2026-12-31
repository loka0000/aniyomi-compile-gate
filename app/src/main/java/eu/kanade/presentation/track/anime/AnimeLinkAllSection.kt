package eu.kanade.presentation.track.anime

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource

/**
 * The tag one season's box carries, so a test can press it without matching Arabic copy the strings
 * module can change. A tag and nothing else: the box's semantics stay what they are.
 */
fun linkAllBoxTag(key: String): String = "linkAllBox:$key"

/** One service inside a season's box: what it says about that season. */
data class LinkAllRow(
    val service: String,
    val title: String,
    val detail: String,
)

/**
 * One season or part of the series, with every service that answered it inside it.
 *
 * The box is the season, not the service: a season linked on three services is one box with three
 * lines in it, which is the order he reads the strips in. [unmatched] holds the services that had
 * nothing confident to give for it, so a missing strip says why it is missing instead of leaving a
 * gap he cannot explain.
 */
data class LinkAllBox(
    val season: Int,
    val part: Int,
    val title: String,
    val rows: List<LinkAllRow>,
    val unmatched: List<String>,
    val serviceIds: List<Long> = emptyList(),
    val remoteIds: List<Long> = emptyList(),
    /**
     * The services where the link exists on the site but the row here was not written.
     *
     * A strip that says «linked» over a link this app does not have is the one thing the box must not
     * do: the site has it, this phone does not, and the press that fixes it is the same press.
     */
    val unsaved: List<String> = emptyList(),
    /**
     * The guide's own key for this line. A film or a special is stored as season 1 part 1, exactly
     * where a first season sits, so the numbers alone do not name a box: two lines keyed by them
     * shared one box, and removing one removed both.
     */
    val key: String = "$season|$part",
    /**
     * What this line is, from the guide: a season, a part, a film, an OVA or a special.
     *
     * A film and a special are stored as season 1 part 1, exactly where the first season sits, so the
     * numbers alone headed a film «الموسم 1» - a name for something that is not a season at all.
     */
    val kind: String = "part",
    /**
     * For each entry in [serviceIds], whether that link is the tracking table's own row or an extra
     * entry beside it. Removal needs it: the table holds one row per service, so deleting the row for
     * a season that lives in the extra store deletes a different season's track.
     */
    val rowOwned: List<Boolean> = emptyList(),
    /** Services that already carry this series, so the press skipped them whole. */
    val alreadyLinked: List<String> = emptyList(),
    /** Services whose search threw, so nothing was linked on them at all. */
    val searchFailed: List<String> = emptyList(),
    /** Services whose link call threw: the search worked, the link did not. */
    val linkFailed: List<String> = emptyList(),
)

/** What the press is doing: nothing yet, searching a service, or the seasons it linked. */
sealed interface LinkAllState {
    data object Idle : LinkAllState

    data class Searching(val service: String?) : LinkAllState

    data class Done(
        val boxes: List<LinkAllBox>,
        /** The press threw: what was linked before it is still there, and this says it stopped. */
        val failed: Boolean = false,
    ) : LinkAllState
}

/**
 * «اربط الكل»: one name box, one button, and the seasons it linked.
 *
 * He types the name - it starts with the series' own title - and presses once. There is no review
 * step and no confirmation: what comes back is the seasons, each in its own box, with the services
 * that answered it inside. A season that was linked to the wrong entry goes with a long press on
 * its box, and the line under the boxes says how many links are rejected so a later press cannot
 * bring them back.
 */
@Composable
fun AnimeLinkAllSection(
    title: String,
    onTitleChange: (String) -> Unit,
    state: LinkAllState,
    rejectedCount: Int,
    onLinkAll: () -> Unit,
    onClearRejections: () -> Unit,
    onRemoveBox: (LinkAllBox) -> Unit,
    modifier: Modifier = Modifier,
) {
    // The box whose long press is asking to be removed. Held by season and part rather than by the
    // box itself, so the question survives the list being rebuilt under it.
    var askingKey by rememberSaveable { mutableStateOf<String?>(null) }
    val asking = (state as? LinkAllState.Done)?.boxes?.firstOrNull { it.key == askingKey }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = title,
                onValueChange = onTitleChange,
                label = { Text(stringResource(AYMR.strings.tracker_link_all_field)) },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = onLinkAll,
                enabled = title.isNotBlank() && state !is LinkAllState.Searching,
            ) {
                Text(stringResource(AYMR.strings.tracker_link_all_button))
            }
        }

        when (state) {
            LinkAllState.Idle -> Unit
            is LinkAllState.Searching -> Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(
                    text = state.service?.let { stringResource(AYMR.strings.tracker_link_all_searching_service, it) }
                        ?: stringResource(AYMR.strings.tracker_link_all_searching),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            is LinkAllState.Done -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (state.failed) {
                    Text(
                        text = stringResource(AYMR.strings.tracker_link_all_press_failed),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                state.boxes.forEach { box ->
                    LinkAllBoxCard(
                        box = box,
                        onLongPress = { askingKey = box.key },
                    )
                }
            }
        }

        if (rejectedCount > 0) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(AYMR.strings.tracker_link_all_rejected, rejectedCount),
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onClearRejections) {
                    Text(stringResource(AYMR.strings.tracker_link_all_rejected_clear))
                }
            }
        }
    }

    asking?.let { box ->
        AlertDialog(
            onDismissRequest = { askingKey = null },
            title = { Text(stringResource(AYMR.strings.tracker_link_all_remove_title)) },
            text = { Text(stringResource(AYMR.strings.tracker_link_all_remove_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        onRemoveBox(box)
                        askingKey = null
                    },
                ) {
                    Text(stringResource(AYMR.strings.tracker_link_all_remove_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { askingKey = null }) {
                    Text(stringResource(AYMR.strings.guide_close))
                }
            },
        )
    }
}

/** One season's box: its name, then one line per service that answered it. */
@Composable
private fun LinkAllBoxCard(
    box: LinkAllBox,
    onLongPress: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
        modifier = Modifier
            .fillMaxWidth()
            // The tap does what the long press does. An empty click handler made the box ripple
            // and do nothing, and told a screen reader it was clickable with no action behind it,
            // while the only real gesture was a long press nobody is told about.
            .combinedClickable(onClick = onLongPress, onLongClick = onLongPress)
            .testTag(linkAllBoxTag(box.key)),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // Headed by what it is: a one-off carries its own name as its heading, a season and a
            // part by their numbers.
            val oneOff = box.kind != "part" && box.kind != "series" && box.title.isNotBlank()
            Text(
                text = when {
                    oneOff -> box.title
                    box.part > 1 || box.title.isBlank() ->
                        stringResource(AYMR.strings.tracker_link_all_season_part, box.season, box.part)
                    else -> stringResource(AYMR.strings.tracker_link_all_season, box.season)
                },
                style = MaterialTheme.typography.titleSmall,
            )
            if (box.title.isNotBlank() && !oneOff) {
                Text(text = box.title, style = MaterialTheme.typography.bodyMedium)
            }
            box.rows.forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = row.service,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = row.detail,
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
            if (box.unsaved.isNotEmpty()) {
                Text(
                    text = stringResource(
                        AYMR.strings.tracker_link_all_not_saved,
                        box.unsaved.joinToString("، "),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (box.alreadyLinked.isNotEmpty()) {
                Text(
                    text = stringResource(
                        AYMR.strings.tracker_link_all_already_linked,
                        box.alreadyLinked.joinToString("، "),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (box.searchFailed.isNotEmpty()) {
                Text(
                    text = stringResource(
                        AYMR.strings.tracker_link_all_search_failed,
                        box.searchFailed.joinToString("، "),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (box.linkFailed.isNotEmpty()) {
                Text(
                    text = stringResource(
                        AYMR.strings.tracker_link_all_link_failed,
                        box.linkFailed.joinToString("، "),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (box.unmatched.isNotEmpty()) {
                Text(
                    text = stringResource(
                        AYMR.strings.tracker_link_all_no_match,
                        box.unmatched.joinToString("، "),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
