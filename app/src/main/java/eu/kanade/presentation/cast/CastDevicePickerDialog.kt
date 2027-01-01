package eu.kanade.presentation.cast

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.ScreenShare
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.ui.player.PlayerOwnWindow
import eu.kanade.tachiyomi.ui.player.cast.CastController
import eu.kanade.tachiyomi.ui.player.cast.CastItem
import eu.kanade.tachiyomi.ui.player.cast.CastQueue
import eu.kanade.tachiyomi.ui.player.cast.dlna.DlnaDevice
import kotlinx.coroutines.launch
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource

/**
 * Picks the TV an episode goes to: the sets found on the network, and Google Cast for the ones that
 * are Chromecasts.
 *
 * The sets are looked for every time the window opens, and the window can search again, so a TV that
 * was asleep when it opened still shows up without closing anything.
 */
@Composable
fun CastDevicePickerDialog(
    item: CastItem?,
    castQueue: CastQueue?,
    onDismiss: () -> Unit,
    onGoogleCast: () -> Unit,
    fromPlayer: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var attempt by remember { mutableIntStateOf(0) }
    var searching by remember { mutableStateOf(true) }
    var devices by remember { mutableStateOf<List<DlnaDevice>>(emptyList()) }
    // Keyed on the device, not its name: two sets in one house are often both called the same
    // thing, and the spinner then showed on both rows.
    var sendingTo by remember { mutableStateOf<DlnaDevice?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(attempt) {
        searching = true
        devices = CastController.discoverDlna()
        searching = false
    }

    fun sendTo(device: DlnaDevice) {
        val castItem = item
        if (castItem == null) {
            error = context.stringResource(AYMR.strings.cast_nothing_to_send)
            return
        }
        error = null
        sendingTo = device
        scope.launch {
            val result = CastController.connectDlna(device, castItem, castQueue, fromPlayer)
            sendingTo = null
            result
                .onSuccess { onDismiss() }
                .onFailure { failure ->
                    // When the set refused and said why, that is what is shown: one sentence for
                    // every cause is what made a container refusal look like a network failure.
                    val refusal = (failure as? CastController.CastRefusedException)?.refusal
                    error = if (refusal != null) {
                        CastController.refusalText(context, refusal)
                    } else {
                        context.stringResource(AYMR.strings.cast_dlna_failed, device.friendlyName)
                    }
                }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(AYMR.strings.cast_pick_device_title)) },
        text = {
            PlayerOwnWindow()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                // Three ways out of this sheet, in the order they are worth trying: a Chromecast
                // if there is one, then the sets on the network, then the phone's own screen cast.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = sendingTo == null) {
                            // A Chromecast decodes a fixed set of containers and a DLNA set is asked
                            // to play whatever it is given, so the format is only in the way here,
                            // where the route is known. It is said instead of failing afterwards.
                            val refusal = CastController.googleCastRefusalFor(item?.video)
                            if (refusal != null) {
                                error = CastController.refusalText(context, refusal)
                            } else {
                                onGoogleCast()
                            }
                        }
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(imageVector = Icons.Default.Cast, contentDescription = null)
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = stringResource(AYMR.strings.cast_google_row),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }

                PickerDivider()

                if (searching) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(stringResource(AYMR.strings.cast_searching), style = MaterialTheme.typography.bodyMedium)
                    }
                } else if (devices.isEmpty()) {
                    Text(stringResource(AYMR.strings.cast_none_found), style = MaterialTheme.typography.bodyMedium)
                } else {
                    devices.forEach { device ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = sendingTo == null) { sendTo(device) }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(imageVector = Icons.Default.Tv, contentDescription = null)
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = device.friendlyName,
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                                // The address is what tells two sets with one name apart.
                                val model = device.modelName
                                val detail = listOfNotNull(
                                    model?.takeIf { it.isNotBlank() && it != device.friendlyName },
                                    device.location.hostOrNull(),
                                ).joinToString(" · ")
                                if (detail.isNotEmpty()) {
                                    Text(
                                        text = detail,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            if (sendingTo?.udn == device.udn) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            }
                        }
                    }
                }

                PickerDivider()

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = sendingTo == null) {
                            // The phone's own screen cast, opened in the system's own screen. The app
                            // only opens it: the mirroring is the system's, and nothing here touches
                            // a cast that is already running.
                            val castSettings = Intent(Settings.ACTION_CAST_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            if (runCatching { context.startActivity(castSettings) }.isSuccess) {
                                onDismiss()
                            } else {
                                // Quiet: this phone simply has no cast screen to open.
                                error = context.stringResource(AYMR.strings.cast_screen_unavailable)
                            }
                        }
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(imageVector = Icons.Default.ScreenShare, contentDescription = null)
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = stringResource(AYMR.strings.cast_screen_row),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }

                val message = error
                if (message != null) {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { attempt++ }, enabled = !searching) {
                Text(stringResource(AYMR.strings.cast_rescan))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(MR.strings.action_cancel))
            }
        },
    )
}

/** The line between the sheet's three ways out. */
@Composable
private fun PickerDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .height(1.dp)
            .background(MaterialTheme.colorScheme.outlineVariant),
    )
}

/** The host part of a description address, so a person sees a place rather than a URL. */
private fun String.hostOrNull(): String? = runCatching { java.net.URI(this).host }.getOrNull()
