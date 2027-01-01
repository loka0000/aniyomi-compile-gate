/*
 * Copyright 2024 Abdallah Mehiz
 * https://github.com/abdallahmehiz/mpvKt
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package eu.kanade.tachiyomi.ui.player.controls

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import dev.vivvvek.seeker.Segment
import eu.kanade.tachiyomi.ui.player.ArtType
import eu.kanade.tachiyomi.ui.player.Decoder
import eu.kanade.tachiyomi.ui.player.Panels
import eu.kanade.tachiyomi.ui.player.PlayerAction
import eu.kanade.tachiyomi.ui.player.PlayerViewModel
import eu.kanade.tachiyomi.ui.player.PlayerViewModel.VideoTrack
import eu.kanade.tachiyomi.ui.player.Sheets
import eu.kanade.tachiyomi.ui.player.VideoAspect
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.AspectRatioSheet
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.AudioTracksSheet
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.ChaptersSheet
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.HosterState
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.MoreSheet
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.PlaybackSpeedSheet
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.PlayerActionsSheet
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.QualitySheet
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.ScreenshotSheet
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.SubtitlesSheet
import eu.kanade.tachiyomi.ui.player.engine.PlayerEngineState
import eu.kanade.tachiyomi.ui.player.engine.PlayerEngineType
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import tachiyomi.domain.custombuttons.model.CustomButton
import tachiyomi.domain.feature.service.FeaturePreferences
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.InputStream

@Composable
fun PlayerSheets(
    sheetShown: Sheets,
    subtitleDelaySupported: Boolean = true,
    audioDelaySupported: Boolean = true,
    decoderSupported: Boolean = false,
    /** Pitch correction is the Media3 engine's: on mpv the switch did nothing when it was drawn. */
    pitchCorrectionSupported: Boolean = true,
    /** Whether the audio chain is libmpv's to rebuild; it is not while Media3 plays. */
    mpvAudioChain: Boolean = false,
    engineState: PlayerEngineState? = null,
    onPitchCorrectionChange: (Boolean) -> Unit = {},

    // subtitles sheet
    subtitles: ImmutableList<VideoTrack>,
    selectedSubtitles: ImmutableList<Int>,
    /** What a translation of the selected subtitle is doing, and how to ask for one. */
    translationState: PlayerViewModel.TranslationState = PlayerViewModel.TranslationState.Idle,
    translatedFromLabel: String? = null,
    onTranslate: () -> Unit = {},
    onAddSubtitle: (Uri) -> Unit,
    onSelectSubtitle: (Int) -> Unit,

    // audio sheet
    audioTracks: ImmutableList<VideoTrack>,
    selectedAudio: Int,
    onAddAudio: (Uri) -> Unit,
    onSelectAudio: (Int) -> Unit,

    // video sheet
    isLoadingHosters: Boolean,
    hosterState: List<HosterState>,
    expandedState: List<Boolean>,
    selectedVideoIndex: Pair<Int, Int>,
    onClickHoster: (Int) -> Unit,
    onClickVideo: (Int, Int) -> Unit,
    displayHosters: Pair<Boolean, Boolean>,
    videoSizes: Map<String, Long?> = emptyMap(),
    /** The extension the servers came from, so each site keeps its own order. */
    sourceId: Long? = null,

    // chapters sheet
    chapter: Segment?,
    chapters: ImmutableList<Segment>,
    onSeekToChapter: (Int) -> Unit,

    // Decoders sheet
    decoder: Decoder,
    onUpdateDecoder: (Decoder) -> Unit,

    // Speed sheet
    speed: Float,
    /**
     * What "make it the default" writes. Kept apart from [speed] while a cast device reports a rate
     * of its own: a set that refused a speed must not turn into the saved one.
     */
    speedToRemember: Float = speed,
    /** False while the cast device has no speed command: the sheet's controls are shown unavailable. */
    speedAdjustable: Boolean = true,
    onSpeedChange: (Float) -> Unit,

    // Aspect ratio sheet
    aspectRatio: VideoAspect,
    onAspectRatioChange: (VideoAspect) -> Unit,

    // More sheet
    sleepTimerTimeRemaining: Int,
    onStartSleepTimer: (Int) -> Unit,
    buttons: ImmutableList<CustomButton>,

    // The list of every option, and which of their buttons are on the screen
    shownActions: Set<String> = emptySet(),
    autoPlayEnabled: Boolean = false,
    coverBarEnabled: Boolean = false,
    speedBoostActive: Boolean = false,
    engineType: PlayerEngineType = PlayerEngineType.MEDIA3,
    qualityChoiceAvailable: Boolean = true,
    subtitleDelaySupported: Boolean = true,
    isPipAvailable: Boolean = true,
    engineSwitchAvailable: Boolean = true,
    onRunPlayerAction: (PlayerAction) -> Unit = {},
    onToggleShownAction: (PlayerAction) -> Unit = {},

    // Screenshot sheet
    isLocalSource: Boolean,
    showSubtitles: Boolean,
    onToggleShowSubtitles: (Boolean) -> Unit,
    cachePath: String,
    onSetAsArt: (ArtType, (() -> InputStream)) -> Unit,
    onShare: (() -> InputStream) -> Unit,
    onSave: (() -> InputStream) -> Unit,
    takeScreenshot: (String, Boolean) -> InputStream,
    onDismissScreenshot: () -> Unit,

    onOpenPanel: (Panels) -> Unit,
    onOpenSpeedSheet: () -> Unit = {},
    onDismissRequest: () -> Unit,
    dismissSheet: Boolean,
) {
    val sizesEnabled by remember { Injekt.get<FeaturePreferences>() }.sizes().collectAsState()
    when (sheetShown) {
        Sheets.None -> {}
        Sheets.SubtitleTracks -> {
            val subtitlesPicker = rememberLauncherForActivityResult(
                ActivityResultContracts.OpenDocument(),
            ) {
                if (it == null) return@rememberLauncherForActivityResult
                onAddSubtitle(it)
            }
            SubtitlesSheet(
                tracks = subtitles.toImmutableList(),
                selectedTracks = selectedSubtitles,
                onSelect = onSelectSubtitle,
                onAddSubtitle = { subtitlesPicker.launch(arrayOf("*/*")) },
                onOpenSubtitleSettings = { onOpenPanel(Panels.SubtitleSettings) },
                onOpenSubtitleDelay = { onOpenPanel(Panels.SubtitleDelay) },
                subtitleDelaySupported = subtitleDelaySupported,
                // The appearance panel is offered on both engines: its size slider is the only writer
                // of pref_sub_scale, which Media3 honours. Its mpv-only cards hide themselves.
                subtitleAppearanceSupported = true,
                translationState = translationState,
                translatedFromLabel = translatedFromLabel,
                onTranslate = onTranslate,
                onDismissRequest = onDismissRequest,
            )
        }

        Sheets.AudioTracks -> {
            val audioPicker = rememberLauncherForActivityResult(
                ActivityResultContracts.OpenDocument(),
            ) {
                if (it == null) return@rememberLauncherForActivityResult
                onAddAudio(it)
            }
            AudioTracksSheet(
                tracks = audioTracks,
                selectedId = selectedAudio,
                onSelect = onSelectAudio,
                onAddAudioTrack = { audioPicker.launch(arrayOf("*/*")) },
                onOpenDelayPanel = { onOpenPanel(Panels.AudioDelay) },
                audioDelaySupported = audioDelaySupported,
                onDismissRequest = onDismissRequest,
            )
        }

        Sheets.QualityTracks -> {
            QualitySheet(
                isLoadingHosters = isLoadingHosters,
                hosterState = hosterState,
                expandedState = expandedState,
                selectedVideoIndex = selectedVideoIndex,
                onClickHoster = onClickHoster,
                onClickVideo = onClickVideo,
                displayHosters = displayHosters,
                videoSizes = if (sizesEnabled) videoSizes else emptyMap(),
                sourceId = sourceId,
                onDismissRequest = onDismissRequest,
                dismissSheet = dismissSheet,
            )
        }

        Sheets.Chapters -> {
            if (chapter == null) return
            ChaptersSheet(
                chapters = chapters,
                currentChapter = chapter,
                onClick = { onSeekToChapter(chapters.indexOf(it)) },
                onDismissRequest = onDismissRequest,
                dismissSheet = dismissSheet,
            )
        }

        Sheets.PlayerActions -> {
            PlayerActionsSheet(
                shownActions = shownActions,
                speed = speed,
                autoPlayEnabled = autoPlayEnabled,
                coverBarEnabled = coverBarEnabled,
                speedBoostActive = speedBoostActive,
                engineType = engineType,
                qualityChoiceAvailable = qualityChoiceAvailable,
                subtitleDelaySupported = subtitleDelaySupported,
                isPipAvailable = isPipAvailable,
                engineSwitchAvailable = engineSwitchAvailable,
                onRunAction = onRunPlayerAction,
                onToggleShown = onToggleShownAction,
                onDismissRequest = onDismissRequest,
            )
        }

        Sheets.More -> {
            MoreSheet(
                selectedDecoder = decoder,
                decoderSupported = decoderSupported,
                engineState = engineState,
                onSelectDecoder = onUpdateDecoder,
                speed = speed,
                onOpenSpeedSheet = onOpenSpeedSheet,
                remainingTime = sleepTimerTimeRemaining,
                onStartTimer = onStartSleepTimer,
                onDismissRequest = onDismissRequest,
                onEnterFiltersPanel = { onOpenPanel(Panels.VideoFilters) },
                customButtons = buttons,
            )
        }

        Sheets.AspectRatio -> {
            AspectRatioSheet(
                current = aspectRatio,
                onSelect = {
                    onAspectRatioChange(it)
                    onDismissRequest()
                },
                onDismissRequest = onDismissRequest,
            )
        }

        Sheets.PlaybackSpeed -> {
            PlaybackSpeedSheet(
                pitchCorrectionSupported = pitchCorrectionSupported,
                onPitchCorrectionChange = onPitchCorrectionChange,
                mpvAudioChain = mpvAudioChain,
                speed = speed,
                speedToRemember = speedToRemember,
                speedAdjustable = speedAdjustable,
                onSpeedChange = onSpeedChange,
                onDismissRequest = onDismissRequest,
            )
        }

        Sheets.Screenshot -> {
            ScreenshotSheet(
                isLocalSource = isLocalSource,
                // The Off row is always there, so «not empty» said every episode had subtitles and
                // the screenshot sheet always offered the subtitle switch.
                hasSubTracks = subtitles.any { it.id >= 0 },
                showSubtitles = showSubtitles,
                onToggleShowSubtitles = onToggleShowSubtitles,
                cachePath = cachePath,
                onSetAsArt = onSetAsArt,
                onShare = onShare,
                onSave = onSave,
                takeScreenshot = takeScreenshot,
                onDismissRequest = onDismissScreenshot,
            )
        }
    }
}
