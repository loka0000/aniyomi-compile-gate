/*
 * Copyright 2024 Abdallah Mehiz
 * https://github.com/abdallahmehiz/mpvKt
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

/**
 * Code is a mix between PlayerActivity from mpvKt and the former
 * PlayerActivity from Aniyomi.
 */

package eu.kanade.tachiyomi.ui.player

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.media.AudioManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.media.AudioAttributesCompat
import androidx.media.AudioFocusRequestCompat
import androidx.media.AudioManagerCompat
import androidx.media3.ui.CaptionStyleCompat
import aniyomi.core.common.torrent.TorrentPreferences
import aniyomi.core.common.torrent.TorrentServerApi
import aniyomi.core.common.torrent.TorrentServerUtils
import com.hippo.unifile.UniFile
import eu.kanade.domain.items.episode.interactor.SetSeenStatus
import eu.kanade.presentation.theme.TachiyomiTheme
import eu.kanade.presentation.util.formattedMessage
import eu.kanade.tachiyomi.animesource.model.ChapterType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.HttpServer
import eu.kanade.tachiyomi.animesource.model.SerializableHoster.Companion.serialize
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.database.models.anime.toDomainEpisode
import eu.kanade.tachiyomi.data.download.anime.PartialStreamServer
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.data.torrent.service.TorrentServerService
import eu.kanade.tachiyomi.databinding.PlayerLayoutBinding
import eu.kanade.tachiyomi.network.NetworkPreferences
import eu.kanade.tachiyomi.ui.base.activity.BaseActivity
import eu.kanade.tachiyomi.ui.player.SubtitleSources
import eu.kanade.tachiyomi.ui.player.cast.CastController
import eu.kanade.tachiyomi.ui.player.cast.CastItem
import eu.kanade.tachiyomi.ui.player.cast.CastPlayerBridge
import eu.kanade.tachiyomi.ui.player.cast.CastQueue
import eu.kanade.tachiyomi.ui.player.controls.CastStatusHolder
import eu.kanade.tachiyomi.ui.player.controls.PlayerControls
import eu.kanade.tachiyomi.ui.player.controls.components.panels.SubtitlesBorderStyle
import eu.kanade.tachiyomi.ui.player.engine.Media3PlayerEngine
import eu.kanade.tachiyomi.ui.player.engine.PlayerBufferCache
import eu.kanade.tachiyomi.ui.player.engine.PlayerEngineManager
import eu.kanade.tachiyomi.ui.player.engine.PlayerEngineType
import eu.kanade.tachiyomi.ui.player.engine.PlaylistSniffer
import eu.kanade.tachiyomi.ui.player.engine.SubtitleSource
import eu.kanade.tachiyomi.ui.player.settings.AdvancedPlayerPreferences
import eu.kanade.tachiyomi.ui.player.settings.AudioPreferences
import eu.kanade.tachiyomi.ui.player.settings.GesturePreferences
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.ui.player.settings.SubtitlePreferences
import eu.kanade.tachiyomi.ui.player.utils.ChapterUtils
import eu.kanade.tachiyomi.ui.player.utils.ChapterUtils.Companion.getStringRes
import eu.kanade.tachiyomi.util.system.powerManager
import eu.kanade.tachiyomi.util.system.toShareIntent
import eu.kanade.tachiyomi.util.system.toast
import `is`.xyz.mpv.MPVLib
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.launchNonCancellable
import tachiyomi.core.common.util.lang.launchUI
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.custombuttons.model.CustomButton
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.time.Duration.Companion.seconds

class PlayerActivity : BaseActivity() {
    private val viewModel by viewModels<PlayerViewModel>(factoryProducer = { PlayerViewModelProviderFactory(this) })
    private val binding by lazy { PlayerLayoutBinding.inflate(layoutInflater) }
    private val playerObserver by lazy { PlayerObserver(this) }

    private var castBound = false
    private val setSeenStatus: SetSeenStatus = Injekt.get()

    /**
     * Work this activity starts for the player that can outlive the screen.
     *
     * Cancelled in [onDestroy] before the player is destroyed. Cancelling stops a job at its next
     * suspension point, which a blocking font copy never reaches, so every mpv call made from these
     * jobs also passes [ifPlayerAlive] at the call itself: mpv's client API has no defined behaviour
     * after mpv_destroy, and a call that lands there is not a race worth leaving in a release.
     */
    private val playerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Set in [onDestroy] immediately before the player is destroyed, and never before that.
     *
     * Not [AniyomiMPVView.isExiting]: that one is set on an ordinary pause too, and a font copy that
     * finishes after the user pressed Home still has directories to hand to mpv - refusing it left
     * custom subtitle fonts unapplied for the rest of the session.
     */
    @Volatile
    private var playerDestroyed = false

    /**
     * What the cast controller needs from the player: the episode playing now, and how to stop and
     * resume it here. The controller owns the session for the whole app, so this is the only cast
     * state the player keeps.
     */
    private val castBridge = object : CastPlayerBridge {
        override fun currentItem(): CastItem? {
            val anime = viewModel.currentAnime.value ?: return null
            val episode = viewModel.currentEpisode.value?.toDomainEpisode() ?: return null
            // A downloaded episode is cast from the file on this phone, so it is not filtered out.
            val video = viewModel.currentVideo.value ?: return null
            // The player's own position and length are this episode's only once the engine has
            // reported for it. loadVideo clears the loading flag right after it queues the video,
            // and until the new media reports, pos and duration still hold the previous episode's
            // numbers - so a cast made in that gap, which is exactly what the onNothingToCast retry
            // does when the video arrives, sent the previous episode's second again. The episode's
            // saved resume point is used until the engine speaks for this one.
            val posIsThisEpisode = !viewModel.isLoadingEpisode.value &&
                viewModel.posEpisodeId.value == episode.id
            return CastItem(
                animeId = anime.id,
                animeTitle = anime.title,
                posterUrl = anime.thumbnailUrl,
                seasonNumber = anime.seasonNumber,
                episodeId = episode.id,
                episodeName = episode.name,
                episodeNumber = episode.episodeNumber,
                video = video,
                // The player counts seconds and the cast controller counts milliseconds: sending
                // seconds made the TV start at a fraction of a second instead of the real position.
                // While the episode is still loading, pos and duration still hold the previous one's
                // numbers - resetState does not clear them and only the engine writes them - so the
                // TV started at another episode's second and the bar and the end test compared
                // against another episode's length, which is why a shorter episode played on the TV
                // never looked finished. The resume point is what the player itself uses here, in
                // its own unit: lastSecondSeen is already milliseconds (EpisodeProgress divides it by
                // a thousand for the seconds the player counts), and the episode-pick path hands it
                // to the engine as it stands. Multiplying it here made a 12:30 resume 208 hours - the
                // set either faulted the seek and started at 0:00, or clamped to the end, where the
                // episode finished at once and was marked watched and skipped.
                positionMs = if (posIsThisEpisode) {
                    (viewModel.pos.value * 1000L).toLong()
                } else {
                    // Through the rule the player and the picker use, not the raw saved number: an
                    // episode already at its end starts again instead of reporting the end the
                    // moment the set opens it, and the setting for it still decides.
                    EpisodeResume.positionMs(
                        episode.lastSecondSeen,
                        episode.totalSeconds,
                        playerPreferences.preserveWatchingPosition().get(),
                    )
                },
                // What the player knows the episode to be, so the bar and the end of the episode
                // have a length even when the TV is given a stream that carries none. Zero while the
                // episode is loading: no length is better than the last episode's.
                durationMs = if (posIsThisEpisode) {
                    (viewModel.duration.value * 1000L).toLong()
                } else {
                    // The episode's own length as soon as it is known, so the bar and the end test
                    // have one while the engine is still loading. Zero is "no length", which a bar
                    // draws as an empty line and the end test can never pass.
                    episode.totalSeconds
                },
            )
        }

        // The player's own number, so the set opens at the speed he set instead of at 1x and jumping
        // the moment he touches the control. Not a preference kept beside it: one value, read here.
        override fun currentSpeed(): Float = viewModel.playbackSpeed.value

        override fun pauseLocal() {
            viewModel.pause()
        }

        override fun resumeLocalAt(episodeId: Long, positionMs: Long) {
            // The position belongs to the episode that was on the TV. The phone can be on another
            // one by now, and seeking that one to this position is worse than not seeking: it
            // lands the wrong episode in the middle of itself.
            if (viewModel.currentEpisode.value?.id == episodeId) {
                // The cast controller speaks milliseconds, the player speaks seconds.
                viewModel.seekTo((positionMs / 1000L).toInt())
            }
            viewModel.unpause()
        }

        override fun episodeFinished(episodeId: Long) {
            viewModel.onCastEpisodeFinished(episodeId)
        }

        /**
         * Whether this player is sitting on [episodeId] and would be put back on it.
         *
         * Not [currentItem]: that answers null while the episode's links are still resolving, and the
         * resume only needs the episode to be the one this player is on.
         */
        override fun willResumeOn(episodeId: Long): Boolean =
            viewModel.currentEpisode.value?.id == episodeId

        override fun onNothingToCast() {
            // The episode is still resolving, so there was nothing to send at that moment. The set
            // is connected and waiting: the cast is made as soon as a video arrives, instead of the
            // press being lost with no bar and no word. The wait is short - a resolve that takes
            // longer than this is a failure the player reports on its own.
            lifecycleScope.launch {
                val video = withTimeoutOrNull(30_000) {
                    viewModel.currentVideo.first { it != null && it.videoUrl.isNotEmpty() }
                }
                if (video != null) CastController.castFromPlayerWhenReady()
            }
        }
    }

    /** The player's queue: the next episode is the one the player itself would move to. */
    private val castQueue = object : CastQueue {
        /**
         * The player's own playlist: the downloaded-only filter, the source's order and the episode
         * sort are all in it, and the cast walks what the player would walk.
         */
        override fun selection(): List<Long>? = viewModel.currentPlaylist.value.mapNotNull { it.id }

        override suspend fun next(current: CastItem): CastItem? {
            // The local load is what builds the address the TV is given, so it must not be routed
            // back to the cast.
            viewModel.changeEpisode(previous = false, autoPlay = false, toCast = false)
            val video = withTimeoutOrNull(30_000) {
                viewModel.currentVideo.first { it != null && it.videoUrl.isNotEmpty() }
            } ?: return null
            val anime = viewModel.currentAnime.value ?: return null
            val episode = viewModel.currentEpisode.value?.toDomainEpisode() ?: return null
            // The player refuses to move past the ends - it says so and stays where it is - and this
            // queue then handed the episode that is already playing back as the next one, so "next"
            // on the last episode restarted it on the TV and auto-advance looped on it. Nothing is
            // next when the episode is the one that is playing.
            if (episode.id == current.episodeId) return null
            return CastItem(
                animeId = anime.id,
                animeTitle = anime.title,
                posterUrl = anime.thumbnailUrl,
                seasonNumber = anime.seasonNumber,
                episodeId = episode.id,
                episodeName = episode.name,
                episodeNumber = episode.episodeNumber,
                video = video,
                // An episode that is already at its end starts again, exactly as it does on the
                // phone: sent at its last second, the set reports the end at once and the cast
                // advances to the next episode.
                positionMs = EpisodeResume.positionMs(
                    episode.lastSecondSeen,
                    episode.totalSeconds,
                    playerPreferences.preserveWatchingPosition().get(),
                ),
                durationMs = episode.totalSeconds,
            )
        }

        override suspend fun previous(current: CastItem): CastItem? {
            viewModel.changeEpisode(previous = true, autoPlay = false, toCast = false)
            val video = withTimeoutOrNull(30_000) {
                viewModel.currentVideo.first { it != null && it.videoUrl.isNotEmpty() }
            } ?: return null
            val anime = viewModel.currentAnime.value ?: return null
            val episode = viewModel.currentEpisode.value?.toDomainEpisode() ?: return null
            // The same at the first episode: the player stays on it, so there is nothing before it.
            if (episode.id == current.episodeId) return null
            return CastItem(
                animeId = anime.id,
                animeTitle = anime.title,
                posterUrl = anime.thumbnailUrl,
                seasonNumber = anime.seasonNumber,
                episodeId = episode.id,
                episodeName = episode.name,
                episodeNumber = episode.episodeNumber,
                video = video,
                positionMs = EpisodeResume.positionMs(
                    episode.lastSecondSeen,
                    episode.totalSeconds,
                    playerPreferences.preserveWatchingPosition().get(),
                ),
                durationMs = episode.totalSeconds,
            )
        }

        override suspend fun markWatched(current: CastItem) {
            // The controller always asks about the item the player handed it, but the player can
            // have moved on by the time the TV reports the end: mark only the episode that ended.
            val episode = viewModel.currentEpisode.value?.toDomainEpisode() ?: return
            if (episode.id != current.episodeId) return
            // The mark only. With its default this also deleted the file on IO at the moment the TV
            // reported the end - before the end-of-episode routine had queued anything - so the cast
            // path unlinked a file immediately while every other path only queues it, and the line
            // that says a file goes when the player closes was not true here because no player close
            // is coming. The routine's own deletion step queues the same episode, so nothing is lost.
            setSeenStatus.await(seen = true, episode, deleteDownloads = false)
        }
    }

    /**
     * While a cast started from this player is running, the phone is a remote: the bar follows the
     * TV's position and the TV's playing state, and the copy on this phone stays paused.
     *
     * The old collector did the opposite. It watched the phone's own pause state and, whenever it
     * found it playing, pushed the phone's position to the TV and resumed it: the phone's position
     * is frozen while it casts, so pressing play on the phone sent the TV backwards to the second
     * the cast had started from.
     */
    private fun bindCastToPlayer() {
        if (castBound) return
        castBound = true
        lifecycleScope.launch {
            CastStatusHolder.state.collect { status ->
                if (status == null || !CastController.isCastingFromPlayer()) {
                    // Nothing is casting from this player: the speed control is his again. A separate
                    // call from the one below, because "no cast" is not "a cast that cannot change
                    // speed" - read as one flag, the missing status dimmed the control in every
                    // session that was not casting.
                    viewModel.clearCastSpeed()
                    return@collect
                }
                // The rate the device reports - not the one it was asked for - and whether its
                // transport has a speed command at all. Before the episode test: the control is
                // about the set, not about which episode this screen is showing.
                viewModel.updateCastSpeed(status.playbackRate, locked = !status.speedSupported)
                // Only the episode this player is showing. The cast moves on by itself when the TV
                // reaches the end of an episode, and a press of next moves it too, without loading
                // anything here - so this player would have shown one episode's name and another
                // episode's position and length, a clock that can run past the length on screen.
                if (status.episodeId != viewModel.currentEpisode.value?.id) return@collect
                viewModel.updatePositionFromCast(status.positionMs, status.durationMs, status.playing)
            }
        }
    }

    /**
     * The player holds the screen awake for as long as the video runs, and gives it back the moment
     * playback stops or the player is left. It follows the playback state itself rather than libmpv's
     * pause property: that property is written by the player's own pause calls (the media session, the
     * audio becoming noisy, leaving the player) and by libmpv starting paused, so one late event could
     * leave the window without the flag while the video was still running, and the phone slept
     * through the episode. Media3 never reports pause through libmpv at all, so this is also the only
     * thing that holds the screen for a video played by that engine.
     */
    private fun bindKeepScreenOn() {
        lifecycleScope.launch {
            viewModel.paused.collect { paused ->
                applyKeepScreenOn(!paused)
            }
        }
    }

    private fun applyKeepScreenOn(keepOn: Boolean) {
        binding.player.keepScreenOn = keepOn
        if (keepOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    val player by lazy { binding.player }

    private val engineManager by lazy {
        PlayerEngineManager(this) { binding.player }
    }
    val windowInsetsController by lazy { WindowCompat.getInsetsController(window, window.decorView) }
    val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    private var mediaSession: MediaSession? = null
    private val gesturePreferences: GesturePreferences by lazy { viewModel.gesturePreferences }
    private val playerPreferences: PlayerPreferences by lazy { viewModel.playerPreferences }
    private val audioPreferences: AudioPreferences = Injekt.get()
    private val subtitlePreferences: SubtitlePreferences = Injekt.get()
    private val advancedPlayerPreferences: AdvancedPlayerPreferences = Injekt.get()
    private val networkPreferences: NetworkPreferences = Injekt.get()
    private val storageManager: StorageManager = Injekt.get()
    private val torrentServerApi: TorrentServerApi = Injekt.get()
    private val torrentServerUtils: TorrentServerUtils = Injekt.get()
    private val torrentPreferences: TorrentPreferences = Injekt.get()

    private var audioFocusRequest: AudioFocusRequestCompat? = null
    private var restoreAudioFocus: () -> Unit = {}

    private var pipRect: Rect? = null
    val isPipSupportedAndEnabled by lazy {
        packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) &&
            playerPreferences.enablePip().get()
    }

    private var pipReceiver: BroadcastReceiver? = null
    private var httpServer: HttpServer? = null

    private val noisyReceiver = object : BroadcastReceiver() {
        var initialized = false
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                viewModel.pause()
            }
        }
    }

    companion object {
        fun newIntent(
            context: Context,
            animeId: Long?,
            episodeId: Long?,
            hostList: List<Hoster>? = null,
            hostIndex: Int? = null,
            vidIndex: Int? = null,
        ): Intent {
            return Intent(context, PlayerActivity::class.java).apply {
                putExtra("animeId", animeId)
                putExtra("episodeId", episodeId)
                hostIndex?.let { putExtra("hostIndex", it) }
                vidIndex?.let { putExtra("vidIndex", it) }
                hostList?.let { putExtra("hostList", it.serialize()) }
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }

        internal const val MPV_DIR = "mpv"
        private const val MPV_FONTS_DIR = "fonts"
        private const val MPV_SCRIPTS_DIR = "scripts"
        private const val MPV_SCRIPTS_OPTS_DIR = "script-opts"
        private const val MPV_SHADERS_DIR = "shaders"
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)

        val animeId = intent.extras?.getLong("animeId") ?: -1
        val episodeId = intent.extras?.getLong("episodeId") ?: -1
        val hostList = intent.extras?.getString("hostList") ?: ""
        val hostIndex = intent.extras?.getInt("hostIndex") ?: -1
        val vidIndex = intent.extras?.getInt("vidIndex") ?: -1
        if (animeId == -1L || episodeId == -1L) {
            finish()
            return
        }
        NotificationReceiver.dismissNotification(
            this,
            animeId.hashCode(),
            Notifications.ID_NEW_EPISODES,
        )
        // The bell for this series goes with it: opening the episode is him seeing it, and the card
        // used to stay in the shade until he swiped it.
        NotificationReceiver.dismissNotification(this, Notifications.upcomingReleasedId(animeId))

        viewModel.saveCurrentEpisodeWatchingProgress()
        // The next episode starts clean. Without this the finished episode's stream, its tracks and
        // the «he turned subtitles off» flag all came along: the sheet showed the old file's tracks,
        // a subtitle he had switched off stayed off on the new episode, and the cast queue could
        // send the old address under the new title. The same reset the episode-change path runs.
        viewModel.resetState()

        lifecycleScope.launchNonCancellable {
            viewModel.updateIsLoadingEpisode(true)
            viewModel.updateIsLoadingHosters(true)

            val initResult = viewModel.init(animeId, episodeId, hostList, hostIndex, vidIndex)
            if (!initResult.second.getOrDefault(false)) {
                val exception = initResult.second.exceptionOrNull() ?: IllegalStateException(
                    "Unknown error",
                )
                withUIContext {
                    setInitialEpisodeError(exception)
                }
            }

            viewModel.updateIsLoadingHosters(false)

            // Only after a successful init. A failed one leaves the source unset, and the `!!` here
            // threw inside this coroutine - a crash on the way out instead of the error dialog above
            // being the answer.
            val source = viewModel.currentSource.value ?: return@launchNonCancellable
            lifecycleScope.launch {
                viewModel.loadHosters(
                    source = source,
                    hosterList = initResult.first.hosterList ?: emptyList(),
                    hosterIndex = initResult.first.videoIndex.first,
                    videoIndex = initResult.first.videoIndex.second,
                )
            }
        }

        setIntent(intent)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        registerSecureActivity(this)
        super.onCreate(savedInstanceState)
        setContentView(binding.root)

        setupPlayerMPV()
        setupPlayerEngine()
        observeMedia3ItemReady()
        observeMedia3SubtitleStyle()
        setupPlayerAudio()
        setupMediaSession()
        setupPlayerOrientation()
        bindCastToPlayer()
        bindKeepScreenOn()

        installCrashHandler()

        viewModel.eventFlow
            .onEach { event ->
                when (event) {
                    is PlayerViewModel.Event.SavedImage -> {
                        onSaveImageResult(event.result)
                    }
                    is PlayerViewModel.Event.ShareImage -> {
                        onShareImageResult(event.uri, event.seconds)
                    }
                    is PlayerViewModel.Event.SetArtResult -> {
                        onSetAsArtResult(event.result, event.artType)
                    }
                }
            }
            .launchIn(lifecycleScope)

        binding.controls.setContent {
            TachiyomiTheme {
                Box(modifier = Modifier.fillMaxSize()) {
                    PlayerControls(
                        viewModel = viewModel,
                        onSwitchEngine = { switchPlayerEngine() },
                        onBackPress = {
                            val pipOnExit = isPipSupportedAndEnabled &&
                                viewModel.isPlaying &&
                                playerPreferences.pipOnExit().get()
                            // The request answers for itself: the framework sends no mode change
                            // when it refuses one - permission off, split screen, another PiP already
                            // up - so a mark set before the call stayed true for the rest of the
                            // activity and leaving never paused again. Refused, the back press
                            // finishes the player as it would with the setting off.
                            if (pipOnExit && enterPictureInPictureMode(createPipParams())) {
                                enteringPip = true
                            } else {
                                finish()
                            }
                        },
                        modifier = Modifier.onGloballyPositioned {
                            pipRect = run {
                                val boundsInWindow = it.boundsInWindow()
                                Rect(
                                    boundsInWindow.left.toInt(),
                                    boundsInWindow.top.toInt(),
                                    boundsInWindow.right.toInt(),
                                    boundsInWindow.bottom.toInt(),
                                )
                            }
                        },
                    )
                }
            }
        }

        onNewIntent(this.intent)
    }

    /**
     * Builds the playback engine the user selected and hands it to the view model and to the host
     * view. The libmpv view stays in the layout; it is hidden when Media3 renders instead.
     */
    private fun setupPlayerEngine(keepCurrentOffset: Boolean = false) {
        val engine = engineManager.engine
        binding.playerEngineHost.attach(engine)
        binding.player.visibility = if (engine.type == PlayerEngineType.MEDIA3) View.GONE else View.VISIBLE
        viewModel.playerEngine = engine
        // The audio chain is libmpv's, and it is written here rather than once when the player opens:
        // the engine built now is the one it belongs to. Written only at open, a session that opened
        // on Media3 and switched to mpv inherited nothing - the channel mode he chose was ignored and
        // the af chain had no scaletempo2, which is the gap this rebuild exists to close.
        if (engine.type != PlayerEngineType.MEDIA3) {
            AudioChain.apply(audioPreferences.audioChannels().get(), audioPreferences.enablePitchCorrection().get())
            // The border style too: the libmpv view is never rebuilt on a switch, only hidden, so a style
            // chosen while Media3 was playing was pushed at view init and never again - mpv kept the old
            // one until the player was reopened.
            MPVLib.setPropertyString("sub-border-style", subtitlePreferences.borderStyleSubtitles().get().value)
        }
        // The resize in force (this episode, this series, or app-wide) goes back on the new engine
        // quietly: opening the player is not a moment to announce it.
        viewModel.applyCurrentAspect()
        // The subtitle offset applies to both engines. On a switch it is the offset he is on right
        // now; on an open it is the series' own, or the app-wide default when the series has none.
        // Neither writes anything: writing the default into the series is what lost his offset.
        if (keepCurrentOffset) {
            viewModel.applyCurrentSubtitleDelay()
        } else {
            viewModel.applyOpenSubtitleDelay()
        }
        (engine as? Media3PlayerEngine)?.let { media3 ->
            media3.setPitchCorrection(audioPreferences.enablePitchCorrection().get())
            media3.applySubtitleStyle(media3SubtitleStyle(), subtitlePreferences.subtitleFontScale().get())
        }
    }

    /**
     * Swaps the engine under the running player without leaving the episode.
     *
     * The new engine is built from the flipped preference and the current video is opened again at
     * the second the old one had reached, through the same path a quality change already takes. The
     * Media3 engine draws into a view of its own, so that view is taken out of the host before it is
     * released; the libmpv view belongs to the layout and is only ever hidden, never removed.
     */
    fun switchPlayerEngine() {
        val current = viewModel.playerEngine ?: return
        val positionMs = current.state.value.positionMs.coerceAtLeast(0L)
        // The speed the player UI holds, not the engine's: libmpv does not report its speed back.
        val speed = viewModel.playbackSpeed.value
        val wasPlaying = current.state.value.isPlaying
        val next = if (current.type == PlayerEngineType.MEDIA3) PlayerEngineType.MPV else PlayerEngineType.MEDIA3
        // The new engine counts its items from zero again, and the item it opens first is 1. With
        // the last engine's number still here, the guard below skipped the whole of onItemLoaded -
        // which is the only caller of setupChapters and askForSkipTimes - so a switch back to
        // Media3 lost the chapter list, the OP/ED marks and the skip button for that episode.
        preparedItem = -1L
        if (current.type == PlayerEngineType.MEDIA3) {
            binding.playerEngineHost.detach()
        }
        playerPreferences.playerEngine().set(next)
        // What he added by hand and what was selected are put back once the new engine has the
        // video: the engine was the only place either of them lived.
        viewModel.prepareTrackRestore()
        engineManager.rebuild(binding.playerEngineHost)
        setupPlayerEngine(keepCurrentOffset = true)
        viewModel.currentVideo.value?.let { setVideo(it, position = positionMs) }
        // The speed is a player setting, not a media one: it is put back on the engine that now runs.
        viewModel.setPlaybackSpeed(speed)
        // So is the volume. Media3 starts at 1.0, so a switch made at half volume came back at full;
        // the player's own volume is the number both engines read.
        viewModel.changeMPVVolumeTo(viewModel.currentMPVVolume.value)
        // Opening a video starts it; a viewer who was paused stays paused.
        if (!wasPlaying) viewModel.playerEngine?.pause()
    }

    /** Builds the Media3 caption style from the same subtitle preferences the mpv path uses. */
    private fun media3SubtitleStyle(): CaptionStyleCompat {
        val edgeType = when (subtitlePreferences.borderStyleSubtitles().get()) {
            SubtitlesBorderStyle.OpaqueBox, SubtitlesBorderStyle.BackgroundBox -> CaptionStyleCompat.EDGE_TYPE_NONE
            SubtitlesBorderStyle.OutlineAndShadow -> CaptionStyleCompat.EDGE_TYPE_OUTLINE
            else -> CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW
        }
        return CaptionStyleCompat(
            subtitlePreferences.textColorSubtitles().get(),
            subtitlePreferences.backgroundColorSubtitles().get(),
            Color.TRANSPARENT,
            edgeType,
            subtitlePreferences.borderColorSubtitles().get(),
            null,
        )
    }

    /** The handler this screen replaced, put back when it closes. */
    private var previousCrashHandler: Thread.UncaughtExceptionHandler? = null
    private var crashHandler: Thread.UncaughtExceptionHandler? = null

    /**
     * Reports a crash that happens while the player is open, then hands it on to the handler it
     * replaced.
     *
     * This used to be a handler installed for the whole process that logged, tried to toast and
     * called finish, and then returned normally. Returning normally from the handler for a crash on
     * the main thread leaves the process alive with its looper gone: no dialog, no ANR and no
     * death, which is the app frozen on the last frame. It also replaced the app's own handler, so
     * the crash never reached the screen that exists to report it. The handler is now chained to the
     * one it replaced, so the app's crash reporting still runs and the process ends the way it
     * should, and it is removed when this screen closes.
     */
    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        val handler = Thread.UncaughtExceptionHandler { thread, throwable ->
            logcat(LogPriority.ERROR, throwable) { "the player stopped on an uncaught exception" }
            // Only best effort: when the crash is on the main thread there is no looper left to
            // draw a toast or close the screen, and the report is what the user ends up seeing.
            runCatching { runOnUiThread { toast(throwable.message) } }
            runCatching { finish() }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            }
        }
        previousCrashHandler = previous
        crashHandler = handler
        Thread.setDefaultUncaughtExceptionHandler(handler)
    }

    override fun onDestroy() {
        // Only if nothing replaced ours in the meantime, so a handler installed later is not lost.
        if (crashHandler != null && Thread.getDefaultUncaughtExceptionHandler() === crashHandler) {
            Thread.setDefaultUncaughtExceptionHandler(previousCrashHandler)
        }
        crashHandler = null
        previousCrashHandler = null

        player.isExiting = true
        // Before the player goes: nothing this activity started may reach mpv afterwards.
        playerScope.cancel()
        engineManager.release()

        httpServer?.stop()
        httpServer = null

        audioFocusRequest?.let {
            AudioManagerCompat.abandonAudioFocusRequest(audioManager, it)
        }
        audioFocusRequest = null

        mediaSession?.let {
            it.isActive = false
            it.release()
        }

        if (noisyReceiver.initialized) {
            unregisterReceiver(noisyReceiver)
            noisyReceiver.initialized = false
        }

        // The picture-in-picture receiver is registered in the PiP callback and was unregistered
        // only by the same callback. An activity destroyed while still in PiP never gets that
        // second callback, and the receiver stays registered against a dead activity: it leaks the
        // activity and keeps delivering intents to a player that no longer exists. Guarded, so a
        // double unregister cannot throw.
        pipReceiver?.let {
            runCatching { unregisterReceiver(it) }
            pipReceiver = null
        }

        // Before the core goes: the checks in the jobs this activity started read this, and
        // isExiting is not the same thing - an ordinary pause sets that one as well.
        playerDestroyed = true
        MPVLib.removeLogObserver(playerObserver)
        MPVLib.removeObserver(playerObserver)
        player.destroy()

        // The bridge and the player's queue go with the player itself, not with the screen going
        // out of sight: pressing Home while casting used to detach them in onStop, which left the
        // cast running with no queue behind it - the bar's next/previous went dead, the end of an
        // episode could not resolve a next one, and the episode's end never reached the player, so
        // the trackers and delete-after-watch did not run.
        CastController.detachPlayer(castBridge)

        super.onDestroy()
    }

    /** Whether he was watching when the player left the screen, so a return puts it back. */
    private var wasPlayingWhenLeaving = false

    /** Whether the video was paused because the window lost focus, so the focus coming back resumes it. */
    private var pausedByFocusLoss = false

    /** Whether it was playing when that focus was lost: a video he had paused stays paused. */
    private var wasPlayingOnFocusLoss = false

    /** Whether the player went with the activity itself, rather than losing focus to another window. */
    private var leftTheApp = false

    /**
     * Whether the app itself asked for picture-in-picture a moment ago.
     *
     * onPause runs as part of entering it, and whether the framework has already flipped
     * isInPictureInPictureMode by then is not something to rely on: without this the leaving path
     * paused the video and the return resumed it, which is a blip on his screen for a PiP he asked
     * for.
     */
    private var enteringPip = false

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            // Focus is back and he is still here: the shade was closed or the floating window went
            // away, and the video picks up where it was - if it was playing when the focus left.
            val resume = pausedByFocusLoss && wasPlayingOnFocusLoss
            pausedByFocusLoss = false
            wasPlayingOnFocusLoss = false
            wasPlayingWhenLeaving = false
            if (resume && !CastController.isCastingFromPlayer()) viewModel.unpause()
            return
        }
        // The notifications shade and another app's floating window both take the window's focus
        // without taking the screen. A video that was playing is paused for either, and it is put
        // back when the focus returns - a video he had paused himself is never touched, and neither
        // is one that is casting.
        if (isInPictureInPictureMode) return
        if (CastController.isCastingFromPlayer()) return
        // Any window of the player's own is a window of its own and takes the focus with it: that is
        // not the phone asking for attention, and pausing for it would pause on every dialog.
        if (PlayerOwnWindows.open > 0) return
        if (viewModel.dialogShown.value != Dialogs.None) return
        // A video he paused himself is left alone: only one that was playing is paused here, and
        // only one that was playing is put back when the focus returns.
        if (!viewModel.isPlaying) return
        pausedByFocusLoss = true
        wasPlayingOnFocusLoss = true
        viewModel.pause()
    }

    override fun onPause() {
        viewModel.saveCurrentEpisodeWatchingProgress()

        if (isInPictureInPictureMode || enteringPip) {
            super.onPause()
            return
        }

        player.isExiting = true
        if (isFinishing) {
            viewModel.deletePendingEpisodes()
            MPVLib.command(arrayOf("stop"))
        } else {
            // He left the app: what was playing is put back when he returns, and what was paused
            // stays paused. Nothing here is a foreground service, so the video does not keep playing
            // behind another app.
            // What he left watching: the focus loss a moment earlier may have paused it already, and
            // that pause is this leaving one, so it is counted here and consumed - the focus coming
            // back on a return must not resume a second time.
            wasPlayingWhenLeaving = viewModel.isPlaying || pausedByFocusLoss
            pausedByFocusLoss = false
            wasPlayingOnFocusLoss = false
            leftTheApp = true
            viewModel.pause()
        }

        super.onPause()
    }

    override fun onStop() {
        window.attributes.screenBrightness.let {
            if (playerPreferences.rememberPlayerBrightness().get() && it != -1f) {
                playerPreferences.playerBrightnessValue().set(it)
            }
        }
        // The player runs on the device's own media volume, so the phone keeps a number the player
        // never reads back: the volume he set here is kept alongside it and put back when the player
        // opens, the same way the brightness is.
        if (playerPreferences.rememberPlayerVolume().get()) {
            playerPreferences.playerVolumeValue().set(viewModel.currentVolume.value.toFloat())
        }

        if (isInPictureInPictureMode && powerManager.isInteractive) {
            viewModel.deletePendingEpisodes()
        }

        super.onStop()
    }

    override fun onUserLeaveHint() {
        if (isPipSupportedAndEnabled && viewModel.isPlaying && playerPreferences.pipOnExit().get()) {
            // The form that takes the params answers whether it was accepted; the bare call returns
            // nothing, so a refusal would go unnoticed exactly as before.
            enteringPip = enterPictureInPictureMode(createPipParams())
        }
        super.onUserLeaveHint()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Back closes what is open first, and only then does the PiP setting apply. The old handler
        // swallowed back whenever a sheet, panel or dialog was up: it neither closed it nor left the
        // player, so with PiP-on-exit back did nothing at all while something was open.
        val sheetOpen = viewModel.sheetShown.value != Sheets.None
        val panelOpen = viewModel.panelShown.value != Panels.None
        val dialogOpen = viewModel.dialogShown.value != Dialogs.None
        if (sheetOpen || panelOpen || dialogOpen) {
            when {
                sheetOpen -> viewModel.showSheet(Sheets.None)
                panelOpen -> viewModel.showPanel(Panels.None)
                else -> viewModel.showDialog(Dialogs.None)
            }
        } else if (isPipSupportedAndEnabled && viewModel.isPlaying && playerPreferences.pipOnExit().get() &&
            enterPictureInPictureMode(createPipParams())
        ) {
            enteringPip = true
        } else {
            super.onBackPressed()
        }
    }

    override fun onStart() {
        super.onStart()
        // The features switch turns casting off everywhere: with it off the Cast SDK is not even
        // started here, so nothing on this screen can reach a TV, and the servers sheet no longer
        // offers to send an episode anywhere.
        if (Injekt.get<tachiyomi.domain.feature.service.FeaturePreferences>().cast().get()) {
            CastController.init(this)
            CastController.attachPlayer(castBridge, castQueue)
        } else {
            CastController.detachPlayer(castBridge)
        }
        setPictureInPictureParams(createPipParams())
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.setFlags(
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        )
        applyKeepScreenOn(!viewModel.paused.value)
        binding.root.systemUiVisibility =
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LOW_PROFILE
        windowInsetsController.hide(WindowInsetsCompat.Type.systemBars())
        windowInsetsController.hide(WindowInsetsCompat.Type.navigationBars())
        windowInsetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode = if (playerPreferences.playerFullscreen().get()) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
            }
        }

        if (playerPreferences.rememberPlayerBrightness().get()) {
            playerPreferences.playerBrightnessValue().get().let {
                if (it != -1f) viewModel.changeBrightnessTo(it)
            }
        }

        if (playerPreferences.rememberPlayerVolume().get()) {
            playerPreferences.playerVolumeValue().get().let {
                if (it >= 0f) viewModel.changeVolumeTo(it.toInt())
            }
        }
    }

    private fun executeMPVCommand(commands: Array<String>) {
        if (!player.isExiting) {
            MPVLib.command(commands)
        }
    }

    private fun UniFile.writeText(text: String) {
        this.openOutputStream().use {
            it.write(text.toByteArray())
        }
    }

    private fun setupPlayerMPV() {
        val logLevel = if (networkPreferences.verboseLogging().get()) "info" else "warn"

        val mpvDir = UniFile.fromFile(applicationContext.filesDir)!!.createDirectory(MPV_DIR)!!

        val mpvConfFile = mpvDir.createFile("mpv.conf")!!
        advancedPlayerPreferences.mpvConf().get().let { mpvConfFile.writeText(it) }
        val mpvInputFile = mpvDir.createFile("input.conf")!!
        advancedPlayerPreferences.mpvInput().get().let { mpvInputFile.writeText(it) }

        copyUserFiles(mpvDir)
        copyAssets(mpvDir)
        copyFontsDirectory(mpvDir)

        MPVLib.setOptionString("sub-ass-force-margins", "yes")
        MPVLib.setOptionString("sub-use-margins", "yes")

        player.initialize(
            configDir = mpvDir.filePath!!,
            cacheDir = applicationContext.cacheDir.path,
            logLvl = logLevel,
        )
        MPVLib.addLogObserver(playerObserver)
        MPVLib.addObserver(playerObserver)
    }

    private fun copyUserFiles(mpvDir: UniFile) {
        // First, delete all present scripts
        val scriptsDir = { mpvDir.createDirectory(MPV_SCRIPTS_DIR) }
        val scriptOptsDir = { mpvDir.createDirectory(MPV_SCRIPTS_OPTS_DIR) }
        val shadersDir = { mpvDir.createDirectory(MPV_SHADERS_DIR) }

        scriptsDir()?.delete()
        scriptOptsDir()?.delete()
        shadersDir()?.delete()

        // Then, copy the user files from the Aniyomi directory
        if (advancedPlayerPreferences.mpvUserFiles().get()) {
            storageManager.getScriptsDirectory()?.listFiles()?.forEach { file ->
                val outFile = scriptsDir()?.createFile(file.name)
                outFile?.let {
                    file.openInputStream().copyTo(it.openOutputStream())
                }
            }
            storageManager.getScriptOptsDirectory()?.listFiles()?.forEach { file ->
                val outFile = scriptOptsDir()?.createFile(file.name)
                outFile?.let {
                    file.openInputStream().copyTo(it.openOutputStream())
                }
            }
            storageManager.getShadersDirectory()?.listFiles()?.forEach { file ->
                val outFile = shadersDir()?.createFile(file.name)
                outFile?.let {
                    file.openInputStream().copyTo(it.openOutputStream())
                }
            }
        }

        // Copy over the bridge file
        val luaFile = scriptsDir()?.createFile("aniyomi.lua")
        val luaBridge = assets.open("aniyomi.lua")
        luaFile?.openOutputStream()?.bufferedWriter()?.use { scriptLua ->
            luaBridge.bufferedReader().use { scriptLua.write(it.readText()) }
        }
    }

    private fun copyAssets(mpvDir: UniFile) {
        val assetManager = this.assets
        val files = arrayOf("subfont.ttf", "cacert.pem")
        for (filename in files) {
            var ins: InputStream? = null
            var out: OutputStream? = null
            try {
                ins = assetManager.open(filename, AssetManager.ACCESS_STREAMING)
                val outFile = mpvDir.createFile(filename)!!
                // Note that .available() officially returns an *estimated* number of bytes available
                // this is only true for generic streams, asset streams return the full file size
                if (outFile.length() == ins.available().toLong()) {
                    logcat(LogPriority.VERBOSE) { "Skipping copy of asset file (exists same size): $filename" }
                    continue
                }
                out = outFile.openOutputStream()
                ins.copyTo(out)
                logcat(LogPriority.WARN) { "Copied asset file: $filename" }
            } catch (e: IOException) {
                logcat(LogPriority.ERROR, e) { "Failed to copy asset file: $filename" }
            } finally {
                ins?.close()
                out?.close()
            }
        }
    }

    /**
     * Runs [block] only while the player still exists.
     *
     * The check sits next to the mpv call, after the work that preceded it, so a job that finishes
     * late writes nothing rather than reaching a destroyed core.
     */
    private inline fun ifPlayerAlive(block: () -> Unit) {
        if (!isDestroyed && !isFinishing && !playerDestroyed) block()
    }

    private fun copyFontsDirectory(mpvDir: UniFile) {
        // TODO: I think this is a bad hack.
        //  We need to find a way to let MPV directly access our fonts directory.
        playerScope.launchIO {
            val fontsDirectory = mpvDir.createDirectory(MPV_FONTS_DIR)!!

            storageManager.getFontsDirectory()?.listFiles()?.forEach { font ->
                val outFile = fontsDirectory.createFile(font.name)
                outFile?.let {
                    font.openInputStream().copyTo(it.openOutputStream())
                }
            }

            // A large font directory on a slow card can take longer to copy than the screen lives,
            // so the check is here, after the copy, and not only where the job started.
            ifPlayerAlive {
                MPVLib.setPropertyString("sub-fonts-dir", fontsDirectory.filePath!!)
                MPVLib.setPropertyString("osd-fonts-dir", fontsDirectory.filePath!!)
            }
        }
    }

    fun setupCustomButtons(buttons: List<CustomButton>) {
        playerScope.launchIO {
            val scriptsDir = {
                UniFile.fromFile(applicationContext.filesDir)
                    ?.createDirectory(MPV_DIR)
                    ?.createDirectory(MPV_SCRIPTS_DIR)
            }

            val primaryButtonId = viewModel.primaryButton.value?.id ?: 0L

            val customButtonsContent = buildString {
                append(
                    """
                        local lua_modules = mp.find_config_file('scripts')
                        if lua_modules then
                            package.path = package.path .. ';' .. lua_modules .. '/?.lua;' .. lua_modules .. '/?/init.lua;' .. '${scriptsDir()!!.filePath}' .. '/?.lua'
                        end
                        local aniyomi = require 'aniyomi'
                    """.trimIndent(),
                )

                buttons.forEach { button ->
                    append(
                        """
                            ${button.getButtonOnStartup(primaryButtonId)}
                            function button${button.id}()
                                ${button.getButtonContent(primaryButtonId)}
                            end
                            mp.register_script_message('call_button_${button.id}', button${button.id})
                            function button${button.id}long()
                                ${button.getButtonLongPressContent(primaryButtonId)}
                            end
                            mp.register_script_message('call_button_${button.id}_long', button${button.id}long)
                        """.trimIndent(),
                    )
                }
            }

            val file = scriptsDir()?.createFile("custombuttons.lua")
            file?.openOutputStream()?.bufferedWriter()?.use {
                it.write(customButtonsContent)
            }

            ifPlayerAlive {
                file?.let {
                    MPVLib.command(arrayOf("load-script", it.filePath))
                }
            }
        }
    }

    /**
     * The audio focus, for whichever engine plays. The audio chain is not here: it is libmpv's, and
     * it is written in [setupPlayerEngine] for the engine that was actually built.
     */
    private fun setupPlayerAudio() {
        val request = AudioFocusRequestCompat.Builder(AudioManagerCompat.AUDIOFOCUS_GAIN).also {
            it.setAudioAttributes(
                AudioAttributesCompat.Builder().setUsage(AudioAttributesCompat.USAGE_MEDIA)
                    .setContentType(AudioAttributesCompat.CONTENT_TYPE_MUSIC).build(),
            )
            it.setOnAudioFocusChangeListener(audioFocusChangeListener)
        }.build()
        AudioManagerCompat.requestAudioFocus(audioManager, request).let {
            if (it == AudioManager.AUDIOFOCUS_REQUEST_FAILED) return@let
            audioFocusRequest = request
        }
    }

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener {
        when (it) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            -> {
                val oldRestore = restoreAudioFocus
                val wasPlayerPaused = !viewModel.isPlaying
                viewModel.pause()
                restoreAudioFocus = {
                    oldRestore()
                    if (!wasPlayerPaused) viewModel.unpause()
                }
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                MPVLib.command(arrayOf("multiply", "volume", "0.5"))
                restoreAudioFocus = {
                    MPVLib.command(arrayOf("multiply", "volume", "2"))
                }
            }

            AudioManager.AUDIOFOCUS_GAIN -> {
                restoreAudioFocus()
                restoreAudioFocus = {}
            }

            AudioManager.AUDIOFOCUS_REQUEST_FAILED -> {
                logcat(LogPriority.DEBUG) { "didn't get audio focus" }
            }
        }
    }

    override fun onResume() {
        if (!player.isExiting) {
            super.onResume()
            return
        }

        player.isExiting = false
        super.onResume()

        viewModel.currentVolume.update {
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).also {
                if (it < viewModel.maxVolume) viewModel.changeMPVVolumeTo(100)
            }
        }

        // Back from home: exactly what he left. Only a player that was playing starts again, and a
        // cast keeps its own state - the phone's return is not the TV's.
        if (leftTheApp && wasPlayingWhenLeaving && !CastController.isCastingFromPlayer()) {
            viewModel.unpause()
        }
        leftTheApp = false
        wasPlayingWhenLeaving = false
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        if (!isInPictureInPictureMode) {
            viewModel.applyCurrentAspect()
        } else {
            viewModel.hideControls()
        }
        super.onConfigurationChanged(newConfig)
    }

    fun showToast(message: String) {
        runOnUiThread { toast(message) }
    }

    // A bunch of observers

    internal fun onObserverEvent(property: String, value: Long) {
        if (player.isExiting) return
        when (property) {
            "time-pos" -> {
                viewModel.updatePlayBackPos(value.toFloat())
                viewModel.setChapter(value.toFloat())
            }
            "demuxer-cache-time" -> viewModel.updateReadAhead(value = value)
            "volume" -> viewModel.setMPVVolume(value.toInt())
            "volume-max" -> viewModel.volumeBoostCap = value.toInt() - 100
            // "chapter" -> viewModel.updateChapter(value)
            "duration" -> viewModel.duration.update { value.toFloat() }
            "user-data/current-anime/intro-length" -> viewModel.setAnimeSkipIntroLength(value)
        }
    }

    internal fun onObserverEvent(property: String) {
        if (player.isExiting) return
        when (property) {
            "chapter-list" -> {
                viewModel.loadChapters()
                // Not chapter 0: that put the first chapter's name on the line until the next
                // time-pos tick, whatever was playing. The list is re-read against the position.
                viewModel.setChapter(viewModel.pos.value)
            }
            "track-list" -> viewModel.loadTracks()
        }
    }

    internal fun onObserverEvent(property: String, value: Boolean) {
        if (player.isExiting) return
        when (property) {
            "pause" -> {
                if (value && player.paused == true) {
                    viewModel.pause()
                } else if (!value && player.paused == false) {
                    viewModel.unpause()
                }

                runCatching {
                    setPictureInPictureParams(createPipParams())
                }
            }

            "paused-for-cache" -> {
                viewModel.isLoading.update { value }
            }

            "seeking" -> {
                viewModel.isLoading.update { value }
            }

            // The end of an episode is read from the engine's own state in the view model, for
            // both engines. It used to be libmpv's flag alone, which is why the default engine
            // never moved on to the next episode.
        }
    }

    val trackId: (String) -> Int? = {
        when (it) {
            "auto" -> null
            "no" -> -1
            else -> it.toInt()
        }
    }

    internal fun onObserverEvent(property: String, value: String) {
        if (player.isExiting) return
        when (property.substringBeforeLast("/")) {
            "aid" -> trackId(value)?.let { viewModel.updateAudio(it) }
            "sid" -> trackId(value)?.let { viewModel.updateSubtitle(it, viewModel.selectedSubtitles.value.second) }
            "secondary-sid" -> trackId(value)?.let {
                viewModel.updateSubtitle(viewModel.selectedSubtitles.value.first, it)
            }
            "hwdec", "hwdec-current" -> viewModel.getDecoder()
            "user-data/aniyomi" -> viewModel.handleLuaInvocation(property, value)
        }
    }

    @SuppressLint("NewApi")
    internal fun onObserverEvent(property: String, value: Double) {
        if (player.isExiting) return
        when (property) {
            "speed" -> viewModel.playbackSpeed.update { value.toFloat() }
            "video-params/aspect" -> if (isPipSupportedAndEnabled) createPipParams()
        }
    }

    internal fun event(eventId: Int) {
        if (player.isExiting) return
        when (eventId) {
            MPVLib.mpvEventId.MPV_EVENT_FILE_LOADED -> {
                viewModel.viewModelScope.launchIO { fileLoaded() }
            }
            // A seek only shows the circle if it is still going after a moment; a quick keyframe
            // seek is over before then and never fades the controls at all.
            MPVLib.mpvEventId.MPV_EVENT_END_FILE -> {
                // A file that will not open ends here, and nothing was ever said about it: the
                // screen sat on a black frame while the default engine toasted. mpv keeps the
                // reason on the property this reads, and a version that does not have it answers
                // null, so a failure is the only thing that can be said and nothing else changes.
                val reason = runCatching { MPVLib.getPropertyString("end-file/reason") }.getOrNull()
                if (reason == "error") {
                    viewModel.isLoading.update { false }
                    launchUI { toast(AYMR.strings.stream_will_not_open) }
                }
            }
            MPVLib.mpvEventId.MPV_EVENT_SEEK -> viewModel.onSeekStarted()
            MPVLib.mpvEventId.MPV_EVENT_PLAYBACK_RESTART -> {
                player.isExiting = false
                viewModel.onSeekSettled()
            }
        }
    }

    fun createPipParams(): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val anime = viewModel.currentAnime.value
            val episode = viewModel.currentEpisode.value

            if (anime != null && episode != null) {
                builder.setTitle(anime.title).setSubtitle(episode.name)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val autoEnter = playerPreferences.pipOnExit().get()
            builder.setAutoEnterEnabled(player.paused == false && autoEnter)
            builder.setSeamlessResizeEnabled(player.paused == false && autoEnter)
        }
        builder.setActions(
            createPipActions(
                context = this,
                isPaused = player.paused ?: true,
                replaceWithPrevious = playerPreferences.pipReplaceWithPrevious().get(),
                playlistCount = viewModel.currentPlaylist.value.size,
                playlistPosition = viewModel.getCurrentEpisodeIndex(),
            ),
        )
        builder.setSourceRectHint(pipRect)
        // The shape comes from whichever engine is playing. It was read from libmpv alone, so on
        // Media3 the window was given no shape at all.
        val engineShape = viewModel.engineState.value
            ?.takeIf { it.videoWidth > 0 && it.videoHeight > 0 }
        if (engineShape != null) {
            val rational = engineShape.videoHeight.toFloat() / engineShape.videoWidth.toFloat()
            if (rational in 0.42..2.38) {
                builder.setAspectRatio(Rational(engineShape.videoWidth, engineShape.videoHeight))
            }
        } else {
            player.videoH?.let {
                val height = it
                // A player that cannot report its aspect used to be a `!!` here, so entering PiP
                // while a stream was still settling, or during a rotation, crashed the app. Without
                // an aspect there is nothing worth telling the system and the default window shape
                // stays.
                val aspect = player.getVideoOutAspect()
                if (aspect != null && aspect > 0.0) {
                    val width = (height * aspect).toInt()
                    if (width > 0) {
                        val rational = Rational(height, width).toFloat()
                        if (rational in 0.42..2.38) builder.setAspectRatio(Rational(width, height))
                    }
                }
            }
        }
        return builder.build()
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        // Whatever the order of this callback and onPause, the question is answered by the mode now.
        enteringPip = false
        if (!isInPictureInPictureMode) {
            pipReceiver?.let {
                runCatching { unregisterReceiver(it) }
                pipReceiver = null
            }
        } else {
            setPictureInPictureParams(createPipParams())
            viewModel.hideControls()
            viewModel.hideSeekBar()
            viewModel.isBrightnessSliderShown.update { false }
            viewModel.isVolumeSliderShown.update { false }
            viewModel.sheetShown.update { Sheets.None }
            pipReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent == null || intent.action != PIP_INTENTS_FILTER) return
                    when (intent.getIntExtra(PIP_INTENT_ACTION, 0)) {
                        PIP_PAUSE -> viewModel.pause()
                        PIP_PLAY -> viewModel.unpause()
                        PIP_NEXT -> viewModel.changeEpisode(false)
                        PIP_PREVIOUS -> viewModel.changeEpisode(true)
                        PIP_SKIP -> viewModel.seekBy(10)
                    }
                    setPictureInPictureParams(createPipParams())
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(pipReceiver, IntentFilter(PIP_INTENTS_FILTER), RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(pipReceiver, IntentFilter(PIP_INTENTS_FILTER))
            }
        }

        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
    }

    /**
     * Whether the picture is wider than it is tall, taken from whichever engine is playing: the
     * shape was read from libmpv only, so on Media3 this always answered "portrait".
     */
    private fun videoIsWide(): Boolean {
        viewModel.engineState.value?.takeIf { it.videoWidth > 0 && it.videoHeight > 0 }?.let {
            return it.videoWidth > it.videoHeight
        }
        return (player.getVideoOutAspect() ?: 0.0) > 1.0
    }

    private fun setupPlayerOrientation() {
        if (player.isExiting) return
        applyPlayerOrientation(viewModel.currentOrientation())
    }

    /** Puts one rotation on the window. */
    internal fun applyPlayerOrientation(orientation: PlayerOrientation) {
        requestedOrientation = when (orientation) {
            PlayerOrientation.Free -> ActivityInfo.SCREEN_ORIENTATION_SENSOR
            PlayerOrientation.Video -> if (videoIsWide()) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            }

            PlayerOrientation.Portrait -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            PlayerOrientation.ReversePortrait -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
            PlayerOrientation.SensorPortrait -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            PlayerOrientation.Landscape -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            PlayerOrientation.ReverseLandscape -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            PlayerOrientation.SensorLandscape -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                viewModel.changeVolumeBy(1)
                viewModel.displayVolumeSlider()
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                viewModel.changeVolumeBy(-1)
                viewModel.displayVolumeSlider()
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> viewModel.handleLeftDoubleTap()
            KeyEvent.KEYCODE_DPAD_RIGHT -> viewModel.handleRightDoubleTap()
            KeyEvent.KEYCODE_SPACE -> viewModel.pauseUnpause()
            KeyEvent.KEYCODE_MEDIA_STOP -> finishAndRemoveTask()

            KeyEvent.KEYCODE_MEDIA_REWIND -> viewModel.handleLeftDoubleTap()
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> viewModel.handleRightDoubleTap()

            // other keys should be bound by the user in input.conf ig
            else -> {
                event?.let { player.onKey(it) }
                super.onKeyDown(keyCode, event)
            }
        }
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (player.onKey(event!!)) return true
        return super.onKeyUp(keyCode, event)
    }

    private fun setupMediaSession() {
        val previousAction = gesturePreferences.mediaPreviousGesture().get()
        val playAction = gesturePreferences.mediaPlayPauseGesture().get()
        val nextAction = gesturePreferences.mediaNextGesture().get()

        mediaSession = MediaSession(this, "PlayerActivity").apply {
            setCallback(
                object : MediaSession.Callback() {
                    override fun onPlay() {
                        when (playAction) {
                            SingleActionGesture.None -> {}
                            SingleActionGesture.Seek -> {}
                            SingleActionGesture.PlayPause -> {
                                super.onPlay()
                                viewModel.unpause()
                            }
                            SingleActionGesture.Custom -> {
                                MPVLib.command(arrayOf("keypress", CustomKeyCodes.MediaPlay.keyCode))
                            }

                            SingleActionGesture.Switch -> {}
                        }
                    }

                    override fun onPause() {
                        when (playAction) {
                            SingleActionGesture.None -> {}
                            SingleActionGesture.Seek -> {}
                            SingleActionGesture.PlayPause -> {
                                super.onPause()
                                viewModel.pause()
                            }
                            SingleActionGesture.Custom -> {
                                MPVLib.command(arrayOf("keypress", CustomKeyCodes.MediaPlay.keyCode))
                            }

                            SingleActionGesture.Switch -> {}
                        }
                    }

                    override fun onSkipToPrevious() {
                        when (previousAction) {
                            SingleActionGesture.None -> {}
                            SingleActionGesture.Seek -> {
                                viewModel.leftSeek()
                            }
                            SingleActionGesture.PlayPause -> {
                                viewModel.pauseUnpause()
                            }
                            SingleActionGesture.Custom -> {
                                MPVLib.command(arrayOf("keypress", CustomKeyCodes.MediaPrevious.keyCode))
                            }

                            SingleActionGesture.Switch -> viewModel.changeEpisode(true)
                        }
                    }

                    override fun onSkipToNext() {
                        when (nextAction) {
                            SingleActionGesture.None -> {}
                            SingleActionGesture.Seek -> {
                                viewModel.rightSeek()
                            }
                            SingleActionGesture.PlayPause -> {
                                viewModel.pauseUnpause()
                            }
                            SingleActionGesture.Custom -> {
                                MPVLib.command(arrayOf("keypress", CustomKeyCodes.MediaNext.keyCode))
                            }

                            SingleActionGesture.Switch -> viewModel.changeEpisode(false)
                        }
                    }

                    override fun onStop() {
                        super.onStop()
                        isActive = false
                        this@PlayerActivity.onStop()
                    }
                },
            )
            setPlaybackState(
                PlaybackState.Builder()
                    .setActions(
                        PlaybackState.ACTION_PLAY or
                            PlaybackState.ACTION_PAUSE or
                            PlaybackState.ACTION_STOP or
                            PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                            PlaybackState.ACTION_SKIP_TO_NEXT,
                    )
                    .build(),
            )
            isActive = true
        }

        val filter = IntentFilter().apply { addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY) }
        registerReceiver(noisyReceiver, filter)
        noisyReceiver.initialized = true
    }

    // ==== END MPVKT ====

    override fun onSaveInstanceState(outState: Bundle) {
        if (!isChangingConfigurations) {
            viewModel.onSaveInstanceStateNonConfigurationChange()
        }
        super.onSaveInstanceState(outState)
    }

    /**
     * Switches to the episode based on [episodeId],
     * @param episodeId id of the episode to switch the player to
     * @param autoPlay whether the episode is switching due to auto play
     */
    internal fun changeEpisode(episodeId: Long?, autoPlay: Boolean = false) {
        viewModel.sheetShown.update { _ -> Sheets.None }
        viewModel.panelShown.update { _ -> Panels.None }
        viewModel.pause()
        viewModel.isLoading.update { _ -> true }
        viewModel.resetState()

        lifecycleScope.launch {
            viewModel.updateIsLoadingEpisode(true)
            viewModel.updateIsLoadingHosters(true)
            viewModel.cancelHosterVideoLinksJob()

            val pipEpisodeToasts = playerPreferences.pipEpisodeToasts().get()
            val switchMethod = viewModel.loadEpisode(episodeId)
            // The flags are read from the playlist the player is on now. Computed before this
            // coroutine ran, they described the episode that was being left, so on episode 2 the
            // previous button was hidden and on the last episode next only toasted.
            // Asked of the same function the arrows are answered by, so the buttons are lit exactly
            // where a press would go somewhere.
            viewModel.updateHasPreviousEpisode(viewModel.hasAdjacentEpisode(previous = true))
            viewModel.updateHasNextEpisode(viewModel.hasAdjacentEpisode(previous = false))

            viewModel.updateIsLoadingHosters(false)

            when (switchMethod) {
                null -> {
                    if (viewModel.currentAnime.value != null && !autoPlay) {
                        launchUI { toast(AYMR.strings.no_next_episode) }
                    }
                    viewModel.isLoading.update { _ -> false }
                }

                else -> {
                    if (switchMethod.hosterList != null) {
                        when {
                            switchMethod.hosterList.isEmpty() -> setInitialEpisodeError(
                                PlayerViewModel.ExceptionWithStringResource(
                                    "Hoster list is empty",
                                    AYMR.strings.no_hosters,
                                ),
                            )
                            else -> {
                                viewModel.loadHosters(
                                    source = switchMethod.source,
                                    hosterList = switchMethod.hosterList,
                                    hosterIndex = -1,
                                    videoIndex = -1,
                                )
                            }
                        }
                    } else {
                        logcat(LogPriority.ERROR) { "Error getting links" }
                    }

                    if (isInPictureInPictureMode && pipEpisodeToasts) {
                        launchUI { toast(switchMethod.episodeTitle) }
                    }
                }
            }
        }
    }

    fun setVideo(video: Video?, position: Long? = null) {
        if (player.isExiting) return
        if (video == null) return
        httpServer?.stop()
        httpServer = null

        setHttpOptions(video)

        var startPositionMs = 0L
        if (viewModel.isLoadingEpisode.value) {
            viewModel.currentEpisode.value?.let { episode ->
                // An episode comes back to the second he stopped at, whatever the watched flag says:
                // the flag is set at 85%, and a quarter of an hour still to watch is not a reason to
                // start over. Only an episode that is really at its end starts again, and the
                // setting for it still overrides even that. The rule itself lives in EpisodeResume,
                // where the cast reads it too.
                val resumePosition = position
                    ?: EpisodeResume.positionMs(
                        episode.last_second_seen,
                        episode.total_seconds,
                        playerPreferences.preserveWatchingPosition().get(),
                    )
                startPositionMs = resumePosition
                MPVLib.command(arrayOf("set", "start", "${resumePosition / 1000F}"))
            }
        } else {
            // Switching server or quality inside the same episode: stay where the viewer is. The
            // libmpv view holds nothing while Media3 plays, so its time position is null and this
            // used to fall back to 0, which restarted the episode on a quality change.
            // A caller that names a position means it: the engine switch hands over the second the
            // other engine had reached, and the engine taking over has nothing loaded to read one
            // from, so without this the episode went back to the start.
            // A position that belongs to another episode is not this episode's. The load flag can be
            // down by the time the new item is set, and pos then still held the episode he left, so
            // pressing next started the new episode at the old episode's minute instead of at its
            // own second. The same rule the branch above uses answers for the episode being opened.
            val episode = viewModel.currentEpisode.value
            val posIsThisEpisode = episode != null && viewModel.posEpisodeId.value == episode.id
            val currentPositionMs = position ?: when {
                posIsThisEpisode && viewModel.isMedia3Engine -> (viewModel.pos.value * 1000L).toLong()
                posIsThisEpisode -> (player.timePos ?: 0) * 1000L
                episode != null -> EpisodeResume.positionMs(
                    episode.last_second_seen,
                    episode.total_seconds,
                    playerPreferences.preserveWatchingPosition().get(),
                )
                else -> 0L
            }
            if (currentPositionMs > 0L) {
                startPositionMs = currentPositionMs
                MPVLib.command(arrayOf("set", "start", "${currentPositionMs / 1000F}"))
            }
        }

        val videoOptions = video.mpvArgs.joinToString(",") { (option, value) ->
            "$option=\"$value\""
        }

        if (torrentPreferences.torrServerEnable().get() &&
            (
                video.videoUrl.startsWith(torrentServerApi.hostUrl) ||
                    video.videoUrl.startsWith("magnet") ||
                    video.videoUrl.endsWith("torrent")
                )
        ) {
            // On the player's own scope, not GlobalScope: leaving the player while TorrServer is
            // still adding a torrent used to let the load reach mpv after the core was destroyed.
            playerScope.launchIO {
                TorrentServerService.start()
                torrentLinkHandler(video.videoUrl, video.videoTitle, videoOptions, video, startPositionMs)
            }
        } else {
            playerScope.launchIO {
                val httpSource = viewModel.currentSource.value as? AnimeHttpSource
                var videoUrl: String = video.videoUrl
                if (video.usesHttpServer() && httpSource != null) {
                    val port = try {
                        httpServer = httpSource.createHttpServer()
                        httpServer?.start()
                        httpServer?.listeningPort ?: 0
                    } catch (e: Exception) {
                        logcat(LogPriority.ERROR, e) { "Failed to start http server" }
                        launchUI {
                            toast(AYMR.strings.http_server_start_failure)
                        }
                        return@launchIO
                    }

                    val newVideo = video.copyHttpServer(port)
                    videoUrl = newVideo.videoUrl
                    viewModel.updateVideo(newVideo)
                }

                val media3Engine = viewModel.playerEngine
                    ?.takeIf { it.type == PlayerEngineType.MEDIA3 }
                if (media3Engine != null) {
                    // A video that lives on this phone is handed to ExoPlayer exactly as the source
                    // gave it. `parseVideoUrl` below is libmpv's helper: it opens the content uri,
                    // closes it again and answers with a filesystem path or an "fd://" handle, which
                    // is a thing only libmpv can read. ExoPlayer reads a content uri and a file path
                    // itself and can open neither of those two, so a video from the «Aniyomi videos»
                    // folder was never started and never failed: the player sat in buffering for ever
                    // with 0:00 on the clock.
                    val media3Uri = if (isLocalVideoUrl(videoUrl)) {
                        videoUrl
                    } else {
                        parseVideoUrl(videoUrl).orEmpty()
                    }
                    // The extension's own headers, the same set the libmpv path hands mpv below:
                    // a CDN that only wants a Referer refuses the request without them, and
                    // ExoPlayer's data source sends none unless it is told to.
                    val media3Headers = (video.headers ?: httpSource?.headers)
                        ?.toMultimap()
                        ?.mapValues { it.value.firstOrNull() ?: "" }
                        .orEmpty()
                    // A source that hands its sound as a stream of its own - YouTube's higher
                    // qualities do - would play silent here, because ExoPlayer takes the video and
                    // nothing else. The engine is given that stream with the picture so the two are
                    // played together. No quality is dropped for it: every one of them stays in the
                    // list, and the ones that carry their own sound simply have no stream to add.
                    val media3Audio = video.audioTracks.firstOrNull()?.url
                    // ExoPlayer only takes calls from the thread that built it, which is the main
                    // thread, so the engine call leaves this IO coroutine. The libmpv branch below
                    // stays here because libmpv is thread-safe.
                    // A link that names no file may still answer with a playlist, and a playlist in
                    // the buffer never moves on. The first bytes say which it is, read here on this
                    // coroutine and before the player is handed the link.
                    // What this item is, for the buffer: the episode, whether it is being played
                    // from this phone, and which server and quality it came from. None of those
                    // changes when the link is signed again, so the second opening finds the bytes
                    // the first one left behind. It is worked out before the sniff below, because
                    // the sniff has to ask the buffer whether this item is already there.
                    val bufferKey = PlayerBufferCache.itemKey(
                        episodeId = viewModel.currentEpisode.value?.id ?: -1L,
                        fromPhone = PartialStreamServer.isServing(media3Uri),
                        server = viewModel.currentHosterName
                            .ifBlank { PlayerBufferCache.serverOf(video.videoUrl) },
                        quality = video.videoTitle.ifBlank { video.resolution?.toString() ?: "?" },
                    )
                    // A link the source itself called a playlist is one whatever its address ends
                    // in: that type is the only evidence for an extension-less manifest, and it also
                    // tells the engine which manifest it is.
                    val declaredType = video.declaredMimeType()
                    declaredType?.let { media3Engine.markPlaylist(media3Uri, it) }
                    val namedManifest = media3Uri.endsWith(".m3u8", ignoreCase = true) ||
                        media3Uri.endsWith(".mpd", ignoreCase = true)
                    val looksLikePlaylist = !namedManifest &&
                        // Already in the buffer means it was a file when it was written: no need to
                        // spend a request asking again.
                        !PlayerBufferCache.hasContent(bufferKey) &&
                        PlaylistSniffer.isPlaylist(media3Uri, media3Headers)
                    when {
                        // The type comes with it: the sniffer only ever matches an "#EXTM3U" body,
                        // and a marked playlist with no type left the engine choosing the plain
                        // factory and reading the manifest as a progressive file.
                        looksLikePlaylist -> media3Engine.markPlaylist(
                            media3Uri,
                            "application/vnd.apple.mpegurl",
                        )
                        // Nothing says this is a manifest: a file, even if an earlier episode was a
                        // manifest under the same buffer key.
                        declaredType == null && !namedManifest -> media3Engine.markFile(media3Uri)
                    }
                    // The episode's own subtitles, handed over with the picture the way its sound
                    // stream is. The list says which extension brought each one.
                    val extensionName = viewModel.currentSource.value?.name
                    val extensionSubtitles = video.subtitleTracks.map { sub ->
                        SubtitleSources.note(
                            sub.lang,
                            extensionName ?: stringResource(AYMR.strings.subtitle_source_extension),
                        )
                        SubtitleSource(uri = sub.url, label = sub.lang)
                    }
                    launchUI {
                        media3Engine.setMedia(
                            uri = media3Uri,
                            headers = media3Headers,
                            startPositionMs = startPositionMs,
                            // A load that only exists to give a cast an address must not start
                            // playing: the TV is what plays, and this copy starting first is the
                            // sound that came out of the phone while the TV played the same thing.
                            autoPlay = !CastController.isCastingFromPlayer(),
                            audioUri = media3Audio,
                            cacheKey = bufferKey,
                            subtitles = extensionSubtitles,
                        )
                    }
                } else {
                    // libmpv starts a file the moment it is loaded, so a cast's local load - the one
                    // that exists only to give the TV an address - is opened paused instead. The
                    // Media3 branch above already does this; this is the same fix, one branch short
                    // before.
                    // The options are the fourth argument of loadfile, not a fifth beside it: mpv
                    // takes the url, the flags, the index and one options string, and anything after
                    // that makes it reject the whole call. MPVLib.command drops the error, so the
                    // file would simply never load.
                    val options = if (CastController.isCastingFromPlayer()) {
                        if (videoOptions.isBlank()) "pause=yes" else "$videoOptions,pause=yes"
                    } else {
                        videoOptions
                    }
                    ifPlayerAlive {
                        MPVLib.command(
                            arrayOf(
                                "loadfile",
                                parseVideoUrl(videoUrl).orEmpty(),
                                "replace",
                                "0",
                                options,
                            ),
                        )
                    }
                }
                // Every episode starts with the resize and rotation that are in force for it: this
                // episode's own choice, then this series', then the app-wide one. Applying them only
                // when the player was first built missed the series choice, because it is stored by
                // the series id and that id is not known until the episode's anime has been read.
                launchUI {
                    // Writes panscan and video-aspect-override: nothing to write to once the core
                    // is gone, and a resolve that finishes after the player closed used to try.
                    ifPlayerAlive {
                        viewModel.applyCurrentAspect()
                        // libmpv re-applies the rotation itself when the file loads; Media3 has no
                        // such event, so this is the only moment a rotation stored for the series
                        // reaches it.
                        if (viewModel.isMedia3Engine) setupPlayerOrientation()
                    }
                }
            }
        }
    }

    /**
     * Called from the presenter if the initial load couldn't load the videos of the episode. In
     * this case the player says why and closes.
     */
    private fun setInitialEpisodeError(error: Throwable) {
        logcat(LogPriority.ERROR, error)
        val message = if (error is PlayerViewModel.ExceptionWithStringResource) {
            stringResource(error.stringResource)
        } else {
            // Not the exception's own message: that put «HTTP 403», or the name of a Java class, in
            // an Arabic dialog - and this dialog is where he asks why the episode did not play. The
            // formatter the rest of the app uses says it in the app's words.
            with(this) { error.formattedMessage }
        }
        // A toast disappears before it is read and leaves a black player behind. Say why, then close.
        AlertDialog.Builder(this)
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton(stringResource(MR.strings.action_ok)) { _, _ -> finish() }
            .show()
    }

    private suspend fun torrentLinkHandler(
        videoUrl: String,
        title: String,
        videoOptions: String,
        video: Video,
        startPositionMs: Long,
    ) {
        var index = 0

        // check if link is from localSource
        if (videoUrl.startsWith("content://")) {
            val videoInputStream = applicationContext.contentResolver.openInputStream(videoUrl.toUri())
            val torrent = torrentServerApi.uploadTorrent(videoInputStream!!, title, false)
            val torrentUrl = torrentServerUtils.getTorrentPlayLink(torrent, 0)

            playTorrentLink(torrentUrl, videoOptions, video, startPositionMs)
            return
        }

        // check if link is from magnet, in that check if index is present
        if (videoUrl.startsWith("magnet")) {
            if (videoUrl.contains("index=")) {
                index = try {
                    videoUrl.substringAfter("index=").substringBefore("&").toInt()
                } catch (_: NumberFormatException) {
                    0
                }
            }
        }

        val currentTorrent = torrentServerApi.addTorrent(videoUrl, title, "", "", false)
        val videoTorrentUrl = torrentServerUtils.getTorrentPlayLink(currentTorrent, index)

        playTorrentLink(videoTorrentUrl, videoOptions, video, startPositionMs)
    }

    /**
     * Plays a torrent's play link on the engine that is actually in front.
     *
     * This road called MPVLib directly, and the libmpv view is hidden whenever Media3 renders
     * (`setupPlayerEngine`): with the default engine and TorrServer on, the torrent had sound and no
     * picture at all. The link is TorrServer's own address, so it is opened as it is.
     *
     * [startPositionMs] is the second the episode was left at, the same one the non-torrent branch
     * hands its engine: Media3 only seeks when it is above zero, so a torrent that dropped it opened
     * every episode at 0:00 and the engine switch started the episode over. The libmpv road needs
     * nothing here - the position is already on mpv's own `start`, set in setVideo.
     */
    private fun playTorrentLink(url: String, videoOptions: String, video: Video, startPositionMs: Long) {
        val engine = viewModel.playerEngine
        if (engine != null && engine.type == PlayerEngineType.MEDIA3) {
            val headers = (video.headers ?: (viewModel.currentSource.value as? AnimeHttpSource)?.headers)
                ?.toMultimap()
                ?.mapValues { it.value.firstOrNull() ?: "" }
                .orEmpty()
            val bufferKey = PlayerBufferCache.itemKey(
                episodeId = viewModel.currentEpisode.value?.id ?: -1L,
                fromPhone = PartialStreamServer.isServing(url),
                server = viewModel.currentHosterName
                    .ifBlank { PlayerBufferCache.serverOf(video.videoUrl) },
                quality = video.videoTitle.ifBlank { video.resolution?.toString() ?: "?" },
            )
            // The same subtitles the episode brings with it, as the file path hands over.
            val torrentExtensionName = viewModel.currentSource.value?.name
            val torrentSubtitles = video.subtitleTracks.map { sub ->
                SubtitleSources.note(
                    sub.lang,
                    torrentExtensionName ?: stringResource(AYMR.strings.subtitle_source_extension),
                )
                SubtitleSource(uri = sub.url, label = sub.lang)
            }
            playerScope.launchUI {
                engine.setMedia(
                    uri = url,
                    headers = headers,
                    startPositionMs = startPositionMs,
                    autoPlay = !CastController.isCastingFromPlayer(),
                    audioUri = video.audioTracks.firstOrNull()?.url,
                    cacheKey = bufferKey,
                    subtitles = torrentSubtitles,
                )
            }
        } else {
            // libmpv starts a file the moment it is loaded, so a cast's local load opens paused -
            // the same rule the non-torrent branch follows.
            val options = if (CastController.isCastingFromPlayer()) {
                if (videoOptions.isBlank()) "pause=yes" else "$videoOptions,pause=yes"
            } else {
                videoOptions
            }
            ifPlayerAlive {
                MPVLib.command(arrayOf("loadfile", url, "replace", "0", options))
            }
        }
        // Every episode starts with the resize and rotation in force for it - this episode's own,
        // then this series', then the app-wide one - exactly the step the non-torrent branch takes
        // after loading. This road skipped it, so a resize stored for the series never reached a
        // torrent, on either engine.
        playerScope.launchUI {
            ifPlayerAlive {
                viewModel.applyCurrentAspect()
                if (viewModel.isMedia3Engine) setupPlayerOrientation()
            }
        }
    }

    /**
     * A video that lives on this phone rather than behind a link: a file from the «Aniyomi videos»
     * folder, a download, or anything else the app already holds.
     */
    private fun isLocalVideoUrl(videoUrl: String): Boolean {
        return videoUrl.startsWith("content://") ||
            videoUrl.startsWith("file://") ||
            videoUrl.startsWith("/")
    }

    fun parseVideoUrl(videoUrl: String?): String? {
        return videoUrl?.toUri()?.resolveUri(this)
            ?: videoUrl
    }

    fun setHttpOptions(video: Video) {
        if (viewModel.isEpisodeOnline() != true) return
        val source = viewModel.currentSource.value as? AnimeHttpSource ?: return

        val headers = (video.headers ?: source.headers)
            .toMultimap()
            .mapValues { it.value.firstOrNull() ?: "" }
            .toMutableMap()

        val httpHeaderString = headers.map {
            it.key + ": " + it.value.replace(",", "\\,")
        }.joinToString(",")

        MPVLib.setOptionString("http-header-fields", httpHeaderString)

        // need to fix the cache
        // MPVLib.setOptionString("cache-on-disk", "yes")
        // val cacheDir = File(applicationContext.filesDir, "media").path
        // MPVLib.setOptionString("cache-dir", cacheDir)
    }

    /**
     * Called from the presenter when a screenshot is ready to be shared. It shows Android's
     * default sharing tool.
     */
    private fun onShareImageResult(uri: Uri, seconds: String) {
        val anime = viewModel.currentAnime.value ?: return
        val episode = viewModel.currentEpisode.value ?: return

        val intent = uri.toShareIntent(
            context = applicationContext,
            message = stringResource(AYMR.strings.share_screenshot_info, anime.title, episode.name, seconds),
        )
        startActivity(Intent.createChooser(intent, stringResource(MR.strings.action_share)))
    }

    /**
     * Called from the presenter when a screenshot is saved or fails. It shows a message
     * or logs the event depending on the [result].
     */
    private fun onSaveImageResult(result: PlayerViewModel.SaveImageResult) {
        when (result) {
            is PlayerViewModel.SaveImageResult.Success -> {
                toast(MR.strings.picture_saved)
            }
            is PlayerViewModel.SaveImageResult.Error -> {
                logcat(LogPriority.ERROR, result.error)
            }
        }
    }

    /**
     * Called from the presenter when a screenshot is set as art or fails.
     * It shows a different message depending on the [result].
     */
    private fun onSetAsArtResult(result: SetAsArt, artType: ArtType) {
        toast(
            when (result) {
                SetAsArt.Success ->
                    when (artType) {
                        ArtType.Cover -> MR.strings.cover_updated
                        ArtType.Background -> AYMR.strings.background_updated
                        ArtType.Thumbnail -> AYMR.strings.thumbnail_updated
                    }
                SetAsArt.AddToLibraryFirst -> MR.strings.notification_first_add_to_library
                SetAsArt.Error -> MR.strings.notification_cover_update_failed
            },
        )
    }

    // TODO: exception java.util.ConcurrentModificationException:
    //  UPDATE: MAY HAVE BEEN FIXED
    // at java.lang.Object java.util.ArrayList$Itr.next() (ArrayList.java:860)
    // at void eu.kanade.tachiyomi.ui.player.PlayerActivity.fileLoaded() (PlayerActivity.kt:1874)
    // at void eu.kanade.tachiyomi.ui.player.PlayerActivity.event(int) (PlayerActivity.kt:1566)
    // at void is.xyz.mpv.MPVLib.event(int) (MPVLib.java:86)
    private fun fileLoaded() {
        if (player.isExiting) return
        setMpvOptions()
        setMpvMediaTitle()
        // The player reports no length until the file is open, and a stream that reports none at all
        // - a live one - never got here: the tracks, the source's chapter marks and the skip lookup
        // all hung off the number, so the item played with no tracks and no chapters, and on the
        // session's first item the track list stayed "loading" so the preferred language never ran.
        // Only the AniSkip question needs a length, and onItemLoaded leaves that one out on its own.
        onItemLoaded(player.duration?.toInt() ?: 0)
    }

    /** The item the work below was last run for, so it runs once per episode and not per state push. */
    private var preparedItem = -1L

    /**
     * The Media3 side of [fileLoaded].
     *
     * libmpv announces a loaded file with its own event, and that event never fires on Media3, so on
     * the default engine there was no chapter list, no OP/ED marks from the source and no intro skip
     * at all: the work simply never started. The engine reports the item ready instead, and the same
     * work runs from here.
     */

    /**
     * Puts the caption colours and the edge style on the running Media3 player whenever one of them
     * is written, instead of only when the engine is built: a colour picked while watching used to
     * show nothing until he reopened the episode.
     */
    private fun observeMedia3SubtitleStyle() {
        listOf(
            subtitlePreferences.textColorSubtitles().changes(),
            subtitlePreferences.backgroundColorSubtitles().changes(),
            subtitlePreferences.borderColorSubtitles().changes(),
            subtitlePreferences.borderStyleSubtitles().changes(),
        ).forEach { flow ->
            flow.onEach { refreshMedia3SubtitleStyle() }.launchIn(lifecycleScope)
        }
    }

    /** Applies the caption style to the Media3 engine that is playing right now, if it is. */
    private fun refreshMedia3SubtitleStyle() {
        (viewModel.playerEngine as? Media3PlayerEngine)?.applySubtitleStyle(
            media3SubtitleStyle(),
            subtitlePreferences.subtitleFontScale().get(),
        )
    }

    private fun observeMedia3ItemReady() {
        viewModel.engineState
            .filterNotNull()
            .onEach { state ->
                // Ready, and a different item from the one this was last done for. Keying on the item
                // rather than on a transition is what makes it work for the second episode onward -
                // the player never goes idle between two episodes - and keeps a re-buffer in the
                // middle of one from running the track setup again over a track he picked by hand.
                if (!state.isReady || state.itemGeneration == preparedItem) return@onEach
                preparedItem = state.itemGeneration
                onItemLoaded((state.durationMs / 1000L).toInt())
            }
            .launchIn(lifecycleScope)
    }

    /** What follows an item being ready, whichever engine is playing it. */
    private fun onItemLoaded(durationSeconds: Int) {
        if (player.isExiting) return
        setupPlayerOrientation()
        setupTracks()
        // The marks the source itself supplied are placed whatever the length is: they do not need
        // it. Only the question to AniSkip needs it, and a stream of unknown length - a live one -
        // has nothing to ask it, so that one request is the only thing skipped.
        setupChapters(durationSeconds)
        if (durationSeconds <= 0) return
        askForSkipTimes(durationSeconds)
    }

    /**
     * The skip times of the opening and the ending, from AniSkip.
     *
     * They come from the network, and this used to wait for them with runBlocking: the picture stood
     * still until AniSkip answered. They are asked beside the player now, and the chapter marks
     * appear when the answer comes back.
     */
    private fun askForSkipTimes(durationSeconds: Int) {
        viewModel.waitingSkipIntro = playerPreferences.waitingTimeIntroSkip().get()
        lifecycleScope.launch {
            if (
                viewModel.introSkipEnabled &&
                playerPreferences.aniSkipEnabled().get() &&
                !(playerPreferences.disableAniSkipOnChapters().get() && viewModel.chapters.value.isNotEmpty())
            ) {
                // The lookup itself is a blocking network call: on the main dispatcher it froze the
                // picture for as long as AniSkip took to answer.
                val stamps = withContext(Dispatchers.IO) { viewModel.aniSkipResponse(durationSeconds) }
                stamps?.let {
                    viewModel.updateChapters(
                        ChapterUtils.mergeChapters(
                            currentChapters = viewModel.chapters.value,
                            stamps = it,
                            duration = durationSeconds,
                        ),
                    )
                    viewModel.setChapter(viewModel.pos.value)
                }
            }
        }
    }

    private fun setMpvOptions() {
        if (player.isExiting) return
        val video = viewModel.currentVideo.value ?: return

        // Only check for `MPV_ARGS_TAG` on downloaded videos
        if (listOf("file", "content", "data").none { video.videoUrl.startsWith(it) }) {
            return
        }

        try {
            val metadata = Json.decodeFromString<Map<String, String>>(
                MPVLib.getPropertyString("metadata"),
            )

            val opts = metadata[Video.MPV_ARGS_TAG]
                ?.split(";")
                ?.map { it.split("=", limit = 2) }
                ?: return

            opts.forEach { (option, value) ->
                MPVLib.setPropertyString(option, value)
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to read video metadata" }
        }
    }

    private fun setupTracks() {
        if (player.isExiting) return
        // The Media3 engine is given the sound of the episode when it is loaded and merges it with
        // the picture there; adding tracks here is libmpv's way and would reach no player at all.
        if (viewModel.isMedia3Engine) {
            viewModel.onFinishLoadingTracks()
            return
        }
        viewModel.isLoadingTracks.update { _ -> true }

        val audioTracks = viewModel.currentVideo.value?.audioTracks?.takeIf { it.isNotEmpty() }
        val subtitleTracks = viewModel.currentVideo.value?.subtitleTracks?.takeIf { it.isNotEmpty() }

        // If no external audio or subtitle tracks are present, loadTracks() won't be
        // called and we need to call onFinishLoadingTracks() manually
        if (audioTracks == null && subtitleTracks == null) {
            viewModel.onFinishLoadingTracks()
            return
        }

        audioTracks?.forEach { audio ->
            executeMPVCommand(arrayOf("audio-add", audio.url, "auto", audio.lang))
        }
        val extensionName = viewModel.currentSource.value?.name
        subtitleTracks?.forEach { sub ->
            // The list says which extension brought this subtitle.
            SubtitleSources.note(sub.lang, extensionName ?: stringResource(AYMR.strings.subtitle_source_extension))
            executeMPVCommand(arrayOf("sub-add", sub.url, "auto", sub.lang))
        }

        viewModel.isLoadingTracks.update { _ -> false }
    }

    private fun setupChapters(durationSeconds: Int) {
        if (player.isExiting) return

        val timestamps = viewModel.currentVideo.value?.timestamps?.takeIf { it.isNotEmpty() }
        if (timestamps == null) {
            // Nothing from the source, so whatever the file itself carries is better than nothing.
            // libmpv reports those through its own event; Media3 has to be asked for them.
            if (viewModel.isMedia3Engine) viewModel.loadChapters()
            return
        }
        val marks = timestamps.map { timestamp ->
            if (timestamp.name.isEmpty() && timestamp.type != ChapterType.Other) {
                timestamp.copy(
                    name = timestamp.type.getStringRes()?.let(::stringResource) ?: "",
                )
            } else {
                timestamp
            }
        }
        viewModel.updateChapters(
            ChapterUtils.mergeChapters(
                currentChapters = viewModel.chapters.value,
                stamps = marks,
                duration = durationSeconds,
            ),
        )
        viewModel.setChapter(viewModel.pos.value)
    }

    private fun setMpvMediaTitle() {
        if (player.isExiting) return
        val anime = viewModel.currentAnime.value ?: return
        val episode = viewModel.currentEpisode.value ?: return

        // Write to mpv table
        MPVLib.setPropertyString("user-data/current-anime/episode-title", episode.name)

        val epNumber = episode.episode_number.let { number ->
            if (ceil(number) == floor(number)) number.toInt() else number
        }.toString().padStart(2, '0')

        val title = stringResource(
            AYMR.strings.mpv_media_title,
            anime.title,
            epNumber,
            episode.name,
        )

        MPVLib.setPropertyString("force-media-title", title)
    }
}

/**
 * How much of an episode has to be left for it to count as finished when the player opens it. The
 * watched flag is set at 85%, which on a full episode is a quarter of an hour still to watch, so it
 * is not what decides whether there is anything left to see.
 */
internal const val END_OF_EPISODE_FRACTION = 0.98
