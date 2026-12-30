package eu.kanade.tachiyomi.data.track.anime

import eu.kanade.domain.track.anime.model.toDomainTrack
import eu.kanade.tachiyomi.data.anime.AnimeLinkRejections
import eu.kanade.tachiyomi.data.anime.AnimeParts
import eu.kanade.tachiyomi.data.track.AnimeTracker
import eu.kanade.tachiyomi.data.track.ExtraTrackLink
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.model.AnimeTrackSearch
import eu.kanade.tachiyomi.data.track.seasonInTitle
import eu.kanade.tachiyomi.data.track.toTrack
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.track.anime.interactor.DeleteAnimeTrack
import tachiyomi.domain.track.anime.interactor.GetAnimeTracks
import tachiyomi.domain.track.anime.interactor.InsertAnimeTrack
import kotlin.math.abs

/**
 * «اربط الكل»: one name, one press, and every season of the series is linked on every service.
 *
 * The matching is the whole of this class, because a wrong link is worse than a missing one: a
 * strip that is not there can be filled by hand, while a link to the wrong show writes his progress
 * to a series he is not watching. So a service is linked only when the name and the season agree,
 * the episode count is used to tell two entries of the same name apart, and anything below the floor
 * is left unlinked and reported as unmatched rather than guessed at.
 *
 * Nothing here writes progress. The track is created from what the service itself answers - [bind]
 * asks it and fills the entry in - and the local watched count is never pushed to the site. The
 * register path that treated «the last episode exists» as watched is not used.
 */
class AnimeLinkAll(
    private val trackerManager: TrackerManager,
    private val rejections: AnimeLinkRejections,
    private val insertTrack: InsertAnimeTrack,
    private val getAnimeTracks: GetAnimeTracks,
    private val deleteTrack: DeleteAnimeTrack,
) {

    /** One season or part to link: what it is called and how many episodes it has. */
    data class Target(
        val season: Int,
        val part: Int,
        val title: String,
        val episodes: Int?,
        /**
         * The guide's own key for this line, which is what tells a film at (season 1, part 1) from
         * the first season at (season 1, part 1). A film, an OVA and a special are stored as season 1
         * part 1, so the season and the part alone are not the line - keyed on them, two lines
         * overwrote each other's track and one long press removed both.
         */
        val key: String = "$season|$part|$title",
        /** What it is - a season, a part, a film, an OVA or a special - carried to the box that shows it. */
        val kind: String = "part",
    )

    /** One link that was made. */
    data class Linked(
        val serviceId: Long,
        val remoteId: Long,
        val title: String,
        val season: Int,
        val part: Int,
        /** The target's own key, so the box it belongs to is found by the line and not by its numbers. */
        val key: String = "$season|$part",
        /** Whether the row was written here as well as linked on the service. */
        val written: Boolean = true,
        /**
         * Whether this link is the tracking table's own row for the service, or an extra entry kept
         * beside it. Removal goes by this: the table holds one row per service, so a season beyond
         * the first lives in the extra-link store and deleting the row for its service deletes
         * another season's track.
         */
        val row: Boolean = true,
    )

    /** One part a service had nothing confident to give for. */
    data class Unmatched(
        val serviceId: Long,
        val season: Int,
        val part: Int,
        val key: String = "$season|$part",
    )

    data class Result(
        val linked: List<Linked> = emptyList(),
        val unmatched: List<Unmatched> = emptyList(),
        val skippedExisting: List<Long> = emptyList(),
        val skippedRejected: Int = 0,
        /** Services whose search threw. */
        val searchFailed: List<Long> = emptyList(),
        /** Service and target key of each link that threw: the search worked, the link did not. */
        val linkFailed: List<Pair<Long, String>> = emptyList(),
    )

    /**
     * Searches [query] on every service and links each of [targets] to the entry that answers it.
     *
     * [alreadyLinked] holds the services that already carry a track for this series: those are left
     * exactly as they are, because a strip that is already there is his, not this press's.
     * [onService] is told each service as it starts, so the box can say what it is doing.
     */
    suspend fun link(
        animeId: Long,
        query: String,
        targets: List<Target>,
        alreadyLinked: Set<Long>,
        /**
         * The guide's own season for the entry he picked on each service, by (service key, remote id).
         *
         * The service's title cannot be trusted for it - «Overlord II» and «The Final Season» name no
         * season a parser can read - and a row this press did not write is the one place the guide
         * still knows the answer. Keyed by the service as well as the id because the services share
         * id spaces: Shikimori's ids are MAL's.
         */
        seasonOfEntry: Map<Pair<String, Long>, Int> = emptyMap(),
        onService: (Long) -> Unit = {},
    ): Result {
        if (targets.isEmpty()) return Result()
        val rejected = rejections.rejectedFor(animeId)

        val skippedExisting = mutableListOf<Long>()
        var skippedRejected = 0
        val made = mutableListOf<Linked>()
        val unmatched = mutableListOf<Unmatched>()
        val searchFailed = mutableListOf<Long>()
        // A link that threw belongs to the target it happened to, not to the whole service: said per
        // service, every box named a service that had linked fine in the one beside it.
        val linkFailed = mutableListOf<Pair<Long, String>>()

        // The id comes from the list this loop walks: AnimeTracker is a bare interface and does not
        // carry one, and widening it for this would touch every service for no gain.
        SERVICES.forEach service@{ serviceId ->
            val tracker = trackerManager.get(serviceId) as? AnimeTracker ?: return@service
            if (serviceId in alreadyLinked) {
                // Named in every box: a service that already carries the series is not a service that
                // found nothing, and the box used to show neither. Its targets are still walked: a
                // press that threw half way leaves the service linked with seasons it never reached,
                // and skipping it whole left those seasons unlinked with no way back but removing the
                // track. The entries that really are there are skipped by their own remote id below.
                skippedExisting += serviceId
            } else {
                onService(serviceId)
            }
            val candidates = runCatching { tracker.searchAnime(query) }
                .onFailure { logcat(LogPriority.WARN, it) { "Could not search service $serviceId" } }
                .getOrNull()
            if (candidates == null) {
                searchFailed += serviceId
                return@service
            }
            val seriesName = normalizeTitle(query)
            // The tracking table holds one row per service and series - anime_sync is unique on
            // (anime_id, sync_id) - while every service ships a season as its own entry. Written as
            // rows, a three-season series kept only the last season linked: the strips showed one
            // entry per service, the other seasons never pushed their progress, and every box still
            // said «saved here» because the check asked whether any row of that service existed. The
            // first entry linked here is the row; every further one goes into the extra-link store
            // beside it, the same one the tracker sheet keeps a second entry in.
            var row = getAnimeTracks.await(animeId).firstOrNull { it.trackerId == serviceId }
            var rowTaken = row != null
            if (row == null) {
                // A service whose row is gone but whose extra is still there cannot place that entry -
                // there is no base total - and every press after it saw the id in the store and said
                // «already linked» without writing. The press heals it instead of needing him to remove
                // the box and link again: the earliest extra becomes the row.
                val orphan = ExtraTrackLink.get(animeId, serviceId)
                    .minByOrNull { it.resolvedSeason ?: Int.MAX_VALUE }
                if (orphan != null) {
                    runCatching { insertTrack.await(orphan.toTrack(animeId)) }
                    val landed = getAnimeTracks.await(animeId)
                        .any { it.trackerId == serviceId && it.remoteId == orphan.remoteId }
                    if (landed) {
                        ExtraTrackLink.remove(animeId, orphan)
                        row = getAnimeTracks.await(animeId).firstOrNull { it.trackerId == serviceId }
                        rowTaken = true
                    }
                }
            }
            // Everything this service already holds for the series, by its own remote id: the row and
            // the extras. A target that is already stored is reported as linked and nothing is written.
            val stored = (ExtraTrackLink.get(animeId, serviceId).map { it.remoteId } + listOfNotNull(row?.remoteId))
                .toMutableSet()
            val used = mutableSetOf<Long>()
            targets.forEach target@{ target ->
                // His own removals are taken out before a candidate is chosen. Checked afterwards, the
                // best candidate was the rejected one, the part was dropped without a line in the box,
                // and a different entry that would have answered it was never looked at.
                val allowed = candidates.filterNot {
                    AnimeLinkRejections.Key(animeId, serviceId, it.remote_id) in rejected ||
                        // An entry this press already linked is not offered again: two targets that
                        // differ only in their part scored the same against it and both took it, one as
                        // the row and one as an extra entry with the same remote id - the same show
                        // linked twice, drawn twice and advanced by both stores at once.
                        it.remote_id in used
                }
                val best = bestCandidate(target, seriesName, allowed, stored)
                    // A service that ships a season as its own entry with no season marker at all
                    // never matches by name and season, and the season would silently never link.
                    ?: unmarkedMatch(seriesName, target, allowed, rejected, animeId, serviceId)
                if (best != null && best.remote_id in stored) {
                    // A stored extra with no season on it is filled from the guide once. The tracker
                    // sheet writes the title's season where a press writes the guide's, and a press
                    // never rewrites a stored entry, so the disagreement would otherwise last for ever.
                    ExtraTrackLink.get(animeId, serviceId)
                        .firstOrNull { it.remoteId == best.remote_id && it.season == null }
                        ?.let { missing ->
                            runCatching {
                                ExtraTrackLink.add(animeId, missing.copy(season = target.season))
                            }
                        }
                    // Already linked here, by an earlier press or by hand: nothing is written, and the
                    // box says the link is there rather than pretending it was just made.
                    made += Linked(
                        serviceId,
                        best.remote_id,
                        best.title,
                        target.season,
                        target.part,
                        target.key,
                        true,
                        best.remote_id == row?.remoteId,
                    )
                    // Counted as taken, or a second target that scores the same stored entry claims a
                    // season that is not there.
                    used += best.remote_id
                    return@target
                }
                if (best == null) {
                    // A part whose only candidates are the ones he removed is still reported as
                    // unmatched, so the box comes back with a line on it instead of coming back empty.
                    if (allowed.size < candidates.size) skippedRejected++
                    unmatched += Unmatched(serviceId, target.season, target.part, target.key)
                    return@target
                }
                val bound = runCatching {
                    best.anime_id = animeId
                    // Real values only: the service is asked what it holds, and nothing is pushed.
                    // The status is never taken from the folder: one watched episode of season 1 used
                    // to put every other season this press linked into «watching» on every service,
                    // including seasons he had never opened. A link press does not change status.
                    tracker.bind(best, false)
                }
                    .onFailure { logcat(LogPriority.WARN, it) { "Could not link $serviceId" } }
                    .isSuccess
                if (!bound) {
                    linkFailed += serviceId to target.key
                    return@target
                }
                used += best.remote_id
                stored += best.remote_id
                // Only a season line can hold the row. A film, OVA or special is stored as season 1
                // part 1 and sorts first, so it could take the row - and every season extra would then
                // be counted from a one-episode total, sending a wrong number to his account. With
                // nothing but one-offs on a service there is no row, and due() sends nothing.
                val canHoldRow = target.kind == "part" || target.kind == "series"
                // The row is numbered absolutely and every extra counts from its total, so the row has
                // to be the earliest season on the service - and only a target that is about to take
                // the row may move it. Demoted before the link was known, an unmatched season 1 deleted
                // a good season-2 row, and every press after that churned the row and the extras while
                // nothing advanced.
                // The guide's season first: a row titled «Overlord II» reads as season 1 from its title,
                // and a genuine season 1 was then never promoted over it.
                val rowSeason = row?.let {
                    guideSeason(seasonOfEntry, serviceId, it.remoteId) ?: seasonInTitle(it.title) ?: 1
                }
                var demoted: ExtraTrackLink.Entry? = null
                if (canHoldRow && row != null && rowSeason != null && target.season < rowSeason) {
                    val old = ExtraTrackLink.Entry(
                        trackerId = serviceId,
                        remoteId = row.remoteId,
                        totalEpisodes = row.totalEpisodes,
                        lastEpisodeSeen = row.lastEpisodeSeen,
                        title = row.title,
                        // The row's own season, from the guide when it holds a line for it, and only
                        // then from the title - which is null for exactly the titles this field exists
                        // for.
                        season = guideSeason(seasonOfEntry, serviceId, row.remoteId)
                            ?: seasonInTitle(row.title),
                    )
                    // Deleted first and the extra written only once the row is really gone: the other
                    // order left a row and an extra for the same remote id when the process died
                    // between the two, and it counted twice.
                    val deleted = runCatching { deleteTrack.await(animeId, serviceId) }.isSuccess
                    val gone = deleted && getAnimeTracks.await(animeId).none { it.trackerId == serviceId }
                    if (!gone) {
                        linkFailed += serviceId to target.key
                        return@target
                    }
                    val kept = runCatching { ExtraTrackLink.add(animeId, old) }.isSuccess &&
                        ExtraTrackLink.get(animeId, serviceId).any { it.remoteId == old.remoteId }
                    if (!kept) {
                        // The row goes back before anything else: a press must never leave a service
                        // with no row unless it started that way.
                        runCatching { insertTrack.await(old.toTrack(animeId)) }
                        linkFailed += serviceId to target.key
                        return@target
                    }
                    demoted = old
                    rowTaken = false
                    row = null
                    stored += old.remoteId
                }
                // The link is stored here as well, and that write can fail on its own:
                // InsertAnimeTrack catches and logs, so its success says nothing. Every link is read
                // back by its own remote id, so a box says «saved here» only when the entry it wrote
                // really is there - the check used to ask whether any row of that service existed,
                // which was true for every target after the first.
                // Which store owns this link comes from the write itself, not from what was known
                // before it: a row insert that failed left this target and every later one reporting
                // the row while at most one row existed, and removal then deleted it twice.
                var ownRow = canHoldRow && !rowTaken
                val written = if (ownRow) {
                    // The table's own row for this service: the first entry linked on it.
                    val inserted = runCatching {
                        best.toDomainTrack(idRequired = false)?.let { insertTrack.await(it) }
                    }.isSuccess &&
                        getAnimeTracks.await(animeId).any {
                            it.trackerId == serviceId && it.remoteId == best.remote_id
                        }
                    ownRow = inserted
                    if (inserted) {
                        rowTaken = true
                    } else {
                        // The demotion was made for this write and the write did not happen: the old
                        // row goes back exactly as it was.
                        val was = demoted
                        if (was != null) {
                            runCatching { insertTrack.await(was.toTrack(animeId)) }
                            val restored = getAnimeTracks.await(animeId)
                                .firstOrNull { it.trackerId == serviceId && it.remoteId == was.remoteId }
                            if (restored != null) {
                                ExtraTrackLink.remove(animeId, was)
                                // The row is back, so the rest of this press has to see it. Left false,
                                // the next target took the row branch, hit UNIQUE(anime_id, sync_id),
                                // failed its read-back and said «not saved here» over a link that was
                                // stored nowhere at all.
                                row = restored
                                rowTaken = true
                            }
                        }
                    }
                    inserted
                } else {
                    // A further entry on a service that already has its row, kept beside the table.
                    runCatching {
                        ExtraTrackLink.add(
                            animeId,
                            ExtraTrackLink.Entry(
                                trackerId = serviceId,
                                remoteId = best.remote_id,
                                totalEpisodes = best.total_episodes,
                                lastEpisodeSeen = best.last_episode_seen,
                                title = best.title,
                                // The guide's own season, which is the one thing the service's title
                                // cannot be trusted for.
                                season = target.season,
                            ),
                        )
                    }.isSuccess &&
                        ExtraTrackLink.get(animeId, serviceId).any { it.remoteId == best.remote_id }
                }
                made += Linked(
                    serviceId,
                    best.remote_id,
                    best.title,
                    target.season,
                    target.part,
                    target.key,
                    written,
                    ownRow,
                )
            }
        }
        return Result(
            made,
            unmatched,
            skippedExisting,
            skippedRejected,
            searchFailed.distinct(),
            linkFailed.toList(),
        )
    }

    private companion object {
        /** The six services this searches: MAL, AniList, Kitsu, Shikimori, Bangumi, Simkl. */
        val SERVICES = listOf(1L, 2L, 3L, 4L, 5L, 101L)
    }
}

/** Below this, the entry is not the series and is left alone. At file level: the choice below is a
 * top-level function and a private companion member is not visible from one. */
internal const val CONFIDENCE_FLOOR = 0.75

/**
 * The entry this target links, or null when nothing is confident enough.
 *
 * Kept out of the loop so the choice can be tested without a phone: an exact name wins outright, a
 * prefix candidate is only considered when nothing carries the same name, and the episode penalty
 * ranks two candidates of the same name rather than refusing the only one.
 *
 * The one exception to the floor: a single entry carrying the series' own name links even when the
 * episode counts disagree, because a guide carrying a cour count (12) against a catalogue carrying
 * the season total (25) is ordinary for a split season. With two such entries the counts decide, and
 * two that both fall under the floor mean no link rather than a coin toss.
 */

/**
 * The best of a set of scored candidates, breaking a tie toward the entry whose part is this target's.
 *
 * A part-1 target whose own title names no part scores the same against «Part 1» and «Part 2», and
 * taking whichever the service listed first put part 1 on the Part 2 entry.
 */
private fun bestOf(
    target: AnimeLinkAll.Target,
    scored: List<Pair<AnimeTrackSearch, Double>>,
    stored: Set<Long>,
): AnimeTrackSearch? {
    val top = scored.maxOfOrNull { it.second } ?: return null
    val tied = scored.filter { it.second == top }
    if (tied.size == 1) return tied.single().first
    // The entry he already has comes first: a service can list «X» and «X Season 1» as two entries
    // that both score 1.0, and taking whichever it returned first added a second entry to his list
    // for a season he already tracks.
    tied.firstOrNull { (candidate, _) -> candidate.remote_id in stored }?.let { return it.first }
    return tied.firstOrNull { (candidate, _) -> partOf(candidate.title)?.let { it == target.part } ?: true }?.first
        ?: tied.first().first
}

/** The guide's season for one entry of one service, or null when it holds no line for it. */
private fun guideSeason(
    seasonOfEntry: Map<Pair<String, Long>, Int>,
    trackerId: Long,
    remoteId: Long,
): Int? {
    val key = AnimeParts.keyOf(trackerId) ?: return null
    return seasonOfEntry[key to remoteId]
}

internal fun bestCandidate(
    target: AnimeLinkAll.Target,
    seriesName: String,
    candidates: List<AnimeTrackSearch>,
    stored: Set<Long> = emptySet(),
): AnimeTrackSearch? {
    if (candidates.isEmpty()) return null
    val scored = candidates.map { candidate -> candidate to matchScore(target, candidate) }
    val above = scored.filter { it.second >= CONFIDENCE_FLOOR }
    val exact = above.filter { it.second >= 1.0 }
    if (exact.isNotEmpty()) return bestOf(target, exact, stored)
    if (above.isNotEmpty()) return bestOf(target, above, stored)
    val targetName = normalizeTitle(target.title)
    val exactBelowFloor = scored.filter { (candidate, score) ->
        score > 0.0 && score < CONFIDENCE_FLOOR && normalizeTitle(candidate.title) == targetName
    }
    return exactBelowFloor.singleOrNull()?.first
}

/**
 * The second pass, for a service that names a season without saying which one it is.
 *
 * It runs only where the first pass found nothing, and only for the series' first season: a service
 * that marks no season in its own title is offering the series itself, and a second season of it
 * would take that one entry a second time - on a series split 12/12 that was the first season linked
 * twice. It links only when every one of these holds: the series' name is a whole-word prefix of the
 * entry's name with its own season marker stripped ([isSeriesPrefix], the same rule the score uses),
 * the entry says no season of its own, its episode count is exactly the target's, no entry carries
 * exactly the series' name (that one belongs to the first pass), and it is the only entry left once
 * the rejected ones are removed. Two entries that both fit means no link: the point of the pass is a
 * season that would otherwise never link, not a guess between two strangers.
 */
internal fun unmarkedMatch(
    seriesName: String,
    target: AnimeLinkAll.Target,
    candidates: List<AnimeTrackSearch>,
    rejected: Set<AnimeLinkRejections.Key>,
    animeId: Long,
    serviceId: Long,
): AnimeTrackSearch? {
    if (target.season != 1) return null
    val episodes = target.episodes ?: return null
    if (seriesName.isEmpty()) return null
    if (candidates.any { normalizeTitle(it.title) == seriesName }) return null
    val fitting = candidates.filter { candidate ->
        seasonOf(candidate.title) == null &&
            candidate.total_episodes == episodes.toLong() &&
            isSeriesPrefix(seriesName, normalizeTitle(candidate.title)) &&
            AnimeLinkRejections.Key(animeId, serviceId, candidate.remote_id) !in rejected
    }
    return fitting.singleOrNull()
}

/**
 * How sure the match is, from 0 to 1.
 *
 * The name has to be the same after the things two catalogues spell differently are put in one form,
 * and the season number has to agree - one service calling a second season a second entry and
 * another calling it a season of the first is exactly the case that made two services disagree.
 * The episode count then separates two entries of the same name, and a count that is far off is a
 * different entry, not a tie.
 */
internal fun matchScore(target: AnimeLinkAll.Target, candidate: AnimeTrackSearch): Double {
    val candidateTitle = candidate.title.takeIf { it.isNotBlank() } ?: return 0.0
    val targetName = normalizeTitle(target.title)
    val candidateName = normalizeTitle(candidateTitle)
    if (targetName.isEmpty() || candidateName.isEmpty()) return 0.0

    val targetEpisodes = target.episodes
    val candidateEpisodes = candidate.total_episodes.takeIf { it > 0L }?.toInt()
    val nameScore = when {
        targetName == candidateName -> 1.0
        // A prefix is evidence only when one name really is the other said longer, the shorter one
        // is a real name, and both entries agree on exactly how many episodes they have. «Fate» is
        // the first word of «Fate/stay night» and of «Fate/Zero», and a first word is not the same
        // show - nor are two unrelated names that happen to be long.
        isSeriesPrefix(targetName, candidateName) ||
            isSeriesPrefix(candidateName, targetName) -> {
            if (targetEpisodes == null || candidateEpisodes == null || targetEpisodes != candidateEpisodes) {
                return 0.0
            }
            0.8
        }
        else -> return 0.0
    }

    // A name with no season of its own is the first season of it. The guide's own number wins when
    // the title's came from an ordinal - «2nd Season» is the one spelling that is a parse, and the
    // season number is the only guard left once the marker is stripped from the name.
    val targetSeason = if (hasOrdinalSeasonMarker(target.title)) {
        target.season
    } else {
        seasonOf(target.title) ?: target.season
    }
    val candidateSeason = seasonOf(candidateTitle) ?: 1
    if (targetSeason != candidateSeason) return 0.0

    // Two parts of one season are two entries. When the candidate names a part it has to be this
    // target's part - a part-1 target whose own title names none is part 1 - and the guard is
    // symmetric: one-sided, it let part 1 take the «Part 2» entry at a tie, the used-id set then kept
    // part 2 off it, and part 2 came back unmatched.
    val candidatePart = partOf(candidateTitle)
    if (candidatePart != null && candidatePart != target.part) return 0.0

    var score = nameScore
    if (targetEpisodes != null && candidateEpisodes != null) {
        score -= when (abs(targetEpisodes - candidateEpisodes)) {
            0 -> 0.0
            1 -> 0.1
            else -> 0.35
        }
    }
    return score.coerceIn(0.0, 1.0)
}

/**
 * Whether the shorter of two names is substantial enough for a prefix to mean anything.
 *
 * Three words or fifteen characters: «Fate» and «One Piece» are not, «That Time I Got Reincarnated
 * as a Slime» is. The rule exists because a prefix tier is where a shorter local name used to reach a
 * longer different show, and that link is written to his public list.
 */
internal fun isSubstantialPrefix(first: String, second: String): Boolean {
    val shorter = if (first.length <= second.length) first else second
    if (shorter.length >= 15) return true
    return shorter.split(' ').count { it.isNotEmpty() } >= 3
}

/**
 * Whether one name is the other with more words after it - «the same series, said longer».
 *
 * Both halves are needed, and each was missing once. A prefix alone is not enough: «fate» is a
 * prefix of «fate stay night» and of «fate zero», which are two different series, so the shorter name
 * also has to be substantial. And substantiality alone is not a relationship at all: measured on its
 * own it matched any two long names with the same season and the same episode count, which on an
 * Arabic title - long and multi-word by construction - meant every candidate matched, and one press
 * wrote the series to the wrong show on six services at once.
 */
internal fun isSeriesPrefix(shorter: String, longer: String): Boolean {
    if (shorter.isEmpty() || longer.isEmpty() || shorter == longer) return false
    if (!longer.startsWith("$shorter ")) return false
    return isSubstantialPrefix(shorter, longer)
}

/**
 * A title as two catalogues can agree on it: lowercase, roman numerals as digits, the season marker
 * taken out, and every punctuation mark turned into a space. Arabic titles go through the same
 * steps, so «الموسم 2» and «Season 2» stop being two different names.
 */
internal fun normalizeTitle(raw: String): String {
    var text = withRomanNumerals(raw.lowercase())
    text = SEASON_MARKER.replace(text, " ")
    text = text.replace(NON_WORD, " ")
    return text.replace(MULTI_SPACE, " ").trim()
}

/**
 * The season a title names, or null when it names none.
 *
 * Three spellings cover every catalogue in the list: «Season 2», «2nd Season», and «الموسم 2».
 */
internal fun seasonOf(raw: String): Int? {
    val text = withRomanNumerals(raw.lowercase())
    ARABIC_SEASON.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
    NUMERIC_SEASON.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
    // The capture group is the ordinal itself: «2nd Season» is the second season. Returning it + 1
    // read every ordinal one season too high, and since the marker is stripped from the name, the
    // season number is the only guard left - so season 3's progress was written into season 4.
    ORDINAL_SEASON.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
    return null
}

private fun withRomanNumerals(text: String): String {
    var result = text
    ROMAN_NUMERALS.forEach { (roman, digit) ->
        result = result.replace(Regex("\\b$roman\\b"), digit)
    }
    return result
}

private val ROMAN_NUMERALS = listOf(
    "x" to "10", "ix" to "9", "viii" to "8", "vii" to "7", "vi" to "6",
    "v" to "5", "iv" to "4", "iii" to "3", "ii" to "2",
)

private val SEASON_MARKER = Regex(
    "\\b(?:season|s)\\s*[0-9]{1,2}\\b" +
        "|\\b[0-9](?:st|nd|rd|th)\\s+season\\b" +
        "|الموسم\\s*[0-9]+",
)

private val ARABIC_SEASON = Regex("الموسم\\s*([0-9]+)")
private val NUMERIC_SEASON = Regex("\\b(?:season|s)\\s*([0-9]{1,2})\\b")
private val ORDINAL_SEASON = Regex("\\b([0-9])(?:st|nd|rd|th)\\s+season\\b")

/** Whether a title names its season with an ordinal, «2nd Season» - the one spelling that is a parse. */
internal fun hasOrdinalSeasonMarker(raw: String): Boolean =
    ORDINAL_SEASON.containsMatchIn(withRomanNumerals(raw.lowercase()))

/** The part a title names, «Part 2», or null when it names none. */
internal fun partOf(raw: String): Int? =
    PART_MARKER.find(raw.lowercase())?.groupValues?.getOrNull(1)?.toIntOrNull()

private val PART_MARKER = Regex("\\bpart\\s*([0-9]{1,2})\\b")
private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")
private val MULTI_SPACE = Regex("\\s+")
