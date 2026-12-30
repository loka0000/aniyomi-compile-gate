package eu.kanade.tachiyomi.cloudstream

import tachiyomi.core.common.preference.PreferenceStore

/**
 * The bridge's own storage, kept apart from every other preference in the app.
 *
 * Its own keys, its own values: removing the bridge leaves three unused keys behind and nothing else.
 */
class CloudStreamPreferences(
    private val preferenceStore: PreferenceStore,
) {
    fun enabled() = preferenceStore.getBoolean(KEY_ENABLED, true)

    fun repositories() = preferenceStore.getString(KEY_REPOSITORIES, "")

    fun plugins() = preferenceStore.getString(KEY_PLUGINS, "")

    companion object {
        const val KEY_ENABLED = "cloudstream_bridge_enabled"
        const val KEY_REPOSITORIES = "cloudstream_bridge_repositories"
        const val KEY_PLUGINS = "cloudstream_bridge_plugins"
    }
}
