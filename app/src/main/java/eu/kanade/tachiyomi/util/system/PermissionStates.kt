package eu.kanade.tachiyomi.util.system

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.getSystemService
import androidx.core.net.toUri

/**
 * The permissions this app can ask for, each with the state it is in right now and the intent or
 * request that asks for it. One place, so the page that lists them and the request the app makes on
 * its own always agree on what "granted" means.
 */

/** Notifications: what a download, a cast and the player report while the app is away. */
fun Context.notificationsGranted(): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

/** All files: what lets a video be deleted from the device, not only from the app's own folder. */
fun Context.hasAllFilesAccess(): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()

/** The system screen where all-files access is granted for this app. */
fun Context.allFilesAccessIntent(): Intent =
    Intent(
        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
        "package:$packageName".toUri(),
    )

/**
 * Opens that screen through [launch], falling back to the general list on a device that has no page
 * of its own for this app. False when neither screen could be opened, so the caller can move on
 * instead of waiting for a result that will never come.
 */
fun Context.requestAllFilesAccess(launch: (Intent) -> Unit): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return true
    runCatching { launch(allFilesAccessIntent()) }.onSuccess { return true }
    runCatching { launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }.onSuccess { return true }
    return false
}

/** Installing extensions from a file. */
fun Context.canInstallPackages(): Boolean = packageManager.canRequestPackageInstalls()

/** The system screen where installing unknown apps is allowed for this app. */
fun Context.installPackagesIntent(): Intent =
    Intent(
        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
        "package:$packageName".toUri(),
    )

/** A download or a background job that must not be cut when the device decides to save power. */
fun Context.ignoresBatteryOptimizations(): Boolean =
    getSystemService<PowerManager>()?.isIgnoringBatteryOptimizations(packageName) ?: true

/** The system dialog that asks to leave this app out of battery optimizations. */
fun Context.batteryOptimizationIntent(): Intent =
    Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        "package:$packageName".toUri(),
    )
