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

import android.content.res.Configuration
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.material3.CardColors
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.ui.player.Panels
import eu.kanade.tachiyomi.ui.player.controls.components.panels.AudioDelayPanel
import eu.kanade.tachiyomi.ui.player.controls.components.panels.PicturePanel
import eu.kanade.tachiyomi.ui.player.controls.components.panels.SubtitleDelayPanel
import eu.kanade.tachiyomi.ui.player.controls.components.panels.SubtitleSettingsPanel
import eu.kanade.tachiyomi.ui.player.controls.components.panels.VideoFiltersPanel
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

@Composable
fun PlayerPanels(
    panelShown: Panels,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    subtitleDelayMs: Int? = null,
    onSubtitleDelayChange: (Int) -> Unit = {},
    onSubtitleScaleChange: (Float) -> Unit = {},
    onPictureControlsChanged: () -> Unit = {},
    pictureControlsAvailable: Boolean = false,
    pictureControlsFailed: Boolean = false,
) {
    // The panel docks at the end of the row, so it has to slide in from that same side: a fixed
    // positive offset brought it in from the right in Arabic too, where it lands on the left. The
    // subtitle settings are the one panel that sits at the start in portrait, so the side follows
    // both the layout direction and which panel is coming.
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val portrait = LocalConfiguration.current.orientation == Configuration.ORIENTATION_PORTRAIT
    AnimatedContent(
        targetState = panelShown,
        label = "panels",
        contentAlignment = Alignment.CenterEnd,
        contentKey = { it.name },
        transitionSpec = {
            val atStart = portrait && targetState == Panels.SubtitleSettings
            val fromTheRight = if (atStart) rtl else !rtl
            val way = if (fromTheRight) 1 else -1
            fadeIn() + slideInHorizontally { way * it / 3 } togetherWith
                fadeOut() + slideOutHorizontally { way * it / 2 }
        },
        modifier = modifier,
    ) { currentPanel ->
        when (currentPanel) {
            Panels.None -> {
                Box(Modifier.fillMaxHeight())
            }
            Panels.SubtitleSettings -> {
                SubtitleSettingsPanel(
                    onDismissRequest = onDismissRequest,
                    onScaleChange = onSubtitleScaleChange,
                )
            }
            Panels.SubtitleDelay -> {
                SubtitleDelayPanel(
                    onDismissRequest = onDismissRequest,
                    engineDelayMs = subtitleDelayMs,
                    onEngineDelayChange = onSubtitleDelayChange,
                )
            }
            Panels.AudioDelay -> {
                AudioDelayPanel(onDismissRequest)
            }
            Panels.VideoFilters -> {
                VideoFiltersPanel(onDismissRequest)
            }
            Panels.Picture -> {
                PicturePanel(
                    onDismissRequest = onDismissRequest,
                    available = pictureControlsAvailable,
                    failed = pictureControlsFailed,
                    onControlsChanged = onPictureControlsChanged,
                )
            }
        }
    }
}

val CARDS_MAX_WIDTH = 420.dp
val panelCardsColors: @Composable () -> CardColors = {
    val playerPreferences = remember { Injekt.get<PlayerPreferences>() }

    val colors = CardDefaults.cardColors()
    colors.copy(
        containerColor = MaterialTheme.colorScheme.surface.copy(playerPreferences.panelOpacity().get() / 100f),
        disabledContainerColor = MaterialTheme.colorScheme.surfaceDim.copy(
            playerPreferences.panelOpacity().get() / 100f,
        ),
    )
}
