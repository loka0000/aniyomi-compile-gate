package eu.kanade.tachiyomi.data.download.manga

import android.content.Context
import eu.kanade.tachiyomi.data.download.manga.model.MangaDownload
import eu.kanade.tachiyomi.source.MangaSource
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.util.size
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.storage.extension
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.source.manga.service.MangaSourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.i18n.MR
import tachiyomi.source.local.entries.manga.LocalMangaSource
import tachiyomi.source.local.io.ArchiveManga
import tachiyomi.source.local.io.manga.LocalMangaSourceFileSystem
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * This class is used to manage chapter downloads in the application. It must be instantiated once
 * and retrieved through dependency injection. You can use this class to queue new chapters or query
 * downloaded chapters.
 */
class MangaDownloadManager(
    private val context: Context,
    private val storageManager: StorageManager = Injekt.get(),
    private val provider: MangaDownloadProvider = Injekt.get(),
    private val cache: MangaDownloadCache = Injekt.get(),
    private val getCategories: GetMangaCategories = Injekt.get(),
    private val sourceManager: MangaSourceManager = Injekt.get(),
    private val downloadPreferences: DownloadPreferences = Injekt.get(),
) {

    /**
     * Downloader whose only task is to download chapters.
     */
    private val downloader = MangaDownloader(context, provider, cache)

    val isRunning: Boolean
        get() = downloader.isRunning

    /**
     * Queue to delay the deletion of a list of chapters until triggered.
     */
    private val pendingDeleter = MangaDownloadPendingDeleter(context)

    val queueState
        get() = downloader.queueState

    // For use by DownloadService only

    /**
     * Whether anything in the queue is waiting rather than paused by him.
     *
     * The worker asks to be run again while there is, which is what makes the queue pick up by
     * itself when the connection comes back - the same answer the anime queue gives.
     */
    val hasResumableDownloads: Boolean
        get() = downloader.queueState.value.any {
            it.status == MangaDownload.State.QUEUE ||
                (it.status == MangaDownload.State.PAUSED && !it.pausedByUser)
        }

    fun downloaderStart() = downloader.start()

    /** Whether the downloader itself is running, for a worker that has to tell "already running" apart. */
    val isDownloaderActive: Boolean
        get() = downloader.isRunning

    /** Whether the store still holds rows the queue could not resolve. */
    val hasStoredRows: Boolean
        get() = downloader.hasStoredRows

    /** How many rows the store holds, including ones this launch could not resolve. */
    val storedRowCount: StateFlow<Int>
        get() = downloader.storedRowCount

    /** Whether the store is still restoring, so the queue page can hold off explaining an empty list. */
    val restoring: StateFlow<Boolean>
        get() = downloader.restoring
    fun downloaderStop(reason: String? = null, failed: Boolean = false) = downloader.stop(reason, failed)

    val isDownloaderRunning
        get() = MangaDownloadJob.isRunningFlow(context)

    /**
     * Tells the downloader to begin downloads.
     */
    fun startDownloads() {
        // No blocking WorkManager query here: getWorkInfosForUniqueWork(...).get() blocks, and this is
        // reached from a broadcast receiver on the notification path. The downloader knows whether it
        // is working; if it is, the rows are already being consumed and the worker is already there.
        // The worker is the only thing that starts the downloader. Nothing to do when it is already
        // working: enqueueing with REPLACE would cancel it.
        if (!downloader.isRunning) {
            MangaDownloadJob.start(context)
        }
    }

    /**
     * «Resume all»: the queue page's own button, and the only thing that carries a paused row on.
     *
     * Everything else that starts the downloader leaves the rows he paused alone, so a drag, a
     * cancel, a new chapter or the library update cannot silently resume one.
     */
    fun resumeAllDownloads() {
        // The button says Resume, so it means «run the whole queue»: lift every pause, retry every
        // failed row, every time. Two reviews pulled the condition that used to be here in opposite
        // directions - any pause suppressed the retry, and a hand pause suppressed it too - and the
        // queue row has no per-row control to fall back on. One behaviour with no state to reason
        // about.
        downloader.resumeAll()
        downloader.retry(downloader.queueState.value)
        startDownloads()
    }

    /**
     * Tells the downloader to pause downloads.
     */
    fun pauseDownloads() {
        downloader.pause()
        downloader.stop()
    }

    /** Tries a download the downloader gave up on again, from what is already on disk. */
    fun retryDownloads(downloads: List<MangaDownload>) {
        downloader.retry(downloads)
        // The rows are queued again by retry(); the worker is what actually runs them.
        startDownloads()
    }

    /**
     * Empties the download queue.
     */
    fun clearQueue() {
        downloader.clearQueue()
        downloader.stop()
    }

    /**
     * Returns the download from queue if the chapter is queued for download
     * else it will return null which means that the chapter is not queued for download
     *
     * @param chapterId the chapter to check.
     */
    fun getQueuedDownloadOrNull(chapterId: Long): MangaDownload? {
        return queueState.value.find { it.chapter.id == chapterId }
    }

    fun startDownloadNow(chapterId: Long) {
        val existingDownload = getQueuedDownloadOrNull(chapterId)
        // «Download this now» clears what stopped the row: start() skips an error and a pause he made
        // by design, so the row used to jump to the top of the queue and nothing downloaded.
        if (existingDownload != null) {
            downloader.requeue(listOf(existingDownload))
            queueState.value.toMutableList().apply {
                remove(existingDownload)
                add(0, existingDownload)
                reorderQueue(this)
            }
            startDownloads()
            return
        }
        // Building the download reads the chapter from the database. Doing that with runBlocking on the
        // caller's thread made this button block the series page it was pressed on.
        launchIO {
            val toAdd = MangaDownload.fromChapterId(chapterId) ?: return@launchIO
            downloader.requeue(listOf(toAdd))
            queueState.value.toMutableList().apply {
                add(0, toAdd)
                reorderQueue(this)
            }
            startDownloads()
        }
    }

    /**
     * Looks at the queue again with the numbers as they are now, so a change to how many downloads run at
     * once takes effect there and then instead of at the next start of the app. The setting is shared with
     * the anime queue and the control that changes it lives on the anime page, so it is called from there
     * for both stacks.
     */
    fun refreshQueue() {
        if (!downloader.isRunning) return
        downloader.pause()
        startDownloads()
    }

    /**
     * Reorders the download queue.
     *
     * @param downloads value to set the download queue to
     */
    fun reorderQueue(downloads: List<MangaDownload>, snapshot: List<MangaDownload> = queueState.value) {
        downloader.updateQueue(downloads, snapshot)
    }

    /**
     * Tells the downloader to enqueue the given list of chapters.
     *
     * @param manga the manga of the chapters.
     * @param chapters the list of chapters to enqueue.
     * @param autoStart whether to start the downloader after enqueing the chapters.
     */
    fun downloadChapters(manga: Manga, chapters: List<Chapter>, autoStart: Boolean = true) {
        downloader.queueChapters(manga, chapters, autoStart)
    }

    /**
     * Tells the downloader to enqueue the given list of downloads at the start of the queue.
     *
     * @param downloads the list of downloads to enqueue.
     */
    fun addDownloadsToStartOfQueue(downloads: List<MangaDownload>) {
        if (downloads.isEmpty()) return
        queueState.value.toMutableList().apply {
            addAll(0, downloads)
            reorderQueue(this)
        }
        // The downloader's own flag, not a blocking WorkManager query: getWorkInfosForUniqueWork(...).get()
        // here blocks on WorkManager's database, and this is reached from the reader-close and
        // player-close paths on the main thread. The anime side already reads the flag.
        if (!downloader.isRunning) startDownloads()
    }

    /**
     * Builds the page list of a downloaded chapter.
     *
     * @param source the source of the chapter.
     * @param manga the manga of the chapter.
     * @param chapter the downloaded chapter.
     * @return the list of pages from the chapter.
     */
    fun buildPageList(source: MangaSource, manga: Manga, chapter: Chapter): List<Page> {
        val chapterDir = provider.findChapterDir(
            chapter.name,
            chapter.scanlator,
            manga.title,
            source,
        )
        val files = chapterDir?.listFiles().orEmpty()
            .filter { it.isFile && ImageUtil.isImage(it.name) { it.openInputStream() } }

        if (files.isEmpty()) {
            throw Exception(context.stringResource(MR.strings.page_list_empty_error))
        }
        return files.sortedBy { it.name }
            .mapIndexed { i, file ->
                Page(i, uri = file.uri).apply { status = Page.State.READY }
            }
    }

    /**
     * Returns true if the chapter is downloaded.
     *
     * @param chapterName the name of the chapter to query.
     * @param chapterScanlator scanlator of the chapter to query
     * @param mangaTitle the title of the manga to query.
     * @param sourceId the id of the source of the chapter.
     * @param skipCache whether to skip the directory cache and check in the filesystem.
     */
    fun isChapterDownloaded(
        chapterName: String,
        chapterScanlator: String?,
        mangaTitle: String,
        sourceId: Long,
        skipCache: Boolean = false,
    ): Boolean {
        return cache.isChapterDownloaded(
            chapterName,
            chapterScanlator,
            mangaTitle,
            sourceId,
            skipCache,
        )
    }

    /**
     * Returns the amount of downloaded chapters.
     */
    fun getDownloadCount(): Int {
        return cache.getTotalDownloadCount()
    }

    /**
     * Returns the amount of downloaded/local chapters for a manga.
     *
     * @param manga the manga to check.
     */
    fun getDownloadCount(manga: Manga): Int {
        return if (manga.source == LocalMangaSource.ID) {
            LocalMangaSourceFileSystem(storageManager).getFilesInMangaDirectory(manga.url)
                .count { it.isDirectory || ArchiveManga.isSupported(it) }
        } else {
            cache.getDownloadCount(manga)
        }
    }

    /**
     * Returns the size of downloaded chapters.
     */
    fun getDownloadSize(): Long {
        return cache.getTotalDownloadSize()
    }

    /**
     * Returns the size of downloaded/local episodes for an manga.
     *
     * @param manga the manga to check.
     */
    fun getDownloadSize(manga: Manga): Long {
        return if (manga.source == LocalMangaSource.ID) {
            LocalMangaSourceFileSystem(storageManager).getMangaDirectory(manga.url)
                ?.size() ?: 0L
        } else {
            cache.getDownloadSize(manga)
        }
    }

    fun cancelQueuedDownloads(downloads: List<MangaDownload>) {
        removeFromDownloadQueue(downloads.map { it.chapter })
    }

    /**
     * Deletes the directories of a list of downloaded chapters.
     *
     * @param chapters the list of chapters to delete.
     * @param manga the manga of the chapters.
     * @param source the source of the chapters.
     */
    fun deleteChapters(
        chapters: List<Chapter>,
        manga: Manga,
        source: MangaSource,
        onRead: Boolean = false,
    ) {
        launchIO {
            deleteChaptersNow(chapters, manga, source, onRead)
        }
    }

    /**
     * The deletion itself, answering what is no longer on disk.
     *
     * The pending store keeps everything that is not in that answer for the next try, so a chapter
     * whose file survived a failure is not forgotten.
     */
    private suspend fun deleteChaptersNow(
        chapters: List<Chapter>,
        manga: Manga,
        source: MangaSource,
        onRead: Boolean,
    ): DeleteResult {
        val filteredChapters = getChaptersToDelete(chapters, manga, onRead)
        val skipped = chapters.filterNot { chapter -> filteredChapters.any { it.id == chapter.id } }
        if (filteredChapters.isEmpty()) {
            return DeleteResult(emptyList(), skipped)
        }

        // A throw from the provider used to escape into the coroutine and leave the pending record
        // half-updated; the anime twin catches it for the same reason.
        return try {
            deleteChapterDirs(filteredChapters, manga, source)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logcat(LogPriority.ERROR, e) { "Could not delete the downloaded chapters" }
            DeleteResult(emptyList(), skipped)
        }.let { DeleteResult(it.removed, skipped) }
    }

    /** The folders of [filteredChapters], and what is really gone afterwards. */
    private suspend fun deleteChapterDirs(
        filteredChapters: List<Chapter>,
        manga: Manga,
        source: MangaSource,
    ): DeleteResult {
        removeFromDownloadQueue(filteredChapters)

        val (mangaDir, chapterDirs) = provider.findChapterDirs(filteredChapters, manga, source)
        chapterDirs.forEach { it.delete() }

        // What is really gone, asked of the disk. The cache cannot answer this: it is what says a
        // file is downloaded, and it was being cleared for every chapter before anything was asked,
        // so the answer was always «gone» - a folder that would not delete lost its pending record
        // for ever, and every screen said «not downloaded» about a file that was still on the phone
        // and that the downloader then refused to fetch again.
        val removed = filteredChapters.filterNot {
            isChapterDownloaded(it.name, it.scanlator, manga.title, manga.source, skipCache = true)
        }
        if (removed.isNotEmpty()) cache.removeChapters(removed, manga)

        // Delete manga directory if empty
        if (mangaDir?.listFiles()?.isEmpty() == true) {
            deleteManga(manga, source, removeQueued = false)
        }

        return DeleteResult(removed, emptyList())
    }

    /** What a deletion did: the chapters whose files are gone, and the ones the rules kept. */
    data class DeleteResult(
        val removed: List<Chapter>,
        val skipped: List<Chapter>,
    )

    /**
     * Deletes the directory of a downloaded manga.
     *
     * @param manga the manga to delete.
     * @param source the source of the manga.
     * @param removeQueued whether to also remove queued downloads.
     */
    fun deleteManga(manga: Manga, source: MangaSource, removeQueued: Boolean = true) {
        launchIO {
            if (removeQueued) {
                downloader.removeFromQueue(manga)
            }
            provider.findMangaDir(manga.title, source)?.delete()
            cache.removeManga(manga)

            // Delete source directory if empty
            val sourceDir = provider.findSourceDir(source)
            if (sourceDir?.listFiles()?.isEmpty() == true) {
                sourceDir.delete()
                cache.removeSource(source)
            }
        }
    }

    private fun removeFromDownloadQueue(chapters: List<Chapter>) {
        val wasRunning = downloader.isRunning
        if (wasRunning) {
            downloader.pause()
        }

        downloader.removeFromQueue(chapters)

        if (wasRunning) {
            if (queueState.value.isEmpty()) {
                downloader.stop()
            } else if (queueState.value.isNotEmpty()) {
                startDownloads()
            }
        }
    }

    /**
     * Adds a list of chapters to be deleted later.
     *
     * @param chapters the list of chapters to delete.
     * @param manga the manga of the chapters.
     */
    suspend fun enqueueChaptersToDelete(chapters: List<Chapter>, manga: Manga) {
        // A read path: every caller queues a chapter because it has just been read - the reader when
        // it closes, the notification's mark-as-read. The flag says so, so the excluded category and
        // the bookmark rule still apply here.
        pendingDeleter.addChapters(getChaptersToDelete(chapters, manga, onRead = true), manga)
    }

    /**
     * Triggers the execution of the deletion of pending chapters.
     */
    fun deletePendingChapters() {
        val pendingChapters = pendingDeleter.getPendingChapters()
        launchIO {
            for ((manga, chapters) in pendingChapters) {
                // A series whose extension is gone stays in the store rather than being dropped: it
                // cannot be deleted without the extension, and forgetting it here left the file on
                // disk for ever with nothing left to say it was meant to go.
                val source = sourceManager.get(manga.source) ?: continue
                // Only what has actually gone is forgotten: the record used to be dropped the moment
                // the deletion was started, and a deletion that failed took the only note of the
                // file with it.
                val result = deleteChaptersNow(chapters, manga, source, onRead = true)
                // The ones the rules kept are settled too: retrying them would never take the file,
                // and a pending record that is never cleared is one that is retried on every close.
                pendingDeleter.removeDeleted(manga.id, (result.removed + result.skipped).map { it.id })
            }
        }
    }

    /**
     * Renames source download folder
     *
     * @param oldSource the old source.
     * @param newSource the new source.
     */
    fun renameSource(oldSource: MangaSource, newSource: MangaSource) {
        val oldFolder = provider.findSourceDir(oldSource) ?: return
        val newName = provider.getSourceDirName(newSource)

        if (oldFolder.name == newName) return

        val capitalizationChanged = oldFolder.name.equals(newName, ignoreCase = true)
        if (capitalizationChanged) {
            val tempName = newName + MangaDownloader.TMP_DIR_SUFFIX
            if (!oldFolder.renameTo(tempName)) {
                logcat(LogPriority.ERROR) { "Failed to rename source download folder: ${oldFolder.name}" }
                return
            }
        }

        if (!oldFolder.renameTo(newName)) {
            logcat(LogPriority.ERROR) { "Failed to rename source download folder: ${oldFolder.name}" }
        }
    }

    /**
     * Renames an already downloaded chapter
     *
     * @param source the source of the manga.
     * @param manga the manga of the chapter.
     * @param oldChapter the existing chapter with the old name.
     * @param newChapter the target chapter with the new name.
     */
    suspend fun renameChapter(
        source: MangaSource,
        manga: Manga,
        oldChapter: Chapter,
        newChapter: Chapter,
    ) {
        val oldNames = provider.getValidChapterDirNames(oldChapter.name, oldChapter.scanlator)
        val mangaDir = provider.getMangaDir(manga.title, source)

        // Assume there's only 1 version of the chapter name formats present
        val oldDownload = oldNames.asSequence()
            .mapNotNull { mangaDir.findFile(it) }
            .firstOrNull() ?: return

        var newName = provider.getChapterDirName(newChapter.name, newChapter.scanlator)
        if (oldDownload.isFile && oldDownload.extension == "cbz") {
            newName += ".cbz"
        }

        if (oldDownload.name == newName) return

        if (oldDownload.renameTo(newName)) {
            cache.removeChapter(oldChapter, manga)
            cache.addChapter(newName, mangaDir, manga)
        } else {
            logcat(LogPriority.ERROR) { "Could not rename downloaded chapter: ${oldNames.joinToString()}" }
        }
    }

    /**
     * The files [deleteChapters] would really take for these chapters: the same filters it applies,
     * and only the ones that have a file on disk.
     *
     * The confirmation asks with this number, so it names what will go instead of the size of the
     * selection, and a mark-read that deletes nothing asks nothing.
     */
    suspend fun chaptersThatWouldBeDeleted(
        chapters: List<Chapter>,
        manga: Manga,
        onRead: Boolean = false,
    ): List<Chapter> {
        // Asked of the disk, the same way the deletion asks: the in-memory cache is what the
        // confirmation and the deletion disagreed through - a cold or stale cache meant a silent
        // deletion with no confirmation, or a dialog promising a deletion that removes nothing.
        return getChaptersToDelete(chapters, manga, onRead)
            .filter {
                isChapterDownloaded(it.name, it.scanlator, manga.title, manga.source, skipCache = true)
            }
    }

    private suspend fun getChaptersToDelete(
        chapters: List<Chapter>,
        manga: Manga,
        onRead: Boolean,
    ): List<Chapter> {
        // Retrieve the categories that are set to exclude from being deleted on read
        val categoriesToExclude = downloadPreferences.removeExcludeCategories().get().map(
            String::toLong,
        )

        val categoriesForManga = getCategories.await(manga.id)
            .map { it.id }
            .ifEmpty { listOf(0) }
        // Both rules below are rules about a read, and they were applied to every deletion: an
        // explicit delete of a bookmarked chapter then did nothing at all - the list came back
        // empty, no confirmation appeared, and the file stayed with nothing said. The anime side
        // separates the two with its onRead flag for exactly this.
        val filteredCategoryManga =
            if (onRead && categoriesForManga.intersect(categoriesToExclude).isNotEmpty()) {
                chapters.filterNot { it.read }
            } else {
                chapters
            }

        return if (onRead && !downloadPreferences.removeBookmarkedChapters().get()) {
            filteredCategoryManga.filterNot { it.bookmark }
        } else {
            filteredCategoryManga
        }
    }

    fun statusFlow(): Flow<MangaDownload> = queueState
        .flatMapLatest { downloads ->
            downloads
                .map { download ->
                    download.statusFlow.drop(1).map { download }
                }
                .merge()
        }
        .onStart {
            emitAll(
                queueState.value.filter { download -> download.status == MangaDownload.State.DOWNLOADING }.asFlow(),
            )
        }

    fun progressFlow(): Flow<MangaDownload> = queueState
        .flatMapLatest { downloads ->
            downloads
                .map { download ->
                    download.progressFlow.drop(1).map { download }
                }
                .merge()
        }
        .onStart {
            emitAll(
                queueState.value.filter { download -> download.status == MangaDownload.State.DOWNLOADING }
                    .asFlow(),
            )
        }
}
