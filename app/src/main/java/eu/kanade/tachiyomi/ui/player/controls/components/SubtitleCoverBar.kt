package eu.kanade.tachiyomi.ui.player.controls.components

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.ui.player.PlayerChangeScope
import eu.kanade.tachiyomi.ui.player.PlayerOwnWindow
import kotlin.math.roundToInt
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource

/**
 * An opaque black bar over the video, for subtitles that are burned into the picture and cannot be
 * turned off. Its size and where it sits are the user's, kept in the player preferences.
 *
 * The bar is placed by its centre, never by an edge: raising its height grows it both ways from the
 * middle instead of pushing it up off the bottom, and a long press on it moves that centre.
 */
@Composable
fun SubtitleCoverBar(
    widthFraction: Float,
    heightFraction: Float,
    centerX: Float,
    centerY: Float,
    movable: Boolean,
    onCenterChange: (Float, Float) -> Unit,
    onTap: () -> Unit = {},
    /** The tap's place across the screen, 0 at the left edge and 1 at the right. */
    onDoubleTap: (fractionX: Float) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val screenWidth = with(density) { maxWidth.toPx() }
        val screenHeight = with(density) { maxHeight.toPx() }
        val barWidth = maxWidth * widthFraction.coerceIn(0.1f, 1f)
        val barHeight = maxHeight * heightFraction.coerceIn(0.02f, 1f)
        val barWidthPx = with(density) { barWidth.toPx() }
        val barHeightPx = with(density) { barHeight.toPx() }

        // Where the bar is while a finger is on it, added to the stored centre. The stored value
        // changes once, when the finger leaves.
        var dragX by remember { mutableFloatStateOf(0f) }
        var dragY by remember { mutableFloatStateOf(0f) }
        // A long press that is released without moving still ends with an up event, and the tap
        // detector would read that as a tap on the video and toggle the controls.
        var longPressed by remember { mutableStateOf(false) }
        val latestCenterX by rememberUpdatedState(centerX)
        val latestCenterY by rememberUpdatedState(centerY)
        val latestOnCenterChange by rememberUpdatedState(onCenterChange)

        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .offset {
                    IntOffset(
                        ((centerX - 0.5f) * screenWidth + dragX).roundToInt(),
                        ((centerY - 0.5f) * screenHeight + dragY).roundToInt(),
                    )
                }
                .size(barWidth, barHeight)
                .background(Color.Black)
                // The pointer handler is only installed when the bar can be moved. Installed always,
                // the bar was a hit target over the middle of the video even when it was locked, and
                // a single tap, a double tap to seek or a long press in that band went to the bar
                // instead of the controls behind it.
                .then(
                    if (!movable) {
                        Modifier
                    } else {
                        Modifier.pointerInput(screenWidth, screenHeight, barWidthPx, barHeightPx) {
                            detectDragGesturesAfterLongPress(
                                onDragStart = {
                                    longPressed = true
                                    dragX = 0f
                                    dragY = 0f
                                },
                                onDrag = { change, amount ->
                                    change.consume()
                                    dragX += amount.x
                                    dragY += amount.y
                                },
                                onDragCancel = {
                                    longPressed = false
                                    dragX = 0f
                                    dragY = 0f
                                },
                                onDragEnd = {
                                    longPressed = false
                                    // The bar keeps its size, so its centre is held far enough from
                                    // the edges that no part of it can leave the screen.
                                    val halfWidth = barWidthPx / 2f / screenWidth
                                    val halfHeight = barHeightPx / 2f / screenHeight
                                    latestOnCenterChange(
                                        (latestCenterX + dragX / screenWidth)
                                            .coerceIn(halfWidth, 1f - halfWidth),
                                        (latestCenterY + dragY / screenHeight)
                                            .coerceIn(halfHeight, 1f - halfHeight),
                                    )
                                    dragX = 0f
                                    dragY = 0f
                                },
                            )
                        }
                        // The bar sits above the gesture layer, and a hit test stops at the
                        // topmost pointer node: while it could be moved, every tap inside its
                        // rectangle was swallowed - no controls, no double-tap seek. The same
                        // gestures are answered here instead.
                        .pointerInput(latestCenterX, widthFraction) {
                            detectTapGestures(
                                onTap = {
                                    if (longPressed) longPressed = false else onTap()
                                },
                                onDoubleTap = { offset ->
                                    // A fraction of the screen, not of the bar: the player decides the
                                    // side with the same 0.4/0.6 thresholds the gesture layer uses,
                                    // and a tap inside a bar at the right edge was arriving as a tap
                                    // at the left.
                                    val left = latestCenterX - widthFraction / 2f
                                    val across = left + (offset.x / size.width) * widthFraction
                                    onDoubleTap(across.coerceIn(0f, 1f))
                                },
                            )
                        }
                    },
                ),
        )
    }
}

/**
 * Asks which value to use, then where the answer is kept: this series, or back to the app-wide value.
 * Nothing is stored until both answers are given, and the app-wide setting is never touched by this
 * dialog - that is the single tap on the button, not the long press.
 *
 * [onReset] is offered beside the values, not after one is picked: clearing a series' own choice used
 * to mean choosing a mode he did not want and then discarding it, which is a way out that reads like a
 * mistake. It clears the series and applies the app-wide value straight away.
 */
@Composable
fun <T> ChoiceScopeDialog(
    titleRes: StringResource,
    choices: List<Pair<T, StringResource>>,
    onSelect: (T, PlayerChangeScope) -> Unit,
    onDismissRequest: () -> Unit,
    onReset: (() -> Unit)? = null,
    /**
     * Whether the pick asks where the answer is kept.
     *
     * The ratio button's long press is the series' own mode by definition, so it asks for the value
     * and keeps it there; the rotation's own picker still asks, because it can also go back to the
     * app-wide value.
     */
    askScope: Boolean = true,
    /** What the reset line says. Its own text where clearing means more than the default. */
    resetLabel: StringResource = AYMR.strings.player_change_scope_default,
    /**
     * What is in force right now, marked in the list.
     *
     * A dialog that cannot show what is set makes a control whose whole point is that it sticks
     * unusable: he opens it to check, and there is nothing to check against.
     */
    selected: T? = null,
) {
    val chosen = remember { mutableStateOf<T?>(null) }
    val picked = chosen.value
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = {
            Text(
                stringResource(
                    if (picked == null) titleRes else AYMR.strings.player_change_scope_title,
                ),
            )
        },
        text = {
            PlayerOwnWindow()
            // The list scrolls, and it is only the list: the title above and the Cancel button below
            // stay where they are. Seven modes did not fit in landscape - the dialog was taller than
            // the space it had, the last two were cut, and there was no way to reach them because the
            // column did not scroll. A mode added to VideoAspect now lands in a list that can always
            // be read to the end, whatever the height of the window.
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                if (picked == null) {
                    choices.forEach { (value, label) ->
                        TextButton(
                            onClick = {
                                if (askScope) {
                                    chosen.value = value
                                } else {
                                    onSelect(value, PlayerChangeScope.Series)
                                }
                            },
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
                            ) {
                                if (value == selected) {
                                    Icon(
                                        imageVector = Icons.Default.Check,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                                Text(stringResource(label))
                            }
                        }
                    }
                    if (onReset != null) {
                        TextButton(onClick = onReset) {
                            Text(stringResource(resetLabel))
                        }
                    }
                } else {
                    PlayerChangeScope.entries.forEach { scope ->
                        TextButton(onClick = { onSelect(picked, scope) }) {
                            Text(stringResource(scope.titleRes))
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismissRequest) {
                Text(stringResource(MR.strings.action_cancel))
            }
        },
    )
}

/**
 * Everything the black bar itself owns: its width, its height, and whether it can be dragged. The
 * moving toggle lives here rather than on the settings page, so the bar stays one feature with one row.
 */
@Composable
fun SubtitleCoverBarDialog(
    width: Float,
    height: Float,
    movable: Boolean,
    locked: Boolean,
    onWidthChange: (Float) -> Unit,
    onHeightChange: (Float) -> Unit,
    onMovableChange: (Boolean) -> Unit,
    onLockedChange: (Boolean) -> Unit,
    onDismissRequest: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(AYMR.strings.player_cover_bar_title)) },
        text = {
            PlayerOwnWindow()
            Column(modifier = Modifier.padding(horizontal = MaterialTheme.padding.small)) {
                Text(stringResource(AYMR.strings.player_cover_bar_width))
                Slider(
                    value = width,
                    onValueChange = onWidthChange,
                    valueRange = 0.1f..1f,
                )
                Text(stringResource(AYMR.strings.player_cover_bar_height))
                Slider(
                    value = height,
                    onValueChange = onHeightChange,
                    valueRange = 0.02f..0.6f,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(AYMR.strings.pref_features_cover_bar_move_title),
                        modifier = Modifier.weight(1f),
                    )
                    Switch(checked = movable, onCheckedChange = onMovableChange)
                }
                // The lock is here, and this window opens whether the bar is locked or not: the
                // switch that freezes the bar cannot be the one that keeps him out of the way to
                // unfreeze it.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = stringResource(AYMR.strings.player_cover_bar_locked))
                        Text(
                            text = stringResource(AYMR.strings.player_cover_bar_locked_hint),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(checked = locked, onCheckedChange = onLockedChange)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismissRequest) {
                Text(stringResource(MR.strings.action_ok))
            }
        },
    )
}
