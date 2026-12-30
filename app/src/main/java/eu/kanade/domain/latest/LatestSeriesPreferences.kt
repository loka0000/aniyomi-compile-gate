package eu.kanade.domain.latest

import tachiyomi.core.common.preference.PreferenceStore

/**
 * How he arranged the rows of the «آخر المسلسلات» page.
 *
 * The order is stored as the section keys joined by commas, so a section added in a later version
 * lands at the end of his order instead of vanishing from it.
 */
class LatestSeriesPreferences(
    private val preferenceStore: PreferenceStore,
) {
    fun sectionOrder() = preferenceStore.getString("pref_latest_section_order", "")
}
