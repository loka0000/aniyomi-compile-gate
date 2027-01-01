package eu.kanade.tachiyomi.ui.player.engine

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.hls.HlsDataSourceFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.SingleSampleMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import eu.kanade.tachiyomi.data.download.anime.PartialStreamServer
import eu.kanade.tachiyomi.ui.player.DecoderMode
import eu.kanade.tachiyomi.ui.player.MAX_SUBTITLE_DELAY_MS
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Media3 (ExoPlayer) implementation of [PlayerEngine].
 *
 * This is the engine CloudStream's player is built on, so the merged player feature list is
 * implemented here. libmpv stays available through the MPV engine for the settings that only it can
 * provide.
 */
@UnstableApi
@SuppressLint("UnsafeOptInUsageError")
class Media3PlayerEngine(context: Context) : PlayerEngine {

    private val appContext = context.applicationContext

    // The view needs the activity context so PlayerView picks up the player theme attributes.
    private val playerView = PlayerView(context).apply {
        useController = false
        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
    }

    /**
     * Subtitles are drawn twice: the player's own caption view, and this overlay. The overlay is only
     * used when a subtitle delay is set, because Media3 renders cues exactly when the stream says and
     * has no timing offset of its own.
     */
    private val subtitleOverlay = SubtitleView(context).apply {
        setApplyEmbeddedStyles(true)
        setApplyEmbeddedFontSizes(true)
        visibility = View.INVISIBLE
    }

    /** Holds the player and the delayed-subtitle overlay, so the host can attach one view. */
    private val container = FrameLayout(context).apply {
        addView(
            playerView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        addView(
            subtitleOverlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    private val httpDataSourceFactory = DefaultHttpDataSource.Factory()
        .setAllowCrossProtocolRedirects(true)
        .setConnectTimeoutMs(15_000)
        .setReadTimeoutMs(15_000)

    private val playerPreferences: PlayerPreferences by injectLazy()

    /** Where the app's own headers and redirect handling are applied, under any cache in front. */
    private val upstreamDataSourceFactory = DefaultDataSource.Factory(appContext, httpDataSourceFactory)

    /**
     * What the disk buffer brings: the cache itself and the two factories built on it.
     *
     * It is built on a background thread, because opening it is disk work - the directory is
     * created, the old day directories are folded in, what has aged out is swept, and the index is
     * read - and all of that used to run on the main thread while the player screen was opening.
     * Until it is ready the player reads straight from the network, and the buffer takes over the
     * next time an episode is opened.
     */
    private class Buffer(
        val cached: MediaSource.Factory,
        val hls: MediaSource.Factory?,
    )

    @Volatile
    private var buffer: Buffer? = null

    /** Built on this thread's own time, and cancelled with the engine. */
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        io.launch { if (buffer == null) buffer = buildBuffer() }
    }

    /** The cache, opened and wrapped for the player; null when it cannot be opened at all. */
    private fun buildBuffer(): Buffer? {
        val cache = PlayerBufferCache.get(appContext) ?: return null
        val cacheDataSourceFactory = CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstreamDataSourceFactory)
            // The key is the address without its query, so a token that changes on every resolve
            // does not turn the episode into a new one every time it is opened.
            .setCacheKeyFactory { dataSpec ->
                val uri = dataSpec.uri.toString()
                // One snapshot of the item, taken together. Reading the key and the address as two
                // separate fields let a request that started as the next episode was being set up
                // take the new item's key with the old item's address: that episode's bytes were
                // then written under the other one's name, and segment names repeat between
                // episodes of the same source, so the wrong picture came back out of the buffer.
                val snapshot = itemSnapshot
                val item = snapshot?.first.orEmpty()
                val itemUri = snapshot?.second.orEmpty()
                when {
                    // Nothing named this item, so the address is the best there is.
                    item.isEmpty() -> PlayerBufferCache.keyOf(uri)
                    // The item itself: one name, whatever the address looks like.
                    PlayerBufferCache.keyOf(uri) == PlayerBufferCache.keyOf(itemUri) -> item
                    // One of its segments: the item's name and the segment's own name.
                    else -> PlayerBufferCache.segmentKey(item, uri)
                }
            }
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        // HLS asks for its playlist and for its segments separately, and only the segments go
        // through the buffer: a cached playlist would be handed back unchanged on every refresh,
        // and a live stream would never move on from the moment it was first read.
        val hls = HlsMediaSource.Factory(
            HlsDataSourceFactory { dataType ->
                if (dataType == C.DATA_TYPE_MANIFEST) {
                    upstreamDataSourceFactory.createDataSource()
                } else {
                    cacheDataSourceFactory.createDataSource()
                }
            },
        )
        return Buffer(DefaultMediaSourceFactory(cacheDataSourceFactory), hls)
    }

    private val plainMediaSourceFactory: MediaSource.Factory =
        DefaultMediaSourceFactory(upstreamDataSourceFactory)

    /**
     * The renderers the engine builds its decoders with.
     *
     * The phone's hardware decoder is what the engine asks for by default, and the fallback stays on
     * so a stream it refuses is decoded in software instead of failing. Asking for software only is
     * the switch for a picture that comes out washed out or broken: it is slower, and it draws what
     * the stream says.
     */
    private fun buildRenderersFactory(): DefaultRenderersFactory {
        val mode = playerPreferences.decoderMode().get()
        val factory = DefaultRenderersFactory(appContext).setEnableDecoderFallback(true)
        if (mode == DecoderMode.Software) {
            factory.setMediaCodecSelector { mimeType, secure, tunneling ->
                val all = MediaCodecUtil.getDecoderInfos(mimeType, secure, tunneling)
                // A codec with no software decoder at all (DTS, TrueHD, some AC3 profiles) would be
                // left with an empty list, and an empty list is not a fallback: the track is simply
                // dropped and he gets sound with no picture, or no sound, and no error. An empty
                // list therefore falls back to the engine's own, so software mode can never leave
                // him with a missing track. It can still cost him an episode that plays today: when
                // the phone does list a software decoder that cannot handle this stream (10-bit HEVC
                // with a decoder that has no Main10), the working hardware one is filtered out and
                // the list is not empty. That is what this opt-in switch means, and تلقائي undoes it.
                // `softwareOnly` is the flag that says a decoder is software; a decoder that
                // declares neither flag reads as «not hardware» on API 29+, which would have kept
                // «سوفتوير» on a hardware decoder without saying so.
                all.filter { it.softwareOnly }.takeIf { it.isNotEmpty() } ?: all
            }
        }
        return factory
    }

    private val player: ExoPlayer = ExoPlayer.Builder(appContext)
        .setMediaSourceFactory(plainMediaSourceFactory)
        .setLoadControl(buildLoadControl())
        .setRenderersFactory(buildRenderersFactory())
        .build()
        .also { exo -> attachListeners(exo) }

    /**
     * Everything the engine listens for, put on a player as it is built.
     *
     * It lives in a function so a player can be built in more than one place; the decoder choice is
     * read when the player is built, so a new choice takes effect with the next video.
     */
    private fun attachListeners(exo: ExoPlayer) {
        // Smoothness over precision: an exact seek throws the decoder's work away and decodes
        // forward from the previous keyframe, which is the hitch a double tap or a drag leaves
        // behind. The nearest keyframe lands within a second or two and starts instantly.
        exo.setSeekParameters(SeekParameters.CLOSEST_SYNC)
        playerView.player = exo
        exo.addListener(
            object : Player.Listener {
                override fun onEvents(p: Player, events: Player.Events) = refreshState()

                override fun onPlayerError(error: PlaybackException) {
                    // The picture controls are the only thing this player does that can fail on its
                    // own: when the frame processor cannot start or process, the effects come off,
                    // stay off for this session, the same video is opened again and he is told in
                    // one line. A player he cannot undo is the failure he ruled out.
                    if ((error.errorCode == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSOR_INIT_FAILED ||
                            error.errorCode == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED) &&
                        pictureEffectsOn && !pictureRetried
                    ) {
                        // Only our own fault, and only once: a frame-processor failure the effects
                        // did not cause would otherwise loop prepare/error for ever and hide the
                        // ordinary error he used to get.
                        pictureRetried = true
                        pictureEffectsFailed = true
                        detachPictureControls()
                        appContext.toast(AYMR.strings.picture_controls_unavailable)
                        runCatching { player.prepare() }
                        return
                    }
                    // A partial stream that fails is not the episode failing: the same item is
                    // opened again from the stream it came from, at the second it stopped at,
                    // and only a second failure is reported.
                    val online = if (PartialStreamServer.isServing(currentUri)) {
                        PartialStreamServer.onlineFor(currentUri)
                    } else {
                        null
                    }
                    if (online != null) {
                        logcat(LogPriority.WARN) { "partial stream: fell back to the stream" }
                        openFromTheStream(online)
                        return
                    }
                    // Said out loud. The message was only ever put in the state, and nothing
                    // on this screen reads it, so a stream that would not open looked like the
                    // player simply sitting there.
                    _state.update { it.copy(errorMessage = error.message ?: error.errorCodeName) }
                    appContext.toast(AYMR.strings.stream_will_not_open)
                }

                override fun onTracksChanged(tracks: Tracks) {
                    refreshState()
                    // Here and not while the item is opening: only now does the player know which
                    // video track of this item is the selected one, and an HDR episode with an
                    // effect attached would fail its first frame instead of playing.
                    applyPictureControls()
                }

                /**
                 * The picture's own size arrived, or changed with the quality: the frame goes back
                 * to the video's ratio by itself, and a mode he picked was lost with it - which is
                 * why the fit looked like it followed the resolution instead of his choice. The
                 * mode he picked is put back after the view has done its own work.
                 */
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    aspectMode?.let { mode -> onPlayerThread { applyAspectToView(mode) } }
                }

                /**
                 * The surface was rebuilt - a rotation, or the view coming back after the
                 * activity was recreated - and the frame went back to the video's ratio without
                 * the video's size changing at all, so the size callback above would never fire.
                 * Applying the same mode twice is a no-op, so this cannot feed itself.
                 */
                override fun onSurfaceSizeChanged(width: Int, height: Int) {
                    aspectMode?.let { mode -> onPlayerThread { applyAspectToView(mode) } }
                }

                override fun onCues(cueGroup: CueGroup) {
                    rememberCues(cueGroup)
                    if (subtitleDelayMs > 0L) renderDelayedCues()
                }
            },
        )
    }

    private val _state = MutableStateFlow(PlayerEngineState())
    override val state: StateFlow<PlayerEngineState> = _state.asStateFlow()

    override val type: PlayerEngineType = PlayerEngineType.MEDIA3

    override val view: View get() = container

    private var subtitleDelayMs: Long = 0L
    private var pitchCorrection: Boolean = true

    /** The item the player was last given, so a sound stream can be merged into it afterwards. */
    private var currentUri: String? = null


    /** Counts the items this engine has been given, so a screen can tell one episode from the next. */
    private var itemGeneration = 0L

    /** A sound stream added beside the picture, kept so a rebuild keeps it too. */
    private var currentAudioUri: String? = null

    /**
     * The name the added sound was picked under.
     *
     * The container gives a merged sound stream no name of its own, so the sheet read «Track 2» for
     * the file he picked, and a restore after an engine switch - which looks the file up by the name
     * it had on the other engine - waited eight seconds and gave up. The subtitles never had this
     * problem because the label is handed to the engine with them.
     */
    private var currentAudioLabel: String? = null

    /** Subtitles he added by hand for this item, kept so a rebuild keeps them too. */
    private val externalSubtitles = mutableListOf<MediaItem.SubtitleConfiguration>()

    /**
     * Subtitles that arrived before the item did. The Arabic one is fetched while the video is
     * still resolving, and it belongs to the item that opens next, not to the one before it.
     */
    private val pendingSubtitles = mutableListOf<MediaItem.SubtitleConfiguration>()

    /**
     * Cue groups with the playback position they became valid at.
     *
     * Media3 draws a cue the moment the stream reaches it and keeps no timing on the cues
     * themselves, so a subtitle delay is applied by drawing the group that was valid
     * [subtitleDelayMs] ago.
     */
    private val cueHistory = ArrayDeque<Pair<Long, List<Cue>>>()

    /** The moment the delayed line was last drawn for, so it is not drawn again unchanged. */
    private var lastRenderedCueAt = -1L

    private val handler = Handler(Looper.getMainLooper())

    /**
     * ExoPlayer only accepts calls from the thread it was built on, which is the main thread here,
     * and it throws "Player is accessed on the wrong thread" for anything else. Callers reach this
     * engine from IO coroutines and from libmpv's observer thread, so every public entry point
     * hands its work to the main thread through here.
     */
    private fun onPlayerThread(block: () -> Unit) {
        if (released) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            handler.post { if (!released) block() }
        }
    }

    /**
     * Set once the player is gone. Work handed to the main thread before that - a seek, a volume
     * change, a rebuild - would otherwise run after the player was released and touch it anyway.
     */
    @Volatile
    private var released = false

    /** True while a sound stream added beside the picture is waiting to be the one selected. */
    @Volatile
    private var selectExternalAudio = false

    /**
     * Keeps the seek bar, the buffer bar and the statistics panel live. Media3 only notifies on
     * changes, so without this the position would freeze between events.
     */
    private val ticker = object : Runnable {
        override fun run() {
            checkStall()
            // Paused and not loading, nothing moves: the same state is not handed to the UI again
            // four times a second, which was a new object and a recomposition of every control for
            // no change at all.
            if (player.isPlaying || player.playbackState == Player.STATE_BUFFERING) refreshState()
            if (subtitleDelayMs > 0L) renderDelayedCues()
            handler.postDelayed(this, TICK_MS)
        }
    }

    /** The last time playback moved, where it was, and how much of a partial file was on the phone. */
    private var lastMoveAt = 0L
    private var lastMovePosition = -1L
    private var lastPartialBytes = -1L
    private var stallHandled = false

    /**
     * How much of the partial file is on the phone.
     *
     * Read on a background thread: the tick asked the disk for the file's size every 250ms, on the
     * main thread, and the answer only changes as fast as the download writes.
     */
    @Volatile
    private var partialBytes = -1L

    // Written from the IO coroutine that reads the partial file's progress and read from the tick,
    // so it is volatile: a stale read left the flag true for ever and the stall check stopped
    // running on a partial stream.
    @Volatile
    private var partialStatRunning = false

    /**
     * A stream that stands still is not loading any more.
     *
     * The answer is never to throw the item away and start it again from the network: that is what
     * emptied the loaded range and left an episode that was half buffered looking like one that had
     * never been opened. An item served from this phone whose download has stopped growing is the
     * one case where the source is the better address, and even then the set is moved to it at the
     * second it stands at. Everything else keeps its item: a nudge first, then the failure that was
     * already there, so the picture never goes back to the beginning by itself.
     */
    private fun checkStall() {
        // A paused player stands still by design, and it used to be declared a dead stream after
        // the limit and told so, while it was only paused.
        val buffering = player.playbackState == Player.STATE_BUFFERING && player.playWhenReady
        val position = player.currentPosition
        val uri = currentUri
        val fromPhone = uri != null && PartialStreamServer.isServing(uri)
        val bytesNow = if (fromPhone) {
            refreshPartialBytes(episodeIdOf(uri!!))
        } else {
            -1L
        }
        val moved = position != lastMovePosition || bytesNow != lastPartialBytes
        if (!buffering || moved) {
            lastMovePosition = position
            lastPartialBytes = bytesNow
            lastMoveAt = SystemClock.elapsedRealtime()
            stallHandled = false
            return
        }
        if (SystemClock.elapsedRealtime() - lastMoveAt < stallLimit(fromPhone)) return
        if (!stallHandled) {
            // One nudge first: a reader that lost its place is put back at it instead of the whole
            // item being rebuilt.
            stallHandled = true
            lastMoveAt = SystemClock.elapsedRealtime()
            logcat(LogPriority.INFO) { "media3: stood still, nudging the player at $position" }
            runCatching { internalSeek(position) }
            return
        }
        // A download that is still growing is not a stall: it is the download's own speed, and the
        // set keeps the item and waits for it.
        val growing = fromPhone && bytesNow > lastPartialBytes
        if (growing) {
            stallHandled = false
            lastMoveAt = SystemClock.elapsedRealtime()
            return
        }
        val online = if (fromPhone) PartialStreamServer.onlineFor(uri!!) else null
        if (online != null) {
            logcat(LogPriority.WARN) { "partial stream: the download stopped, moving the set to the stream" }
            openFromTheStream(online)
            return
        }
        // The stall is reported once, not every tick: this branch used to leave lastMoveAt where it
        // was, so the same log line and the same toast repeated for as long as the player stayed on
        // the screen. The timestamp is moved on here so the next report is a new stall, not this one.
        lastMoveAt = SystemClock.elapsedRealtime()
        logcat(LogPriority.WARN) { "media3: the stream stood still for ${STALL_MS / 1000}s" }
        _state.update {
            it.copy(isBuffering = false, errorMessage = appContext.stringResource(AYMR.strings.stream_not_answering))
        }
        // Said out loud, not only in the state: the circle stopping on its own says nothing about
        // why, and there is nothing else on the screen to read.
        appContext.toast(AYMR.strings.stream_not_answering)
    }

    /**
     * Asks the disk how much of the partial file is there, without waiting for the answer: the tick
     * carries on with the number the last read left, which is what the stall check compares anyway.
     */
    private fun refreshPartialBytes(episodeId: Long): Long {
        if (!partialStatRunning) {
            partialStatRunning = true
            io.launch {
                partialBytes = runCatching {
                    PartialStreamServer.downloadedBytes(appContext, episodeId)
                }.getOrDefault(-1L)
                partialStatRunning = false
            }
        }
        return partialBytes
    }

    /** How long an item may stand still before it is nudged, then given up on. */
    private fun stallLimit(fromPhone: Boolean): Long = if (fromPhone) STALL_MS else STALL_MS * 2

    /** The item, opened again from the address the source gave, at the second it stopped at. */
    private fun openFromTheStream(online: String) {
        val position = player.currentPosition
        currentUri = online
        lastMoveAt = SystemClock.elapsedRealtime()
        lastMovePosition = -1L
        lastPartialBytes = -1L
        stallHandled = false
        // Through the same builder the other opens use: the subtitle files and the separate sound
        // stream he added belong to this item and used to be dropped by the fallback, so they
        // disappeared halfway through the episode.
        player.setMediaSource(sourceWithStreams(online))
        player.prepare()
        internalSeek(position)
        player.playWhenReady = true
    }

    /** The episode in one of this server's addresses: `/p/<id>` or `/h/<id>.m3u8`. */
    private fun episodeIdOf(uri: String): Long =
        uri.substringAfterLast('/').substringBefore('?').substringBefore('.').toLongOrNull() ?: -1L

    /**
     * How far ahead of the playhead the player loads, from the user's setting.
     *
     * Media3 loads until its buffer reaches this much and then stops loading, so this is the ceiling
     * and not a promise: how much of it actually arrives depends on the server and the connection,
     * and a slow stream fills it slower. It never loads further ahead than this.
     *
     * ExoPlayer takes its load control when it is built and offers no way to swap it afterwards, so
     * this is read once here: a new value applies the next time the player is opened.
     */
    private fun buildLoadControl(): DefaultLoadControl {
        val minutes = playerPreferences.preBufferMinutes().get()
            .coerceIn(MIN_PRE_BUFFER_MINUTES, MAX_PRE_BUFFER_MINUTES)
        return DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                MIN_BUFFER_MS,
                minutes * 60_000,
                BUFFER_FOR_PLAYBACK_MS,
                BUFFER_AFTER_REBUFFER_MS,
            )
            // Without this the byte-size target would cut the window short before the minutes are
            // reached, and the setting would silently do nothing on high-bitrate streams.
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
    }

    /**
     * Whether this engine has a reader for [uri]. Everything else is handed to the HTTP reader,
     * which cannot open it, so it is refused rather than left buffering: that covers the "fd://"
     * handle libmpv uses for a file on this phone, which is not a scheme ExoPlayer knows.
     */
    private fun canOpen(uri: String): Boolean {
        if (uri.isBlank()) return false
        val scheme = runCatching { Uri.parse(uri).scheme }.getOrNull()
        return scheme.isNullOrEmpty() || scheme in OPENABLE_SCHEMES
    }

    /**
     * The source for one item: network streams are read through the session buffer, so the part
     * already loaded is still there the next time; anything already on the phone is read as it is,
     * because copying a local file into a cache would only double it.
     */

    /** What this item is, so its bytes are found again under the same name next time. */
    @Volatile
    private var itemKey: String = ""

    /**
     * The item's name and its address, published as one value.
     *
     * The cache key is built from both, on the loading thread, while the next episode is being set
     * up on the main thread. As two fields they could be read half-and-half, and a key built from
     * one episode's name and another's address puts the wrong bytes in the buffer.
     */
    @Volatile
    private var itemSnapshot: Pair<String, String>? = null

    /** Links this player has been told answer with a playlist, so they are never kept. */
    private val playlists = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * What each of those playlists is, when the source said.
     *
     * The address is not evidence: an extension-less HLS link ends in nothing, and the factory that
     * reads the manifest has to be chosen from something. The source's own answer is that something.
     */
    private val manifestTypes = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Records that [uri] answers with a playlist, so it is played from the network from now on. */
    override fun markPlaylist(uri: String, mimeType: String?) {
        val key = PlayerBufferCache.keyOf(uri)
        playlists.add(key)
        val declared = mimeType?.takeIf { it.isNotBlank() }
        if (declared != null) {
            manifestTypes[key] = declared
        } else {
            // A link that declares nothing forgets what the last one under this key declared, and
            // is not held to being a playlist either. The key drops the query, so one provider's
            // manifest episode and its plain next episode can share it: the stored type sent the
            // plain one to the HLS factory, where it never opened, and the remembered playlist kept
            // it out of the buffer for good, so the cache setting did nothing for it. A link that
            // still is a manifest is marked again the next time it is opened.
            manifestTypes.remove(key)
            playlists.remove(key)
        }
    }

    /** The same, the other way: this link is a file, whatever its key was before. */
    override fun markFile(uri: String) {
        val key = PlayerBufferCache.keyOf(uri)
        playlists.remove(key)
        manifestTypes.remove(key)
    }

    /** The item for [uri], carrying the type the source gave when it gave one. */
    private fun mediaItemFor(uri: String): MediaItem {
        val type = manifestTypes[PlayerBufferCache.keyOf(uri)] ?: return MediaItem.fromUri(uri)
        return MediaItem.Builder().setUri(uri).setMimeType(type).build()
    }

    private fun mediaSourceFactoryFor(uri: String): MediaSource.Factory {
        val ready = buffer
        val cached = ready?.cached
        val isNetwork = uri.startsWith("http://") || uri.startsWith("https://")
        if (cached == null || !isNetwork) {
            return plainMediaSourceFactory
        }
        val path = uri.substringBefore('?').substringBefore('#').lowercase()
        val hls = ready?.hls
        val key = PlayerBufferCache.keyOf(uri)
        val known = key in playlists
        val manifest = known || path.endsWith(".m3u8") || path.endsWith(".mpd")
        if (manifest) {
            logcat(LogPriority.INFO) { "player buffer: network, a manifest is never kept: $path" }
            // The type the source gave decides, then the address: an extension-less HLS link is
            // still HLS, and the plain factory read its "#EXTM3U" body as a progressive file and
            // failed to open it. Anything else (DASH) is left to the plain factory, which picks the
            // source from the item's mime type.
            val typed = manifestTypes[key]
            val isHls = typed?.contains("mpegurl", ignoreCase = true) == true ||
                (typed == null && path.endsWith(".m3u8"))
            return if (hls != null && isHls) hls else plainMediaSourceFactory
        }
        // Everything else is a file, and a file is kept - including one whose link names no file at
        // all. Requiring an extension here is what kept whole sources out of the buffer: a link
        // like /stream/abc123 was played from the network every time, so an episode opened twice
        // was downloaded twice and the setting did nothing.
        logcat(LogPriority.INFO) {
            "player buffer: cache ${PlayerBufferCache.keyOf(uri)}"
        }
        return cached
    }

    /**
     * The picture and a sound stream of its own as one timeline.
     *
     * Media3 cannot play an audio file beside a video item: the two become one source, read as a
     * single period that carries the video's picture and that stream's sound. Both are made from
     * the same data source factory, which is what hands the extension's headers to the sound too.
     */
    private fun mergedSource(videoUri: String, audioUri: String): MediaSource {
        val video = mediaSourceFactoryFor(videoUri).createMediaSource(mediaItemFor(videoUri))
        val audio = mediaSourceFactoryFor(audioUri).createMediaSource(mediaItemFor(audioUri))
        return MergingMediaSource(video, audio)
    }

    override fun setMedia(
        uri: String,
        headers: Map<String, String>,
        startPositionMs: Long,
        autoPlay: Boolean,
        audioUri: String?,
        cacheKey: String?,
        subtitles: List<SubtitleSource>,
    ) {
        onPlayerThread {
            // A uri this engine has no reader for would sit in buffering for ever with nothing on
            // screen and no error to show. Refusing it here turns that into a failure the player can
            // report, which also clears the loading circle.
            if (!canOpen(uri)) {
                handler.removeCallbacks(ticker)
                player.stop()
                // The same failure a stream that will not open is, so it says the same thing. It
                // used to put an English sentence in the state, which nothing on this screen reads,
                // and the circle sat over a black frame with no words on it at all.
                val message = appContext.stringResource(AYMR.strings.stream_will_not_open)
                _state.update {
                    it.copy(isReady = false, isBuffering = false, errorMessage = message)
                }
                appContext.toast(AYMR.strings.stream_will_not_open)
                // The subtitles that were waiting for an item were waiting for THIS one: left in
                // place they would be attached to the next item that opens, which is not the episode
                // they were found for.
                pendingSubtitles.clear()
                return@onPlayerThread
            }

            // A new video is a new session, so the error of the last one no longer applies.
            _state.update { it.copy(errorMessage = null) }
            // A new video is a new chance for the controls: one bad episode must not disable them
            // for the rest of the session.
            pictureEffectsFailed = false
            pictureRetried = false

            httpDataSourceFactory.setDefaultRequestProperties(headers)
            currentUri = uri
            // A new item, whatever it is: the screens that do one-off work per episode see this
            // change and do it again for the next one.
            itemGeneration += 1L
            // A new item is a new session: the sound stream and the subtitle files of the last one
            // are not its own.
            currentAudioUri = audioUri
            // The item's own sound stream is not one he picked, so the last picked name does not
            // belong to it.
            currentAudioLabel = null
            externalSubtitles.clear()
            externalSubtitles += pendingSubtitles
            pendingSubtitles.clear()
            // The subtitles the episode brought with it, added the way a hand-picked file is. libmpv
            // is given these by setupTracks, and this branch had nothing for them: on the default
            // engine an episode whose source offers subtitles played with none, and the sheet listed
            // only «Off». No DEFAULT flag on these - which one is drawn is the preferred-language
            // pick's decision, not the extension's.
            subtitles.forEach { subtitle ->
                if (externalSubtitles.none { it.uri.toString() == subtitle.uri && it.label == subtitle.label }) {
                    externalSubtitles += MediaItem.SubtitleConfiguration.Builder(Uri.parse(subtitle.uri))
                        .setMimeType(
                            SubtitleMime.of(subtitle.label)
                                ?: SubtitleMime.of(subtitle.uri.substringBefore('?').substringBefore('#'))
                                ?: MimeTypes.APPLICATION_SUBRIP,
                        )
                        .setLabel(subtitle.label)
                        .build()
                }
            }
            // The last episode's lines are not this one's: with a delay set, the overlay drew them
            // over the first seconds of the new episode.
            cueHistory.clear()
            lastRenderedCueAt = -1L
            // A sound stream that came with this item is the one to hear, not whatever the player
            // picks on its own.
            selectExternalAudio = audioUri != null
            partialBytes = -1L
            partialStatRunning = false
            // The item's own key, or the other role's when only that has bytes here: an episode
            // served from the phone one time and from the source the next still finds its buffer.
            itemKey = PlayerBufferCache.resolve(cacheKey.orEmpty())
            // Published in one write, before anything can ask for a key for this item.
            itemSnapshot = itemKey to uri
            lastMoveAt = SystemClock.elapsedRealtime()
            lastMovePosition = -1L
            lastPartialBytes = -1L
            stallHandled = false
            // Built through the same function the rebuilds use, so the sound stream that came with
            // the item is merged in, and a subtitle that arrived before the video - the Arabic one,
            // and the .ar.srt beside a downloaded episode - is attached here instead of being held
            // for ever.
            player.setMediaSource(sourceWithStreams(uri))
            player.prepare()
            if (startPositionMs > 0L) player.seekTo(startPositionMs)
            player.playWhenReady = autoPlay
            handler.removeCallbacks(ticker)
            handler.postDelayed(ticker, TICK_MS)
            refreshState()
        }
    }

    override fun play() {
        onPlayerThread { player.play() }
    }

    override fun pause() {
        onPlayerThread { player.pause() }
    }

    override fun togglePlayPause() {
        onPlayerThread { if (player.isPlaying) player.pause() else player.play() }
    }

    override fun seekTo(positionMs: Long, exact: Boolean) {
        onPlayerThread {
            // The setting decides this per seek: keyframe by default, exact only when he asks.
            player.setSeekParameters(if (exact) SeekParameters.EXACT else SeekParameters.CLOSEST_SYNC)
            player.seekTo(positionMs.coerceAtLeast(0L))
            refreshState()
        }
    }

    override fun seekBy(offsetMs: Long, exact: Boolean) {
        onPlayerThread { seekTo(player.currentPosition + offsetMs, exact) }
    }

    override fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.25f, 4f)
        // Pitch correction keeps the voice at its natural pitch; without it the audio is resampled
        // with the speed, like a tape machine.
        val pitch = if (pitchCorrection) 1f else clamped
        onPlayerThread {
            player.playbackParameters = PlaybackParameters(clamped, pitch)
            refreshState()
        }
    }

    override fun setPitchCorrection(enabled: Boolean) {
        pitchCorrection = enabled
        onPlayerThread { setPlaybackSpeed(player.playbackParameters.speed) }
    }

    /** Applies the user's subtitle colours, edge style and size to the player's caption view. */
    fun applySubtitleStyle(style: CaptionStyleCompat, fontScale: Float) {
        val size = captionFraction(fontScale)
        onPlayerThread {
            playerView.subtitleView?.let { view ->
                view.setStyle(style)
                view.setFractionalTextSize(size)
            }
            subtitleOverlay.setStyle(style)
            subtitleOverlay.setFractionalTextSize(size)
        }
    }

    override fun setVolume(volume: Float) {
        val level = volume.coerceIn(0f, 1f)
        onPlayerThread { player.volume = level }
        // What was set is published here; nothing else is re-read. refreshState reads the track
        // lists, the video size and format, the audio format and the decoder counters, and a slider
        // drag calls this many times a second - each write recomposed every control that collects
        // the state. The poller reports anything else that changed.
        _state.update { it.copy(volume = level) }
    }

    override fun selectAudioTrack(trackId: String?) {
        onPlayerThread {
            if (trackId == null) {
                player.trackSelectionParameters = player.trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                    .build()
            } else {
                player.trackSelectionParameters = player.trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                    .build()
                selectTrack(C.TRACK_TYPE_AUDIO, trackId)
            }
            refreshState()
        }
    }

    override fun selectSubtitleTrack(trackId: String?) {
        onPlayerThread {
            if (trackId == null) {
                player.trackSelectionParameters = player.trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
            } else {
                player.trackSelectionParameters = player.trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .build()
                selectTrack(C.TRACK_TYPE_TEXT, trackId)
            }
            refreshState()
        }
    }

    private fun selectTrack(trackType: Int, trackId: String) {
        // Every group of this type, not only the first one: a second sound track of the same kind -
        // a commentary, a second language - is a group of its own, and it could never be picked.
        player.currentTracks.groups
            .filter { it.type == trackType }
            .forEach { group ->
                val index = (0 until group.length).firstOrNull { i -> trackKey(group, i) == trackId }
                if (index != null) {
                    player.trackSelectionParameters = player.trackSelectionParameters
                        .buildUpon()
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
                        .build()
                    return
                }
            }
    }

    /**
     * A subtitle file is attached to what is playing as a subtitle track of the item.
     *
     * It used to be added as another media item, which put the file in the playlist as if it were a
     * second video: the picture did not change, no subtitle track appeared, and the file was still
     * waiting to be played when the episode ended. The item is rebuilt with the file beside the
     * picture instead, which is how Media3 takes a subtitle that was not in the file.
     */
    override fun addExternalSubtitle(uri: String, label: String, mimeType: String?) {
        onPlayerThread {
            if (!canOpen(uri)) return@onPlayerThread
            val config = MediaItem.SubtitleConfiguration.Builder(Uri.parse(uri))
                // The name he picked it under, then the address, and SubRip when neither says.
                .setMimeType(
                    mimeType
                        ?: SubtitleMime.of(label)
                        ?: SubtitleMime.of(uri.substringBefore('?').substringBefore('#'))
                        ?: MimeTypes.APPLICATION_SUBRIP,
                )
                .setLabel(label)
                // Added on purpose, so it is the one drawn without another trip to the track menu.
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
            if (currentUri == null) {
                // Nothing is loaded yet: it is kept for the item that opens next.
                pendingSubtitles += config
                return@onPlayerThread
            }
            // The same file is not added twice: the view model puts the episode's own files back on
            // every new item, and the one that arrived before the item is already here.
            if ((externalSubtitles + pendingSubtitles).any { it.uri.toString() == uri && it.label == label }) {
                return@onPlayerThread
            }
            externalSubtitles += config
            // A subtitle file added after the embedded ones were turned off was listed and never
            // drawn: selecting a track re-enables the text type, and adding a file is not a
            // selection. It is turned back on with the file that is about to be opened.
            player.trackSelectionParameters = player.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .build()
            scheduleReopen()
        }
    }

    /**
     * Rebuilds what is playing with the sound stream and the subtitle files added so far, and puts
     * the clock back where it was.
     */
    private fun reopenWithStreams() {
        val videoUri = currentUri ?: return
        val position = player.currentPosition
        val playing = player.playWhenReady
        player.setMediaSource(sourceWithStreams(videoUri))
        player.prepare()
        internalSeek(position)
        player.playWhenReady = playing
        refreshState()
    }

    /** The picture, its sound stream when it has one, and every subtitle file added by hand. */
    private fun sourceWithStreams(videoUri: String): MediaSource {
        val audio = currentAudioUri
        val base = if (audio != null && canOpen(audio)) {
            mergedSource(videoUri, audio)
        } else {
            mediaSourceFactoryFor(videoUri).createMediaSource(mediaItemFor(videoUri))
        }
        if (externalSubtitles.isEmpty()) return base
        val subtitles = externalSubtitles.map { config ->
            SingleSampleMediaSource.Factory(upstreamDataSourceFactory)
                // A subtitle file that will not load is the episode without subtitles, not a
                // failure of the episode.
                .setTreatLoadErrorsAsEndOfStream(true)
                .createMediaSource(config, C.TIME_UNSET)
        }
        return MergingMediaSource(base, *subtitles.toTypedArray())
    }

    /**
     * Sound added to what is already playing.
     *
     * An extra media item would only put the sound after the episode, silent and out of place, so
     * the item is replaced by the picture and the sound as one timeline instead. The clock is put
     * back where it was, which is what keeps the episode running from the second it was at.
     */
    override fun addExternalAudio(uri: String, label: String) {
        onPlayerThread {
            if (currentUri == null || !canOpen(uri)) return@onPlayerThread
            currentAudioUri = uri
            currentAudioLabel = label
            selectExternalAudio = true
            scheduleReopen()
        }
    }

    /**
     * One rebuild for a burst of files.
     *
     * Adding a subtitle or a sound file rebuilds the item, and a rebuild is a full re-buffer: a
     * picture with a subtitle and a dub of its own was three of them, one after the other. The
     * rebuild waits a moment so a second file joins the first and only one happens.
     */
    private fun scheduleReopen() {
        handler.removeCallbacks(reopenRunnable)
        handler.postDelayed(reopenRunnable, REOPEN_COALESCE_MS)
    }

    private val reopenRunnable = Runnable { reopenWithStreams() }

    /**
     * Media3 has no subtitle timing offset of its own, so the delay is applied by drawing the cues
     * on [subtitleOverlay] at their shifted time and hiding the player's own caption view. With no
     * delay the player's own caption view is used and the overlay stays out of the way.
     */
    override fun setSubtitleDelay(delayMs: Long) {
        // The ceiling is the cue history, not the panel: past it there is nothing kept to draw, and
        // the subtitles simply disappeared with no word about why.
        subtitleDelayMs = delayMs.coerceIn(0L, MAX_SUBTITLE_DELAY_MS)
        // A new delay is a new line for the same moment, so the next draw is not skipped.
        lastRenderedCueAt = -1L
        onPlayerThread {
            val builtIn = playerView.subtitleView
            if (subtitleDelayMs == 0L) {
                builtIn?.visibility = View.VISIBLE
                subtitleOverlay.setCues(null)
                subtitleOverlay.visibility = View.INVISIBLE
            } else {
                builtIn?.visibility = View.INVISIBLE
                subtitleOverlay.visibility = View.VISIBLE
                renderDelayedCues()
            }
        }
    }

    /** Records a cue group so the delay can show it again at its shifted time. */
    private fun rememberCues(cueGroup: CueGroup) {
        cueHistory.addLast(cueGroup.presentationTimeUs / 1000L to cueGroup.cues)
        val cutoff = player.currentPosition - CUE_HISTORY_MS
        while (cueHistory.isNotEmpty() && cueHistory.first().first < cutoff) {
            cueHistory.removeFirst()
        }
    }

    /** Shows the cues that belong at the current position once the delay is taken into account. */
    private fun renderDelayedCues() {
        // The player's own caption view is hidden again in case PlayerView brings it back.
        playerView.subtitleView?.visibility = View.INVISIBLE
        val target = player.currentPosition - subtitleDelayMs
        // The same moment drawn again is the same line: the overlay is only touched when the
        // position actually moves, which is what keeps a paused player quiet.
        if (target == lastRenderedCueAt) return
        lastRenderedCueAt = target
        val group = cueHistory.lastOrNull { it.first <= target }
        // A moment with no cue of its own clears the line. Returning here left the last line of
        // dialogue on the screen through every silent stretch after it.
        subtitleOverlay.setCues(group?.second?.takeIf { it.isNotEmpty() })
    }

    override fun setSubtitleScale(scale: Float) {
        // The same clamp as the style applied when the engine is built. Without it a size above the
        // old ceiling of 3 looked applied while the player was open and shrank back on the next
        // episode or engine switch.
        val size = captionFraction(scale)
        onPlayerThread {
            playerView.subtitleView?.setFractionalTextSize(size)
            subtitleOverlay.setFractionalTextSize(size)
        }
    }

    /**
     * The mode he picked, kept so it can be put back when the view resets itself.
     *
     * A ratio is a property of the frame the picture sits in, and the frame is handed the video's own
     * ratio every time that ratio changes - a new episode, a quality switch, a surface rebuilt on the
     * way back from the background. Without this the mode survived only until the next video size.
     */
    @Volatile
    private var aspectMode: PlayerEngine.AspectRatioMode? = null

    override fun setAspectRatio(mode: PlayerEngine.AspectRatioMode) {
        aspectMode = mode
        onPlayerThread { applyAspectToView(mode) }
    }

    private fun applyAspectToView(mode: PlayerEngine.AspectRatioMode) {
        playerView.resizeMode = when (mode) {
            PlayerEngine.AspectRatioMode.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            PlayerEngine.AspectRatioMode.STRETCH -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            PlayerEngine.AspectRatioMode.CROP -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            // A ratio is a ratio, not a side to fix: the frame is told the shape and the
            // picture is fitted inside it. Fixing the width or the height only pinned one side
            // of the box and left the other to the video, so neither mode produced a ratio.
            PlayerEngine.AspectRatioMode.RATIO_16_9,
            PlayerEngine.AspectRatioMode.RATIO_4_3,
            PlayerEngine.AspectRatioMode.RATIO_9_16,
            PlayerEngine.AspectRatioMode.RATIO_1_1,
            -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        // The frame's ratio is what the picture is fitted inside. Zero is not «the video's own
        // ratio»: AspectRatioFrameLayout skips its own measurement when the ratio is not positive, the
        // surface inside it fills the view, and the picture is scaled into the view - so FIT stretched
        // and CROP filled instead of cropping. FIT and CROP are given the player's own ratio here.
        val ratio = when (mode) {
            PlayerEngine.AspectRatioMode.RATIO_16_9 -> 16f / 9f
            PlayerEngine.AspectRatioMode.RATIO_4_3 -> 4f / 3f
            PlayerEngine.AspectRatioMode.RATIO_9_16 -> 9f / 16f
            PlayerEngine.AspectRatioMode.RATIO_1_1 -> 1f / 1f
            // STRETCH fills the view whatever the ratio says, so the video's own is the harmless
            // answer for it as well.
            else -> videoAspectRatio()
        }
        // A mode that follows the video's own shape has nothing to say while that shape is unknown -
        // between two episodes the renderer dispatches VideoSize.UNKNOWN, and a surface rebuilt before
        // the first frame arrives is the same case. The frame keeps the last real ratio rather than
        // being handed a zero that would stretch the picture until the next size arrives.
        if (ratio <= 0f) return
        playerView.videoSurfaceView?.parent
            ?.let { it as? AspectRatioFrameLayout }
            ?.setAspectRatio(ratio)
    }

    /** The picture's own shape, or zero while the player has not reported one yet. */
    private fun videoAspectRatio(): Float {
        val size = player.videoSize
        if (size.height <= 0) return 0f
        return size.width * size.pixelWidthHeightRatio / size.height
    }

    override fun setScreenOrientationLock(orientation: PlayerEngine.ScreenOrientation) = Unit

    /**
     * Captures what the player is showing right now (video plus whatever subtitles are drawn on the
     * view) into [target] as a PNG.
     *
     * Must be called from a background thread: it waits for the copy to finish, and the copy is
     * delivered on the main thread, so calling it on the main thread blocks the delivery it waits
     * for and always times out.
     */
    fun captureFrame(target: File, includeSubtitles: Boolean = true): Boolean {
        // The picture is the size of the video surface, not of the player view: with a fixed ratio
        // chosen the surface is smaller than the view it sits in, and a copy sized to the view would
        // carry the empty bars around it.
        val surfaceView = playerView.videoSurfaceView as? SurfaceView ?: return false
        val width = surfaceView.width
        val height = surfaceView.height
        if (width <= 0 || height <= 0) return false

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val latch = CountDownLatch(1)
        var copied = false

        val listener = PixelCopy.OnPixelCopyFinishedListener { result ->
            if (result == PixelCopy.SUCCESS) {
                // The subtitle view is drawn over the copied picture, on the main thread, where a
                // view may be drawn at all: the picture plus the line, and nothing of the app's own
                // screens. A copy of the whole window would have brought the sheet he took the shot
                // from, its dark scrim and its buttons with it.
                if (includeSubtitles) drawSubtitlesOn(bitmap, surfaceView)
                copied = true
            }
            latch.countDown()
        }
        PixelCopy.request(surfaceView, bitmap, listener, Handler(Looper.getMainLooper()))

        latch.await(3, TimeUnit.SECONDS)
        if (!copied) return false

        // The PNG is compressed and written here, on the thread that was waiting: it was done in
        // the copy's own callback before, which is the main thread.
        return runCatching {
            target.outputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            true
        }.getOrDefault(false)
    }

    /**
     * Draws the subtitles that are on the screen onto [target].
     *
     * Two views can be holding them: the player's own caption view when there is no delay, and the
     * overlay this engine keeps when there is one. Whichever is visible is the one drawn, at the
     * place it sits over the picture - measured against the video surface, because the caption view
     * fills the player view while the picture may be smaller than it.
     */
    private fun drawSubtitlesOn(target: Bitmap, surfaceView: SurfaceView) {
        val view = subtitleOverlay.takeIf { it.visibility == View.VISIBLE }
            ?: playerView.subtitleView?.takeIf { it.visibility == View.VISIBLE }
            ?: return
        if (view.width <= 0 || view.height <= 0) return
        // The caption view fills the player view and draws at the bottom of it, while the picture
        // can be a smaller box centred inside it - that is what a fixed ratio does. So the line is
        // placed against the picture's own box: centred on it horizontally, sitting on its bottom
        // edge vertically. Matching left edges shifted the text right by half the width the picture
        // gives up, which could carry it off the bitmap, and matching top edges put it below the
        // picture and outside the shot.
        val caption = IntArray(2)
        val picture = IntArray(2)
        view.getLocationInWindow(caption)
        surfaceView.getLocationInWindow(picture)
        val dx = (picture[0] + surfaceView.width / 2) - (caption[0] + view.width / 2)
        val dy = (picture[1] + surfaceView.height) - (caption[1] + view.height)
        val canvas = Canvas(target)
        canvas.save()
        canvas.translate(dx.toFloat(), dy.toFloat())
        view.draw(canvas)
        canvas.restore()
    }

    /**
     * Whether the picture controls are on the pipeline right now, and whether they have already
     * failed on this device.
     *
     * Once they have failed they stay off for the session: the controls then do nothing rather than
     * take a second video down with them.
     */
    private var pictureEffectsOn = false
    private var pictureEffectsFailed = false

    /** Whether this item has already been opened again without the controls, so it happens once. */
    private var pictureRetried = false

    /**
     * Whether the video track *playing now* is HDR, where the colour controls are refused.
     *
     * The selected track, not the first of its group: a ladder can hold both, and index 0 is not
     * what is on screen. And it is asked when the tracks of the item are known, not while the item
     * is being opened, when this still answers for the previous one.
     */
    fun isHdrContent(): Boolean = runCatching {
        val tracks = player.currentTracks
        tracks.groups
            .filter { it.type == C.TRACK_TYPE_VIDEO && it.isSelected }
            .any { group ->
                (0 until group.length).any { index ->
                    if (!group.isTrackSelected(index)) return@any false
                    val transfer = group.getTrackFormat(index).colorInfo?.colorTransfer
                    transfer == C.COLOR_TRANSFER_ST2084 || transfer == C.COLOR_TRANSFER_HLG
                }
            }
    }.getOrDefault(false)

    /** Whether the picture controls can be used on what is playing: not HDR, and not failed here. */
    fun pictureControlsAvailable(): Boolean = !pictureEffectsFailed && !isHdrContent()

    /** Whether they have already failed on this device, which the panel says in its own words. */
    fun pictureControlsFailed(): Boolean = pictureEffectsFailed

    /**
     * Puts the picture controls on the pipeline, or takes them off.
     *
     * Nothing is attached while all three are neutral. On a player that has never carried an effect
     * that means the video plays from the decoder exactly as it does without this feature. Once one
     * has been attached, though, the renderer keeps its frame processor for the rest of that
     * player's life: detaching leaves an empty list and the video is still rendered through GL. It
     * plays and it looks the same, and it is not the direct path - restoring that would mean
     * building the player again mid-session, which is the risk that was ruled out.
     *
     * HDR is left alone: the colour effects refuse it, and attaching them would fail the video
     * rather than change it, so the controls are shown as unavailable there instead.
     */
    fun applyPictureControls() {
        if (pictureEffectsFailed) {
            detachPictureControls()
            return
        }
        val brightness = playerPreferences.pictureBrightness().get()
        val contrast = playerPreferences.pictureContrast().get()
        val saturation = playerPreferences.pictureSaturation().get()
        if ((brightness == 0 && contrast == 0 && saturation == 0) || isHdrContent()) {
            detachPictureControls()
            return
        }
        // The constructors validate their argument and throw outside their range, so a corrupt or
        // restored preference lands in the same guard as a pipeline that will not start.
        runCatching {
            val effects = buildList<androidx.media3.common.Effect> {
                if (brightness != 0) add(androidx.media3.effect.Brightness(brightness / 100f))
                if (contrast != 0) add(androidx.media3.effect.Contrast(contrast / 100f))
                if (saturation != 0) {
                    add(androidx.media3.effect.HslAdjustment.Builder().adjustSaturation(saturation.toFloat()).build())
                }
            }
            player.setVideoEffects(effects)
        }
            .onSuccess { pictureEffectsOn = true }
            .onFailure { error ->
                // The pipeline could not be set up: the video goes on without the controls rather
                // than failing, and they stay off for the rest of the session.
                pictureEffectsFailed = true
                logcat(LogPriority.WARN, error) { "picture controls: could not be applied" }
                detachPictureControls()
                appContext.toast(AYMR.strings.picture_controls_unavailable)
            }
    }

    /** Takes the effects off the pipeline, if they were ever put on it. */
    private fun detachPictureControls() {
        if (!pictureEffectsOn) return
        runCatching { player.setVideoEffects(emptyList()) }
        pictureEffectsOn = false
    }

    override fun release() {
        handler.removeCallbacks(ticker)
        handler.removeCallbacks(reopenRunnable)
        onPlayerThread {
            // Set here, on the player's own thread: anything posted after this point is dropped by
            // onPlayerThread instead of running against a released player.
            released = true
            playerView.player = null
            player.release()
        }
        // The buffer build and the partial file's size are this engine's own work, and nothing of
        // it belongs to the next engine.
        io.cancel()
    }

    private fun refreshState() {
        val tracks = player.currentTracks
        _state.update { previous ->
            previous.copy(
                // Ready is the state the player can play from, not "anything but idle": a preparing
                // or buffering item is not ready yet, and its duration is not known.
                isReady = player.playbackState == Player.STATE_READY,
                itemGeneration = itemGeneration,
                isPlaying = player.isPlaying,
                isBuffering = player.playbackState == Player.STATE_BUFFERING &&
                    previous.errorMessage == null,
                hasEnded = player.playbackState == Player.STATE_ENDED,
                positionMs = player.currentPosition.coerceAtLeast(0L),
                durationMs = player.duration.coerceAtLeast(0L),
                bufferedMs = player.bufferedPosition.coerceAtLeast(0L),
                playbackSpeed = player.playbackParameters.speed,
                volume = player.volume,
                audioTracks = tracks.toEngineTracks(C.TRACK_TYPE_AUDIO),
                subtitleTracks = tracks.toEngineTracks(C.TRACK_TYPE_TEXT),
                videoWidth = player.videoSize.width,
                videoHeight = player.videoSize.height,
                stats = currentStats(),
            )
        }
        pickAddedAudioIfWaiting()
    }

    /**
     * A sound stream added beside the picture is its own group, after the picture's own sound, and
     * the player does not choose it on its own: the picture's track stayed the one heard. Once the
     * merged item has both, the one he added is the one selected. The flag is cleared first so the
     * selection it triggers does not come back through here.
     */
    private fun pickAddedAudioIfWaiting() {
        if (!selectExternalAudio) return
        val audioGroups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        if (audioGroups.size < 2) return
        selectExternalAudio = false
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setOverrideForType(TrackSelectionOverride(audioGroups.last().mediaTrackGroup, 0))
            .build()
    }

    /**
     * A seek this engine issues itself: the default keyframe precision, whatever the last seek he
     * made asked for. The exactness is a player property, so leaving it on EXACT made every later
     * internal seek - a stall nudge, a rebuild - decode forward from a keyframe.
     */
    private fun internalSeek(positionMs: Long) {
        if (positionMs <= 0L) return
        player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
        player.seekTo(positionMs)
    }

    /** What Media3 can report about the streams it is playing right now. */
    private fun currentStats(): EngineStats {
        val video = player.videoFormat
        val audio = player.audioFormat
        return EngineStats(
            containerMimeType = video?.containerMimeType ?: audio?.containerMimeType,
            videoCodec = video?.let { it.codecs ?: it.sampleMimeType },
            audioCodec = audio?.let { it.codecs ?: it.sampleMimeType },
            frameRate = video?.frameRate ?: 0f,
            videoBitrate = video?.bitrate ?: 0,
            audioBitrate = audio?.bitrate ?: 0,
            droppedFrames = player.videoDecoderCounters?.droppedBufferCount ?: 0,
        )
    }

    private fun Tracks.toEngineTracks(type: Int): List<EngineTrack> {
        // Numbered across every group of this type, not within each one. Two groups each started at
        // "Track 1", so the list showed the same name twice, and putting a chosen track back by name
        // gave up on the duplicate instead of choosing it. The name is translated as well: it is
        // read by him, not by the engine.
        var number = 0
        val ofType = groups.filter { it.type == type }
        // The added sound is its own group, at the end, and the container names it nothing worth
        // reading: the name he picked it under is the one the sheet shows and the one a restore
        // looks for.
        val addedAudioGroup = if (type == C.TRACK_TYPE_AUDIO && currentAudioUri != null) {
            ofType.lastOrNull()
        } else {
            null
        }
        return ofType
            .flatMap { group ->
                (0 until group.length).map { index ->
                    val format = group.mediaTrackGroup.getFormat(index)
                    number += 1
                    EngineTrack(
                        id = trackKey(group, index),
                        label = currentAudioLabel.takeIf { group === addedAudioGroup }
                            ?: format.label ?: format.language ?: appContext.stringResource(
                            AYMR.strings.player_track_fallback_label,
                            number,
                        ),
                        language = format.language,
                        isSelected = group.isTrackSelected(index),
                    )
                }
            }
    }

    /** The caption size fraction for a scale, clamped to the range the slider offers. */
    private fun captionFraction(scale: Float): Float =
        0.053f * scale.coerceIn(MIN_SUBTITLE_SCALE, MAX_SUBTITLE_SCALE)

    private fun trackKey(group: Tracks.Group, index: Int): String =
        "${group.mediaTrackGroup.id}:$index"

    private companion object {
        /** The range of subtitle sizes the panel offers, applied the same wherever a size is set. */
        const val MIN_SUBTITLE_SCALE = 0.3f
        const val MAX_SUBTITLE_SCALE = 5f

        /** How long a burst of added files waits so they share one rebuild. */
        const val REOPEN_COALESCE_MS = 400L

        /** How often the engine state is refreshed for the seek bar and the statistics panel. */
        const val TICK_MS = 250L

        /** How long a stream may stand still before it is treated as failed rather than loading. */
        const val STALL_MS = 20_000L

        /** How far back cue groups are kept: a little past the delay the panel allows. */
        const val CUE_HISTORY_MS = MAX_SUBTITLE_DELAY_MS + 5_000L

        /** How much has to be buffered before playback starts, and before it resumes after a stall. */
        const val MIN_BUFFER_MS = 50_000

        /** How much is kept ready so playback carries on without a stall. */
        const val BUFFER_FOR_PLAYBACK_MS = 2_500
        const val BUFFER_AFTER_REBUFFER_MS = 5_000

        /** The range the pre-buffer setting offers, in minutes. */
        const val MIN_PRE_BUFFER_MINUTES = 2
        const val MAX_PRE_BUFFER_MINUTES = 10

        /**
         * The schemes ExoPlayer's own data source knows how to read. A link with any other scheme is
         * handed to the HTTP reader, which cannot open it.
         */
        val OPENABLE_SCHEMES = setOf(
            "file",
            "content",
            "http",
            "https",
            "asset",
            "data",
            "rtmp",
            "udp",
            "rawresource",
            "android.resource",
        )
    }
}
