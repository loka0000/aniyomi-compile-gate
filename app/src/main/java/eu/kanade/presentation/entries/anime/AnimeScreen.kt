package eu.kanade.presentation.entries.anime

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.util.fastAll
import androidx.compose.ui.util.fastAny
import androidx.compose.ui.util.fastMap
import androidx.core.os.ConfigurationCompat
import aniyomi.domain.anime.SeasonAnime
import aniyomi.domain.anime.SeasonDisplayMode
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.domain.entries.anime.model.episodesFiltered
import eu.kanade.domain.entries.anime.model.seasonsFiltered
import eu.kanade.presentation.cast.CastBar
import eu.kanade.presentation.components.relativeDateTimeText
import eu.kanade.presentation.entries.DownloadAction
import eu.kanade.presentation.entries.EntryScreenItem
import eu.kanade.presentation.entries.anime.PartLineText
import eu.kanade.presentation.entries.anime.asPartLines
import eu.kanade.presentation.entries.anime.components.AnimeActionRow
import eu.kanade.presentation.entries.anime.components.AnimeEpisodeGridItem
import eu.kanade.presentation.entries.anime.components.AnimeEpisodeListItem
import eu.kanade.presentation.entries.anime.components.AnimeInfoBox
import eu.kanade.presentation.entries.anime.components.AnimeSeasonListItem
import eu.kanade.presentation.entries.anime.components.ContinueWatchingBar
import eu.kanade.presentation.entries.anime.components.EpisodeAvailabilityCard
import eu.kanade.presentation.entries.anime.components.EpisodeDownloadAction
import eu.kanade.presentation.entries.anime.components.EpisodeTotal
import eu.kanade.presentation.entries.anime.components.ExpandableAnimeDescription
import eu.kanade.presentation.entries.anime.guideSourceNamesOf
import eu.kanade.presentation.entries.anime.rememberGuidePartLines
import eu.kanade.presentation.entries.components.EntryBottomActionMenu
import eu.kanade.presentation.entries.components.EntryToolbar
import eu.kanade.presentation.entries.components.ItemHeader
import eu.kanade.presentation.entries.components.MissingItemCountListItem
import eu.kanade.presentation.theme.InstinctColors
import eu.kanade.presentation.util.formatEpisodeNumber
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.data.anime.AnimeParts
import eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload
import eu.kanade.tachiyomi.data.episode.EpisodeFrameCache
import eu.kanade.tachiyomi.data.tmdb.TmdbClient
import eu.kanade.tachiyomi.data.tmdb.TmdbLink
import eu.kanade.tachiyomi.data.track.ExtraTrackLink
import eu.kanade.tachiyomi.source.anime.getNameForAnimeInfo
import eu.kanade.tachiyomi.source.anime.isVideosFolder
import eu.kanade.tachiyomi.ui.browse.anime.extension.details.AnimeSourcePreferencesScreen
import eu.kanade.tachiyomi.ui.entries.anime.AnimeScreenModel
import eu.kanade.tachiyomi.ui.entries.anime.AnimeSeasonItem
import eu.kanade.tachiyomi.ui.entries.anime.EpisodeList
import eu.kanade.tachiyomi.ui.entries.anime.track.AnimeTrackItem
import eu.kanade.tachiyomi.ui.player.cast.CastController
import eu.kanade.tachiyomi.ui.player.controls.CastStatusHolder
import eu.kanade.tachiyomi.util.AppLocale
import eu.kanade.tachiyomi.util.system.copyToClipboard
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.feature.service.FeaturePreferences
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.model.lengthSeconds
import tachiyomi.domain.items.episode.model.watchedSeconds
import tachiyomi.domain.library.model.LibraryDisplayMode
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.anime.model.StubAnimeSource
import tachiyomi.domain.tmdb.service.TmdbPreferences
import tachiyomi.domain.track.anime.interactor.GetAnimeTracks
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.FastScrollLazyVerticalGrid
import tachiyomi.presentation.core.components.TwoPanelBox
import tachiyomi.presentation.core.components.material.ExtendedFloatingActionButton
import tachiyomi.presentation.core.components.material.PullRefresh
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.isolateLtr
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import tachiyomi.presentation.core.util.shouldExpandFAB
import tachiyomi.source.local.entries.anime.isLocal
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.Instant
import java.util.concurrent.TimeUnit

@Composable
fun AnimeScreen(
    state: AnimeScreenModel.State.Success,
    snackbarHostState: SnackbarHostState,
    nextUpdate: Instant?,
    isTabletUi: Boolean,
    episodeSwipeStartAction: LibraryPreferences.EpisodeSwipeAction,
    episodeSwipeEndAction: LibraryPreferences.EpisodeSwipeAction,
    showNextEpisodeAirTime: Boolean,
    alwaysUseExternalPlayer: Boolean,
    navigateUp: () -> Unit,
    onEpisodeClicked: (episode: Episode, alt: Boolean) -> Unit,
    // The selection bar's «play inside the app» button names the player it wants. It cannot be
    // derived from a preference: the button only exists when the preference says «external», so
    // re-reading it there always answered «external» and the internal player was unreachable.
    onPlayInternally: (episode: Episode) -> Unit,
    onDownloadEpisode: ((List<EpisodeList.Item>, EpisodeDownloadAction) -> Unit)?,
    onAddToLibraryClicked: () -> Unit,
    onWebViewClicked: (() -> Unit)?,
    onWebViewLongClicked: (() -> Unit)?,
    onTrackingClicked: (() -> Unit)?,

    // For tags menu
    onTagSearch: (String) -> Unit,

    onFilterButtonClicked: () -> Unit,
    onRefresh: () -> Unit,
    onContinueWatching: () -> Unit,
    onSearch: (query: String, global: Boolean) -> Unit,

    // For cover dialog
    onCoverClicked: () -> Unit,

    // For top action menu
    onShareClicked: (() -> Unit)?,
    onDownloadActionClicked: ((DownloadAction) -> Unit)?,
    onClickCast: (() -> Unit)?,
    onEditCategoryClicked: (() -> Unit)?,
    onClearVideos: (() -> Unit)? = null,
    onEditFetchIntervalClicked: (() -> Unit)?,
    onMigrateClicked: (() -> Unit)?,
    changeAnimeSkipIntro: (() -> Unit)?,

    // For bottom action menu
    onMultiBookmarkClicked: (List<Episode>, bookmarked: Boolean) -> Unit,
    onMultiFillermarkClicked: (List<Episode>, fillermarked: Boolean) -> Unit,
    onMultiMarkAsSeenClicked: (List<Episode>, markAsSeen: Boolean) -> Unit,
    onMarkPreviousAsSeenClicked: (Episode) -> Unit,
    onMultiDeleteClicked: (List<Episode>) -> Unit,
    onCastEpisode: ((Episode) -> Unit)?,

    // For episode swipe
    onEpisodeSwipe: (EpisodeList.Item, LibraryPreferences.EpisodeSwipeAction) -> Unit,

    // Episode selection
    onEpisodeSelected: (EpisodeList.Item, Boolean, Boolean, Boolean) -> Unit,
    onAllEpisodeSelected: (Boolean) -> Unit,
    onInvertSelection: () -> Unit,

    // Season clicked
    onSeasonClicked: (SeasonAnime) -> Unit,
    onSeasonLongClicked: (SeasonAnime) -> Unit,
    onContinueWatchingClicked: ((SeasonAnime) -> Unit)?,

    // Related anime clicked
    onRelatedAnimeClicked: (Anime) -> Unit,
    onRelatedAnimeLongClicked: (Anime) -> Unit,
    relatedAnimeDisplayMode: LibraryDisplayMode,
) {
    val context = LocalContext.current
    val onCopyTagToClipboard: (tag: String) -> Unit = {
        if (it.isNotEmpty()) {
            context.copyToClipboard(it, it)
        }
    }

    val navigator = LocalNavigator.currentOrThrow
    val onSettingsClicked: (() -> Unit)? = {
        navigator.push(AnimeSourcePreferencesScreen(state.source.id))
    }.takeIf { state.source is ConfigurableAnimeSource }

    if (!isTabletUi) {
        AnimeScreenSmallImpl(
            state = state,
            snackbarHostState = snackbarHostState,
            nextUpdate = nextUpdate,
            episodeSwipeStartAction = episodeSwipeStartAction,
            episodeSwipeEndAction = episodeSwipeEndAction,
            showNextEpisodeAirTime = showNextEpisodeAirTime,
            alwaysUseExternalPlayer = alwaysUseExternalPlayer,
            navigateUp = navigateUp,
            onEpisodeClicked = onEpisodeClicked,
            onPlayInternally = onPlayInternally,
            onDownloadEpisode = onDownloadEpisode,
            onAddToLibraryClicked = onAddToLibraryClicked,
            onWebViewClicked = onWebViewClicked,
            onWebViewLongClicked = onWebViewLongClicked,
            onTrackingClicked = onTrackingClicked,
            onTagSearch = onTagSearch,
            onCopyTagToClipboard = onCopyTagToClipboard,
            onFilterClicked = onFilterButtonClicked,
            onClearVideos = onClearVideos,
            onRefresh = onRefresh,
            onContinueWatching = onContinueWatching,
            onSearch = onSearch,
            onCoverClicked = onCoverClicked,
            onShareClicked = onShareClicked,
            onDownloadActionClicked = onDownloadActionClicked,
            onClickCast = onClickCast,
            onEditCategoryClicked = onEditCategoryClicked,
            onEditIntervalClicked = onEditFetchIntervalClicked,
            onMigrateClicked = onMigrateClicked,
            changeAnimeSkipIntro = changeAnimeSkipIntro,
            onMultiBookmarkClicked = onMultiBookmarkClicked,
            onMultiFillermarkClicked = onMultiFillermarkClicked,
            onMultiMarkAsSeenClicked = onMultiMarkAsSeenClicked,
            onMarkPreviousAsSeenClicked = onMarkPreviousAsSeenClicked,
            onMultiDeleteClicked = onMultiDeleteClicked,
            onCastEpisode = onCastEpisode,
            onEpisodeSwipe = onEpisodeSwipe,
            onEpisodeSelected = onEpisodeSelected,
            onAllEpisodeSelected = onAllEpisodeSelected,
            onInvertSelection = onInvertSelection,
            onSettingsClicked = onSettingsClicked,
            onSeasonClicked = onSeasonClicked,
            onSeasonLongClicked = onSeasonLongClicked,
            onClickContinueWatching = onContinueWatchingClicked,
            onRelatedAnimeClicked = onRelatedAnimeClicked,
            onRelatedAnimeLongClicked = onRelatedAnimeLongClicked,
            relatedAnimeDisplayMode = relatedAnimeDisplayMode,
        )
    } else {
        AnimeScreenLargeImpl(
            state = state,
            snackbarHostState = snackbarHostState,
            nextUpdate = nextUpdate,
            episodeSwipeStartAction = episodeSwipeStartAction,
            episodeSwipeEndAction = episodeSwipeEndAction,
            showNextEpisodeAirTime = showNextEpisodeAirTime,
            alwaysUseExternalPlayer = alwaysUseExternalPlayer,
            navigateUp = navigateUp,
            onEpisodeClicked = onEpisodeClicked,
            onPlayInternally = onPlayInternally,
            onDownloadEpisode = onDownloadEpisode,
            onAddToLibraryClicked = onAddToLibraryClicked,
            onWebViewClicked = onWebViewClicked,
            onWebViewLongClicked = onWebViewLongClicked,
            onTrackingClicked = onTrackingClicked,
            onTagSearch = onTagSearch,
            onCopyTagToClipboard = onCopyTagToClipboard,
            onFilterButtonClicked = onFilterButtonClicked,
            onClearVideos = onClearVideos,
            onRefresh = onRefresh,
            onContinueWatching = onContinueWatching,
            onSearch = onSearch,
            onCoverClicked = onCoverClicked,
            onShareClicked = onShareClicked,
            onDownloadActionClicked = onDownloadActionClicked,
            onClickCast = onClickCast,
            onEditCategoryClicked = onEditCategoryClicked,
            onEditIntervalClicked = onEditFetchIntervalClicked,
            changeAnimeSkipIntro = changeAnimeSkipIntro,
            onMigrateClicked = onMigrateClicked,
            onMultiBookmarkClicked = onMultiBookmarkClicked,
            onMultiFillermarkClicked = onMultiFillermarkClicked,
            onMultiMarkAsSeenClicked = onMultiMarkAsSeenClicked,
            onMarkPreviousAsSeenClicked = onMarkPreviousAsSeenClicked,
            onMultiDeleteClicked = onMultiDeleteClicked,
            onCastEpisode = onCastEpisode,
            onEpisodeSwipe = onEpisodeSwipe,
            onEpisodeSelected = onEpisodeSelected,
            onAllEpisodeSelected = onAllEpisodeSelected,
            onInvertSelection = onInvertSelection,
            onSettingsClicked = onSettingsClicked,
            onSeasonClicked = onSeasonClicked,
            onSeasonLongClicked = onSeasonLongClicked,
            onClickContinueWatching = onContinueWatchingClicked,
            onRelatedAnimeClicked = onRelatedAnimeClicked,
            onRelatedAnimeLongClicked = onRelatedAnimeLongClicked,
            relatedAnimeDisplayMode = relatedAnimeDisplayMode,
        )
    }
}

/** The series-page switches, each one observed so a change shows without reopening the screen. */
private data class FeatureSwitches(
    val continueWatching: Boolean,
    val seasonCard: Boolean,
    val episodeProgress: Boolean,
    val episodeGrid: Boolean,
)

@Composable
private fun rememberFeatureSwitches(): FeatureSwitches {
    val preferences = remember { Injekt.get<FeaturePreferences>() }
    val continueWatching by preferences.continueWatching().collectAsState()
    val seasonCard by preferences.seasonCard().collectAsState()
    val episodeProgress by preferences.episodeProgress().collectAsState()
    val episodeGrid by preferences.episodeGrid().collectAsState()
    return FeatureSwitches(
        continueWatching = continueWatching,
        seasonCard = seasonCard,
        episodeProgress = episodeProgress,
        episodeGrid = episodeGrid,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AnimeScreenSmallImpl(
    state: AnimeScreenModel.State.Success,
    snackbarHostState: SnackbarHostState,
    nextUpdate: Instant?,
    episodeSwipeStartAction: LibraryPreferences.EpisodeSwipeAction,
    episodeSwipeEndAction: LibraryPreferences.EpisodeSwipeAction,
    showNextEpisodeAirTime: Boolean,
    alwaysUseExternalPlayer: Boolean,
    navigateUp: () -> Unit,
    onEpisodeClicked: (Episode, Boolean) -> Unit,
    onPlayInternally: (Episode) -> Unit,
    onDownloadEpisode: ((List<EpisodeList.Item>, EpisodeDownloadAction) -> Unit)?,
    onAddToLibraryClicked: () -> Unit,
    onWebViewClicked: (() -> Unit)?,
    onWebViewLongClicked: (() -> Unit)?,
    onTrackingClicked: (() -> Unit)?,

    // For tags menu
    onTagSearch: (String) -> Unit,
    onCopyTagToClipboard: (tag: String) -> Unit,

    onFilterClicked: () -> Unit,
    onRefresh: () -> Unit,
    onContinueWatching: () -> Unit,
    onSearch: (query: String, global: Boolean) -> Unit,

    // For cover dialog
    onCoverClicked: () -> Unit,

    // For top action menu
    onShareClicked: (() -> Unit)?,
    onDownloadActionClicked: ((DownloadAction) -> Unit)?,
    onClickCast: (() -> Unit)?,
    onEditCategoryClicked: (() -> Unit)?,
    onClearVideos: (() -> Unit)? = null,
    onEditIntervalClicked: (() -> Unit)?,
    onMigrateClicked: (() -> Unit)?,
    changeAnimeSkipIntro: (() -> Unit)?,
    onSettingsClicked: (() -> Unit)?,

    // For bottom action menu
    onMultiBookmarkClicked: (List<Episode>, bookmarked: Boolean) -> Unit,
    onMultiFillermarkClicked: (List<Episode>, fillermarked: Boolean) -> Unit,
    onMultiMarkAsSeenClicked: (List<Episode>, markAsSeen: Boolean) -> Unit,
    onMarkPreviousAsSeenClicked: (Episode) -> Unit,
    onMultiDeleteClicked: (List<Episode>) -> Unit,
    onCastEpisode: ((Episode) -> Unit)?,

    // For episode swipe
    onEpisodeSwipe: (EpisodeList.Item, LibraryPreferences.EpisodeSwipeAction) -> Unit,

    // Episode selection
    onEpisodeSelected: (EpisodeList.Item, Boolean, Boolean, Boolean) -> Unit,
    onAllEpisodeSelected: (Boolean) -> Unit,
    onInvertSelection: () -> Unit,

    // Season clicked
    onSeasonClicked: (SeasonAnime) -> Unit,
    onSeasonLongClicked: (SeasonAnime) -> Unit,
    onClickContinueWatching: ((SeasonAnime) -> Unit)?,

    // Related anime clicked
    onRelatedAnimeClicked: (Anime) -> Unit,
    onRelatedAnimeLongClicked: (Anime) -> Unit,
    relatedAnimeDisplayMode: LibraryDisplayMode,
) {
    val featureSwitches = rememberFeatureSwitches()
    val density = LocalDensity.current
    val offsetGridPaddingPx = with(density) { GRID_PADDING.roundToPx() }
    val gridSize = remember(state.anime) { state.anime.seasonDisplayGridSize }
    val episodesAsGrid = featureSwitches.episodeGrid && state.anime.showEpisodesAsGrid()
    val episodeGridSize = remember(state.anime) { state.anime.episodeGridSize }

    // What the cast bar is showing, when it is this series: the episode row and the continue card
    // both read the TV's own second from here, so they never disagree with the bar.
    val castStatus by CastStatusHolder.state.collectAsState()
    val castingItem = CastController.castingItem()?.takeIf { it.animeId == state.anime.id }
    val castingEpisodeId = castingItem?.episodeId
    val castingPositionMs = castStatus?.positionMs ?: 0L
    val castingDurationMs = castStatus?.durationMs ?: 0L

    val itemListState = rememberLazyGridState()

    val seasons = remember(state) { state.processedSeasons }
    val episodes = remember(state) { state.processedEpisodes }
    // The gold strip and the count under it say how many episodes the entry has, so they count
    // every episode, never the ones a display filter left on screen.
    val sourceEpisodeCount = remember(state) { state.episodes.size }
    // «Missing N items» is gone for good: the gap rows are never drawn, on any series, whatever
    // the setting says. Nothing is deleted - those episodes never existed as rows.
    val listItem = remember(state) {
        state.episodeListItems.filterNot { it is EpisodeList.MissingCount }
    }
    // The pictures of the whole series start being made here, not when each row is scrolled to.
    EpisodeFrameWarm(state.anime, listItem, state.showPreviews)
    // The continue card and the availability strip name the same season, so it is worked out once
    // here for both: the season he linked in TMDB, otherwise the season the entry itself carries.
    val availabilityCard = if (featureSwitches.continueWatching || featureSwitches.seasonCard) {
        availability(state)
    } else {
        null
    }

    val hasFilters = remember(state) {
        when (state.anime.fetchType) {
            FetchType.Seasons -> state.anime.seasonsFiltered()
            FetchType.Episodes -> state.anime.episodesFiltered()
        }
    }

    var toolbarHeight by remember { mutableIntStateOf(0) }

    // Keyed on the list: remember with no keys kept the first composition's lambda, which captured
    // the first episodes list and reads no snapshot state, so the flag froze at false - Back then
    // popped the page instead of cancelling the selection.
    val isAnySelected by remember(episodes) {
        derivedStateOf {
            episodes.fastAny { it.selected }
        }
    }

    BackHandler(onBack = {
        if (isAnySelected) {
            onAllEpisodeSelected(false)
        } else {
            navigateUp()
        }
    })

    BoxWithConstraints {
        val density = LocalDensity.current
        val containerHeightPx = with(density) { this@BoxWithConstraints.maxHeight.roundToPx() }
        Scaffold(
            topBar = {
                val selectedEpisodeCount: Int = remember(episodes) {
                    episodes.count { it.selected }
                }
                val isFirstItemVisible by remember {
                    derivedStateOf { itemListState.firstVisibleItemIndex == 0 }
                }
                val isFirstItemScrolled by remember {
                    derivedStateOf { itemListState.firstVisibleItemScrollOffset > 0 }
                }
                val titleAlpha by animateFloatAsState(
                    if (!isFirstItemVisible) 1f else 0f,
                    label = "Top Bar Title",
                )
                val backgroundAlpha by animateFloatAsState(
                    if (!isFirstItemVisible || isFirstItemScrolled) 1f else 0f,
                    label = "Top Bar Background",
                )
                EntryToolbar(
                    title = state.anime.title,
                    hasFilters = hasFilters,
                    navigateUp = navigateUp,
                    onClickFilter = onFilterClicked,
                    onClickShare = onShareClicked,
                    onClickDownload = onDownloadActionClicked,
                    onClickCast = onClickCast,
                    onClickEditCategory = onEditCategoryClicked,
                    onClickRefresh = onRefresh,
                    onClickMigrate = onMigrateClicked,
                    onClickSettings = onSettingsClicked,
                    changeAnimeSkipIntro = changeAnimeSkipIntro,
                    actionModeCounter = selectedEpisodeCount,
                    onCancelActionMode = { onAllEpisodeSelected(false) },
                    onSelectAll = { onAllEpisodeSelected(true) },
                    onInvertSelection = { onInvertSelection() },
                    titleAlphaProvider = { titleAlpha },
                    backgroundAlphaProvider = { backgroundAlpha },
                    isManga = false,
                    modifier = Modifier.onSizeChanged { toolbarHeight = it.height },
                )
            },
            bottomBar = {
                val selectedEpisodes = remember(episodes) {
                    episodes.filter { it.selected }
                }
                Column {
                    SharedAnimeBottomActionMenu(
                        selected = selectedEpisodes,
                        onEpisodeClicked = onEpisodeClicked,
                        onPlayInternally = onPlayInternally,
                        onMultiBookmarkClicked = onMultiBookmarkClicked,
                        onMultiFillermarkClicked = onMultiFillermarkClicked,
                        onMultiMarkAsSeenClicked = onMultiMarkAsSeenClicked,
                        onMarkPreviousAsSeenClicked = onMarkPreviousAsSeenClicked,
                        onDownloadEpisode = onDownloadEpisode,
                        onMultiDeleteClicked = onMultiDeleteClicked,
                        onCastEpisode = onCastEpisode,
                        folderVideos = state.anime.isVideosFolder(),
                        fillFraction = 1f,
                        alwaysUseExternalPlayer = alwaysUseExternalPlayer,
                    )
                    // The bar sits on the bottom edge, full width, above the navigation bar. Inside
                    // the bottom bar the scaffold keeps the list and the Start button clear of it,
                    // so it can never float over the episodes again.
                    CastBar(pinned = true)
                }
            },
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            floatingActionButton = {
                val isFABVisible = remember(episodes) {
                    episodes.fastAny { !it.episode.seen } && !isAnySelected
                }
                AnimatedVisibility(
                    visible = isFABVisible,
                    enter = fadeIn(),
                    exit = fadeOut(),
                ) {
                    ExtendedFloatingActionButton(
                        text = {
                            val isWatching = remember(state.episodes) {
                                state.episodes.fastAny { it.episode.seen }
                            }
                            Text(
                                text = stringResource(
                                    if (isWatching) MR.strings.action_resume else MR.strings.action_start,
                                ),
                            )
                        },
                        icon = {
                            Icon(
                                imageVector = Icons.Filled.PlayArrow,
                                contentDescription = null,
                            )
                        },
                        onClick = onContinueWatching,
                        expanded = itemListState.shouldExpandFAB(),
                    )
                }
            },
        ) { contentPadding ->
            val topPadding = contentPadding.calculateTopPadding()

            PullRefresh(
                refreshing = state.isRefreshingData,
                onRefresh = onRefresh,
                enabled = !isAnySelected,
                indicatorPadding = PaddingValues(top = topPadding),
            ) {
                val layoutDirection = LocalLayoutDirection.current
                FastScrollLazyVerticalGrid(
                    modifier = Modifier.fillMaxHeight(),
                    state = itemListState,
                    columns = if (state.anime.fetchType == FetchType.Episodes && episodesAsGrid) {
                        episodeGridColumns(episodeGridSize, LocalConfiguration.current.screenWidthDp)
                    } else if (gridSize == 0) {
                        GridCells.Adaptive(128.dp)
                    } else {
                        GridCells.Fixed(gridSize)
                    },
                    contentPadding = PaddingValues(
                        start = GRID_PADDING + contentPadding.calculateStartPadding(layoutDirection),
                        end = GRID_PADDING + contentPadding.calculateEndPadding(layoutDirection),
                        bottom = contentPadding.calculateBottomPadding(),
                    ),
                ) {
                    item(
                        key = EntryScreenItem.INFO_BOX,
                        contentType = EntryScreenItem.INFO_BOX,
                        span = { GridItemSpan(maxLineSpan) },
                    ) {
                        AnimeInfoBox(
                            isTabletUi = false,
                            appBarPadding = topPadding,
                            anime = state.anime,
                            sourceName = remember { state.source.getNameForAnimeInfo() },
                            isStubSource = remember { state.source is StubAnimeSource },
                            onCoverClick = onCoverClicked,
                            doSearch = onSearch,
                            modifier = Modifier.ignorePadding(offsetGridPaddingPx),
                        )
                    }

                    item(
                        key = EntryScreenItem.ACTION_ROW,
                        contentType = EntryScreenItem.ACTION_ROW,
                        span = { GridItemSpan(maxLineSpan) },
                    ) {
                        AnimeActionRow(
                            animeTitle = state.anime.title,
                            favorite = state.anime.favorite,
                            trackingCount = state.trackingCount,
                            nextUpdate = nextUpdate,
                            isUserIntervalMode = state.anime.fetchInterval < 0,
                            onAddToLibraryClicked = onAddToLibraryClicked,
                            onWebViewClicked = onWebViewClicked,
                            onWebViewLongClicked = onWebViewLongClicked,
                            onTrackingClicked = onTrackingClicked,
                            onEditIntervalClicked = onEditIntervalClicked,
                            onEditCategory = onEditCategoryClicked,
                            onClearVideos = onClearVideos,
                            modifier = Modifier.ignorePadding(offsetGridPaddingPx),
                        )
                    }

                    item(
                        key = EntryScreenItem.DESCRIPTION_WITH_TAG,
                        contentType = EntryScreenItem.DESCRIPTION_WITH_TAG,
                        span = { GridItemSpan(maxLineSpan) },
                    ) {
                        ExpandableAnimeDescription(
                            defaultExpandState = false,
                            description = state.anime.description,
                            // Deliberately no tags on this page: he removed them himself and said
                            // they are of no use to him. Not an oversight - do not restore them.
                            tagsProvider = { emptyList() },
                            onTagSearch = onTagSearch,
                            onCopyTagToClipboard = onCopyTagToClipboard,
                            relations = state.relatedAnime,
                            onRelatedClick = onRelatedAnimeClicked,
                            onRelatedLongClick = onRelatedAnimeLongClicked,
                            relatedDisplayMode = relatedAnimeDisplayMode,
                            modifier = Modifier.ignorePadding(offsetGridPaddingPx),
                        )
                    }

                    if (featureSwitches.continueWatching) {
                        item(
                            key = "continue_watching",
                            contentType = "continue_watching",
                            span = { GridItemSpan(maxLineSpan) },
                        ) {
                            ContinueWatchingBar(
                                animeId = state.anime.id,
                                seasonNumber = availabilityCard?.let { cardSeasonNumber(state.anime, it) },
                                episodes = episodes,
                                onPlay = { onEpisodeClicked(it, false) },
                                modifier = Modifier.ignorePadding(offsetGridPaddingPx),
                                liveEpisodeId = castingEpisodeId,
                                livePositionMs = castingPositionMs,
                                liveDurationMs = castingDurationMs,
                            )
                        }
                    }

                    if (featureSwitches.seasonCard || state.airingTime > 0L || state.airDropDays.isNotEmpty()) {
                        item(
                            key = "episode_count",
                            contentType = "episode_count",
                            span = { GridItemSpan(maxLineSpan) },
                        ) {
                            val card = availabilityCard ?: Availability(totals = emptyList())
                            // The seasons the source itself exposes: what the strip's picker offers.
                            val seasonsOfSource = if (state.seasons.isNotEmpty()) {
                                state.seasons
                            } else {
                                state.siblingSeasons
                            }
                            val pickable = seasonsOfSource
                                .filter { it.seasonAnime.anime.seasonNumber > 0 }
                            val currentSeason = pickable.indexOfFirst { it.seasonAnime.anime.id == state.anime.id }
                            // The bar is the page's own fact, so it is drawn whenever the series has a next
                            // episode at all - from the parts, the series' own airing value or the tracker. It used
                            // to need a future airing time and a series the source had not marked completed, so a
                            // series the site calls «مكتملة» whose next episode still has a date from TMDB drew no
                            // bar at all: the date sat in a gold box and the countdown did not exist.
                            val nextAiringNow = nextAiringTarget(state, card)
                            val showAiring = showNextEpisodeAirTime && nextAiringNow != null
                            // What he picked in the guide, drawn here the same way the tracking
                            // sheet draws it: one source for the lines, two places they show. The
                            // picks also decide which tracker lines are drawn twice.
                            val guide = rememberGuidePartLines(
                                animeId = state.anime.id,
                                names = guideSourceNamesOf(state.trackItems),
                            )
                            // One clock for the card, its line and the season lines under it: built once at
                            // composition they sat an hour behind the bar while the strip was open.
                            val airingClock = rememberAiringClock()
                            // The store is watched, not read once: a season he links or removes while the page is open has
                            // to reach the box without a reload, the same way the picker's own list does.
                            val extraRevision by ExtraTrackLink.revision.collectAsState()
                            val linkedEntries = remember(state.anime.id, extraRevision) {
                                ExtraTrackLink.get(state.anime.id)
                            }
                            CompositionLocalProvider(LocalAiringClock provides airingClock) {
                                EpisodeAvailabilityCard(
                                    animeId = state.anime.id,
                                    availableEpisodes = availableEpisodesForCard(sourceEpisodeCount, card),
                                    totals = card.totals,
                                    note = if (card.needsSeason && card.totals.none { it.episodes > 0L }) {
                                        stringResource(AYMR.strings.episode_count_pick_season)
                                    } else {
                                        null
                                    },
                                    seasons = pickable.map { it.seasonAnime.anime.seasonNumber },
                                    currentSeason = currentSeason,
                                    onSeasonPick = { index ->
                                        pickable.getOrNull(index)?.let { onSeasonClicked(it.seasonAnime) }
                                    },
                                    guideLines = guide.asPartLines(),
                                    // The episode and its day read as one phrase instead of two pieces
                                    // joined by a dot: «الحلقة الجاية 31 · الأحد 27/12».
                                    nextEpisode = if (showAiring) nextEpisodeLine(state, card) else null,
                                    // The bar is the same fact the box carries, so it is behind the same switch:
                                    // with the next-episode setting off the page shows nothing here, as before.
                                    nextAiring = if (showAiring) nextAiringNow else null,
                                    nextEpisodeDay = if (showAiring) nextEpisodeCountdown(state, card) else null,
                                    // The bar already says the date and the count, so the box does not say it a second
                                    // time underneath it.
                                    scheduleLine = if (showAiring || state.airingTime > 0L) {
                                        null
                                    } else {
                                        trackerNextEpisodeLine(
                                            state = state,
                                            card = card,
                                            linkedName = state.trackItems
                                                .firstOrNull { it.track != null || it.extra != null }
                                                ?.tracker
                                                ?.name
                                                ?: TMDB_LINK_NAME.takeIf { TmdbLink.get(state.anime.id) != null },
                                        )
                                    },
                                    seasonLines = seasonLines(
                                        from = card,
                                        linked = linkedEntries,
                                        seriesSeasonNumber = state.anime.seasonNumber.toInt(),
                                        availableHere = availableEpisodesForCard(sourceEpisodeCount, card),
                                        nextAiringDay = if (state.airingTime > 0L) {
                                            formatAirDate(state.airingAtMillis)
                                        } else {
                                            null
                                        },
                                        today = remember { java.time.LocalDate.now().toString() },
                                        libraryMaxEpisode = state.episodes.maxOfOrNull { it.episode.episodeNumber },
                                    ),
                                    modifier = Modifier.ignorePadding(offsetGridPaddingPx),
                                )
                            }
                            SignedOutTrackerNotice(state.signedOutTrackers)
                        }
                    }

                    item(
                        key = EntryScreenItem.ITEM_HEADER,
                        contentType = EntryScreenItem.ITEM_HEADER,
                        span = { GridItemSpan(maxLineSpan) },
                    ) {
                        ItemHeader(
                            enabled = !isAnySelected,
                            itemCount = when (state.anime.fetchType) {
                                FetchType.Seasons -> seasons.size
                                FetchType.Episodes -> sourceEpisodeCount
                            },
                            missingItemsCount = 0,
                            onClick = onFilterClicked,
                            isManga = false,
                            fetchType = state.anime.fetchType,
                            modifier = Modifier.ignorePadding(offsetGridPaddingPx),
                        )
                    }

                    when (state.anime.fetchType) {
                        FetchType.Seasons -> {
                            sharedSeasons(
                                anime = state.anime,
                                seasons = seasons,
                                containerHeight = containerHeightPx - toolbarHeight,
                                onSeasonClicked = onSeasonClicked,
                                onSeasonLongClicked = onSeasonLongClicked,
                                onClickContinueWatching = onClickContinueWatching,
                                listItemModifier = Modifier.ignorePadding(offsetGridPaddingPx),
                            )
                        }

                        FetchType.Episodes -> {
                            sharedEpisodeItems(
                                anime = state.anime,
                                episodes = listItem,
                                isAnyEpisodeSelected = episodes.fastAny { it.selected },
                                showSummaries = state.showSummaries,
                                showPreviews = state.showPreviews,
                                asGrid = episodesAsGrid,
                                showEpisodeProgress = featureSwitches.episodeProgress,
                                castingEpisodeId = castingEpisodeId,
                                castingPositionMs = castingPositionMs,
                                castingDurationMs = castingDurationMs,
                                episodeSwipeStartAction = episodeSwipeStartAction,
                                episodeSwipeEndAction = episodeSwipeEndAction,
                                onEpisodeClicked = onEpisodeClicked,
                                onDownloadEpisode = onDownloadEpisode,
                                onEpisodeSelected = onEpisodeSelected,
                                onEpisodeSwipe = onEpisodeSwipe,
                                onRemoveMissingItems = {},
                                itemModifier = Modifier.ignorePadding(offsetGridPaddingPx),
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AnimeScreenLargeImpl(
    state: AnimeScreenModel.State.Success,
    snackbarHostState: SnackbarHostState,
    nextUpdate: Instant?,
    episodeSwipeStartAction: LibraryPreferences.EpisodeSwipeAction,
    episodeSwipeEndAction: LibraryPreferences.EpisodeSwipeAction,
    showNextEpisodeAirTime: Boolean,
    alwaysUseExternalPlayer: Boolean,
    navigateUp: () -> Unit,
    onEpisodeClicked: (Episode, Boolean) -> Unit,
    onPlayInternally: (Episode) -> Unit,
    onDownloadEpisode: ((List<EpisodeList.Item>, EpisodeDownloadAction) -> Unit)?,
    onAddToLibraryClicked: () -> Unit,
    onWebViewClicked: (() -> Unit)?,
    onWebViewLongClicked: (() -> Unit)?,
    onTrackingClicked: (() -> Unit)?,

    // For tags menu
    onTagSearch: (String) -> Unit,
    onCopyTagToClipboard: (tag: String) -> Unit,

    onFilterButtonClicked: () -> Unit,
    onRefresh: () -> Unit,
    onContinueWatching: () -> Unit,
    onSearch: (query: String, global: Boolean) -> Unit,

    // For cover dialog
    onCoverClicked: () -> Unit,

    // For top action menu
    onShareClicked: (() -> Unit)?,
    onDownloadActionClicked: ((DownloadAction) -> Unit)?,
    onClickCast: (() -> Unit)?,
    onEditCategoryClicked: (() -> Unit)?,
    onClearVideos: (() -> Unit)? = null,
    onEditIntervalClicked: (() -> Unit)?,
    onMigrateClicked: (() -> Unit)?,
    changeAnimeSkipIntro: (() -> Unit)?,
    onSettingsClicked: (() -> Unit)?,

    // For bottom action menu
    onMultiBookmarkClicked: (List<Episode>, bookmarked: Boolean) -> Unit,
    onMultiFillermarkClicked: (List<Episode>, fillermarked: Boolean) -> Unit,
    onMultiMarkAsSeenClicked: (List<Episode>, markAsSeen: Boolean) -> Unit,
    onMarkPreviousAsSeenClicked: (Episode) -> Unit,
    onMultiDeleteClicked: (List<Episode>) -> Unit,
    onCastEpisode: ((Episode) -> Unit)?,

    // For swipe actions
    onEpisodeSwipe: (EpisodeList.Item, LibraryPreferences.EpisodeSwipeAction) -> Unit,

    // Episode selection
    onEpisodeSelected: (EpisodeList.Item, Boolean, Boolean, Boolean) -> Unit,
    onAllEpisodeSelected: (Boolean) -> Unit,
    onInvertSelection: () -> Unit,

    // Season clicked
    onSeasonClicked: (SeasonAnime) -> Unit,
    onSeasonLongClicked: (SeasonAnime) -> Unit,
    onClickContinueWatching: ((SeasonAnime) -> Unit)?,

    // Related anime clicked
    onRelatedAnimeClicked: (Anime) -> Unit,
    onRelatedAnimeLongClicked: (Anime) -> Unit,
    relatedAnimeDisplayMode: LibraryDisplayMode,
) {
    val featureSwitches = rememberFeatureSwitches()
    val layoutDirection = LocalLayoutDirection.current
    val density = LocalDensity.current

    val seasons = remember(state) { state.processedSeasons }
    val episodes = remember(state) { state.processedEpisodes }
    // The gold strip and the count under it say how many episodes the entry has, so they count
    // every episode, never the ones a display filter left on screen.
    val sourceEpisodeCount = remember(state) { state.episodes.size }
    // «Missing N items» is gone for good: the gap rows are never drawn, on any series, whatever
    // the setting says. Nothing is deleted - those episodes never existed as rows.
    val listItem = remember(state) {
        state.episodeListItems.filterNot { it is EpisodeList.MissingCount }
    }
    // The pictures of the whole series start being made here, not when each row is scrolled to.
    EpisodeFrameWarm(state.anime, listItem, state.showPreviews)

    // Keyed on the list: remember with no keys kept the first composition's lambda, which captured
    // the first episodes list and reads no snapshot state, so the flag froze at false - Back then
    // popped the page instead of cancelling the selection.
    val isAnySelected by remember(episodes) {
        derivedStateOf {
            episodes.fastAny { it.selected }
        }
    }

    val insetPadding = WindowInsets.systemBars.only(WindowInsetsSides.Horizontal).asPaddingValues()
    var topBarHeight by remember { mutableIntStateOf(0) }
    val offsetGridPaddingPx = with(density) { GRID_PADDING.roundToPx() }
    val gridSize = remember(state.anime) { state.anime.seasonDisplayGridSize }
    val episodesAsGrid = featureSwitches.episodeGrid && state.anime.showEpisodesAsGrid()
    val episodeGridSize = remember(state.anime) { state.anime.episodeGridSize }

    // What the cast bar is showing, when it is this series: the episode row and the continue card
    // both read the TV's own second from here, so they never disagree with the bar.
    val castStatus by CastStatusHolder.state.collectAsState()
    val castingItem = CastController.castingItem()?.takeIf { it.animeId == state.anime.id }
    val castingEpisodeId = castingItem?.episodeId
    val castingPositionMs = castStatus?.positionMs ?: 0L
    val castingDurationMs = castStatus?.durationMs ?: 0L

    val itemListState = rememberLazyGridState()
    // The continue card and the availability strip name the same season, so it is worked out once
    // here for both: the season he linked in TMDB, otherwise the season the entry itself carries.
    val availabilityCard = if (featureSwitches.continueWatching || featureSwitches.seasonCard) {
        availability(state)
    } else {
        null
    }

    val hasFilters = remember(state) {
        when (state.anime.fetchType) {
            FetchType.Seasons -> state.anime.seasonsFiltered()
            FetchType.Episodes -> state.anime.episodesFiltered()
        }
    }

    BackHandler(onBack = {
        if (isAnySelected) {
            onAllEpisodeSelected(false)
        } else {
            navigateUp()
        }
    })

    BoxWithConstraints {
        val density = LocalDensity.current
        val containerHeightPx = with(density) { this@BoxWithConstraints.maxHeight.roundToPx() }
        Scaffold(
            topBar = {
                val selectedChapterCount = remember(episodes) {
                    episodes.count { it.selected }
                }
                EntryToolbar(
                    modifier = Modifier.onSizeChanged { topBarHeight = it.height },
                    title = state.anime.title,
                    hasFilters = hasFilters,
                    navigateUp = navigateUp,
                    onClickFilter = onFilterButtonClicked,
                    onClickShare = onShareClicked,
                    onClickDownload = onDownloadActionClicked,
                    onClickCast = onClickCast,
                    onClickEditCategory = onEditCategoryClicked,
                    onClickRefresh = onRefresh,
                    onClickMigrate = onMigrateClicked,
                    onCancelActionMode = { onAllEpisodeSelected(false) },
                    onClickSettings = onSettingsClicked,
                    changeAnimeSkipIntro = changeAnimeSkipIntro,
                    actionModeCounter = selectedChapterCount,
                    onSelectAll = { onAllEpisodeSelected(true) },
                    onInvertSelection = { onInvertSelection() },
                    titleAlphaProvider = { 1f },
                    backgroundAlphaProvider = { 1f },
                    isManga = false,
                )
            },
            bottomBar = {
                Column {
                    Box(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.BottomEnd,
                    ) {
                        val selectedEpisodes = remember(episodes) {
                            episodes.filter { it.selected }
                        }
                        SharedAnimeBottomActionMenu(
                            selected = selectedEpisodes,
                            onEpisodeClicked = onEpisodeClicked,
                            onPlayInternally = onPlayInternally,
                            onMultiBookmarkClicked = onMultiBookmarkClicked,
                            onMultiFillermarkClicked = onMultiFillermarkClicked,
                            onMultiMarkAsSeenClicked = onMultiMarkAsSeenClicked,
                            onMarkPreviousAsSeenClicked = onMarkPreviousAsSeenClicked,
                            onDownloadEpisode = onDownloadEpisode,
                            onMultiDeleteClicked = onMultiDeleteClicked,
                            onCastEpisode = onCastEpisode,
                            folderVideos = state.anime.isVideosFolder(),
                            fillFraction = 0.5f,
                            alwaysUseExternalPlayer = alwaysUseExternalPlayer,
                        )
                    }
                    // Full width even on the tablet layout: it is the edge of the screen, not a card.
                    CastBar(pinned = true)
                }
            },
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            floatingActionButton = {
                val isFABVisible = remember(episodes) {
                    episodes.fastAny { !it.episode.seen } && !isAnySelected
                }
                AnimatedVisibility(
                    visible = isFABVisible,
                    enter = fadeIn(),
                    exit = fadeOut(),
                ) {
                    ExtendedFloatingActionButton(
                        text = {
                            val isWatching = remember(state.episodes) {
                                state.episodes.fastAny { it.episode.seen }
                            }
                            Text(
                                text = stringResource(
                                    if (isWatching) MR.strings.action_resume else MR.strings.action_start,
                                ),
                            )
                        },
                        icon = { Icon(imageVector = Icons.Filled.PlayArrow, contentDescription = null) },
                        onClick = onContinueWatching,
                        expanded = itemListState.shouldExpandFAB(),
                    )
                }
            },
        ) { contentPadding ->
            PullRefresh(
                refreshing = state.isRefreshingData,
                onRefresh = onRefresh,
                enabled = !isAnySelected,
                indicatorPadding = PaddingValues(
                    start = insetPadding.calculateStartPadding(layoutDirection),
                    top = with(density) { topBarHeight.toDp() },
                    end = insetPadding.calculateEndPadding(layoutDirection),
                ),
            ) {
                TwoPanelBox(
                    modifier = Modifier.padding(
                        start = contentPadding.calculateStartPadding(layoutDirection),
                        end = contentPadding.calculateEndPadding(layoutDirection),
                    ),
                    startContent = {
                        Column(
                            modifier = Modifier
                                .verticalScroll(rememberScrollState())
                                .padding(bottom = contentPadding.calculateBottomPadding()),
                        ) {
                            AnimeInfoBox(
                                isTabletUi = true,
                                appBarPadding = contentPadding.calculateTopPadding(),
                                anime = state.anime,
                                sourceName = remember { state.source.getNameForAnimeInfo() },
                                isStubSource = remember { state.source is StubAnimeSource },
                                onCoverClick = onCoverClicked,
                                doSearch = onSearch,
                            )
                            AnimeActionRow(
                                animeTitle = state.anime.title,
                                favorite = state.anime.favorite,
                                trackingCount = state.trackingCount,
                                nextUpdate = nextUpdate,
                                isUserIntervalMode = state.anime.fetchInterval < 0,
                                onAddToLibraryClicked = onAddToLibraryClicked,
                                onWebViewClicked = onWebViewClicked,
                                onWebViewLongClicked = onWebViewLongClicked,
                                onTrackingClicked = onTrackingClicked,
                                onEditIntervalClicked = onEditIntervalClicked,
                                onEditCategory = onEditCategoryClicked,
                                onClearVideos = onClearVideos,
                            )
                            ExpandableAnimeDescription(
                                defaultExpandState = false,
                                description = state.anime.description,
                                // Deliberately no tags on this page: he removed them himself and
                                // said they are of no use to him. Do not restore them.
                                tagsProvider = { emptyList() },
                                onTagSearch = onTagSearch,
                                onCopyTagToClipboard = onCopyTagToClipboard,
                                relations = state.relatedAnime,
                                onRelatedClick = onRelatedAnimeClicked,
                                onRelatedLongClick = onRelatedAnimeLongClicked,
                                relatedDisplayMode = relatedAnimeDisplayMode,
                            )
                            if (featureSwitches.continueWatching) {
                                ContinueWatchingBar(
                                    animeId = state.anime.id,
                                    seasonNumber = availabilityCard?.let { cardSeasonNumber(state.anime, it) },
                                    episodes = episodes,
                                    onPlay = { onEpisodeClicked(it, false) },
                                    liveEpisodeId = castingEpisodeId,
                                    livePositionMs = castingPositionMs,
                                    liveDurationMs = castingDurationMs,
                                )
                            }
                            if (featureSwitches.seasonCard || state.airingTime > 0L || state.airDropDays.isNotEmpty()) {
                                // The card is null when both switches are off, and the strip is
                                // still drawn then for a next episode alone, so an empty card stands
                                // in rather than turning the availability back on behind his back.
                                val card = availabilityCard ?: Availability(totals = emptyList())
                                // The seasons the source itself exposes: what the strip's picker offers.
                                val seasonsOfSource = if (state.seasons.isNotEmpty()) {
                                    state.seasons
                                } else {
                                    state.siblingSeasons
                                }
                                val pickable = seasonsOfSource
                                    .filter { it.seasonAnime.anime.seasonNumber > 0 }
                                val currentSeason = pickable.indexOfFirst { it.seasonAnime.anime.id == state.anime.id }
                                // The same rule the page above follows: a next episode is a next episode, whatever
                                // the source calls the series' status.
                                val nextAiringNow = nextAiringTarget(state, card)
                                val showAiring = showNextEpisodeAirTime && nextAiringNow != null
                                val guide = rememberGuidePartLines(
                                    animeId = state.anime.id,
                                    names = guideSourceNamesOf(state.trackItems),
                                )
                                // One clock for the card, its line and the season lines under it: built once at
                                // composition they sat an hour behind the bar while the strip was open.
                                val airingClock = rememberAiringClock()
                                // The store is watched, not read once: a season he links or removes while the page is open has
                                // to reach the box without a reload, the same way the picker's own list does.
                                val extraRevision by ExtraTrackLink.revision.collectAsState()
                                val linkedEntries = remember(state.anime.id, extraRevision) {
                                    ExtraTrackLink.get(state.anime.id)
                                }
                                CompositionLocalProvider(LocalAiringClock provides airingClock) {
                                    EpisodeAvailabilityCard(
                                        animeId = state.anime.id,
                                        availableEpisodes = availableEpisodesForCard(sourceEpisodeCount, card),
                                        totals = card.totals,
                                        note = if (card.needsSeason && card.totals.none { it.episodes > 0L }) {
                                            stringResource(AYMR.strings.episode_count_pick_season)
                                        } else {
                                            null
                                        },
                                        seasons = pickable.map { it.seasonAnime.anime.seasonNumber },
                                        currentSeason = currentSeason,
                                        onSeasonPick = { index ->
                                            pickable.getOrNull(index)?.let { onSeasonClicked(it.seasonAnime) }
                                        },
                                        guideLines = guide.asPartLines(),
                                        nextEpisode = if (showAiring) nextEpisodeLine(state, card) else null,
                                        // The bar is the same fact the box carries, so it is behind the same switch:
                                        // with the next-episode setting off the page shows nothing here, as before.
                                        nextAiring = if (showAiring) nextAiringNow else null,
                                        nextEpisodeDay = if (showAiring) nextEpisodeCountdown(state, card) else null,
                                        scheduleLine = if (showAiring || state.airingTime > 0L) {
                                            null
                                        } else {
                                            trackerNextEpisodeLine(
                                                state = state,
                                                card = card,
                                                linkedName = state.trackItems
                                                    .firstOrNull { it.track != null || it.extra != null }
                                                    ?.tracker
                                                    ?.name
                                                    ?: TMDB_LINK_NAME.takeIf { TmdbLink.get(state.anime.id) != null },
                                            )
                                        },
                                        seasonLines = seasonLines(
                                            from = card,
                                            linked = linkedEntries,
                                            seriesSeasonNumber = state.anime.seasonNumber.toInt(),
                                            availableHere = availableEpisodesForCard(sourceEpisodeCount, card),
                                            nextAiringDay = if (state.airingTime > 0L) {
                                                formatAirDate(state.airingAtMillis)
                                            } else {
                                                null
                                            },
                                            today = remember { java.time.LocalDate.now().toString() },
                                            libraryMaxEpisode = state.episodes.maxOfOrNull { it.episode.episodeNumber },
                                        ),
                                    )
                                }
                                SignedOutTrackerNotice(state.signedOutTrackers)
                            }
                        }
                    },
                    endContent = {
                        FastScrollLazyVerticalGrid(
                            modifier = Modifier.fillMaxHeight(),
                            state = itemListState,
                            columns = if (state.anime.fetchType == FetchType.Episodes && episodesAsGrid) {
                                episodeGridColumns(episodeGridSize, LocalConfiguration.current.screenWidthDp)
                            } else if (gridSize == 0) {
                                GridCells.Adaptive(128.dp)
                            } else {
                                GridCells.Fixed(gridSize)
                            },
                            contentPadding = PaddingValues(
                                start = GRID_PADDING,
                                end = GRID_PADDING,
                                top = contentPadding.calculateTopPadding(),
                                bottom = contentPadding.calculateBottomPadding(),
                            ),
                        ) {
                            item(
                                key = EntryScreenItem.ITEM_HEADER,
                                contentType = EntryScreenItem.ITEM_HEADER,
                                span = { GridItemSpan(maxLineSpan) },
                            ) {
                                ItemHeader(
                                    enabled = !isAnySelected,
                                    itemCount = when (state.anime.fetchType) {
                                        FetchType.Seasons -> seasons.size
                                        FetchType.Episodes -> sourceEpisodeCount
                                    },
                                    missingItemsCount = 0,
                                    onClick = onFilterButtonClicked,
                                    isManga = false,
                                    fetchType = state.anime.fetchType,
                                    modifier = Modifier.ignorePadding(offsetGridPaddingPx),
                                )
                            }

                            when (state.anime.fetchType) {
                                FetchType.Seasons -> {
                                    sharedSeasons(
                                        anime = state.anime,
                                        seasons = seasons,
                                        containerHeight = containerHeightPx - topBarHeight,
                                        onSeasonClicked = onSeasonClicked,
                                        onSeasonLongClicked = onSeasonLongClicked,
                                        onClickContinueWatching = onClickContinueWatching,
                                        listItemModifier = Modifier.ignorePadding(offsetGridPaddingPx),
                                    )
                                }

                                FetchType.Episodes -> {
                                    sharedEpisodeItems(
                                        anime = state.anime,
                                        episodes = listItem,
                                        isAnyEpisodeSelected = episodes.fastAny { it.selected },
                                        showSummaries = state.showSummaries,
                                        showPreviews = state.showPreviews,
                                        asGrid = episodesAsGrid,
                                        showEpisodeProgress = featureSwitches.episodeProgress,
                                        castingEpisodeId = castingEpisodeId,
                                        castingPositionMs = castingPositionMs,
                                        castingDurationMs = castingDurationMs,
                                        episodeSwipeStartAction = episodeSwipeStartAction,
                                        episodeSwipeEndAction = episodeSwipeEndAction,
                                        onEpisodeClicked = onEpisodeClicked,
                                        onDownloadEpisode = onDownloadEpisode,
                                        onEpisodeSelected = onEpisodeSelected,
                                        onEpisodeSwipe = onEpisodeSwipe,
                                        onRemoveMissingItems = {},
                                        itemModifier = Modifier.ignorePadding(offsetGridPaddingPx),
                                    )
                                }
                            }
                        }
                    },
                )
            }
        }
    }
}

/**
 * What the availability card may compare against: the linked trackers' own totals, plus TMDB only
 * when he picked a TMDB title himself. Nothing here is matched from the title.
 */
private data class Availability(
    val totals: List<EpisodeTotal>,
    /** The season the TMDB total counts, when he picked one. */
    val tmdbSeason: Int? = null,
    /** Every season of the TMDB title he counts: one, several, or all of them. */
    val tmdbSeasonsPicked: Set<Int> = emptySet(),
    /** How many seasons TMDB states for the title he picked. */
    val tmdbSeasons: Int? = null,
    /** TMDB lists seasons for the title he picked, and he has not chosen one yet. */
    val needsSeason: Boolean = false,
    /** The air date TMDB states for each season number, as it writes it (yyyy-mm-dd). */
    val seasonAiring: Map<Int, String> = emptyMap(),
    /** Seasons that have not started yet: their number and the date TMDB gives. */
    val upcomingSeasons: List<Pair<Int, String>> = emptyList(),
    /** Episodes TMDB lists for each season number, and the names it gives them. */
    val seasonCounts: Map<Int, Int> = emptyMap(),
    val seasonNames: Map<Int, String> = emptyMap(),
    /** The next episode TMDB names for the title, and the date it gives it. */
    val nextEpisodeNumber: Int? = null,
    val nextEpisodeAirDate: String? = null,
    /** How many episodes of the season that is running now have aired, and when the next one does. */
    val runningSeason: Int? = null,
    val runningAired: Int = 0,
    val runningNextAirDate: String? = null,
    /** The seasons and their parts as AniList or MyAnimeList describes them. Empty when neither has them. */
    val parts: List<AnimeParts.Season> = emptyList(),
    /** True when the series was found by its name, so the parts may belong to another series. */
    val partsApproximate: Boolean = false,
    /** Some entries behind the parts could not be read: the lines are not the whole story. */
    val partsPartial: Boolean = false,
    /** The catalogue the parts came from, so a linked entry is compared with its own service. */
    val partsService: String? = null,
)

@Composable
private fun availability(state: AnimeScreenModel.State.Success): Availability {
    val revision by TmdbLink.revision.collectAsState()
    val fromTmdb by produceState<Availability?>(initialValue = null, state.anime.id, revision) {
        value = null
        val choice = TmdbLink.get(state.anime.id) ?: return@produceState
        val preferences = Injekt.get<TmdbPreferences>()
        if (!preferences.enabled().get()) return@produceState
        val key = TmdbClient.key(preferences.apiKey().get())
        if (key.isBlank()) return@produceState
        val title = TmdbClient.details(key, choice.kind, choice.id) ?: return@produceState
        // The season that started last is the one that may still be running, so it is the only one
        // asked about: how many of its episodes have aired, and when the next one does. One request,
        // and the seasons before it are finished by definition.
        val todayIso = java.time.LocalDate.now().toString()
        val running = title.seasonAiring.filterValues { it <= todayIso }.maxByOrNull { it.value }?.key
        val runningEpisodes = running?.let { TmdbClient.season(key, choice.id, it) }.orEmpty()
        val airedNow = runningEpisodes.count { !it.airDate.isNullOrBlank() && it.airDate <= todayIso }
        val nextAir = runningEpisodes.firstOrNull { !it.airDate.isNullOrBlank() && it.airDate > todayIso }?.airDate

        if (title.seasonCounts.isNotEmpty()) {
            // Every season he ticked counts, and only the ones that have started: a season whose
            // first episode is still ahead of him adds nothing to what is available.
            val picked = choice.seasons
            val started = picked.filter { season ->
                val airDate = title.seasonAiring[season]
                airDate == null || airDate <= todayIso
            }
            val counted = started.mapNotNull { season -> title.seasonCounts[season]?.takeIf { it > 0 } }
            val seasonEpisodes = counted.sum()
            value = when {
                // He linked the title but has not said which seasons he is counting: no denominator
                // until he does, rather than the whole series total standing in for one season.
                picked.isEmpty() -> Availability(
                    totals = emptyList(),
                    tmdbSeasons = title.seasonCounts.size,
                    needsSeason = true,
                )
                // Every season he picked is still ahead of him: he did pick, so the card must not
                // ask him to pick again - that is the same false «nothing is linked» in other words.
                // Nothing has aired, and the seasons stay on the card with their own days.
                started.isEmpty() -> Availability(
                    totals = emptyList(),
                    tmdbSeason = picked.minOrNull(),
                    tmdbSeasonsPicked = picked,
                    tmdbSeasons = title.seasonCounts.size,
                    seasonAiring = title.seasonAiring,
                    seasonCounts = title.seasonCounts,
                    seasonNames = title.seasonNames,
                )
                seasonEpisodes > 0 -> Availability(
                    totals = listOf(EpisodeTotal("TMDB", seasonEpisodes.toLong())),
                    tmdbSeason = picked.minOrNull(),
                    tmdbSeasonsPicked = picked,
                    tmdbSeasons = title.seasonCounts.size,
                    seasonAiring = title.seasonAiring,
                    seasonCounts = title.seasonCounts,
                    seasonNames = title.seasonNames,
                    runningSeason = running,
                    runningAired = airedNow,
                    runningNextAirDate = nextAir,
                )
                // The seasons he picked are not ones TMDB lists any more: no number rather than a
                // guess, and the card asks him to pick again instead of quietly disappearing.
                else -> Availability(
                    totals = emptyList(),
                    tmdbSeason = picked.minOrNull(),
                    tmdbSeasonsPicked = picked,
                    tmdbSeasons = title.seasonCounts.size,
                    needsSeason = true,
                )
            }
            return@produceState
        }

        // TMDB states no seasons at all: a film, or a series it has no season data for. The whole
        // title is the unit then, which is what it was before seasons existed.
        val episodes = title.episodes ?: return@produceState
        if (episodes <= 0) return@produceState
        value = Availability(
            totals = listOf(EpisodeTotal("TMDB", episodes.toLong())),
            nextEpisodeNumber = title.nextEpisodeNumber,
            nextEpisodeAirDate = title.nextEpisodeAirDate,
            tmdbSeasons = title.seasons,
            seasonAiring = title.seasonAiring,
            seasonCounts = title.seasonCounts,
            seasonNames = title.seasonNames,
            runningSeason = running,
            runningAired = airedNow,
            runningNextAirDate = nextAir,
        )
    }
    // The seasons and their parts come from the tracker that knows the series: AniList or
    // MyAnimeList when it is tracked there, AniList by its own name when it is only linked on TMDB.
    // Read apart from the TMDB answer, so a series neither tracker knows keeps the strip it has.
    val fromParts by produceState(initialValue = AnimeParts.Answer(emptyList()), state.anime.id, revision) {
        value = AnimeParts.Answer(emptyList())
        if (!Injekt.get<FeaturePreferences>().trackerParts().get()) return@produceState
        // Watched rather than read once: linking or unlinking a tracker while the page is open
        // changes which one the parts come from, and the lines follow it.
        Injekt.get<GetAnimeTracks>().subscribe(state.anime.id).collectLatest { tracks ->
            // Every linked service is asked at once under one deadline, and the fullest answer is
            // the one drawn: the mapping of tracker to service lives in AnimeParts alone.
            var answer = AnimeParts.answers(tracks, state.anime.title)
            // One second chance when the answer came back cut, the same rule the tracking sheet
            // follows: a partial answer is never cached, so nothing else would ask again.
            if (answer.partial) {
                delay(PARTIAL_RETRY_MS)
                val again = AnimeParts.answers(tracks, state.anime.title)
                if (!again.partial || again.seasons.size > answer.seasons.size) answer = again
            }
            value = answer
        }
    }

    // A season whose first episode has not aired is not part of what is available: counting it
    // against the source made the line read «٣٦ من ٤٨» for a series that has aired thirty six.
    val today = remember { java.time.LocalDate.now().toString() }
    val airing = fromTmdb?.seasonAiring.orEmpty()
    val upcoming = airing.entries
        .filter { it.value > today }
        .sortedBy { it.key }
        .map { it.key to it.value }
    val counted = state.trackItems.filter { item ->
        val season = item.extra?.season
        if (season == null) return@filter true
        val airDate = airing[season] ?: return@filter true
        airDate <= today
    }
    val fromTrackers = trackerTotals(counted)
    val tmdbAvailability = fromTmdb
    val fromTmdbTotals = if (tmdbAvailability?.tmdbSeason != null &&
        tmdbAvailability.tmdbSeason in upcoming.map { it.first }
    ) {
        emptyList()
    } else {
        fromTmdb?.totals.orEmpty()
    }
    // The season-scoped TMDB number leads when there is one: it is the one the season line counts.
    // A tracker's own total follows. One service counts once: the seasons he linked on it add up, so
    // the line counts the whole series instead of its first season alone.
    // TMDB's own number stays when parts are on screen: it is another source's count of the same
    // series, and dropping it left a TMDB-only link with no number in the box at all - the nameless
    // gold box beside the schedule line. Two services are two lines, as they are everywhere else.
    val ordered = when {
        fromParts.seasons.isNotEmpty() -> fromTmdbTotals + fromTrackers
        fromTmdb?.tmdbSeason != null -> fromTmdbTotals + fromTrackers
        else -> fromTrackers + fromTmdbTotals
    }
    val totals = ordered
        .groupBy { it.trackerName }
        .map { (name, ofService) -> EpisodeTotal(name, ofService.sumOf { it.episodes }) }
    return Availability(
        totals = totals,
        nextEpisodeNumber = fromTmdb?.nextEpisodeNumber,
        nextEpisodeAirDate = fromTmdb?.nextEpisodeAirDate,
        tmdbSeason = fromTmdb?.tmdbSeason,
        tmdbSeasonsPicked = fromTmdb?.tmdbSeasonsPicked.orEmpty(),
        tmdbSeasons = fromTmdb?.tmdbSeasons,
        needsSeason = fromTmdb?.needsSeason == true,
        seasonAiring = fromTmdb?.seasonAiring.orEmpty(),
        upcomingSeasons = upcoming,
        seasonCounts = fromTmdb?.seasonCounts.orEmpty(),
        seasonNames = fromTmdb?.seasonNames.orEmpty(),
        runningSeason = fromTmdb?.runningSeason,
        runningAired = fromTmdb?.runningAired ?: 0,
        runningNextAirDate = fromTmdb?.runningNextAirDate,
        parts = fromParts.seasons,
        partsApproximate = fromParts.approximate,
        partsPartial = fromParts.partial,
        partsService = fromParts.service,
    )
}

/**
 * One thin line per season, in the order they run: a season that has finished counts itself out of
 * itself («Season 1 — 24/24»), one that is running says how far it has got and when the next episode
 * lands («Season 2 — 12/24 · next ep 25/12»), and one that has not started names its episodes and its
 * date and counts towards no total («Season 3 — ep.12 (04/04/2027)»).
 *
 * The count on the left is what has been released, not what has been watched: TMDB states the air date
 * of every episode of the season that is still running, so that one is counted up to today, and every
 * season before it is finished and counts itself out of itself. A season with no total anywhere is
 * left out rather than printed with a made up denominator.
 */
@Composable
private fun seasonLines(
    from: Availability?,
    linked: List<ExtraTrackLink.Entry>,
    // The number the tracker uses for the season this page is about, which is what the line below
    // compares against. It used to be handed the picker's index into the seasons on this page -
    // 0-based, and not a season number - so the season he was looking at never matched its own line
    // (index 0 is not season 1, so it read complete) and a page whose index happened to equal
    // another season's number printed this series' count on that other season.
    seriesSeasonNumber: Int,
    availableHere: Int,
    nextAiringDay: String?,
    today: String,
    libraryMaxEpisode: Double?,
): List<PartLineText> {
    // The trackers that split a season into parts are the ones that know how many parts it has, so
    // their lines stand in place of the season lines: one line per part, and a season that has not
    // started yet is one line that says so.
    val parts = from?.parts.orEmpty()
    // A parts read that came back cut is said out loud here too. This page builds its own lines, and
    // when the chain answered nothing at all it fell through to the season lines and said nothing - so
    // a read that failed looked exactly like a series whose catalogue has no parts. partLines already
    // adds the note when there is a line to hang it on; this is the case where there is not.
    val cutNote = if (parts.isEmpty() && from?.partsPartial == true) {
        listOf(
            PartLineText(
                buildAnnotatedString {
                    withStyle(SpanStyle(color = InstinctColors.AvailabilityGoldDim)) {
                        append(stringResource(AYMR.strings.parts_partial))
                    }
                },
            ),
        )
    } else {
        emptyList()
    }
    if (parts.isNotEmpty()) {
        val lines = partLines(parts, from?.partsApproximate == true, libraryMaxEpisode, from?.partsPartial == true)
        // Every line the parts drew, with nothing taken out of them: the pick that used to suppress one
        // is a snapshot nothing refreshes, so the live line is the one drawn (see mergePartLines).
        // An entry he linked beside the row still draws: the chain is one service's answer, and a
        // season he added on another service is his own link, not part of that answer. Without this
        // his finished season and the Part 2 he added read as one link and one season.
        // Keyed on the service and the entry, not on the season number: a «… Part 2» the guide stores
        // as season 1 was filtered out by the chain's season 1 and never drawn, and an entry whose
        // number did not collide was drawn twice - once from the chain and once from the store. The
        // service has to be part of the key: MAL, Shikimori and Simkl all number their entries from
        // small integers, so an extra on one service matched a chain part on another and was dropped.
        val chainService = from?.partsService
        val covered = parts.flatMap { season -> season.parts.mapNotNull { it.remoteId } }.toSet()
        val extraLines = linked
            .filter { entry ->
                val sameService = chainService != null && AnimeParts.keyOf(entry.trackerId) == chainService
                !(sameService && entry.remoteId in covered)
            }
            .sortedBy { entry -> entry.season ?: Int.MAX_VALUE }
            .map { entry ->
                PartLineText(
                    AnnotatedString(
                        listOfNotNull(
                            stringResource(
                                AYMR.strings.upcoming_season_default_name,
                                entry.season.toString(),
                            ),
                            entry.title.takeIf { it.isNotBlank() },
                            entry.totalEpisodes.takeIf { it > 0L }
                                ?.let { episodesText(it.toInt()) }
                                ?: stringResource(AYMR.strings.parts_episodes_unknown),
                        ).joinToString(FACT_SEPARATOR),
                    ),
                    season = entry.season,
                    part = 1,
                    unknownCount = entry.totalEpisodes <= 0L,
                )
            }
        return lines + extraLines
    }
    val numbers = (from?.seasonAiring?.keys.orEmpty() + linked.mapNotNull { it.season })
        .toSortedSet()
    val drawn = numbers.mapNotNull { number ->
        val name = from?.seasonNames?.get(number)
            ?: stringResource(AYMR.strings.upcoming_season_default_name, number.toString())
        val total = from?.seasonCounts?.get(number)?.takeIf { it > 0 }
            ?: linked.firstOrNull { it.season == number }?.totalEpisodes?.toInt()?.takeIf { it > 0 }
        val airDate = from?.seasonAiring?.get(number)
        when {
            // Not started yet: its size and the day it starts, and it counts towards no total.
            airDate != null && airDate > today -> {
                val day = prettyDate(airDate) ?: return@mapNotNull null
                PartLineText(
                    if (total == null) {
                        AnnotatedString(stringResource(AYMR.strings.upcoming_season_line_no_count, name, day))
                    } else {
                        AnnotatedString(stringResource(AYMR.strings.upcoming_season_line, name, total, day))
                    },
                    season = number,
                    part = 1,
                )
            }
            // A linked entry whose catalogue states no count yet - a season linked before its first
            // episode aired - is still a line of its own. It drew nothing, so a link he had just made
            // was invisible on the page.
            total == null -> linked.firstOrNull { it.season == number }?.let { entry ->
                PartLineText(
                    AnnotatedString(
                        listOfNotNull(
                            name,
                            entry.title.takeIf { it.isNotBlank() },
                            stringResource(AYMR.strings.parts_episodes_unknown),
                        ).joinToString(FACT_SEPARATOR),
                    ),
                    season = number,
                    part = 1,
                    // The flag the merge reads: a gap in the count must never hide a pick that
                    // states one. Without it this line drew over the pick and «12 episodes» became
                    // «حلقات مش معروفة».
                    unknownCount = true,
                )
            }
            // The season that is running now: what has aired of it, and when the next episode lands.
            from?.runningSeason == number -> {
                val line = stringResource(
                    AYMR.strings.season_progress_line,
                    name,
                    from.runningAired.coerceIn(0, total),
                    total,
                )
                val next = from.runningNextAirDate?.let { prettyShortDate(it) } ?: nextAiringDay
                PartLineText(
                    if (next != null && from.runningAired < total) {
                        AnnotatedString(line + FACT_SEPARATOR + stringResource(AYMR.strings.season_next_ep, next))
                    } else {
                        AnnotatedString(line)
                    },
                    season = number,
                    part = 1,
                )
            }
            // Every season before the running one has finished: it counts itself out of itself.
            else -> {
                val have = if (number == seriesSeasonNumber) availableHere.coerceIn(0, total) else total
                PartLineText(
                    AnnotatedString(stringResource(AYMR.strings.season_progress_line, name, have, total)),
                    season = number,
                    part = 1,
                )
            }
        }
    }
    return drawn + cutNote
}

/**
 * One line per part of every season the tracker knows, in the shape he chose: «Season 2 — Part 1: 12
 * episodes», then the state of that part - «ep 2 of 12 · next ep Thu 31/12» while it runs, «starts
 * Thu 24/12» before it lands, and a dim «finished» once it is over. A season with nothing aired yet
 * is one line of its own.
 */

/** «2027-04-04» as «04/04/2027», or null when the text is not a date this can read. */
private fun prettyDate(isoDate: String): String? {
    val parts = isoDate.split('-')
    // A month and a year, which is all some catalogues state for a season that is not out yet: the
    // bar said the date was unknown while the line above it said «ينزل 04/2027».
    if (parts.size == 2) {
        val year = parts[0].toIntOrNull() ?: return null
        val month = parts[1].toIntOrNull() ?: return null
        if (year <= 0 || month !in 1..12) return null
        return isolateLtr("%02d/%04d".format(month, year))
    }
    if (parts.size != 3) return null
    val year = parts[0].toIntOrNull() ?: return null
    val month = parts[1].toIntOrNull() ?: return null
    val day = parts[2].toIntOrNull() ?: return null
    if (year <= 0 || month !in 1..12 || day !in 1..31) return null
    // Isolated: the three numbers are one left-to-right run, and without the isolate the slashes
    // are neutral and an Arabic paragraph draws the year first.
    return isolateLtr("%02d/%02d/%04d".format(day, month, year))
}

/**
 * A tracker this series is linked to whose account is not signed in. The strip and the tracker count
 * both leave such a link out, so without this line the link is simply invisible and nothing says why.
 */
@Composable
private fun SignedOutTrackerNotice(names: List<String>) {
    if (names.isEmpty()) return
    Text(
        text = stringResource(
            AYMR.strings.tracker_signed_out_notice,
            names.joinToString(", "),
        ),
        style = MaterialTheme.typography.labelSmall,
        color = InstinctColors.AvailabilityGold,
        modifier = Modifier.padding(horizontal = 18.dp, vertical = 2.dp),
    )
}

/**
 * The season the continue card names: the same one the strip shows, or none when nothing knows it.
 * The entry's own number is -1 when the source never set one, and that is not a season to print.
 */
private fun cardSeasonNumber(anime: Anime, card: Availability): Double? =
    card.tmdbSeason?.toDouble() ?: anime.seasonNumber.takeIf { it > 0 }

/** What the sentence calls a TMDB link: TMDB is a link, though it is not a tracker row. */
private const val TMDB_LINK_NAME = "TMDB"

/**
 * The season line of the card: the season the TMDB total counts when he picked one, otherwise the
 * entry's own season number, which comes from the source itself or from the season sync, otherwise
 * how many seasons TMDB states for a title he picked. Null when none is known, and then the card
 * draws no season line rather than inventing one.
 */
@Composable
private fun seasonLabel(anime: Anime, card: Availability): String? {
    // The seasons this series is tracked on: its own, and the ones he linked beside it on a service.
    // Two or more of them are one line of seasons - «(S1, S2, S3)» - instead of the single number,
    // so the strip says the whole series is counted and not its first season alone.
    val trackRevision by ExtraTrackLink.revision.collectAsState()
    val linkedSeasons = remember(anime.id, trackRevision) {
        ExtraTrackLink.get(anime.id).mapNotNull { it.season }
    }
    val ownSeason = anime.seasonNumber.takeIf { it > 0 }?.toInt()
    val tracked = (listOfNotNull(ownSeason) + linkedSeasons).distinct().sorted()
    if (tracked.size >= 2) {
        return tracked.joinToString(", ", prefix = "(", postfix = ")") { "S$it" }
    }

    // Several seasons of the TMDB title counted at once are named the same way the tracked ones are.
    if (card.tmdbSeasonsPicked.size >= 2) {
        return card.tmdbSeasonsPicked.sorted()
            .joinToString(", ", prefix = "(", postfix = ")") { "S$it" }
    }
    card.tmdbSeason?.let {
        return stringResource(AYMR.strings.episode_count_season, formatEpisodeNumber(it.toDouble()))
    }
    if (anime.seasonNumber > 0) {
        return stringResource(
            AYMR.strings.episode_count_season,
            formatEpisodeNumber(anime.seasonNumber),
        )
    }
    return card.tmdbSeasons
        ?.takeIf { it > 0 }
        ?.let { stringResource(AYMR.strings.tmdb_seasons_count, it.toString()) }
}

/**
 * How many episodes the card counts as available: what the source has, capped at the season it is
 * counting when a season is in play. The episodes of the earlier seasons belong to those seasons,
 * which are treated as already complete, so they are not counted against this one.
 */
private fun availableEpisodesForCard(available: Int, card: Availability): Int {
    if (card.tmdbSeason == null) return available
    val seasonTotal = card.totals.firstOrNull { it.episodes > 0L }?.episodes?.toInt() ?: return available
    return available.coerceAtMost(seasonTotal)
}

/**
 * The totals the linked trackers report, and nothing else: no estimate, no other source. Every entry
 * he linked is one number of its own here; the card adds the entries of one service together.
 */
private fun trackerTotals(items: List<AnimeTrackItem>): List<EpisodeTotal> = items.mapNotNull { item ->
    val track = item.track ?: return@mapNotNull null
    // A row with no total yet is still a link: an entry linked before its first episode aired states
    // zero episodes, and dropping it here left the box with no service name at all - a bar that said
    // nothing, which reads as nothing being linked.
    EpisodeTotal(item.tracker.name, track.totalEpisodes)
}

@Composable
private fun SharedAnimeBottomActionMenu(
    selected: List<EpisodeList.Item>,
    onEpisodeClicked: (Episode, Boolean) -> Unit,
    onPlayInternally: (Episode) -> Unit,
    onMultiBookmarkClicked: (List<Episode>, bookmarked: Boolean) -> Unit,
    onMultiFillermarkClicked: (List<Episode>, fillermarked: Boolean) -> Unit,
    onMultiMarkAsSeenClicked: (List<Episode>, markAsSeen: Boolean) -> Unit,
    onMarkPreviousAsSeenClicked: (Episode) -> Unit,
    onDownloadEpisode: ((List<EpisodeList.Item>, EpisodeDownloadAction) -> Unit)?,
    onMultiDeleteClicked: (List<Episode>) -> Unit,
    onCastEpisode: ((Episode) -> Unit)?,
    // True for the «Aniyomi videos» folder: its episodes are files, so delete is always offered.
    folderVideos: Boolean,
    fillFraction: Float,
    alwaysUseExternalPlayer: Boolean,
    modifier: Modifier = Modifier,
) {
    EntryBottomActionMenu(
        visible = selected.isNotEmpty(),
        modifier = modifier.fillMaxWidth(fillFraction),
        onBookmarkClicked = {
            onMultiBookmarkClicked.invoke(selected.fastMap { it.episode }, true)
        }.takeIf { selected.fastAny { !it.episode.bookmark } },
        onRemoveBookmarkClicked = {
            onMultiBookmarkClicked.invoke(selected.fastMap { it.episode }, false)
        }.takeIf { selected.fastAll { it.episode.bookmark } },
        onFillermarkClicked = {
            onMultiFillermarkClicked.invoke(selected.fastMap { it.episode }, true)
        }.takeIf { selected.fastAny { !it.episode.fillermark } },
        onRemoveFillermarkClicked = {
            onMultiFillermarkClicked.invoke(selected.fastMap { it.episode }, false)
        }.takeIf { selected.fastAll { it.episode.fillermark } },
        onMarkAsViewedClicked = {
            onMultiMarkAsSeenClicked(selected.fastMap { it.episode }, true)
        }.takeIf { selected.fastAny { !it.episode.seen } },
        onMarkAsUnviewedClicked = {
            onMultiMarkAsSeenClicked(selected.fastMap { it.episode }, false)
        }.takeIf { selected.fastAny { it.episode.seen || it.episode.lastSecondSeen > 0L } },
        onMarkPreviousAsViewedClicked = {
            onMarkPreviousAsSeenClicked(selected[0].episode)
        }.takeIf { selected.size == 1 },
        onDownloadClicked = {
            onDownloadEpisode!!(selected.toList(), EpisodeDownloadAction.START)
        }.takeIf {
            onDownloadEpisode != null && selected.fastAny { it.downloadState != AnimeDownload.State.DOWNLOADED }
        },
        onDeleteClicked = {
            onMultiDeleteClicked(selected.fastMap { it.episode })
        }.takeIf {
            folderVideos ||
                (onDownloadEpisode != null && selected.fastAny { it.downloadState == AnimeDownload.State.DOWNLOADED })
        },
        onCastClicked = {
            onCastEpisode?.invoke(selected.first().episode)
            Unit
        }.takeIf { onCastEpisode != null && selected.size == 1 },
        onExternalClicked = {
            onEpisodeClicked(selected.fastMap { it.episode }.first(), true)
        }.takeIf { !alwaysUseExternalPlayer && selected.size == 1 },
        // The internal button names its destination instead of going through the tap callback: that
        // one re-reads the preference, and the preference is what put this button here, so it always
        // answered «external» and the internal player was unreachable from this bar.
        onInternalClicked = {
            onPlayInternally(selected.fastMap { it.episode }.first())
        }.takeIf { alwaysUseExternalPlayer && selected.size == 1 },
        isManga = false,
    )
}

private fun LazyGridScope.sharedSeasons(
    anime: Anime,
    seasons: List<AnimeSeasonItem>,
    containerHeight: Int,
    onSeasonClicked: (SeasonAnime) -> Unit,
    onSeasonLongClicked: (SeasonAnime) -> Unit,
    onClickContinueWatching: ((SeasonAnime) -> Unit)?,
    listItemModifier: Modifier = Modifier,
) {
    items(
        items = seasons,
        key = { season -> season.seasonAnime.anime },
        span = { GridItemSpan(if (anime.seasonDisplayGridMode == SeasonDisplayMode.List) maxLineSpan else 1) },
    ) { item ->
        AnimeSeasonListItem(
            anime = anime,
            item = item,
            containerHeight = containerHeight,
            onSeasonClicked = onSeasonClicked,
            onSeasonLongClicked = onSeasonLongClicked,
            onClickContinueWatching = onClickContinueWatching,
            listItemModifier = listItemModifier,
        )
    }
}

/**
 * The description line under an episode's title.
 *
 * What the source sent wins. A source that sends none - which is every extension in practice, and
 * the videos folder whenever a download saved no details next to the video - still gets a filled
 * row with the episode's own name. The series' description is never used here: it is the same
 * three lines under every episode. Null only when descriptions are turned off, which is what puts
 * the row back into its single-line form.
 */
private fun episodeDescription(episode: Episode, show: Boolean, title: String): String? {
    if (!show) return null
    val summary = episode.summary?.takeIf { it.isNotBlank() }
    if (summary != null) return summary
    // The fallback is the episode's own name, and the default display mode already prints that name
    // as the row's title: every source without a summary printed it twice under itself. The grid
    // item guards the same thing with its own comparison.
    return episode.name.takeIf { it.isNotBlank() && it != title }
}

/**
 * The picture beside an episode.
 *
 * What the source sent wins - a video in the videos folder brings a frame of itself. A source that
 * sends none falls back to the series cover, so the list reads as a column of pictures instead of a
 * column of bare titles. Null only when thumbnails are turned off.
 */
@Composable
private fun rememberEpisodeThumbnail(episode: Episode, anime: Anime, show: Boolean): String? {
    if (!show) return null
    episode.previewUrl?.takeIf { it.isNotBlank() }?.let { return it }
    val cover = anime.thumbnailUrl?.takeIf { it.isNotBlank() }
    val context = LocalContext.current
    // A frame of the episode itself. The row asks for it the moment it is on screen, which puts it
    // in front of the rows below; until it is there the source's picture or the series cover stands
    // in, so the row is never blank and never a black rectangle. Every frame that lands moves the
    // version on, and the row looks again.
    val version by EpisodeFrameCache.version.collectAsState()
    val frame = remember(episode.id, version) { EpisodeFrameCache.cached(context, episode.id) }
    LaunchedEffect(episode.id, anime.id) {
        EpisodeFrameCache.request(context, anime, episode, priority = true)
    }
    return frame ?: cover
}

/**
 * Asks for the frames of the whole list as soon as the series page opens: the rows on the screen
 * were already asked for first, so the rest of the series is ready by the time he scrolls to it.
 */
@Composable
private fun EpisodeFrameWarm(anime: Anime, items: List<EpisodeList>, showPreviews: Boolean) {
    val context = LocalContext.current
    // The switch is in the key as well as inside warm(): turning the previews on has to start the
    // warming for a series that is already on screen, and its item count does not change.
    LaunchedEffect(anime.id, items.size, showPreviews) {
        if (!showPreviews) return@LaunchedEffect
        EpisodeFrameCache.warm(
            context,
            anime,
            items.filterIsInstance<EpisodeList.Item>().map { it.episode },
        )
    }
}

private fun LazyGridScope.sharedEpisodeItems(
    anime: Anime,
    episodes: List<EpisodeList>,
    isAnyEpisodeSelected: Boolean,
    showSummaries: Boolean,
    showPreviews: Boolean,
    asGrid: Boolean,
    showEpisodeProgress: Boolean,
    castingEpisodeId: Long?,
    castingPositionMs: Long,
    castingDurationMs: Long,
    episodeSwipeStartAction: LibraryPreferences.EpisodeSwipeAction,
    episodeSwipeEndAction: LibraryPreferences.EpisodeSwipeAction,
    onEpisodeClicked: (Episode, Boolean) -> Unit,
    onDownloadEpisode: ((List<EpisodeList.Item>, EpisodeDownloadAction) -> Unit)?,
    onEpisodeSelected: (EpisodeList.Item, Boolean, Boolean, Boolean) -> Unit,
    onEpisodeSwipe: (EpisodeList.Item, LibraryPreferences.EpisodeSwipeAction) -> Unit,
    onRemoveMissingItems: (Int) -> Unit,
    itemModifier: Modifier = Modifier,
) {
    items(
        items = episodes,
        key = { episodeItem ->
            when (episodeItem) {
                is EpisodeList.MissingCount -> "missing-count-${episodeItem.id}"
                is EpisodeList.Item -> "episode-${episodeItem.id}"
            }
        },
        contentType = { EntryScreenItem.ITEM },
        span = { if (asGrid) GridItemSpan(1) else GridItemSpan(maxLineSpan) },
    ) { episodeItem ->
        val haptic = LocalHapticFeedback.current

        when (episodeItem) {
            is EpisodeList.MissingCount -> {
                MissingItemCountListItem(
                    count = episodeItem.count,
                    onClick = { onRemoveMissingItems(episodeItem.count) },
                    modifier = itemModifier,
                )
            }
            is EpisodeList.Item -> {
                val title = if (anime.displayMode == Anime.EPISODE_DISPLAY_NUMBER) {
                    stringResource(
                        AYMR.strings.display_mode_episode,
                        formatEpisodeNumber(episodeItem.episode.episodeNumber),
                    )
                } else {
                    episodeItem.episode.name
                }
                val date = relativeDateTimeText(episodeItem.episode.dateUpload)
                val watchProgressFraction = when {
                    // The episode on the TV carries the TV's own position, so its line moves
                    // while it plays instead of waiting for a position to be saved.
                    episodeItem.episode.id == castingEpisodeId && castingDurationMs > 0L ->
                        (castingPositionMs.toFloat() / castingDurationMs).coerceIn(0f, 1f)
                    showEpisodeProgress -> {
                        val watchedSeconds = episodeItem.episode.lastSecondSeen
                        val totalSeconds = episodeItem.episode.totalSeconds
                        if (watchedSeconds > 0L && totalSeconds > 0L) {
                            (watchedSeconds.toFloat() / totalSeconds).coerceIn(0f, 1f)
                        } else {
                            null
                        }
                    }
                    else -> null
                }
                val watchProgress = when {
                    episodeItem.episode.id == castingEpisodeId && castingDurationMs > 0L ->
                        stringResource(
                            AYMR.strings.episode_progress,
                            formatTime(castingPositionMs),
                            formatTime(castingDurationMs),
                        )
                    !episodeItem.episode.seen && episodeItem.episode.lastSecondSeen > 0L ->
                        // Both are milliseconds, which is what formatTime takes and what the player
                        // writes; the casting line above is right for the same reason. Passing the
                        // seconds properties here divided by a thousand twice, so eighteen minutes
                        // into a twenty-four minute episode read "0:01 of 0:24".
                        stringResource(
                            AYMR.strings.episode_progress,
                            formatTime(episodeItem.episode.lastSecondSeen),
                            formatTime(episodeItem.episode.totalSeconds),
                        )
                    else -> null
                }
                if (asGrid) {
                    AnimeEpisodeGridItem(
                        title = title,
                        subtitle = episodeItem.episode.name.takeIf { it.isNotBlank() && it != title },
                        date = date,
                        watchProgressFraction = watchProgressFraction,
                        previewUrl = rememberEpisodeThumbnail(episodeItem.episode, anime, showPreviews),
                        seen = episodeItem.episode.seen,
                        bookmark = episodeItem.episode.bookmark,
                        fillermark = episodeItem.episode.fillermark,
                        selected = episodeItem.selected,
                        downloadIndicatorEnabled = !isAnyEpisodeSelected && !anime.isLocal(),
                        downloadStateProvider = { episodeItem.downloadState },
                        downloadProgressProvider = { episodeItem.downloadProgress },
                        downloadStats = episodeItem.downloadStats,
                        onLongClick = {
                            onEpisodeSelected(episodeItem, !episodeItem.selected, true, true)
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        },
                        onClick = {
                            onEpisodeItemClick(
                                episodeItem = episodeItem,
                                isAnyEpisodeSelected = isAnyEpisodeSelected,
                                onToggleSelection = {
                                    onEpisodeSelected(episodeItem, !episodeItem.selected, true, false)
                                },
                                onEpisodeClicked = onEpisodeClicked,
                            )
                        },
                        onDownloadClick = if (onDownloadEpisode != null) {
                            { onDownloadEpisode(listOf(episodeItem), it) }
                        } else {
                            null
                        },
                        modifier = itemModifier.padding(horizontal = 4.dp, vertical = 4.dp),
                    )
                    return@items
                }
                AnimeEpisodeListItem(
                    title = title,
                    date = date,
                    watchProgressFraction = watchProgressFraction,
                    watchProgress = watchProgress,
                    scanlator = episodeItem.episode.scanlator.takeIf { !it.isNullOrBlank() },
                    summary = episodeDescription(episodeItem.episode, showSummaries, title),
                    summaryIsFallback = episodeItem.episode.summary.isNullOrBlank(),
                    previewUrl = rememberEpisodeThumbnail(episodeItem.episode, anime, showPreviews),
                    seen = episodeItem.episode.seen,
                    bookmark = episodeItem.episode.bookmark,
                    fillermark = episodeItem.episode.fillermark,
                    selected = episodeItem.selected,
                    isAnyEpisodeSelected = isAnyEpisodeSelected,
                    downloadIndicatorEnabled = !isAnyEpisodeSelected && !anime.isLocal(),
                    downloadStateProvider = { episodeItem.downloadState },
                    downloadProgressProvider = { episodeItem.downloadProgress },
                    downloadStats = episodeItem.downloadStats,
                    episodeSwipeStartAction = episodeSwipeStartAction,
                    episodeSwipeEndAction = episodeSwipeEndAction,
                    onLongClick = {
                        onEpisodeSelected(episodeItem, !episodeItem.selected, true, true)
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    },
                    onClick = {
                        onEpisodeItemClick(
                            episodeItem = episodeItem,
                            isAnyEpisodeSelected = isAnyEpisodeSelected,
                            onToggleSelection = { onEpisodeSelected(episodeItem, !episodeItem.selected, true, false) },
                            onEpisodeClicked = onEpisodeClicked,
                        )
                    },
                    onDownloadClick = if (onDownloadEpisode != null) {
                        { onDownloadEpisode(listOf(episodeItem), it) }
                    } else {
                        null
                    },
                    onEpisodeSwipe = {
                        onEpisodeSwipe(episodeItem, it)
                    },
                    modifier = itemModifier,
                )
            }
        }
    }
}

private fun onEpisodeItemClick(
    episodeItem: EpisodeList.Item,
    isAnyEpisodeSelected: Boolean,
    onToggleSelection: (Boolean) -> Unit,
    onEpisodeClicked: (Episode, Boolean) -> Unit,
) {
    when {
        episodeItem.selected -> onToggleSelection(false)
        isAnyEpisodeSelected -> onToggleSelection(true)
        else -> onEpisodeClicked(episodeItem.episode, false)
    }
}

/**
 * The next episode, asked of every tracker he has linked to the series, for the red line.
 *
 * The line used to say «اتعرض يوم الاتنين» - the weekday the last episode landed on - which is a fact
 * about the episode that has already gone. This says the one he is waiting for: its number, the
 * weekday and the date, and how long is left, in days and hours.
 *
 * The answer is taken in the order the box itself draws: the part the seasons are already drawn from
 * comes first, so the line never mixes an episode number from one service with a date from another -
 * a part carries both, and it is the same service the box is showing. Then the series' own airing
 * value, then TMDB, which states a date without a chain. When none of them knows, the line says so
 * rather than going back to what already aired.
 */
@Composable
private fun trackerNextEpisodeLine(
    state: AnimeScreenModel.State.Success,
    card: Availability,
    /** The name of a service this series is linked on, so a link with no date is not read as no link. */
    linkedName: String? = null,
): String {
    // 1. the drawn part: the same service the seasons under this box are drawn from.
    val part = card.parts
        .flatMap { season -> season.parts }
        .filter { part -> part.nextAirDate != null && !isPastDay(part.nextAirDate) }
        .minByOrNull { part -> part.nextAirDate.orEmpty() }
    if (part != null) {
        val day = part.nextAirDate.orEmpty()
        // The same rule the bar uses: the part's moment is taken only when it names the day the part
        // states and is near enough to be a next episode. With the air-time switch off the bar is not
        // drawn and this line is the only thing on the page, so a broken moment printed 2106 here.
        val moment = part.nextAirMillis
            ?.takeIf { nextEpisodeIsPlausible(it) && momentAgreesWithDay(it, parseDay(day)) }
        val millis = moment ?: dateOnlyMillis(day)
        if (millis != null) {
            val count = if (moment != null) {
                waitText(AiringTarget(moment, dateOnly = false))
            } else {
                waitText(AiringTarget(millis, dateOnly = true))
            }
            return nextEpisodePhrase(part.nextEpisode?.toDouble(), formatAirDate(millis), count)
        }
        return nextEpisodePhrase(part.nextEpisode?.toDouble(), day, null)
    }

    // 2. the series' own value, which is the moment when it has one - and only when that moment is near
    // enough to be a next episode at all and has not already gone by. Both questions are the bar's own:
    // asking only the first named an episode that had aired, with no countdown under it.
    if (state.airingAtMillis > 0L &&
        nextEpisodeIsPlausible(state.airingAtMillis) &&
        airingStillAhead(state.airingAtMillis, state.nextAiringDateOnly)
    ) {
        return nextEpisodePhrase(
            number = state.airingEpisodeNumber.takeIf { it > 0f }?.toDouble(),
            day = formatAirDate(state.airingAtMillis),
            count = waitText(AiringTarget(state.airingAtMillis, state.nextAiringDateOnly)),
        )
    }

    // 3. TMDB, a day and nothing more.
    val tmdbDate = card.nextEpisodeAirDate?.takeIf { it.isNotBlank() }
        ?: card.runningNextAirDate?.takeIf { it.isNotBlank() }
    val tmdbMillis = tmdbDate?.let { dateOnlyMillis(it) }
    if (tmdbMillis != null) {
        return nextEpisodePhrase(
            number = card.nextEpisodeNumber?.toDouble(),
            day = formatAirDate(tmdbMillis),
            count = waitText(AiringTarget(tmdbMillis, dateOnly = true)),
        )
    }
    if (tmdbDate != null) {
        return nextEpisodePhrase(card.nextEpisodeNumber?.toDouble(), tmdbDate, null)
    }

    // 4. a part that has not started yet: its first day is the only date there is, and a season
    // linked in advance has exactly that and nothing else.
    // Only a television part: a film or an OVA has a release day of its own, and printing it here
    // named it as the series' next episode.
    val starting = card.parts
        .flatMap { season -> season.parts }
        .filter { part -> part.kind in TV_KINDS }
        .filter { part -> part.startDate != null && !isPastDay(part.startDate) }
        .minByOrNull { part -> part.startDate.orEmpty() }
    starting?.startDate?.let { day ->
        val label = prettyDate(day) ?: day
        val countdown = timeLeft(day, starting?.nextAirMillis)
        return if (countdown != null) {
            stringResource(AYMR.strings.parts_lands, label) + FACT_SEPARATOR + countdown
        } else {
            stringResource(AYMR.strings.parts_lands, label)
        }
    }

    // No date at all: a service that is linked and knows no date is a different fact from nothing
    // being linked, and saying the second when the first is true is what made a link he had just made
    // look as though it had never happened.
    return linkedName?.let { stringResource(AYMR.strings.next_episode_linked_no_date, it) }
        ?: stringResource(AYMR.strings.next_episode_unknown)
}

/** The number, the day and what is left, as one phrase with the dot that belongs to each fact. */
@Composable
private fun nextEpisodePhrase(number: Double?, day: String, count: String?): String {
    val head = if (number != null) {
        stringResource(AYMR.strings.next_episode_line, formatEpisodeNumber(number), day)
    } else {
        day
    }
    return if (count != null) head + FACT_SEPARATOR + count else head
}

/**
 * The next episode as one line: its number and the day it lands, or whichever of the two is known.
 * The two used to be separate pieces joined by a dot, which read as «الحلقة 31 · 27 الأحد» - a
 * number, then a day with no word saying which day it is.
 */
@Composable
private fun nextEpisodeLine(
    state: AnimeScreenModel.State.Success,
    card: Availability? = null,
): String? {
    val number = state.airingEpisodeNumber.takeIf { it > 0f }?.let { formatEpisodeNumber(it) }
        ?: card?.nextEpisodeNumber?.takeIf { it > 0 }?.let { formatEpisodeNumber(it.toDouble()) }
    val day = resolveNextAiring(state, card).first
    val head = when {
        number != null && day != null -> stringResource(AYMR.strings.next_episode_line, number, day)
        number != null -> stringResource(AYMR.strings.display_mode_episode, number)
        else -> day
    } ?: return null
    // The time of day sits beside the day it belongs to, not at the far end of the line: the countdown
    // comes after it as its own fact, handed to the card's free line by [nextEpisodeCountdown].
    val time = airTimeText(state)
    // The dot rides on the fact in front of it, so a wrapped line never starts with it.
    return if (time != null) head + FACT_SEPARATOR + time else head
}

/**
 * The countdown for the card's free line, from the same target the season lines count to.
 *
 * A date-only airing is counted too, in whole days: an episode whose day he knows is still an episode he
 * is waiting for, and a line that said nothing read as though nothing was coming.
 */
@Composable
private fun nextEpisodeCountdown(
    state: AnimeScreenModel.State.Success,
    card: Availability? = null,
): String? = resolveNextAiring(state, card).second

/**
 * The moment the next episode lands, in the same order the gold box resolves it, for the red line beside
 * the site name: the drawn part the seasons come from, then the series' own airing value, then TMDB.
 *
 * The order is the box's, not a second opinion: the line and the box sit on one screen, and two answers
 * about one episode is the complaint this whole block of work started from. A moment that has already
 * gone by is not a next episode, so it falls through to the next source instead of being drawn as one.
 */
private fun nextAiringTarget(
    state: AnimeScreenModel.State.Success,
    card: Availability?,
    nowMs: Long = System.currentTimeMillis(),
): AiringTarget? {
    val part = card?.parts
        ?.flatMap { season -> season.parts }
        ?.filter { part -> part.nextAirDate != null && !isPastDay(part.nextAirDate) }
        ?.minByOrNull { part -> part.nextAirDate.orEmpty() }
    // A part's moment is used only when it names the day the part itself states and is near enough to be
    // a next episode. His page counted to 7 February 2106 under a box that said 10 January, and the two
    // came from one part whose moment was a broken value, so the day wins when they disagree.
    val partDay = part?.nextAirDate?.let { parseDay(it) }
    part?.nextAirMillis
        ?.takeIf { it > nowMs && nextEpisodeIsPlausible(it, nowMs) && momentAgreesWithDay(it, partDay) }
        ?.let { return AiringTarget(it, dateOnly = false) }
    part?.nextAirDate?.let { dateOnlyMillis(it) }?.let { return AiringTarget(it, dateOnly = true) }
    // A moment that has already gone by is not a next episode here either, and these two branches
    // used to return one: the bar draws nothing for a past target, while the page had already
    // suppressed the gold box's own date line on the strength of it, so a finished series whose only
    // next-episode fact was a past date lost its date from both places.
    if (state.airingAtMillis > 0L &&
        nextEpisodeIsPlausible(state.airingAtMillis, nowMs) &&
        airingStillAhead(state.airingAtMillis, state.nextAiringDateOnly, nowMs)
    ) {
        return AiringTarget(state.airingAtMillis, state.nextAiringDateOnly)
    }
    card?.nextEpisodeAirDate
        ?.takeIf { it.isNotBlank() && !isPastDay(it) }
        ?.let { dateOnlyMillis(it) }
        ?.let { return AiringTarget(it, dateOnly = true) }
    return null
}

/**
 * Whether an airing moment is still ahead: a timed one has not passed, and a date-only one is not an
 * earlier day. The bar's own text makes the same two decisions, so a target this refuses is one the
 * bar would have drawn nothing for.
 */
private fun airingStillAhead(
    atMillis: Long,
    dateOnly: Boolean,
    nowMs: Long = System.currentTimeMillis(),
): Boolean {
    if (!dateOnly) return atMillis > nowMs
    val zone = java.time.ZoneId.systemDefault()
    val airingDay = java.time.Instant.ofEpochMilli(atMillis).atZone(zone).toLocalDate()
    val today = java.time.Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    return !airingDay.isBefore(today)
}

/**
 * The next episode's day and its countdown, resolved once and from the same step of one order, so the
 * card can never print a day from one source and a count from another.
 *
 * The part the line under the card draws decides: when it carries a moment both surfaces count to that
 * moment - a Shikimori series has its moment only there, and a split cour's half carries its own - and
 * when it carries only a day both surfaces count days. Only a card with no drawn part at all falls back
 * to the series' own airing value, then to the TMDB date.
 */
@Composable
private fun resolveNextAiring(
    state: AnimeScreenModel.State.Success,
    card: Availability?,
): Pair<String?, String?> {
    // One reading of the clock, used for both questions asked of the series' own value below:
    // plausibility and "still ahead" must not be judged a moment apart.
    val nowMs = System.currentTimeMillis()
    // 1. the airing part the season lines draw.
    val part = card?.parts
        ?.flatMap { season -> season.parts }
        ?.filter { part -> part.nextAirDate != null && !isPastDay(part.nextAirDate) }
        ?.minByOrNull { part -> part.nextAirDate.orEmpty() }
    // The same rule as the bar: a moment that is not the day the part states, or that is years away, is
    // a broken value, and the day below it is the answer.
    val partMillis = part?.nextAirMillis
        ?.takeIf {
            nextEpisodeIsPlausible(it) && momentAgreesWithDay(it, part?.nextAirDate?.let { day -> parseDay(day) })
        }
    if (partMillis != null) {
        // The card's own date form - day of the month and weekday - and it is available here because the
        // part carries the moment: the line under the card prints the shorter form, the two must not
        // print different numbers.
        val count = waitText(AiringTarget(partMillis, dateOnly = false))
        // A moment that cannot produce a count falls through rather than masking a live one below it:
        // that is exactly what a wrong unit did, and it left the card with a day and no count at all.
        if (count != null) return formatAirDate(partMillis) to count
    }
    // A drawn part with a day and no moment: the card says exactly what the line under it says, day-only,
    // even when the series' own value has a moment. A number the two surfaces agree on beats a more
    // precise one they disagree about - that disagreement is the complaint this whole item is about.
    val partDayMillis = part?.nextAirDate?.let { dateOnlyMillis(it) }
    if (partDayMillis != null) {
        return formatAirDate(partDayMillis) to waitText(AiringTarget(partDayMillis, dateOnly = true))
    }
    // 2. the series' own value, which is the moment when it has one - and only when that moment is near
    // enough to be a next episode at all.
    // The bar's own reader asks two questions of this value, plausibility and whether the moment is
    // still ahead. Asking only the first here drew a next-episode date on the card for an episode
    // that had already aired, with no countdown beside the site name to match it.
    if (state.airingAtMillis > 0L &&
        nextEpisodeIsPlausible(state.airingAtMillis, nowMs) &&
        airingStillAhead(state.airingAtMillis, state.nextAiringDateOnly, nowMs)
    ) {
        return formatAirDate(state.airingAtMillis) to
            waitText(AiringTarget(state.airingAtMillis, state.nextAiringDateOnly))
    }
    // 3. TMDB, a day and nothing more.
    val tmdbDate = card?.nextEpisodeAirDate?.takeIf { it.isNotBlank() }
    val tmdbMillis = tmdbDate?.let { dateOnlyMillis(it) }
    return when {
        tmdbMillis != null -> formatAirDate(tmdbMillis) to waitText(AiringTarget(tmdbMillis, dateOnly = true))
        tmdbDate != null -> tmdbDate to null
        else -> null to null
    }
}

/** The date TMDB writes, as the moment that day begins, so a countdown can be counted from it. */
private fun dateOnlyMillis(date: String): Long? = runCatching {
    java.time.LocalDate.parse(date)
        .atStartOfDay(java.time.ZoneId.systemDefault())
        .toInstant()
        .toEpochMilli()
}.getOrNull()

/**
 * The time of day the next episode lands, for the card's free line, when the source stated a time.
 *
 * A date-only airing has no time to show - inventing midnight would be worse than saying nothing - and
 * that is the same flag that decides whether the countdown runs from a moment or from the start of a
 * day. Numeric only, so there is no word here that could disagree with a count.
 */
private fun airTimeText(state: AnimeScreenModel.State.Success): String? =
    state.airingAtMillis
        .takeIf { it > 0L && !state.nextAiringDateOnly }
        ?.let { millis ->
            java.time.Instant.ofEpochMilli(millis)
                .atZone(java.time.ZoneId.systemDefault())
                .format(
                    java.time.format.DateTimeFormatter.ofPattern(
                        "HH:mm",
                        AppLocale.current(),
                    ),
                )
        }

/**
 * The air date the way he asked for it: the day of the month and the weekday, «26 السبت», because
 * the month and the year are noise for an episode landing this month. A date in another month or
 * another year keeps that part so it cannot be misread.
 */
@Composable
private fun formatAirDate(milliseconds: Long): String = nextAirDateText(milliseconds)

/** A position or a length as hours, minutes and seconds; every caller passes milliseconds. */
private fun formatTime(milliseconds: Long): String {
    // At one hour exactly the hour field is used: "> 3600000" left a one-hour episode reading
    // "60:00", which is a length no player shows.
    return if (milliseconds >= 3600000L) {
        String.format(
            "%d:%02d:%02d",
            TimeUnit.MILLISECONDS.toHours(milliseconds),
            TimeUnit.MILLISECONDS.toMinutes(milliseconds) -
                TimeUnit.HOURS.toMinutes(TimeUnit.MILLISECONDS.toHours(milliseconds)),
            TimeUnit.MILLISECONDS.toSeconds(milliseconds) -
                TimeUnit.MINUTES.toSeconds(TimeUnit.MILLISECONDS.toMinutes(milliseconds)),
        )
    } else {
        String.format(
            "%d:%02d",
            TimeUnit.MILLISECONDS.toMinutes(milliseconds),
            TimeUnit.MILLISECONDS.toSeconds(milliseconds) -
                TimeUnit.MINUTES.toSeconds(TimeUnit.MILLISECONDS.toMinutes(milliseconds)),
        )
    }
}

private val GRID_PADDING = 14.dp
private fun Modifier.ignorePadding(gridPadding: Int) = layout { measurable, constraints ->
    val looseConstraints = constraints.offset(gridPadding * 2, 0)
    val placeable = measurable.measure(looseConstraints)
    layout(placeable.width, placeable.height) {
        placeable.placeRelative(0, 0)
    }
}

/** An episode card never gets narrower than this, however many a row is asked to hold. */
private const val MIN_EPISODE_CELL_WIDTH = 150

/**
 * The columns of the episode grid. Zero means as many as fit, which the adaptive grid already
 * guarantees; a count is capped by the width so a card is never squeezed below a readable size.
 */
private fun episodeGridColumns(count: Int, screenWidthDp: Int): GridCells {
    if (count <= 0) return GridCells.Adaptive(MIN_EPISODE_CELL_WIDTH.dp)
    val fit = (screenWidthDp / MIN_EPISODE_CELL_WIDTH).coerceAtLeast(1)
    return GridCells.Fixed(count.coerceAtMost(fit))
}
