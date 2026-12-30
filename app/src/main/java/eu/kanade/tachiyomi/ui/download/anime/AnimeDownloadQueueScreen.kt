package eu.kanade.tachiyomi.ui.download.anime

import android.view.LayoutInflater
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddLink
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ViewCompat
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.LinearLayoutManager
import eu.kanade.presentation.download.SocialDownloadDialog
import eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload
import eu.kanade.tachiyomi.databinding.DownloadListBinding
import eu.kanade.tachiyomi.ui.download.UnresolvedQueueNotice
import eu.kanade.tachiyomi.ui.download.UnresolvedRowsRow
import kotlinx.coroutines.CoroutineScope
import tachiyomi.core.common.util.lang.launchUI
import tachiyomi.domain.feature.service.FeaturePreferences
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.math.roundToInt
import tachiyomi.presentation.core.i18n.stringResource as composableStringResource

@Composable
fun AnimeDownloadQueueScreen(
    contentPadding: PaddingValues,
    scope: CoroutineScope,
    screenModel: AnimeDownloadQueueScreenModel,
    downloadList: List<AnimeDownloadHeaderItem>,
    nestedScrollConnection: NestedScrollConnection,
) {
    // The collectors below run on this composition's scope. The model outlives it (it sits in the
    // navigator's store), so the flag has to be given back when that scope dies or they never relaunch.
    DisposableEffect(screenModel) {
        onDispose { screenModel.releaseCollectors() }
    }

    var showSocialDialog by remember { mutableStateOf(false) }
    val socialDownloadsEnabled by remember { Injekt.get<FeaturePreferences>() }.socialDownloads().collectAsState()

    Scaffold(
        floatingActionButton = {
            if (socialDownloadsEnabled) {
                ExtendedFloatingActionButton(
                    text = { Text(composableStringResource(AYMR.strings.social_download_title)) },
                    icon = { Icon(Icons.Default.AddLink, null) },
                    onClick = { showSocialDialog = true },
                )
            }
        },
    ) {
        if (showSocialDialog && socialDownloadsEnabled) {
            SocialDownloadDialog(onDismissRequest = { showSocialDialog = false })
        }
        // The store can hold rows the queue could not resolve this launch: the page said «no downloads»
        // while the overflow still offered «cancel all».
        val storedRowCount by screenModel.storedRowCount.collectAsState()
        val restoring by screenModel.restoring.collectAsState()
        if (downloadList.isEmpty()) {
            // The store has not finished restoring: rows may be about to appear, so the neutral empty
            // state, with no claim about their source and nothing to clear. A blank surface read as a
            // broken page at every cold start; the list appears as soon as the restore finishes.
            if (restoring) {
                // «Loading…», not «No downloads»: the store can hold rows for up to thirty seconds while it
                // restores, and «No downloads» is a claim the page cannot make yet.
                EmptyScreen(
                    stringRes = MR.strings.loading,
                    modifier = Modifier.padding(contentPadding),
                )
                return@Scaffold
            }
            if (storedRowCount == 0) {
                EmptyScreen(
                    stringRes = MR.strings.information_no_downloads,
                    modifier = Modifier.padding(contentPadding),
                )
                return@Scaffold
            }
            UnresolvedQueueNotice(
                count = storedRowCount,
                onClear = screenModel::clearQueue,
                modifier = Modifier.padding(contentPadding),
            )
            return@Scaffold
        }

        val density = LocalDensity.current
        val layoutDirection = LocalLayoutDirection.current
        val left = with(density) { contentPadding.calculateLeftPadding(layoutDirection).toPx().roundToInt() }
        val top = with(density) { contentPadding.calculateTopPadding().toPx().roundToInt() }
        val right = with(density) { contentPadding.calculateRightPadding(layoutDirection).toPx().roundToInt() }
        val bottom = with(density) { contentPadding.calculateBottomPadding().toPx().roundToInt() }

        Column(modifier = Modifier.fillMaxWidth()) {
            val tuningRowEnabled by remember { Injekt.get<FeaturePreferences>() }
                .downloadTuningRow()
                .collectAsState()
            if (tuningRowEnabled) DownloadTuningRow(screenModel)
            // A «Continue» with nothing to continue - every row failed, nothing running - was a dead
            // control that said nothing when pressed. It is offered only when it can do something.
            // Read from the queue rather than from the list on screen, so this row and the downloads tab's
            // floating button answer the same question the same way.
            val hasSomethingToContinue by screenModel.hasSomethingToContinue.collectAsState()
            QueueStopRow(screenModel, hasSomethingToContinue)
            // The rows the store holds that the queue cannot show, beside the rows it can: the notice
            // below only appears when the list is empty, so with one resolvable row the rest used to be
            // invisible, and the only control that cleared them also dropped the visible one.
            val resolvedCount = downloadList.sumOf { it.subItems.size }
            val unresolvedCount = (storedRowCount - resolvedCount).coerceAtLeast(0)
            if (!restoring && unresolvedCount > 0) {
                UnresolvedRowsRow(
                    count = unresolvedCount,
                    onClear = screenModel::clearUnresolvable,
                )
            }
            Box(modifier = Modifier.weight(1f).nestedScroll(nestedScrollConnection)) {
                AndroidView(
                    modifier = Modifier.fillMaxWidth(),
                    factory = { context ->
                        screenModel.controllerBinding = DownloadListBinding.inflate(
                            LayoutInflater.from(context),
                        )
                        screenModel.adapter = AnimeDownloadAdapter(screenModel.listener)
                        screenModel.controllerBinding.root.adapter = screenModel.adapter
                        screenModel.adapter?.isHandleDragEnabled = true
                        screenModel.controllerBinding.root.layoutManager = LinearLayoutManager(
                            context,
                        )

                        ViewCompat.setNestedScrollingEnabled(screenModel.controllerBinding.root, true)

                        // Once, not once per rebuild of this view: the view is removed whenever the list
                        // goes empty, and the factory runs again on the next non-empty list.
                        if (screenModel.claimCollectors()) {
                            scope.launchUI {
                                screenModel.getDownloadStatusFlow()
                                    .collect(screenModel::onStatusChange)
                            }
                            scope.launchUI {
                                screenModel.getDownloadProgressFlow()
                                    .collect(screenModel::onUpdateDownloadedPages)
                            }
                        }

                        screenModel.controllerBinding.root
                    },
                    update = {
                        screenModel.controllerBinding.root
                            .updatePadding(
                                left = left,
                                top = top,
                                right = right,
                                bottom = bottom,
                            )

                        screenModel.adapter?.updateDataSet(downloadList)
                    },
                )
            }
        }
    }
}

/**
 * The two numbers that decide how fast downloads go, right here on the downloads page: how many
 * connections one download opens, and how many episodes are downloaded at the same time. They are
 * the same settings the settings screen has, not a second copy of them.
 */
@Composable
private fun DownloadTuningRow(screenModel: AnimeDownloadQueueScreenModel) {
    var connections by remember { mutableIntStateOf(screenModel.connections()) }
    var slots by remember { mutableIntStateOf(screenModel.slots()) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NumberStepper(
            label = composableStringResource(AYMR.strings.download_connections),
            value = connections,
            range = 1..20,
            onChange = {
                connections = it
                screenModel.setConnections(it)
            },
        )
        Spacer(Modifier.weight(1f))
        NumberStepper(
            label = composableStringResource(AYMR.strings.download_slots),
            value = slots,
            range = 1..10,
            onChange = {
                slots = it
                screenModel.setSlots(it)
            },
        )
    }
}

/**
 * The page's own stop: it stops every download in the queue, and the same button carries on with
 * them. A row's button stops only that row, so the two can never be taken for each other.
 */
@Composable
private fun QueueStopRow(
    screenModel: AnimeDownloadQueueScreenModel,
    hasSomethingToContinue: Boolean,
) {
    // Read from the worker, not from a copy taken when the row was first drawn: the button flipped a
    // remembered boolean and then disagreed with the queue for the rest of the screen's life.
    val running by screenModel.runningFlow.collectAsState(initial = screenModel.isRunning())
    // Nothing running and nothing a «Continue» could lift: every row failed, and pressing it changed
    // nothing and said nothing.
    if (!running && !hasSomethingToContinue) return
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedButton(
            onClick = {
                if (running) screenModel.stopAll() else screenModel.resumeAll()
            },
        ) {
            Icon(
                imageVector = if (running) Icons.Default.Pause else Icons.Default.PlayArrow,
                contentDescription = null,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = composableStringResource(
                    if (running) AYMR.strings.download_stop_all else AYMR.strings.download_resume_all,
                ),
            )
        }
    }
}

/** A number with a minus and a plus, so it is changed where it is read. */
@Composable
private fun NumberStepper(
    label: String,
    value: Int,
    range: IntRange,
    onChange: (Int) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        IconButton(onClick = { onChange(value - 1) }, enabled = value > range.first) {
            Icon(Icons.Default.Remove, contentDescription = null)
        }
        Text(text = value.toString(), style = MaterialTheme.typography.labelLarge)
        IconButton(onClick = { onChange(value + 1) }, enabled = value < range.last) {
            Icon(Icons.Default.Add, contentDescription = null)
        }
    }
}
