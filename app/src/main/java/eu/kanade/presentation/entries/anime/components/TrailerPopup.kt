package eu.kanade.presentation.entries.anime.components

import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import eu.kanade.tachiyomi.data.tmdb.TmdbClient
import eu.kanade.tachiyomi.data.trailer.TrailerFinder
import tachiyomi.domain.tmdb.service.TmdbPreferences
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/** A desktop browser's own name, so the embedded player draws its player and not its app banner. */
private const val DESKTOP_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/124.0.0.0 Safari/537.36"

/** The video he picked, and where it came from, so the line under it can say which. */
private data class PlayingTrailer(val videoId: String, val source: String)

/**
 * The trailer of the title on this page, in a small window over the page itself.
 *
 * It opens on a YouTube search for the title: he picks the result, and that exact video plays in the
 * same window. A trailer a tracker already lists for the title is offered underneath as a second
 * choice and never starts on its own. When the search page cannot open and no tracker has a trailer,
 * the window says there is none instead of showing an empty frame.
 */
@Composable
fun TrailerPopup(title: String, onDismiss: () -> Unit) {
    var playing by remember(title) { mutableStateOf<PlayingTrailer?>(null) }
    var attempt by remember(title) { mutableStateOf(0) }
    var searchFailed by remember(title) { mutableStateOf(false) }
    var tracker by remember(title) { mutableStateOf<TrailerFinder.Trailer?>(null) }

    // The tracker trailer is looked up quietly while the search loads. It is only ever an option.
    LaunchedEffect(title) {
        val preferences = Injekt.get<TmdbPreferences>()
        val key = if (preferences.enabled().get()) TmdbClient.key(preferences.apiKey().get()) else ""
        tracker = TrailerFinder.findTracker(title, key)
    }

    // Retrying builds the window again, so the page loads fresh instead of staying failed.
    val retry: () -> Unit = {
        searchFailed = false
        attempt++
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            // The window is the screen: a trailer watched in a strip of it is not watched at all.
            modifier = Modifier
                .fillMaxWidth(0.98f)
                .fillMaxHeight(0.92f),
            shape = MaterialTheme.shapes.large,
            tonalElevation = 6.dp,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, top = 8.dp, end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(AYMR.strings.trailer_button),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(MR.strings.action_close))
                    }
                }

                val current = playing
                val known = tracker
                when {
                    current != null -> {
                        TrailerWeb(
                            url = TrailerFinder.embedUrl(current.videoId),
                            onVideo = { playing = PlayingTrailer(it, "YouTube") },
                            onFailed = {},
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(16f / 9f),
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(AYMR.strings.trailer_playing_from, current.source),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { playing = null }) {
                                Text(stringResource(AYMR.strings.trailer_back_to_search))
                            }
                        }
                    }

                    searchFailed -> Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Text(
                            text = stringResource(AYMR.strings.trailer_load_failed),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (known == null) {
                            Text(
                                text = stringResource(AYMR.strings.trailer_not_found),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            TextButton(onClick = retry) {
                                Text(stringResource(AYMR.strings.trailer_retry))
                            }
                            if (known != null) {
                                TextButton(onClick = { playing = PlayingTrailer(known.youtubeId, known.source) }) {
                                    Text(stringResource(AYMR.strings.trailer_play))
                                }
                            }
                        }
                    }

                    else -> {
                        // Bumped on every retry, so the window is built again and the page loads fresh.
                        key(attempt) {
                            TrailerWeb(
                                url = TrailerFinder.searchUrl(title),
                                onVideo = { playing = PlayingTrailer(it, "YouTube") },
                                onFailed = { searchFailed = true },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f),
                            )
                        }
                        Text(
                            text = stringResource(AYMR.strings.trailer_search_hint),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                        if (known != null) {
                            TrackerOption(
                                trailer = known,
                                onPlay = { playing = PlayingTrailer(known.youtubeId, known.source) },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** The tracker's trailer, named with the title it matched, as a choice he taps. */
@Composable
private fun TrackerOption(trailer: TrailerFinder.Trailer, onPlay: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(AYMR.strings.trailer_from_tracker, trailer.source),
                style = MaterialTheme.typography.labelLarge,
            )
            trailer.matchedTitle?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        TextButton(onClick = onPlay) {
            Text(stringResource(AYMR.strings.trailer_play))
        }
    }
}

/**
 * One web page in a 16:9 box, inside the window and destroyed with it so nothing keeps playing
 * behind it. A tap on a YouTube video is taken over: the link itself never navigates away, the video
 * plays here instead.
 */
@Composable
private fun TrailerWeb(
    url: String,
    onVideo: (String) -> Unit,
    onFailed: () -> Unit,
    modifier: Modifier,
) {
    key(url) {
        var progress by remember { mutableStateOf(0) }
        // A plain holder, not state: the view is created during layout and only read on dispose.
        val holder = remember { arrayOfNulls<WebView>(1) }

        Box(modifier = modifier) {
            AndroidView(
                factory = { context ->
                    WebView(context).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.mediaPlaybackRequiresUserGesture = false
                        // The embedded player, asked for as a desktop browser, is the player without
                        // YouTube's mobile app banner: the bar that took the top of the box and left
                        // a thumbnail under it.
                        if (url.startsWith(TrailerFinder.EMBED_PREFIX)) {
                            settings.userAgentString = DESKTOP_USER_AGENT
                        }
                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView, newProgress: Int) {
                                progress = newProgress
                            }
                        }
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView,
                                request: WebResourceRequest,
                            ): Boolean {
                                val videoId = TrailerFinder.videoIdFromUrl(request.url.toString())
                                    ?: return false
                                onVideo(videoId)
                                return true
                            }

                            override fun onReceivedError(
                                view: WebView,
                                request: WebResourceRequest,
                                error: WebResourceError,
                            ) {
                                if (request.isForMainFrame) {
                                    onFailed()
                                }
                            }
                        }
                        loadUrl(url)
                        holder[0] = this
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            if (progress in 1..99) {
                LinearProgressIndicator(
                    progress = { progress / 100f },
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .height(2.dp),
                )
            }
        }

        DisposableEffect(Unit) {
            onDispose {
                holder[0]?.let {
                    it.stopLoading()
                    it.loadUrl("about:blank")
                    it.destroy()
                }
                holder[0] = null
            }
        }
    }
}
