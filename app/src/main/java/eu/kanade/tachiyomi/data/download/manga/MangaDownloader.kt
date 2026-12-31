package eu.kanade.tachiyomi.data.download.manga

import android.content.Context
import aniyomi.util.DataSaver
import aniyomi.util.DataSaver.Companion.getImage
import com.hippo.unifile.UniFile
import eu.kanade.domain.entries.manga.model.getComicInfo
import eu.kanade.domain.items.chapter.model.toSChapter
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.download.manga.model.MangaDownload
import eu.kanade.tachiyomi.data.library.manga.MangaLibraryUpdateNotifier
import eu.kanade.tachiyomi.data.notification.NotificationHandler
import eu.kanade.tachiyomi.source.UnmeteredSource
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.util.storage.DiskUtil
import eu.kanade.tachiyomi.util.storage.DiskUtil.NOMEDIA_FILE
import eu.kanade.tachiyomi.util.storage.saveTo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapMerge
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import logcat.LogPriority
import mihon.core.archive.ZipWriter
import nl.adaptivity.xmlutil.serialization.XML
import okhttp3.Response
import okio.Throttler
import okio.buffer
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.storage.extension
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.core.metadata.comicinfo.COMIC_INFO_FILE
import tachiyomi.core.metadata.comicinfo.ComicInfo
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.domain.track.manga.interactor.GetMangaTracks
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.Locale

/**
 * This class is the one in charge of downloading chapters.
 *
 * Its queue contains the list of chapters to download. In order to download them, the downloader
 * subscription must be running and the list of chapters must be sent to them by [downloadsRelay].
 *
 * The queue manipulation must be done in one thread to avoid unexpected behavior, but it's safe to
 * read it from multiple threads. That thread is no longer the main one: the restore runs on IO and the
 * store's read-then-write is still unlocked, so this is a stated invariant rather than a guarantee.
 */
class MangaDownloader(
    private val context: Context,
    private val provider: MangaDownloadProvider,
    private val cache: MangaDownloadCache,
    private val sourceManager: MangaSourceManager = Injekt.get(),
    private val chapterCache: ChapterCache = Injekt.get(),
    private val downloadPreferences: DownloadPreferences = Injekt.get(),
    private val xml: XML = Injekt.get(),
    private val getCategories: GetMangaCategories = Injekt.get(),
    private val getMangaTracks: GetMangaTracks = Injekt.get(),
    // SY -->
    private val sourcePreferences: SourcePreferences = Injekt.get(),
    // SY <--
) {

    /**
     * Store for persisting downloads across restarts.
     */
    private val store = MangaDownloadStore(context)

    /**
     * Bumped whenever a download is paused, resumed or retried by hand.
     *
     * The queue's own list does not change when one download's state does, and the scheduler below
     * only looks again when the list it watches changes: without this a retried row sat at QUEUE
     * until something else touched the queue.
     */
    private val queueRevision = MutableStateFlow(0L)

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
     * Queue where active downloads are kept.
     */
    private val _queueState = MutableStateFlow<List<MangaDownload>>(emptyList())
    val queueState = _queueState.asStateFlow()

    /**
     * Notifier for the downloader state and progress.
     */
    private val notifier by lazy { MangaDownloadNotifier(context) }

    /**
     * The throttler used to control the download speed.
     */
    private val throttler = Throttler()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var downloaderJob: Job? = null

    /**
     * Whether the downloader is running.
     */
    val isRunning: Boolean
        // A job that has been asked to stop is not running any more as far as the caller is concerned,
        // but it is still alive and may still be inside a blocking write: the launch below waits for it
        // rather than writing the same rows beside it.
        get() = downloaderJob?.let { it.isActive && !it.isCancelled } ?: false

    /**
     * Whether the downloader is paused
     */
    @Volatile
    var isPaused: Boolean = false

    init {
        // Off the main thread: the restore does two blocking database reads per row, and a few hundred
        // queued chapters froze the cold start on a slow device. The anime side already restores on IO.
        scope.launch(Dispatchers.IO) {
            addAllToQueue(store.restore())
            _restoring.value = false
            // A queue that survives a restart and then does not carry on reads as broken. The worker
            // is what runs it, and it checks the wifi-only rule and the schedule gate itself - so all
            // this has to do is ask.
            val runnable = queueState.value.any {
                it.status == MangaDownload.State.QUEUE ||
                    (it.status == MangaDownload.State.PAUSED && !it.pausedByUser)
            }
            // Enqueuing while a worker is live cancels it (REPLACE), and the replacement exits at once
            // because the downloader is already running - leaving the transfer with no foreground
            // service. If this downloader is working, the worker is already there.
            if (runnable && !isRunning) MangaDownloadJob.start(context)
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

        // A row the downloader gave up on is an error, not a pause, and starting everything again is
        // not the way back for it: it would fail the same way. A row paused by hand is not this
        // call's either: a drag, a cancel or a new chapter found by the library update used to
        // resume it, because everything here ran start(). It waits for «resume all», which is
        // [resumeAll] and the button that says so.
        val pending = queueState.value.filter {
            it.status != MangaDownload.State.DOWNLOADED &&
                it.status != MangaDownload.State.ERROR &&
                // A pause he made stays; one the network or the schedule made carries on by itself
                // the next time anything starts the downloader, which is what the reconnect does.
                (it.status != MangaDownload.State.PAUSED || !it.pausedByUser)
        }
        pending.forEach {
            if (it.status != MangaDownload.State.QUEUE) it.status = MangaDownload.State.QUEUE
            it.pausedByUser = false
        }
        // The rows this start queued are written down, or they come back in their old state the next
        // time the app starts.
        if (pending.isNotEmpty()) store.update(pending)

        isPaused = false

        launchDownloaderJob()

        return pending.isNotEmpty()
    }

    /**
     * Stops the downloader.
     */
    fun stop(reason: String? = null, failed: Boolean = false, failedDownload: MangaDownload? = null) {
        cancelDownloaderJob()
        // Who asked decides how the row reads, the same rule the anime downloader already follows.
        // The network going, the wifi-only rule and the schedule's gate leave the bytes good, so
        // those rows are pauses and carry on by themselves when the condition comes back; marking
        // them ERROR made a connection loss look like broken files, and the worker then found
        // nothing resumable and gave up on the queue for good. Only a stop the downloader gave up on
        // is an error, because resuming would fail the same way and the row has to say so.
        // «Stop all» has to stop what is waiting as well, not only what is transferring.
        val toStop = when {
            failed && failedDownload != null -> listOf(MangaDownload.State.DOWNLOADING)
            // His own «stop all» has to capture the rows the world paused as well: a gate or network
            // stop leaves them PAUSED with pausedByUser = false, and a stop that skipped PAUSED recorded
            // nothing as his, so the next start trigger re-queued them and his stop did not stick.
            reason == null -> listOf(
                MangaDownload.State.DOWNLOADING,
                MangaDownload.State.QUEUE,
                MangaDownload.State.PAUSED,
            )
            else -> listOf(MangaDownload.State.DOWNLOADING)
        }
        val changed = queueState.value
            .filter { if (failed && failedDownload != null) it === failedDownload else it.status in toStop }
            .onEach { it.status = if (failed) MangaDownload.State.ERROR else MangaDownload.State.PAUSED }
            // A stop with a reason is the world's: the network went, the wifi-only rule, or the
            // schedule's gate. Those rows carry on by themselves when the condition comes back. A
            // stop with no reason is his own pause-all, and stays until he says otherwise.
            .onEach { it.pausedByUser = it.status == MangaDownload.State.PAUSED && reason == null }
        // Written down where the rows are, so a stop that only lived in memory does not come back
        // queued after a restart.
        if (changed.isNotEmpty()) store.update(changed)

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

        isPaused = false

        MangaDownloadJob.stop(context)
    }

    /**
     * Pauses the downloader
     *
     * The rows stay where they are as pauses of his: they keep their place and their bytes, and the
     * next start trigger leaves them alone until he asks for them.
     */
    fun pause() {
        cancelDownloaderJob()
        // Back to QUEUE, not to a pause of his: this is what cancelling one row, removing one and
        // reordering all do on their way past, and marking those rows as his pause left the rest of
        // the queue stopped behind them - written down as if he had asked for it. His own pause is
        // [stop] with no reason, which is what the pause button calls.
        val requeued = queueState.value
            .filter { it.status == MangaDownload.State.DOWNLOADING }
            .onEach { it.status = MangaDownload.State.QUEUE }
        if (requeued.isNotEmpty()) store.update(requeued)
        isPaused = true
    }

    /**
     * Puts downloads the downloader gave up on back in the queue.
     *
     * A row in ERROR is not a pause: start() skips it on purpose and the pause does not touch it -
     * so a chapter that failed once could only be tried again by finding it on its series page, and
     * the red icon there did nothing either. What was already fetched stays on disk; the transfer
     * starts again from there.
     */
    fun retry(downloads: List<MangaDownload>) {
        val failed = downloads.filter { it.status == MangaDownload.State.ERROR }
        if (failed.isEmpty()) return
        failed.forEach { it.status = MangaDownload.State.QUEUE }
        // Written down as queued, or the row comes back in ERROR the next time the app starts.
        store.update(failed)
        if (isRunning) queueRevision.update { it + 1 }
    }

    /**
     * Clears what stopped these rows - an error, or a pause he made - and writes them.
     *
     * «Download this now» is him asking for this chapter: start() skips both by design, so without
     * this the row moved to the top of the queue and nothing downloaded. The caller starts the worker.
     */
    fun requeue(downloads: List<MangaDownload>) {
        val moved = downloads.filter {
            it.status == MangaDownload.State.ERROR ||
                (it.status == MangaDownload.State.PAUSED && it.pausedByUser)
        }
        if (moved.isEmpty()) return
        moved.forEach {
            it.status = MangaDownload.State.QUEUE
            it.pausedByUser = false
        }
        store.update(moved)
        if (isRunning) queueRevision.update { it + 1 }
    }

    /**
     * Carries on with every row he paused: «resume all» and nothing else.
     *
     * Kept apart from [start] so that a pause is only undone by the action that says so - the
     * queue's own start button - and not by a library update or a new chapter finding it.
     */
    fun resumeAll() {
        val paused = queueState.value.filter { it.status == MangaDownload.State.PAUSED }
        if (paused.isEmpty()) return
        paused.forEach {
            it.status = MangaDownload.State.QUEUE
            it.pausedByUser = false
        }
        store.update(paused)
        // A running downloader looks at the queue through queueRevision: without this bump the rows
        // went back to QUEUE and nothing picked them up until some other change to the queue.
        if (isRunning) queueRevision.update { it + 1 }
    }

    /**
     * Removes everything from the queue.
     */
    fun clearQueue() {
        cancelDownloaderJob()

        internalClearQueue(emptyList())
        // «Clear queue» is the one that really means everything goes, including rows the app could not
        // resolve this launch.
        store.clear()
        notifier.dismissProgress()
    }

    /**
     * Prepares the subscriptions to start downloading.
     */
    private fun launchDownloaderJob() {
        if (isRunning) return

        // The previous job may have been cancelled without having finished yet - cancel() only asks, and
        // the coroutine can be inside a blocking write that is not a cancellation point. It still owns
        // the queue and the same <name>_tmp folder, so this job waits for it before touching either.
        val previous = downloaderJob
        val job = scope.launch {
            previous?.join()
            // The shared «Maximum downloads» setting, read here rather than hardcoded: the anime queue
            // already reads it, and a number that is presented once for both stacks has to mean the same
            // thing in both. Read per launch, so a change applies at the next start as well as through
            // refreshQueue().
            val slots = downloadPreferences.downloadSlots().get()
            val activeDownloadsFlow = combine(queueState, queueRevision) { queue, _ -> queue }
                .transformLatest { queue ->
                    while (true) {
                        val activeDownloads = queue.asSequence()
                            .filter {
                                it.status.value <= MangaDownload.State.DOWNLOADING.value
                            } // Ignore completed downloads, leave them in the queue
                            .groupBy { it.source }
                            .toList().take(slots.coerceIn(1, MAX_SLOTS))
                            .map { (_, downloads) -> downloads.first() }
                        emit(activeDownloads)

                        if (activeDownloads.isEmpty()) break
                        // Suspend until a download enters the ERROR state
                        val activeDownloadsErroredFlow =
                            combine(activeDownloads.map(MangaDownload::statusFlow)) { states ->
                                states.contains(MangaDownload.State.ERROR)
                            }.filter { it }
                        activeDownloadsErroredFlow.first()
                    }
                }.distinctUntilChanged()

            // Use supervisorScope to cancel child jobs when the downloader job is cancelled
            supervisorScope {
                val downloadJobs = mutableMapOf<MangaDownload, Job>()

                activeDownloadsFlow.collectLatest { activeDownloads ->
                    val downloadJobsToStop = downloadJobs.filter { it.key !in activeDownloads }
                    downloadJobsToStop.forEach { (download, job) ->
                        job.cancel()
                        downloadJobs.remove(download)
                    }

                    val downloadsToStart = activeDownloads.filter { it !in downloadJobs }
                    downloadsToStart.forEach { download ->
                        downloadJobs[download] = launchDownloadJob(download)
                    }
                }
            }
        }
        job.invokeOnCompletion {
            // Only this job clears the reference, so an older one finishing late does not forget a
            // newer one.
            if (downloaderJob === job) {
                downloaderJob = null
            }
        }
        downloaderJob = job
        if (job.isCompleted && downloaderJob === job) {
            downloaderJob = null
        }
    }

    private fun CoroutineScope.launchDownloadJob(download: MangaDownload) = launchIO {
        try {
            downloadChapter(download)

            // Remove successful download from queue
            if (download.status == MangaDownload.State.DOWNLOADED) {
                removeFromQueue(download)
            }
            // A queue that drains after a row failed is not a queue that was paused: the error is
            // the last word, and a «paused» card with a Resume that retries the same dead link says
            // the opposite of it.
            if (areAllDownloadsFinished()) {
                stop(failed = queueState.value.any { it.status == MangaDownload.State.ERROR })
            }
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            logcat(LogPriority.ERROR, e)
            notifier.onError(e.message)
            // The downloader gave up on this row, which is what the failed flag is for: it marks that
            // row ERROR and leaves the «paused» card alone. The row is named, so the other rows that
            // were transferring are not marked failed with it.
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
        downloaderJob?.cancel()
    }

    /**
     * Creates a download object for every chapter and adds them to the downloads queue.
     *
     * @param manga the manga of the chapters to download.
     * @param chapters the list of chapters to download.
     * @param autoStart whether to start the downloader after enqueing the chapters.
     */
    fun queueChapters(manga: Manga, chapters: List<Chapter>, autoStart: Boolean) {
        if (chapters.isEmpty()) return

        val source = sourceManager.get(manga.source) as? HttpSource ?: return
        // Not «the queue is empty»: a failed row and a row he paused stay in the queue on purpose,
        // so after one failure every later Download tap queued silently with nothing running it.
        val nothingRunnable = queueState.value.none {
            it.status == MangaDownload.State.QUEUE || it.status == MangaDownload.State.DOWNLOADING
        }
        val chaptersToQueue = chapters.asSequence()
            // Filter out those already downloaded.
            .filter { provider.findChapterDir(it.name, it.scanlator, manga.title, source) == null }
            // Add chapters to queue from the start.
            .sortedByDescending { it.sourceOrder }
            // Filter out those already enqueued.
            .filter { chapter -> queueState.value.none { it.chapter.id == chapter.id } }
            // Create a download for each one.
            .map { MangaDownload(source, manga, it) }
            .toList()

        if (chaptersToQueue.isNotEmpty()) {
            addAllToQueue(chaptersToQueue)

            // Start downloader if needed
            if (autoStart && nothingRunnable) {
                val queuedDownloads = queueState.value.count { it: MangaDownload -> it.source !is UnmeteredSource }
                val maxDownloadsFromSource = queueState.value
                    .groupBy { it.source }
                    .filterKeys { it !is UnmeteredSource }
                    .maxOfOrNull { it.value.size }
                    ?: 0
                if (
                    queuedDownloads > DOWNLOADS_QUEUED_WARNING_THRESHOLD ||
                    maxDownloadsFromSource > CHAPTERS_PER_SOURCE_QUEUE_WARNING_THRESHOLD
                ) {
                    notifier.onWarning(
                        context.stringResource(AYMR.strings.download_queue_size_warning),
                        WARNING_NOTIF_TIMEOUT_MS,
                        NotificationHandler.openUrl(context, MangaLibraryUpdateNotifier.HELP_WARNING_URL),
                    )
                }
                MangaDownloadJob.start(context)
            }
        }
    }

    /**
     * Downloads a chapter.
     *
     * @param download the chapter to be downloaded.
     */
    private suspend fun downloadChapter(download: MangaDownload) {
        // Everything is inside the try, including getting the folder and creating it: those two threw
        // out of this function into the caller's catch, which stops the whole downloader - so revoking
        // the download folder's permission with ten chapters queued left one red row and nine that
        // looked queued and never ran.
        try {
            val mangaDir = provider.getMangaDir(download.manga.title, download.source)

            val availSpace = DiskUtil.getAvailableStorageSpace(mangaDir)
            if (availSpace != -1L && availSpace < MIN_DISK_SPACE) {
                download.status = MangaDownload.State.ERROR
                notifier.onError(
                    context.stringResource(AYMR.strings.download_insufficient_space),
                    download.chapter.name,
                    download.manga.title,
                    download.manga.id,
                )
                return
            }

            val chapterDirname = provider.getChapterDirName(download.chapter.name, download.chapter.scanlator)
            val tmpDir = mangaDir.createDirectory(chapterDirname + TMP_DIR_SUFFIX)!!

            // If the page list already exists, start from the file
            val pageList = download.pages ?: run {
                // Otherwise, pull page list from network and add them to download object
                val pages = download.source.getPageList(download.chapter.toSChapter())

                if (pages.isEmpty()) {
                    throw Exception(context.stringResource(MR.strings.page_list_empty_error))
                }
                // Don't trust index from source
                val reIndexedPages = pages.mapIndexed { index, page ->
                    Page(
                        index,
                        page.url,
                        page.imageUrl,
                        page.uri,
                    )
                }
                download.pages = reIndexedPages
                reIndexedPages
            }

            val dataSaver = if (sourcePreferences.dataSaverDownloader().get()) {
                DataSaver(download.source, sourcePreferences)
            } else {
                DataSaver.NoOp
            }

            // Delete all temporary (unfinished) files
            tmpDir.listFiles()
                ?.filter { it.extension == "tmp" }
                ?.forEach { it.delete() }

            download.status = MangaDownload.State.DOWNLOADING

            // Start downloading images, consider we can have downloaded images already
            // Concurrently do 2 pages at a time
            pageList.asFlow()
                .flatMapMerge(concurrency = 2) { page ->
                    flow {
                        // Fetch image URL if necessary
                        if (page.imageUrl.isNullOrEmpty()) {
                            page.status = Page.State.LOAD_PAGE
                            try {
                                page.imageUrl = download.source.getImageUrl(page)
                            } catch (e: Throwable) {
                                page.status = Page.State.ERROR
                            }
                        }

                        withIOContext { getOrDownloadImage(page, download, tmpDir, dataSaver) }
                        emit(page)
                    }.flowOn(Dispatchers.IO)
                }
                .collect {
                    // Do when page is downloaded.
                    notifier.onProgressChange(download)
                }

            // Do after download completes
            if (!isDownloadSuccessful(download, tmpDir)) {
                download.status = MangaDownload.State.ERROR
                // Said out loud, like the catch below: the drain path deliberately posts no paused or
                // completed card when something failed, so this failure was shown nowhere at all.
                notifier.onError(
                    context.stringResource(AYMR.strings.download_error),
                    download.chapter.name,
                    download.manga.title,
                    download.manga.id,
                )
                return
            }

            createComicInfoFile(
                tmpDir,
                download.manga,
                download.chapter,
                download.source,
            )

            // Only rename the directory if it's downloaded
            if (downloadPreferences.saveChaptersAsCBZ().get()) {
                archiveChapter(mangaDir, chapterDirname, tmpDir)
            } else {
                tmpDir.renameTo(chapterDirname)
            }
            cache.addChapter(chapterDirname, mangaDir, download.manga)

            DiskUtil.createNoMediaFile(tmpDir, context)

            download.status = MangaDownload.State.DOWNLOADED
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            // If the page list threw, it will resume here
            logcat(LogPriority.ERROR, error)
            download.status = MangaDownload.State.ERROR
            notifier.onError(error.message, download.chapter.name, download.manga.title, download.manga.id)
        }
    }

    /**
     * Gets the image from the filesystem if it exists or downloads it otherwise.
     *
     * @param page the page to download.
     * @param download the download of the page.
     * @param tmpDir the temporary directory of the download.
     */
    private suspend fun getOrDownloadImage(
        page: Page,
        download: MangaDownload,
        tmpDir: UniFile,
        dataSaver: DataSaver,
    ) {
        // If the image URL is empty, do nothing
        if (page.imageUrl == null) {
            return
        }

        val digitCount = (download.pages?.size ?: 0).toString().length.coerceAtLeast(3)
        val filename = "%0${digitCount}d".format(Locale.ENGLISH, page.number)
        val tmpFile = tmpDir.findFile("$filename.tmp")

        // Delete temp file if it exists
        tmpFile?.delete()

        // Try to find the image file
        val imageFile = tmpDir.listFiles()?.firstOrNull {
            it.name!!.startsWith("$filename.") ||
                it.name!!.startsWith(
                    "${filename}__001",
                )
        }

        try {
            // If the image is already downloaded, do nothing. Otherwise download from network
            val file = when {
                imageFile != null -> imageFile
                chapterCache.isImageInCache(page.imageUrl!!) -> copyImageFromCache(
                    chapterCache.getImageFile(page.imageUrl!!),
                    tmpDir,
                    filename,
                )
                else -> downloadImage(page, download.source, tmpDir, filename, dataSaver)
            }

            // When the page is ready, set page path, progress (just in case) and status
            splitTallImageIfNeeded(page, tmpDir)
            page.uri = file.uri
            page.progress = 100
            page.status = Page.State.READY
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            // Mark this page as error and allow to download the remaining
            page.progress = 0
            page.status = Page.State.ERROR
            notifier.onError(e.message, download.chapter.name, download.manga.title, download.manga.id)
        }
    }

    /**
     * Downloads the image from network to a file in tmpDir.
     *
     * @param page the page to download.
     * @param source the source of the page.
     * @param tmpDir the temporary directory of the download.
     * @param filename the filename of the image.
     */
    private suspend fun downloadImage(
        page: Page,
        source: HttpSource,
        tmpDir: UniFile,
        filename: String,
        dataSaver: DataSaver,
    ): UniFile {
        page.status = Page.State.DOWNLOAD_IMAGE
        page.progress = 0
        return flow {
            val response = source.getImage(page, dataSaver)
            val file = tmpDir.createFile("$filename.tmp")!!
            try {
                throttler.apply {
                    bytesPerSecond(downloadPreferences.downloadSpeedLimit().get().toLong() * 1024)
                }
                val throttledSource = throttler.source(response.body.source()).buffer()
                throttledSource.saveTo(file.openOutputStream())
                throttledSource.close()
                val extension = getImageExtension(response, file)
                file.renameTo("$filename.$extension")
            } catch (e: Exception) {
                response.close()
                file.delete()
                throw e
            }
            emit(file)
        }
            // Retry 3 times, waiting 2, 4 and 8 seconds between attempts.
            .retryWhen { _, attempt ->
                if (attempt < 3) {
                    delay((2L shl attempt.toInt()) * 1000)
                    true
                } else {
                    false
                }
            }
            .flowOn(Dispatchers.IO)
            .first()
    }

    /**
     * Copies the image from cache to file in tmpDir.
     *
     * @param cacheFile the file from cache.
     * @param tmpDir the temporary directory of the download.
     * @param filename the filename of the image.
     */
    private fun copyImageFromCache(cacheFile: File, tmpDir: UniFile, filename: String): UniFile {
        val tmpFile = tmpDir.createFile("$filename.tmp")!!
        cacheFile.inputStream().use { input ->
            tmpFile.openOutputStream().use { output ->
                input.copyTo(output)
            }
        }
        val extension = ImageUtil.findImageType(cacheFile.inputStream()) ?: return tmpFile
        tmpFile.renameTo("$filename.${extension.extension}")
        cacheFile.delete()
        return tmpFile
    }

    /**
     * Returns the extension of the downloaded image from the network response, or if it's null,
     * analyze the file. If everything fails, assume it's a jpg.
     *
     * @param response the network response of the image.
     * @param file the file where the image is already downloaded.
     */
    private fun getImageExtension(response: Response, file: UniFile): String {
        val mime = response.body.contentType()?.run { if (type == "image") "image/$subtype" else null }
        return ImageUtil.getExtensionFromMimeType(mime) { file.openInputStream() }
    }

    private fun splitTallImageIfNeeded(page: Page, tmpDir: UniFile) {
        if (!downloadPreferences.splitTallImages().get()) return

        try {
            val filenamePrefix = "%03d".format(Locale.ENGLISH, page.number)
            val imageFile = tmpDir.listFiles()?.firstOrNull { it.name.orEmpty().startsWith(filenamePrefix) }
                ?: error(context.stringResource(MR.strings.download_notifier_split_page_not_found, page.number))

            // If the original page was previously split, then skip
            if (imageFile.name.orEmpty().startsWith("${filenamePrefix}__")) return

            ImageUtil.splitTallImage(tmpDir, imageFile, filenamePrefix)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to split downloaded image" }
        }
    }

    /**
     * Checks if the download was successful.
     *
     * @param download the download to check.
     * @param tmpDir the directory where the download is currently stored.
     */
    private fun isDownloadSuccessful(
        download: MangaDownload,
        tmpDir: UniFile,
    ): Boolean {
        // Page list hasn't been initialized
        val downloadPageCount = download.pages?.size ?: return false
        // Ensure that all pages have been downloaded
        if (download.downloadedImages != downloadPageCount) {
            return false
        }
        // Ensure that the chapter folder has all the pages
        val downloadedImagesCount = tmpDir.listFiles().orEmpty().count {
            val fileName = it.name.orEmpty()
            when {
                fileName in listOf(COMIC_INFO_FILE, NOMEDIA_FILE) -> false
                fileName.endsWith(".tmp") -> false
                // Only count the first split page and not the others
                fileName.contains("__") && !fileName.endsWith("__001.jpg") -> false
                else -> true
            }
        }
        return downloadedImagesCount == downloadPageCount
    }

    /**
     * Archive the chapter pages as a CBZ.
     */
    private fun archiveChapter(
        mangaDir: UniFile,
        dirname: String,
        tmpDir: UniFile,
    ) {
        val zip = mangaDir.createFile("$dirname.cbz$TMP_DIR_SUFFIX")!!
        ZipWriter(context, zip).use { writer ->
            tmpDir.listFiles()?.forEach { file ->
                writer.write(file)
            }
        }
        zip.renameTo("$dirname.cbz")
        tmpDir.delete()
    }

    /**
     * Creates a ComicInfo.xml file inside the given directory.
     */
    private suspend fun createComicInfoFile(
        dir: UniFile,
        manga: Manga,
        chapter: Chapter,
        source: HttpSource,
    ) {
        val categories = getCategories.await(manga.id).map { it.name.trim() }.takeUnless { it.isEmpty() }
        val urls = getMangaTracks.await(manga.id)
            .mapNotNull { track ->
                track.remoteUrl.takeUnless { url -> url.isBlank() }?.trim()
            }
            .plus(source.getChapterUrl(chapter.toSChapter()).trim())
            .distinct()

        val comicInfo = getComicInfo(
            manga,
            chapter,
            urls,
            categories,
            source.name,
        )

        // Remove the old file
        dir.findFile(COMIC_INFO_FILE)?.delete()
        dir.createFile(COMIC_INFO_FILE)!!.openOutputStream().use {
            val comicInfoString = xml.encodeToString(ComicInfo.serializer(), comicInfo)
            it.write(comicInfoString.toByteArray())
        }
    }

    /**
     * Returns true if all the queued downloads are in DOWNLOADED or ERROR state.
     */
    private fun areAllDownloadsFinished(): Boolean {
        return queueState.value.none {
            it.status.value <= MangaDownload.State.DOWNLOADING.value ||
                // A row he paused is not work this job is doing. Counting it as unfinished kept the
                // downloader, the worker and its notification alive for ever after a pause; a row
                // the network paused still keeps it alive, because that one is waiting for it.
                (it.status == MangaDownload.State.PAUSED && !it.pausedByUser)
        }
    }

    private fun addAllToQueue(downloads: List<MangaDownload>) {
        _queueState.update {
            // Deduped before anything is written: the write used to come first, so memory kept the old
            // row and the file got the new one, and a restart could turn an ERROR row back into QUEUE.
            val known = it.mapTo(mutableSetOf()) { download -> download.chapter.id }
            val added = downloads.filterNot { download -> download.chapter.id in known }
            added.forEach { download ->
                // A download restored as paused stays paused, and one the downloader gave up on
                // stays given up on: this line runs on restore and on every reorder, and setting an
                // ERROR row back to QUEUE rewrote failed=false and retried it on the next start -
                // which is what made everything the store now keeps pointless.
                if (download.status != MangaDownload.State.PAUSED &&
                    download.status != MangaDownload.State.ERROR &&
                    // A finished row is not work: a reorder racing removeFromQueue used to bring a
                    // downloaded chapter back as queued, download it again and write that down.
                    download.status != MangaDownload.State.DOWNLOADED
                ) {
                    download.status = MangaDownload.State.QUEUE
                }
            }
            store.addAll(added)
            it + added
        }
    }

    private fun removeFromQueue(download: MangaDownload) {
        _queueState.update {
            store.remove(download)
            if (download.status == MangaDownload.State.DOWNLOADING || download.status == MangaDownload.State.QUEUE) {
                download.status = MangaDownload.State.NOT_DOWNLOADED
            }
            it - download
        }
    }

    private inline fun removeFromQueueIf(predicate: (MangaDownload) -> Boolean) {
        _queueState.update { queue ->
            val downloads = queue.filter { predicate(it) }
            store.removeAll(downloads)
            downloads.forEach { download ->
                if (download.status == MangaDownload.State.DOWNLOADING ||
                    download.status == MangaDownload.State.QUEUE
                ) {
                    download.status = MangaDownload.State.NOT_DOWNLOADED
                }
            }
            queue - downloads
        }
    }

    fun removeFromQueue(chapters: List<Chapter>) {
        val chapterIds = chapters.map { it.id }
        removeFromQueueIf { it.chapter.id in chapterIds }
    }

    fun removeFromQueue(manga: Manga) {
        removeFromQueueIf { it.manga.id == manga.id }
    }

    private fun internalClearQueue(removed: List<MangaDownload>) {
        _queueState.update { current ->
            // The caller names what it dropped, worked out from the snapshot it built its list from. It
            // is not inferred from this live queue: a row that arrived after that snapshot - the
            // restore, queueChapters on IO, another screen - is not leaving, and inferring it deleted
            // the row from the file for good.
            current.forEach { download ->
                if (download.status == MangaDownload.State.DOWNLOADING ||
                    download.status == MangaDownload.State.QUEUE
                ) {
                    download.status = MangaDownload.State.NOT_DOWNLOADED
                }
            }
            store.removeAll(removed)
            emptyList()
        }
    }

    fun updateQueue(downloads: List<MangaDownload>, snapshot: List<MangaDownload> = queueState.value) {
        // The state flow, not the flow itself: comparing a StateFlow with a list is never true, so
        // every reorder paused the queue, cleared it and refilled it - killing the transfer in flight
        // even when nothing had moved.
        if (queueState.value == downloads) return

        val wasRunning = isRunning

        if (downloads.isEmpty()) {
            // Not «the queue is empty»: the caller can build an empty list from a store that still has
            // rows - a drag whose rows had all already left. Clearing the whole file belongs to the
            // Clear control and nowhere else, so this goes through the normal path, which removes only
            // the rows that actually left.
            // An empty list from a reorder leaves the rows alone: stop() with no reason is «his own
            // pause-all», which turned every queued row into a pause of his and cancelled the worker.
            return
        }

        // The snapshot the caller built its list from, handed in: comparing against this queue instead
        // deleted a row that arrived since - the restore, queueChapters, another screen - from the file
        // for good.
        val removed = snapshot.filter { old -> downloads.none { it.chapter.id == old.chapter.id } }
        // The other direction, which nothing guarded: a chapter that was queued between the caller
        // building its list and the drop is in neither the snapshot nor the new list, so clearing the
        // queue reset it and it was never put back - it vanished from the queue, never downloaded, and
        // was cancelled if it was the one transferring. It is carried over to the end of the new queue.
        val arrivedSince = queueState.value.filter { live ->
            snapshot.none { it.chapter.id == live.chapter.id } &&
                downloads.none { it.chapter.id == live.chapter.id }
        }
        pause()
        internalClearQueue(removed)
        addAllToQueue(downloads)
        if (arrivedSince.isNotEmpty()) addAllToQueue(arrivedSince)

        if (wasRunning) {
            // The worker, not this class: it is the only thing that starts the downloader, so the gate
            // and the foreground service are always in the picture.
            MangaDownloadJob.start(context)
        }
    }

    companion object {
        const val TMP_DIR_SUFFIX = "_tmp"
        const val WARNING_NOTIF_TIMEOUT_MS = 30_000L
        const val CHAPTERS_PER_SOURCE_QUEUE_WARNING_THRESHOLD = 15
        private const val DOWNLOADS_QUEUED_WARNING_THRESHOLD = 30
    }
}

/** The same ceiling the anime side and the queue page use for «Maximum downloads». */
private const val MAX_SLOTS = 10

// Arbitrary minimum required space to start a download: 200 MB
private const val MIN_DISK_SPACE = 200L * 1024 * 1024
