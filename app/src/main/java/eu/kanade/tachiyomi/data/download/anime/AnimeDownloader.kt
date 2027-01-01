package eu.kanade.tachiyomi.data.download.anime

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.net.toUri
import aniyomi.core.common.torrent.TorrentPreferences
import aniyomi.core.common.torrent.TorrentServerApi
import aniyomi.core.common.torrent.TorrentServerUtils
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.Level
import com.arthenica.ffmpegkit.LogCallback
import com.arthenica.ffmpegkit.LogRedirectionStrategy
import com.arthenica.ffmpegkit.StatisticsCallback
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.UnmeteredSource
import eu.kanade.tachiyomi.animesource.model.HttpServer
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.ui.player.declaredMimeType
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.download.DownloadFailure
import eu.kanade.tachiyomi.data.download.DownloadSchedule
import eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload
import eu.kanade.tachiyomi.data.library.anime.AnimeLibraryUpdateNotifier
import eu.kanade.tachiyomi.data.notification.NotificationHandler
import eu.kanade.tachiyomi.data.player.service.HttpServerService
import eu.kanade.tachiyomi.data.subtitle.ArabicSubtitles
import eu.kanade.tachiyomi.data.torrent.service.TorrentServerService
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.inSavedOrder
import eu.kanade.tachiyomi.ui.player.loader.EpisodeLoader
import eu.kanade.tachiyomi.ui.player.loader.HosterLoader
import eu.kanade.tachiyomi.ui.player.settings.OrderNetwork
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.ui.player.settings.SubtitlePreferences
import eu.kanade.tachiyomi.ui.player.settings.Visibility
import eu.kanade.tachiyomi.util.storage.DiskUtil
import eu.kanade.tachiyomi.util.storage.toFFmpegString
import eu.kanade.tachiyomi.util.system.copyToClipboard
import eu.kanade.tachiyomi.util.system.isOnline
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import okhttp3.Headers
import okhttp3.OkHttpClient
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.storage.extension
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * This class is the one in charge of downloading episodes.
 *
 * Its queue contains the list of episodes to download. In order to download them, the downloader
 * subscription must be running and the list of episodes must be sent to them by [downloaderJob].
 *
 * The queue manipulation must be done in one thread to avoid unexpected behavior, but it's safe to
 * read it from multiple threads. The manga side restores on IO, so this is a stated invariant rather
 * than a guarantee about which thread it is.
 */
class AnimeDownloader(
    private val context: Context,
    private val provider: AnimeDownloadProvider,
    private val cache: AnimeDownloadCache,
    private val sourceManager: AnimeSourceManager = Injekt.get(),
    private val torrentServerApi: TorrentServerApi = Injekt.get(),
    private val torrentServerUtils: TorrentServerUtils = Injekt.get(),
    private val torrentPreferences: TorrentPreferences = Injekt.get(),
    private val downloadPreferences: DownloadPreferences = Injekt.get(),
) {
    /**
     * Store for persisting downloads across restarts.
     */
    private val store = AnimeDownloadStore(context)

    /** Whether the store still holds rows, including ones this launch could not resolve. */
    val hasStoredRows: Boolean
        get() = store.hasEntries()

    /** How many rows the store holds, including ones this launch could not resolve, as a flow. */
    val storedRowCount: StateFlow<Int> = store.count

    /**
     * Whether the store is still restoring. Rows may be about to appear, so the queue page must not
     * claim an empty store while this is true: the restore waits up to thirty seconds for the source
     * map, and at a cold start the page could otherwise say «their source is not installed» and offer
     * to clear rows that were on their way in.
     */
    private val _restoring = MutableStateFlow(true)
    val restoring: StateFlow<Boolean> = _restoring.asStateFlow()

    /**
     * Bumped whenever work is queued. A stop that was decided before a new row arrived must not cancel the
     * worker that row enqueued, or the row sits QUEUE with nothing running it until the app restarts.
     */
    @Volatile
    private var workEpoch = 0L

    /** Makes «no work arrived» and «cancel the worker» one step. */
    private val workerLock = Any()

    /**
     * Enqueues the worker, bumping the work epoch first.
     *
     * Every path that puts a row in the queue goes through here: the restore, the library update's
     * enqueue, the reorder, and the manager's start. Bumping the epoch only in queueEpisodes/resume/retry
     * meant a stop decided before a reorder, a start-now or a cancel-and-restart still matched the epoch at
     * the end of its own work and cancelled the worker that row had just enqueued - the row then sat QUEUE
     * with nothing running it until the app restarted.
     */
    fun enqueueWorker() {
        // Under the same lock as the compare-and-stop at the end of stop(): without it the epoch could be
        // bumped between that comparison and the cancel, and the worker the bump had just enqueued was
        // cancelled with nothing left to enqueue another.
        synchronized(workerLock) {
            workEpoch++
            AnimeDownloadJob.start(context)
        }
    }

    /** Serialises emptying the queue with adding to it, so a row cannot land between the two halves. */
    private val queueLock = Any()

    /**
     * Set by [clearQueue] as its first statement, before it cancels anything or touches the queue.
     *
     * The init coroutine reads it twice: once after [store.restore] returns, where it decides whether the
     * restored rows are added at all, and once after they are added, where a clear that landed between the
     * two reads is honoured by taking just those rows back out. A clear that begins before the first read
     * wins whatever the restore saw in the store, because the flag only moves in one direction during that
     * window; a clear that begins after the second read is an ordinary clear and needs nothing from here.
     * It is reset when it is consumed, so it cannot affect a later clear.
     */
    @Volatile
    private var clearedDuringRestore = false

    /**
     * Queue where active downloads are kept.
     */
    private val _queueState = MutableStateFlow<List<AnimeDownload>>(emptyList())
    val queueState = _queueState.asStateFlow()

    /**
     * Bumped whenever a download is paused or resumed by hand.
     *
     * The queue's own list does not change when one download's state does, and the scheduler below
     * only looks again when the list it watches changes: without this a pause was not noticed until
     * the next episode was added, and a resume never happened at all.
     */
    private val queueRevision = MutableStateFlow(0L)

    /**
     * A value that changes whenever the queue has to be looked at again.
     *
     * Rows change their status in place, and a list holding the same instances compares equal to the one
     * before it, so MutableStateFlow does not emit for a status change: a flow derived from the list
     * alone is fresh when it is subscribed and frozen afterwards. This counter is what a derived flow
     * watches beside the list.
     */
    val revision: StateFlow<Long> = queueRevision.asStateFlow()

    /**
     * Keeps what a download has already fetched, so it can carry on instead of starting over.
     */
    private val partials by lazy { PartialDownloadStore(context) }

    /**
     * Notifier for the downloader state and progress.
     */
    private val notifier by lazy { AnimeDownloadNotifier(context) }

    /**
     * Coroutine scope used for download job scheduling
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Jobs that have been launched and have not finished, oldest first. The oldest owns the queue and the
     * <name>_tmp folder: it can be inside a blocking write that is not a cancellation point, and a job
     * created to follow it joins it instead of writing beside it. A list rather than one reference: a
     * second pause cancelled the follower - which was only suspended in join() - and dropped the writer
     * from the reference while it was still writing.
     */
    private val liveDownloaderJobs = mutableListOf<Job>()

    /** Guards [liveDownloaderJobs]. Launching is a check-then-act and two starts can land together. */
    private val launchLock = Any()

    /**
     * Preference for user's choice of external downloader
     */
    private val preferences: DownloadPreferences by injectLazy()

    /**
     * Whether the downloader is running.
     */
    val isRunning: Boolean
        // A job that has been asked to stop is not running any more as far as the caller is concerned,
        // but it may still be alive inside a blocking write: the launch below waits for it rather than
        // writing the same rows beside it. The lock makes the read see a complete list.
        get() = synchronized(launchLock) { liveDownloaderJobs.any { it.isActive && !it.isCancelled } }

    init {
        scope.launch {
            try {
                val episodes = async { store.restore() }
                // A row whose episode is already on disk is not work. The process can die between the folder
                // rename and the store removal, and the next start then fetched the whole episode again and
                // failed the rename because the target folder was there, leaving an episode that is on disk
                // marked ERROR. Those rows are finished: they leave the store and do not enter the queue.
                val (alreadyOnDisk, restored) = episodes.await().partition { row ->
                    provider.findEpisodeDir(
                        row.episode.name,
                        row.episode.scanlator,
                        row.anime.title,
                        row.source,
                    ) != null
                }
                alreadyOnDisk.forEach { store.remove(it) }
                // A «Clear» that began while the restore was blocked owns the queue: drop the rows rather than
                // putting them back, in memory and on disk.
                if (clearedDuringRestore) {
                    clearedDuringRestore = false
                } else {
                    addAllToQueue(restored)
                    // Read again after the add: a clear that landed between the read above and this add is
                    // honoured here, by taking those rows back out of the queue in memory and of the file. A
                    // clear that begins after this read is an ordinary clear and works as it always does.
                    if (clearedDuringRestore) {
                        clearedDuringRestore = false
                        // Only the rows this restore produced. «Clear» has already cancelled the jobs, cleared
                        // the partials and dismissed the progress card by the time it reached the store, and it
                        // finishes its own work; emptying the whole queue here would also delete rows another
                        // path added in the same window - a library update's new episodes, for one.
                        val restoredIds = restored.mapTo(mutableSetOf()) { it.episode.id }
                        store.removeAll(restored)
                        _queueState.update { queue -> queue.filterNot { it.episode.id in restoredIds } }
                    }
                }
                // The count is published here, once the rows are in the queue, and not at the end of
                // restore(): the app bar offers «cancel all» from that count, and it must not offer it for
                // rows the page is still calling «no downloads».
                store.refreshCount()
                // The manga queue learned this the hard way: a queue that survives a restart and then does
                // not carry on reads as broken. The worker checks the wifi-only rule and the schedule gate
                // itself, so this only has to ask.
                val runnable = queueState.value.any {
                    it.status == AnimeDownload.State.QUEUE ||
                        (it.status == AnimeDownload.State.PAUSED && !it.pausedByUser)
                }
                // Enqueuing while a worker is live cancels it (REPLACE) and the replacement exits at once.
                if (runnable && !isRunning) enqueueWorker()
            } finally {
                // A restore that throws - it does nested database awaits - must not leave the page saying
                // «no downloads» for the life of the process. The count is republished here as well as on
                // the success path: it was only published after restore() returned, so a throw left it at
                // zero while the file still held rows - the page then offered no «cancel all» and explained
                // an empty list over a queue that was there.
                _restoring.value = false
                store.refreshCount()
            }
        }
    }

    /**
     * Starts the downloader. It doesn't do anything if it's already running or there isn't anything
     * to download.
     *
     * @return true if the downloader is started, false otherwise.
     */
    fun start(): Boolean {
        if (isRunning || queueState.value.isEmpty()) {
            return false
        }

        // The charger and night gate is enforced in the worker, but the worker is not the only way in:
        // retryDownloads and startDownloadNow reach this directly while the worker sits in its gate.
        // A closed gate here says no without stopping anything - the worker stays where it is and does
        // its own recheck, which is what carries the queue on when the condition comes back.
        if (!DownloadSchedule.met(context, downloadPreferences) { _ -> }) {
            return false
        }

        // A row the downloader gave up on is an error, not a pause, and starting everything again is
        // not the way back for it: it would fail the same way. That is what the failed flag on stop()
        // is for. A row paused by hand is not this call's either: a drag, a cancel or a start-now
        // somewhere else used to resume it, because everything here ran start(). It waits for its own
        // button or for «resume all», which is [resumeAll].
        val pending = queueState.value.filter {
            it.status != AnimeDownload.State.DOWNLOADED &&
                it.status != AnimeDownload.State.ERROR &&
                // A pause he made stays; one the network or the schedule made carries on by itself
                // the next time anything starts the downloader, which is what the reconnect does.
                (it.status != AnimeDownload.State.PAUSED || !it.pausedByUser)
        }
        pending.forEach {
            if (it.status != AnimeDownload.State.QUEUE) it.status = AnimeDownload.State.QUEUE
            it.pausedByUser = false
        }
        // The rows this start queued are written down, or they come back in their old state the next
        // time the app starts. The job is launched only when there is something to run: a queue whose
        // only row is ERROR used to create one, the worker promoted itself to foreground and exited at
        // once, and a «downloading» card appeared and vanished.
        if (pending.isNotEmpty()) {
            store.update(pending)
            launchDownloaderJob()
        }

        return pending.isNotEmpty()
    }

    /**
     * Carries on with every row he paused: «resume all» and nothing else.
     *
     * Kept apart from [start] so that a pause is only undone by the button that says so.
     */
    fun resumeAll() {
        val paused = queueState.value.filter { it.status == AnimeDownload.State.PAUSED }
        if (paused.isEmpty()) return
        paused.forEach {
            it.status = AnimeDownload.State.QUEUE
            it.pausedByUser = false
        }
        // These rows can start a worker, so a stop decided before this must not cancel it.
        workEpoch++
        store.update(paused)
        // A running downloader looks at the queue through queueRevision: without this bump the rows
        // went back to QUEUE and nothing picked them up until some other change to the queue.
        //
        // Starting the downloader here was wrong: start() launches downloaderJob directly, so
        // downloader.isRunning was already true when AnimeDownloadManager.startDownloads() ran, it
        // returned at its first line, and AnimeDownloadJob.start() - the foreground worker with the
        // network watchdog - was never reached. The caller starts the worker; this only moves rows.
        if (isRunning) queueRevision.update { it + 1 }
    }

    /**
     * Stops the downloader.
     */
    fun stop(
        reason: String? = null,
        failed: Boolean = false,
        failedDownload: AnimeDownload? = null,
        hisOwn: Boolean = false,
    ) {
        val epochAtStop = workEpoch
        cancelDownloaderJob()
        // Who asked decides how the row reads. The network going, his own stop and the schedule's
        // gate leave the bytes good, so those are pauses; losing the network used to turn every row
        // red, which reads as "these files are broken". A stop the downloader gave up on is an
        // error, because resuming would fail the same way and the row has to say so.
        // «Stop all» has to stop what is waiting as well, not only what is transferring: rows left
        // QUEUE went on downloading at the next start trigger, which is not what the button says.
        // ...and it is not «stop all» either: only the transfer that threw is marked, and the rows
        // still waiting keep waiting. The reason == null branch was widened for the pause button and
        // took this path with it, so a card taken out or a revoked folder grant reddened every row.
        val toStop = when {
            failed && failedDownload != null -> listOf(AnimeDownload.State.DOWNLOADING)
            failed -> listOf(AnimeDownload.State.DOWNLOADING)
            // «Stop all», and only «stop all», takes the rows the world paused with it: a gate or network
            // stop leaves them PAUSED with pausedByUser = false, and his stop has to make them his, or the
            // next start trigger re-queues them and his stop does not stick.
            hisOwn -> listOf(
                AnimeDownload.State.DOWNLOADING,
                AnimeDownload.State.QUEUE,
                AnimeDownload.State.PAUSED,
            )
            // Every other stop with no reason is the app's own - the end of a run, a cancel, a clear - and
            // it leaves what is merely waiting alone: a row queued a moment ago must not come out of it as
            // a pause of his, which survived a restart and which only that row's button could lift.
            else -> listOf(AnimeDownload.State.DOWNLOADING)
        }
        // A failed transfer is not alone: the worker that threw was one of the rows this stop cancels, and
        // the rows transferring or waiting behind it are cancelled with it. Marking only the one row left the
        // others DOWNLOADING in memory with nothing running them - a spinner that never moves, and a row the
        // page will not resume - while the notification said the queue had stopped.
        val changed = queueState.value
            .filter {
                if (failed && failedDownload != null) {
                    it === failedDownload ||
                        it.status == AnimeDownload.State.DOWNLOADING ||
                        it.status == AnimeDownload.State.QUEUE
                } else {
                    it.status in toStop
                }
            }
            .onEach {
                // The row that threw is the error; the rows it took down with it are a pause, because
                // nothing is wrong with them and the next start has to be able to carry them on.
                it.status = if (failed && it === failedDownload) {
                    AnimeDownload.State.ERROR
                } else {
                    AnimeDownload.State.PAUSED
                }
            }
            // A failed row is written down too. Filtering to PAUSED kept the red row in memory
            // only, so an episode that failed mid-transfer came back QUEUE after a restart and was
            // retried from the start. Only a pause is his own; an error is the downloader's.
            .filter { it.status == AnimeDownload.State.PAUSED || it.status == AnimeDownload.State.ERROR }
            // A stop with a reason is the world's: the network went, the wifi-only rule, or the
            // schedule's gate. Those rows carry on by themselves when the condition comes back. A
            // stop with no reason is his own pause-all, and stays.
            .onEach { it.pausedByUser = it.status == AnimeDownload.State.PAUSED && hisOwn }
        // Written down where the rows are, the same way a pause from the row itself is: a stop that
        // only lived in memory came back queued after a restart while the page still offered
        // "resume all", and the next start - including the one when the player closes - ran it.
        if (changed.isNotEmpty()) store.update(changed)
        // The revision, not a republished list: the rows above were changed in place, and a new list of
        // the same instances compares equal to the old one - MutableStateFlow conflates it and nothing
        // re-reads the statuses. That is why pressing «Stop» on the queue page made its own Stop/Continue
        // control vanish: the row was PAUSED and every derived flow still held the list it read first.
        if (changed.isNotEmpty()) queueRevision.update { it + 1 }

        if (reason != null) {
            notifier.onWarning(reason)
            return
        }

        // The caller has already shown the error that ended this download, and a "paused" or
        // "finished" notification on top of it says the opposite of what the row now says.
        if (failed) return

        if (queueState.value.isNotEmpty()) {
            notifier.onPaused()
        } else {
            notifier.onComplete()
        }

        // Only if nothing was queued while this stop was being decided: a row that arrived in that window
        // has already asked for a worker, and cancelling it would leave the row QUEUE with nothing running.
        synchronized(workerLock) {
            if (workEpoch == epochAtStop) {
                AnimeDownloadJob.stop(context)
            }
        }
    }

    /**
     * Pauses these downloads where they are.
     *
     * They keep their place in the queue and the bytes already written, and nothing else in the
     * queue is disturbed: the scheduler stops the job of a download it no longer sees as active.
     */
    fun pause(downloads: List<AnimeDownload>) {
        if (downloads.isEmpty()) return
        // Only the rows this call actually moved. A row the network or the schedule paused is already
        // PAUSED, and marking it as his pause here kept it stopped when the connection came back: the
        // series page's button was composed while the row was still downloading, and the tap landed
        // before recomposition flipped it to RESUME.
        val moved = downloads
            .filter {
                it.status == AnimeDownload.State.DOWNLOADING ||
                    it.status == AnimeDownload.State.QUEUE
            }
            .onEach { it.status = AnimeDownload.State.PAUSED }
        // Written down where the row already sits, so the pause outlives the app being closed
        // without moving it to the end of the queue.
        moved.forEach { it.pausedByUser = true }
        store.update(moved)
        queueRevision.update { it + 1 }
    }

    /**
     * Puts downloads the downloader gave up on back in the queue.
     *
     * A row in ERROR is not a pause: start() skips it on purpose, pause and resume do not touch it,
     * and the row's own button is hidden for it - so an episode that failed once could only be tried
     * again by finding it on its series page. What was already fetched stays on disk; the transfer
     * starts again from there.
     */
    fun retry(downloads: List<AnimeDownload>) {
        val failed = downloads.filter { it.status == AnimeDownload.State.ERROR }
        if (failed.isEmpty()) return
        failed.forEach { it.status = AnimeDownload.State.QUEUE }
        // A row that can start a worker: a stop decided before this must not cancel the one it needs.
        workEpoch++
        // Written down as queued, or the row comes back in ERROR the next time the app starts.
        store.update(failed)
        // Same rule as resumeAll: the caller starts the worker, this only moves the rows. Starting
        // the job here left AnimeDownloadJob - the foreground service - unstarted.
        if (isRunning) queueRevision.update { it + 1 }
    }

    /** Carries on with downloads that were paused by hand, from what is already on disk. */
    fun resume(downloads: List<AnimeDownload>) {
        val resumed = downloads.filter { it.status == AnimeDownload.State.PAUSED }
        if (resumed.isEmpty()) return
        resumed.forEach {
            it.status = AnimeDownload.State.QUEUE
            it.pausedByUser = false
        }
        // A row that can start a worker: a stop decided before this must not cancel the one it needs.
        workEpoch++
        // Written down as resumed, or it would come back paused the next time the app starts.
        store.update(resumed)
        // The caller starts the worker, as for resumeAll and retry: starting the job here left
        // AnimeDownloadJob unstarted, so a row resumed from its own button ran with no foreground
        // service, no notification and no watchdog, and the page's button still said «Continue».
        if (isRunning) queueRevision.update { it + 1 }
    }

    /**
     * Pauses the downloader
     */
    fun pause() {
        cancelDownloaderJob()
        val requeued = queueState.value
            .filter { it.status == AnimeDownload.State.DOWNLOADING }
            .onEach { it.status = AnimeDownload.State.QUEUE }
        // Written down like the manga side does: a pause that only lived in memory came back as the
        // old state after a restart.
        if (requeued.isNotEmpty()) {
            store.update(requeued)
            // The revision too, as every other in-place mutation does: the rows moved from DOWNLOADING
            // to QUEUE, and a flow that derives from the list alone does not see it - so a page whose
            // «Continue» depends on there being a QUEUE row kept saying there was nothing to continue
            // while the queue held one with no worker behind it.
            queueRevision.update { it + 1 }
        }
    }

    /**
     * Removes everything from the queue.
     */
    fun clearQueue() {
        // First, before cancelling jobs or touching the queue: a restore that is still running must not put
        // these rows back after the clear has emptied everything.
        clearedDuringRestore = true
        val liveJobs = synchronized(launchLock) { liveDownloaderJobs.toList() }
        // The rows this clear is about, named before the queue is emptied: a download started after the
        // clear is not one of them, and clearing the whole partials root would delete its bytes while it is
        // still writing them.
        val clearedRows = queueState.value
        // One step, under the lock adding takes as well: a row queued between emptying the queue and
        // emptying the file survived in memory, downloaded, and was gone at the next restart.
        synchronized(queueLock) {
            cancelDownloaderJob()

            internalClearQueue(emptyList())
            // «Clear queue» is the one that really means everything goes.
            store.clear()
        }
        notifier.dismissProgress()
        // Off the caller's thread, and after the transfers have actually stopped: a few hundred megabytes of
        // partials is a long delete for the main thread - the notification receiver risks its ten second
        // window and the queue page freezes - and a transfer inside copyTo can re-create its own directory
        // after the delete, leaving bytes nothing removes until the next clear.
        scope.launch(Dispatchers.IO) {
            liveJobs.forEach { it.join() }
            // Only the rows that are still gone: a row added again during the wait has a fresh transfer
            // writing into the same partial directory, and clearing it under that transfer is the same
            // failure the per-row path guards against.
            clearedRows
                .map { it.episode.id.toString() }
                .filter { id -> queueState.value.none { it.episode.id.toString() == id } }
                .forEach { partials.clear(it) }
        }
    }

    /**
     * Waits for the transfers to really stop, for a caller that is about to delete what they write to.
     */
    suspend fun awaitIdle() {
        val live = synchronized(launchLock) { liveDownloaderJobs.toList() }
        live.forEach { it.join() }
    }

    /** Removes the rows the queue could not resolve, leaving the rows it is showing alone. */
    fun clearUnresolvable() {
        synchronized(queueLock) {
            store.removeUnresolvable(queueState.value)
        }
    }

    /**
     * Prepares the jobs to start downloading.
     */
    private fun launchDownloaderJob() {
        // Check and act under one lock: the player closing while the queue page's resume-all runs used to
        // let both read «not running» and both launch, and the join alone only fixed the sequential case.
        synchronized(launchLock) {
            if (liveDownloaderJobs.any { it.isActive && !it.isCancelled }) return
            // The oldest job that has not finished still owns the queue and the same <name>_tmp folder,
            // even when it was cancelled: cancel() only asks, and it can be inside a blocking write that is
            // not a cancellation point. Join it rather than writing beside it.
            val previous = liveDownloaderJobs.firstOrNull { !it.isCompleted }
            val job = scope.launch {
                previous?.join()
                val slots = downloadPreferences.downloadSlots().get()
                val activeDownloadsFlow = combine(queueState, queueRevision) { queue, _ -> queue }
                    .transformLatest { queue ->
                        while (true) {
                            val activeDownloads = queue.asSequence()
                                .filter {
                                    it.status.value <= AnimeDownload.State.DOWNLOADING.value
                                } // Ignore completed downloads, leave them in the queue
                                .groupBy { it.source }
                                // One episode per source, and as many sources at once as he asked for. The
                                // number is read here, so changing it takes effect the next time the queue
                                // is looked at instead of at the next start of the app.
                                .toList().take(slots.coerceIn(1, MAX_SLOTS))
                                .map { (_, downloads) -> downloads.first() }
                            emit(activeDownloads)

                            if (activeDownloads.isEmpty()) break

                            // Suspend until a download enters the ERROR state
                            val activeDownloadsErroredFlow =
                                combine(activeDownloads.map(AnimeDownload::statusFlow)) { states ->
                                    states.contains(AnimeDownload.State.ERROR)
                                }.filter { it }
                            activeDownloadsErroredFlow.first()
                        }

                        if (areAllAnimeDownloadsFinished()) {
                            // A run that ended with a failed row is not a pause. downloadEpisode catches
                            // its own failure, so stop(failed = true) below is never reached from there;
                            // with no reason this call posted «Download paused» and offered a Resume that
                            // lifts only PAUSED rows - every tap started the worker, found nothing
                            // runnable and re-posted the same card. The ERROR row keeps its meaning: it is
                            // still ERROR, and the error notification is the one that names it.
                            stop(failed = queueState.value.any { it.status == AnimeDownload.State.ERROR })
                        }
                    }.distinctUntilChanged()

                // Use supervisorScope to cancel child jobs when the downloader job is cancelled
                supervisorScope {
                    // Keyed by the episode, not by the download object: AnimeDownload is a data class
                    // with `var video` in its constructor, so its hashCode changes the moment a fresh
                    // link replaces the video - the next emission then failed to find the row and a
                    // second transfer for the same episode ran beside the first.
                    val downloadJobs = mutableMapOf<Long, Job>()

                    activeDownloadsFlow.collectLatest { activeDownloads ->
                        val activeIds = activeDownloads.mapTo(mutableSetOf()) { it.episode.id }
                        val downloadJobsToStop = downloadJobs.filter { it.key !in activeIds }
                        downloadJobsToStop.forEach { (episodeId, job) ->
                            job.cancel()
                            downloadJobs.remove(episodeId)
                            // The transfer is gone, so its row must not keep saying DOWNLOADING: it did, and
                            // the page showed «downloading 37%» for an episode nothing was transferring. It
                            // is waiting again, not failed, and the next slot picks it up.
                            queueState.value.firstOrNull { it.episode.id == episodeId }?.let { row ->
                                if (row.status == AnimeDownload.State.DOWNLOADING) {
                                    row.status = AnimeDownload.State.QUEUE
                                    notifier.onProgressChange(row)
                                }
                            }
                        }

                        val downloadsToStart = activeDownloads.filter { it.episode.id !in downloadJobs }
                        downloadsToStart.forEach { download ->
                            downloadJobs[download.episode.id] = launchDownloadJob(download)
                        }
                    }
                }
            }
            liveDownloaderJobs += job
            job.invokeOnCompletion {
                synchronized(launchLock) { liveDownloaderJobs.remove(job) }
            }
            // Registered after the add: a job that finished before the handler was attached is removed
            // here, so the list cannot keep a dead job and make the next launch join nothing.
            if (job.isCompleted) {
                liveDownloaderJobs.remove(job)
            }
        }
    }

    /**
     * Launch the job responsible for download a single video
     */
    private fun CoroutineScope.launchDownloadJob(download: AnimeDownload) = launchIO {
        // This try-catch manages the job cancellation
        try {
            downloadEpisode(download)

            // Remove successful download from queue
            if (download.status == AnimeDownload.State.DOWNLOADED) {
                removeFromQueue(download)
            }
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            logcat(LogPriority.ERROR, e)
            notifier.onError(e.message)
            // The downloader gave up on this one: the link refreshes are spent, the attempts are
            // spent, or the disk is full. Every other stop in this file is a pause.
            // The row is named, so the other rows that were transferring are not marked failed with it.
            stop(failed = true, failedDownload = download)
        }
    }

    /**
     * Destroys the downloader subscriptions.
     */
    private fun cancelDownloaderJob() {
        // The reference is not dropped here: cancel() only asks, and the job's own completion clears it.
        // Keeping it lets the next launch wait for this job to really finish, so a start() in the window
        // after a pause cannot put a second job on the same queue and the same temp folder.
        // Every live job, not only the newest: the oldest owns the queue and the temp folder, and
        // cancelling only the newest left the writer running with nothing watching it.
        val live = synchronized(launchLock) { liveDownloaderJobs.toList() }
        live.forEach { it.cancel() }
    }

    /**
     * Creates a download object for every episode and adds them to the downloads queue.
     *
     * @param anime the anime of the episodes to download.
     * @param episodes the list of episodes to download.
     * @param autoStart whether to start the downloader after enqueing the episodes.
     */
    fun queueEpisodes(
        anime: Anime,
        episodes: List<Episode>,
        autoStart: Boolean,
        changeDownloader: Boolean = false,
        video: Video? = null,
    ) {
        if (episodes.isEmpty()) return
        // A row is arriving: a stop that was decided before this must not cancel the worker it needs.
        workEpoch++

        // Every source, not only an HTTP one: a CloudStream plugin source and the catalogue source
        // are not AnimeHttpSource, and this line returned in silence for both - a download press on
        // their episodes produced no row and no message.
        val source = sourceManager.get(anime.source) ?: return
        // Not «the queue is empty»: this fork keeps a failed row and a row he paused in the queue on
        // purpose, so after one failure the queue was never empty again and every later Download tap
        // queued silently with nothing running it. What matters is that nothing is runnable.
        val nothingRunnable = queueState.value.none {
            it.status == AnimeDownload.State.QUEUE || it.status == AnimeDownload.State.DOWNLOADING
        }

        val episodesToQueue = episodes.asSequence()
            // Filter out those already downloaded.
            .filter { provider.findEpisodeDir(it.name, it.scanlator, anime.title, source) == null }
            // Add episodes to queue from the start.
            .sortedByDescending { it.sourceOrder }
            // Filter out those already enqueued.
            .filter { episode -> queueState.value.none { it.episode.id == episode.id } }
            // Create a download for each one.
            .map { AnimeDownload(source, anime, it, changeDownloader, video) }
            .toList()

        if (episodesToQueue.isNotEmpty()) {
            addAllToQueue(episodesToQueue)

            // Start downloader if needed
            if (autoStart && nothingRunnable) {
                val queuedDownloads =
                    queueState.value.count { it: AnimeDownload -> it.source !is UnmeteredSource }
                val maxDownloadsFromSource = queueState.value
                    .groupBy { it.source }
                    .filterKeys { it !is UnmeteredSource }
                    .maxOfOrNull { it.value.size }
                    ?: 0
                // TODO: show warnings in stable
                if (
                    queuedDownloads > DOWNLOADS_QUEUED_WARNING_THRESHOLD ||
                    maxDownloadsFromSource > EPISODES_PER_SOURCE_QUEUE_WARNING_THRESHOLD
                ) {
                    notifier.onWarning(
                        context.stringResource(AYMR.strings.download_queue_size_warning),
                        WARNING_NOTIF_TIMEOUT_MS,
                        NotificationHandler.openUrl(
                            context,
                            AnimeLibraryUpdateNotifier.HELP_WARNING_URL,
                        ),
                    )
                }
                enqueueWorker()
            }
        }
    }

    /**
     * Download the video associated with download object
     *
     * @param download the episode to be downloaded.
     */
    private suspend fun downloadEpisode(download: AnimeDownload) {
        // The folder comes first and it can throw - a card taken out, a folder grant revoked - and
        // it used to throw out of this function, which the caller read as «the downloader failed»
        // and answered with a stop that reddened the whole queue. Everything below is one try, so
        // that failure lands on the row it belongs to.
        // Held here so the failure path can take it: the temporary folder belongs to this attempt,
        // and nothing else ever cleans it - the cache skips *_tmp names on purpose.
        var attemptTmpDir: UniFile? = null
        try {
            val animeDir = provider.getAnimeDir(download.anime.title, download.source)

            val availSpace = DiskUtil.getAvailableStorageSpace(animeDir)
            if (availSpace != -1L && availSpace < MIN_DISK_SPACE) {
                // Only a row that is still in the queue: this check runs before the identity guard below,
                // and a row cancelled while the job was inside getAnimeDir - a blocking call, not a
                // cancellation point - came back here as an ERROR row that store.update re-created in the
                // file after the cancel had removed it.
                if (queueState.value.any { it === download }) {
                    download.status = AnimeDownload.State.ERROR
                    store.update(listOf(download))
                    notifier.onError(
                        context.stringResource(AYMR.strings.download_insufficient_space),
                        download.episode.name,
                        download.anime.title,
                        download.anime.id,
                    )
                }
                return
            }

            val episodeDirname = provider.getEpisodeDirName(download.episode.name, download.episode.scanlator)
            val tmpDir = animeDir.createDirectory(episodeDirname + TMP_DIR_SUFFIX)!!
            attemptTmpDir = tmpDir

            if (download.video == null) {
                // Pull video from network and add them to download object
                resolveBestVideo(download)
            }

            withIOContext {
                getOrDownloadVideoFile(download, tmpDir)
            }

            // A hand-off to an external download manager ends here: that branch deletes the folder
            // and takes the row out of the queue, so the success test below would fail on a folder
            // that is gone and the ERROR write would put a phantom row back that a restart then
            // offered as a download again. Nothing is left to verify for a row that is not ours.
            if (queueState.value.none { it === download }) return

            if (!isDownloadSuccessful(download, tmpDir)) {
                download.status = AnimeDownload.State.ERROR
                store.update(listOf(download))
                return
            }

            val filename = DiskUtil.buildValidFilename("${download.anime.title} - ${download.episode.name}")
            tmpDir.findFile("${filename}_tmp.mkv")?.delete()
            // The name the player looks the sidecar up by: the video's own name without its
            // extension, in the folder the video sits in. Named after the series and the episode,
            // it was a name nothing ever asks for.
            val videoBaseName = videoFileBaseName(tmpDir)
            // What the file was downloaded in, so the player can say the quality beside the word
            // download later. A resolution is the number the badge prints.
            val qualityText = download.video?.resolution?.toString()
            if (qualityText != null) {
                runCatching {
                    tmpDir.createFile(DOWNLOADED_QUALITY_FILE)?.openOutputStream()?.use {
                        it.write(qualityText.toByteArray())
                    }
                }
            }
            // The sidecars above are what the success test counts, so a rename that did not happen
            // left the folder with three files: every later attempt failed the check and set ERROR,
            // with the bytes still on disk and no way to finish the episode but clearing the folder
            // by hand. The result is checked, and a folder that could not be moved is put back the
            // way the next attempt expects to find it.
            if (!tmpDir.renameTo(episodeDirname)) {
                tmpDir.findFile(DOWNLOADED_QUALITY_FILE)?.delete()
                throw IOException("Could not move the download into place")
            }

            // The Arabic subtitle is fetched once the episode is in its own folder, not while it is
            // still <episode>_tmp: with a key set that was up to three requests on the shared client
            // before the rename, so a finished episode kept saying «downloading N%» and the episode
            // behind it in the queue waited. The ceiling is what keeps a slow site from holding the
            // queue: a subtitle that misses it is simply not saved.
            val episodeDir = animeDir.findFile(episodeDirname)
            if (episodeDir != null) {
                runCatching {
                    val subtitlePreferences = Injekt.get<SubtitlePreferences>()
                    if (!subtitlePreferences.autoArabicSubtitles().get()) return@runCatching
                    val subtitle = withTimeoutOrNull(SUBTITLE_TIMEOUT_MS) {
                        ArabicSubtitles.fetch(
                            context = context,
                            preferences = subtitlePreferences,
                            seriesName = download.anime.title,
                            // Same season the player sends, from the same field on the series.
                            season = download.anime.seasonNumber.takeIf { it > 0 }?.toInt(),
                            episode = download.episode.episodeNumber.toInt(),
                            videoUrl = "download:${download.episode.url}",
                            episodeId = download.episode.id,
                        )
                    } ?: return@runCatching
                    val subtitleName = videoBaseName?.let { "$it.ar.srt" } ?: return@runCatching
                    val target = episodeDir.findFile(subtitleName) ?: episodeDir.createFile(subtitleName)
                    target?.openOutputStream()?.use { output -> output.write(subtitle.readBytes()) }
                }.onFailure { logcat(LogPriority.WARN, it) { "Arabic subtitle: not saved with the episode" } }
            }

            cache.addEpisode(episodeDirname, animeDir, download.anime)
            partials.clear(download.episode.id.toString())

            // The folder that is really there: this was called on <episode>_tmp after it had been
            // renamed away, and the helper returns at once when the directory does not exist, so no
            // downloaded episode folder ever got a .nomedia and the files showed up in the gallery.
            DiskUtil.createNoMediaFile(episodeDir ?: tmpDir, context)

            download.status = AnimeDownload.State.DOWNLOADED
        } catch (error: Throwable) {
            // A cancelled, cleared or failed episode leaves no temporary folder behind: the cache
            // skips *_tmp names, so one left in the series folder stayed for ever, and on the ffmpeg
            // road the half-written file stayed inside it. A pause keeps its own place in the
            // partials store, not here, so resuming is unaffected.
            runCatching { attemptTmpDir?.delete() }
            if (error is CancellationException) throw error
            logcat(LogPriority.ERROR, error)
            // Only a row that is still in the queue is written back. A row removed while the transfer ran -
            // a delete, a cancel, an external hand-off - used to come back here as ERROR, and store.update
            // re-adds a row that is not in the file with a fresh order, so the deleted episode returned on
            // the next start as a phantom. The card goes with it: nothing failed for him to see.
            if (queueState.value.any { it === download }) {
                // Where the row says it failed, so a restart does not offer it as waiting again.
                download.status = AnimeDownload.State.ERROR
                store.update(listOf(download))
                // The reason in the app's own words: the exception's message reached the card as
                // «HTTP 503» or a class name, in an Arabic app.
                notifier.onError(
                    DownloadFailure.message(context, error),
                    download.episode.name,
                    download.anime.title,
                    download.anime.id,
                )
            }
        }
    }

    /**
     * Gets the video file if already downloaded, otherwise downloads it
     *
     * @param download the download of the video.
     * @param tmpDir the temporary directory of the download.
     */
    private suspend fun getOrDownloadVideoFile(
        download: AnimeDownload,
        tmpDir: UniFile,
    ) {
        val video = download.video!!

        video.status = Video.State.LOAD_VIDEO

        var progressJob: Job? = null
        var httpServer: HttpServer? = null
        // Whether the external downloader's hand-off started the shared server, so only a server
        // this download started is stopped here: one the player is using must stay up.
        var startedServerService = false

        // Get filename from download info
        val filename = DiskUtil.buildValidFilename(download.episode.name)

        // Try to find the video file
        val videoFile = storedFile(tmpDir, filename)

        try {
            // If the video is already downloaded, do nothing. Otherwise download from network
            val file = when {
                videoFile != null -> videoFile
                else -> {
                    notifier.onProgressChange(download)

                    download.status = AnimeDownload.State.DOWNLOADING
                    download.progress = 0

                    // If videoFile is not existing then download it
                    if (preferences.useExternalDownloader().get() == download.changeDownloader) {
                        progressJob = scope.launch {
                            var lastPercent = -1
                            while (download.status == AnimeDownload.State.DOWNLOADING) {
                                delay(50)
                                // Checked again after the delay: a pause that lands during it must not be
                                // overwritten by one more «downloading N%» card - that card is ongoing, offers
                                // a Pause button that stops nothing, and cannot be swiped away.
                                // Posted when the whole percentage moves, not every 50 ms: the card was
                                // rebuilt and posted twenty times a second per transfer, sixty a second
                                // with the default three slots, to say the same number again.
                                if (download.status == AnimeDownload.State.DOWNLOADING &&
                                    download.progress != lastPercent
                                ) {
                                    lastPercent = download.progress
                                    notifier.onProgressChange(download)
                                }
                            }
                        }

                        // Start and set http server if needed
                        if (video.usesHttpServer()) {
                            // Only an HTTP source keeps a server of its own; any other source
                            // hands out plain links, and the relay below covers the rest.
                            httpServer = (download.source as? AnimeHttpSource)?.createHttpServer()
                            httpServer?.start()
                            download.video = download.video?.copyHttpServer(httpServer?.listeningPort ?: 0)
                        }

                        downloadVideoWithFreshLink(download, tmpDir, filename, httpServer?.listeningPort ?: 0)
                    } else {
                        if (download.video!!.usesHttpServer()) {
                            val (success, port) = MainActivity.startHttpServerService(context, download.source.id)
                            if (!success) throw Exception("Failed to start server")
                            startedServerService = true
                            download.video = download.video!!.copyHttpServer(port)
                        }

                        val betterFileName = DiskUtil.buildValidFilename(
                            "${download.anime.title} - ${download.episode.name}",
                        )
                        downloadVideoExternal(
                            video = download.video!!,
                            source = download.source,
                            tmpDir = tmpDir,
                            filename = betterFileName,
                        )
                    }
                }
            }

            // The same address the download's own reader builds (AnimeDownloadManager.buildVideo
            // uses uri.toString()): one of the two being a path and the other a URI was a trap for
            // whoever read this next, even though the player only ever sees the other one.
            video.videoUrl = file.uri.toString()
            download.progress = 100
            video.status = Video.State.READY
            download.waiting = false
            httpServer?.stop()
            // The external branch started the shared server and nothing ever stopped it: a permanent
            // «HTTP server is running» notification and a bound server stayed until he tapped Close.
            if (startedServerService) HttpServerService.stop(context)
            progressJob?.cancel()
        } catch (e: Exception) {
            httpServer?.stop()
            if (startedServerService) HttpServerService.stop(context)
            download.waiting = false
            // The loop runs in this object's scope, not in the job that was just cancelled: it has to be
            // cancelled here, before the cancellation is rethrown, or it keeps posting progress for a row
            // that is not transferring.
            progressJob?.cancel()
            if (e is CancellationException) throw e
            video.status = Video.State.ERROR
            // In the app's words, like the failure one frame up: this one wrote the exception's own
            // message, so most transfer failures read «HTTP 503» or a class name in an Arabic app.
            notifier.onError(
                DownloadFailure.message(context, e),
                download.episode.name,
                download.anime.title,
                download.anime.id,
            )
        }
    }

    /**
     * Downloads the video into [tmpDir] and returns the finished file.
     *
     * The transfer is resumable: a plain HTTP file is fetched range by range, an HLS stream
     * segment by segment, and both carry on from what a previous attempt already wrote instead of
     * starting the file again. Only what neither of them can handle still goes through ffmpeg.
     *
     * @param download the download reference
     * @param tmpDir the directory where placing the file
     * @param filename the name to give to download file
     */
    private suspend fun downloadVideo(
        download: AnimeDownload,
        tmpDir: UniFile,
        filename: String,
    ): UniFile {
        val video = download.video!!
        val key = download.episode.id.toString()

        return flow {
            emit(
                when {
                    torrentPreferences.torrServerEnable().get() && isTorrent(video) ->
                        torrentDownloadToFile(download, tmpDir, filename)
                    shouldDownloadInParallel(video) ->
                        parallelDownload(download, tmpDir, filename, key)
                    // A manifest is a manifest: the bridge declares DASH as well as HLS, and a
                    // declared one is not fetched as if it were the episode. The playlist path
                    // answers null for what it cannot join, and ffmpeg takes it from there.
                    isManifest(video) ->
                        hlsDownload(download, tmpDir, filename, key)
                            ?: ffmpegDownloadToFile(download, tmpDir, filename)
                    else ->
                        ffmpegDownloadToFile(download, tmpDir, filename)
                },
            )
        }
            // A dead link is not worth retrying with the same URL, the caller asks for a new one.
            .retryWhen { cause, attempt ->
                if (cause is LinkExpiredException) return@retryWhen false
                // A pause or a stop is not a failure.
                if (cause is CancellationException) return@retryWhen false
                // The engine carries on by itself while the file is still growing; this is the
                // outer net for a transfer that cannot even start. A phone with no connection is
                // not a failure either, so it waits instead of using up the attempts.
                download.waiting = true
                if (attempt < MAX_ATTEMPTS || !context.isOnline()) {
                    delay(outerBackoffMillis(attempt))
                    true
                } else {
                    download.waiting = false
                    false
                }
            }
            .onEach { download.waiting = false }
            .flowOn(Dispatchers.IO)
            .first()
    }

    /**
     * Downloads the video, and asks the source for a new link when the one it has has expired,
     * carrying on from the bytes that are already on disk.
     */
    private suspend fun downloadVideoWithFreshLink(
        download: AnimeDownload,
        tmpDir: UniFile,
        filename: String,
        /** The port of the source's own local server, when it uses one: 0 otherwise. */
        serverPort: Int,
    ): UniFile {
        var refreshes = 0
        while (true) {
            try {
                return downloadVideo(download, tmpDir, filename)
            } catch (e: LinkExpiredException) {
                if (refreshes >= MAX_LINK_REFRESHES) throw e
                refreshes++
                logcat(LogPriority.WARN) {
                    "Download link expired (HTTP ${e.code}), asking the source for a new one"
                }
                download.video = null
                resolveBestVideo(download)
                // A source that serves through its own local server hands out a path, not an
                // address: the rewrite to http://localhost:<port> is what makes it downloadable at
                // all, and the freshly resolved video is a new object without it. Without this the
                // retry asked for the extension's own path, which is not a file on this phone, and
                // the episode failed after two refreshes - on exactly the signed-link sources this
                // path exists for.
                if (serverPort > 0) {
                    download.video = download.video?.copyHttpServer(serverPort)
                }
            }
        }
    }

    /** The client a source asks its pages with, or this app's own for a source that has none. */
    private fun clientOf(source: AnimeSource): OkHttpClient =
        (source as? AnimeHttpSource)?.client ?: Injekt.get<NetworkHelper>().client

    /** The headers a source sends, when it has any: a source without them asks for none. */
    private fun headersOf(source: AnimeSource): Headers =
        (source as? AnimeHttpSource)?.headers ?: Headers.headersOf()

    /** Plain HTTP files can be fetched over several connections at once. */
    private fun shouldDownloadInParallel(video: Video?): Boolean {
        val url = video?.videoUrl ?: return false
        if (preferences.downloadConnections().get() <= 1) return false
        if (!url.startsWith("http")) return false
        return !isManifest(video)
    }

    /**
     * Whether the link is a playlist or a manifest rather than a file.
     *
     * The declared type is asked first, because that is what the source itself said: a bridge hands
     * HLS and DASH over on addresses that end in nothing in particular, and fetched as a file a
     * manifest is a few kilobytes of text stored as the episode and marked ready. The address is the
     * fallback for a source that declares nothing.
     */
    private fun isManifest(video: Video?): Boolean {
        val url = video?.videoUrl ?: return false
        val declared = video.declaredMimeType()
        if (declared != null) {
            if (declared.contains("mpegurl", ignoreCase = true)) return true
            if (declared.contains("dash+xml", ignoreCase = true)) return true
        }
        val path = url.substringBefore('?').lowercase()
        return path.endsWith(".m3u8") || path.endsWith(".mpd")
    }

    /** Downloads the video over the configured number of connections, resuming what is already there. */
    private suspend fun parallelDownload(
        download: AnimeDownload,
        tmpDir: UniFile,
        filename: String,
        key: String,
    ): UniFile {
        val video = download.video!!
        val headers = video.headers ?: headersOf(download.source)

        ParallelVideoDownloader(clientOf(download.source)).download(
            url = video.videoUrl,
            headers = headers,
            target = partials.dataFile(key),
            connections = preferences.downloadConnections().get(),
            resume = partials.load(key),
            fingerprint = partialFingerprint(video.videoTitle, video.videoUrl),
            isOnline = { context.isOnline() },
            ensureSpace = { internalBytes, externalBytes -> ensureSpaceFor(tmpDir, internalBytes, externalBytes) },
            onProgress = { read, total -> download.update(read, total, total in 1..read) },
            onState = { state -> partials.save(key, state) },
            onWaiting = { waiting -> download.waiting = waiting },
        )

        val data = partials.dataFile(key)
        // A playlist can be served from an address that names no file: fetched as one it is a few
        // kilobytes of text stored as the episode and marked ready, and the address said nothing.
        // The bytes are read here because nothing else in this path looks at them.
        if (looksLikePlaylist(data)) {
            partials.clear(key)
            // The bytes say the address is a manifest the source never declared. That is not a
            // failed episode: the playlist path is what such a link wants, and ffmpeg is behind it.
            // Throwing here used to fail the episode after twelve attempts, each one fetching and
            // clearing the manifest again.
            return hlsDownload(download, tmpDir, filename, key)
                ?: ffmpegDownloadToFile(download, tmpDir, filename)
        }
        return storeInDownloadDir(data, tmpDir, filename, key)
    }

    /**
     * Whether the file starts like a manifest, whatever the address called it.
     *
     * HLS opens with `#EXTM3U` and DASH with an XML document whose root is `MPD`, so both are read
     * here: an MPD body used to be stored as the episode.
     */
    private fun looksLikePlaylist(file: File): Boolean = runCatching {
        if (!file.exists() || file.length() == 0L) return false
        file.inputStream().use { input ->
            val head = ByteArray(256)
            val read = input.read(head)
            if (read <= 0) return false
            // A byte-order mark, or a comment before the declaration, is still a manifest: the head
            // is trimmed of both before it is judged.
            val text = String(head, 0, read, Charsets.UTF_8)
                .removePrefix("\uFEFF")
                .trimStart()
                .let { if (it.startsWith("<!--")) it.substringAfter("-->").trimStart() else it }
            text.startsWith("#EXTM3U") || text.startsWith("<?xml") || text.startsWith("<MPD")
        }
    }.getOrDefault(false)

    /**
     * Downloads an HLS stream segment by segment, resuming the segments that are already there, then
     * packs them into a Matroska file. Returns null when the playlist is not one this can join, so
     * the caller falls back to ffmpeg.
     */
    private suspend fun hlsDownload(
        download: AnimeDownload,
        tmpDir: UniFile,
        filename: String,
        key: String,
    ): UniFile? {
        val video = download.video!!
        val headers = video.headers ?: headersOf(download.source)
        val engine = HlsDownloader(clientOf(download.source))
        // The height he picked, so a master playlist hands over the rendition he chose instead of the
        // tallest one on offer: the row said «غير معروف» and the phone downloaded the biggest file.
        val wantedHeight = video.resolution
            ?: VideoRowLabel.quality(video)?.removeSuffix("p")?.toIntOrNull()
        val plan = engine.plan(video.videoUrl, headers, wantedHeight) ?: return null

        engine.download(
            plan = plan,
            headers = headers,
            dir = partials.dir(key),
            target = partials.dataFile(key),
            resume = partials.load(key),
            fingerprint = partialFingerprint(video.videoTitle, video.videoUrl),
            // The same number of connections a plain file gets: a playlist is a row of small files,
            // and fetching them one after another is what made it the slowest kind of download.
            connections = preferences.downloadConnections().get(),
            onProgress = { read, total -> download.update(read, total, total in 1..read) },
            onState = { state -> partials.save(key, state) },
        )

        tmpDir.findFile("$filename.tmp")?.delete()
        val temp = tmpDir.createFile("$filename.tmp")
            ?: throw IOException("Could not create the download file")
        try {
            remuxToMatroska(partials.dataFile(key), temp)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            temp.delete()
            logcat(LogPriority.WARN, e) { "Could not pack the HLS segments, falling back to ffmpeg" }
            return null
        }

        if (!temp.renameTo("$filename.mkv")) {
            temp.delete()
            throw IOException("Could not finish the download file")
        }
        val finished = tmpDir.findFile("$filename.mkv")
        // The segments can be complete by count and not by content - a source that answers a
        // challenge page for one of them - and the mux then produces a file that opens and stops.
        // A download is only called finished when the file states a length of its own.
        val stated = finished?.let { file ->
            runCatching { getDuration(durationCommand(file.uri.toString())) }.getOrNull()
        }?.toLong() ?: 0L
        if (stated <= 0L) {
            finished?.delete()
            // The segments go too: a resumed run over the same broken pieces would fail the same way
            // and would never fetch the one that answered wrong.
            partials.clear(key)
            throw IOException("the finished file states no length")
        }
        partials.clear(key)
        return finished
    }

    /**
     * The finished file of [filename], whatever extension it was stored under.
     *
     * Downloads made before the extension followed the container are named `.mkv` and are found the
     * same way, so nothing that already exists on the phone is lost by the change.
     */
    private fun storedFile(tmpDir: UniFile, filename: String): UniFile? = tmpDir.listFiles()
        ?.firstOrNull { file ->
            val name = file.name.orEmpty()
            name.startsWith("$filename.") && !name.endsWith(".tmp")
        }

    /**
     * The base name of the video in [tmpDir], which is the name the Arabic subtitle has to carry.
     *
     * The only reader is the player: it looks for "<video name without extension>.ar.srt" beside
     * the video and for nothing else. The sidecar was named after the series and the episode, so a
     * downloaded episode never found its own subtitle - offline it had none at all, and online the
     * player asked OpenSubtitles again on every play.
     */
    private fun videoFileBaseName(tmpDir: UniFile): String? = tmpDir.listFiles()
        ?.firstOrNull { file ->
            val name = file.name.orEmpty()
            name.isNotEmpty() &&
                !name.endsWith(".tmp") &&
                !name.endsWith(".srt") &&
                name != DOWNLOADED_QUALITY_FILE
        }
        ?.name
        ?.substringBeforeLast('.')

    /**
     * The extension of the file in [file], read from its first bytes.
     *
     * A copy of the source's own bytes is whatever the source served: an MP4 from most sources, a
     * transport stream from some, Matroska from a few. Matroska is the fallback because that is what
     * this app wrote for years, so a file it cannot recognise keeps the name it has always had.
     */
    private fun containerExtensionOf(file: File): String = runCatching {
        val head = ByteArray(12)
        val read = file.inputStream().use { it.read(head) }
        when {
            read >= 12 && String(head, 4, 4, Charsets.US_ASCII) == "ftyp" -> "mp4"
            read >= 4 &&
                head[0] == 0x1A.toByte() &&
                head[1] == 0x45.toByte() &&
                head[2] == 0xDF.toByte() &&
                head[3] == 0xA3.toByte() -> "mkv"
            read >= 1 && head[0] == 0x47.toByte() -> "ts"
            read >= 4 && String(head, 0, 4, Charsets.US_ASCII) == "RIFF" -> "avi"
            else -> "mkv"
        }
    }.getOrDefault("mkv")

    /** Copies a finished partial file into the download folder and gives it its real name. */
    private fun storeInDownloadDir(
        data: File,
        tmpDir: UniFile,
        filename: String,
        key: String,
    ): UniFile {
        tmpDir.findFile("$filename.tmp")?.delete()
        val temp = tmpDir.createFile("$filename.tmp")
            ?: throw IOException("Could not create the download file")
        try {
            data.inputStream().use { input ->
                temp.openOutputStream().use { output -> input.copyTo(output) }
            }
        } catch (e: Exception) {
            temp.delete()
            throw e
        }

        // The name follows the file: this road copies the source's own bytes, so what comes out is
        // whatever the source served - an MP4 in most cases - and calling it .mkv made anything
        // that trusts the extension (an external player, a file manager, a television given the
        // file) refuse it. The ffmpeg and HLS roads below really do write Matroska.
        val extension = containerExtensionOf(data)
        if (!temp.renameTo("$filename.$extension")) {
            temp.delete()
            throw IOException("Could not finish the download file")
        }
        partials.clear(key)
        return storedFile(tmpDir, filename)
            ?: throw IOException("Could not find the download file")
    }

    /** Turns the joined HLS segments into a Matroska file without touching the network. */
    private suspend fun remuxToMatroska(source: File, target: UniFile) {
        val command = "-i \"${source.absolutePath}\" -c copy -y \"${target.uri.toFFmpegString(context)}\""
        val arguments = FFmpegKitConfig.parseArguments(command)
        suspendCancellableCoroutine { continuation ->
            val session = FFmpegKit.executeWithArgumentsAsync(
                arguments,
                { result ->
                    if (result.returnCode.isValueSuccess) {
                        continuation.resume(result)
                    } else {
                        continuation.resumeWithException(Exception("Error in ffmpeg!"))
                    }
                },
                // Nothing to log: the muxer only needs the finished file.
                LogCallback { },
                StatisticsCallback { },
            )
            continuation.invokeOnCancellation { session.cancel() }
        }
    }

    /** ffmpeg cannot resume, so this is only used for what the resumable downloaders cannot take. */
    private suspend fun ffmpegDownloadToFile(
        download: AnimeDownload,
        tmpDir: UniFile,
        filename: String,
    ): UniFile {
        tmpDir.findFile("$filename.tmp")?.delete()
        val videoFile = tmpDir.createFile("$filename.tmp")
            ?: throw IOException("Could not create the download file")
        try {
            ffmpegDownload(download, tmpDir, videoFile, filename)
        } catch (e: Exception) {
            videoFile.delete()
            throw e
        }
        return storedFile(tmpDir, filename) ?: videoFile
    }

    private suspend fun torrentDownloadToFile(
        download: AnimeDownload,
        tmpDir: UniFile,
        filename: String,
    ): UniFile {
        tmpDir.findFile("$filename.tmp")?.delete()
        val videoFile = tmpDir.createFile("$filename.tmp")
            ?: throw IOException("Could not create the download file")
        torrentDownload(download, tmpDir, videoFile, filename)
        // The same end as the copy road: a file that is not under its real name is a failed
        // download, not one to hand on as a .tmp.
        return storedFile(tmpDir, filename) ?: throw IOException("Could not find the download file")
    }

    /**
     * A download needs room for the file itself in the app's storage, and room for it again in the
     * download folder when it is copied over.
     */
    private fun ensureSpaceFor(target: UniFile, internalBytes: Long, externalBytes: Long) {
        val message = context.stringResource(AYMR.strings.download_insufficient_space)
        if (internalBytes > 0L) {
            val internal = DiskUtil.getAvailableStorageSpace(partials.rootDir)
            if (internal in 1 until internalBytes) throw IOException(message)
        }
        if (externalBytes > 0L) {
            val external = DiskUtil.getAvailableStorageSpace(target)
            if (external in 1 until externalBytes) throw IOException(message)
        }
    }

    /**
     * The video an automatic download takes: the first server and the first quality of the lists as
     * he arranged them, and the next one down when that one fails. It is the same order the player
     * and the quality sheet read, so a download lands on the version he would have watched.
     */
    private suspend fun resolveBestVideo(download: AnimeDownload) {
        val hosters = EpisodeLoader.getHosters(download.episode, download.anime, download.source)
        if (hosters.isEmpty()) {
            throw Exception(context.stringResource(AYMR.strings.video_list_empty_error))
        }
        val preferences = Injekt.get<PlayerPreferences>()
        val network = OrderNetwork.key(context, preferences)
        val serverOrder = preferences.serverOrderInForce(network, download.source.id)
        val qualityOrder = preferences.qualityOrderInForce(network, download.source.id)
        val ordered = hosters.inSavedOrder(serverOrder) { it.hosterName }
        // A server or a quality he hid in the player's sheet is not one this download may take: the
        // order alone does not say which ones are hidden, so the download was landing on a version
        // he had told the app he did not want. The cast already asks for the same two sets.
        val rules = preferences.visibilityRules().get()
        download.video = HosterLoader.getBestVideo(
            source = download.source,
            hosterList = ordered,
            preferredFirst = false,
            qualityOrder = qualityOrder,
            hiddenServers = Visibility.hiddenNames(
                rules,
                Visibility.SERVERS,
                download.anime.id,
                download.source.id,
            ),
            hiddenQualities = Visibility.hiddenNames(
                rules,
                Visibility.QUALITIES,
                download.anime.id,
                download.source.id,
            ),
        ) ?: throw Exception(context.stringResource(AYMR.strings.video_list_empty_error))
    }

    private fun isTorrent(video: Video?): Boolean {
        val url = video?.videoUrl ?: return false
        return url.startsWith("magnet") || url.endsWith(".torrent") || url.startsWith(torrentServerApi.hostUrl)
    }

    private suspend fun torrentDownload(
        download: AnimeDownload,
        tmpDir: UniFile,
        videoFile: UniFile,
        filename: String,
    ) {
        val video = download.video!!
        TorrentServerService.start()
        if (video.videoUrl.startsWith(torrentServerApi.hostUrl)) {
            val hash = video.videoUrl.substringAfter("link=").substringBefore("&")
            val index = video.videoUrl.substringAfter("index=").substringBefore("&").toInt()
            val magnet = "magnet:?xt=urn:btih:$hash&index=$index"
            video.videoUrl = magnet
        }
        val currentTorrent = torrentServerApi.addTorrent(video.videoUrl, video.videoTitle, "", "", false)
        var index = 0
        if (video.videoUrl.contains("index=")) {
            index = try {
                video.videoUrl.substringAfter("index=")
                    .substringBefore("&").toInt()
            } catch (_: Exception) {
                0
            }
        }
        val torrentUrl = torrentServerUtils.getTorrentPlayLink(currentTorrent, index)
        video.videoUrl = torrentUrl
        ffmpegDownload(download, tmpDir, videoFile, filename)
    }

    // ffmpeg is always on safe mode
    private suspend fun ffmpegDownload(
        download: AnimeDownload,
        tmpDir: UniFile,
        videoFile: UniFile,
        filename: String,
    ) {
        val video = download.video!!

        val ffmpegFilename = { videoFile.uri.toFFmpegString(context) }

        val headers = video.headers ?: headersOf(download.source)
        val headerOptions = headers.joinToString("", "-headers '", "'") {
            "${it.first}: ${it.second}\r\n"
        }

        // Set for this download and put back afterwards: it is process-wide, and leaving it on made
        // the player's own ffmpeg sessions and the HLS remux print every line too.
        val previousLogStrategy = FFmpegKitConfig.getLogRedirectionStrategy()
        FFmpegKitConfig.setLogRedirectionStrategy(LogRedirectionStrategy.ALWAYS_PRINT_LOGS)
        val ffmpegOptions = getFFmpegOptions(video, headerOptions, ffmpegFilename())
        val ffprobeCommand = { file: String, ffprobeHeaders: String? ->
            FFmpegKitConfig.parseArguments(
                "${ffprobeHeaders?.plus(" ") ?: ""}-v quiet -show_entries " +
                    "format=duration -of default=noprint_wrappers=1:nokey=1 \"$file\"",
            )
        }

        var duration = 0L

        val logCallback = LogCallback { log ->
            if (log.level <= Level.AV_LOG_WARNING) {
                log.message?.let {
                    logcat(LogPriority.ERROR) { it }
                }
            }
        }

        val statCallback = StatisticsCallback { s ->
            val outTime = (s.time / 1000.0).toLong()

            if (duration != 0L && outTime > 0) {
                download.progress = (100 * outTime / duration).toInt()
            }
        }

        duration = getDuration(ffprobeCommand(video.videoUrl, headerOptions))?.toLong() ?: 0L

        suspendCancellableCoroutine { continuation ->
            val session = FFmpegKit.executeWithArgumentsAsync(
                ffmpegOptions,
                {
                    if (it.returnCode.isValueSuccess) {
                        // The file gets its real name here or the download has failed, the same as
                        // the HLS and copy roads above. Resuming successfully whatever happened to
                        // the rename left the episode ERROR with its bytes still in a .tmp that
                        // storedFile and isDownloadSuccessful both skip, and the next attempt
                        // deleted that file and pulled the whole episode again.
                        val tmp = tmpDir.findFile("$filename.tmp")
                        if (tmp == null || !tmp.renameTo("$filename.mkv")) {
                            continuation.resumeWithException(
                                IOException("Could not finish the download file"),
                            )
                        } else {
                            continuation.resume(it)
                        }
                    } else {
                        continuation.resumeWithException(Exception("Error in ffmpeg!"))
                    }
                },
                logCallback,
                statCallback,
            )
            continuation.invokeOnCancellation {
                session.cancel()
            }
        }
        FFmpegKitConfig.setLogRedirectionStrategy(previousLogStrategy)
    }

    private fun getFFmpegOptions(video: Video, headerOptions: String, ffmpegFilename: String): Array<String> {
        fun formatInputs(tracks: List<Track>) = tracks.joinToString(" ", postfix = " ") {
            buildList {
                if (it.url.startsWith("http")) {
                    add(headerOptions)
                }
                add("-i")
                add("\"${it.url}\"")
            }.joinToString(" ")
        }

        fun formatMaps(tracks: List<Track>, type: String, offset: Int = 0) = tracks.indices.joinToString(" ") {
            "-map ${it + 1 + offset}:$type"
        }

        fun formatMetadata(tracks: List<Track>, type: String) = tracks.mapIndexed { i, track ->
            "-metadata:s:$type:$i \"title=${track.lang}\""
        }.joinToString(" ")

        val subtitleInputs = formatInputs(video.subtitleTracks)
        val subtitleMaps = formatMaps(video.subtitleTracks, "s")
        val subtitleMetadata = formatMetadata(video.subtitleTracks, "s")

        val audioInputs = formatInputs(video.audioTracks)
        val audioMaps = formatMaps(video.audioTracks, "a", video.subtitleTracks.size)
        val audioMetadata = formatMetadata(video.audioTracks, "a")

        val sourceStreamOptions = video.ffmpegStreamArgs.joinToString(" ") { (key, value) ->
            "-$key \"$value\""
        }
        val sourceVideoOptions = video.ffmpegVideoArgs.joinToString(" ") { (key, value) ->
            "-$key \"$value\""
        }

        val videoInput = buildList {
            if (video.videoUrl.startsWith("http")) {
                add(headerOptions)
            }
            add(sourceStreamOptions)
            add("-i")
            add("\"${video.videoUrl}\"")
        }.joinToString(" ")

        val command = listOf(
            videoInput, subtitleInputs, audioInputs,
            "-map 0:v", audioMaps, "-map 0:a?", subtitleMaps, "-map 0:s? -map 0:t?",
            "-f matroska -c:a copy -c:v copy -c:s copy",
            subtitleMetadata, audioMetadata, sourceVideoOptions,
            "\"$ffmpegFilename\" -y",
        )
            .filter(String::isNotBlank)
            .joinToString(" ")

        return FFmpegKitConfig.parseArguments(command)
    }

    /** Asks a file how long it is, with nothing else in the answer. */
    private fun durationCommand(file: String): Array<String> = FFmpegKitConfig.parseArguments(
        "-v quiet -show_entries format=duration -of default=noprint_wrappers=1:nokey=1 \"$file\"",
    )

    private suspend fun getDuration(ffprobeCommand: Array<String>): Float? {
        return suspendCancellableCoroutine { continuation ->
            val session = FFprobeKit.executeWithArgumentsAsync(ffprobeCommand) {
                if (it.returnCode.isValueSuccess) {
                    continuation.resume(it)
                } else {
                    continuation.resumeWithException(Exception(it.output))
                }
            }
            continuation.invokeOnCancellation { session.cancel() }
        }.output.toFloatOrNull()
    }

    /**
     * Returns the observable which downloads the video with an external downloader.
     *
     * This is the one road whose file is not named after its container: the bytes are written by
     * another app, into the name it is given, and what is in them is only known once it has landed -
     * so the name here stays ".mkv" whatever the source serves, unlike `storeInDownloadDir`, which
     * sniffs the container and names the file for it.
     *
     * @param video the video to download.
     * @param source the source of the video.
     * @param tmpDir the temporary directory of the download.
     * @param filename the filename of the video.
     */
    private suspend fun downloadVideoExternal(
        video: Video,
        source: AnimeSource,
        tmpDir: UniFile,
        filename: String,
    ): UniFile {
        try {
            val file = tmpDir.createFile("${filename}_tmp.mkv")!!
            withUIContext {
                context.copyToClipboard("Episode download location", tmpDir.filePath!!.substringBeforeLast("_tmp"))
            }

            // TODO: support other file formats!!
            // start download with intent
            val pm = context.packageManager
            val pkgName = preferences.externalDownloaderSelection().get()
            val intent: Intent
            if (pkgName.isNotEmpty()) {
                intent = pm.getLaunchIntentForPackage(pkgName) ?: throw Exception(
                    "Launch intent not found",
                )
                when {
                    // 1DM
                    pkgName.startsWith("idm.internet.download.manager") -> {
                        val headers = (video.headers ?: headersOf(source)).toMap()
                        val bundle = Bundle()
                        for ((key, value) in headers) {
                            bundle.putString(key, value)
                        }

                        intent.apply {
                            component = ComponentName(
                                pkgName,
                                "idm.internet.download.manager.Downloader",
                            )
                            action = Intent.ACTION_VIEW
                            data = video.videoUrl.toUri()

                            putExtra("extra_filename", "$filename.mkv")
                            putExtra("extra_headers", bundle)
                        }
                    }
                    // ADM
                    pkgName.startsWith("com.dv.adm") -> {
                        val headers = (video.headers ?: headersOf(source)).toList()
                        val bundle = Bundle()
                        headers.forEach { a ->
                            bundle.putString(
                                a.first,
                                a.second.replace("http", "h_ttp"),
                            )
                        }

                        intent.apply {
                            component = ComponentName(pkgName, "$pkgName.AEditor")
                            action = Intent.ACTION_VIEW
                            putExtra(
                                "com.dv.get.ACTION_LIST_ADD",
                                "${video.videoUrl.toUri()}<info>$filename.mkv",
                            )
                            // <anime>/<episode>, the folder the app indexes - and deliberately not created
                            // here: an empty episode folder is what the cache counts as a downloaded episode
                            // on its next renew, and what findEpisodeDir reports as present, so an ADM that
                            // never wrote (cancelled, failed, never launched) left an episode that read as
                            // downloaded, could not be played, and could not be queued again. ADM creates it
                            // when it writes; until then the episode is simply not downloaded.
                            putExtra(
                                "com.dv.get.ACTION_LIST_PATH",
                                tmpDir.filePath!!.substringBeforeLast(TMP_DIR_SUFFIX),
                            )
                            putExtra("android.media.intent.extra.HTTP_HEADERS", bundle)
                        }
                        file.delete()
                        tmpDir.delete()
                        queueState.value.find { anime -> anime.video == video }?.let { download ->
                            download.status = AnimeDownload.State.DOWNLOADED
                            // Delete successful downloads from queue
                            if (download.status == AnimeDownload.State.DOWNLOADED) {
                                // Remove downloaded episode from queue
                                removeFromQueue(download)
                            }
                            if (areAllAnimeDownloadsFinished()) {
                                stop(failed = queueState.value.any { it.status == AnimeDownload.State.ERROR })
                            }
                        }
                    }
                }
            } else {
                intent = Intent(Intent.ACTION_VIEW).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    setDataAndType(video.videoUrl.toUri(), "video/*")
                    putExtra("extra_filename", filename)
                }
            }
            context.startActivity(intent)
            // ADM takes the file and the folder itself (above). Every other external app is handed the URL and
            // writes wherever it likes, so the placeholder this method created stays behind - and it is not a
            // .tmp/.srt/.quality file, so isDownloadSuccessful counted it as the video, the folder was renamed
            // into place with no video in it, the row was marked DOWNLOADED and dropped, and the episode then
            // failed with «no video» when he tapped it. Handing off is the end of this app's part: the
            // placeholder goes, and so does the row.
            if (!pkgName.startsWith("com.dv.adm")) {
                file.delete()
                // The folder too, as the ADM branch does: the placeholder lived in <episode>_tmp, and deleting
                // only the file left an empty _tmp folder in the series directory for every hand-off, until
                // that episode happened to be downloaded in-app again.
                tmpDir.delete()
                queueState.value.find { it.video == video }?.let { download ->
                    download.status = AnimeDownload.State.NOT_DOWNLOADED
                    removeFromQueue(download)
                }
            }
            return file
        } catch (e: Exception) {
            tmpDir.findFile("${filename}_tmp.mkv")?.delete()
            throw e
        }
    }

    /**
     * Checks if the download was successful.
     *
     * @param download the download to check.
     * @param tmpDir the directory where the download is currently stored.
     */
    private fun isDownloadSuccessful(
        download: AnimeDownload,
        tmpDir: UniFile,
    ): Boolean {
        // Only the video counts. The quality marker and the Arabic subtitle are written beside it,
        // and a folder that kept them after a rename that did not happen used to fail this test for
        // ever - the episode could never be finished, with the bytes still on disk.
        val downloadedVideo = tmpDir.listFiles().orEmpty().filterNot { file ->
            file.extension == "tmp" ||
                file.name == DOWNLOADED_QUALITY_FILE ||
                file.name.orEmpty().endsWith(".srt")
        }
        return downloadedVideo.size == 1
    }

    /**
     * Returns true if nothing in the queue is still waiting to be worked on. A paused download is
     * waiting, not finished: it sits above DOWNLOADING in the numbering so the downloader leaves it
     * alone, and that same numbering made the queue look complete while paused files sat in it.
     */
    private fun areAllAnimeDownloadsFinished(): Boolean {
        return queueState.value.none {
            it.status.value <= AnimeDownload.State.DOWNLOADING.value ||
                // A row he paused is not work this job is doing. Counting it as unfinished kept the
                // downloader, the worker and its notification alive for ever after a pause; a row
                // the network paused still keeps it alive, because that one is waiting for it.
                (it.status == AnimeDownload.State.PAUSED && !it.pausedByUser)
        }
    }

    private fun addAllToQueue(downloads: List<AnimeDownload>) {
        synchronized(queueLock) {
            _queueState.update {
                // Deduped before the write: the write used to come first, so memory kept the old row and the
                // file got the new one - and two rows for one episode meant one never left QUEUE, so the job
                // and its foreground notification never ended.
                val known = it.mapTo(mutableSetOf()) { download -> download.episode.id }
                val added = downloads.filterNot { download -> download.episode.id in known }
                added.forEach { download ->
                    // A download restored as paused stays paused, and one the downloader gave up on
                    // stays given up on: this line runs on restore and on every reorder, and setting an
                    // ERROR row back to QUEUE rewrote failed=false and retried it on the next start.
                    if (download.status != AnimeDownload.State.PAUSED &&
                        download.status != AnimeDownload.State.ERROR &&
                        // A finished row is not work: a reorder racing removeFromQueue used to bring a
                        // downloaded episode back as queued and download it again.
                        download.status != AnimeDownload.State.DOWNLOADED
                    ) {
                        download.status = AnimeDownload.State.QUEUE
                    }
                }
                store.addAll(added)
                it + added
            }
        }
    }

    private fun removeFromQueue(download: AnimeDownload) {
        _queueState.update {
            store.remove(download)
            if (download.status == AnimeDownload.State.DOWNLOADING || download.status == AnimeDownload.State.QUEUE) {
                download.status = AnimeDownload.State.NOT_DOWNLOADED
            }
            it - download
        }
        // The bytes on disk are only useful while the episode is queued - and they are cleared only after the
        // transfer has really stopped: a cancelled job can still be inside storeInDownloadDir's copy, and the
        // clear made that copy throw, which surfaced as an error card for a download he had just cancelled.
        // clearQueue defers the same way.
        val id = download.episode.id.toString()
        scope.launch(Dispatchers.IO) {
            awaitIdle()
            // Only if it has not been queued again in the meantime: the wait can last as long as a blocking
            // write, and the clear then deleted the partials a fresh transfer had just opened.
            if (queueState.value.none { it.episode.id.toString() == id }) partials.clear(id)
        }
    }

    private inline fun removeFromQueueIf(
        keepPartials: Boolean = false,
        predicate: (AnimeDownload) -> Boolean,
    ) {
        var removed = emptyList<AnimeDownload>()
        _queueState.update { queue ->
            val downloads = queue.filter { predicate(it) }
            removed = downloads
            store.removeAll(downloads)
            downloads.forEach { download ->
                if (download.status == AnimeDownload.State.DOWNLOADING ||
                    download.status == AnimeDownload.State.QUEUE
                ) {
                    download.status = AnimeDownload.State.NOT_DOWNLOADED
                }
            }
            queue - downloads.toSet()
        }
        // The bytes on disk are only useful while the episode is queued - unless it was stopped on
        // purpose: a paused episode keeps them, so starting it again carries on instead of beginning
        // from the first byte.
        if (!keepPartials) {
            // Deferred until the cancelled transfers have really stopped, for the same reason as
            // removeFromQueue above: clearing the partials under a copy that is still running makes it throw
            // and posts an error card for downloads he cancelled.
            val ids = removed.map { it.episode.id.toString() }
            if (ids.isNotEmpty()) {
                scope.launch(Dispatchers.IO) {
                    awaitIdle()
                    // Rows queued again during the wait keep their partials, for the same reason as
                    // removeFromQueue above.
                    ids.filter { id -> queueState.value.none { it.episode.id.toString() == id } }
                        .forEach { partials.clear(it) }
                }
            }
        }
    }

    fun removeFromQueue(episodes: List<Episode>, keepPartials: Boolean = false) {
        val episodeIds = episodes.map { it.id }
        removeFromQueueIf(keepPartials) { it.episode.id in episodeIds }
    }

    fun removeFromQueue(anime: Anime) {
        removeFromQueueIf { it.anime.id == anime.id }
    }

    private fun internalClearQueue(removed: List<AnimeDownload>) {
        _queueState.update { current ->
            // Named by the caller from the snapshot it built its list from: a row that arrived after
            // that snapshot is not leaving, and inferring it from the live queue deleted the row from
            // the file for good.
            current.forEach { download ->
                if (download.status == AnimeDownload.State.DOWNLOADING ||
                    download.status == AnimeDownload.State.QUEUE
                ) {
                    download.status = AnimeDownload.State.NOT_DOWNLOADED
                }
            }
            // Only the rows that are leaving: clearing the whole file destroyed rows the adapter never
            // held, and the caller then rewrites only the list it was handed.
            store.removeAll(removed)
            emptyList()
        }
    }

    fun updateQueue(downloads: List<AnimeDownload>, snapshot: List<AnimeDownload> = queueState.value) {
        // The state flow, not the flow itself: `queueState == downloads` compared a StateFlow with a
        // list, which is never true, so every reorder paused the queue, cleared it and refilled it -
        // killing the transfer in flight even when nothing had moved.
        if (queueState.value == downloads) return

        if (downloads.isEmpty()) {
            // Not «the queue is empty»: a reorder can build an empty list from a store that still has
            // rows. Clearing the whole file belongs to the Clear control and nowhere else.
            // An empty list from a reorder leaves the rows alone: stopping here cancelled the worker and
            // turned every queued row into a pause.
            return
        }

        val wasRunning = isRunning

        // A reorder reorders. The rows in the queue that the caller's list does not contain are rows it did
        // not know about - the adapter can be a frame behind, and a row queued between its last update and
        // the drag release used to be deleted from memory and from disk here. They are carried over; only
        // an explicit removal removes a row.
        val callerIds = downloads.mapTo(mutableSetOf()) { it.episode.id }
        val carried = queueState.value.filterNot { it.episode.id in callerIds }

        pause()
        internalClearQueue(emptyList())
        addAllToQueue(downloads + carried)

        if (wasRunning) {
            // The worker starts the downloader, so a reorder while the queue runs asks for a run
            // rather than starting the downloader from here with no worker and no gate.
            enqueueWorker()
        }
    }

    /** Waits 2, 4, 8, 16 and then 30 seconds between whole-transfer attempts. */
    private fun outerBackoffMillis(attempt: Long): Long {
        return minOf(30_000L, (2L shl attempt.toInt().coerceAtMost(4)) * 1000)
    }

    companion object {
        const val TMP_DIR_SUFFIX = "_tmp"

        /** How many times the whole transfer may restart before the episode is given up on. */
        private const val MAX_ATTEMPTS = 12

        /** How long a downloaded episode waits for its Arabic subtitle before going on without it. */
        private const val SUBTITLE_TIMEOUT_MS = 20_000L

        private const val MAX_LINK_REFRESHES = 2
        const val WARNING_NOTIF_TIMEOUT_MS = 30_000L
        const val EPISODES_PER_SOURCE_QUEUE_WARNING_THRESHOLD = 10
        private const val DOWNLOADS_QUEUED_WARNING_THRESHOLD = 20
    }
}

// Arbitrary minimum required space to start a download: 200 MB
private const val MIN_DISK_SPACE = 200L * 1024 * 1024

/** The most episodes the queue will download at once, however high he sets it. */
private const val MAX_SLOTS = 10
