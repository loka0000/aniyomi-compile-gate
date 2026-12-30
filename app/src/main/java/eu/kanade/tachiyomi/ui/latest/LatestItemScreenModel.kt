package eu.kanade.tachiyomi.ui.latest

import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.tachiyomi.data.catalog.CatalogDetail
import eu.kanade.tachiyomi.data.catalog.CatalogDetailLoader
import eu.kanade.tachiyomi.data.catalog.CatalogItem
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** One catalogue entry's own page: what the tracker knows about that title. */
class LatestItemScreenModel(
    private val item: CatalogItem,
) : StateScreenModel<LatestItemScreenModel.State>(State()) {

    data class State(
        val detail: CatalogDetail? = null,
        val loading: Boolean = true,
    )

    init {
        screenModelScope.launch {
            val detail = CatalogDetailLoader.load(item)
            mutableState.update { it.copy(detail = detail, loading = false) }
        }
    }
}
