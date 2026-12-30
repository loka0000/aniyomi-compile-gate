package eu.kanade.presentation.more.settings.screen

import android.Manifest
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import eu.kanade.domain.base.BasePreferences
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.util.LocalBackPress
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.util.system.batteryOptimizationIntent
import eu.kanade.tachiyomi.util.system.canInstallPackages
import eu.kanade.tachiyomi.util.system.hasAllFilesAccess
import eu.kanade.tachiyomi.util.system.ignoresBatteryOptimizations
import eu.kanade.tachiyomi.util.system.installPackagesIntent
import eu.kanade.tachiyomi.util.system.notificationsGranted
import eu.kanade.tachiyomi.util.system.requestAllFilesAccess
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.ScrollbarLazyColumn
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Every permission this app can ask for, one row each: what it is for, whether it is granted now, and
 * the button that asks for it. The ones the app truly needs are asked for on its own when it starts,
 * so this page is where a refused one is taken back rather than the only way to grant it.
 */
object PermissionsScreen : Screen() {

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val handleBack = LocalBackPress.current
        val states = rememberPermissionStates()

        val notificationRequester = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission(),
            onResult = { states.refresh() },
        )
        val systemScreen = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.StartActivityForResult(),
            onResult = { states.refresh() },
        )

        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = stringResource(AYMR.strings.pref_permissions_title),
                    navigateUp = if (handleBack != null) handleBack::invoke else null,
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { contentPadding ->
            ScrollbarLazyColumn(contentPadding = contentPadding) {
                item {
                    PermissionRow(
                        title = stringResource(AYMR.strings.permission_notifications_title),
                        subtitle = stringResource(AYMR.strings.permission_notifications_summary),
                        granted = states.notifications,
                        onRequest = {
                            notificationRequester.launch(Manifest.permission.POST_NOTIFICATIONS)
                        },
                    )
                }
                item {
                    PermissionRow(
                        title = stringResource(AYMR.strings.permission_all_files_title),
                        subtitle = stringResource(AYMR.strings.permission_all_files_summary),
                        granted = states.allFiles,
                        onRequest = { context.requestAllFilesAccess { systemScreen.launch(it) } },
                    )
                }
                item {
                    PermissionRow(
                        title = stringResource(AYMR.strings.permission_install_title),
                        subtitle = stringResource(AYMR.strings.permission_install_summary),
                        granted = states.installApps,
                        onRequest = { systemScreen.launch(context.installPackagesIntent()) },
                    )
                }
                item {
                    PermissionRow(
                        title = stringResource(AYMR.strings.permission_battery_title),
                        subtitle = stringResource(AYMR.strings.permission_battery_summary),
                        granted = states.battery,
                        onRequest = { systemScreen.launch(context.batteryOptimizationIntent()) },
                    )
                }
                item {
                    PermissionRow(
                        title = stringResource(AYMR.strings.permission_network_title),
                        subtitle = stringResource(AYMR.strings.permission_network_summary),
                        granted = true,
                        onRequest = {},
                    )
                }
                item {
                    Text(
                        text = stringResource(AYMR.strings.permission_page_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    )
                }
            }
        }
    }
}

/** One permission: what it is, whether it holds, and the button that asks for it. */
@Composable
private fun PermissionRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    onRequest: () -> Unit,
) {
    ListItem(
        headlineContent = { Text(text = title) },
        supportingContent = { Text(text = subtitle) },
        trailingContent = {
            Row(horizontalArrangement = Arrangement.End) {
                OutlinedButton(
                    enabled = !granted,
                    onClick = onRequest,
                ) {
                    if (granted) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    } else {
                        Text(text = stringResource(AYMR.strings.permission_request))
                    }
                }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

/** The state of every permission, re-read each time the app comes back to the front. */
private class PermissionStates(context: Context) {
    private val appContext = context.applicationContext

    var notifications by mutableStateOf(appContext.notificationsGranted())
    var allFiles by mutableStateOf(appContext.hasAllFilesAccess())
    var installApps by mutableStateOf(appContext.canInstallPackages())
    var battery by mutableStateOf(appContext.ignoresBatteryOptimizations())

    fun refresh() {
        notifications = appContext.notificationsGranted()
        allFiles = appContext.hasAllFilesAccess()
        installApps = appContext.canInstallPackages()
        battery = appContext.ignoresBatteryOptimizations()
    }
}

@Composable
private fun rememberPermissionStates(): PermissionStates {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val states = remember { PermissionStates(context) }

    DisposableEffect(lifecycleOwner.lifecycle) {
        val observer = object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) {
                states.refresh()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    return states
}

/**
 * Asks for the permissions the app really needs, once, the first time it starts after onboarding:
 * notifications, then all files, then battery, each one only when it is still missing and each one
 * only once, so a refused permission does not become a dialog on every launch. The page above is
 * where a refused one is taken back.
 */
@Composable
fun AutoRequestPermissions() {
    val context = LocalContext.current
    val preferences = remember { Injekt.get<BasePreferences>() }
    val states = rememberPermissionStates()
    // Which permission the chain is on: -1 before it starts, 0 notifications, 1 all files, 2 battery.
    var step by remember { mutableStateOf(-1) }

    val notificationRequester = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = {
            states.refresh()
            step = 1
        },
    )
    val systemScreen = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
        onResult = {
            states.refresh()
            step += 1
        },
    )

    // Onboarding carries its own page for these, so this waits for it to be finished and then asks
    // for whatever is still missing, once. Reading the preference as it changes is what makes the
    // ask land on the launch that finishes onboarding instead of the one after it.
    val onboardingDone by preferences.shownOnboardingFlow().collectAsState()

    LaunchedEffect(onboardingDone) {
        if (!onboardingDone) return@LaunchedEffect
        if (preferences.permissionsAsked().get()) return@LaunchedEffect
        preferences.permissionsAsked().set(true)
        step = 0
    }

    LaunchedEffect(step) {
        when (step) {
            0 -> if (states.notifications) {
                step = 1
            } else {
                notificationRequester.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            1 -> if (states.allFiles) {
                step = 2
            } else if (!context.requestAllFilesAccess { systemScreen.launch(it) }) {
                step = 2
            }
            2 -> if (!states.battery) {
                systemScreen.launch(context.batteryOptimizationIntent())
            }
            else -> Unit
        }
    }
}
