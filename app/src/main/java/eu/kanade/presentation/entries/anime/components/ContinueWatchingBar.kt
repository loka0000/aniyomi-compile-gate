package eu.kanade.presentation.entries.anime.components

import android.text.format.DateUtils
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.util.formatEpisodeNumber
import eu.kanade.tachiyomi.ui.entries.anime.EpisodeList
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import tachiyomi.domain.history.anime.interactor.GetAnimeHistory
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.model.isFinished
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.isolateLtr
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * «كمّل المشاهدة»: the episode he is in the middle of, or the next one he has not seen, with a play
 * button that carries on from that second. Nothing is drawn when there is nothing left to continue:
 * a card that only says where he was should not sit there after he has reached the end.
 *
 * [seasonNumber] is the season the availability strip names, so both lines agree, and null when
 * nothing knows the season: the entry's own number is -1 then, which is not a season.
 */
@Composable
fun ContinueWatchingBar(
    animeId: Long,
    seasonNumber: Double?,
    episodes: List<EpisodeList.Item>,
    onPlay: (Episode) -> Unit,
    modifier: Modifier = Modifier,
    liveEpisodeId: Long? = null,
    livePositionMs: Long = 0L,
    liveDurationMs: Long = 0L,
) {
    val history = remember { Injekt.get<GetAnimeHistory>() }
    // The progress he chose in the player for "mark as watched", collected so the bar follows it.
    // The same question the player asks: this series' own mark first, the app-wide one after. Both
    // are followed as they change, because the player is another activity and this screen stays
    // alive while he sets a mark there: read once, the bar kept deciding «finished» on the old
    // number and disagreed with the library card, which reloads.
    val playerPreferences = remember { Injekt.get<PlayerPreferences>() }
    val appWideMark by playerPreferences.progressPreference().collectAsState()
    val seriesMark by produceState(
        initialValue = playerPreferences.seriesProgress(animeId) ?: -1f,
        animeId,
    ) {
        playerPreferences.seriesProgressChanges(animeId).collect { value = it }
    }
    // 100% is a choice like any other, so it is not read as "no choice of its own".
    val progressThreshold = seriesMark.takeIf { it in 0.01f..1f } ?: appWideMark
    var resumeEpisode by remember(animeId) { mutableStateOf<Episode?>(null) }

    // The row list is rebuilt whenever a download's progress changes, so keying the effect on the
    // list itself re-queried the history on every tick. What the effect actually reads is here: the
    // ids, the watched flags and the saved positions.
    val episodeKey = remember(episodes) {
        episodes.joinToString(",") {
            "${it.episode.id}:${it.episode.episodeNumber}:${it.episode.seen}:${it.episode.lastSecondSeen}"
        }
    }
    // The threshold decides which episode counts as finished, and the effect reads it too.
    LaunchedEffect(animeId, episodeKey, progressThreshold) {
        val ordered = episodes.map { it.episode }.sortedBy { it.episodeNumber }
        val last = history.await(animeId)
            .maxByOrNull { it.seenAt?.time ?: 0L }
            ?.let { entry -> ordered.firstOrNull { it.id == entry.episodeId } }
        resumeEpisode = when {
            // Nothing watched yet: the card has nothing to say.
            last == null -> null
            // He stopped part way through it: the card is where he is.
            !last.isFinished(progressThreshold) -> last
            // He finished it: the card is the next episode he has not seen, and when there is none
            // left it goes away rather than staying on an episode he has already finished.
            else -> ordered.firstOrNull { it.episodeNumber > last.episodeNumber && !it.seen }
        }
    }

    // What is playing right now wins over what was last saved: an episode on the TV has no position
    // written to it, and the card has to show the second the TV is really at, not the one it left.
    val liveEpisode = liveEpisodeId?.let { id -> episodes.firstOrNull { it.episode.id == id }?.episode }
    val episode = liveEpisode ?: resumeEpisode ?: return
    // Both sides are milliseconds: the player and the TV report milliseconds, and the stats screen
    // reads the saved value the same way. They are turned into seconds only for the text below.
    val watchedMs = if (liveEpisode != null && livePositionMs > 0L) {
        livePositionMs
    } else {
        episode.lastSecondSeen
    }
    val totalMs = if (liveEpisode != null && liveDurationMs > 0L) {
        liveDurationMs
    } else {
        episode.totalSeconds
    }
    // An episode he has not started has nothing to show of its length, so the card shows only what
    // it is: "0:00 of 0:00 · 0%" is noise, and a bar at zero says nothing.
    val started = watchedMs > 0L
    val progress = if (totalMs > 0) {
        (watchedMs.toFloat() / totalMs).coerceIn(0f, 1f)
    } else {
        0f
    }

    // A slim glass strip, so the card reads as its own surface over the page instead of another
    // block in the same colour. White at a low alpha on a dark theme; on a light page that same
    // white would disappear into the background, so the theme's own surface is used there.
    val darkTheme = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val container = if (darkTheme) {
        Color.White.copy(alpha = 0.12f)
    } else {
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
    }
    val edge = if (darkTheme) {
        Color.White.copy(alpha = 0.16f)
    } else {
        MaterialTheme.colorScheme.outline.copy(alpha = 0.2f)
    }
    val bar = if (darkTheme) Color.White.copy(alpha = 0.85f) else MaterialTheme.colorScheme.primary
    val barTrack = if (darkTheme) Color.White.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceVariant

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 3.dp),
        shape = RoundedCornerShape(8.dp),
        color = container,
        border = BorderStroke(1.dp, edge),
    ) {
        Column {
            Row(
                modifier = Modifier.padding(start = 12.dp, top = 6.dp, end = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    Text(
                        text = episode.name,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    // One line under the title. The season is left out when nothing knows it rather
                    // than printed as -1, and the second he is at follows the episode it belongs to.
                    val seasonText = seasonNumber?.let {
                        stringResource(AYMR.strings.continue_watching_season, formatEpisodeNumber(it))
                    }
                    val timeText = if (started) {
                        stringResource(
                            AYMR.strings.continue_watching_time,
                            DateUtils.formatElapsedTime(watchedMs / 1000L),
                            DateUtils.formatElapsedTime(totalMs / 1000L),
                            // The formatter, not interpolation: an Int interpolated into text writes
                            // ASCII digits, and this number sits inside an Arabic sentence. The % sign
                            // stays in continue_watching_time, so where it goes is still a translation.
                            formatEpisodeNumber((progress * 100).toInt().toDouble()),
                        )
                    } else {
                        null
                    }
                    Text(
                        text = listOfNotNull(
                            seasonText,
                            stringResource(
                                AYMR.strings.continue_watching_episode,
                                formatEpisodeNumber(episode.episodeNumber),
                            ),
                            // Digits and a colon: a known left-to-right run inside an Arabic line.
                            timeText?.let(::isolateLtr),
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                FilledIconButton(
                    onClick = { onPlay(episode) },
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            if (started) {
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp),
                    color = bar,
                    trackColor = barTrack,
                )
            }
        }
    }
}
