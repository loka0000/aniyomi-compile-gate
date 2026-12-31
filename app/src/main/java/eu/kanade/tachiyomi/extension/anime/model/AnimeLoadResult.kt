package eu.kanade.tachiyomi.extension.anime.model

import eu.kanade.tachiyomi.extension.ExtensionLoadError

sealed interface AnimeLoadResult {
    data class Success(val extension: AnimeExtension.Installed) : AnimeLoadResult
    data class Untrusted(val extension: AnimeExtension.Untrusted) : AnimeLoadResult

    /**
     * An installed extension that could not be loaded, with what it is and why.
     *
     * It used to be an `Error` with nothing in it: no package, no reason, so the installed list had
     * no row to draw for it and no name to remove.
     */
    data class Error(
        val name: String,
        val pkgName: String,
        val versionName: String,
        val versionCode: Long,
        val isShared: Boolean,
        val reason: ExtensionLoadError,
    ) : AnimeLoadResult
}
