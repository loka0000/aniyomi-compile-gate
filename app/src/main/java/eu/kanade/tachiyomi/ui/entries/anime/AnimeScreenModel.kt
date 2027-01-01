package eu.kanade.tachiyomi.ui.entries.anime

import android.app.Application
import android.content.Context
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.flowWithLifecycle
import aniyomi.core.common.torrent.TorrentPreferences
import aniyomi.core.common.torrent.TorrentServerUtils
import aniyomi.domain.anime.SeasonAnime
import aniyomi.domain.anime.SeasonDisplayMode
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.core.preference.asState
import eu.kanade.core.util.addOrRemove
import eu.kanade.core.util.insertSeparators
import eu.kanade.domain.entries.anime.interactor.SetAnimeViewerFlags
import eu.kanade.domain.entries.anime.interactor.SyncRelatedAnimeWithSource
import eu.kanade.domain.entries.anime.interactor.UpdateAnime
import eu.kanade.domain.entries.anime.model.downloadedFilter
import eu.kanade.domain.entries.anime.model.seasonDownloadedFilter
import eu.kanade.domain.items.episode.interactor.SetSeenStatus
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.track.anime.interactor.AddAnimeTracks
import eu.kanade.domain.track.anime.interactor.RefreshAnimeTracks
import eu.kanade.domain.track.anime.interactor.TrackEpisode
import eu.kanade.domain.track.model.AutoTrackState
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.presentation.entries.DownloadAction
import eu.kanade.presentation.entries.anime.components.EpisodeDownloadAction
import eu.kanade.presentation.util.formattedMessage
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.UnmeteredSource
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.data.airday.EpisodeAirDay
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadCache
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload
import eu.kanade.tachiyomi.data.download.anime.model.DownloadStats
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.data.tmdb.TmdbLink
import eu.kanade.tachiyomi.data.torrent.service.TorrentServerService
import eu.kanade.tachiyomi.data.track.EnhancedAnimeTracker
import eu.kanade.tachiyomi.data.track.ExtraTrackLink
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.toTrack
import eu.kanade.tachiyomi.source.anime.AnimeVideosSource
import eu.kanade.tachiyomi.source.anime.isSourceForTorrents
import eu.kanade.tachiyomi.source.anime.isVideosFolder
import eu.kanade.tachiyomi.ui.entries.anime.track.AnimeTrackItem
import eu.kanade.tachiyomi.ui.player.settings.GesturePreferences
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.util.AniChartApi
import eu.kanade.tachiyomi.util.episode.getEpisodeHeIsOn
import eu.kanade.tachiyomi.util.removeCovers
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.domain.items.episode.interactor.FilterEpisodesForDownload
import mihon.domain.source.interactor.UpdateAnimeFromRemote
import tachiyomi.core.common.i18n.pluralStringResource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.CheckboxState
import tachiyomi.core.common.preference.TriState
import tachiyomi.core.common.preference.mapAsCheckboxState
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.launchNonCancellable
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.anime.interactor.SetAnimeCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.interactor.GetAnimeWithEpisodesAndSeasons
import tachiyomi.domain.entries.anime.interactor.GetDuplicateLibraryAnime
import tachiyomi.domain.entries.anime.interactor.GetRelatedAnime
import tachiyomi.domain.entries.anime.interactor.SetAnimeEpisodeFlags
import tachiyomi.domain.entries.anime.interactor.SetAnimeSeasonFlags
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.model.AnimeRelationGroup
import tachiyomi.domain.entries.anime.model.NoSeasonsException
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import tachiyomi.domain.entries.applyFilter
import tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.domain.items.episode.interactor.SetAnimeDefaultEpisodeFlags
import tachiyomi.domain.items.episode.interactor.UpdateEpisode
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.model.EpisodeUpdate
import tachiyomi.domain.items.episode.model.NoEpisodesException
import tachiyomi.domain.items.episode.repository.EpisodeRepository
import tachiyomi.domain.items.episode.service.calculateEpisodeGap
import tachiyomi.domain.items.episode.service.getEpisodeSort
import tachiyomi.domain.items.season.interactor.GetAnimeSeasonsByParentId
import tachiyomi.domain.items.season.interactor.SetAnimeDefaultSeasonFlags
import tachiyomi.domain.items.season.service.getSeasonSortComparator
import tachiyomi.domain.items.season.service.seasonSortAlphabetically
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.track.anime.interactor.GetAnimeTracks
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.source.local.entries.anime.isLocal
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.Calendar
import kotlin.math.floor

/** A stored airing moment further out than this is a broken value, not a next episode. */
private const val FARTHEST_STORED_AIRING_SECONDS = 400L * 24L * 60L * 60L

class AnimeScreenModel(
    private val context: Context,
    private val lifecycle: Lifecycle,
    private val animeId: Long,
    private val isFromSource: Boolean,
    private val libraryPreferences: LibraryPreferences = Injekt.get(),
    private val trackPreferences: TrackPreferences = Injekt.get(),
    internal val playerPreferences: PlayerPreferences = Injekt.get(),
    internal val gesturePreferences: GesturePreferences = Injekt.get(),
    private val torrentPreferences: TorrentPreferences = Injekt.get(),
    private val sourcePreferences: SourcePreferences = Injekt.get(),
    private val trackerManager: TrackerManager = Injekt.get(),
    private val trackEpisode: TrackEpisode = Injekt.get(),
    private val sourceManager: AnimeSourceManager = Injekt.get(),
    private val downloadManager: AnimeDownloadManager = Injekt.get(),
    private val downloadCache: AnimeDownloadCache = Injekt.get(),
    private val downloadPreferences: DownloadPreferences = Injekt.get(),
    private val getAnimeAndEpisodesAndSeasons: GetAnimeWithEpisodesAndSeasons = Injekt.get(),
    private val getAnimeSeasonsByParentId: GetAnimeSeasonsByParentId = Injekt.get(),
    private val getDuplicateLibraryAnime: GetDuplicateLibraryAnime = Injekt.get(),
    private val setAnimeEpisodeFlags: SetAnimeEpisodeFlags = Injekt.get(),
    private val setAnimeDefaultEpisodeFlags: SetAnimeDefaultEpisodeFlags = Injekt.get(),
    private val setAnimeSeasonFlags: SetAnimeSeasonFlags = Injekt.get(),
    private val setAnimeDefaultSeasonFlags: SetAnimeDefaultSeasonFlags = Injekt.get(),
    private val getRelatedAnime: GetRelatedAnime = Injekt.get(),
    private val syncRelatedAnimeWithSource: SyncRelatedAnimeWithSource = Injekt.get(),
    private val setSeenStatus: SetSeenStatus = Injekt.get(),
    private val updateEpisode: UpdateEpisode = Injekt.get(),
    private val updateAnime: UpdateAnime = Injekt.get(),
    private val getCategories: GetAnimeCategories = Injekt.get(),
    private val getTracks: GetAnimeTracks = Injekt.get(),
    private val addTracks: AddAnimeTracks = Injekt.get(),
    private val setAnimeCategories: SetAnimeCategories = Injekt.get(),
    private val animeRepository: AnimeRepository = Injekt.get(),
    private val getEpisodesByAnimeId: GetEpisodesByAnimeId = Injekt.get(),
    private val episodeRepository: EpisodeRepository = Injekt.get(),
    private val filterEpisodesForDownload: FilterEpisodesForDownload = Injekt.get(),
    private val updateAnimeFromRemote: UpdateAnimeFromRemote = Injekt.get(),
    private val torrentServerUtils: TorrentServerUtils = Injekt.get(),
    internal val setAnimeViewerFlags: SetAnimeViewerFlags = Injekt.get(),
    val snackbarHostState: SnackbarHostState = SnackbarHostState(),
) : StateScreenModel<AnimeScreenModel.State>(State.Loading) {

    private val successState: State.Success?
        get() = state.value as? State.Success

    val anime: Anime?
        get() = successState?.anime

    val source: AnimeSource?
        get() = successState?.source

    private val isFavorited: Boolean
        get() = anime?.favorite ?: false

    private val processedEpisodes: List<EpisodeList.Item>?
        get() = successState?.processedEpisodes

    // The crossing is deliberate, and it is the same one the manga screen makes: the start slot is
    // the right swipe (me.saket.swipe reveals startActions on a right swipe) and the right swipe's
    // row is the one titled "Episode on swipe to right", which the settings screen binds to
    // swipeEpisodeEndAction(). The two accessors store under each other's keys, which is what makes
    // this look like a mistake - but the titles are the user's contract, not the key names. See
    // MangaScreenModel's chapterSwipeStartAction for the same two lines.
    val episodeSwipeStartAction = libraryPreferences.swipeEpisodeEndAction().get()
    val episodeSwipeEndAction = libraryPreferences.swipeEpisodeStartAction().get()
    var autoTrackState = trackPreferences.autoUpdateTrackOnMarkRead().get()

    val showNextEpisodeAirTime = trackPreferences.showNextEpisodeAiringTime().get()

    // Followed, not read once: the selection bar decides which play button to draw from the same
    // preference, so a snapshot taken when the screen was built disagreed with it after the setting
    // changed, and the bar could end up with no play button at all.
    val alwaysUseExternalPlayer by playerPreferences.alwaysUseExternalPlayer().asState(screenModelScope)

    // Follows the setting while the screen is open: it was read once when the screen was built,
    // so the related row kept the mode it was opened with.
    val relatedAnimeDisplayMode by sourcePreferences.sourceDisplayMode().asState(screenModelScope)

    val isUpdateIntervalEnabled =
        LibraryPreferences.ENTRY_OUTSIDE_RELEASE_PERIOD in libraryPreferences.autoUpdateItemRestrictions().get()

    private val selectedPositions: Array<Int> = arrayOf(-1, -1) // first and last selected index in list
    private val selectedEpisodeIds: HashSet<Long> = HashSet()

    internal var isFromChangeCategory: Boolean = false

    internal val autoOpenTrack: Boolean
        get() = successState?.hasLoggedInTrackers == true && trackPreferences.trackOnAddingToLibrary().get()

    /**
     * Helper function to update the UI state only if it's currently in success state
     */
    private inline fun updateSuccessState(func: (State.Success) -> State.Success) {
        mutableState.update {
            when (it) {
                State.Loading -> it
                is State.Success -> func(it)
            }
        }
    }

    init {
        // Opening the series is him answering the bell, so the card goes: it used to stay in the
        // shade until he swiped it away, and the episode he came for was already open in front of it.
        context.cancelNotification(Notifications.upcomingReleasedId(animeId))

        screenModelScope.launchIO {
            combine(
                getAnimeAndEpisodesAndSeasons.subscribe(animeId).distinctUntilChanged(),
                downloadCache.changes,
                downloadManager.queueState,
            ) { animeAndEpisodesAndSeasons, _, _ -> animeAndEpisodesAndSeasons }
                .flowWithLifecycle(lifecycle)
                .collectLatest { (anime, episodes, seasons) ->
                    updateSuccessState {
                        it.copy(
                            anime = anime,
                            episodes = episodes.toEpisodeListItems(anime),
                            seasons = seasons.toAnimeSeasonItems(),
                        )
                    }
                }
        }

        observeDownloads()

        screenModelScope.launchIO {
            // The row can be gone - a stale deeplink, a season a refresh removed, a restored
            // navigation stack - and awaitAnime throws for it. That is an empty screen, not a crash.
            val anime = try {
                getAnimeAndEpisodesAndSeasons.awaitAnime(animeId)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logcat(LogPriority.ERROR, e) { "Could not load anime $animeId" }
                return@launchIO
            }
            val source = sourceManager.getOrStub(anime.source)

            val episodes = if (anime.fetchType == FetchType.Seasons) {
                emptyList()
            } else {
                getAnimeAndEpisodesAndSeasons.awaitEpisodes(animeId)
                    .toEpisodeListItems(anime)
            }

            val seasons = if (anime.fetchType == FetchType.Episodes) {
                emptyList()
            } else {
                getAnimeAndEpisodesAndSeasons.awaitSeasons(animeId)
                    .toAnimeSeasonItems()
            }

            // A season entry is its own row, so the source's other seasons hang off the parent.
            // That list is what the strip's season switcher offers, and it comes from the source,
            // never from a tracker, so it is the same list whichever site is linked.
            val parentId = anime.parentId
            val siblingSeasons = if (anime.fetchType == FetchType.Episodes && parentId != null) {
                getAnimeSeasonsByParentId.await(parentId).toAnimeSeasonItems()
            } else {
                emptyList()
            }

            if (!anime.favorite) {
                setAnimeDefaultEpisodeFlags.await(anime)
                setAnimeDefaultSeasonFlags.await(anime)
            }

            val needRefreshInfo = !anime.initialized
            // The videos folder is this phone's own folder: a video deleted from anywhere - the
            // player, the library, a file manager - has to lose its row, and a video dropped in
            // there has to appear. Reading it is a listing of a few names, so it is read every
            // time the entry is opened.
            val needRefreshEpisode = anime.fetchType == FetchType.Episodes &&
                (episodes.isEmpty() || anime.source == AnimeVideosSource.ID)
            val needRefreshSeason = seasons.isEmpty() && anime.fetchType == FetchType.Seasons

            // Show what we have earlier
            mutableState.update {
                State.Success(
                    anime = anime,
                    source = source,
                    isFromSource = isFromSource,
                    episodes = episodes,
                    seasons = seasons,
                    siblingSeasons = siblingSeasons,
                    airDropDays = EpisodeAirDay.days(anime.id),
                    isRefreshingData = needRefreshInfo || needRefreshEpisode || needRefreshSeason,
                    dialog = null,
                )
            }
            // Start observe tracking since it only needs animeId
            observeTrackers()

            observeRelatedAnime()
            syncRelatedAnime()

            // Fetch info-episodes when needed
            if ((needRefreshInfo || needRefreshEpisode || needRefreshSeason) && screenModelScope.isActive) {
                fetchAllFromSource(
                    manualFetch = false,
                    fetchDetails = needRefreshInfo,
                    fetchEpisodes = needRefreshEpisode,
                    fetchSeasons = needRefreshSeason,
                )
            }

            // Initial loading finished
            updateSuccessState { it.copy(isRefreshingData = false) }
        }
    }

    fun fetchAllFromSource(manualFetch: Boolean = true) {
        screenModelScope.launch {
            updateSuccessState { it.copy(isRefreshingData = true) }
            fetchAllFromSource(
                manualFetch = manualFetch,
                fetchDetails = true,
                fetchEpisodes = true,
                fetchSeasons = true,
            )
            updateSuccessState { it.copy(isRefreshingData = false) }
            successState?.let { updateAiringTime(it.anime, it.trackItems, manualFetch) }
        }
    }

    private suspend fun fetchAllFromSource(
        manualFetch: Boolean,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
        fetchSeasons: Boolean,
    ) {
        val state = successState ?: return

        startTorrentServer(state.source)

        if (fetchDetails) {
            syncRelatedAnime(forceRefresh = true)
        }

        try {
            withUIContext {
                when (state.anime.fetchType) {
                    FetchType.Episodes -> {
                        val update = updateAnimeFromRemote.awaitEpisodesUpdate(
                            source = state.source,
                            anime = state.anime,
                            fetchDetails = fetchDetails,
                            fetchEpisodes = fetchEpisodes,
                            manualFetch = manualFetch,
                        )
                            .getOrThrow()

                        if (manualFetch) {
                            downloadNewEpisodes(update.newEpisodes)
                        }
                    }
                    FetchType.Seasons -> {
                        val update = updateAnimeFromRemote.awaitSeasonsUpdate(
                            source = state.source,
                            anime = state.anime,
                            fetchDetails = fetchDetails,
                            fetchSeasons = fetchSeasons,
                            manualFetch = manualFetch,
                        )
                            .getOrThrow()

                        if (libraryPreferences.updateSeasonOnRefresh().get()) {
                            fetchEpisodesFromSeasons(update.newSeasons, manualFetch)
                        }
                    }
                }
            }
        } catch (_: CancellationException) {
            // ignore
        } catch (e: Exception) {
            val message = when (e) {
                is NoEpisodesException -> {
                    context.stringResource(AYMR.strings.no_episodes_error)
                }
                is NoSeasonsException -> {
                    context.stringResource(AYMR.strings.no_seasons_error)
                }
                else -> {
                    logcat(LogPriority.ERROR, e)
                    with(context) { e.formattedMessage }
                }
            }

            screenModelScope.launch {
                snackbarHostState.showSnackbar(message = message)
            }
        }
    }

    // Anime info - start

    fun toggleFavorite() {
        toggleFavorite(
            onRemoved = {
                screenModelScope.launch {
                    if (!hasDownloads()) return@launch
                    val result = snackbarHostState.showSnackbar(
                        message = context.stringResource(AYMR.strings.delete_downloads_for_anime),
                        actionLabel = context.stringResource(MR.strings.action_delete),
                        withDismissAction = true,
                    )
                    if (result == SnackbarResult.ActionPerformed) {
                        deleteDownloads()
                    }
                }
            },
        )
    }

    /**
     * Update favorite status of anime, (removes / adds) anime (to / from) library.
     */
    fun toggleFavorite(
        onRemoved: () -> Unit,
        checkDuplicate: Boolean = true,
    ) {
        val state = successState ?: return
        screenModelScope.launchIO {
            val anime = state.anime

            if (isFavorited) {
                // The folder is a permanent entry: the removal is refused below, and a press that
                // did nothing in silence reads as a press that missed, so it says why.
                if (anime.isVideosFolder()) {
                    withUIContext { context.toast(AYMR.strings.videos_folder_cannot_leave_library) }
                    return@launchIO
                }
                // Remove from library
                if (updateAnime.awaitUpdateFavorite(anime.id, false)) {
                    // Remove covers and update last modified in db
                    if (anime.removeCovers() != anime) {
                        updateAnime.awaitUpdateCoverLastModified(anime.id)
                    }
                    withUIContext { onRemoved() }
                }
            } else {
                // Add to library
                // First, check if duplicate exists if callback is provided
                if (checkDuplicate) {
                    val duplicate = getDuplicateLibraryAnime.await(anime).getOrNull(0)
                    if (duplicate != null) {
                        updateSuccessState {
                            it.copy(
                                dialog = Dialog.DuplicateAnime(anime, duplicate),
                            )
                        }
                        return@launchIO
                    }
                }

                // Now check if user previously set categories, when available
                val categories = getCategories()
                val defaultCategoryId = libraryPreferences.defaultAnimeCategory().get().toLong()
                val defaultCategory = categories.find { it.id == defaultCategoryId }
                when {
                    // Default category set
                    defaultCategory != null -> {
                        val result = updateAnime.awaitUpdateFavorite(anime.id, true)
                        if (!result) return@launchIO
                        moveAnimeToCategory(defaultCategory)
                    }

                    // Automatic 'Default' or no categories
                    defaultCategoryId == 0L || categories.isEmpty() -> {
                        val result = updateAnime.awaitUpdateFavorite(anime.id, true)
                        if (!result) return@launchIO
                        moveAnimeToCategory(null)
                    }

                    // Choose a category
                    else -> {
                        isFromChangeCategory = true
                        showChangeCategoryDialog()
                    }
                }

                // Finally match with enhanced tracking when available
                addTracks.bindEnhancedTrackers(anime, state.source)
                if (autoOpenTrack) {
                    showTrackDialog()
                }
            }
        }
    }

    fun showChangeCategoryDialog() {
        val anime = successState?.anime ?: return
        screenModelScope.launch {
            val categories = getCategories()
            val selection = getAnimeCategoryIds(anime)
            updateSuccessState { successState ->
                successState.copy(
                    dialog = Dialog.ChangeCategory(
                        anime = anime,
                        initialSelection = categories.mapAsCheckboxState { it.id in selection }.toImmutableList(),
                    ),
                )
            }
        }
    }

    fun showSetAnimeFetchIntervalDialog() {
        val anime = successState?.anime ?: return
        updateSuccessState {
            it.copy(dialog = Dialog.SetAnimeFetchInterval(anime))
        }
    }

    fun setFetchInterval(anime: Anime, interval: Int) {
        screenModelScope.launchIO {
            if (
                updateAnime.awaitUpdateFetchInterval(
                    // Custom intervals are negative
                    anime.copy(fetchInterval = -interval),
                )
            ) {
                val updatedAnime = animeRepository.getAnimeById(anime.id)
                updateSuccessState { it.copy(anime = updatedAnime) }
            }
        }
    }

    /**
     * Returns true if the anime has any downloads.
     */
    private fun hasDownloads(): Boolean {
        val anime = successState?.anime ?: return false
        return downloadManager.getDownloadCount(anime) > 0
    }

    /**
     * Deletes all the downloads for the anime.
     */
    private fun deleteDownloads() {
        val state = successState ?: return
        if (state.anime.isVideosFolder()) {
            // The «Aniyomi videos» folder is not the download provider's: deleteAnime looked for a
            // directory that source never has, so unfavouriting with «delete downloads» ticked
            // deleted nothing and said nothing. Its files go the way the library's delete takes them.
            screenModelScope.launchNonCancellable {
                downloadManager.deleteEpisodes(
                    getEpisodesByAnimeId.await(state.anime.id),
                    state.anime,
                    state.source,
                    onRead = false,
                )
            }
            return
        }
        downloadManager.deleteAnime(state.anime, state.source)
    }

    /**
     * Get user categories.
     *
     * @return List of categories, not including the default category
     */
    suspend fun getCategories(): List<Category> {
        return getCategories.await().filterNot { it.isSystemCategory }
    }

    /**
     * Gets the category id's the anime is in, if the anime is not in a category, returns the default id.
     *
     * @param anime the anime to get categories from.
     * @return Array of category ids the anime is in, if none returns default id
     */
    private suspend fun getAnimeCategoryIds(anime: Anime): List<Long> {
        return getCategories.await(anime.id)
            .map { it.id }
    }

    fun moveAnimeToCategoriesAndAddToLibrary(anime: Anime, categories: List<Long>) {
        moveAnimeToCategory(categories)
        if (anime.favorite) return

        screenModelScope.launchIO {
            updateAnime.awaitUpdateFavorite(anime.id, true)
        }
    }

    /**
     * Move the given anime to categories.
     *
     * @param categories the selected categories.
     */
    private fun moveAnimeToCategories(categories: List<Category>) {
        val categoryIds = categories.map { it.id }
        moveAnimeToCategory(categoryIds)
    }

    private fun moveAnimeToCategory(categoryIds: List<Long>) {
        screenModelScope.launchIO {
            setAnimeCategories.await(animeId, categoryIds)
        }
    }

    /**
     * Move the given anime to the category.
     *
     * @param category the selected category, or null for default category.
     */
    private fun moveAnimeToCategory(category: Category?) {
        moveAnimeToCategories(listOfNotNull(category))
    }

    // Anime info - end

    // Episodes list - start

    private fun observeDownloads() {
        screenModelScope.launchIO {
            downloadManager.statusFlow()
                .filter { it.anime.id == successState?.anime?.id }
                .catch { error -> logcat(LogPriority.ERROR, error) }
                .flowWithLifecycle(lifecycle)
                .collect {
                    withUIContext {
                        updateDownloadState(it)
                    }
                }
        }

        screenModelScope.launchIO {
            downloadManager.progressFlow()
                .filter { it.anime.id == successState?.anime?.id }
                .catch { error -> logcat(LogPriority.ERROR, error) }
                .flowWithLifecycle(lifecycle)
                .collect {
                    withUIContext {
                        updateDownloadState(it)
                    }
                }
        }
    }

    private fun updateDownloadState(download: AnimeDownload) {
        updateSuccessState { successState ->
            val modifiedIndex = successState.episodes.indexOfFirst { it.id == download.episode.id }
            if (modifiedIndex < 0) return@updateSuccessState successState

            val newEpisodes = successState.episodes.toMutableList().apply {
                val item = removeAt(modifiedIndex)
                    .copy(
                        downloadState = download.status,
                        downloadProgress = download.progress,
                        downloadStats = download.stats
                            .takeIf { download.status == AnimeDownload.State.DOWNLOADING },
                    )
                add(modifiedIndex, item)
            }
            successState.copy(episodes = newEpisodes)
        }
    }

    private fun List<Episode>.toEpisodeListItems(anime: Anime): List<EpisodeList.Item> {
        val isLocal = anime.isLocal()
        return map { episode ->
            val activeDownload = if (isLocal) {
                null
            } else {
                downloadManager.getQueuedDownloadOrNull(episode.id)
            }
            // A local series and the «Aniyomi videos» folder are files on this phone that the
            // download cache does not index; asking it made every one of them read NOT_DOWNLOADED,
            // so the row offered to download a file that was already there.
            val downloaded = if (isLocal || anime.isVideosFolder()) {
                true
            } else {
                downloadManager.isEpisodeDownloaded(
                    episode.name,
                    episode.scanlator,
                    anime.title,
                    anime.source,
                )
            }
            val downloadState = when {
                activeDownload != null -> activeDownload.status
                downloaded -> AnimeDownload.State.DOWNLOADED
                else -> AnimeDownload.State.NOT_DOWNLOADED
            }

            EpisodeList.Item(
                episode = episode,
                downloadState = downloadState,
                downloadProgress = activeDownload?.progress ?: 0,
                selected = episode.id in selectedEpisodeIds,
                downloadStats = activeDownload
                    ?.stats
                    ?.takeIf { activeDownload.status == AnimeDownload.State.DOWNLOADING },
            )
        }
    }

    private fun List<SeasonAnime>.toAnimeSeasonItems(): List<AnimeSeasonItem> {
        return map { seasonAnime ->
            AnimeSeasonItem(
                seasonAnime = seasonAnime,
                downloadCount = downloadManager.getDownloadCount(seasonAnime.anime).toLong(),
                unseenCount = seasonAnime.unseenCount,
                isLocal = seasonAnime.anime.isLocal(),
                sourceLanguage = sourceManager.getOrStub(seasonAnime.anime.source).lang,
                showContinueOverlay = false,
            )
        }
    }

    fun isTorrentEnabled(): Boolean {
        return torrentPreferences.torrServerEnable().get()
    }

    private suspend fun startTorrentServer(source: AnimeSource?) {
        if (isTorrentEnabled() && source.isSourceForTorrents()) {
            TorrentServerService.start()
            TorrentServerService.wait(10)
            torrentServerUtils.setTrackersList()
        }
    }

    /**
     * Fetch episodes from all seasons of an anime.
     */
    private suspend fun CoroutineScope.fetchEpisodesFromSeasons(seasons: List<Anime>, manualFetch: Boolean) {
        val state = successState ?: return

        val fetch: suspend (Anime) -> Unit = { s ->
            // Only fetch seasons with `Episodes` fetch type and only for non completed, unless they
            // haven't been fetched at all.
            if (s.fetchType === FetchType.Episodes && (s.lastUpdate == 0L || s.status.toInt() != SAnime.COMPLETED)) {
                try {
                    updateAnimeFromRemote.awaitEpisodesUpdate(
                        source = state.source,
                        anime = s,
                        fetchEpisodes = true,
                        manualFetch = manualFetch,
                    )
                } catch (e: Throwable) {
                    logcat(LogPriority.ERROR, e)
                }
            }
        }

        if (state.source is UnmeteredSource) {
            seasons.map { s ->
                async(Dispatchers.IO) {
                    fetch(s)
                }
            }.awaitAll()
        } else {
            seasons.forEach { s ->
                ensureActive()
                fetch(s)
            }
        }
    }

    /**
     * @throws IllegalStateException if the swipe action is [LibraryPreferences.EpisodeSwipeAction.Disabled]
     */
    fun episodeSwipe(episodeItem: EpisodeList.Item, swipeAction: LibraryPreferences.EpisodeSwipeAction) {
        screenModelScope.launch {
            executeEpisodeSwipeAction(episodeItem, swipeAction)
        }
    }

    /**
     * @throws IllegalStateException if the swipe action is [LibraryPreferences.EpisodeSwipeAction.Disabled]
     */
    private fun executeEpisodeSwipeAction(
        episodeItem: EpisodeList.Item,
        swipeAction: LibraryPreferences.EpisodeSwipeAction,
    ) {
        val episode = episodeItem.episode
        when (swipeAction) {
            LibraryPreferences.EpisodeSwipeAction.ToggleSeen -> {
                markEpisodesSeen(listOf(episode), !episode.seen)
            }
            LibraryPreferences.EpisodeSwipeAction.ToggleBookmark -> {
                bookmarkEpisodes(listOf(episode), !episode.bookmark)
            }
            LibraryPreferences.EpisodeSwipeAction.ToggleFillermark -> {
                fillermarkEpisodes(listOf(episode), !episode.fillermark)
            }
            LibraryPreferences.EpisodeSwipeAction.Download -> {
                val downloadAction: EpisodeDownloadAction = when (episodeItem.downloadState) {
                    AnimeDownload.State.ERROR,
                    AnimeDownload.State.NOT_DOWNLOADED,
                    -> EpisodeDownloadAction.START_NOW
                    AnimeDownload.State.QUEUE,
                    AnimeDownload.State.DOWNLOADING,
                    -> EpisodeDownloadAction.CANCEL
                    AnimeDownload.State.PAUSED -> EpisodeDownloadAction.RESUME
                    AnimeDownload.State.DOWNLOADED -> EpisodeDownloadAction.DELETE
                }
                runEpisodeDownloadActions(
                    items = listOf(episodeItem),
                    action = downloadAction,
                )
            }
            LibraryPreferences.EpisodeSwipeAction.Disabled -> throw IllegalStateException()
        }
    }

    /** The episode he is on in [anime], or null when there is nothing left of it. */
    suspend fun getEpisodeHeIsOn(anime: Anime): Episode? {
        return getEpisodesByAnimeId.await(anime.id).getEpisodeHeIsOn(anime, downloadManager)
    }

    /**
     * The episode he is on: the one he started and has not finished, and when there is none, the
     * first he has not watched. Null when he has watched everything.
     */
    fun getEpisodeHeIsOn(): Episode? {
        val successState = successState ?: return null
        return successState.episodes.getEpisodeHeIsOn(successState.anime)
    }

    private fun getUnseenEpisodes(): List<Episode> {
        return successState?.processedEpisodes
            ?.filter { (episode, dlStatus) -> !episode.seen && dlStatus == AnimeDownload.State.NOT_DOWNLOADED }
            ?.map { it.episode }
            ?.toList()
            ?: emptyList()
    }

    private fun getUnseenEpisodesSorted(): List<Episode> {
        val anime = successState?.anime ?: return emptyList()
        val episodes = getUnseenEpisodes().sortedWith(getEpisodeSort(anime))
        return if (anime.sortDescending()) episodes.reversed() else episodes
    }

    private fun startDownload(
        episodes: List<Episode>,
        startNow: Boolean,
        video: Video? = null,
    ) {
        val successState = successState ?: return

        screenModelScope.launchNonCancellable {
            if (startNow) {
                val episodeId = episodes.singleOrNull()?.id ?: return@launchNonCancellable
                downloadManager.startDownloadNow(episodeId)
            } else {
                downloadEpisodes(episodes, false, video)
            }
            if (!isFavorited && !successState.hasPromptedToAddBefore) {
                updateSuccessState { state ->
                    state.copy(hasPromptedToAddBefore = true)
                }
                val result = snackbarHostState.showSnackbar(
                    message = context.stringResource(AYMR.strings.snack_add_to_anime_library),
                    actionLabel = context.stringResource(MR.strings.action_add),
                    withDismissAction = true,
                )
                if (result == SnackbarResult.ActionPerformed && !isFavorited) {
                    toggleFavorite()
                }
            }
        }
    }

    fun runEpisodeDownloadActions(
        items: List<EpisodeList.Item>,
        action: EpisodeDownloadAction,
    ) {
        when (action) {
            EpisodeDownloadAction.START -> {
                // A row in ERROR cannot be brought back by START: it is still in the queue, so
                // queueing drops it, and start() skips ERROR on purpose - the red icon on the series
                // page did nothing at all. It takes the queue page's own retry instead, and the rest
                // of the selection is queued as before.
                val failed = items.filter { it.downloadState == AnimeDownload.State.ERROR }
                val fresh = items.filter { it.downloadState != AnimeDownload.State.ERROR }
                if (fresh.isNotEmpty()) {
                    startDownload(fresh.map { it.episode }, false)
                }
                if (failed.isNotEmpty()) {
                    val downloads = failed.mapNotNull { downloadManager.getQueuedDownloadOrNull(it.id) }
                    if (downloads.isNotEmpty()) downloadManager.retryDownloads(downloads)
                }
            }
            EpisodeDownloadAction.START_NOW -> {
                val episode = items.singleOrNull()?.episode ?: return
                startDownload(listOf(episode), true)
            }
            EpisodeDownloadAction.PAUSE -> {
                val episodeId = items.singleOrNull()?.id ?: return
                pauseDownload(episodeId)
            }
            EpisodeDownloadAction.RESUME -> {
                val episodeId = items.singleOrNull()?.id ?: return
                resumeDownload(episodeId)
            }
            EpisodeDownloadAction.CANCEL -> {
                val episodeId = items.singleOrNull()?.id ?: return
                cancelDownload(episodeId)
            }
            EpisodeDownloadAction.DELETE -> {
                val episodes = items.map { it.episode }
                screenModelScope.launchIO {
                    val willDelete = if (downloadPreferences.confirmBeforeDeleteDownloads().get()) {
                        episodesThatWillBeDeleted(episodes, thenMarkSeen = false)
                    } else {
                        emptyList()
                    }
                    if (willDelete.isNotEmpty()) {
                        updateSuccessState {
                            it.copy(
                                dialog = Dialog.ConfirmDeleteDownloads(
                                    episodes = willDelete,
                                    markSeen = emptyList(),
                                    wholeSeason = false,
                                ),
                            )
                        }
                    } else {
                        deleteEpisodes(episodes)
                    }
                }
            }
            EpisodeDownloadAction.SHOW_QUALITIES -> {
                val episode = items.singleOrNull()?.episode ?: return
                showQualitiesDialog(episode)
            }
        }
    }

    fun runDownloadAction(action: DownloadAction) {
        val episodesToDownload = when (action) {
            DownloadAction.NEXT_1_ITEM -> getUnseenEpisodesSorted().take(1)
            DownloadAction.NEXT_5_ITEMS -> getUnseenEpisodesSorted().take(5)
            DownloadAction.NEXT_10_ITEMS -> getUnseenEpisodesSorted().take(10)
            DownloadAction.NEXT_25_ITEMS -> getUnseenEpisodesSorted().take(25)

            DownloadAction.UNVIEWED_ITEMS -> getUnseenEpisodes()
        }
        if (episodesToDownload.isNotEmpty()) {
            startDownload(episodesToDownload, false)
        }
    }

    /**
     * Pauses a download where it is. It stays in the queue with what it already fetched, the queue
     * moves on to the next episode at once, and the row's own button starts it again from there.
     */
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
     * Downloads a whole season straight from its card: the episodes it has not watched yet, or all
     * of them when nothing is left unwatched.
     */
    fun downloadSeason(seasonId: Long) {
        screenModelScope.launchIO {
            val season = animeRepository.getAnimeById(seasonId)
            val episodes = getEpisodesByAnimeId.await(seasonId)
                .sortedWith(compareBy<Episode> { it.episodeNumber }.thenBy { it.sourceOrder })
            if (episodes.isEmpty()) {
                withUIContext { context.toast(AYMR.strings.season_download_empty) }
                return@launchIO
            }
            val toDownload = episodes.filterNot { it.seen }.ifEmpty { episodes }
            downloadManager.downloadEpisodes(season, toDownload, true)
            withUIContext {
                context.toast(
                    context.pluralStringResource(
                        AYMR.plurals.season_download_started,
                        toDownload.size,
                        toDownload.size,
                    ),
                )
            }
        }
    }

    /** Marks every episode of a season as watched, straight from its card. */
    fun markSeasonSeen(seasonId: Long) {
        screenModelScope.launchIO {
            val episodes = getEpisodesByAnimeId.await(seasonId)
            if (episodes.isEmpty()) {
                withUIContext { context.toast(AYMR.strings.season_download_empty) }
                return@launchIO
            }
            // The season's own anime, not the page's: with the parent, every file lookup was false,
            // no dialog appeared and the season's files were deleted with no confirmation at all.
            // Read from the repository when the page's state does not hold the season - it holds only
            // the seasons it has loaded, and a season missing from it fell back to the parent.
            val seasonAnime = successState?.seasons
                ?.firstOrNull { it.seasonAnime.anime.id == seasonId }
                ?.seasonAnime
                ?.anime
                ?: animeRepository.getAnimeById(seasonId)
            val willDelete = if (downloadPreferences.confirmBeforeDeleteDownloads().get()) {
                episodesThatWillBeDeleted(episodes, thenMarkSeen = true, anime = seasonAnime)
            } else {
                emptyList()
            }
            if (willDelete.isNotEmpty()) {
                updateSuccessState {
                    it.copy(
                        dialog = Dialog.ConfirmDeleteDownloads(
                            episodes = willDelete,
                            markSeen = episodes,
                            wholeSeason = true,
                        ),
                    )
                }
                return@launchIO
            }
            markSeasonSeenNow(episodes)
        }
    }

    private suspend fun markSeasonSeenNow(episodes: List<Episode>, deleteDownloads: Boolean = true) {
        setSeenStatus.await(
            seen = true,
            episodes = episodes.toTypedArray(),
            deleteDownloads = deleteDownloads,
        )
        withUIContext {
            context.toast(
                context.pluralStringResource(
                    AYMR.plurals.season_marked_seen,
                    episodes.size,
                    episodes.size,
                ),
            )
        }
        // The same tracker step the selection bar takes: marking a season left MAL or AniList
        // behind with no message at all, because only markEpisodesSeen refreshed and prompted.
        afterEpisodesSeen(episodes, seen = true)
    }

    /**
     * The files that will really go if [episodes] are marked watched (or deleted, when
     * [thenMarkSeen] is false).
     *
     * Worked out with the same rules the deletion itself applies, so the number in the confirmation
     * is the number of files: an episode already watched is skipped, because SetSeenStatus only
     * touches the ones that are not; the bookmark and excluded-category rules are the downloader's
     * own ([AnimeDownloadManager.episodesThatWouldBeDeleted]); and nothing is asked when
     * «delete after watching» is off, because then marking deletes nothing.
     */
    private suspend fun episodesThatWillBeDeleted(
        episodes: List<Episode>,
        thenMarkSeen: Boolean,
        anime: Anime? = null,
    ): List<Episode> {
        if (episodes.isEmpty()) return emptyList()
        if (thenMarkSeen && !downloadPreferences.removeAfterMarkedAsRead().get()) return emptyList()
        // The series these episodes belong to. A season card is drawn on the parent's page, so the
        // parent is not the series a season's files are filed under: a caller that knows the season
        // passes it, and the title the files are looked up by and the categories below are the
        // season's own.
        val series = anime ?: successState?.anime ?: return emptyList()
        val candidates = if (thenMarkSeen) episodes.filterNot { it.seen } else episodes
        if (candidates.isEmpty()) return emptyList()
        // A local library series promises nothing: marking watched writes the flag and deletes
        // nothing (the same reason DeleteLibraryEntryDialog hides its delete checkbox for local
        // entries), so asking here would promise a deletion that never happens.
        if (series.isLocal()) return emptyList()
        // Everything else is the downloader's own answer, the «Aniyomi videos» folder included: it
        // is a download store as far as deletion goes, and it applies the bookmark and
        // excluded-category filters the deletion itself applies. Answering «every candidate» here
        // counted bookmarked videos that the deletion keeps, so the dialog named a file that was
        // still on the phone.
        // Marking seen is about to write seen = true, and the deletion is handed that state
        // (SetSeenStatus copies it). The count has to be handed the same, or an excluded category
        // counts files the deletion then keeps and the dialog promises a deletion that cannot happen.
        val filtered = if (thenMarkSeen) candidates.map { it.copy(seen = true) } else candidates
        // The same flag the deletion is given: a read deletion is the one the excluded-category
        // rule filters, and the count has to be filtered by it too.
        return downloadManager.episodesThatWouldBeDeleted(filtered, series, onRead = thenMarkSeen)
    }

    /** Runs the deletion the confirmation was asked for. */
    fun confirmDeleteDownloads(dialog: Dialog.ConfirmDeleteDownloads) {
        dismissDialog()
        when {
            dialog.markSeen.isEmpty() -> deleteEpisodes(dialog.episodes)
            dialog.wholeSeason -> screenModelScope.launchIO { markSeasonSeenNow(dialog.markSeen) }
            else -> markEpisodesSeen(dialog.markSeen, seen = true, confirmed = true)
        }
    }

    /**
     * The other half of the confirmation: watched, with the files left where they are.
     *
     * The question is about the deletion, so answering it either way has to finish the mark. It used
     * to be a cancel: the episode stayed unwatched, nothing was said, and the setting he asked for
     * (ask before deleting) had turned into a veto on marking anything watched.
     */
    fun keepDownloadsAndMarkSeen(dialog: Dialog.ConfirmDeleteDownloads) {
        dismissDialog()
        if (dialog.markSeen.isEmpty()) return
        screenModelScope.launchIO {
            if (dialog.wholeSeason) {
                markSeasonSeenNow(dialog.markSeen, deleteDownloads = false)
            } else {
                markSeenNow(dialog.markSeen, seen = true, deleteDownloads = false)
            }
        }
    }

    fun markPreviousEpisodeSeen(pointer: Episode) {
        val state = successState ?: return
        // Everything before the selected episode in series order, oldest first: from the episode
        // just below it down to episode 1. Sorted by episode number here instead of trusting the
        // list's current order, because that order is not always oldest first (with Source
        // sorting, the default, it runs newest first) and reversing it on sortDescending() then
        // marked the episodes after the selected one.
        val seriesOrder = state.episodes
            .map { it.episode }
            .sortedWith(compareBy<Episode> { it.episodeNumber }.thenBy { it.sourceOrder })
        val pointerPos = seriesOrder.indexOfFirst { it.id == pointer.id }
        if (pointerPos != -1) markEpisodesSeen(seriesOrder.take(pointerPos), true)
    }

    /**
     * Mark the selected episode list as seen/unseen.
     * @param episodes the list of selected episodes.
     * @param seen whether to mark episodes as seen or unseen.
     */
    fun markEpisodesSeen(episodes: List<Episode>, seen: Boolean, confirmed: Boolean = false) {
        toggleAllSelection(false)
        if (episodes.isEmpty()) return
        if (seen && !confirmed) {
            screenModelScope.launchIO {
                val willDelete = if (downloadPreferences.confirmBeforeDeleteDownloads().get()) {
                    episodesThatWillBeDeleted(episodes, thenMarkSeen = true)
                } else {
                    emptyList()
                }
                if (willDelete.isNotEmpty()) {
                    updateSuccessState {
                        it.copy(
                            dialog = Dialog.ConfirmDeleteDownloads(
                                episodes = willDelete,
                                markSeen = episodes,
                                wholeSeason = false,
                            ),
                        )
                    }
                    return@launchIO
                }
                markSeenNow(episodes, seen)
            }
            return
        }
        screenModelScope.launchIO { markSeenNow(episodes, seen) }
    }

    /** Marks them watched and runs the tracker step, once the confirmation (if any) is behind us. */
    private suspend fun markSeenNow(episodes: List<Episode>, seen: Boolean, deleteDownloads: Boolean = true) {
        setSeenStatus.await(
            seen = seen,
            episodes = episodes.toTypedArray(),
            deleteDownloads = deleteDownloads,
        )

        afterEpisodesSeen(episodes, seen)
    }

    /** The tracker half of marking episodes watched, shared with the season card. */
    private suspend fun afterEpisodesSeen(episodes: List<Episode>, seen: Boolean) {
        if (!seen || successState?.hasLoggedInTrackers == false || autoTrackState == AutoTrackState.NEVER) {
            return
        }

        // The series these episodes belong to, not the page's: a season card's episodes are the
        // season's.
        val seriesId = episodes.firstOrNull()?.animeId ?: animeId
        val localMax = episodes.maxOf { it.episodeNumber }

        // Which list is written, and with what number. A season entry has a track of its own only
        // when he tracked that entry; otherwise its numbers go into the parent's list, and only on
        // an offset that is fully known - a guessed number written into a tracker is one he cannot
        // undo. Either way the number is in the confirmation below before anything is written.
        val seasonHasOwnTrack = seriesId != animeId && getTracks.await(seriesId).isNotEmpty()
        // A season page IS the season's own series, so it always took the «this page's own rows»
        // branch - even when he tracked the season on the parent and this series has no link at all,
        // and then the mark went nowhere with nothing said. The parent's seasons are fetched only
        // when that mapping is what this action needs.
        val parentId = successState?.anime?.parentId?.takeIf { it > 0 }
        val seasonPageNeedsParent = seriesId == animeId &&
            parentId != null &&
            getTracks.await(seriesId).isEmpty() &&
            ExtraTrackLink.get(seriesId).isEmpty()
        val trackedId: Long
        val maxEpisodeNumber: Double
        if ((seriesId == animeId && !seasonPageNeedsParent) || seasonHasOwnTrack) {
            trackedId = seriesId
            maxEpisodeNumber = localMax
        } else {
            val mapped = if (seasonPageNeedsParent) {
                parentEpisodeNumberIn(
                    Injekt.get<GetAnimeSeasonsByParentId>().await(parentId!!),
                    seriesId,
                    localMax,
                )
            } else {
                parentEpisodeNumber(seriesId, localMax)
            }
            if (mapped == null) {
                // Said out loud: doing nothing silently reads as «it worked».
                withUIContext {
                    context.toast(context.stringResource(AYMR.strings.season_tracker_not_linked))
                }
                return
            }
            trackedId = if (seasonPageNeedsParent) parentId!! else animeId
            maxEpisodeNumber = mapped
        }

        refreshTrackers(trackedId)

        val tracks = getTracks.await(trackedId)
        // The rows are not the whole answer: a season linked as its own entry on a service holds no
        // row in the table, so reading the rows alone meant a series whose only link is an entry was
        // never offered an update and the entry never moved. The entries are asked the same question
        // the update itself asks, so an entry that cannot take this number does not raise a prompt.
        val extrasDue = ExtraTrackLink.due(
            ExtraTrackLink.get(trackedId),
            tracks.associate { it.trackerId to it.totalEpisodes },
            maxEpisodeNumber,
        )
        val shouldPromptTrackingUpdate =
            tracks.any { track -> maxEpisodeNumber > track.lastEpisodeSeen } || extrasDue.isNotEmpty()

        if (!shouldPromptTrackingUpdate) return

        if (autoTrackState == AutoTrackState.ALWAYS) {
            trackEpisode.await(context, trackedId, maxEpisodeNumber)
            withUIContext {
                context.toast(
                    context.stringResource(AYMR.strings.trackers_updated_summary_anime, maxEpisodeNumber.toInt()),
                )
            }
            return
        }

        val result = snackbarHostState.showSnackbar(
            message = context.stringResource(AYMR.strings.confirm_tracker_update_anime, maxEpisodeNumber.toInt()),
            actionLabel = context.stringResource(MR.strings.action_ok),
            duration = SnackbarDuration.Short,
            withDismissAction = true,
        )

        if (result == SnackbarResult.ActionPerformed) {
            trackEpisode.await(context, trackedId, maxEpisodeNumber)
        }
    }

    /**
     * The number [episodeNumber] of season [seasonId] would carry in its parent's list, or null when
     * it cannot be worked out.
     *
     * Only when every season before it is finished and has a known episode count: the offset is a
     * number written into his tracker, and a guess there is not something he can undo. An honest
     * «not tracked» is better than a number nobody can support.
     */
    private fun parentEpisodeNumber(seasonId: Long, episodeNumber: Double): Double? =
        parentEpisodeNumberIn(successState?.seasons.orEmpty().map { it.seasonAnime }, seasonId, episodeNumber)

    /** The same answer, for a season list that did not come from this page. */
    private fun parentEpisodeNumberIn(
        seasons: List<SeasonAnime>,
        seasonId: Long,
        episodeNumber: Double,
    ): Double? {
        // Ordered here, by the season's own number: this list is whatever the screen is sorted by -
        // unseen count, last seen, fetched, alphabet - and the query behind it has no ORDER BY, so
        // "the seasons before it" taken from it were a different set and the sum was a number
        // nobody could support written into his tracker. A season with no number is a special and
        // sits outside the parent's numbering, so it can never be placed.
        val ordered = seasons
            .filter { it.anime.seasonNumber > 0 }
            .sortedBy { it.anime.seasonNumber }
        val index = ordered.indexOfFirst { it.anime.id == seasonId }
        // Only a season that is not on this page has no number. The first season is index 0, and it
        // used to be refused with the rest: its episodes carry their own numbers in the parent's
        // list, `before` is empty and the sum below is zero, which is the answer - refusing it told
        // him the season was not linked while the parent was, and moved nothing.
        if (index < 0) return null
        val before = ordered.take(index)
        val complete = before.all { season ->
            season.totalCount > 0L && season.anime.status == SAnime.COMPLETED.toLong()
        }
        if (!complete) return null
        return before.sumOf { it.totalCount }.toDouble() + episodeNumber
    }

    private suspend fun refreshTrackers(
        seriesId: Long = animeId,
        refreshTracks: RefreshAnimeTracks = Injekt.get(),
    ) {
        // The series the step is about: a season card reads and writes the season's tracks, so
        // refreshing the page's left the season's rows stale and could ask to set a number it
        // already had.
        refreshTracks.await(seriesId)
            .filter { it.first != null }
            .forEach { (track, e) ->
                logcat(LogPriority.ERROR, e) {
                    "Failed to refresh track data animeId=$seriesId for service ${track!!.id}"
                }
                withUIContext {
                    context.toast(
                        context.stringResource(
                            MR.strings.track_error,
                            track!!.name,
                            e.message ?: "",
                        ),
                    )
                }
            }
    }

    /**
     * Downloads the given list of episodes with the manager.
     * @param episodes the list of episodes to download.
     */
    private fun downloadEpisodes(
        episodes: List<Episode>,
        alt: Boolean = false,
        video: Video? = null,
    ) {
        val anime = successState?.anime ?: return
        downloadManager.downloadEpisodes(anime, episodes, true, alt, video)
        toggleAllSelection(false)
    }

    /**
     * Bookmarks the given list of episodes.
     * @param episodes the list of episodes to bookmark.
     */
    fun bookmarkEpisodes(episodes: List<Episode>, bookmarked: Boolean) {
        screenModelScope.launchIO {
            episodes
                .filterNot { it.bookmark == bookmarked }
                .map { EpisodeUpdate(id = it.id, bookmark = bookmarked) }
                .let { updateEpisode.awaitAll(it) }
        }
        toggleAllSelection(false)
    }

    /**
     * Fillermarks the given list of episodes.
     * @param episodes the list of episodes to fillermark.
     */
    fun fillermarkEpisodes(episodes: List<Episode>, fillermarked: Boolean) {
        screenModelScope.launchIO {
            episodes
                .filterNot { it.fillermark == fillermarked }
                .map { EpisodeUpdate(id = it.id, fillermark = fillermarked) }
                .let { updateEpisode.awaitAll(it) }
        }
        toggleAllSelection(false)
    }

    /**
     * Deletes the given list of episode.
     *
     * @param episodes the list of episodes to delete.
     */
    fun deleteEpisodes(episodes: List<Episode>) {
        screenModelScope.launchNonCancellable {
            try {
                successState?.let { state ->
                    // The «Aniyomi videos» folder goes through the manager too: deleting its files
                    // straight from the source skipped the bookmark and excluded-category filters
                    // the confirmation counts with, so a bookmarked video counted as zero, no dialog
                    // appeared, and the file went anyway.
                    downloadManager.deleteEpisodes(
                        episodes,
                        state.anime,
                        state.source,
                        onRead = false,
                    )
                }
            } catch (e: Throwable) {
                logcat(LogPriority.ERROR, e)
            }
        }
    }

    /**
     * Deletes the selected videos from the «Aniyomi videos» folder itself. They are files the user
     * saved on the phone, not downloads, so the download manager knows nothing about them: the
     * source removes the file together with the thumbnail and the details saved next to it, and the
     * rows are dropped here so the list is right at once instead of at the next folder refresh.
     */
    private suspend fun deleteFolderVideos(episodes: List<Episode>, state: State.Success) {
        val folder = state.source as? AnimeVideosSource ?: return
        withIOContext {
            episodes.forEach { episode -> folder.deleteVideo(episode.url) }
        }
        episodeRepository.removeEpisodesWithIds(episodes.map { it.id })
    }

    /**
     * Empties the «Aniyomi videos» folder: every video it holds goes, with the thumbnails and the
     * details saved beside them. The folder itself stays where it is, and nothing in the library
     * besides it is touched.
     */
    fun clearVideosFolder() {
        val state = successState as? State.Success ?: return
        screenModelScope.launchNonCancellable {
            deleteFolderVideos(state.episodes.map { it.episode }, state)
        }
    }

    private fun downloadNewEpisodes(episodes: List<Episode>) {
        screenModelScope.launchNonCancellable {
            val anime = successState?.anime ?: return@launchNonCancellable
            val episodesToDownload = filterEpisodesForDownload.await(anime, episodes)

            if (episodesToDownload.isNotEmpty()) {
                downloadEpisodes(episodesToDownload)
            }
        }
    }

    /**
     * Sets the seen filter and requests an UI update.
     * @param state whether to display only unseen episodes or all episodes.
     */
    fun setUnseenFilter(state: TriState) {
        val anime = successState?.anime ?: return

        val flag = when (state) {
            TriState.DISABLED -> Anime.SHOW_ALL
            TriState.ENABLED_IS -> Anime.EPISODE_SHOW_UNSEEN
            TriState.ENABLED_NOT -> Anime.EPISODE_SHOW_SEEN
        }
        screenModelScope.launchNonCancellable {
            setAnimeEpisodeFlags.awaitSetUnseenFilter(anime, flag)
        }
    }

    /**
     * Sets the download filter and requests an UI update.
     * @param state whether to display only downloaded episodes or all episodes.
     */
    fun setDownloadedFilter(state: TriState) {
        val anime = successState?.anime ?: return

        val flag = when (state) {
            TriState.DISABLED -> Anime.SHOW_ALL
            TriState.ENABLED_IS -> Anime.EPISODE_SHOW_DOWNLOADED
            TriState.ENABLED_NOT -> Anime.EPISODE_SHOW_NOT_DOWNLOADED
        }

        screenModelScope.launchNonCancellable {
            setAnimeEpisodeFlags.awaitSetDownloadedFilter(anime, flag)
        }
    }

    /**
     * Sets the bookmark filter and requests an UI update.
     * @param state whether to display only bookmarked episodes or all episodes.
     */
    fun setBookmarkedFilter(state: TriState) {
        val anime = successState?.anime ?: return

        val flag = when (state) {
            TriState.DISABLED -> Anime.SHOW_ALL
            TriState.ENABLED_IS -> Anime.EPISODE_SHOW_BOOKMARKED
            TriState.ENABLED_NOT -> Anime.EPISODE_SHOW_NOT_BOOKMARKED
        }

        screenModelScope.launchNonCancellable {
            setAnimeEpisodeFlags.awaitSetBookmarkFilter(anime, flag)
        }
    }

    /**
     * Sets the fillermark filter and requests an UI update.
     * @param state whether to display only fillermarked episodes or all episodes.
     */
    fun setFillermarkedFilter(state: TriState) {
        val anime = successState?.anime ?: return

        val flag = when (state) {
            TriState.DISABLED -> Anime.SHOW_ALL
            TriState.ENABLED_IS -> Anime.EPISODE_SHOW_FILLERMARKED
            TriState.ENABLED_NOT -> Anime.EPISODE_SHOW_NOT_FILLERMARKED
        }

        screenModelScope.launchNonCancellable {
            setAnimeEpisodeFlags.awaitSetFillermarkFilter(anime, flag)
        }
    }

    /**
     * Sets the active display mode.
     * @param mode the mode to set.
     */
    fun setDisplayMode(mode: Long) {
        val anime = successState?.anime ?: return

        screenModelScope.launchNonCancellable {
            setAnimeEpisodeFlags.awaitSetDisplayMode(anime, mode)
        }
    }

    /**
     * Sets the sorting method and requests an UI update.
     * @param sort the sorting mode.
     */
    fun setSorting(sort: Long) {
        val anime = successState?.anime ?: return

        screenModelScope.launchNonCancellable {
            setAnimeEpisodeFlags.awaitSetSortingModeOrFlipOrder(anime, sort)
        }
    }

    /**
     * Sets whether previews are to be shown or not.
     * @param flag to show previews.
     */
    fun showEpisodePreviews(flag: Long) {
        val anime = successState?.anime ?: return

        screenModelScope.launchNonCancellable {
            setAnimeEpisodeFlags.awaitShowEpisodePreviews(anime, flag)
        }
    }

    /**
     * Sets whether summaries are to be shown or not.
     * @param flag to show summaries.
     */
    fun showEpisodeSummaries(flag: Long) {
        val anime = successState?.anime ?: return

        screenModelScope.launchNonCancellable {
            setAnimeEpisodeFlags.awaitShowEpisodeSummaries(anime, flag)
        }
    }

    /**
     * Sets whether the episode list is drawn as a grid of cards.
     * @param flag to draw the grid.
     */
    fun setEpisodeLayout(flag: Long) {
        val anime = successState?.anime ?: return

        screenModelScope.launchNonCancellable {
            setAnimeEpisodeFlags.awaitSetEpisodeLayout(anime, flag)
        }
    }

    /**
     * Sets how many episode cards a grid row holds, 0 meaning as many as fit the screen.
     * @param size the count per row.
     */
    fun setEpisodeGridSize(size: Int) {
        val anime = successState?.anime ?: return

        screenModelScope.launchNonCancellable {
            setAnimeEpisodeFlags.awaitSetEpisodeGridSize(anime, size)
        }
    }

    fun setCurrentSettingsAsDefault(applyToExisting: Boolean) {
        val anime = successState?.anime ?: return
        screenModelScope.launchNonCancellable {
            libraryPreferences.setEpisodeSettingsDefault(anime)
            if (applyToExisting) {
                setAnimeDefaultEpisodeFlags.awaitAll()
            }
            snackbarHostState.showSnackbar(
                message = context.stringResource(AYMR.strings.episode_settings_updated),
            )
        }
    }

    /**
     * Sets the season download filter and requests an UI update.
     * @param state whether to display only downloaded seasons or all seasons.
     */
    fun setSeasonDownloadedFilter(state: TriState) {
        val anime = successState?.anime ?: return

        val flag = when (state) {
            TriState.DISABLED -> Anime.SHOW_ALL
            TriState.ENABLED_IS -> Anime.SEASON_SHOW_DOWNLOADED
            TriState.ENABLED_NOT -> Anime.SEASON_SHOW_NOT_DOWNLOADED
        }

        screenModelScope.launchNonCancellable {
            setAnimeSeasonFlags.awaitSetDownloadedFilter(anime, flag)
        }
    }

    /**
     * Sets the season seen filter and requests an UI update.
     * @param state whether to display only unseen seasons or all seasons.
     */
    fun setSeasonUnseenFilter(state: TriState) {
        val anime = successState?.anime ?: return

        val flag = when (state) {
            TriState.DISABLED -> Anime.SHOW_ALL
            TriState.ENABLED_IS -> Anime.SEASON_SHOW_UNSEEN
            TriState.ENABLED_NOT -> Anime.SEASON_SHOW_SEEN
        }

        screenModelScope.launchNonCancellable {
            setAnimeSeasonFlags.awaitSetUnseenFilter(anime, flag)
        }
    }

    /**
     * Sets the season started filter and requests an UI update.
     * @param state whether to display only started seasons or all seasons.
     */
    fun setSeasonStartedFilter(state: TriState) {
        val anime = successState?.anime ?: return

        val flag = when (state) {
            TriState.DISABLED -> Anime.SHOW_ALL
            TriState.ENABLED_IS -> Anime.SEASON_SHOW_STARTED
            TriState.ENABLED_NOT -> Anime.SEASON_SHOW_NOT_STARTED
        }

        screenModelScope.launchNonCancellable {
            setAnimeSeasonFlags.awaitSetStartedFilter(anime, flag)
        }
    }

    /**
     * Sets the season bookmarked filter and requests an UI update.
     * @param state whether to display only bookmarked seasons or all seasons.
     */
    fun setSeasonBookmarkedFilter(state: TriState) {
        val anime = successState?.anime ?: return

        val flag = when (state) {
            TriState.DISABLED -> Anime.SHOW_ALL
            TriState.ENABLED_IS -> Anime.SEASON_SHOW_BOOKMARKED
            TriState.ENABLED_NOT -> Anime.SEASON_SHOW_NOT_BOOKMARKED
        }

        screenModelScope.launchNonCancellable {
            setAnimeSeasonFlags.awaitSetBookmarkedFilter(anime, flag)
        }
    }

    /**
     * Sets the season fillermarked filter and requests an UI update.
     * @param state whether to display only fillermarked seasons or all seasons.
     */
    fun setSeasonFillermarkedFilter(state: TriState) {
        val anime = successState?.anime ?: return

        val flag = when (state) {
            TriState.DISABLED -> Anime.SHOW_ALL
            TriState.ENABLED_IS -> Anime.SEASON_SHOW_FILLERMARKED
            TriState.ENABLED_NOT -> Anime.SEASON_SHOW_NOT_FILLERMARKED
        }

        screenModelScope.launchNonCancellable {
            setAnimeSeasonFlags.awaitSetFillermarkedFilter(anime, flag)
        }
    }

    /**
     * Sets the season completed filter and requests an UI update.
     * @param state whether to display only completed seasons or all seasons.
     */
    fun setSeasonCompletedFilter(state: TriState) {
        val anime = successState?.anime ?: return

        val flag = when (state) {
            TriState.DISABLED -> Anime.SHOW_ALL
            TriState.ENABLED_IS -> Anime.SEASON_SHOW_COMPLETED
            TriState.ENABLED_NOT -> Anime.SEASON_SHOW_NOT_COMPLETED
        }

        screenModelScope.launchNonCancellable {
            setAnimeSeasonFlags.awaitSetCompletedFilter(anime, flag)
        }
    }

    /**
     * Sets the season sorting method and requests an UI update.
     * @param sort the sorting mode.
     */
    fun setSeasonSorting(sort: Long) {
        val anime = successState?.anime ?: return

        screenModelScope.launchNonCancellable {
            setAnimeSeasonFlags.awaitSetSortingModeOrFlipOrder(anime, sort)
        }
    }

    /**
     * Sets the season grid display method and requests an UI update.
     * @param mode the display mode.
     */
    fun setSeasonDisplayGridMode(mode: SeasonDisplayMode) {
        val anime = successState?.anime ?: return

        screenModelScope.launchNonCancellable {
            setAnimeSeasonFlags.awaitSetGridMode(anime, mode)
        }
    }

    /**
     * Sets the season grid size and requests an UI update.
     * @param size the size.
     */
    fun setSeasonDisplayGridSize(size: Int) {
        val anime = successState?.anime ?: return

        screenModelScope.launchNonCancellable {
            setAnimeSeasonFlags.awaitSetGridSize(anime, size)
        }
    }

    /**
     * Sets the season download overlay and requests an UI update.
     * @param visible the visibility.
     */
    fun setSeasonDownloadOverlay(visible: Boolean) {
        val anime = successState?.anime ?: return

        screenModelScope.launchNonCancellable {
            setAnimeSeasonFlags.awaitSetDownloadedOverlay(anime, visible)
        }
    }

    /**
     * Sets the season unseen overlay and requests an UI update.
     * @param visible the visibility.
     */
    fun setSeasonUnseenOverlay(visible: Boolean) {
        val anime = successState?.anime ?: return

        screenModelScope.launchNonCancellable {
            setAnimeSeasonFlags.awaitSetUnseenOverlay(anime, visible)
        }
    }

    /**
     * Sets the season local overlay and requests an UI update.
     * @param visible the visibility.
     */
    fun setSeasonLocalOverlay(visible: Boolean) {
        val anime = successState?.anime ?: return

        screenModelScope.launchNonCancellable {
            setAnimeSeasonFlags.awaitSetLocalOverlay(anime, visible)
        }
    }

    /**
     * Sets the season lang overlay and requests an UI update.
     * @param visible the visibility.
     */
    fun setSeasonLangOverlay(visible: Boolean) {
        val anime = successState?.anime ?: return

        screenModelScope.launchNonCancellable {
            setAnimeSeasonFlags.awaitSetLangOverlay(anime, visible)
        }
    }

    /**
     * Sets the season continue overlay and requests an UI update.
     * @param visible the visibility.
     */
    fun setSeasonContinueOverlay(visible: Boolean) {
        val anime = successState?.anime ?: return

        screenModelScope.launchNonCancellable {
            setAnimeSeasonFlags.awaitSetContinueOverlay(anime, visible)
        }
    }

    /**
     * Sets the active season display mode.
     * @param mode the mode to set.
     */
    fun setSeasonDisplayMode(mode: Long) {
        val anime = successState?.anime ?: return

        screenModelScope.launchNonCancellable {
            setAnimeSeasonFlags.awaitSetDisplayMode(anime, mode)
        }
    }

    fun setSeasonCurrentSettingsAsDefault(applyToExisting: Boolean) {
        val anime = successState?.anime ?: return

        screenModelScope.launchNonCancellable {
            libraryPreferences.setSeasonSettingsDefault(anime)
            if (applyToExisting) {
                setAnimeDefaultSeasonFlags.awaitAll()
            }
            snackbarHostState.showSnackbar(
                message = context.stringResource(AYMR.strings.season_settings_updated),
            )
        }
    }

    fun toggleSelection(
        item: EpisodeList.Item,
        selected: Boolean,
        userSelected: Boolean = false,
        fromLongPress: Boolean = false,
    ) {
        updateSuccessState { successState ->
            // Built from the full list, not the filtered one: writing the visible subset back as
            // `episodes` replaced the series' episode list with what was on screen until the next
            // database emission, and everything that reads state.episodes - resume, mark previous
            // seen, the cast queue - then worked on that subset.
            val newEpisodes = successState.episodes.toMutableList().apply {
                val selectedIndex = indexOfFirst { it.id == item.episode.id }
                if (selectedIndex < 0) return@apply

                val selectedItem = get(selectedIndex)
                if ((selectedItem.selected && selected) || (!selectedItem.selected && !selected)) return@apply

                val firstSelection = none { it.selected }
                set(selectedIndex, selectedItem.copy(selected = selected))
                selectedEpisodeIds.addOrRemove(item.id, selected)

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
                                selectedEpisodeIds.add(inbetweenItem.id)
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
            successState.copy(episodes = newEpisodes)
        }
    }

    fun toggleAllSelection(selected: Boolean) {
        updateSuccessState { successState ->
            val newEpisodes = successState.episodes.map {
                selectedEpisodeIds.addOrRemove(it.id, selected)
                it.copy(selected = selected)
            }
            selectedPositions[0] = -1
            selectedPositions[1] = -1
            successState.copy(episodes = newEpisodes)
        }
    }

    fun invertSelection() {
        updateSuccessState { successState ->
            val newEpisodes = successState.episodes.map {
                selectedEpisodeIds.addOrRemove(it.id, !it.selected)
                it.copy(selected = !it.selected)
            }
            selectedPositions[0] = -1
            selectedPositions[1] = -1
            successState.copy(episodes = newEpisodes)
        }
    }

    // Episodes list - end

    // Related anime - start

    private fun observeRelatedAnime() {
        screenModelScope.launchIO {
            getRelatedAnime.subscribe(animeId)
                .flowWithLifecycle(lifecycle)
                .distinctUntilChanged()
                .collectLatest { relations ->
                    updateSuccessState { it.copy(relatedAnime = relations) }
                }
        }
    }

    fun syncRelatedAnime(forceRefresh: Boolean = false) {
        val state = successState ?: return
        if (!state.source.supportsRelatedAnime) return

        screenModelScope.launchIO {
            updateSuccessState { it.copy(isLoadingRelatedAnime = true) }
            try {
                syncRelatedAnimeWithSource.await(state.anime, forceRefresh)
            } catch (e: Throwable) {
                logcat(LogPriority.ERROR, e) { "Failed to fetch related anime" }
            } finally {
                updateSuccessState { it.copy(isLoadingRelatedAnime = false) }
            }
        }
    }

    // Related anime - end

    // Track sheet - start

    private fun observeTrackers() {
        val anime = successState?.anime ?: return

        screenModelScope.launchIO {
            combine(
                getTracks.subscribe(anime.id).catch { logcat(LogPriority.ERROR, it) },
                trackerManager.loggedInTrackersFlow(),
            ) { animeTracks, loggedInTrackers ->
                // Show only if the service supports this manga's source
                val supportedTrackers = loggedInTrackers.filter {
                    (it as? EnhancedAnimeTracker)?.accept(source!!) ?: true
                }
                val supportedTrackerIds = supportedTrackers.map { it.id }.toHashSet()
                val supportedTrackerTracks = animeTracks.filter { it.trackerId in supportedTrackerIds }
                // A row whose account is not signed in is still a link he made. Naming it beats
                // hiding it: the count and the strip both drop it, and nothing else would say why.
                val signedOut = animeTracks
                    .filter { it.trackerId !in supportedTrackerIds }
                    .mapNotNull { trackerManager.get(it.trackerId)?.name }
                    .distinct()
                Triple(supportedTrackerTracks.size, supportedTrackers.isNotEmpty(), signedOut)
            }
                .flowWithLifecycle(lifecycle)
                .distinctUntilChanged()
                .collectLatest { (trackingCount, hasLoggedInTrackers, signedOut) ->
                    updateSuccessState {
                        it.copy(
                            trackingCount = trackingCount,
                            hasLoggedInTrackers = hasLoggedInTrackers,
                            signedOutTrackers = signedOut,
                        )
                    }
                }
        }

        screenModelScope.launchIO {
            combine(
                getTracks.subscribe(anime.id).catch { logcat(LogPriority.ERROR, it) },
                trackerManager.loggedInTrackersFlow(),
                TmdbLink.revision,
                ExtraTrackLink.revision,
            ) { animeTracks, loggedInTrackers, _, _ ->
                val rows = loggedInTrackers
                    .map { service -> AnimeTrackItem(animeTracks.find { it.trackerId == service.id }, service) }
                // The extra entries come after the rows: a reader that takes the first entry of a
                // service still finds the table's own row, and each extra carries its own total.
                rows +
                    ExtraTrackLink.get(anime.id).mapNotNull { entry ->
                        val service = loggedInTrackers.firstOrNull { it.id == entry.trackerId }
                            ?: return@mapNotNull null
                        AnimeTrackItem(track = entry.toTrack(anime.id), tracker = service, extra = entry)
                    }
            }
                .distinctUntilChanged()
                .collectLatest { trackItems ->
                    // The rows go into the state whatever happened: the availability card counts
                    // against them.
                    if (successState?.trackItems != trackItems) {
                        updateSuccessState { it.copy(trackItems = trackItems) }
                    }
                    // The airing lookup depends on which services are linked and how many episodes
                    // they carry, not on how far he has watched. A tracker refresh changes the rows
                    // on every episode marked seen, and each of those changes ran a request to
                    // AniChart and a write to the database - once per press, for as long as the page
                    // stayed open. Upstream asked once per fetch.
                    val airingKey = trackItems.map { item -> item.tracker.id to item.track?.totalEpisodes }
                    if (airingKey == lastAiringKey) return@collectLatest
                    lastAiringKey = airingKey
                    updateAiringTime(anime, trackItems, manualFetch = false)
                }
        }
    }

    /** What the airing lookup was last run for, so a change in progress does not run it again. */
    private var lastAiringKey: List<Pair<Long, Long?>>? = null

    private suspend fun updateAiringTime(
        anime: Anime,
        trackItems: List<AnimeTrackItem>,
        manualFetch: Boolean,
    ) {
        // The availability card counts against the linked tracks, so they go into the state before
        // the network lookup: the state carried none of them, so every tracker total was invisible
        // and the strip fell back to a bare available count instead of the full count.
        if (successState?.trackItems != trackItems) {
            updateSuccessState { it.copy(trackItems = trackItems) }
        }
        val airing = AniChartApi().loadAiringTime(anime, trackItems, manualFetch)
        // A date-only airing is not a real timestamp, so it is shown but not stored as one.
        if (!airing.dateOnly) {
            setAnimeViewerFlags.awaitSetNextEpisodeAiring(
                anime.id,
                Pair(airing.episodeNumber, airing.airsAt),
            )
        }
        updateSuccessState {
            it.copy(
                nextAiringEpisode = Pair(airing.episodeNumber, airing.airsAt),
                nextAiringDateOnly = airing.dateOnly,
            )
        }
    }

    // Track sheet - end

    sealed interface Dialog {
        data class ChangeCategory(
            val anime: Anime,
            val initialSelection: ImmutableList<CheckboxState<Category>>,
        ) : Dialog
        data class DeleteEpisodes(val episodes: List<Episode>) : Dialog
        data class ConfirmDeleteDownloads(
            /** The episodes whose files will really go: the message's number is this size. */
            val episodes: List<Episode>,
            /** What to mark watched when the deletion is the side effect of marking. Empty otherwise. */
            val markSeen: List<Episode>,
            val wholeSeason: Boolean,
        ) : Dialog
        data class DuplicateAnime(val anime: Anime, val duplicate: Anime) : Dialog
        data class Migrate(val newAnime: Anime, val oldAnime: Anime) : Dialog
        data class SetAnimeFetchInterval(val anime: Anime) : Dialog
        data class ShowQualities(val episode: Episode, val anime: Anime, val source: AnimeSource) : Dialog
        data object ChangeAnimeSkipIntro : Dialog
        data object EpisodeSettingsSheet : Dialog
        data object SeasonSettingsSheet : Dialog
        data object TrackSheet : Dialog
        data object FullImages : Dialog
    }

    fun dismissDialog() {
        updateSuccessState { it.copy(dialog = null) }
    }

    fun showDeleteEpisodeDialog(episodes: List<Episode>) {
        // The selection bar's delete is the same deletion as the row's, so it asks the same way: the
        // new dialog with the number of files that will really go. With the setting off, the
        // existing generic confirmation stays exactly as it was.
        if (!downloadPreferences.confirmBeforeDeleteDownloads().get()) {
            updateSuccessState { it.copy(dialog = Dialog.DeleteEpisodes(episodes)) }
            return
        }
        screenModelScope.launchIO {
            val willDelete = episodesThatWillBeDeleted(episodes, thenMarkSeen = false)
            if (willDelete.isEmpty()) {
                updateSuccessState { it.copy(dialog = Dialog.DeleteEpisodes(episodes)) }
                return@launchIO
            }
            toggleAllSelection(false)
            updateSuccessState {
                it.copy(
                    dialog = Dialog.ConfirmDeleteDownloads(
                        episodes = willDelete,
                        markSeen = emptyList(),
                        wholeSeason = false,
                    ),
                )
            }
        }
    }

    fun showSettingsDialog() {
        updateSuccessState {
            when (it.anime.fetchType) {
                FetchType.Seasons -> it.copy(dialog = Dialog.SeasonSettingsSheet)
                FetchType.Episodes -> it.copy(dialog = Dialog.EpisodeSettingsSheet)
            }
        }
    }

    fun showTrackDialog() {
        updateSuccessState { it.copy(dialog = Dialog.TrackSheet) }
    }

    fun showImagesDialog() {
        updateSuccessState { it.copy(dialog = Dialog.FullImages) }
    }

    fun showMigrateDialog(duplicate: Anime) {
        val anime = successState?.anime ?: return
        updateSuccessState { it.copy(dialog = Dialog.Migrate(newAnime = anime, oldAnime = duplicate)) }
    }

    fun showAnimeSkipIntroDialog() {
        updateSuccessState { it.copy(dialog = Dialog.ChangeAnimeSkipIntro) }
    }

    private fun showQualitiesDialog(episode: Episode) {
        updateSuccessState { it.copy(dialog = Dialog.ShowQualities(episode, it.anime, it.source)) }
    }

    sealed interface State {
        @Immutable
        data object Loading : State

        @Immutable
        data class Success(
            val anime: Anime,
            val source: AnimeSource,
            val isFromSource: Boolean,
            val episodes: List<EpisodeList.Item>,
            val seasons: List<AnimeSeasonItem>,
            /** The source's other seasons, for an entry that is itself one season. */
            val siblingSeasons: List<AnimeSeasonItem> = emptyList(),
            /** Days a new episode was seen to arrive, oldest first, as epoch days. */
            val airDropDays: List<Long> = emptyList(),
            val trackingCount: Int = 0,
            val hasLoggedInTrackers: Boolean = false,
            /** Trackers this series is linked to whose account is not signed in: named, not hidden. */
            val signedOutTrackers: List<String> = emptyList(),
            val relatedAnime: List<AnimeRelationGroup> = emptyList(),
            val isLoadingRelatedAnime: Boolean = false,
            val isRefreshingData: Boolean = false,
            val dialog: Dialog? = null,
            val hasPromptedToAddBefore: Boolean = false,
            val trackItems: List<AnimeTrackItem> = emptyList(),
            // The stored moment is carried only when it can be a next episode at all. Until the airing
            // lookup lands - and for ever if it never does - a value that wrapped would otherwise be
            // printed as a date in the next century by every surface that reads the state.
            val nextAiringEpisode: Pair<Int, Long> = Pair(
                anime.nextEpisodeToAir,
                anime.nextEpisodeAiringAt.takeIf { at ->
                    at > 0L && at - System.currentTimeMillis() / 1000L <= FARTHEST_STORED_AIRING_SECONDS
                } ?: 0L,
            ),
            /** True when only the air date is known (TMDB), so the row shows a date, not a clock. */
            val nextAiringDateOnly: Boolean = false,
        ) : State {

            val processedSeasons by lazy {
                seasons.applySeasonFilters(anime).toList()
            }

            val processedEpisodes by lazy {
                episodes.applyFilters(anime).toList()
            }

            val episodeListItems by lazy {
                processedEpisodes.insertSeparators { before, after ->
                    val (lowerEpisode, higherEpisode) = if (anime.sortDescending()) {
                        after to before
                    } else {
                        before to after
                    }
                    if (higherEpisode == null) return@insertSeparators null

                    if (lowerEpisode == null) {
                        floor(higherEpisode.episode.episodeNumber)
                            .toInt()
                            .minus(1)
                            .coerceAtLeast(0)
                    } else {
                        calculateEpisodeGap(higherEpisode.episode, lowerEpisode.episode)
                    }
                        .takeIf { it > 0 }
                        ?.let { missingCount ->
                            EpisodeList.MissingCount(
                                id = "${lowerEpisode?.id}-${higherEpisode.id}",
                                count = missingCount,
                            )
                        }
                }
            }

            val trackingAvailable: Boolean
                get() = trackItems.isNotEmpty()

            val airingEpisodeNumber: Double
                get() = nextAiringEpisode.first.toDouble()

            val airingTime: Long
                get() = nextAiringEpisode.second.times(1000L).minus(
                    Calendar.getInstance().timeInMillis,
                )

            /** When the next episode airs, as wall-clock millis, for showing a date. */
            val airingAtMillis: Long
                get() = nextAiringEpisode.second.times(1000L)
            val showPreviews: Boolean
                get() = anime.showPreviews()

            val showSummaries: Boolean
                get() = anime.showSummaries()

            val showAsGrid: Boolean
                get() = anime.showEpisodesAsGrid()

            val episodeGridSize: Int
                get() = anime.episodeGridSize

            /**
             * Applies the view filters to the list of episodes obtained from the database.
             * @return an observable of the list of episodes filtered and sorted.
             */
            private fun List<EpisodeList.Item>.applyFilters(anime: Anime): Sequence<EpisodeList.Item> {
                val isLocalAnime = anime.isLocal()
                val unseenFilter = anime.unseenFilter
                val downloadedFilter = anime.downloadedFilter
                val bookmarkedFilter = anime.bookmarkedFilter
                val fillermarkedFilter = anime.fillermarkedFilter
                return asSequence()
                    .filter { (episode) -> applyFilter(unseenFilter) { !episode.seen } }
                    .filter { (episode) -> applyFilter(bookmarkedFilter) { episode.bookmark } }
                    .filter { (episode) -> applyFilter(fillermarkedFilter) { episode.fillermark } }
                    .filter { applyFilter(downloadedFilter) { it.isDownloaded || isLocalAnime } }
                    .sortedWith { (episode1), (episode2) ->
                        getEpisodeSort(anime).invoke(
                            episode1,
                            episode2,
                        )
                    }
            }

            private fun List<AnimeSeasonItem>.applySeasonFilters(anime: Anime): Sequence<AnimeSeasonItem> {
                val unseenFilter = anime.seasonUnseenFilter
                val downloadedFilter = anime.seasonDownloadedFilter
                val startedFilter = anime.seasonStartedFilter
                val completedFilter = anime.seasonCompletedFilter
                val bookmarkedFilter = anime.seasonBookmarkedFilter
                val fillermarkedFilter = anime.seasonFillermarkedFilter

                val comparator = getSeasonSortComparator(anime)
                    .let { if (anime.seasonSortDescending()) it.reversed() else it }
                    .thenComparator(seasonSortAlphabetically)

                return asSequence()
                    .filter { (season) -> applyFilter(unseenFilter) { !season.seen } }
                    .filter { (season) -> applyFilter(startedFilter) { season.hasStarted } }
                    .filter { (season) ->
                        applyFilter(completedFilter) { season.anime.status.toInt() == SAnime.COMPLETED }
                    }
                    .filter { (season) -> applyFilter(bookmarkedFilter) { season.hasBookmarks } }
                    .filter { (season) -> applyFilter(fillermarkedFilter) { season.hasFillermarks } }
                    .filter { applyFilter(downloadedFilter) { it.downloadCount > 0 || it.seasonAnime.anime.isLocal() } }
                    .sortedWith(compareBy(comparator) { it.seasonAnime })
                    .map {
                        val itemAnime = it.seasonAnime.anime
                        AnimeSeasonItem(
                            seasonAnime = it.seasonAnime,
                            downloadCount = if (anime.seasonDownloadedOverlay) it.downloadCount else -1L,
                            unseenCount = if (anime.seasonUnseenOverlay) it.unseenCount else -1L,
                            isLocal = anime.seasonLocalOverlay && it.isLocal,
                            sourceLanguage = if (anime.seasonLangOverlay) it.sourceLanguage else "",
                            showContinueOverlay =
                            anime.seasonContinueOverlay &&
                                it.unseenCount > 0 &&
                                itemAnime.fetchType == FetchType.Episodes,
                        )
                    }
            }
        }
    }
}

@Immutable
sealed class EpisodeList {
    @Immutable
    data class MissingCount(
        val id: String,
        val count: Int,
    ) : EpisodeList()

    @Immutable
    data class Item(
        val episode: Episode,
        val downloadState: AnimeDownload.State,
        val downloadProgress: Int,
        val selected: Boolean = false,
        val downloadStats: DownloadStats? = null,
    ) : EpisodeList() {
        val id = episode.id
        val isDownloaded = downloadState == AnimeDownload.State.DOWNLOADED
    }
}
