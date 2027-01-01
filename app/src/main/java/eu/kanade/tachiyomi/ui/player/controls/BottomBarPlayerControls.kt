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
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import dev.vivvvek.seeker.Segment
import eu.kanade.presentation.theme.InstinctColors
import eu.kanade.tachiyomi.ui.player.Sheets
import eu.kanade.tachiyomi.ui.player.controls.components.CurrentChapter
import eu.kanade.tachiyomi.ui.player.controls.components.FilledControlsButton
import eu.kanade.tachiyomi.ui.player.execute
import eu.kanade.tachiyomi.ui.player.executeLongPress
import eu.kanade.tachiyomi.ui.player.settings.GesturePreferences
import eu.kanade.tachiyomi.ui.player.PlayerOwnWindow
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import tachiyomi.domain.custombuttons.model.CustomButton
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.math.roundToInt

/**
 * What belongs to the episode rather than to the player, kept beside the seek bar where it was: the
 * length the skip button jumps, the skip-intro (or custom) button and the chapter the episode is in.
 * Every other button lives at the top right.
 */
@Composable
fun BottomBarPlayerControls(
    skipIntroButton: String?,
    customButton: CustomButton?,
    customButtonTitle: String,
    currentChapter: Segment?,
    onSkipIntro: () -> Unit,
    onSeekBy: (Int) -> Unit,
    onOpenSheet: (Sheets) -> Unit,
    modifier: Modifier = Modifier,
) {
    val playerPreferences = remember { Injekt.get<PlayerPreferences>() }
    val gesturePreferences = remember { Injekt.get<GesturePreferences>() }
    // How far the skip button jumps, kept in the player's own settings so it is still there next time.
    val skipSeconds by gesturePreferences.skipButtonSeconds().collectAsState()
    var skipDialogShown by remember { mutableStateOf(false) }
    if (skipDialogShown) {
        SkipDurationDialog(
            initial = skipSeconds,
            onDismiss = { skipDialogShown = false },
            onPicked = {
                gesturePreferences.skipButtonSeconds().set(it)
                skipDialogShown = false
            },
        )
    }

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The chapter is read once. The old code checked the parameter and then dereferenced it
        // again inside the animated block, and the block stays composed while it fades out, so a
        // recomposition that arrived with no chapter crashed on the second read.
        val chapter = currentChapter
        AnimatedVisibility(
            chapter != null && playerPreferences.showCurrentChapter().get(),
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            if (chapter != null) {
                CurrentChapter(
                    chapter = chapter,
                    onClick = { onOpenSheet(Sheets.Chapters) },
                )
            }
        }
        if (skipIntroButton != null) {
            FilledControlsButton(
                text = skipIntroButton,
                onClick = onSkipIntro,
                onLongClick = {},
            )
        } else if (customButton != null) {
            FilledControlsButton(
                text = customButtonTitle,
                onClick = customButton::execute,
                onLongClick = customButton::executeLongPress,
            )
        }
        // First in the row on the right: one press jumps the length he set, a long press sets it.
        SkipSecondsButton(
            seconds = skipSeconds,
            onClick = { onSeekBy(skipSeconds) },
            onLongClick = { skipDialogShown = true },
        )
    }
}

/**
 * The skip button: the number of seconds it jumps, small and steady, in the player's own blue. One
 * press jumps, a long press opens the length.
 */
@Composable
private fun SkipSecondsButton(
    seconds: Int,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val clickEvent = LocalPlayerButtonsClickEvent.current
    Box(
        modifier = Modifier
            // A small box of its own, away from the edge of the screen by a little: the gold is what
            // says it is the skip button, and a gold edge against the screen edge reads as a bar.
            .padding(start = 8.dp)
            .combinedClickable(
                onClick = {
                    clickEvent()
                    onClick()
                },
                onLongClick = onLongClick,
                interactionSource = interactionSource,
                indication = null,
            )
            .clip(RoundedCornerShape(10.dp))
            .background(
                Brush.linearGradient(
                    listOf(InstinctColors.AvailabilityGold, InstinctColors.AvailabilityGoldDim),
                ),
            )
            .indication(interactionSource, ripple())
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = seconds.toString(),
            color = Color(0xFF201A0B),
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
        )
    }
}

/**
 * The length the skip button jumps: a drag up or down over the number, between ten seconds and
 * three minutes and twenty. The number follows the drag, so what is stored is what was on screen.
 */
@Composable
private fun SkipDurationDialog(
    initial: Int,
    onDismiss: () -> Unit,
    onPicked: (Int) -> Unit,
) {
    var seconds by remember { mutableFloatStateOf(initial.toFloat().coerceIn(MIN_SKIP_SECONDS, MAX_SKIP_SECONDS)) }
    val shown = seconds.roundToInt()
    // Tapping outside closes it without saving. It used to save the number that was showing, so
    // there was no way to back out of a change he was only trying.
    Dialog(onDismissRequest = onDismiss) {
        PlayerOwnWindow()
        Column(
            modifier = Modifier
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(MaterialTheme.padding.medium),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
        ) {
            Text(
                text = stringResource(AYMR.strings.player_skip_duration_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Box(
                modifier = Modifier
                    .size(width = 200.dp, height = 180.dp)
                    .pointerInput(Unit) {
                        detectVerticalDragGestures { change, dragAmount ->
                            change.consume()
                            seconds = (seconds - dragAmount / 1.5f).coerceIn(MIN_SKIP_SECONDS, MAX_SKIP_SECONDS)
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = shown.toString(),
                    fontSize = 40.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Text(
                text = stringResource(AYMR.strings.player_skip_duration_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = { onPicked(shown) }) {
                Text(text = stringResource(MR.strings.action_ok))
            }
        }
    }
}

private const val MIN_SKIP_SECONDS = 10f
private const val MAX_SKIP_SECONDS = 200f
