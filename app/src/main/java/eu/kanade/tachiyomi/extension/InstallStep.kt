package eu.kanade.tachiyomi.extension

/**
 * Where an install or an update of an extension has got to.
 *
 * [Error] carries why. It used to be a bare constant, so the extension list could draw a retry arrow
 * and nothing else - a failed install said that it failed and never what happened, and he pressed it
 * again with nothing to go on.
 */
sealed class InstallStep {
    data object Idle : InstallStep()
    data object Pending : InstallStep()
    data object Downloading : InstallStep()
    data object Installing : InstallStep()
    data object Installed : InstallStep()
    data class Error(val problem: InstallProblem) : InstallStep()

    fun isCompleted(): Boolean {
        return this is Installed || this is Error || this is Idle
    }
}
