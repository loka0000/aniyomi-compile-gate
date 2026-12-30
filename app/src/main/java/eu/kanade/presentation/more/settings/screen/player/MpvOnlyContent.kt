package eu.kanade.presentation.more.settings.screen.player

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.icerock.moko.resources.StringResource
import eu.kanade.presentation.components.AppBar
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource

/**
 * What a settings screen that only libmpv honours says while Media3 is the engine.
 *
 * The decoder and advanced screens say this from their own preference lists. The custom button and
 * editor screens are not preference lists - they are screens with their own state - and they were
 * filtered out of the settings list on Media3 while saying nothing if a two-pane layout opened one
 * anyway: a pane with no word in it. This is the same sentence, in the same place, for both.
 *
 * It carries the app's own bar, back arrow included: it stands in for a screen that has one, and a
 * pane with no way back is the state this exists to avoid.
 */
@Composable
fun MpvOnlyContent(
    titleRes: StringResource,
    navigateUp: () -> Unit,
) {
    Scaffold(
        // The app's AppBar without a scroll behavior: the Scaffold here is the plain material3 one,
        // whose topBar is a plain lambda and hands nothing over. It draws a title and a back arrow,
        // which is all this pane needs.
        topBar = {
            AppBar(
                title = stringResource(titleRes),
                navigateUp = navigateUp,
            )
        },
    ) { paddingValues ->
        Text(
            text = stringResource(AYMR.strings.pref_player_mpv_only),
            modifier = Modifier
                .padding(paddingValues)
                .padding(MaterialTheme.padding.medium),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}
