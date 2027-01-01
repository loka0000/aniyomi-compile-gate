package eu.kanade.presentation.entries.anime

import android.app.Application
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.NavigateNext
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Input
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.SystemUpdateAlt
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.core.model.ScreenModel
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import cafe.adriel.voyager.core.screen.Screen
import eu.kanade.presentation.components.TabbedDialogPaddings
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.anime.VideoRowLabel
import eu.kanade.tachiyomi.data.download.anime.VideoSizeResolver
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.ui.player.controls.components.VisibilityScope
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.HosterState
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.QualitySheetHosterContent
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.QualitySheetVideoContent
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.getChangedAt
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.inSavedOrder
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.mergedOrder
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.moved
import eu.kanade.tachiyomi.ui.player.loader.EpisodeLoader
import eu.kanade.tachiyomi.ui.player.loader.HosterLoader
import eu.kanade.tachiyomi.ui.player.settings.OrderNetwork
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.ui.player.settings.Visibility
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import logcat.LogPriority
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.feature.service.FeaturePreferences
import tachiyomi.domain.items.episode.interactor.GetEpisode
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.LoadingScreen
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException

class EpisodeOptionsDialogScreen(
    private val episodeTitle: String,
    private val episodeId: Long,
    private val animeId: Long,
    private val sourceId: Long,
) : Screen {

    @Composable
    override fun Content() {
        val sm = rememberScreenModel {
            EpisodeOptionsDialogScreenModel(
                episodeId = episodeId,
                animeId = animeId,
                sourceId = sourceId,
            )
        }

        val episode by sm.episode.collectAsState()
        val anime by sm.anime.collectAsState()
        val hosterState by sm.hosterState.collectAsState()
        val hosterExpandedList by sm.hosterExpandedList.collectAsState()
        val selectedHosterVideoIndex by sm.selectedHosterVideoIndex.collectAsState()
        val currentVideo by sm.currentVideo.collectAsState()
        val downloadVideo by sm.downloadVideo.collectAsState()
        val showAllQualities by sm.showAllQualities.collectAsState()
        val videoSizes by sm.videoSizes.collectAsState()

        EpisodeOptionsDialog(
            episodeTitle = episodeTitle,
            episode = episode,
            anime = anime,
            showAllQualities = showAllQualities,
            videoSizes = videoSizes,
            resultList = hosterState,
            expandedList = hosterExpandedList,
            currentVideo = currentVideo,
            downloadVideo = downloadVideo,
            selectedHosterVideoIndex = selectedHosterVideoIndex,
            onShowAllQualities = sm::onShowAllQualities,
            onClickHoster = sm::onClickHoster,
            onClickVideo = sm::onClickVideo,
            getHosterList = sm::getHosterList,
        )
    }

    companion object {
        var onDismissDialog: () -> Unit = {}
    }
}

class EpisodeOptionsDialogScreenModel(
    private val episodeId: Long,
    private val animeId: Long,
    private val sourceId: Long,
) : ScreenModel {
    private val sourceManager: AnimeSourceManager = Injekt.get()
    private val playerPreferences: PlayerPreferences = Injekt.get()

    /**
     * The "episode size and qualities" toggle, on by default. Off means no size is asked for. Read
     * when a dialog opens rather than kept from when the screen was built, so flipping it in the
     * settings applies to the next episode without a restart.
     */
    private val features = Injekt.get<FeaturePreferences>()
    private val sizesEnabled: Boolean get() = features.sizes().get()

    private val _hosterState = MutableStateFlow<Result<List<HosterState>>?>(null)
    val hosterState = _hosterState.asStateFlow()
    private val _hosterExpandedList = MutableStateFlow<List<Boolean>>(emptyList())
    val hosterExpandedList = _hosterExpandedList.asStateFlow()
    private val _selectedHosterVideoIndex = MutableStateFlow(Pair(-1, -1))
    val selectedHosterVideoIndex = _selectedHosterVideoIndex.asStateFlow()
    private val _currentVideo = MutableStateFlow<Video?>(null)
    val currentVideo = _currentVideo.asStateFlow()

    /**
     * The video the download row acts on: the quality that last played for this series when it is
     * still in the list, and otherwise the one the shared resolver picked, which is the same choice
     * the player would have made. Never a third rule.
     */
    private val _downloadVideo = MutableStateFlow<Video?>(null)
    val downloadVideo = _downloadVideo.asStateFlow()

    private val _episode = MutableStateFlow<Episode?>(null)
    val episode = _episode.asStateFlow()
    private val _anime = MutableStateFlow<Anime?>(null)
    val anime = _anime.asStateFlow()

    @Suppress("ktlint:standard:backing-property-naming")
    private val _hosterList = MutableStateFlow<List<Hoster>>(emptyList())

    @Suppress("ktlint:standard:backing-property-naming")
    private val _source = MutableStateFlow<AnimeSource?>(null)

    private val _showAllQualities = MutableStateFlow(false)
    val showAllQualities = _showAllQualities.asStateFlow()

    /** How big each quality is, keyed by its URL. Filled in as the answers arrive. */
    private val _videoSizes = MutableStateFlow<Map<String, Long?>>(emptyMap())
    val videoSizes = _videoSizes.asStateFlow()

    init {
        val hasPickedVideo = AtomicBoolean(false)

        screenModelScope.launchIO {
            val episode = Injekt.get<GetEpisode>().await(episodeId)
            val anime = Injekt.get<GetAnime>().await(animeId)
            if (episode == null || anime == null) {
                // The row can outlive what it pointed at: an episode deleted between the list being
                // drawn and this sheet opening, or an id carried over from the updates tab. It fails
                // the way the rest of this model fails - a failed list the dialog already knows how
                // to answer - rather than throwing where nothing catches it.
                _hosterState.update { _ ->
                    Result.failure(IllegalStateException("episode or anime is gone"))
                }
                return@launchIO
            }
            val source = sourceManager.getOrStub(sourceId)

            _episode.update { _ -> episode }
            _anime.update { _ -> anime }
            _source.update { _ -> source }

            val hosterListResult = withIOContext {
                try {
                    Result.success(EpisodeLoader.getHosters(episode, anime, source))
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }

            if (hosterListResult.isFailure) {
                _hosterState.update { _ -> Result.failure(hosterListResult.exceptionOrNull()!!) }
                return@launchIO
            }

            val hosterList = hosterListResult.getOrThrow()
            _hosterList.update { _ -> hosterList }
            _hosterExpandedList.update { _ ->
                List(hosterList.size) { true }
            }

            val initialHosterState = hosterList.map { hoster ->
                if (hoster.videoList == null) {
                    HosterState.Loading(hoster.hosterName)
                } else {
                    val videoList = hoster.videoList!!
                    HosterState.Ready(
                        hoster.hosterName,
                        videoList,
                        List(videoList.size) { Video.State.LOAD_VIDEO },
                    )
                }
            }

            _hosterState.update { _ -> Result.success(initialHosterState) }

            try {
                hosterList.mapIndexed { hosterIdx, hoster ->
                    async {
                        val hosterState = EpisodeLoader.loadHosterVideos(source, hoster, episodeId)

                        _hosterState.updateAt(hosterIdx, hosterState)

                        if (hosterState is HosterState.Ready) {
                            // A video the extension marks preferred no longer starts on its own.
                            // Doing that meant whichever server answered first won, so a server or
                            // a quality he had hidden still played. His order decides below, once
                            // every server has answered.
                            // Off the critical path: the sheet must open at the speed it does today.
                            screenModelScope.launchIO { resolveSizes(source, hosterState) }
                        }
                    }
                }.awaitAll()

                _downloadVideo.update { _ -> downloadTarget(hosterState.value?.getOrNull().orEmpty()) }

                if (hasPickedVideo.compareAndSet(false, true)) {
                    if (selectedHosterVideoIndex.value == Pair(-1, -1)) {
                        val hosterStateList = hosterState.value?.getOrNull() ?: return@launchIO
                        val picked = pickInSavedOrder(hosterStateList)
                        val hosterIdx = picked?.first ?: -1
                        val videoIdx = picked?.second ?: -1
                        if (hosterIdx == -1) {
                            _hosterState.update { _ ->
                                Result.failure(NoSuchElementException("No available videos"))
                            }
                            return@launchIO
                        }

                        val video = (hosterStateList[hosterIdx] as HosterState.Ready).videoList[videoIdx]

                        loadVideo(source, video, hosterIdx, videoIdx)
                    }
                }
            } catch (e: CancellationException) {
                _hosterState.update { _ ->
                    Result.success(hosterList.map { HosterState.Idle(it.hosterName) })
                }

                throw e
            }
        }
    }

    /**
     * What the download row acts on: the quality that last played for this series when it is still
     * in the list, and the shared resolver's choice otherwise.
     */
    private fun downloadTarget(hosterStateList: List<HosterState>): Video? {
        val stored = playerPreferences.lastPlayedVideo(animeId).get()
        if (stored.isNotEmpty()) {
            val parts = stored.split('\u001F')
            if (parts.size == 2) {
                val state = hosterStateList.firstOrNull { it.name == parts[0] } as? HosterState.Ready
                state?.videoList?.firstOrNull { it.videoTitle == parts[1] }?.let { return it }
            }
        }
        val picked = pickInSavedOrder(hosterStateList) ?: return _currentVideo.value
        return (hosterStateList.getOrNull(picked.first) as? HosterState.Ready)
            ?.videoList?.getOrNull(picked.second)
    }

    /**
     * The server and quality to start, resolved the way the player resolves them.
     *
     * The sheet used to pick with [HosterLoader.selectBestVideo], the heuristic the player abandoned
     * when the arranged server and quality order arrived. He arranges that order and expects it to
     * be respected, so the sheet reads the same order, the same network key and the same hidden
     * lists the player reads, and the two cannot disagree about what should play.
     */
    private fun pickInSavedOrder(hosterStateList: List<HosterState>): Pair<Int, Int>? {
        val rules = playerPreferences.visibilityRules().get()
        val network = OrderNetwork.key(Injekt.get<Application>(), playerPreferences)
        return Visibility.pick(
            hosterNames = hosterStateList.map { it.name },
            videosOf = hosterStateList.map { state ->
                (state as? HosterState.Ready)?.videoList?.map { VideoRowLabel.key(it) }
            },
            readyFlags = hosterStateList.map { it is HosterState.Ready },
            skip = failedPairs(hosterStateList),
            serverOrder = playerPreferences.serverOrderInForce(network, sourceId),
            qualityOrder = playerPreferences.qualityOrderInForce(network, sourceId),
            hiddenServers = Visibility.hiddenNames(rules, Visibility.SERVERS, animeId, sourceId),
            hiddenQualities = Visibility.hiddenNames(rules, Visibility.QUALITIES, animeId, sourceId),
        )
    }

    /** Every quality that already failed for this episode, so a retry does not pick it again. */
    private fun failedPairs(hosterStateList: List<HosterState>): Set<Pair<Int, Int>> {
        val failed = mutableSetOf<Pair<Int, Int>>()
        hosterStateList.forEachIndexed { hosterIdx, state ->
            val ready = state as? HosterState.Ready ?: return@forEachIndexed
            ready.videoState.forEachIndexed { videoIdx, videoState ->
                if (videoState == Video.State.ERROR) failed.add(hosterIdx to videoIdx)
            }
        }
        return failed
    }

    private suspend fun loadVideo(source: AnimeSource, video: Video, hosterIndex: Int, videoIndex: Int): Boolean {
        // A list that failed or is not there yet is a "cannot play this one", not a crash.
        val hosterStates = _hosterState.value?.getOrNull() ?: return false
        val selectedHosterState = hosterStates.getOrNull(hosterIndex) as? HosterState.Ready ?: return false

        val oldSelectedIndex = _selectedHosterVideoIndex.value
        _selectedHosterVideoIndex.update { _ -> Pair(hosterIndex, videoIndex) }

        _hosterState.updateAt(
            hosterIndex,
            selectedHosterState.getChangedAt(videoIndex, video, Video.State.LOAD_VIDEO),
        )

        val resolvedVideo = if (selectedHosterState.videoState[videoIndex] != Video.State.READY) {
            HosterLoader.getResolvedVideo(source, video)
        } else {
            video
        }

        if (resolvedVideo == null || resolvedVideo.videoUrl.isEmpty()) {
            if (currentVideo.value == null) {
                _hosterState.updateAt(
                    hosterIndex,
                    selectedHosterState.getChangedAt(videoIndex, video, Video.State.ERROR),
                )

                val hosterStateList = hosterState.value?.getOrNull() ?: return false

                // The retry reads the same order the first pick did, so a video that fails cannot
                // land him on a server he hid or a quality he demoted. The video that just failed
                // is marked ERROR by now, and the pick skips those.
                val picked = pickInSavedOrder(hosterStateList)
                if (picked == null) {
                    _hosterState.update { _ ->
                        Result.failure(NoSuchElementException("No available videos"))
                    }
                    return false
                }
                val (newHosterIdx, newVideoIdx) = picked

                val newVideo = (hosterStateList[newHosterIdx] as HosterState.Ready).videoList[newVideoIdx]

                return loadVideo(source, newVideo, newHosterIdx, newVideoIdx)
            } else {
                _selectedHosterVideoIndex.update { _ -> oldSelectedIndex }
                _hosterState.updateAt(
                    hosterIndex,
                    selectedHosterState.getChangedAt(videoIndex, video, Video.State.ERROR),
                )
                return false
            }
        }

        _hosterState.updateAt(
            hosterIndex,
            selectedHosterState.getChangedAt(videoIndex, resolvedVideo, Video.State.READY),
        )
        _currentVideo.update { _ -> resolvedVideo }

        return true
    }

    /**
     * Asks each quality of a server how big it is, one after another so a server with several
     * qualities does not open a burst of connections at once. The sheet is already open by now and
     * the sizes appear as they come; a quality the server will not answer for stays unknown.
     */
    private suspend fun resolveSizes(source: AnimeSource, hosterState: HosterState.Ready) {
        if (!sizesEnabled) return
        hosterState.videoList.forEach { video ->
            val size = VideoSizeResolver.resolve(source, video) ?: return@forEach
            _videoSizes.update { sizes -> sizes + (video.videoUrl to size) }
        }
    }

    private fun <T> MutableStateFlow<Result<List<T>>?>.updateAt(index: Int, newValue: T) {
        this.update { values ->
            values?.getOrNull()?.let { list ->
                // A load that lands after a fast episode switch - more likely now that a cached
                // hoster answers without suspending - would write past the end of the new list and
                // throw, leaving the sheet with no rows at all. It is dropped instead.
                if (index !in list.indices) return@update values
                Result.success(
                    list.toMutableList().apply {
                        this[index] = newValue
                    },
                )
            } ?: values
        }
    }

    fun onShowAllQualities(value: Boolean) {
        _showAllQualities.update { _ -> value }
    }

    fun onClickHoster(hosterIndex: Int) {
        val hosterState = hosterState.value?.getOrNull()?.getOrNull(hosterIndex) ?: return

        when (hosterState) {
            is HosterState.Ready -> {
                _hosterExpandedList.update { values ->
                    // The index was checked against the hoster state, not against this list: after a
                    // fast episode switch the two are different lengths and the write threw.
                    if (hosterIndex !in values.indices) return@update values
                    values.toMutableList().apply {
                        this[hosterIndex] = !values[hosterIndex]
                    }
                }
            }
            is HosterState.Error, is HosterState.Idle -> {
                val hosterName = hosterState.name
                _hosterState.updateAt(hosterIndex, HosterState.Loading(hosterName))

                screenModelScope.launchIO {
                    val source = _source.value ?: return@launchIO
                    val newHosterState = EpisodeLoader.loadHosterVideos(
                        source,
                        _hosterList.value.getOrNull(hosterIndex) ?: return@launchIO,
                        episodeId,
                    )
                    _hosterState.updateAt(hosterIndex, newHosterState)
                }
            }
            is HosterState.Loading -> {}
        }
    }

    fun onClickVideo(hosterIndex: Int, videoIndex: Int) {
        val video = (_hosterState.value?.getOrNull()?.getOrNull(hosterIndex) as? HosterState.Ready)
            ?.videoList
            ?.getOrNull(videoIndex)
            ?: return

        screenModelScope.launchIO {
            val source = _source.value ?: return@launchIO
            val success = loadVideo(source, video, hosterIndex, videoIndex)
            if (success) {
                _showAllQualities.update { _ -> false }
            }
        }
    }

    fun getHosterList(): List<Hoster>? {
        val hosterStateList = hosterState.value?.getOrNull() ?: return null
        return _hosterList.value.mapIndexed { index, h ->
            // The two lists are replaced at different moments, so a row of one may have no row in
            // the other; reading past the end threw where the hoster was simply not loaded.
            val state = hosterStateList.getOrNull(index)
            if (state is HosterState.Ready) {
                Hoster(
                    hosterName = h.hosterName,
                    hosterUrl = h.hosterUrl,
                    videoList = state.videoList,
                    internalData = h.internalData,
                    memo = h.memo,
                )
            } else {
                h
            }
        }
    }
}

@Composable
fun EpisodeOptionsDialog(
    episodeTitle: String,
    episode: Episode?,
    anime: Anime?,
    showAllQualities: Boolean,
    videoSizes: Map<String, Long?> = emptyMap(),
    resultList: Result<List<HosterState>>? = null,
    expandedList: List<Boolean>,
    currentVideo: Video?,
    downloadVideo: Video?,
    selectedHosterVideoIndex: Pair<Int, Int>,
    onShowAllQualities: (Boolean) -> Unit,
    onClickHoster: (Int) -> Unit,
    onClickVideo: (Int, Int) -> Unit,
    getHosterList: () -> List<Hoster>?,
) {
    val context = LocalContext.current
    // Read where it is composable: the toast is shown from a LaunchedEffect, which is not, and
    // Context.stringResource is a different function from the composable one imported above.
    val noVideosText = stringResource(AYMR.strings.no_available_videos)

    Column(
        modifier = Modifier
            .animateContentSize()
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(vertical = TabbedDialogPaddings.Vertical)
            .windowInsetsPadding(WindowInsets.systemBars),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
    ) {
        Text(
            text = episodeTitle,
            modifier = Modifier.padding(horizontal = TabbedDialogPaddings.Horizontal),
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            style = MaterialTheme.typography.titleSmall,
        )

        Text(
            text = stringResource(AYMR.strings.choose_video_quality),
            modifier = Modifier.padding(horizontal = TabbedDialogPaddings.Horizontal),
            fontStyle = FontStyle.Italic,
            style = MaterialTheme.typography.bodyMedium,
        )

        // A failed list and an empty one are both dead ends, and both are answered once: run from the
        // composition body they fired again on every recomposition until the dialog left, stacking
        // the toast and calling dismiss over and over.
        val nothingToShow = resultList?.let { list ->
            list.isFailure || list.getOrNull().isNullOrEmpty()
        } ?: false
        LaunchedEffect(nothingToShow) {
            if (nothingToShow) {
                logcat(LogPriority.ERROR) { "Error getting links" }
                context.toast(noVideosText)
                EpisodeOptionsDialogScreen.onDismissDialog()
            }
        }

        // The list is on screen but the quality it will act on is not picked yet: a line that says
        // so, because a heading over empty space reads as broken rather than as busy.
        if (resultList != null && episode != null && anime != null && currentVideo == null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = TabbedDialogPaddings.Horizontal),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                )
                Text(
                    text = stringResource(AYMR.strings.episode_options_finding_quality),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        }

        // The server list is known before a video is. The sheet used to wait for the auto-picked
        // quality before drawing anything, so the list he opened the sheet for sat behind a spinner.
        if (resultList == null || episode == null || anime == null) {
            LoadingScreen()
        } else {
            val hosterStateList = resultList.getOrNull()
            if (!hosterStateList.isNullOrEmpty()) {
                VideoList(
                    episode = episode,
                    anime = anime,
                    showAllQualities = showAllQualities,
                    videoSizes = videoSizes,
                    hosterStateList = hosterStateList,
                    expandedList = expandedList,
                    currentVideo = currentVideo,
                    downloadVideo = downloadVideo,
                    selectedHosterVideoIndex = selectedHosterVideoIndex,
                    onShowAllQualities = onShowAllQualities,
                    onClickHoster = onClickHoster,
                    onClickVideo = onClickVideo,
                    getHosterList = getHosterList,
                )
            } else {
                // Nothing came back: the effect above says so and closes the sheet, and this keeps
                // the frame from flashing an empty column in the meantime.
                LoadingScreen()
            }
        }
    }
}

@Composable
private fun VideoList(
    episode: Episode,
    anime: Anime,
    showAllQualities: Boolean,
    videoSizes: Map<String, Long?>,
    hosterStateList: List<HosterState>,
    expandedList: List<Boolean>,
    currentVideo: Video?,
    downloadVideo: Video?,
    selectedHosterVideoIndex: Pair<Int, Int>,
    onShowAllQualities: (Boolean) -> Unit,
    onClickHoster: (Int) -> Unit,
    onClickVideo: (Int, Int) -> Unit,
    getHosterList: () -> List<Hoster>?,
) {
    val downloadManager = Injekt.get<AnimeDownloadManager>()
    val downloadPreferences = Injekt.get<DownloadPreferences>()
    val clipboardManager = LocalClipboardManager.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val copiedString = stringResource(AYMR.strings.copied_video_link_to_clipboard)

    AnimatedVisibility(
        visible = !showAllQualities,
        enter = slideInHorizontally(),
        exit = slideOutHorizontally(),
    ) {
        Column {
            if (currentVideo != null && currentVideo.videoUrl.isNotEmpty() && !showAllQualities) {
                ClickableRow(
                    text = VideoRowLabel.row(
                        video = currentVideo,
                        quality = VideoRowLabel.quality(currentVideo)
                            ?: VideoSizeResolver.cachedQuality(currentVideo),
                        size = videoSizes[currentVideo.videoUrl],
                        sizeAsked = videoSizes.containsKey(currentVideo.videoUrl),
                        sizeFormat = { android.text.format.Formatter.formatFileSize(context, it) },
                        unknown = stringResource(AYMR.strings.video_size_unknown),
                        downloadedLabel = stringResource(MR.strings.label_downloaded),
                    ),
                    icon = null,
                    onClick = { onShowAllQualities(true) },
                    showDropdownArrow = true,
                )

                // The row acts on the quality he last played when it is still in the list, and on
                // the shared resolver's choice otherwise, not on whatever is playing in the sheet.
                val toDownload = downloadVideo ?: currentVideo
                val downloadEpisode: (Boolean) -> Unit = {
                    downloadManager.downloadEpisodes(
                        anime,
                        listOf(episode),
                        true,
                        it,
                        toDownload,
                    )
                }

                val useExternalDownloader = downloadPreferences.useExternalDownloader().get()

                QualityOptions(
                    qualityName = VideoRowLabel.name(
                        toDownload,
                        VideoRowLabel.quality(toDownload)
                            ?: VideoSizeResolver.cachedQuality(toDownload),
                    ).takeIf { it.isNotBlank() },
                    // The boolean downstream is «use the other downloader than the default», not
                    // «internal»: the downloader takes the in-app road when the preference and this flag
                    // agree. So each row passes what makes it the one it says - with the external
                    // downloader ON, the in-app row passes true and the external row false.
                    onDownloadClicked = { downloadEpisode(useExternalDownloader) },
                    onExtDownloadClicked = { downloadEpisode(!useExternalDownloader) },
                    onCopyClicked = {
                        clipboardManager.setText(AnnotatedString(currentVideo.videoUrl))
                        scope.launch {
                            if (currentVideo.usesHttpServer()) {
                                MainActivity.startHttpServerService(context, anime.source)
                            }
                            context.toast(copiedString)
                        }
                    },
                    onExtPlayerClicked = {
                        scope.launch {
                            MainActivity.startPlayerActivity(
                                context,
                                anime.id,
                                episode.id,
                                true,
                                anime.source,
                                currentVideo,
                            )
                        }
                    },
                    onIntPlayerClicked = {
                        scope.launch {
                            MainActivity.startPlayerActivity(
                                context,
                                anime.id,
                                episode.id,
                                false,
                                anime.source,
                                currentVideo,
                                selectedHosterVideoIndex.first,
                                selectedHosterVideoIndex.second,
                                getHosterList(),
                            )
                        }
                    },
                )
            }
        }
    }

    // The eye beside a server or a quality hides it for this series, this extension or everywhere,
    // so this dialog says which series it is showing, exactly as the player does. It borrows that
    // global and hands back what it found: leaving the sheet used to leave the app pointing at this
    // series for whatever read it next.
    DisposableEffect(anime.id, anime.source) {
        val previousAnime = VisibilityScope.animeId
        val previousSource = VisibilityScope.sourceId
        VisibilityScope.animeId = anime.id
        VisibilityScope.sourceId = anime.source
        onDispose {
            VisibilityScope.animeId = previousAnime
            VisibilityScope.sourceId = previousSource
        }
    }
    // The same order he put the lists in inside the player, on the network the phone is on now, so
    // the list he opens from here reads the way he arranged it there.
    val playerPreferences = remember { Injekt.get<PlayerPreferences>() }
    val network = OrderNetwork.key(context, playerPreferences)
    // Servers are arranged per extension and qualities for all of them together, exactly as in the
    // player's own sheet: the same keys, the same fallback to the per-network order, so the two lists
    // can never disagree.
    val serverOrderPreference = remember(network, anime.source) {
        playerPreferences.serverOrderAt(network, anime.source)
    }
    val allServerOrderPreference = remember(network) { playerPreferences.serverOrder(network) }
    val siteServerOrder by remember(serverOrderPreference) { serverOrderPreference.changes() }
        .collectAsState(initial = serverOrderPreference.get())
    val allServerOrder by remember(allServerOrderPreference) { allServerOrderPreference.changes() }
        .collectAsState(initial = allServerOrderPreference.get())
    val serverOrder = siteServerOrder.ifEmpty { allServerOrder }
    val qualitiesLocalPreference = remember(anime.source) {
        playerPreferences.qualityOrderLocal(anime.source)
    }
    val qualitiesLocal by remember(qualitiesLocalPreference) { qualitiesLocalPreference.changes() }
        .collectAsState(initial = qualitiesLocalPreference.get())
    val siteQualityOrderPreference = remember(network, anime.source) {
        playerPreferences.qualityOrderAt(network, anime.source)
    }
    val allQualityOrderPreference = remember(network) { playerPreferences.qualityOrder(network) }
    val siteQualityOrder by remember(siteQualityOrderPreference) { siteQualityOrderPreference.changes() }
        .collectAsState(initial = siteQualityOrderPreference.get())
    val allQualityOrder by remember(allQualityOrderPreference) { allQualityOrderPreference.changes() }
        .collectAsState(initial = allQualityOrderPreference.get())
    val qualityOrder = siteQualityOrder.ifEmpty { allQualityOrder }
    val qualityOrderPreference = if (qualitiesLocal) {
        siteQualityOrderPreference
    } else {
        allQualityOrderPreference
    }
    // The same arrangement the player's sheet makes, made here too: a long press on a server or on a
    // quality turns the row into its two arrows, and the order is written for the network the phone
    // is on, so the two lists can never disagree.
    //
    // Nothing is written while he moves a row: the arrangement lives in a working copy and «تم»
    // commits it, exactly as in the sheet. Written on every press, a chevron wrote an order he never
    // finished, and the moving flags were only ever set true - once a row was long-pressed the taps
    // stopped playing anything and only closing the dialog got him out.
    var movingServers by remember { mutableStateOf(false) }
    var movingQualities by remember { mutableStateOf(false) }
    var workingServerOrder by remember { mutableStateOf<String?>(null) }
    var workingQualityOrder by remember { mutableStateOf<String?>(null) }
    val serverOrderShown = workingServerOrder ?: serverOrder
    val qualityOrderShown = workingQualityOrder ?: qualityOrder
    val serverNames = hosterStateList.inSavedOrder(serverOrderShown) { it.name }.map { it.name }
    val commit = {
        if (movingServers) {
            workingServerOrder?.let {
                playerPreferences.lastOrderNetwork().set(network)
                serverOrderPreference.set(it)
            }
            workingServerOrder = null
            movingServers = false
        }
        if (movingQualities) {
            workingQualityOrder?.let {
                // Merged, so a quality this episode does not carry keeps its place in the order.
                qualityOrderPreference.set(mergedOrder(qualityOrder, it))
            }
            workingQualityOrder = null
            movingQualities = false
        }
    }

    AnimatedVisibility(
        visible = showAllQualities,
        enter = slideInHorizontally(initialOffsetX = { it / 2 }),
        exit = slideOutHorizontally(targetOffsetX = { it / 2 }),
    ) {
        if (showAllQualities) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = TabbedDialogPaddings.Horizontal),
            ) {
                if (movingServers || movingQualities) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(
                                if (movingQualities) {
                                    AYMR.strings.player_order_qualities
                                } else {
                                    AYMR.strings.player_order_servers
                                },
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = commit) {
                            Text(text = stringResource(AYMR.strings.player_order_done))
                        }
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 600.dp),
                ) {
                    if (
                        hosterStateList.size == 1 &&
                        hosterStateList.first().name == Hoster.NO_HOSTER_LIST &&
                        hosterStateList.first() is HosterState.Ready
                    ) {
                        QualitySheetVideoContent(
                            videoList = (hosterStateList.first() as HosterState.Ready).videoList,
                            videoState = (hosterStateList.first() as HosterState.Ready).videoState,
                            selectedVideoIndex = selectedHosterVideoIndex.second,
                            onClickVideo = onClickVideo,
                            videoSizes = videoSizes,
                            qualityOrder = qualityOrderShown,
                            moving = movingQualities,
                            onLongPress = { movingQualities = true },
                            onMove = { name, delta ->
                                val videos = (hosterStateList.first() as HosterState.Ready).videoList
                                val names = videos.inSavedOrder(qualityOrderShown) { VideoRowLabel.key(it) }
                                    .map { VideoRowLabel.key(it) }
                                workingQualityOrder = moved(qualityOrderShown, names, name, delta)
                            },
                        )
                    } else {
                        QualitySheetHosterContent(
                            hosterState = hosterStateList,
                            expandedState = expandedList,
                            selectedVideoIndex = selectedHosterVideoIndex,
                            onClickHoster = onClickHoster,
                            onClickVideo = onClickVideo,
                            // Every server is drawn while they are being arranged: the groups behind
                            // these two flags are where the rows he could not see went.
                            displayHosters = Pair(movingServers, movingServers),
                            videoSizes = videoSizes,
                            serverOrder = serverOrderShown,
                            qualityOrder = qualityOrderShown,
                            movingServers = movingServers,
                            movingQualities = movingQualities,
                            onLongPressServer = { movingServers = true },
                            onMoveServer = { name, delta ->
                                workingServerOrder = moved(serverOrderShown, serverNames, name, delta)
                            },
                            onLongPressQuality = { movingQualities = true },
                            onMoveQuality = { name, delta, videos ->
                                val names = videos.inSavedOrder(qualityOrderShown) { VideoRowLabel.key(it) }
                                    .map { VideoRowLabel.key(it) }
                                workingQualityOrder = moved(qualityOrderShown, names, name, delta)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun QualityOptions(
    qualityName: String? = null,
    onDownloadClicked: () -> Unit = {},
    onExtDownloadClicked: () -> Unit = {},
    onCopyClicked: () -> Unit = {},
    onExtPlayerClicked: () -> Unit = {},
    onIntPlayerClicked: () -> Unit = {},
) {
    val closeMenu = { EpisodeOptionsDialogScreen.onDismissDialog() }

    Column {
        ClickableRow(
            text = stringResource(MR.strings.copy),
            icon = Icons.Outlined.ContentCopy,
            onClick = { onCopyClicked() },
        )

        ClickableRow(
            // The row says which quality it will fetch, so he sees it before he taps; with no name
            // to show it keeps the label it has always had.
            text = if (qualityName != null) {
                stringResource(AYMR.strings.episode_download_quality, qualityName)
            } else {
                stringResource(AYMR.strings.action_start_download_internally)
            },
            icon = Icons.Outlined.Download,
            onClick = {
                onDownloadClicked()
                closeMenu()
            },
        )

        ClickableRow(
            text = stringResource(AYMR.strings.action_start_download_externally),
            icon = Icons.Outlined.SystemUpdateAlt,
            onClick = {
                onExtDownloadClicked()
                closeMenu()
            },
        )

        ClickableRow(
            text = stringResource(AYMR.strings.action_play_externally),
            icon = Icons.Outlined.OpenInNew,
            onClick = {
                onExtPlayerClicked()
                closeMenu()
            },
        )

        ClickableRow(
            text = stringResource(AYMR.strings.action_play_internally),
            icon = Icons.Outlined.Input,
            onClick = {
                onIntPlayerClicked()
                closeMenu()
            },
        )
    }
}

@Composable
private fun ClickableRow(
    text: String,
    icon: ImageVector?,
    onClick: () -> Unit,
    showDropdownArrow: Boolean = false,
) {
    Row(
        modifier = Modifier
            .padding(horizontal = TabbedDialogPaddings.Horizontal)
            .clickable(role = Role.DropdownList, onClick = onClick)
            .fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        var textPadding = MaterialTheme.padding.medium

        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurface,
            )

            Spacer(Modifier.width(MaterialTheme.padding.small))

            textPadding = MaterialTheme.padding.small
        }
        Text(
            text = text,
            modifier = Modifier.padding(vertical = textPadding),
            style = MaterialTheme.typography.bodyMedium,
        )

        if (showDropdownArrow) {
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.NavigateNext,
                contentDescription = null,
                modifier = Modifier,
                tint = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}
