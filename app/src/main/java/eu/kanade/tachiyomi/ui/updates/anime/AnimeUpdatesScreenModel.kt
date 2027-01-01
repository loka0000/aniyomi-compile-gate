package eu.kanade.tachiyomi.ui.updates.anime

import android.app.Application
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.core.preference.asState
import eu.kanade.core.util.addOrRemove
import eu.kanade.core.util.insertSeparators
import eu.kanade.domain.items.episode.interactor.SetSeenStatus
import eu.kanade.domain.track.anime.interactor.TrackEpisode
import eu.kanade.domain.track.model.AutoTrackState
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.presentation.entries.anime.components.EpisodeDownloadAction
import eu.kanade.presentation.updates.anime.AnimeUpdatesUiModel
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadCache
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload
import eu.kanade.tachiyomi.data.library.anime.AnimeLibraryUpdateJob
import eu.kanade.tachiyomi.source.anime.AnimeVideosSource
import eu.kanade.tachiyomi.util.lang.toLocalDate
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.mutate
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.launchNonCancellable
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.items.episode.interactor.GetEpisode
import tachiyomi.domain.items.episode.interactor.UpdateEpisode
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.model.EpisodeUpdate
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.updates.anime.interactor.GetAnimeUpdates
import tachiyomi.domain.updates.anime.model.AnimeUpdatesWithRelations
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.ZonedDateTime

class AnimeUpdatesScreenModel(
    private val sourceManager: AnimeSourceManager = Injekt.get(),
    private val downloadManager: AnimeDownloadManager = Injekt.get(),
    private val downloadCache: AnimeDownloadCache = Injekt.get(),
    private val downloadPreferences: DownloadPreferences = Injekt.get(),
    private val updateEpisode: UpdateEpisode = Injekt.get(),
    private val setSeenStatus: SetSeenStatus = Injekt.get(),
    private val getUpdates: GetAnimeUpdates = Injekt.get(),
    private val getAnime: GetAnime = Injekt.get(),
    private val getEpisode: GetEpisode = Injekt.get(),
    private val libraryPreferences: LibraryPreferences = Injekt.get(),
    private val trackEpisode: TrackEpisode = Injekt.get(),
    private val trackPreferences: TrackPreferences = Injekt.get(),
    val snackbarHostState: SnackbarHostState = SnackbarHostState(),
) : StateScreenModel<AnimeUpdatesScreenModel.State>(State()) {

    private val _events: Channel<Event> = Channel(Int.MAX_VALUE)
    val events: Flow<Event> = _events.receiveAsFlow()

    val lastUpdated by libraryPreferences.animeLastUpdatedTimestamp().asState(screenModelScope)

    // First and last selected index in list
    private val selectedPositions: Array<Int> = arrayOf(-1, -1)
    private val selectedEpisodeIds: HashSet<Long> = HashSet()

    /** The last list the older check was run against, so a queue tick does not repeat the count. */
    private var lastListSignature = 0

    /** How many months of updates the list asks for; the horizon line widens it. */
    private val limitMonths = MutableStateFlow(DEFAULT_LIMIT_MONTHS)

    /** Whether anything is older than the window, so the list can say where it stops. */
    private suspend fun checkOlderUpdates() {
        val months = limitMonths.value
        // The list itself stops at a fixed number of rows, so "show everything" can stop there with
        // nothing under it. When it does, the line says so instead of disappearing.
        val atCap = state.value.items.size >= UPDATE_LIST_CAP
        if (months >= WIDEST_LIMIT_MONTHS) {
            mutableState.update { it.copy(hasOlderUpdates = false, atRowCap = atCap) }
            return
        }
        val cutoff = ZonedDateTime.now().minusMonths(months.toLong()).toInstant().toEpochMilli()
        val older = runCatching { getUpdates.hasOlderThan(cutoff) }.getOrDefault(false)
        mutableState.update { it.copy(hasOlderUpdates = older, limitMonths = months) }
    }

    /** Asks for everything, after he tapped the line that says the list stops at the window. */
    fun showOlderUpdates() {
        limitMonths.update { WIDEST_LIMIT_MONTHS }
    }

    /** The download state worked out for each row, dropped when the download cache changes. */
    private val downloadStates = mutableMapOf<Long, AnimeDownload.State>()

    /**
     * How many times the download cache has changed under this screen.
     *
     * The rows are rebuilt from it, so a change is what tells them to work their state out again
     * once [downloadStates] has been emptied. Without it the answers kept in that map outlived the
     * files they were about: a download that finished somewhere else, or a delete from the library,
     * left the badge on the row saying what used to be true.
     */
    private val cacheVersion = MutableStateFlow(0L)

    init {
        screenModelScope.launchIO {
            downloadCache.changes.collect {
                // A file appeared or went: every answer in the map was worked out against the cache
                // as it was, so they are all dropped and the rows ask again on the next build.
                downloadStates.clear()
                cacheVersion.update { it + 1 }
            }
        }

        screenModelScope.launchIO {
            // Set date limit for recent episodes

            combine(
                // The list is asked for a window rather than everything: the line at its bottom says
                // where the window ends, and the tap widens it. A hidden limit is what makes a list
                // look like it has lost data.
                limitMonths.flatMapLatest { months ->
                    getUpdates.subscribe(ZonedDateTime.now().minusMonths(months.toLong()).toInstant())
                }.distinctUntilChanged(),
                // Not used for the answers themselves - it carries no episode - but it is what makes
                // the list build again once the states below have been dropped. It is read in its own
                // collector, which empties the map before this fires, so the cache is not defeated by
                // every queue tick: only a file appearing or going empties it.
                downloadCache.changes,
                downloadManager.queueState,
                // Emits after the map above is emptied, so the rows are built again with the states
                // asked for afresh instead of the ones that were kept.
                cacheVersion,
            ) { updates, _, _, _ -> updates }
                .catch {
                    logcat(LogPriority.ERROR, it)
                    _events.send(Event.InternalError)
                }
                .collectLatest { updates ->
                    mutableState.update {
                        it.copy(
                            isLoading = false,
                            items = updates.toUpdateItems(),
                        )
                    }
                    // Only when the list itself changed: the same collect is re-run on every download
                    // queue tick, and this is a count query.
                    val signature = updates.hashCode()
                    if (signature != lastListSignature) {
                        lastListSignature = signature
                        checkOlderUpdates()
                    }
                }
        }

        screenModelScope.launchIO {
            merge(downloadManager.statusFlow(), downloadManager.progressFlow())
                .catch { logcat(LogPriority.ERROR, it) }
                .collect(this@AnimeUpdatesScreenModel::updateDownloadState)
        }
    }

    private fun List<AnimeUpdatesWithRelations>.toUpdateItems(): PersistentList<AnimeUpdatesItem> {
        return this
            .map { update ->
                val activeDownload = downloadManager.getQueuedDownloadOrNull(update.episodeId)
                // Asked once per episode and kept: the queue flow emits on every progress tick, and
                // working out every row's state on each one meant a disk question per row per tick.
                // The cache is dropped when the download cache itself changes, which is when a file
                // appears or goes.
                val stored = downloadStates.getOrPut(update.episodeId) {
                    // A video in the «Aniyomi videos» folder is a file on this phone that the
                    // download cache does not index: asking it answered NOT_DOWNLOADED, so this
                    // screen was the one place that still said a folder video was not downloaded.
                    // Same rule as the library and the series page.
                    if (update.sourceId == AnimeVideosSource.ID ||
                        downloadManager.isEpisodeDownloaded(
                            update.episodeName,
                            update.scanlator,
                            update.animeTitle,
                            update.sourceId,
                        )
                    ) {
                        AnimeDownload.State.DOWNLOADED
                    } else {
                        AnimeDownload.State.NOT_DOWNLOADED
                    }
                }
                val downloadState = activeDownload?.status ?: stored
                AnimeUpdatesItem(
                    update = update,
                    downloadStateProvider = { downloadState },
                    downloadProgressProvider = { activeDownload?.progress ?: 0 },
                    selected = update.episodeId in selectedEpisodeIds,
                )
            }
            .toPersistentList()
    }

    /**
     * The row's series or its extension is gone: the action cannot run, and saying so is better than
     * a tap that does nothing. A series removed from the library while its updates are on screen is
     * the ordinary way to reach this.
     */
    private fun sayEntryMissing() {
        screenModelScope.launch {
            snackbarHostState.showSnackbar(
                Injekt.get<Application>().stringResource(AYMR.strings.library_entry_missing),
            )
        }
    }

    fun updateLibrary(): Boolean {
        val started = AnimeLibraryUpdateJob.startNow(Injekt.get<Application>())
        screenModelScope.launch {
            _events.send(Event.LibraryUpdateTriggered(started))
        }
        return started
    }

    /**
     * Update status of episodes.
     *
     * @param download download object containing progress.
     */
    private fun updateDownloadState(download: AnimeDownload) {
        mutableState.update { state ->
            val newItems = state.items.mutate { list ->
                val modifiedIndex = list.indexOfFirst { it.update.episodeId == download.episode.id }
                if (modifiedIndex < 0) return@mutate

                val item = list[modifiedIndex]
                // The queue is the authority on this episode's state, so its answer is kept.
                if (download.status == AnimeDownload.State.DOWNLOADED ||
                    download.status == AnimeDownload.State.NOT_DOWNLOADED
                ) {
                    downloadStates[download.episode.id] = download.status
                }
                list[modifiedIndex] = item.copy(
                    downloadStateProvider = { download.status },
                    downloadProgressProvider = { download.progress },
                )
            }
            state.copy(items = newItems)
        }
    }

    fun downloadEpisodes(items: List<AnimeUpdatesItem>, action: EpisodeDownloadAction) {
        if (items.isEmpty()) return
        screenModelScope.launch {
            when (action) {
                EpisodeDownloadAction.START -> {
                    // A row in ERROR cannot be brought back by START: it is still in the queue, so
                    // queueing drops it, and start() skips ERROR on purpose - so the red row on this
                    // screen did nothing at all, by tap or by long press. It takes the queue page's
                    // retry, the same treatment the series page already got.
                    val failed = items.filter { it.downloadStateProvider() == AnimeDownload.State.ERROR }
                    val fresh = items.filter { it.downloadStateProvider() != AnimeDownload.State.ERROR }
                    if (fresh.isNotEmpty()) downloadEpisodes(fresh)
                    if (failed.isNotEmpty()) {
                        val downloads = failed.mapNotNull {
                            downloadManager.getQueuedDownloadOrNull(it.update.episodeId)
                        }
                        if (downloads.isNotEmpty()) downloadManager.retryDownloads(downloads)
                    }
                }
                EpisodeDownloadAction.START_NOW -> {
                    val episodeId = items.singleOrNull()?.update?.episodeId ?: return@launch
                    startDownloadingNow(episodeId)
                }
                EpisodeDownloadAction.PAUSE -> {
                    val episodeId = items.singleOrNull()?.update?.episodeId ?: return@launch
                    pauseDownload(episodeId)
                }
                EpisodeDownloadAction.RESUME -> {
                    val episodeId = items.singleOrNull()?.update?.episodeId ?: return@launch
                    resumeDownload(episodeId)
                }
                EpisodeDownloadAction.CANCEL -> {
                    val episodeId = items.singleOrNull()?.update?.episodeId ?: return@launch
                    cancelDownload(episodeId)
                }
                EpisodeDownloadAction.DELETE -> {
                    if (downloadPreferences.confirmBeforeDeleteDownloads().get()) {
                        // The selection stays while the dialog is up: it is what the dialog asks
                        // about, and cancelling has to leave it as it was.
                        setDialog(Dialog.DeleteConfirmation(items))
                        return@launch
                    }
                    deleteEpisodes(items)
                }
                EpisodeDownloadAction.SHOW_QUALITIES -> {
                    val update = items.singleOrNull()?.update ?: return@launch
                    showQualitiesDialog(update)
                }
            }
            toggleAllSelection(false)
        }
    }

    private fun startDownloadingNow(episodeId: Long) {
        downloadManager.startDownloadNow(episodeId)
    }

    /** Pauses it where it is: it stays in the queue, with what it already fetched. */
    private fun pauseDownload(episodeId: Long) {
        val activeDownload = downloadManager.getQueuedDownloadOrNull(episodeId) ?: return
        downloadManager.pauseDownloads(listOf(activeDownload))
        updateDownloadState(activeDownload.apply { status = AnimeDownload.State.PAUSED })
    }

    /** Starts a paused download again, from the bytes it already has. */
    private fun resumeDownload(episodeId: Long) {
        val paused = downloadManager.getQueuedDownloadOrNull(episodeId) ?: return
        downloadManager.resumeDownloads(listOf(paused))
        updateDownloadState(paused.apply { status = AnimeDownload.State.QUEUE })
    }

    private fun cancelDownload(episodeId: Long) {
        val activeDownload = downloadManager.getQueuedDownloadOrNull(episodeId) ?: return
        downloadManager.cancelQueuedDownloads(listOf(activeDownload))
        updateDownloadState(activeDownload.apply { status = AnimeDownload.State.NOT_DOWNLOADED })
    }

    /**
     * Mark the selected updates list as seen/unseen.
     * @param updates the list of selected updates.
     * @param seen whether to mark episodes as seen or unseen.
     */
    fun markUpdatesSeen(updates: List<AnimeUpdatesItem>, seen: Boolean) {
        screenModelScope.launchIO {
            val episodes = updates.mapNotNull { getEpisode.await(it.update.episodeId) }
            // The same two guards the series page uses: «delete after watching» is what decides
            // whether marking deletes anything at all, and the confirmation only speaks for a
            // deletion that will really happen.
            if (seen &&
                downloadPreferences.confirmBeforeDeleteDownloads().get() &&
                downloadPreferences.removeAfterMarkedAsRead().get()
            ) {
                // The count is handed the state the write is about to produce, the same way the
                // deletion is: with pre-write objects an excluded category counted files the
                // deletion keeps and the dialog promised a deletion that cannot happen.
                val willDelete = episodes
                    .filterNot { it.seen }
                    .map { it.copy(seen = true) }
                    .groupBy { it.animeId }
                    .flatMap { (animeId, ofAnime) ->
                        val anime = getAnime.await(animeId) ?: return@flatMap emptyList()
                        downloadManager.episodesThatWouldBeDeleted(ofAnime, anime, onRead = true)
                    }
                if (willDelete.isNotEmpty()) {
                    // The selection stays while the confirmation is up: it is what the dialog is
                    // asking about, and cancelling must leave it as it was.
                    setDialog(Dialog.ConfirmMarkSeen(episodes, willDelete.size))
                    return@launchIO
                }
            }
            markSeenNow(episodes, seen)
            withUIContext { toggleAllSelection(false) }
        }
    }

    private suspend fun markSeenNow(episodes: List<Episode>, seen: Boolean, deleteDownloads: Boolean = true) {
        setSeenStatus.await(
            seen = seen,
            episodes = episodes.toTypedArray(),
            deleteDownloads = deleteDownloads,
        )
        // Marking episodes watched from this screen used to touch no tracker at all, so the list
        // stood still while the series page moved it. On ALWAYS it runs the same update the series
        // page runs; the ASK case is not offered here.
        if (seen && trackPreferences.autoUpdateTrackOnMarkRead().get() == AutoTrackState.ALWAYS) {
            val context = Injekt.get<Application>()
            episodes.groupBy { it.animeId }.forEach { (animeId, ofAnime) ->
                trackEpisode.await(context, animeId, ofAnime.maxOf { it.episodeNumber })
            }
        }
    }

    /** Marks them watched after the confirmation. */
    fun confirmMarkSeen(dialog: Dialog.ConfirmMarkSeen) {
        setDialog(null)
        toggleAllSelection(false)
        screenModelScope.launchIO { markSeenNow(dialog.episodes, seen = true) }
    }

    /** The other half of the confirmation: watched, with the files left where they are. */
    fun keepDownloadsAndMarkSeen(dialog: Dialog.ConfirmMarkSeen) {
        setDialog(null)
        toggleAllSelection(false)
        screenModelScope.launchIO { markSeenNow(dialog.episodes, seen = true, deleteDownloads = false) }
    }

    /**
     * Bookmarks the given list of episodes.
     * @param updates the list of episodes to bookmark.
     */
    fun bookmarkUpdates(updates: List<AnimeUpdatesItem>, bookmark: Boolean) {
        screenModelScope.launchIO {
            updates
                .filterNot { it.update.bookmark == bookmark }
                .map { EpisodeUpdate(id = it.update.episodeId, bookmark = bookmark) }
                .let { updateEpisode.awaitAll(it) }
        }
        toggleAllSelection(false)
    }

    /**
     * Fillermarks the given list of episodes.
     * @param updates the list of episodes to fillermark.
     */
    fun fillermarkUpdates(updates: List<AnimeUpdatesItem>, fillermark: Boolean) {
        screenModelScope.launchIO {
            updates
                .filterNot { it.update.fillermark == fillermark }
                .map { EpisodeUpdate(id = it.update.episodeId, fillermark = fillermark) }
                .let { updateEpisode.awaitAll(it) }
        }
        toggleAllSelection(false)
    }

    /**
     * Downloads the given list of episodes with the manager.
     * @param updatesItem the list of episodes to download.
     */
    private fun downloadEpisodes(updatesItem: List<AnimeUpdatesItem>, alt: Boolean = false) {
        screenModelScope.launchNonCancellable {
            val groupedUpdates = updatesItem.groupBy { it.update.animeId }.values
            for (updates in groupedUpdates) {
                val animeId = updates.first().update.animeId
                val anime = getAnime.await(animeId) ?: run {
                    sayEntryMissing()
                    continue
                }
                // Don't download if source isn't available
                sourceManager.get(anime.source) ?: run {
                    sayEntryMissing()
                    continue
                }
                val episodes = updates.mapNotNull { getEpisode.await(it.update.episodeId) }
                downloadManager.downloadEpisodes(anime, episodes, true, alt)
            }
        }
    }

    /**
     * Delete selected episodes
     *
     * @param updatesItem list of episodes
     */
    fun deleteEpisodes(updatesItem: List<AnimeUpdatesItem>) {
        screenModelScope.launchNonCancellable {
            updatesItem
                .groupBy { it.update.animeId }
                .entries
                .forEach { (animeId, updates) ->
                    val anime = getAnime.await(animeId) ?: run {
                        sayEntryMissing()
                        return@forEach
                    }
                    val source = sourceManager.get(anime.source) ?: run {
                        sayEntryMissing()
                        return@forEach
                    }
                    val episodes = updates.mapNotNull { getEpisode.await(it.update.episodeId) }
                    // What the deletion actually took, not what it was asked to take: a folder that
                    // would not delete leaves the file, and this map only clears on a cache change,
                    // which a failed delete does not produce - so the one file still on the phone was
                    // the one the row showed as not downloaded.
                    val deleted = downloadManager.deleteEpisodesNow(episodes, anime, source, onRead = false)
                    // Deleted by this screen, so the rows are told without waiting for the cache.
                    deleted.removed.forEach { downloadStates[it.id] = AnimeDownload.State.NOT_DOWNLOADED }
                }
        }
        toggleAllSelection(false)
    }

    fun showConfirmDeleteEpisodes(updatesItem: List<AnimeUpdatesItem>) {
        setDialog(Dialog.DeleteConfirmation(updatesItem))
    }

    /** Deletes what the confirmation covered, and clears the selection it was asked about. */
    fun confirmDeleteEpisodes(dialog: Dialog.DeleteConfirmation) {
        setDialog(null)
        toggleAllSelection(false)
        deleteEpisodes(dialog.toDelete)
    }

    private fun showQualitiesDialog(update: AnimeUpdatesWithRelations) {
        setDialog(
            Dialog.ShowQualities(
                update.episodeName,
                update.episodeId,
                update.animeId,
                update.sourceId,
            ),
        )
    }

    fun toggleSelection(
        item: AnimeUpdatesItem,
        selected: Boolean,
        userSelected: Boolean = false,
        fromLongPress: Boolean = false,
    ) {
        mutableState.update { state ->
            val newItems = state.items.toMutableList().apply {
                val selectedIndex = indexOfFirst { it.update.episodeId == item.update.episodeId }
                if (selectedIndex < 0) return@apply

                val selectedItem = get(selectedIndex)
                if (selectedItem.selected == selected) return@apply

                val firstSelection = none { it.selected }
                set(selectedIndex, selectedItem.copy(selected = selected))
                selectedEpisodeIds.addOrRemove(item.update.episodeId, selected)

                if (selected && userSelected && fromLongPress) {
                    if (firstSelection) {
                        selectedPositions[0] = selectedIndex
                        selectedPositions[1] = selectedIndex
                    } else {
                        // Try to select the items in-between when possible
                        val range: IntRange
                        if (selectedIndex < selectedPositions[0]) {
                            range = selectedIndex + 1..<selectedPositions[0]
                            selectedPositions[0] = selectedIndex
                        } else if (selectedIndex > selectedPositions[1]) {
                            range = (selectedPositions[1] + 1)..<selectedIndex
                            selectedPositions[1] = selectedIndex
                        } else {
                            // Just select itself
                            range = IntRange.EMPTY
                        }

                        range.forEach {
                            val inbetweenItem = get(it)
                            if (!inbetweenItem.selected) {
                                selectedEpisodeIds.add(inbetweenItem.update.episodeId)
                                set(it, inbetweenItem.copy(selected = true))
                            }
                        }
                    }
                } else if (userSelected && !fromLongPress) {
                    if (!selected) {
                        if (selectedIndex == selectedPositions[0]) {
                            selectedPositions[0] = indexOfFirst { it.selected }
                        } else if (selectedIndex == selectedPositions[1]) {
                            selectedPositions[1] = indexOfLast { it.selected }
                        }
                    } else {
                        if (selectedIndex < selectedPositions[0]) {
                            selectedPositions[0] = selectedIndex
                        } else if (selectedIndex > selectedPositions[1]) {
                            selectedPositions[1] = selectedIndex
                        }
                    }
                }
            }
            state.copy(items = newItems.toPersistentList())
        }
    }

    fun toggleAllSelection(selected: Boolean) {
        mutableState.update { state ->
            val newItems = state.items.map {
                selectedEpisodeIds.addOrRemove(it.update.episodeId, selected)
                it.copy(selected = selected)
            }
            state.copy(items = newItems.toPersistentList())
        }

        selectedPositions[0] = -1
        selectedPositions[1] = -1
    }

    fun invertSelection() {
        mutableState.update { state ->
            val newItems = state.items.map {
                selectedEpisodeIds.addOrRemove(it.update.episodeId, !it.selected)
                it.copy(selected = !it.selected)
            }
            state.copy(items = newItems.toPersistentList())
        }
        selectedPositions[0] = -1
        selectedPositions[1] = -1
    }

    fun setDialog(dialog: Dialog?) {
        mutableState.update { it.copy(dialog = dialog) }
    }

    fun resetNewUpdatesCount() {
        libraryPreferences.newAnimeUpdatesCount().set(0)
    }

    @Immutable
    data class State(
        val isLoading: Boolean = true,
        val items: PersistentList<AnimeUpdatesItem> = persistentListOf(),
        val dialog: Dialog? = null,
        /** True when the list stops at its window and there is more behind it. */
        val hasOlderUpdates: Boolean = false,
        /** True when the list stopped at the number of rows it asks for, not at its window. */
        val atRowCap: Boolean = false,
        /** The window the list is on, in months, for the line that says where it stops. */
        val limitMonths: Int = DEFAULT_LIMIT_MONTHS,
    ) {
        val selected = items.filter { it.selected }
        val selectionMode = selected.isNotEmpty()

        fun getUiModel(): List<AnimeUpdatesUiModel> {
            return items
                .map { AnimeUpdatesUiModel.Item(it) }
                .insertSeparators { before, after ->
                    val beforeDate = before?.item?.update?.dateFetch?.toLocalDate()
                    val afterDate = after?.item?.update?.dateFetch?.toLocalDate()
                    when {
                        beforeDate != afterDate && afterDate != null -> AnimeUpdatesUiModel.Header(afterDate)
                        // Return null to avoid adding a separator between two items.
                        else -> null
                    }
                }
        }
    }

    sealed interface Dialog {
        data class DeleteConfirmation(val toDelete: List<AnimeUpdatesItem>) : Dialog
        data class ConfirmMarkSeen(val episodes: List<Episode>, val count: Int) : Dialog
        data class ShowQualities(
            val episodeTitle: String,
            val episodeId: Long,
            val animeId: Long,
            val sourceId: Long,
        ) : Dialog
    }

    sealed interface Event {
        data object InternalError : Event
        data class LibraryUpdateTriggered(val started: Boolean) : Event
    }
}

@Immutable
data class AnimeUpdatesItem(
    val update: AnimeUpdatesWithRelations,
    val downloadStateProvider: () -> AnimeDownload.State,
    val downloadProgressProvider: () -> Int,
    val selected: Boolean = false,
)

/** The most rows the updates query returns, whatever the window is. */
private const val UPDATE_LIST_CAP = 500

/** The window the updates list asks for, in months. */
private const val DEFAULT_LIMIT_MONTHS = 3

/** The window it asks for once he has asked to see everything. */
private const val WIDEST_LIMIT_MONTHS = 600
