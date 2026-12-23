package eu.kanade.domain.track.anime.interactor

import eu.kanade.domain.track.anime.model.toDbTrack
import eu.kanade.domain.track.anime.model.toDomainTrack
import eu.kanade.tachiyomi.data.track.ExtraTrackLink
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.toTrack
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import tachiyomi.domain.track.anime.interactor.GetAnimeTracks
import tachiyomi.domain.track.anime.interactor.InsertAnimeTrack

class RefreshAnimeTracks(
    private val getTracks: GetAnimeTracks,
    private val trackerManager: TrackerManager,
    private val insertTrack: InsertAnimeTrack,
    private val syncEpisodeProgressWithTrack: SyncEpisodeProgressWithTrack,
) {

    /**
     * Fetches updated tracking data from all logged in trackers.
     *
     * @return Failed updates.
     */
    suspend fun await(animeId: Long): List<Pair<Tracker?, Throwable>> {
        return supervisorScope {
            val rows = getTracks.await(animeId)
            val rowFailures = rows
                .map { it to trackerManager.get(it.trackerId) }
                .filter { (_, service) -> service?.isLoggedIn == true }
                .map { (track, service) ->
                    async {
                        return@async try {
                            val updatedTrack = service!!.animeService.refresh(track.toDbTrack()).toDomainTrack()!!
                            insertTrack.await(updatedTrack)
                            syncEpisodeProgressWithTrack.await(animeId, updatedTrack, service.animeService)
                            null
                        } catch (e: Throwable) {
                            service to e
                        }
                    }
                }
                .awaitAll()
                .filterNotNull()

            // The entries linked beside the rows are read from their own entry id as well: a season
            // that is not being watched kept the total and the progress it had when it was linked,
            // and the sheet drew those stale numbers. Each entry states its own number, while the
            // store keeps the series' number, so the two are only comparable through the offset the
            // update writes with: the service's row first, then the entries in the order he linked
            // them. A row that states no total cannot place them, and then only the total is taken.
            val extras = ExtraTrackLink.get(animeId)
            // Where the rows end now, not where they ended before this refresh: the block above has
            // just written the total it learned, and a row that states no total used to make the
            // entries wait for ever while the very refresh that learned it was the one reading the
            // old snapshot.
            val rowsAfterRefresh = if (extras.isEmpty()) rows else getTracks.await(animeId)
            val extraReads = extras
                .groupBy { it.trackerId }
                .mapNotNull { (trackerId, ofService) ->
                    val service = trackerManager.get(trackerId)
                    if (service == null || !service.isLoggedIn) return@mapNotNull null
                    val rowTotal = rowsAfterRefresh.firstOrNull { it.trackerId == trackerId }?.totalEpisodes
                    if (rowTotal != null && rowTotal <= 0L) return@mapNotNull null
                    var offset = rowTotal ?: 0L
                    val reads = ofService.map { entry ->
                        val at = offset
                        offset += entry.totalEpisodes
                        async {
                            val read = runCatching {
                                val remote = service.animeService.refresh(entry.toTrack(animeId).toDbTrack())
                                remote.total_episodes to remote.last_episode_seen
                            }
                            Triple(entry, at, read)
                        }
                    }
                    service to reads.awaitAll()
                }
            val extraFailures = extraReads.mapNotNull { (service, reads) ->
                var failure: Throwable? = null
                reads.forEach { (entry, at, read) ->
                    read.onSuccess { (total, lastSeen) ->
                        if (total > 0L && total != entry.totalEpisodes) {
                            ExtraTrackLink.setTotal(animeId, entry, total)
                        }
                        // Only forward: a number the service states that is behind what this device
                        // already recorded is not written back over it.
                        val number = at + lastSeen
                        if (lastSeen > 0.0 && number > entry.lastEpisodeSeen) {
                            ExtraTrackLink.setProgress(animeId, entry, number)
                        }
                    }.onFailure { failure = it }
                }
                failure?.let { service to it }
            }

            rowFailures + extraFailures
        }
    }
}
