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

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BorderColor
import androidx.compose.material.icons.filled.FormatColorFill
import androidx.compose.material.icons.filled.FormatColorReset
import androidx.compose.material.icons.filled.FormatColorText
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material3.Icon
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.core.graphics.alpha
import androidx.core.graphics.blue
import androidx.core.graphics.green
import androidx.core.graphics.red
import dev.icerock.moko.resources.StringResource
import eu.kanade.presentation.player.components.ExpandableCard
import eu.kanade.presentation.player.components.TintedSliderItem
import eu.kanade.tachiyomi.ui.player.controls.CARDS_MAX_WIDTH
import eu.kanade.tachiyomi.ui.player.controls.panelCardsColors
import eu.kanade.tachiyomi.ui.player.engine.PlayerEngineType
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.ui.player.settings.SubtitlePreferences
import `is`.xyz.mpv.MPVLib
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.deleteAndGet
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

@Composable
fun SubtitleSettingsColorsCard(
    modifier: Modifier = Modifier,
) {
    val preferences = remember { Injekt.get<SubtitlePreferences>() }
    // Media3 applies all three of these colours: PlayerActivity builds its caption style from them and
    // watches them for changes. So this card is offered on both engines, and only the libmpv half of
    // each write is skipped while Media3 plays.
    val onMedia3 = Injekt.get<PlayerPreferences>().playerEngine().get() == PlayerEngineType.MEDIA3
    var isExpanded by remember { mutableStateOf(true) }
    ExpandableCard(
        isExpanded = isExpanded,
        onExpand = { isExpanded = !isExpanded },
        title = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.medium),
            ) {
                Icon(Icons.Default.Palette, null)
                Text(stringResource(AYMR.strings.player_sheets_sub_colors_title))
            }
        },
        modifier = modifier.widthIn(max = CARDS_MAX_WIDTH),
        colors = panelCardsColors(),
    ) {
        Column {
            var currentColorType by remember { mutableStateOf(SubColorType.Text) }
            var currentColor by remember { mutableIntStateOf(currentColorOf(currentColorType, onMedia3, preferences)) }
            LaunchedEffect(currentColorType) {
                currentColor = currentColorOf(currentColorType, onMedia3, preferences)
            }
            Row(
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(start = MaterialTheme.padding.extraSmall, end = MaterialTheme.padding.medium),
            ) {
                SubColorType.entries.forEach { type ->
                    IconToggleButton(
                        checked = currentColorType == type,
                        onCheckedChange = { currentColorType = type },
                    ) {
                        Icon(
                            when (type) {
                                SubColorType.Text -> Icons.Default.FormatColorText
                                SubColorType.Border -> Icons.Default.BorderColor
                                SubColorType.Background -> Icons.Default.FormatColorFill
                            },
                            null,
                        )
                    }
                }
                Text(stringResource(currentColorType.titleRes))
                Spacer(Modifier.weight(1f))
                TextButton(
                    onClick = {
                        resetColors(preferences, currentColorType, onMedia3)
                        currentColor = currentColorOf(currentColorType, onMedia3, preferences)
                    },
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Default.FormatColorReset, null)
                        Text(stringResource(MR.strings.action_reset))
                    }
                }
            }
            SubtitlesColorPicker(
                currentColor,
                onColorChange = {
                    currentColor = it
                    currentColorType.preference(preferences).set(it)
                    // The mpv property is mpv's half of the same setting; Media3 reads the preference.
                    if (!onMedia3) {
                        MPVLib.setPropertyString(currentColorType.property, it.toColorHexString())
                    }
                },
            )
        }
    }
}

fun Int.copyAsArgb(
    alpha: Int = this.alpha,
    red: Int = this.red,
    green: Int = this.green,
    blue: Int = this.blue,
) = (alpha shl 24) or (red shl 16) or (green shl 8) or blue

@OptIn(ExperimentalStdlibApi::class)
fun Int.toColorHexString() = "#" + this.toHexString().uppercase()

enum class SubColorType(
    val titleRes: StringResource,
    val property: String,
    val preference: (SubtitlePreferences) -> Preference<Int>,
) {
    Text(
        AYMR.strings.player_sheets_subtitles_color_text,
        "sub-color",
        preference = SubtitlePreferences::textColorSubtitles,
    ),
    Border(
        AYMR.strings.player_sheets_subtitles_color_border,
        "sub-border-color",
        preference = SubtitlePreferences::borderColorSubtitles,
    ),
    Background(
        AYMR.strings.player_sheets_subtitles_color_background,
        "sub-back-color",
        preference = SubtitlePreferences::backgroundColorSubtitles,
    ),
}

/**
 * Puts a colour back to its default. The preference is reset on both engines - Media3 reads it back -
 * and the libmpv property is written only while libmpv is the engine.
 */
fun resetColors(preferences: SubtitlePreferences, type: SubColorType, onMedia3: Boolean = false) {
    val text = preferences.textColorSubtitles().deleteAndGet().toColorHexString()
    val border = preferences.borderColorSubtitles().deleteAndGet().toColorHexString()
    val background = preferences.backgroundColorSubtitles().deleteAndGet().toColorHexString()
    if (onMedia3) return
    when (type) {
        SubColorType.Text -> MPVLib.setPropertyString("sub-color", text)
        SubColorType.Border -> MPVLib.setPropertyString("sub-border-color", border)
        SubColorType.Background -> MPVLib.setPropertyString("sub-back-color", background)
    }
}

/** The colour a row shows: the preference on Media3, the live mpv property while mpv plays. */
private fun currentColorOf(type: SubColorType, onMedia3: Boolean, preferences: SubtitlePreferences): Int =
    if (onMedia3) type.preference(preferences).get() else getCurrentMPVColor(type)

/**
 * The colour the subtitle card starts on.
 *
 * libmpv answers nothing at all when no subtitle is loaded, and what it does answer can still be a
 * string this cannot parse. Both used to end in a `!!`, so opening the card with nothing playing
 * crashed the panel. When there is no usable answer the card shows mpv's own default for that part
 * of the subtitle, which is what it would draw anyway.
 */
val getCurrentMPVColor: (SubColorType) -> Int = { colorType ->
    val fromMpv = MPVLib.getPropertyString(colorType.property)?.let { raw ->
        runCatching { android.graphics.Color.parseColor(raw.uppercase()) }.getOrNull()
    }
    fromMpv ?: when (colorType) {
        SubColorType.Text -> android.graphics.Color.WHITE
        SubColorType.Border -> android.graphics.Color.BLACK
        SubColorType.Background -> android.graphics.Color.TRANSPARENT
    }
}

@Composable
fun SubtitlesColorPicker(
    color: Int,
    onColorChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        TintedSliderItem(
            stringResource(AYMR.strings.player_sheets_sub_color_red),
            color.red,
            color.red.toString(),
            onChange = { onColorChange(color.copyAsArgb(red = it)) },
            max = 255,
            tint = Color.Red,
        )

        TintedSliderItem(
            stringResource(AYMR.strings.player_sheets_sub_color_green),
            color.green,
            color.green.toString(),
            onChange = { onColorChange(color.copyAsArgb(green = it)) },
            max = 255,
            tint = Color.Green,
        )

        TintedSliderItem(
            stringResource(AYMR.strings.player_sheets_sub_color_blue),
            color.blue,
            color.blue.toString(),
            onChange = { onColorChange(color.copyAsArgb(blue = it)) },
            max = 255,
            tint = Color.Blue,
        )

        TintedSliderItem(
            stringResource(AYMR.strings.player_sheets_sub_color_alpha),
            color.alpha,
            color.alpha.toString(),
            onChange = { onColorChange(color.copyAsArgb(alpha = it)) },
            max = 255,
            tint = Color.White,
        )
    }
}
