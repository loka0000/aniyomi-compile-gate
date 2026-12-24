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

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material3.Button
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import eu.kanade.presentation.player.components.PlayerSheet
import eu.kanade.presentation.player.components.SwitchPreference
import eu.kanade.presentation.util.formatEpisodeNumber
import eu.kanade.tachiyomi.ui.player.AudioChain
import eu.kanade.tachiyomi.ui.player.settings.AudioPreferences
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.math.pow
import kotlin.math.roundToInt

@Composable
fun PlaybackSpeedSheet(
    pitchCorrectionSupported: Boolean = true,
    onPitchCorrectionChange: (Boolean) -> Unit = {},
    /**
     * Whether the audio chain is libmpv's to rebuild. It is not on Media3, which applies the switch
     * itself through the engine: writing mpv's filter chain there was work done for a player that
     * is not running.
     */
    mpvAudioChain: Boolean = false,
    speed: Float,
    /** What "make it the default" writes: the speed he asked for, not the one a set reports. */
    speedToRemember: Float = speed,
    /**
     * False while the cast device cannot change speed at all. The controls are then drawn unavailable
     * and the sheet says why, rather than moving a number the device never hears.
     */
    speedAdjustable: Boolean = true,
    onSpeedChange: (Float) -> Unit,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val preferences = remember { Injekt.get<PlayerPreferences>() }
    val audioPreferences = remember { Injekt.get<AudioPreferences>() }
    PlayerSheet(onDismissRequest = onDismissRequest) {
        Column(
            modifier
                .verticalScroll(rememberScrollState())
                .padding(vertical = MaterialTheme.padding.medium),
        ) {
            // CloudStream's speed dialog: the current speed large and centred, then a minus
            // button, the slider and a plus button on one line.
            Text(
                text = stringResource(AYMR.strings.player_speed, formatEpisodeNumber(speed.toDouble())),
                style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center,
            )
            if (!speedAdjustable) {
                Text(
                    text = stringResource(AYMR.strings.cast_speed_unavailable),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = MaterialTheme.padding.medium),
                    textAlign = TextAlign.Center,
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = MaterialTheme.padding.medium),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilledTonalIconButton(
                    onClick = { onSpeedChange((speed - SPEED_STEP).coerceIn(SPEED_MIN, SPEED_MAX)) },
                    enabled = speedAdjustable,
                ) {
                    Icon(Icons.Default.Remove, null)
                }
                Slider(
                    value = speed.coerceIn(SPEED_MIN, SPEED_MAX),
                    onValueChange = onSpeedChange,
                    valueRange = SPEED_MIN..SPEED_MAX,
                    enabled = speedAdjustable,
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = MaterialTheme.padding.small),
                )
                FilledTonalIconButton(
                    onClick = { onSpeedChange((speed + SPEED_STEP).coerceIn(SPEED_MIN, SPEED_MAX)) },
                    enabled = speedAdjustable,
                ) {
                    Icon(Icons.Default.Add, null)
                }
            }
            val playbackSpeedPresets by preferences.speedPresets().collectAsState()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = MaterialTheme.padding.medium),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.medium),
            ) {
                FilledTonalIconButton(onClick = {
                    preferences.speedPresets().delete()
                }) {
                    Icon(Icons.Default.RestartAlt, null)
                }
                LazyRow(
                    modifier = Modifier
                        .weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
                ) {
                    items(
                        playbackSpeedPresets.map { it.toFloat() }.sorted(),
                        key = { it },
                    ) {
                        InputChip(
                            selected = speed == it,
                            onClick = { onSpeedChange(it) },
                            enabled = speedAdjustable,
                            label = {
                                Text(
                                    stringResource(
                                        AYMR.strings.player_speed,
                                        formatEpisodeNumber(it.toDouble()),
                                    ),
                                )
                            },
                            modifier = Modifier
                                .animateItem(),
                            trailingIcon = {
                                Icon(
                                    Icons.Default.Close,
                                    null,
                                    modifier = Modifier
                                        .clickable {
                                            preferences.speedPresets().set(
                                                playbackSpeedPresets.minus(it.toFixed(2).toString()),
                                            )
                                        },
                                )
                            },
                        )
                    }
                }
                FilledTonalIconButton(
                    onClick = {
                        // The stored preset stays a plain Latin number: it is read back with toFloat()
                        // to build the chips, and an Arabic-Indic string there throws. What he reads is
                        // the chip's label, and that goes through the formatter like every other
                        // number in the sheet.
                        preferences.speedPresets().set(playbackSpeedPresets.plus(speed.toFixed(2).toString()))
                    },
                ) {
                    Icon(Icons.Default.Add, null)
                }
            }
            val pitchCorrection by audioPreferences.enablePitchCorrection().collectAsState()
            if (pitchCorrectionSupported) {
                SwitchPreference(
                    value = pitchCorrection,
                    onValueChange = {
                        audioPreferences.enablePitchCorrection().set(it)
                        // The chain is rebuilt here, the way a channel-mode change rebuilds it.
                        // Writing mpv's audio-pitch-correction property alone left scaletempo2 in
                        // the af chain, so the switch looked dead until the player was reopened.
                        // libmpv's chain, so it is only rebuilt while libmpv is the engine.
                        if (mpvAudioChain) {
                            AudioChain.apply(audioPreferences.audioChannels().get(), it)
                        }
                        onPitchCorrectionChange(it)
                    },
                    content = {
                        Column(
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(text = stringResource(AYMR.strings.pref_audio_pitch_correction_title))
                            Text(
                                text = stringResource(AYMR.strings.pref_audio_pitch_correction_summary),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    },
                )
            }
            Row(
                modifier = Modifier
                    .padding(horizontal = MaterialTheme.padding.medium),
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
            ) {
                Button(
                    modifier = Modifier.weight(1f),
                    onClick = { preferences.playerSpeed().set(speedToRemember) },
                ) {
                    Text(text = stringResource(AYMR.strings.player_sheets_speed_make_default))
                }
                FilledIconButton(
                    onClick = {
                        preferences.playerSpeed().delete()
                        onSpeedChange(1f)
                    },
                ) {
                    Icon(imageVector = Icons.Default.RestartAlt, contentDescription = null)
                }
            }
        }
    }
}

fun Float.toFixed(precision: Int = 1): Float {
    val factor = 10.0f.pow(precision)
    return (this * factor).roundToInt() / factor
}

/** The speed steps CloudStream's player uses. */
private const val SPEED_STEP = 0.05f
private const val SPEED_MIN = 0.1f
private const val SPEED_MAX = 6f
