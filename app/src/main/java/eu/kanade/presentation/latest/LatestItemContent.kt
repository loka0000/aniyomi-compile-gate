package eu.kanade.presentation.latest

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import eu.kanade.presentation.components.AppBar
import eu.kanade.tachiyomi.data.catalog.CatalogDetail
import eu.kanade.tachiyomi.data.catalog.CatalogEpisode
import eu.kanade.tachiyomi.data.catalog.CatalogFailure
import eu.kanade.tachiyomi.data.catalog.CatalogItem
import eu.kanade.tachiyomi.data.catalog.CatalogPlayback
import eu.kanade.tachiyomi.ui.latest.LatestItemScreenModel
import eu.kanade.tachiyomi.util.AppLocale
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.LoadingScreen
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * One catalogue entry's page: the description in full, the dates, the trailer and the episodes.
 *
 * Nothing here is shortened. The description runs as long as the tracker wrote it, and the episode
 * list is the tracker's whole list, because that is what he asked the page to show.
 */
@Composable
fun LatestItemContent(
    item: CatalogItem,
    state: LatestItemScreenModel.State,
    onBack: () -> Unit,
    onSearch: () -> Unit,
    playingEpisode: Pair<Int?, Int>? = null,
    /** Why an episode would not play, by episode number, so the row says it instead of a toast. */
    failures: Map<Pair<Int?, Int>, CatalogPlayback.Result> = emptyMap(),
    onPlay: (CatalogEpisode) -> Unit = {},
) {
    val uriHandler = LocalUriHandler.current

    Scaffold(
        topBar = {
            AppBar(
                title = item.title,
                navigateUp = onBack,
                actions = {
                    IconButton(onClick = onSearch) {
                        Icon(
                            imageVector = Icons.Outlined.Search,
                            contentDescription = stringResource(AYMR.strings.latest_item_search),
                        )
                    }
                },
            )
        },
    ) { contentPadding ->
        val detail = state.detail
        if (state.loading || detail == null) {
            LoadingScreen(modifier = Modifier.padding(contentPadding))
        } else {
            // Read here, outside the list: statusLabel is composable (it resolves a translated
            // string), and a composable call cannot be made from the list's own scope.
            val statusText = statusLabel(detail.status.orEmpty())
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(contentPadding),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
            ) {
                item(key = "header") { Header(detail) }

                if (detail.failed) {
                    item(key = "failed") {
                        Text(
                            text = stringResource(AYMR.strings.latest_item_failed),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }

                detail.description?.let { description ->
                    item(key = "story-label") { SectionLabel(stringResource(AYMR.strings.latest_item_story)) }
                    item(key = "story") {
                        Text(
                            text = description,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }

                if (detail.startDate != null || detail.endDate != null || detail.status != null) {
                    item(key = "dates-label") { SectionLabel(stringResource(AYMR.strings.latest_item_dates)) }
                    detail.startDate?.let { date ->
                        item(key = "start") {
                            Text(
                                text = stringResource(AYMR.strings.latest_item_started, writeDate(date)),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    detail.endDate?.let { date ->
                        item(key = "end") {
                            Text(
                                text = stringResource(AYMR.strings.latest_item_ended, writeDate(date)),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    // In the app's words: TMDB answers «Returning Series» and AniList «RELEASING»,
                    // and those were printed as they came.
                    statusText?.let { status ->
                        item(key = "status") {
                            Text(
                                text = stringResource(AYMR.strings.latest_item_status, status),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }

                detail.trailerUrl?.let { url ->
                    item(key = "trailer") {
                        OutlinedButton(
                            onClick = { uriHandler.openUri(url) },
                            modifier = Modifier.padding(top = 12.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.PlayArrow,
                                contentDescription = null,
                            )
                            Text(
                                text = stringResource(AYMR.strings.latest_item_trailer),
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                    }
                }

                item(key = "episodes-label") { SectionLabel(stringResource(AYMR.strings.latest_item_episodes)) }
                detail.seasonsShown?.let { seasons ->
                    item(key = "episodes-partial") {
                        Text(
                            text = stringResource(AYMR.strings.latest_item_episodes_partial, seasons),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (detail.episodes.isEmpty()) {
                    item(key = "no-episodes") {
                        // The reason the list is empty, when there is one: the page used to stand
                        // blank beside a row that already knew why.
                        val reason = when (val failure = detail.failure) {
                            CatalogFailure.MissingTmdbKey ->
                                stringResource(AYMR.strings.latest_section_no_tmdb_key)
                            is CatalogFailure.Unreachable -> stringResource(
                                AYMR.strings.latest_section_unreachable,
                                sourceLabel(failure.source),
                            )
                            is CatalogFailure.Http -> stringResource(
                                AYMR.strings.latest_section_http,
                                sourceLabel(failure.source),
                                failure.code.toString(),
                            )
                            is CatalogFailure.RejectedKey -> stringResource(
                                AYMR.strings.latest_section_key_rejected,
                                sourceLabel(failure.source),
                            )
                            null -> stringResource(AYMR.strings.latest_item_no_episodes)
                        }
                        Text(
                            text = reason,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (detail.failure != null) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
                items(detail.episodes, key = { "${it.season ?: 0}-${it.number}" }) { episode ->
                    EpisodeRow(
                        episode = episode,
                        playing = playingEpisode == (episode.season to episode.number),
                        failure = failures[episode.season to episode.number],
                        onClick = { onPlay(episode) },
                    )
                }
            }
        }
    }
}

@Composable
private fun Header(detail: CatalogDetail) {
    Row(modifier = Modifier.padding(top = 12.dp)) {
        AsyncImage(
            model = detail.posterUrl,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .width(116.dp)
                .height(168.dp)
                .clip(MaterialTheme.shapes.medium)
                .background(MaterialTheme.colorScheme.surfaceVariant),
        )
        Column(
            modifier = Modifier
                .padding(start = 12.dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(text = detail.title, style = MaterialTheme.typography.titleMedium)
            detail.runtimeMinutes?.let { minutes ->
                Text(
                    text = stringResource(AYMR.strings.latest_item_runtime, minutes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (detail.genres.isNotEmpty()) {
                Text(
                    text = detail.genres.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun EpisodeRow(
    episode: CatalogEpisode,
    playing: Boolean,
    failure: CatalogPlayback.Result?,
    onClick: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                // The season is part of the label because the row is what picks the season: two
                // seasons of one series both read «حلقة ١» and only the row said which was which.
                text = if (episode.season != null) {
                    val season = episode.season
                    stringResource(AYMR.strings.latest_item_episode_number_season, season, episode.number)
                } else {
                    stringResource(AYMR.strings.latest_item_episode_number, episode.number)
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            episode.title?.let { title ->
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
            if (playing) {
                CircularProgressIndicator(
                    modifier = Modifier
                        .padding(start = 8.dp)
                        .width(16.dp)
                        .height(16.dp),
                    strokeWidth = 2.dp,
                )
            }
            episode.airDate?.let { date ->
                Text(
                    text = writeDate(date),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        // The reason stays on the row after the toast would have gone: a press that found nothing has
        // to leave something behind, and the same row is the way to try again.
        failure?.let { result ->
            val reason = when (result) {
                CatalogPlayback.Result.NoExtension -> AYMR.strings.latest_play_no_extension
                CatalogPlayback.Result.NoEpisode -> AYMR.strings.latest_play_no_episode
                CatalogPlayback.Result.NoServer -> AYMR.strings.latest_play_no_server
                CatalogPlayback.Result.NoVideo -> AYMR.strings.latest_play_no_video
                CatalogPlayback.Result.TookTooLong -> AYMR.strings.latest_play_took_too_long
                CatalogPlayback.Result.SeasonUnclear -> AYMR.strings.latest_play_season_unclear
                CatalogPlayback.Result.Started -> null
            }
            if (reason != null) {
                Text(
                    text = stringResource(reason) + " · " + stringResource(AYMR.strings.latest_play_tap_to_retry),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
    )
}

/** A date written the way the phone writes one; the raw value when it cannot be read. */
private fun writeDate(raw: String): String {
    if (raw.length != 10) return raw
    return runCatching {
        LocalDate.parse(raw).format(DateTimeFormatter.ofPattern("d MMMM yyyy", AppLocale.current()))
    }.getOrDefault(raw)
}
