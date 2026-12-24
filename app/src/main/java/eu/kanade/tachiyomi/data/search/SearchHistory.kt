package eu.kanade.tachiyomi.data.search

import tachiyomi.core.common.preference.PreferenceStore
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * What he searched for, newest first, so the search box can offer it back.
 *
 * One query per line in a single string: the order is the whole point, and a set of strings has no
 * order at all. The newest search is the first line, a search he repeats moves to the top instead of
 * appearing twice, and only the last [MAX] are kept so the list stays a suggestion and not an archive.
 */
object SearchHistory {

    private const val KEY = "pref_search_history"
    private const val MAX = 15

    private val preference by lazy { Injekt.get<PreferenceStore>().getString(KEY, "") }

    fun queries(): List<String> = preference.get()
        .lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toList()

    /** Remembers [query] as the newest search, once, and keeps the list to its length. */
    fun add(query: String) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return
        val updated = (listOf(trimmed) + queries().filterNot { it.equals(trimmed, ignoreCase = true) })
            .take(MAX)
        save(updated)
    }

    fun remove(query: String) {
        save(queries().filterNot { it == query })
    }

    fun clear() {
        save(emptyList())
    }

    private fun save(queries: List<String>) {
        preference.set(queries.joinToString("\n"))
    }
}
