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
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CropLandscape
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.SwapHoriz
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.mediarouter.app.MediaRouteButton
import com.google.android.gms.cast.framework.CastButtonFactory
import eu.kanade.presentation.cast.CastDevicePickerDialog
import eu.kanade.presentation.util.formatEpisodeNumber
import eu.kanade.tachiyomi.ui.player.Panels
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
 * Every button of the player, in one block at the top right, in the order he chose: lock, rotate,
 * aspect, speed, quality, subtitles, audio, subtitle delay, cover bar, screenshot, cast,
 * picture-in-picture, auto-play, the engine and the more button.
 *
 * The row reads right to left and whatever does not fit continues on the row below it, so no button
 * ever sits off the edge. What belongs to the episode rather than to the player - the length the
 * skip button jumps, skip intro and the chapter name - stays beside the seek bar.
 */
@Composable
fun TopRightPlayerControls(
    playbackSpeed: Float,
    /** False while a cast device that cannot change speed is what is playing: the button is dimmed. */
    speedEnabled: Boolean = true,
    /**
     * The device is still answering: the number on the button is the one he asked for, drawn faint so
     * it reads as not settled yet instead of as a press that did nothing.
     */
    speedPending: Boolean = false,
    autoPlayEnabled: Boolean,
    onToggleAutoPlay: (Boolean) -> Unit,
    subtitleDelaySupported: Boolean,
    qualityChoiceAvailable: Boolean,
    isPipAvailable: Boolean,
    coverBarEnabled: Boolean,
    speedBoostActive: Boolean,
    onLockControls: () -> Unit,
    onCycleRotation: () -> Unit,
    onCycleRotationLongClick: () -> Unit,
    onAspectClick: () -> Unit,
    onAspectLongClick: () -> Unit,
    onSpeedBoostClick: () -> Unit,
    onScreenshotClick: () -> Unit,
    onCoverBarClick: () -> Unit,
    coverBarLocked: Boolean = false,
    onCoverBarLongClick: () -> Unit,
    onPlaybackSpeedChange: (Float) -> Unit,
    onOpenSheet: (Sheets) -> Unit,
    onOpenPanel: (Panels) -> Unit,
    onPipClick: () -> Unit,
    engineType: PlayerEngineType = PlayerEngineType.MEDIA3,
    onSwitchEngine: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    DownwardButtonRow(
        modifier = modifier,
        verticalSpacing = MaterialTheme.padding.small,
    ) {
        ControlsButton(Icons.Default.LockOpen, onClick = onLockControls)
        ControlsButton(
            icon = Icons.Default.ScreenRotation,
            onClick = onCycleRotation,
            onLongClick = onCycleRotationLongClick,
        )
        ControlsButton(
            icon = Icons.Default.AspectRatio,
            onClick = onAspectClick,
            onLongClick = onAspectLongClick,
        )
        // One tap moves the speed a step, and the step is kept for this series: setPlaybackSpeed
        // writes the series' own speed (PlayerViewModel, seriesSpeed), so the next episode opens at
        // it while another series does not. The long press is the 2x boost, which writes nothing,
        // and the speed sheet with its "make it the default" lives in the more sheet.
        // The number is the one the device reports while it casts, so it says the speed the episode
        // is really playing at; on a set with no speed command the button is dimmed and dead rather
        // than live and doing nothing.
        ControlsButton(
            text = stringResource(
                AYMR.strings.player_speed,
                formatEpisodeNumber(playbackSpeed.toDouble()),
            ),
            onClick = {
                val newSpeed = if (playbackSpeed >= 2) 0.25f else playbackSpeed + 0.25f
                onPlaybackSpeedChange(newSpeed)
            },
            onLongClick = onSpeedBoostClick,
            color = when {
                speedBoostActive -> MaterialTheme.colorScheme.primary
                // Asked for, not yet answered: faint until the set says what it is playing at.
                speedPending -> Color.White.copy(alpha = PENDING_ALPHA)
                else -> Color.White
            },
            enabled = speedEnabled,
        )
        if (qualityChoiceAvailable) {
            ControlsButton(
                icon = Icons.Default.HighQuality,
                onClick = { onOpenSheet(Sheets.QualityTracks) },
            )
        }
        ControlsButton(
            icon = Icons.Default.Subtitles,
            onClick = { onOpenSheet(Sheets.SubtitleTracks) },
        )
        ControlsButton(
            icon = Icons.Default.Audiotrack,
            onClick = { onOpenSheet(Sheets.AudioTracks) },
        )
        if (subtitleDelaySupported) {
            ControlsButton(
                text = stringResource(AYMR.strings.player_sheets_sub_delay_title),
                onClick = { onOpenPanel(Panels.SubtitleDelay) },
            )
        }
        ControlsButton(
            icon = Icons.Default.CropLandscape,
            onClick = onCoverBarClick,
            onLongClick = onCoverBarLongClick,
            // Lit while the bar is on the screen, and lit the same way when it is locked: the button
            // is the way back to moving it, so it never looks dead.
            color = if (coverBarEnabled || coverBarLocked) {
                MaterialTheme.colorScheme.primary
            } else {
                Color.White
            },
        )
        ControlsButton(
            icon = Icons.Default.PhotoCamera,
            onClick = onScreenshotClick,
        )
        CastButton(
            modifier = Modifier.padding(horizontal = MaterialTheme.padding.mediumSmall),
        )
        if (isPipAvailable) {
            ControlsButton(
                icon = Icons.Default.PictureInPictureAlt,
                onClick = onPipClick,
            )
        }
        AutoPlaySwitch(
            isChecked = autoPlayEnabled,
            onToggleAutoPlay = onToggleAutoPlay,
            modifier = Modifier
                .padding(horizontal = MaterialTheme.padding.mediumSmall)
                .size(width = 48.dp, height = 24.dp),
        )
        if (onSwitchEngine != null) {
            // The engine this press hands the episode to, spelled out beside the arrows: the two
            // players look identical on screen, so the name is the only honest way to say which one
            // is about to take over.
            Row(
                modifier = Modifier
                    .padding(horizontal = MaterialTheme.padding.mediumSmall)
                    .clickable(onClick = onSwitchEngine),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Default.SwapHoriz,
                    contentDescription = stringResource(AYMR.strings.player_engine_switch),
                    tint = Color.White,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    // The engine this button switches to, under the name the player's own sheet uses:
                    // it read "Exo" here and "Media3" there, and neither was translated.
                    text = if (engineType == PlayerEngineType.MEDIA3) {
                        stringResource(AYMR.strings.player_engine_mpv)
                    } else {
                        stringResource(AYMR.strings.player_engine_media3)
                    },
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall,
                    // The names carry their old forms in brackets, so the label is wider than the
                    // two words it used to be: one line, and the row keeps its place.
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 2.dp),
                )
            }
        }
        ControlsButton(
            icon = Icons.Default.MoreVert,
            onClick = { onOpenSheet(Sheets.More) },
        )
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
        val cap = minOf((maxWidth * 0.62f).toInt(), (total + 1) / 2).coerceAtLeast(1)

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
    var pickerOpen by remember { mutableStateOf(false) }
    var castButton by remember { mutableStateOf<MediaRouteButton?>(null) }

    Box(modifier = modifier) {
        Icon(
            imageVector = Icons.Default.Cast,
            contentDescription = stringResource(AYMR.strings.episode_cast_selected),
            tint = Color.White,
            modifier = Modifier
                .size(24.dp)
                .clickable {
                    // What would stop the cast is said before the TV window opens, so a set is not
                    // picked only to have nothing arrive on it.
                    val refusal = CastController.fileRefusalFor(CastController.playerItem()?.video)
                    if (refusal != null) {
                        Toast.makeText(
                            context,
                            CastController.refusalText(context, refusal),
                            Toast.LENGTH_LONG,
                        ).show()
                    } else {
                        pickerOpen = true
                    }
                },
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
            onDismiss = { pickerOpen = false },
            onGoogleCast = {
                pickerOpen = false
                CastController.markConnecting()
                castButton?.performClick()
            },
        )
    }
}

/**
 * How faint a value is while the device is still answering it. Light enough to read as "on its way",
 * not so light that it reads as a disabled control.
 */
private const val PENDING_ALPHA = 0.6f
