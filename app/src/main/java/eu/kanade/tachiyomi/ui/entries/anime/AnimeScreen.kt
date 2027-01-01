package eu.kanade.tachiyomi.ui.entries.anime

import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.core.net.toUri
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import aniyomi.domain.anime.SeasonAnime
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.core.util.ifAnimeSourcesLoaded
import eu.kanade.domain.entries.anime.model.hasCustomBackground
import eu.kanade.domain.entries.anime.model.hasCustomCover
import eu.kanade.domain.entries.anime.model.toSAnime
import eu.kanade.presentation.category.components.ChangeCategoryDialog
import eu.kanade.presentation.components.NavigatorAdaptiveSheet
import eu.kanade.presentation.entries.EditCoverAction
import eu.kanade.presentation.entries.anime.AnimeScreen
import eu.kanade.presentation.entries.anime.DuplicateAnimeDialog
import eu.kanade.presentation.entries.anime.EpisodeOptionsDialogScreen
import eu.kanade.presentation.entries.anime.EpisodeSettingsDialog
import eu.kanade.presentation.entries.anime.SeasonSettingsDialog
import eu.kanade.presentation.entries.anime.components.AnimeImagesDialog
import eu.kanade.presentation.entries.anime.components.CastEpisodeDialog
import eu.kanade.presentation.entries.anime.components.EpisodeServerPick
import eu.kanade.presentation.entries.anime.components.EpisodeServersSheet
import eu.kanade.presentation.entries.anime.components.SeasonCardActionsDialog
import eu.kanade.presentation.entries.components.ConfirmDeleteDownloadsDialog
import eu.kanade.presentation.entries.components.DeleteItemsDialog
import eu.kanade.presentation.entries.components.SetIntervalDialog
import eu.kanade.presentation.more.settings.screen.player.PlayerSettingsGesturesScreen.SkipIntroLengthDialog
import eu.kanade.presentation.util.AssistContentScreen
import eu.kanade.presentation.util.Screen
import eu.kanade.presentation.util.formatEpisodeNumber
import eu.kanade.presentation.util.isTabletUi
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.catalog.CatalogSource
import eu.kanade.tachiyomi.data.torrent.service.TorrentServerService
import eu.kanade.tachiyomi.source.anime.isLocalOrStub
import eu.kanade.tachiyomi.source.anime.isSourceForTorrents
import eu.kanade.tachiyomi.ui.browse.anime.migration.anime.season.MigrateSeasonSelectScreen
import eu.kanade.tachiyomi.ui.browse.anime.migration.search.MigrateAnimeDialog
import eu.kanade.tachiyomi.ui.browse.anime.migration.search.MigrateAnimeDialogScreenModel
import eu.kanade.tachiyomi.ui.browse.anime.migration.search.MigrateAnimeSearchScreen
import eu.kanade.tachiyomi.ui.browse.anime.source.browse.BrowseAnimeSourceScreen
import eu.kanade.tachiyomi.ui.browse.anime.source.globalsearch.GlobalAnimeSearchScreen
import eu.kanade.tachiyomi.ui.category.CategoriesTab
import eu.kanade.tachiyomi.ui.entries.anime.track.AnimeTrackInfoDialogHomeScreen
import eu.kanade.tachiyomi.ui.entries.anime.track.trackerSearchTitle
import eu.kanade.tachiyomi.ui.home.HomeScreen
import eu.kanade.tachiyomi.ui.latest.LatestItemScreen
import eu.kanade.tachiyomi.ui.library.anime.AnimeLibraryTab
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.ui.player.cast.CastController
import eu.kanade.tachiyomi.ui.player.cast.EpisodeCastQueue
import eu.kanade.tachiyomi.ui.setting.SettingsScreen
import eu.kanade.tachiyomi.ui.webview.WebViewScreen
import eu.kanade.tachiyomi.util.system.copyToClipboard
import eu.kanade.tachiyomi.util.system.toShareIntent
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.launch
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.feature.service.FeaturePreferences
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.LoadingScreen
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class AnimeScreen(
    private val animeId: Long,
    val fromSource: Boolean = false,
) : Screen(), AssistContentScreen {

    private var assistUrl: String? = null

    override fun onProvideAssistUrl() = assistUrl

    @Composable
    override fun Content() {
        if (!ifAnimeSourcesLoaded()) {
            LoadingScreen()
            return
        }

        val navigator = LocalNavigator.currentOrThrow
        val context = LocalContext.current
        val haptic = LocalHapticFeedback.current
        val scope = rememberCoroutineScope()
        val lifecycleOwner = LocalLifecycleOwner.current
        val screenModel =
            rememberScreenModel { AnimeScreenModel(context, lifecycleOwner.lifecycle, animeId, fromSource) }

        val state by screenModel.state.collectAsStateWithLifecycle()

        if (state is AnimeScreenModel.State.Loading) {
            LoadingScreen()
            return
        }

        val successState = state as AnimeScreenModel.State.Success

        // An entry stored against the catalogue source cannot be played: that source has no servers of
        // its own, so every episode press ends in «مفيش سيرفرات» or a black player. This page is
        // reached from his library, which is where he goes to watch, so it hands him over to the page
        // that can find the episode - the item page, or the extension search when the row carries no
        // id to look it up by.
        if (CatalogSource.isCatalog(successState.anime.source)) {
            val anime = successState.anime
            LaunchedEffect(anime.id) {
                val item = CatalogSource.storedItem(
                    url = anime.url,
                    title = anime.title,
                    posterUrl = anime.thumbnailUrl,
                    description = anime.description,
                )
                if (item != null) {
                    navigator.replace(LatestItemScreen(item))
                } else {
                    navigator.replace(GlobalAnimeSearchScreen(searchQuery = anime.title))
                }
            }
            LoadingScreen()
            return
        }

        val isAnimeHttpSource = remember { successState.source is AnimeHttpSource }
        var serversEpisode by remember { mutableStateOf<Episode?>(null) }
        var castPickerOpen by remember { mutableStateOf(false) }
        var seasonActions by remember { mutableStateOf<SeasonAnime?>(null) }
        val serversSheetEnabled by remember { Injekt.get<FeaturePreferences>() }.serversSheet().collectAsState()
        // The cast feature switch: with it off the player hides its cast button and the episode
        // sheet does not offer one, and this page kept opening the picker anyway.
        val castEnabled by remember { Injekt.get<FeaturePreferences>() }.cast().collectAsState()

        LaunchedEffect(successState.anime, screenModel.source) {
            if (isAnimeHttpSource) {
                try {
                    withIOContext {
                        assistUrl = getAnimeUrl(screenModel.anime, screenModel.source)
                    }
                } catch (e: Exception) {
                    logcat(LogPriority.ERROR, e) { "Failed to get anime URL" }
                }
            }
        }

        val castQueue = remember(successState.anime, successState.source, successState.episodes) {
            EpisodeCastQueue(
                anime = successState.anime,
                source = successState.source,
                episodes = successState.episodes.map { it.episode },
            )
        }

        Box(modifier = Modifier.fillMaxSize()) {
            AnimeScreen(
                state = successState,
                snackbarHostState = screenModel.snackbarHostState,
                nextUpdate = successState.anime.expectedNextUpdate,
                isTabletUi = isTabletUi(),
                episodeSwipeStartAction = screenModel.episodeSwipeStartAction,
                episodeSwipeEndAction = screenModel.episodeSwipeEndAction,
                showNextEpisodeAirTime = screenModel.showNextEpisodeAirTime,
                alwaysUseExternalPlayer = screenModel.alwaysUseExternalPlayer,
                navigateUp = navigator::pop,
                onEpisodeClicked = { episode, alt ->
                    if (alt) {
                        // The selection bar's external action.
                        scope.launchIO {
                            if (screenModel.isTorrentEnabled() && successState.source.isSourceForTorrents()) {
                                TorrentServerService.start()
                            }
                            openEpisode(context, episode, true)
                        }
                    } else if (serversSheetEnabled) {
                        serversEpisode = episode
                    } else {
                        // A normal tap plays at once, with the player he picked in settings.
                        scope.launchIO {
                            if (screenModel.isTorrentEnabled() && successState.source.isSourceForTorrents()) {
                                TorrentServerService.start()
                            }
                            openEpisode(context, episode, screenModel.alwaysUseExternalPlayer)
                        }
                    }
                },
                // The selection bar's «play inside the app» button: it opens the player it names,
                // not whatever the «always use external player» setting says - that setting is what
                // put the button on the bar in the first place.
                onPlayInternally = { episode ->
                    scope.launchIO {
                        if (screenModel.isTorrentEnabled() && successState.source.isSourceForTorrents()) {
                            TorrentServerService.start()
                        }
                        openEpisode(context, episode, false)
                    }
                },
                onClickCast = if (castEnabled) {
                    { castPickerOpen = true }
                } else {
                    null
                },
                onCastEpisode = { episode -> serversEpisode = episode },
                onDownloadEpisode = screenModel::runEpisodeDownloadActions.takeIf {
                    !successState.source.isLocalOrStub() && successState.anime.fetchType == FetchType.Episodes
                },
                onAddToLibraryClicked = {
                    screenModel.toggleFavorite()
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                },
                onWebViewClicked = {
                    openAnimeInWebView(
                        navigator,
                        screenModel.anime,
                        screenModel.source,
                    )
                }.takeIf { isAnimeHttpSource },
                onWebViewLongClicked = {
                    copyAnimeUrl(
                        context,
                        screenModel.anime,
                        screenModel.source,
                    )
                }.takeIf { isAnimeHttpSource },
                onTrackingClicked = {
                    if (!successState.hasLoggedInTrackers) {
                        navigator.push(SettingsScreen(SettingsScreen.Destination.Tracking))
                    } else {
                        screenModel.showTrackDialog()
                    }
                }.takeIf { successState.anime.fetchType == FetchType.Episodes },
                onTagSearch = { scope.launch { performGenreSearch(navigator, it, screenModel.source!!) } },
                onFilterButtonClicked = screenModel::showSettingsDialog,
                onRefresh = screenModel::fetchAllFromSource,
                onContinueWatching = {
                    scope.launchIO {
                        val extPlayer = screenModel.alwaysUseExternalPlayer
                        continueWatching(context, screenModel.getEpisodeHeIsOn(), extPlayer)
                    }
                },
                onSearch = { query, global -> scope.launch { performSearch(navigator, query, global) } },
                onCoverClicked = screenModel::showImagesDialog,
                onShareClicked = {
                    shareAnime(
                        context,
                        screenModel.anime,
                        screenModel.source,
                    )
                }.takeIf { isAnimeHttpSource },
                onDownloadActionClicked = screenModel::runDownloadAction.takeIf {
                    !successState.source.isLocalOrStub() && successState.anime.fetchType == FetchType.Episodes
                },
                onEditCategoryClicked = screenModel::showChangeCategoryDialog.takeIf { successState.anime.favorite },
                // Only the videos folder can be emptied this way: it is a folder of files, not a
                // series with downloads that the download manager owns.
                onClearVideos = if (successState.anime.source ==
                    eu.kanade.tachiyomi.source.anime.AnimeVideosSource.ID
                ) {
                    screenModel::clearVideosFolder
                } else {
                    null
                },
                onEditFetchIntervalClicked = screenModel::showSetAnimeFetchIntervalDialog.takeIf {
                    successState.anime.favorite
                },
                // «حدد المسلسل دة يتحفظ من إضافة معينة» and «بحث في الإضافات من المسلسل» are the
                // same flow the app already has: it searches every extension for this title and the
                // one he picks becomes the entry's source. It used to be offered only to an entry in
                // the library, and a card from «آخر المسلسلات» is not one yet.
                onMigrateClicked = {
                    navigator.push(MigrateAnimeSearchScreen(successState.anime.id))
                }.takeIf {
                    successState.anime.favorite || CatalogSource.isCatalog(successState.anime.source)
                },
                changeAnimeSkipIntro = screenModel::showAnimeSkipIntroDialog
                    .takeIf { successState.anime.favorite && successState.anime.fetchType == FetchType.Episodes },
                onMultiBookmarkClicked = screenModel::bookmarkEpisodes,
                onMultiFillermarkClicked = screenModel::fillermarkEpisodes,
                onMultiMarkAsSeenClicked = screenModel::markEpisodesSeen,
                onMarkPreviousAsSeenClicked = screenModel::markPreviousEpisodeSeen,
                onMultiDeleteClicked = screenModel::showDeleteEpisodeDialog,
                onEpisodeSwipe = screenModel::episodeSwipe,
                onEpisodeSelected = screenModel::toggleSelection,
                onAllEpisodeSelected = screenModel::toggleAllSelection,
                onInvertSelection = screenModel::invertSelection,
                onSeasonClicked = {
                    navigator.push(AnimeScreen(it.id))
                },
                onSeasonLongClicked = { seasonActions = it },
                onContinueWatchingClicked = {
                    scope.launchIO {
                        val episode = screenModel.getEpisodeHeIsOn(it.anime)
                        episode?.let { ep ->
                            openEpisode(context, ep, screenModel.alwaysUseExternalPlayer)
                        }
                    }
                },
                onRelatedAnimeClicked = { relatedAnime ->
                    navigator.push(AnimeScreen(relatedAnime.id, fromSource = !relatedAnime.favorite))
                },
                onRelatedAnimeLongClicked = { relatedAnime ->
                    navigator.push(GlobalAnimeSearchScreen(relatedAnime.title))
                },
                relatedAnimeDisplayMode = screenModel.relatedAnimeDisplayMode,
            )
        }

        serversEpisode?.let { episode ->
            EpisodeServersSheet(
                episode = episode,
                animeTitle = successState.anime.title,
                posterUrl = successState.anime.thumbnailUrl,
                anime = successState.anime,
                source = successState.source,
                castQueue = castQueue,
                onPlay = { pick ->
                    serversEpisode = null
                    scope.launchIO {
                        if (screenModel.isTorrentEnabled() && successState.source.isSourceForTorrents()) {
                            TorrentServerService.start()
                        }
                        openEpisode(context, episode, screenModel.alwaysUseExternalPlayer, pick)
                    }
                },
                onDismiss = { serversEpisode = null },
            )
        }

        // Casting asks for the episode first, so the toolbar button opens this list, not a guess.
        if (castPickerOpen) {
            CastEpisodeDialog(
                episodes = remember(successState.episodes) {
                    successState.episodes.filterIsInstance<EpisodeList.Item>().map { it.episode }
                },
                // The episode on the TV has the turn; with nothing casting it is the first unwatched.
                playingEpisodeId = CastController.itemOnTv()?.episodeId,
                // The sheet names episodes the way the list behind it does, so a provider whose
                // name is its own title does not read "Episode 12" here and «الحلقة ١٢» there.
                displayMode = successState.anime.displayMode,
                onDismiss = { castPickerOpen = false },
                onPick = { episode ->
                    castPickerOpen = false
                    serversEpisode = episode
                },
            )
        }

        // A long press on a season card works on that season without opening it first.
        seasonActions?.let { season ->
            SeasonCardActionsDialog(
                season = season,
                onOpen = {
                    seasonActions = null
                    navigator.push(AnimeScreen(season.anime.id))
                },
                onDownloadAll = {
                    seasonActions = null
                    screenModel.downloadSeason(season.anime.id)
                },
                onMarkAllSeen = {
                    seasonActions = null
                    screenModel.markSeasonSeen(season.anime.id)
                },
                onDismissRequest = { seasonActions = null },
            )
        }

        val onDismissRequest = {
            screenModel.dismissDialog()
            if (screenModel.autoOpenTrack && screenModel.isFromChangeCategory) {
                screenModel.isFromChangeCategory = false
                screenModel.showTrackDialog()
            }
        }
        when (val dialog = successState.dialog) {
            null -> {}
            is AnimeScreenModel.Dialog.ChangeCategory -> {
                ChangeCategoryDialog(
                    initialSelection = dialog.initialSelection,
                    onDismissRequest = onDismissRequest,
                    onEditCategories = { navigator.push(CategoriesTab) },
                    onConfirm = { include, _ ->
                        screenModel.moveAnimeToCategoriesAndAddToLibrary(dialog.anime, include)
                    },
                )
            }
            is AnimeScreenModel.Dialog.ConfirmDeleteDownloads -> {
                val count = dialog.episodes.size
                val message = when {
                    dialog.wholeSeason ->
                        pluralStringResource(AYMR.plurals.confirm_delete_downloads_season, count, count)
                    dialog.markSeen.isNotEmpty() ->
                        pluralStringResource(
                            AYMR.plurals.confirm_delete_downloads_mark_seen,
                            dialog.markSeen.count { !it.seen },
                            dialog.markSeen.count { !it.seen },
                            count,
                        )
                    else -> pluralStringResource(AYMR.plurals.confirm_delete_downloads, count, count)
                }
                // Two actions when marking is what raised the question, both of them finishing the
                // mark: deleting the files, or keeping them. A plain delete keeps its ok and cancel.
                val keepFiles: (() -> Unit)? = if (dialog.markSeen.isEmpty()) {
                    null
                } else {
                    { screenModel.keepDownloadsAndMarkSeen(dialog) }
                }
                ConfirmDeleteDownloadsDialog(
                    onDismissRequest = onDismissRequest,
                    onConfirm = { screenModel.confirmDeleteDownloads(dialog) },
                    onKeepFiles = keepFiles,
                    message = message,
                )
            }
            is AnimeScreenModel.Dialog.DeleteEpisodes -> {
                DeleteItemsDialog(
                    onDismissRequest = onDismissRequest,
                    onConfirm = {
                        screenModel.toggleAllSelection(false)
                        screenModel.deleteEpisodes(dialog.episodes)
                    },
                    isManga = false,
                )
            }

            is AnimeScreenModel.Dialog.DuplicateAnime -> {
                DuplicateAnimeDialog(
                    onDismissRequest = onDismissRequest,
                    onConfirm = { screenModel.toggleFavorite(onRemoved = {}, checkDuplicate = false) },
                    onOpenAnime = { navigator.push(AnimeScreen(dialog.duplicate.id)) },
                    onMigrate = {
                        screenModel.showMigrateDialog(dialog.duplicate)
                    },
                )
            }

            is AnimeScreenModel.Dialog.Migrate -> {
                MigrateAnimeDialog(
                    oldAnime = dialog.oldAnime,
                    newAnime = dialog.newAnime,
                    screenModel = rememberScreenModel { MigrateAnimeDialogScreenModel() },
                    onDismissRequest = onDismissRequest,
                    onClickTitle = { navigator.push(AnimeScreen(dialog.oldAnime.id)) },
                    onClickSeasons = { navigator.push(MigrateSeasonSelectScreen(dialog.oldAnime, dialog.newAnime)) },
                    onPopScreen = { navigator.replace(AnimeScreen(dialog.newAnime.id)) },
                )
            }
            AnimeScreenModel.Dialog.EpisodeSettingsSheet -> EpisodeSettingsDialog(
                onDismissRequest = onDismissRequest,
                anime = successState.anime,
                onDownloadFilterChanged = screenModel::setDownloadedFilter,
                onUnseenFilterChanged = screenModel::setUnseenFilter,
                onBookmarkedFilterChanged = screenModel::setBookmarkedFilter,
                onFillermarkedFilterChanged = screenModel::setFillermarkedFilter,
                onSortModeChanged = screenModel::setSorting,
                onDisplayModeChanged = screenModel::setDisplayMode,
                onShowPreviewsEnabled = screenModel::showEpisodePreviews,
                onShowSummariesEnabled = screenModel::showEpisodeSummaries,
                onEpisodeLayoutChanged = screenModel::setEpisodeLayout,
                onEpisodeGridSizeChanged = screenModel::setEpisodeGridSize,
                onSetAsDefault = screenModel::setCurrentSettingsAsDefault,
            )
            AnimeScreenModel.Dialog.SeasonSettingsSheet -> SeasonSettingsDialog(
                onDismissRequest = onDismissRequest,
                anime = successState.anime,
                onDownloadFilterChanged = screenModel::setSeasonDownloadedFilter,
                onUnseenFilterChanged = screenModel::setSeasonUnseenFilter,
                onStartedFilterChanged = screenModel::setSeasonStartedFilter,
                onCompletedFilterChanged = screenModel::setSeasonCompletedFilter,
                onBookmarkedFilterChanged = screenModel::setSeasonBookmarkedFilter,
                onFillermarkedFilterChanged = screenModel::setSeasonFillermarkedFilter,
                onSortModeChanged = screenModel::setSeasonSorting,
                onDisplayGridModeChanged = screenModel::setSeasonDisplayGridMode,
                onDisplayGridSizeChanged = screenModel::setSeasonDisplayGridSize,
                onOverlayDownloadedChanged = screenModel::setSeasonDownloadOverlay,
                onOverlayUnseenChanged = screenModel::setSeasonUnseenOverlay,
                onOverlayLocalChanged = screenModel::setSeasonLocalOverlay,
                onOverlayLangChanged = screenModel::setSeasonLangOverlay,
                onOverlayContinueChanged = screenModel::setSeasonContinueOverlay,
                onDisplayModeChanged = screenModel::setSeasonDisplayMode,
                onSetAsDefault = screenModel::setSeasonCurrentSettingsAsDefault,
            )
            AnimeScreenModel.Dialog.TrackSheet -> {
                NavigatorAdaptiveSheet(
                    screen = AnimeTrackInfoDialogHomeScreen(
                        animeId = successState.anime.id,
                        animeTitle = successState.anime.title,
                        sourceId = successState.source.id,
                        searchTitle = trackerSearchTitle(successState.anime),
                    ),
                    enableSwipeDismiss = { it.lastItem is AnimeTrackInfoDialogHomeScreen },
                    onDismissRequest = onDismissRequest,
                )
            }
            AnimeScreenModel.Dialog.FullImages -> {
                val sm = rememberScreenModel { AnimeImageScreenModel(successState.anime.id) }
                val anime by sm.state.collectAsState()
                if (anime != null) {
                    val getContent = rememberLauncherForActivityResult(
                        ActivityResultContracts.GetContent(),
                    ) {
                        if (it == null) return@rememberLauncherForActivityResult
                        sm.editImage(context, it)
                    }
                    AnimeImagesDialog(
                        anime = anime!!,
                        snackbarHostState = sm.snackbarHostState,
                        pagerState = sm.pagerState,
                        isCustomCover = remember(anime) { anime!!.hasCustomCover() },
                        isCustomBackground = remember(anime) { anime!!.hasCustomBackground() },
                        onShareClick = { sm.shareImage(context) },
                        onSaveClick = { sm.saveImage(context) },
                        onEditClick = {
                            when (it) {
                                EditCoverAction.EDIT -> getContent.launch("image/*")
                                EditCoverAction.DELETE -> sm.deleteCustomImage(context)
                            }
                        },
                        onDismissRequest = onDismissRequest,
                    )
                } else {
                    LoadingScreen(Modifier.systemBarsPadding())
                }
            }
            is AnimeScreenModel.Dialog.SetAnimeFetchInterval -> {
                SetIntervalDialog(
                    interval = dialog.anime.fetchInterval,
                    nextUpdate = dialog.anime.expectedNextUpdate,
                    onDismissRequest = onDismissRequest,
                    isManga = false,
                    onValueChanged = { interval: Int -> screenModel.setFetchInterval(dialog.anime, interval) }
                        .takeIf { screenModel.isUpdateIntervalEnabled },
                )
            }
            AnimeScreenModel.Dialog.ChangeAnimeSkipIntro -> {
                fun updateSkipIntroLength(newLength: Long) {
                    scope.launchIO {
                        screenModel.setAnimeViewerFlags.awaitSetSkipIntroLength(animeId, newLength)
                    }
                }
                SkipIntroLengthDialog(
                    initialSkipIntroLength = if (!successState.anime.skipIntroDisable &&
                        successState.anime.skipIntroLength == 0
                    ) {
                        screenModel.gesturePreferences.defaultIntroLength().get()
                    } else {
                        successState.anime.skipIntroLength
                    },
                    onDismissRequest = onDismissRequest,
                    onValueChanged = {
                        updateSkipIntroLength(it.toLong())
                        onDismissRequest()
                    },
                )
            }
            is AnimeScreenModel.Dialog.ShowQualities -> {
                // Assigned in an effect, not during composition: a stale closure assigned while
                // composing could dismiss the wrong screen.
                SideEffect { EpisodeOptionsDialogScreen.onDismissDialog = onDismissRequest }
                DisposableEffect(Unit) {
                    onDispose { EpisodeOptionsDialogScreen.onDismissDialog = {} }
                }
                val episodeTitle = if (dialog.anime.displayMode == Anime.EPISODE_DISPLAY_NUMBER) {
                    stringResource(
                        AYMR.strings.display_mode_episode,
                        formatEpisodeNumber(dialog.episode.episodeNumber),
                    )
                } else {
                    dialog.episode.name
                }
                NavigatorAdaptiveSheet(
                    screen = EpisodeOptionsDialogScreen(
                        episodeTitle = episodeTitle,
                        episodeId = dialog.episode.id,
                        animeId = dialog.anime.id,
                        sourceId = dialog.source.id,
                    ),
                    onDismissRequest = onDismissRequest,
                )
            }
        }
    }

    private suspend fun continueWatching(
        context: Context,
        unseenEpisode: Episode?,
        useExternalPlayer: Boolean,
    ) {
        if (unseenEpisode != null) openEpisode(context, unseenEpisode, useExternalPlayer)
    }

    /**
     * Opens [episode] in the player, on the server and quality he picked when he picked one.
     *
     * The sheet's Play button used to pass only the episode, so the player chose its own server and
     * quality and the choice made in the sheet was ignored - while the Cast button beside it sent
     * exactly what he had picked.
     */
    private suspend fun openEpisode(
        context: Context,
        episode: Episode,
        useExternalPlayer: Boolean,
        pick: EpisodeServerPick? = null,
    ) {
        withIOContext {
            MainActivity.startPlayerActivity(
                context = context,
                animeId = episode.animeId,
                episodeId = episode.id,
                extPlayer = useExternalPlayer,
                video = pick?.video,
                hosterIndex = pick?.hosterIndex ?: -1,
                videoIndex = pick?.videoIndex ?: -1,
                hosterList = pick?.hosters,
            )
        }
    }

    private fun getAnimeUrl(anime_: Anime?, source_: AnimeSource?): String? {
        val anime = anime_ ?: return null
        val source = source_ as? AnimeHttpSource ?: return null

        return try {
            source.getAnimeUrl(anime.toSAnime())
        } catch (e: Exception) {
            null
        }
    }

    private fun openAnimeInWebView(navigator: Navigator, anime_: Anime?, source_: AnimeSource?) {
        getAnimeUrl(anime_, source_)?.let { url ->
            navigator.push(
                WebViewScreen(
                    url = url,
                    initialTitle = anime_?.title,
                    sourceId = source_?.id,
                ),
            )
        }
    }

    private fun shareAnime(context: Context, anime_: Anime?, source_: AnimeSource?) {
        try {
            getAnimeUrl(anime_, source_)?.let { url ->
                val intent = url.toUri().toShareIntent(context, type = "text/plain")
                context.startActivity(
                    Intent.createChooser(
                        intent,
                        context.stringResource(MR.strings.action_share),
                    ),
                )
            }
        } catch (e: Exception) {
            context.toast(e.message)
        }
    }

    /**
     * Perform a search using the provided query.
     *
     * @param query the search query to the parent controller
     */
    private suspend fun performSearch(navigator: Navigator, query: String, global: Boolean) {
        if (global) {
            navigator.push(GlobalAnimeSearchScreen(query))
            return
        }

        if (navigator.size < 2) {
            return
        }

        when (val previousController = navigator.items[navigator.size - 2]) {
            is HomeScreen -> {
                navigator.pop()
                AnimeLibraryTab.search(query)
            }
            is BrowseAnimeSourceScreen -> {
                navigator.pop()
                previousController.search(query)
            }
            // Opened from a related row, a global search result, a migration screen or a deeplink:
            // there is no list behind this screen to search in, and the chip used to swallow the
            // tap. The query goes to the global anime search instead.
            else -> navigator.push(GlobalAnimeSearchScreen(query))
        }
    }

    /**
     * Performs a genre search using the provided genre name.
     *
     * @param genreName the search genre to the parent controller
     */
    private suspend fun performGenreSearch(
        navigator: Navigator,
        genreName: String,
        source: AnimeSource,
    ) {
        if (navigator.size < 2) {
            return
        }

        val previousController = navigator.items[navigator.size - 2]
        if (previousController is BrowseAnimeSourceScreen && source is AnimeHttpSource) {
            navigator.pop()
            previousController.searchGenre(genreName)
        } else {
            performSearch(navigator, genreName, global = false)
        }
    }

    /**
     * Copy Anime URL to Clipboard
     */
    private fun copyAnimeUrl(context: Context, anime_: Anime?, source_: AnimeSource?) {
        val anime = anime_ ?: return
        val source = source_ as? AnimeHttpSource ?: return
        // A source implementation can throw here, which is why the sibling helper wraps the same
        // call. Say it did not work instead of taking the screen down.
        val url = try {
            source.getAnimeUrl(anime.toSAnime())
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Could not read the anime's url from its source" }
            null
        } ?: return
        context.copyToClipboard(url, url)
    }
}
