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
                    // No row at all is refused, exactly as due() refuses it: with the base treated as
                    // zero the first extra was recorded at its own last-seen number as if that were the
                    // series number, the sheet drew it, and once the row healed due()'s forward-only
                    // guard compared against that low baseline and could push an episode the service
                    // already had.
                    val rowTotal = rowsAfterRefresh.firstOrNull { it.trackerId == trackerId }?.totalEpisodes
                        ?: return@mapNotNull null
                    // Season order, not store order: the counting is the same one due() does, and a
                    // demoted row is appended to the store - read in store order, the season before it
                    // borrowed the numbers of the season after it.
                    // A row that states no total yet - an entry linked before its first episode aired,
                    // which is what a season linked in advance is - cannot place the entries after it,
                    // and that is all it cannot do. Refusing the whole service here skipped every read
                    // below, so each entry kept the total it was linked with and a season the service
                    // later dated never got a number at all: the bar drew a link with nothing in it.
                    var offset = rowTotal
                    // An entry that states no total cannot place the ones after it, so those are read
                    // but never written a number - the same rule due() applies before it offers an
                    // update. Counting from an offset that treated the unknown total as zero shifted
                    // every later entry's recorded number down, and the sheet and the next prompt
                    // drew that wrong number.
                    var unplaceable = rowTotal <= 0L
                    val reads = ofService.sortedBy { it.resolvedSeason ?: Int.MAX_VALUE }.map { entry ->
                        val at = if (unplaceable) null else offset
                        offset += entry.totalEpisodes
                        if (entry.totalEpisodes <= 0L) unplaceable = true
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
                        // already recorded is not written back over it. And only where the entry could
                        // be placed at all: a number computed past an entry of unknown length is not
                        // the entry's number.
                        val number = at?.let { it + lastSeen }
                        if (number != null && lastSeen > 0.0 && number > entry.lastEpisodeSeen) {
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
