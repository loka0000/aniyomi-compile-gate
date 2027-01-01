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

package eu.kanade.tachiyomi.ui.player.controls.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlin.math.abs
import kotlin.math.roundToInt
import dev.vivvvek.seeker.Seeker
import dev.vivvvek.seeker.SeekerDefaults
import dev.vivvvek.seeker.Segment
import eu.kanade.tachiyomi.animesource.model.ChapterType
import eu.kanade.tachiyomi.ui.player.controls.LocalPlayerButtonsClickEvent
import `is`.xyz.mpv.Utils
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import tachiyomi.presentation.core.components.material.padding

@Immutable
data class IndexedSegment(
    val name: String,
    val start: Float,
    val color: Color = Color.Unspecified,
    val index: Int = 0,
    val chapterType: ChapterType = ChapterType.Other,
) {
    companion object {
        val Unspecified = IndexedSegment(name = "", start = 0f)
    }

    fun toSegment(): Segment = Segment(name, start, color)
}

@Composable
fun SeekbarWithTimers(
    playerPosition: Float,
    seekPosition: Float,
    isGestureSeeking: Boolean,
    isSeeking: Boolean,
    duration: Float,
    readAheadValue: Float,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: (Float) -> Unit,
    watchedFraction: Float,
    /** Where he dropped the watched mark, in 5% steps; nothing when he did not move it. */
    onWatchedMarkChange: (Float) -> Unit,
    timersInverted: Pair<Boolean, Boolean>,
    /** Null when the elapsed label does nothing, so it is not drawn as something that can be pressed. */
    positionTimerOnClick: (() -> Unit)?,
    durationTimerOnCLick: () -> Unit,
    chapters: ImmutableList<Segment>,
    downloadedFraction: Float = -1f,
    modifier: Modifier = Modifier,
) {
    var internalSeekPosition by remember { mutableFloatStateOf(0f) }
    val position = if (isGestureSeeking) {
        seekPosition
    } else if (isSeeking) {
        internalSeekPosition
    } else {
        playerPosition
    }

    val clickEvent = LocalPlayerButtonsClickEvent.current
    val haptic = LocalHapticFeedback.current
    val playedColor = MaterialTheme.colorScheme.primary
    // The mark being dragged, or null when it is where it is set. A long press on the bar starts a
    // drag only when it lands on the mark itself: the rest of the bar keeps its own gestures.
    var draggedMark by remember { mutableStateOf<Float?>(null) }
    val measurer = rememberTextMeasurer()
    // The number he is looking at while he drags, in the digits the app writes numbers in.
    val dragLabel = draggedMark?.let { fraction ->
        measurer.measure(
            AnnotatedString("%d%%".format((fraction * 100).roundToInt())),
            style = TextStyle(color = Color.White, fontSize = 12.sp),
        )
    }
    Row(
        modifier = modifier
            .height(40.dp)
            .padding(horizontal = MaterialTheme.padding.medium),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        VideoTimer(
            value = position,
            timersInverted.first,
            clickable = positionTimerOnClick != null,
            onClick = {
                clickEvent()
                positionTimerOnClick?.invoke()
            },
            modifier = Modifier.widthIn(min = 50.dp),
        )
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = MaterialTheme.padding.small)
                // The mark's gesture is taken here, on the Initial pass, so it can be taken before
                // the bar's own: a touch near the mark that is held still becomes a drag of the
                // mark, and anything else is left to the seeker untouched. A target of its own over
                // the bar swallowed the bar's taps inside its strip, and taking the drag after the
                // seeker had it scrubbed the video instead.
                .pointerInput(watchedFraction) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        // Any touch on the bar holds the controls open: the auto-hide timer counts
                        // from the last interaction and nothing on the bar used to count, so a slow
                        // adjustment could lose the bar - and this gesture with it - under the finger.
                        clickEvent()
                        val at = (down.position.x / size.width).coerceIn(0f, 1f)
                        // Not the mark: this gesture is not ours, and nothing is consumed.
                        if (abs(at - watchedFraction) > MARK_GRAB) return@awaitEachGesture
                        // The mark owns this gesture from the down: the down and every event after
                        // it are consumed on the Initial pass, so the bar does not seek underneath
                        // his finger - not while the hold is still running, and not after it lands.
                        // An early release is therefore nothing at all, rather than a seek he did
                        // not ask for. This is what the seeker taking the gesture used to look like
                        // from his side: he pressed the mark and the video jumped instead.
                        down.consume()
                        val holdSlop = MARK_HOLD_SLOP.toPx()
                        val grabbed = try {
                            withTimeout(viewConfiguration.longPressTimeoutMillis) {
                                // How far the finger has come from where it landed, not how far it
                                // moved in the last frame: one frame of a normal drag is a few dp,
                                // so a per-event test never saw a drag at all and took over a scrub
                                // that had started on the mark half a second in.
                                var far = false
                                while (!far) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    event.changes.forEach { it.consume() }
                                    if (event.changes.any { it.changedToUpIgnoreConsumed() }) {
                                        return@withTimeout false
                                    }
                                    far = event.changes.any { change ->
                                        (change.position - down.position).getDistance() > holdSlop
                                    }
                                }
                                // A finger that has already travelled further than a resting thumb
                                // is moving the mark, not scrubbing the bar: the gesture is ours
                                // either way, and dropping it here would leave a press and drag on
                                // the mark doing nothing at all.
                                true
                            }
                        } catch (e: TimeoutCancellationException) {
                            true
                        }
                        if (!grabbed) return@awaitEachGesture
                        // The mark is grabbed, and he feels it: without this the first sign that the
                        // hold landed was the mark moving, which needs a move he may never make.
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        // From here every move belongs to the mark, and is consumed so the bar does
                        // not scrub underneath it.
                        var raw = watchedFraction
                        // Nothing is shown as dragged until the finger really moves: setting it
                        // when the hold completed made the label jump to the snapped value before
                        // he had dragged anything.
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (change.changedToUpIgnoreConsumed()) {
                                change.consume()
                                break
                            }
                            val step = change.positionChange().x
                            if (step != 0f) {
                                raw = (raw + step / size.width).coerceIn(0f, 1f)
                                draggedMark = snapMark(raw)
                            }
                            change.consume()
                        }
                        // Only a mark that actually moved is written, and not when it lands on the
                        // one the mark already has: a press and release on the mark would otherwise
                        // store the app-wide value as this series' own, and the series would stop
                        // following the app-wide one without him asking. What is compared is the
                        // snapped mark, because the mark in force is not always on the grid - an 87%
                        // app-wide mark snaps to 85%, and the 100% option to 95%.
                        draggedMark?.let { if (it != snapMark(watchedFraction)) onWatchedMarkChange(it) }
                        draggedMark = null
                    }
                },
        ) {
            val barWidth = maxWidth
            Seeker(
                value = position.coerceIn(0f, duration),
            range = 0f..duration,
            onValueChange = {
                internalSeekPosition = it
                onValueChange(it)
            },
            onValueChangeFinished = {
                onValueChangeFinished(internalSeekPosition)
            },
            readAheadValue = readAheadValue,
            segments = chapters
                .filter { it.start in 0f..duration }
                .let {
                    // add an extra segment at 0 if it doesn't exist.
                    if (it.isNotEmpty() && it[0].start != 0f) {
                        persistentListOf(Segment("", 0f)) + it
                    } else {
                        it
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .drawWithContent {
                    drawContent()
                    // How much of the episode is on the phone: green up to the download edge, with
                    // the part already played kept in the play colour on top of it, so both stay
                    // readable. Nothing at all when there is no download of it.
                    if (downloadedFraction > 0.001f && duration > 0f) {
                        val edge = size.width * downloadedFraction.coerceIn(0f, 1f)
                        val middle = size.height / 2f
                        drawLine(
                            color = Color(0xFF2ECC71),
                            start = Offset(0f, middle),
                            end = Offset(edge, middle),
                            strokeWidth = 3.dp.toPx(),
                        )
                        val played = size.width * (position / duration).coerceIn(0f, 1f)
                        if (played > 0f) {
                            drawLine(
                                color = playedColor,
                                start = Offset(0f, middle),
                                end = Offset(minOf(played, edge), middle),
                                strokeWidth = 3.dp.toPx(),
                            )
                        }
                    }
                    // The watched mark: where the episode counts as seen, on the bar itself. While
                    // it is being dragged it follows his finger in 5% steps and carries the number.
                    val mark = draggedMark ?: watchedFraction
                    if (mark > 0.001f && mark < 0.999f) {
                        val x = size.width * mark
                        // Drawn to be seen and aimed at: 4dp wide and 18dp tall, and 6dp wide while
                        // he is moving it. At 2dp by 12dp it was a hairline on a phone, and a finger
                        // that missed it by a few dp did nothing at all.
                        drawLine(
                            color = Color.White.copy(alpha = 0.9f),
                            start = Offset(x, size.height / 2f - 9.dp.toPx()),
                            end = Offset(x, size.height / 2f + 9.dp.toPx()),
                            strokeWidth = if (draggedMark != null) 6.dp.toPx() else 4.dp.toPx(),
                        )
                    }
                    if (dragLabel != null) {
                        drawText(
                            dragLabel,
                            topLeft = Offset(
                                (size.width * (draggedMark ?: 0f) - dragLabel.size.width / 2f)
                                    .coerceIn(0f, size.width - dragLabel.size.width),
                                size.height / 2f - dragLabel.size.height - 8.dp.toPx(),
                            ),
                        )
                    }
                },
            colors = SeekerDefaults.seekerColors(
                progressColor = MaterialTheme.colorScheme.primary,
                thumbColor = MaterialTheme.colorScheme.primary,
                trackColor = Color.White.copy(alpha = 0.3f),
                readAheadColor = Color.White.copy(alpha = 0.55f),
            ),
                dimensions = SeekerDefaults.seekerDimensions(
                    trackHeight = 2.dp,
                    progressHeight = 2.dp,
                    thumbRadius = 12.dp,
                ),
            )
        }
        VideoTimer(
            value = if (timersInverted.second) position - duration else duration,
            isInverted = timersInverted.second,
            onClick = {
                clickEvent()
                durationTimerOnCLick()
            },
            modifier = Modifier.widthIn(min = 50.dp),
        )
    }
}

@Composable
fun VideoTimer(
    value: Float,
    isInverted: Boolean,
    modifier: Modifier = Modifier,
    clickable: Boolean = true,
    onClick: () -> Unit = {},
) {
    val interactionSource = remember { MutableInteractionSource() }
    Text(
        modifier = modifier
            .fillMaxHeight()
            .then(
                if (clickable) {
                    Modifier.clickable(
                        interactionSource = interactionSource,
                        indication = ripple(),
                        onClick = onClick,
                    )
                } else {
                    Modifier
                },
            )
            .wrapContentHeight(Alignment.CenterVertically),
        text = Utils.prettyTime(value.toInt(), isInverted),
        color = Color.White,
        textAlign = TextAlign.Center,
        fontSize = 14.sp,
        maxLines = 1,
    )
}

@Preview
@Composable
private fun PreviewSeekBar() {
    SeekbarWithTimers(
        5f,
        5f,
        false,
        false,
        20f,
        4f,
        {},
        {},
        0.85f,
        {},
        Pair(false, true),
        {},
        {},
        persistentListOf(),
    )
}

/** How close to the mark a long press has to land to be taken as grabbing it. */
private const val MARK_GRAB = 0.08f

/**
 * How far the finger may drift while it is held on the mark, before the hold is given up to the
 * bar's own seek. touchSlop was too strict for a thumb resting on glass: a few dp of drift ended the
 * hold and the seek took the gesture, which read as a long press that did nothing at all.
 */
private val MARK_HOLD_SLOP = 24.dp

/**
 * A fraction as the 5% step it is nearest to: what a drag of the mark moves in.
 *
 * Dragged off the left end it is no mark at all, which is the way back to the app-wide one.
 */
private fun snapMark(fraction: Float): Float {
    if (fraction < 0.05f) return 0f
    return ((fraction * 20f).roundToInt() / 20f).coerceIn(0.05f, 0.95f)
}
