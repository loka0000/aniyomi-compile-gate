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
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
    val playedColor = MaterialTheme.colorScheme.primary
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
                .weight(1f)
                .padding(horizontal = MaterialTheme.padding.small)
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
                    // The watched mark: where the episode counts as seen, on the bar itself.
                    if (watchedFraction > 0.001f && watchedFraction < 0.999f) {
                        val x = size.width * watchedFraction
                        drawLine(
                            color = Color.White.copy(alpha = 0.9f),
                            start = Offset(x, size.height / 2f - 6.dp.toPx()),
                            end = Offset(x, size.height / 2f + 6.dp.toPx()),
                            strokeWidth = 2.dp.toPx(),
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
        Pair(false, true),
        {},
        {},
        persistentListOf(),
    )
}
