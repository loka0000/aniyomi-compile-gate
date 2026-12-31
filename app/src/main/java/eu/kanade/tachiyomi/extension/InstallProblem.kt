package eu.kanade.tachiyomi.extension

/**
 * Why an install or an update of an extension did not finish, in the app's own words when shown.
 */
enum class InstallProblem {
    /** The APK never arrived: the download failed, or what it wrote is gone. */
    DOWNLOAD,

    /** The APK arrived and the package could not be installed from it. */
    INSTALL,

    /** The APK could not be written on this phone. */
    STORAGE,

    /** The queue was dropped - the install service went away before it finished. */
    UNKNOWN,
}
