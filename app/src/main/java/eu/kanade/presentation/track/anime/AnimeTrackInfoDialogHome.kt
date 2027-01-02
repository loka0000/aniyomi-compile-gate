package eu.kanade.presentation.track.anime

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.tooling.preview.PreviewLightDark
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.unit.dp
import dev.icerock.moko.resources.StringResource
import eu.kanade.presentation.entries.anime.FACT_SEPARATOR
import eu.kanade.presentation.entries.anime.GuideLine
import eu.kanade.presentation.entries.anime.PartLineText
import eu.kanade.presentation.entries.anime.guideLineText
import eu.kanade.presentation.entries.anime.guideSourceNamesOf
import eu.kanade.presentation.entries.anime.nextEpisodeText
import eu.kanade.presentation.entries.anime.rememberAnimePartLines
import eu.kanade.presentation.entries.anime.rememberAnimePartLinesByService
import eu.kanade.presentation.entries.anime.rememberGuidePartLines
import eu.kanade.presentation.theme.InstinctColors
import eu.kanade.presentation.theme.TachiyomiPreviewTheme
import eu.kanade.presentation.track.components.TrackLogoIcon
import eu.kanade.presentation.track.manga.TrackDetailsItem
import eu.kanade.presentation.track.manga.TrackInfoItemMenu
import eu.kanade.presentation.util.formatEpisodeNumber
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.anime.AnimeGuide
import eu.kanade.tachiyomi.data.anime.AnimeParts
import eu.kanade.tachiyomi.data.track.AnimeTracker
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.ui.entries.anime.track.AnimeTrackItem
import eu.kanade.tachiyomi.util.lang.toLocalDate
import eu.kanade.tachiyomi.util.system.copyToClipboard
import kotlinx.coroutines.delay
import tachiyomi.domain.tmdb.service.TmdbPreferences
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.format.DateTimeFormatter

@Composable
fun AnimeTrackInfoDialogHome(
    trackItems: List<AnimeTrackItem>,
    dateFormat: DateTimeFormatter,
    onStatusClick: (AnimeTrackItem) -> Unit,
    onEpisodeClick: (AnimeTrackItem) -> Unit,
    onScoreClick: (AnimeTrackItem) -> Unit,
    onStartDateEdit: (AnimeTrackItem) -> Unit,
    onEndDateEdit: (AnimeTrackItem) -> Unit,
    onNewSearch: (AnimeTrackItem) -> Unit,
    onAddEntry: (AnimeTrackItem) -> Unit,
    onExtraRemoved: (AnimeTrackItem) -> Unit,
    onOpenInBrowser: (AnimeTrackItem) -> Unit,
    onRemoved: (AnimeTrackItem) -> Unit,
    onCopyLink: (AnimeTrackItem) -> Unit,
    onTogglePrivate: (AnimeTrackItem) -> Unit,
    animeId: Long? = null,
    animeTitle: String = "",
) {
    val guide = remember { Injekt.get<AnimeGuide>() }
    // Saved, not just remembered: turning the phone with the guide open must not close it.
    var showGuide by rememberSaveable { mutableStateOf(false) }
    // Every catalogue the guide knows, every time - not only the services he is signed into. Each
    // is searched on its own public catalogue, so an unlinked service answers just the same, and
    // the guide used to ask only the linked ones: a service he had not linked was never asked, and
    // TMDB could never appear at all because it is not a tracker.
    val trackerManager = remember { Injekt.get<TrackerManager>() }
    val tmdbPreferences = remember { Injekt.get<TmdbPreferences>() }
    val tmdbKey by tmdbPreferences.apiKey().collectAsState()
    val guideServices = remember(tmdbKey) {
        AnimeParts.GUIDE_SERVICES.map { key ->
            val tracker = trackerManager.trackers.firstOrNull { AnimeParts.keyOf(it.id) == key }
            GuideService(
                key = key,
                name = tracker?.name ?: if (key == "tmdb") "TMDB" else key,
                tracker = tracker,
                // TMDB's catalogue is the one that cannot be asked without a key he has to supply.
                needsSetup = key == "tmdb" && tmdbKey.isBlank(),
            )
        }
    }
    // The line he is about to take out of the guide, while the question is on the screen. The key is
    // what is saved, not the pick: a rotation must not drop the question, and the pick is found again
    // from the lines already drawn, so what is saved is one short string.
    var askingToRemoveKey by rememberSaveable { mutableStateOf<String?>(null) }
    // Which services' season lists are open, by tracker id - never by position: the list is rebuilt
    // from the database and a position is not a service.
    var expandedServices by rememberSaveable { mutableStateOf(emptyList<Long>()) }
    // The countdowns have to keep counting while the sheet is open, so the clock is one minute-level
    // ticker for the whole sheet - never a timer in every row.
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000L)
            nowMs = System.currentTimeMillis()
        }
    }
    // Each service's own seasons: what that catalogue says, not the fullest answer of the lot.
    val partLinesByService = if (animeId != null) {
        rememberAnimePartLinesByService(animeId, animeTitle)
    } else {
        emptyMap()
    }
    // The services' own names for the picks' lines, so a line says which site it came from.
    val guideSourceNames = guideSourceNamesOf(trackItems)

    Column(
        modifier = Modifier
            .animateContentSize()
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
            .windowInsetsPadding(WindowInsets.systemBars),
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        // «دليل المسلسلات» opens from a row of its own, above the services, and it searches every
        // linked service at once. Everything he picked there is drawn under that same row, in one
        // block whichever service it came from, while the trackers keep their own lines below.
        val storedGuideLines = if (animeId != null) {
            rememberGuidePartLines(animeId, guideSourceNames)
        } else {
            emptyList()
        }
        // The trackers' own lines are read here, before the guide's block is drawn, because the block
        // shows the number the trackers draw for a part he picked: a pick is a snapshot nothing
        // refreshes, and the sheet was drawing the stored count in the guide's block and the live one a
        // few lines below it, for the same part.
        val trackerPartLines = if (animeId != null) {
            rememberAnimePartLines(animeId, animeTitle)
        } else {
            emptyList()
        }
        // Only the parts the trackers describe once: a film and a first season can both sit at
        // (season 1, part 1), and keyed on the numbers alone both guide lines borrowed the same live
        // line - the same count, the same aired figure, the same state. Where the numbers are shared,
        // the pick keeps its own stored line instead of showing the other one's.
        val liveByPart = trackerPartLines
            .filter { it.season != null }
            .groupBy { it.season to it.part }
            .filterValues { it.size == 1 }
            .mapValues { it.value.first() }
        // The tracker's live line lends the guide's line its number, and nothing else: the guide's
        // line keeps the service's name and the «مختار» mark, and a live line that states no count
        // never replaces a count the pick does state - the pick read «12 episodes» and became
        // «حلقات مش معروفة» the moment the entry was linked.
        val guideLines = storedGuideLines.map { line ->
            val live = liveByPart[line.pick.season to line.pick.part]
            if (live != null && !live.unknownCount) {
                line.copy(text = guideLineText(line.label, live.text, line.picked))
            } else {
                line
            }
        }
        // «اربط الكل» above the strips: one name box and one press links every season of the series
        // on every service, and the seasons come back as boxes with their services inside them.
        if (animeId != null) {
            AnimeLinkAllHost(animeId = animeId, animeTitle = animeTitle)
        }

        // The row is always there: he asked to reach the guide from a series with nothing linked
        // yet, and the guide says on its own what it can do when there is no service to search.
        GuideBlock(
            services = guideServices,
            lines = guideLines,
            onRemoveLine = { pick -> askingToRemoveKey = pick.lineKey },
            enabled = true,
            onClick = { showGuide = true },
        )

        // The TMDB row is a service row like the trackers', in the same list and the same place: it
        // used to be drawn after every tracker block, at the bottom of a long sheet, so a series
        // linked to both showed what looked like one service.
        if (animeId != null) {
            TmdbLinkItem(animeId = animeId, animeTitle = animeTitle, nowMs = nowMs)
        }

        // One block per service: its own row first, then the extra entries he linked on it, then
        // the button that links one more.
        trackItems.filter { it.extra == null }.forEach { item ->
            // What this service itself answered - its lines and its own next episode - read once and
            // used by the row above and the block below, so the two can never disagree.
            val serviceParts = partLinesByService[item.tracker.id]
            if (item.track != null) {
                val supportsScoring = item.tracker.animeService.getScoreList().isNotEmpty()
                val supportsReadingDates = item.tracker.supportsReadingDates
                val supportsPrivate = item.tracker.supportsPrivateTracking
                TrackInfoItem(
                    title = item.track.title,
                    tracker = item.tracker,
                    status = (item.tracker as? AnimeTracker)?.getStatusForAnime(item.track.status),
                    onStatusClick = { onStatusClick(item) },
                    // The one formatter the series page and the player use: a series whose next
                    // episode is 12.5 says 12.5 here too, with the decimal separator the language
                    // itself writes - a bare dot in an Arabic line reorders the number.
                    episodes = formatEpisodeNumber(item.track.lastEpisodeSeen).let {
                        val totalEpisodes = item.track.totalEpisodes
                        if (totalEpisodes > 0) {
                            "$it / ${formatEpisodeNumber(totalEpisodes.toDouble())}"
                        } else {
                            it
                        }
                    },
                    onEpisodesClick = { onEpisodeClick(item) },
                    score = item.tracker.animeService.displayScore(item.track)
                        .takeIf { supportsScoring && item.track.score != 0.0 },
                    onScoreClick = { onScoreClick(item) }
                        .takeIf { supportsScoring },
                    startDate = remember(item.track.startDate) {
                        dateFormat.format(
                            item.track.startDate.toLocalDate(),
                        )
                    }
                        .takeIf { supportsReadingDates && item.track.startDate != 0L },
                    onStartDateClick = { onStartDateEdit(item) } // TODO
                        .takeIf { supportsReadingDates },
                    endDate = dateFormat.format(item.track.finishDate.toLocalDate())
                        .takeIf { supportsReadingDates && item.track.finishDate != 0L },
                    onEndDateClick = { onEndDateEdit(item) }
                        .takeIf { supportsReadingDates },
                    onNewSearch = { onNewSearch(item) },
                    onOpenInBrowser = { onOpenInBrowser(item) },
                    onRemoved = { onRemoved(item) },
                    onCopyLink = { onCopyLink(item) },
                    private = item.track.private,
                    onTogglePrivate = { onTogglePrivate(item) }
                        .takeIf { supportsPrivate },
                    // This service's own next episode, in the row's empty end slot.
                    // The moment, when this service stated one, so the row counts to the same place as
                    // the line under the card above it.
                    nextEpisode = serviceParts?.nextAirDate?.let {
                        nextEpisodeText(it, nowMs, serviceParts.nextAirMillis)
                    },
                )
            } else {
                TrackInfoItemEmpty(
                    tracker = item.tracker,
                    onNewSearch = { onNewSearch(item) },
                )
            }

            val extras = trackItems.filter { it.extra != null && it.tracker.id == item.tracker.id }
            // Each entry counts from where the entry before it ends, so the row shows the number the
            // service itself holds rather than the number of the whole series.
            var offset = item.track?.totalEpisodes ?: 0L
            val entries = extras.map { extra ->
                // Double, not Long: the fraction is what he is missing. Truncating here was the
                // second place in this sheet that dropped it.
                val inEntry = ((extra.track?.lastEpisodeSeen ?: 0.0) - offset.toDouble())
                    .coerceAtLeast(0.0)
                offset += extra.track?.totalEpisodes ?: 0L
                extra to inEntry
            }
            val serviceLines = serviceParts?.lines.orEmpty()
            if (serviceLines.isNotEmpty()) {
                ServicePartLines(
                    lines = serviceLines,
                    expanded = item.tracker.id in expandedServices,
                    onToggle = {
                        expandedServices = if (item.tracker.id in expandedServices) {
                            expandedServices - item.tracker.id
                        } else {
                            expandedServices + item.tracker.id
                        }
                    },
                )
            }

            if (entries.isNotEmpty()) {
                ExtraTrackGroupItem(
                    tracker = item.tracker,
                    entries = entries,
                    onRemoved = onExtraRemoved,
                )
            }

            TextButton(
                onClick = { onAddEntry(item) },
                modifier = Modifier.padding(start = 56.dp),
            ) {
                Text(text = stringResource(MR.strings.track_add_entry))
            }
        }

        // TMDB is a row he chooses himself, never something matched from the title.
        if (animeId != null) {
            // One line taken out of the guide, and nothing else about the series touched.
            val askingToRemove = askingToRemoveKey
                ?.let { key -> guideLines.firstOrNull { it.pick.lineKey == key }?.pick }
            askingToRemove?.let { pick ->
                AlertDialog(
                    onDismissRequest = { askingToRemoveKey = null },
                    title = { Text(text = stringResource(AYMR.strings.guide_line_remove_title)) },
                    text = { Text(text = stringResource(AYMR.strings.guide_line_remove_text)) },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                guide.remove(animeId, pick)
                                askingToRemoveKey = null
                            },
                        ) {
                            Text(text = stringResource(AYMR.strings.guide_line_remove_yes))
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { askingToRemoveKey = null }) {
                            Text(text = stringResource(AYMR.strings.guide_line_remove_no))
                        }
                    },
                )
            }
            if (showGuide) {
                AnimeGuideDialog(
                    animeId = animeId,
                    services = guideServices,
                    initialQuery = animeTitle,
                    guide = guide,
                    onSaved = {},
                    onDismiss = { showGuide = false },
                )
            }
        }
    }
}

/**
 * The collapsed row's empty end slot: when this service's next episode lands, in red.
 *
 * Red on purpose and not the gold of the season lines, so a pending episode reads differently from a
 * tracked one. [MaterialTheme.colorScheme.error] is the theme's own red - the one this dark theme keeps
 * legible at row text size - rather than a hand-picked colour that could sink into the surface.
 */
@Composable
internal fun serviceNextEpisode(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
        // Wraps instead of ending in an ellipsis: the date and the countdown are the whole point of
        // the slot, and a narrow row must not eat the half that says when.
        modifier = modifier.padding(horizontal = 8.dp),
    )
}

@Composable
private fun TrackInfoItem(
    title: String,
    tracker: Tracker,
    status: StringResource?,
    onStatusClick: () -> Unit,
    episodes: String,
    onEpisodesClick: () -> Unit,
    score: String?,
    onScoreClick: (() -> Unit)?,
    startDate: String?,
    onStartDateClick: (() -> Unit)?,
    endDate: String?,
    onEndDateClick: (() -> Unit)?,
    onNewSearch: () -> Unit,
    onOpenInBrowser: () -> Unit,
    onRemoved: () -> Unit,
    onCopyLink: () -> Unit,
    private: Boolean,
    onTogglePrivate: (() -> Unit)?,
    nextEpisode: String? = null,
) {
    val context = LocalContext.current
    Column {
        Row(
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BadgedBox(
                badge = {
                    if (private) {
                        Badge(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.absoluteOffset(x = (-5).dp),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.VisibilityOff,
                                contentDescription = stringResource(MR.strings.tracked_privately),
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }
                },
            ) {
                TrackLogoIcon(
                    tracker = tracker,
                    onClick = onOpenInBrowser,
                    onLongClick = onCopyLink,
                )
            }
            Box(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .weight(1f)
                    .combinedClickable(
                        onClick = onNewSearch,
                        onLongClick = {
                            context.copyToClipboard(title, title)
                        },
                    )
                    .padding(start = 16.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            if (nextEpisode != null) {
                serviceNextEpisode(
                    text = nextEpisode,
                    modifier = Modifier.weight(1f),
                )
            }
            VerticalDivider()
            TrackInfoItemMenu(
                onOpenInBrowser = onOpenInBrowser,
                onRemoved = onRemoved,
                onCopyLink = onCopyLink,
                private = private,
                onTogglePrivate = onTogglePrivate,
            )
        }

        Box(
            modifier = Modifier
                .padding(top = 12.dp)
                .clip(MaterialTheme.shapes.medium)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .padding(8.dp)
                .clip(RoundedCornerShape(6.dp)),
        ) {
            Column {
                Row(modifier = Modifier.height(IntrinsicSize.Min)) {
                    TrackDetailsItem(
                        modifier = Modifier.weight(1f),
                        text = status?.let { stringResource(it) } ?: "",
                        onClick = onStatusClick,
                    )
                    VerticalDivider()
                    TrackDetailsItem(
                        modifier = Modifier.weight(1f),
                        text = episodes,
                        onClick = onEpisodesClick,
                    )
                    if (onScoreClick != null) {
                        VerticalDivider()
                        TrackDetailsItem(
                            modifier = Modifier.weight(1f),
                            text = score,
                            placeholder = stringResource(MR.strings.score),
                            onClick = onScoreClick,
                        )
                    }
                }

                if (onStartDateClick != null && onEndDateClick != null) {
                    HorizontalDivider()
                    Row(modifier = Modifier.height(IntrinsicSize.Min)) {
                        TrackDetailsItem(
                            modifier = Modifier.weight(1F),
                            text = startDate,
                            placeholder = stringResource(MR.strings.track_started_reading_date),
                            onClick = onStartDateClick,
                        )
                        VerticalDivider()
                        TrackDetailsItem(
                            modifier = Modifier.weight(1F),
                            text = endDate,
                            placeholder = stringResource(MR.strings.track_finished_reading_date),
                            onClick = onEndDateClick,
                        )
                    }
                }
            }
        }
    }
}

/**
 * One service's own seasons, under its own block, opened by its own row.
 *
 * Collapsed it is one line saying the service has seasons and how many; opened it is that catalogue's
 * chain, the same lines the series page draws, for that service alone. The open state lives in the
 * sheet, keyed by tracker id, so a list rebuilt from the database cannot open the wrong service.
 */
@Composable
internal fun ServicePartLines(
    lines: List<PartLineText>,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    Column(modifier = Modifier.animateContentSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle)
                .padding(start = 56.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(AYMR.strings.tracker_parts_seasons),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Text(
                // The formatter, not string interpolation: an Int interpolated into text writes ASCII
                // digits, so this badge read "3" in an Arabic sheet where every other number is Arabic.
                text = formatEpisodeNumber(lines.size.toDouble()),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Icon(
                imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (expanded) {
            Column(modifier = Modifier.padding(start = 56.dp, bottom = 6.dp)) {
                lines.forEach { line ->
                    Text(
                        text = line.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = InstinctColors.AvailabilityGold,
                        // A season that is over is struck through, in the same gold: done, not disabled.
                        textDecoration = if (line.finished) TextDecoration.LineThrough else null,
                        modifier = Modifier.padding(top = if (line.continuesSeason) 8.dp else 4.dp),
                    )
                }
            }
        }
    }
}

/**
 * The entries he linked beside the table's row on one service, on one line.
 *
 * The seasons are what he is counting, so the line is the seasons themselves - «(S1, S2, S3)» - and
 * what they add up to, instead of a stack of rows that pushed everything below them off the sheet.
 * Tapping the line opens the entries, each with its own progress and the button that drops it, so
 * one line never hides which entry is which or takes away the way to remove one.
 */
@Composable
private fun ExtraTrackGroupItem(
    tracker: Tracker,
    entries: List<Pair<AnimeTrackItem, Double>>,
    onRemoved: (AnimeTrackItem) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val seasons = entries.mapNotNull { it.first.extra?.season }.distinct().sorted()
    val watched = entries.sumOf { it.second }
    val total = entries.sumOf { it.first.track?.totalEpisodes ?: 0L }
    Column(modifier = Modifier.animateContentSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(start = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TrackLogoIcon(tracker = tracker)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 16.dp),
            ) {
                Text(
                    text = if (seasons.isNotEmpty()) {
                        seasons.joinToString(", ", prefix = "(", postfix = ")") { "S$it" }
                    } else {
                        // No season in any of the titles: the entries' own title says what they are.
                        entries.first().first.track?.title.orEmpty()
                    },
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = if (total > 0L) {
                        "${formatEpisodeNumber(watched)} / ${formatEpisodeNumber(total.toDouble())}"
                    } else {
                        formatEpisodeNumber(watched)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (expanded) {
            entries.forEach { (item, inEntry) ->
                ExtraTrackInfoItem(
                    item = item,
                    watchedInEntry = inEntry,
                    onRemoved = { onRemoved(item) },
                )
            }
        }
    }
}

/**
 * One extra entry: the title the service holds for it, how far it has been watched, and the button
 * that drops it. It is not the row the tracking table owns, so it has no status or score of its own.
 */
@Composable
private fun ExtraTrackInfoItem(
    item: AnimeTrackItem,
    watchedInEntry: Double,
    onRemoved: () -> Unit,
) {
    val track = item.track ?: return
    Row(
        modifier = Modifier.padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TrackLogoIcon(tracker = item.tracker)
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(start = 16.dp),
        ) {
            Text(
                text = track.title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = if (track.totalEpisodes > 0L) {
                    "${formatEpisodeNumber(watchedInEntry)} / " +
                        formatEpisodeNumber(track.totalEpisodes.toDouble())
                } else {
                    formatEpisodeNumber(watchedInEntry)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = onRemoved) {
            Icon(
                imageVector = Icons.Filled.Delete,
                contentDescription = stringResource(MR.strings.action_delete),
                tint = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun TrackInfoItemEmpty(
    tracker: Tracker,
    onNewSearch: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TrackLogoIcon(tracker)
        TextButton(
            onClick = onNewSearch,
            modifier = Modifier
                .padding(start = 16.dp)
                .weight(1f),
        ) {
            Text(text = stringResource(MR.strings.add_tracking))
        }
    }
}

@PreviewLightDark
@Composable
private fun TrackInfoDialogHomePreviews(
    @PreviewParameter(AnimeTrackInfoDialogHomePreviewProvider::class)
    content: @Composable () -> Unit,
) {
    TachiyomiPreviewTheme { content() }
}

/**
 * The colour behind the guide's mark: the gold of its lines, dark enough for the mark to read on it.
 * The services use their own brand colours in that slot; the guide is not a service, so it uses the
 * one colour the whole guide is drawn in.
 */
private val GuideLogoBackground = Color(0xFF2A2314)

/**
 * «دليل المسلسلات»'s own block at the top of the sheet: the row that opens the guide, the services
 * it will search, and every line he picked there - one block, whichever service each line came
 * from. The trackers keep their own lines further down.
 */
@Composable
private fun GuideBlock(
    services: List<GuideService>,
    lines: List<GuideLine>,
    enabled: Boolean,
    onClick: () -> Unit,
    onRemoveLine: (AnimeGuide.Pick) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
                .padding(vertical = 4.dp),
        ) {
            // The guide's own mark, in the same slot as a service's logo and the same size, so the
            // row reads as something that opens rather than as a line of text. The mark is a list of
            // entries, not a service: the guide searches the services, it is not one of them.
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .background(color = GuideLogoBackground, shape = MaterialTheme.shapes.medium)
                    .padding(4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_guide_logo),
                    contentDescription = null,
                )
            }
            Column(modifier = Modifier.padding(start = 16.dp)) {
                Text(
                    text = stringResource(AYMR.strings.guide_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = if (services.isEmpty()) {
                        stringResource(AYMR.strings.guide_no_service)
                    } else {
                        services.joinToString(FACT_SEPARATOR) { it.name }
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        if (lines.isNotEmpty()) {
            Column(modifier = Modifier.padding(start = 8.dp, top = 2.dp)) {
                lines.forEach { line ->
                    // A tap on a line asks to take that one line out of the guide: the picks add up
                    // across services and openings, so one wrong tap used to cost every line.
                    Text(
                        text = line.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = InstinctColors.AvailabilityGold,
                        modifier = Modifier
                            .fillMaxWidth()
                            .combinedClickable(
                                onClick = { onRemoveLine(line.pick) },
                                onLongClick = { onRemoveLine(line.pick) },
                            )
                            .padding(
                                top = if (line.continuesSeason) 8.dp else 4.dp,
                                bottom = 4.dp,
                            ),
                    )
                }
            }
        }
    }
}

/** The guide's own name for a tracker: the map lives in [AnimeParts], where every screen reads it. */
private fun trackerKey(id: Long): String? = AnimeParts.keyOf(id)
