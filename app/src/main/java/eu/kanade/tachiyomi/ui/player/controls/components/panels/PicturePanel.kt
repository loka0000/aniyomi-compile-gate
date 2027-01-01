package eu.kanade.tachiyomi.ui.player.controls.components.panels

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.constraintlayout.compose.ConstraintLayout
import eu.kanade.tachiyomi.ui.player.controls.CARDS_MAX_WIDTH
import eu.kanade.tachiyomi.ui.player.controls.panelCardsColors
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * The picture controls of the Media3 player: brightness, contrast and saturation.
 *
 * Three controls, each neutral in the middle and 0 by default, so a picture he has not touched is
 * the picture the stream says. They go through Media3's effects pipeline, which the engine only
 * attaches when at least one of them is away from neutral.
 *
 * HDR is left alone. Brightness and saturation refuse HDR in Media3 1.4.1 and would fail the video
 * rather than change it, so the controls say why they are unavailable there instead of being drawn
 * as something that works.
 */
@Composable
fun PicturePanel(
    onDismissRequest: () -> Unit,
    /** Whether the engine can take them now: false on HDR, and false after they failed here. */
    available: Boolean,
    onControlsChanged: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val preferences = remember { Injekt.get<PlayerPreferences>() }
    ConstraintLayout(
        modifier = modifier
            .fillMaxSize()
            .padding(MaterialTheme.padding.medium),
    ) {
        val card = createRef()
        Card(
            modifier = Modifier
                .constrainAs(card) {
                    linkTo(parent.top, parent.bottom, bias = 0.8f)
                    end.linkTo(parent.end)
                }
                .widthIn(max = CARDS_MAX_WIDTH),
            colors = panelCardsColors(),
        ) {
            PictureCardContent(preferences, available, onDismissRequest, onControlsChanged)
        }
    }
}

@Composable
private fun PictureCardContent(
    preferences: PlayerPreferences,
    available: Boolean,
    onDismissRequest: () -> Unit,
    onControlsChanged: () -> Unit,
) {
    Column(
        modifier = Modifier.padding(MaterialTheme.padding.medium),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(AYMR.strings.pref_player_picture),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onDismissRequest) {
                Icon(Icons.Default.Close, contentDescription = null)
            }
        }
        if (!available) {
            Text(
                text = stringResource(AYMR.strings.pref_player_picture_hdr),
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Start,
                modifier = Modifier.fillMaxWidth(),
            )
            return@Column
        }
        PictureSlider(
            label = stringResource(AYMR.strings.pref_player_picture_brightness),
            preference = preferences.pictureBrightness(),
            onChange = onControlsChanged,
        )
        PictureSlider(
            label = stringResource(AYMR.strings.pref_player_picture_contrast),
            preference = preferences.pictureContrast(),
            onChange = onControlsChanged,
        )
        PictureSlider(
            label = stringResource(AYMR.strings.pref_player_picture_saturation),
            preference = preferences.pictureSaturation(),
            onChange = onControlsChanged,
        )
    }
}

@Composable
private fun PictureSlider(
    label: String,
    preference: tachiyomi.core.common.preference.Preference<Int>,
    onChange: () -> Unit,
) {
    val value by preference.collectAsState()
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(text = label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text(text = value.toString(), style = MaterialTheme.typography.bodySmall)
        }
        Slider(
            value = value.toFloat(),
            onValueChange = { raw ->
                // Whole percent steps: a value the pipeline can hold exactly, and a number he can
                // read back.
                preference.set(raw.toInt())
            },
            onValueChangeFinished = onChange,
            valueRange = -100f..100f,
            steps = 199,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
