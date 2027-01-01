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

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import eu.kanade.tachiyomi.ui.player.controls.components.ControlsButton
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource

/**
 * Title block of the player, in CloudStream's shape: back, the series title, the episode title with
 * the quality of the stream that is playing beside it, and a button that starts the episode over.
 *
 * A downloaded episode carries the word download at the width of the word itself, with the quality
 * it was downloaded in beside it, so the badge never grows into a wide bar over the video.
 */
@Composable
fun TopLeftPlayerControls(
    animeTitle: String,
    mediaTitle: String,
    tmdbEpisodeTitle: String?,
    quality: String?,
    size: String? = null,
    downloaded: Boolean,
    onTitleClick: () -> Unit,
    onRestartClick: () -> Unit,
    onBackClick: () -> Unit,
    modifier: Modifier = Modifier,
    /** The interface's own direction, for the way back: the block is LTR, the arrow is not. */
    layoutDirection: LayoutDirection = LocalLayoutDirection.current,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        // Left to right in every language, so the group is packed at the physical left edge and the
        // way back is the leftmost thing on the bar: packing at the layout direction end put it on
        // the left only under an Arabic interface.
        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.mediumSmall),
    ) {
        // The arrow keeps the interface's direction so it points the way it does on every other
        // screen; only where the block sits is fixed to the physical left.
        CompositionLocalProvider(LocalLayoutDirection provides layoutDirection) {
            ControlsButton(
                icon = Icons.AutoMirrored.Default.ArrowBack,
                onClick = onBackClick,
            )
        }
        Column(
            verticalArrangement = Arrangement.spacedBy(-MaterialTheme.padding.extraSmall),
            modifier = Modifier
                .clickable(onClick = onTitleClick),
        ) {
            Text(
                animeTitle,
                fontSize = 16.sp,
                color = Color.White,
                style = MaterialTheme.typography.bodyLarge,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
            ) {
                Text(
                    mediaTitle,
                    fontSize = 14.sp,
                    color = Color.White.copy(alpha = 0.5f),
                    style = MaterialTheme.typography.bodyLarge,
                    fontStyle = FontStyle.Italic,
                )
                if (downloaded) {
                    Badge(text = stringResource(AYMR.strings.player_badge_downloaded))
                }
                if (!quality.isNullOrBlank()) {
                    Badge(text = quality)
                }
                // How big the stream is, when the server answers for it: the same number the servers
                // sheet shows, so what he picks is what he sees while it plays.
                if (!size.isNullOrBlank()) {
                    Badge(text = size)
                }
            }
            tmdbEpisodeTitle?.let {
                Text(
                    it,
                    fontSize = 12.sp,
                    color = Color.White.copy(alpha = 0.35f),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        ControlsButton(
            icon = Icons.Default.Replay,
            onClick = onRestartClick,
        )
    }
}

/** A badge the width of its own word, never wider. */
@Composable
private fun Badge(text: String) {
    Box(
        modifier = Modifier
            .widthIn(max = 120.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.9f))
            .padding(horizontal = 4.dp, vertical = 1.dp),
    ) {
        Text(
            text,
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onPrimary,
        )
    }
}

@Preview
@Composable
fun TopLeftPlayerControlsPreview() {
    TopLeftPlayerControls(
        animeTitle = "Bleach",
        mediaTitle = "Episode 1 - A Shinigami is born",
        tmdbEpisodeTitle = "The Day I Became a Shinigami",
        quality = "1080p",
        downloaded = false,
        onTitleClick = {},
        onRestartClick = {},
        onBackClick = {},
    )
}
