package eu.kanade.tachiyomi.ui.player.cast

import android.app.Application
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.core.net.toUri
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadOptions
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.MediaTrack
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.images.WebImage
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.entries.anime.interactor.CompleteEpisodeWatching
import eu.kanade.domain.items.episode.interactor.SetSeenStatus
import eu.kanade.domain.track.anime.interactor.TrackEpisode
import eu.kanade.presentation.util.formatEpisodeNumber
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.subtitle.SubtitleText
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.ui.player.EpisodeResume
import eu.kanade.tachiyomi.ui.player.cast.dlna.CastStreams
import eu.kanade.tachiyomi.ui.player.cast.dlna.CastSubtitleSource
import eu.kanade.tachiyomi.ui.player.cast.dlna.DlnaAudioGain
import eu.kanade.tachiyomi.ui.player.cast.dlna.DlnaDevice
import eu.kanade.tachiyomi.ui.player.cast.dlna.DlnaDiscovery
import eu.kanade.tachiyomi.ui.player.cast.dlna.DlnaRelay
import eu.kanade.tachiyomi.ui.player.cast.dlna.DlnaSession
import eu.kanade.tachiyomi.ui.player.cast.dlna.DlnaTransport
import eu.kanade.tachiyomi.ui.player.cast.dlna.DlnaVolumeSupport
import eu.kanade.tachiyomi.ui.player.cast.dlna.lanAddressOf
import eu.kanade.tachiyomi.ui.player.declaredMimeType
import eu.kanade.tachiyomi.ui.player.controls.CastStatus
import eu.kanade.tachiyomi.ui.player.controls.CastStatusHolder
import eu.kanade.tachiyomi.ui.player.loader.EpisodeLoader
import eu.kanade.tachiyomi.ui.player.loader.HosterLoader
import eu.kanade.tachiyomi.ui.player.settings.OrderNetwork
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.ui.player.settings.Visibility
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import okhttp3.Headers
import eu.kanade.tachiyomi.util.system.toast
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.feature.service.FeaturePreferences
import tachiyomi.domain.history.anime.interactor.UpsertAnimeHistory
import tachiyomi.domain.history.anime.model.AnimeHistoryUpdate
import tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.domain.items.episode.interactor.UpdateEpisode
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.model.EpisodeUpdate
import tachiyomi.domain.items.episode.model.reachedEnd
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.Date
import kotlin.math.abs

/** One episode on the TV: what the cast bar shows, and the stream that is playing it. */
data class CastItem(
    val animeId: Long,
    val animeTitle: String,
    val posterUrl: String?,
    val seasonNumber: Double?,
    val episodeId: Long,
    val episodeName: String,
    val episodeNumber: Double,
    val video: Video,
    val positionMs: Long,
    /**
     * How long the episode is, in milliseconds, as the phone knows it. A Chromecast reports a length
     * of its own for a file, but a live playlist - which is what this app usually hands it - has
     * none, so the bar was left at 0:00 with no scrubber and no end of the episode to act on.
     */
    val durationMs: Long = 0L,
)

/**
 * What the place that started a cast can still do for it: the episode after this one, and the
 * watched mark. The player and the series page each hand in their own.
 */
interface CastQueue {
    suspend fun next(current: CastItem): CastItem?

    /** The episode before this one, for the bar's back button; null when the queue has none. */
    suspend fun previous(current: CastItem): CastItem? = null

    suspend fun markWatched(current: CastItem)

    /**
     * The episodes this queue walks, in the order it walks them, as the screen that started the cast
     * had them.
     *
     * The controller keeps its own copy of the queue so a cast survives the screen being closed, but
     * it must not choose its own selection: downloaded-only, a hidden-episode filter, the source's
     * own order - all of that is the screen's, and a queue rebuilt from every episode sorted by
     * number would walk episodes he cannot play and in the other direction.
     */
    fun selection(): List<Long>? = null

    /**
     * Whether a neighbour exists at all, ignoring whether a video could be found for it.
     *
     * A null [next] means two different things - the end of the queue, or an episode whose source
     * gave nothing - and only one of them is the end of the queue. The first says nothing is there;
     * the second is a failure he can act on, and saying "not found" hid it.
     */
    suspend fun hasNeighbour(current: CastItem, forward: Boolean): Boolean = false
}

/** The player's side of a cast: what it is playing, and how to stop and resume it locally. */
interface CastPlayerBridge {
    fun currentItem(): CastItem?

    /**
     * The rate the player is at, so a cast starts at the speed he set instead of at 1x and jumping
     * the moment he touches the control.
     *
     * It is the player's own value and not a second number kept beside it: a cast and the player it
     * came from must not disagree about the speed. A cast started from the series page has no
     * player behind it, and that is what the default is for.
     */
    fun currentSpeed(): Float = 1f

    /**
     * The episode on the TV reached its end, so the player can do what it does at its own end.
     *
     * The id travels with the call: the player may have moved on to another episode by the time the
     * TV finishes this one, and the end of the old episode must not be applied to the new one.
     */
    fun episodeFinished(episodeId: Long) {}

    /**
     * Whether a resume for [episodeId] would actually be delivered: the player is alive and sitting on
     * that episode.
     *
     * Asked instead of comparing [currentItem], which is null whenever the player has no video loaded -
     * a player on that episode with its links still resolving answers no to [currentItem] and yes to
     * this, and answering no there completed an episode the phone was about to resume anyway.
     */
    fun willResumeOn(episodeId: Long): Boolean = false

    fun pauseLocal()

    /**
     * Puts the phone back where the TV was, for the episode that was on the TV.
     *
     * The episode is carried, not assumed: the phone can be on a different one - an episode the
     * player loaded to get its address while another was casting, or one picked while the set was
     * being handed another - and seeking that episode to this position was worse than not seeking.
     */
    fun resumeLocalAt(episodeId: Long, positionMs: Long)

    /**
     * A TV connected but the player had nothing it could send. The player says why when it knows:
     * a downloaded file is not castable, and saying nothing would look like the TV ignored him.
     */
    fun onNothingToCast() {}
}

/**
 * The one place a cast lives. It owns the cast session for the whole app, so the bar, the TV's
 * progress, the watched mark and the next episode keep working whether the player is open or he is
 * on the series page or in the library. The player only hands it a [CastPlayerBridge] and a
 * [CastQueue]; nothing else in the app keeps cast state of its own.
 */
object CastController : SessionManagerListener<CastSession> {

    /**
     * One failure in one cast step is logged and the cast carries on.
     *
     * Without a handler an exception that escapes a launch reaches the default one, which takes the
     * whole app down: the cast, the queue and everything else with it. A cast is a long-lived thing
     * to lose over one bad answer from a set.
     */
    private val scope = CoroutineScope(
        SupervisorJob() +
            Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, error ->
                logcat(LogPriority.ERROR, error) { "cast: a step failed" }
            },
    )

    private var appContext: Context? = null
    private var castContext: CastContext? = null

    /** The episode on the TV right now, or null when nothing is casting. */
    private var item: CastItem? = null
    private var queue: CastQueue? = null

    /**
     * The queue the controller resolves itself, for the series being cast.
     *
     * The queue used to be whatever screen started the cast - the player's, which reaches into the
     * activity and is dropped when it closes, or the series page's, which is not. So closing the
     * player stopped next/previous and auto-advance while the cast played on. This one is the same
     * [EpisodeCastQueue] the series page builds, resolved from the database and the source, so both
     * entry points end on one path and no screen has to be alive for the cast to move on.
     */
    private var ownQueue: CastQueue? = null

    /** The series [ownQueue] belongs to, so it is not rebuilt for every episode. */
    private var ownQueueAnimeId: Long? = null

    private var bridge: CastPlayerBridge? = null

    /** Whether the media info the set was loaded with carried a subtitle track. */
    private var subtitleTrackSent = false

    /**
     * What he chose for subtitles in this session, or null before he chose anything.
     *
     * A load turns the track on by default; once he has turned it off, the next episode keeps it off.
     * It is not a preference: it lasts as long as the cast, and ends with it.
     */
    private var subtitleWanted: Boolean? = null

    /** The subtitle state he last asked for, so a second ask for the same one is the evidence. */
    private var subtitleAskedOn: Boolean? = null

    /** Told once per cast that this set will not switch subtitles. */
    private var subtitleRefusalSaid = false

    /** The toggle's own ask, cancelled by the next press so one press is one command. */
    private var subtitleAskJob: Job? = null
    private var playerQueue: CastQueue? = null

    private var advancing = false

    /** The episode the TV has already run past, so its end is acted on once, not on every report. */
    private var advancedEpisodeId: Long? = null

    /**
     * A switch is on its way to the TV.
     *
     * Two presses of next, or a press while the automatic advance is opening the following episode,
     * used to resolve and cast both: the set was handed two links in a row, and whichever answered
     * last was what played - not necessarily the episode the queue ended on. One at a time.
     */
    private var switchInFlight = false

    /**
     * A DLNA hand-over is running. cast() answers true as soon as the hand-over is started - the set
     * answers seconds later - so switchInFlight and advancing are already clear while the set is
     * still being moved, and a press in that window started a second hand-over on the same set.
     */
    private var handoverInFlight = false

    /**
     * Bumped every time a cast is ended. A hand-over that started before the bump is no longer
     * wanted: the set it was moving is already stopped and its session closed.
     */
    private var castGeneration = 0
    private var positionOnEnd = 0L
    private var castFromPlayer = false

    /**
     * What a set was playing before the next episode was handed to it, kept for the moment that
     * episode is refused: the set stops on its way onto the new one, so without this the cast that
     * was on it is gone and the phone has nothing to put back.
     */
    private data class PreviousCast(
        val item: CastItem,
        val queue: CastQueue?,
        val fromPlayer: Boolean,
        val positionMs: Long,
        val durationMs: Long,
        val playing: Boolean,
        val advancedEpisodeId: Long?,
        /** The level the cast was playing at, so a refusal puts that back with the episode. */
        val gainPercent: Int,

        /**
         * How that level was being taken off: OFF, DB, FLOOR or PHONE.
         *
         * The level is not always applied by this phone: a stream it cannot rebuild is turned down
         * through the set's own dB volume or its lowest step, and the level the relay holds says
         * nothing about that - it stays 100 for the whole cast. The bar's own state knows.
         */
        val gainMode: String,
    )

    /** The DLNA TV that is connected right now; null when the cast is on Google Cast or nothing. */
    private var dlnaSession: DlnaSession? = null
    private var dlnaJob: Job? = null

    /** The last position and length the set really reported, kept while it answers nothing usable. */
    private var lastDlnaPosition = 0L
    private var lastDlnaDuration = 0L
    private var lastDlnaPlaying = false

    /** How many polls in a row came back with nothing usable from a set that is still answering. */
    private var missedDlnaReports = 0

    /** When the set last answered with something usable, so «lost touch» is real time and not ticks. */
    private var lastDlnaAnswerAt = System.currentTimeMillis()
    private var lastProgressSavedAt = 0L

    private val playerPreferences: PlayerPreferences by lazy { Injekt.get<PlayerPreferences>() }
    private val basePreferences: BasePreferences by lazy { Injekt.get<BasePreferences>() }
    private val updateEpisode: UpdateEpisode by lazy { Injekt.get<UpdateEpisode>() }
    private val trackEpisode: TrackEpisode by lazy { Injekt.get<TrackEpisode>() }
    private val downloadManager: AnimeDownloadManager by lazy { Injekt.get<AnimeDownloadManager>() }
    private val getAnime: GetAnime by lazy { Injekt.get<GetAnime>() }
    private val completeEpisodeWatching: CompleteEpisodeWatching by lazy { Injekt.get<CompleteEpisodeWatching>() }

    /**
     * The episodes whose end-of-episode work this controller has already delivered.
     *
     * Two paths can reach the same episode's end - the TV reporting it, and the cast ending above his
     * threshold - and the tracker push and the deletion after watching are queued, not idempotent. The
     * player has its own latch for the calls it makes; this one covers the calls the controller makes
     * itself, so an episode is delivered once however many of those paths run.
     */
    private val deliveredEnds = mutableSetOf<Long>()
    private val upsertHistory: UpsertAnimeHistory by lazy { Injekt.get<UpsertAnimeHistory>() }

    private val mediaListener = object : RemoteMediaClient.Listener {
        override fun onStatusUpdated() {
            publishStatus()
        }

        override fun onMetadataUpdated() {}

        override fun onQueueStatusUpdated() {}

        override fun onPreloadStatusUpdated() {}

        override fun onSendingRemoteMediaRequest() {}

        override fun onAdBreakStatusUpdated() {}
    }

    /** True while a TV is connected, wherever the app is, whichever way it is being cast to. */
    val isConnected: Boolean
        get() = dlnaSession != null ||
            runCatching {
                castContext?.sessionManager?.currentCastSession?.isConnected == true
            }.getOrDefault(false)

    /**
     * True while the television is reading the stream from this phone.
     *
     * Not only a DLNA set: a Chromecast fetches a plain link itself, but a downloaded episode, a
     * link that only answers with headers, and an episode being watched as it downloads all go
     * through the relay in this app, and the receiver pulls them from here one range at a time. The
     * locks are keyed off this, so keying it off DLNA alone left a Google cast with none: the
     * processor dozed, the wifi parked, and the picture stalled the moment the screen went off.
     */
    val isServingTheStream: Boolean
        get() = dlnaSession != null || googleRelay?.isServing == true

    /** The timer that takes the "connecting" line away when no TV ever comes up. */
    private var connectWatchdog: Job? = null

    /**
     * The receiver's answer to the last load, for the screen that has to know whether the episode
     * was really taken before it says so. It stays after the answer comes, so a screen that asks a
     * moment late still gets it instead of taking silence for success.
     */
    private var pendingLoad: CompletableDeferred<CastRefusal?>? = null

    /** Whether the switch has already been watched, so it is watched once. */
    private var watchingCastSwitch = false

    /**
     * Stops the cast when the features switch is turned off.
     *
     * The switch used to hide the buttons and nothing more: a session already running kept playing
     * on the TV with every control on the phone gone.
     */
    private fun watchCastSwitch() {
        if (watchingCastSwitch) return
        watchingCastSwitch = true
        scope.launch {
            Injekt.get<FeaturePreferences>().cast().changes().collect { enabled ->
                if (enabled) return@collect
                // A pick that is still connecting has no session yet, and a DLNA connect that has not
                // answered yet has none either: both are stopped, not only a session already playing.
                val connecting = CastStatusHolder.connecting.value != null || dlnaJob != null
                if (isConnected || connecting) {
                    logcat(LogPriority.INFO) { "cast: the switch is off, stopping the session" }
                    stop()
                    // Nothing was connected to end, so the "picking a TV" line is cleared here too.
                    CastStatusHolder.connecting.value = null
                }
            }
        }
    }

    /**
     * Called from the application itself (App.onCreate, unconditionally, before any screen) and again
     * from the player screen, so the session outlives every screen. The switch watcher below is
     * installed on the first of those calls, which is the application's.
     */
    fun init(context: Context) {
        appContext = context.applicationContext
        // The features switch turns casting off everywhere, and that includes the TV that is playing
        // right now: turning it off stops the session instead of leaving a picture nobody here can
        // control any more.
        watchCastSwitch()
        if (castContext != null) return
        val ctx = appContext ?: return
        castContext = runCatching { CastContext.getSharedInstance(ctx) }.getOrNull() ?: return
        castContext?.sessionManager?.addSessionManagerListener(this, CastSession::class.java)
        castContext?.sessionManager?.currentCastSession?.let { attach(it) }
    }

    fun attachPlayer(playerBridge: CastPlayerBridge, playerCastQueue: CastQueue) {
        bridge = playerBridge
        playerQueue = playerCastQueue
    }

    /** The episode on the TV right now, for the screens that draw its progress. */
    fun castingItem(): CastItem? = item

    /** The next episode of whatever is casting, sent to the same TV. */
    fun nextEpisode() {
        switchEpisode(forward = true)
    }

    /** The episode before the one on the TV, sent to the same TV. */
    fun previousEpisode() {
        switchEpisode(forward = false)
    }

    private fun switchEpisode(forward: Boolean) {
        val current = item ?: return
        val castQueue = queueInUse()
        // An episode that ended on the TV is already opening the next one: the press waits for it
        // rather than sending a second link behind it.
        if (switchInFlight || advancing || handoverInFlight) return
        switchInFlight = true
        scope.launch {
            try {
                // The queue can have no neighbour: the last episode, the first one, or a next episode
                // whose source gives no video. The press used to be dropped in silence - a button that
                // does nothing at all - where the phone's own player says which of the two it is.
                val target = castQueue?.let {
                    runCatching {
                        if (forward) it.next(current) else it.previous(current)
                    }.getOrNull()
                }
                if (target == null) {
                    // Three different things end up here, and they used to read as one: no queue at
                    // all, nothing next to this episode, or an episode that is there with no video
                    // behind it. Only the middle one is "not found".
                    val neighbourExists = castQueue?.let {
                        runCatching { it.hasNeighbour(current, forward) }.getOrDefault(false)
                    } ?: false
                    val message = when {
                        castQueue == null -> AYMR.strings.cast_no_episode_list
                        neighbourExists -> AYMR.strings.cast_episode_no_video
                        forward -> AYMR.strings.no_next_episode
                        else -> AYMR.strings.no_prev_episode
                    }
                    appContext?.let { context ->
                        Toast.makeText(context, context.stringResource(message), Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }
                // Skipping away from an episode does not mark it watched: only reaching its end does.
                // A refusal - a container the receiver cannot decode, a relay that could not publish -
                // is said here: cast() answers false and used to be ignored, so pressing next on an
                // episode the TV could not take did nothing and said nothing.
                if (!cast(target, castQueue, fromPlayer = castFromPlayer)) {
                    lastRefusal?.let { showRefusal(it) }
                }
            } finally {
                switchInFlight = false
            }
        }
    }

    /** What the player is playing right now, for the picker to send to a TV. */
    fun playerItem(): CastItem? = bridge?.currentItem()

    /** The episode the TV is on right now, or null when nothing is casting. */
    fun itemOnTv(): CastItem? = item

    /** The player's own queue, so a cast started from the player still marks and advances episodes. */
    fun currentPlayerQueue(): CastQueue? = playerQueue

    /** The queue in use: the controller's own when it could be resolved, the caller's otherwise. */
    private fun queueInUse(): CastQueue? = ownQueue?.takeIf { ownQueueAnimeId == item?.animeId } ?: queue

    /**
     * Builds the controller's own queue for [animeId], or null when the series cannot be resolved
     * here - a source that is no longer installed, an anime that is gone, no episodes.
     */
    private suspend fun buildOwnQueue(animeId: Long, selection: List<Long>?): CastQueue? =
        withContext(Dispatchers.IO) {
            runCatching {
                val anime = Injekt.get<tachiyomi.domain.entries.anime.interactor.GetAnime>().await(animeId)
                    ?: return@runCatching null
                val source = Injekt.get<tachiyomi.domain.source.anime.service.AnimeSourceManager>()
                    .get(anime.source)
                    ?: return@runCatching null
                val all = Injekt.get<tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId>()
                    .await(animeId)
                if (all.isEmpty()) return@runCatching null
                // The screen's own selection and order, when it gave one: the same episodes it would
                // walk, in the order it would walk them. Without one, every episode by number.
                val byId = all.associateBy { it.id }
                val ordered = selection?.mapNotNull { byId[it] }.orEmpty()
                if (ordered.isNotEmpty()) {
                    EpisodeCastQueue(anime, source, ordered, keepOrder = true) as CastQueue
                } else {
                    EpisodeCastQueue(anime, source, all) as CastQueue
                }
            }.getOrNull()
        }

    fun detachPlayer(playerBridge: CastPlayerBridge) {
        if (bridge === playerBridge) {
            // The queue in use can be the player's own object, which reaches into an activity that is
            // being destroyed. It is dropped with the bridge, so nothing calls into a dead screen.
            // The cast does not lose its queue with it: ownQueue is resolved by the controller, and
            // it is what next/previous and auto-advance use once the player is gone.
            val wasPlayerQueue = queue != null && queue === playerQueue
            bridge = null
            playerQueue = null
            if (wasPlayerQueue) queue = null
        }
    }

    /** A TV is being picked or connected: the bars say so instead of disappearing. */
    fun markConnecting(deviceName: String? = null) {
        if (isConnected) return
        CastStatusHolder.connecting.value = deviceName.orEmpty()
        // The chooser can be cancelled, and a pick that goes nowhere never answers. Only a session
        // coming up or failing used to clear this line, so cancelling the chooser left the player
        // saying it was connecting for the rest of the session. A TV that does come up clears it
        // first, and a TV that comes up late draws its bar over nothing, so the timer costs nothing.
        connectWatchdog?.cancel()
        connectWatchdog = scope.launch {
            delay(CONNECT_WATCHDOG_MS)
            if (!isConnected) CastStatusHolder.connecting.value = null
        }
    }

    fun clearConnecting() {
        connectWatchdog?.cancel()
        connectWatchdog = null
        CastStatusHolder.connecting.value = null
    }

    /** Why a cast was not sent, so a screen can say what to do instead of one generic failure. */
    data class CastRefusal(val reason: Reason, val format: String? = null) {
        enum class Reason {
            /** The file is in a container the TV cannot decode. */
            UNSUPPORTED_CONTAINER,

            /** The phone has no address on the network the TV is on. */
            NO_NETWORK,

            /** The phone could not start serving the file to the TV. */
            RELAY_FAILED,

            /** The TV itself refused the stream, and its own words are carried in [format]. */
            SET_REFUSED,

            /** Another send is still handing the set its link, so this one was not sent at all. */
            BUSY,

            /** The set took the link and had not started playing it inside the wait. Not a refusal. */
            SET_SLOW,
        }
    }

    /** A cast that was not sent, carrying why, so the caller can say it in its own words. */
    class CastRefusedException(val refusal: CastRefusal) :
        IllegalStateException("Cast refused: ${refusal.reason}")

    /** Why the last cast was refused. Null when it went out. */
    var lastRefusal: CastRefusal? = null
        private set

    /** Why the relay could not publish a file, set while [cast] is running. */
    private var relayRefusal: CastRefusal? = null

    /**
     * What stops this phone serving [video] to any TV at all, whatever set is picked. A file is only
     * playable on a TV that can fetch it, and a TV fetches it from this phone's address on the
     * network, so a phone with no such address cannot cast a local file to anything. Null when
     * nothing stands in the way.
     */
    fun fileRefusalFor(video: Video?): CastRefusal? {
        if (video == null) return null
        if (video.videoUrl.startsWith("http")) return null
        val context = appContext ?: return null
        if (lanAddressOf(context) == null) return CastRefusal(CastRefusal.Reason.NO_NETWORK)
        return null
    }

    /**
     * What stops a Chromecast taking [video]. A Cast receiver decodes a fixed set of containers, and
     * this is the one route where the container decides it: a DLNA set is asked to play whatever it
     * is given. Null when the receiver can take it.
     *
     * For a file on this phone the container is read from the file's own bytes: the name says what
     * the road that stored it decided (a plain-file download is named after the container it sniffed
     * since then), but an older download is still a ".mkv" holding whatever the source served, so the
     * bytes are the answer and the name is only a fallback.
     */
    fun googleCastRefusalFor(video: Video?): CastRefusal? {
        if (video == null) return null
        val context = appContext ?: return null
        return googleCastRefusalFor(video.videoUrl, VideoContainer.of(context, video.videoUrl))
    }

    private fun googleCastRefusalFor(url: String, kind: VideoContainer.Kind?): CastRefusal? {
        if (CastSender.contentTypeOf(url, kind) != null) return null
        return CastRefusal(
            CastRefusal.Reason.UNSUPPORTED_CONTAINER,
            VideoContainer.label(kind) ?: VideoContainer.extensionOf(url),
        )
    }

    /** What to say about a refused cast, for every screen that has to show it. */
    fun refusalText(context: Context, refusal: CastRefusal): String = when (refusal.reason) {
        CastRefusal.Reason.UNSUPPORTED_CONTAINER ->
            refusal.format
                ?.let { context.stringResource(AYMR.strings.cast_refused_container, it) }
                ?: context.stringResource(AYMR.strings.cast_unsupported_format)

        CastRefusal.Reason.NO_NETWORK -> context.stringResource(AYMR.strings.cast_refused_no_network)
        CastRefusal.Reason.RELAY_FAILED -> context.stringResource(AYMR.strings.cast_refused_relay)

        CastRefusal.Reason.SET_REFUSED ->
            refusal.format
                ?.let { context.stringResource(AYMR.strings.cast_refused_by_tv, it) }
                ?: context.stringResource(AYMR.strings.cast_refused_by_tv_unknown)

        CastRefusal.Reason.BUSY -> context.stringResource(AYMR.strings.cast_refused_busy)

        CastRefusal.Reason.SET_SLOW -> context.stringResource(AYMR.strings.cast_set_slow)
    }

    /** Why a DLNA set took nothing, said the way the screens report it. */
    private fun dlnaRefusal(session: DlnaSession): CastRefusal = when {
        session.lastFailureIsLocal -> CastRefusal(CastRefusal.Reason.RELAY_FAILED)
        // A set that was still loading said nothing, so it refused nothing.
        session.lastFailureTimedOut -> CastRefusal(CastRefusal.Reason.SET_SLOW)
        else -> CastRefusal(CastRefusal.Reason.SET_REFUSED, session.lastFailure)
    }

    private fun refuse(refusal: CastRefusal): Boolean {
        lastRefusal = refusal
        return false
    }

    /** Says why a cast did not go out, when the player asked and no other screen shows it. */
    private fun showRefusal(refusal: CastRefusal) {
        val context = appContext ?: return
        Toast.makeText(context, refusalText(context, refusal), Toast.LENGTH_LONG).show()
    }

    /**
     * Sends [newItem] to the connected TV. Returns false when no TV is connected or the receiver
     * cannot play the stream, and nothing is remembered in that case.
     */
    fun cast(newItem: CastItem, castQueue: CastQueue? = null, fromPlayer: Boolean = false): Boolean {
        lastRefusal = null
        val context = appContext ?: return false
        val session = CastSender.currentSession(context)
        if (session == null) {
            // No Google Cast session: a DLNA set that is already connected takes the episode.
            val dlna = dlnaSession ?: return false
            val previous = item?.let {
                PreviousCast(
                    it,
                    queue,
                    castFromPlayer,
                    lastDlnaPosition,
                    lastDlnaDuration,
                    lastDlnaPlaying,
                    advancedEpisodeId,
                    CastStatusHolder.state.value?.gainPercent ?: DlnaAudioGain.percent,
                    CastStatusHolder.state.value?.gainMode ?: "OFF",
                )
            }
            // rememberCast after the set has been moved, not before. It points item at the new
            // episode and clears the poll's own state, while DlnaSession.start only sets switching
            // part-way through - so between the two, the poll from the previous cast was still
            // running, saw switching == false, read the OLD episode's position and length off the
            // set, wrote them into the new episode (watched tick included, since lastProgressSavedAt
            // had just been zeroed) and could reach advance() at an episode end. sendToConnected's
            // DLNA branch already starts first and remembers after.
            // The remember belongs on the set's answer, not in a finally: sendToDlna already puts
            // the previous episode back when the set refuses the new one, and remembering after
            // that pointed item at the refused episode, cleared the advanced id the restore had just
            // put back and zeroed the position, duration and playing state the restore had just
            // written - so the bar named an episode the TV never took and the restarted poll wrote
            // the old episode's numbers into it. sendToConnected and connectDlna remember only on
            // success too.
            handoverInFlight = true
            scope.launch {
                try {
                    // Before the set is handed the link, like every other hand-over path: the level is
                    // baked into the stream the phone makes from its first segment, so on a playlist
                    // cast the new episode's first segments were rebuilt at the old episode's level and
                    // episode two opened quiet before jumping to full. rememberCast resets it too, but
                    // only after the set already has the link.
                    resetCastLevel()
                    sendToDlna(dlna, newItem, castQueue, fromPlayer, previous)
                } finally {
                    handoverInFlight = false
                }
            }
            return true
        }
        val client = session.remoteMediaClient ?: return false
        // The format is asked about first: a set cannot decode every container, and a refusal that
        // names the one it cannot is more use than the same message for every cause.
        val kind = VideoContainer.of(context, newItem.video.videoUrl)
        googleCastRefusalFor(newItem.video.videoUrl, kind)?.let { return refuse(it) }
        val contentType = CastSender.contentTypeOf(
            newItem.video.videoUrl,
            kind,
            newItem.video.declaredMimeType(),
        ) ?: return false
        // A downloaded episode plays from the download on the TV too: the file is served to the
        // receiver from the phone instead of being fetched from the source again. A link this phone
        // serves to itself - an episode being watched as it downloads - is served the same way: the
        // receiver was handed 127.0.0.1 and asked its own loopback, so it played nothing at all.
        val url = when {
            // A link this phone serves to itself, or one the source only hands out with headers on
            // the request: the receiver cannot ask with those headers - it fetches the link itself
            // and gets a refusal the phone never sees - so the bytes come through the relay, which
            // asks the source the way the player does. The header values never leave the phone.
            CastStreams.isLoopback(newItem.video.videoUrl) ||
                (newItem.video.videoUrl.startsWith("http") && (newItem.video.headers?.size ?: 0) > 0) ->
                relayedOwnUrl(context, newItem.video.videoUrl, newItem.video.headers)
                    ?: return refuse(relayRefusal ?: CastRefusal(CastRefusal.Reason.RELAY_FAILED))
            newItem.video.videoUrl.startsWith("http") -> newItem.video.videoUrl
            else -> {
                // The relay tells the TV what the file is, so it is told what the file really is
                // rather than what it is called.
                relayedFileUrl(context, newItem.video.videoUrl, contentType)
                    ?: return refuse(relayRefusal ?: CastRefusal(CastRefusal.Reason.RELAY_FAILED))
            }
        }

        val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
            putString(MediaMetadata.KEY_TITLE, newItem.animeTitle)
            val subtitle = subtitleOf(context, newItem)
            if (subtitle.isNotEmpty()) putString(MediaMetadata.KEY_SUBTITLE, subtitle)
            newItem.posterUrl?.takeIf { it.isNotBlank() }?.let { addImage(WebImage(it.toUri())) }
        }
        val tracks = castTracks(context, newItem)
        val mediaInfo = MediaInfo.Builder(url)
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(contentType)
            // Told what the episode's length is, so the receiver's own status carries one even when
            // the stream it is given does not.
            .apply { if (newItem.durationMs > 0L) setStreamDuration(newItem.durationMs) }
            .setMetadata(metadata)
            .apply { if (tracks.isNotEmpty()) setMediaTracks(tracks) }
            .build()

        // The receiver answers the load, and its answer is the cast: the phone used to remember the
        // episode and say it was sent before that answer came back, so a TV that refused the stream
        // was left with a bar at 0:00/0:00, a saved cast and nothing playing.
        val answer = CompletableDeferred<CastRefusal?>()
        val generation = castGeneration
        // The rate the load carries, kept so the answer can tell whether he changed it while the
        // load was on its way.
        val rate = bridge?.currentSpeed() ?: 1f
        pendingLoad = answer
        // The same guard the DLNA half arms, and for the same reason: the receiver answers after
        // cast() has already returned, so switchInFlight and advancing are both clear while the load
        // is on its way and a second press resolved the same target and issued a second load at the
        // same play position - the episode restarted from its resume point, or from 0:00, a second
        // in. It is cleared when the load's answer arrives, not when cast() returns. A receiver that
        // never answers would leave next and previous dead, so the wait is the same timeout the
        // caller of sendToConnected waits with.
        handoverInFlight = true
        scope.launch {
            withTimeoutOrNull(LOAD_ANSWER_TIMEOUT_MS) { answer.await() }
            handoverInFlight = false
        }
        client.load(
            mediaInfo,
            MediaLoadOptions.Builder()
                // The set starts on its own at the position the phone is at, instead of waiting for
                // the play button and then starting the episode over.
                .setAutoplay(true)
                .setPlayPosition(newItem.positionMs.coerceAtLeast(0L))
                // The speed travels with the load, so the episode never opens at 1x and jumps when
                // he next touches the control. Carried from the player's own value - one number,
                // not a preference kept next to it - and 1x for a cast made with no player open.
                .setPlaybackRate(rate.toDouble())
                .build(),
        ).setResultCallback { result ->
            if (!result.status.isSuccess) {
                val said = result.status.statusMessage?.takeIf { it.isNotBlank() }
                val refusal = CastRefusal(CastRefusal.Reason.SET_REFUSED, said)
                lastRefusal = refusal
                answer.complete(refusal)
                // A cast started from the player has no other screen to say it, so it is said here.
                // The sheets wait on the same answer and report it themselves.
                if (fromPlayer) showRefusal(refusal)
                return@setResultCallback
            }
            // The cast can be ended while the load is in flight: the session that carried it is not
            // the current one any more, and remembering here put the bar, the record and the card
            // back for a cast he ended. The generation, not the session identity: stop() ends the
            // session but the SDK clears currentCastSession asynchronously, so an answer in that
            // window still compared equal to the session it came from.
            if (generation != castGeneration) {
                answer.complete(null)
                return@setResultCallback
            }
            // What the control can switch: the list went with the load, so a track that was not in it
            // is not switchable now, and the bar says that instead of offering a dead toggle.
            subtitleTrackSent = tracks.isNotEmpty()
            subtitleAskedOn = null
            subtitleRefusalSaid = false
            if (tracks.isNotEmpty()) {
                // His choice earlier in this session outlives the episode: a track he turned off stays
                // off on the next load, and with no choice yet the track is turned on as it always was.
                if (subtitleWanted == false) {
                    runCatching { client.setActiveMediaTracks(longArrayOf()) }
                } else {
                    setActiveSubtitleTrack(client)
                }
            }
            // A speed he changed while the load was on its way is not in the load's options: the set
            // would open at the rate captured before he touched the control. It is sent now, so the
            // number the control shows and the speed on the TV are the same one.
            val speedNow = bridge?.currentSpeed() ?: rate
            if (abs(speedNow - rate) > SPEED_EPSILON) {
                runCatching { client.setPlaybackRate(speedNow.toDouble()) }
            }
            rememberCast(newItem, castQueue, fromPlayer)
            publishStatus()
            answer.complete(null)
        }
        return true
    }

    /**
     * Makes the subtitle track the one the receiver draws. Listed is not the same as shown: a
     * receiver draws a text track once it is the active one, and nothing on the TV's own remote is
     * going to pick it for him. The receiver answers this too, and the answer used to be dropped:
     * a set that would not take the track played the episode with no subtitles and said nothing. It
     * is asked again a moment later - the receiver often answers before it has the media's own track
     * list - and whatever is left after that is logged.
     */
    private fun setActiveSubtitleTrack(client: RemoteMediaClient, attempt: Int = 0) {
        val asked = runCatching {
            client.setActiveMediaTracks(longArrayOf(SUBTITLE_TRACK_ID))
        }.getOrNull() ?: return
        asked.setResultCallback { result ->
            if (result.status.isSuccess) return@setResultCallback
            if (attempt >= SUBTITLE_TRACK_RETRIES) {
                logcat(LogPriority.WARN) { "cast: the receiver would not take the subtitle track" }
                return@setResultCallback
            }
            scope.launch {
                delay(SUBTITLE_TRACK_RETRY_MS)
                setActiveSubtitleTrack(client, attempt + 1)
            }
        }
    }

    /**
     * The subtitle the cast is asked to carry, in the one form a receiver can take it.
     *
     * A DLNA set is handed a copy of the picture with the subtitle burned into it, because a set
     * reads nothing but the link it is given. A Chromecast reads a subtitle of its own: a WebVTT
     * file, named in the media's track list and fetched from this phone. The switch was only read on
     * the DLNA path, so on a Chromecast it did nothing at all.
     *
     * Only a subtitle that exists as a file is handed over. A track inside the episode is the
     * receiver's own business - it is in the manifest it reads - and pulling it out here would mean
     * a second copy of the episode for a subtitle it already has.
     */
    private fun castTracks(context: Context, newItem: CastItem): List<MediaTrack> {
        if (!Injekt.get<FeaturePreferences>().castSubtitles().get()) return emptyList()
        val subtitle = CastSubtitleSource.current
            ?.takeIf { it.videoUrl == newItem.video.videoUrl && it.hasSomething }
            ?: return emptyList()
        val file = subtitle.filePath
            ?.let { File(it) }
            ?.takeIf { it.length() > 0L }
            ?: return emptyList()
        val vtt = runCatching { webVttOf(context, file) }.getOrNull() ?: return emptyList()
        // Served from this phone like a downloaded episode is: the receiver cannot read a file on it,
        // and the link it is given has to be one on the network.
        val url = relayedFileUrl(context, Uri.fromFile(vtt).toString(), WEB_VTT_MIME) ?: return emptyList()
        return listOf(
            MediaTrack.Builder(SUBTITLE_TRACK_ID, MediaTrack.TYPE_TEXT)
                .setContentId(url)
                .setContentType(WEB_VTT_MIME)
                .setName(file.nameWithoutExtension)
                .setSubtype(MediaTrack.SUBTYPE_SUBTITLES)
                .build(),
        )
    }

    /**
     * The subtitle file as WebVTT, which is what a receiver reads.
     *
     * An .srt carries the same cues with a header of its own and a comma before the milliseconds,
     * so the conversion is those two things: a WEBVTT line in front, and the commas on the cue
     * timing lines turned into points. A file that is already WebVTT is used as it is. Nothing is
     * converted when the text looks like neither, so a subtitle the receiver could not read is left
     * off instead of shown as its own markup.
     */
    private fun webVttOf(context: Context, file: File): File? {
        // Read in the charset the file is written in: an Arabic .srt is very often Windows-1256, and
        // read as UTF-8 it went to the receiver as broken letters while the phone showed it right.
        val text = SubtitleText.read(file).text
        val body = when {
            text.startsWith("WEBVTT") -> text
            text.contains("-->") -> {
                val converted = text.lineSequence().joinToString("\n") { line ->
                    if (line.contains("-->")) line.replace(',', '.') else line
                }
                "WEBVTT\n\n$converted"
            }
            // An ASS or SSA subtitle: the usual shape for an Arabic anime subtitle, and it used to
            // produce no track at all on a Chromecast, with nothing said about it.
            else -> assToVtt(text) ?: return null
        }
        val target = File(context.cacheDir, "cast-subtitle.vtt")
        target.writeText(body)
        return target.takeIf { it.length() > 0L }
    }

    /**
     * An ASS or SSA subtitle as WebVTT.
     *
     * The cues are the `Dialogue:` lines of the `[Events]` section: nine comma-separated fields and
     * then the text. Its own markup goes - override tags in braces, and its own line breaks - and
     * the times are written the way WebVTT reads them. Null when the file holds no cue to send.
     */
    private fun assToVtt(text: String): String? {
        val cues = StringBuilder()
        var inEvents = false
        text.lineSequence().forEach { raw ->
            val line = raw.trim()
            when {
                line.startsWith("[") -> inEvents = line.equals("[Events]", ignoreCase = true)
                !inEvents -> Unit
                line.startsWith("Dialogue:", ignoreCase = true) -> {
                    val fields = line.substringAfter(':').split(',', limit = 10)
                    if (fields.size < 10) return@forEach
                    val start = assTime(fields[1]) ?: return@forEach
                    val end = assTime(fields[2]) ?: return@forEach
                    val body = fields[9]
                        .replace(Regex("\\{[^}]*\\}"), "")
                        .replace("\\N", "\n")
                        .replace("\\n", "\n")
                        .replace("\\h", " ")
                        .trim()
                    if (body.isEmpty()) return@forEach
                    cues.append(start).append(" --> ").append(end).append('\n')
                    cues.append(body).append("\n\n")
                }
            }
        }
        if (cues.isEmpty()) return null
        return "WEBVTT\n\n$cues"
    }

    /** An ASS time (h:mm:ss.cc) as the WebVTT one (hh:mm:ss.mmm). */
    private fun assTime(value: String): String? {
        val parts = value.trim().split(':')
        if (parts.size != 3) return null
        val hours = parts[0].toIntOrNull() ?: return null
        val minutes = parts[1].toIntOrNull() ?: return null
        val seconds = parts[2].toDoubleOrNull() ?: return null
        return String.format(java.util.Locale.ROOT, "%02d:%02d:%06.3f", hours, minutes, seconds)
    }

    /**
     * The level a cast sets belongs to that cast: the next one starts as the stream came.
     *
     * It has to run before the set is handed the link, not after: the level is baked into the
     * stream the phone makes from its first segment, so a cast started from the picker or the sheet
     * began 20-30% quiet with the bar reading 100%. Only the player's own path reset first.
     */
    private fun resetCastLevel() {
        DlnaAudioGain.setPercent(100)
        CastStatusHolder.state.value = CastStatusHolder.state.value?.copy(
            gainPercent = 100,
            gainMode = "OFF",
            gainUnsupported = false,
        )
    }

    /** The cast written where a restarted app finds it, the same one [rememberCast] writes. */
    private fun castRecordOf(castItem: CastItem): CastRecord.Last = CastRecord.Last(
        animeId = castItem.animeId,
        episodeId = castItem.episodeId,
        animeTitle = castItem.animeTitle,
        episodeName = castItem.episodeName,
    )

    /** What every cast remembers, whichever way it went out. */
    private fun rememberCast(newItem: CastItem, castQueue: CastQueue?, fromPlayer: Boolean) {
        item = newItem
        // What is on the TV now, written where a restarted app can still find it: the cast itself
        // cannot survive the process, but the fact that one was running can. Incognito keeps
        // nothing, and that card carries the series and episode names - so nothing is written, and a
        // record left from a cast before this one is taken away.
        if (basePreferences.incognitoMode().get()) {
            runCatching { Injekt.get<CastRecord>().clear() }
        } else {
            runCatching { Injekt.get<CastRecord>().save(castRecordOf(newItem)) }
        }
        queue = castQueue
        castFromPlayer = fromPlayer
        // Resolved in the background: nothing needs it until the episode ends or a button is
        // pressed, and building it here would hold up the cast itself.
        if (ownQueueAnimeId != newItem.animeId) {
            ownQueueAnimeId = newItem.animeId
            ownQueue = null
            // The entry point's selection is taken here, while it is still there to ask.
            val selection = castQueue?.selection()
            scope.launch {
                val built = buildOwnQueue(newItem.animeId, selection)
                // The cast can have moved to another series while this was resolving, and the queue
                // of the series he left is not this cast's queue: assigning it anyway put A's next
                // episode on the TV while the bar named B, and marked A's episodes watched.
                if (ownQueueAnimeId == newItem.animeId && item?.animeId == newItem.animeId) {
                    ownQueue = built
                }
            }
        }
        // A new episode on the TV may run past its own end; the previous one already did.
        advancedEpisodeId = null
        // Cleared for each episode that is put on the TV, not only for each cast: advance() casts the
        // next episode through this same function. What is remembered is therefore "delivered for the
        // episode now playing", which is what the once-per-episode rule needs - a later end of the same
        // episode is a new end, and the tracker push and the deletion enqueue are both safe to repeat.
        deliveredEnds.clear()
        CastStatusHolder.connecting.value = null
        // A new episode starts with nothing known about it: the previous episode's position and
        // length must not be shown as if they belonged to this one.
        lastDlnaPosition = 0L
        lastDlnaDuration = 0L
        lastDlnaPlaying = false
        missedDlnaReports = 0
        lastDlnaAnswerAt = System.currentTimeMillis()
        lastProgressSavedAt = 0L
        resetCastLevel()
        // A mute belongs to the cast that set it, not to the next one.
        googleMuted = false
        googleVolumeBeforeMute = null
        // The cast now has something to show in the shade, and the phone has to stay alive to keep
        // serving the TV while the app is in the background.
        appContext?.let { CastNotificationService.start(it) }
        if (fromPlayer) bridge?.pauseLocal()
    }

    fun pause() {
        val dlna = dlnaSession
        if (dlna != null) {
            scope.launch { runCatching { dlna.pause() } }
            return
        }
        runCatching { currentClient()?.pause() }
    }

    fun resume() {
        val dlna = dlnaSession
        if (dlna != null) {
            scope.launch { runCatching { dlna.play() } }
            return
        }
        runCatching { currentClient()?.play() }
    }

    fun seekTo(positionMs: Long) {
        // Clamped to the episode at both ends, once, for every caller. The bar's skip buttons asked
        // for a position past the end, and a DLNA set answers a seek outside the file with a fault
        // that is swallowed here - a button that does nothing at all. The phone's own controls clamp
        // the same way.
        val duration = CastStatusHolder.state.value?.durationMs ?: 0L
        val target = if (duration > 0L) {
            positionMs.coerceIn(0L, duration)
        } else {
            positionMs.coerceAtLeast(0L)
        }
        val dlna = dlnaSession
        if (dlna != null) {
            val before = lastDlnaPosition
            lastDlnaPosition = target
            // Published at once, the way the volume is. The bar works out each seek from the position
            // it was last given, and that came from the once-a-second poll: two quick presses of
            // "+10" moved ten seconds between them instead of twenty, because the second press was
            // counted from a position that had not caught up with the first.
            CastStatusHolder.state.value = CastStatusHolder.state.value?.let { it.copy(positionMs = target) }
            scope.launch {
                // A set that refuses the position - a fault, or a stream it cannot rebuild there -
                // used to be ignored, so the bar showed a time the set never took until the next poll
                // put the old one back. It says so and goes back at once, and only when no newer seek
                // has been asked for since: two quick presses must not undo each other.
                val accepted = runCatching { dlna.seekTo(target) }.getOrDefault(false)
                if (accepted || CastStatusHolder.state.value?.positionMs != target) return@launch
                lastDlnaPosition = before
                CastStatusHolder.state.value =
                    CastStatusHolder.state.value?.let { it.copy(positionMs = before) }
                appContext?.let { context ->
                    Toast.makeText(
                        context,
                        context.stringResource(AYMR.strings.cast_seek_refused),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            return
        }
        // The same for a Chromecast: the bar counts its next press from the position it was given,
        // and that comes from the receiver's own reports, which arrive a second or so apart. Two
        // quick presses of "+10" moved ten seconds between them, not twenty.
        runCatching { currentClient()?.seek(target) }
        CastStatusHolder.state.value = CastStatusHolder.state.value?.let { it.copy(positionMs = target) }
    }

    /** True when what is on the TV is the player's own episode, not one cast from a series page. */
    fun isCastingFromPlayer(): Boolean = castFromPlayer && item != null

    /** The friendly name of the TV that is connected, or an empty string when none is. */
    fun deviceName(): String {
        dlnaSession?.let { return it.deviceName }
        return runCatching {
            currentSession()?.castDevice?.friendlyName.orEmpty()
        }.getOrDefault("")
    }

    /** The TV's own volume as it reports it right now, or null when nothing is connected. */
    fun currentVolume(): Float? {
        dlnaSession?.let { return it.cachedVolume() }
        return runCatching { currentSession()?.volume?.toFloat() }.getOrNull()
    }

    /**
     * Mutes or unmutes the TV.
     *
     * A DLNA set is muted with its own RenderingControl mute, because its volume cannot reach zero:
     * it clamps back to its own minimum. A Chromecast has no mute of its own, so it is its volume at
     * zero, and the volume it had is put back when it is unmuted.
     */
    fun setMuted(muted: Boolean) {
        val dlna = dlnaSession
        if (dlna != null) {
            scope.launch {
                val reported = runCatching { dlna.setMuted(muted) }.getOrNull()
                val current = CastStatusHolder.state.value
                if (reported != null && current != null) {
                    CastStatusHolder.state.value = current.copy(muted = reported)
                }
            }
            return
        }
        val session = currentSession() ?: return
        if (muted) {
            googleVolumeBeforeMute = session.volume.toFloat().takeIf { it > 0f } ?: googleVolumeBeforeMute
            runCatching { session.setVolume(0.0) }
            googleMuted = true
        } else {
            runCatching { session.setVolume((googleVolumeBeforeMute ?: DEFAULT_CAST_VOLUME).toDouble()) }
            googleMuted = false
        }
        publishStatus()
    }

    /**
     * One press on the bar's dB buttons: the set's volume under its own steps.
     *
     * Nothing else changes: a set without that volume never shows the buttons, and a set that stops
     * answering drops them, so this can only ever move a volume the set has already said it has.
     */
    fun stepVolumeDb(direction: Int) {
        val dlna = dlnaSession ?: return
        scope.launch {
            val reported = runCatching { dlna.stepVolumeDb(direction) }.getOrNull()
            val current = CastStatusHolder.state.value ?: return@launch
            if (reported != null) {
                CastStatusHolder.state.value = current.copy(volumeDb = reported)
            }
        }
    }

    /**
     * How far the sound is taken down before it reaches the set: 100 leaves the stream as it came.
     *
     * The level is taken off on this phone first, on the bytes the relay already serves: that is the
     * one place it is certain to be heard, and it leaves the set's own volume where he put it. Only
     * a stream this phone cannot rebuild - one file asked for in ranges, or a segment that is not
     * MPEG-TS with AAC - falls back to the set's own dB volume or its lowest step.
     */
    fun setGain(percent: Int) {
        val level = percent.coerceIn(1, 100)
        val dlna = dlnaSession
        if (dlna == null) {
            // A Chromecast fetches the link itself, so the bytes never pass through this phone and
            // there is nothing here to re-encode. Nothing is taken, kept or published: the row is
            // not offered on this cast, and a level that changed a number and nothing else is what
            // this used to do.
            return
        }
        // The number does NOT move here. It used to, so that the button answered the press at once,
        // and the cost was a bar showing a level nothing had applied for the whole preparation - the
        // number he was complaining about in the first place. What the bar shows now is the level
        // that is really in the sound, and the wait is said in words (the PREPARING state) instead of
        // in a number that is not true yet.
        scope.launch {
            runCatching { dlna.setQuiet(level) }
            // The number that is left is the level that is really playing, not the one that was
            // pressed: a press a set refuses used to leave the bar showing a level nothing applied.
            // The mode is the session's stage (PREPARING/APPLIED/...), not the Quiet name, which the
            // bar has no branch for - it used to match nothing for a poll after every press.
            CastStatusHolder.state.value = CastStatusHolder.state.value?.let {
                it.copy(gainPercent = dlna.appliedLevel(), gainMode = dlna.gainStage())
            }
        }
    }

    fun setVolume(volume: Float) {
        val dlna = dlnaSession
        if (dlna != null) {
            scope.launch {
                // The set's own number comes back at once, so the bar shows what it took instead of
                // waiting for the next poll, and the next press counts from there.
                val reported = runCatching { dlna.setVolume(volume) }.getOrNull()
                val current = CastStatusHolder.state.value
                if (reported != null && current != null) {
                    CastStatusHolder.state.value = current.copy(volume = reported)
                }
            }
            return
        }
        val session = currentSession() ?: return
        runCatching { session.setVolume(volume.coerceIn(0f, 1f).toDouble()) }
    }

    /**
     * Whether the cast that is running takes a rate at all.
     *
     * A Chromecast does: the rate is a command the receiver may take, ignore or refuse, and its own
     * status then says what it is really playing at. A DLNA set has no speed command in the protocol
     * at all - AVTransport has no such field - so there is nothing to ask it, and the control is
     * shown unavailable instead of moving a number the set never hears.
     */
    fun castTakesSpeed(): Boolean = item != null && currentClient() != null

    /**
     * Asks the device for [rate] and answers with the rate it says it is playing at.
     *
     * The answer is the receiver's, never the request echoed back: a set that refuses keeps its own
     * rate in its status, and that is the number the control has to show. The wait is short and it is
     * not a retry - a receiver that takes the rate reports it in the same exchange, and one that
     * ignores the request never reports it at all, so the wait running out is that answer too.
     *
     * @return the reported rate, or null when there is no cast to ask.
     */
    suspend fun requestPlaybackRate(rate: Float): Float? {
        if (item == null) return null
        // A load is on its way: the set is being handed a new episode with the rate captured before
        // it left, and nothing it reports now is an answer about this command. The rate is sent again
        // when the load lands (see cast()), which is the only place it can be known to be stale.
        if (handoverInFlight) return null
        val client = currentClient() ?: return null
        // A command the SDK cannot send is not a crash: the reported rate is read either way and it
        // stays the set's own, which is exactly what a refusal looks like.
        runCatching { client.setPlaybackRate(rate.toDouble()) }
        var waited = 0L
        while (waited < SPEED_SETTLE_MS) {
            delay(SPEED_POLL_MS)
            waited += SPEED_POLL_MS
            val reported = client.mediaStatus?.playbackRate ?: continue
            if (abs(reported - rate) < SPEED_EPSILON) return reported.toFloat()
        }
        return client.mediaStatus?.playbackRate?.toFloat()
    }

    /**
     * The subtitle side of a cast that is over: his choice, what the load carried, what the last ask
     * learned, and the ask itself.
     *
     * Called from every ending, not just the one he asks for: a set switched off, a receiver closing
     * the session, and a DLNA cast ending are all endings, and a choice that outlived its cast made
     * the next one open with subtitles off. A poll left running past the end could also say the set
     * refused a subtitle on a cast that is no longer there - the same shape as the speed path's late
     * answer.
     */
    private fun clearSubtitleSession() {
        subtitleAskJob?.cancel()
        subtitleWanted = null
        subtitleTrackSent = false
        subtitleAskedOn = null
        subtitleRefusalSaid = false
    }

    /**
     * Turns the cast's subtitle track on or off, and answers with what the receiver reports.
     *
     * One track, so this is a switch and not a picker: the list was sent with the media info and
     * nothing adds to it afterwards. Off is the empty list of active tracks, on is the id the track
     * was loaded with. A set that will not take it keeps reporting its own state, and that is what
     * the bar shows; he is told once, and only when a second press asks for the same thing again.
     */
    fun toggleSubtitles() {
        val client = currentClient() ?: return
        if (item == null || !subtitleTrackSent) return
        val on = statusSubtitlesOn(client).not()
        // Kept for the rest of the session, so the next episode opens the way he left this one.
        subtitleWanted = on
        subtitleAskJob?.cancel()
        subtitleAskJob = scope.launch {
            runCatching {
                client.setActiveMediaTracks(if (on) longArrayOf(SUBTITLE_TRACK_ID) else longArrayOf())
            }
            var waited = 0L
            while (waited < SPEED_SETTLE_MS) {
                delay(SPEED_POLL_MS)
                waited += SPEED_POLL_MS
                if (statusSubtitlesOn(client) == on) {
                    subtitleAskedOn = null
                    return@launch
                }
            }
            val askedAgain = subtitleAskedOn == on
            subtitleAskedOn = on
            if (!askedAgain || subtitleRefusalSaid) return@launch
            subtitleRefusalSaid = true
            appContext?.let {
                Toast.makeText(it, it.stringResource(AYMR.strings.cast_subs_refused), Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** Whether the receiver says its subtitle track is the active one. */
    private fun statusSubtitlesOn(client: RemoteMediaClient): Boolean =
        client.mediaStatus?.activeTrackIds?.contains(SUBTITLE_TRACK_ID) == true

    fun stop() {
        // A cast he ended himself is not a cast that stopped without him: nothing is left to offer.
        castGeneration++
        clearSubtitleSession()
        runCatching { Injekt.get<CastRecord>().clear() }
        val dlna = dlnaSession
        if (dlna != null) {
            // The X: the cast is over, not being handed to another set.
            endDlna(dlna, castOver = true)
        } else {
            // A Chromecast is settled before the session is ended and the state below is cleared:
            // ending the session fires onSessionEnded, which is where the last position is written
            // and the phone picks up where the TV was - and it found item, queue and castFromPlayer
            // already nulled, so neither happened. A DLNA cast settles in endDlna, above.
            settleGoogleEnd()
        }
        // Whatever the bar is showing goes with the cast, even when no session is left to end: a bar
        // with nothing behind it could not be cleared at all, because only endDlna and the end of a
        // Google session ever cleared it.
        CastStatusHolder.state.value = null
        CastStatusHolder.connecting.value = null
        item = null
        queue = null
        // The series the queue belonged to goes with the cast: the next one resolves its own.
        ownQueue = null
        ownQueueAnimeId = null
        castFromPlayer = false
        val context = appContext ?: return
        // The other side is ended as well. The app keeps one target, but a session that was left
        // over from before that rule must not stay connected with no bar to control it - which is
        // what happened when a Chromecast was connected beside a running DLNA cast and the X was
        // pressed: it ended the set and left the Chromecast playing.
        runCatching { CastContext.getSharedInstance(context).sessionManager.endCurrentSession(true) }
        // A cast that was still connecting leaves the same line behind as a playing one.
        CastStatusHolder.connecting.value = null
        googleMuted = false
        googleVolumeBeforeMute = null
        stopGoogleRelay()
        CastNotificationService.stop(context)
    }

    /** Ends a DLNA cast: the set, the stream it was given, and everything the bar shows about it. */
    private fun endDlna(dlna: DlnaSession, castOver: Boolean) {
        castGeneration++
        clearSubtitleSession()
        settleCastProgress(castOver)
        dlnaSession = null
        dlnaJob?.cancel()
        dlnaJob = null
        // Marked before the coroutine is launched: a press in flight lets go of the set at its next
        // step instead of holding the cast open for the rest of a switch.
        dlna.end()
        scope.launch {
            runCatching { dlna.stop() }
            dlna.close()
        }
        CastStatusHolder.state.value = null
        CastStatusHolder.connecting.value = null
        // The card in the shade goes with the cast, from wherever it was unlinked: a card left
        // behind is a cast that looks alive after it ended.
        appContext?.let { CastNotificationService.stop(it) }
        val resumeOnPhone = castFromPlayer
        val position = lastDlnaPosition
        val episodeOnTv = item?.episodeId
        lastDlnaPosition = 0L
        lastDlnaDuration = 0L
        item = null
        queue = null
        // The series the queue belonged to goes with the cast: the next one resolves its own.
        ownQueue = null
        ownQueueAnimeId = null
        castFromPlayer = false
        if (resumeOnPhone && episodeOnTv != null) bridge?.resumeLocalAt(episodeOnTv, position)
        googleMuted = false
        googleVolumeBeforeMute = null
    }

    override fun onSessionStarted(session: CastSession, sessionId: String) {
        attach(session)
    }

    override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
        attach(session)
    }

    override fun onSessionStarting(session: CastSession) {}

    override fun onSessionStartFailed(session: CastSession, error: Int) {
        CastStatusHolder.connecting.value = null
    }

    override fun onSessionEnding(session: CastSession) {
        positionOnEnd = runCatching { session.remoteMediaClient?.approximateStreamPosition ?: 0L }
            .getOrDefault(0L)
    }

    override fun onSessionEnded(session: CastSession, error: Int) {
        runCatching { session.remoteMediaClient?.removeListener(mediaListener) }
        stopGoogleRelay()
        // A DLNA set that took over from this session is the cast now: this ending is not its
        // ending, and clearing the state here blanked a set that was still playing, with the record
        // of it thrown away in the same breath.
        // The subtitle choice belonged to the session that is ending, whichever way it ended.
        clearSubtitleSession()
        if (dlnaSession != null) return
        // The session ended without this app asking for it - the remote, or the receiver closing it -
        // so the cast is over and the record of it goes with it. When he ends it himself this has
        // already been cleared by stop(), and clearing it twice costs nothing.
        runCatching { Injekt.get<CastRecord>().clear() }
        val position = positionOnEnd
        positionOnEnd = 0L
        // Settle the last position the receiver reported, so an episode watched on a Chromecast is
        // saved the same way one watched on a DLNA set is.
        val duration = CastStatusHolder.state.value?.durationMs ?: 0L
        // Read before anything is cleared: the launch below runs after this function has put the cast
        // down, and a flag read in there would always say the phone is not resuming.
        val resumeOnPhone = castFromPlayer && position > 0L
        item?.let { current ->
            if (position > 0L) {
                scope.launch {
                    settleCastEnd(current, position, duration, resumeRequested = resumeOnPhone, castOver = true)
                }
            }
        }
        CastStatusHolder.state.value = null
        CastStatusHolder.connecting.value = null
        // The card in the shade goes with the cast, ended from here or from the television. Its own
        // way out reads isConnected at that instant, and the session manager has not always let go
        // of the session by then - so a cast ended from the TV side could leave a placeholder card
        // behind with nothing playing.
        appContext?.let { CastNotificationService.stop(it) }
        val episodeOnTv = item?.episodeId
        item = null
        queue = null
        // The series the queue belonged to goes with the cast: the next one resolves its own.
        ownQueue = null
        ownQueueAnimeId = null
        castFromPlayer = false
        if (resumeOnPhone && episodeOnTv != null) bridge?.resumeLocalAt(episodeOnTv, position)
    }

    override fun onSessionResuming(session: CastSession, sessionId: String) {}

    override fun onSessionResumeFailed(session: CastSession, error: Int) {}

    override fun onSessionSuspended(session: CastSession, reason: Int) {}

    private fun attach(session: CastSession) {
        runCatching { session.remoteMediaClient?.addListener(mediaListener) }
        CastStatusHolder.connecting.value = null
        // One target: a DLNA set that is playing is ended when a Chromecast session comes up, so the
        // bar, the auto-advance and the X all speak about the same television. Two connected at once
        // meant auto-advance fed the Chromecast while the bar drove the set.
        // What the set is playing, kept across its ending: a Chromecast taking over carries the cast
        // on, and ending the set clears the item, the queue and the flag it was cast with.
        val itemOnSet = item
        val queueOnSet = queue
        val setCastFromPlayer = castFromPlayer
        dlnaSession?.let { set ->
            // A Chromecast is taking over: the set is being replaced, not the cast ended.
            endDlna(set, castOver = false)
            scope.launch {
                runCatching { set.stop() }
                set.close()
            }
        }
        // A cast that is already running keeps what it is playing; a fresh session takes the
        // player's episode when the player is the one that asked for it.
        if (item != null) {
            publishStatus()
            return
        }
        if (itemOnSet != null) {
            // A Chromecast took over from a set that was playing: the same episode goes to the new
            // screen. The player screen can be closed by then, so the player has nothing to hand
            // over - and the cast used to end right here, the set stopped and nothing sent.
            if (!cast(itemOnSet, queueOnSet, fromPlayer = setCastFromPlayer)) {
                lastRefusal?.let { showRefusal(it) }
            }
            return
        }
        // A cast this process no longer has an item for: the session outlived the process that
        // started it, so the card in the shade stayed on its placeholder and the bar had nothing to
        // show while the television went on playing. Rebuilt from what the receiver itself reports.
        if (item == null) {
            itemFromSession(session)?.let { rebuilt ->
                item = rebuilt
                publishStatus()
                return
            }
        }
        val playerBridge = bridge
        val fromPlayer = playerBridge?.currentItem()
        if (fromPlayer == null) {
            playerBridge?.onNothingToCast()
            return
        }
        if (!cast(fromPlayer, playerQueue, fromPlayer = true)) {
            // A cast started from the player has no other screen to report on, so it is said here.
            lastRefusal?.let { showRefusal(it) }
        }
    }

    /**
     * The cast a session is already running, put back into an item.
     *
     * Everything here comes from the receiver: the title and subtitle this app wrote into the load's
     * metadata, the poster, the stream it is playing and how far in it is. What the receiver cannot
     * say is which anime and episode these were, so those stay unknown - nothing is marked watched
     * and nothing offers a next episode - rather than invented. The queue went with the process.
     */
    private fun itemFromSession(session: CastSession): CastItem? {
        val client = session.remoteMediaClient ?: return null
        val info = client.mediaInfo ?: return null
        val url = info.contentId?.takeIf { it.isNotBlank() } ?: return null
        val metadata = info.metadata
        val title = metadata?.getString(MediaMetadata.KEY_TITLE).orEmpty()
        val subtitle = metadata?.getString(MediaMetadata.KEY_SUBTITLE).orEmpty()
        if (title.isBlank() && subtitle.isBlank()) return null
        return CastItem(
            animeId = 0L,
            animeTitle = title.ifBlank { subtitle },
            posterUrl = metadata?.images?.firstOrNull()?.url?.toString(),
            seasonNumber = null,
            episodeId = 0L,
            // The subtitle the load carried, kept whole: composing one again from numbers that are
            // not known here would say something else.
            episodeName = subtitle,
            episodeNumber = -1.0,
            video = Video(videoUrl = url),
            positionMs = client.approximateStreamPosition,
            durationMs = info.streamDuration,
        )
    }

    /**
     * A session came up while the player had nothing to send, and the player is asking again now
     * that it has a video.
     *
     * Picking the TV before the episode resolved used to end there: the session connected, nothing
     * was sent, no bar appeared and nothing was said - and pressing cast again did nothing, because
     * the attach only runs when a session starts.
     */
    fun castFromPlayerWhenReady() {
        if (item != null) return
        val playerBridge = bridge ?: return
        val fromPlayer = playerBridge.currentItem() ?: return
        if (!cast(fromPlayer, playerQueue, fromPlayer = true)) {
            lastRefusal?.let { showRefusal(it) }
        }
    }

    private fun currentSession(): CastSession? = runCatching {
        castContext?.sessionManager?.currentCastSession
    }.getOrNull()

    private fun currentClient(): RemoteMediaClient? = currentSession()?.remoteMediaClient

    private fun publishStatus() {
        val context = appContext ?: return
        val session = currentSession() ?: return
        val client = session.remoteMediaClient ?: return
        val status = client.mediaStatus ?: return
        val current = item ?: return
        // The receiver's own length when it has one, and the length the phone knows otherwise: a
        // live playlist carries none, and 0:00 took the scrubber, the end-of-episode and the watched
        // mark with it.
        val duration = status.mediaInfo?.streamDuration?.takeIf { it > 0L } ?: current.durationMs

        CastStatusHolder.state.value = CastStatus(
            deviceName = session.castDevice?.friendlyName.orEmpty(),
            title = current.animeTitle,
            subtitle = subtitleOf(context, current),
            positionMs = client.approximateStreamPosition,
            durationMs = duration,
            episodeId = current.episodeId,
            canSwitch = queueInUse() != null,
            playing = status.playerState == MediaStatus.PLAYER_STATE_PLAYING,
            volume = session.volume.toFloat(),
            muted = googleMuted,
            posterUrl = current.posterUrl,
            // What the set says it is playing at, not what it was asked for: a receiver that
            // refused the request goes on reporting its own rate, and that is the number the
            // control shows.
            playbackRate = status.playbackRate.toFloat(),
            // The receiver's own answer, both of them: whether it holds a track at all, and whether it
            // says that track is the active one.
            subtitleTrackLoaded = subtitleTrackSent,
            subtitlesOn = status.activeTrackIds?.contains(SUBTITLE_TRACK_ID) == true,
            // A Chromecast takes a rate. Said explicitly rather than left to the default, which is
            // false so that a cast that never passes it is shown as unable to change speed.
            speedSupported = true,
            // The sound is only ever taken down on the way through this phone's relay, and a
            // Chromecast fetches the link itself: no level can be applied here at all. The row is
            // not offered on this cast and the number stays at 100, so nothing moves a value that
            // does nothing. What a DLNA cast set is not shown here either: it belongs to that cast.
            gainPercent = 100,
            gainMode = "OFF",
            gainUnsupported = true,
            gainAvailable = false,
        )

        val finished = status.playerState == MediaStatus.PLAYER_STATE_IDLE &&
            status.idleReason == MediaStatus.IDLE_REASON_FINISHED
        // A Chromecast episode is saved the same way a DLNA one is, so history and the rows see it.
        saveProgressIfDue(current, client.approximateStreamPosition, duration)
        checkEnd(client.approximateStreamPosition, duration, finished)
    }

    /** The end of an episode, however it is being cast: it is acted on once, not on every report. */
    private fun checkEnd(positionMs: Long, durationMs: Long, finished: Boolean) {
        // The receiver saying the media finished is the end, and it is the only end that does not
        // need a length: an episode that was never played has none stored, and returning on that
        // first meant even IDLE_REASON_FINISHED was thrown away - the episode stayed unwatched and
        // the next one was never sent.
        if (finished) {
            advance()
            return
        }
        if (durationMs <= 0L) return
        // The watched threshold is where an episode counts as watched, not where it ends. Using it
        // here handed the TV the next episode with the last stretch of this one never watched; on
        // the phone the same number only sets the flag. The cast's own end decides, and the flag is
        // written there and only there: saveCastProgress keeps the position and leaves seen alone,
        // and settleCastEnd asks the threshold of the position the cast ended on.
        if (positionMs >= durationMs - END_TOLERANCE_MS) advance()
    }

    /** The TV reached the end: mark it watched and send the next episode, from any screen. */
    private fun advance() {
        if (advancing) return
        // The other direction of the same race: an episode ending while a press is opening another
        // one would send the set two links.
        if (switchInFlight || handoverInFlight) return
        // The end of an episode is never acted on while the set is being moved onto a copy: the
        // numbers that arrive in that moment are about a file that has not started yet.
        if (dlnaSession?.switching == true) return
        val current = item ?: return
        // The end of one episode arrives on every status report until something else is sent. Acting
        // once keeps the watched mark from being written again and again, and keeps a last episode
        // from asking for a next one it does not have on every report.
        if (advancedEpisodeId == current.episodeId) return
        // The queue can be the player's, and the player can be closed while the TV keeps playing.
        // The episode on the TV ended either way, so the mark is written without a queue at all;
        // moving on needs one, and the controller resolves its own when the player's is gone.
        val castQueue = queueInUse()
        advancedEpisodeId = current.episodeId
        advancing = true
        // Incognito keeps nothing: the watched flag and the history line the end of an episode
        // writes are writes like any other. The next episode is still sent - the TV keeps playing -
        // and nothing about this one is recorded.
        val keepNothing = basePreferences.incognitoMode().get()
        scope.launch {
            try {
                if (!keepNothing) {
                    if (castQueue != null) {
                        runCatching { castQueue.markWatched(current) }
                            .onFailure { logcat(LogPriority.ERROR, it) { "Cast could not mark the episode watched" } }
                    } else {
                        runCatching { updateEpisode.await(EpisodeUpdate(id = current.episodeId, seen = true)) }
                            .onFailure { logcat(LogPriority.ERROR, it) { "Cast could not mark the episode watched" } }
                    }
                    // The rest of the end-of-episode work - the trackers, the deletion after
                    // watching - is the player's, and it runs from the same place the phone's own
                    // end does.
                    deliverEnd(current)
                }
                // Auto-play is a setting, not a side effect of where the cast was started: the
                // phone's own end reads it, and the TV's end used to advance whatever it said - with
                // auto-play off, an episode that finished on the television pulled the next one in.
                val next = if (playerPreferences.autoplayEnabled().get()) {
                    castQueue?.let { runCatching { it.next(current) }.getOrNull() }
                } else {
                    null
                }
                if (next != null && !cast(next, castQueue, fromPlayer = castFromPlayer)) {
                    // The next episode was refused - a container the receiver cannot decode, a relay
                    // that could not publish - and the refusal used to be dropped here, so the cast
                    // simply stopped advancing and said nothing.
                    lastRefusal?.let { showRefusal(it) }
                }
            } finally {
                advancing = false
            }
        }
    }

    // ====== DLNA ======

    /** A Chromecast has no mute of its own: its silence is its volume at zero. */
    private var googleMuted = false

    /** The volume a Chromecast had before it was muted, put back when it is unmuted. */
    private var googleVolumeBeforeMute: Float? = null

    /** One relay for the casts that go out over Google Cast; a DLNA session keeps its own. */
    private var googleRelay: DlnaRelay? = null

    /** Serves a downloaded file to a TV from the phone, and hands back the address it can fetch. */
    private fun relayedFileUrl(context: Context, url: String, mimeType: String): String? {
        // The TV fetches the file from this phone's own address on the network, so with no address
        // there is nothing to publish and the reason is kept for the screen that asked.
        if (lanAddressOf(context) == null) {
            relayRefusal = CastRefusal(CastRefusal.Reason.NO_NETWORK)
            return null
        }
        val relay = googleRelay
            ?: DlnaRelay(context.applicationContext, Injekt.get<NetworkHelper>().client).also { googleRelay = it }
        val published = relay.publishFile(Uri.parse(url), mimeType)
        relayRefusal = if (published == null) CastRefusal(CastRefusal.Reason.RELAY_FAILED) else null
        return published
    }

    /**
     * Publishes a link this phone serves to itself - the download being watched as it grows - so the
     * receiver is given this phone's address on the network instead of the loopback one it cannot
     * reach.
     */
    private fun relayedOwnUrl(context: Context, url: String, headers: Headers?): String? {
        if (lanAddressOf(context) == null) {
            relayRefusal = CastRefusal(CastRefusal.Reason.NO_NETWORK)
            return null
        }
        val relay = googleRelay
            ?: DlnaRelay(context.applicationContext, Injekt.get<NetworkHelper>().client).also { googleRelay = it }
        // A loopback link is the player's own and is published without the internet-only gate; a
        // source link keeps that gate, so a playlist from a hostile source still cannot reach this
        // phone's services through the relay.
        val published = if (CastStreams.isLoopback(url)) {
            relay.publishOwn(url, headers)
        } else {
            relay.publish(url, headers)
        }
        relayRefusal = if (published == null) CastRefusal(CastRefusal.Reason.RELAY_FAILED) else null
        return published
    }

    /**
     * Writes the last position a Chromecast reported and puts the phone back where the TV was.
     *
     * Called by [stop] before it clears anything, and the same work [onSessionEnded] does for a cast
     * that ends from the other side. Both run only once, because whichever comes second finds the
     * item and castFromPlayer already cleared.
     */
    private fun settleGoogleEnd() {
        val current = item ?: return
        val position = runCatching { currentClient()?.approximateStreamPosition ?: 0L }.getOrDefault(0L)
        val duration = CastStatusHolder.state.value?.durationMs ?: 0L
        val willResume = castFromPlayer && position > 0L
        if (position > 0L) {
            scope.launch {
                settleCastEnd(current, position, duration, resumeRequested = willResume, castOver = true)
            }
        }
        if (willResume) bridge?.resumeLocalAt(current.episodeId, position)
    }

    /** Stops the file server a Google Cast used, so the phone serves nothing once the cast ends. */
    private fun stopGoogleRelay() {
        val relay = googleRelay ?: return
        googleRelay = null
        runCatching { relay.stop() }
        relay.clear()
    }

    /** The TVs on this network that can be cast to. Empty when none answered. */
    suspend fun discoverDlna(): List<DlnaDevice> =
        runCatching { DlnaDiscovery.discover(Injekt.get<NetworkHelper>().client) }.getOrDefault(emptyList())

    /**
     * Connects to a DLNA set and sends it [newItem]. The failure is what the picker shows: the set
     * was not reachable, or it refused the stream.
     */
    suspend fun connectDlna(
        device: DlnaDevice,
        newItem: CastItem,
        castQueue: CastQueue?,
        fromPlayer: Boolean = false,
    ): Result<Unit> {
        val context = appContext ?: return Result.failure(IllegalStateException("Cast is not ready yet"))
        // The switch is a feature switch, not only a hidden button: nothing connects a set with it
        // off, however the picker was reached.
        if (!Injekt.get<FeaturePreferences>().cast().get()) {
            return Result.failure(IllegalStateException("Casting is turned off"))
        }
        // One target: a Chromecast session that is up is ended when a set is picked here, or both
        // stay connected and the app drives one while the other is still playing.
        runCatching { CastContext.getSharedInstance(context).sessionManager.endCurrentSession(true) }
        stopGoogleRelay()
        dlnaJob?.cancel()
        dlnaJob = null
        // The set that is being replaced is ended the way the bar's X ends it: the session, the item,
        // the queue and the bar all go, and the set is told to stop. Closing the session alone left
        // a bar showing the old episode with no session behind it - play, pause, seek and volume all
        // fell through to the absent Google path, the scrubber still moved, and the X could not
        // clear it because nothing that clears the state ever ran.
        // A new set is being handed the episode: the cast continues on it.
        dlnaSession?.let { endDlna(it, castOver = false) }
        dlnaSession = null

        val session = DlnaSession(context, device, Injekt.get<NetworkHelper>().client)
        // Before the set is handed anything: the level of the cast before this one must not be in
        // the stream this one starts on.
        resetCastLevel()
        CastStatusHolder.connecting.value = device.friendlyName
        // The picker is cancelled by tapping outside it, which cancels this call in the middle of
        // the connect. The line and the session were cleared after the await, so that tap left the
        // "connecting" bar on screen for good and a session that was never closed.
        var handedOver = false
        val generation = castGeneration
        try {
            val started = withContext(Dispatchers.IO) {
                runCatching {
                    session.start(newItem.video, newItem.animeTitle, newItem.positionMs, newItem.episodeId)
                }.getOrDefault(false)
            }
            // The cast was ended while the set was being handed the episode: adopting the session
            // here would put back a cast he ended, and the finally below closes the session it
            // opened.
            if (generation != castGeneration) return Result.success(Unit)
            if (!started) {
                // The set's own refusal is what says whether it could not read the file, could not
                // decode it, or would not take the link at all.
                return Result.failure(CastRefusedException(dlnaRefusal(session)))
            }
            dlnaSession = session
            rememberCast(newItem, castQueue, fromPlayer)
            startDlnaPolling()
            handedOver = true
            return Result.success(Unit)
        } finally {
            if (!handedOver) {
                CastStatusHolder.connecting.value = null
                // Closing talks to the set, and a cancelled coroutine would stop at the first
                // suspension: the cleanup has to run to the end even so.
                withContext(NonCancellable) { runCatching { session.close() } }
            }
        }
    }

    /** Sends [newItem] to whatever TV is connected already, Google Cast or DLNA. */
    suspend fun sendToConnected(
        newItem: CastItem,
        castQueue: CastQueue?,
        fromPlayer: Boolean = false,
    ): Result<Unit> {
        val dlna = dlnaSession
        if (dlna != null) {
            // The sheet's Send now stays enabled for the whole send, which for a set is ten to twenty
            // seconds, and this is the third entry point that hands a connected set a new link - the
            // bar's next and the shade's next are the other two, and both are guarded. Two starts on
            // one session stop each other (the second SetAVTransportURI stops the first and the
            // second Play wins, so the episode restarts), one start's end clears the other's single
            // `switching` flag, and two rememberCast and two polls race over the record. A second
            // press while one is in flight is ignored, which is what makes one `switching` per
            // session enough.
            // Pressing Send while another handover is in flight sent nothing, and the sheet said
            // "sent" for an episode that never left. A refusal it can show is the honest answer.
            if (handoverInFlight) {
                val refusal = CastRefusal(CastRefusal.Reason.BUSY)
                lastRefusal = refusal
                return Result.failure(CastRefusedException(refusal))
            }
            handoverInFlight = true
            try {
                // The set keeps what it is playing until the new episode is taken, and it stops on its
                // way there: a refusal has to put that episode back, the same way the player's own path
                // does, or the television is left on nothing while the bar still shows the old episode.
                val previous = item?.let {
                    PreviousCast(
                        it,
                        queue,
                        castFromPlayer,
                        lastDlnaPosition,
                        lastDlnaDuration,
                        lastDlnaPlaying,
                        advancedEpisodeId,
                        CastStatusHolder.state.value?.gainPercent ?: DlnaAudioGain.percent,
                        CastStatusHolder.state.value?.gainMode ?: "OFF",
                    )
                }
                resetCastLevel()
                val started = withContext(Dispatchers.IO) {
                    runCatching {
                        dlna.start(newItem.video, newItem.animeTitle, newItem.positionMs, newItem.episodeId)
                    }.getOrDefault(false)
                }
                // The cast can be ended while the set is loading the episode - the shade's stop, or the
                // bar's X - and endDlna has already stopped the set, cleared and nulled the relay, and
                // cleared the item, the record and the bar. Remembering or restoring after that put the
                // cast back for a cast he ended, and starting the previous episode built a new relay on
                // the closed session, so the TV played an episode nobody was serving. Nothing to report
                // either: a refusal here would name a set that never refused.
                if (dlnaSession !== dlna) return Result.success(Unit)
                if (!started) {
                    val refusal = dlnaRefusal(dlna)
                    lastRefusal = refusal
                    restorePrevious(dlna, previous)
                    return Result.failure(CastRefusedException(refusal))
                }
                rememberCast(newItem, castQueue, fromPlayer)
                startDlnaPolling()
                return Result.success(Unit)
            } finally {
                handoverInFlight = false
            }
        }
        val context = appContext ?: return Result.failure(IllegalStateException("Cast is not ready yet"))
        if (CastSender.currentSession(context)?.remoteMediaClient == null) {
            return Result.failure(IllegalStateException("No TV is connected"))
        }
        if (!cast(newItem, castQueue, fromPlayer)) {
            return Result.failure(CastRefusedException(lastRefusal ?: CastRefusal(CastRefusal.Reason.RELAY_FAILED)))
        }
        // cast() only says the load was asked for. The screen that called this says the episode was
        // sent, so it waits for the receiver's own answer first: "sent to the TV" followed by a
        // refusal was two things said about the same press.
        val answer = pendingLoad
        // A receiver that never answers is not a receiver that took it. The timeout used to fold
        // into the same null as a success, so a TV that said nothing at all was reported as sent.
        val answered = answer != null &&
            withTimeoutOrNull(LOAD_ANSWER_TIMEOUT_MS) {
                answer.await()
                true
            } == true
        if (!answered) {
            return Result.failure(CastRefusedException(CastRefusal(CastRefusal.Reason.SET_REFUSED)))
        }
        val refusal = answer?.getCompleted()
        return if (refusal == null) {
            Result.success(Unit)
        } else {
            Result.failure(CastRefusedException(refusal))
        }
    }

    private suspend fun sendToDlna(
        session: DlnaSession,
        newItem: CastItem,
        castQueue: CastQueue?,
        fromPlayer: Boolean,
        previous: PreviousCast?,
    ): Boolean {
        CastStatusHolder.connecting.value = session.deviceName
        val started = withContext(Dispatchers.IO) {
            runCatching {
                session.start(newItem.video, newItem.animeTitle, newItem.positionMs, newItem.episodeId)
            }.getOrDefault(false)
        }
        CastStatusHolder.connecting.value = null
        // The X can end the cast while the set is still loading the episode - this waits seconds,
        // and stop() has already cleared item, the cast record and the card. Remembering now put all
        // three back for a cast he ended: a phantom card for a minute and a half, «your cast
        // stopped, carry on» on the next launch for a cast that was never lost, and a cast button
        // that answers nothing until a restart. The poll cannot correct it either - it breaks on its
        // first pass because dlnaSession is null. The refusal path is closed for the same reason:
        // endDlna's close() nulls the relay, so starting the previous episode on that closed session
        // makes a relay nobody owns.
        if (dlnaSession !== session) return false
        if (started) {
            // The record moves before the poll starts, not after. startDlnaPolling runs on
            // Main.immediate and reads item on its first pass, so with the remember after it the
            // loop read the previous episode and wrote the new episode's position and length into
            // it, plus a history line. connectDlna and sendToConnected already remember before they
            // poll.
            rememberCast(newItem, castQueue, fromPlayer)
            startDlnaPolling()
            return true
        }
        // The set took nothing, and it stopped what it was playing on its way here. The bar used to
        // be blanked and the refusal never said, so the episode was left recorded as if it had
        // played while the television sat on nothing.
        val refusal = dlnaRefusal(session)
        lastRefusal = refusal
        restorePrevious(session, previous)
        // Said whatever started the cast. A DLNA set answers after cast() has already returned
        // true, so the bar's next/previous - which is only told by that answer - had nothing to
        // report and the press looked like it did nothing at all. Only the player's own path used
        // to be allowed to say it.
        showRefusal(refusal)
        return false
    }

    /**
     * Puts back what the set was playing before it refused the episode it was handed, or ends the
     * cast when there was nothing on it. Both ways of handing a set an episode end up here, so the
     * two agree on what a refusal leaves behind.
     */
    private suspend fun restorePrevious(session: DlnaSession, previous: PreviousCast?) {
        val before = previous
        // The only path that awaits twice: the set is put back and then polled. If the cast was ended
        // while that was happening, nothing here is written - no item, no record, no poll, and no
        // second endDlna - and the closed session is left alone. Writing it put the bar, the record
        // and the card back for a cast he ended, and streamUrl on a closed session builds a new relay,
        // so the TV was handed a working URL for the episode he had just ended and played it again.
        if (dlnaSession !== session) return
        val restored = before != null &&
            withContext(Dispatchers.IO) {
                runCatching {
                    session.start(before.item.video, before.item.animeTitle, before.positionMs, before.item.episodeId)
                }.getOrDefault(false)
            }
        if (before != null && restored) {
            // The episode that was on the set is on it again, so the cast is that one, and the bar
            // keeps showing what the television is really playing.
            item = before.item
            queue = before.queue
            castFromPlayer = before.fromPlayer
            // The length and the state go back too: the bar was left showing the refused episode's
            // numbers, and the next poll's "stopped near the end" test read a length that belonged
            // to nothing.
            lastDlnaPosition = before.positionMs
            lastDlnaDuration = before.durationMs
            lastDlnaPlaying = before.playing
            missedDlnaReports = 0
        lastDlnaAnswerAt = System.currentTimeMillis()
            // The marker that says this episode's end was already acted on goes back as well.
            // rememberCast cleared it when the refused episode was handed over, so the next poll saw
            // the position at the end again and advanced once more: a refusal toast every second,
            // the watched mark and the end-of-episode work re-run each time - which deletes a
            // downloaded episode when remove-after-marked-as-read is on.
            advancedEpisodeId = before.advancedEpisodeId
            // And the level: start() resets it to 100 for the new episode, so a refusal that put the
            // old one back left the television at full volume with the bar showing the level he set.
            // The bar is put back with it: resetCastLevel wrote 100 there before the set was handed
            // the refused episode, and the poll keeps republishing whatever the state holds.
            if (before.gainPercent < 100) {
                // The level is put back the way it was being taken off, not assumed to be the phone's
                // own: setQuiet asks the set again when that is how it was done. The number and the
                // word are the session's own answers - a Quiet name written into gainMode matched no
                // branch in the bar, so a refused episode change left the row with no line at all
                // until the next poll overwrote it.
                runCatching { session.setQuiet(before.gainPercent) }
                CastStatusHolder.state.value = CastStatusHolder.state.value?.copy(
                    gainPercent = session.appliedLevel(),
                    gainMode = session.gainStage(),
                )
            }
            if (!basePreferences.incognitoMode().get()) {
                runCatching { Injekt.get<CastRecord>().save(castRecordOf(before.item)) }
            }
            startDlnaPolling()
        } else {
            // There was nothing to go back to: this cast ends here, with the record of it, rather
            // than leaving a bar and a card for an episode the set never took.
            runCatching { Injekt.get<CastRecord>().clear() }
            // The position is not moved onto the refused episode's second. endDlna settles the
            // episode that is still in item - the one that was playing - and lastDlnaPosition is
            // that episode's own last reading from the poll; the poll writes nothing while the set
            // is switching, so it cannot belong to the refused one. Writing the refused episode's
            // second here put it into the old episode's saved progress and could mark the old one
            // watched on a second it never reached, and resumed the phone at that second too.
            endDlna(session, castOver = true)
        }
    }

    /** Reads where the TV is and what it is doing, so the bar shows the set and not a guess. */
    private fun startDlnaPolling() {
        dlnaJob?.cancel()
        dlnaJob = scope.launch {
            var tick = 0
            var unanswered = 0
            var stopped = 0
            // How much of the stream the producer has written, and when that last moved. A stream
            // that stops advancing is a stream that has died, and this is the only figure that says
            // so whatever the set reports about its own transport.
            var producedMs = 0L
            var producedStillAt = System.currentTimeMillis()
            var streamGeneration = -1
            while (isActive) {
                val session = dlnaSession ?: break
                val current = item ?: break
                val transport = runCatching { session.transport() }.getOrNull()
                val position = runCatching { session.position() }.getOrNull()
                // While the set is being moved onto a copy of the file its answers are about a link
                // that is not playing yet: a zero position, or a length read before the file is open.
                // Taking them dragged the bar back to the start, and a length that was still being
                // read put the position past the end - which is what marked an episode finished.
                val switching = session.switching
                // A set that has been switched off or left the network stops answering, and the cast
                // ends there instead of polling a TV that is gone. A set that is being handed another
                // link stops answering too, while it loads it, and that is not the same thing: those
                // polls used to count, so enabling the level - which moves the set onto a stream this
                // phone makes - ended the whole cast a few seconds in, with the television left on
                // nothing. A switch is not a set that has gone, however long the set takes to answer.
                // A set that answers with a state this app does not know is not answering: it froze
                // the producer by leaving its paused flag alone, and nothing else here would ever
                // notice - the stall test skips it, and it is not STOPPED. A run of those counts as a
                // set that has gone, so a television answering a vendor value for ever ends the cast
                // instead of freezing the picture with the bar still showing a level.
                val answeredState = transport != null && transport != DlnaTransport.UNKNOWN
                unanswered = if (!switching && !answeredState && position == null) unanswered + 1 else 0
                if (unanswered >= DLNA_UNANSWERED_LIMIT) {
                    endDlnaBecauseGone(session)
                    break
                }
                val reportedPosition = position?.positionMs?.takeIf { it > 0L && !switching }
                val reportedDuration = position?.durationMs?.takeIf { it > 0L && !switching }
                if (reportedPosition != null) lastDlnaPosition = reportedPosition
                // A stream this phone is still making has no length yet: the set is given a playlist
                // whose length is whatever exists so far - a sliding window with no PLAYLIST-TYPE at all,
                // see LiveCastGain.writePlaylist, which deliberately does not declare EVENT - and the
                // producer is paced twenty seconds ahead, so the first length it reports is about twenty
                // seconds. Taking it
                // as the episode's length made the end test fire at eighteen seconds - the episode
                // marked watched, its position written there, the next one sent, and with
                // remove-after-marked-as-read on, the download deleted.
                val liveStream = session.liveStream
                if (reportedDuration != null && !liveStream) {
                    // A length that disagrees with the one this episode has been reporting is a set
                    // still reading a file, not a shorter episode.
                    val known = lastDlnaDuration
                    if (known <= 0L || abs(reportedDuration - known) <= known / 20) {
                        lastDlnaDuration = reportedDuration
                    }
                }
                // Whether he had the cast paused before this poll, read before anything below is
                // allowed to change it: a resume has to put the stall clock back, or the pause itself
                // counts as time the producer was stuck.
                if (transport != null && transport != DlnaTransport.UNKNOWN) {
                    lastDlnaPlaying = transport == DlnaTransport.PLAYING
                    // The set can be paused from its own remote, and the stream being made has to
                    // hear it or it keeps writing segments nobody is reading.
                    session.notePlaying(lastDlnaPlaying)
                    // A set says PAUSED_PLAYBACK, not PAUSED: read as a raw string it was never true, so a
                    // pause from the television's own remote was not a pause here at all - the producer
                    // froze, the stall test saw nothing and the recovery put the set back on the source
                    // link at 100% twenty seconds later, playing on by itself.
                    //
                    // Not while the set is being moved: the answers in that moment are about a link that
                    // is not playing yet, and a switch has already decided whether the cast is paused.
                    if (!switching) session.notePaused(transport == DlnaTransport.PAUSED)
                }
                // The pause is over: the clock starts again from the resume itself, stamped by the
                // owner of the stream rather than inferred here. A resume from the bar, the
                // notification or the player never passes through this poll, so a local "it was paused
                // last time" would miss exactly the case that hurt: he pauses for a minute, presses
                // play, and the first poll finds a clock that has been running the whole time.
                if (session.liveResumedAt > producedStillAt) producedStillAt = session.liveResumedAt
                // The set's own length when it reports one, and the length the phone knows
                // otherwise: a live playlist carries none, and with 0 here the bar sat at 0:00, the
                // scrubber was dead, the end of the episode was never reached and a set that
                // stopped near it was treated as a set that had gone.
                val knownDuration = if (liveStream) {
                    // The length the phone knows, never the one the set is reading out of a playlist
                    // that is still growing.
                    current.durationMs
                } else {
                    lastDlnaDuration.takeIf { it > 0L } ?: current.durationMs
                }

                // The producer's own figure, and whether it has stopped moving. A set can answer
                // anything at all about a stream that has died: STOPPED, TRANSITIONING,
                // NO_MEDIA_PRESENT, or PLAYING over a file that stopped growing. Recovery used to be
                // reachable only from inside the STOPPED branch below, so none of the others ever
                // reached it: the television sat on its loading screen with the bar frozen until he
                // pressed X.
                val producedNow = if (liveStream) session.liveProducedMs else 0L
                // A new stream is a new producer: its figure says nothing about the one before, and
                // the clock has to start again with it - a stream that begins on a segment boundary
                // otherwise inherits the previous answer and looks stalled at once.
                if (session.liveGeneration != streamGeneration) {
                    streamGeneration = session.liveGeneration
                    producedMs = producedNow
                    producedStillAt = System.currentTimeMillis()
                }
                if (producedNow != producedMs) {
                    producedMs = producedNow
                    producedStillAt = System.currentTimeMillis()
                }
                val producerFinished = liveStream && (session.liveFinished || session.liveProducerDone)
                // A set that asks for a segment this phone has deleted is stuck: it is reading a
                // window that has moved past it, or it has wound back past what is left. Nothing in
                // the producer shows that, so the relay counts the asks and two of them are the set
                // insisting rather than one stale read.
                val goneNow = if (liveStream) session.liveMissedSegments else 0
                // A pause he made is not a stall: nothing is produced while the set is paused, and
                // that includes the pause the app itself made - the producer is frozen on purpose,
                // and a set that answers TRANSITIONING or NO_MEDIA_PRESENT while paused used to
                // "recover" twenty seconds later, dropping the level for a cast he had only paused.
                // A pause he made is not a set that has gone either, so the STOPPED count below is
                // held off by the same flag.
                val producerStalled = liveStream &&
                    !producerFinished &&
                    !switching &&
                    !session.pausedByUser &&
                    (
                        (
                            producedMs > 0L &&
                                transport != DlnaTransport.PAUSED &&
                                transport != DlnaTransport.UNKNOWN &&
                                System.currentTimeMillis() - producedStillAt >= LIVE_STALL_MS
                            ) ||
                            goneNow >= LIVE_GONE_LIMIT
                        )
                if (producerStalled) {
                    if (recoverFromDeadStream(session)) {
                        // The set is on its own link at 100% now, so the stall is counted from here.
                        stopped = 0
                        producedMs = 0L
                        producedStillAt = System.currentTimeMillis()
                    } else {
                        endDlnaBecauseGone(session)
                        break
                    }
                }

                // A set stopped by its own remote answers STOPPED, and nothing here asked for it: a
                // pause answers PAUSED, and a set being moved onto another link is left alone above.
                // A stop part way through is the cast he ended on the television, so the record of it
                // goes, the same way it goes when he ends it from the bar - otherwise the next launch
                // offers to carry on with a cast he had already finished with. A stop near the end of
                // the episode is that episode finishing, and the next one is written a moment later,
                // so nothing is cleared there.
                stopped = if (!switching && transport == DlnaTransport.STOPPED && !session.pausedByUser) {
                    stopped + 1
                } else {
                    0
                }
                if (stopped >= DLNA_STOPPED_LIMIT) {
                    stopped = 0
                    // A stream this phone made knows how much of the episode it has written, and the
                    // set's position is on that same timeline: when the set has reached the written
                    // end, the episode is over whatever the set or the phone says the length is - an
                    // episode never played before has no length here at all, and the set's own
                    // length is a playlist that was still growing. The producer's own "finished" is
                    // the confirmation that nothing more is coming; it is not the test on its own,
                    // because the producer runs a lead ahead of the set, and a cast paused at 90 %
                    // after the producer finished is still at 90 % however long the pause lasted.
                    val writtenMs = if (liveStream) session.liveWrittenMs else 0L
                    // The producer's own end is enough. settled() waits twenty seconds after the last
                    // sample for its lead to drain, and the set reaches the end of what exists long
                    // before that when the lead was short - a seek into the last fifteen seconds used
                    // to end the cast instead of sending the next episode.
                    val reachedWritten = liveStream &&
                        writtenMs > 0L &&
                        lastDlnaPosition >= writtenMs - LIVE_END_TOLERANCE_MS
                    val atTheEnd = (reachedWritten && producerFinished) ||
                        (
                            !liveStream &&
                                knownDuration > 0L &&
                                lastDlnaPosition >= knownDuration - END_TOLERANCE_MS
                            )
                    if (atTheEnd) {
                        // The set stopped at the end: either it reached the end of what this phone
                        // made for it, or it stopped inside the tolerance of the length it reports.
                        // The episode is over, so it is marked and the next one is sent, instead of
                        // the cast ending as if the television had gone away.
                        advance()
                    } else if (liveStream &&
                        session.liveFailed() &&
                        recoverFromDeadStream(session)
                    ) {
                        // The stream this phone was making died before the end of the episode. What
                        // the set stopped on is the end of a file that stopped growing, not the end
                        // of the episode: it goes back on the link it had, at the second it is at,
                        // and the cast carries on at 100% instead of ending here.
                        stopped = 0
                    } else {
                        // The cast is over on the television: nothing here asked it to stop and it
                        // is not the end of the episode. The session ends with it, so the bar and the
                        // badge stop showing a cast that is not there any more, and the phone picks
                        // up where the TV left off - the same ending a set that went away gets.
                        endDlnaBecauseGone(session)
                        break
                    }
                }

                // A set that is still answering can still answer with nothing usable: a zero position
                // while it rebuffers, or a "not implemented". Writing those into the bar blanked it
                // mid-episode, so what was last known good is kept and only a run of unusable answers
                // counts as having lost touch with the set.
                val answered = !switching && (reportedPosition != null || reportedDuration != null)
                missedDlnaReports = if (answered) 0 else missedDlnaReports + 1
                val nowAnsweredAt = System.currentTimeMillis()
                if (answered) lastDlnaAnswerAt = nowAnsweredAt
                // Measured in real time, not in polls: a set that has stopped answering costs each
                // poll its whole timeout, so counting ten polls before saying «lost» took about two
                // minutes and the bar never showed it at all.
                val lost = !switching && nowAnsweredAt - lastDlnaAnswerAt >= DLNA_LOST_AFTER_MS

                val volume = if (tick % DLNA_VOLUME_EVERY == 0) {
                    runCatching { session.volume() }.getOrNull()
                } else {
                    null
                }
                val muted = if (tick % DLNA_VOLUME_EVERY == 0) {
                    runCatching { session.muted() }.getOrNull()
                } else {
                    null
                }
                // Asked a few times per cast and no more: a set that has a volume under its own steps
                // says so, and a set that keeps saying nothing is left alone after that. It used to be
                // asked on every fourth poll for the whole cast, one SOAP round trip at a time. The
                // answer only decides whether the two extra buttons exist, so nothing waits on it.
                val volumeSupport = if (tick % DLNA_VOLUME_EVERY == 0) {
                    runCatching { session.volumeSupport() }.getOrNull()
                } else {
                    null
                }
                val volumeDb = if (volumeSupport != null) {
                    runCatching { session.volumeDb() }.getOrNull()
                } else {
                    null
                }
                // The poll is cancelled by the end of the cast, but a cancellation thrown inside one
                // of the runCatching calls above is caught as an ordinary failure and the iteration
                // carries on - so the bar was written again for a cast that had just ended, naming an
                // episode that was not on the set, and it stayed until he pressed X again.
                if (!isActive || dlnaSession !== session) break
                // The level on a set the app turned down itself is read again here, on the tick: he can
                // move the television with its own remote while a cast runs, and the bar has to follow
                // that. Suspended work, so it belongs in this coroutine and not in the publisher.
                runCatching { session.refreshAppliedLevel() }
                publishDlnaStatus(
                    session = session,
                    current = current,
                    positionMs = lastDlnaPosition,
                    durationMs = knownDuration,
                    playing = lastDlnaPlaying,
                    volume = volume,
                    muted = muted,
                    volumeDb = volumeDb,
                    volumeSupport = volumeSupport,
                    lost = lost,
                )
                if (answered) {
                    saveProgressIfDue(current, lastDlnaPosition, knownDuration)
                    checkEnd(lastDlnaPosition, knownDuration, finished = false)
                }
                tick++
                delay(DLNA_POLL_MS)
            }
        }
    }

    private fun publishDlnaStatus(
        session: DlnaSession,
        current: CastItem,
        positionMs: Long,
        durationMs: Long,
        playing: Boolean,
        volume: Float?,
        muted: Boolean?,
        volumeDb: Int?,
        volumeSupport: DlnaVolumeSupport?,
        lost: Boolean,
    ) {
        val context = appContext ?: return
        // The dB values are asked for less often than the position, so what is already known is kept
        // between those ticks instead of being blanked and put back.
        val known = CastStatusHolder.state.value?.takeIf { it.deviceName == session.deviceName }
        CastStatusHolder.state.value = CastStatus(
            deviceName = session.deviceName,
            title = current.animeTitle,
            subtitle = subtitleOf(context, current),
            positionMs = positionMs,
            durationMs = durationMs,
            episodeId = current.episodeId,
            canSwitch = queueInUse() != null,
            playing = playing,
            volume = volume ?: session.cachedVolume() ?: 0f,
            muted = muted ?: session.cachedMuted() ?: false,
            // A set with no RenderingControl service has no volume to drive, and the bar says so
            // instead of drawing a slider that does nothing.
            volumeSupported = session.hasVolume,
            volumeDb = volumeDb ?: known?.volumeDb,
            volumeDbMin = volumeSupport?.dbMin ?: known?.volumeDbMin,
            volumeDbMax = volumeSupport?.dbMax ?: known?.volumeDbMax,
            posterUrl = current.posterUrl,
            lost = lost,
            // Said explicitly: AVTransport has no speed command, so a set casting this way cannot be
            // asked to change rate at all, and the control is shown unavailable on it. It reports no
            // rate either, so the number on the control stays his own value.
            speedSupported = false,
            // Asked of the session on every tick, not carried forward from the press: a press records the
            // level while the relay's mode is still READY, and a mode that turns FAILED or UNSUPPORTED
            // afterwards means the number is no longer in the sound. Carried forward, the bar went on
            // drawing 40% with the toggle lit and full volume on the set for the rest of the episode.
            gainPercent = session.appliedLevel(),
            // The set's own quiet mode only exists once the level was moved onto the set; for a
            // stream this phone serves, the relay's stage is the one that is really doing it. This
            // fell back to "OFF" on every poll, so the bar threw away what a press had just shown.
            gainMode = session.gainStage(),
            // Asked of the session, which knows whether a copy or a stream of this phone's is what
            // the set is playing. The relay's mode said "unsupported" for every single-file stream
            // by design, so the bar told him to use the TV's volume while the copy was being made.
            gainUnsupported = session.gainGivenUp(),
        )
    }

    /**
     * Puts the set back on its own link after the stream this phone was making died.
     *
     * One place, because two different things reach it: a set that stopped on a file that stopped
     * growing, and a stream that stopped advancing while the set said something else - TRANSITIONING,
     * NO_MEDIA_PRESENT, or a PLAYING that was not true. The bar follows in both, because the level is
     * back at 100% on the set's own link: a bar still showing the level he set, with the toggle lit
     * next to "cannot be turned down", would be full volume under a reading of 40%.
     */
    private suspend fun recoverFromDeadStream(session: DlnaSession): Boolean {
        val recovered = runCatching { session.recoverFromLiveFailure(lastDlnaPosition) }.getOrDefault(false)
        if (!recovered) return false
        CastStatusHolder.state.value = CastStatusHolder.state.value?.copy(
            gainPercent = 100,
            gainMode = DlnaSession.Quiet.OFF.name,
            gainUnsupported = true,
        )
        return true
    }

    /** Ends a DLNA cast whose set stopped answering, and puts the phone back where the TV was. */
    private fun endDlnaBecauseGone(session: DlnaSession) {
        if (dlnaSession !== session) return
        // Said out loud: the cast ending by itself with nothing on screen read as a hang, and the
        // two minutes of unanswered polls before it did not help.
        val name = runCatching { session.deviceName }.getOrNull()
        if (name != null) {
            appContext?.let { context ->
                runCatching { context.toast(context.stringResource(AYMR.strings.cast_lost_ended, name)) }
            }
        }
        // The set went away on its own: the cast ended from the other side, so there is nothing left
        // to offer to carry on with.
        runCatching { Injekt.get<CastRecord>().clear() }
        settleCastProgress(castOver = true)
        dlnaSession = null
        dlnaJob = null
        CastStatusHolder.state.value = null
        CastStatusHolder.connecting.value = null
        val resumeOnPhone = castFromPlayer
        val position = lastDlnaPosition
        val episodeOnTv = item?.episodeId
        lastDlnaPosition = 0L
        lastDlnaDuration = 0L
        item = null
        queue = null
        // The series the queue belonged to goes with the cast: the next one resolves its own.
        ownQueue = null
        ownQueueAnimeId = null
        castFromPlayer = false
        if (resumeOnPhone && episodeOnTv != null) bridge?.resumeLocalAt(episodeOnTv, position)
        scope.launch {
            session.end()
            runCatching { session.stop() }
            session.close()
        }
    }

    /**
     * Writes the position to the episode while it plays, the same fields the player writes, so the
     * history, the episode's own progress line and the continue card all see what the TV reached.
     */
    private fun saveProgressIfDue(current: CastItem, positionMs: Long, durationMs: Long) {
        if (positionMs <= 0L) return
        val now = System.currentTimeMillis()
        if (now - lastProgressSavedAt < CAST_PROGRESS_SAVE_MS) return
        lastProgressSavedAt = now
        scope.launch { saveCastProgress(current, positionMs, durationMs) }
    }

    /**
     * The last position of a cast that is ending, written once more so nothing is lost at the end -
     * and, when it got past his threshold, taken to its end the same way a Chromecast's end is. The
     * DLNA path had the same gap: watched at his threshold, never deleted.
     */
    private fun settleCastProgress(castOver: Boolean) {
        val current = item ?: return
        val position = lastDlnaPosition
        val duration = lastDlnaDuration
        if (position <= 0L) return
        // Read here, before the launch: the caller clears the cast before the coroutine runs.
        val resumeRequested = castFromPlayer
        scope.launch {
            settleCastEnd(current, position, duration, resumeRequested = resumeRequested, castOver = castOver)
        }
    }

    /**
     * The position a cast is at, written while it plays. The seen flag is not written here: whether
     * an episode counts as watched is decided when the cast ends, from the position it ended on, the
     * same way the phone decides it when he leaves the player. Written here it marked an episode
     * watched while the TV was still playing, so a cast that passed the mark and was then rewound or
     * abandoned stayed watched and the library and the continue-watching row moved on without him.
     */
    private suspend fun saveCastProgress(current: CastItem, positionMs: Long, durationMs: Long): Boolean {
        if (positionMs <= 0L) return false
        // Incognito keeps nothing, exactly like the player.
        if (basePreferences.incognitoMode().get()) return false
        runCatching {
            updateEpisode.await(
                EpisodeUpdate(
                    id = current.episodeId,
                    seen = null,
                    // The player stores both of these in milliseconds, and the stats screen, the
                    // progress line and the resume all read them that way: a cast writes the same
                    // unit, not a thousandth of it.
                    lastSecondSeen = positionMs,
                    totalSeconds = durationMs.takeIf { it > 0L },
                ),
            )
        }.onFailure { logcat(LogPriority.ERROR, it) { "Cast could not save the episode position" } }
        runCatching { upsertHistory.await(AnimeHistoryUpdate(current.episodeId, Date())) }
        return true
    }

    /**
     * The cast is over: the last position is written, and an episode that got past his threshold is
     * taken to its end the way the phone takes it - the watched flag, the trackers and the deletion
     * after watching, from the same place the phone's own end runs.
     *
     * The exception is the phone about to resume that same episode: it reaches the same place a second
     * later on its own, and deleting the file it is about to open would be worse than waiting.
     *
     * Without this an episode stopped at 95% while casting was marked watched and never deleted, while
     * the same episode stopped at 95% on the phone was deleted - which is the difference he asked
     * about.
     */
    private suspend fun settleCastEnd(
        current: CastItem,
        positionMs: Long,
        durationMs: Long,
        resumeRequested: Boolean,
        castOver: Boolean,
    ) {
        // The position it ended on, written once more.
        if (!saveCastProgress(current, positionMs, durationMs)) return
        // Then the question the player asks as he leaves it, asked of that position: past the
        // series' own mark, or the app-wide one when the series has none. Nothing is decided while
        // the cast is still playing.
        val threshold = playerPreferences.watchedFraction(current.animeId)
        // The one end rule, so the TV and the phone agree: the threshold, or within the grace of it.
        val passed = reachedEnd(positionMs, durationMs, threshold)
        if (!passed) return
        // The phone picks the episode up where the TV left it only when the player is still there and
        // still on that episode. Anything else - the player closed, the app killed, the player moved
        // on to another episode - delivers no resume at all, and then the end has to be delivered
        // here or it is lost with the screen.
        if (resumeWillBeDelivered(current.episodeId, resumeRequested)) return
        // What «watched» means here is only that the threshold was passed; the routine behind
        // deliverEnd writes the seen flag itself, because both deletion rules read it and a write
        // that failed inside saveCastProgress must not be assumed to have landed.
        deliverEnd(current)
        // The deletion was only queued, and nothing empties that queue except the phone's own
        // teardown - which a cast whose player is gone never reaches. Only then is it safe to empty it
        // from here: the queue is per anime and holds every pending episode of the app, and a player
        // that is alive can be paused on an episode whose deletion it has just queued itself. With no
        // bridge at all, nothing on the phone can be holding any of those files.
        if (bridge == null && castOver) {
            runCatching { downloadManager.deletePendingEpisodes() }
                .onFailure { logcat(LogPriority.ERROR, it) { "Cast could not run the pending deletions" } }
        }
    }

    /**
     * Whether the phone is going to open this episode at the position the TV reached.
     *
     * Exactly the condition the resume sites resume under: a cast started from the player, with the
     * player alive and still on that episode. Without the first half a cast started from the library or
     * the entries screen - the player can still be alive beside it, in picture in picture - answered
     * yes and then nothing resumed either, so the episode stayed seen and never completed.
     *
     * [resumeRequested] comes from the caller and is not read here: every settle site clears
     * castFromPlayer before its coroutine gets past its first suspension, so a flag read in here would
     * always answer no and the phone would never be left to finish the episode.
     */
    private fun resumeWillBeDelivered(episodeId: Long, resumeRequested: Boolean): Boolean =
        resumeRequested && bridge?.willResumeOn(episodeId) == true

    /**
     * The end-of-episode work for an episode whose screen is gone: all five steps the player's own end
     * runs, from the same routine the player runs them from.
     *
     * Through the player when it is still there, because the player also owns the playlist and the
     * screen that follows; by the controller itself when it is not, because work that waits for a
     * screen that never comes back is the gap this exists to close. Once per episode: [deliveredEnds].
     */
    private suspend fun deliverEnd(current: CastItem) {
        if (current.episodeId in deliveredEnds) return
        // The player's own end drops an id that is not the episode it is showing, so handing it an
        // older one would deliver nothing at all: the player is used only when it is sitting on this
        // episode, and everything else is delivered here.
        val live = bridge
        if (live != null && live.willResumeOn(current.episodeId)) {
            runCatching { live.episodeFinished(current.episodeId) }
            // Handed over, so a report that repeats does not run it again - even if the player
            // itself found nothing to do.
            deliveredEnds.add(current.episodeId)
            return
        }
        // Recorded only when the work was actually done: a lookup that found nothing, or a write that
        // failed, must not block the next report from finishing the episode.
        if (completeWithoutPlayer(current)) deliveredEnds.add(current.episodeId)
    }

    /**
     * The player's end-of-episode work, done by the controller for a cast with no screen behind it.
     *
     * The same routine the player calls - the five steps in one place - with no playlist handed over:
     * an episode finished on a TV has no screen order, so the series' own order is the one the steps
     * that look at neighbours run over.
     */
    private suspend fun completeWithoutPlayer(current: CastItem): Boolean {
        val anime = runCatching { getAnime.await(current.animeId) }.getOrNull() ?: return false
        return completeEpisodeWatching.await(anime, current.episodeId)
    }

    /** How long a pick may go unanswered before the "connecting" line is taken away. */
    private const val CONNECT_WATCHDOG_MS = 20_000L

    /** How long a screen waits for the receiver to answer a load before it stops waiting. */
    private const val LOAD_ANSWER_TIMEOUT_MS = 15_000L

    /** How long a receiver is given to report the rate it was asked for. */
    private const val SPEED_SETTLE_MS = 2_000L

    /** How often that is looked for while it is being waited on. */
    private const val SPEED_POLL_MS = 150L

    /**
     * How far the reported rate may sit from the asked-for one and still be the same rate: a
     * receiver answers in doubles and the control works in floats, and a rate that came back a
     * hair off is the rate that was asked for, not a refusal.
     */
    private const val SPEED_EPSILON = 0.01

    /** How close to the reported end counts as the end, when a set never reports that it finished. */
    private const val END_TOLERANCE_MS = 2_000L

    /**
     * How far behind the written end of a live stream still counts as the end.
     *
     * One segment plus a second: the set stops a moment before the last sample is played out, and a
     * segment is cut at the first keyframe at or after three seconds, so a file with five-second
     * keyframes has five-second segments. It is well under the producer's lead, so a cast that is
     * still being made can never look finished.
     */
    private const val LIVE_END_TOLERANCE_MS = 6_000L

    /**
     * How long the stream this phone makes may produce nothing before it counts as dead.
     *
     * A set that is only slow keeps the producer going - it paces itself against where the set says it
     * has played, twenty seconds ahead of it - so this is a producer that has stopped, not a set that
     * is buffering. Long enough that a real stall is certain, and short enough that a set sitting on
     * its loading screen is rescued rather than left there: the STOPPED test fires at five seconds and
     * the unanswered one at ten, so neither of those is what this is for - it is for TRANSITIONING,
     * NO_MEDIA_PRESENT and a PLAYING that is not true.
     */
    private const val LIVE_STALL_MS = 20_000L

    /**
     * How many asks for a segment that is gone before the stream counts as stuck.
     *
     * Counted since the set last fetched the playlist, because every fetch resets the counter: two
     * asks between two reads of the list are a set that keeps asking for a name it cannot have, while
     * two asks anywhere in a twenty-four minute cast mean nothing at all.
     */
    private const val LIVE_GONE_LIMIT = 2

    /**
     * How many polls in a row may go unanswered before the cast counts as over.
     *
     * Each of those polls can cost its full timeout on a set that has gone, so ten of them was about
     * two minutes of the bar sitting there while he read it as a hang.
     */
    private const val DLNA_UNANSWERED_LIMIT = 4

    /** The id the subtitle track is given, so it can be made the active one after the load. */
    private const val SUBTITLE_TRACK_ID = 1L

    /** How many more times a receiver that would not take the subtitle track is asked. */
    private const val SUBTITLE_TRACK_RETRIES = 2

    /** How long the receiver is given to take the media's track list before asking again. */
    private const val SUBTITLE_TRACK_RETRY_MS = 1_500L

    /** The only subtitle format a receiver reads from a link. */
    private const val WEB_VTT_MIME = "text/vtt"

    /** How many polls in a row a set may report STOPPED before the cast counts as ended on the TV. */
    private const val DLNA_STOPPED_LIMIT = 5

    /** How many seconds of unusable answers before the bar says it has lost touch with the set. */
    private const val DLNA_LOST_AFTER_MS = 10_000L

    /** How often the position is written to the episode while it plays on the TV. */
    private const val CAST_PROGRESS_SAVE_MS = 5_000L

    /** How often the TV is asked where it is. */
    private const val DLNA_POLL_MS = 1_000L

    /** The volume is asked for less often: it changes when he touches the remote, not per second. */
    private const val DLNA_VOLUME_EVERY = 4

    /** Where a muted Chromecast goes back to when nothing was known before the mute. */
    private const val DEFAULT_CAST_VOLUME = 0.5f

    /** «Season 2 · Episode 15 · name», the same line the player's bar shows. */
    private fun subtitleOf(context: Context, current: CastItem): String = listOfNotNull(
        current.seasonNumber
            ?.takeIf { it > 0 }
            ?.let { context.stringResource(AYMR.strings.continue_watching_season, formatEpisodeNumber(it)) },
        current.episodeNumber
            .takeIf { it >= 0 }
            ?.let { context.stringResource(AYMR.strings.continue_watching_episode, formatEpisodeNumber(it)) },
        current.episodeName.takeIf { it.isNotBlank() },
    ).joinToString(" · ")
}

/**
 * The queue behind a cast that started on the series page: the episodes in the order they are
 * meant to be watched, each resolved to its first server and quality, and the watched mark.
 */
class EpisodeCastQueue(
    private val anime: Anime,
    private val source: AnimeSource,
    episodes: List<Episode>,
    /**
     * The list is already in the order it should be walked. The player's playlist is in the source's
     * order, which is not the number order, and re-sorting it here sent the cast the other way.
     */
    keepOrder: Boolean = false,
) : CastQueue {

    /**
     * Its own, not the controller's: this is a separate class, and the two directions it builds
     * items for need the same "preserve watching position" the player reads.
     */
    private val playerPreferences: PlayerPreferences by lazy { Injekt.get<PlayerPreferences>() }

    private val ordered = if (keepOrder) episodes else episodes.sortedBy { it.episodeNumber }

    override fun selection(): List<Long> = ordered.map { it.id }

    override suspend fun hasNeighbour(current: CastItem, forward: Boolean): Boolean {
        val index = ordered.indexOfFirst { it.id == current.episodeId }
        if (index < 0) return false
        return if (forward) index < ordered.lastIndex else index > 0
    }

    private val seenStatus: SetSeenStatus by lazy { Injekt.get<SetSeenStatus>() }

    /**
     * The video of [episode] in the order he arranged, with every server and quality he hid skipped.
     *
     * The queue used to take the first server the source listed and the first quality inside it, so a
     * server or a quality he had hidden in the sheet could still be the one sent to the TV. It now
     * asks the same place the sheet and the player ask, so auto-advance chooses from what he sees.
     */
    private suspend fun videoOf(episode: Episode): Video? {
        val hosters = EpisodeLoader.getHosters(episode, anime, source)
        if (hosters.isEmpty()) return null
        val preferences = Injekt.get<PlayerPreferences>()
        val network = OrderNetwork.key(Injekt.get<Application>(), preferences)
        val rules = preferences.visibilityRules().get()
        return HosterLoader.getBestVideo(
            source = source,
            hosterList = hosters,
            preferredFirst = false,
            qualityOrder = preferences.qualityOrderInForce(network, source.id),
            serverOrder = preferences.serverOrderInForce(network, source.id),
            hiddenServers = Visibility.hiddenNames(rules, Visibility.SERVERS, anime.id, source.id),
            hiddenQualities = Visibility.hiddenNames(rules, Visibility.QUALITIES, anime.id, source.id),
        )
    }
    override suspend fun next(current: CastItem): CastItem? = withContext(Dispatchers.IO) {
        // Nothing when the episode on the TV is not in this list. indexOfFirst answers -1 for that,
        // and -1 + 1 used to be the first episode: an episode change he never asked for, back to
        // the start of the series.
        val index = ordered.indexOfFirst { it.id == current.episodeId }
        if (index < 0) return@withContext null
        val next = ordered.getOrNull(index + 1) ?: return@withContext null
        val video = videoOf(next) ?: return@withContext null
        return@withContext CastItem(
            animeId = anime.id,
            animeTitle = anime.title,
            posterUrl = anime.thumbnailUrl,
            seasonNumber = anime.seasonNumber,
            episodeId = next.id,
            episodeName = next.name,
            episodeNumber = next.episodeNumber,
            video = video,
            // One position for the phone and the TV: an episode already started on either of them
            // carries on from where it reached, and one that is at its end starts again - the same
            // rule the player follows, from the same helper. The saved position is already in
            // milliseconds.
            positionMs = EpisodeResume.positionMs(
                next.lastSecondSeen,
                next.totalSeconds,
                playerPreferences.preserveWatchingPosition().get(),
            ),
            durationMs = next.totalSeconds,
        )
    }
    override suspend fun previous(current: CastItem): CastItem? = withContext(Dispatchers.IO) {
        val index = ordered.indexOfFirst { it.id == current.episodeId }
        // Not in the list, or the first of it: there is no episode before this one.
        if (index <= 0) return@withContext null
        val previous = ordered[index - 1]
        val video = videoOf(previous) ?: return@withContext null
        return@withContext CastItem(
            animeId = anime.id,
            animeTitle = anime.title,
            posterUrl = anime.thumbnailUrl,
            seasonNumber = anime.seasonNumber,
            episodeId = previous.id,
            episodeName = previous.name,
            episodeNumber = previous.episodeNumber,
            video = video,
            positionMs = EpisodeResume.positionMs(
                previous.lastSecondSeen,
                previous.totalSeconds,
                playerPreferences.preserveWatchingPosition().get(),
            ),
            durationMs = previous.totalSeconds,
        )
    }

    override suspend fun markWatched(current: CastItem) {
        withContext(Dispatchers.IO) {
            val episode = ordered.firstOrNull { it.id == current.episodeId } ?: return@withContext
            // The mark only, for the same reason as the bridge: the default deleted the file on IO the
            // moment the TV reported the end, on the one path where no player is open to leave. The
            // routine's own step queues the same episode, and this queue is emptied when the cast ends
            // or at the next app start.
            seenStatus.await(seen = true, episode, deleteDownloads = false)
        }
    }
}
