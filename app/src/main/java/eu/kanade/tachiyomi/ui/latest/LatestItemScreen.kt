package eu.kanade.tachiyomi.ui.latest

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.latest.ExtensionChooser
import eu.kanade.presentation.latest.LatestItemContent
import eu.kanade.tachiyomi.data.catalog.CatalogItem
import eu.kanade.tachiyomi.data.catalog.CatalogPlayback
import eu.kanade.tachiyomi.ui.browse.anime.source.globalsearch.GlobalAnimeSearchScreen
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.launch
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.injectLazy

/** The page a catalogue card opens. */
class LatestItemScreen(
    private val item: CatalogItem,
) : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val screenModel = rememberScreenModel { LatestItemScreenModel(item) }
        val state by screenModel.state.collectAsState()

        var choosingExtension by remember { mutableStateOf(false) }
        var playingEpisode by remember { mutableStateOf<Int?>(null) }
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val playerPreferences: PlayerPreferences by injectLazy()

        LatestItemContent(
            item = item,
            state = state,
            onBack = { navigator.pop() },
            onSearch = { choosingExtension = true },
            playingEpisode = playingEpisode,
            onPlay = { episode ->
                // One play at a time: a second press while the extensions are being asked would
                // start a second search over the same title.
                if (playingEpisode == null) {
                    playingEpisode = episode.number
                    scope.launch {
                        val result = CatalogPlayback.play(
                            context = context,
                            item = item,
                            episodeNumber = episode.number,
                            externalPlayer = playerPreferences.alwaysUseExternalPlayer().get(),
                        )
                        playingEpisode = null
                        when (result) {
                            CatalogPlayback.Result.Started -> Unit
                            CatalogPlayback.Result.NoExtension -> context.toast(AYMR.strings.latest_play_no_extension)
                            CatalogPlayback.Result.NoEpisode -> context.toast(AYMR.strings.latest_play_no_episode)
                            CatalogPlayback.Result.NoServer -> context.toast(AYMR.strings.latest_play_no_server)
                            CatalogPlayback.Result.NoVideo -> context.toast(AYMR.strings.latest_play_no_video)
                            CatalogPlayback.Result.TookTooLong -> context.toast(AYMR.strings.latest_play_took_too_long)
                        }
                    }
                }
            },
        )

        if (choosingExtension) {
            ExtensionChooser(
                onDismiss = { choosingExtension = false },
                onPick = { pkgName ->
                    choosingExtension = false
                    navigator.push(
                        GlobalAnimeSearchScreen(searchQuery = item.title, extensionFilter = pkgName),
                    )
                },
            )
        }
    }
}
