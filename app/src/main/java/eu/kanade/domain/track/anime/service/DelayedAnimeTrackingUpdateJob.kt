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
import eu.kanade.domain.track.anime.store.DelayedAnimeTrackingStore
import eu.kanade.tachiyomi.data.track.ExtraTrackLink
import eu.kanade.tachiyomi.data.track.TrackerManager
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
            delayedTrackingStore.getAnimeItems()
                .mapNotNull {
                    val track = getTracks.awaitOne(it.trackId)
                    if (track == null) {
                        delayedTrackingStore.removeAnimeItem(it.trackId)
                    }
                    track?.copy(lastEpisodeSeen = it.lastEpisodeSeen.toDouble())
                }
                .forEach { animeTrack ->
                    logcat(LogPriority.DEBUG) {
                        "Updating delayed track item: ${animeTrack.animeId}" +
                            ", last chapter read: ${animeTrack.lastEpisodeSeen}"
                    }
                    trackEpisode.await(
                        context,
                        animeTrack.animeId,
                        animeTrack.lastEpisodeSeen,
                        setupJobOnFailure = false,
                    )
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
