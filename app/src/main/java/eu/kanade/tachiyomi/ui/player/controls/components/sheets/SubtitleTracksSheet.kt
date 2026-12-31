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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreTime
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import eu.kanade.presentation.util.formatEpisodeNumber
import eu.kanade.tachiyomi.data.subtitle.SubtitleTranslation
import eu.kanade.tachiyomi.ui.player.PlayerViewModel
import eu.kanade.tachiyomi.ui.player.PlayerViewModel.VideoTrack
import eu.kanade.tachiyomi.ui.player.SubtitleSources
import kotlinx.collections.immutable.ImmutableList
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource

@Composable
fun SubtitlesSheet(
    tracks: ImmutableList<VideoTrack>,
    selectedTracks: ImmutableList<Int>,
    onSelect: (Int) -> Unit,
    onAddSubtitle: () -> Unit,
    onOpenSubtitleSettings: () -> Unit,
    onOpenSubtitleDelay: () -> Unit,
    onDismissRequest: () -> Unit,
    subtitleDelaySupported: Boolean = true,
    // Its own capability, not the delay flag: the palette opens the appearance settings, which have
    // nothing to do with a delay being supported. The palette itself is offered on both engines, so
    // this is not an engine test: the flag defaults to false - a forgotten argument must hide the
    // button rather than show it - and the only caller passes it explicitly.
    subtitleAppearanceSupported: Boolean = false,
    /** What a translation of the selected track is doing, or null when the sheet has no such action. */
    translationState: PlayerViewModel.TranslationState? = null,
    /**
     * The source track a translation was already made from, or null when none was. The action is
     * offered for every other track: one translation should not close the door on the rest.
     */
    translatedFromLabel: String? = null,
    onTranslate: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    GenericTracksSheet(
        tracks = tracks,
        onDismissRequest = onDismissRequest,
        header = {
            TrackSheetTitle(
                title = stringResource(AYMR.strings.pref_player_subtitle),
                actions = {
                    if (subtitleAppearanceSupported) {
                        TextButton(onClick = onOpenSubtitleSettings) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
                            ) {
                                Icon(imageVector = Icons.Default.Palette, contentDescription = null)
                                Text(text = stringResource(AYMR.strings.player_sheets_track_palette))
                            }
                        }
                    }
                    if (subtitleDelaySupported) {
                        TextButton(onClick = onOpenSubtitleDelay) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
                            ) {
                                Icon(imageVector = Icons.Default.MoreTime, contentDescription = null)
                                Text(text = stringResource(AYMR.strings.player_sheets_track_delay))
                            }
                        }
                    }
                },
            )
            AddTrackRow(
                title = stringResource(AYMR.strings.player_sheets_add_ext_sub),
                onClick = onAddSubtitle,
            )
            // The translation, under the list and not hidden behind a menu: it is the reason this
            // sheet is open for anyone who needs Arabic. The line under it is the state, because a
            // model download on a slow connection must not look like a button that did nothing.
            // Hidden for the track that was already translated, for a translated track itself (it is
            // not a source: offering it translated Arabic into Arabic and then blamed the track), and
            // with nothing selected, where there is nothing to translate.
            // The list opens with the Off row, so «nothing selected» arrives here as the Off row's
            // own id: counting it made its name a selection, the translate row was offered, and
            // pressing it answered that the subtitle was embedded in the file. Only a real track
            // counts as something to translate.
            val selectedName = tracks
                .firstOrNull { it.id >= 0 && it.id == selectedTracks.firstOrNull() }
                ?.name
            val alreadyTranslated = translatedFromLabel != null && selectedName == translatedFromLabel
            val selectedIsMachine = SubtitleSources.of(selectedName) == SubtitleSources.MACHINE
            if (translationState != null && selectedName != null && !alreadyTranslated && !selectedIsMachine) {
                AddTrackRow(
                    title = stringResource(AYMR.strings.subtitle_translate_action),
                    onClick = onTranslate,
                )
                translationNote(translationState)?.let { note ->
                    Text(
                        text = note,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(
                            horizontal = MaterialTheme.padding.medium,
                            vertical = MaterialTheme.padding.extraSmall,
                        ),
                    )
                }
            }
        },
        track = { track ->
            // «Off» is chosen when nothing else is: indexOf(-1) used to find the empty second slot
            // of the pair and drew the Off row ticked with «#2» beside a subtitle that was playing.
            val selected = if (track.id < 0) {
                if (selectedTracks.none { it >= 0 }) 0 else -1
            } else {
                selectedTracks.indexOf(track.id)
            }
            SubtitleTrackRow(
                title = getTrackTitle(track),
                source = SubtitleSources.of(track.name) ?: SubtitleSources.EMBEDDED,
                selected = selected,
                showIndex = track.id >= 0,
                onClick = { onSelect(track.id) },
            )
        },
        footer = {
            Column(
                modifier = modifier
                    .padding(MaterialTheme.padding.medium)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.medium),
                horizontalAlignment = Alignment.Start,
            ) {
                Icon(Icons.Outlined.Info, null)
                Text(stringResource(AYMR.strings.player_sheets_subtitles_footer_secondary_sid_no_styles))
            }
        },
        modifier = modifier,
    )
}

@Composable
fun SubtitleTrackRow(
    title: String,
    selected: Int, // -1 unselected, otherwise return 0 and 1 for the selected indices
    onClick: () -> Unit,
    source: String? = null,
    /** Whether to print the track's place («#1», «#2»). The Off row has no place. */
    showIndex: Boolean = true,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = MaterialTheme.padding.small, end = MaterialTheme.padding.medium),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            checked = selected > -1,
            onCheckedChange = { _ -> onClick() },
        )
        Text(
            text = title,
            fontStyle = if (selected > -1) FontStyle.Italic else FontStyle.Normal,
            fontWeight = if (selected > -1) FontWeight.ExtraBold else FontWeight.Normal,
        )
        if (!source.isNullOrBlank()) {
            Text(
                text = " · $source",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.weight(1f))
        if (selected != -1 && showIndex) {
            Text(
                text = "#${selected + 1}",
                fontStyle = if (selected > -1) FontStyle.Italic else FontStyle.Normal,
                fontWeight = if (selected > -1) FontWeight.ExtraBold else FontWeight.Normal,
            )
        }
    }
}

/** The line under the translation action: what it is doing, or why it cannot. */
@Composable
private fun translationNote(state: PlayerViewModel.TranslationState): String? = when (state) {
    PlayerViewModel.TranslationState.Idle -> null
    PlayerViewModel.TranslationState.Downloading ->
        stringResource(AYMR.strings.subtitle_translate_downloading)
    is PlayerViewModel.TranslationState.Working -> pluralStringResource(
        AYMR.plurals.subtitle_translate_progress,
        state.total,
        formatEpisodeNumber(state.done.toDouble()),
        formatEpisodeNumber(state.total.toDouble()),
    )
    PlayerViewModel.TranslationState.Embedded ->
        stringResource(AYMR.strings.subtitle_translate_embedded)
    is PlayerViewModel.TranslationState.Failed -> when (state.reason) {
        SubtitleTranslation.Reason.NotSupported ->
            stringResource(AYMR.strings.subtitle_translate_unsupported)
        SubtitleTranslation.Reason.DownloadFailed ->
            stringResource(AYMR.strings.subtitle_translate_download_failed)
        SubtitleTranslation.Reason.AlreadyArabic ->
            stringResource(AYMR.strings.subtitle_translate_already_arabic)
        SubtitleTranslation.Reason.Failed ->
            stringResource(AYMR.strings.subtitle_translate_failed)
    }
}
