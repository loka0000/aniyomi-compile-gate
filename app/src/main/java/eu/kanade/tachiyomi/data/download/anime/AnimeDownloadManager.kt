package eu.kanade.tachiyomi.data.download.anime

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload
import eu.kanade.tachiyomi.source.anime.AnimeVideosSource
import eu.kanade.tachiyomi.source.anime.isVideosFolder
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
import kotlinx.coroutines.runBlocking
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.repository.EpisodeRepository
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.source.local.entries.anime.LocalAnimeSource
import tachiyomi.source.local.io.ArchiveAnime
import tachiyomi.source.local.io.anime.LocalAnimeSourceFileSystem
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * This class is used to manage episode downloads in the application. It must be instantiated once
 * and retrieved through dependency injection. You can use this class to queue new episodes or query
 * downloaded episodes.
 */
class AnimeDownloadManager(
    private val context: Context,
    private val storageManager: StorageManager = Injekt.get(),
    private val provider: AnimeDownloadProvider = Injekt.get(),
    private val cache: AnimeDownloadCache = Injekt.get(),
    private val getCategories: GetAnimeCategories = Injekt.get(),
    private val sourceManager: AnimeSourceManager = Injekt.get(),
    private val downloadPreferences: DownloadPreferences = Injekt.get(),
) {

    /**
     * Downloader whose only task is to download episodes.
     */
    private val downloader = AnimeDownloader(context, provider, cache, sourceManager)

    val isRunning: Boolean
        get() = downloader.isRunning

    /**
     * Queue to delay the deletion of a list of episodes until triggered.
     */
    private val pendingDeleter = AnimeDownloadPendingDeleter(context)

    val queueState
        get() = downloader.queueState

    // For use by DownloadService only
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
    fun downloaderStop(reason: String? = null) = downloader.stop(reason)

    val isDownloaderRunning
        get() = AnimeDownloadJob.isRunningFlow(context)

    /** Changes whenever a row's status moved, for flows derived from the queue. */
    val queueRevision: StateFlow<Long>
        get() = downloader.revision

    /**
     * Rows still waiting to be downloaded: queued ones, and ones the world paused rather than him -
     * the network going, the wifi-only rule, the schedule.
     *
     * The worker asks to be run again while there are any, which is what makes the queue pick up by
     * itself when the connection comes back. A row he paused is not one of these.
     */
    val hasResumableDownloads: Boolean
        get() = downloader.queueState.value.any {
            it.status == AnimeDownload.State.QUEUE ||
                (it.status == AnimeDownload.State.PAUSED && !it.pausedByUser)
        }

    /**
     * Tells the downloader to begin downloads.
     */
    fun startDownloads() {
        // No blocking WorkManager query: getWorkInfosForUniqueWork(...).get() blocks and this is
        // reached from a broadcast receiver on the notification path. The downloader knows whether it
        // is working; if it is, the rows are already being consumed and the worker is already there.
        // The worker is the only thing that starts the downloader. Nothing to do when it is already
        // working: enqueueing with REPLACE would cancel it.
        if (!downloader.isRunning) {
            downloader.enqueueWorker()
        }
    }

    /**
     * «Resume all»: the queue page's own button, and the only thing that carries a paused row on.
     *
     * Everything else that starts the downloader leaves the rows he paused alone, so a drag, a
     * cancel or a start-now somewhere else cannot silently resume one.
     */
    fun resumeAllDownloads() {
        // Rows first, worker second. The worker is what the queue page reads its own button from, and
        // what carries the network watchdog: leaving it out left the rows queued under a stopped
        // worker, so the page still offered «Continue» and pressing it again did nothing.
        downloader.resumeAll()
        startDownloads()
    }

    /**
     * Tells the downloader to pause downloads.
     */
    fun pauseDownloads() {
        // His own «stop all»: the only stop that records a pause as his.
        downloader.stop(hisOwn = true)
    }

    /**
     * Empties the download queue.
     */
    fun clearQueue() {
        downloader.clearQueue()
        downloader.stop()
    }

    /**
     * Returns the download from queue if the episode is queued for download
     * else it will return null which means that the episode is not queued for download
     *
     * @param episodeId the episode to check.
     */
    fun getQueuedDownloadOrNull(episodeId: Long): AnimeDownload? {
        return queueState.value.find { it.episode.id == episodeId }
    }

    fun startDownloadNow(episodeId: Long) {
        val existingDownload = getQueuedDownloadOrNull(episodeId)
        if (existingDownload != null) {
            // «Start now» on a row he paused is that row's own instruction: it is queued again here,
            // not by a start that carries every other pause up with it.
            if (existingDownload.status == AnimeDownload.State.PAUSED) {
                downloader.resume(listOf(existingDownload))
            }
            // «Start now» clears a row the downloader gave up on too: start() skips ERROR on purpose, so
            // the row moved to the top of the queue and nothing downloaded.
            if (existingDownload.status == AnimeDownload.State.ERROR) {
                downloader.retry(listOf(existingDownload))
            }
            queueState.value.toMutableList().apply {
                remove(existingDownload)
                add(0, existingDownload)
                reorderQueue(this)
            }
            startDownloads()
            return
        }
        // Building the download reads the episode from the database. Doing that with runBlocking on
        // the caller's thread made this button block the screen it was pressed on.
        launchIO {
            val toAdd = AnimeDownload.fromEpisodeId(episodeId) ?: return@launchIO
            queueState.value.toMutableList().apply {
                add(0, toAdd)
                reorderQueue(this)
            }
            startDownloads()
        }
    }

    /**
     * Reorders the download queue.
     *
     * @param downloads value to set the download queue to
     */
    fun reorderQueue(downloads: List<AnimeDownload>, snapshot: List<AnimeDownload> = queueState.value) {
        downloader.updateQueue(downloads, snapshot)
    }

    /**
     * Tells the downloader to enqueue the given list of episodes.
     *
     * @param anime the anime of the episodes.
     * @param episodes the list of episodes to enqueue.
     * @param autoStart whether to start the downloader after enqueuing the episodes.
     * @param alt whether to use the alternative downloader
     */
    fun downloadEpisodes(
        anime: Anime,
        episodes: List<Episode>,
        autoStart: Boolean = true,
        alt: Boolean = false,
        video: Video? = null,
    ) {
        val filteredEpisodes = getEpisodesToDownload(episodes)
        downloader.queueEpisodes(anime, filteredEpisodes, autoStart, alt, video)
    }

    /**
     * Tells the downloader to enqueue the given list of downloads at the start of the queue.
     *
     * @param downloads the list of downloads to enqueue.
     */
    fun addDownloadsToStartOfQueue(downloads: List<AnimeDownload>) {
        if (downloads.isEmpty()) return
        // What is already in the queue is not added again: the player adds its own episode when it
        // closes, and an episode he had queued by hand was written to the same file twice.
        val queued = queueState.value.mapTo(mutableSetOf()) { it.episode.id }
        val fresh = downloads
            .distinctBy { it.episode.id }
            .filterNot { it.episode.id in queued }
        if (fresh.isEmpty()) return
        queueState.value.toMutableList().apply {
            addAll(0, fresh)
            reorderQueue(this)
        }
        // The downloader's own flag, not a blocking WorkManager query: this is reached from the
        // player-close path on the main thread.
        if (!downloader.isRunning) startDownloads()
    }

    /**
     * Builds the page list of a downloaded episode.
     *
     * @param source the source of the episode.
     * @param anime the anime of the episode.
     * @param episode the downloaded episode.
     * @return an observable containing the list of pages from the episode.
     */
    fun buildVideo(source: AnimeSource, anime: Anime, episode: Episode): Video {
        val episodeDir =
            provider.findEpisodeDir(episode.name, episode.scanlator, anime.title, source)
        val files = episodeDir?.listFiles().orEmpty()
            .filter { "video" in it.type.orEmpty() }

        if (files.isEmpty()) {
            throw Exception(context.stringResource(AYMR.strings.video_list_empty_error))
        }

        val file = files[0]

        // The quality the file was downloaded in, written beside it when the download finished. An
        // episode downloaded by an older build has no such file, and then no quality is claimed.
        val quality = episodeDir?.findFile(DOWNLOADED_QUALITY_FILE)?.let { marker ->
            runCatching { marker.openInputStream().bufferedReader().use { it.readText() } }.getOrNull()
        }?.trim()?.toIntOrNull()

        return Video(
            videoUrl = file.uri.toString(),
            // The word alone: the player draws it at the width of the word, with the quality beside
            // it, instead of a badge as wide as a whole address.
            videoTitle = "download",
            resolution = quality,
            initialized = true,
        ).apply { status = Video.State.READY }
    }

    /**
     * Returns true if the episode is downloaded.
     *
     * @param episodeName the name of the episode to query.
     * @param episodeScanlator scanlator of the episode to query
     * @param animeTitle the title of the anime to query.
     * @param sourceId the id of the source of the episode.
     * @param skipCache whether to skip the directory cache and check in the filesystem.
     */
    fun isEpisodeDownloaded(
        episodeName: String,
        episodeScanlator: String?,
        animeTitle: String,
        sourceId: Long,
        skipCache: Boolean = false,
    ): Boolean {
        return cache.isEpisodeDownloaded(
            episodeName,
            episodeScanlator,
            animeTitle,
            sourceId,
            skipCache,
        )
    }

    /**
     * Returns the amount of downloaded episodes.
     */
    fun getDownloadCount(): Int {
        return cache.getTotalDownloadCount()
    }

    /**
     * Returns the amount of downloaded/local episodes for an anime.
     *
     * @param anime the anime to check.
     */
    fun getDownloadCount(anime: Anime): Int {
        return when {
            anime.source == LocalAnimeSource.ID -> {
                LocalAnimeSourceFileSystem(storageManager).getFilesInAnimeDirectory(anime.url)
                    .count { ArchiveAnime.isSupported(it) }
            }
            // The «Aniyomi videos» folder is not in the download cache, so it answered zero while
            // the series page and the updates screen read every one of its episodes as downloaded:
            // the library badge and the Downloaded filter said a series full of videos had none.
            anime.isVideosFolder() -> AnimeVideosSource(context).videoFiles().size
            else -> cache.getDownloadCount(anime)
        }
    }

    /**
     * Returns the size of downloaded episodes.
     */
    fun getDownloadSize(): Long {
        return cache.getTotalDownloadSize()
    }

    /**
     * Returns the size of downloaded/local episodes for an anime.
     *
     * @param anime the anime to check.
     */
    fun getDownloadSize(anime: Anime): Long {
        return if (anime.source == LocalAnimeSource.ID) {
            LocalAnimeSourceFileSystem(storageManager).getAnimeDirectory(anime.url)
                ?.size() ?: 0L
        } else {
            cache.getDownloadSize(anime)
        }
    }

    fun cancelQueuedDownloads(downloads: List<AnimeDownload>) {
        removeFromDownloadQueue(downloads.map { it.episode })
    }

    /**
     * Looks at the queue again with the numbers as they are now, so a change to how many downloads
     * run at once takes effect there and then instead of at the next start of the app.
     */

    /** Removes the queued rows that could not be resolved, leaving the ones the page is showing. */
    fun clearUnresolvable() = downloader.clearUnresolvable()

    fun refreshQueue() {
        if (!downloader.isRunning) return
        // The downloader is stopped here, so the worker has to be what starts it again: startDownloads()
        // enqueues it with ExistingWorkPolicy.REPLACE, which cancels the worker that is polling and
        // leaves exactly one, and the new worker asks the gate and starts the transfer itself. Starting
        // the downloader here instead left the old worker to see isRunning go false and true inside one
        // of its polls and return success - the queue then ran with no foreground service and no gate.
        // The outgoing worker does nothing at all once it is stopped or cancelled: both jobs check that
        // as the first statement in their loop, before the gate or the network is read, so it can neither
        // start nor stop the downloader the replacement owns.
        downloader.pause()
        startDownloads()
    }

    /**
     * Stops these downloads and leaves what was already fetched on disk, so starting one again
     * carries on from where it stopped. The queue moves on to the next episode at once, exactly as
     * it does when a download is cancelled.
     */

    /**
     * Stops these downloads where they are, and keeps them in the queue.
     *
     * This used to take the rows out of the queue: what was fetched stayed on disk, but the episode
     * was gone from the list, so there was nothing to press to carry on and the download had to be
     * found again on its series page. A pause now stays a row with its own resume.
     */
    fun pauseDownloads(downloads: List<AnimeDownload>) {
        downloader.pause(downloads)
    }

    /** Carries on with downloads paused by hand, from the bytes already on disk. */
    fun resumeDownloads(downloads: List<AnimeDownload>) {
        downloader.resume(downloads)
        // Same as retryDownloads: the rows are queued again, and the worker is what runs them.
        startDownloads()
    }

    /** Tries a download the downloader gave up on again, from what is already on disk. */
    fun retryDownloads(downloads: List<AnimeDownload>) {
        downloader.retry(downloads)
        // The rows are queued again by retry(); the worker is what actually runs them.
        startDownloads()
    }

    /**
     * Deletes the directories of a list of downloaded episodes.
     *
     * @param episodes the list of episodes to delete.
     * @param anime the anime of the episodes.
     * @param source the source of the episodes.
     */
    fun deleteEpisodes(
        episodes: List<Episode>,
        anime: Anime,
        source: AnimeSource,
        /** The deletion is the read one: he marked them watched, he did not ask for them gone. */
        onRead: Boolean,
    ) {
        launchIO {
            deleteEpisodesNow(episodes, anime, source, onRead)
        }
    }

    /**
     * What a deletion settled: the episodes whose file is gone, and the ones the rules keep for
     * good so nothing will ever delete them.
     */
    data class DeleteResult(
        val removed: List<Episode>,
        val skipped: List<Episode>,
    ) {
        /** Every episode this deletion is done with: gone, or one it will never take. */
        val settled: List<Episode> get() = removed + skipped
    }

    /**
     * The deletion itself, and which episodes really went.
     *
     * The answer is what a caller that keeps its own download state needs: a folder that would not
     * delete leaves the file on the phone, and a row told otherwise offers a download of something
     * that is still there. The cache is cleared per episode for the same reason - it is what says a
     * file is downloaded, and clearing it for a folder that stayed hid the file instead of removing
     * it.
     */
    suspend fun deleteEpisodesNow(
        episodes: List<Episode>,
        anime: Anime,
        source: AnimeSource,
        onRead: Boolean,
    ): DeleteResult {
        val filteredEpisodes = getEpisodesToDelete(episodes, anime, onRead)
        // The ones the rules keep are settled too: retrying them would never take the file, and a
        // pending record that is never cleared is one that is retried on every close.
        val skipped = episodes.filterNot { episode -> filteredEpisodes.any { it.id == episode.id } }
        if (filteredEpisodes.isEmpty()) {
            return DeleteResult(emptyList(), skipped)
        }

        // A video in the «Aniyomi videos» folder is not a download this app made: it is a file
        // he saved, so the folder's own source takes the file away with the picture and the
        // details saved beside it, and the rows that named it go with it. The download
        // provider is not asked about it, because it knows nothing about that folder.
        if (source is AnimeVideosSource) {
            return try {
                DeleteResult(deleteFolderVideos(filteredEpisodes, source), skipped)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logcat(LogPriority.ERROR, e) { "Could not delete the downloaded episodes" }
                DeleteResult(emptyList(), skipped)
            }
        }

        return try {
            // A transfer of one of these episodes writes as it goes, and its partial is unlinked under it:
            // pause and let the writes really stop before the row and the file are taken - the same dance
            // deleteAnime does. Without it the cancelled job either threw on the unlinked partial, which
            // put the row back as ERROR in the store and posted an error card for an episode he had just
            // deleted, or finished the copy and left the episode folder and cache entry behind. The restart
            // is done here because removeFromDownloadQueue only restarts when it is the one that paused.
            val wasRunning = downloader.isRunning
            if (wasRunning) {
                downloader.pause()
            }
            // Not behind the guard, for the same reason as deleteAnime: a cancelled job that is still inside
            // a blocking write is not «running», and it is the one the row and the file must not be taken
            // out from under.
            downloader.awaitIdle()
            removeFromDownloadQueue(filteredEpisodes)
            if (wasRunning) {
                if (queueState.value.isEmpty()) {
                    downloader.stop()
                } else {
                    startDownloads()
                }
            }
            // The series folder is resolved once, and each episode is then looked up in it on its
            // own: one folder that will not go used to hold the cache clear back for every episode
            // that did, and those kept showing as downloaded with no file behind them.
            val animeDir = provider.findEpisodeDirs(emptyList(), anime, source).first
            val removed = mutableListOf<Episode>()
            filteredEpisodes.forEach { episode ->
                // The folder is looked up by the series' current title, and a source can rename a
                // series: the files then sit in the folder under the old name and every episode of
                // it dropped out of the cache while its file stayed on disk. The episode's own
                // folder is looked for by its contents before it is called gone. The cache itself
                // is still keyed by title: an id-keyed folder is the complete fix and needs a
                // migration, so this is a fallback, not the whole answer.
                // The folder under the current title first, and the by-contents lookup whenever that
                // one does not hold the episode. It used to be consulted only when the title folder
                // was missing entirely: with a folder under the new name and the file in the folder
                // under the old one, nothing was found, the episode was called gone, and the file
                // stayed on the phone taking space.
                fun episodeDirIn(dir: UniFile?): UniFile? = dir?.let { folder ->
                    provider.getValidEpisodeDirNames(episode.name, episode.scanlator)
                        .asSequence()
                        .mapNotNull { folder.findFile(it) }
                        .firstOrNull()
                }
                // Only this series' own folder. A folder found by scanning the source for a
                // subfolder named like the episode is not this series' folder: Arabic and bridge
                // sources name every episode of every series «الحلقة 1», so the first match was
                // usually another series, and watching an episode that was never downloaded could
                // delete that series' file. A folder that cannot be shown to belong to this series
                // leaves the episode not downloaded, which loses a cache entry, not a file.
                val dir = episodeDirIn(animeDir)
                // No folder at all is nothing left on the phone: the cache entry is stale and goes.
                if (dir == null || !dir.exists() || dir.delete()) {
                    removed += episode
                }
            }
            if (removed.isNotEmpty()) cache.removeEpisodes(removed, anime)

            // Delete anime directory if empty
            if (animeDir?.listFiles()?.isEmpty() == true) {
                deleteAnime(anime, source, removeQueued = false)
            }
            DeleteResult(removed, skipped)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logcat(LogPriority.ERROR, e) { "Could not delete the downloaded episodes" }
            DeleteResult(emptyList(), skipped)
        }
    }

    /**
     * Deletes videos that live in the «Aniyomi videos» folder, and the rows that named them.
     *
     * The folder is a plain directory of video files, so nothing here goes through the download
     * provider: the source removes the file, and the episode rows are dropped so the list is right
     * at once instead of at the next folder refresh.
     */
    private suspend fun deleteFolderVideos(episodes: List<Episode>, source: AnimeVideosSource): List<Episode> {
        if (episodes.isEmpty()) return emptyList()
        // What the source says it took, not what it was asked for: a file that would not go kept its
        // row and lost its place in the folder listing, so the video came back on the next refresh
        // with nothing saying it was ever meant to be deleted.
        val removed = episodes.filter { episode ->
            runCatching { source.deleteVideo(episode.url) }
                .onFailure { logcat(LogPriority.WARN, it) { "Could not delete a video from the folder" } }
                .getOrDefault(false)
        }
        if (removed.isNotEmpty()) {
            runCatching { Injekt.get<EpisodeRepository>().removeEpisodesWithIds(removed.map { it.id }) }
                .onFailure { logcat(LogPriority.WARN, it) { "Could not drop the rows of the deleted videos" } }
        }
        return removed
    }

    /**
     * Deletes the directory of a downloaded anime.
     *
     * @param anime the anime to delete.
     * @param source the source of the anime.
     * @param removeQueued whether to also remove queued downloads.
     */
    fun deleteAnime(anime: Anime, source: AnimeSource, removeQueued: Boolean = true) {
        launchIO {
            var wasRunning = false
            if (removeQueued) {
                // A transfer of one of these episodes writes as it goes: removing the row and the folder
                // under it throws IOException, which the downloader reports as a failure and writes the row
                // straight back into the store - the deleted series came back as an ERROR row whose retry
                // re-created the folder. Pause, and let the transfers really stop, before removing.
                if (downloader.isRunning) {
                    wasRunning = true
                    downloader.pause()
                }
                // Unconditionally, and not behind the guard: isRunning is false for a job that was asked to
                // stop and is still inside a blocking write (it checks isActive && !isCancelled), and that is
                // exactly the writer this wait exists for. Behind the guard the folder was deleted under it,
                // and the deleted series came back as an ERROR row on the next start.
                downloader.awaitIdle()
                downloader.removeFromQueue(anime)
            }
            try {
                val animeDir = provider.findAnimeDir(anime.title, source)
                // The cache goes only for what really went, the way the episodes' own delete counts
                // what it removed: a folder that would not delete left every file on the phone while
                // the badge dropped to zero and the list said there was nothing there.
                val folderGone = animeDir == null || !animeDir.exists() || animeDir.delete()
                if (folderGone) {
                    cache.removeAnime(anime)
                    // Delete source directory if empty
                    val sourceDir = provider.findSourceDir(source)
                    if (sourceDir?.listFiles()?.isEmpty() == true) {
                        sourceDir.delete()
                        cache.removeSource(source)
                    }
                } else {
                    logcat(LogPriority.WARN) {
                        "Could not delete the folder of ${anime.title}: its episodes stay in the cache"
                    }
                }
            } finally {
                // The pause above took the whole queue down, not only this series: the row that was
                // DOWNLOADING went back to QUEUE and no worker was left. Nothing restarted it - the worker's
                // watch loop saw isRunning false and returned success - so every other series' rows sat QUEUE
                // with no downloader until the queue page's «Continue» was pressed by hand. In a finally,
                // because findAnimeDir throws on a revoked tree URI and the restart has to happen anyway; the
                // sibling removeFromDownloadQueue restarts the same way.
                if (wasRunning) {
                    if (queueState.value.isEmpty()) {
                        downloader.stop()
                    } else {
                        startDownloads()
                    }
                }
            }
        }
    }

    private fun removeFromDownloadQueue(episodes: List<Episode>, keepPartials: Boolean = false) {
        val wasRunning = downloader.isRunning
        if (wasRunning) {
            downloader.pause()
        }

        downloader.removeFromQueue(episodes, keepPartials)

        if (wasRunning) {
            if (queueState.value.isEmpty()) {
                downloader.stop()
            } else if (queueState.value.isNotEmpty()) {
                startDownloads()
            }
        }
    }

    /**
     * Adds a list of episodes to be deleted later.
     *
     * @param episodes the list of episodes to delete.
     * @param anime the anime of the episodes.
     */
    suspend fun enqueueEpisodesToDelete(episodes: List<Episode>, anime: Anime) {
        // A read path: every caller queues an episode because it has just been watched - the
        // player when it closes, the notification's mark-as-seen. The comment here used to call it
        // an explicit delete, which is what let «exclude category from delete on read» be ignored
        // and the file taken while every screen kept it.
        pendingDeleter.addEpisodes(getEpisodesToDelete(episodes, anime, onRead = true), anime)
    }

    /**
     * Triggers the execution of the deletion of pending episodes.
     */
    fun deletePendingEpisodes() {
        val pendingEpisodes = pendingDeleter.getPendingEpisodes()
        launchIO {
            for ((anime, episodes) in pendingEpisodes) {
                // A series whose extension is gone stays in the store rather than being dropped: it
                // cannot be deleted without the extension, and forgetting it here is what left the
                // file on disk for ever with nothing left to say it was meant to go.
                val source = sourceManager.get(anime.source) ?: continue
                // Only what has actually gone is forgotten: the record used to be dropped the
                // moment the deletion was started, and a deletion that failed took the only note of
                // the file with it.
                // The same flag that filled the queue, so the filter agrees with it. This second
                // pass keeps everything it is given: the pending store rebuilds its episodes with
                // seen = false and bookmark = false, so neither rule can filter anything here. Both
                // rules were applied once, when the episode was enqueued.
                val result = deleteEpisodesNow(episodes, anime, source, onRead = true)
                pendingDeleter.removeDeleted(anime.id, result.settled.map { it.id })
            }
        }
    }

    /**
     * Renames source download folder
     *
     * @param oldSource the old source.
     * @param newSource the new source.
     */
    fun renameSource(oldSource: AnimeSource, newSource: AnimeSource) {
        val oldFolder = provider.findSourceDir(oldSource) ?: return
        val newName = provider.getSourceDirName(newSource)

        if (oldFolder.name == newName) return

        val capitalizationChanged = oldFolder.name.equals(newName, ignoreCase = true)
        if (capitalizationChanged) {
            val tempName = newName + AnimeDownloader.TMP_DIR_SUFFIX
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
     * Renames an already downloaded episode
     *
     * @param source the source of the anime.
     * @param anime the anime of the episode.
     * @param oldEpisode the existing episode with the old name.
     * @param newEpisode the target episode with the new name.
     */
    suspend fun renameEpisode(source: AnimeSource, anime: Anime, oldEpisode: Episode, newEpisode: Episode) {
        val oldNames = provider.getValidEpisodeDirNames(oldEpisode.name, oldEpisode.scanlator)
        val animeDir = provider.getAnimeDir(anime.title, source)

        // Assume there's only 1 version of the episode name formats present
        val oldFolder = oldNames.asSequence()
            .mapNotNull { animeDir.findFile(it) }
            .firstOrNull()

        val newName = provider.getEpisodeDirName(newEpisode.name, newEpisode.scanlator)

        if (oldFolder?.name == newName) return

        if (oldFolder?.renameTo(newName) == true) {
            cache.removeEpisode(oldEpisode, anime)
            cache.addEpisode(newName, animeDir, anime)
        } else {
            logcat(LogPriority.ERROR) { "Could not rename downloaded episode: ${oldNames.joinToString()}" }
        }
    }

    /**
     * The files [deleteEpisodes] would really take for these episodes: the same filters it applies,
     * and only the ones that have a file on disk.
     *
     * The confirmation asks with this number, so it names what will go instead of the size of the
     * selection, and a mark-seen that deletes nothing asks nothing.
     */
    suspend fun episodesThatWouldBeDeleted(
        episodes: List<Episode>,
        anime: Anime,
        /** The same flag the deletion is given, so the count and the deletion agree. */
        onRead: Boolean,
    ): List<Episode> {
        // The filters come first, for both folders. The folder rule used to return every episode
        // before them, so the library and updates confirmations counted bookmarked videos and
        // videos in an excluded category - which the deletion keeps - while the series page
        // deleted them anyway: two entry points, two numbers.
        val filtered = getEpisodesToDelete(episodes, anime, onRead)
        // The «Aniyomi videos» folder is a download store as far as deletion goes and not as far as
        // the cache goes: asking the cache about it answers zero, so every caller - the series page,
        // the library, the updates screen - skipped the confirmation while the files went anyway.
        // The rule lives here so all three agree.
        if (anime.isVideosFolder()) return filtered
        return filtered.filter {
            isEpisodeDownloaded(it.name, it.scanlator, anime.title, anime.source, skipCache = true)
        }
    }

    private suspend fun getEpisodesToDelete(
        episodes: List<Episode>,
        anime: Anime,
        /** Only a read deletes what has been seen; an explicit delete takes what he picked. */
        onRead: Boolean,
    ): List<Episode> {
        // Retrieve the categories that are set to exclude from being deleted on read
        val categoriesToExclude =
            downloadPreferences.removeExcludeAnimeCategories().get().map(String::toLong)

        // Categories live on the parent, and a season row is never in one: reading only the
        // season's own categories meant the excluded-category rule protected nothing on the paths
        // that delete the most at once. The parent's categories count as the season's own.
        val categoriesForAnime = listOfNotNull(anime.id, anime.parentId)
            .flatMap { owner -> getCategories.await(owner).map { it.id } }
            .ifEmpty { listOf(0) }
        // «Exclude from delete on read» is about the read: deleting on mark-seen takes only what
        // has just been watched, and an explicit delete was left with nothing it could ever take -
        // he asked for the file to go and it stayed, with nothing said.
        val filteredCategoryAnime =
            if (onRead && categoriesForAnime.intersect(categoriesToExclude).isNotEmpty()) {
                episodes.filterNot { it.seen }
            } else {
                episodes
            }

        // The bookmark rule is a read's rule too: it protects a file from the deletion that marking
        // watched carries with it. Applied to an explicit delete as well, it vetoed the request
        // itself - with the setting off, deleting a bookmarked episode did nothing at all: the count
        // came back empty, no confirmation was shown, and the file stayed with nothing said.
        return if (onRead && !downloadPreferences.removeBookmarkedChapters().get()) {
            filteredCategoryAnime.filterNot { it.bookmark }
        } else {
            filteredCategoryAnime
        }
    }

    private fun getEpisodesToDownload(episodes: List<Episode>): List<Episode> {
        return if (!downloadPreferences.downloadFillermarkedItems().get()) {
            episodes.filterNot { it.fillermark }
        } else {
            episodes
        }
    }

    fun statusFlow(): Flow<AnimeDownload> = queueState
        .flatMapLatest { downloads ->
            downloads
                .map { download ->
                    download.statusFlow.drop(1).map { download }
                }
                .merge()
        }
        .onStart {
            emitAll(
                queueState.value.filter { download -> download.status == AnimeDownload.State.DOWNLOADING }
                    .asFlow(),
            )
        }

    fun progressFlow(): Flow<AnimeDownload> = queueState
        .flatMapLatest { downloads ->
            downloads
                .map { download ->
                    download.progressFlow.drop(1).map { download }
                }
                .merge()
        }
        .onStart {
            emitAll(
                queueState.value.filter { download -> download.status == AnimeDownload.State.DOWNLOADING }
                    .asFlow(),
            )
        }
}

/** The file written beside a downloaded episode that holds the quality it was downloaded in. */
const val DOWNLOADED_QUALITY_FILE = ".quality"
