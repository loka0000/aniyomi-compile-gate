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

import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeGestures
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import eu.kanade.tachiyomi.ui.player.Panels
import eu.kanade.tachiyomi.ui.player.PlayerViewModel
import eu.kanade.tachiyomi.ui.player.settings.AudioPreferences
import eu.kanade.tachiyomi.ui.player.settings.GesturePreferences
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import tachiyomi.domain.feature.service.FeaturePreferences
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.math.abs

/**
 * The band at the very top of the player that takes no gesture at all, so a pull on the notification
 * shade opens it cleanly instead of moving the volume or the brightness on the way down.
 *
 * It is the phone's own status bar height, read from the system, and not a fixed band: it used to be
 * a flat 120dp - three or four times a status bar - so taps and long presses near the top of the
 * player never reached the player at all. Holding the top of the screen to run at 2x, which is where
 * a hand naturally rests, did nothing. The status bar is the part the shade is pulled from, so the
 * height of the status bar is the whole of what has to be left alone; everything below it is the
 * player's again. The height comes from the system's own dimension, so it is right in portrait and
 * in landscape, and a display cutout sits inside that same band.
 */
@Composable
private fun topGestureDeadZone(): Dp {
    val context = LocalContext.current
    val density = LocalDensity.current
    val px = remember(context) {
        val resources = context.resources
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        if (id > 0) resources.getDimensionPixelSize(id) else 0
    }
    return with(density) {
        // A phone that states no height still gets the smallest band a pull can start in, rather
        // than a player whose whole top edge turns the volume down.
        (px.takeIf { it > 0 } ?: 24.dp.roundToPx()).toDp()
    }
}

@Composable
fun GestureHandler(
    viewModel: PlayerViewModel,
    interactionSource: MutableInteractionSource,
    modifier: Modifier = Modifier,
) {
    val playerPreferences = remember { Injekt.get<PlayerPreferences>() }
    val gesturesEnabled by remember { Injekt.get<FeaturePreferences>() }.gestures().collectAsState()
    val gesturePreferences = remember { Injekt.get<GesturePreferences>() }
    val audioPreferences = remember { Injekt.get<AudioPreferences>() }

    val panelShown by viewModel.panelShown.collectAsState()
    val allowGesturesInPanels by playerPreferences.allowGestures().collectAsState()
    val duration by viewModel.duration.collectAsState()
    val position by viewModel.pos.collectAsState()
    val controlsShown by viewModel.controlsShown.collectAsState()
    val areControlsLocked by viewModel.areControlsLocked.collectAsState()
    val seekAmount by viewModel.doubleTapSeekAmount.collectAsState()
    val isSeekingForwards by viewModel.isSeekingForwards.collectAsState()

    LaunchedEffect(seekAmount) {
        delay(800)
        viewModel.updateSeekAmount(0)
        viewModel.updateSeekText(null)
        delay(100)
        viewModel.hideSeekBar()
    }

    val gestureVolumeBrightness = gesturePreferences.gestureVolumeBrightness().get()
    val swapVolumeBrightness by gesturePreferences.swapVolumeBrightness().collectAsState()
    val seekGesture by gesturePreferences.gestureHorizontalSeek().collectAsState()
    val preciseSeeking by gesturePreferences.playerSmoothSeek().collectAsState()
    val showSeekbar by gesturePreferences.showSeekBar().collectAsState()
    var isLongPressing by remember { mutableStateOf(false) }
    val currentVolume by viewModel.currentVolume.collectAsState()
    val currentMPVVolume by viewModel.currentMPVVolume.collectAsState()
    val currentBrightness by viewModel.currentBrightness.collectAsState()
    val volumeBoostingCap = audioPreferences.volumeBoostCap().get()
    val haptics = LocalHapticFeedback.current

    Box(
        modifier = modifier
            .fillMaxSize()
            // The side insets used to be taken off this box too, which left a strip along one edge
            // of the screen where the player took no touch at all - on his phone the left one,
            // because that is the side the system reports a navigation or back-gesture inset for in
            // landscape. The gestures now reach both side edges.
            .windowInsetsPadding(WindowInsets.safeGestures.only(WindowInsetsSides.Bottom))
            // The top is the opposite case: that band is left free on purpose, so a pull on the
            // notification shade never turns into a volume or brightness change on its way down.
            .padding(top = topGestureDeadZone())
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = {
                        if (controlsShown) viewModel.hideControls() else viewModel.showControls()
                    },
                    onDoubleTap = {
                        if (!gesturesEnabled || areControlsLocked) return@detectTapGestures
                        if (it.x > size.width * 3 / 5) {
                            if (!isSeekingForwards) viewModel.updateSeekAmount(0)
                            viewModel.handleRightDoubleTap()
                        } else if (it.x < size.width * 2 / 5) {
                            if (isSeekingForwards) viewModel.updateSeekAmount(0)
                            viewModel.handleLeftDoubleTap()
                        } else {
                            viewModel.handleCenterDoubleTap()
                        }
                    },
                    onPress = {
                        if (panelShown != Panels.None && !allowGesturesInPanels) {
                            viewModel.panelShown.update { Panels.None }
                        }
                        val press = PressInteraction.Press(
                            it.copy(x = if (it.x > size.width * 3 / 5) it.x - size.width * 0.6f else it.x),
                        )
                        // A press on its own never seeks. It used to repeat the last double tap for
                        // as long as the seek overlay was up, so the first single tap after a double
                        // tap jumped another ten seconds and the tools never opened. The ten seconds
                        // belong to the double tap alone; a single tap opens or closes the tools.
                        interactionSource.emit(press)
                        tryAwaitRelease()
                        if (isLongPressing) {
                            isLongPressing = false
                            viewModel.stopSpeedBoost()
                        }
                        interactionSource.emit(PressInteraction.Release(press))
                    },
                    onLongPress = {
                        if (!gesturesEnabled || areControlsLocked) return@detectTapGestures
                        if (!isLongPressing) {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            isLongPressing = true
                            // CloudStream's player: hold to run at 2x and let go to go back. The
                            // screenshot options that used to open here are their own button now.
                            viewModel.startSpeedBoost()
                        }
                    },
                )
            }
            .pointerInput(areControlsLocked) {
                if (!gesturesEnabled || !seekGesture || areControlsLocked) return@pointerInput
                var startingPosition = position.toInt()
                var startingX = 0f
                var wasPlayerAlreadyPause = false
                detectHorizontalDragGestures(
                    onDragStart = {
                        startingPosition = position.toInt()
                        startingX = it.x
                        wasPlayerAlreadyPause = viewModel.paused.value
                        viewModel.updateIsSeeking(true)
                    },
                    onDragEnd = {
                        viewModel.updatePlayBackPos(viewModel.seekPosition.value)
                        viewModel.updateIsSeeking(false)
                        viewModel.seekTo(viewModel.seekPosition.value.coerceIn(0f, duration).toInt(), preciseSeeking)
                        viewModel.gestureSeekAmount.update { null }
                        viewModel.hideSeekBar()
                        if (!wasPlayerAlreadyPause) viewModel.unpause()
                    },
                    onDragCancel = {
                        // A seek the system takes away - the back gesture from the edge, or the shade
                        // pulled down over it - leaves the player stuck mid-seek without this: the
                        // controls would stop auto-hiding and the bar would keep a phantom position.
                        viewModel.updateIsSeeking(false)
                        viewModel.gestureSeekAmount.update { null }
                        viewModel.hideSeekBar()
                    },
                ) { change, dragAmount ->
                    if (position <= 0f && dragAmount < 0) return@detectHorizontalDragGestures
                    if (position >= duration && dragAmount > 0) return@detectHorizontalDragGestures
                    calculateNewHorizontalGestureValue(startingPosition, startingX, change.position.x, 0.15f).let {
                        // The label counts whole seconds, so it is only rewritten when that number
                        // changes: a drag that fires sixty times a second used to write it every
                        // time and recompose the controls with it.
                        val delta = (it - startingPosition)
                            .coerceIn(0 - startingPosition, (duration - startingPosition).toInt())
                        val shown = viewModel.gestureSeekAmount.value
                        if (shown == null || shown.first != startingPosition || shown.second != delta) {
                            viewModel.gestureSeekAmount.update { _ -> Pair(startingPosition, delta) }
                        }
                        viewModel.updateSeekPos(it.toFloat().coerceIn(0f, duration))
                    }

                    if (showSeekbar) viewModel.showSeekBar()
                }
            }
            .pointerInput(areControlsLocked) {
                if (!gesturesEnabled || !gestureVolumeBrightness || areControlsLocked) return@pointerInput
                var startingY = 0f
                var mpvVolumeStartingY = 0f
                var originalVolume = currentVolume
                var originalMPVVolume = currentMPVVolume
                var originalBrightness = currentBrightness
                val brightnessGestureSens = 0.001f
                val volumeGestureSens = 0.001f * viewModel.maxVolume
                val mpvVolumeGestureSens = 0.001f * volumeBoostingCap
                val isIncreasingVolumeBoost: (Float) -> Boolean = {
                    volumeBoostingCap > 0 &&
                        currentVolume == viewModel.maxVolume &&
                        currentMPVVolume - 100 < volumeBoostingCap &&
                        it < 0
                }
                val isDecreasingVolumeBoost: (Float) -> Boolean = {
                    volumeBoostingCap > 0 &&
                        currentVolume == viewModel.maxVolume &&
                        currentMPVVolume - 100 in 1..volumeBoostingCap &&
                        it > 0
                }
                detectVerticalDragGestures(
                    onDragEnd = { startingY = 0f },
                    onDragStart = {
                        startingY = 0f
                        mpvVolumeStartingY = 0f
                        originalVolume = currentVolume
                        originalMPVVolume = currentMPVVolume
                        originalBrightness = currentBrightness
                    },
                ) { change, amount ->
                    val changeVolume: () -> Unit = {
                        if (isIncreasingVolumeBoost(amount) || isDecreasingVolumeBoost(amount)) {
                            if (mpvVolumeStartingY == 0f) {
                                startingY = 0f
                                originalVolume = currentVolume
                                mpvVolumeStartingY = change.position.y
                            }
                            viewModel.changeMPVVolumeTo(
                                calculateNewVerticalGestureValue(
                                    originalMPVVolume,
                                    mpvVolumeStartingY,
                                    change.position.y,
                                    mpvVolumeGestureSens,
                                )
                                    .coerceIn(100..volumeBoostingCap + 100),
                            )
                        } else {
                            if (startingY == 0f) {
                                mpvVolumeStartingY = 0f
                                originalMPVVolume = currentMPVVolume
                                startingY = change.position.y
                            }
                            viewModel.changeVolumeTo(
                                calculateNewVerticalGestureValue(
                                    originalVolume,
                                    startingY,
                                    change.position.y,
                                    volumeGestureSens,
                                ),
                            )
                        }
                        viewModel.displayVolumeSlider()
                    }
                    val changeBrightness: () -> Unit = {
                        if (startingY == 0f) startingY = change.position.y
                        viewModel.changeBrightnessTo(
                            calculateNewVerticalGestureValue(
                                originalBrightness,
                                startingY,
                                change.position.y,
                                brightnessGestureSens,
                            ),
                        )
                        viewModel.displayBrightnessSlider()
                    }
                    if (swapVolumeBrightness) {
                        if (change.position.x > size.width / 2) changeBrightness() else changeVolume()
                    } else {
                        if (change.position.x < size.width / 2) changeBrightness() else changeVolume()
                    }
                }
            },
    )
}

/**
 * What a double tap says: the number of seconds it moved, on the side it moved towards.
 *
 * It used to be three arrows chasing each other on a loop, which ran a fresh animation every frame
 * for as long as the overlay stayed up. That is what made the video stutter. This draws one number
 * once and nothing else: no animation, nothing moving, no frame spent while it is on screen.
 */
@Composable
fun DoubleTapToSeekOvals(
    amount: Int,
    text: String?,
    modifier: Modifier = Modifier,
) {
    // The number says how far, the words say what it is: a bare "10" was a number with no unit, and
    // the sign alone carried the direction. The count is pluralized, so it reads like "-10 ث" in
    // Arabic and "-10 seconds" in English; the sign is added outside the plural.
    val seconds = abs(amount)
    val label = text ?: seconds.takeIf { it != 0 }?.let { count ->
        val spelled = pluralStringResource(AYMR.plurals.player_seek_seconds, count = count, count)
        if (amount > 0) "+$spelled" else "\u2212$spelled"
    }
    if (label != null) {
        // The side of the gesture is physical - a double tap on the right of the screen seeks
        // forward - so the number is placed physically too. End and Start follow the ambient
        // direction, and in an Arabic layout the number appeared on the opposite side of the tap.
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Box(
                modifier = modifier.fillMaxSize(),
                contentAlignment = if (amount > 0) Alignment.CenterEnd else Alignment.CenterStart,
            ) {
                Text(
                    text = label,
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center,
                    color = Color.White,
                    modifier = Modifier.padding(horizontal = 32.dp),
                )
            }
        }
    }
}

fun calculateNewVerticalGestureValue(originalValue: Int, startingY: Float, newY: Float, sensitivity: Float): Int {
    return originalValue + ((startingY - newY) * sensitivity).toInt()
}

fun calculateNewVerticalGestureValue(originalValue: Float, startingY: Float, newY: Float, sensitivity: Float): Float {
    return originalValue + ((startingY - newY) * sensitivity)
}

fun calculateNewHorizontalGestureValue(originalValue: Int, startingX: Float, newX: Float, sensitivity: Float): Int {
    return originalValue + ((newX - startingX) * sensitivity).toInt()
}

fun calculateNewHorizontalGestureValue(originalValue: Float, startingX: Float, newX: Float, sensitivity: Float): Float {
    return originalValue + ((newX - startingX) * sensitivity)
}
