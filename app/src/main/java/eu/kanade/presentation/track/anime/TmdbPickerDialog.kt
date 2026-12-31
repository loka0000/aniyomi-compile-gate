package eu.kanade.presentation.track.anime

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import eu.kanade.presentation.entries.anime.FACT_SEPARATOR
import eu.kanade.presentation.entries.anime.nextEpisodeText
import eu.kanade.presentation.entries.anime.prettyShortDate
import eu.kanade.presentation.util.formatEpisodeNumber
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.tmdb.TmdbClient
import eu.kanade.tachiyomi.data.tmdb.TmdbLink
import kotlinx.coroutines.launch
import tachiyomi.domain.tmdb.service.TmdbPreferences
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/** What has aired of one season, as the row under the name writes it. */
private data class AiredLine(val aired: Int, val total: Int, val next: String?, val season: Int? = null)

/**
 * The TMDB row in the tracking sheet.
 *
 * It shows the title he picked and the season he is counting, or offers the picker when there is
 * none, and it never holds a link he did not choose himself. Removing it forgets the choice on this
 * device only.
 */
@Composable
fun TmdbLinkItem(
    animeId: Long,
    animeTitle: String,
    nowMs: Long = System.currentTimeMillis(),
) {
    val preferences = remember { Injekt.get<TmdbPreferences>() }
    var choice by remember(animeId) { mutableStateOf(TmdbLink.get(animeId)) }
    var picking by remember(animeId) { mutableStateOf(false) }
    var choosingSeason by remember(animeId) { mutableStateOf(false) }
    val configured = remember {
        preferences.enabled().get() && TmdbClient.key(preferences.apiKey().get()).isNotBlank()
    }

    val linked = choice

    // What TMDB says has aired of the season he counts, and the day the next episode lands. Read
    // from the same API the rest of the app already calls, and only for a title he picked himself.
    val aired by produceState<AiredLine?>(null, linked) {
        value = null
        val picked = linked ?: return@produceState
        val key = TmdbClient.key(preferences.apiKey().get())
        if (key.isBlank()) return@produceState
        // The latest linked season, not the first: with seasons 1 and 2 linked the row reported the
        // one that had finished, and the number read as the whole series.
        val season = picked.seasons.maxOrNull() ?: return@produceState
        val episodes = TmdbClient.season(key, picked.id, season)
        if (episodes.isEmpty()) return@produceState
        val today = java.time.LocalDate.now().toString()
        val out = episodes.count { !it.airDate.isNullOrBlank() && it.airDate <= today }
        val next = episodes
            .firstOrNull { !it.airDate.isNullOrBlank() && it.airDate > today }
            ?.airDate
        value = AiredLine(aired = out, total = episodes.size, next = next, season = season)
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The service's own mark, the way every tracker row carries one: a logo in the same size
        // slot, so the row reads as a service and not as a button.
        Image(
            painter = painterResource(R.drawable.ic_tracker_tmdb),
            contentDescription = null,
            modifier = Modifier
                .size(32.dp)
                .clip(MaterialTheme.shapes.small),
            contentScale = ContentScale.Fit,
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 12.dp),
        ) {
            Text(
                text = stringResource(AYMR.strings.tmdb_link_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = linked?.let { picked ->
                    if (picked.seasons.isEmpty()) {
                        picked.title
                    } else {
                        stringResource(
                            AYMR.strings.tmdb_link_with_season,
                            picked.title,
                            picked.seasons.sorted().joinToString(", ") { formatEpisodeNumber(it.toDouble()) },
                        )
                    }
                } ?: stringResource(AYMR.strings.tmdb_link_none),
                style = MaterialTheme.typography.bodySmall,
            )
            aired?.let { line ->
                // Which season these numbers are about, named: a bare «aired 12 of 12» on a series
                // with two linked seasons reads as the whole series being done.
                Text(
                    text = listOfNotNull(
                        line.season?.let {
                            stringResource(AYMR.strings.continue_watching_season, formatEpisodeNumber(it.toDouble()))
                        },
                        stringResource(AYMR.strings.parts_aired, line.aired, line.total),
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                )
                // The day the next episode lands, in the same red slot a tracker row uses: the
                // weekday and the date, and the wait in days. TMDB states a day and no time, so no
                // hours are invented here.
                line.next?.let { date ->
                    nextEpisodeText(date, nowMs)?.let { text -> serviceNextEpisode(text = text) }
                }
            }
        }
        if (linked != null) {
            TextButton(onClick = { choosingSeason = true }, enabled = configured) {
                Text(stringResource(AYMR.strings.tmdb_season_button))
            }
            TextButton(
                onClick = {
                    TmdbLink.clear(animeId)
                    choice = null
                },
            ) {
                Text(stringResource(AYMR.strings.tmdb_link_remove))
            }
        } else {
            TextButton(onClick = { picking = true }, enabled = configured) {
                Text(stringResource(AYMR.strings.tmdb_link_pick))
            }
        }
    }

    if (picking) {
        TmdbPickerDialog(
            animeTitle = animeTitle,
            onDismiss = { picking = false },
            onPicked = { picked ->
                TmdbLink.set(animeId, picked)
                choice = picked
                picking = false
            },
        )
    }

    if (choosingSeason && linked != null) {
        TmdbSeasonDialog(
            kind = linked.kind,
            id = linked.id,
            current = linked.seasons,
            onDismiss = { choosingSeason = false },
            onPicked = { seasons ->
                TmdbLink.setSeasons(animeId, seasons)
                choice = TmdbLink.get(animeId)
                choosingSeason = false
            },
        )
    }
}

/**
 * The list he picks a TMDB title from.
 *
 * He types what he wants, presses search, and taps the exact title. When TMDB lists seasons for it,
 * the same window then asks which season he is counting; a title with no seasons is linked as it is.
 * Nothing is matched for him and nothing is stored until he has made both choices.
 */
@Composable
fun TmdbPickerDialog(
    animeTitle: String,
    onDismiss: () -> Unit,
    onPicked: (TmdbLink.Choice) -> Unit,
) {
    val preferences = remember { Injekt.get<TmdbPreferences>() }
    val key = remember {
        if (preferences.enabled().get()) TmdbClient.key(preferences.apiKey().get()) else ""
    }
    val scope = rememberCoroutineScope()

    var query by remember(animeTitle) { mutableStateOf(animeTitle) }
    var results by remember { mutableStateOf<List<TmdbClient.SearchResult>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var searched by remember { mutableStateOf(false) }
    // The catalogue could not be asked at all: not the same as asking and finding nothing.
    var failed by remember { mutableStateOf(false) }
    var opening by remember { mutableStateOf(false) }
    var seasonStep by remember { mutableStateOf<TmdbClient.Title?>(null) }

    val step = seasonStep

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(
                    if (step != null) AYMR.strings.tmdb_pick_season_title else AYMR.strings.tmdb_pick_title,
                ),
            )
        },
        text = {
            Column {
                if (step == null) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        label = { Text(stringResource(AYMR.strings.tmdb_pick_query)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextButton(
                        enabled = !searching && !opening && key.isNotBlank(),
                        onClick = {
                            searching = true
                            failed = false
                            scope.launch {
                                val found = TmdbClient.search(key, query)
                                results = found.orEmpty()
                                // A request that never answered is not an empty catalogue: it says
                                // so, and it can be asked again.
                                failed = found == null
                                searching = false
                                searched = found != null
                            }
                        },
                    ) {
                        Text(stringResource(AYMR.strings.tmdb_pick_search))
                    }
                    when {
                        key.isBlank() -> Text(stringResource(AYMR.strings.tmdb_pick_no_key))
                        searching || opening -> CircularProgressIndicator()
                        results.isNotEmpty() -> LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                            // The list is still here after a failed details call, so the failure has
                            // to be said inside it: the `when` branch below can never be reached
                            // while there are results, and the tap that failed was on one of them.
                            if (failed) {
                                item(key = "failed") {
                                    Text(stringResource(AYMR.strings.tmdb_pick_failed))
                                }
                            }
                            items(results, key = { "${it.kind}:${it.id}" }) { result ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable(enabled = !opening) {
                                            opening = true
                                            scope.launch {
                                                val details = TmdbClient.details(key, result.kind, result.id)
                                                opening = false
                                                when {
                                                    // The request failed. Linking here made a series
                                                    // with no season that counts nothing, and said
                                                    // nothing about it - the very state the season
                                                    // list refuses to produce.
                                                    details == null -> failed = true
                                                    // A film, or a series TMDB states no seasons for:
                                                    // there is no season to ask about.
                                                    details.seasonCounts.isEmpty() -> onPicked(
                                                        TmdbLink.Choice(result.kind, result.id, result.name),
                                                    )
                                                    else -> seasonStep = details
                                                }
                                            }
                                        }
                                        .padding(vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    // The poster is the only thing that separates two series of the
                                    // same name: a name alone is a guess, a name and its picture is a
                                    // choice. A result TMDB has no picture for keeps the space, so
                                    // the names still line up down the list.
                                    Box(
                                        modifier = Modifier
                                            .size(width = 44.dp, height = 66.dp)
                                            .clip(RoundedCornerShape(4.dp))
                                            .background(MaterialTheme.colorScheme.surfaceVariant),
                                    ) {
                                        if (result.posterUrl != null) {
                                            AsyncImage(
                                                model = result.posterUrl,
                                                contentDescription = null,
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier.fillMaxSize(),
                                            )
                                        }
                                    }
                                    Spacer(Modifier.width(12.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(result.name, style = MaterialTheme.typography.bodyLarge)
                                        Text(
                                            text = listOfNotNull(result.year, result.kind).joinToString(FACT_SEPARATOR),
                                            style = MaterialTheme.typography.labelSmall,
                                        )
                                    }
                                }
                            }
                        }
                        failed -> Text(stringResource(AYMR.strings.tmdb_pick_failed))
                        searched -> Text(stringResource(AYMR.strings.tmdb_pick_none))
                    }
                } else {
                    SeasonList(
                        title = step,
                        current = emptySet(),
                        onConfirm = { seasons ->
                            onPicked(TmdbLink.Choice(step.kind, step.id, step.name, seasons))
                        },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (step != null) {
                        seasonStep = null
                    } else {
                        onDismiss()
                    }
                },
            ) {
                Text(stringResource(MR.strings.action_cancel))
            }
        },
    )
}

/**
 * The season of a title he already linked, so a link made before this step existed can still get its
 * season without picking the title again.
 */
@Composable
fun TmdbSeasonDialog(
    kind: String,
    id: Int,
    current: Set<Int>,
    onDismiss: () -> Unit,
    onPicked: (Set<Int>) -> Unit,
) {
    val preferences = remember { Injekt.get<TmdbPreferences>() }
    val key = remember {
        if (preferences.enabled().get()) TmdbClient.key(preferences.apiKey().get()) else ""
    }
    var details by remember(id) { mutableStateOf<TmdbClient.Title?>(null) }
    var loading by remember(id) { mutableStateOf(true) }

    LaunchedEffect(id, key) {
        loading = true
        details = if (key.isBlank()) null else TmdbClient.details(key, kind, id)
        loading = false
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(AYMR.strings.tmdb_pick_season_title)) },
        text = {
            Column {
                val loaded = details
                when {
                    loading -> CircularProgressIndicator()
                    loaded == null || loaded.seasonCounts.isEmpty() ->
                        Text(stringResource(AYMR.strings.tmdb_season_none))
                    else -> SeasonList(title = loaded, current = current, onConfirm = onPicked)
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

/** Every season TMDB lists for [title], with how many episodes that season holds. */
@Composable
private fun SeasonList(
    title: TmdbClient.Title,
    current: Set<Int>,
    onConfirm: (Set<Int>) -> Unit,
) {
    val seasons = title.seasonCounts.keys.sorted()
    var picked by remember(title.id) { mutableStateOf(current.filter { it in seasons }.toSet()) }
    Column {
        LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
            // Every season at once, and it can be taken apart again: ticking one by one is the same
            // list, so the two never disagree.
            item(key = "all") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            picked = if (picked.size == seasons.size) emptySet() else seasons.toSet()
                        }
                        .padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = picked.size == seasons.size, onCheckedChange = null)
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = stringResource(AYMR.strings.tmdb_season_all),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            items(seasons, key = { it }) { season ->
                val checked = season in picked
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            picked = if (checked) picked - season else picked + season
                        }
                        .padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = checked, onCheckedChange = null)
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = stringResource(
                            AYMR.strings.tmdb_season_item,
                            formatEpisodeNumber(season.toDouble()),
                            title.seasonCounts[season].toString(),
                        ),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
        // At least one season: a link that counts nothing is not a link.
        TextButton(
            onClick = { onConfirm(picked) },
            enabled = picked.isNotEmpty(),
        ) {
            Text(stringResource(MR.strings.action_ok))
        }
    }
}
