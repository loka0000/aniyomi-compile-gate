package eu.kanade.tachiyomi.ui.player.controls.components.sheets

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CropLandscape
import androidx.compose.material.icons.filled.Forward
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.MoreTime
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.player.components.PlayerSheet
import eu.kanade.presentation.util.formatEpisodeNumber
import eu.kanade.tachiyomi.ui.player.PlayerAction
import eu.kanade.tachiyomi.ui.player.controls.CastButton
import eu.kanade.tachiyomi.ui.player.controls.openCastPicker
import eu.kanade.tachiyomi.ui.player.engine.PlayerEngineType
import tachiyomi.domain.feature.service.FeaturePreferences
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Every option the player has, in one list, drawn from the same enum the strip draws from.
 *
 * A press runs the option. The checkbox beside a button's row is the only thing that decides whether
 * that button is on the screen: ticked it is drawn, unticked it is not drawn at all, and this list is
 * also where a button is turned on for the first time. The rows that are not buttons - the rotation's
 * own picker, the cover bar's settings, More - carry no checkbox, because the strip cannot draw them.
 */
@Composable
fun PlayerActionsSheet(
    shownActions: Set<String>,
    speed: Float,
    autoPlayEnabled: Boolean,
    coverBarEnabled: Boolean,
    speedBoostActive: Boolean,
    engineType: PlayerEngineType,
    /** Whether this video can have each of the buttons that depend on it at all. */
    qualityChoiceAvailable: Boolean = true,
    subtitleDelaySupported: Boolean = true,
    isPipAvailable: Boolean = true,
    engineSwitchAvailable: Boolean = true,
    onRunAction: (PlayerAction) -> Unit,
    onToggleShown: (PlayerAction) -> Unit,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
) {
    fun drawsForThisVideo(action: PlayerAction): Boolean = when (action) {
        PlayerAction.Quality -> qualityChoiceAvailable
        PlayerAction.SubtitleDelay -> subtitleDelaySupported
        PlayerAction.Pip -> isPipAvailable
        PlayerAction.EngineSwitch -> engineSwitchAvailable
        else -> true
    }
    PlayerSheet(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(MaterialTheme.padding.medium)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
        ) {
            Text(
                text = stringResource(AYMR.strings.player_actions_title),
                style = MaterialTheme.typography.headlineMedium,
            )
            Text(
                text = stringResource(AYMR.strings.player_actions_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // With casting turned off the row is not offered at all: it opened the picker whatever
            // the switch said, while the icon beside the sheet returned early.
            val castEnabled by remember { Injekt.get<FeaturePreferences>() }.cast().collectAsState()
            PlayerAction.entries
                .filterNot { it == PlayerAction.Cast && !castEnabled }
                .forEach { action ->
                // The cast button is Google's own MediaRoute button: its chooser needs the button
                // itself, so this row carries the real one instead of a stand-in that opens nothing.
                if (action == PlayerAction.Cast) {
                    // The whole row opens the picker now: with the click on nothing, only the small
                    // icon inside the row did anything, and with casting turned off the row was a
                    // label with no action at all.
                    val castContext = LocalContext.current
                    PlayerActionRow(
                        action = action,
                        shown = if (action in PlayerAction.NOT_A_BUTTON) {
                            null
                        } else {
                            action.name in shownActions
                        },
                        state = null,
                        // The list closes behind the TV window, as the strip's own cast icon leaves
                        // no list behind it: he came back from a cast into the list he had left.
                        onClick = {
                            openCastPicker(castContext)
                            onDismissRequest()
                        },
                        onToggleShown = if (action in PlayerAction.NOT_A_BUTTON) {
                            null
                        } else {
                            { onToggleShown(action) }
                        },
                    ) {
                        CastButton()
                    }
                } else {
                    PlayerActionRow(
                        action = action,
                        shown = if (action in PlayerAction.NOT_A_BUTTON) {
                            null
                        } else {
                            action.name in shownActions
                        },
                        state = if (drawsForThisVideo(action)) {
                            actionState(
                                action,
                                speed,
                                autoPlayEnabled,
                                coverBarEnabled,
                                speedBoostActive,
                                engineType,
                            )
                        } else {
                            // Ticked and nothing appeared is the complaint he makes most. The row keeps
                            // its checkbox - the choice is his and stands for the next video - and says
                            // here that this video has no such button.
                            stringResource(AYMR.strings.player_action_no_button_here)
                        },
                        onClick = {
                            onRunAction(action)
                            // The list closes for an option that does something here. One that
                            // opens its own sheet leaves the list to it - closing as well overwrote
                            // the sheet that had just been opened, so the list simply shut.
                            if (action !in PlayerAction.OPEN_SOMETHING) onDismissRequest()
                        },
                        onToggleShown = if (action in PlayerAction.NOT_A_BUTTON) {
                            null
                        } else {
                            { onToggleShown(action) }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun PlayerActionRow(
    action: PlayerAction,
    /** Whether this button is on the screen, or null when the row is not a button at all. */
    shown: Boolean?,
    state: String?,
    onClick: (() -> Unit)?,
    /** Ticks the button on or off the screen; null for a row that is not a button. */
    onToggleShown: (() -> Unit)?,
    trailing: (@Composable () -> Unit)? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (onClick == null) {
                    Modifier
                } else {
                    Modifier.clickable(
                        onClick = onClick,
                        interactionSource = interactionSource,
                        indication = null,
                    )
                },
            )
            .padding(vertical = MaterialTheme.padding.small),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.medium),
    ) {
        Icon(imageVector = action.icon(), contentDescription = null)
        Text(
            text = playerActionLabel(action),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        if (state != null) {
            Text(
                text = state,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (shown != null && onToggleShown != null) {
            Checkbox(
                checked = shown,
                onCheckedChange = { onToggleShown() },
                modifier = Modifier.size(24.dp),
            )
        }
        trailing?.invoke()
    }
}

/** The option's own name, from the one list of names the app has. */
@Composable
fun playerActionLabel(action: PlayerAction): String = stringResource(
    when (action) {
        PlayerAction.Lock -> AYMR.strings.player_action_lock
        PlayerAction.Rotate -> AYMR.strings.player_action_rotate
        PlayerAction.RotateScope -> AYMR.strings.player_action_rotate_scope
        PlayerAction.Aspect -> AYMR.strings.player_action_aspect
        PlayerAction.SpeedStep -> AYMR.strings.player_action_speed
        PlayerAction.SpeedBoost -> AYMR.strings.player_action_speed_boost
        PlayerAction.Quality -> AYMR.strings.player_action_quality
        PlayerAction.Subtitles -> AYMR.strings.player_action_subtitles
        PlayerAction.Audio -> AYMR.strings.player_action_audio
        PlayerAction.SubtitleDelay -> AYMR.strings.player_sheets_sub_delay_title
        PlayerAction.CoverBar -> AYMR.strings.player_action_cover_bar
        PlayerAction.CoverBarSettings -> AYMR.strings.player_action_cover_bar_settings
        PlayerAction.Screenshot -> AYMR.strings.player_action_screenshot
        PlayerAction.Cast -> AYMR.strings.episode_cast_selected
        PlayerAction.Pip -> AYMR.strings.player_action_pip
        PlayerAction.AutoPlay -> AYMR.strings.player_action_autoplay
        PlayerAction.EngineSwitch -> AYMR.strings.player_engine_switch
        PlayerAction.More -> AYMR.strings.player_sheets_more_title
    },
)

private fun PlayerAction.icon(): ImageVector = when (this) {
    PlayerAction.Lock -> Icons.Default.LockOpen
    PlayerAction.Rotate -> Icons.Default.ScreenRotation
    PlayerAction.RotateScope -> Icons.Default.Tune
    PlayerAction.Aspect -> Icons.Default.AspectRatio
    PlayerAction.SpeedStep -> Icons.Default.Speed
    PlayerAction.SpeedBoost -> Icons.Default.Forward
    PlayerAction.Quality -> Icons.Default.HighQuality
    PlayerAction.Subtitles -> Icons.Default.Subtitles
    PlayerAction.Audio -> Icons.Default.Audiotrack
    PlayerAction.SubtitleDelay -> Icons.Default.MoreTime
    PlayerAction.CoverBar -> Icons.Default.CropLandscape
    PlayerAction.CoverBarSettings -> Icons.Default.Tune
    PlayerAction.Screenshot -> Icons.Default.PhotoCamera
    PlayerAction.Cast -> Icons.Default.Cast
    PlayerAction.Pip -> Icons.Default.PictureInPictureAlt
    PlayerAction.AutoPlay -> Icons.Default.PlayCircle
    PlayerAction.EngineSwitch -> Icons.Default.SwapHoriz
    PlayerAction.More -> Icons.Default.MoreVert
}

/** What the option is set to right now, where that is worth saying beside its name. */
@Composable
private fun actionState(
    action: PlayerAction,
    speed: Float,
    autoPlayEnabled: Boolean,
    coverBarEnabled: Boolean,
    speedBoostActive: Boolean,
    engineType: PlayerEngineType,
): String? = when (action) {
    PlayerAction.SpeedStep -> stringResource(AYMR.strings.player_speed, formatEpisodeNumber(speed.toDouble()))
    PlayerAction.AutoPlay -> if (autoPlayEnabled) stringResource(AYMR.strings.player_action_on) else null
    PlayerAction.CoverBar -> if (coverBarEnabled) stringResource(AYMR.strings.player_action_on) else null
    PlayerAction.SpeedBoost -> if (speedBoostActive) stringResource(AYMR.strings.player_action_on) else null
    PlayerAction.EngineSwitch -> stringResource(
        if (engineType == PlayerEngineType.MEDIA3) {
            AYMR.strings.player_engine_mpv
        } else {
            AYMR.strings.player_engine_media3
        },
    )
    else -> null
}
