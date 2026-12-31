package mihon.feature.upcoming.anime.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.outlined.NotificationsNone
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.entries.components.ItemCover
import eu.kanade.tachiyomi.data.library.anime.UpcomingSubscriptions
import kotlinx.coroutines.launch
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.model.asAnimeCover
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource

private val UpcomingItemHeight = 96.dp

@Composable
fun UpcomingItem(
    upcoming: Anime,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .clickable(onClick = onClick)
            .height(UpcomingItemHeight)
            .padding(
                horizontal = MaterialTheme.padding.medium,
                vertical = MaterialTheme.padding.small,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.large),
    ) {
        ItemCover.Book(
            modifier = Modifier.fillMaxHeight(),
            data = upcoming.asAnimeCover(),
        )
        Text(
            modifier = Modifier.weight(1f),
            text = upcoming.title,
            fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.bodyMedium,
        )
        // The bell: rung, he is told when the episode comes out; not rung, nothing is kept. It says
        // its own state in the icon and in what a screen reader reads, so it is never a bell he has
        // to press twice to be sure of. A row whose date is not known has no bell at all: there is
        // nothing to promise.
        val known = upcoming.expectedNextUpdate != null
        if (known) {
            var ringing by remember(upcoming.id) {
                mutableStateOf(UpcomingSubscriptions.isSubscribed(upcoming.id))
            }
            val scope = rememberCoroutineScope()
            IconButton(
                onClick = {
                    ringing = !ringing
                    scope.launch { UpcomingSubscriptions.toggle(upcoming) }
                },
            ) {
                Icon(
                    imageVector = if (ringing) Icons.Filled.Notifications else Icons.Outlined.NotificationsNone,
                    contentDescription = stringResource(
                        if (ringing) AYMR.strings.upcoming_bell_on else AYMR.strings.upcoming_bell_off,
                    ),
                )
            }
        }
    }
}
