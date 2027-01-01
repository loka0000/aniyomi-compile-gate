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

package eu.kanade.tachiyomi.ui.player.controls.components.sheets

import android.text.format.DateUtils
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardAlt
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimeInput
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.icerock.moko.resources.StringResource
import eu.kanade.presentation.player.components.PlayerSheet
import eu.kanade.presentation.util.formatEpisodeNumber
import eu.kanade.tachiyomi.ui.player.AudioChain
import eu.kanade.tachiyomi.ui.player.Decoder
import eu.kanade.tachiyomi.ui.player.PlayerActivity
import eu.kanade.tachiyomi.ui.player.controls.CastButton
import eu.kanade.tachiyomi.ui.player.engine.PlayerEngineState
import eu.kanade.tachiyomi.ui.player.engine.PlayerEngineType
import eu.kanade.tachiyomi.ui.player.execute
import eu.kanade.tachiyomi.ui.player.executeLongPress
import eu.kanade.tachiyomi.ui.player.settings.AdvancedPlayerPreferences
import eu.kanade.tachiyomi.ui.player.settings.AudioChannels
import eu.kanade.tachiyomi.ui.player.settings.AudioPreferences
import eu.kanade.tachiyomi.ui.player.PlayerOwnWindow
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import `is`.xyz.mpv.MPVLib
import kotlinx.collections.immutable.ImmutableList
import tachiyomi.domain.custombuttons.model.CustomButton
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun MoreSheet(
    selectedDecoder: Decoder,
    decoderSupported: Boolean = false,
    engineState: PlayerEngineState? = null,
    onSelectDecoder: (Decoder) -> Unit,
    speed: Float = 1f,
    onOpenSpeedSheet: () -> Unit = {},
    remainingTime: Int,
    onStartTimer: (Int) -> Unit,
    onDismissRequest: () -> Unit,
    onEnterFiltersPanel: () -> Unit,
    customButtons: ImmutableList<CustomButton>,
    modifier: Modifier = Modifier,
) {
    // One switch for everything only libmpv honours: the decoder chips, the libmpv statistics pages,
    // the video filters panel, the audio channels, and the custom buttons, which run mpv scripts. On
    // Media3 every one of them does nothing, so none of them is drawn. The parameter keeps its old
    // name so no caller changes.
    val mpvOnly = decoderSupported
    val advancedPreferences = remember { Injekt.get<AdvancedPlayerPreferences>() }
    val audioPreferences = remember { Injekt.get<AudioPreferences>() }
    val statisticsPage by advancedPreferences.playerStatisticsPage().collectAsState()

    PlayerSheet(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(MaterialTheme.padding.medium)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(AYMR.strings.player_sheets_more_title),
                    style = MaterialTheme.typography.headlineMedium,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
                ) {
                    CastButton()
                    // The speed sheet lives here now. A long press on the strip's speed button is
                    // the hide menu, not the 2x: the 2x is its own row, «تشغيل سريع».
                    TextButton(onClick = onOpenSpeedSheet) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
                        ) {
                            Icon(imageVector = Icons.Default.Speed, contentDescription = null)
                            Text(
                                text = stringResource(
                                    AYMR.strings.player_speed,
                                    formatEpisodeNumber(speed.toDouble()),
                                ),
                            )
                        }
                    }
                    var isSleepTimerDialogShown by remember { mutableStateOf(false) }
                    TextButton(onClick = { isSleepTimerDialogShown = true }) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
                        ) {
                            Icon(imageVector = Icons.Outlined.Timer, contentDescription = null)
                            Text(
                                text =
                                if (remainingTime == 0) {
                                    stringResource(AYMR.strings.timer_title)
                                } else {
                                    stringResource(
                                        AYMR.strings.timer_remaining,
                                        DateUtils.formatElapsedTime(remainingTime.toLong()),
                                    )
                                },
                            )
                            if (isSleepTimerDialogShown) {
                                TimePickerDialog(
                                    remainingTime = remainingTime,
                                    onDismissRequest = { isSleepTimerDialogShown = false },
                                    onTimeSelect = onStartTimer,
                                )
                            }
                        }
                    }
                    if (mpvOnly) {
                        TextButton(onClick = onEnterFiltersPanel) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
                            ) {
                                Icon(imageVector = Icons.Default.Tune, contentDescription = null)
                                Text(text = stringResource(AYMR.strings.player_sheets_filters_title))
                            }
                        }
                    }
                }
            }

            if (mpvOnly) {
                Text(stringResource(AYMR.strings.player_hwdec_mode))
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                ) {
                    items(Decoder.entries.minus(Decoder.Auto)) { decoder ->
                        FilterChip(
                            selected = decoder == selectedDecoder,
                            onClick = { onSelectDecoder(decoder) },
                            label = { Text(text = decoder.title) },
                        )
                    }
                }
            }

            if (mpvOnly) {
                Text(stringResource(AYMR.strings.player_sheets_stats_page_title))
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                ) {
                    items(6) { page ->
                        FilterChip(
                            label = {
                                Text(
                                    stringResource(
                                        if (page == 0) {
                                            AYMR.strings.player_sheets_tracks_off
                                        } else {
                                            AYMR.strings.player_sheets_stats_page_chip
                                        },
                                        page,
                                    ),
                                )
                            },
                            onClick = {
                                if ((page == 0) xor (statisticsPage == 0)) {
                                    MPVLib.command(arrayOf("script-binding", "stats/display-stats-toggle"))
                                }
                                if (page != 0) {
                                    MPVLib.command(arrayOf("script-binding", "stats/display-page-$page"))
                                }
                                advancedPreferences.playerStatisticsPage().set(page)
                            },
                            selected = statisticsPage == page,
                        )
                    }
                }
            }

            // The engine that is drawing the video, and the switch between the two. The switch
            // happens under the running episode, at the second it had reached, so nothing restarts
            // from the beginning.
            val playerEnginePreference by remember { Injekt.get<PlayerPreferences>() }
                .playerEngine()
                .collectAsState()
            val context = LocalContext.current
            Text(stringResource(AYMR.strings.player_engine_title))
            Row(
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
            ) {
                PlayerEngineType.entries.forEach { type ->
                    FilterChip(
                        selected = playerEnginePreference == type,
                        onClick = {
                            if (playerEnginePreference != type) {
                                (context as? PlayerActivity)?.switchPlayerEngine()
                            }
                        },
                        label = {
                            Text(
                                when (type) {
                                    PlayerEngineType.MEDIA3 -> stringResource(AYMR.strings.player_engine_media3)
                                    PlayerEngineType.MPV -> stringResource(AYMR.strings.player_engine_mpv)
                                },
                            )
                        },
                    )
                }
            }
            Text(
                text = stringResource(
                    AYMR.strings.player_engine_active,
                    when (playerEnginePreference) {
                        PlayerEngineType.MEDIA3 -> stringResource(AYMR.strings.player_engine_media3)
                        PlayerEngineType.MPV -> stringResource(AYMR.strings.player_engine_mpv)
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (engineState != null) {
                Text(stringResource(AYMR.strings.player_stats_title))
                EngineStatsPanel(engineState)
            }

            if (mpvOnly && customButtons.isNotEmpty()) {
                Text(text = stringResource(AYMR.strings.player_sheets_custom_buttons_title))
                FlowRow(
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.mediumSmall),
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                    maxItemsInEachRow = Int.MAX_VALUE,
                ) {
                    customButtons.forEach { button ->

                        val inputChipInteractionSource = remember { MutableInteractionSource() }

                        Box {
                            FilterChip(
                                onClick = {},
                                label = { Text(text = button.name) },
                                selected = false,
                                interactionSource = inputChipInteractionSource,
                            )
                            Box(
                                modifier = Modifier
                                    .matchParentSize()
                                    .combinedClickable(
                                        onClick = { button.execute() },
                                        onLongClick = { button.executeLongPress() },
                                        interactionSource = inputChipInteractionSource,
                                        indication = null,
                                    ),
                            )
                        }
                    }
                }
            }
            if (mpvOnly) {
                Text(text = stringResource(AYMR.strings.pref_audio_channels))
                val audioChannels by audioPreferences.audioChannels().collectAsState()
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                ) {
                    items(AudioChannels.entries) {
                        FilterChip(
                            selected = audioChannels == it,
                            onClick = {
                                audioPreferences.audioChannels().set(it)
                                AudioChain.apply(it, audioPreferences.enablePitchCorrection().get())
                            },
                            label = { Text(text = stringResource(it.titleRes)) },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TimePickerDialog(
    onDismissRequest: () -> Unit,
    onTimeSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    remainingTime: Int = 0,
) {
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        PlayerOwnWindow()
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surface,
            modifier = modifier.padding(MaterialTheme.padding.medium),
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .width(IntrinsicSize.Max)
                    .animateContentSize()
                    .padding(MaterialTheme.padding.medium),
            ) {
                var currentLayoutType by rememberSaveable { mutableIntStateOf(0) }
                Text(
                    text = stringResource(
                        if (currentLayoutType == 1) {
                            AYMR.strings.timer_picker_pick_time
                        } else {
                            AYMR.strings.timer_picker_enter_timer
                        },
                    ),
                )

                val state = rememberTimePickerState(
                    remainingTime / 3600,
                    (remainingTime % 3600) / 60,
                    is24Hour = true,
                )
                Box(
                    contentAlignment = Alignment.Center,
                ) {
                    if (currentLayoutType == 1) {
                        TimePicker(state = state)
                    } else {
                        TimeInput(state = state)
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    IconButton(onClick = { currentLayoutType = if (currentLayoutType == 0) 1 else 0 }) {
                        Icon(
                            imageVector = if (currentLayoutType ==
                                0
                            ) {
                                Icons.Outlined.Schedule
                            } else {
                                Icons.Default.KeyboardAlt
                            },
                            contentDescription = null,
                        )
                    }
                    Row {
                        if (remainingTime > 0) {
                            TextButton(onClick = {
                                onTimeSelect(0)
                                onDismissRequest()
                            }) {
                                Text(stringResource(AYMR.strings.timer_cancel_timer))
                            }
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        TextButton(
                            onClick = {
                                onTimeSelect(state.hour * 3600 + state.minute * 60)
                                onDismissRequest()
                            },
                        ) {
                            Text(stringResource(MR.strings.action_ok))
                        }
                    }
                }
            }
        }
    }
}

/**
 * The statistics the Media3 engine can report, shown in place of the libmpv statistics pages when
 * Media3 is the engine.
 */
@Composable
private fun EngineStatsPanel(state: PlayerEngineState) {
    Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall)) {
        engineStatsRows(state).forEach { (label, value) ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(label),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(text = value, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

private fun engineStatsRows(state: PlayerEngineState): List<Pair<StringResource, String>> {
    val stats = state.stats
    val rows = mutableListOf<Pair<StringResource, String>>()
    rows += AYMR.strings.player_stats_engine to "Media3 (ExoPlayer)"
    if (state.videoWidth > 0 && state.videoHeight > 0) {
        rows += AYMR.strings.player_stats_resolution to "${state.videoWidth}x${state.videoHeight}"
    }
    stats.videoCodec?.let { rows += AYMR.strings.player_stats_video_codec to it }
    stats.audioCodec?.let { rows += AYMR.strings.player_stats_audio_codec to it }
    if (stats.frameRate > 0f) {
        rows += AYMR.strings.player_stats_frame_rate to String.format(Locale.US, "%.2f fps", stats.frameRate)
    }
    if (stats.videoBitrate > 0) {
        rows += AYMR.strings.player_stats_video_bitrate to formatBitrate(stats.videoBitrate.toLong())
    }
    rows += AYMR.strings.player_stats_dropped_frames to stats.droppedFrames.toString()
    val bufferSeconds = (state.bufferedMs - state.positionMs).coerceAtLeast(0L) / 1000f
    rows += AYMR.strings.player_stats_buffer to String.format(Locale.US, "%.1f s", bufferSeconds)
    rows += AYMR.strings.player_stats_speed to String.format(Locale.US, "%.2fx", state.playbackSpeed)
    rows += AYMR.strings.player_stats_volume to "${(state.volume * 100).roundToInt()}%"
    return rows
}

private fun formatBitrate(bitsPerSecond: Long): String = when {
    bitsPerSecond >= 1_000_000 -> String.format(Locale.US, "%.2f Mbps", bitsPerSecond / 1_000_000.0)
    bitsPerSecond >= 1_000 -> String.format(Locale.US, "%.0f kbps", bitsPerSecond / 1_000.0)
    else -> "$bitsPerSecond bps"
}
