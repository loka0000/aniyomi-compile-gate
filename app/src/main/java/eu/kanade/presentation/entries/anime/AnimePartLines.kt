package eu.kanade.presentation.entries.anime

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
    includePicks: Boolean = true,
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
    // The lines he picked in the guide stand beside the trackers' own, in the same order and the
    // same shape: a line the tracker already draws is not drawn twice. A screen that draws the
    // guide's picks in their own block passes includePicks = false, so nothing is drawn twice.
    //
    // Read as they change, not once when the screen was made: the guide is saved from the tracking
    // sheet, and a line taken out there stayed hidden here until the screen was made again.
    val picks by produceState(emptyList<AnimeGuide.Pick>(), animeId) {
        Injekt.get<AnimeGuide>().picksFlow(animeId).collect { value = it }
    }
    // Read whether or not they are merged in below: they decide which tracker lines are drawn.
    val seasons = mergeGuide(answer.seasons, if (includePicks) picks else emptyList())
    if (seasons.isEmpty()) {
        // A wholly failed read has no seasons and no lines, and returning here is what kept the
        // marker from ever being drawn: the note was only added when there was a line to add it to.
        // It is drawn on its own instead, so a cut read says so instead of showing an empty block.
        return if (answer.partial) partLines(emptyList(), approximate = false, partial = true) else emptyList()
    }
    val lines = partLines(seasons, answer.approximate, libraryMaxEpisode = null, partial = answer.partial)
    // One line per part, in the order the parts come: a pick for the same season and part replaces
    // the tracker's shorter line rather than standing beside it. The key is the part's own number,
    // not the place it came in: a pick stores the number its catalogue gave it, and a season whose
    // only listed part is «Part 2» would otherwise be hidden by nothing and drawn twice.
    val keys = seasons.flatMap { season ->
        season.parts.mapIndexed { index, part ->
            PartLineKey(season.number, part.partNumber ?: (index + 1), part.startDate)
        }
    }
    return withoutPickedLines(keys, lines, picks)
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

/**
 * The tracker's own lines, with the ones a guide pick already says taken out.
 *
 * A pick names a season and a part, and the tracker's line for that same season and part is the same
 * fact in fewer words, so when he has both only the pick's detailed line is drawn. A line no pick
 * covers stays, and with no picks nothing is dropped at all. [keys] holds one season and part per
 * line, in the same order as [lines], with the year the part starts in when the catalogue gave one;
 * a line with no key of its own - the note a name search adds - is always kept.
 *
 * The strip and the tracking sheet both come through here, so the two cannot disagree about what
 * they hide.
 */
fun withoutPickedLines(
    keys: List<PartLineKey>,
    lines: List<PartLineText>,
    picks: List<AnimeGuide.Pick>,
): List<PartLineText> {
    if (picks.isEmpty() || keys.isEmpty()) return lines
    return lines.filterIndexed { index, _ ->
        val key = keys.getOrNull(index) ?: return@filterIndexed true
        picks.none { pick ->
            // The number alone is not proof. A stored pick keeps the number it was saved with, and a
            // number can move when the catalogue renumbers the chain, so the day the part starts has
            // to agree as well. Two catalogues dating the same part a few days apart, even across a
            // new year, still agree; two seasons a year apart do not, and those are drawn side by
            // side rather than one hiding the other. A line is never hidden because a number moved,
            // and the same part is never drawn twice because two catalogues dated it differently.
            pick.season == key.season &&
                pick.part == key.part &&
                sameStartDay(pick.startDate, key.startDate)
        }
    }
}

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
)

/**
 * One drawn line as the duplicate rule reads it: the season and the part it is, and the day that part
 * starts when the catalogue gave one.
 *
 * The day is there to keep a number from being taken as proof on its own: a pick stores the number
 * it was saved with, and that number can point at a different season once the catalogue renumbers
 * the chain.
 */
data class PartLineKey(
    val season: Int,
    val part: Int,
    val startDate: String? = null,
)

/**
 * How far apart two catalogues may date the same part and still be describing the same part.
 *
 * They usually agree to the day, but a part that starts in the last days of December can be filed
 * under the new year by one catalogue and the old one by the other, and a season that airs its
 * second cour three months after the first must not have the two cours taken for each other. Six
 * weeks covers the first and stays well inside the second.
 */
private const val SAME_PART_DAYS = 45L

/**
 * Whether two catalogues are talking about the same part, going by the day it starts.
 *
 * A side with no date cannot contradict the other, so it agrees: the number is then the only thing
 * there is to go by, which is how this worked before the dates were compared at all.
 */
private fun sameStartDay(one: String?, other: String?): Boolean {
    val first = one?.let(::parseDay) ?: return true
    val second = other?.let(::parseDay) ?: return true
    return abs(java.time.temporal.ChronoUnit.DAYS.between(first, second)) <= SAME_PART_DAYS
}

private fun parseDay(date: String): java.time.LocalDate? =
    runCatching { java.time.LocalDate.parse(date.take(10)) }.getOrNull()

/** The guide's lines as the strip draws them: the words, and whether the line above is its season. */
fun List<GuideLine>.asPartLines(): List<PartLineText> =
    map { PartLineText(it.text, it.continuesSeason) }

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
    // The picks are put into seasons the same way the trackers' own lines are, so a part keeps its
    // real place in its season («the second of three») and is read by the same reader.
    return mergeGuide(emptyList(), ordered).flatMap { season ->
        val parts = season.parts
        val byTitle = ordered
            .filter { it.season == season.number }
            .associateBy { it.title.trim().lowercase() }
        partLines(listOf(season), approximate = false, libraryMaxEpisode = null)
            .mapIndexedNotNull { index, line ->
                val part = parts.getOrNull(index) ?: return@mapIndexedNotNull null
                val pick = byTitle[part.title.trim().lowercase()] ?: return@mapIndexedNotNull null
                val label = names[pick.source] ?: GUIDE_SOURCE_NAMES[pick.source] ?: pick.source
                GuideLine(
                    text = buildAnnotatedString {
                        withStyle(SpanStyle(color = InstinctColors.AvailabilityGoldDim)) { append(label) }
                        append(FACT_SEPARATOR)
                        append(line.text)
                    },
                    pick = pick,
                    continuesSeason = line.continuesSeason,
                )
            }
    }
}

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
            if (part.kind != "part" && part.kind != "series") {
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
                )
                return@forEachIndexed
            }
            // «الجزء» is a word for a season that really has parts: a season of one part says only
            // its number, because there is no second part for the first one to be told apart from.
            // The part's number is the one its own catalogue gave it when the title names one, so a
            // season whose «Part 2» arrived on its own is not drawn as «Part 1».
            val split = season.parts.size > 1
            val partNumber = part.partNumber ?: (index + 1)
            val head = when {
                split && count != null ->
                    stringResource(AYMR.strings.parts_season_first, season.number, partNumber, count)
                split ->
                    stringResource(AYMR.strings.parts_season_first_unknown, season.number, partNumber)
                count != null ->
                    stringResource(AYMR.strings.parts_season_single, season.number, count)
                else ->
                    stringResource(AYMR.strings.parts_season_single_unknown, season.number)
            }
            // The state of the part, one segment at a time: what has aired of it, the day the next
            // episode lands, the day it starts, or simply that it is over - dimmed, because a part
            // that is finished has nothing left to ask of him.
            val tails = mutableListOf<Pair<String, Boolean>>()
            // How much of the part has aired: the whole of it once it is over, none of it before it
            // starts, and the episode before the next one while it runs.
            // A part the catalogue dated one episode at a time says its own aired count, which is
            // the only way a cour of a split season can be counted: its episode numbers run on from
            // the cour before it.
            val fromTracker = part.aired ?: when (part.state) {
                AnimeParts.State.FINISHED -> count
                AnimeParts.State.NOT_YET -> 0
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
                val ceiling = part.nextEpisode?.let { it - 1 }
                if (library != null && ceiling != null) minOf(library, ceiling) else library ?: fromTracker
            }
            // A field the tracker does not answer is shown as an ellipsis, never as a number worked
            // out from something else: a wrong count reads as a fact and is worse than a blank.
            if (count != null) {
                if (aired != null) {
                    tails += stringResource(AYMR.strings.parts_aired, aired, count) to false
                } else {
                    tails += stringResource(AYMR.strings.parts_aired_unknown, count) to false
                }
            }
            // What the tracker says the part is, checked against what it says has aired: a part
            // whose every episode has aired is over, whatever its own status line still claims.
            val state = if (part.state == AnimeParts.State.AIRING && count != null && aired != null && aired >= count) {
                AnimeParts.State.FINISHED
            } else {
                part.state
            }
            when (state) {
                AnimeParts.State.NOT_YET ->
                    tails += stringResource(
                        AYMR.strings.parts_lands,
                        part.startDate?.let { prettyShortDate(it) } ?: "…",
                    ) to false
                AnimeParts.State.FINISHED ->
                    tails += stringResource(AYMR.strings.parts_finished) to true
                AnimeParts.State.AIRING ->
                    tails += stringResource(
                        AYMR.strings.parts_next_episode,
                        part.nextAirDate?.let { prettyShortDate(it) } ?: "…",
                    ) to false
                AnimeParts.State.UNKNOWN ->
                    part.startDate?.let { start ->
                        tails += stringResource(
                            AYMR.strings.parts_started,
                            prettyShortDate(start) ?: "…",
                        ) to false
                    }
            }
            lines += PartLineText(
                buildAnnotatedString {
                    append(head)
                    tails.forEach { (text, dim) ->
                        append(FACT_SEPARATOR)
                        if (dim) {
                            withStyle(SpanStyle(color = InstinctColors.AvailabilityGoldDim)) { append(text) }
                        } else {
                            append(text)
                        }
                    }
                },
                // The second cour of a season follows the first: the screen sets it a little further
                // away than a new season, so the two read as two entries.
                continuesSeason = index > 0,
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
