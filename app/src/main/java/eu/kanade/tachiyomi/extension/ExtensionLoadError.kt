package eu.kanade.tachiyomi.extension

/**
 * Why an installed extension could not be loaded.
 *
 * An extension that fails to load is not an extension that is not installed, but the installed list
 * - the only place in the app that offers remove - was built from the ones that loaded, so a broken
 * one had no row, no reason and no way to uninstall it, and its sources simply vanished from browse.
 * The reason is kept with the package so the row can say it.
 */
enum class ExtensionLoadError {
    /** Content for adults, and the switch that allows it is off. */
    NSFW,

    /** The package cannot be read at all, or it is not installed any more. */
    MISSING_APP_INFO,

    /** The package states no version. */
    MISSING_VERSION,

    /** It asks for an extension library this app does not have. */
    LIB_VERSION,

    /** It carries no signature, or none that can be read. */
    NOT_SIGNED,

    /** Its own code could not be loaded. */
    CLASS_LOADER,

    /** It states no source class to open. */
    MISSING_SOURCE_CLASS,

    /** Its source class exists and could not be created. */
    SOURCE_CLASS,
}
