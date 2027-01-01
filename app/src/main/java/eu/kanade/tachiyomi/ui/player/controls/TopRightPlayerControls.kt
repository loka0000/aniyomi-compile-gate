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

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CropLandscape
import androidx.compose.material.icons.filled.Forward
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.mediarouter.app.MediaRouteButton
import com.google.android.gms.cast.framework.CastButtonFactory
import eu.kanade.presentation.cast.CastDevicePickerDialog
import eu.kanade.presentation.util.formatEpisodeNumber
import eu.kanade.tachiyomi.ui.player.Panels
import eu.kanade.tachiyomi.ui.player.PlayerAction
import eu.kanade.tachiyomi.ui.player.PlayerOwnDropdown
import eu.kanade.tachiyomi.ui.player.Sheets
import eu.kanade.tachiyomi.ui.player.cast.CastController
import eu.kanade.tachiyomi.ui.player.controls.components.AutoPlaySwitch
import eu.kanade.tachiyomi.ui.player.controls.components.ControlsButton
import eu.kanade.tachiyomi.ui.player.engine.PlayerEngineType
import tachiyomi.domain.feature.service.FeaturePreferences
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * The options he keeps on the player's screen, in one block at the top right, and the way into the
 * list of the rest.
 *
 * The block used to be written out by hand and its buttons each did something different under a long
 * press. Now it draws the actions he pinned, in the order he pinned them, and a long press means one
 * thing only: «إخفاء».
 */
@Composable
fun TopRightPlayerControls(
    playbackSpeed: Float,
    speedEnabled: Boolean = true,
    speedPending: Boolean = false,
    autoPlayEnabled: Boolean,
    subtitleDelaySupported: Boolean,
    qualityChoiceAvailable: Boolean,
    isPipAvailable: Boolean,
    coverBarEnabled: Boolean,
    speedBoostActive: Boolean,
    coverBarLocked: Boolean = false,
    engineType: PlayerEngineType = PlayerEngineType.MEDIA3,
    engineSwitchAvailable: Boolean = false,
    /** The options he keeps on the screen, in the order this strip draws them. */
    pinnedActions: List<PlayerAction>,
    /** What a press does, whichever place it is pressed from. */
    onRunAction: (PlayerAction) -> Unit,
    /** The only thing a long press does here: take the option off the screen. */
    onUnpinAction: (PlayerAction) -> Unit,
    /** The way into the list of everything that is not on the screen. */
    onOpenActions: () -> Unit,
    modifier: Modifier = Modifier,
) {
    DownwardButtonRow(
        modifier = modifier,
        verticalSpacing = MaterialTheme.padding.small,
    ) {
        pinnedActions.forEach { action ->
            when (action) {
                PlayerAction.Lock -> PinnedAction(action, onUnpinAction) { longPress ->
                    ControlsButton(
                        icon = Icons.Default.LockOpen,
                        onClick = { onRunAction(action) },
                        onLongClick = longPress,
                    )
                }
                // The ratio, the rotation and the way into the list are one button now, drawn once
                // below and never as a pinned option: he never wanted them split, and a long press
                // on the one button opens the list instead of hiding a pinned row.
                PlayerAction.Rotate,
                PlayerAction.Aspect,
                -> Unit
                // The number is the speed the device reports, so it says what the episode is really
                // playing at; on a set with no speed command the button is dimmed and dead rather
                // than live and doing nothing.
                PlayerAction.SpeedStep -> PinnedAction(action, onUnpinAction) { longPress ->
                    ControlsButton(
                        text = stringResource(
                            AYMR.strings.player_speed,
                            formatEpisodeNumber(playbackSpeed.toDouble()),
                        ),
                        onClick = { onRunAction(action) },
                        onLongClick = longPress,
                        color = when {
                            speedBoostActive -> MaterialTheme.colorScheme.primary
                            // Asked for, not yet answered: faint until the set says what it plays at.
                            speedPending -> Color.White.copy(alpha = PENDING_ALPHA)
                            else -> Color.White
                        },
                        enabled = speedEnabled,
                    )
                }
                PlayerAction.Quality -> if (qualityChoiceAvailable) {
                    PinnedAction(action, onUnpinAction) { longPress ->
                        ControlsButton(
                            icon = Icons.Default.HighQuality,
                            onClick = { onRunAction(action) },
                            onLongClick = longPress,
                        )
                    }
                }
                PlayerAction.Subtitles -> PinnedAction(action, onUnpinAction) { longPress ->
                    ControlsButton(
                        icon = Icons.Default.Subtitles,
                        onClick = { onRunAction(action) },
                        onLongClick = longPress,
                    )
                }
                PlayerAction.Audio -> PinnedAction(action, onUnpinAction) { longPress ->
                    ControlsButton(
                        icon = Icons.Default.Audiotrack,
                        onClick = { onRunAction(action) },
                        onLongClick = longPress,
                    )
                }
                PlayerAction.SubtitleDelay -> if (subtitleDelaySupported) {
                    PinnedAction(action, onUnpinAction) { longPress ->
                        ControlsButton(
                            text = stringResource(AYMR.strings.player_sheets_sub_delay_title),
                            onClick = { onRunAction(action) },
                            onLongClick = longPress,
                        )
                    }
                }
                PlayerAction.CoverBar -> PinnedAction(action, onUnpinAction) { longPress ->
                    ControlsButton(
                        icon = Icons.Default.CropLandscape,
                        onClick = { onRunAction(action) },
                        onLongClick = longPress,
                        // Lit while the bar is on the screen, and lit the same way when it is locked:
                        // the button is the way back to moving it, so it never looks dead.
                        color = if (coverBarEnabled || coverBarLocked) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            Color.White
                        },
                    )
                }
                PlayerAction.Screenshot -> PinnedAction(action, onUnpinAction) { longPress ->
                    ControlsButton(
                        icon = Icons.Default.PhotoCamera,
                        onClick = { onRunAction(action) },
                        onLongClick = longPress,
                    )
                }
                PlayerAction.Cast -> CastButton(
                    modifier = Modifier.padding(horizontal = MaterialTheme.padding.mediumSmall),
                )
                PlayerAction.Pip -> if (isPipAvailable) {
                    PinnedAction(action, onUnpinAction) { longPress ->
                        ControlsButton(
                            icon = Icons.Default.PictureInPictureAlt,
                            onClick = { onRunAction(action) },
                            onLongClick = longPress,
                        )
                    }
                }
                // The switch and the engine label draw their own shapes, so they take no long press;
                // they are pinned and unpinned from the list, where every option is one row.
                PlayerAction.AutoPlay -> AutoPlaySwitch(
                    isChecked = autoPlayEnabled,
                    onToggleAutoPlay = { onRunAction(PlayerAction.AutoPlay) },
                    modifier = Modifier
                        .padding(horizontal = MaterialTheme.padding.mediumSmall)
                        .size(width = 48.dp, height = 24.dp),
                )
                PlayerAction.EngineSwitch -> if (engineSwitchAvailable) {
                    // The engine this press hands the episode to, spelled out beside the arrows: the
                    // two players look identical on screen, so the name is the only honest way to say
                    // which one is about to take over.
                    Row(
                        modifier = Modifier
                            .padding(horizontal = MaterialTheme.padding.mediumSmall)
                            .clickable { onRunAction(action) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Default.SwapHoriz,
                            contentDescription = stringResource(AYMR.strings.player_engine_switch),
                            tint = Color.White,
                            modifier = Modifier.size(20.dp),
                        )
                        Text(
                            text = if (engineType == PlayerEngineType.MEDIA3) {
                                stringResource(AYMR.strings.player_engine_mpv)
                            } else {
                                stringResource(AYMR.strings.player_engine_media3)
                            },
                            color = Color.White,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(start = 2.dp),
                        )
                    }
                }
                // The boost is a button of its own: it is the one of the pinned rows he reached for
                // on the strip, and it carries its own state - lit while the boost is running.
                PlayerAction.SpeedBoost -> PinnedAction(action, onUnpinAction) { longPress ->
                    ControlsButton(
                        icon = Icons.Default.Forward,
                        onClick = { onRunAction(action) },
                        onLongClick = longPress,
                        color = if (speedBoostActive) MaterialTheme.colorScheme.primary else Color.White,
                    )
                }
                // These live in the list and are pressed there; they are not buttons of the strip,
                // and they are not offered a pin either (PlayerAction.NOT_PINNABLE).
                PlayerAction.RotateScope,
                PlayerAction.AspectScope,
                PlayerAction.CoverBarSettings,
                PlayerAction.More,
                -> Unit
            }
        }
        // The one display button: the ratio, the screen rotation and the way into the list, which
        // were three buttons he never asked for. A tap is the display change - the resize mode, which
        // is what he calls the main display button - and a long press opens the list, where the
        // rotation, the rotation types, the ratio options, the pin and everything else live. It is
        // always on the screen, because it is the only way into the list: a long press of a button
        // that is not there is a list nothing opens.
        ControlsButton(
            icon = Icons.Default.AspectRatio,
            onClick = { onRunAction(PlayerAction.Aspect) },
            onLongClick = onOpenActions,
        )
    }
}

/**
 * One option on the strip, with the only thing a long press does: «إخفاء», which takes it off.
 *
 * Every old long-press behaviour of these buttons is now a row of its own in the list, so a finger
 * held on a button never opens a dialog he did not ask for.
 */
@Composable
private fun PinnedAction(
    action: PlayerAction,
    onUnpin: (PlayerAction) -> Unit,
    content: @Composable (longPress: () -> Unit) -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Box {
        content { menuOpen = true }
        PlayerOwnDropdown(expanded = menuOpen)
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(AYMR.strings.player_action_hide)) },
                onClick = {
                    menuOpen = false
                    onUnpin(action)
                },
            )
        }
    }
}

/**
 * The buttons of one row that fills the width and reads right to left, with whatever does not fit
 * continuing on the row below it instead of leaving the screen. The block is as wide as its widest
 * row and sits against the right edge of the player.
 */
@Composable
private fun DownwardButtonRow(
    modifier: Modifier = Modifier,
    verticalSpacing: Dp = 0.dp,
    content: @Composable () -> Unit,
) {
    Layout(content = content, modifier = modifier) { measurables, constraints ->
        val maxWidth = constraints.maxWidth
        val childConstraints = Constraints(
            minWidth = 0,
            maxWidth = maxWidth,
            minHeight = 0,
            maxHeight = Constraints.Infinity,
        )
        val placeables = measurables.map { it.measure(childConstraints) }

        // Two rows against the right edge, not one row across the whole screen: the title block on
        // the left keeps its width, and the block never grows wider than half the buttons need.
        val total = placeables.sumOf { it.width }
        // Never narrower than the widest button. With a single child - «المزيد» alone, after every
        // pinned action was hidden - the half-of-the-total rule made a 24dp block for a 48dp button,
        // so half of it sat outside the block and could not be pressed.
        val widest = placeables.maxOfOrNull { it.width } ?: 0
        val cap = minOf((maxWidth * 0.62f).toInt(), maxOf((total + 1) / 2, widest)).coerceAtLeast(1)

        val rows = mutableListOf<MutableList<Placeable>>()
        var row = mutableListOf<Placeable>()
        var used = 0
        placeables.forEach { placeable ->
            if (row.isNotEmpty() && used + placeable.width > cap) {
                rows.add(row)
                row = mutableListOf()
                used = 0
            }
            row.add(placeable)
            used += placeable.width
        }
        if (row.isNotEmpty()) rows.add(row)

        val width = (rows.maxOfOrNull { line -> line.sumOf { it.width } } ?: 0).coerceAtMost(cap)
        val spacing = verticalSpacing.roundToPx()
        val rowHeights = rows.map { line -> line.maxOf { it.height } }
        val height = rowHeights.sum() + spacing * (rows.size - 1).coerceAtLeast(0)

        layout(width, height) {
            // Rows go down from the top; inside a row the first button sits at the right edge.
            var y = 0
            rows.forEachIndexed { index, line ->
                var x = width
                line.forEach { placeable ->
                    // A button wider than the block - a long label, a large font - would be placed
                    // at a negative x and land off the left edge of the screen. It stays inside.
                    x = (x - placeable.width).coerceAtLeast(0)
                    placeable.place(x, y)
                }
                y += rowHeights[index] + spacing
            }
        }
    }
}

/**
 * The cast button: the TVs on this network, Google Cast among them.
 *
 * It used to be the Google Cast button by itself, which shows nothing on a set that is not a
 * Chromecast. The window it opens now lists the DLNA sets first and keeps Google Cast as one row, so
 * a TV that only answers DLNA can finally be picked.
 */
@Composable
fun CastButton(modifier: Modifier = Modifier) {
    val castEnabled by remember { Injekt.get<FeaturePreferences>() }.cast().collectAsState()
    if (!castEnabled) return

    val context = LocalContext.current
    // Shared, so the Cast row in the actions sheet opens the same picker this icon does.
    val pickerOpen = CastPickerState.open
    var castButton by remember { mutableStateOf<MediaRouteButton?>(null) }

    Box(modifier = modifier) {
        Icon(
            imageVector = Icons.Default.Cast,
            contentDescription = stringResource(AYMR.strings.episode_cast_selected),
            tint = Color.White,
            modifier = Modifier
                .size(24.dp)
                .clickable { openCastPicker(context) },
        )
        // The Google Cast chooser the window's last row opens. It stays off screen: the window is the
        // one thing he presses, and whichever TV he picks receives what the player is playing now.
        AndroidView(
            factory = { context ->
                MediaRouteButton(context).apply {
                    CastButtonFactory.setUpMediaRouteButton(context, this)
                    castButton = this
                }
            },
            modifier = Modifier.size(1.dp),
        )
    }

    if (pickerOpen) {
        CastDevicePickerDialog(
            item = CastController.playerItem(),
            castQueue = CastController.currentPlayerQueue(),
            fromPlayer = true,
            onDismiss = { CastPickerState.open = false },
            onGoogleCast = {
                CastPickerState.open = false
                CastController.markConnecting()
                castButton?.performClick()
            },
        )
    }
}

/**
 * Whether the cast picker is open, and the one way to open it.
 *
 * The picker used to be a state of the cast icon alone, so the Cast row in the actions sheet - which
 * has no icon of its own to press - did nothing at all.
 */
object CastPickerState {
    var open by mutableStateOf(false)
}

/**
 * Opens the cast picker, or says what would stop the cast before the TV window opens, so a set is not
 * picked only to have nothing arrive on it.
 */
fun openCastPicker(context: android.content.Context) {
    val refusal = CastController.fileRefusalFor(CastController.playerItem()?.video)
    if (refusal != null) {
        Toast.makeText(
            context,
            CastController.refusalText(context, refusal),
            Toast.LENGTH_LONG,
        ).show()
    } else {
        CastPickerState.open = true
    }
}

/**
 * How faint a value is while the device is still answering it. Light enough to read as "on its way",
 * not so light that it reads as a disabled control.
 */
private const val PENDING_ALPHA = 0.6f
