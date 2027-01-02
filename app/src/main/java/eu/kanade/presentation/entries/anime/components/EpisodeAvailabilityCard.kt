package eu.kanade.presentation.entries.anime.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import eu.kanade.presentation.entries.anime.AiringTarget
import eu.kanade.presentation.entries.anime.FACT_SEPARATOR
import eu.kanade.presentation.entries.anime.PartLineText
import eu.kanade.presentation.entries.anime.episodesText
import eu.kanade.presentation.entries.anime.mergePartLines
import eu.kanade.presentation.entries.anime.nextEpisodeBesideSiteText
import eu.kanade.presentation.theme.InstinctColors
import eu.kanade.presentation.util.formatEpisodeNumber
import eu.kanade.tachiyomi.data.anime.AnimeStripPin
import kotlinx.coroutines.delay
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/** The total a linked tracker reports for one series, and the tracker that reported it. */
data class EpisodeTotal(val trackerName: String, val episodes: Long)

/**
 * The box says whose numbers are below it, and nothing more: the count it used to carry, and the
 * season, are said again on the season lines under it. When several sources state a total, the
 * first one that does is named, so the line says where the numbers come from.
 *
 * [note] is what the card says when there is no number to count against yet, such as a TMDB link
 * whose season he has not picked. It replaces the total line; the count of what the source has is
 * still shown, and no denominator is invented.
 */
@Composable
fun EpisodeAvailabilityCard(
    animeId: Long,
    availableEpisodes: Int,
    totals: List<EpisodeTotal>,
    modifier: Modifier = Modifier,
    note: String? = null,
    seasons: List<Double> = emptyList(),
    currentSeason: Int = -1,
    onSeasonPick: ((Int) -> Unit)? = null,
    nextEpisode: String? = null,
    nextEpisodeDay: String? = null,
    scheduleLine: String? = null,
    seasonLines: List<PartLineText> = emptyList(),
    guideLines: List<PartLineText> = emptyList(),
    nextAiring: AiringTarget? = null,
) {
    // One box per linked tracker, each a single line of its own: the episodes this source has
    // against that tracker's total, the season, and where the number came from. Two trackers are two
    // boxes, and neither of them borrows the other's number.
    val stated = totals.filter { it.episodes > 0L }
    // A service that is linked and states no count yet - a season linked before its first episode
    // aired - still names itself. The row is kept for it, and filtering it out here put the box back
    // to a nameless one, which is the blank gold bar he reported.
    val onlyName = if (stated.isEmpty()) totals.firstOrNull() else null
    // The season cards are content of their own now that they sit behind the fold: a series whose
    // only answer is a tracker's seasons still draws its strip.
    val hasAvailability = stated.isNotEmpty() ||
        onlyName != null ||
        note != null ||
        availableEpisodes > 0 ||
        guideLines.isNotEmpty() ||
        seasonLines.isNotEmpty()
    if (!hasAvailability && nextEpisode == null && scheduleLine == null && nextAiring == null) return

    // Saved like the fold, so turning the phone while the season picker is open does not close it.
    val openSeasons = rememberSaveable { mutableStateOf(false) }
    // The stack starts folded, a long press pins whatever state it is in, and a pin is kept for the
    // series and survives the screen.
    val stripPins = remember { Injekt.get<AnimeStripPin>() }
    val pinned = remember(animeId) { mutableStateOf(stripPins.pin(animeId)) }
    // What he sees is one state, and a tap always opens and closes it: the quick look he takes and
    // puts back is not something a pin should stand in the way of. The pin decides only what he
    // finds when he comes back to the screen, which is the state it was pinned in.
    // Saved rather than only remembered, and keyed on the series so a different series never inherits
    // it. What that means in practice: turning the phone keeps the strip as he left it, a sheet
    // pushed over the series and popped again comes back to it as he left it, and a screen restored
    // after the app was killed comes back to it too, because this lives in the saved instance state
    // of the screen's entry. What it does not do is outlive the entry: leaving the series and opening
    // it again from the library finds the strip folded, and a pin still decides what he finds there.
    val open = rememberSaveable(animeId) { mutableStateOf(pinned.value == AnimeStripPin.Pin.OPEN) }
    val haptics = LocalHapticFeedback.current
    val toggle = {
        open.value = !open.value
    }
    val pinToggle = {
        // A long press that changed nothing visible would feel like a miss, so it answers at once:
        // the phone gives a short tap of its own, and the pin mark appears or disappears beside the
        // chevron and stays there while the pin lasts.
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        val current = pinned.value
        if (current == null) {
            val state = if (open.value) AnimeStripPin.Pin.OPEN else AnimeStripPin.Pin.CLOSED
            stripPins.save(animeId, state)
            pinned.value = state
        } else {
            // Pinned, so a long press lets it go and the strip goes back to the default: folded.
            stripPins.clear(animeId)
            pinned.value = null
            open.value = false
        }
    }
    // The next episode counts down while the page is open, and it is the one bar that stands on its
    // own: it is what the page is opened for, so it is the bar he sees, and the rest of the stack -
    // the site, the seasons, the lines - is behind a tap on it. A page with no next date has no such
    // bar and keeps the stack exactly as it was.
    var nowMs by remember(nextAiring) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(nextAiring) {
        if (nextAiring == null) return@LaunchedEffect
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(30_000L)
        }
    }
    val barText = nextAiring?.let { nextEpisodeBesideSiteText(it, nowMs) }

    val canPickSeasons = seasons.size > 1 && onSeasonPick != null
    // A card with no total still says what it knows: the count, or the reason there is no count.
    // Every linked service names itself, whether or not it states a count yet: with one service at
    // zero and another at twelve, the zero one used to disappear from the boxes - the same nameless
    // gold bar in another shape.
    val boxes: List<EpisodeTotal?> = (stated + totals.filter { it.episodes <= 0L })
        .ifEmpty { listOf(onlyName) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (barText != null) {
            NextEpisodeBar(text = barText, expanded = open.value, onClick = toggle)
        }
        // Nothing else in the area is drawn until he taps the red bar; without one, the stack is the
        // face of the card as it has always been.
        (if (barText == null || open.value) boxes else emptyList()).forEachIndexed { index, total ->
            // The site's name and nothing else: the count it was followed by, and the season,
            // are said again on the season lines under the box, and a line that repeats the line
            // below it is a line that is read twice and says nothing the second time.
            val parts = buildList {
                total?.let { add(it.trackerName) }
                note?.let { add(it) }
            }
            // The airing side belongs to the card and not to a tracker, so it is written once, in the
            // first box, as its second thin line.
            // One card per line behind the box: the guide's lines and the seasons' own in one order,
            // by season and part - a pick is a season line like any other, and drawn as a block above
            // the seasons it said «Part 1» three times before season 1 was ever mentioned.
            val cards = if (index == 0) mergePartLines(guideLines, seasonLines) else emptyList()
            // What the face of the box says when there is no tracker name to say: the first line of the
            // stack - the guide's first pick, else the first season line. A series linked only through the
            // guide has no track row, so `line` is empty and the box was a blank gold rectangle with a
            // chevron: the facts were all inside the body, and the body is folded by default.
            val faceCard = if (parts.isEmpty()) cards.firstOrNull() else null
            // Nothing at all to say: no tracker name, no note, no line. The box still stands - the
            // series has episodes, and the fold and the season picker are behind it - but a gold bar
            // with nothing written in it is not a fact. It says the one thing it knows, the count,
            // which is also the only place that count is said when there is no line below to say it.
            val faceOnly = faceCard?.text ?: if (parts.isEmpty() && availableEpisodes > 0) {
                AnnotatedString(episodesText(availableEpisodes))
            } else {
                null
            }
            AvailabilityBox(
                line = parts.joinToString(FACT_SEPARATOR),
                canPickSeasons = canPickSeasons,
                onPickSeasons = { openSeasons.value = true },
                faceText = faceOnly,
                secondLine = if (index == 0) {
                    // The countdown is already the last part of nextEpisode (nextEpisodeLine adds
                    // it after the dot), so it is not joined a second time here.
                    val second = listOfNotNull(
                        nextEpisode.takeIf { barText == null },
                        nextEpisodeDay.takeIf { barText == null },
                        scheduleLine,
                    )
                        .joinToString(FACT_SEPARATOR)
                        .takeIf { it.isNotEmpty() }
                    // The face line and the second line saying the same facts would say them twice.
                    if (faceCard != null && second != null && faceCard.text.text == second) null else second
                } else {
                    null
                },
                expandable = cards.isNotEmpty(),
                expanded = open.value,
                pinned = pinned.value != null,
                pinnedOpen = pinned.value == AnimeStripPin.Pin.OPEN,
                onToggle = toggle,
                onPin = pinToggle,
            )
            if (cards.isNotEmpty()) {
                AnimatedVisibility(
                    visible = open.value,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 2.dp),
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
                    ) {
                        cards.forEach { line -> PartLineCard(line) }
                    }
                }
            }
        }
    }

    if (openSeasons.value) {
        Dialog(onDismissRequest = { openSeasons.value = false }) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surface,
            ) {
                Column(modifier = Modifier.padding(vertical = 8.dp)) {
                    Text(
                        text = stringResource(AYMR.strings.season_picker_title),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                    for (index in seasons.indices) {
                        Text(
                            text = stringResource(
                                AYMR.strings.episode_count_season,
                                formatEpisodeNumber(seasons[index]),
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (index == currentSeason) {
                                InstinctColors.AvailabilityGoldText
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    openSeasons.value = false
                                    onSeasonPick?.invoke(index)
                                }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                        )
                    }
                }
            }
        }
    }
}

/**
 * The height every card in the stack gets, so the stack reads as a set of equal entries.
 *
 * It is two rows of the line's own text plus the card's padding: the tallest a line is expected to
 * get at this width. It is a floor, not a ceiling: a line that needs a third row makes its own card
 * taller rather than losing its end, because a fact hidden behind dots is a fact he cannot read, and
 * the stack still reads as a set because that is rare and only that card changes.
 */
@Composable
private fun NextEpisodeBar(text: String, expanded: Boolean, onClick: () -> Unit) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(8.dp),
        color = InstinctColors.UpcomingEpisode.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, InstinctColors.UpcomingEpisode.copy(alpha = 0.45f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // The text takes the width it is given and the arrow keeps a box of its own, the way the
            // gold box below does it: with no weight on the text and no size on the arrow, a long
            // line at a large font measured the arrow at zero and squeezed it out of the bar.
            Text(
                text = text,
                color = InstinctColors.UpcomingEpisode,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            // 24dp, the icon's own size: a 48dp box made the bar 68dp tall where it was 44, taller
            // than the gold cards under it. The box still cannot be measured to nothing.
            Box(
                modifier = Modifier.size(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.KeyboardArrowDown,
                    contentDescription = stringResource(
                        if (expanded) MR.strings.manga_info_collapse else MR.strings.manga_info_expand,
                    ),
                    tint = InstinctColors.UpcomingEpisode,
                    modifier = Modifier.rotate(if (expanded) 180f else 0f),
                )
            }
        }
    }
}

private val PART_CARD_HEIGHT = 44.dp

/**
 * One season, or one part of a season, in a card of its own.
 *
 * The strip used to be one block with every line inside it, and the lines read as one long list.
 * Each line is a card now: the same width and the same height as its neighbours, the same colours
 * and the same corner as the block they used to sit in, with the text wrapping inside instead of
 * running off the end.
 */
@Composable
private fun PartLineCard(line: PartLineText) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            // Two parts of one season sit further apart than two unrelated seasons do: the card is
            // pushed down by one more step of the app's own spacing.
            .padding(top = if (line.continuesSeason) MaterialTheme.padding.extraSmall else 0.dp)
            .heightIn(min = PART_CARD_HEIGHT),
        shape = RoundedCornerShape(8.dp),
        color = InstinctColors.AvailabilityGoldSurface,
        border = BorderStroke(1.dp, InstinctColors.AvailabilityGoldBorder),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            // No line limit and no ellipsis: the card grows to hold every fact, and a taller card
            // in the stack is the price of never hiding one.
            Text(
                text = line.text,
                style = MaterialTheme.typography.labelSmall,
                color = InstinctColors.AvailabilityGold,
                // A season that is over is struck through, in the same gold: done, not disabled.
                textDecoration = if (line.finished) TextDecoration.LineThrough else null,
            )
        }
    }
}

/**
 * One thin box across the whole screen, one thin line and at most a second: «١٧ من ٣١ متاح · الموسم ١
 * · من TMDB», with the next episode and its countdown on the second line inside the same box. The
 * season picker opens from it when there is more than one season to count.
 */
@Composable
private fun AvailabilityBox(
    line: String,
    canPickSeasons: Boolean,
    onPickSeasons: () -> Unit,
    secondLine: String?,
    /** The face line when there is no tracker name: the first of the cards, drawn as the body draws it. */
    faceText: AnnotatedString? = null,
    expandable: Boolean = false,
    expanded: Boolean = false,
    pinned: Boolean = false,
    pinnedOpen: Boolean = false,
    onToggle: () -> Unit = {},
    onPin: () -> Unit = {},
) {
    // The chevron turns as the stack opens, so the card says which way it goes.
    val turn by animateFloatAsState(if (expanded) 180f else 0f, label = "chevron")
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                when {
                    // The whole card opens and closes the stack, and a long press on it pins that
                    // state. Where a tap on the card still has to open the season picker, the
                    // chevron is the way into the stack instead, so neither is lost.
                    expandable -> Modifier.combinedClickable(
                        onClick = { if (canPickSeasons) onPickSeasons() else onToggle() },
                        onLongClick = onPin,
                    )
                    canPickSeasons -> Modifier.clickable { onPickSeasons() }
                    else -> Modifier
                },
            ),
        shape = RoundedCornerShape(8.dp),
        color = InstinctColors.AvailabilityGoldSurface,
        border = BorderStroke(1.dp, InstinctColors.AvailabilityGoldBorder),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, end = 4.dp, top = 3.dp, bottom = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 6.dp),
            ) {
                if (line.isNotEmpty()) {
                    // No line limit and no dots, the same rule the red line and the cards follow:
                    // the box grows and the name or the note it carries is never cut in half.
                    Text(
                        text = line,
                        style = MaterialTheme.typography.labelMedium,
                        color = InstinctColors.AvailabilityGoldText,
                    )
                } else if (faceText != null) {
                    // The same text the body shows for that line, in the same style, so opening the box
                    // does not appear to change the facts - and the same no-ellipsis rule.
                    Text(
                        text = faceText,
                        style = MaterialTheme.typography.labelMedium,
                        color = InstinctColors.AvailabilityGoldText,
                    )
                }
                if (secondLine != null) {
                    // No line limit and no dots: the next episode and its day are information like
                    // any other, so at a large font size the line wraps and the box grows with it.
                    Text(
                        text = secondLine,
                        style = MaterialTheme.typography.labelSmall,
                        color = InstinctColors.UpcomingEpisode,
                    )
                }
            }
            if (expandable) {
                if (pinned) {
                    // The pin says which state it is holding, not only that something is held: a
                    // long press that folded the stack and left a small mark behind read as a miss.
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(end = 2.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.PushPin,
                            contentDescription = stringResource(AYMR.strings.parts_pinned),
                            tint = InstinctColors.AvailabilityGoldText,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = stringResource(
                                if (pinnedOpen) AYMR.strings.parts_pin_open else AYMR.strings.parts_pin_closed,
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = InstinctColors.AvailabilityGoldText,
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                }
                // The icon stays 18dp and the target around it is the app's normal 48dp: when the
                // box's own tap opens the season picker, this is the only way to fold the stack, and
                // a 30dp target on the one control that folds it is a control he can miss.
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .combinedClickable(onClick = onToggle, onLongClick = onPin),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.KeyboardArrowDown,
                        contentDescription = stringResource(
                            if (expanded) AYMR.strings.parts_collapse else AYMR.strings.parts_expand,
                        ),
                        tint = InstinctColors.AvailabilityGoldText,
                        modifier = Modifier
                            .size(18.dp)
                            .rotate(turn),
                    )
                }
            }
        }
    }
}
