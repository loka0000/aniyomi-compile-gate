package eu.kanade.presentation.entries.anime

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.core.os.ConfigurationCompat
import eu.kanade.presentation.theme.InstinctColors
import eu.kanade.tachiyomi.data.anime.AnimeGuide
import eu.kanade.tachiyomi.data.anime.AnimeParts
import eu.kanade.tachiyomi.ui.entries.anime.track.AnimeTrackItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import tachiyomi.domain.feature.service.FeaturePreferences
import tachiyomi.domain.track.anime.interactor.GetAnimeTracks
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.math.abs

/**
 * The dot between two facts on one line: « · », with the dot sitting on the fact before it.
 *
 * A narrow no-break space in front of it ties it to that fact and cannot be broken, so a line that
 * wraps can never begin with a bare dot: the dot travels with the fact it belongs to and can only
 * ever end a line, against it. That narrow space is also what gives the dot its air. With nothing in
 * front of it the dot read as cramped against the word, and with a full space it drifted away from
 * it and looked like a bullet that had lost its list. The space after the dot stays a normal space,
 * so that is where the line breaks, and the next fact starts the new line whole.
 *
 * One constant for every line in the strip and the guide: the dot is written in six places and a fix
 * in five of them is a fix that comes back.
 */
internal const val FACT_SEPARATOR = "\u202F· "

/** How long a cut answer waits before it is asked for once more. */
internal const val PARTIAL_RETRY_MS = 1_500L

/**
 * The seasons and parts of a series as the trackers describe them, for the screens that show them
 * outside the series page - the tracking sheet, where the seasons line used to say only «(S1, S2)».
 *
 * Same reading as the series page: every linked tracker answers, the fullest answer is the one
 * shown, and a part is one line with its episode count, what has aired of it and what is next.
 */
@Composable
fun rememberAnimePartLines(
    animeId: Long,
    title: String,
): List<PartLineText> {
    val features = remember { Injekt.get<FeaturePreferences>() }
    val answer by produceState(AnimeParts.Answer(emptyList()), animeId) {
        value = AnimeParts.Answer(emptyList())
        if (!features.trackerParts().get()) return@produceState
        Injekt.get<GetAnimeTracks>().subscribe(animeId).collectLatest { tracks ->
            // Every linked service is asked at once, and the fullest answer so far is drawn as it
            // lands: a service that is slow or down no longer holds the block blank.
            AnimeParts.answers(tracks, title) { value = it }
            // One second chance when the answer came back cut: the entry that failed is often fine a
            // moment later, and a partial answer is never cached, so nothing else would ask again.
            val first = value
            if (first.partial) {
                delay(PARTIAL_RETRY_MS)
                val again = AnimeParts.answers(tracks, title)
                if (!again.partial || again.seasons.size > first.seasons.size) value = again
            }
        }
    }
    // Only the trackers' own lines here. The guide's picks are drawn in their own block by
    // rememberAnimeGuideLines, and folding them in here meant a picked part was dropped wherever a
    // tracker named the same part: the pick came back as nothing and the season was drawn with holes.
    // The parameter that used to switch that on was never passed true by any caller.
    val seasons = answer.seasons
    if (seasons.isEmpty()) {
        // A wholly failed read has no seasons and no lines, and returning here is what kept the
        // marker from ever being drawn: the note was only added when there was a line to add it to.
        // It is drawn on its own instead, so a cut read says so instead of showing an empty block.
        return if (answer.partial) partLines(emptyList(), approximate = false, partial = true) else emptyList()
    }
    val lines = partLines(seasons, answer.approximate, libraryMaxEpisode = null, partial = answer.partial)
    // Every line the trackers drew, and a pick no longer takes one out of them. A pick is a snapshot
    // nothing refreshes, so hiding the live line behind it is how a season picked in March still read
    // «12 episodes, ep 3» in June while the tracker said 13 and ep 10. mergePartLines draws the
    // tracker's line where the two agree on the season and the part, and the pick's own where no
    // tracker draws it at all.
    return lines
}

/**
 * The services' own names for the guide's lines, from the trackers linked to a series.
 *
 * Both screens that draw the lines build the names here, so a line says the same thing in the sheet
 * and on the series page.
 */
fun guideSourceNamesOf(items: List<AnimeTrackItem>): Map<String, String> = items
    .mapNotNull { item -> AnimeParts.keyOf(item.tracker.id)?.let { key -> key to item.tracker.name } }
    .toMap()

/** The services' own names, for a pick whose service is no longer linked to this series. */
private val GUIDE_SOURCE_NAMES = mapOf(
    "mal" to "MyAnimeList",
    "anilist" to "AniList",
    "kitsu" to "Kitsu",
    "shikimori" to "Shikimori",
    "bangumi" to "Bangumi",
    "simkl" to "Simkl",
    "tmdb" to "TMDB",
)

/**
 * One line of a part block: the words, and whether the line above it is another part of the same
 * season.
 *
 * A season that was aired in two cours is two lines, and the two read as one block when they sit as
 * close as two unrelated lines do. The flag is what lets the screens set the second cour a little
 * further from its first than a new season is from the one before it.
 */
data class PartLineText(
    val text: AnnotatedString,
    val continuesSeason: Boolean = false,
    /**
     * The season this line belongs to, and the part inside it.
     *
     * Null for a line that is not a season at all - the note that a read was cut, or that a name
     * search guessed - because those belong at the end of the block and never between two seasons.
     * Carried so the guide's lines and the trackers' own can be drawn in one order: the two are
     * built apart, and the card used to draw them as two blocks, every pick above every season.
     */
    val season: Int? = null,
    val part: Int = 1,
    /**
     * Whether this line is a film, an OVA or a special rather than a cour of a season.
     *
     * A pick of one of those is stored as season 1, part 1 - both the film branch and the extras path
     * store it that way - so the merge that drops a pick a tracker already draws dropped it against
     * the series' own season 1 line: a film he picked in the guide was drawn in the tracking sheet and
     * never on the series page strip. An extra is its own line and is never merged away.
     */
    val isExtra: Boolean = false,
)

/**
 * How many episodes, in the plural form the language counts in.
 *
 * Arabic has four: one, two, three to ten, and eleven and above. English uses two; the four keys carry
 * both so no language reads a key that is missing.
 */
@Composable
internal fun episodesText(count: Int): String = when {
    count == 1 -> stringResource(AYMR.strings.parts_episodes_one, count)
    count == 2 -> stringResource(AYMR.strings.parts_episodes_two, count)
    count <= 10 -> stringResource(AYMR.strings.parts_episodes_few, count)
    else -> stringResource(AYMR.strings.parts_episodes_many, count)
}

/** One fact after the head of a line, and how it is drawn. */
private data class Tail(val text: String, val dim: Boolean = false, val error: Boolean = false)

/**
 * How long is left until [date]: days when it is more than a day away, hours when it is under one.
 *
 * The same threshold the series page's own countdown uses. It used to switch at a week, so the same
 * episode read «باقي 6 أيام» on one screen and «باقي 144 ساعة» on the other, a few lines apart.
 *
 * Null when the date cannot be read, and the caller draws nothing: a countdown that says «null days
 * left» is worse than a line that only gives the date.
 */
@Composable
private fun timeLeft(date: String): String? {
    val day = parseDay(date) ?: return null
    val target = day.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant()
    val left = java.time.Duration.between(java.time.Instant.now(), target)
    if (left.isNegative) return null
    val hours = left.toHours()
    return if (hours >= 24) {
        countdown(left.toDays(), days = true)
    } else {
        countdown(hours, days = false)
    }
}

/**
 * The count in the form Arabic counts in.
 *
 * «باقي 3 يوم» is what a single "%1$d يوم" produces, and it reads as broken. Arabic has four forms -
 * one, two, three to ten, and eleven and above - so the form is chosen from the count here rather
 * than left to the string.
 */
@Composable
private fun countdown(count: Long, days: Boolean): String = when {
    count == 1L -> if (days) {
        stringResource(AYMR.strings.parts_left_days_one, count)
    } else {
        stringResource(AYMR.strings.parts_left_hours_one, count)
    }
    count == 2L -> if (days) {
        stringResource(AYMR.strings.parts_left_days_two, count)
    } else {
        stringResource(AYMR.strings.parts_left_hours_two, count)
    }
    count <= 10L -> if (days) {
        stringResource(AYMR.strings.parts_left_days_few, count)
    } else {
        stringResource(AYMR.strings.parts_left_hours_few, count)
    }
    else -> if (days) {
        stringResource(AYMR.strings.parts_left_days_many, count)
    } else {
        stringResource(AYMR.strings.parts_left_hours_many, count)
    }
}

private fun parseDay(date: String): java.time.LocalDate? =
    runCatching { java.time.LocalDate.parse(date.take(10)) }.getOrNull()

/**
 * Whether [date] is still ahead: a part dated after today has not started yet.
 *
 * A catalogue that does not call a part running can still date it, and that date is the whole
 * difference between a season that has not begun and one whose state was never filled in.
 */
private fun isUpcoming(date: String?): Boolean {
    val day = date?.let { parseDay(it) } ?: return false
    return day.isAfter(java.time.LocalDate.now())
}

/** The guide's lines as the strip draws them: the words, and whether the line above is its season. */
fun List<GuideLine>.asPartLines(): List<PartLineText> =
    map {
        PartLineText(
            it.text,
            it.continuesSeason,
            it.pick.season,
            it.pick.part,
            isExtra = it.pick.kind !in TV_KINDS,
        )
    }

/**
 * The guide's lines and the trackers' own, in the order a series has them.
 *
 * The two lists are built apart - the guide from what he picked, the trackers from what the
 * catalogues answered - and the card drew them as two blocks, every pick above every season. A pick
 * is a season line like any other, so they are merged by season and part here, and the lines that
 * have no season at all (a cut read, a name search that guessed) stay at the end where they belong.
 *
 * [PartLineText.continuesSeason] is recomputed from the merged order, because after a merge it can no
 * longer be read off the list a line came in: it means "the line above this one is the same season".
 */
fun mergePartLines(guide: List<PartLineText>, seasons: List<PartLineText>): List<PartLineText> {
    if (seasons.isEmpty()) return guide
    if (guide.isEmpty()) return seasons
    // A stored pick is a snapshot nothing refreshes, so where the trackers draw the same season and
    // part it is the tracker's line that is drawn: a live number is never hidden behind a pick saved
    // months ago. The pick still fills in for a season no tracker draws at all, and the guide's own
    // block - where each line can be removed - is untouched by this.
    // Only a season line can hide a pick: an extra - a film, an OVA, a special - is its own line, and a
    // pick of one is stored as season 1, part 1, which the series' own season 1 line would otherwise
    // drop it against.
    val drawn = seasons
        .filterNot { it.isExtra }
        .mapNotNull { line -> line.season?.let { it to line.part } }
        .toSet()
    val kept = guide.filter { line ->
        line.isExtra || line.season == null || line.season to line.part !in drawn
    } +
        seasons
    val merged = kept.filter { it.season != null }.sortedWith(compareBy({ it.season }, { it.part })) +
        kept.filter { it.season == null }
    return merged.mapIndexed { index, line ->
        val above = merged.getOrNull(index - 1)
        line.copy(continuesSeason = line.season != null && above?.season == line.season)
    }
}

/** One line of the guide's own block: the words, and the pick they were drawn from. */
data class GuideLine(
    val text: AnnotatedString,
    val pick: AnimeGuide.Pick,
    /** Whether the line above this one is another part of the same season. */
    val continuesSeason: Boolean = false,
)

/**
 * «دليل المسلسلات»'s own lines: everything he picked in the guide, in one list, whichever service
 * each pick came from - and every line names the service it came from, because one sheet that
 * searches several sites still has to say where a line was found.
 *
 * Read apart from [rememberAnimePartLines] so the guide's block can stand on its own at the top of
 * the tracking sheet while the trackers keep drawing their own lines below. Each line keeps the
 * pick it came from, so a line can be taken out of the guide on its own.
 */
@Composable
fun rememberGuidePartLines(
    animeId: Long,
    names: Map<String, String> = emptyMap(),
): List<GuideLine> {
    // One source, and it is live: the guide is saved from the tracking sheet and drawn there and on
    // the series page's strip, so both read the same lines and a line taken out disappears from both
    // without either screen telling the other that anything changed.
    val picks by produceState(emptyList<AnimeGuide.Pick>(), animeId) {
        Injekt.get<AnimeGuide>().picksFlow(animeId).collect { value = it }
    }
    if (picks.isEmpty()) return emptyList()
    // One sheet, in the series' own order: a season and a part come before the next one, whatever
    // service each was picked from. The same line picked twice, from two services, is drawn once,
    // and the service drawn is the one he confirmed it from first.
    val ordered = picks
        .distinctBy { it.lineKey }
        .sortedWith(compareBy({ it.season }, { it.part }))
        // One drawn line, whatever the picks behind it: the season, the name and the whole of what
        // the line says - the count, what has aired of it, the state and both of its dates. Two
        // picks that agree on all of it are the same line drawn twice, which is the duplicate that
        // stood one under the other. Two that differ in any of it are two lines, whatever their part
        // numbers say: the two cours of a season carry the same name and the same count each, and
        // both were lines he picked. The part number alone was too weak a key - it let the duplicate
        // through - and the name with the count alone too strong: it took the second cour with it.
        .distinctBy {
            listOf(
                it.season.toString(),
                it.title.trim().lowercase(),
                it.episodes?.toString() ?: "",
                it.aired?.toString() ?: "",
                it.state,
                it.startDate ?: "",
                it.nextAirDate ?: "",
            ).joinToString("|")
        }
    // The picks are put into seasons the same way the trackers' own lines are, so a part keeps its
    // real place in its season («the second of three») and is read by the same reader.
    return mergeGuide(emptyList(), ordered).flatMap { season ->
        val parts = season.parts
        // The title is not an identity. A season aired as two cours is one entry whose two halves
        // carry the same title, so two lines keyed by title collapse into one pick: both lines drew
        // the first half, and taking one out took the other with it. The part number the catalogue
        // gave is the key that tells them apart, and a line with no number falls back to its title.
        val byTitle = ordered
            .filter { it.season == season.number }
            .associateBy { it.title.trim().lowercase() }
        // Keyed by the number AND the title, which is how the line itself is read: two picks can share
        // a part number and differ in title - a season stored as two cours, both «Part 1» - and keyed
        // by the number alone both lines resolved to the same pick, so the chosen mark landed on the
        // wrong line and removing one took the other with it.
        val byPartAndTitle = ordered
            .filter { it.season == season.number }
            .associateBy { it.part to it.title.trim().lowercase() }
        partLines(listOf(season), approximate = false, libraryMaxEpisode = null)
            .mapIndexedNotNull { index, line ->
                val part = parts.getOrNull(index) ?: return@mapIndexedNotNull null
                val partTitle = part.title.trim().lowercase()
                val pick = part.partNumber?.let { byPartAndTitle[it to partTitle] }
                    ?: byTitle[partTitle]
                    ?: return@mapIndexedNotNull null
                val label = names[pick.source] ?: GUIDE_SOURCE_NAMES[pick.source] ?: pick.source
                GuideLine(
                    text = buildAnnotatedString {
                        withStyle(SpanStyle(color = InstinctColors.AvailabilityGoldDim)) { append(label) }
                        append(FACT_SEPARATOR)
                        append(line.text)
                        // The line of the entry he ticked says so: the box holds its whole chain, and
                        // without this mark the one he chose is lost among the ones it brought with it.
                        if (pick.chosen) {
                            append(FACT_SEPARATOR)
                            withStyle(SpanStyle(color = InstinctColors.AvailabilityGoldDim)) {
                                append(stringResource(AYMR.strings.guide_picked))
                            }
                        }
                    },
                    pick = pick,
                    continuesSeason = line.continuesSeason,
                )
            }
    }
}

/** The catalogue's kinds that are a cour of a season rather than a line of their own. */
private val TV_KINDS = setOf("part", "series")

@Composable
internal fun partLines(
    seasons: List<AnimeParts.Season>,
    approximate: Boolean,
    libraryMaxEpisode: Double? = null,
    partial: Boolean = false,
): List<PartLineText> {
    val lines = mutableListOf<PartLineText>()
    seasons.forEach { season ->
        season.parts.forEachIndexed { index, part ->
            val count = part.episodes
            // A film, an OVA or a special is not a cour of a season: it gets its own line, its own
            // count and the day it came out, and it is never counted as «aired of».
            // A television entry is a cour of a season, whatever the catalogue called it: the parts
            // it returns carry «series» for a TV entry and only a film, an OVA, a special or an ONA
            // is a line of its own. Comparing against «part» alone sent every season down the film
            // branch, and the aired count, the finished mark and the next episode never drew at all.
            if (part.kind !in TV_KINDS) {
                lines += PartLineText(
                    buildAnnotatedString {
                        append(part.title)
                        append(": ")
                        append(count?.toString() ?: "…")
                        append(" ")
                        append(stringResource(AYMR.strings.guide_episodes))
                        append(FACT_SEPARATOR)
                        append(part.startDate?.let { prettyShortDate(it) } ?: "…")
                    },
                    continuesSeason = index > 0,
                    season = season.number,
                    part = part.partNumber ?: (index + 1),
                    isExtra = true,
                )
                return@forEachIndexed
            }
            // «الجزء» is a word for a season that really has parts: a season of one part says only
            // its number, because there is no second part for the first one to be told apart from.
            // The part's number is the one its own catalogue gave it when the title names one, so a
            // season whose «Part 2» arrived on its own is not drawn as «Part 1».
            // A part that names itself «Part 2» is the second part whether or not the first one is
            // known: the box he opens after picking one entry holds that entry alone, and drawing it as
            // «Season 1: 12 episodes» said the first part's number over the second part's data.
            val split = season.parts.size > 1 || (part.partNumber ?: 0) > 1
            val partNumber = part.partNumber ?: (index + 1)
            // Built from its pieces, because the count needs the plural form of the language: Arabic
            // counts one, two, three to ten and eleven and above differently, and a single string with
            // the count inside it read «2 حلقة» for every count. The season and part numbers stay digits
            // - «الجزء 2» rather than «الجزء الثاني» - because an ordinal would have to be spelled out.
            val head = buildString {
                append(stringResource(AYMR.strings.parts_season_label, season.number))
                if (split) {
                    append(" — ")
                    append(stringResource(AYMR.strings.parts_part_label, partNumber))
                }
                append(": ")
                append(
                    if (count != null) {
                        episodesText(count)
                    } else {
                        stringResource(AYMR.strings.parts_episodes_unknown)
                    },
                )
            }
            // The state of the part, one segment at a time: what has aired of it, the day the next
            // episode lands, the day it starts, or simply that it is over - dimmed, because a part
            // that is finished has nothing left to ask of him.
            val tails = mutableListOf<Tail>()
            // How much of the part has aired: the whole of it once it is over, none of it before it
            // starts, and the episode before the next one while it runs.
            // A part the catalogue dated one episode at a time says its own aired count, which is
            // the only way a cour of a split season can be counted: its episode numbers run on from
            // the cour before it.
            val fromTracker = part.aired ?: when (part.state) {
                AnimeParts.State.FINISHED -> count
                AnimeParts.State.NOT_YET -> 0
                // A part whose state the catalogue never set is not a part that has started: a
                // season dated to begin next month has no next episode to count back from, so the
                // count fell to an ellipsis and the line read «aired … of 1» for a season that has
                // aired nothing. Zero is what it has aired, and the date below says when it starts.
                AnimeParts.State.UNKNOWN ->
                    if (isUpcoming(part.startDate)) 0 else part.nextEpisode?.let { (it - 1).coerceIn(0, count ?: it) }
                else -> part.nextEpisode?.let { (it - 1).coerceIn(0, count ?: it) }
            }
            // What the app itself has, when its numbering can be trusted: the parts before this one
            // add up to the number this part starts at, and a source that numbers the whole series
            // is the only one that can be compared. A source that starts again at 1 for every season
            // would give a wrong number here, so the tracker's own count stands instead.
            val aired = if (count == null) {
                fromTracker
            } else {
                val library = libraryCountFor(seasons, season, index, count, libraryMaxEpisode)
                // The source lists episodes it has not aired yet: a running season whose source
                // already lists all twenty-four read «24 of 24, finished» and lost the next-episode
                // line, while the catalogue said the next one lands on the 27th. A part with a known
                // next episode has not aired past the one before it.
                // Two ceilings, whichever the catalogue gives: the episode before the next one, and the
                // count of what has aired. Kitsu, Bangumi and Simkl state no next episode at all, so the
                // first was null there and a source listing all twenty-four episodes read «24 of 24,
                // finished» for a season twelve episodes in. The catalogue's own aired count is the
                // ceiling in that case; with neither, nothing is inferred.
                val ceiling = listOfNotNull(part.nextEpisode?.let { it - 1 }, part.aired).minOrNull()
                if (library != null && ceiling != null) minOf(library, ceiling) else library ?: fromTracker
            }
            // A field the tracker does not answer is shown as an ellipsis, never as a number worked
            // out from something else: a wrong count reads as a fact and is worse than a blank.
            if (count != null) {
                if (aired != null) {
                    tails += Tail(stringResource(AYMR.strings.parts_aired, aired, count))
                } else {
                    tails += Tail(stringResource(AYMR.strings.parts_aired_unknown, count))
                }
            } else if (aired != null) {
                // No total, but a count: an unreleased entry on Shikimori answers with episodes = 0 and
                // episodes_aired = 0, so the total was dropped as «unknown» and the whole aired fact went
                // with it - the season he picked showed no information at all. «aired 0» is true and says
                // more than nothing; the denominator stays out because the catalogue gave none.
                tails += Tail(stringResource(AYMR.strings.parts_aired_only, aired))
            }
            // What the tracker says the part is, checked against what it says has aired: a part
            // whose every episode has aired is over, whatever its own status line still claims.
            // Only when the catalogue itself supports the end: a next episode or an aired count. Without
            // either, the aired number came from the source's own episode list, and a source that lists
            // episodes it has not aired would end a running season on a count nobody published - a season
            // wrongly called finished is the kind of wrong that stops him looking for the next episode.
            val endsByCatalogue = part.nextEpisode != null || part.aired != null
            val state = if (part.state == AnimeParts.State.AIRING &&
                endsByCatalogue &&
                count != null &&
                aired != null &&
                aired >= count
            ) {
                AnimeParts.State.FINISHED
            } else {
                part.state
            }
            when (state) {
                AnimeParts.State.NOT_YET ->
                    tails += Tail(
                        stringResource(
                            AYMR.strings.parts_lands,
                            part.startDate?.let { prettyShortDate(it) } ?: "…",
                        ),
                    )
                AnimeParts.State.FINISHED ->
                    tails += Tail(stringResource(AYMR.strings.parts_finished), dim = true)
                AnimeParts.State.AIRING -> {
                    tails += Tail(
                        stringResource(
                            AYMR.strings.parts_next_episode,
                            part.nextAirDate?.let { prettyShortDate(it) } ?: "…",
                        ),
                    )
                    // How long is left, in red beside the date: days until the last one is under a day
                    // away, hours under that - the same switch the series page makes - and nothing at all
                    // when the catalogue gave no date, because a line that said «null days left» would be
                    // worse than no line.
                    part.nextAirDate?.let { timeLeft(it) }?.let { tails += Tail(it, error = true) }
                }
                // A part the catalogue calls unknown but dates ahead is a part still to come: that
                // date is the day its next episode lands, so it is drawn as the next episode, with
                // the wait in red beside it, the way a running part is. It used to read «started
                // <date>» for a season that had not started at all, and the strip lost the one line
                // that says when the next episode is.
                AnimeParts.State.UNKNOWN -> {
                    val start = part.startDate
                    if (start != null && isUpcoming(start)) {
                        tails += Tail(
                            stringResource(
                                AYMR.strings.parts_next_episode,
                                prettyShortDate(start) ?: "…",
                            ),
                        )
                        timeLeft(start)?.let { tails += Tail(it, error = true) }
                    } else if (start != null) {
                        tails += Tail(
                            stringResource(
                                AYMR.strings.parts_started,
                                prettyShortDate(start) ?: "…",
                            ),
                        )
                    }
                }
            }
            lines += PartLineText(
                buildAnnotatedString {
                    append(head)
                    tails.forEach { tail ->
                        append(FACT_SEPARATOR)
                        when {
                            tail.dim ->
                                withStyle(SpanStyle(color = InstinctColors.AvailabilityGoldDim)) {
                                    append(tail.text)
                                }
                            tail.error -> withStyle(SpanStyle(color = MaterialTheme.colorScheme.error)) {
                                append(tail.text)
                            }
                            else -> append(tail.text)
                        }
                    }
                },
                // The second cour of a season follows the first: the screen sets it a little further
                // away than a new season, so the two read as two entries.
                continuesSeason = index > 0,
                season = season.number,
                part = partNumber,
            )
        }
    }
    if (partial) {
        // A chain cut by failed reads is not a short series, and drawing it as one says the
        // catalogue's last word when it is not. The answer is never cached, so the next read asks
        // again.
        lines += PartLineText(
            buildAnnotatedString {
                withStyle(SpanStyle(color = InstinctColors.AvailabilityGoldDim)) {
                    append(stringResource(AYMR.strings.parts_partial))
                }
            },
        )
    }
    if (approximate && lines.isNotEmpty()) {
        // A name search can land on a series that is not the one on screen, and a wrong season
        // count read as fact is worse than a marked guess.
        lines += PartLineText(
            buildAnnotatedString {
                withStyle(SpanStyle(color = InstinctColors.AvailabilityGoldDim)) {
                    append(stringResource(AYMR.strings.parts_approximate))
                }
            },
        )
    }
    return lines
}

/**
 * How much of this part the app's own library has, or null when its numbering cannot be trusted.
 *
 * The app numbers its episodes from one, so a series of a single part reads straight off the highest
 * episode it holds. A series split into parts can restart that numbering at one for each part, and
 * then the library's highest episode says nothing about this part: the tracker's own count stands
 * instead of a number the library cannot support.
 */
internal fun libraryCountFor(
    seasons: List<AnimeParts.Season>,
    season: AnimeParts.Season,
    index: Int,
    count: Int,
    libraryMaxEpisode: Double?,
): Int? {
    val highest = libraryMaxEpisode?.toInt() ?: return null
    if (highest <= 0) return null
    val single = seasons.size == 1 && season.parts.size == 1 && index == 0
    if (!single) return null
    return highest.coerceIn(0, count)
}

/**
 * «2027-04-04» as «Wed 24/12», the short form the next episode line uses: the weekday and the day,
 * named and numbered in the app's own language - Arabic gets «الأربعاء ٢٤/١٢» with its own digits.
 * The day alone left him asking which day of the week the episode lands on.
 */
@Composable
internal fun prettyShortDate(isoDate: String): String? {
    val date = runCatching { java.time.LocalDate.parse(isoDate) }.getOrNull() ?: return null
    val locale = ConfigurationCompat.getLocales(LocalConfiguration.current)[0]
        ?: java.util.Locale.getDefault()
    return date.format(java.time.format.DateTimeFormatter.ofPattern("EEE dd/MM", locale))
}

/**
 * The tracker's seasons with the lines he picked in «دليل المسلسلات» added where they are missing.
 *
 * A pick is a part of the series like any other, so it joins the season it belongs to and keeps the
 * order he confirmed; a part a tracker already describes is left to the tracker.
 */

/** A pick, read as the same part a tracker's answer gives, so both are drawn by one reader. */
private fun AnimeGuide.Pick.toPart(): AnimeParts.Part = AnimeParts.Part(
    partNumber = part,
    title = title,
    episodes = episodes,
    state = runCatching { AnimeParts.State.valueOf(state) }.getOrDefault(AnimeParts.State.UNKNOWN),
    startDate = startDate,
    nextEpisode = null,
    nextAirDate = nextAirDate,
    // The count of what has aired of this part, which is what a cour of a split season has to say
    // for itself: it was stored with the pick and it was never read back, so a picked half of a
    // season drew its count and nothing of what had aired of it.
    aired = aired,
    seasonKey = startDate?.take(4).orEmpty(),
    kind = kind.ifBlank { "part" },
)

private fun mergeGuide(
    seasons: List<AnimeParts.Season>,
    picks: List<AnimeGuide.Pick>,
): List<AnimeParts.Season> {
    if (picks.isEmpty()) return seasons
    // A pick gives way to the tracker only when that same season already draws a part with the same
    // name. The title alone was not enough: «Part 1» or «Episode 1» exists in every season, and
    // matching across the whole series hid picks the tracker never drew at all.
    fun drawnByTracker(number: Int, title: String): Boolean = seasons
        .firstOrNull { it.number == number }
        ?.parts
        ?.any { it.title.trim().lowercase() == title.trim().lowercase() }
        ?: false
    val extra = picks
        .filterNot { drawnByTracker(it.season, it.title) }
        .distinctBy { "${it.season}|${it.part}|${it.title.trim().lowercase()}" }
    if (extra.isEmpty()) return seasons
    val result = seasons.toMutableList()
    extra.groupBy { it.season }.forEach { (number, group) ->
        val parts = group.sortedBy { it.part }.map { it.toPart() }
        val index = result.indexOfFirst { it.number == number }
        if (index >= 0) {
            result[index] = AnimeParts.Season(number, result[index].parts + parts)
        } else {
            result.add(AnimeParts.Season(number, parts))
        }
    }
    return result
}
