package eu.kanade.presentation.entries.anime.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.util.formatEpisodeNumber
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.util.episode.episodeHeIsOn
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * The episode list behind the cast action on the series page. Casting asks for the episode, then
 * the server, then the quality, so this list comes first and nothing is picked for him.
 *
 * An episode already watched carries a check and a faded colour, so where he reached is visible
 * before anything is sent. The episode that has the turn, the one on the TV or else the one he is
 * on, is named in a coloured bar above the list and carries a progress bar under it; one tap on
 * either sends it to the TV from the second the episode itself reached.
 */
@Composable
fun CastEpisodeDialog(
    episodes: List<Episode>,
    playingEpisodeId: Long?,
    displayMode: Long?,
    onDismiss: () -> Unit,
    onPick: (Episode) -> Unit,
) {
    // The episode with the turn: the one on the TV, or else the one he is on. When everything is
    // watched there is no such episode, and the list says so by having no bar above it; the last
    // episode used to be named here, which read as "carry on" with nothing left to carry on with.
    // The series' own mark when it has one, exactly as the player and the cast decide it.
    val threshold = remember(episodes) {
        Injekt.get<PlayerPreferences>().watchedFraction(episodes.firstOrNull()?.animeId)
    }
    val turn = remember(episodes, playingEpisodeId, threshold) {
        playingEpisodeId?.let { id -> episodes.firstOrNull { it.id == id } }
            ?: episodes.episodeHeIsOn(threshold)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(AYMR.strings.episode_cast_pick_title)) },
        text = {
            if (episodes.isEmpty()) {
                Text(stringResource(AYMR.strings.episode_cast_pick_empty))
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small)) {
                    turn?.let { episode ->
                        TurnBar(episode = episode, displayMode = displayMode, onPick = { onPick(episode) })
                    }
                    LazyColumn(modifier = Modifier.heightIn(max = 380.dp)) {
                        items(episodes, key = { it.id }) { episode ->
                            EpisodeRow(
                                episode = episode,
                                isTurn = episode.id == turn?.id,
                                displayMode = displayMode,
                                onPick = { onPick(episode) },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(MR.strings.action_cancel))
            }
        },
    )
}

/** The coloured bar above the list: the episode that has the turn, started on the TV in one tap. */
/**
 * How the series names an episode: «الحلقة ١٢» under the number mode, the source's own name
 * otherwise - the same two steps the episode list, the player's own episode dialog and the season
 * dialog use. On a provider whose name is its own title or just the number, this sheet said
 * "Episode 12" for the row the list behind it called «الحلقة ١٢».
 */
@Composable
private fun episodeLabel(episode: Episode, displayMode: Long?): String =
    if (displayMode == Anime.EPISODE_DISPLAY_NUMBER) {
        stringResource(AYMR.strings.display_mode_episode, formatEpisodeNumber(episode.episodeNumber))
    } else {
        episode.name
    }

/** The source's own name, for the second line under the number - null when it is the number. */
private fun episodeSubtitle(episode: Episode, displayMode: Long?): String? =
    episode.name.takeIf { displayMode == Anime.EPISODE_DISPLAY_NUMBER && it.isNotBlank() }

@Composable
private fun TurnBar(episode: Episode, displayMode: Long?, onPick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.18f))
            .clickable(onClick = onPick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.Filled.PlayArrow,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
        )
        Column {
            Text(
                text = episodeLabel(episode, displayMode),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            episodeSubtitle(episode, displayMode)?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.75f),
                )
            }
        }
    }
}

/** One episode: a watched one is checked and faded, and only the turn carries a progress bar. */
@Composable
private fun EpisodeRow(episode: Episode, isTurn: Boolean, displayMode: Long?, onPick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onPick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp)
                .alpha(if (episode.seen) 0.45f else 1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (episode.seen) {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
            Column {
                Text(
                    text = episodeLabel(episode, displayMode),
                    style = MaterialTheme.typography.bodyLarge,
                )
                episodeSubtitle(episode, displayMode)?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (isTurn) {
            val fraction = remember(episode.lastSecondSeen, episode.totalSeconds) {
                if (episode.totalSeconds > 0L) {
                    (episode.lastSecondSeen.toFloat() / episode.totalSeconds).coerceIn(0f, 1f)
                } else {
                    0f
                }
            }
            if (fraction > 0f) {
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                )
            }
        }
    }
}
