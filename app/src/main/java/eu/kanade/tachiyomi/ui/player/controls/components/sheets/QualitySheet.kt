package eu.kanade.tachiyomi.ui.player.controls.components.sheets

import android.text.format.Formatter
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.player.components.PlayerSheet
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.data.download.anime.VideoRowLabel
import eu.kanade.tachiyomi.data.download.anime.VideoSizeResolver
import eu.kanade.tachiyomi.ui.player.controls.components.HiddenItemsRow
import eu.kanade.tachiyomi.ui.player.controls.components.VisibilityButton
import eu.kanade.tachiyomi.ui.player.settings.OrderNetwork
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.ui.player.settings.Visibility
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.DISABLED_ALPHA
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

sealed class HosterState(open val name: String) {
    data class Idle(override val name: String) : HosterState(name)
    data class Loading(override val name: String) : HosterState(name)
    data class Error(override val name: String) : HosterState(name)
    data class Ready(
        override val name: String,
        val videoList: List<Video>,
        val videoState: List<Video.State>,
    ) : HosterState(name)
}

fun HosterState.Ready.getChangedAt(index: Int, newVideo: Video, newState: Video.State): HosterState.Ready {
    return HosterState.Ready(
        name = this.name,
        videoList = this.videoList.mapIndexed { idx, video ->
            if (idx == index) newVideo else video
        },
        videoState = this.videoState.mapIndexed { idx, state ->
            if (idx == index) newState else state
        },
    )
}

@Composable
fun QualitySheet(
    isLoadingHosters: Boolean,
    hosterState: List<HosterState>,
    expandedState: List<Boolean>,
    selectedVideoIndex: Pair<Int, Int>,
    onClickHoster: (Int) -> Unit,
    onClickVideo: (Int, Int) -> Unit,
    displayHosters: Pair<Boolean, Boolean>,
    onDismissRequest: () -> Unit,
    dismissSheet: Boolean,
    modifier: Modifier = Modifier,
    videoSizes: Map<String, Long?> = emptyMap(),
    /** The extension these servers came from: its own order, and where a local quality order goes. */
    sourceId: Long? = null,
) {
    PlayerSheet(
        onDismissRequest = {
            onDismissRequest()
        },
        dismissEvent = dismissSheet,
        modifier = modifier,
    ) {
        // The order he put the two lists in, kept across sessions like the rest of the player's
        // settings. A long press on a server or a quality turns moving on, so nothing is dragged by
        // accident while he is only opening a server to see what it holds.
        val playerPreferences = remember { Injekt.get<PlayerPreferences>() }
        // Wi-Fi and mobile data keep their own order, and the one the phone is on now is the one read.
        val network = OrderNetwork.key(LocalContext.current, playerPreferences)
        // Servers differ from one extension to the next, so each site keeps its own order; the
        // per-network string is what every site used before, and a site with none of its own reads
        // it, so nothing he arranged already is lost.
        val serverOrderPreference = remember(network, sourceId) {
            playerPreferences.serverOrderAt(network, sourceId)
        }
        val allServerOrderPreference = remember(network) { playerPreferences.serverOrder(network) }
        val siteServerOrder by serverOrderPreference.collectAsState()
        val allServerOrder by allServerOrderPreference.collectAsState()
        // Arranging is committed by «تم»: an arrangement he gave up on used to be written on every
        // chevron press, so closing the sheet left the order half moved.
        var workingServerOrder by remember { mutableStateOf<String?>(null) }
        val serverOrder = workingServerOrder ?: siteServerOrder.ifEmpty { allServerOrder }
        // Qualities are the same in every extension, so their order is one for all of them unless he
        // chose, when saving, to keep it to this one.
        val siteQualityOrderPreference = remember(network, sourceId) {
            playerPreferences.qualityOrderAt(network, sourceId)
        }
        val allQualityOrderPreference = remember(network) { playerPreferences.qualityOrder(network) }
        val qualitiesLocalPreference = remember(sourceId) { playerPreferences.qualityOrderLocal(sourceId) }
        val siteQualityOrder by siteQualityOrderPreference.collectAsState()
        val allQualityOrder by allQualityOrderPreference.collectAsState()
        val qualitiesLocal by qualitiesLocalPreference.collectAsState()
        var movingServers by remember { mutableStateOf(false) }
        var movingQualities by remember { mutableStateOf(false) }
        // While the qualities are being arranged the order lives here, and where it is saved is the
        // question «تم» asks: qualities are the same in every extension, so he chooses between all of
        // them and this one only. Servers are this extension's own and are written as they move.
        var workingQualityOrder by remember { mutableStateOf<String?>(null) }
        var askingQualityScope by remember { mutableStateOf(false) }
        val qualityOrder = workingQualityOrder
            ?: (if (qualitiesLocal) siteQualityOrder.ifEmpty { allQualityOrder } else allQualityOrder)
        val serverNames = hosterState.inSavedOrder(serverOrder) { it.name }.map { it.name }
        // Both lists can be arranged at once - a long press on the other kind of row turns its own
        // flag on - so the servers are committed by every way out of the arrangement, not only by the
        // branch that had no scope question to ask.
        fun commitServers() {
            workingServerOrder?.let {
                playerPreferences.lastOrderNetwork().set(network)
                serverOrderPreference.set(it)
            }
            workingServerOrder = null
        }

        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        top = MaterialTheme.padding.medium,
                        start = MaterialTheme.padding.medium,
                        end = MaterialTheme.padding.extraSmall,
                        bottom = MaterialTheme.padding.extraSmall,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(AYMR.strings.player_sheets_qualities_title),
                    style = MaterialTheme.typography.headlineMedium,
                    modifier = Modifier.weight(1f),
                )
                if (movingServers || movingQualities) {
                    TextButton(
                        onClick = {
                            if (movingQualities && qualityOrder.isEmpty()) {
                                // Nothing to save: an empty list has no order, and «تم» writing one
                                // stored a blank arrangement that later read as «he arranged it».
                                workingQualityOrder = null
                                movingQualities = false
                            } else if (movingQualities) {
                                // Saving qualities is the one place the scope is asked for.
                                askingQualityScope = true
                            } else {
                                // Servers are this extension own, so they are committed here and
                                // nothing is asked.
                                workingServerOrder?.let {
                                    playerPreferences.lastOrderNetwork().set(network)
                                    serverOrderPreference.set(it)
                                }
                                workingServerOrder = null
                                movingServers = false
                                movingQualities = false
                            }
                        },
                    ) {
                        Text(text = stringResource(AYMR.strings.player_order_done))
                    }
                }
            }

            // The two routes he asked for, visible without knowing a long press exists. They set the
            // same flags the long press sets, so everything after the press is the interaction that
            // already worked; «تم» takes their place while a list is being arranged.
            val singleServer = hosterState.size == 1 && hosterState.first().name == Hoster.NO_HOSTER_LIST
            if (askingQualityScope) {
                // The question is part of the sheet and not a dialog of its own: a dialog is a
                // separate window, and the player pauses when its window loses focus.
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = MaterialTheme.padding.medium),
                ) {
                    Text(
                        text = stringResource(AYMR.strings.player_order_qualities_where),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                    ) {
                        TextButton(
                            onClick = {
                                if (qualityOrder.isEmpty()) return@TextButton
                                allQualityOrderPreference.set(mergedOrder(allQualityOrder, qualityOrder))
                                // The site's own arrangement goes with the choice: left behind, it
                                // would come back the moment the flag was set again.
                                siteQualityOrderPreference.set("")
                                qualitiesLocalPreference.set(false)
                                commitServers()
                                askingQualityScope = false
                                workingQualityOrder = null
                                movingQualities = false
                                movingServers = false
                            },
                        ) {
                            Text(text = stringResource(AYMR.strings.player_order_qualities_all))
                        }
                        TextButton(
                            onClick = {
                                if (qualityOrder.isEmpty()) return@TextButton
                                siteQualityOrderPreference.set(mergedOrder(siteQualityOrder, qualityOrder))
                                qualitiesLocalPreference.set(true)
                                commitServers()
                                askingQualityScope = false
                                workingQualityOrder = null
                                movingQualities = false
                                movingServers = false
                            },
                        ) {
                            Text(text = stringResource(AYMR.strings.player_order_qualities_this))
                        }
                    }
                }
            }
            if (!askingQualityScope && !movingServers && !movingQualities) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = MaterialTheme.padding.medium),
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                ) {
                    OutlinedButton(onClick = { movingQualities = true }) {
                        Text(text = stringResource(AYMR.strings.player_order_qualities))
                    }
                    if (!singleServer) {
                        OutlinedButton(onClick = { movingServers = true }) {
                            Text(text = stringResource(AYMR.strings.player_order_servers))
                        }
                    }
                }
            }
            // Which list he is arranging, said in words: with one column holding both, the chevrons
            // alone did not say what was being moved.
            if (movingServers || movingQualities) {
                Text(
                    text = stringResource(
                        if (movingQualities) {
                            AYMR.strings.player_order_qualities
                        } else {
                            AYMR.strings.player_order_servers
                        },
                    ),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = MaterialTheme.padding.medium),
                )
            }

            AnimatedVisibility(
                visible = isLoadingHosters,
                enter = fadeIn() + slideInVertically(initialOffsetY = { it / 2 }),
                exit = fadeOut() + slideOutVertically(targetOffsetY = { it / 2 }),
            ) {
                Box(
                    modifier = modifier
                        .fillMaxWidth()
                        .padding(vertical = MaterialTheme.padding.medium),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
            }

            val qualitySheetPadding = PaddingValues(
                bottom = MaterialTheme.padding.medium,
                start = MaterialTheme.padding.medium,
                end = MaterialTheme.padding.medium,
            )

            AnimatedVisibility(
                visible = !isLoadingHosters,
                enter = fadeIn() +
                    slideInVertically(
                        initialOffsetY = { it / 2 },
                    ),
                exit = fadeOut() +
                    slideOutVertically(
                        targetOffsetY = { it / 2 },
                    ),
            ) {
                if (hosterState.size == 1 &&
                    hosterState.first().name == Hoster.NO_HOSTER_LIST &&
                    hosterState.first() is HosterState.Ready
                ) {
                    QualitySheetVideoContent(
                        videoList = (hosterState.first() as HosterState.Ready).videoList,
                        videoState = (hosterState.first() as HosterState.Ready).videoState,
                        selectedVideoIndex = selectedVideoIndex.second,
                        onClickVideo = onClickVideo,
                        modifier = modifier.padding(paddingValues = qualitySheetPadding),
                        videoSizes = videoSizes,
                        qualityOrder = qualityOrder,
                        moving = movingQualities,
                        onLongPress = { if (!movingServers) movingQualities = true },
                        onMove = { name, delta ->
                            val names = (hosterState.first() as HosterState.Ready).videoList
                                .inSavedOrder(qualityOrder) { it.videoTitle }
                                .map { it.videoTitle }
                            workingQualityOrder = moved(qualityOrder, names, name, delta)
                        },
                    )
                } else if (movingQualities) {
                    // The qualities are not a list of their own in this sheet - they live inside each
                    // server row and are drawn only when that server is expanded - so arranging them
                    // used to change nothing he could see and the button read as the servers' one.
                    // While they are being arranged the sheet is the qualities, all of them, and the
                    // servers are out of the way until «تم».
                    QualityOrderContent(
                        hosterState = hosterState,
                        qualityOrder = qualityOrder,
                        onMove = { name, delta ->
                            val names = hosterState.filterIsInstance<HosterState.Ready>()
                                .flatMap { it.videoList }
                                .map { it.videoTitle }
                                .distinct()
                                .inSavedOrder(qualityOrder) { it }
                            workingQualityOrder = moved(qualityOrder, names, name, delta)
                        },
                        modifier = modifier.padding(paddingValues = qualitySheetPadding),
                    )
                } else {
                    QualitySheetHosterContent(
                        hosterState = hosterState,
                        expandedState = expandedState,
                        selectedVideoIndex = selectedVideoIndex,
                        onClickHoster = onClickHoster,
                        onClickVideo = onClickVideo,
                        displayHosters = displayHosters,
                        videoSizes = videoSizes,
                        modifier = modifier.padding(paddingValues = qualitySheetPadding),
                        serverOrder = serverOrder,
                        qualityOrder = qualityOrder,
                        movingServers = movingServers,
                        movingQualities = movingQualities,
                        // Only one list arranges at a time: a long press on the other kind of row
                        // used to turn its flag on as well, and the arrangement that was not being
                        // asked about was then the one that got written.
                        onLongPressServer = { if (!movingQualities) movingServers = true },
                        onMoveServer = { name, delta ->
                            workingServerOrder = moved(serverOrder, serverNames, name, delta)
                        },
                        onLongPressQuality = { if (!movingServers) movingQualities = true },
                        onMoveQuality = { name, delta, videos ->
                            val names = videos.inSavedOrder(qualityOrder) { it.videoTitle }.map { it.videoTitle }
                            workingQualityOrder = moved(qualityOrder, names, name, delta)
                        },
                    )
                }
            }
        }

    }
}

/**
 * The qualities, all of them, as one list to arrange.
 *
 * A quality is a name shared by every server that offers it - the order is kept by name, which is
 * what makes one arrangement apply to all of them - so this list is the names themselves, in the
 * order they are stored, and a move writes that order for the whole sheet.
 */
@Composable
fun QualityOrderContent(
    hosterState: List<HosterState>,
    qualityOrder: String,
    onMove: (name: String, delta: Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    // Keyed by the name a quality is stored under, drawn with the same label every other row uses:
    // a link with no title said nothing here while the row under it said its resolution.
    val qualities = hosterState.filterIsInstance<HosterState.Ready>()
        .flatMap { it.videoList }
        .distinctBy { VideoRowLabel.key(it) }
    val names = qualities.map { VideoRowLabel.key(it) }.inSavedOrder(qualityOrder) { it }
    val labelOf = qualities.associate { VideoRowLabel.key(it) to VideoRowLabel.name(it) }
    LazyColumn(modifier = modifier.fillMaxWidth()) {
        itemsIndexed(names) { position, name ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp)
                    .padding(horizontal = MaterialTheme.padding.small),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // The same eye the quality rows carry, so hiding is where it always was.
                VisibilityButton(name = name, kind = Visibility.QUALITIES)
                Text(
                    text = labelOf[name] ?: name,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = MaterialTheme.padding.small),
                )
                MoveButtons(
                    onMoveUp = { onMove(name, -1) },
                    onMoveDown = { onMove(name, 1) },
                    canMoveUp = position > 0,
                    canMoveDown = position < names.lastIndex,
                )
            }
        }
    }
}

@Composable
fun QualitySheetVideoContent(
    videoList: List<Video>,
    videoState: List<Video.State>,
    selectedVideoIndex: Int,
    onClickVideo: (Int, Int) -> Unit,
    modifier: Modifier = Modifier,
    videoSizes: Map<String, Long?> = emptyMap(),
    qualityOrder: String = "",
    moving: Boolean = false,
    onLongPress: () -> Unit = {},
    onMove: (name: String, delta: Int) -> Unit = { _, _ -> },
) {
    // Only what is drawn changes: the index handed to onClickVideo is the one the player knows, so a
    // tap still plays the quality it names however the list is arranged on screen.
    val order = videoList.indices.toList().inSavedOrder(qualityOrder) { VideoRowLabel.key(videoList[it]) }
    LazyColumn(modifier = modifier.fillMaxWidth()) {
        itemsIndexed(order) { _, videoIdx ->
            VideoTrack(
                video = videoList[videoIdx],
                videoState = videoState[videoIdx],
                selected = selectedVideoIndex == videoIdx,
                onClick = { onClickVideo(0, videoIdx) },
                noHoster = true,
                size = videoSizes[videoList[videoIdx].videoUrl],
                sizeAsked = videoSizes.containsKey(videoList[videoIdx].videoUrl),
                moving = moving,
                canMoveUp = videoIdx != order.firstOrNull(),
                canMoveDown = videoIdx != order.lastOrNull(),
                onLongClick = onLongPress,
                onMoveUp = { onMove(VideoRowLabel.key(videoList[videoIdx]), -1) },
                onMoveDown = { onMove(VideoRowLabel.key(videoList[videoIdx]), 1) },
            )
        }
    }
}

@Composable
fun QualitySheetHosterContent(
    hosterState: List<HosterState>,
    expandedState: List<Boolean>,
    selectedVideoIndex: Pair<Int, Int>,
    onClickHoster: (Int) -> Unit,
    onClickVideo: (Int, Int) -> Unit,
    displayHosters: Pair<Boolean, Boolean>,
    videoSizes: Map<String, Long?> = emptyMap(),
    modifier: Modifier = Modifier,
    serverOrder: String = "",
    qualityOrder: String = "",
    movingServers: Boolean = false,
    movingQualities: Boolean = false,
    onLongPressServer: () -> Unit = {},
    onMoveServer: (name: String, delta: Int) -> Unit = { _, _ -> },
    onLongPressQuality: () -> Unit = {},
    onMoveQuality: (name: String, delta: Int, videos: List<Video>) -> Unit = { _, _, _ -> },
) {
    val validHosters = hosterState.withIndex().filter { (_, state) ->
        state is HosterState.Idle ||
            state is HosterState.Loading ||
            (state is HosterState.Ready && state.videoList.isNotEmpty())
    }
    val failedHosters = hosterState.withIndex().filter { (_, state) ->
        state is HosterState.Error
    }
    val emptyHosters = hosterState.withIndex().filter { (_, state) ->
        state is HosterState.Ready && state.videoList.isEmpty()
    }

    LazyColumn(modifier = modifier.fillMaxWidth()) {
        hosterContent(
            hosters = validHosters.inSavedOrder(serverOrder) { it.value.name },
            expandedState = expandedState,
            selectedVideoIndex = selectedVideoIndex,
            onClickHoster = onClickHoster,
            onClickVideo = onClickVideo,
            videoSizes = videoSizes,
            qualityOrder = qualityOrder,
            movingServers = movingServers,
            movingQualities = movingQualities,
            onLongPressServer = onLongPressServer,
            onMoveServer = onMoveServer,
            onLongPressQuality = onLongPressQuality,
            onMoveQuality = onMoveQuality,
        )

        // While he is arranging servers every one of them is drawn, failed and empty included: a
        // move that swapped a visible row with a hidden one changed the order and nothing on screen.
        if (displayHosters.first || movingServers) {
            hosterContent(
                hosters = failedHosters.inSavedOrder(serverOrder) { it.value.name },
                expandedState = expandedState,
                selectedVideoIndex = selectedVideoIndex,
                onClickHoster = onClickHoster,
                onClickVideo = onClickVideo,
                videoSizes = videoSizes,
                qualityOrder = qualityOrder,
                movingServers = movingServers,
                movingQualities = movingQualities,
                onLongPressServer = onLongPressServer,
                onMoveServer = onMoveServer,
                onLongPressQuality = onLongPressQuality,
                onMoveQuality = onMoveQuality,
            )
        }

        item { HiddenItemsRow(kind = Visibility.SERVERS) }
        item { HiddenItemsRow(kind = Visibility.QUALITIES) }

        if (displayHosters.second || movingServers) {
            hosterContent(
                hosters = emptyHosters.inSavedOrder(serverOrder) { it.value.name },
                expandedState = expandedState,
                selectedVideoIndex = selectedVideoIndex,
                onClickHoster = onClickHoster,
                onClickVideo = onClickVideo,
                videoSizes = videoSizes,
                qualityOrder = qualityOrder,
                movingServers = movingServers,
                movingQualities = movingQualities,
                onLongPressServer = onLongPressServer,
                onMoveServer = onMoveServer,
                onLongPressQuality = onLongPressQuality,
                onMoveQuality = onMoveQuality,
            )
        }
    }
}

internal fun LazyListScope.hosterContent(
    hosters: List<IndexedValue<HosterState>>,
    expandedState: List<Boolean>,
    selectedVideoIndex: Pair<Int, Int>,
    onClickHoster: (Int) -> Unit,
    onClickVideo: (Int, Int) -> Unit,
    videoSizes: Map<String, Long?> = emptyMap(),
    qualityOrder: String = "",
    movingServers: Boolean = false,
    movingQualities: Boolean = false,
    onLongPressServer: () -> Unit = {},
    onMoveServer: (name: String, delta: Int) -> Unit = { _, _ -> },
    onLongPressQuality: () -> Unit = {},
    onMoveQuality: (name: String, delta: Int, videos: List<Video>) -> Unit = { _, _, _ -> },
) {
    hosters.forEach { (hosterIdx, hoster) ->
        val isExpanded = expandedState.getOrNull(hosterIdx) ?: false

        item {
            HosterTrack(
                hoster = hoster,
                selected = selectedVideoIndex.first == hosterIdx,
                isExpanded = isExpanded,
                onClick = { onClickHoster(hosterIdx) },
                moving = movingServers,
                onLongClick = onLongPressServer,
                onMoveUp = { onMoveServer(hoster.name, -1) },
                onMoveDown = { onMoveServer(hoster.name, 1) },
            )

            AnimatedVisibility(
                visible = hoster is HosterState.Ready && isExpanded,
                enter = expandVertically(),
                exit = shrinkVertically(),
            ) {
                (hoster as? HosterState.Ready)?.let {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        // Only the drawing order changes: the index a tap sends is the server's own,
                        // so the quality played is the one he tapped.
                        val qualityIndices = it.videoList.indices.toList()
                            .inSavedOrder(qualityOrder) { index -> it.videoList[index].videoTitle }
                        qualityIndices.forEachIndexed { position, videoIdx ->
                            VideoTrack(
                                video = it.videoList[videoIdx],
                                videoState = hoster.videoState[videoIdx],
                                size = videoSizes[it.videoList[videoIdx].videoUrl],
                                sizeAsked = videoSizes.containsKey(it.videoList[videoIdx].videoUrl),
                                selected = selectedVideoIndex == Pair(hosterIdx, videoIdx),
                                onClick = { onClickVideo(hosterIdx, videoIdx) },
                                noHoster = false,
                                moving = movingQualities,
                                canMoveUp = position > 0,
                                canMoveDown = position < qualityIndices.lastIndex,
                                onLongClick = onLongPressQuality,
                                onMoveUp = { onMoveQuality(it.videoList[videoIdx].videoTitle, -1, it.videoList) },
                                onMoveDown = { onMoveQuality(it.videoList[videoIdx].videoTitle, 1, it.videoList) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun HosterTrack(
    hoster: HosterState,
    selected: Boolean,
    isExpanded: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    moving: Boolean = false,
    onLongClick: () -> Unit = {},
    onMoveUp: () -> Unit = {},
    onMoveDown: () -> Unit = {},
) {
    Row(
        modifier = modifier
            .height(32.dp)
            .combinedClickable(
                // While the list is being arranged a tap on a row must not play it: the chevrons and
                // the eye are the only things that act, so a mis-tap does not jump the video.
                onClick = { if (!moving) onClick() },
                onLongClick = onLongClick,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The downloaded episode's own row carries the constant name the app uses for "no server",
        // so an eye here wrote a global rule that hid the downloaded episode of every series - the
        // same defect the quality row below no longer has.
        if (hoster.name != Hoster.NO_HOSTER_LIST) {
            VisibilityButton(name = hoster.name, kind = Visibility.SERVERS)
        }
        Text(
            text = hoster.name,
            fontStyle = if (selected) FontStyle.Italic else FontStyle.Normal,
            fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.Normal,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(end = MaterialTheme.padding.small),
        )

        when (hoster) {
            is HosterState.Idle -> {
                Text(
                    text = stringResource(AYMR.strings.player_hoster_tap_to_load),
                    modifier = Modifier.alpha(DISABLED_ALPHA),
                )
            }
            is HosterState.Error -> {
                Text(
                    text = stringResource(AYMR.strings.player_hoster_failed),
                    modifier = Modifier.alpha(DISABLED_ALPHA),
                )
                Spacer(modifier = Modifier.weight(1f))
                Icon(Icons.Default.ErrorOutline, null, tint = MaterialTheme.colorScheme.error)
            }
            is HosterState.Loading -> {
                Spacer(modifier = Modifier.weight(1f))
                CircularProgressIndicator(
                    modifier = Modifier.then(Modifier.size(24.dp)),
                    strokeWidth = 2.dp,
                )
            }
            is HosterState.Ready -> {
                // The qualities this server offers, in parentheses next to its name.
                //
                // A downloaded episode is one video whose title is the word "download" - the
                // player's own marker, drawn at the width of that word - so reading the title alone
                // made the row say "(download)" where the qualities belong. The resolution is
                // carried on the video for exactly this, and the title is read only when it is a
                // real one.
                val qualities = hoster.videoList
                    .mapNotNull { video ->
                        video.videoTitle.takeIf { it.isNotBlank() && it != DOWNLOADED_TITLE }
                            ?: VideoRowLabel.quality(video)
                            ?: VideoSizeResolver.cachedQuality(video)
                    }
                    .distinct()
                Text(
                    text = if (qualities.isEmpty()) {
                        pluralStringResource(
                            AYMR.plurals.hoster_video_count,
                            hoster.videoList.size,
                            hoster.videoList.size,
                        )
                    } else {
                        "(${qualities.joinToString(", ")})"
                    },
                    modifier = Modifier
                        .alpha(DISABLED_ALPHA)
                        .weight(1f, fill = false),
                )
                Spacer(modifier = Modifier.weight(1f))
                if (moving) {
                    // While moving, the row carries the two arrows instead of the one that opens it:
                    // one tap is one place, and the order is written as he goes.
                    MoveButtons(onMoveUp = onMoveUp, onMoveDown = onMoveDown)
                } else if (isExpanded) {
                    Icon(Icons.Default.KeyboardArrowUp, null)
                } else {
                    Icon(Icons.Default.KeyboardArrowDown, null)
                }
            }
        }
    }
}

/** The two arrows a row carries while its list is being moved. */
@Composable
private fun MoveButtons(
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    canMoveUp: Boolean = true,
    canMoveDown: Boolean = true,
) {
    IconButton(
        onClick = onMoveUp,
        enabled = canMoveUp,
        modifier = Modifier.size(28.dp),
    ) {
        Icon(Icons.Default.KeyboardArrowUp, contentDescription = stringResource(AYMR.strings.player_order_move_up))
    }
    IconButton(
        onClick = onMoveDown,
        enabled = canMoveDown,
        modifier = Modifier.size(28.dp),
    ) {
        Icon(Icons.Default.KeyboardArrowDown, contentDescription = stringResource(AYMR.strings.player_order_move_down))
    }
}

@Composable
fun VideoTrack(
    video: Video,
    videoState: Video.State,
    selected: Boolean,
    onClick: () -> Unit,
    noHoster: Boolean,
    modifier: Modifier = Modifier,
    size: Long? = null,
    /** Whether the size was asked for at all: a row still waiting says nothing, a known unknown says so. */
    sizeAsked: Boolean = false,
    moving: Boolean = false,
    canMoveUp: Boolean = true,
    canMoveDown: Boolean = true,
    onLongClick: () -> Unit = {},
    onMoveUp: () -> Unit = {},
    onMoveDown: () -> Unit = {},
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = { if (!moving) onClick() },
                onLongClick = onLongClick,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
    ) {
        // A quality is hidden from the same eye a server is: the same three choices, the same rule.
        // The downloaded episode is the exception: its title is one constant for every download of
        // every series, so hiding it wrote a rule that hid the downloaded episode of the whole
        // series - and, chosen at the global level, of every series.
        if (video.videoTitle != DOWNLOADED_TITLE) {
            VisibilityButton(name = VideoRowLabel.key(video), kind = Visibility.QUALITIES)
        }
        if (noHoster) {
            VideoText(
                video = video,
                selected = selected,
                noHoster = true,
                modifier = Modifier.weight(1f),
                size = size,
                sizeAsked = sizeAsked,
            )
            VideoIcon(
                videoState = videoState,
                noHoster = true,
            )
        } else {
            VideoIcon(
                videoState = videoState,
                noHoster = false,
            )
            VideoText(
                video = video,
                selected = selected,
                noHoster = false,
                modifier = Modifier.weight(1f),
                size = size,
                sizeAsked = sizeAsked,
            )
        }
        if (moving) {
            MoveButtons(
                onMoveUp = onMoveUp,
                onMoveDown = onMoveDown,
                canMoveUp = canMoveUp,
                canMoveDown = canMoveDown,
            )
        }
    }
}

@Composable
private fun VideoIcon(
    videoState: Video.State,
    noHoster: Boolean,
) {
    Box(
        modifier = Modifier.size(if (noHoster) 28.dp else 20.dp),
        contentAlignment = Alignment.Center,
    ) {
        when (videoState) {
            Video.State.QUEUE, Video.State.READY -> {}
            Video.State.LOAD_VIDEO -> {
                CircularProgressIndicator(
                    modifier = Modifier.fillMaxSize(),
                    strokeWidth = 2.dp,
                )
            }
            Video.State.ERROR -> {
                Icon(
                    Icons.Default.ErrorOutline,
                    null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun VideoText(
    video: Video,
    selected: Boolean,
    noHoster: Boolean,
    modifier: Modifier = Modifier,
    size: Long? = null,
    sizeAsked: Boolean = false,
) {
    val context = LocalContext.current
    val unknown = stringResource(AYMR.strings.video_size_unknown)
    Text(
        // Every source's rows read the same way: quality, then the link's own name, then the size -
        // and «غير معروف» where the link does not say and nothing can be inferred.
        text = VideoRowLabel.row(
            video = video,
            quality = VideoRowLabel.quality(video) ?: VideoSizeResolver.cachedQuality(video),
            size = size,
            // A null size with the url absent from the sheet's map is still being asked.
            sizeAsked = size != null || sizeAsked,
            sizeFormat = { Formatter.formatShortFileSize(context, it) },
            unknown = unknown,
            downloadedLabel = stringResource(MR.strings.label_downloaded),
        ),
        fontStyle = if (selected) FontStyle.Italic else FontStyle.Normal,
        fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.Normal,
        style = MaterialTheme.typography.bodyMedium,
        color = if (selected) MaterialTheme.colorScheme.primary else Color.Unspecified,
        modifier = modifier
            .padding(
                vertical = if (noHoster) MaterialTheme.padding.small else MaterialTheme.padding.extraSmall,
            ),
    )
}

/** The names a saved order holds, one per line. Empty when he has not moved this list yet. */
private fun savedNames(saved: String): List<String> = saved.split('\n').filter { it.isNotBlank() }

/**
 * The list in the order he put it in. What he ordered comes first in his order, and anything the list
 * gained since follows in the source's own order, so a new server or quality shows up instead of
 * being hidden by an order written before it existed.
 */
internal fun <T> List<T>.inSavedOrder(saved: String, name: (T) -> String): List<T> {
    val order = savedNames(saved)
    if (order.isEmpty()) return this
    val rank = order.withIndex().associate { (index, entry) -> entry to index }
    return sortedBy { rank[name(it)] ?: Int.MAX_VALUE }
}

/**
 * The list with one name moved one place up or down, as the text that is stored. A move past either
 * end changes nothing, and the whole list is written each time so it stays one order and not a set of
 * swaps that depend on the order they arrived in.
 */
internal fun moved(saved: String, names: List<String>, name: String, delta: Int): String {
    val current = names.toMutableList()
    val from = current.indexOf(name)
    if (from < 0) return saved
    val to = from + delta
    if (to !in current.indices) return saved
    current.add(to, current.removeAt(from))
    return current.joinToString("\n")
}

/**
 * The arrangement to store, with the names this episode did not show kept after the ones he ordered.
 *
 * Qualities are arranged by name and one order serves every series, but the list on screen is one
 * episode's. Writing only what he saw dropped every quality this episode did not carry out of the
 * arrangement, and the next series read its own as if he had never ordered anything.
 */
internal fun mergedOrder(stored: String, ordered: String): String {
    val mine = savedNames(ordered)
    val seen = mine.toSet()
    val kept = savedNames(stored).filterNot { it in seen }
    return (mine + kept).joinToString("\n")
}

/** The title a downloaded episode's video carries; the player draws it as the word itself. */
private const val DOWNLOADED_TITLE = "download"
