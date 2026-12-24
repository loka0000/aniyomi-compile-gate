package eu.kanade.tachiyomi.ui.download.anime

import android.view.MenuItem
import cafe.adriel.voyager.core.model.ScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload
import eu.kanade.tachiyomi.databinding.DownloadListBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import tachiyomi.domain.download.service.DownloadPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class AnimeDownloadQueueScreenModel(
    private val downloadManager: AnimeDownloadManager = Injekt.get(),
    private val downloadPreferences: DownloadPreferences = Injekt.get(),
) : ScreenModel {

    /** How many connections one video download opens, 1 to 20. */
    fun connections(): Int = downloadPreferences.downloadConnections().get().coerceIn(1, MAX_CONNECTIONS)

    /** How many episodes are downloaded at the same time, 1 to 10. */
    fun slots(): Int = downloadPreferences.downloadSlots().get().coerceIn(1, MAX_SLOTS)

    fun setConnections(value: Int) {
        downloadPreferences.downloadConnections().set(value.coerceIn(1, MAX_CONNECTIONS))
    }

    /** A new number of slots is applied to the queue at once, not at the next start of the app. */
    fun setSlots(value: Int) {
        downloadPreferences.downloadSlots().set(value.coerceIn(1, MAX_SLOTS))
        downloadManager.refreshQueue()
    }

    private val _state = MutableStateFlow(emptyList<AnimeDownloadHeaderItem>())
    val state = _state.asStateFlow()

    lateinit var controllerBinding: DownloadListBinding

    /**
     * Whether the status and progress collectors have been launched.
     *
     * They are launched from the AndroidView factory, and the view is removed whenever the list goes empty
     * and rebuilt when it comes back - so every clear/queue cycle added two more collectors on the tab's
     * scope, none of them cancelled, each doing a view lookup and two holder refreshes per emission.
     */
    private var collectorsLaunched = false

    /**
     * Adapter containing the active downloads.
     */
    var adapter: AnimeDownloadAdapter? = null

    /** The page's own button: stop the whole queue, or carry on with it. */
    fun stopAll() {
        downloadManager.pauseDownloads()
        adapter?.notifyDataSetChanged()
    }

    fun resumeAll() {
        downloadManager.resumeAllDownloads()
        adapter?.notifyDataSetChanged()
    }

    fun isRunning(): Boolean = downloadManager.isRunning

    /**
     * Whether the download worker is running, as a flow: the page's stop button reads this instead
     * of remembering a boolean, so it agrees with the queue after any change it did not make itself.
     */
    val runningFlow: Flow<Boolean> = downloadManager.isDownloaderRunning

    /**
     * Map of jobs for active downloads.
     */
    private val progressJobs = mutableMapOf<AnimeDownload, Job>()

    val listener = object : AnimeDownloadAdapter.DownloadItemListener {
        /**
         * Called when an item is released from a drag.
         *
         * @param position The position of the released item.
         */
        override fun onItemReleased(position: Int) {
            val adapter = adapter ?: return
            val downloads = adapter.headerItems.flatMap { header ->
                adapter.getSectionItems(header).map { item ->
                    (item as AnimeDownloadItem).download
                }
            }
            reorder(queuedOnly(downloads))
        }

        /**
         * Pauses the one download the row's button belongs to. It stays in the queue, with what it
         * already fetched, until the row's own resume button starts it again. The whole queue is
         * stopped and resumed from the page's own button, which is a different control.
         */
        override fun onStopClick(download: AnimeDownload) {
            downloadManager.pauseDownloads(listOf(download))
            adapter?.notifyDataSetChanged()
        }

        /** Carries on with one paused download, from where it stopped. */
        override fun onResumeClick(download: AnimeDownload) {
            downloadManager.resumeDownloads(listOf(download))
            adapter?.notifyDataSetChanged()
        }

        /** Tries again one download the downloader gave up on, from what it already fetched. */
        override fun onRetryClick(download: AnimeDownload) {
            downloadManager.retryDownloads(listOf(download))
            adapter?.notifyDataSetChanged()
        }

        /** The page's own button: stop every download in the queue, keeping what was fetched. */
        fun stopAll() {
            downloadManager.pauseDownloads()
            adapter?.notifyDataSetChanged()
        }

        /** The page's own button again: carry on with the queue. */
        fun resumeAll() {
            downloadManager.resumeAllDownloads()
            adapter?.notifyDataSetChanged()
        }

        /** Whether the queue is running, so the page's button can say stop or resume. */
        fun isRunning(): Boolean = downloadManager.isRunning

        /**
         * Called when the menu item of a download is pressed
         *
         * @param position The position of the item
         * @param menuItem The menu Item pressed
         */
        override fun onMenuItemClick(position: Int, menuItem: MenuItem) {
            val item = adapter?.getItem(position) ?: return
            if (item is AnimeDownloadItem) {
                when (menuItem.itemId) {
                    R.id.move_to_top, R.id.move_to_bottom -> {
                        val headerItems = adapter?.headerItems ?: return
                        val newAnimeDownloads = mutableListOf<AnimeDownload>()
                        headerItems.forEach { headerItem ->
                            headerItem as AnimeDownloadHeaderItem
                            if (headerItem == item.header) {
                                headerItem.removeSubItem(item)
                                if (menuItem.itemId == R.id.move_to_top) {
                                    headerItem.addSubItem(0, item)
                                } else {
                                    headerItem.addSubItem(item)
                                }
                            }
                            newAnimeDownloads.addAll(headerItem.subItems.map { it.download })
                        }
                        reorder(queuedOnly(newAnimeDownloads))
                    }
                    R.id.move_to_top_series, R.id.move_to_bottom_series -> {
                        val (selectedSeries, otherSeries) = adapter?.currentItems
                            ?.filterIsInstance<AnimeDownloadItem>()
                            ?.map(AnimeDownloadItem::download)
                            ?.partition { item.download.anime.id == it.anime.id }
                            ?: Pair(emptyList(), emptyList())
                        if (menuItem.itemId == R.id.move_to_top_series) {
                            reorder(queuedOnly(selectedSeries + otherSeries))
                        } else {
                            reorder(queuedOnly(otherSeries + selectedSeries))
                        }
                    }
                    R.id.cancel_download -> {
                        cancel(listOf(item.download))
                    }
                    R.id.cancel_series -> {
                        val allAnimeDownloadsForSeries = adapter?.currentItems
                            ?.filterIsInstance<AnimeDownloadItem>()
                            ?.filter { item.download.anime.id == it.download.anime.id }
                            ?.map(AnimeDownloadItem::download)
                        if (!allAnimeDownloadsForSeries.isNullOrEmpty()) {
                            cancel(allAnimeDownloadsForSeries)
                        }
                    }
                }
            }
        }
    }

    init {
        screenModelScope.launch {
            downloadManager.queueState
                .map { downloads ->
                    downloads
                        .groupBy { it.source }
                        .map { entry ->
                            AnimeDownloadHeaderItem(entry.key.id, entry.key.name, entry.value.size).apply {
                                addSubItems(0, entry.value.map { AnimeDownloadItem(it, this) })
                            }
                        }
                }
                .collect { newList -> _state.update { newList } }
        }
    }

    override fun onDispose() {
        for (job in progressJobs.values) {
            job.cancel()
        }
        progressJobs.clear()
        adapter = null
    }

    /** Marks the collectors as launched; true the first time only. */
    fun claimCollectors(): Boolean {
        if (collectorsLaunched) return false
        collectorsLaunched = true
        return true
    }

    /**
     * Gives the one-shot flag back, so the next composition launches the collectors again.
     *
     * They run on the tab's composition scope, and that scope is cancelled when the tab leaves
     * composition - but this model lives in the navigator's store and survives it. The flag stayed true
     * for the life of the model, so the collectors were cancelled on the first tab switch and never came
     * back, and the rows froze at their last percentage: status and progress are transient fields outside
     * AnimeDownload's equals, so nothing else re-emits and the adapter is never told.
     */
    fun releaseCollectors() {
        // This does not cancel the collectors; it relies on the scope they were launched on dying at the
        // same moment. That holds only because the DisposableEffect in AnimeDownloadQueueScreen and that
        // scope live in one composition - if the two ever move apart, this flag turns back into the
        // duplicate-collector bug it was added to fix.
        collectorsLaunched = false
    }

    val isDownloaderRunning = downloadManager.isDownloaderRunning
        .stateIn(screenModelScope, SharingStarted.WhileSubscribed(5000), downloadManager.isRunning)

    /**
     * Whether any row is one «Continue» could lift.
     *
     * Both stop/continue controls read this - the queue page's row and the downloads tab's floating button -
     * so the two cannot disagree. With every row failed there is nothing to continue, and the button that
     * was still offered only flashed a download card and said nothing.
     */
    // Combined with the revision, not read from the list alone: statuses change in place, the list keeps
    // its identity, and a flow that only watched the list would answer once and never again.
    val hasSomethingToContinue: StateFlow<Boolean> = combine(
        downloadManager.queueState,
        downloadManager.queueRevision,
    ) { queue, _ ->
        queue.any {
            it.status == AnimeDownload.State.PAUSED || it.status == AnimeDownload.State.QUEUE
        }
    }
        .stateIn(
            screenModelScope,
            SharingStarted.WhileSubscribed(5000),
            downloadManager.queueState.value.any {
                it.status == AnimeDownload.State.PAUSED || it.status == AnimeDownload.State.QUEUE
            },
        )

    /** Whether the store still holds rows, so «Clear queue» can be offered even with nothing shown. */
    fun hasStoredRows(): Boolean = downloadManager.hasStoredRows

    /**
     * How many queued rows cannot be shown because their source is not installed, as a flow: the page
     * has to drop the notice when the queue is cleared, and clearing sets the queue to a list equal to
     * the current one, which MutableStateFlow does not emit.
     */
    val storedRowCount: StateFlow<Int> = downloadManager.storedRowCount
        .stateIn(screenModelScope, SharingStarted.WhileSubscribed(5000), downloadManager.storedRowCount.value)

    /** Whether the store is still restoring: rows may be about to appear, so the notice must wait. */
    val restoring: StateFlow<Boolean> = downloadManager.restoring
        .stateIn(screenModelScope, SharingStarted.WhileSubscribed(5000), downloadManager.restoring.value)

    fun getDownloadStatusFlow() = downloadManager.statusFlow()
    fun getDownloadProgressFlow() = downloadManager.progressFlow()

    /**
     * The page's play button: start what is waiting, and carry on what he paused.
     *
     * `startDownloads()` alone leaves a row paused by hand alone - that is what it is for - so after
     * the downloader stopped with rows paused, the page's own button did nothing at all. The button
     * reads «Continue» in exactly that state.
     */
    fun startDownloads() {
        downloadManager.resumeAllDownloads()
    }

    fun pauseDownloads() {
        downloadManager.pauseDownloads()
    }

    /** Removes the queued rows that could not be resolved, without emptying the rows on screen. */
    fun clearUnresolvable() {
        downloadManager.clearUnresolvable()
    }

    fun clearQueue() {
        downloadManager.clearQueue()
    }

    fun reorder(downloads: List<AnimeDownload>) {
        downloadManager.reorderQueue(downloads, queueSnapshot)
    }

    /** The queue as the page saw it when it built the list being reordered. */
    private var queueSnapshot: List<AnimeDownload> = emptyList()

    fun cancel(downloads: List<AnimeDownload>) {
        downloadManager.cancelQueuedDownloads(downloads)
    }

    /**
     * The rows of a reorder that are really in the queue.
     *
     * Every reorder builds its list from the adapter, and a row removed mid-way is still in it -
     * handing it back as the new queue put it back as QUEUE and rewrote its key.
     */
    private fun queuedOnly(downloads: List<AnimeDownload>): List<AnimeDownload> {
        queueSnapshot = downloadManager.queueState.value
        val queued = queueSnapshot.mapTo(mutableSetOf()) { it.episode.id }
        return downloads.filter { it.episode.id in queued }
    }

    fun <R : Comparable<R>> reorderQueue(
        selector: (AnimeDownloadItem) -> R,
        reverse: Boolean = false,
    ) {
        val adapter = adapter ?: return
        val newAnimeDownloads = mutableListOf<AnimeDownload>()
        adapter.headerItems.forEach { headerItem ->
            headerItem as AnimeDownloadHeaderItem
            headerItem.subItems = headerItem.subItems.sortedBy(selector).toMutableList().apply {
                if (reverse) {
                    reverse()
                }
            }
            newAnimeDownloads.addAll(headerItem.subItems.map { it.download })
        }
        reorder(queuedOnly(newAnimeDownloads))
    }

    /**
     * Called when the status of a download changes.
     *
     * @param download the download whose status has changed.
     */
    fun onStatusChange(download: AnimeDownload) {
        when (download.status) {
            AnimeDownload.State.DOWNLOADING -> {
                // Initial update of the downloaded pages
                onUpdateProgress(download)
                onUpdateDownloadedPages(download)
            }
            AnimeDownload.State.DOWNLOADED -> {
                cancelProgressJob(download)
                onUpdateProgress(download)
                onUpdateDownloadedPages(download)
            }
            AnimeDownload.State.QUEUE -> {
                // A row the downloader paused in place - the gate, the wifi-only rule, a slot change - goes
                // back to QUEUE without a holder refresh, so it kept saying «downloading 37%» with a pause
                // button while nothing was transferring, and pressing that button recorded a pause of his.
                cancelProgressJob(download)
                onUpdateProgress(download)
                onUpdateDownloadedPages(download)
            }
            AnimeDownload.State.PAUSED -> {
                // A pause stops the progress subscription the same way an error does, and the row is
                // refreshed: without this it kept the last percentage and the «pause» icon, so a
                // paused row still read as one that is downloading.
                cancelProgressJob(download)
                onUpdateProgress(download)
                onUpdateDownloadedPages(download)
            }
            AnimeDownload.State.ERROR -> {
                // An error stops the progress subscription the same way a pause does, and the row is
                // refreshed for the same reason: without this it kept its last percentage and the «pause»
                // icon, and only the tap's retry gave away that it had failed.
                cancelProgressJob(download)
                onUpdateProgress(download)
                onUpdateDownloadedPages(download)
            }
            else -> {
                /* unused */
            }
        }
    }

    /**
     * Unsubscribes the given download from the progress subscriptions.
     *
     * @param download the download to unsubscribe.
     */
    private fun cancelProgressJob(download: AnimeDownload) {
        progressJobs.remove(download)?.cancel()
    }

    /**
     * Called when the progress of a download changes.
     *
     * @param download the download whose progress has changed.
     */
    private fun onUpdateProgress(download: AnimeDownload) {
        getHolder(download)?.notifyProgress()
        getHolder(download)?.notifyDownloadedPages()
    }

    /**
     * Called when a page of a download is downloaded.
     *
     * @param download the download whose page has been downloaded.
     */
    fun onUpdateDownloadedPages(download: AnimeDownload) {
        getHolder(download)?.notifyDownloadedPages()
        getHolder(download)?.notifyProgress()
    }

    /**
     * Returns the holder for the given download.
     *
     * @param download the download to find.
     * @return the holder of the download or null if it's not bound.
     */
    private fun getHolder(download: AnimeDownload): AnimeDownloadHolder? {
        return controllerBinding.root.findViewHolderForItemId(download.episode.id) as? AnimeDownloadHolder
    }
}

/** The range the two numbers on the downloads page may take. */
private const val MAX_CONNECTIONS = 20
private const val MAX_SLOTS = 10
