package eu.kanade.presentation.cloudstream

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import eu.kanade.presentation.components.AppBar
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.cloudstream.CloudStreamPluginInfo
import eu.kanade.tachiyomi.cloudstream.CloudStreamRepo
import eu.kanade.tachiyomi.cloudstream.InstalledCloudStreamPlugin
import eu.kanade.tachiyomi.cloudstream.PluginProblem
import eu.kanade.tachiyomi.ui.cloudstream.CloudStreamScreenModel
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
    onRetryRepository: (String) -> Unit,
    onInstall: (CloudStreamPluginInfo) -> Unit,
    onRemovePlugin: (String) -> Unit,
) {
    // What he asked to take away, held until he confirms it: an uninstall is not a press he can take
    // back, and the row's own button was one press away from it.
    var removingPlugin by remember { mutableStateOf<Pair<String, String>?>(null) }
    var removingRepository by remember { mutableStateOf<CloudStreamRepo?>(null) }
    var expanded by remember { mutableStateOf(setOf<String>()) }
    var seenRepositories by remember { mutableStateOf(state.repositories.map { it.url }.toSet()) }
    LaunchedEffect(state.repositories) {
        val urls = state.repositories.map { it.url }.toSet()
        // A link he has just added opens itself, so the plugins it brought are where he is looking;
        // the ones already there stay open or closed as he left them.
        expanded = expanded + (urls - seenRepositories)
        seenRepositories = urls
    }

    val messageText = state.message?.let { message ->
        if (message.detail != null) {
            stringResource(message.resource, message.detail)
        } else {
            stringResource(message.resource)
        }
    }
    // The reason a link was not added stays on the screen beside the field he typed it in: a toast
    // left before he could read which of the four things went wrong.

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
                    Column {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        // A slow repository is named while it is being read, so a long wait says
                        // which one is taking the time.
                        val reading = state.repositories.firstOrNull { it.url == state.readingRepository }
                        if (reading != null) {
                            Text(
                                text = stringResource(AYMR.strings.cloudstream_reading_repository, reading.name),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                    }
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
                    if (messageText != null) {
                        Text(
                            text = messageText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 8.dp),
                        )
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

            // Each link is its own row, and its plugins sit under it: with three repositories added,
            // one flat list of everything said nothing about which plugin came from which.
            items(state.repositories, key = { it.url }) { repository ->
                val plugins = state.plugins.filter { it.repoUrl == repository.url }
                val isOpen = repository.url in expanded
                RepositoryRow(
                    repository = repository,
                    pluginCount = plugins.size,
                    failure = state.pluginFailures[repository.url],
                    onRetry = { onRetryRepository(repository.url) },
                    expanded = isOpen,
                    onToggle = {
                        expanded = if (isOpen) {
                            expanded - repository.url
                        } else {
                            expanded + repository.url
                        }
                    },
                    onRemove = { removingRepository = repository },
                )
                if (isOpen) {
                    plugins.forEach { plugin ->
                        PluginRow(
                            plugin = plugin,
                            installed = state.installed.firstOrNull {
                                it.internalName == plugin.internalName
                            },
                            providerCount = state.providerCounts[plugin.internalName],
                            loadProblem = state.loadProblems[plugin.internalName],
                            installProblem = state.installFailures[plugin.internalName],
                            // A plugin whose language he has not enabled is filtered out of browse
                            // and search by the app's own rule, so the row says that rather than
                            // letting the plugin look installed and working and never appear.
                            hiddenLanguage = plugin.language
                                .takeIf { it.isNotBlank() && it !in state.enabledLanguages },
                            onInstall = { onInstall(plugin) },
                            onRemove = { removingPlugin = plugin.internalName to plugin.name },
                            modifier = Modifier.padding(start = 16.dp),
                        )
                    }
                }
            }

            // A plugin whose repository is gone has no row to live in, so it is kept in one of its
            // own - inside the list, where it scrolls with everything else instead of painting over
            // the app bar from the screen's origin.
            val orphaned = state.installed.filter { installed ->
                state.repositories.none { it.url == installed.repoUrl }
            }
            if (orphaned.isNotEmpty()) {
                item(key = "orphaned-label") {
                    Text(
                        text = stringResource(AYMR.strings.cloudstream_orphaned_plugins),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 20.dp, bottom = 4.dp),
                    )
                }
                items(orphaned, key = { "orphaned-${it.internalName}" }) { installed ->
                    InstalledPluginRow(
                        installed = installed,
                        onRemove = { removingPlugin = installed.internalName to installed.name },
                    )
                }
            }
        }
    }

    removingRepository?.let { repository ->
        val count = state.installed.count { it.repoUrl == repository.url }
        AlertDialog(
            onDismissRequest = { removingRepository = null },
            title = { Text(stringResource(AYMR.strings.cloudstream_remove_repository_title, repository.name)) },
            text = {
                Text(
                    if (count > 0) {
                        stringResource(
                            AYMR.strings.cloudstream_remove_repository_body,
                            count.toString(),
                        )
                    } else {
                        stringResource(AYMR.strings.cloudstream_remove_repository_body_empty)
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onRemoveRepository(repository.url)
                        removingRepository = null
                    },
                ) {
                    Text(stringResource(AYMR.strings.cloudstream_remove))
                }
            },
            dismissButton = {
                TextButton(onClick = { removingRepository = null }) {
                    Text(stringResource(AYMR.strings.cloudstream_cancel))
                }
            },
        )
    }

    removingPlugin?.let { (internalName, name) ->
        AlertDialog(
            onDismissRequest = { removingPlugin = null },
            title = { Text(stringResource(AYMR.strings.cloudstream_remove_confirm_title, name)) },
            text = { Text(stringResource(AYMR.strings.cloudstream_remove_confirm_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        onRemovePlugin(internalName)
                        removingPlugin = null
                    },
                ) {
                    Text(stringResource(AYMR.strings.cloudstream_remove))
                }
            },
            dismissButton = {
                TextButton(onClick = { removingPlugin = null }) {
                    Text(stringResource(AYMR.strings.cloudstream_cancel))
                }
            },
        )
    }
}

@Composable
private fun RepositoryRow(
    repository: CloudStreamRepo,
    pluginCount: Int,
    failure: PluginProblem?,
    onRetry: () -> Unit,
    expanded: Boolean,
    onToggle: () -> Unit,
    onRemove: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(top = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
            contentDescription = null,
            modifier = Modifier.padding(end = 8.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(text = repository.name, style = MaterialTheme.typography.titleSmall)
            Text(
                text = stringResource(
                    AYMR.strings.cloudstream_repository_plugins,
                    pluginCount.toString(),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = repository.url,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (failure != null) {
                Text(
                    text = pluginFailureText(failure),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        if (failure != null) {
            TextButton(onClick = onRetry) {
                Text(stringResource(AYMR.strings.cloudstream_retry))
            }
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
    loadProblem: PluginProblem?,
    installProblem: PluginProblem?,
    hiddenLanguage: String?,
    onInstall: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // The repository states an icon per plugin, and CloudStream itself draws it: the row was a
        // name and a version with nothing to tell one plugin from another at a glance.
        val icon = plugin.iconUrl
        if (!icon.isNullOrBlank()) {
            AsyncImage(
                model = icon,
                contentDescription = null,
                // A dead icon url leaves the app's own picture rather than 40dp of nothing, the
                // same fallback the browse list draws for a plugin.
                error = painterResource(R.mipmap.ic_default_source),
                modifier = Modifier
                    .size(40.dp)
                    .clip(MaterialTheme.shapes.small),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(text = plugin.name, style = MaterialTheme.typography.bodyLarge)
            if (plugin.version > 0) {
                Text(
                    text = stringResource(AYMR.strings.cloudstream_plugin_version, plugin.version),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // Why the last install did not happen, on the row he pressed.
            if (installProblem != null) {
                Text(
                    text = stringResource(
                        AYMR.strings.cloudstream_install_failed_reason,
                        pluginProblemText(installProblem),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (hiddenLanguage != null) {
                Text(
                    text = stringResource(
                        AYMR.strings.cloudstream_plugin_language_hidden,
                        languageName(hiddenLanguage),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            // An installed plugin that registered nothing used to look exactly like a working one.
            if (installed != null) {
                val line = when {
                    loadProblem != null ->
                        stringResource(AYMR.strings.cloudstream_plugin_failed, pluginProblemText(loadProblem))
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
            // «متثبّت» is a state, not a button: it used to uninstall the plugin on a single tap,
            // under the same word the screen uses for taking a repository away.
            Text(
                text = stringResource(AYMR.strings.cloudstream_installed),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            TextButton(onClick = onRemove) {
                Text(stringResource(AYMR.strings.cloudstream_remove))
            }
        } else {
            Button(onClick = onInstall) {
                Text(stringResource(AYMR.strings.cloudstream_install))
            }
        }
    }
}

/** One installed plugin whose repository is gone: a name, its state, and the way to remove it. */
@Composable
private fun InstalledPluginRow(installed: InstalledCloudStreamPlugin, onRemove: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = installed.name, style = MaterialTheme.typography.bodyLarge)
            if (installed.version > 0) {
                Text(
                    text = stringResource(AYMR.strings.cloudstream_plugin_version, installed.version),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text(
            text = stringResource(AYMR.strings.cloudstream_installed),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        TextButton(onClick = onRemove) {
            Text(stringResource(AYMR.strings.cloudstream_remove))
        }
    }
}

/** Why a repository's plugin list could not be read, in the words of the screen. */
@Composable
private fun pluginFailureText(problem: PluginProblem): String = when (problem.code) {
    PluginProblem.HTTP -> stringResource(AYMR.strings.cloudstream_plugins_http, problem.detail.orEmpty())
    // No class name reaches him here either: what he can act on is that the list's own address did
    // not answer.
    PluginProblem.UNREACHABLE -> stringResource(AYMR.strings.cloudstream_plugins_unreachable)
    else -> stringResource(AYMR.strings.cloudstream_plugins_not_a_list)
}

/** Why an installed plugin loaded nothing, in the words of the screen. */
@Composable
private fun pluginProblemText(problem: PluginProblem): String = when (problem.code) {
    PluginProblem.FILE_GONE -> stringResource(AYMR.strings.cloudstream_problem_file_gone)
    PluginProblem.FILE_WRITABLE -> stringResource(AYMR.strings.cloudstream_problem_file_writable)
    PluginProblem.CLASSLOADER -> stringResource(
        AYMR.strings.cloudstream_problem_classloader,
        problem.detail.orEmpty(),
    )
    PluginProblem.MANIFEST -> stringResource(AYMR.strings.cloudstream_problem_manifest, problem.detail.orEmpty())
    PluginProblem.NO_CLASS -> stringResource(AYMR.strings.cloudstream_problem_no_class)
    PluginProblem.CLASS_LOAD -> stringResource(
        AYMR.strings.cloudstream_problem_class_load,
        problem.detail.orEmpty(),
    )
    PluginProblem.CREATE -> stringResource(AYMR.strings.cloudstream_problem_create, problem.detail.orEmpty())
    PluginProblem.NOT_A_PLUGIN -> stringResource(AYMR.strings.cloudstream_problem_not_a_plugin)
    PluginProblem.API_TOO_NEW -> stringResource(AYMR.strings.cloudstream_problem_api_too_new)
    PluginProblem.DISABLED -> stringResource(AYMR.strings.cloudstream_problem_disabled)
    PluginProblem.LOAD_THREW -> stringResource(
        AYMR.strings.cloudstream_problem_load_threw,
        problem.detail.orEmpty(),
    )
    PluginProblem.DOWNLOAD -> stringResource(AYMR.strings.cloudstream_problem_download)
    PluginProblem.NEEDS_CLOUDSTREAM -> stringResource(AYMR.strings.cloudstream_problem_needs_cloudstream)
    else -> stringResource(AYMR.strings.cloudstream_problem_no_provider)
}

/** A language code written the way the phone names that language. */
private fun languageName(code: String): String =
    runCatching { java.util.Locale.forLanguageTag(code).getDisplayName() }
        .getOrDefault(code)
        .ifBlank { code }
