package eu.kanade.tachiyomi.ui.cloudstream

import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.cloudstream.CloudStreamBridge
import eu.kanade.tachiyomi.cloudstream.CloudStreamPluginInfo
import eu.kanade.tachiyomi.cloudstream.CloudStreamRepo
import eu.kanade.tachiyomi.cloudstream.CloudStreamRepositoryResult
import eu.kanade.tachiyomi.cloudstream.InstalledCloudStreamPlugin
import eu.kanade.tachiyomi.cloudstream.PluginProblem
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * The CloudStream repositories screen.
 *
 * It reads the bridge's own state and nothing else: adding a repository, installing a plugin and
 * removing one all go through [CloudStreamBridge], which owns the files and the sources.
 */
class CloudStreamScreenModel(
    private val bridge: CloudStreamBridge = CloudStreamBridge,
    private val sourcePreferences: SourcePreferences = Injekt.get(),
) : StateScreenModel<CloudStreamScreenModel.State>(State()) {

    /** A line the screen shows once, with the detail that belongs to it when there is one. */
    data class Message(
        val resource: StringResource,
        val detail: String? = null,
    )

    data class State(
        val enabled: Boolean = true,
        val link: String = "",
        val repositories: List<CloudStreamRepo> = emptyList(),
        val plugins: List<CloudStreamPluginInfo> = emptyList(),
        val installed: List<InstalledCloudStreamPlugin> = emptyList(),
        /** How many providers each installed plugin registered, by internal name. */
        val providerCounts: Map<String, Int> = emptyMap(),
        /** Why a plugin registered nothing, by internal name. */
        val loadProblems: Map<String, PluginProblem> = emptyMap(),
        /** Why a repository's plugin list could not be read, by repository url. */
        val pluginFailures: Map<String, PluginProblem> = emptyMap(),
        /** The repository being read right now, so a slow one is named while it happens. */
        val readingRepository: String? = null,
        /** The languages he has enabled: a plugin in another one is filtered out of browse. */
        val enabledLanguages: Set<String> = emptySet(),
        /** Why an install did not happen, by internal name, so the row he pressed can say it. */
        val installFailures: Map<String, PluginProblem> = emptyMap(),
        val busy: Boolean = false,
        val message: Message? = null,
    )

    init {
        bridge.start()
        mutableState.update {
            it.copy(
                enabled = bridge.isEnabled,
                enabledLanguages = sourcePreferences.enabledLanguages().get(),
                repositories = bridge.repositories.value,
                installed = bridge.installed.value,
            )
        }
        readPlugins()
        // What each plugin loaded is the bridge's answer, not this screen's: it is followed here so a
        // plugin that installed and registered nothing says so on its own row.
        screenModelScope.launch {
            bridge.providerCounts.collect { counts ->
                mutableState.update { it.copy(providerCounts = counts) }
            }
        }
        screenModelScope.launch {
            bridge.loadProblems.collect { problems ->
                mutableState.update { it.copy(loadProblems = problems) }
            }
        }
        screenModelScope.launch {
            bridge.pluginFailures.collect { failures ->
                mutableState.update { it.copy(pluginFailures = failures) }
            }
        }
        screenModelScope.launch {
            bridge.readingRepository.collect { url ->
                mutableState.update { it.copy(readingRepository = url) }
            }
        }
    }

    fun setEnabled(enabled: Boolean) {
        bridge.setEnabled(enabled)
        mutableState.update { it.copy(enabled = enabled) }
    }

    fun setLink(value: String) = mutableState.update { it.copy(link = value) }

    fun addRepository(url: String) {
        if (url.isBlank() || state.value.busy) return
        mutableState.update { it.copy(busy = true) }
        screenModelScope.launch {
            when (val result = bridge.addRepository(url)) {
                is CloudStreamRepositoryResult.Added -> {
                    mutableState.update { current ->
                        current.copy(
                            busy = false,
                            repositories = bridge.repositories.value,
                            // The link stays in the field when it fails, so it can be corrected.
                            link = "",
                            message = null,
                        )
                    }
                    readPlugins()
                }

                is CloudStreamRepositoryResult.Failed -> {
                    mutableState.update { current ->
                        current.copy(
                            busy = false,
                            repositories = bridge.repositories.value,
                            message = result.toMessage(),
                        )
                    }
                }
            }
        }
    }

    private fun CloudStreamRepositoryResult.Failed.toMessage(): Message = when (cause) {
        CloudStreamRepositoryResult.Failed.Cause.Http ->
            Message(AYMR.strings.cloudstream_repository_http, detail)

        // The class name of whatever went wrong is not his answer: what he typed either named a
        // repository or it did not, and the sentence says that.
        CloudStreamRepositoryResult.Failed.Cause.Unreachable ->
            Message(AYMR.strings.cloudstream_repository_unreachable)

        CloudStreamRepositoryResult.Failed.Cause.NotJson ->
            Message(AYMR.strings.cloudstream_repository_not_json)

        CloudStreamRepositoryResult.Failed.Cause.NoPlugins ->
            Message(AYMR.strings.cloudstream_repository_no_plugins)

        // A code the shortener does not know is not a repository that went missing, and saying so
        // stopped him retrying a code that was simply mistyped.
        CloudStreamRepositoryResult.Failed.Cause.CodeUnknown ->
            Message(AYMR.strings.cloudstream_repository_code_unknown)

        // The page answered and no manifest was found in it: a different sentence from a file that
        // answered 404, because the thing to fix is the address, not the network.
        CloudStreamRepositoryResult.Failed.Cause.NoManifest ->
            Message(AYMR.strings.cloudstream_repository_no_manifest)
    }

    /** Reads the plugin lists again, for the row that could not be read. */
    fun retryRepository(url: String) {
        if (state.value.busy) return
        mutableState.update { it.copy(busy = true) }
        readPlugins()
    }

    fun removeRepository(url: String) {
        screenModelScope.launch {
            bridge.removeRepository(url)
            // The plugins that came from this repository went with it, so the installed list is read
            // again rather than kept: a row for a plugin that is no longer on the device would be a
            // button that does nothing.
            mutableState.update {
                it.copy(
                    repositories = bridge.repositories.value,
                    installed = bridge.installed.value,
                )
            }
            readPlugins()
        }
    }

    fun install(info: CloudStreamPluginInfo) {
        if (state.value.busy) return
        mutableState.update {
            it.copy(busy = true, installFailures = it.installFailures - info.internalName)
        }
        screenModelScope.launch {
            val result = bridge.install(info)
            mutableState.update { current ->
                current.copy(
                    busy = false,
                    installed = bridge.installed.value,
                    // The bridge's own reason stays, and it is drawn on the plugin's row rather than
                    // under the link field: the row is what he pressed.
                    installFailures = when (result) {
                        is CloudStreamBridge.InstallResult.Failed ->
                            current.installFailures + (info.internalName to result.problem)
                        is CloudStreamBridge.InstallResult.Installed -> current.installFailures
                    },
                )
            }
        }
    }

    fun removePlugin(internalName: String) {
        bridge.remove(internalName)
        mutableState.update {
            it.copy(
                installed = bridge.installed.value,
                installFailures = it.installFailures - internalName,
            )
        }
    }

    fun dismissMessage() = mutableState.update { it.copy(message = null) }

    private fun readPlugins() {
        if (state.value.repositories.isEmpty()) {
            mutableState.update { it.copy(plugins = emptyList(), busy = false) }
            return
        }
        mutableState.update { it.copy(busy = true) }
        screenModelScope.launch {
            val plugins = bridge.availablePlugins()
            mutableState.update { it.copy(plugins = plugins, busy = false) }
        }
    }
}
