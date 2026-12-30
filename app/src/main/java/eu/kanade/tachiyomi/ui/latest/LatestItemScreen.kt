package eu.kanade.tachiyomi.ui.latest

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.latest.ExtensionChooser
import eu.kanade.presentation.latest.LatestItemContent
import eu.kanade.tachiyomi.data.catalog.CatalogItem
import eu.kanade.tachiyomi.ui.browse.anime.source.globalsearch.GlobalAnimeSearchScreen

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

        LatestItemContent(
            item = item,
            state = state,
            onBack = { navigator.pop() },
            onSearch = { choosingExtension = true },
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
