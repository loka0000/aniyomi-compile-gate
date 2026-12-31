package eu.kanade.tachiyomi.ui.latest

import androidx.compose.animation.graphics.res.animatedVectorResource
import androidx.compose.animation.graphics.res.rememberAnimatedVectorPainter
import androidx.compose.animation.graphics.vector.AnimatedImageVector
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.currentOrThrow
import cafe.adriel.voyager.navigator.tab.LocalTabNavigator
import cafe.adriel.voyager.navigator.tab.TabOptions
import eu.kanade.domain.entries.anime.model.toDomainAnime
import eu.kanade.domain.ui.model.NavStyle
import eu.kanade.presentation.latest.LatestSeriesScreen
import eu.kanade.presentation.util.Tab
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.data.catalog.CatalogKind
import eu.kanade.tachiyomi.data.catalog.CatalogSource
import eu.kanade.tachiyomi.ui.entries.anime.AnimeScreen
import eu.kanade.tachiyomi.ui.main.MainActivity
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import tachiyomi.domain.entries.anime.interactor.NetworkToLocalAnime
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy

/** Tapping the tab again asks the page for a fresh read, the way the other tabs do. */
private val refreshEvent = Channel<Unit>(Channel.CONFLATED)

data object LatestSeriesTab : Tab {

    override val options: TabOptions
        @Composable
        get() {
            val isSelected = LocalTabNavigator.current.current.key == key
            val image = AnimatedImageVector.animatedVectorResource(R.drawable.anim_history_enter)
            val index: UShort = when (currentNavigationStyle()) {
                NavStyle.MOVE_HISTORY_TO_MORE -> 5u
                NavStyle.MOVE_BROWSE_TO_MORE -> 3u
                else -> 2u
            }
            return TabOptions(
                index = index,
                title = stringResource(AYMR.strings.latest_series_title),
                icon = rememberAnimatedVectorPainter(image, isSelected),
            )
        }

    override suspend fun onReselect(navigator: Navigator) {
        refreshEvent.send(Unit)
    }

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val screenModel = rememberScreenModel { LatestSeriesScreenModel() }
        val state by screenModel.state.collectAsState()
        val networkToLocalAnime: NetworkToLocalAnime by injectLazy()

        val navigator = LocalNavigator.currentOrThrow
        val scope = rememberCoroutineScope()

        LatestSeriesScreen(
            state = state,
            onRefresh = screenModel::refresh,
            onMove = screenModel::move,
            onReorderingChange = screenModel::setReordering,
            onClickItem = { entry ->
                val ref = entry.fromExtension
                if (ref == null) {
                    // A tracker's card opens the ordinary series page too, through the catalogue
                    // source: the page he asked for is that page, not a page that resembles it.
                    scope.launch {
                        val kind = if (entry.kind == CatalogKind.FILM) "movie" else "tv"
                        val remoteId = if (entry.sourceId == "tmdb") entry.remoteId else 0L
                        val anime = networkToLocalAnime.await(
                            SAnime.create().apply {
                                url = CatalogSource.url(kind, remoteId)
                                title = entry.title
                                thumbnail_url = entry.posterUrl
                                description = entry.description
                                genre = null
                                status = SAnime.UNKNOWN
                                initialized = false
                            }.toDomainAnime(CatalogSource.ID),
                        )
                        navigator.push(AnimeScreen(anime.id, fromSource = true))
                    }
                } else {
                    // A play lives in the extension itself: open the real entry, with its own
                    // episodes and servers, instead of a tracker page that knows nothing of them.
                    scope.launch {
                        val source = Injekt.get<AnimeSourceManager>().get(ref.sourceId) ?: return@launch
                        val anime = networkToLocalAnime.await(
                            SAnime.create().apply {
                                url = ref.url
                                title = entry.title
                                thumbnail_url = entry.posterUrl
                                description = entry.description
                                initialized = false
                            }.toDomainAnime(source.id),
                        )
                        navigator.push(AnimeScreen(anime.id, fromSource = true))
                    }
                }
            },
        )

        LaunchedEffect(Unit) {
            (context as? MainActivity)?.ready = true
        }
        LaunchedEffect(Unit) {
            refreshEvent.receiveAsFlow().collect { screenModel.refresh() }
        }
    }
}
