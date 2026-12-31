package eu.kanade.presentation.browse.manga

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.GetApp
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.icerock.moko.resources.StringResource
import eu.kanade.presentation.browse.BaseBrowseItem
import eu.kanade.presentation.browse.manga.components.MangaExtensionIcon
import eu.kanade.presentation.components.WarningBanner
import eu.kanade.presentation.entries.components.DotSeparatorNoSpaceText
import eu.kanade.presentation.more.settings.screen.browse.MangaExtensionReposScreen
import eu.kanade.presentation.util.animateItemFastScroll
import eu.kanade.presentation.util.rememberRequestPackageInstallsPermissionState
import eu.kanade.tachiyomi.extension.ExtensionLoadError
import eu.kanade.tachiyomi.extension.InstallProblem
import eu.kanade.tachiyomi.extension.InstallStep
import eu.kanade.tachiyomi.extension.manga.model.MangaExtension
import eu.kanade.tachiyomi.extension.manga.model.MangaLoadResult
import eu.kanade.tachiyomi.ui.browse.manga.extension.MangaExtensionUiModel
import eu.kanade.tachiyomi.ui.browse.manga.extension.MangaExtensionsScreenModel
import eu.kanade.tachiyomi.util.system.LocaleHelper
import eu.kanade.tachiyomi.util.system.launchRequestPackageInstallsPermission
import kotlinx.collections.immutable.persistentListOf
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.FastScrollLazyColumn
import tachiyomi.presentation.core.components.material.PullRefresh
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.components.material.topSmallPaddingValues
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.EmptyScreenAction
import tachiyomi.presentation.core.screens.LoadingScreen
import tachiyomi.presentation.core.theme.header
import tachiyomi.presentation.core.util.plus
import tachiyomi.presentation.core.util.secondaryItemAlpha

@Composable
fun MangaExtensionScreen(
    state: MangaExtensionsScreenModel.State,
    contentPadding: PaddingValues,
    searchQuery: String?,
    onLongClickItem: (MangaExtension) -> Unit,
    onClickItemCancel: (MangaExtension) -> Unit,
    onOpenWebView: (MangaExtension.Available) -> Unit,
    onInstallExtension: (MangaExtension.Available) -> Unit,
    onUninstallExtension: (MangaExtension) -> Unit,
    onUninstallBrokenExtension: (MangaLoadResult.Error) -> Unit,
    onUpdateExtension: (MangaExtension.Installed) -> Unit,
    onTrustExtension: (MangaExtension.Untrusted) -> Unit,
    onOpenExtension: (MangaExtension.Installed) -> Unit,
    onClickUpdateAll: () -> Unit,
    onRefresh: () -> Unit,
) {
    val navigator = LocalNavigator.currentOrThrow

    PullRefresh(
        refreshing = state.isRefreshing,
        onRefresh = onRefresh,
        enabled = !state.isLoading,
    ) {
        when {
            state.isLoading -> LoadingScreen(Modifier.padding(contentPadding))
            state.isEmpty -> {
                val msg = if (!searchQuery.isNullOrEmpty()) {
                    MR.strings.no_results_found
                } else {
                    MR.strings.empty_screen
                }
                EmptyScreen(
                    stringRes = msg,
                    modifier = Modifier.padding(contentPadding),
                    actions = persistentListOf(
                        EmptyScreenAction(
                            stringRes = MR.strings.label_extension_repos,
                            icon = Icons.Outlined.Settings,
                            onClick = { navigator.push(MangaExtensionReposScreen()) },
                        ),
                    ),
                )
            }
            else -> {
                ExtensionContent(
                    state = state,
                    contentPadding = contentPadding,
                    onLongClickItem = onLongClickItem,
                    onClickItemCancel = onClickItemCancel,
                    onOpenWebView = onOpenWebView,
                    onInstallExtension = onInstallExtension,
                    onUninstallExtension = onUninstallExtension,
                    onUninstallBrokenExtension = onUninstallBrokenExtension,
                    onUpdateExtension = onUpdateExtension,
                    onTrustExtension = onTrustExtension,
                    onOpenExtension = onOpenExtension,
                    onClickUpdateAll = onClickUpdateAll,
                )
            }
        }
    }
}

@Composable
private fun ExtensionContent(
    state: MangaExtensionsScreenModel.State,
    contentPadding: PaddingValues,
    onLongClickItem: (MangaExtension) -> Unit,
    onOpenWebView: (MangaExtension.Available) -> Unit,
    onClickItemCancel: (MangaExtension) -> Unit,
    onInstallExtension: (MangaExtension.Available) -> Unit,
    onUninstallExtension: (MangaExtension) -> Unit,
    onUninstallBrokenExtension: (MangaLoadResult.Error) -> Unit,
    onUpdateExtension: (MangaExtension.Installed) -> Unit,
    onTrustExtension: (MangaExtension.Untrusted) -> Unit,
    onOpenExtension: (MangaExtension.Installed) -> Unit,
    onClickUpdateAll: () -> Unit,
) {
    val context = LocalContext.current
    var trustState by remember { mutableStateOf<MangaExtension.Untrusted?>(null) }
    // The X on a broken row asks first, like every other uninstall in the app: one tap there
    // removed an extension without a word.
    var brokenToRemove by remember { mutableStateOf<MangaLoadResult.Error?>(null) }

    // The ones that are installed and cannot be loaded, above the rest: they are why a source
    // he had is not in browse, and this is the only place that can take them off.
    val broken = remember(state.broken, state.searchQuery) {
        val query = state.searchQuery.orEmpty()
        if (query.isEmpty()) {
            state.broken
        } else {
            state.broken.filter {
                it.name.contains(query, ignoreCase = true) ||
                    it.pkgName.contains(query, ignoreCase = true)
            }
        }
    }
    val installGranted = rememberRequestPackageInstallsPermissionState(initialValue = true)

    FastScrollLazyColumn(
        contentPadding = contentPadding + topSmallPaddingValues,
    ) {
        if (!installGranted && state.installer?.requiresSystemPermission == true) {
            item(key = "extension-permissions-warning") {
                WarningBanner(
                    textRes = MR.strings.ext_permission_install_apps_warning,
                    modifier = Modifier.clickable {
                        context.launchRequestPackageInstallsPermission()
                    },
                )
            }
        }

        val disabled = remember(state.disabled, state.searchQuery) {
            val query = state.searchQuery.orEmpty()
            if (query.isEmpty()) {
                state.disabled
            } else {
                state.disabled.filter {
                    it.name.contains(query, ignoreCase = true) ||
                        it.pkgName.contains(query, ignoreCase = true)
                }
            }
        }
        if (disabled.isNotEmpty()) {
            item(contentType = "header", key = "extensionHeader-disabled") {
                ExtensionHeader(text = stringResource(AYMR.strings.extension_disabled_header))
            }
            items(
                items = disabled,
                contentType = { "disabled" },
                key = { "extension-disabled-${it.pkgName}" },
            ) { error ->
                BrokenExtensionRow(
                    error = error,
                    onUninstall = null,
                    modifier = Modifier.animateItemFastScroll(),
                )
            }
        }

        if (broken.isNotEmpty()) {
            item(contentType = "header", key = "extensionHeader-broken") {
                ExtensionHeader(text = stringResource(AYMR.strings.extension_broken_header))
            }
            items(
                items = broken,
                contentType = { "broken" },
                key = { "extension-broken-${it.pkgName}" },
            ) { error ->
                BrokenExtensionRow(
                    error = error,
                    onUninstall = { brokenToRemove = error },
                    modifier = Modifier.animateItemFastScroll(),
                )
            }
        }

        state.items.forEach { (header, items) ->
            item(
                contentType = "header",
                key = "extensionHeader-${header.hashCode()}",
            ) {
                when (header) {
                    is MangaExtensionUiModel.Header.Resource -> {
                        val action: @Composable RowScope.() -> Unit =
                            if (header.textRes == MR.strings.ext_updates_pending) {
                                {
                                    Button(onClick = { onClickUpdateAll() }) {
                                        Text(
                                            text = stringResource(MR.strings.ext_update_all),
                                            style = LocalTextStyle.current.copy(
                                                color = MaterialTheme.colorScheme.onPrimary,
                                            ),
                                        )
                                    }
                                }
                            } else {
                                {}
                            }
                        ExtensionHeader(
                            textRes = header.textRes,
                            modifier = Modifier.animateItemFastScroll(),
                            action = action,
                        )
                    }
                    is MangaExtensionUiModel.Header.Text -> {
                        ExtensionHeader(
                            text = header.text,
                            modifier = Modifier.animateItemFastScroll(),
                        )
                    }
                }
            }

            items(
                items = items,
                contentType = { "item" },
                key = { item ->
                    when (item.extension) {
                        is MangaExtension.Untrusted -> "extension-untrusted-${item.hashCode()}"
                        is MangaExtension.Installed -> "extension-installed-${item.hashCode()}"
                        is MangaExtension.Available -> "extension-available-${item.hashCode()}"
                    }
                },
            ) { item ->
                ExtensionItem(
                    modifier = Modifier.animateItemFastScroll(),
                    item = item,
                    onClickItem = {
                        when (it) {
                            is MangaExtension.Available -> onInstallExtension(it)
                            is MangaExtension.Installed -> onOpenExtension(it)
                            is MangaExtension.Untrusted -> {
                                trustState = it
                            }
                        }
                    },
                    onLongClickItem = onLongClickItem,
                    onClickItemSecondaryAction = {
                        when (it) {
                            is MangaExtension.Available -> onOpenWebView(it)
                            is MangaExtension.Installed -> onOpenExtension(it)
                            else -> {}
                        }
                    },
                    onClickItemCancel = onClickItemCancel,
                    onClickItemAction = {
                        when (it) {
                            is MangaExtension.Available -> onInstallExtension(it)
                            is MangaExtension.Installed -> {
                                if (it.hasUpdate) {
                                    onUpdateExtension(it)
                                } else {
                                    onOpenExtension(it)
                                }
                            }

                            is MangaExtension.Untrusted -> {
                                trustState = it
                            }
                        }
                    },
                )
            }
        }
    }
    // Held in a local so neither callback reads the var again: it is set to null by the first one,
    // and the second tap on the dialog would have read a null.
    val pendingRemove = brokenToRemove
    if (pendingRemove != null) {
        AlertDialog(
            onDismissRequest = { brokenToRemove = null },
            title = { Text(stringResource(AYMR.strings.extension_broken_remove_title)) },
            text = {
                Text(
                    stringResource(
                        AYMR.strings.extension_broken_remove_body,
                        pendingRemove.name,
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        brokenToRemove = null
                        onUninstallBrokenExtension(pendingRemove)
                    },
                ) {
                    Text(stringResource(MR.strings.action_remove))
                }
            },
            dismissButton = {
                TextButton(onClick = { brokenToRemove = null }) {
                    Text(stringResource(MR.strings.action_cancel))
                }
            },
        )
    }

    val pendingTrust = trustState
    if (pendingTrust != null) {
        ExtensionTrustDialog(
            onClickConfirm = {
                onTrustExtension(pendingTrust)
                trustState = null
            },
            onClickDismiss = {
                onUninstallExtension(pendingTrust)
                trustState = null
            },
            onDismissRequest = {
                trustState = null
            },
        )
    }
}

/** Why an install did not finish, as the row says it. */
private fun installProblemRes(problem: InstallProblem): StringResource = when (problem) {
    InstallProblem.DOWNLOAD -> AYMR.strings.extension_install_failed_download
    InstallProblem.INSTALL -> AYMR.strings.extension_install_failed_install
    InstallProblem.STORAGE -> AYMR.strings.extension_install_failed_storage
    InstallProblem.UNKNOWN -> AYMR.strings.extension_install_failed_unknown
}

/**
 * An installed extension that could not be loaded: what it is, why, and the way to remove it.
 */
@Composable
private fun BrokenExtensionRow(
    error: MangaLoadResult.Error,
    onUninstall: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                horizontal = MaterialTheme.padding.medium,
                vertical = MaterialTheme.padding.small,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = error.name,
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text = buildString {
                    append(brokenReason(error.reason))
                    if (error.versionName.isNotEmpty()) {
                        append(" · ")
                        append(error.versionName)
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        // Nothing to press on a row the switch turned off: it is not broken, and removing it is
        // not what he asked for by turning a setting off.
        if (onUninstall != null) {
            IconButton(onClick = onUninstall) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = stringResource(AYMR.strings.extension_broken_remove),
                )
            }
        }
    }
}

/** The reason a broken extension gives, in the app's own words. */
@Composable
private fun brokenReason(reason: ExtensionLoadError): String = stringResource(
    when (reason) {
        ExtensionLoadError.NSFW -> AYMR.strings.extension_broken_nsfw
        ExtensionLoadError.MISSING_APP_INFO -> AYMR.strings.extension_broken_missing_app_info
        ExtensionLoadError.MISSING_VERSION -> AYMR.strings.extension_broken_missing_version
        ExtensionLoadError.LIB_VERSION -> AYMR.strings.extension_broken_lib_version
        ExtensionLoadError.NOT_SIGNED -> AYMR.strings.extension_broken_not_signed
        ExtensionLoadError.CLASS_LOADER -> AYMR.strings.extension_broken_class_loader
        ExtensionLoadError.MISSING_SOURCE_CLASS -> AYMR.strings.extension_broken_missing_source_class
        ExtensionLoadError.SOURCE_CLASS -> AYMR.strings.extension_broken_source_class
    },
)

@Composable
private fun ExtensionItem(
    item: MangaExtensionUiModel.Item,
    onClickItem: (MangaExtension) -> Unit,
    onLongClickItem: (MangaExtension) -> Unit,
    onClickItemCancel: (MangaExtension) -> Unit,
    onClickItemAction: (MangaExtension) -> Unit,
    onClickItemSecondaryAction: (MangaExtension) -> Unit,
    modifier: Modifier = Modifier,
) {
    val (extension, installStep) = item
    BaseBrowseItem(
        modifier = modifier
            .combinedClickable(
                onClick = { onClickItem(extension) },
                onLongClick = { onLongClickItem(extension) },
            ),
        onClickItem = { onClickItem(extension) },
        onLongClickItem = { onLongClickItem(extension) },
        icon = {
            Box(
                modifier = Modifier
                    .size(40.dp),
                contentAlignment = Alignment.Center,
            ) {
                val idle = installStep.isCompleted()
                if (!idle) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(40.dp),
                        strokeWidth = 2.dp,
                    )
                }

                val padding by animateDpAsState(
                    targetValue = if (idle) 0.dp else 8.dp,
                    label = "iconPadding",
                )
                MangaExtensionIcon(
                    extension = extension,
                    modifier = Modifier
                        .matchParentSize()
                        .padding(padding),
                )
            }
        },
        action = {
            ExtensionItemActions(
                extension = extension,
                installStep = installStep,
                onClickItemCancel = onClickItemCancel,
                onClickItemAction = onClickItemAction,
                onClickItemSecondaryAction = onClickItemSecondaryAction,
            )
        },
    ) {
        ExtensionItemContent(
            extension = extension,
            installStep = installStep,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun ExtensionItemContent(
    extension: MangaExtension,
    installStep: InstallStep,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(start = MaterialTheme.padding.medium),
    ) {
        Text(
            text = extension.name,
            style = MaterialTheme.typography.bodyMedium,
        )
        // Won't look good but it's not like we can ellipsize overflowing content
        FlowRow(
            modifier = Modifier.secondaryItemAlpha(),
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
        ) {
            ProvideTextStyle(value = MaterialTheme.typography.bodySmall) {
                if (extension is MangaExtension.Installed && extension.lang.isNotEmpty()) {
                    Text(
                        text = LocaleHelper.getSourceDisplayName(
                            extension.lang,
                            LocalContext.current,
                        ),
                    )
                }

                if (extension.versionName.isNotEmpty()) {
                    Text(
                        text = extension.versionName,
                    )
                }

                val warning = when {
                    extension is MangaExtension.Untrusted -> MR.strings.ext_untrusted
                    extension is MangaExtension.Installed && extension.isObsolete -> MR.strings.ext_obsolete
                    extension.isNsfw -> MR.strings.ext_nsfw_short
                    else -> null
                }
                if (warning != null) {
                    Text(
                        text = stringResource(warning).uppercase(),
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                // A failed install used to be an arrow and nothing else. It says that it failed
                // here, on the row he pressed, where the warnings are.
                if (installStep is InstallStep.Error) {
                    if (warning != null) DotSeparatorNoSpaceText()
                    Text(
                        text = stringResource(installProblemRes(installStep.problem)),
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                if (!installStep.isCompleted()) {
                    DotSeparatorNoSpaceText()
                    Text(
                        text = when (installStep) {
                            InstallStep.Pending -> stringResource(MR.strings.ext_pending)
                            InstallStep.Downloading -> stringResource(MR.strings.ext_downloading)
                            InstallStep.Installing -> stringResource(MR.strings.ext_installing)
                            else -> error("Must not show non-install process text")
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ExtensionItemActions(
    extension: MangaExtension,
    installStep: InstallStep,
    modifier: Modifier = Modifier,
    onClickItemCancel: (MangaExtension) -> Unit = {},
    onClickItemAction: (MangaExtension) -> Unit = {},
    onClickItemSecondaryAction: (MangaExtension) -> Unit = {},
) {
    val isIdle = installStep.isCompleted()

    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
    ) {
        when {
            !isIdle -> {
                IconButton(onClick = { onClickItemCancel(extension) }) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = stringResource(MR.strings.action_cancel),
                    )
                }
            }
            installStep is InstallStep.Error -> {
                IconButton(onClick = { onClickItemAction(extension) }) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = stringResource(MR.strings.action_retry),
                    )
                }
            }
            installStep == InstallStep.Idle -> {
                when (extension) {
                    is MangaExtension.Installed -> {
                        IconButton(onClick = { onClickItemSecondaryAction(extension) }) {
                            Icon(
                                imageVector = Icons.Outlined.Settings,
                                contentDescription = stringResource(MR.strings.action_settings),
                            )
                        }

                        if (extension.hasUpdate) {
                            IconButton(onClick = { onClickItemAction(extension) }) {
                                Icon(
                                    imageVector = Icons.Outlined.GetApp,
                                    contentDescription = stringResource(MR.strings.ext_update),
                                )
                            }
                        }
                    }
                    is MangaExtension.Untrusted -> {
                        IconButton(onClick = { onClickItemAction(extension) }) {
                            Icon(
                                imageVector = Icons.Outlined.VerifiedUser,
                                contentDescription = stringResource(MR.strings.ext_trust),
                            )
                        }
                    }
                    is MangaExtension.Available -> {
                        if (extension.sources.isNotEmpty()) {
                            IconButton(
                                onClick = { onClickItemSecondaryAction(extension) },
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Public,
                                    contentDescription = stringResource(MR.strings.action_open_in_web_view),
                                )
                            }
                        }

                        IconButton(onClick = { onClickItemAction(extension) }) {
                            Icon(
                                imageVector = Icons.Outlined.GetApp,
                                contentDescription = stringResource(MR.strings.ext_install),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ExtensionHeader(
    textRes: StringResource,
    modifier: Modifier = Modifier,
    action: @Composable RowScope.() -> Unit = {},
) {
    ExtensionHeader(
        text = stringResource(textRes),
        modifier = modifier,
        action = action,
    )
}

@Composable
fun ExtensionHeader(
    text: String,
    modifier: Modifier = Modifier,
    action: @Composable RowScope.() -> Unit = {},
) {
    Row(
        modifier = modifier.padding(horizontal = MaterialTheme.padding.medium),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            modifier = Modifier
                .padding(vertical = 8.dp)
                .weight(1f),
            style = MaterialTheme.typography.header,
        )
        action()
    }
}

@Composable
fun ExtensionTrustDialog(
    onClickConfirm: () -> Unit,
    onClickDismiss: () -> Unit,
    onDismissRequest: () -> Unit,
) {
    AlertDialog(
        title = {
            Text(text = stringResource(MR.strings.untrusted_extension))
        },
        text = {
            Text(text = stringResource(MR.strings.untrusted_extension_message))
        },
        confirmButton = {
            TextButton(onClick = onClickConfirm) {
                Text(text = stringResource(MR.strings.ext_trust))
            }
        },
        dismissButton = {
            TextButton(onClick = onClickDismiss) {
                Text(text = stringResource(MR.strings.ext_uninstall))
            }
        },
        onDismissRequest = onDismissRequest,
    )
}
