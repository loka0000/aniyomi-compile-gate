package eu.kanade.tachiyomi.data.download.anime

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
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combineTransform
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.download.service.DownloadPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * This worker is used to manage the downloader. The system can decide to stop the worker, in
 * which case the downloader is also stopped. It's also stopped while there's no network available.
 */
class AnimeDownloadJob(context: Context, workerParams: WorkerParameters) : CoroutineWorker(context, workerParams) {

    private val downloadManager: AnimeDownloadManager = Injekt.get()
    private val downloadPreferences: DownloadPreferences = Injekt.get()

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notification = applicationContext.notificationBuilder(Notifications.CHANNEL_DOWNLOADER_PROGRESS) {
            setContentTitle(applicationContext.getString(R.string.download_notifier_downloader_title))
            setSmallIcon(android.R.drawable.stat_sys_download)
        }.build()
        return ForegroundInfo(
            Notifications.ID_DOWNLOAD_EPISODE_PROGRESS,
            notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            },
        )
    }

    override suspend fun doWork(): Result {
        // This worker owns the downloader from its first line. A REPLACE replacement claims ownership
        // before the cancelled predecessor's teardown runs, so that teardown cannot stop a transfer the
        // replacement is now watching.
        synchronized(ownerLock) { owner = this }
        try {
            return runWork()
        } finally {
            // However this worker ends - the queue finished, WorkManager stopped it because the connection
            // went and its own CONNECTED constraint no longer held, REPLACE cancelled it, or it was killed
            // at its execution limit after setForegroundSafely() swallowed an IllegalStateException - the
            // downloader must not be left running with nothing watching it: no foreground card, the gate
            // unobserved, and the page's start button a no-op because startDownloads() returns early while
            // the downloader runs. Only the owner stops it, so a replacement's transfer is never killed
            // here, and the stop carries a reason: the world's pause, which resumes by itself, not his.
            // The claim and the stop are one step, under the same lock the successor claims with: either
            // the successor has already claimed - and this worker then stops nothing - or it claims after
            // this stop has finished and starts the downloader itself.
            synchronized(ownerLock) {
                if (owner === this) {
                    owner = null
                    if (downloadManager.isDownloaderActive) {
                        downloadManager.downloaderStop(
                            applicationContext.getString(R.string.download_notifier_download_paused),
                        )
                    }
                }
            }
        }
    }

    private suspend fun runWork(): Result {
        // This worker is the only thing that starts the downloader. Everything else - the queue page,
        // a new episode, the library update, a retry, a reorder - enqueues the worker and nothing more,
        // so the gate and the network are asked here and nowhere else.
        while (!isStopped) {
            // The first thing in the loop, before the gate or the network is read at all: both can stop
            // the downloader (scheduleMet's callback and checkNetworkState), and a worker that REPLACE
            // has just cancelled must not stop the one the replacement started - that leaves the rows
            // paused with no worker, the same hole reached through the stop path instead of the start.
            // A worker that is stopped or cancelled does nothing here: it neither starts nor stops.
            if (isStopped || !coroutineContext.isActive) {
                return Result.success()
            }
            // The charger and the night window are asked of both queues: a download scheduled for either
            // waits here instead of giving up, and starts by itself when the condition comes.
            if (!scheduleMet()) {
                setForegroundSafely()
                while (!isStopped && !scheduleMet()) {
                    delay(DownloadSchedule.RECHECK_MS)
                }
                if (isStopped) return Result.success()
                // The gate opened again: the next hold is a new one and is announced again.
                holdAnnounced = false
            }

            // Promoted before the downloader is started, not after: starting it launches the transfer, which
            // resolves a video and opens connections at once, and a promotion that then fails leaves bytes
            // written by a worker with no foreground service.
            // The transfer may only run behind a foreground card. setForegroundSafely swallows the
            // IllegalStateException, and the transfer then ran as an ordinary background worker with no
            // card at all - on Android 12+ in the background that is exactly what it does.
            if (!promoteToForeground()) {
                downloadManager.downloaderStop(
                    applicationContext.getString(R.string.download_notifier_download_paused),
                )
                return Result.failure()
            }

            var networkCheck = checkNetworkState(
                applicationContext.activeNetworkState(),
                downloadPreferences.downloadOnlyOverWifi().get(),
            )
            // start() answers false both when it cannot start and when the downloader is already running,
            // and the second is not a failure: a live worker that this one replaced left the transfer
            // going, so this run takes over the watch instead of asking for a retry - which left the queue
            // transferring with no worker and no foreground notification.
            var active = networkCheck &&
                (downloadManager.downloaderStart() || downloadManager.isDownloaderActive)

            if (!active) {
                // No connection but a queue waiting on it: ask to be run again rather than dropping it.
                // Rows are QUEUE, not PAUSED, at this point, so the check is about what is waiting, not
                // about what was paused. The platform's default backoff applies, so the queue can take a
                // while to come back; that is the documented cost of not holding a constraint that can
                // never be met on a metered Wi-Fi.
                return if (downloadManager.hasResumableDownloads) Result.retry() else Result.failure()
            }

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
                    // The gate is watched alongside the network: unplugging the charger mid-queue used to
                    // be noticed by nothing, and the remaining episodes downloaded on battery until the
                    // queue drained. scheduleMet stops the downloader itself when the gate closes.
                    while (!isStopped && downloadManager.isRunning && networkCheck && scheduleMet()) {
                        delay(QUEUE_RECHECK_MS)
                    }
                } finally {
                    networkWatcher.cancel()
                }
            }

            // The network going is not the end of the queue: those rows were paused, not failed, and
            // nothing else would ever bring them back - the downloader skips a pause it thinks is his.
            // A stop he asked for ends the work for good.
            if (!isStopped && networkWentDown && downloadManager.hasResumableDownloads) {
                // Asking WorkManager for another run is what makes the queue carry on by itself when the
                // connection returns; a stop he asked for ends the work for good.
                return Result.retry()
            }

            // The gate closing is not the end of the queue: wait for it here, in this run, instead of
            // returning and leaving the rows paused with nothing watching the charger.
            if (!isStopped && !scheduleMet() && downloadManager.hasResumableDownloads) {
                continue
            }

            return Result.success()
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
        // The warning is posted once per hold; the downloader is stopped whenever the gate is closed
        // and it is still running - the watch loop asks this every couple of seconds, so a gate that
        // closes mid-queue has to stop it, and a gate already closed has nothing left to stop.
        if (!holdAnnounced) {
            holdAnnounced = true
            stopIfOwner(why)
        } else if (downloadManager.isRunning) {
            stopIfOwner(why)
        }
    }

    /**
     * Promotes this worker to a foreground service, and says whether it worked.
     *
     * setForegroundSafely answers nothing, and a worker that goes on to run a transfer after a failed
     * promotion runs it with no card.
     */
    private suspend fun promoteToForeground(): Boolean = try {
        setForeground(getForegroundInfo())
        true
    } catch (e: IllegalStateException) {
        logcat(LogPriority.ERROR, e) { "Not allowed to set foreground job" }
        false
    }

    /**
     * Stops the downloader only while this worker still owns it: a cancelled worker's network or gate check
     * can run after a replacement has claimed ownership and started the downloader, and it must not stop
     * that one.
     */
    private fun stopIfOwner(reason: String?) {
        synchronized(ownerLock) {
            if (owner === this) {
                downloadManager.downloaderStop(reason)
            }
        }
    }

    private fun checkNetworkState(state: NetworkState, requireWifi: Boolean): Boolean {
        return if (state.isOnline) {
            val noWifi = requireWifi && !state.isWifi
            if (noWifi) {
                stopIfOwner(applicationContext.getString(R.string.download_notifier_text_only_wifi))
            }
            !noWifi
        } else {
            stopIfOwner(applicationContext.getString(R.string.download_notifier_no_network))
            false
        }
    }

    companion object {
        /**
         * The worker that currently owns the downloader. A replacement claims it at the start of its
         * doWork, before the cancelled predecessor's finally runs, so the predecessor's teardown can never
         * stop a transfer the replacement is watching.
         */
        private val ownerLock = Any()

        /** The worker that owns the downloader, guarded by [ownerLock]. */
        private var owner: Any? = null

        private const val TAG = "AnimeDownloader"

        /** How often the worker looks at whether the downloader is still going. */
        private const val QUEUE_RECHECK_MS = 1_000L

        /** Starts the worker that downloads the queue and keeps it in the foreground. */
        fun start(context: Context) {
            // CONNECTED, whatever the wifi-only rule says: UNMETERED is a meteredness constraint, not a
            // transport one, so on metered Wi-Fi (a hotel, an airport, a hotspot) the work would never run
            // at all, and on unmetered cellular it would run, be stopped by the wifi-only check and be
            // re-enqueued for ever. The rule itself is enforced in the worker, and the cost - a queue
            // waiting on the network can take up to the backoff interval to resume - is accepted.
            val request = OneTimeWorkRequestBuilder<AnimeDownloadJob>()
                .addTag(TAG)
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
