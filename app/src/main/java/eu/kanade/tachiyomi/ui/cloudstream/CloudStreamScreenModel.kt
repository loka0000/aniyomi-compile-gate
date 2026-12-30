package eu.kanade.tachiyomi.ui.cloudstream

import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.cloudstream.CloudStreamBridge
import eu.kanade.tachiyomi.cloudstream.CloudStreamPluginInfo
import eu.kanade.tachiyomi.cloudstream.CloudStreamRepo
import eu.kanade.tachiyomi.cloudstream.InstalledCloudStreamPlugin
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import tachiyomi.i18n.aniyomi.AYMR

/**
 * The CloudStream repositories screen.
 *
 * It reads the bridge's own state and nothing else: adding a repository, installing a plugin and
 * removing one all go through [CloudStreamBridge], which owns the files and the sources.
 */
class CloudStreamScreenModel(
    private val bridge: CloudStreamBridge = CloudStreamBridge,
) : StateScreenModel<CloudStreamScreenModel.State>(State()) {

    data class State(
        val enabled: Boolean = true,
        val repositories: List<CloudStreamRepo> = emptyList(),
        val plugins: List<CloudStreamPluginInfo> = emptyList(),
        val installed: List<InstalledCloudStreamPlugin> = emptyList(),
        val busy: Boolean = false,
        val message: StringResource? = null,
    )

    init {
        bridge.start()
        mutableState.update {
            it.copy(
                enabled = bridge.isEnabled,
                repositories = bridge.repositories.value,
                installed = bridge.installed.value,
            )
        }
        readPlugins()
    }

    fun setEnabled(enabled: Boolean) {
        bridge.setEnabled(enabled)
        mutableState.update { it.copy(enabled = enabled) }
    }

    fun addRepository(url: String) {
        if (url.isBlank() || state.value.busy) return
        mutableState.update { it.copy(busy = true) }
        screenModelScope.launch {
            val result = bridge.addRepository(url)
            mutableState.update { current ->
                current.copy(
                    busy = false,
                    repositories = bridge.repositories.value,
                    message = if (result.isSuccess) null else AYMR.strings.cloudstream_repository_failed,
                )
            }
            if (result.isSuccess) readPlugins()
        }
    }

    fun removeRepository(url: String) {
        screenModelScope.launch {
            bridge.removeRepository(url)
            mutableState.update { it.copy(repositories = bridge.repositories.value) }
            readPlugins()
        }
    }

    fun install(info: CloudStreamPluginInfo) {
        if (state.value.busy) return
        mutableState.update { it.copy(busy = true) }
        screenModelScope.launch {
            val result = bridge.install(info)
            mutableState.update { current ->
                current.copy(
                    busy = false,
                    installed = bridge.installed.value,
                    message = if (result.isSuccess) null else AYMR.strings.cloudstream_install_failed,
                )
            }
        }
    }

    fun removePlugin(internalName: String) {
        bridge.remove(internalName)
        mutableState.update { it.copy(installed = bridge.installed.value) }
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
