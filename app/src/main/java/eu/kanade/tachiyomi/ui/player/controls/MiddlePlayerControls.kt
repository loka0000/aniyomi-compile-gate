package eu.kanade.tachiyomi.ui.player.controls

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.graphics.res.animatedVectorResource
import androidx.compose.animation.graphics.res.rememberAnimatedVectorPainter
import androidx.compose.animation.graphics.vector.AnimatedImageVector
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.ui.player.controls.components.ControlsButton
import `is`.xyz.mpv.Utils
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import kotlin.math.abs

@Composable
fun MiddlePlayerControls(
    // CloudStream's centre buttons: skip ten seconds back, play/pause, skip ten seconds forward.
    onSeekBackward: () -> Unit,

    // middle
    isLoading: Boolean,
    isLoadingEpisode: Boolean,
    controlsShown: Boolean,
    areControlsLocked: Boolean,
    showLoadingCircle: Boolean,
    paused: Boolean,
    gestureSeekAmount: Pair<Int, Int>?,
    onPlayPauseClick: () -> Unit,

    onSeekForward: () -> Unit,

    // The neighbouring episodes sit either side of the ten-second buttons.
    hasPreviousEpisode: Boolean,
    hasNextEpisode: Boolean,
    onPreviousEpisode: () -> Unit,
    onNextEpisode: () -> Unit,

    enter: EnterTransition,
    exit: ExitTransition,
    modifier: Modifier = Modifier,
) {
    // Pinned left to right for the Row itself, not only its children: a layout node takes its
    // direction from the composition locals that enclose it, so a provider inside the Row's
    // content never reached the Row - in Arabic the row mirrored, previous on the right and
    // next on the left, while the unmirrored Skip icons stayed put. ChapterNavigator wraps
    // its Row the same way.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        // Read left to right whichever way the app reads: the previous episode is on the left of the
        // ten-second buttons and the next one is on the right, the way every other player places them.
        Row(
            modifier,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.large),
        ) {
            AnimatedVisibility(
                visible = controlsShown && !areControlsLocked,
                enter = enter,
                exit = exit,
            ) {
                if (gestureSeekAmount == null && hasPreviousEpisode) {
                    ControlsButton(
                        Icons.Filled.SkipPrevious,
                        onClick = onPreviousEpisode,
                        iconSize = 48.dp,
                    )
                }
            }

            AnimatedVisibility(
                visible = controlsShown && !areControlsLocked,
                enter = enter,
                exit = exit,
            ) {
                if (gestureSeekAmount == null) {
                    ControlsButton(
                        Icons.Filled.Replay10,
                        onClick = onSeekBackward,
                        iconSize = 48.dp,
                    )
                }
            }

            val icon = AnimatedImageVector.animatedVectorResource(R.drawable.anim_play_to_pause)
            val interaction = remember { MutableInteractionSource() }
            when {
                gestureSeekAmount != null -> {
                    Text(
                        stringResource(
                            AYMR.strings.player_gesture_seek_indicator,
                            if (gestureSeekAmount.second >= 0) '+' else '-',
                            Utils.prettyTime(abs(gestureSeekAmount.second)),
                            Utils.prettyTime(gestureSeekAmount.first + gestureSeekAmount.second),
                        ),
                        style = MaterialTheme.typography.headlineMedium.copy(
                            shadow = Shadow(Color.Black, blurRadius = 5f),
                        ),
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                    )
                }

                (isLoading || isLoadingEpisode) && showLoadingCircle -> CircularProgressIndicator(
                    Modifier.size(96.dp),
                )
                else -> {
                    AnimatedVisibility(
                        visible = controlsShown && !areControlsLocked,
                        enter = enter,
                        exit = exit,
                    ) {
                        Image(
                            painter = rememberAnimatedVectorPainter(icon, !paused),
                            modifier = Modifier
                                .size(96.dp)
                                .clip(CircleShape)
                                .clickable(
                                    interaction,
                                    ripple(),
                                    onClick = onPlayPauseClick,
                                )
                                .padding(MaterialTheme.padding.medium),
                            contentDescription = null,
                        )
                    }
                }
            }

            AnimatedVisibility(
                visible = controlsShown && !areControlsLocked,
                enter = enter,
                exit = exit,
            ) {
                if (gestureSeekAmount == null) {
                    ControlsButton(
                        Icons.Filled.Forward10,
                        onClick = onSeekForward,
                        iconSize = 48.dp,
                    )
                }
            }

            AnimatedVisibility(
                visible = controlsShown && !areControlsLocked,
                enter = enter,
                exit = exit,
            ) {
                if (gestureSeekAmount == null && hasNextEpisode) {
                    ControlsButton(
                        Icons.Filled.SkipNext,
                        onClick = onNextEpisode,
                        iconSize = 48.dp,
                    )
                }
            }
        }
    }
}
