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

package eu.kanade.tachiyomi.ui.player.controls.components.panels

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AlignVerticalCenter
import androidx.compose.material.icons.filled.EditOff
import androidx.compose.material.icons.filled.FormatSize
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import eu.kanade.presentation.player.components.ExpandableCard
import eu.kanade.presentation.player.components.SliderItem
import eu.kanade.presentation.player.components.SwitchPreference
import eu.kanade.presentation.util.formatEpisodeNumber
import eu.kanade.tachiyomi.ui.player.controls.CARDS_MAX_WIDTH
import eu.kanade.tachiyomi.ui.player.controls.panelCardsColors
import eu.kanade.tachiyomi.ui.player.engine.PlayerEngineType
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.ui.player.settings.SubtitlePreferences
import `is`.xyz.mpv.MPVLib
import tachiyomi.core.common.preference.deleteAndGet
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

@Composable
fun SubtitlesMiscellaneousCard(
    modifier: Modifier = Modifier,
    onScaleChange: (Float) -> Unit = {},
) {
    val preferences = remember { Injekt.get<SubtitlePreferences>() }
    // The size is honoured by both engines: Media3 takes it as a parameter on setSubtitleScale, and the
    // stored value is applied when the player opens. The position, the ASS override and everything else
    // here is libmpv's alone. Named for what it is: true on Media3, where those controls are hidden and
    // no MPVLib call is made.
    val onMedia3 = Injekt.get<PlayerPreferences>().playerEngine().get() == PlayerEngineType.MEDIA3
    var isExpanded by remember { mutableStateOf(true) }
    ExpandableCard(
        isExpanded,
        title = {
            Row(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.medium)) {
                Icon(Icons.Default.Tune, null)
                Text(stringResource(AYMR.strings.player_sheets_sub_misc_title))
            }
        },
        onExpand = { isExpanded = !isExpanded },
        modifier.widthIn(max = CARDS_MAX_WIDTH),
        colors = panelCardsColors(),
    ) {
        Column {
            var overrideAssSubs by remember {
                // libmpv's own property, read only where there is an mpv core to read it from.
                mutableStateOf(!onMedia3 && MPVLib.getPropertyString("sub-ass-override") == "force")
            }
            if (!onMedia3) {
                SwitchPreference(
                    overrideAssSubs,
                    onValueChange = {
                        overrideAssSubs = it
                        preferences.overrideSubsASS().set(it)
                        MPVLib.setPropertyString("sub-ass-override", if (it) "force" else "scale")
                    },
                    content = { Text(stringResource(AYMR.strings.player_sheets_sub_override_ass)) },
                    modifier = Modifier
                        .fillMaxWidth(),
                )
            }
            // The saved setting, not libmpv's live property: on the Media3 engine there is no mpv
            // property to read, so the slider started from a number that had nothing to do with
            // what he had chosen.
            var subScale by remember {
                // A size saved before the slider had this floor is lifted onto it, so the thumb is
                // never drawn outside the range it can move in.
                mutableStateOf(preferences.subtitleFontScale().get().coerceAtLeast(MIN_SUBTITLE_SCALE))
            }
            var subPos by remember {
                mutableStateOf(if (onMedia3) preferences.subtitlePos().get() else MPVLib.getPropertyInt("sub-pos"))
            }
            SliderItem(
                label = stringResource(AYMR.strings.player_sheets_sub_scale),
                value = subScale,
                // The formatter, so the digits and the decimal separator are the device's: «١٫٢٥»
                // rather than «1.25» with a Latin dot in an Arabic card.
                valueText = formatEpisodeNumber(subScale.toDouble()),
                onChange = {
                    subScale = it
                    preferences.subtitleFontScale().set(it)
                    // The running engine first, so the picture answers the drag, then the mpv
                    // property for the legacy path that has no engine behind it.
                    onScaleChange(it)
                    // The running engine answers the drag on both; this property is the legacy path
                    // with no engine behind it, and on Media3 there is no mpv core to set it on.
                    if (!onMedia3) MPVLib.setPropertyDouble("sub-scale", it.toDouble())
                },
                max = 5f,
                // From the smallest size the engine will really draw: Media3 clamps anything under
                // 0.3, so the bottom sixth of the slider moved the number and changed nothing.
                min = MIN_SUBTITLE_SCALE,
                icon = {
                    Icon(
                        Icons.Default.FormatSize,
                        null,
                    )
                },
            )
            // The note describes the mpv-only controls: it goes with them, and on Media3 - where the
            // only control left is the size slider both engines honour - it would say the opposite.
            if (!onMedia3) {
                Text(
                    text = stringResource(AYMR.strings.player_sheets_sub_mpv_only),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(
                        horizontal = MaterialTheme.padding.medium,
                        vertical = MaterialTheme.padding.extraSmall,
                    ),
                )
            }
            if (!onMedia3) {
                SliderItem(
                    label = stringResource(AYMR.strings.player_sheets_sub_position),
                    value = subPos,
                    valueText = formatEpisodeNumber(subPos.toDouble()),
                    onChange = {
                        subPos = it
                        preferences.subtitlePos().set(it)
                        MPVLib.setPropertyInt("sub-pos", it)
                    },
                    max = 150,
                    icon = {
                        Icon(
                            Icons.Default.AlignVerticalCenter,
                            null,
                        )
                    },
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = MaterialTheme.padding.medium, bottom = MaterialTheme.padding.medium),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(
                    onClick = {
                        // On Media3 the only control on screen is the size, so reset clears the size
                        // and nothing else: clearing the position and the ASS override there changed
                        // values he could not see.
                        if (!onMedia3) {
                            preferences.subtitlePos().deleteAndGet().let {
                                subPos = it
                                MPVLib.setPropertyInt("sub-pos", it)
                            }
                        }
                        preferences.subtitleFontScale().deleteAndGet().let {
                            subScale = it
                            // The size is the one the engine honours on both: the scale is pushed
                            // through the same path the slider uses, and mpv's property only on mpv.
                            onScaleChange(it)
                            if (!onMedia3) MPVLib.setPropertyDouble("sub-scale", it.toDouble())
                        }
                        if (!onMedia3) {
                            preferences.overrideSubsASS().deleteAndGet().let { overrideAssSubs = it }
                            MPVLib.setPropertyString("sub-ass-override", "scale")
                        }
                    },
                ) {
                    Row {
                        Icon(Icons.Default.EditOff, null)
                        Text(stringResource(MR.strings.action_reset))
                    }
                }
            }
        }
    }
}

/** The smallest subtitle size the engines draw: the same floor Media3 applies. */
private const val MIN_SUBTITLE_SCALE = 0.3f
