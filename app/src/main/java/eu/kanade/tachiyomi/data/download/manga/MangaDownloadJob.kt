package eu.kanade.tachiyomi.data.download.manga

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.lifecycle.asFlow
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.download.DownloadSchedule
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.NetworkState
import eu.kanade.tachiyomi.util.system.activeNetworkState
import eu.kanade.tachiyomi.util.system.networkStateFlow
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combineTransform
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import tachiyomi.domain.download.service.DownloadPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * This worker is used to manage the downloader. The system can decide to stop the worker, in
 * which case the downloader is also stopped. It's also stopped while there's no network available.
 */
class MangaDownloadJob(context: Context, workerParams: WorkerParameters) : CoroutineWorker(context, workerParams) {

    private val downloadManager: MangaDownloadManager = Injekt.get()
    private val downloadPreferences: DownloadPreferences = Injekt.get()

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notification = applicationContext.notificationBuilder(Notifications.CHANNEL_DOWNLOADER_PROGRESS) {
            setContentTitle(applicationContext.getString(R.string.download_notifier_downloader_title))
            setSmallIcon(android.R.drawable.stat_sys_download)
        }.build()
        return ForegroundInfo(
            Notifications.ID_DOWNLOAD_CHAPTER_PROGRESS,
            notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            },
        )
    }

    override suspend fun doWork(): Result {
        // The charger and the night window are asked of both queues: a download scheduled for either
        // waits here instead of giving up, and starts by itself when the condition comes.
        if (!scheduleMet()) {
            setForegroundSafely()
            while (!isStopped && !scheduleMet()) {
                delay(DownloadSchedule.RECHECK_MS)
            }
            if (isStopped) return Result.success()
        }

        var networkCheck = checkNetworkState(
            applicationContext.activeNetworkState(),
            downloadPreferences.downloadOnlyOverWifi().get(),
        )
        var active = networkCheck && downloadManager.downloaderStart()

        if (!active) {
            // Offline, or the downloader would not start: the rows are QUEUE, so this is work that
            // is waiting rather than work that failed. Asking to be run again is what makes it pick
            // up when the connection comes back; failure marked it dead with nothing to retry.
            return if (downloadManager.hasResumableDownloads) Result.retry() else Result.failure()
        }

        setForegroundSafely()

        // The queue is watched here, and this scope ends with it. The collector used to be launched
        // with launchIn(this) and never cancelled, so the scope waited on a flow that never
        // completes: everything below it - the loop, the retry - was unreachable, and the worker
        // stayed RUNNING for ever with its notification after the network went.
        // Sticky: the loop can exit in the same second the connection came back, and reading the
        // live flag then said «nothing happened» - rows paused by a wifi-to-mobile handover were
        // left with no worker at all.
        var networkWentDown = false
        coroutineScope {
            val networkWatcher = launch {
                combineTransform(
                    applicationContext.networkStateFlow(),
                    downloadPreferences.downloadOnlyOverWifi().changes(),
                    transform = { a, b -> emit(checkNetworkState(a, b)) },
                )
                    .collect {
                        if (!it) networkWentDown = true
                        networkCheck = it
                    }
            }
            try {
                while (!isStopped && downloadManager.isRunning && networkCheck) {
                    delay(QUEUE_RECHECK_MS)
                }
            } finally {
                networkWatcher.cancel()
            }
        }

        // The network going is not the end of the queue: those rows were paused, not failed, and
        // nothing else would ever bring them back - the downloader skips a pause it thinks is his.
        // Asking WorkManager for another run is what makes the queue carry on by itself when the
        // connection returns. A stop he asked for ends the work for good.
        if (!isStopped && networkWentDown && downloadManager.hasResumableDownloads) {
            return Result.retry()
        }

        return Result.success()
    }

    /** Set the first time the schedule holds the queue, so the warning is posted once. */
    private var holdAnnounced = false

    /** Whether the charger and the night window, when asked for, allow a download right now. */
    private fun scheduleMet(): Boolean = DownloadSchedule.met(
        applicationContext,
        downloadPreferences,
    ) { why ->
        // The gate is asked once a minute while the queue waits, and telling the downloader to stop
        // on every poll re-posted the same warning all night and rewrote the store each time. The
        // first hold is announced; after it the queue is already stopped and says so.
        if (!holdAnnounced) {
            holdAnnounced = true
            downloadManager.downloaderStop(why)
        }
    }

    private fun checkNetworkState(state: NetworkState, requireWifi: Boolean): Boolean {
        return if (state.isOnline) {
            val noWifi = requireWifi && !state.isWifi
            if (noWifi) {
                downloadManager.downloaderStop(
                    applicationContext.getString(R.string.download_notifier_text_only_wifi),
                )
            }
            !noWifi
        } else {
            downloadManager.downloaderStop(applicationContext.getString(R.string.download_notifier_no_network))
            false
        }
    }

    companion object {
        private const val TAG = "MangaDownloader"

        /** How often the loop above asks whether the queue is still worth holding the worker for. */
        private const val QUEUE_RECHECK_MS = 2_000L

        fun start(context: Context) {
            val request = OneTimeWorkRequestBuilder<MangaDownloadJob>()
                .addTag(TAG)
                // A queue waiting for the connection is handed back the moment there is one, instead
                // of on WorkManager's retry backoff - thirty seconds doubling to a five hour cap,
                // which let a queue paused overnight resume hours after the network came back.
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(TAG, ExistingWorkPolicy.REPLACE, request)
        }

        fun stop(context: Context) {
            WorkManager.getInstance(context)
                .cancelUniqueWork(TAG)
        }

        fun isRunning(context: Context): Boolean {
            return WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork(TAG)
                .get()
                .let { list -> list.count { it.state == WorkInfo.State.RUNNING } == 1 }
        }

        fun isRunningFlow(context: Context): Flow<Boolean> {
            return WorkManager.getInstance(context)
                .getWorkInfosForUniqueWorkLiveData(TAG)
                .asFlow()
                .map { list -> list.count { it.state == WorkInfo.State.RUNNING } == 1 }
        }
    }
}
