package eu.kanade.presentation.library.anime

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import eu.kanade.core.preference.PreferenceMutableState
import eu.kanade.presentation.library.components.LibraryTabs
import eu.kanade.tachiyomi.data.library.anime.AnimeLibraryUpdateJob
import eu.kanade.tachiyomi.ui.library.anime.AnimeLibraryItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.library.anime.LibraryAnime
import tachiyomi.domain.library.model.LibraryDisplayMode
import tachiyomi.presentation.core.components.material.PullRefresh
import kotlin.time.Duration.Companion.seconds

@Composable
fun AnimeLibraryContent(
    categories: List<Category>,
    searchQuery: String?,
    selection: List<LibraryAnime>,
    contentPadding: PaddingValues,
    currentPage: () -> Int,
    hasActiveFilters: Boolean,
    showPageTabs: Boolean,
    onChangeCurrentPage: (Int) -> Unit,
    onAnimeClicked: (Long) -> Unit,
    onContinueWatchingClicked: ((LibraryAnime) -> Unit)?,
    onContinueWatchingItemClicked: (ContinueWatchingItem) -> Unit,
    onContinueWatchingCast: (ContinueWatchingItem) -> Unit,
    onToggleSelectionById: (Long) -> Unit,
    onToggleSelection: (LibraryAnime) -> Unit,
    onToggleRangeSelection: (LibraryAnime) -> Unit,
    onRefresh: (Category?) -> Boolean,
    onGlobalSearchClicked: () -> Unit,
    getNumberOfAnimeForCategory: (Category) -> Int?,
    getDisplayMode: (Int) -> PreferenceMutableState<LibraryDisplayMode>,
    getColumnsForOrientation: (Boolean) -> PreferenceMutableState<Int>,
    getAnimeLibraryForPage: (Int) -> List<AnimeLibraryItem>,
) {
    Column(
        modifier = Modifier.padding(
            top = contentPadding.calculateTopPadding(),
            start = contentPadding.calculateStartPadding(LocalLayoutDirection.current),
            end = contentPadding.calculateEndPadding(LocalLayoutDirection.current),
        ),
    ) {
        val coercedCurrentPage = remember { currentPage().coerceAtMost(categories.lastIndex) }
        val pagerState = rememberPagerState(coercedCurrentPage) { categories.size }

        val scope = rememberCoroutineScope()
        val context = LocalContext.current
        var isRefreshing by remember(pagerState.currentPage) { mutableStateOf(false) }

        if (showPageTabs && categories.size > 1) {
            LaunchedEffect(categories) {
                if (categories.size <= pagerState.currentPage) {
                    pagerState.scrollToPage(categories.size - 1)
                }
            }
            LibraryTabs(
                categories = categories,
                pagerState = pagerState,
                getNumberOfItemsForCategory = getNumberOfAnimeForCategory,
            ) { scope.launch { pagerState.animateScrollToPage(it) } }
        }

        val notSelectionMode = selection.isEmpty()
        val onClickAnime = { anime: LibraryAnime ->
            if (notSelectionMode) {
                onAnimeClicked(anime.anime.id)
            } else {
                onToggleSelection(anime)
            }
        }

        ContinueWatchingRow(
            onClick = { item ->
                if (notSelectionMode) {
                    // The card names an episode, so the card opens that episode. The poster's own
                    // button picked one from his filters and sort, which could be a different
                    // episode from the one this card was showing.
                    onContinueWatchingItemClicked(item)
                } else {
                    // One screen, one behaviour for a tap in selection mode: a card selects its
                    // series, the same as a poster does.
                    onToggleSelectionById(item.animeId)
                }
            },
            // The card's own menu: the series page, without opening the episode first.
            onOpenSeries = { item -> onAnimeClicked(item.animeId) },
            onCast = onContinueWatchingCast,
        )

        PullRefresh(
            refreshing = isRefreshing,
            onRefresh = {
                val started = onRefresh(categories[currentPage()])
                if (!started) return@PullRefresh
                scope.launch {
                    isRefreshing = true
                    // Tied to the job, not to a timer: the spinner stays while the update it started
                    // is still running, so the list is never left looking unchanged while the work
                    // is still going on behind it.
                    withContext(Dispatchers.IO) {
                        var waited = 0L
                        var seenRunning = false
                        // startNow only enqueues the work: it is ENQUEUED for a moment before it is
                        // RUNNING, so the spinner follows the queue until the run is picked up.
                        while (waited < REFRESH_WAIT_LIMIT_MS) {
                            if (AnimeLibraryUpdateJob.isRunning(context)) {
                                seenRunning = true
                            } else if (seenRunning || !AnimeLibraryUpdateJob.isManualPending(context)) {
                                break
                            }
                            delay(REFRESH_POLL_MS)
                            waited += REFRESH_POLL_MS
                        }
                    }
                    isRefreshing = false
                }
            },
            enabled = notSelectionMode,
        ) {
            AnimeLibraryPager(
                state = pagerState,
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(bottom = contentPadding.calculateBottomPadding()),
                hasActiveFilters = hasActiveFilters,
                selectedAnime = selection,
                searchQuery = searchQuery,
                onGlobalSearchClicked = onGlobalSearchClicked,
                getDisplayMode = getDisplayMode,
                getColumnsForOrientation = getColumnsForOrientation,
                getLibraryForPage = getAnimeLibraryForPage,
                onClickAnime = onClickAnime,
                onLongClickAnime = onToggleRangeSelection,
                onClickContinueWatching = onContinueWatchingClicked,
            )
        }

        LaunchedEffect(pagerState.currentPage) {
            onChangeCurrentPage(pagerState.currentPage)
        }
    }
}

/** How long the pull-to-refresh spinner is allowed to follow the job before giving up on it. */
private const val REFRESH_WAIT_LIMIT_MS = 10 * 60 * 1000L
private const val REFRESH_POLL_MS = 500L
