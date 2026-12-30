package eu.kanade.presentation.track.anime

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import eu.kanade.domain.track.anime.interactor.RefreshAnimeTracks
import eu.kanade.tachiyomi.data.anime.AnimeGuide
import eu.kanade.tachiyomi.data.anime.AnimeLinkRejections
import eu.kanade.tachiyomi.data.track.ExtraTrackLink
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.anime.AnimeLinkAll
import eu.kanade.tachiyomi.data.track.seasonInTitle
import eu.kanade.tachiyomi.data.track.toTrack
import kotlinx.coroutines.launch
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.track.anime.interactor.DeleteAnimeTrack
import tachiyomi.domain.track.anime.interactor.GetAnimeTracks
import tachiyomi.domain.track.anime.interactor.InsertAnimeTrack
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * The «اربط الكل» box on the tracker sheet, wired to the linking.
 *
 * It sits above the strips, starts with the series' own name in the box, and does the whole thing on
 * one press: every season he has in the guide is searched on every service, the ones that answer are
 * linked, the tracks are refreshed so the strips fill without him closing the sheet, and the seasons
 * come back as boxes with their services inside them.
 */
@Composable
fun AnimeLinkAllHost(
    animeId: Long,
    animeTitle: String,
) {
    val scope = rememberCoroutineScope()
    val guide = remember { Injekt.get<AnimeGuide>() }
    val rejections = remember { Injekt.get<AnimeLinkRejections>() }
    val linkAll = remember { Injekt.get<AnimeLinkAll>() }
    val trackerManager = remember { Injekt.get<TrackerManager>() }

    var title by remember(animeTitle) { mutableStateOf(animeTitle) }
    var state by remember(animeId) { mutableStateOf<LinkAllState>(LinkAllState.Idle) }
    var rejectedCount by remember(animeId) { mutableIntStateOf(rejections.countFor(animeId)) }

    fun refreshRejectedCount() {
        rejectedCount = rejections.countFor(animeId)
    }

    AnimeLinkAllSection(
        title = title,
        onTitleChange = { title = it },
        state = state,
        rejectedCount = rejectedCount,
        onLinkAll = {
            if (state !is LinkAllState.Searching) {
                state = LinkAllState.Searching(null)
                scope.launch {
                    runCatching { linkAllAndRefresh(animeId, title, guide, linkAll, trackerManager) }
                        .onSuccess { state = it }
                        // The boxes that were there stay there, with a line saying the press did not
                        // finish: an empty Done threw away links that had already been written and said
                        // nothing about why.
                        .onFailure { error ->
                            // The links this press wrote are on his accounts even though it threw, so
                            // the boxes are read back from the stores rather than reused from the last
                            // completed press: on a first press that was an empty screen over real
                            // writes.
                            logcat(LogPriority.WARN, error) { "The link press stopped part way" }
                            state = LinkAllState.Done(storedBoxes(animeId, trackerManager), failed = true)
                        }
                    refreshRejectedCount()
                }
            }
        },
        onClearRejections = {
            rejections.forget(animeId)
            refreshRejectedCount()
        },
        onRemoveBox = { box ->
            scope.launch {
                val removed = runCatching {
                    // The strip goes first, then the rejection is written: a press that fails to
                    // remove must not leave a link that can never be linked again.
                    // Removed by the entry the box actually owns. The tracking table holds one row per
                    // service, so a season beyond the first lives in the extra-link store: deleting by
                    // anime+service deleted the first season's row and left the removed season in the
                    // store, where it kept pushing its progress to the site.
                    box.serviceIds.forEachIndexed { index, serviceId ->
                        val remoteId = box.remoteIds.getOrNull(index) ?: return@forEachIndexed
                        // Deleted by entry, not by service: DeleteAnimeTrack deletes the row for
                        // (anime, service) with no remote-id check, and that row can be another
                        // season's - the one he linked by hand from the sheet, for instance.
                        // The row and its remote id are the whole test: the box's own flag said
                        // what was true when the box was drawn, and a promotion or a row replaced
                        // from the tracker sheet makes it a lie - the press then removed nothing,
                        // wrote a rejection and the link went on advancing on the site.
                        val row = Injekt.get<GetAnimeTracks>().await(animeId)
                            .firstOrNull { it.trackerId == serviceId }
                        if (row?.remoteId == remoteId) {
                            Injekt.get<DeleteAnimeTrack>().await(animeId, serviceId)
                            // The row is what places the extras - the offset accounting and the refresh
                            // both count from its total - so one of them takes its place instead of
                            // being deleted with it. Deleting them all, removing season 1 unlinked
                            // seasons 2..n on every service at once, and he asked to remove one season.
                            // The earliest season left, not the first in the store: the store keeps
                            // the order he confirmed the picks in, and the extras are counted from the
                            // promoted row's total - promoting season 3 first left season 2 counted
                            // from 22 and silently stuck.
                            val promoted = ExtraTrackLink.get(animeId, serviceId)
                                .minByOrNull { it.season ?: Int.MAX_VALUE }
                            if (promoted != null) {
                                Injekt.get<InsertAnimeTrack>().await(promoted.toTrack(animeId))
                                // Read back before the extra goes: InsertAnimeTrack catches its own
                                // failure and only logs, so a failed insert looks exactly like a good
                                // one - and deleting the extra then left that season in neither store.
                                val landed = Injekt.get<GetAnimeTracks>().await(animeId)
                                    .any { it.trackerId == serviceId && it.remoteId == promoted.remoteId }
                                if (landed) {
                                    ExtraTrackLink.remove(animeId, promoted)
                                } else {
                                    logcat(LogPriority.WARN) {
                                        "The extra entry could not be promoted to the row; it stays where it is"
                                    }
                                }
                            }
                        } else {
                            ExtraTrackLink.remove(
                                animeId,
                                ExtraTrackLink.Entry(
                                    trackerId = serviceId,
                                    remoteId = remoteId,
                                    totalEpisodes = 0L,
                                    lastEpisodeSeen = 0.0,
                                    title = "",
                                ),
                            )
                        }
                    }
                    box.serviceIds.zip(box.remoteIds).forEach { (serviceId, remoteId) ->
                        rejections.reject(AnimeLinkRejections.Key(animeId, serviceId, remoteId))
                    }
                    Injekt.get<RefreshAnimeTracks>().await(animeId)
                    // The box goes only once the removal has finished. Left outside, a press that
                    // threw half way still took the box off the screen and said nothing about it.
                    // What each remaining box says about which store owns its link is read again: a
                    // promotion just moved one of them from the extra store into the row.
                    val rowsNow = Injekt.get<GetAnimeTracks>().await(animeId)
                    state = (state as? LinkAllState.Done)?.let { done ->
                        LinkAllState.Done(
                            done.boxes
                                .filterNot { it.key == box.key }
                                .map { other ->
                                    other.copy(
                                        rowOwned = other.serviceIds.mapIndexed { position, serviceId ->
                                            rowsNow.firstOrNull { it.trackerId == serviceId }?.remoteId ==
                                                other.remoteIds.getOrNull(position)
                                        },
                                    )
                                },
                            failed = done.failed,
                        )
                    } ?: state
                }
                if (removed.isFailure) {
                    logcat(LogPriority.WARN, removed.exceptionOrNull()) {
                        "Could not remove the link; the box stays where it is"
                    }
                }
                refreshRejectedCount()
            }
        },
    )
}

/**
 * Searches and links, then rebuilds what the boxes show.
 *
 * The services already carrying a track for this series are handed in as linked, so a strip that is
 * already there is left exactly as it is; the guide's picks are the seasons and parts to link, and a
 * series with nothing in the guide is linked as its first season.
 */
private suspend fun linkAllAndRefresh(
    animeId: Long,
    query: String,
    guide: AnimeGuide,
    linkAll: AnimeLinkAll,
    trackerManager: TrackerManager,
): LinkAllState.Done {
    val picks = guide.picks(animeId)
    val targets = picks
        .map { pick ->
            AnimeLinkAll.Target(pick.season, pick.part, pick.title, pick.episodes, pick.lineKey, pick.kind)
        }
        .ifEmpty { listOf(AnimeLinkAll.Target(1, 1, query, null)) }
    val alreadyLinked = Injekt.get<GetAnimeTracks>().await(animeId).map { it.trackerId }.toSet()
    val result = linkAll.link(
        animeId = animeId,
        query = query,
        targets = targets,
        alreadyLinked = alreadyLinked,
        // The part he actually ticked, and only that one: every part of a chain carries the chain's
        // own id, so a whole chain shared one key and the last season of it won - a row for season 2
        // was then written with season 3. `chosen` marks the part whose own id that is.
        seasonOfEntry = picks
            .filter { it.chosen && it.remoteId > 0L }
            .associate { (it.source to it.remoteId) to it.season },
    )
    Injekt.get<RefreshAnimeTracks>().await(animeId)

    val boxes = targets
        .sortedWith(compareBy({ it.season }, { it.part }))
        .map { target ->
            val rows = result.linked
                .filter { it.key == target.key }
                .map { link ->
                    LinkAllRow(
                        service = trackerManager.get(link.serviceId)?.name ?: "${link.serviceId}",
                        title = link.title,
                        detail = link.title,
                    )
                }
            val unmatched = result.unmatched
                .filter { it.key == target.key }
                .mapNotNull { trackerManager.get(it.serviceId)?.name }
            LinkAllBox(
                season = target.season,
                part = target.part,
                title = target.title,
                rows = rows,
                unmatched = unmatched,
                serviceIds = result.linked.filter { it.key == target.key }.map { it.serviceId },
                remoteIds = result.linked.filter { it.key == target.key }.map { it.remoteId },
                unsaved = result.linked
                    .filter { it.key == target.key && !it.written }
                    .mapNotNull { trackerManager.get(it.serviceId)?.name },
                // A service that already carries the series, and one whose search threw, are named in
                // every box: computed and then dropped, they made the press look like it found nothing
                // on those services.
                // Only a service nothing was written for: listed beside the rows it just added, it
                // read as a contradiction.
                alreadyLinked = result.skippedExisting
                    .filterNot { serviceId ->
                        result.linked.any { it.key == target.key && it.serviceId == serviceId } ||
                            // Beside «No match» for the same service on the same box, «Already linked»
                            // says the opposite of what the box just said.
                            result.unmatched.any { it.key == target.key && it.serviceId == serviceId }
                    }
                    .mapNotNull { trackerManager.get(it)?.name },
                searchFailed = result.searchFailed.mapNotNull { trackerManager.get(it)?.name },
                // Per target: a link that threw on season 2 is not a line under season 1, where the
                // same service linked fine.
                linkFailed = result.linkFailed
                    .filter { it.second == target.key }
                    .mapNotNull { trackerManager.get(it.first)?.name },
                key = target.key,
                kind = target.kind,
                rowOwned = result.linked.filter { it.key == target.key }.map { it.row },
            )
        }
    return LinkAllState.Done(boxes)
}

/**
 * What is stored right now, drawn as boxes.
 *
 * Read after a press that threw: links written before the throw are on his accounts, and the boxes
 * the last completed press left say nothing about them. One box per stored entry, row or extra, so
 * the screen shows what is really linked instead of an empty screen or a stale one.
 */
private suspend fun storedBoxes(
    animeId: Long,
    trackerManager: TrackerManager,
): List<LinkAllBox> {
    val boxes = mutableListOf<LinkAllBox>()
    Injekt.get<GetAnimeTracks>().await(animeId).forEach { row ->
        val service = trackerManager.get(row.trackerId)?.name ?: "${row.trackerId}"
        boxes += LinkAllBox(
            season = seasonInTitle(row.title) ?: 1,
            part = 1,
            title = row.title,
            // Headed by what it is. The card heads a box by its numbers only for "part" and "series",
            // so a stored entry whose title names no season is marked with a value outside those two
            // and carries its own name as the heading - «series» was still drawn as «الموسم 1».
            kind = if (seasonInTitle(row.title) != null) "part" else STORED_ONE_OFF,
            rows = listOf(LinkAllRow(service = service, title = row.title, detail = row.title)),
            unmatched = emptyList(),
            serviceIds = listOf(row.trackerId),
            remoteIds = listOf(row.remoteId),
            rowOwned = listOf(true),
            key = "stored|${row.trackerId}|${row.remoteId}",
        )
    }
    ExtraTrackLink.get(animeId).forEach { entry ->
        val service = trackerManager.get(entry.trackerId)?.name ?: "${entry.trackerId}"
        boxes += LinkAllBox(
            season = entry.resolvedSeason ?: 1,
            part = 1,
            title = entry.title,
            kind = if (seasonInTitle(entry.title) != null) "part" else STORED_ONE_OFF,
            rows = listOf(LinkAllRow(service = service, title = entry.title, detail = entry.title)),
            unmatched = emptyList(),
            serviceIds = listOf(entry.trackerId),
            remoteIds = listOf(entry.remoteId),
            rowOwned = listOf(false),
            key = "stored|${entry.trackerId}|${entry.remoteId}",
        )
    }
    return boxes
}

/** A stored entry whose title names no season: headed by its own name, never by a season number. */
private const val STORED_ONE_OFF = "stored-one-off"
