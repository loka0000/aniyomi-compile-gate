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
import kotlinx.coroutines.launch
import tachiyomi.domain.track.anime.interactor.DeleteAnimeTrack
import tachiyomi.domain.track.anime.interactor.GetAnimeTracks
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
                        .onFailure { state = LinkAllState.Done(emptyList()) }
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
                runCatching {
                    // The strip goes first, then the rejection is written: a press that fails to
                    // remove must not leave a link that can never be linked again.
                    // Removed by the entry the box actually owns. The tracking table holds one row per
                    // service, so a season beyond the first lives in the extra-link store: deleting by
                    // anime+service deleted the first season's row and left the removed season in the
                    // store, where it kept pushing its progress to the site.
                    box.serviceIds.forEachIndexed { index, serviceId ->
                        val remoteId = box.remoteIds.getOrNull(index) ?: return@forEachIndexed
                        if (box.rowOwned.getOrNull(index) != false) {
                            Injekt.get<DeleteAnimeTrack>().await(animeId, serviceId)
                            // The extras cannot stand without the row: both the offset accounting and
                            // the refresh start from the row's total, so an extra left behind either
                            // stopped advancing or pushed a wrong number. They go with it.
                            ExtraTrackLink.get(animeId, serviceId).forEach { entry ->
                                ExtraTrackLink.remove(animeId, entry)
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
                }
                state = (state as? LinkAllState.Done)?.let { done ->
                    LinkAllState.Done(done.boxes.filterNot { it.key == box.key })
                } ?: state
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
    val targets = guide.picks(animeId)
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
                key = target.key,
                kind = target.kind,
                rowOwned = result.linked.filter { it.key == target.key }.map { it.row },
            )
        }
    return LinkAllState.Done(boxes)
}
