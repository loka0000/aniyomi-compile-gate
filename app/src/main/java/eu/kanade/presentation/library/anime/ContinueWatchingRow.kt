package eu.kanade.presentation.library.anime

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Cast
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import coil3.compose.AsyncImage
import eu.kanade.presentation.library.components.DownloadsBadge
import eu.kanade.presentation.library.components.LanguageBadge
import eu.kanade.presentation.library.components.SourceNameBadge
import eu.kanade.presentation.library.components.UnviewedBadge
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.model.AnimeCover
import tachiyomi.domain.feature.service.FeaturePreferences
import tachiyomi.domain.history.anime.interactor.GetAnimeHistory
import tachiyomi.domain.items.episode.interactor.GetEpisode
import tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.model.isFinished
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import tachiyomi.source.local.entries.anime.isLocal
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/** One series he is in the middle of, and the episode he is in the middle of it. */
data class ContinueWatchingItem(
    val animeId: Long,
    val title: String,
    val cover: AnimeCover,
    val episodeId: Long,
    val episodeNumber: Double,
    val progress: Float,
    val seenAt: Long,
    val sourceName: String? = null,
    val downloadCount: Long = 0L,
    val unseenCount: Long = 0L,
    val isLocal: Boolean = false,
    val sourceLanguage: String = "",
)

/**
 * «كمّل المشاهدة» on the library, folded away until he opens it.
 *
 * A strip with a title, like CloudStream's: closed it is one line, and opened it is a row of the
 * series he is in the middle of, each with its own picture and its own bar. The state is written
 * down, so a strip he folded stays folded the next time the library is opened, and one he opened
 * stays open.
 *
 * The history view carries the series and the episode number but not how far into the episode he
 * got, so the episodes of a series are read once for each series that is shown, and the series
 * itself once: four reads per card became two, and only for the newest history.
 */
@Composable
fun ContinueWatchingRow(
    onClick: (ContinueWatchingItem) -> Unit,
    onOpenSeries: (ContinueWatchingItem) -> Unit,
    onCast: (ContinueWatchingItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val preferences = remember { Injekt.get<PlayerPreferences>() }
    // His own "mark as watched" point. Collected, and handed to the loader below, so the card and
    // the series bar both decide "finished" from the same number. A row carries many series, so the
    // per-series mark is asked inside the loader, once per series.
    val progressThreshold by preferences.progressPreference().collectAsState()
    val expandedPreference = remember { preferences.continueWatchingExpanded() }
    var expanded by remember { mutableStateOf(expandedPreference.get()) }
    // The series he took out of the row, each with the history time it had when he took it out:
    // skipped until he plays something from it again, and nothing about the history is changed.
    val dismissedPreference = remember { preferences.continueWatchingDismissed() }
    var dismissed by remember { mutableStateOf(parseDismissed(dismissedPreference.get())) }
    // Picking more than one card to take out at once, and the question that guards taking the whole
    // row away: a row he clears by accident is a row he has to build again.
    var selecting by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var askingClearAll by remember { mutableStateOf(false) }
    val libraryPreferences = remember { Injekt.get<tachiyomi.domain.library.service.LibraryPreferences>() }
    // Collected, not captured: flipping the switch in settings used to reach the strip only after
    // the library was recreated.
    val showSourceName by libraryPreferences.sourceNameBadge().collectAsState()

    // A dismissal is the series and the history time it was made at, not the episode id. The row
    // shows the episode he is about to watch, and that episode moves the moment the one before it
    // counts as finished, so keying on it brought the series back with no action from him - and the
    // card he took out was there again the next time he opened the app.
    fun dismiss(items: Collection<ContinueWatchingItem>) {
        if (items.isEmpty()) return
        val updated = dismissed.toMutableMap()
        items.forEach { item ->
            // The later of the two times wins, so dismissing the same series twice keeps the newest.
            updated[item.animeId] = maxOf(updated[item.animeId] ?: Long.MIN_VALUE, item.seenAt)
        }
        // Kept to the newest entries: the map is read every time the library opens.
        val capped = updated.entries
            .sortedByDescending { it.value }
            .take(MAX_DISMISSED)
            .associate { it.key to it.value }
        dismissed = capped
        dismissedPreference.set(capped.map { "${it.key}:${it.value}" }.toSet())
    }

    // Read again every time the library comes back to the front. The strip sits above the pager and
    // stays composed for as long as the library is on screen, so reading it once meant a card still
    // showed the episode he had just finished, and the progress he had before watching it, until the
    // tab was rebuilt. Folding the strip is not a reason to ask the history again, so this is tied
    // to the screen coming back rather than to a recomposition.
    var items by remember { mutableStateOf<List<ContinueWatchingItem>?>(null) }
    // Whether the last read failed, so the strip can say so instead of drawing an empty box.
    var loadFailed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        scope.launch {
            // Guarded: this runs on the composition's own scope, so a throw here is not a missing
            // strip - it takes the library down with it. The reads behind it already answer empty
            // when they fail, but the history flow's first() is a database call like any other, and
            // a strip that cannot be read is not a reason to lose the screen.
            runCatching { loadContinueWatching(progressThreshold) }
                .onSuccess {
                    items = it
                    loadFailed = false
                }
                .onFailure { loadFailed = true }
        }
    }

    // Nothing to continue and nothing on the way: no line. A line that is still waiting on the
    // history is shown, so the strip does not appear a moment after the library does.
    val knownItems = items

    // The rows on the screen: the ones he has not taken out yet. Read here rather than inside the
    // row so the picking header and the row itself agree on what is showing.
    val shown = knownItems.orEmpty().filterNot { item ->
        (dismissed[item.animeId] ?: Long.MIN_VALUE) >= item.seenAt
    }

    // Taken out one by one until none is left, the strip goes with them instead of staying as an
    // empty box. While the history is still being read there is nothing to decide yet, so the line
    // stays.
    // A read that failed is not an empty row: the titled box with no cards under it read as «nothing
    // to continue», which is a claim about his library that is not true.
    if (knownItems == null && loadFailed) {
        Text(
            text = stringResource(AYMR.strings.continue_watching_load_failed),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )
        return
    }

    if (knownItems != null && shown.isEmpty()) return

    // The strip is a section of its own: a block with its own edges, so it reads as separate from
    // the library under it whether it is folded or open. Folded, the block is one line tall and the
    // page moves up with it - there is no empty space left where the cards were.
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        expanded = !expanded
                        expandedPreference.set(expanded)
                    }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(AYMR.strings.continue_watching_title),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                if (selecting) {
                    TextButton(onClick = {
                        dismiss(shown.filter { it.animeId in picked })
                        picked = emptySet()
                        selecting = false
                    }) {
                        Text(text = stringResource(AYMR.strings.continue_watching_delete_picked, picked.size))
                    }
                    TextButton(onClick = {
                        selecting = false
                        picked = emptySet()
                    }) {
                        Text(text = stringResource(AYMR.strings.guide_close))
                    }
                } else if (expanded) {
                    IconButton(onClick = { askingClearAll = true }) {
                        Icon(
                            imageVector = Icons.Outlined.Delete,
                            contentDescription = stringResource(AYMR.strings.continue_watching_clear_all),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            AnimatedVisibility(visible = expanded) {
                LazyRow(
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                ) {
                    items(shown, key = { it.animeId }) { item ->
                        ContinueWatchingCard(
                            item = item,
                            selecting = selecting,
                            picked = item.animeId in picked,
                            sourceNameBadge = showSourceName,
                            onClick = {
                                if (selecting) {
                                    picked = if (item.animeId in picked) {
                                        picked - item.animeId
                                    } else {
                                        picked + item.animeId
                                    }
                                } else {
                                    onClick(item)
                                }
                            },
                            onSelect = {
                                selecting = true
                                picked = picked + item.animeId
                            },
                            onRemoveFromRow = {
                                dismiss(listOf(item))
                            },
                            onOpenSeries = { onOpenSeries(item) },
                            onCast = { onCast(item) },
                        )
                    }
                }
            }
        }
    }

    if (askingClearAll) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { askingClearAll = false },
            title = { Text(text = stringResource(AYMR.strings.continue_watching_clear_all)) },
            text = { Text(text = stringResource(AYMR.strings.continue_watching_clear_all_confirm)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        dismiss(shown)
                        askingClearAll = false
                    },
                ) {
                    Text(text = stringResource(AYMR.strings.continue_watching_clear_all_action))
                }
            },
            dismissButton = {
                TextButton(onClick = { askingClearAll = false }) {
                    Text(text = stringResource(AYMR.strings.guide_close))
                }
            },
        )
    }
}

@Composable
private fun ContinueWatchingCard(
    item: ContinueWatchingItem,
    selecting: Boolean,
    picked: Boolean,
    sourceNameBadge: Boolean,
    onSelect: () -> Unit,
    onClick: () -> Unit,
    onRemoveFromRow: () -> Unit,
    onOpenSeries: () -> Unit,
    onCast: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Box {
        // One press opens the episode; the long press is the row's own menu, and it never fires
        // the press that opens it.
        Column(
            modifier = Modifier
                .width(112.dp)
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = { menuOpen = true },
                ),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier
                    .width(112.dp)
                    .height(158.dp),
            ) {
                Box {
                    AsyncImage(
                        model = item.cover,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(158.dp)
                            .clip(RoundedCornerShape(8.dp)),
                    )
                    if (item.progress > 0f) {
                        LinearProgressIndicator(
                            progress = { item.progress },
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(3.dp),
                        )
                    }
                    // The name of the extension the series came from, when he asked for it: the same
                    // switch that puts it on the library's posters puts it here too.
                    Column(
                        modifier = Modifier.align(Alignment.TopStart).padding(4.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        item.sourceName?.takeIf { sourceNameBadge }?.let { SourceNameBadge(it) }
                        DownloadsBadge(count = item.downloadCount)
                        UnviewedBadge(count = item.unseenCount)
                        LanguageBadge(isLocal = item.isLocal, sourceLanguage = item.sourceLanguage)
                    }
                    Icon(
                        imageVector = when {
                            selecting && picked -> Icons.Default.CheckCircle
                            // Choosing, and not chosen: an empty circle says the card can be picked.
                            // A play triangle on every unpicked card read as "press to play" in a
                            // mode where a press only picks.
                            selecting -> Icons.Outlined.RadioButtonUnchecked
                            else -> Icons.Default.PlayArrow
                        },
                        contentDescription = null,
                        tint = if (selecting && picked) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onPrimary
                        },
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(4.dp),
                    )
                }
            }
            Text(
                text = item.title,
                style = MaterialTheme.typography.labelSmall,
            )
            Text(
                text = stringResource(
                    AYMR.strings.continue_watching_episode,
                    eu.kanade.presentation.util.formatEpisodeNumber(item.episodeNumber),
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // The row's own menu: it takes the episode out of the row, and nothing else - the episode
        // stays in the library and how far he got in it is not touched.
        val castEnabled by remember { Injekt.get<FeaturePreferences>() }.cast().collectAsState()
        DropdownMenu(
            expanded = menuOpen,
            onDismissRequest = { menuOpen = false },
        ) {
            DropdownMenuItem(
                text = { Text(stringResource(AYMR.strings.continue_watching_remove)) },
                leadingIcon = { Icon(Icons.Outlined.Close, contentDescription = null) },
                onClick = {
                    menuOpen = false
                    onRemoveFromRow()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(AYMR.strings.continue_watching_select)) },
                leadingIcon = { Icon(Icons.Outlined.CheckCircle, contentDescription = null) },
                onClick = {
                    menuOpen = false
                    onSelect()
                },
            )
            // Only when casting is switched on: the entry opens the server sheet, and with the feature
            // off that sheet leads nowhere - a menu item that opens a door onto a wall.
            if (castEnabled) {
                DropdownMenuItem(
                    text = { Text(stringResource(AYMR.strings.continue_watching_cast)) },
                    leadingIcon = { Icon(Icons.Outlined.Cast, contentDescription = null) },
                    onClick = {
                        menuOpen = false
                        onCast()
                    },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(AYMR.strings.continue_watching_open_series)) },
                // A navigation action, not an information one: the arrow the app draws for "go
                // there", in the same auto-mirrored set as the rest of its forward arrows.
                leadingIcon = { Icon(Icons.AutoMirrored.Outlined.ArrowForward, contentDescription = null) },
                onClick = {
                    menuOpen = false
                    onOpenSeries()
                },
            )
        }
    }
}

/**
 * The twenty series he is in the middle of, the one he played last first.
 *
 * One series appears once. The episode it shows is the one he last opened while that one is not
 * finished; once it is, the row moves on to the next episode of the series, which is what he is
 * about to watch. A series with nothing left to watch - the last episode finished, or no episode
 * after the one he finished - leaves the row and does not come back, and nothing about the history
 * is changed to make that happen.
 */
private suspend fun loadContinueWatching(progressThreshold: Float): List<ContinueWatchingItem> =
    // Off the main thread: this runs on every ON_RESUME of the library, for up to sixty series, and
    // one of the numbers on a card is read from the disk - AnimeDownloadManager.getDownloadCount
    // lists the directory for a local series or the «Aniyomi videos» folder. The Room reads hop on
    // their own; the disk read does not.
    withContext(Dispatchers.IO) {
        val history = Injekt.get<GetAnimeHistory>().subscribe("").first()
        val getEpisode = Injekt.get<GetEpisode>()
        val getEpisodes = Injekt.get<GetEpisodesByAnimeId>()
        // The series he took out, with the history time each one was taken out at. An entry that
        // cannot be read is dropped where it is read: the map is read on every open of the library.
        val playerPreferences = Injekt.get<PlayerPreferences>()
        val rawDismissed = playerPreferences.continueWatchingDismissed().get()
        val dismissed = parseDismissed(rawDismissed)
        if (dismissed.size != rawDismissed.size) {
            playerPreferences.continueWatchingDismissed()
                .set(dismissed.map { "${it.key}:${it.value}" }.toSet())
        }
        // The old per-episode list is cleared once and never read again. Two mechanisms answering
        // the same question is how a card came back after it had been taken out.
        val legacyHidden = playerPreferences.continueWatchingHidden()
        if (legacyHidden.get().isNotEmpty()) legacyHidden.set(emptySet())
        // The same numbers the library's posters carry, from the same switches: a row card is a poster
        // of the same series, so it says the same things about it.
        val libraryPrefs = Injekt.get<tachiyomi.domain.library.service.LibraryPreferences>()
        val showDownloads = libraryPrefs.downloadBadge().get()
        val showUnseen = libraryPrefs.unreadBadge().get()
        val showLocal = libraryPrefs.localBadge().get()
        val showLanguage = libraryPrefs.languageBadge().get()
        val downloadManager = Injekt.get<eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager>()
        val sourceManager = Injekt.get<tachiyomi.domain.source.anime.service.AnimeSourceManager>()
        val getAnime = Injekt.get<tachiyomi.domain.entries.anime.interactor.GetAnime>()
        // The rows, newest first, one per series. Read in parallel: a big library meant sixty rows of
        // two database reads one after another on every resume, which is a visible pause on the first
        // screen he opens.
        val rows = history
            .sortedByDescending { it.seenAt?.time ?: 0L }
            .distinctBy { it.animeId }
            // Taken out and not played since: the row leaves the series alone until a history line
            // newer than the one it was dismissed at arrives. Playing anything from the series is
            // what writes that line, so the card comes back on its own.
            .filter { row -> (dismissed[row.animeId] ?: Long.MIN_VALUE) < (row.seenAt?.time ?: 0L) }
            .take(HISTORY_ROWS)

        val resolved = coroutineScope {
            rows.map { row ->
                async {
                    // A series whose episodes cannot be read is skipped for this load and nothing
                    // more: a failed read must never be taken for a dismissal, or the card would be
                    // gone until something else brought it back.
                    try {
                        val episodes = getEpisodes.await(row.animeId)
                        val last = episodes.firstOrNull { it.id == row.episodeId }
                            ?: getEpisode.await(row.episodeId)
                            ?: return@async null
                        val candidate: Episode
                        val progress: Float
                        // This series' own mark when it has one: a series set to 50% is finished at
                        // 50% here as it is in the player.
                        val threshold = playerPreferences.watchedFraction(row.animeId)
                        val unfinished = last.takeIf { !it.isFinished(threshold) }
                        if (unfinished != null) {
                            candidate = unfinished
                            progress = unfinished.fractionSeen()
                        } else {
                            // That one is over: the next episode is what he is about to watch, with nothing
                            // seen.
                            candidate = episodes
                                .filter { it.episodeNumber > row.episodeNumber }
                                .sortedBy { it.episodeNumber }
                                // The same mark the finished test above used: with a series set to
                                // 50%, asking the app-wide one here named an episode he had already
                                // finished as the next thing to watch.
                                .firstOrNull { !it.isFinished(threshold) }
                                ?: return@async null
                            progress = 0f
                        }
                        val anime = if (showDownloads || showLocal) getAnime.await(row.animeId) else null
                        ContinueWatchingItem(
                            animeId = row.animeId,
                            title = row.title,
                            cover = row.coverData,
                            episodeId = candidate.id,
                            episodeNumber = candidate.episodeNumber,
                            progress = progress,
                            seenAt = row.seenAt?.time ?: 0L,
                            sourceName = sourceNameOf(row.coverData.sourceId),
                            downloadCount = if (showDownloads) {
                                anime?.let { downloadManager.getDownloadCount(it).toLong() } ?: 0L
                            } else {
                                0L
                            },
                            unseenCount = if (showUnseen) {
                                episodes.count { !it.seen }.toLong()
                            } else {
                                0L
                            },
                            isLocal = if (showLocal) {
                                anime?.isLocal() == true
                            } else {
                                false
                            },
                            sourceLanguage = if (showLanguage) {
                                runCatching { sourceManager.getOrStub(row.coverData.sourceId).lang }.getOrDefault("")
                            } else {
                                ""
                            },
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logcat(LogPriority.WARN, e) { "Could not read a continue-watching row" }
                        null
                    }
                }
            }.awaitAll()
        }

        resolved.filterNotNull().take(20)
    }

/** How far into the file he got, as the bar under the picture reads it. */
private fun Episode.fractionSeen(): Float {
    val total = totalSeconds
    return if (total > 0L) (lastSecondSeen.toFloat() / total).coerceIn(0f, 1f) else 0f
}

/** The name of the extension a series is saved from, or null when the source is gone. */
private fun sourceNameOf(sourceId: Long): String? = runCatching {
    Injekt.get<tachiyomi.domain.source.anime.service.AnimeSourceManager>().get(sourceId)?.name
}.getOrNull()

/** The newest history rows worth reading: twenty cards, and room for the rows that resolve to none. */
private const val HISTORY_ROWS = 60

/** The most dismissed series kept: a series dismissed long ago is not coming back on its own. */
private const val MAX_DISMISSED = 300

/**
 * The stored dismissals, «animeId:seenAt», as a map from the series to the history time it was
 * taken out at. An entry that cannot be read is left out rather than kept as a zero.
 */
private fun parseDismissed(raw: Set<String>): Map<Long, Long> = raw.mapNotNull { entry ->
    val animeId = entry.substringBefore(':').toLongOrNull() ?: return@mapNotNull null
    val seenAt = entry.substringAfter(':', "").toLongOrNull() ?: return@mapNotNull null
    animeId to seenAt
}.toMap()
