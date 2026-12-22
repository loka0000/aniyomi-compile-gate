package eu.kanade.domain.track.anime.interactor

import android.content.Context
import eu.kanade.domain.track.anime.model.toDbTrack
import eu.kanade.domain.track.anime.model.toDomainTrack
import eu.kanade.domain.track.anime.service.DelayedAnimeTrackingUpdateJob
import eu.kanade.domain.track.anime.store.DelayedAnimeTrackingStore
import eu.kanade.tachiyomi.data.track.ExtraTrackLink
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.toTrack
import eu.kanade.tachiyomi.util.system.isOnline
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import logcat.LogPriority
import tachiyomi.core.common.util.lang.withNonCancellableContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.track.anime.interactor.GetAnimeTracks
import tachiyomi.domain.track.anime.interactor.InsertAnimeTrack

class TrackEpisode(
    private val getTracks: GetAnimeTracks,
    private val trackerManager: TrackerManager,
    private val insertTrack: InsertAnimeTrack,
    private val delayedTrackingStore: DelayedAnimeTrackingStore,
) {

    suspend fun await(context: Context, animeId: Long, episodeNumber: Double, setupJobOnFailure: Boolean = true) {
        withNonCancellableContext {
            val tracks = getTracks.await(animeId)

            // The table's own rows first, exactly as they were.
            if (tracks.isNotEmpty()) {
                tracks.mapNotNull { track ->
                    val service = trackerManager.get(track.trackerId)
                    if (service == null || !service.isLoggedIn || episodeNumber <= track.lastEpisodeSeen) {
                        return@mapNotNull null
                    }

                    async {
                        runCatching {
                            if (context.isOnline()) {
                                val updatedTrack = service.animeService.refresh(track.toDbTrack())
                                    .toDomainTrack(idRequired = true)!!
                                    .copy(lastEpisodeSeen = episodeNumber)
                                service.animeService.update(updatedTrack.toDbTrack(), true)
                                insertTrack.await(updatedTrack)
                                delayedTrackingStore.removeAnimeItem(track.id)
                            } else {
                                delayedTrackingStore.addAnime(track.id, episodeNumber)
                                if (setupJobOnFailure) {
                                    DelayedAnimeTrackingUpdateJob.setupTask(context)
                                }
                            }
                        }
                    }
                }
                    .awaitAll()
                    .mapNotNull { it.exceptionOrNull() }
                    .forEach { logcat(LogPriority.INFO, it) }
            }

            // Then the entries he linked beside those rows: each one is updated by its own entry id,
            // so a season linked as a second entry moves on its own and never on the row's number.
            // An entry further along the series counts from where the entries before it end: the
            // service's own row first, then the extra entries in the order he linked them.
            if (context.isOnline()) {
                val primaryTotals = tracks.associate { it.trackerId to it.totalEpisodes }
                val due = mutableListOf<Pair<ExtraTrackLink.Entry, Int>>()
                ExtraTrackLink.get(animeId).groupBy { it.trackerId }.forEach { (trackerId, entries) ->
                    // Where the service's own row ends. A row that states no total cannot place the
                    // entries after it, and a number guessed from it would be sent to the service as
                    // if it were right, so those entries wait rather than move on a wrong number.
                    val rowTotal = primaryTotals[trackerId]
                    if (rowTotal != null && rowTotal <= 0L) return@forEach
                    var offset = rowTotal ?: 0L
                    entries.forEach { entry ->
                        // The offset is a count of episodes and the number sent is an Int, so the
                        // subtraction is brought back to Int here instead of widening the pair.
                        val number = (episodeNumber.toInt() - offset).toInt()
                        // Never past the entry's own last episode: the service would reject it, and
                        // an entry that states no total takes what the series gives it.
                        val insideEntry = entry.totalEpisodes <= 0L || number <= entry.totalEpisodes
                        if (number >= 1 && insideEntry && episodeNumber > entry.lastEpisodeSeen) {
                            due += entry to number
                        }
                        offset += entry.totalEpisodes
                    }
                }

                due.mapNotNull { (entry, number) ->
                    val service = trackerManager.get(entry.trackerId)
                    if (service == null || !service.isLoggedIn) return@mapNotNull null

                    async {
                        runCatching {
                            // The entry is read from the service before it is written: its status,
                            // score and dates belong to the service, and an update sent from a track
                            // built here would put zeros over them. This is the same read the table's
                            // own row takes before it is moved.
                            val remote = service.animeService.refresh(entry.toTrack(animeId).toDbTrack())
                            if (remote.total_episodes > 0L && remote.total_episodes != entry.totalEpisodes) {
                                ExtraTrackLink.setTotal(animeId, entry, remote.total_episodes)
                            }
                            // A service already further along keeps its number; only a later episode
                            // moves the entry, so nothing is ever sent backwards.
                            if (number > remote.last_episode_seen) {
                                remote.last_episode_seen = number.toDouble()
                                service.animeService.update(remote, true)
                            }
                            // Kept only once the service took it, so the next episode still moves it
                            // forward if this one failed. The number stored is the app's own, so the
                            // comparison above stays on one scale.
                            ExtraTrackLink.setProgress(animeId, entry, episodeNumber)
                        }
                    }
                }
                    .awaitAll()
                    .mapNotNull { it.exceptionOrNull() }
                    .forEach { logcat(LogPriority.INFO, it) }
            }
        }
    }
}
