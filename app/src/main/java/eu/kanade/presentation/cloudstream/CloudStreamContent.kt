package eu.kanade.presentation.cloudstream

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.components.AppBar
import eu.kanade.tachiyomi.cloudstream.CloudStreamPluginInfo
import eu.kanade.tachiyomi.cloudstream.CloudStreamRepo
import eu.kanade.tachiyomi.cloudstream.InstalledCloudStreamPlugin
import eu.kanade.tachiyomi.ui.cloudstream.CloudStreamScreenModel
import eu.kanade.tachiyomi.util.system.toast
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource

/**
 * CloudStream repositories: a link, the plugins it offers, and which of them are installed.
 *
 * Everything on this screen is the bridge's own: the repositories it read, the files it downloaded
 * and the sources it loaded. The app's extensions and settings are not shown here and are not
 * changed from here.
 */
@Composable
fun CloudStreamContent(
    state: CloudStreamScreenModel.State,
    onBack: () -> Unit,
    onEnabledChange: (Boolean) -> Unit,
    onLinkChange: (String) -> Unit,
    onAddRepository: (String) -> Unit,
    onRemoveRepository: (String) -> Unit,
    onInstall: (CloudStreamPluginInfo) -> Unit,
    onRemovePlugin: (String) -> Unit,
    onMessageShown: () -> Unit,
) {
    val context = LocalContext.current

    val messageText = state.message?.let { message ->
        if (message.detail != null) {
            stringResource(message.resource, message.detail)
        } else {
            stringResource(message.resource)
        }
    }
    LaunchedEffect(state.message) {
        if (messageText != null) {
            context.toast(messageText)
            onMessageShown()
        }
    }

    Scaffold(
        topBar = {
            AppBar(
                title = stringResource(AYMR.strings.cloudstream_title),
                navigateUp = onBack,
            )
        },
    ) { contentPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        ) {
            item(key = "switch") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(AYMR.strings.cloudstream_enabled),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            text = stringResource(AYMR.strings.cloudstream_enabled_summary),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = state.enabled, onCheckedChange = onEnabledChange)
                }
            }

            if (state.busy) {
                item(key = "busy") {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }

            item(key = "add") {
                Column(modifier = Modifier.padding(top = 8.dp)) {
                    OutlinedTextField(
                        value = state.link,
                        onValueChange = onLinkChange,
                        label = { Text(stringResource(AYMR.strings.cloudstream_repository_link)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        onClick = { onAddRepository(state.link) },
                        enabled = state.link.isNotBlank() && !state.busy,
                        modifier = Modifier.padding(top = 8.dp),
                    ) {
                        Text(stringResource(AYMR.strings.cloudstream_add_repository))
                    }
                }
            }

            if (state.repositories.isEmpty()) {
                item(key = "no-repositories") {
                    Text(
                        text = stringResource(AYMR.strings.cloudstream_no_repositories),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 16.dp),
                    )
                }
            }

            items(state.repositories, key = { it.url }) { repository ->
                RepositoryRow(repository = repository, onRemove = { onRemoveRepository(repository.url) })
            }

            if (state.repositories.isNotEmpty()) {
                item(key = "plugins-label") {
                    Text(
                        text = stringResource(AYMR.strings.cloudstream_reading_plugins),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 20.dp, bottom = 4.dp),
                    )
                }
            }

            items(state.plugins, key = { it.internalName }) { plugin ->
                PluginRow(
                    plugin = plugin,
                    installed = state.installed.firstOrNull { it.internalName == plugin.internalName },
                    providerCount = state.providerCounts[plugin.internalName],
                    loadProblem = state.loadProblems[plugin.internalName],
                    onInstall = { onInstall(plugin) },
                    onRemove = { onRemovePlugin(plugin.internalName) },
                )
            }
        }
    }
}

@Composable
private fun RepositoryRow(repository: CloudStreamRepo, onRemove: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = repository.name, style = MaterialTheme.typography.titleSmall)
            Text(
                text = repository.url,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = onRemove) {
            Text(stringResource(AYMR.strings.cloudstream_remove))
        }
    }
    HorizontalDivider()
}

@Composable
private fun PluginRow(
    plugin: CloudStreamPluginInfo,
    installed: InstalledCloudStreamPlugin?,
    providerCount: Int?,
    loadProblem: String?,
    onInstall: () -> Unit,
    onRemove: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = plugin.name, style = MaterialTheme.typography.bodyLarge)
            if (plugin.version > 0) {
                Text(
                    text = stringResource(AYMR.strings.cloudstream_plugin_version, plugin.version),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // An installed plugin that registered nothing used to look exactly like a working one.
            if (installed != null) {
                val line = when {
                    loadProblem != null -> stringResource(AYMR.strings.cloudstream_plugin_failed, loadProblem)
                    providerCount != null ->
                        stringResource(AYMR.strings.cloudstream_plugin_providers, providerCount.toString())
                    else -> null
                }
                if (line != null) {
                    Text(
                        text = line,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (installed != null) {
            OutlinedButton(onClick = onRemove) {
                Text(stringResource(AYMR.strings.cloudstream_installed))
            }
        } else {
            Button(onClick = onInstall) {
                Text(stringResource(AYMR.strings.cloudstream_install))
            }
        }
    }
}
