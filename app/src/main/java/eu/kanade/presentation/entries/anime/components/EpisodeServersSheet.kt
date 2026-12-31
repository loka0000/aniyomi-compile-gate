package eu.kanade.presentation.entries.anime.components

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.mediarouter.app.MediaRouteButton
import com.google.android.gms.cast.framework.CastButtonFactory
import eu.kanade.presentation.cast.CastDevicePickerDialog
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.data.download.anime.VideoRowLabel
import eu.kanade.tachiyomi.data.download.anime.VideoSizeResolver
import eu.kanade.tachiyomi.ui.player.EpisodeResume
import eu.kanade.tachiyomi.ui.player.cast.CastController
import eu.kanade.tachiyomi.ui.player.cast.CastItem
import eu.kanade.tachiyomi.ui.player.cast.CastQueue
import eu.kanade.tachiyomi.ui.player.cast.CastSender
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.HosterState
import eu.kanade.tachiyomi.ui.player.loader.EpisodeLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.feature.service.FeaturePreferences
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/** How long the "pick a TV" hint stays up; nothing is sent when it ends, and Cast can be pressed again. */
private const val CAST_CHOOSER_WATCH_MS = 20_000L

/**
 * How many servers have their qualities read when the sheet opens, for the text on their chips.
 *
 * Every server used to be read, so a source with six of them was six extension calls before he had
 * picked anything, on every open. Three covers what he sees first; the rest are read when picked.
 */
private const val EAGER_CHIP_LIMIT = 3

/** How often the sheet asks whether a cast device was picked. */
private const val CAST_CONNECT_POLL_MS = 500L

/**
 * The bottom bar that opens when an episode is tapped or picked from the cast action: its servers,
 * the qualities of the chosen server, a play button and a cast button that sends exactly that
 * stream to the TV.
 *
 * The servers and the qualities come from [EpisodeLoader], the same loader the player uses, so a
 * source with no server list of its own still shows its qualities instead of an empty sheet, and a
 * failure says what failed instead of pretending the episode has no servers.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EpisodeServersSheet(
    episode: Episode,
    anime: Anime,
    animeTitle: String,
    posterUrl: String?,
    source: AnimeSource,
    castQueue: CastQueue?,
    onPlay: (EpisodeServerPick) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var loadingHosters by remember(episode.id) { mutableStateOf(true) }
    var hostersFailed by remember(episode.id) { mutableStateOf(false) }
    var hosters by remember(episode.id) { mutableStateOf<List<Hoster>>(emptyList()) }
    var selectedHoster by remember(episode.id) { mutableStateOf(-1) }
    var loadingVideos by remember(episode.id) { mutableStateOf(false) }
    var videosFailed by remember(episode.id) { mutableStateOf(false) }
    var videos by remember(episode.id) { mutableStateOf<List<Video>>(emptyList()) }
    var selectedVideo by remember(episode.id) { mutableStateOf<Video?>(null) }
    var videoSizes by remember(episode.id) { mutableStateOf<Map<String, Long?>>(emptyMap()) }
    // What each server holds, so the chips can say it before a server is opened. The list of one
    // server is loaded when it is picked, so without this the sheet showed names and nothing else.
    var hosterQualities by remember(episode.id) { mutableStateOf<Map<Int, List<String>>>(emptyMap()) }
    // What was read for the chip labels, kept so tapping a chip does not ask the source a second
    // time for a list the sheet is already holding.
    var resolvedVideos by remember(episode.id) { mutableStateOf<Map<Int, List<Video>>>(emptyMap()) }
    var castButton by remember { mutableStateOf<MediaRouteButton?>(null) }
    var choosingDevice by remember(episode.id) { mutableStateOf(false) }
    var castDeviceName by remember(episode.id) { mutableStateOf<String?>(null) }
    var status by remember(episode.id) { mutableStateOf<String?>(null) }
    var error by remember(episode.id) { mutableStateOf<String?>(null) }
    var pickerOpen by remember(episode.id) { mutableStateOf(false) }
    var retry by remember(episode.id) { mutableIntStateOf(0) }
    val features = remember { Injekt.get<FeaturePreferences>() }
    val playerPreferences = remember { Injekt.get<eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences>() }
    val sizesEnabled by features.sizes().collectAsState()
    // The switch on the features page turns casting off everywhere, and this sheet was the one place
    // that offered it anyway: a server picked here still tried to send the episode to a TV.
    val castEnabled by features.cast().collectAsState()

    fun loadVideos(index: Int) {
        val hoster = hosters.getOrNull(index) ?: return
        selectedHoster = index
        videos = emptyList()
        selectedVideo = null
        videosFailed = false
        loadingVideos = true
        scope.launch {
            // The list this sheet already read for the chip label is the list he is asking for.
            resolvedVideos[index]?.let { known ->
                videos = known
                selectedVideo = known.firstOrNull()
                loadingVideos = false
                return@launch
            }
            val state = try {
                EpisodeLoader.loadHosterVideos(source, hoster, episode.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logcat(LogPriority.ERROR, e) { "Could not load the qualities of ${hoster.hosterName}" }
                HosterState.Error(hoster.hosterName)
            }
            loadingVideos = false
            when (state) {
                is HosterState.Ready -> {
                    videos = state.videoList
                    selectedVideo = state.videoList.firstOrNull()
                }
                is HosterState.Error -> videosFailed = true
                else -> Unit
            }
        }
    }

    fun castItemFor(video: Video): CastItem = CastItem(
        animeId = anime.id,
        animeTitle = animeTitle,
        posterUrl = posterUrl,
        seasonNumber = anime.seasonNumber,
        episodeId = episode.id,
        episodeName = episode.name,
        episodeNumber = episode.episodeNumber,
        video = video,
        // One position for the phone and the TV: an episode already started on either of them
        // carries on from where it reached, and one that is at its end starts again - the rule the
        // player follows, from the same helper. The saved position is already in milliseconds, the
        // unit the player writes and the cast bar reads.
        positionMs = EpisodeResume.positionMs(
            episode.lastSecondSeen,
            episode.totalSeconds,
            playerPreferences.preserveWatchingPosition().get(),
        ),
        // The length the bar shows and the end of the episode are read from this: a receiver gives
        // its own for a file and none at all for a live playlist.
        durationMs = episode.totalSeconds,
    )

    fun sendToTv(video: Video) {
        scope.launch {
            val sent = CastController.sendToConnected(castItemFor(video), castQueue)
            if (sent.isSuccess) {
                status = context.stringResource(
                    AYMR.strings.episode_cast_sent,
                    CastController.deviceName(),
                )
                error = null
            } else {
                val refusal = (sent.exceptionOrNull() as? CastController.CastRefusedException)?.refusal
                error = if (refusal != null) {
                    CastController.refusalText(context, refusal)
                } else {
                    context.stringResource(AYMR.strings.cast_unsupported_format)
                }
                status = null
            }
            CastController.clearConnecting()
        }
    }

    LaunchedEffect(episode.id, retry) {
        loadingHosters = true
        hostersFailed = false
        hosters = emptyList()
        selectedHoster = -1
        videos = emptyList()
        selectedVideo = null
        hosterQualities = emptyMap()
        resolvedVideos = emptyMap()
        status = null
        error = null
        // The extensions make their own requests, so the sheet asks off the main thread, and it asks
        // a second time before saying a source has nothing: the first request is the one that meets a
        // cold cookie jar or a check in front of the site, and the second is what the player would get.
        hosters = withContext(Dispatchers.IO) {
            try {
                EpisodeLoader.getHosters(episode, anime, source).ifEmpty {
                    EpisodeLoader.getHosters(episode, anime, source)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logcat(LogPriority.ERROR, e) { "Could not load the servers of ${episode.name}" }
                hostersFailed = true
                emptyList()
            }
        }
        loadingHosters = false
        // A source with no server list of its own hands back one hoster holding every quality, so
        // the qualities are loaded at once instead of showing a server that is not a server.
        if (hosters.size == 1) loadVideos(0)
    }

    // The first few servers' qualities, read once the servers are known: one after another, on the
    // IO dispatcher, and the answer the sheet already has for a server is not asked for twice. A
    // source that is slow or down only leaves its own chip bare.
    LaunchedEffect(hosters) {
        if (hosters.size < 2) return@LaunchedEffect
        val found = withContext(Dispatchers.IO) {
            val qualities = mutableMapOf<Int, List<String>>()
            val lists = mutableMapOf<Int, List<Video>>()
            hosters.forEachIndexed { index, hoster ->
                // The chip's quality text is worth a request, but not six of them: a source with six
                // servers meant six extension calls before he had picked anything, on every open.
                // What the player already resolved costs nothing here, and only the first few servers
                // are read ahead - the rest are read when he picks one, exactly as the player reads
                // them.
                val known = EpisodeLoader.cachedHosterVideos(source, hoster, episode.id)
                if (known == null && index >= EAGER_CHIP_LIMIT) return@forEachIndexed
                val state = if (known != null) {
                    HosterState.Ready(hoster.hosterName, known, List(known.size) { Video.State.QUEUE })
                } else {
                    try {
                        EpisodeLoader.loadHosterVideos(source, hoster, episode.id)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        logcat(LogPriority.WARN, e) { "Could not read the qualities of ${hoster.hosterName}" }
                        null
                    }
                }
                if (state is HosterState.Ready) {
                    lists[index] = state.videoList
                    qualities[index] = state.videoList
                        .mapNotNull { video -> video.videoTitle.trim().takeIf(String::isNotEmpty) }
                        .distinct()
                }
            }
            qualities to lists
        }
        hosterQualities = found.first
        resolvedVideos = found.second
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(text = episode.name, style = MaterialTheme.typography.titleMedium)

            if (loadingHosters || loadingVideos) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            if (!loadingHosters && hostersFailed) {
                Text(
                    text = stringResource(AYMR.strings.episode_servers_failed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            if (!loadingHosters && !hostersFailed && hosters.isEmpty()) {
                Text(
                    text = stringResource(AYMR.strings.episode_servers_empty_extension),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // A source that came back empty can still have its servers a moment later; asking again
            // beats making him leave the series and come back.
            if (!loadingHosters && (hostersFailed || hosters.isEmpty())) {
                TextButton(onClick = { retry++ }) {
                    Text(stringResource(AYMR.strings.episode_servers_retry))
                }
            }

            if (hosters.size > 1) {
                Text(
                    text = stringResource(AYMR.strings.episode_servers_title),
                    style = MaterialTheme.typography.labelLarge,
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    itemsIndexed(hosters) { index, hoster ->
                        FilterChip(
                            selected = index == selectedHoster,
                            onClick = {
                                videoSizes = emptyMap()
                                loadVideos(index)
                            },
                            label = {
                                // The server's name, and in brackets what it holds: the same shape
                                // the player's own sheet writes next to a server.
                                val qualities = hosterQualities[index].orEmpty()
                                Text(
                                    text = if (qualities.isEmpty()) {
                                        hoster.hosterName
                                    } else {
                                        "${hoster.hosterName} (${qualities.joinToString(", ")})"
                                    },
                                )
                            },
                        )
                    }
                }
            }

            if (!loadingVideos && videosFailed) {
                Text(
                    text = stringResource(AYMR.strings.episode_quality_failed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            if (videos.isNotEmpty()) {
                LaunchedEffect(videos, sizesEnabled) {
                    if (!sizesEnabled) return@LaunchedEffect
                    videos.forEach { video ->
                        if (videoSizes.containsKey(video.videoUrl)) return@forEach
                        val size = VideoSizeResolver.resolve(source, video)
                        videoSizes = videoSizes + (video.videoUrl to size)
                    }
                }
                Text(
                    text = stringResource(AYMR.strings.episode_quality_title),
                    style = MaterialTheme.typography.labelLarge,
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    itemsIndexed(videos) { _, video ->
                        FilterChip(
                            selected = video == selectedVideo,
                            onClick = {
                                selectedVideo = video
                                error = null
                            },
                            label = {
                                val size = videoSizes[video.videoUrl]
                                // Every source's rows read the same way: quality, the link's own
                                // name, then the size - and «غير معروف» where neither the link nor
                                // anything inferable says it.
                                Text(
                                    text = VideoRowLabel.row(
                                        video = video,
                                        quality = VideoRowLabel.quality(video)
                                            ?: VideoSizeResolver.cachedQuality(video),
                                        size = size,
                                        sizeAsked = videoSizes.containsKey(video.videoUrl),
                                        sizeFormat = { Formatter.formatFileSize(context, it) },
                                        unknown = stringResource(AYMR.strings.video_size_unknown),
                                        downloadedLabel = stringResource(MR.strings.label_downloaded),
                                    ),
                                )
                            },
                        )
                    }
                }
            }

            // The device chooser the player uses. It is kept off screen here: the cast button below
            // opens it, and whatever TV is picked receives the episode, server and quality above.
            AndroidView(
                factory = { ctx ->
                    MediaRouteButton(ctx).apply {
                        CastButtonFactory.setUpMediaRouteButton(ctx, this)
                        castButton = this
                    }
                },
                modifier = Modifier.size(1.dp),
            )

            // Once the chooser connects a TV the episode is sent straight away, so casting is one
            // press and a pick, not a press, a pick and another press.
            LaunchedEffect(choosingDevice, castEnabled) {
                if (!choosingDevice || !castEnabled) return@LaunchedEffect
                var waited = 0L
                while (waited < CAST_CHOOSER_WATCH_MS) {
                    val session = CastSender.currentSession(context)
                    if (session != null) {
                        castDeviceName = session.castDevice?.friendlyName.orEmpty()
                        val video = selectedVideo
                        if (video != null) {
                            sendToTv(video)
                        }
                        choosingDevice = false
                        return@LaunchedEffect
                    }
                    delay(CAST_CONNECT_POLL_MS)
                    waited += CAST_CONNECT_POLL_MS
                }
                choosingDevice = false
                CastController.clearConnecting()
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        // What he picked here is what the player opens on: passing only the episode
                        // id left the player to pick its own server and quality, so the sheet's
                        // choice was thrown away while the Cast button beside it honoured it.
                        onPlay(
                            EpisodeServerPick(
                                hosters = hosters,
                                hosterIndex = selectedHoster,
                                videos = videos,
                                videoIndex = selectedVideo?.let { videos.indexOf(it) } ?: -1,
                            ),
                        )
                    },
                ) {
                    Text(stringResource(AYMR.strings.episode_play))
                }
                if (castEnabled) {
                    OutlinedButton(
                        enabled = selectedVideo != null,
                        onClick = {
                            val video = selectedVideo ?: return@OutlinedButton
                            status = null
                            error = null
                            // A phone with no address on the network cannot serve a file to any TV,
                            // so that is said here rather than after a TV was picked.
                            val refusal = CastController.fileRefusalFor(video)
                            if (refusal != null) {
                                error = CastController.refusalText(context, refusal)
                                return@OutlinedButton
                            }
                            if (CastController.isConnected) {
                                sendToTv(video)
                            } else {
                                // The TVs on the network first, Google Cast in the same window: his
                                // set is a DLNA one, so a chooser that only knows Chromecasts shows
                                // him nothing.
                                pickerOpen = true
                            }
                        },
                    ) {
                        Text(
                            stringResource(
                                if (CastController.isConnected) {
                                    AYMR.strings.episode_cast_send_now
                                } else {
                                    AYMR.strings.episode_cast_selected
                                },
                            ),
                        )
                    }
                }
            }

            if (choosingDevice && castDeviceName == null) {
                Text(
                    text = stringResource(AYMR.strings.episode_cast_pick_device),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            status?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            error?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
    if (pickerOpen && castEnabled) {
        CastDevicePickerDialog(
            item = selectedVideo?.let { castItemFor(it) },
            castQueue = castQueue,
            onDismiss = { pickerOpen = false },
            onGoogleCast = {
                pickerOpen = false
                choosingDevice = true
                castDeviceName = null
                status = null
                error = null
                CastController.markConnecting()
                castButton?.performClick()
            },
        )
    }
}

/**
 * The server and the quality he picked in the sheet, with the lists they came from.
 *
 * The player is handed the pair rather than left to choose, and the lists with it: it needs the
 * server list to name the choice it is on and to move between the others.
 */
data class EpisodeServerPick(
    val hosters: List<Hoster>,
    val hosterIndex: Int,
    val videos: List<Video>,
    val videoIndex: Int,
) {
    /** The quality itself, for the external player, which is handed the link and not an index. */
    val video: Video? get() = videos.getOrNull(videoIndex)
}
