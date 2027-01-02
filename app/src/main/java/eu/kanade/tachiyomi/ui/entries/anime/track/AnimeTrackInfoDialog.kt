package eu.kanade.tachiyomi.ui.entries.anime.track

import android.app.Application
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import cafe.adriel.voyager.core.model.ScreenModel
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.track.anime.interactor.RefreshAnimeTracks
import eu.kanade.domain.track.anime.model.toDbTrack
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.presentation.track.TrackDateSelector
import eu.kanade.presentation.track.TrackItemSelector
import eu.kanade.presentation.track.TrackScoreSelector
import eu.kanade.presentation.track.TrackStatusSelector
import eu.kanade.presentation.track.anime.AnimeTrackInfoDialogHome
import eu.kanade.presentation.track.anime.AnimeTrackerSearch
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.anime.AnimeGuide
import eu.kanade.tachiyomi.data.anime.AnimeParts
import eu.kanade.tachiyomi.data.track.AnimeTracker
import eu.kanade.tachiyomi.data.track.DeletableAnimeTracker
import eu.kanade.tachiyomi.data.track.EnhancedAnimeTracker
import eu.kanade.tachiyomi.data.track.ExtraTrackLink
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.model.AnimeTrackSearch
import eu.kanade.tachiyomi.data.track.seasonInTitle
import eu.kanade.tachiyomi.data.track.toTrack
import eu.kanade.tachiyomi.util.lang.convertEpochMillisZone
import eu.kanade.tachiyomi.util.system.copyToClipboard
import eu.kanade.tachiyomi.util.system.openInBrowser
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchNonCancellable
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.track.anime.interactor.DeleteAnimeTrack
import tachiyomi.domain.track.anime.interactor.GetAnimeTracks
import tachiyomi.domain.track.anime.model.AnimeTrack
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.LabeledCheckbox
import tachiyomi.presentation.core.components.material.AlertDialogContent
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import tachiyomi.domain.track.anime.model.AnimeTrack as DbAnimeTrack

data class AnimeTrackInfoDialogHomeScreen(
    private val animeId: Long,
    private val animeTitle: String,
    private val sourceId: Long,
    /** The entry's Latin title, taken from the entry itself: the tracker's search runs on it. */
    private val searchTitle: String = "",
) : Screen() {
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val context = LocalContext.current
        val screenModel = rememberScreenModel { Model(animeId, sourceId) }

        val dateFormat = remember {
            UiPreferences.dateFormat(
                Injekt.get<UiPreferences>().dateFormat().get(),
            )
        }
        val state by screenModel.state.collectAsState()

        AnimeTrackInfoDialogHome(
            animeId = animeId,
            animeTitle = animeTitle,
            trackItems = state.trackItems,
            dateFormat = dateFormat,
            onStatusClick = {
                navigator.push(
                    TrackStatusSelectorScreen(
                        track = it.track!!,
                        serviceId = it.tracker.id,
                    ),
                )
            },
            onEpisodeClick = {
                navigator.push(
                    TrackEpisodeSelectorScreen(
                        track = it.track!!,
                        serviceId = it.tracker.id,
                    ),
                )
            },
            onScoreClick = {
                navigator.push(
                    TrackScoreSelectorScreen(
                        track = it.track!!,
                        serviceId = it.tracker.id,
                    ),
                )
            },
            onStartDateEdit = {
                navigator.push(
                    TrackDateSelectorScreen(
                        track = it.track!!,
                        serviceId = it.tracker.id,
                        start = true,
                    ),
                )
            },
            onEndDateEdit = {
                navigator.push(
                    TrackDateSelectorScreen(
                        track = it.track!!,
                        serviceId = it.tracker.id,
                        start = false,
                    ),
                )
            },
            onNewSearch = {
                if (it.tracker is EnhancedAnimeTracker) {
                    screenModel.registerEnhancedTracking(it)
                } else {
                    navigator.push(
                        TrackServiceSearchScreen(
                            animeId = animeId,
                            // A tracker cannot find an Arabic title, so the search runs on the
                            // entry's own Latin title and he picks from the results.
                            initialQuery = it.track?.title ?: searchTitle.ifBlank { animeTitle },
                            currentUrl = it.track?.remoteUrl,
                            serviceId = it.tracker.id,
                        ),
                    )
                }
            },
            onAddEntry = {
                navigator.push(
                    TrackServiceSearchScreen(
                        animeId = animeId,
                        initialQuery = it.track?.title ?: searchTitle.ifBlank { animeTitle },
                        currentUrl = null,
                        serviceId = it.tracker.id,
                        asExtraEntry = true,
                    ),
                )
            },
            onExtraRemoved = screenModel::removeExtra,
            onOpenInBrowser = { openTrackerInBrowser(context, it) },
            onRemoved = {
                navigator.push(
                    TrackerAnimeRemoveScreen(
                        animeId = animeId,
                        track = it.track!!,
                        serviceId = it.tracker.id,
                    ),
                )
            },
            onCopyLink = { context.copyTrackerLink(it) },
            onTogglePrivate = screenModel::togglePrivate,
        )
    }

    /**
     * Opens registered tracker url in browser
     */
    private fun openTrackerInBrowser(context: Context, trackItem: AnimeTrackItem) {
        val url = trackItem.track?.remoteUrl ?: return
        if (url.isNotBlank()) {
            context.openInBrowser(url)
        }
    }

    private fun Context.copyTrackerLink(trackItem: AnimeTrackItem) {
        val url = trackItem.track?.remoteUrl ?: return
        if (url.isNotBlank()) {
            copyToClipboard(url, url)
        }
    }

    private class Model(
        private val animeId: Long,
        private val sourceId: Long,
        private val getTracks: GetAnimeTracks = Injekt.get(),
    ) : StateScreenModel<Model.State>(State()) {

        init {
            screenModelScope.launch {
                refreshTrackers()
            }

            screenModelScope.launch {
                combine(
                    getTracks.subscribe(animeId).catch { logcat(LogPriority.ERROR, it) },
                    ExtraTrackLink.revision,
                ) { tracks, revision -> tracks to revision }
                    .distinctUntilChanged()
                    .map { (tracks, _) -> tracks.mapToTrackItem() }
                    .collectLatest { trackItems ->
                        mutableState.update {
                            it.copy(
                                trackItems = trackItems,
                            )
                        }
                    }
            }
        }

        /** Drops one extra entry and leaves the other entries of that service where they are. */
        fun removeExtra(item: AnimeTrackItem) {
            val extra = item.extra ?: return
            ExtraTrackLink.remove(animeId, extra)
        }

        /** Whether a match is being registered right now, so a second tap cannot register twice. */
        private var registering = false

        fun registerEnhancedTracking(item: AnimeTrackItem) {
            item.tracker as EnhancedAnimeTracker
            if (registering) return
            registering = true
            screenModelScope.launchNonCancellable {
                // The lookup is inside the try, so every way out of this coroutine - a missing
                // entry, a failed match, a crash in the register call - clears the flag. Outside it,
                // a null lookup returned before the finally and left the tracker locked out for the
                // life of the sheet, with nothing on the screen to say why.
                try {
                    val anime = Injekt.get<GetAnime>().await(animeId) ?: run {
                        // A missing entry used to leave the tap doing nothing at all: the flag
                        // was cleared, and nothing was said on the screen.
                        withUIContext { Injekt.get<Application>().toast(AYMR.strings.track_entry_missing) }
                        return@launchNonCancellable
                    }
                    val matchResult = item.tracker.match(anime) ?: throw Exception()
                    item.tracker.animeService.register(matchResult, animeId)
                } catch (e: Exception) {
                    withUIContext { Injekt.get<Application>().toast(MR.strings.error_no_match) }
                } finally {
                    registering = false
                }
            }
        }

        private suspend fun refreshTrackers() {
            val refreshTracks = Injekt.get<RefreshAnimeTracks>()
            val context = Injekt.get<Application>()

            refreshTracks.await(animeId)
                .filter { it.first != null }
                .forEach { (track, e) ->
                    logcat(LogPriority.ERROR, e) {
                        "Failed to refresh track data mangaId=$animeId for service ${track!!.id}"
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

        fun togglePrivate(item: AnimeTrackItem) {
            screenModelScope.launchNonCancellable {
                (item.tracker as? AnimeTracker)?.setRemotePrivate(item.track!!.toDbTrack(), !item.track.private)
            }
        }

        private fun List<AnimeTrack>.mapToTrackItem(): List<AnimeTrackItem> {
            val loggedInTrackers = Injekt.get<TrackerManager>().loggedInTrackers().filter {
                it is AnimeTracker
            }
            val source = Injekt.get<AnimeSourceManager>().getOrStub(sourceId)
            // Show only if the service supports this anime's source
            val services = loggedInTrackers
                .filter { (it as? EnhancedAnimeTracker)?.accept(source) ?: true }
            val rows = services.map { service -> AnimeTrackItem(find { it.trackerId == service.id }, service) }
            // The entries this series holds beside the table's one row per service. They come after
            // the rows, so anything that reads the first entry of a service still finds that row.
            val extras = ExtraTrackLink.get(animeId).mapNotNull { entry ->
                val service = services.firstOrNull { it.id == entry.trackerId } ?: return@mapNotNull null
                AnimeTrackItem(track = entry.toTrack(animeId), tracker = service, extra = entry)
            }
            return rows + extras
        }

        @Immutable
        data class State(
            val trackItems: List<AnimeTrackItem> = emptyList(),
        )
    }
}

private data class TrackStatusSelectorScreen(
    private val track: DbAnimeTrack,
    private val serviceId: Long,
) : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        // The account can be removed while this screen is on the stack, and after process death the
        // trackers may not be loaded yet. Closing the screen is the honest answer; `!!` here was a
        // crash.
        val tracker = Injekt.get<TrackerManager>().get(serviceId)
        if (tracker == null) {
            LaunchedEffect(Unit) { navigator.pop() }
            return
        }
        val screenModel = rememberScreenModel {
            Model(
                track = track,
                tracker = tracker,
            )
        }
        val state by screenModel.state.collectAsState()
        TrackStatusSelector(
            selection = state.selection,
            onSelectionChange = screenModel::setSelection,
            selections = remember { screenModel.getSelections() },
            onConfirm = {
                screenModel.setStatus()
                navigator.pop()
            },
            onDismissRequest = navigator::pop,
        )
    }

    private class Model(
        private val track: DbAnimeTrack,
        private val tracker: Tracker,
    ) : StateScreenModel<Model.State>(State(track.status)) {

        fun getSelections(): Map<Long, StringResource?> {
            return tracker.animeService.getStatusListAnime().associateWith {
                (tracker as? AnimeTracker)?.getStatusForAnime(it)
            }
        }

        fun setSelection(selection: Long) {
            mutableState.update { it.copy(selection = selection) }
        }

        fun setStatus() {
            screenModelScope.launchNonCancellable {
                tracker.animeService.setRemoteAnimeStatus(track.toDbTrack(), state.value.selection)
            }
        }

        @Immutable
        data class State(
            val selection: Long,
        )
    }
}

private data class TrackEpisodeSelectorScreen(
    private val track: DbAnimeTrack,
    private val serviceId: Long,
) : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        // The account can be removed while this screen is on the stack, and after process death the
        // trackers may not be loaded yet. Closing the screen is the honest answer; `!!` here was a
        // crash.
        val tracker = Injekt.get<TrackerManager>().get(serviceId)
        if (tracker == null) {
            LaunchedEffect(Unit) { navigator.pop() }
            return
        }
        val screenModel = rememberScreenModel {
            Model(
                track = track,
                tracker = tracker,
            )
        }
        val state by screenModel.state.collectAsState()

        TrackItemSelector(
            selection = state.selection,
            onSelectionChange = screenModel::setSelection,
            range = remember { screenModel.getRange() },
            onConfirm = {
                screenModel.setEpisode()
                navigator.pop()
            },
            onDismissRequest = navigator::pop,
            isManga = false,
        )
    }

    private class Model(
        private val track: DbAnimeTrack,
        private val tracker: Tracker,
    ) : StateScreenModel<Model.State>(State(track.lastEpisodeSeen.toInt())) {

        fun getRange(): Iterable<Int> {
            val endRange = if (track.totalEpisodes > 0) {
                track.totalEpisodes
            } else {
                10000
            }
            return 0..endRange.toInt()
        }

        fun setSelection(selection: Int) {
            mutableState.update { it.copy(selection = selection) }
        }

        fun setEpisode() {
            screenModelScope.launchNonCancellable {
                tracker.animeService.setRemoteLastEpisodeSeen(
                    track.toDbTrack(),
                    state.value.selection,
                )
            }
        }

        @Immutable
        data class State(
            val selection: Int,
        )
    }
}

private data class TrackScoreSelectorScreen(
    private val track: DbAnimeTrack,
    private val serviceId: Long,
) : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        // The account can be removed while this screen is on the stack, and after process death the
        // trackers may not be loaded yet. Closing the screen is the honest answer; `!!` here was a
        // crash.
        val tracker = Injekt.get<TrackerManager>().get(serviceId)
        if (tracker == null) {
            LaunchedEffect(Unit) { navigator.pop() }
            return
        }
        val screenModel = rememberScreenModel {
            Model(
                track = track,
                tracker = tracker,
            )
        }
        val state by screenModel.state.collectAsState()

        TrackScoreSelector(
            selection = state.selection,
            onSelectionChange = screenModel::setSelection,
            selections = remember { screenModel.getSelections() },
            onConfirm = {
                screenModel.setScore()
                navigator.pop()
            },
            onDismissRequest = navigator::pop,
        )
    }

    private class Model(
        private val track: DbAnimeTrack,
        private val tracker: Tracker,
    ) : StateScreenModel<Model.State>(State(tracker.animeService.displayScore(track))) {

        fun getSelections(): ImmutableList<String> {
            return tracker.animeService.getScoreList()
        }

        fun setSelection(selection: String) {
            mutableState.update { it.copy(selection = selection) }
        }

        fun setScore() {
            screenModelScope.launchNonCancellable {
                tracker.animeService.setRemoteScore(track.toDbTrack(), state.value.selection)
            }
        }

        @Immutable
        data class State(
            val selection: String,
        )
    }
}

private data class TrackDateSelectorScreen(
    private val track: DbAnimeTrack,
    private val serviceId: Long,
    private val start: Boolean,
) : Screen() {

    @Transient
    private val selectableDates = object : SelectableDates {
        override fun isSelectableDate(utcTimeMillis: Long): Boolean {
            val dateToCheck = Instant.ofEpochMilli(utcTimeMillis)
                .atZone(ZoneOffset.systemDefault())
                .toLocalDate()

            if (dateToCheck > LocalDate.now()) {
                // Disallow future dates
                return false
            }

            return if (start && track.finishDate > 0) {
                // Disallow start date to be set later than finish date
                val dateFinished = Instant.ofEpochMilli(track.finishDate)
                    .atZone(ZoneId.systemDefault())
                    .toLocalDate()
                dateToCheck <= dateFinished
            } else if (!start && track.startDate > 0) {
                // Disallow end date to be set earlier than start date
                val dateStarted = Instant.ofEpochMilli(track.startDate)
                    .atZone(ZoneId.systemDefault())
                    .toLocalDate()
                dateToCheck >= dateStarted
            } else {
                // Nothing set before
                true
            }
        }

        override fun isSelectableYear(year: Int): Boolean {
            if (year > LocalDate.now().year) {
                // Disallow future dates
                return false
            }

            return if (start && track.finishDate > 0) {
                // Disallow start date to be set later than finish date
                val dateFinished = Instant.ofEpochMilli(track.finishDate)
                    .atZone(ZoneId.systemDefault())
                    .toLocalDate()
                    .year
                year <= dateFinished
            } else if (!start && track.startDate > 0) {
                // Disallow end date to be set earlier than start date
                val dateStarted = Instant.ofEpochMilli(track.startDate)
                    .atZone(ZoneId.systemDefault())
                    .toLocalDate()
                    .year
                year >= dateStarted
            } else {
                // Nothing set before
                true
            }
        }
    }

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        // The account can be removed while this screen is on the stack, and after process death the
        // trackers may not be loaded yet. Closing the screen is the honest answer; `!!` here was a
        // crash.
        val tracker = Injekt.get<TrackerManager>().get(serviceId)
        if (tracker == null) {
            LaunchedEffect(Unit) { navigator.pop() }
            return
        }
        val screenModel = rememberScreenModel {
            Model(
                track = track,
                tracker = tracker,
                start = start,
            )
        }

        val canRemove = if (start) {
            track.startDate > 0
        } else {
            track.finishDate > 0
        }
        TrackDateSelector(
            title = if (start) {
                stringResource(MR.strings.track_started_reading_date)
            } else {
                stringResource(MR.strings.track_finished_reading_date)
            },
            initialSelectedDateMillis = screenModel.initialSelection,
            selectableDates = selectableDates,
            onConfirm = {
                screenModel.setDate(it)
                navigator.pop()
            },
            onRemove = { screenModel.confirmRemoveDate(navigator) }.takeIf { canRemove },
            onDismissRequest = navigator::pop,
        )
    }

    private class Model(
        private val track: DbAnimeTrack,
        private val tracker: Tracker,
        private val start: Boolean,
    ) : ScreenModel {

        // In UTC
        val initialSelection: Long
            get() {
                val millis =
                    (if (start) track.startDate else track.finishDate)
                        .takeIf { it != 0L }
                        ?: Instant.now().toEpochMilli()
                return millis.convertEpochMillisZone(ZoneOffset.systemDefault(), ZoneOffset.UTC)
            }

        // In UTC
        fun setDate(millis: Long) {
            // Convert to local time
            val localMillis =
                millis.convertEpochMillisZone(ZoneOffset.UTC, ZoneOffset.systemDefault())
            screenModelScope.launchNonCancellable {
                if (start) {
                    tracker.animeService.setRemoteStartDate(track.toDbTrack(), localMillis)
                } else {
                    tracker.animeService.setRemoteFinishDate(track.toDbTrack(), localMillis)
                }
            }
        }

        fun confirmRemoveDate(navigator: Navigator) {
            navigator.push(TrackDateRemoverScreen(track, tracker.id, start))
        }
    }
}

private data class TrackDateRemoverScreen(
    private val track: DbAnimeTrack,
    private val serviceId: Long,
    private val start: Boolean,
) : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        // The account can be removed while this screen is on the stack, and after process death the
        // trackers may not be loaded yet. Closing the screen is the honest answer; `!!` here was a
        // crash.
        val tracker = Injekt.get<TrackerManager>().get(serviceId)
        if (tracker == null) {
            LaunchedEffect(Unit) { navigator.pop() }
            return
        }
        val screenModel = rememberScreenModel {
            Model(
                track = track,
                tracker = tracker,
                start = start,
            )
        }
        AlertDialogContent(
            modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars),
            icon = {
                Icon(
                    imageVector = Icons.Default.Delete,
                    contentDescription = null,
                )
            },
            title = {
                Text(
                    text = stringResource(MR.strings.track_remove_date_conf_title),
                    textAlign = TextAlign.Center,
                )
            },
            text = {
                val serviceName = screenModel.getName()
                Text(
                    text = if (start) {
                        stringResource(MR.strings.track_remove_start_date_conf_text, serviceName)
                    } else {
                        stringResource(MR.strings.track_remove_finish_date_conf_text, serviceName)
                    },
                )
            },
            buttons = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(
                        MaterialTheme.padding.small,
                        Alignment.End,
                    ),
                ) {
                    TextButton(onClick = navigator::pop) {
                        Text(text = stringResource(MR.strings.action_cancel))
                    }
                    FilledTonalButton(
                        onClick = {
                            screenModel.removeDate()
                            navigator.popUntil { it is AnimeTrackInfoDialogHomeScreen }
                        },
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ),
                    ) {
                        Text(text = stringResource(MR.strings.action_remove))
                    }
                }
            },
        )
    }

    private class Model(
        private val track: DbAnimeTrack,
        private val tracker: Tracker,
        private val start: Boolean,
    ) : ScreenModel {

        fun getName() = tracker.name

        fun removeDate() {
            screenModelScope.launchNonCancellable {
                if (start) {
                    tracker.animeService.setRemoteStartDate(track.toDbTrack(), 0)
                } else {
                    tracker.animeService.setRemoteFinishDate(track.toDbTrack(), 0)
                }
            }
        }
    }
}

data class TrackServiceSearchScreen(
    private val animeId: Long,
    private val initialQuery: String,
    private val currentUrl: String?,
    private val serviceId: Long,
    /**
     * True when the result becomes an extra entry beside the service's one row, instead of the row
     * itself: the tracking table is not touched in that case.
     */
    private val asExtraEntry: Boolean = false,
) : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        // The account can be removed while this screen is on the stack, and after process death the
        // trackers may not be loaded yet. Closing the screen is the honest answer; `!!` here was a
        // crash.
        val tracker = Injekt.get<TrackerManager>().get(serviceId)
        if (tracker == null) {
            LaunchedEffect(Unit) { navigator.pop() }
            return
        }
        val screenModel = rememberScreenModel {
            Model(
                animeId = animeId,
                currentUrl = currentUrl,
                initialQuery = initialQuery,
                tracker = tracker,
                asExtraEntry = asExtraEntry,
            )
        }

        val state by screenModel.state.collectAsState()

        val textFieldState = rememberTextFieldState(initialQuery)
        AnimeTrackerSearch(
            state = textFieldState,
            onDispatchQuery = { screenModel.trackingSearch(textFieldState.text.toString()) },
            queryResult = state.queryResult,
            selected = state.selected,
            onSelectedChange = screenModel::updateSelection,
            onConfirmSelection = f@{ private: Boolean ->
                val selected = state.selected ?: return@f
                selected.private = private
                screenModel.registerTracking(selected)
                navigator.pop()
            },
            onDismissRequest = navigator::pop,
            supportsPrivateTracking = screenModel.supportsPrivateTracking,
        )
    }

    private class Model(
        private val animeId: Long,
        private val currentUrl: String? = null,
        initialQuery: String,
        private val tracker: Tracker,
        private val asExtraEntry: Boolean = false,
    ) : StateScreenModel<Model.State>(State()) {

        val supportsPrivateTracking = tracker.supportsPrivateTracking

        init {
            // Run search on first launch
            if (initialQuery.isNotBlank()) {
                trackingSearch(initialQuery)
            }
        }

        fun trackingSearch(query: String) {
            screenModelScope.launch {
                // To show loading state
                mutableState.update { it.copy(queryResult = null, selected = null) }

                val result = withIOContext {
                    try {
                        val results = tracker.animeService.searchAnime(query)
                        Result.success(results)
                    } catch (e: Throwable) {
                        Result.failure(e)
                    }
                }
                mutableState.update { oldState ->
                    oldState.copy(
                        queryResult = result,
                        selected = result.getOrNull()?.find { it.tracking_url == currentUrl },
                    )
                }
            }
        }

        fun registerTracking(item: AnimeTrackSearch) {
            if (asExtraEntry) {
                // Kept beside the table's row, on this device: the service's own entry id is what
                // every later update goes by, so the two entries never share a number.
                ExtraTrackLink.add(
                    animeId,
                    ExtraTrackLink.Entry(
                        trackerId = tracker.id,
                        remoteId = item.remote_id,
                        totalEpisodes = item.total_episodes,
                        lastEpisodeSeen = 0.0,
                        title = item.title,
                        // Placed the way «اربط الكل» places a part: the guide's own season for this
                        // entry first, because a service's title names no season for exactly the
                        // titles this matters for («… Part 2»). A null season sorted last and matched
                        // no season line, so an entry added by hand was stored and never drawn.
                        season = guideSeasonOf(item) ?: seasonInTitle(item.title) ?: nextSeason(),
                    ),
                )
                return
            }
            screenModelScope.launchNonCancellable { tracker.animeService.register(item, animeId) }
        }

        /** The guide's own season for one search result, or null when the guide holds no line for it. */
        private fun guideSeasonOf(item: AnimeTrackSearch): Int? {
            val key = AnimeParts.keyOf(tracker.id) ?: return null
            return runCatching {
                Injekt.get<AnimeGuide>().picks(animeId)
                    .firstOrNull { it.source == key && it.remoteId == item.remote_id }
                    ?.season
            }.getOrNull()
        }

        /**
         * The first season after the ones already linked.
         *
         * A part whose title names no season and that the guide does not hold has to land somewhere
         * the box draws, and one past the last season he has keeps its episodes off season one's
         * line, where they would have been counted into another part's total.
         */
        private fun nextSeason(): Int {
            val stored = runCatching { ExtraTrackLink.get(animeId) }.getOrDefault(emptyList())
            // The guide's own seasons too: on a series whose only link is the tracking row, the
            // store is empty, so a first hand-added part was numbered season 1, landed inside the
            // chain's own season, and was then dropped as one the chain already draws.
            val fromGuide = runCatching {
                Injekt.get<AnimeGuide>().picks(animeId).map { it.season }
            }.getOrDefault(emptyList())
            return (stored.mapNotNull { it.season } + fromGuide).maxOrNull()?.plus(1) ?: 1
        }

        fun updateSelection(selected: AnimeTrackSearch) {
            mutableState.update { it.copy(selected = selected) }
        }

        @Immutable
        data class State(
            val queryResult: Result<List<AnimeTrackSearch>>? = null,
            val selected: AnimeTrackSearch? = null,
        )
    }
}

private data class TrackerAnimeRemoveScreen(
    private val animeId: Long,
    private val track: AnimeTrack,
    private val serviceId: Long,
) : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        // The account can be removed while this screen is on the stack, and after process death the
        // trackers may not be loaded yet. Closing the screen is the honest answer; `!!` here was a
        // crash.
        val tracker = Injekt.get<TrackerManager>().get(serviceId)
        if (tracker == null) {
            LaunchedEffect(Unit) { navigator.pop() }
            return
        }
        val screenModel = rememberScreenModel {
            Model(
                animeId = animeId,
                track = track,
                tracker = tracker,
            )
        }
        val serviceName = screenModel.getName()
        var removeRemoteTrack by remember { mutableStateOf(false) }
        AlertDialogContent(
            modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars),
            icon = {
                Icon(
                    imageVector = Icons.Default.Delete,
                    contentDescription = null,
                )
            },
            title = {
                Text(
                    text = stringResource(MR.strings.track_delete_title, serviceName),
                    textAlign = TextAlign.Center,
                )
            },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                ) {
                    Text(
                        text = stringResource(MR.strings.track_delete_text, serviceName),
                    )
                    if (screenModel.isDeletable()) {
                        LabeledCheckbox(
                            label = stringResource(MR.strings.track_delete_remote_text, serviceName),
                            checked = removeRemoteTrack,
                            onCheckedChange = { removeRemoteTrack = it },
                        )
                    }
                }
            },
            buttons = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(
                        MaterialTheme.padding.small,
                        Alignment.End,
                    ),
                ) {
                    TextButton(onClick = navigator::pop) {
                        Text(text = stringResource(MR.strings.action_cancel))
                    }
                    FilledTonalButton(
                        onClick = {
                            screenModel.unregisterTracking(serviceId)
                            if (removeRemoteTrack) screenModel.deleteAnimeFromService()
                            navigator.pop()
                        },
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ),
                    ) {
                        Text(text = stringResource(MR.strings.action_ok))
                    }
                }
            },
        )
    }

    private class Model(
        private val animeId: Long,
        private val track: AnimeTrack,
        private val tracker: Tracker,
        private val deleteTrack: DeleteAnimeTrack = Injekt.get(),
    ) : ScreenModel {

        fun getName() = tracker.name

        fun isDeletable() = tracker is DeletableAnimeTracker

        fun deleteAnimeFromService() {
            screenModelScope.launchNonCancellable {
                try {
                    (tracker as DeletableAnimeTracker).delete(track)
                } catch (e: Exception) {
                    logcat(LogPriority.ERROR, e) { "Failed to delete anime entry from service" }
                }
            }
        }

        fun unregisterTracking(serviceId: Long) {
            screenModelScope.launchNonCancellable { deleteTrack.await(animeId, serviceId) }
        }
    }
}
