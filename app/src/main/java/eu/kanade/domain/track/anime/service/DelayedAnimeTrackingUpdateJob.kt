package eu.kanade.domain.track.anime.service

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkerParameters
import eu.kanade.domain.track.anime.interactor.TrackEpisode
import eu.kanade.domain.track.anime.model.toDbTrack
import eu.kanade.domain.track.anime.store.DelayedAnimeTrackingStore
import eu.kanade.tachiyomi.data.track.ExtraTrackLink
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.toTrack
import eu.kanade.tachiyomi.util.system.workManager
import logcat.LogPriority
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.track.anime.interactor.GetAnimeTracks
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toJavaDuration

class DelayedAnimeTrackingUpdateJob(private val context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        if (runAttemptCount > 3) {
            return Result.failure()
        }

        val getTracks = Injekt.get<GetAnimeTracks>()
        val getAnime = Injekt.get<GetAnime>()
        val trackerManager = Injekt.get<TrackerManager>()
        val trackEpisode = Injekt.get<TrackEpisode>()

        val delayedTrackingStore = Injekt.get<DelayedAnimeTrackingStore>()

        withIOContext {
            // Only this queue's own file is read, and only keys this build wrote: a plain row id in
            // the file it used to share with the manga queue is a chapter as often as it is an
            // episode, and the two sequences both start at 1, so there is no rule that could tell
            // them apart - one lost number beats one wrong number on a list he has kept for years.
            delayedTrackingStore.getAnimeItems().forEach { item ->
                val track = getTracks.await(item.animeId).firstOrNull { it.trackerId == item.trackerId }
                if (track != null) {
                    if (track.lastEpisodeSeen < item.lastEpisodeSeen) {
                        logcat(LogPriority.DEBUG) {
                            "Updating delayed track item: ${item.animeId}, last episode read: ${item.lastEpisodeSeen}"
                        }
                    }
                    // Replayed even when the row is already at this number. TrackEpisode is what
                    // carries the number to the entries linked beside the row, and this item was
                    // queued because one of them was behind: removing it on the row alone left that
                    // entry where it was for ever. The row itself is skipped inside by its own
                    // «episodeNumber <= lastEpisodeSeen» guard, so nothing is ever sent backwards.
                    trackEpisode.await(context, item.animeId, item.lastEpisodeSeen, setupJobOnFailure = false)
                    val after = getTracks.await(item.animeId).firstOrNull { it.trackerId == item.trackerId }
                    val rowSettled = after == null || after.lastEpisodeSeen >= item.lastEpisodeSeen
                    // The same test the entries' own branch below uses: nothing of his is behind.
                    val entriesSettled = ExtraTrackLink.get(item.animeId)
                        .none { item.lastEpisodeSeen > it.lastEpisodeSeen }
                    if (rowSettled && entriesSettled) {
                        delayedTrackingStore.removeAnimeRow(item.animeId, item.trackerId)
                    } else {
                        // One attempt counted against it, and the store gives up on it after a few -
                        // the same bound the entries have. Without it a row that never resolves was
                        // read again on every enqueue for ever.
                        delayedTrackingStore.failAnimeRow(item.animeId, item.trackerId)
                    }
                } else if (updateByRemoteId(item, trackerManager)) {
                    delayedTrackingStore.removeAnimeRow(item.animeId, item.trackerId)
                } else {
                    delayedTrackingStore.failAnimeRow(item.animeId, item.trackerId)
                }
            }

            // The episodes queued for the entries linked beside the rows, for series that have no row
            // at all. Each one is replayed through the same update, and dropped the moment nothing
            // can ever take it, so the queue cannot grow with numbers nobody will consume.
            delayedTrackingStore.getExtraAnimeItems().forEach { item ->
                // The series is gone: there is nothing to send the number to, and the entries he
                // linked went with it. Dropped rather than left behind or retried for ever.
                if (getAnime.await(item.animeId) == null) {
                    logcat(LogPriority.DEBUG) { "Dropping queued track entry, series gone: ${item.animeId}" }
                    delayedTrackingStore.removeAnimeExtra(item.animeId)
                    return@forEach
                }
                val entries = ExtraTrackLink.get(item.animeId)
                // He unlinked every entry, or every service holding one is logged out: no replay will
                // ever take this number, so retrying it is only noise.
                if (entries.isEmpty() || entries.none { trackerManager.get(it.trackerId)?.isLoggedIn == true }) {
                    logcat(LogPriority.DEBUG) { "Dropping queued track entry, no link left: ${item.animeId}" }
                    delayedTrackingStore.removeAnimeExtra(item.animeId)
                    return@forEach
                }
                trackEpisode.await(
                    context,
                    item.animeId,
                    item.lastEpisodeSeen,
                    setupJobOnFailure = false,
                )
                // Gone from the queue only once an entry took it; otherwise one attempt is counted
                // against it, and the store gives up on it after a few.
                val stillBehind = ExtraTrackLink.get(item.animeId).any { item.lastEpisodeSeen > it.lastEpisodeSeen }
                if (stillBehind) {
                    delayedTrackingStore.failAnimeExtra(item.animeId)
                } else {
                    delayedTrackingStore.removeAnimeExtra(item.animeId)
                }
            }
        }

        return if (
            delayedTrackingStore.getAnimeItems().isEmpty() &&
            delayedTrackingStore.getExtraAnimeItems().isEmpty()
        ) {
            Result.success()
        } else {
            Result.retry()
        }
    }

    /**
     * Writes a queued number straight to the service, for a row that no longer exists.
     *
     * The remote id was kept with the number when it was queued, so the entry can still be found on
     * the service even though the row it came from is gone. The entry is read before it is written,
     * the same way every other update is, so its status and score are not replaced with zeros.
     *
     * @return true when there is nothing left to retry: written, or nothing that could ever take it.
     */
    private suspend fun updateByRemoteId(
        item: DelayedAnimeTrackingStore.DelayedAnimeTrackingItem,
        trackerManager: TrackerManager,
    ): Boolean {
        val service = trackerManager.get(item.trackerId) ?: return true
        if (!service.isLoggedIn) return false
        if (item.remoteId <= 0L) return true
        return runCatching {
            val entry = ExtraTrackLink.Entry(
                trackerId = item.trackerId,
                remoteId = item.remoteId,
                totalEpisodes = 0L,
                lastEpisodeSeen = 0.0,
                title = "",
            )
            val remote = service.animeService.refresh(entry.toTrack(item.animeId).toDbTrack())
            if (item.lastEpisodeSeen > remote.last_episode_seen) {
                remote.last_episode_seen = item.lastEpisodeSeen
                service.animeService.update(remote, true)
            }
        }.onFailure {
            logcat(LogPriority.INFO, it) { "Could not write a queued track item to its service" }
        }.isSuccess
    }

    companion object {
        private const val TAG = "DelayedAnimeTrackingUpdate"

        fun setupTask(context: Context) {
            val constraints = Constraints(
                requiredNetworkType = NetworkType.CONNECTED,
            )

            val request = OneTimeWorkRequestBuilder<DelayedAnimeTrackingUpdateJob>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5.minutes.toJavaDuration())
                .addTag(TAG)
                .build()

            context.workManager.enqueueUniqueWork(TAG, ExistingWorkPolicy.REPLACE, request)
        }
    }
}
