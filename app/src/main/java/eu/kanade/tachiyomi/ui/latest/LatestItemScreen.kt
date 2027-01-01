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
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.latest.ExtensionChooser
import eu.kanade.presentation.latest.LatestItemContent
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.catalog.CatalogItem
import eu.kanade.tachiyomi.data.catalog.CatalogPlayback
import eu.kanade.tachiyomi.ui.browse.anime.source.globalsearch.GlobalAnimeSearchScreen
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import kotlinx.coroutines.launch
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
        // Keyed by the episode's place in the list - its season and its number - and not by the
        // number alone: a series with two seasons has an episode 1 in each, and a press on S2E1
        // used to spin S1E1 and put the reason on the wrong row.
        var playingEpisode by remember { mutableStateOf<Pair<Int?, Int>?>(null) }
        var failures by remember {
            mutableStateOf<Map<Pair<Int?, Int>, CatalogPlayback.Result>>(emptyMap())
        }
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val playerPreferences: PlayerPreferences by injectLazy()

        LatestItemContent(
            item = item,
            state = state,
            onBack = { navigator.pop() },
            onSearch = { choosingExtension = true },
            playingEpisode = playingEpisode,
            failures = failures,
            onPlay = { episode ->
                // One play at a time: a second press while the extensions are being asked would
                // start a second search over the same title.
                if (playingEpisode == null) {
                    val key = episode.season to episode.number
                    playingEpisode = key
                    // The old reason goes as the new attempt starts, so the row never shows a stale one.
                    failures = failures - key
                    // The episode's place in the list, which is what a list numbering a series
                    // straight through counts by: there, «الموسم ٢ · حلقة ٥» is the list's episode
                    // seventeen, and the row carrying five is season one's fifth. Read here, where
                    // the list is, and passed beside the number.
                    val runningNumber = state.detail?.episodes
                        ?.indexOfFirst { it.number == episode.number && it.season == episode.season }
                        ?.takeIf { it >= 0 }
                        ?.plus(1)
                    scope.launch {
                        val result = CatalogPlayback.play(
                            context = context,
                            item = item,
                            episodeNumber = episode.number,
                            // The season goes with it: a series with two seasons has an episode
                            // one in each, and the number alone played season one's.
                            episodeSeason = episode.season,
                            episodeRunningNumber = runningNumber,
                            externalPlayer = playerPreferences.alwaysUseExternalPlayer().get(),
                        )
                        playingEpisode = null
                        // The reason goes on the episode's own row and stays there; a toast would
                        // have taken it away again before he could read it.
                        if (result != CatalogPlayback.Result.Started) {
                            failures = failures + (key to result)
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
