package eu.kanade.presentation.download

import android.content.ClipboardManager
import android.content.Context
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import eu.kanade.domain.entries.anime.interactor.EnsureAnimeVideosLibrary
import eu.kanade.tachiyomi.data.social.SocialVideoDownloader
import eu.kanade.tachiyomi.data.social.SocialVideoInfo
import eu.kanade.tachiyomi.source.anime.AnimeVideosSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.components.material.padding
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import tachiyomi.presentation.core.i18n.stringResource as composableStringResource

/**
 * The paste-a-link download: drop a social link in, pick a quality, and the video lands in the
 * «Aniyomi videos» folder with a name taken from the video itself.
 *
 * The link is read while the dialog is open, so the title and the picture of the video are on screen
 * before anything is downloaded, and pressing Download starts the download itself instead of reading
 * the link a second time. The dialog stays usable the whole way: the link can be edited until the
 * download starts, and Cancel stops a download that is already running.
 */
@Composable
fun SocialDownloadDialog(
    onDismissRequest: () -> Unit,
    initialLink: String? = null,
    initialLinks: List<String> = emptyList(),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // A share can carry several links: they are kept here so one can be picked instead of only the
    // first one being read.
    val sharedLinks = remember(initialLinks, initialLink) {
        (initialLinks + listOfNotNull(initialLink)).distinct()
    }
    val clipboardText = remember(sharedLinks) { sharedLinks.firstOrNull() ?: readClipboard(context) }

    var link by remember { mutableStateOf(clipboardText.orEmpty()) }
    var quality by remember { mutableStateOf(SocialVideoDownloader.SocialQuality.Highest) }
    var running by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0f) }
    var reading by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf<SocialVideoInfo?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var downloadJob by remember { mutableStateOf<Job?>(null) }
    // A link that needs a sign-in is answered with the site's own page, in the app's web view, so the
    // session is real and the download can use it. A retry re-reads the link with that session.
    var signInOpen by remember { mutableStateOf(false) }
    var retryKey by remember { mutableIntStateOf(0) }

    // Starting the engine costs a few seconds, so it is started now, not when he presses Download.
    LaunchedEffect(Unit) {
        SocialVideoDownloader.ensureInitialized(context)
    }

    // Read the link while he is still choosing. The downloader remembers it, so pressing Download
    // does not read it again.
    LaunchedEffect(link, retryKey) {
        val url = link.trim()
        details = null
        reading = false
        if (!url.startsWith("http")) return@LaunchedEffect
        delay(400)
        reading = true
        details = SocialVideoDownloader.info(context, url)
        reading = false
    }

    val startDownload: () -> Unit = {
        running = true
        progress = 0f
        message = null
        downloadJob = scope.launch {
            val sources = Injekt.get<AnimeSourceManager>()
            val folder = (sources.get(AnimeVideosSource.ID) as? AnimeVideosSource)?.folder()
            if (folder == null) {
                message = context.stringResource(AYMR.strings.social_download_failed)
                running = false
                return@launch
            }
            val name = SocialVideoDownloader.download(
                context = context,
                url = link.trim(),
                quality = quality,
                folder = folder,
                knownInfo = details,
                onProgress = { value, _ ->
                    scope.launch { progress = value }
                },
            )
            if (name != null) {
                // The new file belongs on the «Aniyomi videos» shelf straight away.
                withContext(Dispatchers.IO) {
                    Injekt.get<EnsureAnimeVideosLibrary>().awaitWithRefresh()
                }
            }
            running = false
            message = if (name != null) {
                context.stringResource(AYMR.strings.social_download_done, name)
            } else {
                context.stringResource(AYMR.strings.social_download_failed)
            }
        }
    }

    val stopDownload: () -> Unit = {
        // Only this link's process is stopped: another download running beside it is not his cancel.
        SocialVideoDownloader.cancel(link.trim())
        downloadJob?.cancel()
        downloadJob = null
        running = false
        progress = 0f
    }

    AlertDialog(
        onDismissRequest = { if (!running) onDismissRequest() },
        title = { Text(composableStringResource(AYMR.strings.social_download_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
            ) {
                OutlinedTextField(
                    value = link,
                    onValueChange = { link = it },
                    label = { Text(composableStringResource(AYMR.strings.social_download_link)) },
                    singleLine = true,
                    enabled = !running,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (reading) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text(
                            text = composableStringResource(AYMR.strings.social_download_reading),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                details?.let { info ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                    ) {
                        info.thumbnailUrl?.let { url ->
                            AsyncImage(
                                model = ImageRequest.Builder(context).data(url).crossfade(true).build(),
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .width(96.dp)
                                    .height(54.dp)
                                    .clip(RoundedCornerShape(6.dp)),
                            )
                        }
                        Column {
                            Text(
                                text = info.title,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            info.site?.let { site ->
                                Text(text = site, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
                if (sharedLinks.size > 1) {
                    Text(
                        text = composableStringResource(AYMR.strings.social_download_links),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
                    ) {
                        sharedLinks.forEachIndexed { index, shared ->
                            FilterChip(
                                selected = link == shared,
                                onClick = { link = shared },
                                enabled = !running,
                                label = { Text("${index + 1}") },
                            )
                        }
                    }
                }
                Text(
                    text = composableStringResource(AYMR.strings.social_download_quality),
                    style = MaterialTheme.typography.labelLarge,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
                ) {
                    SocialVideoDownloader.qualities.forEach { option ->
                        FilterChip(
                            selected = quality == option,
                            onClick = { quality = option },
                            enabled = !running,
                            // The size is what the choice is made on, so it is on the chip itself.
                            label = { Text(option.label(details?.sizes?.get(option.name))) },
                        )
                    }
                }
                Text(
                    text = composableStringResource(AYMR.strings.social_download_star_hint),
                    style = MaterialTheme.typography.labelSmall,
                )
                if (signInOpen) {
                    SignInPanel(
                        url = link.trim(),
                        onDismiss = {
                            signInOpen = false
                            retryKey++
                        },
                    )
                }
                if (running) {
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = composableStringResource(AYMR.strings.social_download_downloading),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                message?.let {
                    Text(text = it, style = MaterialTheme.typography.bodyMedium)
                }
                if (!running) {
                    TextButton(onClick = { signInOpen = true }) {
                        Text(composableStringResource(AYMR.strings.social_download_sign_in))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !running && link.isNotBlank(),
                onClick = startDownload,
            ) {
                Text(composableStringResource(AYMR.strings.social_download_start))
            }
        },
        dismissButton = {
            // Cancel stays usable while a download runs: the engine is stopped and the file is
            // thrown away, instead of the dialog being stuck until it finishes.
            TextButton(onClick = if (running) stopDownload else onDismissRequest) {
                Text(composableStringResource(MR.strings.action_cancel))
            }
        },
    )
}

/**
 * The site's own page inside the dialog, for a link that only plays for someone signed in. What he
 * signs in to here is the session the download then uses; closing it re-reads the link.
 */
@Composable
private fun SignInPanel(
    url: String,
    onDismiss: () -> Unit,
) {
    val site = remember(url) {
        runCatching { java.net.URI(url).let { "${it.scheme}://${it.host}" } }.getOrDefault(url)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(composableStringResource(AYMR.strings.social_download_sign_in)) },
        text = {
            AndroidView(
                modifier = Modifier.fillMaxWidth().height(420.dp),
                factory = { context ->
                    WebView(context).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        webViewClient = WebViewClient()
                        loadUrl(site)
                    }
                },
            )
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(composableStringResource(AYMR.strings.social_download_sign_in_done))
            }
        },
    )
}

private fun SocialVideoDownloader.SocialQuality.label(size: Long?): String {
    val name = when {
        audioOnly -> "♪"
        height == null -> "★"
        else -> "${height}p"
    }
    return if (size != null && size > 0L) "$name · ${sizeText(size)}" else name
}

/** A size as the number he reads it in: whole megabytes, and a decimal only above a gigabyte. */
private fun sizeText(bytes: Long): String = when {
    bytes >= 1_000_000_000L -> "%.1f GB".format(bytes / 1_000_000_000.0)
    bytes >= 1_000_000L -> "%.0f MB".format(bytes / 1_000_000.0)
    else -> "%.0f KB".format(bytes / 1_000.0)
}
private fun readClipboard(context: Context): String? {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
    val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString() ?: return null
    return text.takeIf { it.startsWith("http") }
}
