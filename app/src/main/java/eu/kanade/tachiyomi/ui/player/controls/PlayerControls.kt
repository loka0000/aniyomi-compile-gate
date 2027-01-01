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

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.constraintlayout.compose.ConstraintLayout
import androidx.constraintlayout.compose.Dimension
import eu.kanade.presentation.more.settings.screen.player.custombutton.getButtons
import eu.kanade.presentation.util.formatEpisodeNumber
import eu.kanade.tachiyomi.util.system.toast
import eu.kanade.presentation.theme.playerRippleConfiguration
import eu.kanade.tachiyomi.data.download.anime.VideoSizeResolver
import eu.kanade.tachiyomi.data.tmdb.TmdbClient
import eu.kanade.tachiyomi.ui.player.Dialogs
import eu.kanade.tachiyomi.ui.player.Panels
import eu.kanade.tachiyomi.ui.player.PlayerAction
import eu.kanade.tachiyomi.ui.player.PlayerActivity
import eu.kanade.tachiyomi.ui.player.PlayerChangeScope
import eu.kanade.tachiyomi.ui.player.PlayerOrientation
import eu.kanade.tachiyomi.ui.player.PlayerUpdates
import eu.kanade.tachiyomi.ui.player.PlayerViewModel
import eu.kanade.tachiyomi.ui.player.Sheets
import eu.kanade.tachiyomi.ui.player.VideoAspect
import eu.kanade.tachiyomi.ui.player.controls.components.BrightnessOverlay
import eu.kanade.tachiyomi.ui.player.controls.components.BrightnessSlider
import eu.kanade.tachiyomi.ui.player.controls.components.ChoiceScopeDialog
import eu.kanade.tachiyomi.ui.player.controls.components.ControlsButton
import eu.kanade.tachiyomi.ui.player.controls.components.SeekbarWithTimers
import eu.kanade.tachiyomi.ui.player.controls.components.SubtitleCoverBar
import eu.kanade.tachiyomi.ui.player.controls.components.SubtitleCoverBarDialog
import eu.kanade.tachiyomi.ui.player.controls.components.TextPlayerUpdate
import eu.kanade.tachiyomi.ui.player.controls.components.ThumbnailPreview
import eu.kanade.tachiyomi.ui.player.controls.components.VolumeSlider
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.HosterState
import eu.kanade.tachiyomi.ui.player.settings.AudioPreferences
import eu.kanade.tachiyomi.ui.player.settings.GesturePreferences
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.ui.player.settings.SubtitlePreferences
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.custombuttons.model.CustomButton
import tachiyomi.domain.feature.service.FeaturePreferences
import tachiyomi.domain.tmdb.service.TmdbPreferences
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import tachiyomi.source.local.entries.anime.LocalAnimeSource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

@Suppress("CompositionLocalAllowlist")
val LocalPlayerButtonsClickEvent = staticCompositionLocalOf { {} }

@Composable
fun PlayerControls(
    viewModel: PlayerViewModel,
    onBackPress: () -> Unit,
    modifier: Modifier = Modifier,
    onSwitchEngine: (() -> Unit)? = null,
) {
    val spacing = MaterialTheme.padding
    val playerPreferences = remember { Injekt.get<PlayerPreferences>() }
    val features = remember { Injekt.get<FeaturePreferences>() }
    val gesturePreferences = remember { Injekt.get<GesturePreferences>() }
    val audioPreferences = remember { Injekt.get<AudioPreferences>() }
    val subtitlePreferences = remember { Injekt.get<SubtitlePreferences>() }
    val interactionSource = remember { MutableInteractionSource() }

    val controlsShown by viewModel.controlsShown.collectAsState()
    val engineType by viewModel.engineType.collectAsState()
    val areControlsLocked by viewModel.areControlsLocked.collectAsState()
    val seekBarShown by viewModel.seekBarShown.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    val isLoadingEpisode by viewModel.isLoadingEpisode.collectAsState()
    val duration by viewModel.duration.collectAsState()
    val position by viewModel.pos.collectAsState()
    val seekPosition by viewModel.seekPosition.collectAsState()
    val isSeeking by viewModel.isSeeking.collectAsState()
    val paused by viewModel.paused.collectAsState()
    val gestureSeekAmount by viewModel.gestureSeekAmount.collectAsState()
    val doubleTapSeekAmount by viewModel.doubleTapSeekAmount.collectAsState()
    val seekText by viewModel.seekText.collectAsState()
    val currentChapter by viewModel.currentChapter.collectAsState()
    val indexedChapters by viewModel.chapters.collectAsState()
    val currentBrightness by viewModel.currentBrightness.collectAsState()

    val playerTimeToDisappear by playerPreferences.playerTimeToDisappear().collectAsState()
    var resetControls by remember { mutableStateOf(true) }

    val customButtons by viewModel.customButtons.collectAsState()
    val customButton by viewModel.primaryButton.collectAsState()

    // The resize in force for what is playing, not the app-wide setting: after a 4:3 was chosen for
    // a series the sheet still highlighted «Fit» and the toast said «Fit».
    val aspectRatio = viewModel.currentAspect()
    val coverBarEnabled by playerPreferences.subtitleCoverBarEnabled().collectAsState()
    // The buttons he keeps on the screen. The default is the strip as it was before he could arrange
    // it, so nothing moves until he ticks or unticks something himself.
    val shownActionsPreference = remember { playerPreferences.pinnedPlayerActions() }
    val shownActionNames by shownActionsPreference.collectAsState()
    val toggleShownAction: (PlayerAction) -> Unit = { action ->
        val names = shownActionsPreference.get()
        shownActionsPreference.set(
            if (action.name in names) names - action.name else names + action.name,
        )
    }
    val playbackSpeed by viewModel.playbackSpeed.collectAsState()
    val castSpeed by viewModel.castSpeed.collectAsState()
    val castSpeedLocked by viewModel.castSpeedLocked.collectAsState()
    val castSpeedPending by viewModel.castSpeedPending.collectAsState()
    // What the speed control shows: the rate he just asked for while the set is answering, then the
    // rate the device reports, and his own value when nothing is casting.
    val shownSpeed = castSpeedPending ?: castSpeed ?: playbackSpeed
    val speedBoostActive by viewModel.speedBoostActive.collectAsState()
    val autoPlayEnabled by playerPreferences.autoplayEnabled().collectAsState()
    val playerActivity = LocalContext.current as PlayerActivity
    // The three dialogs a list row opens, declared here because the runner below reaches them.
    var aspectScopeDialogShown by remember { mutableStateOf(false) }
    var rotationScopeDialogShown by remember { mutableStateOf(false) }
    var coverBarDialogShown by remember { mutableStateOf(false) }
    // What every option does, in one place: the strip and the list both come here, so a press means
    // the same thing wherever it is made. An option that opens something leaves the list to it; the
    // rest close it.
    val opensSomething = PlayerAction.OPEN_SOMETHING
    val runPlayerAction: (PlayerAction) -> Unit = { action ->
        when (action) {
            PlayerAction.Lock -> viewModel.lockControls()
            PlayerAction.Rotate -> viewModel.cycleScreenRotations()
            PlayerAction.RotateScope -> rotationScopeDialogShown = true
            // A press walks the app's three modes for the whole app and leaves a series' own choice
            // alone: no scope is the app-wide value plus the episode playing now, which is exactly
            // his rule. The series' own mode is the ratio button's long press, not this.
            PlayerAction.Aspect -> viewModel.changeVideoAspect(nextAspect(viewModel.currentAspect()))
            PlayerAction.SpeedStep -> viewModel.setPlaybackSpeed(
                if (shownSpeed >= 2) 0.25f else shownSpeed + 0.25f,
                tellIfRefused = true,
            )
            PlayerAction.SpeedBoost -> viewModel.toggleSpeedBoost()
            PlayerAction.Quality -> viewModel.showSheet(Sheets.QualityTracks)
            PlayerAction.Subtitles -> viewModel.showSheet(Sheets.SubtitleTracks)
            PlayerAction.Audio -> viewModel.showSheet(Sheets.AudioTracks)
            PlayerAction.SubtitleDelay -> viewModel.showPanel(Panels.SubtitleDelay)
            PlayerAction.CoverBar -> playerPreferences.subtitleCoverBarEnabled().set(!coverBarEnabled)
            PlayerAction.CoverBarSettings -> coverBarDialogShown = true
            PlayerAction.Screenshot -> viewModel.openScreenshotSheet()
            // The cast button draws itself and opens its own chooser.
            PlayerAction.Cast -> Unit
            PlayerAction.Pip -> if (!viewModel.isLoadingEpisode.value) {
                playerActivity.enterPictureInPictureMode(playerActivity.createPipParams())
            }
            PlayerAction.AutoPlay -> viewModel.setAutoPlay(!autoPlayEnabled)
            PlayerAction.EngineSwitch -> onSwitchEngine?.invoke()
            PlayerAction.More -> viewModel.showSheet(Sheets.More)
        }
        if (action !in opensSomething) viewModel.showSheet(Sheets.None)
    }
    var coverBarWidth by remember { mutableFloatStateOf(playerPreferences.subtitleCoverBarWidth().get()) }
    var coverBarHeight by remember { mutableFloatStateOf(playerPreferences.subtitleCoverBarHeight().get()) }
    var coverBarCenterX by remember { mutableFloatStateOf(playerPreferences.subtitleCoverBarCenterX().get()) }
    var coverBarCenterY by remember { mutableFloatStateOf(playerPreferences.subtitleCoverBarCenterY().get()) }
    val coverBarMovable by features.subtitleCoverBarMovable().collectAsState()
    var coverBarLocked by remember { mutableStateOf(playerPreferences.subtitleCoverBarLocked().get()) }
    fun toggleCoverBarLock() {
        coverBarLocked = !coverBarLocked
        playerPreferences.subtitleCoverBarLocked().set(coverBarLocked)
    }
    val chapters = remember(indexedChapters) {
        indexedChapters.map { it.toSegment() }.toImmutableList()
    }

    LaunchedEffect(
        controlsShown,
        paused,
        isSeeking,
        resetControls,
    ) {
        if (controlsShown && !paused && !isSeeking) {
            delay(playerTimeToDisappear.toLong())
            viewModel.hideControls()
        }
    }

    val transparentOverlay by animateFloatAsState(
        if (controlsShown && !areControlsLocked) .8f else 0f,
        animationSpec = playerControlsExitAnimationSpec(),
        label = "controls_transparent_overlay",
    )
    GestureHandler(
        viewModel = viewModel,
        interactionSource = interactionSource,
    )
    // Between the video and the controls: over burned-in subtitles, under every button.
    if (coverBarEnabled) {
        SubtitleCoverBar(
            widthFraction = coverBarWidth,
            heightFraction = coverBarHeight,
            centerX = coverBarCenterX,
            centerY = coverBarCenterY,
            movable = coverBarMovable && !coverBarLocked,
            onCenterChange = { x, y ->
                coverBarCenterX = x
                coverBarCenterY = y
                playerPreferences.subtitleCoverBarCenterX().set(x)
                playerPreferences.subtitleCoverBarCenterY().set(y)
            },
            // The same two gestures the layer under it answers: the bar is above that layer, so a
            // tap inside its rectangle reached nothing else.
            onTap = {
                if (controlsShown) viewModel.hideControls() else viewModel.showControls()
            },
            onDoubleTap = { fraction ->
                if (features.gestures().get() && !areControlsLocked) {
                    when {
                        fraction > 0.6f -> {
                            if (!viewModel.isSeekingForwards.value) viewModel.updateSeekAmount(0)
                            viewModel.handleRightDoubleTap()
                        }
                        fraction < 0.4f -> {
                            if (viewModel.isSeekingForwards.value) viewModel.updateSeekAmount(0)
                            viewModel.handleLeftDoubleTap()
                        }
                        else -> viewModel.handleCenterDoubleTap()
                    }
                }
            },
        )
    }
    // The number leaves on its own a moment after the last tap, so nothing stays on the video.
    LaunchedEffect(doubleTapSeekAmount, seekText) {
        if (doubleTapSeekAmount != 0 || seekText != null) {
            delay(700)
            viewModel.updateSeekAmount(0)
            viewModel.updateSeekText(null)
        }
    }
    DoubleTapToSeekOvals(doubleTapSeekAmount, seekText)
    // The overlay is pinned left to right for the transport row and the seek bar, but the top bar is
    // not transport: the way back and the title belong where reading starts, so they follow the app.
    val appLayoutDirection = LocalLayoutDirection.current
    CompositionLocalProvider(
        LocalRippleConfiguration provides playerRippleConfiguration,
        LocalPlayerButtonsClickEvent provides { resetControls = !resetControls },
        LocalContentColor provides Color.White,
    ) {
        CompositionLocalProvider(
            LocalLayoutDirection provides LayoutDirection.Ltr,
        ) {
            ConstraintLayout(
                modifier = modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            Pair(0f, Color.Black),
                            Pair(.2f, Color.Transparent),
                            Pair(.7f, Color.Transparent),
                            Pair(1f, Color.Black),
                        ),
                        alpha = transparentOverlay,
                    )
                    .padding(horizontal = MaterialTheme.padding.medium),
            ) {
                val (topLeftControls, topRightControls) = createRefs()
                val (volumeSlider, brightnessSlider) = createRefs()
                val unlockControlsButton = createRef()
                val bottomBarControls = createRef()
                val centerControls = createRef()
                val thumbnail = createRef()
                val seekbar = createRef()
                val (playerUpdates) = createRefs()

                val hasNextEpisode by viewModel.hasNextEpisode.collectAsState()
                val hasPreviousEpisode by viewModel.hasPreviousEpisode.collectAsState()
                val isBrightnessSliderShown by viewModel.isBrightnessSliderShown.collectAsState()
                val isVolumeSliderShown by viewModel.isVolumeSliderShown.collectAsState()
                val brightness by viewModel.currentBrightness.collectAsState()
                val volume by viewModel.currentVolume.collectAsState()
                val mpvVolume by viewModel.currentMPVVolume.collectAsState()
                val swapVolumeAndBrightness by gesturePreferences.swapVolumeBrightness().collectAsState()
                val reduceMotion by playerPreferences.reduceMotion().collectAsState()

                LaunchedEffect(volume, mpvVolume, isVolumeSliderShown) {
                    delay(2000)
                    if (isVolumeSliderShown) viewModel.isVolumeSliderShown.update { false }
                }
                LaunchedEffect(brightness, isBrightnessSliderShown) {
                    delay(2000)
                    if (isBrightnessSliderShown) viewModel.isBrightnessSliderShown.update { false }
                }
                AnimatedVisibility(
                    isBrightnessSliderShown,
                    enter =
                    if (!reduceMotion) {
                        slideInHorizontally(playerControlsEnterAnimationSpec()) {
                            if (swapVolumeAndBrightness) -it else it
                        } +
                            fadeIn(
                                playerControlsEnterAnimationSpec(),
                            )
                    } else {
                        fadeIn(playerControlsEnterAnimationSpec())
                    },
                    exit =
                    if (!reduceMotion) {
                        slideOutHorizontally(playerControlsExitAnimationSpec()) {
                            if (swapVolumeAndBrightness) -it else it
                        } +
                            fadeOut(
                                playerControlsExitAnimationSpec(),
                            )
                    } else {
                        fadeOut(playerControlsExitAnimationSpec())
                    },
                    modifier = Modifier.constrainAs(brightnessSlider) {
                        if (swapVolumeAndBrightness) {
                            start.linkTo(parent.start, spacing.medium)
                        } else {
                            end.linkTo(parent.end, spacing.medium)
                        }
                        top.linkTo(parent.top)
                        bottom.linkTo(parent.bottom)
                    },
                ) {
                    BrightnessSlider(
                        brightness = brightness,
                        positiveRange = 0f..1f,
                        negativeRange = 0f..0.75f,
                    )
                }

                AnimatedVisibility(
                    isVolumeSliderShown,
                    enter =
                    if (!reduceMotion) {
                        slideInHorizontally(playerControlsEnterAnimationSpec()) {
                            if (swapVolumeAndBrightness) it else -it
                        } +
                            fadeIn(
                                playerControlsEnterAnimationSpec(),
                            )
                    } else {
                        fadeIn(playerControlsEnterAnimationSpec())
                    },
                    exit =
                    if (!reduceMotion) {
                        slideOutHorizontally(playerControlsExitAnimationSpec()) {
                            if (swapVolumeAndBrightness) it else -it
                        } +
                            fadeOut(
                                playerControlsExitAnimationSpec(),
                            )
                    } else {
                        fadeOut(playerControlsExitAnimationSpec())
                    },
                    modifier = Modifier.constrainAs(volumeSlider) {
                        if (swapVolumeAndBrightness) {
                            end.linkTo(parent.end, spacing.medium)
                        } else {
                            start.linkTo(parent.start, spacing.medium)
                        }
                        top.linkTo(parent.top)
                        bottom.linkTo(parent.bottom)
                    },
                ) {
                    val boostCap by audioPreferences.volumeBoostCap().collectAsState()
                    val displayVolumeAsPercentage by playerPreferences.displayVolPer().collectAsState()
                    VolumeSlider(
                        volume = volume,
                        mpvVolume = mpvVolume,
                        range = 0..viewModel.maxVolume,
                        boostRange = if (boostCap > 0) 0..audioPreferences.volumeBoostCap().get() else null,
                        displayAsPercentage = displayVolumeAsPercentage,
                    )
                }

                val currentPlayerUpdate by viewModel.playerUpdate.collectAsState()
                LaunchedEffect(currentPlayerUpdate, aspectRatio) {
                    if (currentPlayerUpdate is PlayerUpdates.DoubleSpeed || currentPlayerUpdate is PlayerUpdates.None) {
                        return@LaunchedEffect
                    }
                    delay(2000)
                    viewModel.playerUpdate.update { PlayerUpdates.None }
                }
                AnimatedVisibility(
                    currentPlayerUpdate !is PlayerUpdates.None,
                    enter = fadeIn(playerControlsEnterAnimationSpec()),
                    exit = fadeOut(playerControlsExitAnimationSpec()),
                    modifier = Modifier.constrainAs(playerUpdates) {
                        linkTo(parent.start, parent.end)
                        linkTo(parent.top, parent.bottom, bias = 0.2f)
                    },
                ) {
                    when (currentPlayerUpdate) {
                        is PlayerUpdates.DoubleSpeed -> TextPlayerUpdate(
                            stringResource(AYMR.strings.player_badge_double_speed),
                        )
                        is PlayerUpdates.AspectRatio -> TextPlayerUpdate(stringResource(aspectRatio.titleRes))
                        is PlayerUpdates.ShowText -> TextPlayerUpdate(
                            (currentPlayerUpdate as PlayerUpdates.ShowText).value,
                        )
                        is PlayerUpdates.ShowTextResource -> TextPlayerUpdate(
                            stringResource((currentPlayerUpdate as PlayerUpdates.ShowTextResource).textResource),
                        )
                        else -> {}
                    }
                }

                AnimatedVisibility(
                    controlsShown && areControlsLocked,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier.constrainAs(unlockControlsButton) {
                        top.linkTo(parent.top, spacing.medium)
                        start.linkTo(parent.start, spacing.medium)
                    },
                ) {
                    ControlsButton(
                        Icons.Filled.Lock,
                        onClick = { viewModel.unlockControls() },
                    )
                }
                AnimatedVisibility(
                    visible =
                    (controlsShown && !areControlsLocked || gestureSeekAmount != null) ||
                        isLoading ||
                        isLoadingEpisode,
                    enter = fadeIn(playerControlsEnterAnimationSpec()),
                    exit = fadeOut(playerControlsExitAnimationSpec()),
                    modifier = Modifier.constrainAs(centerControls) {
                        end.linkTo(parent.absoluteRight)
                        start.linkTo(parent.absoluteLeft)
                        top.linkTo(parent.top)
                        bottom.linkTo(parent.bottom)
                    },
                ) {
                    val showLoadingCircle by playerPreferences.showLoadingCircle().collectAsState()
                    MiddlePlayerControls(
                        onSeekBackward = { viewModel.seekBy(-10) },
                        onSeekForward = { viewModel.seekBy(10) },
                        hasPreviousEpisode = hasPreviousEpisode,
                        hasNextEpisode = hasNextEpisode,
                        onPreviousEpisode = { viewModel.changeEpisode(previous = true) },
                        onNextEpisode = { viewModel.changeEpisode(previous = false) },
                        isLoading = isLoading,
                        isLoadingEpisode = isLoadingEpisode,
                        controlsShown = controlsShown,
                        areControlsLocked = areControlsLocked,
                        showLoadingCircle = showLoadingCircle,
                        paused = paused,
                        gestureSeekAmount = gestureSeekAmount,
                        onPlayPauseClick = viewModel::pauseUnpause,
                        enter = fadeIn(playerControlsEnterAnimationSpec()),
                        exit = fadeOut(playerControlsExitAnimationSpec()),
                    )
                }

                AnimatedVisibility(
                    visible = (controlsShown || seekBarShown) && !areControlsLocked,
                    enter = if (!reduceMotion) {
                        slideInVertically(playerControlsEnterAnimationSpec()) { it } +
                            fadeIn(playerControlsEnterAnimationSpec())
                    } else {
                        fadeIn(playerControlsEnterAnimationSpec())
                    },
                    exit = if (!reduceMotion) {
                        slideOutVertically(playerControlsExitAnimationSpec()) { it } +
                            fadeOut(playerControlsExitAnimationSpec())
                    } else {
                        fadeOut(playerControlsExitAnimationSpec())
                    },
                    modifier = Modifier.constrainAs(seekbar) {
                        bottom.linkTo(parent.bottom, spacing.medium)
                    },
                ) {
                    val invertDuration by playerPreferences.invertDuration().collectAsState()
                    val readAhead by viewModel.readAhead.collectAsState()
                    val markContextOf = LocalContext.current
                    val globalWatchedFraction by playerPreferences.progressPreference().collectAsState()
                    val playingAnime by viewModel.currentAnime.collectAsState()
                    // This series' own mark when it has one, the app-wide one after it. Kept in
                    // state here so a mark he has just dropped is drawn at once.
                    var seriesWatchedFraction by remember(playingAnime?.id) {
                        mutableStateOf(playingAnime?.let { playerPreferences.seriesProgress(it.id) })
                    }
                    val watchedFraction = seriesWatchedFraction ?: globalWatchedFraction
                    val downloadedFraction by viewModel.downloadFraction.collectAsState()
                    val preciseSeeking by gesturePreferences.playerSmoothSeek().collectAsState()
                    SeekbarWithTimers(
                        playerPosition = position,
                        seekPosition = seekPosition,
                        isGestureSeeking = gestureSeekAmount != null,
                        isSeeking = isSeeking,
                        duration = duration,
                        readAheadValue = readAhead,
                        watchedFraction = watchedFraction,
                        onWatchedMarkChange = { fraction ->
                            viewModel.setSeriesWatchedFraction(fraction)
                            // Dragged off the left end it is no mark of its own, and the app-wide
                            // one comes back: the line says that instead of a number.
                            seriesWatchedFraction = fraction.takeIf { it > 0f }
                            val markContext = markContextOf
                            markContext.toast(
                                if (fraction > 0f) {
                                    markContext.stringResource(
                                        AYMR.strings.player_watched_mark_set,
                                        formatEpisodeNumber(fraction * 100.0),
                                    )
                                } else {
                                    markContext.stringResource(AYMR.strings.player_watched_mark_default)
                                },
                            )
                        },
                        downloadedFraction = downloadedFraction,
                        onValueChange = {
                            viewModel.updateSeekPos(it)
                            viewModel.updateIsSeeking(true)
                        },
                        onValueChangeFinished = {
                            viewModel.updatePlayBackPos(it)
                            viewModel.updateIsSeeking(false)
                            viewModel.seekTo(it.toInt(), preciseSeeking)
                        },
                        timersInverted = Pair(false, invertDuration),
                        durationTimerOnCLick = { playerPreferences.invertDuration().set(!invertDuration) },
                        // The elapsed label has nothing of its own to toggle: a tap on it flipped the
                        // countdown on the other side and left the label he touched unchanged. It is
                        // not a button now, so it neither ripples nor lies about what it does.
                        positionTimerOnClick = null,
                        chapters = chapters,
                    )
                }

                val mediaTitle by viewModel.mediaTitle.collectAsState()
                val animeTitle by viewModel.animeTitle.collectAsState()
                val playingEpisode by viewModel.currentEpisode.collectAsState()
                val playingAnime by viewModel.currentAnime.collectAsState()
                val tmdbEpisodeTitle by produceState<String?>(
                    initialValue = null,
                    animeTitle,
                    playingEpisode?.episode_number,
                    playingAnime?.seasonNumber,
                ) {
                    val preferences = Injekt.get<TmdbPreferences>()
                    val key = TmdbClient.key(preferences.apiKey().get())
                    val number = playingEpisode?.episode_number
                    value = if (key.isBlank() || number == null || !preferences.enabled().get()) {
                        null
                    } else {
                        TmdbClient.episodeName(key, animeTitle, playingAnime?.seasonNumber?.toInt(), number)
                    }
                }
                val currentVideo by viewModel.currentVideo.collectAsState()
                // The size of the stream, asked once for the stream that is playing: a server that
                // will not answer for it leaves the badge off instead of showing a made-up number.
                val playerContext = LocalContext.current
                val videoSize by produceState<String?>(initialValue = null, currentVideo?.videoUrl) {
                    value = null
                    val video = currentVideo ?: return@produceState
                    val bytes = VideoSizeResolver.cached(video)
                        ?: VideoSizeResolver.resolve(viewModel.currentSource.value, video)
                    value = bytes?.let { android.text.format.Formatter.formatFileSize(playerContext, it) }
                }
                AnimatedVisibility(
                    controlsShown && !areControlsLocked,
                    enter = if (!reduceMotion) {
                        // From its own side: the title sits on the left edge, so it slides in from there.
                        slideInHorizontally(playerControlsEnterAnimationSpec()) { -it } +
                            fadeIn(playerControlsEnterAnimationSpec())
                    } else {
                        fadeIn(playerControlsEnterAnimationSpec())
                    },
                    exit = if (!reduceMotion) {
                        slideOutHorizontally(playerControlsExitAnimationSpec()) { -it } +
                            fadeOut(playerControlsExitAnimationSpec())
                    } else {
                        fadeOut(playerControlsExitAnimationSpec())
                    },
                    modifier = Modifier.constrainAs(topLeftControls) {
                        top.linkTo(parent.top, spacing.medium)
                        width = Dimension.fillToConstraints
                        // The way back and the title keep the physical left corner in every language,
                        // and the buttons block keeps the right one: the player is a fixed instrument,
                        // and mirroring it moved the whole set of buttons to the other side. Start and
                        // end follow the interface's direction, so under an Arabic interface they
                        // anchored this block to the right and, with its end bound to the right block's
                        // own start, left it collapsed in the middle of the bar. Absolute edges are
                        // the physical ones and say what is meant here.
                        absoluteLeft.linkTo(parent.absoluteLeft)
                        absoluteRight.linkTo(topRightControls.absoluteLeft)
                    },
                ) {
                    // Left to right whatever the interface direction is: the block is the physical
                    // left corner in every language, and packing it at the layout direction end put
                    // it there only under an Arabic interface.
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        TopLeftPlayerControls(
                            // The interface's own direction, for the way back: the block itself is
                            // laid out LTR so it holds the physical left in every language.
                            layoutDirection = appLayoutDirection,
                            animeTitle = animeTitle,
                            mediaTitle = mediaTitle,
                            tmdbEpisodeTitle = tmdbEpisodeTitle,
                            // The quality of the stream itself. A downloaded file says only that it is
                            // downloaded, so its own word is not read as a quality here.
                            quality = currentVideo?.let { video ->
                                video.resolution?.let { "${it}p" }
                                    ?: video.videoTitle.takeIf { it.isNotBlank() && it != "download" }
                            },
                            size = videoSize,
                            downloaded = currentVideo?.videoTitle == "download",
                            onTitleClick = { viewModel.showEpisodeListDialog() },
                            onRestartClick = { viewModel.seekTo(0) },
                            onBackClick = onBackPress,
                        )
                    }
                }
                // Top right: every button of the player in one block, reading right to left, the
                // row continuing below when it is full.
                val skipIntroButton by viewModel.skipIntroText.collectAsState()
                val customButtonTitle by viewModel.primaryButtonTitle.collectAsState()
                // A video file on this phone has one version and nothing to choose, so the
                // qualities sheet opened with a single row and no quality in it. The button is only
                // offered when there is a choice to make.
                val qualityHosterState by viewModel.hosterState.collectAsState()
                val playingFromFile = isLocalVideo(currentVideo?.videoUrl)
                val qualityChoiceAvailable = remember(qualityHosterState, playingFromFile) {
                    qualityChoiceIsAvailable(qualityHosterState, playingFromFile)
                }
                val activity = LocalContext.current as PlayerActivity
                AnimatedVisibility(
                    controlsShown && !areControlsLocked,
                    enter = if (!reduceMotion) {
                        // The buttons block takes the right corner, so it slides in from there.
                        slideInHorizontally(playerControlsEnterAnimationSpec()) { it } +
                            fadeIn(playerControlsEnterAnimationSpec())
                    } else {
                        fadeIn(playerControlsEnterAnimationSpec())
                    },
                    exit = if (!reduceMotion) {
                        slideOutHorizontally(playerControlsExitAnimationSpec()) { it } +
                            fadeOut(playerControlsExitAnimationSpec())
                    } else {
                        fadeOut(playerControlsExitAnimationSpec())
                    },
                    modifier = Modifier.constrainAs(topRightControls) {
                        top.linkTo(parent.top, spacing.medium)
                        // The buttons block is the right corner in every language: it used to move to
                        // the left under an Arabic interface, which is the flip he saw.
                        end.linkTo(parent.end)
                    },
                ) {
                    TopRightPlayerControls(
                        playbackSpeed = shownSpeed,
                        speedEnabled = !castSpeedLocked,
                        speedPending = castSpeedPending != null,
                        autoPlayEnabled = autoPlayEnabled,
                        engineType = engineType,
                        engineSwitchAvailable = onSwitchEngine != null,
                        subtitleDelaySupported = true,
                        qualityChoiceAvailable = qualityChoiceAvailable,
                        isPipAvailable = activity.isPipSupportedAndEnabled,
                        coverBarEnabled = coverBarEnabled,
                        // The lock had its own parameter that nobody passed, so the button never lit
                        // for a locked bar even though the bar itself was locked.
                        coverBarLocked = coverBarLocked,
                        speedBoostActive = speedBoostActive,
                        shownActions = PlayerAction.shown(shownActionNames),
                        onRunAction = runPlayerAction,
                        onPickAspectForSeries = { aspectScopeDialogShown = true },
                        onRotateSeries = {
                            viewModel.cycleScreenRotations(PlayerChangeScope.Series)
                        },
                        onOpenActions = { viewModel.showSheet(Sheets.PlayerActions) },
                    )
                }
                // Beside the seek bar: only what belongs to this episode.
                AnimatedVisibility(
                    controlsShown && !areControlsLocked,
                    enter = if (!reduceMotion) {
                        slideInVertically(playerControlsEnterAnimationSpec()) { it } +
                            fadeIn(playerControlsEnterAnimationSpec())
                    } else {
                        fadeIn(playerControlsEnterAnimationSpec())
                    },
                    exit = if (!reduceMotion) {
                        slideOutVertically(playerControlsExitAnimationSpec()) { it } +
                            fadeOut(playerControlsExitAnimationSpec())
                    } else {
                        fadeOut(playerControlsExitAnimationSpec())
                    },
                    modifier = Modifier.constrainAs(bottomBarControls) {
                        bottom.linkTo(seekbar.top)
                        start.linkTo(seekbar.start)
                        end.linkTo(seekbar.end)
                    },
                ) {
                    BottomBarPlayerControls(
                        skipIntroButton = skipIntroButton,
                        // mpv Lua script buttons do not exist on Media3.
                        customButton = if (viewModel.isMedia3Engine) null else customButton,
                        customButtonTitle = customButtonTitle,
                        currentChapter = currentChapter?.toSegment(),
                        onSkipIntro = viewModel::onSkipIntro,
                        onSeekBy = { viewModel.seekBy(it) },
                        onOpenSheet = viewModel::showSheet,
                    )
                }

                val thumbnailImage by viewModel.thumbnailImage.collectAsState()
                ThumbnailPreview(
                    visible = isSeeking,
                    image = thumbnailImage,
                    positionS = seekPosition.toLong(),
                    durationS = duration.toLong(),
                    chapters = chapters,
                    modifier = Modifier.fillMaxWidth().constrainAs(thumbnail) {
                        bottom.linkTo(seekbar.top, spacing.medium)
                    },
                )
            }
        }

        val sheetShown by viewModel.sheetShown.collectAsState()
        val dismissSheet by viewModel.dismissSheet.collectAsState()
        val subtitles by viewModel.subtitleTracks.collectAsState()
        val selectedSubtitles by viewModel.selectedSubtitles.collectAsState()
        val audioTracks by viewModel.audioTracks.collectAsState()
        val selectedAudio by viewModel.selectedAudio.collectAsState()
        val isLoadingHosters by viewModel.isLoadingHosters.collectAsState()
        val hosterState by viewModel.hosterState.collectAsState()
        val expandedState by viewModel.hosterExpandedList.collectAsState()
        val selectedHosterVideoIndex by viewModel.selectedHosterVideoIndex.collectAsState()
        val decoder by viewModel.currentDecoder.collectAsState()
        val speed by viewModel.playbackSpeed.collectAsState()
        val translationState by viewModel.translationState.collectAsState()
        val translatedFromLabel by viewModel.translatedFromLabel.collectAsState()
        val subtitleDelayMs by viewModel.subtitleDelayMs.collectAsState()
        val engineState by viewModel.engineState.collectAsState()
        val videoSizes by viewModel.videoSizes.collectAsState()
        val sleepTimerTimeRemaining by viewModel.remainingTime.collectAsState()
        val showSubtitles by subtitlePreferences.screenshotSubtitles().collectAsState()
        val currentSource by viewModel.currentSource.collectAsState()
        val showFailedHosters by playerPreferences.showFailedHosters().collectAsState()
        val emptyHosters by playerPreferences.showEmptyHosters().collectAsState()

        // The list's own rows read the answers the strip's buttons read: a ticked row must never
        // promise a button this video cannot have.
        val sheetVideo by viewModel.currentVideo.collectAsState()
        val qualityChoiceForSheet = qualityChoiceIsAvailable(hosterState, isLocalVideo(sheetVideo?.videoUrl))
        val sheetActivity = LocalContext.current as PlayerActivity
        PlayerSheets(
            sheetShown = sheetShown,
            subtitleDelaySupported = true,
            audioDelaySupported = !viewModel.isMedia3Engine,
            decoderSupported = !viewModel.isMedia3Engine,
            pitchCorrectionSupported = viewModel.isMedia3Engine,
            // The pitch switch's mpv half: the audio chain is libmpv's, and rebuilding it while
            // Media3 plays wrote mpv properties for a player that is not running.
            mpvAudioChain = !viewModel.isMedia3Engine,
            engineState = engineState,
            onPitchCorrectionChange = viewModel::setPitchCorrection,
            onOpenSpeedSheet = { viewModel.showSheet(Sheets.PlaybackSpeed) },
            subtitles = subtitles.toImmutableList(),
            selectedSubtitles = selectedSubtitles.toList().toImmutableList(),
            translationState = translationState,
            translatedFromLabel = translatedFromLabel,
            onTranslate = viewModel::translateSubtitles,
            onAddSubtitle = viewModel::addSubtitle,
            onSelectSubtitle = viewModel::selectSub,
            audioTracks = audioTracks.toImmutableList(),
            selectedAudio = selectedAudio,
            onAddAudio = viewModel::addAudio,
            onSelectAudio = viewModel::selectAudio,

            isLoadingHosters = isLoadingHosters,

            hosterState = hosterState,
            expandedState = expandedState,
            selectedVideoIndex = selectedHosterVideoIndex,
            onClickHoster = viewModel::onHosterClicked,
            onClickVideo = viewModel::onVideoClicked,
            displayHosters = Pair(showFailedHosters, emptyHosters),
            videoSizes = videoSizes,
            sourceId = viewModel.currentAnime.value?.source,

            chapter = currentChapter?.toSegment(),
            chapters = chapters,
            onSeekToChapter = {
                viewModel.selectChapter(it)
                viewModel.dismissSheet()
                viewModel.unpause()
            },
            decoder = decoder,
            onUpdateDecoder = viewModel::updateDecoder,
            speed = castSpeedPending ?: castSpeed ?: speed,
            // What "make it the default" writes: the speed he asked for, not the rate a set that
            // refused one is reporting.
            speedToRemember = speed,
            // False on a cast whose transport has no speed command: the sheet's controls are drawn
            // unavailable instead of moving a number the set never hears.
            speedAdjustable = !castSpeedLocked,
            onSpeedChange = { viewModel.setPlaybackSpeed(it.toFloat(), tellIfRefused = true) },
            aspectRatio = aspectRatio,
            // The same rule as the button: a mode picked from the list is this series' mode.
            onAspectRatioChange = { viewModel.changeVideoAspect(it, PlayerChangeScope.Series) },
            sleepTimerTimeRemaining = sleepTimerTimeRemaining,
            onStartSleepTimer = viewModel::startTimer,
            buttons = if (viewModel.isMedia3Engine) {
                emptyList<CustomButton>().toImmutableList()
            } else {
                customButtons.getButtons().toImmutableList()
            },

            isLocalSource = currentSource?.id == LocalAnimeSource.ID,
            showSubtitles = showSubtitles,
            onToggleShowSubtitles = { subtitlePreferences.screenshotSubtitles().set(it) },
            cachePath = viewModel.cachePath,
            onSetAsArt = viewModel::setAsArt,
            onShare = { viewModel.shareImage(it, viewModel.pos.value.toInt()) },
            onSave = { viewModel.saveImage(it, viewModel.pos.value.toInt()) },
            takeScreenshot = viewModel::takeScreenshot,
            onDismissScreenshot = viewModel::closeScreenshotSheet,
            onOpenPanel = viewModel::showPanel,
            onDismissRequest = { viewModel.showSheet(Sheets.None) },
            dismissSheet = dismissSheet,
            shownActions = shownActionNames,
            autoPlayEnabled = autoPlayEnabled,
            coverBarEnabled = coverBarEnabled,
            speedBoostActive = speedBoostActive,
            engineType = engineType,
            qualityChoiceAvailable = qualityChoiceForSheet,
            isPipAvailable = sheetActivity.isPipSupportedAndEnabled,
            engineSwitchAvailable = onSwitchEngine != null,
            onRunPlayerAction = runPlayerAction,
            onToggleShownAction = toggleShownAction,
        )
        val panel by viewModel.panelShown.collectAsState()
        PlayerPanels(
            panelShown = panel,
            onDismissRequest = { viewModel.showPanel(Panels.None) },
            subtitleDelayMs = if (viewModel.isMedia3Engine) subtitleDelayMs else null,
            onSubtitleDelayChange = viewModel::setSubtitleDelay,
            onSubtitleScaleChange = viewModel::setSubtitleScale,
        )

        val activity = LocalContext.current as PlayerActivity
        val dialog by viewModel.dialogShown.collectAsState()
        val anime by viewModel.currentAnime.collectAsState()
        val playlist by viewModel.currentPlaylist.collectAsState()

        PlayerDialogs(
            dialogShown = dialog,
            episodeDisplayMode = anime?.displayMode,
            episodeList = playlist,
            currentEpisodeIndex = viewModel.getCurrentEpisodeIndex(),
            dateRelativeTime = viewModel.relativeTime,
            dateFormat = viewModel.dateFormat,
            onBookmarkClicked = viewModel::bookmarkEpisode,
            onFillermarkClicked = viewModel::fillermarkEpisode,
            onEpisodeClicked = {
                viewModel.showDialog(Dialogs.None)
                // Routed through the player, so an episode picked while it casts goes to the TV.
                // The list hands no episode when there is nothing to open, and that is not an id
                // to change to.
                it?.let { episodeId -> viewModel.changeEpisodeTo(episodeId) }
            },
            onDismissRequest = { viewModel.showDialog(Dialogs.None) },
        )

        if (aspectScopeDialogShown) {
            ChoiceScopeDialog(
                titleRes = AYMR.strings.player_sheets_aspect_ratio_title,
                // Every mode, from the enum itself: the list used to be written out by hand and
                // fell behind it, and a mode missing from here could never be chosen for an episode
                // or a series at all.
                choices = VideoAspect.entries.map { it to it.titleRes },
                // The long press on the ratio button is this series' own mode, so the picker does
                // not ask where to keep it: the answer is the series, every episode of it.
                askScope = false,
                onSelect = { aspect, scope ->
                    viewModel.changeVideoAspect(aspect, scope)
                    aspectScopeDialogShown = false
                },
                onDismissRequest = { aspectScopeDialogShown = false },
                // The way out of a series' own mode, offered before a mode is picked: it clears the
                // series - both orientations, not only the one he is holding - and the app-wide mode
                // comes back at once. The line says so: it clears the series, not this view.
                resetLabel = AYMR.strings.player_change_scope_clear_series,
                // Marked so he can see what is in force before he changes it.
                selected = viewModel.currentAspect(),
                onReset = {
                    viewModel.changeVideoAspect(viewModel.currentAspect(), PlayerChangeScope.Default)
                    aspectScopeDialogShown = false
                },
            )
        }
        if (rotationScopeDialogShown) {
            ChoiceScopeDialog(
                titleRes = MR.strings.rotation_type,
                // Every rotation the app has, not the two the picker used to offer: a series he set
                // to sensor or free opened the picker with nothing marked, so it could neither show
                // him what he set nor set it back.
                choices = PlayerOrientation.entries.map { it to it.titleRes },
                onSelect = { orientation, scope ->
                    viewModel.changeScreenOrientation(orientation, scope)
                    rotationScopeDialogShown = false
                },
                onDismissRequest = { rotationScopeDialogShown = false },
                // Marked the way the ratio picker is: he can see which rotation a series has before he
                // changes it, instead of opening a list of two with neither of them marked.
                selected = viewModel.currentOrientation(),
                onReset = {
                    viewModel.changeScreenOrientation(
                        viewModel.currentOrientation(),
                        PlayerChangeScope.Default,
                    )
                    rotationScopeDialogShown = false
                },
            )
        }
        // Opened whether the bar is locked or not: the lock's own switch lives in here, so a gate
        // that shut while locked left no way at all to unlock it again.
        if (coverBarDialogShown) {
            SubtitleCoverBarDialog(
                width = coverBarWidth,
                height = coverBarHeight,
                movable = coverBarMovable,
                locked = coverBarLocked,
                onMovableChange = { features.subtitleCoverBarMovable().set(it) },
                onLockedChange = { locked -> if (locked != coverBarLocked) toggleCoverBarLock() },
                // The drag moves the bar on screen and nothing is written down until the dialog is
                // closed: writing on every frame put a preference write behind each pixel.
                onWidthChange = { coverBarWidth = it },
                onHeightChange = { coverBarHeight = it },
                onDismissRequest = {
                    playerPreferences.subtitleCoverBarWidth().set(coverBarWidth)
                    playerPreferences.subtitleCoverBarHeight().set(coverBarHeight)
                    coverBarDialogShown = false
                },
            )
        }

        BrightnessOverlay(
            brightness = currentBrightness,
        )
    }
}

/**
 * Whether the qualities sheet has anything to offer: a video file on this phone has one version and
 * nothing to choose. The strip's button and the list's own row read this one rule, so a ticked row can
 * never promise a button the strip refuses to draw.
 */
fun qualityChoiceIsAvailable(hosterState: List<HosterState>, playingFromFile: Boolean): Boolean {
    val readyVideos = hosterState.filterIsInstance<HosterState.Ready>()
    return !playingFromFile ||
        hosterState.isEmpty() ||
        hosterState.any { it is HosterState.Idle || it is HosterState.Loading } ||
        readyVideos.sumOf { it.videoList.size } > 1 ||
        readyVideos.count { it.videoList.isNotEmpty() } > 1
}

/** A file on this phone, as opposed to a stream from a site. */
fun isLocalVideo(url: String?): Boolean = url?.let {
    it.startsWith("content://") || it.startsWith("file://") || it.startsWith("/")
} == true

/**
 * The resize mode a single tap on the resize button walks to: every mode, in the order the enum
 * declares them, back to the first. Read from the enum so a mode added there is walked here.
 */
private fun nextAspect(current: VideoAspect): VideoAspect {
    val modes = VideoAspect.entries
    return modes[(modes.indexOf(current) + 1) % modes.size]
}

fun <T> playerControlsExitAnimationSpec(): FiniteAnimationSpec<T> = tween(
    durationMillis = 300,
    easing = FastOutSlowInEasing,
)

fun <T> playerControlsEnterAnimationSpec(): FiniteAnimationSpec<T> = tween(
    durationMillis = 100,
    easing = LinearOutSlowInEasing,
)
