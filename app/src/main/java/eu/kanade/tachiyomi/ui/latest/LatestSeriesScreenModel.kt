package eu.kanade.tachiyomi.ui.latest

import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.domain.latest.LatestSeriesPreferences
import eu.kanade.tachiyomi.data.catalog.CatalogFeeds
import eu.kanade.tachiyomi.data.catalog.CatalogRow
import eu.kanade.tachiyomi.data.catalog.CatalogSection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import tachiyomi.domain.tmdb.service.TmdbPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * The «آخر المسلسلات» page.
 *
 * Every row is read on its own and lands as soon as it answers, so the first row he cares about does
 * not wait for the slowest tracker. The order is his, and it is remembered.
 */
class LatestSeriesScreenModel(
    private val preferences: LatestSeriesPreferences = Injekt.get(),
    private val tmdbPreferences: TmdbPreferences = Injekt.get(),
) : StateScreenModel<LatestSeriesScreenModel.State>(State()) {

    data class State(
        val order: List<CatalogSection> = CatalogSection.DEFAULT_ORDER,
        val rows: Map<CatalogSection, CatalogRow> = emptyMap(),
        val loading: Boolean = true,
        val refreshing: Boolean = false,
        val reordering: Boolean = false,
    )

    private var loadJob: Job? = null

    /** The TMDB key the rows on screen were read with, so a new key never reuses the old rows. */
    private var lastKey: String? = null

    init {
        mutableState.update { it.copy(order = CatalogSection.orderFrom(preferences.sectionOrder().get())) }
        load(fresh = false)
    }

    fun refresh() = load(fresh = true)

    fun setReordering(reordering: Boolean) = mutableState.update { it.copy(reordering = reordering) }

    /** Moves a row one place up or down, and remembers the order it leaves behind. */
    fun move(section: CatalogSection, up: Boolean) {
        val current = state.value.order
        val index = current.indexOf(section)
        if (index < 0) return
        val target = if (up) index - 1 else index + 1
        if (target !in current.indices) return

        val reordered = current.toMutableList().apply { add(target, removeAt(index)) }
        preferences.sectionOrder().set(CatalogSection.orderToString(reordered))
        mutableState.update { it.copy(order = reordered) }
    }

    private fun load(fresh: Boolean) {
        loadJob?.cancel()
        loadJob = screenModelScope.launch {
            mutableState.update { it.copy(refreshing = it.rows.isNotEmpty()) }
            if (fresh) CatalogFeeds.forget()

            val key = tmdbPreferences.apiKey().get()
            // A key he has just changed is a new page: nothing read under the old one is reused.
            if (lastKey != null && lastKey != key) CatalogFeeds.forget()
            lastKey = key
            coroutineScope {
                state.value.order.map { section ->
                    async(Dispatchers.IO) {
                        val row = CatalogFeeds.row(section, key, fresh)
                        mutableState.update { it.copy(rows = it.rows + (section to row)) }
                    }
                }.awaitAll()
            }

            mutableState.update { it.copy(loading = false, refreshing = false) }
        }
    }
}
