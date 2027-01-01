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
 * Code is a mix between PlayerViewModel from mpvKt and the former
 * PlayerViewModel from Aniyomi.
 */

package eu.kanade.tachiyomi.ui.player

import android.app.Application
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.AudioManager
import android.net.Uri
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.hippo.unifile.UniFile
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.entries.anime.interactor.CompleteEpisodeWatching
import eu.kanade.domain.entries.anime.interactor.SetAnimeViewerFlags
import eu.kanade.domain.items.episode.model.toDbEpisode
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.presentation.more.settings.screen.player.custombutton.CustomButtonFetchState
import eu.kanade.presentation.more.settings.screen.player.custombutton.getButtons
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.ChapterType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SerializableHoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.ThumbnailInfo
import eu.kanade.tachiyomi.animesource.model.TileInfo
import eu.kanade.tachiyomi.animesource.model.TimeStamp
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.cloudstream.CloudStreamFailure
import eu.kanade.tachiyomi.cloudstream.CloudStreamSource
import eu.kanade.tachiyomi.data.database.models.anime.Episode
import eu.kanade.tachiyomi.data.database.models.anime.toDomainEpisode
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.anime.HybridHls
import eu.kanade.tachiyomi.data.download.anime.PartialStreamServer
import eu.kanade.tachiyomi.data.download.anime.VideoSizeResolver
import eu.kanade.tachiyomi.data.download.anime.VideoRowLabel
import eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload
import eu.kanade.tachiyomi.data.episode.EpisodeFrameCache
import eu.kanade.tachiyomi.data.saver.Image
import eu.kanade.tachiyomi.data.saver.ImageSaver
import eu.kanade.tachiyomi.data.saver.Location
import eu.kanade.tachiyomi.data.subtitle.ArabicSubtitles
import eu.kanade.tachiyomi.data.subtitle.SubtitleText
import eu.kanade.tachiyomi.data.subtitle.SubtitleTranslation
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.anilist.Anilist
import eu.kanade.tachiyomi.data.track.myanimelist.MyAnimeList
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.ui.player.cast.CastController
import eu.kanade.tachiyomi.ui.player.cast.dlna.CastSubtitle
import eu.kanade.tachiyomi.ui.player.cast.dlna.CastSubtitleSource
import eu.kanade.tachiyomi.ui.player.cast.dlna.SubtitleBurn
import eu.kanade.tachiyomi.ui.player.controls.components.IndexedSegment
import eu.kanade.tachiyomi.ui.player.controls.components.VisibilityScope
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.HosterState
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.getChangedAt
import eu.kanade.tachiyomi.ui.player.engine.ChapterReader
import eu.kanade.tachiyomi.ui.player.engine.Media3PlayerEngine
import eu.kanade.tachiyomi.ui.player.engine.PlayerEngine
import eu.kanade.tachiyomi.ui.player.engine.PlayerEngineState
import eu.kanade.tachiyomi.ui.player.engine.PlayerEngineType
import eu.kanade.tachiyomi.ui.player.engine.SubtitleMime
import eu.kanade.tachiyomi.ui.player.loader.EpisodeLoader
import eu.kanade.tachiyomi.ui.player.loader.HosterLoader
import eu.kanade.tachiyomi.ui.player.settings.DecoderPreferences
import eu.kanade.tachiyomi.ui.player.settings.GesturePreferences
import eu.kanade.tachiyomi.ui.player.settings.OrderNetwork
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.ui.player.settings.SubtitlePreferences
import eu.kanade.tachiyomi.ui.player.settings.Visibility
import eu.kanade.tachiyomi.ui.player.utils.AniSkipApi
import eu.kanade.tachiyomi.ui.player.utils.ChapterUtils.Companion.getStringRes
import eu.kanade.tachiyomi.ui.player.utils.TrackSelect
import eu.kanade.tachiyomi.ui.reader.SaveImageNotifier
import eu.kanade.tachiyomi.util.editBackground
import eu.kanade.tachiyomi.util.editCover
import eu.kanade.tachiyomi.util.editThumbnail
import eu.kanade.tachiyomi.util.episode.filterDownloadedEpisodes
import eu.kanade.tachiyomi.util.lang.byteSize
import eu.kanade.tachiyomi.util.lang.takeBytes
import eu.kanade.tachiyomi.util.storage.DiskUtil
import eu.kanade.tachiyomi.util.storage.cacheImageDir
import eu.kanade.tachiyomi.util.system.toast
import `is`.xyz.mpv.MPVLib
import `is`.xyz.mpv.Utils
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import okhttp3.Request
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.launchNonCancellable
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.custombuttons.interactor.GetCustomButtons
import tachiyomi.domain.custombuttons.model.CustomButton
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.feature.service.FeaturePreferences
import tachiyomi.domain.history.anime.interactor.GetNextEpisodes
import tachiyomi.domain.history.anime.interactor.UpsertAnimeHistory
import tachiyomi.domain.history.anime.model.AnimeHistoryUpdate
import tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.domain.items.episode.interactor.UpdateEpisode
import tachiyomi.domain.items.episode.model.EpisodeUpdate
import tachiyomi.domain.items.episode.model.reachedEnd
import tachiyomi.domain.items.episode.repository.EpisodeRepository
import tachiyomi.domain.items.episode.service.getEpisodeSort
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.track.anime.interactor.GetAnimeTracks
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.source.local.entries.anime.isLocal
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.time.Duration.Companion.seconds

// One note on libmpv in this file: its properties are guarded call by call, as each call is touched,
// not as a group.
//
// A guarded call is one behind a control he is offered - the subtitle panel, the audio chain, the
// speed. Those exist to change what he sees or hears, do nothing on the engine he is on, and are
// behind `isMedia3Engine` one by one.
//
// The rest - reading the volume at construction, the audio track id, the user-data properties - are
// left alone on purpose. The mpv core is created in every session, Media3 included, but it has
// nothing loaded: what those calls read and write is a player that is not playing anything, so
// nothing he can see or hear changes. Sweeping them would be a wide edit across the file every item
// of this batch already touches, and it would buy him nothing.

class PlayerViewModelProviderFactory(
    private val activity: PlayerActivity,
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
        return PlayerViewModel(activity, extras.createSavedStateHandle()) as T
    }
}

class PlayerViewModel @JvmOverloads constructor(
    private val activity: PlayerActivity,
    private val savedState: SavedStateHandle,
    private val sourceManager: AnimeSourceManager = Injekt.get(),
    private val downloadManager: AnimeDownloadManager = Injekt.get(),
    private val imageSaver: ImageSaver = Injekt.get(),
    private val downloadPreferences: DownloadPreferences = Injekt.get(),
    private val getAnime: GetAnime = Injekt.get(),
    private val getNextEpisodes: GetNextEpisodes = Injekt.get(),
    private val getEpisodesByAnimeId: GetEpisodesByAnimeId = Injekt.get(),
    private val getAnimeCategories: GetAnimeCategories = Injekt.get(),
    private val getTracks: GetAnimeTracks = Injekt.get(),
    private val upsertHistory: UpsertAnimeHistory = Injekt.get(),
    private val updateEpisode: UpdateEpisode = Injekt.get(),
    private val episodeRepository: EpisodeRepository = Injekt.get(),
    private val setAnimeViewerFlags: SetAnimeViewerFlags = Injekt.get(),
    internal val playerPreferences: PlayerPreferences = Injekt.get(),
    internal val gesturePreferences: GesturePreferences = Injekt.get(),
    private val basePreferences: BasePreferences = Injekt.get(),
    private val getCustomButtons: GetCustomButtons = Injekt.get(),
    private val trackSelect: TrackSelect = Injekt.get(),
    private val getIncognitoState: GetAnimeIncognitoState = Injekt.get(),
    private val completeEpisodeWatching: CompleteEpisodeWatching = Injekt.get(),
    uiPreferences: UiPreferences = Injekt.get(),
) : ViewModel() {

    private val _currentPlaylist = MutableStateFlow<List<Episode>>(emptyList())
    val currentPlaylist = _currentPlaylist.asStateFlow()

    private val _hasPreviousEpisode = MutableStateFlow(false)
    val hasPreviousEpisode = _hasPreviousEpisode.asStateFlow()

    private val _hasNextEpisode = MutableStateFlow(false)
    val hasNextEpisode = _hasNextEpisode.asStateFlow()

    private val _currentEpisode = MutableStateFlow<Episode?>(null)
    val currentEpisode = _currentEpisode.asStateFlow()

    private val _currentAnime = MutableStateFlow<Anime?>(null)
    val currentAnime = _currentAnime.asStateFlow()

    private val _currentSource = MutableStateFlow<AnimeSource?>(null)
    val currentSource = _currentSource.asStateFlow()

    private val _isEpisodeOnline = MutableStateFlow(false)
    val isEpisodeOnline = _isEpisodeOnline.asStateFlow()

    private val _isLoadingEpisode = MutableStateFlow(false)
    val isLoadingEpisode = _isLoadingEpisode.asStateFlow()

    /**
     * The playback engine the player screen is running. Set by [PlayerActivity]; null means the
     * legacy libmpv path only.
     */
    var playerEngine: PlayerEngine? = null
        set(value) {
            field = value
            value?.let { _engineType.value = it.type }
            bindEngineState(value)
            bindEndOfEpisode(value)
        }

    private val _engineType = MutableStateFlow(PlayerEngineType.MEDIA3)

    /** Which engine is playing right now, so a control can say what it will switch to. */
    val engineType = _engineType.asStateFlow()

    /** Whether playback is running, taken from the engine when Media3 is active. */
    val isPlaying: Boolean
        get() = media3Engine()?.state?.value?.isPlaying ?: (activity.player.paused == false)

    /** True when the Media3 engine is the one playing, so mpv-only controls can be hidden. */
    val isMedia3Engine: Boolean
        get() = media3Engine() != null

    /** The active engine's state, for the statistics panel. Null while libmpv is playing. */
    val engineState = MutableStateFlow<PlayerEngineState?>(null)

    /** Subtitle timing offset in milliseconds, shared by the panel and both engines. */
    /**
     * Work that has to finish after this screen is gone.
     *
     * viewModelScope is closed before onCleared runs, so anything launched there as the player goes
     * away never ran at all - the leaving decision among them, which is why nothing was marked
     * watched on the phone. Each piece of that work gets a scope of its own, closed as soon as its
     * own work is done: one scope kept for the life of the process held every closed player's view
     * model and activity reachable, and cancelling a shared one as onCleared returned would cut the
     * work it had just launched.
     */
    private fun launchLeaving(block: suspend () -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            try {
                block()
            } finally {
                scope.cancel()
            }
        }
    }

    private val _subtitleDelayMs = MutableStateFlow(0)
    val subtitleDelayMs = _subtitleDelayMs.asStateFlow()

    /**
     * Sets the subtitle timing offset on whichever engine is playing, and keeps it for this series:
     * the next episode of the same series starts with the offset that series was left at, while
     * another series keeps its own.
     */
    fun setSubtitleDelay(delayMs: Int) {
        val delay = media3SubtitleDelay(delayMs)
        _subtitleDelayMs.value = delay
        currentAnimeId()?.let { playerPreferences.seriesSubtitleDelay(it).set(delay) }
        playerEngine?.setSubtitleDelay(delay.toLong())
        // libmpv's own offset, and only while libmpv plays: Media3 applies the same delay through the
        // engine above, so the write here was the dead half of a two-engine call.
        if (!isMedia3Engine) {
            MPVLib.setPropertyDouble("sub-delay", delay / 1000.0)
        }
    }

    /**
     * The offset the engine that is playing can actually apply.
     *
     * libmpv takes a negative offset and shows the line earlier. The Media3 engine cannot: it draws
     * the delay by replaying cues it has already been handed, and a cue it has not been handed yet
     * cannot be drawn, so a negative value is a number nothing applies. It used to be stored and
     * then clamped to zero inside the engine, which left the panel saying -500 while the subtitles
     * had not moved; it is refused here instead, where the value comes in, and the panel's own field
     * refuses it too.
     */
    private fun media3SubtitleDelay(delayMs: Int): Int {
        if (!isMedia3Engine) return delayMs
        return delayMs.coerceIn(0, MAX_SUBTITLE_DELAY_MS.toInt())
    }

    /**
     * The offset this series opens at: its own when it has one, the app-wide default when it has
     * none. Read only, nothing is stored.
     */
    private fun openSubtitleDelay(): Int {
        val own = currentAnimeId()?.let { playerPreferences.seriesSubtitleDelay(it).get() }
        // Zero is a real offset now: only the series having none of its own falls back to the
        // app-wide default. It used to be the other way round, so a reset to zero opened at the
        // default instead of at zero.
        return if (own != null && own != PlayerPreferences.SERIES_DELAY_UNSET) {
            own
        } else {
            Injekt.get<SubtitlePreferences>().subtitlesDelay().get()
        }
    }

    /**
     * Puts the opening offset on whichever engine is playing, without storing it.
     *
     * The old code called [setSubtitleDelay] with the app-wide default here, which wrote that
     * default into the series' own record: switching engines silently replaced the offset he had
     * set for that series with the global one.
     */
    fun applyOpenSubtitleDelay() {
        // A negative offset stored while libmpv was playing is applied as far as the engine that is
        // playing now can apply it, and the stored value is left alone: switching back to libmpv
        // finds it where he left it.
        val delay = media3SubtitleDelay(openSubtitleDelay())
        _subtitleDelayMs.value = delay
        playerEngine?.setSubtitleDelay(delay.toLong())
        // libmpv's own offset, and only while libmpv plays: Media3 applies the same delay through the
        // engine above, so the write here was the dead half of a two-engine call.
        if (!isMedia3Engine) {
            MPVLib.setPropertyDouble("sub-delay", delay / 1000.0)
        }
    }

    /**
     * Puts the offset the player is already on onto the engine that now runs, without reading or
     * writing the preference. This is the engine-switch case: the live value is the series' own by
     * then, and going back to the preference would lose a reset to zero.
     */
    fun applyCurrentSubtitleDelay() {
        // The same refusal, on the same terms: what the engine that is playing can apply is what it
        // is given and what the panel shows. The stored offset is not touched here, so the next
        // episode opens at the value he actually set.
        val delay = media3SubtitleDelay(_subtitleDelayMs.value)
        _subtitleDelayMs.value = delay
        playerEngine?.setSubtitleDelay(delay.toLong())
        // libmpv's own offset, and only while libmpv plays: Media3 applies the same delay through the
        // engine above, so the write here was the dead half of a two-engine call.
        if (!isMedia3Engine) {
            MPVLib.setPropertyDouble("sub-delay", delay / 1000.0)
        }
    }

    private var endOfEpisodeJob: Job? = null

    /** The episode whose end has already moved the player on, so a second end does not. */
    private var episodeEndHandled: Long? = null

    /**
     * The end of an episode, whichever engine is playing it.
     *
     * Auto-play only ever ran off libmpv's own end-of-file flag, which the Media3 engine never
     * raises, so on the default engine an episode finished and nothing followed it whatever the
     * switch said. Both engines publish the end in the state they already keep, so it is read here
     * once for both, and it fires once per item.
     */
    private fun bindEndOfEpisode(engine: PlayerEngine?) {
        endOfEpisodeJob?.cancel()
        if (engine == null) return
        endOfEpisodeJob = viewModelScope.launch {
            engine.state.collect { state ->
                if (!state.hasEnded) {
                    // The same episode is playing again - he pressed previous to rewatch the ending,
                    // or dragged the bar back from it - so its end is a new event when it comes. The
                    // latch was never cleared, so a finished episode replayed to its end just
                    // stopped, with auto-play on.
                    episodeEndHandled = null
                    return@collect
                }
                // Keyed on the episode, not on the transition and not on the engine. mpv's end flag
                // is a level that comes and goes, a newly built engine publishes a fresh state in
                // the middle of a switch, and neither may turn one finished episode into two
                // advances.
                val episodeId = currentEpisode.value?.id ?: return@collect
                if (episodeEndHandled == episodeId) return@collect
                // While it casts, the TV's own end moves the list on. The phone's copy is paused
                // and must not send the same advance a second time.
                if (CastController.isCastingFromPlayer()) return@collect
                // Latched whether or not auto-play is on, so turning it on mid-episode does not
                // send the player forward on an episode that already ended.
                episodeEndHandled = episodeId
                if (playerPreferences.autoplayEnabled().get()) {
                    changeEpisode(previous = false, autoPlay = true)
                }
            }
        }
    }

    private var engineStateJob: Job? = null

    /**
     * The engine's track lists as they were when the sheets were last filled.
     *
     * The sheets used to be filled from libmpv's own «track-list» event only, and libmpv never
     * loads a file while Media3 renders - so on the default engine both sheets were empty and no
     * embedded track could be chosen, switched or turned off.
     */
    private var engineTrackSignature: String? = null

    /** Mirrors the engine's state into the flows the controls already read. */
    private fun bindEngineState(engine: PlayerEngine?) {
        engineStateJob?.cancel()
        if (engine == null || engine.type != PlayerEngineType.MEDIA3) {
            // libmpv has no engine state to mirror, and leaving the last Media3 state behind made
            // it look current after a switch: the picture-in-picture shape and the "video" rotation
            // would have been read from an engine that is no longer playing.
            engineState.value = null
            return
        }
        engineStateJob = viewModelScope.launch {
            engine.state.collect { engineState ->
                // Filled here, from the engine that is actually playing. Cheap: it only reloads the
                // sheets when the lists themselves changed.
                // Ids and names, not ids alone: a server switch to a file with the same ids - routine
                // for MP4s - kept the previous file's names and languages in the sheet, and the
                // preferred-language pick matched against the old languages.
                val signature =
                    engineState.audioTracks.joinToString { "${it.id}:${it.label}:${it.language}" } +
                        "|" +
                        engineState.subtitleTracks.joinToString { "${it.id}:${it.label}:${it.language}" }
                if (signature != engineTrackSignature) {
                    engineTrackSignature = signature
                    loadTracks()
                }
                duration.update { engineState.durationMs / 1000f }
                val positionSeconds = engineState.positionMs / 1000f
                // The mpv path reports the position once a second, and the watched mark, the saved
                // progress and the next-episode download all hang off that report. Media3 pushes
                // state four times a second, so the same work is done here on each whole second.
                if (positionSeconds.toInt() != _pos.value.toInt()) {
                    updatePlayBackPos(positionSeconds)
                } else {
                    _pos.update { positionSeconds }
                }
                // From here the position is this episode's: the engine reports for the media it has
                // open, and the previous episode's numbers are gone with its media.
                _posEpisodeId.update { currentEpisode.value?.id }
                _paused.update { !engineState.isPlaying }
                // The loading circle was driven only by libmpv's own events, which never fire here,
                // so it stayed on screen for the whole episode. The engine knows when it is
                // buffering, so that is what drives it while Media3 plays.
                isLoading.update { engineState.isBuffering }
                // A video the engine could not open is not loading any more, and neither is the
                // episode. Leaving either flag on is what kept the circle spinning over a black
                // screen with nothing on it to say what went wrong.
                if (engineState.errorMessage != null) {
                    isLoading.update { false }
                    _isLoadingEpisode.update { false }
                }
                // The loaded range on the seek bar. libmpv reported it through its cache property;
                // Media3 reports how far it has buffered in the state it already pushes.
                _readAhead.update { engineState.bufferedMs / 1000f }
                this@PlayerViewModel.engineState.value = engineState
            }
        }
    }

    fun setPitchCorrection(enabled: Boolean) {
        playerEngine?.setPitchCorrection(enabled)
    }

    /**
     * The subtitle size, on whichever engine is playing. Media3 draws its own captions and was never
     * told: the size slider wrote the preference and libmpv only, so on the default engine it did
     * nothing at all while the player was open.
     */
    fun setSubtitleScale(scale: Float) {
        playerEngine?.setSubtitleScale(scale)
    }

    /**
     * Sets the speed, and asks the cast device for it while one is casting.
     *
     * [tellIfRefused] says whether this change is his own - a press of the speed control - and may
     * therefore count towards the one notice a cast gets when it will not change speed. It defaults
     * to false: the speed is also set from places that are not a press, such as the series' own speed
     * when an episode opens or an engine switch, and a forgotten argument must not turn one of those
     * into an accusation against the television.
     */
    fun setPlaybackSpeed(speed: Float, tellIfRefused: Boolean = false) {
        val clamped = speed.coerceIn(0.25f, 4f)
        // One control, routed to whatever is playing. While a cast started from this player is live
        // the device is what he hears, so the rate goes to it: setting the phone's player alone left
        // him moving a number nobody heard while the set played on at its own speed.
        // The phone's own engine is set as well, not instead. It is what plays again when the cast
        // ends, and leaving it at the old rate made a 1.5x set during a cast come back at 1x.
        media3Engine()?.setPlaybackSpeed(clamped)
        // libmpv is not asked anything while Media3 is the engine: the property belongs to a player
        // that is not running. This line was simply never guarded - not covered by a check somewhere
        // else - and the player's mpv properties are guarded one call at a time, not as a group.
        if (!isMedia3Engine) {
            MPVLib.setPropertyDouble("speed", clamped.toDouble())
        }
        playbackSpeed.value = clamped
        // The speed belongs to the series he is watching, not to every series: a 1.5x kept for one
        // show does not make the next one start fast, and a 2x hold does not write anything down.
        if (!boostActive) {
            currentAnimeId()?.let { playerPreferences.seriesSpeed(it).set(clamped) }
        }
        // A set with no speed command in its protocol is never asked: the control is shown
        // unavailable there, and a number sent to it would only look like it did something.
        if (CastController.isCastingFromPlayer() && CastController.castTakesSpeed()) {
            askCastForSpeed(clamped, tellIfRefused)
        }
    }

    /**
     * The cast's answer about speed, while a cast from this player is live.
     *
     * [rate] is the rate the device reports, or null when it reports none - a DLNA set has no speed
     * to report, and the control then shows his own value instead of a number the device never gave.
     * [locked] is the transport's answer to whether speed can be changed at all.
     */
    fun updateCastSpeed(rate: Float?, locked: Boolean) {
        _castSpeed.value = rate
        _castSpeedLocked.value = locked
    }

    /**
     * Nothing is casting from this player any more, so the speed control is his again.
     *
     * Kept apart from [updateCastSpeed] on purpose. "No cast" is not "a cast that cannot change
     * speed", and folding the two into one flag turned a missing status into a lock: the first
     * emission of a player that was not casting dimmed the control and left the sheet dead, in every
     * session, from the first frame.
     */
    fun clearCastSpeed() {
        // The counter is what disowns an answer still on its way. Without it a press whose answer
        // lands after the cast ended wrote the television's rate onto a control that was no longer
        // casting: the shown speed became the set's, the next press computed from the wrong number,
        // and a refusal could still be said after the cast was over.
        castSpeedRequest++
        // And the ask itself is stopped, so one still inside its debounce cannot send the old rate to a
        // session that came up in between.
        castSpeedJob?.cancel()
        _castSpeed.value = null
        _castSpeedLocked.value = false
        _castSpeedPending.value = null
        castSpeedNotTaken = null
        castSpeedRefusalSaid = false
    }

    /**
     * Asks the device for [rate] and shows what it says it is playing at.
     *
     * The first change that does not take is not an accusation. A receiver that is merely slow looks
     * exactly like one that refuses, and a frozen status looks like both: the number snaps back to
     * what the device reports, and that is the answer. A second ask for the same speed that still
     * does not take is the evidence - his own press - and it is said once for the whole cast.
     * [mayTell] is whether this change was his: the speed is also set from places that are not a
     * press, and those never count towards the notice.
     */
    private fun askCastForSpeed(rate: Float, mayTell: Boolean) {
        val request = ++castSpeedRequest
        // A drag on the slider is one command, not one per step: a newer step cancels this one before
        // it has sent anything, so the receiver is not handed a burst and no poll is left running
        // behind a value he has already moved past. The last step of the drag is the one that goes.
        castSpeedJob?.cancel()
        _castSpeedPending.value = rate
        castSpeedJob = viewModelScope.launch {
            try {
                delay(CAST_SPEED_DEBOUNCE_MS)
                val reported = CastController.requestPlaybackRate(rate) ?: return@launch
                // A newer press owns the control now: this answer is about a speed he has moved past.
                if (request != castSpeedRequest) return@launch
                _castSpeed.value = reported
                if (!mayTell) return@launch
                if (abs(reported - rate) <= CAST_SPEED_EPSILON) {
                    castSpeedNotTaken = null
                    return@launch
                }
                val askedAgain = castSpeedNotTaken?.let { abs(it - rate) <= CAST_SPEED_EPSILON } == true
                castSpeedNotTaken = rate
                if (!askedAgain || castSpeedRefusalSaid) return@launch
                castSpeedRefusalSaid = true
                activity.showToast(activity.stringResource(AYMR.strings.cast_speed_refused))
            } finally {
                if (request == castSpeedRequest) _castSpeedPending.value = null
            }
        }
    }

    /**
     * Holds 2x while the screen is pressed, the way CloudStream's player does: the speed that was
     * playing before the press comes back the moment the finger lifts.
     */
    fun startSpeedBoost() {
        if (playbackSpeed.value >= 2f) return
        boostReturnSpeed = playbackSpeed.value
        boostActive = true
        _speedBoostActive.update { _ -> true }
        setPlaybackSpeed(2f)
        playerUpdate.update { PlayerUpdates.DoubleSpeed }
    }

    fun stopSpeedBoost() {
        // A hold that never started a boost - already at 2x or faster - leaves the speed alone.
        if (boostActive) {
            boostActive = false
            _speedBoostActive.update { _ -> false }
            setPlaybackSpeed(boostReturnSpeed)
        }
        playerUpdate.update { PlayerUpdates.None }
    }

    /** The 2x button: on to play at 2x, pressed again to go back to the speed before it. */
    fun toggleSpeedBoost() {
        when {
            boostActive -> stopSpeedBoost()
            // A speed set from the speed sheet: the button turns it back to normal.
            playbackSpeed.value >= 2f -> {
                setPlaybackSpeed(1f)
                playerUpdate.update { PlayerUpdates.None }
            }
            else -> startSpeedBoost()
        }
    }

    private val _currentDecoder = MutableStateFlow(
        decoderFromMpvValue(
            value = MPVLib.getPropertyString("hwdec"),
            fallback = if (Injekt.get<DecoderPreferences>().tryHWDecoding().get()) Decoder.Auto else Decoder.SW,
        ),
    )
    val currentDecoder = _currentDecoder.asStateFlow()

    val mediaTitle = MutableStateFlow("")
    val animeTitle = MutableStateFlow("")

    val isLoading = MutableStateFlow(true)
    val playbackSpeed = MutableStateFlow(playerPreferences.playerSpeed().get())

    /**
     * The rate the cast device says it is playing at, while a cast started from this player runs;
     * null when nothing is casting from here.
     *
     * Kept apart from [playbackSpeed] on purpose. That one is his value, and it has to survive a set
     * that refused a rate and a cast that ended: a receiver playing at 1x must not rewrite what he
     * chose, and hanging up must not bring the episode back at 1x. This one is only what the device
     * reports, and the control shows it while it is here.
     */
    private val _castSpeed = MutableStateFlow<Float?>(null)
    val castSpeed = _castSpeed.asStateFlow()

    /** True while the cast has no speed command at all, so the control is shown unavailable. */
    private val _castSpeedLocked = MutableStateFlow(false)
    val castSpeedLocked = _castSpeedLocked.asStateFlow()

    /**
     * The rate he asked the device for while its answer is still on its way; null otherwise.
     *
     * Shown on the control while it is here, so a press that takes a moment does not look like a
     * press that did nothing: he sees the number he asked for, then the number the set reports.
     */
    private val _castSpeedPending = MutableStateFlow<Float?>(null)
    val castSpeedPending = _castSpeedPending.asStateFlow()

    /** The speed that was asked for and did not take, so a second ask for it is the evidence. */
    private var castSpeedNotTaken: Float? = null

    /** Which ask owns the control, so an older answer cannot overwrite a newer press. */
    private var castSpeedRequest = 0

    /** The ask that is running, cancelled by the next one so a drag sends once. */
    private var castSpeedJob: Job? = null

    /** Told once per cast, not on every touch of the control. */
    private var castSpeedRefusalSaid = false

    /** The speed a 2x hold or the 2x button goes back to when it ends. */
    private var boostReturnSpeed: Float = playerPreferences.playerSpeed().get()

    /** True only while a boost this player started is running. */
    private var boostActive = false

    /** Whether the 2x button is holding a boost, so the button lights for a hold and not for a speed. */
    private val _speedBoostActive = MutableStateFlow(false)
    val speedBoostActive = _speedBoostActive.asStateFlow()

    private val _subtitleTracks = MutableStateFlow<List<VideoTrack>>(emptyList())
    val subtitleTracks = _subtitleTracks.asStateFlow()
    private val _selectedSubtitles = MutableStateFlow(Pair(-1, -1))
    val selectedSubtitles = _selectedSubtitles.asStateFlow()

    /**
     * What translating the selected subtitle is doing, for the subtitle sheet to say.
     *
     * Nothing here starts on its own: the model is not downloaded and no text is translated until he
     * asks. A run that fails leaves the track he had playing, which is what a subtitle that could not
     * be made should cost him.
     */
    sealed interface TranslationState {
        data object Idle : TranslationState

        /** The Arabic model is on its way. ML Kit reports no percentage for this, so neither do we. */
        data object Downloading : TranslationState

        data class Working(val done: Int, val total: Int) : TranslationState

        /** The track is inside the video file, where a translation cannot reach it. */
        data object Embedded : TranslationState

        data class Failed(val reason: SubtitleTranslation.Reason) : TranslationState
    }

    private val _translationState = MutableStateFlow<TranslationState>(TranslationState.Idle)
    val translationState = _translationState.asStateFlow()

    private var translationJob: Job? = null

    /**
     * The source track a translation was made from, so the sheet offers the action again for a track
     * that has not been translated yet - one translation should not close the door on the others.
     */
    private val _translatedFromLabel = MutableStateFlow<String?>(null)
    val translatedFromLabel = _translatedFromLabel.asStateFlow()

    /**
     * A subtitle he turned off himself.
     *
     * The track list is reloaded on every quality or server change, and the reload picks a
     * subtitle again: without this, the one he had just switched off came back on a second later.
     */
    private var subtitlesOffByUser = false

    /** The same for the sound track: a reload does not turn the sound back on. */
    private var audioOffByUser = false

    private val _audioTracks = MutableStateFlow<List<VideoTrack>>(emptyList())
    val audioTracks = _audioTracks.asStateFlow()
    private val _selectedAudio = MutableStateFlow(-1)
    val selectedAudio = _selectedAudio.asStateFlow()

    val isLoadingTracks = MutableStateFlow(true)

    private val _hosterList = MutableStateFlow<List<Hoster>>(emptyList())
    val hosterList = _hosterList.asStateFlow()
    private val _isLoadingHosters = MutableStateFlow(true)
    val isLoadingHosters = _isLoadingHosters.asStateFlow()
    private val _hosterState = MutableStateFlow<List<HosterState>>(emptyList())
    val hosterState = _hosterState.asStateFlow()
    private val _hosterExpandedList = MutableStateFlow<List<Boolean>>(emptyList())
    val hosterExpandedList = _hosterExpandedList.asStateFlow()
    private val _selectedHosterVideoIndex = MutableStateFlow(Pair(-1, -1))
    val selectedHosterVideoIndex = _selectedHosterVideoIndex.asStateFlow()
    private val _currentVideo = MutableStateFlow<Video?>(null)
    val currentVideo = _currentVideo.asStateFlow()

    /**
     * How much of the episode being played is already on the phone, from 0 to 1, or -1 when there
     * is nothing to show: no download of it at all. The seek bar draws this part of itself in
     * green, so he can see how far the download has got before he seeks.
     */
    private val _downloadFraction = MutableStateFlow(-1f)
    val downloadFraction = _downloadFraction.asStateFlow()

    private val _chapters = MutableStateFlow<List<IndexedSegment>>(emptyList())
    val chapters = _chapters.asStateFlow()
    private val _currentChapter = MutableStateFlow<IndexedSegment?>(null)
    val currentChapter = _currentChapter.asStateFlow()

    /**
     * The chapters already auto-skipped in this episode, so a second call cannot skip them again.
     *
     * A concurrent set, not a plain one: it is written from libmpv's time-pos thread and cleared
     * from the main thread when the episode changes, and a plain set under those two threads can
     * lose an entry or throw.
     */
    private val autoSkippedChapters: MutableSet<Float> = ConcurrentHashMap.newKeySet()
    private val _skipIntroText = MutableStateFlow<String?>(null)
    val skipIntroText = _skipIntroText.asStateFlow()

    private val _pos = MutableStateFlow(0f)
    val pos = _pos.asStateFlow()

    /**
     * The episode the engine's own position belongs to, or null when nothing has been reported
     * since the episode changed. The position cannot be cleared on an episode change because the
     * bar draws it, and loadVideo clears the loading flag as soon as it has queued the video - so
     * between the two the position still holds the previous episode's second, and only this says
     * whose it is.
     */
    private val _posEpisodeId = MutableStateFlow<Long?>(null)
    val posEpisodeId = _posEpisodeId.asStateFlow()

    private val _seekPosition = MutableStateFlow(0f)
    val seekPosition = _seekPosition.asStateFlow()

    private val _isSeeking = MutableStateFlow(false)
    val isSeeking = _isSeeking.asStateFlow()

    private val _thumbnailImage = MutableStateFlow<ImageBitmap?>(null)
    val thumbnailImage = _thumbnailImage.asStateFlow()

    private val thumbnailInfo = MutableStateFlow<ThumbnailInfo?>(null)
    private val thumbnailTileCache =
        object : LinkedHashMap<Int, Bitmap>(4, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Bitmap>?) = size > 3
        }
    private var thumbnailFetchJob: Job? = null

    val duration = MutableStateFlow(0f)

    private val _readAhead = MutableStateFlow(0f)
    val readAhead = _readAhead.asStateFlow()

    private val _paused = MutableStateFlow(false)
    val paused = _paused.asStateFlow()

    // False because the video shouldn't start paused
    private val _pausedState = MutableStateFlow<Boolean?>(false)
    val pausedState = _pausedState.asStateFlow()

    private val _controlsShown = MutableStateFlow(!playerPreferences.hideControls().get())
    val controlsShown = _controlsShown.asStateFlow()
    private val _seekBarShown = MutableStateFlow(!playerPreferences.hideControls().get())
    val seekBarShown = _seekBarShown.asStateFlow()
    private val _areControlsLocked = MutableStateFlow(false)
    val areControlsLocked = _areControlsLocked.asStateFlow()

    val playerUpdate = MutableStateFlow<PlayerUpdates>(PlayerUpdates.None)
    val isBrightnessSliderShown = MutableStateFlow(false)
    val isVolumeSliderShown = MutableStateFlow(false)
    val currentBrightness = MutableStateFlow(
        runCatching {
            Settings.System.getFloat(activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
                .normalize(0f, 255f, 0f, 1f)
        }.getOrElse { 0f },
    )
    val currentVolume = MutableStateFlow(activity.audioManager.getStreamVolume(AudioManager.STREAM_MUSIC))
    val currentMPVVolume = MutableStateFlow(MPVLib.getPropertyInt("volume"))
    var volumeBoostCap: Int = MPVLib.getPropertyInt("volume-max")

    // Pair(startingPosition, seekAmount)
    val gestureSeekAmount = MutableStateFlow<Pair<Int, Int>?>(null)

    val sheetShown = MutableStateFlow(Sheets.None)
    val panelShown = MutableStateFlow(Panels.None)
    val dialogShown = MutableStateFlow<Dialogs>(Dialogs.None)

    private val _dismissSheet = MutableStateFlow(false)
    val dismissSheet = _dismissSheet.asStateFlow()

    private val _seekText = MutableStateFlow<String?>(null)
    val seekText = _seekText.asStateFlow()
    private val _doubleTapSeekAmount = MutableStateFlow(0)
    val doubleTapSeekAmount = _doubleTapSeekAmount.asStateFlow()
    private val _isSeekingForwards = MutableStateFlow(false)
    val isSeekingForwards = _isSeekingForwards.asStateFlow()

    private var timerJob: Job? = null
    private val _remainingTime = MutableStateFlow(0)
    val remainingTime = _remainingTime.asStateFlow()

    val cachePath: String = activity.cacheDir.path

    private val _customButtons = MutableStateFlow<CustomButtonFetchState>(CustomButtonFetchState.Loading)
    val customButtons = _customButtons.asStateFlow()

    private val _primaryButtonTitle = MutableStateFlow("")
    val primaryButtonTitle = _primaryButtonTitle.asStateFlow()

    private val _primaryButton = MutableStateFlow<CustomButton?>(null)
    val primaryButton = _primaryButton.asStateFlow()

    init {
        // A series opens with the subtitle offset it was last left at, on whichever engine plays.
        viewModelScope.launch {
            currentAnime.filterNotNull().collect { anime ->
                // The series' own speed, when it has one, is what it opens at.
                val seriesSpeed = playerPreferences.seriesSpeed(anime.id).get()
                if (seriesSpeed > 0f) setPlaybackSpeed(seriesSpeed)
                // Through applyOpenSubtitleDelay, not by hand: the stored offset can be negative -
                // it was set while libmpv was playing - and the Media3 engine cannot apply one, so
                // going round the clamp here opened the series showing -0.5s with the slider below
                // its own minimum and the subtitles not moving, which is what the clamp removes.
                applyOpenSubtitleDelay()
            }
        }
        viewModelScope.launchIO {
            combine(downloadManager.queueState, currentEpisode, currentVideo) { queue, episode, video ->
                when {
                    episode == null -> -1f
                    // A downloaded episode plays its own file, so all of it is here.
                    video?.videoTitle == "download" -> 1f
                    else -> {
                        val queued = queue.find { it.episode.id == episode.id }
                        when {
                            queued == null -> -1f
                            queued.status == AnimeDownload.State.DOWNLOADED -> 1f
                            else -> queued.progress.coerceAtLeast(0) / 100f
                        }
                    }
                }
            }.collect { _downloadFraction.update { _ -> it } }
        }
        viewModelScope.launchIO {
            try {
                val buttons = getCustomButtons.getAll()
                buttons.firstOrNull { it.isFavorite }?.let {
                    _primaryButton.update { _ -> it }
                    // If the button text is not empty, it has been set buy a lua script in which
                    // case we don't want to override it
                    if (_primaryButtonTitle.value.isEmpty()) {
                        setPrimaryCustomButtonTitle(it)
                    }
                }
                activity.setupCustomButtons(buttons)
                _customButtons.update { _ -> CustomButtonFetchState.Success(buttons.toImmutableList()) }
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e)
                _customButtons.update { _ -> CustomButtonFetchState.Error(e.message ?: "Unable to fetch buttons") }
            }
        }
    }

    /**
     * Starts a sleep timer/cancels the current timer if [seconds] is less than 1.
     */
    fun startTimer(seconds: Int) {
        timerJob?.cancel()
        _remainingTime.value = seconds
        if (seconds < 1) return
        timerJob = viewModelScope.launch {
            for (time in seconds downTo 0) {
                _remainingTime.value = time
                delay(1000)
            }
            pause()
            withUIContext { Injekt.get<Application>().toast(AYMR.strings.toast_sleep_timer_ended) }
        }
    }

    fun isEpisodeOnline(): Boolean? {
        val anime = currentAnime.value ?: return null
        val episode = currentEpisode.value ?: return null
        val source = currentSource.value ?: return null
        return source is AnimeHttpSource &&
            !EpisodeLoader.isDownload(
                episode.toDomainEpisode()!!,
                anime,
            )
    }

    fun updateIsLoadingEpisode(value: Boolean) {
        _isLoadingEpisode.update { _ -> value }
    }

    private fun updateEpisodeList(episodeList: List<Episode>) {
        _currentPlaylist.update { _ -> filterEpisodeList(episodeList) }
    }

    fun getDecoder() {
        _currentDecoder.update { decoderFromMpvValue(activity.player.hwdecActive) }
    }

    fun updateDecoder(decoder: Decoder) {
        MPVLib.setPropertyString("hwdec", decoder.value)
    }

    val getTrackLanguage: (Int) -> String = {
        if (it != -1) {
            MPVLib.getPropertyString("track-list/$it/lang") ?: ""
        } else {
            activity.stringResource(MR.strings.off)
        }
    }
    val getTrackTitle: (Int) -> String = {
        if (it != -1) {
            MPVLib.getPropertyString("track-list/$it/title") ?: ""
        } else {
            activity.stringResource(MR.strings.off)
        }
    }
    val getTrackMPVId: (Int) -> Int = {
        if (it != -1) {
            MPVLib.getPropertyInt("track-list/$it/id")
        } else {
            -1
        }
    }
    val getTrackType: (Int) -> String? = {
        MPVLib.getPropertyString("track-list/$it/type")
    }

    /** Engine track ids, indexed the same way as [VideoTrack.id] while Media3 is the engine. */
    private var engineAudioTrackIds: List<String> = emptyList()
    private var engineSubtitleTrackIds: List<String> = emptyList()

    private fun media3Engine(): PlayerEngine? =
        playerEngine?.takeIf { it.type == PlayerEngineType.MEDIA3 }

    private var trackLoadingJob: Job? = null
    fun loadTracks() {
        trackLoadingJob?.cancel()
        trackLoadingJob = viewModelScope.launch {
            val possibleTrackTypes = listOf("audio", "sub")
            // The subtitle sheet had no «Off» row at all, so an embedded subtitle could be picked
            // and never turned off again on Media3. -1 is the same «Off» the audio sheet uses.
            val subTracks = mutableListOf(
                VideoTrack(-1, activity.stringResource(MR.strings.off), null),
            )
            val audioTracks = mutableListOf(
                VideoTrack(-1, activity.stringResource(MR.strings.off), null),
            )
            try {
                val engine = media3Engine()
                if (engine != null) {
                    val engineState = engine.state.value
                    engineAudioTrackIds = engineState.audioTracks.map { it.id }
                    engineSubtitleTrackIds = engineState.subtitleTracks.map { it.id }
                    engineState.subtitleTracks.forEachIndexed { index, track ->
                        subTracks.add(VideoTrack(index, track.label, track.language))
                    }
                    engineState.audioTracks.forEachIndexed { index, track ->
                        audioTracks.add(VideoTrack(index, track.label, track.language))
                    }
                    _subtitleTracks.update { subTracks }
                    _audioTracks.update { audioTracks }
                    // What the engine is really playing is what the sheet ticks, on every list and
                    // not only on the first - but a list that changes because a file was added also
                    // rebuilds the item, and the engine's own default after a rebuild is not a
                    // choice he made. So the track recorded for this item wins while it is still in
                    // the list, and the engine's selection is adopted only when nothing is recorded
                    // for it. «Off» is a choice as well: a subtitle arriving after he turned
                    // subtitles off must not turn them back on.
                    // A new item - or the same episode from another server or quality - owes both
                    // picks again, and that has to be true before anything below is adopted: the
                    // adoption writes the same fields the pick's «still there» test reads, so an
                    // engine default adopted first looked like a choice he had made and the
                    // preferred language never ran at all.
                    val itemUrl = currentVideo.value?.videoUrl
                    if (pickToken != itemLoadToken || pickUrl != itemUrl) {
                        pickToken = itemLoadToken
                        pickUrl = itemUrl
                        subtitlePickPending = true
                        audioPickPending = true
                    }
                    val engineSubtitle = engineState.subtitleTracks.indexOfFirst { it.isSelected }
                    val recordedSubtitle = _selectedSubtitles.value.first
                    when {
                        subtitlesOffByUser -> if (engineSubtitle >= 0) engine.selectSubtitleTrack(null)
                        recordedSubtitle >= 0 && subTracks.any { it.id == recordedSubtitle } ->
                            if (engineSubtitle != recordedSubtitle) {
                                engine.selectSubtitleTrack(engineSubtitleTrackIds.getOrNull(recordedSubtitle))
                            }
                        // Only once the pick for this item has settled. While it is still owed the
                        // engine's own choice is a default, not his: recording it here is what
                        // killed the preferred subtitle language on the container's DEFAULT track.
                        engineSubtitle >= 0 && !subtitlePickPending ->
                            _selectedSubtitles.update { _ -> Pair(engineSubtitle, -1) }
                    }
                    val engineAudio = engineState.audioTracks.indexOfFirst { it.isSelected }
                    val recordedAudio = _selectedAudio.value
                    when {
                        audioOffByUser -> if (engineAudio >= 0) engine.selectAudioTrack(null)
                        recordedAudio >= 0 && audioTracks.any { it.id == recordedAudio } ->
                            if (engineAudio != recordedAudio) {
                                engine.selectAudioTrack(engineAudioTrackIds.getOrNull(recordedAudio))
                            }
                        // The same rule as the subtitle, and it is what broke the preferred audio
                        // language on Media3: the engine always has exactly one audio track
                        // selected, so this branch ran on every item and the pick never did.
                        engineAudio >= 0 && !audioPickPending -> _selectedAudio.update { _ -> engineAudio }
                    }
                    if (!isLoadingTracks.value) {
                        onFinishLoadingTracks()
                    }
                    return@launch
                }
                val tracksCount = MPVLib.getPropertyInt("track-list/count") ?: 0
                for (i in 0..<tracksCount) {
                    val type = getTrackType(i)
                    if (!possibleTrackTypes.contains(type) || type == null) continue
                    when (type) {
                        "sub" -> {
                            // mpv's own id is already the number a viewer counts: the sheet adds
                            // one for the engine's zero-based index, and on this engine that read
                            // «Track 2» for the first track.
                            val id = getTrackMPVId(i)
                            subTracks.add(VideoTrack(id, getTrackTitle(i), getTrackLanguage(i), number = id))
                        }
                        "audio" -> {
                            val id = getTrackMPVId(i)
                            audioTracks.add(VideoTrack(id, getTrackTitle(i), getTrackLanguage(i), number = id))
                        }
                        else -> error("Unrecognized track type")
                    }
                }
            } catch (e: NullPointerException) {
                logcat(LogPriority.ERROR) { "Couldn't load tracks, probably cause mpv was destroyed" }
                return@launch
            }
            _subtitleTracks.update { subTracks }
            _audioTracks.update { audioTracks }

            if (!isLoadingTracks.value) {
                onFinishLoadingTracks()
            }
        }
    }

    /**
     * When all subtitle/audio tracks are loaded, select the preferred one based on preferences,
     * or select the first one in the list if trackSelect fails.
     */
    fun onFinishLoadingTracks() {
        val engine = media3Engine()
        val itemUrl = currentVideo.value?.videoUrl
        // The first track list of the item now loaded. The preference pick runs then and not on every
        // later change: a subtitle added after the item is loaded changes the list, and picking again
        // would take the sheet off the track he is reading.
        val freshItem = restoreTracksPending || appliedTrackToken != itemLoadToken || appliedTrackUrl != itemUrl
        // A new item owes both picks again. The restore below settles them itself when it has
        // something of his own to put back.
        if (pickToken != itemLoadToken || pickUrl != itemUrl) {
            pickToken = itemLoadToken
            pickUrl = itemUrl
            subtitlePickPending = true
            audioPickPending = true
        }
        val preferredSubtitle = trackSelect.getPreferredTrackIndex(subtitleTracks.value)
        // Never the «Off» row as the default: it is the first entry of the list, and taking it here
        // would turn every episode's subtitles off on load.
        // A list that holds only «Off» has nothing to choose from, so the pick stays owed and runs
        // when the engine's own tracks arrive.
        val subtitleChoice = subtitleTracks.value.any { it.id != -1 }
        // The track he picked by hand wins over the preferred language on every path: while it is
        // still in the list the pick must not run and overwrite it. Only when it is gone from the
        // list does the preference decide again.
        val recordedSubtitleStillThere = _selectedSubtitles.value.first >= 0 &&
            subtitleTracks.value.any { it.id == _selectedSubtitles.value.first }
        var subtitlePickedNow = false
        if (!subtitlePickPending) {
            // Already settled for this item: what is playing is what he picked, and asking the
            // engine again on every change is a selection loop.
        } else if (subtitlesOffByUser) {
            // Off is tested before the record, not after: a default the engine re-selected can be
            // written into the record, and it used to beat «off» on a quality or server switch.
            // Off stays off: a reload does not choose for him again. On libmpv that means saying it
            // again, the way the audio branch says aid = no: the file is reloaded, mpv picks a
            // subtitle of its own, and its sid observer writes that choice back.
            _selectedSubtitles.update { _ -> Pair(-1, -1) }
            subtitlePickPending = false
            subtitlePickedNow = true
            if (engine != null) {
                engine.selectSubtitleTrack(null)
            } else {
                activity.player.secondarySid = -1
                activity.player.sid = -1
            }
        } else if (recordedSubtitleStillThere) {
            // Nothing to choose: what he picked is what plays. On libmpv it has to be said again:
            // the file is reopened on every quality and server switch and mpv picks for itself - no
            // slang is set, so the container's default - and his track was lost with no sign.
            // Media3 keeps the selection across a reload, so it is not told anything here.
            subtitlePickPending = false
            if (engine == null) {
                activity.player.sid = _selectedSubtitles.value.first
            }
        } else {
            (preferredSubtitle ?: subtitleTracks.value.firstOrNull { it.id != -1 })?.let {
                if (engine != null) {
                    // What the engine plays is what the sheet ticks, from the first load on. Without
                    // this the sheet ticked «Off» while a subtitle was on screen, the first tap on
                    // the playing track was a no-op instead of turning it off, and a cast was told
                    // no embedded index at all.
                    _selectedSubtitles.update { _ -> Pair(it.id, -1) }
                    engine.selectSubtitleTrack(engineSubtitleTrackIds.getOrNull(it.id))
                } else {
                    activity.player.sid = it.id
                    // A track reload used to wipe the second subtitle here, so it vanished on any
                    // reload of the list. It is put back when it is still a track of the file that
                    // is open, and dropped when it is not: a track id belongs to one file.
                    val secondary = _selectedSubtitles.value.second
                    activity.player.secondarySid =
                        if (secondary >= 0 && subtitleTracks.value.any { track -> track.id == secondary }) {
                            secondary
                        } else {
                            -1
                        }
                }
            }
            if (subtitleChoice) {
                subtitlePickPending = false
                subtitlePickedNow = true
            }
        }

        // The record the cast reads is published here as well as after the restore: on Media3 the
        // first list of an item holds only «Off», so the pick settles on a later one, where the
        // restore block no longer runs - and a cast then started with no subtitle at all while the
        // phone showed the embedded one.
        if (subtitlePickedNow) publishCastSubtitle()

        val preferredAudio = trackSelect.getPreferredTrackIndex(audioTracks.value, subtitle = false)
        // The same rule as the subtitle: the sound he picked by hand wins over the preferred
        // language while it is still in the list. Without it a quality or server switch put the
        // preferred track - or, when none matched, whatever sat second in the list - back over his
        // dub, because nothing but an engine switch carried a restore label.
        val recordedAudioStillThere = _selectedAudio.value >= 0 &&
            audioTracks.value.any { it.id == _selectedAudio.value }
        val audioChoice = audioTracks.value.any { it.id != -1 }
        if (!audioPickPending) {
            // Same as the subtitle: nothing to re-assert once this item's pick has settled.
        } else if (audioOffByUser) {
            // Off before the record, the same rule as the subtitle: a track the engine picked on a
            // reload must not beat «sound off».
            // Off stays off, the way the subtitle does: a reload of the list does not turn the
            // sound back on by itself.
            _selectedAudio.update { _ -> -1 }
            audioPickPending = false
            if (engine != null) {
                engine.selectAudioTrack(null)
            } else {
                MPVLib.setPropertyString("aid", "no")
            }
        } else if (recordedAudioStillThere) {
            // The same on the sound side: alang sends mpv back to the preferred language on every
            // reload, so the track he picked is said again here.
            audioPickPending = false
            if (engine == null) {
                activity.player.aid = _selectedAudio.value
            }
        } else {
            (preferredAudio ?: audioTracks.value.getOrNull(1))?.let {
                // What the engine ends up playing is what the sheet ticks, from the first load on.
                _selectedAudio.update { _ -> it.id }
                if (engine != null) {
                    engine.selectAudioTrack(engineAudioTrackIds.getOrNull(it.id))
                } else if (it.id >= 0) {
                    activity.player.aid = it.id
                }
            }
            if (audioChoice) audioPickPending = false
        }

        // After the engine's own choice, so the files he picked and the track he had selected win.
        // Once per item: this is the first moment the item is loaded, so a subtitle or an added
        // sound track survives the rebuild a quality or server switch makes, and an engine switch
        // puts them back the same way.
        // restoreTracksPending is the engine switch: it does not go through loadVideo, so the token
        // and the address are both unchanged and the flag is the only thing that says a new engine
        // needs the files back. Without it an engine switch dropped the subtitle he was reading,
        // the dub he added and the track he had selected.
        if (freshItem) {
            appliedTrackToken = itemLoadToken
            appliedTrackUrl = itemUrl
            restoreTracksPending = false
            restoreAddedTracks()
            // After the restore, not before: the files that were just put back are what the cast has
            // to be told about, and publishing first announced the wrong subtitle, or none.
            publishCastSubtitle()
        }

        // The list is in, so this load is done: the flag stayed true and every later list - a
        // subtitle that arrives after the item - never ran this at all, so the sheet ticked «Off»
        // while a subtitle was playing.
        isLoadingTracks.update { _ -> false }
        updateIsLoadingEpisode(false)
        setPausedState()
    }

    @Immutable
    data class VideoTrack(
        val id: Int,
        val name: String,
        val language: String?,
        /**
         * The number the sheets print beside the track.
         *
         * The engines number tracks differently: a Media3 id is a zero-based index, so its number
         * is the id plus one, while an mpv id is the track's own number and already starts at one.
         * Adding one to the id everywhere read «Track 2» for the first track on the mpv engine.
         */
        val number: Int = id + 1,
    )

    fun loadChapters() {
        // Media3 does not expose chapters, so they are read from the container itself.
        if (media3Engine() != null) {
            loadChaptersFromContainer()
            return
        }
        // Not `chapters`: that name is this class's own flow, and a local of it shadowed the flow -
        // the merge below could not be typed and did not compile.
        val mpvChapters = mutableListOf<IndexedSegment>()
        val count = MPVLib.getPropertyInt("chapter-list/count") ?: 0
        for (i in 0 until count) {
            val title = MPVLib.getPropertyString("chapter-list/$i/title")
            // A chapter libmpv cannot give a time for cannot be a seek target either. It used to be
            // a `!!`, so a container that listed an entry with no time crashed the player; now that
            // one entry is left out and the rest of the list still shows.
            val time = MPVLib.getPropertyInt("chapter-list/$i/time") ?: continue
            mpvChapters.add(
                IndexedSegment(
                    name = title,
                    start = time.toFloat(),
                    index = 0,
                ),
            )
        }
        // Merged rather than replaced, the same way the container read is: an engine switch reloads
        // mpv's list while AniSkip's opening and ending marks are already in, and replacing the list
        // here wiped them until the network answered again.
        updateChapters(
            (chapters.value + mpvChapters)
                .distinctBy { it.start }
                .sortedBy { it.start },
        )
    }

    private fun loadChaptersFromContainer() {
        val video = currentVideo.value
        if (video == null) {
            updateChapters(emptyList())
            return
        }
        // The item the read was started for: the container read outlives the item when he changes
        // episode while it runs, and its answer used to be merged into whatever was playing by then.
        val loadToken = itemLoadToken
        viewModelScope.launch(Dispatchers.IO) {
            // The item's own headers: a container that only answers with its Referer or its cookie
            // gave no chapters at all here, and on Media3 this is the only chapter source when the
            // extension sends no timestamps.
            val headers = video.headers ?: (currentSource.value as? AnimeHttpSource)?.headers
            val headerMap = headers?.toMultimap()
                ?.mapValues { it.value.firstOrNull() ?: "" }
                .orEmpty()
            val found = ChapterReader.readChapters(activity, video.videoUrl, headerMap)
            val fromContainer = found.map { chapter ->
                IndexedSegment(
                    name = chapter.title,
                    start = chapter.startSeconds,
                    index = 0,
                )
            }
            // Merged rather than replaced. AniSkip's answer can land while the container is still
            // being read, and replacing the list here dropped the opening and ending marks it had
            // just added, which is why the skip button came and went on Media3. A start time that
            // is already there wins, so a typed chapter is not overwritten by a plain container one.
            if (loadToken != itemLoadToken) return@launch
            updateChapters(
                (chapters.value + fromContainer)
                    .distinctBy { it.start }
                    .sortedBy { it.start },
            )
        }
    }

    fun updateChapters(chapters: List<IndexedSegment>) {
        _chapters.update { _ -> chapters }
    }

    fun selectChapter(index: Int) {
        // The index comes from a list that was drawn earlier and the chapter list can be reloaded
        // under it, so the entry is looked up rather than indexed into.
        val chapter = chapters.value.getOrNull(index) ?: return
        seekTo(chapter.start.toInt())
    }

    fun updateChapter(index: Long) {
        if (chapters.value.isEmpty() || index == -1L) return
        _currentChapter.update { chapters.value.getOrNull(index.toInt()) ?: return }
    }

    /** A subtitle or sound file he picked by hand, kept so an engine switch does not lose it. */
    private data class AddedTrack(val uri: String, val label: String, val mimeType: String?, val isAudio: Boolean)

    private val addedTracks = mutableListOf<AddedTrack>()

    /**
     * The files this libmpv session was already handed, by kind and label.
     *
     * mpv keeps a «cached» track across the files it opens, and the restore runs again on every
     * quality, server and engine switch: three switches listed the same subtitle four times. Media3
     * refuses a file it already holds; this is the same guard for the engine that has no such list.
     */
    private val mpvAddedTracks = mutableSetOf<String>()

    /** Set by an engine switch: the picked files and the selection go back when the new engine is ready. */
    private var restoreTracksPending = false

    /** Bumped for every item handed to the player, so this episode's files are put back once. */
    private var itemLoadToken = 0
    private var appliedTrackToken = -1

    /** The address the files were last put back for: a stale callback cannot claim the new item. */
    private var appliedTrackUrl: String? = null

    /**
     * Whether the preferred-language pick still has to run for this item.
     *
     * Kept apart from the flags above, and settled only when there was a track to choose from: the
     * first list a new item gets on Media3 holds nothing but «Off», and counting that as «the pick
     * ran» is what stopped the preferred subtitle and audio languages being applied from the second
     * item of a session onward.
     */
    private var subtitlePickPending = true
    private var audioPickPending = true
    private var pickToken = -1
    private var pickUrl: String? = null
    private var restoreSubtitleLabel: String? = null
    private var restoreAudioLabel: String? = null

    fun addAudio(uri: Uri) {
        val label = uri.getFileName(activity).orEmpty().ifEmpty { uri.toString().substringAfterLast('/') }
        // The engine was handed the file and nothing else remembered it, so switching engines
        // dropped what he had just picked.
        addedTracks.add(AddedTrack(uri.toString(), label, mimeType = null, isAudio = true))
        applyAudio(uri, label)
        // The file he just added is the one that must be heard, and the record has to say so. Both
        // engines select it by themselves, and nothing wrote that back: the sheet ticked the
        // picture's own track while the dub played, and the next track-list change re-asserted the
        // record and silently stopped the dub. The same thing the subtitle side does.
        selectAddedAudio(label)
    }

    /** Records a sound file that was just added as the one playing, once the engine lists it. */
    private fun selectAddedAudio(label: String) {
        viewModelScope.launch {
            val tracks = withTimeoutOrNull(TRACK_RESTORE_WAIT_MS) {
                audioTracks.first { list -> list.any { it.name == label } }
            } ?: return@launch
            tracks.filter { it.name == label }.singleOrNull()?.let { selectAudio(it.id) }
        }
    }

    private fun applyAudio(uri: Uri, label: String) {
        val url = uri.toString()
        // Media3 opens the uri itself, so it is handed the address as it came; the fd:// handle
        // below is libmpv's own way of reaching a file on this phone and means nothing to it.
        media3Engine()?.let { engine ->
            engine.addExternalAudio(url, label)
            return
        }
        val isContentUri = url.startsWith("content://")
        val path = (if (isContentUri) uri.openContentFd(activity) else url)
            ?: return
        SubtitleSources.note(label, SubtitleSources.DEVICE_FILE)
        if (mpvAddedTracks.add("audio:$label")) {
            // The same idempotence as the subtitle: a track the engine already lists is not added
            // again, so a switch back cannot duplicate the name the restore looks for.
            if (audioTracks.value.none { it.name == label }) {
                MPVLib.command(arrayOf("audio-add", path, "cached", label))
            }
        }
    }

    fun selectAudio(id: Int) {
        // The tick in the sheet follows this flow. On libmpv the «aid» observer below writes it back
        // and this is the same value; on Media3 nothing did, so «Off» stayed ticked whatever he
        // picked and an engine switch restored a track that had never been recorded.
        _selectedAudio.update { id }
        audioOffByUser = id < 0
        media3Engine()?.let { engine ->
            // -1 is the sheet's «Off», and there is no engine id for it: the null says sound off.
            engine.selectAudioTrack(engineAudioTrackIds.getOrNull(id))
            return
        }
        if (id >= 0) {
            activity.player.aid = id
        } else {
            MPVLib.setPropertyString("aid", "no")
        }
    }

    fun updateAudio(id: Int) {
        // libmpv reports its own pick here the moment the file loads, and that is not a choice he
        // made. While the pick for this item is still owed the engine's answer must not be recorded:
        // onFinishLoadingTracks reads the record as «still there» and skips TrackSelect - the same
        // shape M15 removed from Media3, still present on this engine.
        if (audioPickPending) return
        // An engine answer of -1 is «no track», and the off flag has to follow it: left false, the
        // next track-list change treated it as an ordinary choice and could pick a track back over it.
        audioOffByUser = id < 0
        _selectedAudio.update { id }
    }

    fun addSubtitle(uri: Uri) {
        val url = uri.toString()
        val isContentUri = url.startsWith("content://")
        // A picked file is copied into the app's own storage before anything is handed over. The
        // descriptor that used to be opened here was never closed, because the cast's burn reads the
        // path later, and on Media3 it was opened and then never read at all: one descriptor leaked
        // for every subtitle picked. A copy is a path this app owns, so it can be handed to either
        // engine and to the burn, and nothing is left open.
        val owned = if (isContentUri) copyPickedSubtitle(uri) else null
        val path = owned ?: url
        // A cast can only carry a subtitle that is burned into the picture, so the file he just
        // opened is written down where the cast reads it.
        CastSubtitleSource.current = CastSubtitle(
            videoUrl = currentVideo.value?.videoUrl.orEmpty(),
            filePath = path,
            fontSize = castSubtitleFontSize(),
        )
        val name = if (isContentUri) uri.getFileName(activity) else null
        val label = name ?: url.substringAfterLast('/')
        // Kept for the same reason as a sound file: the engine had it and nothing else did. The
        // copy is what is kept, so a restore after an engine switch opens it the same way.
        addedTracks.add(
            AddedTrack(
                if (owned !=
                    null
                ) {
                    Uri.fromFile(File(owned)).toString()
                } else {
                    url
                },
                label,
                SubtitleMime.of(name),
                isAudio = false,
            ),
        )
        // Where it came from: the sheet used to call a file he picked «Embedded».
        SubtitleSources.note(label, SubtitleSources.DEVICE_FILE)
        applySubtitle(uri, label, SubtitleMime.of(name), path)
        // The file he just added is the one that must be drawn: it becomes the recorded track, so
        // the re-assert in loadTracks keeps it instead of putting the previous one back.
        selectAddedSubtitle(label)
    }

    /** Records a subtitle file that was just added as the one to draw, once the engine lists it. */
    private fun selectAddedSubtitle(label: String) {
        viewModelScope.launch {
            val tracks = withTimeoutOrNull(TRACK_RESTORE_WAIT_MS) {
                subtitleTracks.first { list -> list.any { it.name == label } }
            } ?: return@launch
            tracks.filter { it.name == label }.singleOrNull()?.let { restoreSubtitleSelection(it.id) }
        }
    }

    /**
     * Copies a picked subtitle into the app's own storage and answers its path, or null when it
     * cannot be read. Subtitles are small, and the copy is what lets the descriptor be closed at
     * once instead of being held open for the cast.
     */
    private fun copyPickedSubtitle(uri: Uri): String? = runCatching {
        val dir = File(activity.filesDir, "picked-subtitles").apply { mkdirs() }
        val digest = MessageDigest.getInstance("SHA-1")
            .digest(uri.toString().toByteArray())
            .joinToString("") { String.format(java.util.Locale.ROOT, "%02x", it) }
            .take(16)
        val extension = (uri.getFileName(activity) ?: "").substringAfterLast('.', "")
            .takeIf { it.isNotEmpty() && it.length <= 5 }
            ?.let { ".$it" }
            .orEmpty()
        val target = File(dir, "$digest$extension")
        if (target.length() <= 0L) {
            val input = activity.contentResolver.openInputStream(uri) ?: return@runCatching null
            input.use { source ->
                target.outputStream().use { output -> source.copyTo(output) }
            }
        }
        // A ceiling of its own, the same shape the fetched subtitles use: the newest fifty stay.
        dir.listFiles()
            ?.sortedByDescending { it.lastModified() }
            ?.drop(50)
            ?.forEach { it.delete() }
        target.absolutePath
    }.getOrNull()

    /**
     * Hands a subtitle file to whichever engine is playing.
     *
     * Media3 is given the address it can open, which is the picked uri itself: the descriptor mpv is
     * handed here is not something it knows. Without this the file only ever reached libmpv, so
     * picking a subtitle on the default engine did nothing at all. The name it was picked under is
     * the only place the format shows: a content:// address has no extension, and guessing from it
     * read every picked file as SubRip.
     */
    private fun applySubtitle(uri: Uri, label: String, mimeType: String?, knownPath: String? = null) {
        val url = uri.toString()
        // A content:// file is opened again for the engine that is playing now: the descriptor
        // belongs to the engine that made it and means nothing to the next one.
        // The handle is for libmpv, which cannot open a content:// address itself. It was opened
        // whatever engine was playing, so every subtitle added on Media3 left a descriptor open
        // with nothing to read it; the engine that takes the address needs no handle at all.
        val mpvPlaying = playerEngine?.type != PlayerEngineType.MEDIA3
        val path = knownPath ?: if (mpvPlaying && url.startsWith("content://")) {
            uri.openContentFd(activity)
        } else {
            url
        }
        if (path == null) return
        media3Engine()?.addExternalSubtitle(uri = url, label = label, mimeType = mimeType)
        if (mpvPlaying && mpvAddedTracks.add("sub:$label")) {
            // The engine's own list is asked as well: prepareTrackRestore clears mpvAddedTracks on
            // every engine switch, but the libmpv session is the same object, so if mpv keeps a
            // cached external track across stop, switching back added it a second time, the name
            // appeared twice and the restore-by-name gave up. Skipping an add the engine already
            // holds is right whether it keeps them or not.
            if (subtitleTracks.value.none { it.name == label }) {
                MPVLib.command(arrayOf("sub-add", path, "cached", label))
            }
        }
    }

    /**
     * Notes what is selected before the engine is swapped, so it can be put back.
     *
     * By name, not by number: the two engines number tracks differently, and a picked file lands
     * wherever the new engine puts it.
     */
    fun prepareTrackRestore() {
        restoreSubtitleLabel = _selectedSubtitles.value.first.takeIf { it >= 0 }
            ?.let { selected -> subtitleTracks.value.firstOrNull { it.id == selected }?.restoreKey() }
        restoreAudioLabel = _selectedAudio.value.takeIf { it >= 0 }
            ?.let { selected -> audioTracks.value.firstOrNull { it.id == selected }?.restoreKey() }
        restoreTracksPending = true
        // The pick is owed again on the engine that is about to open the file, the same two lines a
        // new item sets. An engine switch changes neither the item nor its token nor its address, so
        // nothing else sets them: without this mpv's own re-pick was accepted as his choice, written
        // into the record, and «off» - which carries no label to restore - was lost with it.
        subtitlePickPending = true
        audioPickPending = true
        // A new engine has been handed nothing yet, so the restore has to put every file on it.
        mpvAddedTracks.clear()
    }

    /**
     * What a track is called across an engine switch: its name, or its language when it has none.
     *
     * The two engines never spell a track the same way - Media3 falls back to the format's language
     * and then to a translated «Track N», while libmpv has the container title and nothing else,
     * which is empty for an untitled track - so a name alone was never in the other engine's list,
     * and the restore waited its eight seconds and dropped the selection in silence. Both engines
     * do fill the language, so that is the key that survives the switch.
     */
    private fun VideoTrack.restoreKey(): String? =
        name.takeIf { it.isNotBlank() } ?: language?.takeIf { it.isNotBlank() }

    /**
     * Puts the files he picked by hand back on the engine that now plays, and the selection with
     * them when the name is there exactly once. A name that is missing, or that appears twice, is
     * left to the engine's own choice rather than guessed at.
     */
    private fun restoreAddedTracks() {
        // What he had chosen goes back on, so the preferred language must not pick over it when the
        // engine's list arrives a moment later: the restore is the answer for this item. Each kind
        // settles only its own pick - an added sound file used to suppress the preferred subtitle
        // for the whole item.
        if (addedTracks.any { !it.isAudio } || restoreSubtitleLabel != null) {
            subtitlePickPending = false
        }
        if (addedTracks.any { it.isAudio } || restoreAudioLabel != null) {
            audioPickPending = false
        }
        addedTracks.forEach { track ->
            val uri = Uri.parse(track.uri)
            if (track.isAudio) {
                applyAudio(uri, track.label)
            } else {
                applySubtitle(uri, track.label, track.mimeType)
            }
        }
        // A file added by hand carries SELECTION_FLAG_DEFAULT and turns the text type back on in the
        // engine, so putting the files back after a switch redrew subtitles he had turned off. The
        // off state is said again here, after the files are in: it belongs to this item, and the
        // restore was the last thing that undid it.
        if (subtitlesOffByUser) {
            // Said to both engines, after the files are in: Media3 because a file added by hand turns
            // the text type back on, and libmpv because a sub-add may select what it just added.
            // Whether a non-empty flags argument on `sub-add <url> cached <title>` selects the file
            // cannot be settled from this tree - there is no mpv source here, and the code says it
            // was never decided on a device - so «off» is said explicitly either way.
            val engine = media3Engine()
            if (engine != null) {
                engine.selectSubtitleTrack(null)
            } else {
                activity.player.secondarySid = -1
                activity.player.sid = -1
            }
        }
        // What was drawn before the files were handed over again, by name: the ids move when the
        // list is rebuilt, and a re-added file comes back unselected on every path, not only on an
        // engine switch - so the recorded subtitle is put back here as well.
        val recordedSubtitleName = _selectedSubtitles.value.first.takeIf { it >= 0 }
            ?.let { id -> subtitleTracks.value.firstOrNull { it.id == id }?.restoreKey() }
        val subtitleLabel = restoreSubtitleLabel ?: recordedSubtitleName
        // The same rule on the sound side. restoreAudioLabel is set only by an engine switch, so a
        // quality or server switch restored the subtitle and left a hand-added dub unselected on
        // libmpv: the file was handed back but nothing asked for it.
        val recordedAudioName = _selectedAudio.value.takeIf { it >= 0 }
            ?.let { id -> audioTracks.value.firstOrNull { it.id == id }?.restoreKey() }
        val audioLabel = restoreAudioLabel ?: recordedAudioName
        restoreSubtitleLabel = null
        restoreAudioLabel = null
        if (subtitleLabel == null && audioLabel == null) return
        // The engine reports its tracks after the files are handed over, so the lists are waited
        // for instead of read at once: reading them here found nothing, and the engine's own choice
        // stood in for the one he had made.
        // Two coroutines, not one: a subtitle that never comes back used to end the whole restore
        // and the sound track was never put back either.
        subtitleLabel?.let { label ->
            viewModelScope.launch {
                val tracks = withTimeoutOrNull(TRACK_RESTORE_WAIT_MS) {
                    subtitleTracks.first { tracks -> tracks.any { it.restoreKey() == label } }
                } ?: return@launch
                tracks.filter { it.restoreKey() == label }.singleOrNull()?.let { restoreSubtitleSelection(it.id) }
            }
        }
        audioLabel?.let { label ->
            viewModelScope.launch {
                val tracks = withTimeoutOrNull(TRACK_RESTORE_WAIT_MS) {
                    audioTracks.first { tracks -> tracks.any { it.restoreKey() == label } }
                } ?: return@launch
                tracks.filter { it.restoreKey() == label }.singleOrNull()?.let { selectAudio(it.id) }
            }
        }
    }

    /**
     * Puts a subtitle back on without the tap behaviour: a restore is not a tap.
     *
     * selectSub treats the id that is already on as «turn it off», and the engine a restore runs on
     * has usually landed on that same track by itself, so restoring through it switched the
     * subtitle off right after a switch that was meant to keep it.
     */
    private fun restoreSubtitleSelection(id: Int) {
        subtitlesOffByUser = false
        _selectedSubtitles.update { _ -> Pair(id, -1) }
        publishCastSubtitle()
        media3Engine()?.let { engine ->
            engine.selectSubtitleTrack(engineSubtitleTrackIds.getOrNull(id))
            return
        }
        activity.player.secondarySid = -1
        activity.player.sid = id
    }

    fun selectSub(id: Int) {
        // Media3 draws one subtitle track at a time, so a second one would be drawn as chosen and
        // never appear. On that engine a pick replaces what is on; the second subtitle is the
        // second line libmpv has always offered, and it stays there.
        if (isMedia3Engine) {
            // Tapping the track that is already on turns subtitles off, the way the mpv road below
            // does, and the sheet's own «Off» row (-1) says the same thing plainly.
            val next = if (id < 0 || id == _selectedSubtitles.value.first) -1 else id
            subtitlesOffByUser = next < 0
            _selectedSubtitles.update { _ -> Pair(next, -1) }
            publishCastSubtitle()
            media3Engine()?.selectSubtitleTrack(engineSubtitleTrackIds.getOrNull(next))
            return
        }
        if (id < 0) {
            // The sheet's «Off» row, which is new in this fork for both engines: on the mpv road it
            // fell into the «second subtitle» branch below and either changed nothing at all or
            // dropped only the second line, so the row did nothing. The audio sheet's Off works on
            // both engines, and this is the same thing for the subtitle.
            subtitlesOffByUser = true
            _selectedSubtitles.update { _ -> Pair(-1, -1) }
            publishCastSubtitle()
            activity.player.secondarySid = -1
            activity.player.sid = -1
            return
        }
        val selectedSubs = selectedSubtitles.value
        _selectedSubtitles.update {
            when (id) {
                selectedSubs.first -> Pair(selectedSubs.second, -1)
                selectedSubs.second -> Pair(selectedSubs.first, -1)
                else -> {
                    if (selectedSubs.first != -1) {
                        Pair(selectedSubs.first, id)
                    } else {
                        Pair(id, -1)
                    }
                }
            }
        }
        publishCastSubtitle()
        media3Engine()?.let { engine ->
            val primary = _selectedSubtitles.value.first
            engine.selectSubtitleTrack(engineSubtitleTrackIds.getOrNull(primary))
            return
        }
        subtitlesOffByUser = _selectedSubtitles.value.first < 0
        activity.player.secondarySid = _selectedSubtitles.value.second
        activity.player.sid = _selectedSubtitles.value.first
    }

    /**
     * Says which subtitle a cast should carry: the track that is selected, as its index in the file,
     * or nothing when the subtitle is off. The cast reads this when it starts.
     */
    /** The size the burn draws at, from the scale both engines honour. */
    private fun castSubtitleFontSize(): Int =
        SubtitleBurn.fontSizeFor(Injekt.get<SubtitlePreferences>().subtitleFontScale().get())

    private fun publishCastSubtitle() {
        val video = currentVideo.value?.videoUrl ?: return
        // A cast already running cannot take a subtitle that changes under it: the subtitle reaches a
        // set burned into the picture, and burning it now would mean stopping the set on a copy it
        // did not ask for. So the change is said to apply from the next episode or the next start,
        // and turning it off is said to keep the one this cast already carries.
        if (CastController.isCastingFromPlayer()) {
            val carried = CastSubtitleSource.current?.hasSomething == true
            val index = _selectedSubtitles.value.first
            val saying = when {
                index < 0 && carried -> AYMR.strings.cast_subtitle_kept
                index >= 0 -> AYMR.strings.cast_subtitle_next_time
                else -> null
            }
            if (saying != null) {
                activity.showToast(activity.stringResource(saying))
            }
        }
        val index = _selectedSubtitles.value.first
        val added = if (index >= 0) {
            val track = subtitleTracks.value.firstOrNull { it.id == index }
            track?.let { selected -> addedTracks.firstOrNull { !it.isAudio && it.label == selected.name } }
        } else {
            null
        }
        if (added != null && added.uri.startsWith("http")) {
            // The usual CloudStream subtitle is an address, not a file, and it used to be read as
            // one: its path alone was kept, so the television was given a path nothing could open -
            // no text track on a Chromecast, and a burn that aimed at an index inside the episode
            // instead. Fetched here first, and published when it is on the phone.
            viewModelScope.launch {
                val local = translationSource(added) ?: return@launch
                // A pick that changed while the fetch ran wins over this one.
                if (_selectedSubtitles.value.first != index) return@launch
                CastSubtitleSource.current = CastSubtitle(
                    videoUrl = video,
                    filePath = local.absolutePath,
                    fontSize = castSubtitleFontSize(),
                )
            }
            return
        }
        CastSubtitleSource.current = if (index >= 0) {
            if (added != null) {
                // A file he picked, or one fetched for the episode, is not inside the video: the
                // burn reads it by path. Sent as an embedded index it named a stream that is not
                // there, so the TV drew nothing.
                CastSubtitle(
                    videoUrl = video,
                    filePath = Uri.parse(added.uri).path ?: added.uri,
                    fontSize = castSubtitleFontSize(),
                )
            } else {
                // The burn names the subtitle by its place among the file's own subtitle streams, and
                // the id held here is the engine's: a 0-based index on Media3, but mpv's track id on
                // libmpv, where the first subtitle is usually 1. The ordinal is what the burn needs.
                CastSubtitle(
                    videoUrl = video,
                    embeddedIndex = subtitleOrdinal(index),
                    fontSize = castSubtitleFontSize(),
                )
            }
        } else {
            // Off is off. A subtitle file picked earlier was kept here when the selection went off,
            // so the phone showed the subtitle as off and the television went on burning it.
            CastSubtitle(videoUrl = video)
        }
    }

    /**
     * Where a track id sits among the file's own subtitle streams, which is what the burn names.
     *
     * The list always begins with the «Off» row, so a track's position in it is one more than its
     * place among the streams: ffmpeg's `si` is zero-based among the file's subtitle streams.
     * Counting only the real tracks is what makes the two agree - with the Off row counted, a file
     * with one subtitle stream burned nothing and a file with two burned the second.
     */
    private fun subtitleOrdinal(trackId: Int): Int? {
        val tracks = subtitleTracks.value
        val position = tracks.indexOfFirst { it.id == trackId }
        // Not in the list: nothing to name. Returning the id here handed ffmpeg mpv's global track
        // number as if it were an index among the file's subtitle streams.
        if (position < 0) return null
        return tracks.take(position).count { it.id >= 0 }
    }

    fun updateSubtitle(sid: Int, secondarySid: Int) {
        // The sid observer writes mpv's own pick on load. Recording it before the pick has run made
        // a container-flagged default subtitle look like his choice, and the preferred subtitle
        // language was never applied on this engine.
        if (subtitlePickPending) return
        // The same as the audio side: -1 from the engine is «no track», and the flag says so.
        subtitlesOffByUser = sid < 0
        _selectedSubtitles.update { Pair(sid, secondarySid) }
    }

    /** The seek's own loading circle, only shown if the seek has not settled by then. */
    private var seekCircleJob: Job? = null

    /** The second a seek asked for, held on the bar until playback actually passes it. */
    /** The second the episode just opened starts at, handed to the player with its first video. */
    private var pendingStartPositionMs: Long? = null

    private var pendingSeekTarget: Float? = null
    private var pendingSeekAt = 0L

    /**
     * The TV's own position, so the bar follows what is on the TV and not the phone's copy, which is
     * paused and frozen at the second the cast started from.
     */

    /**
     * An episode picked from the list.
     *
     * While it casts, the TV moves to that episode. The phone loads it silently, because the address
     * the TV is given comes from the player's own load, and then hands that episode to the cast; the
     * old path loaded it here and left the TV on the old one, with the title on screen no longer
     * matching what was playing.
     */
    fun changeEpisodeTo(episodeId: Long) {
        if (!CastController.isCastingFromPlayer()) {
            activity.changeEpisode(episodeId)
            return
        }
        // A second pick while the first is still loading used to start a second wait, and both of
        // them could send an episode to the TV.
        if (castSwitchInFlight) return
        castSwitchInFlight = true
        activity.changeEpisode(episodeId)
        viewModelScope.launch {
            try {
                withTimeoutOrNull(CAST_EPISODE_WAIT_MS) {
                    currentVideo.first { it != null && it.videoUrl.isNotEmpty() }
                } ?: return@launch
                val item = CastController.playerItem() ?: return@launch
                // Through the rule the phone and the player use: an episode already at its end
                // starts again, and the setting still overrides even that. Raw, the set was sent the
                // last second of a finished episode and advanced the moment it opened it.
                val resumeMs = currentEpisode.value?.toDomainEpisode()?.let {
                    EpisodeResume.positionMs(
                        it.lastSecondSeen,
                        it.totalSeconds,
                        playerPreferences.preserveWatchingPosition().get(),
                    )
                } ?: 0L
                CastController.cast(
                    newItem = item.copy(positionMs = resumeMs),
                    castQueue = CastController.currentPlayerQueue(),
                    fromPlayer = true,
                )
            } finally {
                castSwitchInFlight = false
            }
        }
    }

    /** Whether an episode picked from the list is already on its way to the TV. */
    private var castSwitchInFlight = false

    fun updatePositionFromCast(positionMs: Long, durationMs: Long, playing: Boolean) {
        if (positionMs < 0L) return
        if (durationMs > 0L) duration.update { durationMs / 1000f }
        _pos.update { positionMs / 1000f }
        _posEpisodeId.update { currentEpisode.value?.id }
        // The download ahead follows the TV the same way it follows the phone: the phone's copy is
        // paused while it casts, so the second it used to hang off never came.
        afterTheSecond(positionMs, durationMs, completed = false)
        // The button shows what the TV is doing, not what the paused copy here is doing.
        if (_paused.value == playing) _paused.update { _ -> !playing }
    }

    fun onSeekStarted() {
        seekCircleJob?.cancel()
        seekCircleJob = viewModelScope.launch {
            delay(SEEK_CIRCLE_DELAY_MS)
            isLoading.update { true }
        }
    }

    fun onSeekSettled() {
        seekCircleJob?.cancel()
        seekCircleJob = null
        isLoading.update { false }
        // The position the drag landed on is written now, from the engine, not on the next tick:
        // dragging the bar and closing the player inside the same second used to save nothing, and
        // the row kept showing where he had been before the drag.
        saveCurrentEpisodeWatchingProgress()
    }

    fun updatePlayBackPos(pos: Float) {
        // A keyframe seek lands a little before the second that was asked for, and the bar used to
        // jump back to it. The asked-for second is held until playback actually passes it.
        val target = pendingSeekTarget
        if (target != null) {
            // Held for a moment only: a seek that never lands - the end of the file, a stalled
            // stream - must not freeze the bar on a second playback is not going to reach.
            val stale = System.currentTimeMillis() - pendingSeekAt > PENDING_SEEK_TIMEOUT_MS
            if (!stale && pos < target - 0.5f) return
            pendingSeekTarget = null
        }
        onSecondReached(pos.toInt(), duration.value.toInt())
        captureFrameForTheList(pos)
        _pos.update { pos }
        // libmpv pushes a "chapter" event when the chapter changes; Media3 has nothing like it, so
        // the chapter line and the skip button used to sit on whatever was current when the episode
        // opened and never move. Following the position is what keeps them live on that engine.
        if (isMedia3Engine) setChapter(pos)
    }

    /** The episode whose picture was already taken from the player in this run. */
    private var frameTakenFor: Long? = null

    /**
     * The picture of the episode, taken from the player while it plays.
     *
     * The frame is decoded here anyway, so the picture of the episode he is watching costs the
     * series list nothing at all - and it is a frame he actually watched, past the opening.
     */
    private fun captureFrameForTheList(pos: Float) {
        if (pos < 30f) return
        val episodeId = currentEpisode.value?.id ?: return
        if (frameTakenFor == episodeId) return
        frameTakenFor = episodeId
        viewModelScope.launchIO {
            runCatching {
                val context = Injekt.get<Application>()
                val file = File(context.cacheDir, "episode-frame-$episodeId.png")
                file.delete()
                if (captureFrameTo(file)) {
                    EpisodeFrameCache.storeFromPlayer(context, episodeId, file)
                }
                file.delete()
            }
        }
    }

    /** One frame, through whichever engine is playing. */
    private fun captureFrameTo(file: File): Boolean {
        val media3 = media3Engine() as? Media3PlayerEngine
        if (media3 != null) return media3.captureFrame(file)
        MPVLib.command(arrayOf("screenshot-to-file", file.absolutePath, "video"))
        return file.exists() && file.length() > 0L
    }

    private var lastThumbnailFetch = 0L

    /** The tile the preview currently shows, so the same cut-out is not made twice. */
    private var lastThumbnailTile: TileInfo? = null

    fun updateSeekPos(pos: Float) {
        _seekPosition.update { _ -> pos }

        val thumbInfo = thumbnailInfo.value ?: return
        val info = thumbInfo.tileInfo.lastOrNull { it.timeMs <= pos * 1000L }
        // One tile covers several seconds of the bar, so the same cut-out was being made again for
        // every frame of a drag. It is made once per tile now.
        if (info != null && info != lastThumbnailTile) {
            val tileBitmap = thumbnailTileCache[info.imageIndex]
            if (tileBitmap != null) {
                lastThumbnailTile = info
                createThumbnail(tileBitmap, info)
            } else {
                val now = System.currentTimeMillis()
                if (now - lastThumbnailFetch < 2.seconds.inWholeMilliseconds) return
                lastThumbnailFetch = now

                thumbnailFetchJob?.cancel()
                thumbnailFetchJob = viewModelScope.launchIO {
                    val source = currentSource.value as? AnimeHttpSource ?: return@launchIO

                    try {
                        val tileUrl = thumbInfo.imageTileUrls[info.imageIndex]
                        val bitmap = source.getImageTile(tileUrl)
                        if (bitmap != null) {
                            withUIContext {
                                thumbnailTileCache[info.imageIndex] = bitmap
                                lastThumbnailTile = info
                                createThumbnail(bitmap, info)
                            }
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        logcat(LogPriority.ERROR, e) { "Failed to fetch thumbnails tiles" }
                    }
                }
            }
        }
    }

    private fun createThumbnail(tileBitmap: Bitmap, tileInfo: TileInfo) {
        val thumbnail = Bitmap.createBitmap(tileBitmap, tileInfo.x, tileInfo.y, tileInfo.width, tileInfo.height)
        _thumbnailImage.update { _ -> thumbnail.asImageBitmap() }
    }

    fun updateIsSeeking(value: Boolean) {
        _isSeeking.update { _ -> value }
        if (!value) {
            _thumbnailImage.update { _ -> null }
            // The preview is gone, so the next drag cuts its tile out again instead of skipping it.
            lastThumbnailTile = null
        }
    }

    fun updateReadAhead(value: Long) {
        _readAhead.update { value.toFloat() }
    }

    private fun updatePausedState() {
        if (pausedState.value == null) {
            _pausedState.update { _ -> paused.value }
        }
    }

    private fun setPausedState() {
        pausedState.value?.let {
            // While it casts the copy on this phone is never resumed, whatever the state captured
            // before the load said: that state follows the TV, and the load that exists only to
            // give the cast an address must not make sound here.
            if (it || CastController.isCastingFromPlayer()) {
                pause()
            } else {
                unpause()
            }

            _pausedState.update { _ -> null }
        }
    }

    fun pauseUnpause() {
        // While it casts, the TV is the player: this button drives the TV, and the copy on this
        // phone is left exactly as it is.
        if (CastController.isCastingFromPlayer()) {
            if (paused.value) {
                CastController.resume()
                _paused.update { _ -> false }
            } else {
                CastController.pause()
                _paused.update { _ -> true }
            }
            return
        }
        if (paused.value) {
            unpause()
        } else {
            pause()
        }
    }

    fun pause() {
        playerEngine?.takeIf { it.type == PlayerEngineType.MEDIA3 }?.pause()
        activity.player.paused = true
        _paused.update { true }
        runCatching {
            activity.setPictureInPictureParams(activity.createPipParams())
        }
    }

    fun unpause() {
        // The copy on this phone stays paused for as long as it casts: only the TV plays, and
        // starting this one too would put the same audio out twice.
        if (CastController.isCastingFromPlayer()) return
        playerEngine?.takeIf { it.type == PlayerEngineType.MEDIA3 }?.play()
        activity.player.paused = false
        _paused.update { false }
    }

    private val showStatusBar = playerPreferences.showSystemStatusBar().get()
    fun showControls() {
        if (sheetShown.value != Sheets.None ||
            panelShown.value != Panels.None ||
            dialogShown.value != Dialogs.None
        ) {
            return
        }
        if (showStatusBar) {
            activity.windowInsetsController.show(WindowInsetsCompat.Type.statusBars())
        }
        _controlsShown.update { true }
    }

    fun hideControls() {
        activity.windowInsetsController.hide(WindowInsetsCompat.Type.statusBars())
        _controlsShown.update { false }
    }

    fun hideSeekBar() {
        _seekBarShown.update { false }
    }

    fun showSeekBar() {
        if (sheetShown.value != Sheets.None) return
        _seekBarShown.update { true }
    }

    fun lockControls() {
        _areControlsLocked.update { true }
    }

    fun unlockControls() {
        _areControlsLocked.update { false }
    }

    /** Whether the video was playing when the screenshot sheet opened it. */
    private var resumeAfterScreenshot = false

    /**
     * Pauses for the screenshot sheet, remembering whether it was playing. The sheet used to unpause
     * on the way out whatever it found, so closing it started a video he had paused himself.
     */
    fun openScreenshotSheet() {
        resumeAfterScreenshot = activity.player.paused == false
        pause()
        showSheet(Sheets.Screenshot)
    }

    /** Closes the screenshot sheet and carries on playing only if it was playing before it opened. */
    fun closeScreenshotSheet() {
        showSheet(Sheets.None)
        if (resumeAfterScreenshot) unpause()
        resumeAfterScreenshot = false
    }

    fun dismissSheet() {
        _dismissSheet.update { _ -> true }
    }

    private fun resetDismissSheet() {
        _dismissSheet.update { _ -> false }
    }

    fun showSheet(sheet: Sheets) {
        sheetShown.update { sheet }
        if (sheet == Sheets.None) {
            resetDismissSheet()
            showControls()
        } else {
            hideControls()
            panelShown.update { Panels.None }
            dialogShown.update { Dialogs.None }
        }
    }

    fun showPanel(panel: Panels) {
        panelShown.update { panel }
        if (panel == Panels.None) {
            showControls()
        } else {
            hideControls()
            sheetShown.update { Sheets.None }
            dialogShown.update { Dialogs.None }
        }
    }

    fun showDialog(dialog: Dialogs) {
        dialogShown.update { dialog }
        if (dialog == Dialogs.None) {
            showControls()
        } else {
            hideControls()
            sheetShown.update { Sheets.None }
            panelShown.update { Panels.None }
        }
    }

    fun seekBy(offset: Int, precise: Boolean = false) {
        pendingSeekTarget = (_pos.value + offset).coerceIn(0f, duration.value.coerceAtLeast(0f))
        pendingSeekAt = System.currentTimeMillis()
        // While it casts, a skip is a skip on the TV, the same way seekTo already works: the phone's
        // own player is paused and has nothing to move, so the double taps, the ±10 second buttons
        // and the skip button moved the bar and left the television where it was - and the bar then
        // snapped back when the cast's own position came in.
        if (CastController.isCastingFromPlayer()) {
            val target = pendingSeekTarget ?: return
            _pos.update { target }
            CastController.seekTo((target * 1000L).toLong())
            return
        }
        playerEngine?.takeIf { it.type == PlayerEngineType.MEDIA3 }?.let {
            // Everything above this line counts in seconds; the engine counts in milliseconds.
            // Passing seconds through seeked by a few milliseconds, so a seek looked like nothing
            // happening at all.
            it.seekBy(offset * 1000L, exact = precise)
            return
        }
        // Keyframes unless the precise-seeking setting asks otherwise: an exact seek decodes
        // forward from the previous keyframe, and that decode is the stutter.
        val mode = if (precise) "relative+exact" else "relative+keyframes"
        MPVLib.command(arrayOf("seek", offset.toString(), mode))
    }

    /**
     * @param precise land on the requested frame. Off by default: the nearest keyframe starts at
     * once, and the precise-seeking setting is what turns this on.
     */
    fun seekTo(position: Int, precise: Boolean = false) {
        // A target past the end is clamped to the end rather than dropped. AniSkip's idea of the
        // episode length can be longer than the file's, so "skip ending" asks for a second the file
        // does not have; dropping that made the button do nothing at all on such a file, where mpv
        // used to jump to the end. Clamping keeps the bar off a second the video cannot reach,
        // which is what the check was for. A stream of unknown length still passes untouched,
        // because there is nothing to clamp against.
        if (position < 0) return
        val known = duration.value.toInt()
        val target = if (known > 0) position.coerceAtMost(known) else position
        // While it casts, a seek is a seek on the TV. The phone's own player is paused and has
        // nothing to move, which is why the bar used to move on its own and the TV never did.
        if (CastController.isCastingFromPlayer()) {
            _pos.update { target.toFloat() }
            CastController.seekTo(target * 1000L)
            return
        }
        pendingSeekTarget = target.toFloat()
        pendingSeekAt = System.currentTimeMillis()
        playerEngine?.takeIf { it.type == PlayerEngineType.MEDIA3 }?.let {
            // Seconds here, milliseconds in the engine: a seek to 5:19 asked the engine for 319 ms
            // and the video started again from the beginning.
            it.seekTo(target * 1000L, exact = precise)
            return
        }
        val mode = if (precise) "absolute" else "absolute+keyframes"
        MPVLib.command(arrayOf("seek", target.toString(), mode))
    }

    fun changeBrightnessTo(
        brightness: Float,
    ) {
        currentBrightness.update { _ -> brightness.coerceIn(-0.75f, 1f) }
        activity.window.attributes = activity.window.attributes.apply {
            screenBrightness = brightness.coerceIn(0f, 1f)
        }
    }

    fun displayBrightnessSlider() {
        isBrightnessSliderShown.update { true }
    }

    val maxVolume = activity.audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
    fun changeVolumeBy(change: Int) {
        val mpvVolume = MPVLib.getPropertyInt("volume")
        if (volumeBoostCap > 0 && currentVolume.value == maxVolume) {
            if (mpvVolume == 100 && change < 0) changeVolumeTo(currentVolume.value + change)
            val finalMPVVolume = (mpvVolume + change).coerceAtLeast(100)
            if (finalMPVVolume in 100..volumeBoostCap + 100) {
                changeMPVVolumeTo(finalMPVVolume)
                return
            }
        }
        changeVolumeTo(currentVolume.value + change)
    }

    fun changeVolumeTo(volume: Int) {
        val newVolume = volume.coerceIn(0..maxVolume)
        activity.audioManager.setStreamVolume(
            AudioManager.STREAM_MUSIC,
            newVolume,
            0,
        )
        currentVolume.update { newVolume }
    }

    fun changeMPVVolumeTo(volume: Int) {
        playerEngine?.takeIf { it.type == PlayerEngineType.MEDIA3 }?.setVolume(volume / 100f)
        MPVLib.setPropertyInt("volume", volume)
    }

    fun setMPVVolume(volume: Int) {
        if (volume != currentMPVVolume.value) displayVolumeSlider()
        currentMPVVolume.update { volume }
    }

    fun displayVolumeSlider() {
        isVolumeSliderShown.update { true }
    }

    fun setAutoPlay(value: Boolean) {
        val textRes = if (value) {
            AYMR.strings.enable_auto_play
        } else {
            AYMR.strings.disable_auto_play
        }
        playerUpdate.update { PlayerUpdates.ShowTextResource(textRes) }
        playerPreferences.autoplayEnabled().set(value)
    }

    /**
     * A display choice made for this episode only, one for each orientation; null means the series or
     * the app-wide one applies. One per orientation because the mode belongs to the way the phone is
     * held: a tap in portrait must not decide how the picture looks after turning it.
     */
    private var episodeAspectPortrait: VideoAspect? = null
    private var episodeAspectLandscape: VideoAspect? = null
    private var episodeOrientation: PlayerOrientation? = null

    private fun episodeAspect(landscape: Boolean): VideoAspect? =
        if (landscape) episodeAspectLandscape else episodeAspectPortrait

    private fun setEpisodeAspect(landscape: Boolean, aspect: VideoAspect?) {
        if (landscape) episodeAspectLandscape = aspect else episodeAspectPortrait = aspect
    }

    /** A choice made for one episode ends with it, in both orientations. */
    private fun clearEpisodeAspect() {
        episodeAspectPortrait = null
        episodeAspectLandscape = null
    }

    private fun currentAnimeId(): Long? = currentAnime.value?.id

    /** The resize stored for this series in one orientation, or null when the app-wide one applies. */
    private fun seriesAspect(landscape: Boolean): VideoAspect? =
        currentAnimeId()?.let { id -> playerPreferences.seriesAspect(id, landscape) }

    /**
     * Whether the phone is held landscape right now.
     *
     * Read from the window's own configuration and never from a stored or requested value: it has to
     * be the orientation the player is in at the moment of the tap, not the one it is in when a write
     * lands later. Called first, before anything is launched.
     */
    private fun isLandscape(): Boolean =
        activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    /** The rotation stored for this series alone, or null when it follows the app-wide setting. */
    private fun seriesOrientation(): PlayerOrientation? = currentAnimeId()?.let { id ->
        playerPreferences.seriesOrientation(id).get()
            .takeIf { it.isNotEmpty() }
            ?.let { stored -> PlayerOrientation.entries.firstOrNull { it.name == stored } }
    }

    /**
     * This episode's own choice, then this series' in the orientation the phone is in now, then the
     * app-wide mode for that orientation. The app-wide mode carries its own last step: the other
     * orientation's mode, then the built-in one.
     */
    fun currentAspect(): VideoAspect {
        val landscape = isLandscape()
        return episodeAspect(landscape) ?: seriesAspect(landscape) ?: playerPreferences.aspectState(landscape)
    }

    /** This episode's own choice, then this series', then the app-wide one. */
    fun currentOrientation(): PlayerOrientation =
        episodeOrientation ?: seriesOrientation() ?: playerPreferences.defaultPlayerOrientationType().get()

    /**
     * Changes how the picture is fitted.
     *
     * A single tap on the button or a pick from the mode list passes [PlayerChangeScope.Series] and
     * keeps the mode for the whole series he is watching; the scope dialog passes what it picked,
     * and «all videos» is the only thing that writes the app-wide setting. Nothing here writes a
     * series' mode on its own.
     */
    fun changeVideoAspect(
        aspect: VideoAspect,
        scope: PlayerChangeScope? = null,
        announce: Boolean = true,
    ) {
        // Read before anything else runs: the mode belongs to the orientation he tapped in.
        val landscape = isLandscape()
        storeAspect(aspect, scope, landscape)
        // After a «default» pick the series has no mode of its own any more, so what is in force is
        // the app-wide one and that is what goes on the engine.
        if (scope == PlayerChangeScope.Default) applyCurrentAspect() else applyAspectToPlayer(aspect)
        if (announce) playerUpdate.update { PlayerUpdates.AspectRatio }
    }

    /**
     * Stores a resize at the scope that was picked. A single tap writes the app-wide setting and
     * holds it for the episode playing now, so it shows at once even when this series has a choice
     * of its own; the series' choice is left alone and comes back with the next episode.
     */
    private fun storeAspect(aspect: VideoAspect, scope: PlayerChangeScope?, landscape: Boolean) {
        when (scope) {
            PlayerChangeScope.Series -> {
                setEpisodeAspect(landscape, null)
                currentAnimeId()?.let { playerPreferences.setSeriesAspect(it, landscape, aspect) }
            }

            PlayerChangeScope.Default -> {
                setEpisodeAspect(landscape, null)
                // The series, not the view he is in: clearing one orientation left the other one
                // holding a mode he could no longer see or remove.
                currentAnimeId()?.let { playerPreferences.clearSeriesAspect(it) }
            }

            null -> {
                setEpisodeAspect(landscape, aspect)
                playerPreferences.setAspectState(landscape, aspect)
            }
        }
    }

    /** Puts the resize that is in force on the engine. Stores nothing. */
    fun applyCurrentAspect() {
        applyAspectToPlayer(currentAspect())
    }

    /**
     * Puts [aspect] on the engine that is playing, through the engine's own method.
     *
     * There used to be two paths. The view model wrote the mpv properties itself - panscan and
     * video-aspect-override - and called only Media3's setAspectRatio, so the one place that also
     * sets keepaspect, the mpv engine's own method, was never called: a stretch asked for
     * keepaspect off and never got it, and the tap that asked for it changed nothing until the
     * engine was rebuilt on the next open. Now both engines are reached the same way, and each one
     * writes the properties its own picture needs.
     *
     * Nothing here reads the screen's size. Stretch used to force a ratio taken from the display -
     * which in portrait is about 0.46 - and blew the picture up in a tall shape; a mode has to mean
     * the same thing in either orientation, and the only way to promise that is to ask for no ratio
     * at all and let the engine fill the view it has.
     */
    private fun applyAspectToPlayer(aspect: VideoAspect) {
        playerEngine?.setAspectRatio(
            when (aspect) {
                VideoAspect.Fit -> PlayerEngine.AspectRatioMode.FIT
                VideoAspect.Crop -> PlayerEngine.AspectRatioMode.CROP
                VideoAspect.Stretch -> PlayerEngine.AspectRatioMode.STRETCH
            },
        )
    }

    /**
     * Cycles the rotation. No scope is the app-wide setting, which is what a single tap does; the
     * long-press dialog passes the scope it picked.
     */
    fun cycleScreenRotations(scope: PlayerChangeScope? = null) {
        val orientation = when (activity.requestedOrientation) {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
            -> PlayerOrientation.SensorPortrait

            else -> PlayerOrientation.SensorLandscape
        }
        changeScreenOrientation(orientation, scope)
    }

    /** Sets the rotation the long-press dialog picked and puts it on the window straight away. */
    fun changeScreenOrientation(orientation: PlayerOrientation, scope: PlayerChangeScope?) {
        storeOrientation(orientation, scope)
        activity.applyPlayerOrientation(
            if (scope == PlayerChangeScope.Default) {
                playerPreferences.defaultPlayerOrientationType().get()
            } else {
                orientation
            },
        )
    }

    /**
     * Stores a rotation at the scope that was picked. A single tap is the app-wide setting: it shows
     * now and leaves a choice already made for this series alone.
     */
    private fun storeOrientation(orientation: PlayerOrientation, scope: PlayerChangeScope?) {
        when (scope) {
            PlayerChangeScope.Series -> {
                episodeOrientation = null
                currentAnimeId()?.let { playerPreferences.setSeriesOrientation(it, orientation) }
            }

            PlayerChangeScope.Default -> {
                episodeOrientation = null
                currentAnimeId()?.let { playerPreferences.setSeriesOrientation(it, null) }
            }

            null -> {
                episodeOrientation = orientation
                playerPreferences.defaultPlayerOrientationType().set(orientation)
            }
        }
    }

    fun handleLuaInvocation(property: String, value: String) {
        val data = value
            .removePrefix("\"")
            .removeSuffix("\"")
            .ifEmpty { return }

        when (property.substringAfterLast("/")) {
            "show_text" -> playerUpdate.update { PlayerUpdates.ShowText(data) }
            "toggle_ui" -> {
                when (data) {
                    "show" -> showControls()
                    "toggle" -> {
                        if (controlsShown.value) hideControls() else showControls()
                    }
                    "hide" -> {
                        sheetShown.update { Sheets.None }
                        panelShown.update { Panels.None }
                        dialogShown.update { Dialogs.None }
                        hideControls()
                    }
                }
            }
            "show_panel" -> {
                when (data) {
                    "subtitle_settings" -> showPanel(Panels.SubtitleSettings)
                    "subtitle_delay" -> showPanel(Panels.SubtitleDelay)
                    "audio_delay" -> showPanel(Panels.AudioDelay)
                    "video_filters" -> showPanel(Panels.VideoFilters)
                }
            }
            "set_button_title" -> {
                _primaryButtonTitle.update { _ -> data }
            }
            "reset_button_title" -> {
                _customButtons.value.getButtons().firstOrNull { it.isFavorite }?.let {
                    setPrimaryCustomButtonTitle(it)
                }
            }
            "switch_episode" -> {
                when (data) {
                    "n" -> changeEpisode(false)
                    "p" -> changeEpisode(true)
                }
            }
            "launch_int_picker" -> {
                val (title, nameFormat, start, stop, step, pickerProperty) = data.split("|")
                val defaultValue = MPVLib.getPropertyInt(pickerProperty)
                showDialog(
                    Dialogs.IntegerPicker(
                        defaultValue = defaultValue,
                        minValue = start.toInt(),
                        maxValue = stop.toInt(),
                        step = step.toInt(),
                        nameFormat = nameFormat,
                        title = title,
                        onChange = { MPVLib.setPropertyInt(pickerProperty, it) },
                        onDismissRequest = { showDialog(Dialogs.None) },
                    ),
                )
            }
            "pause" -> {
                when (data) {
                    "pause" -> pause()
                    "unpause" -> unpause()
                    "pauseunpause" -> pauseUnpause()
                }
            }
            "seek_to_with_text" -> {
                val (seekValue, text) = data.split("|", limit = 2)
                seekToWithText(seekValue.toInt(), text)
            }
            "seek_by_with_text" -> {
                val (seekValue, text) = data.split("|", limit = 2)
                seekByWithText(seekValue.toInt(), text)
            }
            "seek_by" -> seekByWithText(data.toInt(), null)
            "seek_to" -> seekToWithText(data.toInt(), null)
            "toggle_button" -> {
                fun showButton() {
                    if (_primaryButton.value == null) {
                        _primaryButton.update {
                            customButtons.value.getButtons().firstOrNull { it.isFavorite }
                        }
                    }
                }

                when (data) {
                    "show" -> showButton()
                    "hide" -> _primaryButton.update { null }
                    "toggle" -> if (_primaryButton.value == null) showButton() else _primaryButton.update { null }
                }
            }

            "software_keyboard" -> when (data) {
                "show" -> forceShowSoftwareKeyboard()
                "hide" -> forceHideSoftwareKeyboard()
                "toggle" -> if (inputMethodManager.isActive) {
                    forceHideSoftwareKeyboard()
                } else {
                    forceShowSoftwareKeyboard()
                }
            }
        }

        MPVLib.setPropertyString(property, "")
    }

    private operator fun <T> List<T>.component6(): T = get(5)

    private val inputMethodManager = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
    private fun forceShowSoftwareKeyboard() {
        inputMethodManager.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
    }

    private fun forceHideSoftwareKeyboard() {
        inputMethodManager.toggleSoftInput(InputMethodManager.SHOW_IMPLICIT, 0)
    }

    private val doubleTapToSeekDuration = gesturePreferences.skipLengthPreference().get()
    private val preciseSeek = gesturePreferences.playerSmoothSeek().get()
    private val showSeekBar = gesturePreferences.showSeekBar().get()

    private fun seekToWithText(seekValue: Int, text: String?) {
        _isSeekingForwards.value = seekValue > 0
        _doubleTapSeekAmount.value = seekValue - pos.value.toInt()
        _seekText.update { _ -> text }
        seekTo(seekValue, preciseSeek)
        if (showSeekBar) showSeekBar()
    }

    private fun seekByWithText(value: Int, text: String?) {
        _doubleTapSeekAmount.update { if (value < 0 && it < 0 || pos.value + value > duration.value) 0 else it + value }
        _seekText.update { text }
        _isSeekingForwards.value = value > 0
        seekBy(value, preciseSeek)
        if (showSeekBar) showSeekBar()
    }

    fun updateSeekAmount(amount: Int) {
        _doubleTapSeekAmount.update { _ -> amount }
    }

    fun updateSeekText(value: String?) {
        _seekText.update { _ -> value }
    }

    fun leftSeek() {
        if (pos.value > 0) {
            _doubleTapSeekAmount.value -= doubleTapToSeekDuration
        }
        _isSeekingForwards.value = false
        seekBy(-doubleTapToSeekDuration, preciseSeek)
        if (showSeekBar) showSeekBar()
    }

    fun rightSeek() {
        if (pos.value < duration.value) {
            _doubleTapSeekAmount.value += doubleTapToSeekDuration
        }
        _isSeekingForwards.value = true
        seekBy(doubleTapToSeekDuration, preciseSeek)
        if (showSeekBar) showSeekBar()
    }

    /**
     * Reset state when changing episodes
     */
    fun resetState() {
        _pausedState.update { _ -> false }
        // A translated track belongs to the episode it was made for, and a run that is still going is
        // for the episode that just ended: it is stopped here rather than left to finish and attach
        // the old episode's Arabic to the new one.
        translationJob?.cancel()
        _translatedFromLabel.value = null
        _translationState.value = TranslationState.Idle
        _hosterState.update { _ -> emptyList() }
        _hosterList.update { _ -> emptyList() }
        _hosterExpandedList.update { _ -> emptyList() }
        _selectedHosterVideoIndex.update { _ -> Pair(-1, -1) }
        // The video that just finished is not the next episode's, and nothing used to clear it: it
        // held the ended episode until the next one was loaded. The cast queue waits for
        // `currentVideo` to be non-null before it sends an episode to the TV, so that wait was
        // satisfied instantly by the old stream and the TV got the finished episode's address under
        // the new episode's title. The first-load retry reads this field too and saw it as already
        // loaded, so a new episode that failed to resolve was not retried.
        _currentVideo.update { _ -> null }
        // The chapter line and the skip button belong to the episode that just ended. Nothing used
        // to clear them, so the old episode's chapter name stayed on screen until the new list
        // arrived, and on Media3 the skip button could survive into an episode with no skip times.
        _chapters.update { _ -> emptyList() }
        _currentChapter.update { _ -> null }
        _skipIntroText.update { _ -> null }
        // "This episode only" ends with the episode. These were cleared only when a series scope was
        // picked or on one load path that could throw, so a resize or a rotation picked for one
        // episode went on to the next one, and to the one after that.
        clearEpisodeAspect()
        episodeOrientation = null
        // The track sheets belong to the episode that ended: leaving them behind showed the old
        // file's tracks - and, after an engine switch, the other engine's numbering - over a file
        // that has none of them.
        _audioTracks.update { emptyList() }
        _subtitleTracks.update { emptyList() }
        _selectedAudio.update { -1 }
        _selectedSubtitles.update { Pair(-1, -1) }
        subtitlesOffByUser = false
        audioOffByUser = false
        // The tags belong to the episode that ended. Clearing them on every load instead wiped the
        // tag of a subtitle that had already been added for this one - a fast sidecar lost its
        // source, and a quality switch took the tag off every file that came back with it.
        SubtitleSources.clear()
        engineAudioTrackIds = emptyList()
        engineSubtitleTrackIds = emptyList()
        engineTrackSignature = null
        // What he picked by hand belongs to the episode that ended.
        addedTracks.clear()
        mpvAddedTracks.clear()
        autoSkippedChapters.clear()
        restoreTracksPending = false
        restoreSubtitleLabel = null
        restoreAudioLabel = null
        thumbnailTileCache.clear()
        thumbnailFetchJob?.cancel()
        lastThumbnailFetch = 0L
        lastThumbnailTile = null
    }

    fun changeEpisode(previous: Boolean, autoPlay: Boolean = false, toCast: Boolean = true) {
        // While it casts, next moves the TV on and the phone follows the TV. Loading the next
        // episode here instead put a second episode in the local player while the TV kept playing
        // the old one, and the TV was never told about the new one at all. The cast queue asks for
        // the local load explicitly, which is how it builds the address it sends to the TV.
        if (toCast && CastController.isCastingFromPlayer()) {
            if (previous) CastController.previousEpisode() else CastController.nextEpisode()
            return
        }
        // The id is what the player is actually asked to open, and it comes from the live playlist
        // index; the two flags are updated from outside and can lag it. Checking only the flags let
        // a stale one hand -1 to the activity as the episode to open, so both are checked now.
        val episodeId = getAdjacentEpisodeId(previous = previous)
        // The id is the whole answer now. The two flags are worked out from the list's index, which is
        // not the episode order any more, so a list running newest first refused a step that exists.
        if (episodeId <= 0L) {
            activity.showToast(
                activity.stringResource(
                    if (previous) AYMR.strings.no_prev_episode else AYMR.strings.no_next_episode,
                ),
            )
            return
        }

        // Moving to the next episode is leaving this one, and the decision belongs here while the
        // scope is alive: it used to run only as the player closed, so an episode finished by
        // pressing next was never marked watched.
        currentEpisode.value?.let { leaving ->
            leavingPositionMs()?.let { leaving.last_second_seen = it }
            launchLeaving { decideWatchedOnLeave(leaving) }
        }
        activity.changeEpisode(episodeId = episodeId, autoPlay = autoPlay)
    }

    fun handleLeftDoubleTap() {
        when (gesturePreferences.leftDoubleTapGesture().get()) {
            SingleActionGesture.Seek -> {
                leftSeek()
            }
            SingleActionGesture.PlayPause -> {
                pauseUnpause()
            }
            SingleActionGesture.Custom -> {
                if (media3Engine() != null) {
                    leftSeek()
                } else {
                    MPVLib.command(arrayOf("keypress", CustomKeyCodes.DoubleTapLeft.keyCode))
                }
            }
            SingleActionGesture.None -> {}
            SingleActionGesture.Switch -> changeEpisode(true)
        }
    }

    fun handleCenterDoubleTap() {
        when (gesturePreferences.centerDoubleTapGesture().get()) {
            SingleActionGesture.PlayPause -> {
                pauseUnpause()
            }
            SingleActionGesture.Custom -> {
                if (media3Engine() != null) {
                    pauseUnpause()
                } else {
                    MPVLib.command(arrayOf("keypress", CustomKeyCodes.DoubleTapCenter.keyCode))
                }
            }
            SingleActionGesture.Seek -> {}
            SingleActionGesture.None -> {}
            SingleActionGesture.Switch -> {}
        }
    }

    fun handleRightDoubleTap() {
        when (gesturePreferences.rightDoubleTapGesture().get()) {
            SingleActionGesture.Seek -> {
                rightSeek()
            }
            SingleActionGesture.PlayPause -> {
                pauseUnpause()
            }
            SingleActionGesture.Custom -> {
                if (media3Engine() != null) {
                    rightSeek()
                } else {
                    MPVLib.command(arrayOf("keypress", CustomKeyCodes.DoubleTapRight.keyCode))
                }
            }
            SingleActionGesture.None -> {}
            SingleActionGesture.Switch -> changeEpisode(false)
        }
    }

    private companion object {
        /** How far into an episode the next ones are queued, on the phone and on a TV alike. */
        private const val DOWNLOAD_AHEAD_FRACTION = 0.35

        /** How long the engine is given to report its tracks after a file is put back. */
        private const val TRACK_RESTORE_WAIT_MS = 8_000L

        /** How long the cast's episode change waits for the address it sends to the TV. */
        private const val CAST_EPISODE_WAIT_MS = 30_000L

        /**
         * How far the rate a set reports may sit from the one it was asked for and still be that
         * rate: the receiver answers in doubles, the control works in floats.
         */
        private const val CAST_SPEED_EPSILON = 0.01f

        /**
         * How long a speed change waits before it is sent to a cast device. Long enough that a drag
         * on the slider arrives as one command, short enough that a single press does not feel late.
         */
        private const val CAST_SPEED_DEBOUNCE_MS = 250L

        val OPEN_SUBTITLES_LABEL: String
            get() = Injekt.get<Application>().stringResource(AYMR.strings.subtitle_source_opensubtitles)
        val SIDECAR_LABEL: String
            get() = Injekt.get<Application>().stringResource(AYMR.strings.subtitle_source_sidecar_arabic)

        /** How long a seek may take before its loading circle is worth showing. */
        const val SEEK_CIRCLE_DELAY_MS = 300L

        /** How long the bar keeps showing a seek's target before it trusts the engine again. */
        const val PENDING_SEEK_TIMEOUT_MS = 2_000L
    }

    override fun onCleared() {
        // The loopback server was started for this playback and nothing ever stopped it: the socket
        // stayed open on 127.0.0.1 serving the episode's bytes and its segments for the life of the
        // process. It goes with the playback that needed it.
        PartialStreamServer.stop()
        flushWatchedEpisodes()
        val leaving = currentEpisode.value
        if (leaving != null) {
            // The live position first, so the decision below is made from where he actually left
            // it, and all of it in a scope that is still alive when this method returns.
            leavingPositionMs()?.let { position ->
                leaving.last_second_seen = position
                episodePosition = position
            }
            launchLeaving {
                saveEpisodeProgress(leaving)
                saveEpisodeHistory(leaving)
                decideWatchedOnLeave(leaving)
            }
            episodeToDownload?.let {
                downloadManager.addDownloadsToStartOfQueue(listOf(it))
            }
        }
    }

    // ====== OLD ======

    private val eventChannel = Channel<Event>()
    val eventFlow = eventChannel.receiveAsFlow()

    private val incognitoMode: Boolean by lazy { getIncognitoState.await(currentAnime.value?.source) }
    private val downloadAheadAmount = downloadPreferences.autoDownloadWhileWatching().get()

    internal val relativeTime = uiPreferences.relativeTime().get()
    internal val dateFormat = UiPreferences.dateFormat(uiPreferences.dateFormat().get())

    /**
     * The position in the current video. Used to restore from process kill.
     */
    private var episodePosition = savedState.get<Long>("episode_position")
        set(value) {
            savedState["episode_position"] = value
            field = value
        }

    /**
     * The current video's quality index. Used to restore from process kill.
     */
    private var qualityIndex = savedState.get<Pair<Int, Int>>("quality_index") ?: Pair(-1, -1)
        set(value) {
            savedState["quality_index"] = value
            field = value
        }

    /**
     * The episode id of the currently loaded episode. Used to restore from process kill.
     */
    private var episodeId = savedState.get<Long>("episode_id") ?: -1L
        set(value) {
            savedState["episode_id"] = value
            field = value
        }

    private var episodeToDownload: AnimeDownload? = null

    private fun filterEpisodeList(episodes: List<Episode>): List<Episode> {
        val anime = currentAnime.value ?: return episodes
        val selectedEpisode = episodes.find { it.id == episodeId }
            ?: error("Requested episode of id $episodeId not found in episode list")

        val episodesForPlayer = episodes.filterNot {
            anime.unseenFilterRaw == Anime.EPISODE_SHOW_SEEN &&
                !it.seen ||
                anime.unseenFilterRaw == Anime.EPISODE_SHOW_UNSEEN &&
                it.seen ||
                anime.downloadedFilterRaw == Anime.EPISODE_SHOW_DOWNLOADED &&
                !downloadManager.isEpisodeDownloaded(
                    it.name,
                    it.scanlator,
                    anime.title,
                    anime.source,
                ) ||
                anime.downloadedFilterRaw == Anime.EPISODE_SHOW_NOT_DOWNLOADED &&
                downloadManager.isEpisodeDownloaded(
                    it.name,
                    it.scanlator,
                    anime.title,
                    anime.source,
                ) ||
                anime.bookmarkedFilterRaw == Anime.EPISODE_SHOW_BOOKMARKED &&
                !it.bookmark ||
                anime.bookmarkedFilterRaw == Anime.EPISODE_SHOW_NOT_BOOKMARKED &&
                it.bookmark ||
                anime.fillermarkedFilterRaw == Anime.EPISODE_SHOW_FILLERMARKED &&
                !it.fillermark ||
                anime.fillermarkedFilterRaw == Anime.EPISODE_SHOW_NOT_FILLERMARKED &&
                it.fillermark
        }.toMutableList()

        if (episodesForPlayer.all { it.id != episodeId }) {
            episodesForPlayer += listOf(selectedEpisode)
        }

        return episodesForPlayer
    }

    fun getCurrentEpisodeIndex(): Int {
        return currentPlaylist.value.indexOfFirst { currentEpisode.value?.id == it.id }
    }

    /**
     * The episode the right-hand arrow opens, or the left-hand one.
     *
     * «الحلقة التالية» is the next episode number, not the next row of the playlist: the playlist keeps
     * the order the episode list is sorted in, and a list that runs newest first handed the older
     * episode to the arrow that says next. So the numbers decide, and the list's own order answers
     * only when an episode has no number to compare.
     */
    private fun getAdjacentEpisodeId(previous: Boolean): Long {
        val list = currentPlaylist.value
        val index = getCurrentEpisodeIndex()
        if (index !in list.indices) return -1L

        // The playlist carries the database episode, whose number is a float and is negative when the
        // source gave none.
        val current = list[index].episode_number.toDouble()
        if (current >= 0) {
            val candidate = list.withIndex()
                .filter { (i, episode) ->
                    val number = episode.episode_number.toDouble()
                    i != index && if (previous) number < current else number > current
                }
                .minByOrNull { (_, episode) ->
                    val number = episode.episode_number.toDouble()
                    if (previous) current - number else number - current
                }
            return candidate?.value?.id ?: -1L
        }

        val newIndex = if (previous) index - 1 else index + 1
        return list.getOrNull(newIndex)?.id ?: -1L
    }

    /** Whether an arrow has somewhere to go, asked the same way the arrow itself is answered. */
    fun hasAdjacentEpisode(previous: Boolean): Boolean = getAdjacentEpisodeId(previous) > 0L

    fun updateHasNextEpisode(value: Boolean) {
        _hasNextEpisode.update { _ -> value }
    }

    fun updateHasPreviousEpisode(value: Boolean) {
        _hasPreviousEpisode.update { _ -> value }
    }

    fun showEpisodeListDialog() {
        if (currentAnime.value != null) {
            showDialog(Dialogs.EpisodeList)
        }
    }

    /**
     * Called when the activity is saved and not changing configurations. It updates the database
     * to persist the current progress of the active episode.
     */
    fun onSaveInstanceStateNonConfigurationChange() {
        val currentEpisode = currentEpisode.value ?: return
        viewModelScope.launchNonCancellable {
            saveEpisodeProgress(currentEpisode)
        }
    }

    // ====== Initialize anime, episode, hoster, and video list ======

    fun updateIsLoadingHosters(value: Boolean) {
        _isLoadingHosters.update { _ -> value }
    }

    /**
     * Whether this viewModel is initialized with the correct episode.
     */
    private fun needsInit(animeId: Long, episodeId: Long): Boolean {
        return currentAnime.value?.id != animeId || currentEpisode.value?.id != episodeId
    }

    data class InitResult(
        val hosterList: List<Hoster>?,
        val videoIndex: Pair<Int, Int>,
        val position: Long?,
    )

    private var currentHosterList: List<Hoster>? = null

    class ExceptionWithStringResource(
        message: String,
        val stringResource: StringResource,
    ) : Exception(message)

    /**
     * Says which CloudStream provider had nothing, and why.
     *
     * The player shows one sentence for every source without a video, so a plugin that threw and a
     * plugin that answered with no link read the same. The bridge keeps the reason on the source; this
     * is where it reaches him, in Arabic and short, instead of a log he never sees.
     */
    private fun sayBridgeFailure(source: AnimeSource) {
        val bridge = source as? CloudStreamSource ?: return
        val reason = bridge.lastFailureReason ?: return
        val context = Injekt.get<Application>()
        // The bridge says which of the three happened; the sentence is the app's, in Arabic.
        val said = when (reason) {
            CloudStreamFailure.THREW -> AYMR.strings.cloudstream_failure_threw
            CloudStreamFailure.NO_LINK -> AYMR.strings.cloudstream_failure_no_link
            CloudStreamFailure.NO_ANSWER -> AYMR.strings.cloudstream_failure_no_answer
        }
        activity.runOnUiThread {
            context.toast(
                context.stringResource(
                    AYMR.strings.cloudstream_no_video_reason,
                    bridge.name,
                    context.stringResource(said),
                ),
            )
        }
    }

    suspend fun init(
        animeId: Long,
        initialEpisodeId: Long,
        hostList: String,
        hostIndex: Int,
        vidIndex: Int,
    ): Pair<InitResult, Result<Boolean>> {
        val defaultResult = InitResult(currentHosterList, qualityIndex, null)
        if (!needsInit(animeId, initialEpisodeId)) return Pair(defaultResult, Result.success(true))
        // This episode is being opened, so what was resolved for it last time is dropped: a signed
        // address the source handed back then may be dead by now, and the cache would have handed it
        // over instead of asking again. Within this open the cache works as before.
        EpisodeLoader.forgetEpisode(initialEpisodeId)
        return try {
            val anime = getAnime.await(animeId)
            if (anime != null) {
                _currentAnime.update { _ -> anime }
                animeTitle.update { _ -> anime.title }
                sourceManager.isInitialized.first { it }
                episodeId = initialEpisodeId

                checkTrackers(anime)

                updateEpisodeList(initEpisodeList(anime))

                val episode = currentPlaylist.value.first { it.id == episodeId }
                val source = sourceManager.getOrStub(anime.source)

                _currentEpisode.update { _ -> episode }
                _posEpisodeId.update { null }
                _currentSource.update { _ -> source }

                updateEpisode(episode)

                _hasPreviousEpisode.update { _ -> hasAdjacentEpisode(previous = true) }
                _hasNextEpisode.update { _ -> hasAdjacentEpisode(previous = false) }

                // Write to mpv table
                MPVLib.setPropertyString("user-data/current-anime/anime-title", anime.title)
                MPVLib.setPropertyInt("user-data/current-anime/intro-length", getAnimeSkipIntroLength())
                MPVLib.setPropertyString(
                    "user-data/current-anime/category",
                    getAnimeCategories.await(anime.id).joinToString {
                        it.name
                    },
                )

                val currentEp = currentEpisode.value
                    ?: throw ExceptionWithStringResource("No episode loaded", AYMR.strings.no_episode_loaded)
                if (hostList.isNotBlank()) {
                    currentHosterList = hostList.toHosterList().ifEmpty {
                        currentHosterList = null
                        throw ExceptionWithStringResource(
                            "Hoster selected from empty list",
                            AYMR.strings.select_hoster_from_empty_list,
                        )
                    }
                    qualityIndex = Pair(hostIndex, vidIndex)
                } else {
                    EpisodeLoader.getHosters(currentEp.toDomainEpisode()!!, anime, source)
                        .takeIf { it.isNotEmpty() }
                        ?.also { currentHosterList = it }
                        ?: run {
                            currentHosterList = null
                            throw ExceptionWithStringResource("Hoster list is empty", AYMR.strings.no_hosters)
                        }
                }

                val result = InitResult(
                    hosterList = currentHosterList,
                    videoIndex = qualityIndex,
                    position = episodePosition,
                )
                Pair(result, Result.success(true))
            } else {
                // Unlikely but okay
                Pair(defaultResult, Result.success(false))
            }
        } catch (e: Throwable) {
            Pair(defaultResult, Result.failure(e))
        }
    }

    private fun updateEpisode(episode: Episode) {
        mediaTitle.update { _ -> episode.name }
        _isEpisodeOnline.update { _ -> isEpisodeOnline() == true }
        MPVLib.setPropertyDouble("user-data/current-anime/episode-number", episode.episode_number.toDouble())
    }

    private fun initEpisodeList(anime: Anime): List<Episode> {
        val episodes = runBlocking { getEpisodesByAnimeId.await(anime.id) }

        // Ascending, so the episode after the one playing is the next one. `false` is what every
        // branch of getEpisodeSort reads as ascending: the source branch is written the other way
        // round, so `false` there means descending sourceOrder, which is ascending episode order
        // because the source lists its episodes newest first. anime.sortDescending() is not the
        // answer - EPISODE_SORT_DESC is 0, so it is TRUE for the default flags, and the playlist came
        // out newest-first with «next» walking to the older episode.
        val sortDescending = false

        return episodes
            .sortedWith(getEpisodeSort(anime, sortDescending = sortDescending))
            .run {
                if (basePreferences.downloadedOnly().get()) {
                    filterDownloadedEpisodes(anime)
                } else {
                    this
                }
            }
            .map { it.toDbEpisode() }
    }

    private var hasTrackers: Boolean = false
    private val checkTrackers: (Anime) -> Unit = { anime ->
        val tracks = runBlocking { getTracks.await(anime.id) }
        hasTrackers = tracks.isNotEmpty()
    }

    private var getHosterVideoLinksJob: Job? = null

    /**
     * How big each quality is, keyed by the quality's own address. Null means the server did not say,
     * and that quality is shown without a size instead of with a guess.
     */
    private val _videoSizes = MutableStateFlow<Map<String, Long?>>(emptyMap())
    val videoSizes = _videoSizes.asStateFlow()

    /**
     * Asks a server how big each of its qualities is, all of them at once and without holding
     * anything up: the sheet opens at once and each size appears when its own answer arrives. A
     * quality that cannot be measured is left as it was, so a slow or silent server costs nothing.
     */
    private fun resolveVideoSizes(source: AnimeSource, videos: List<Video>) {
        // The switch gated only the display: with it off, the player still asked every server about
        // every quality of every episode, one HEAD request each, every time an episode was opened.
        if (!Injekt.get<FeaturePreferences>().sizes().get()) return
        val missing = videos.filterNot { _videoSizes.value.containsKey(it.videoUrl) }
        if (missing.isEmpty()) return
        viewModelScope.launchIO {
            missing.forEach { video ->
                launch {
                    val size = VideoSizeResolver.resolve(source, video)
                    _videoSizes.update { it + (video.videoUrl to size) }
                }
            }
        }
    }

    fun cancelHosterVideoLinksJob() {
        getHosterVideoLinksJob?.cancel()
    }

    /**
     * Set the video list for hosters.
     */
    fun loadHosters(source: AnimeSource, hosterList: List<Hoster>, hosterIndex: Int, videoIndex: Int) {
        val hasPickedVideo = AtomicBoolean(false)

        _hosterList.update { _ -> hosterList }
        _hosterExpandedList.update { _ ->
            List(hosterList.size) { true }
        }

        getHosterVideoLinksJob?.cancel()
        getHosterVideoLinksJob = viewModelScope.launchIO {
            _hosterState.update { _ ->
                hosterList.map { hoster ->
                    if (hoster.lazy) {
                        HosterState.Idle(hoster.hosterName)
                    } else if (hoster.videoList == null) {
                        HosterState.Loading(hoster.hosterName)
                    } else {
                        val videoList = hoster.videoList!!
                        HosterState.Ready(
                            hoster.hosterName,
                            videoList,
                            List(videoList.size) { Video.State.QUEUE },
                        )
                    }
                }
            }

            try {
                coroutineScope {
                    hosterList.mapIndexed { hosterIdx, hoster ->
                        async {
                            val hosterState = EpisodeLoader.loadHosterVideos(
                                source,
                                hoster,
                                currentEpisode.value?.id ?: -1L,
                            )

                            _hosterState.updateAt(hosterIdx, hosterState)

                            if (hosterState is HosterState.Ready) {
                                // Every quality, each with its own size: one number for the whole
                                // server said only what its best quality was.
                                resolveVideoSizes(source, hosterState.videoList)
                            }

                            if (hosterState is HosterState.Ready) {
                                if (hosterIdx == hosterIndex) {
                                    hosterState.videoList.getOrNull(videoIndex)?.let {
                                        hasPickedVideo.set(true)
                                        val success = loadVideo(source, it, hosterIndex, videoIndex)
                                        if (!success) {
                                            hasPickedVideo.set(false)
                                        }
                                    }
                                }

                                // A video the extension marks preferred no longer starts on its
                                // own. Doing that meant whichever server answered first won, so a
                                // server or a quality he had hidden still played. His order decides
                                // below, once every server has answered.
                            }
                        }
                    }.awaitAll()

                    if (hasPickedVideo.compareAndSet(false, true)) {
                        if (selectedHosterVideoIndex.value == Pair(-1, -1)) {
                            val picked = pickInSavedOrder(source)
                            if (picked == null) {
                                sayBridgeFailure(source)
                                throw ExceptionWithStringResource(
                                    "No available videos",
                                    AYMR.strings.no_available_videos,
                                )
                            }
                            val (hosterIdx, videoIdx) = picked
                            if (hosterIdx == -1) {
                                sayBridgeFailure(source)
                                throw ExceptionWithStringResource(
                                    "No available videos",
                                    AYMR.strings.no_available_videos,
                                )
                            }

                            val video = (hosterState.value[hosterIdx] as HosterState.Ready).videoList[videoIdx]

                            loadVideo(source, video, hosterIdx, videoIdx)
                        }
                    }
                }
            } catch (e: CancellationException) {
                _hosterState.update { _ ->
                    hosterList.map { HosterState.Idle(it.hosterName) }
                }

                throw e
            } catch (e: Throwable) {
                // Nothing on this list could be played. The loading circle has to be cleared here or
                // it never is: no video was selected, so nothing further down the path clears it and
                // the player keeps spinning over a black screen.
                logcat(LogPriority.ERROR, e) { "Could not load the videos of this episode" }
                _selectedHosterVideoIndex.update { _ -> Pair(-1, -1) }
                updateIsLoadingEpisode(false)
                // And say why, instead of leaving a black player with nothing written on it.
                when (e) {
                    is ExceptionWithStringResource ->
                        withUIContext { Injekt.get<Application>().toast(e.stringResource) }
                    // A download that is gone is not an extension that has no servers: the episode
                    // row says «مفيش سيرفرات» for that, and it blames the wrong thing.
                    is EpisodeLoader.DownloadedFileMissing -> withUIContext {
                        Injekt.get<Application>().toast(AYMR.strings.download_file_missing)
                    }
                    else -> Unit
                }
            }
        }
    }

    /**
     * The server and quality to start, in the order he arranged them, with everything he hid skipped.
     *
     * The player used to fall back to a heuristic over the source's own order, which is why a
     * rearrangement he made only changed how the list looked and never what played.
     */
    private fun pickInSavedOrder(source: AnimeSource?): Pair<Int, Int>? {
        val anime = currentAnime.value
        val rules = playerPreferences.visibilityRules().get()
        val animeId = anime?.id
        val sourceId = source?.id ?: anime?.source
        val network = OrderNetwork.key(Injekt.get<Application>(), playerPreferences)
        val states = _hosterState.value
        return Visibility.pick(
            hosterNames = _hosterList.value.map { it.hosterName },
            videosOf = states.map { state ->
                (state as? HosterState.Ready)?.videoList?.map { VideoRowLabel.key(it) }
            },
            readyFlags = states.map { it is HosterState.Ready },
            skip = failedPairs(states),
            serverOrder = playerPreferences.serverOrderInForce(network, sourceId),
            qualityOrder = playerPreferences.qualityOrderInForce(network, sourceId),
            hiddenServers = Visibility.hiddenNames(rules, Visibility.SERVERS, animeId, sourceId),
            hiddenQualities = Visibility.hiddenNames(rules, Visibility.QUALITIES, animeId, sourceId),
        )
    }

    /** Every quality that already failed for this episode, so a retry does not pick it again. */
    private fun failedPairs(states: List<HosterState>): Set<Pair<Int, Int>> {
        val failed = mutableSetOf<Pair<Int, Int>>()
        states.forEachIndexed { hosterIdx, state ->
            val ready = state as? HosterState.Ready ?: return@forEachIndexed
            ready.videoState.forEachIndexed { videoIdx, videoState ->
                if (videoState == Video.State.ERROR) failed.add(hosterIdx to videoIdx)
            }
        }
        return failed
    }

    /**
     * An Arabic subtitle for the episode that just started, when it has none of its own.
     *
     * He watches in Arabic, so it is fetched without asking: the series' name and the episode number
     * are matched against OpenSubtitles, Arabic only, and the file is kept so the same episode never
     * fetches twice. No key or no match leaves the episode exactly as it was.
     */

    /**
     * The subtitle that was saved beside a downloaded episode, when there is one.
     *
     * A downloaded episode can be on SAF storage, where its link is a content:// URI and a [File]
     * built from it is a path that does not exist: the sidecar was never found there, so
     * OpenSubtitles was asked again on every play and offline there was no subtitle at all. The
     * document is asked for its folder instead, and the subtitle is copied out of it once, because
     * both engines are handed a path and mpv cannot open a content:// link.
     */
    private fun sidecarSubtitle(videoUrl: String): File? {
        val uri = Uri.parse(videoUrl)
        val path = uri.takeIf { it.scheme.isNullOrEmpty() || it.scheme == "file" }?.path
        if (path != null) {
            val file = File(path)
            val parent = file.parentFile ?: return null
            val name = file.nameWithoutExtension
            return parent.listFiles()
                ?.firstOrNull { it.name == "$name.ar.srt" && it.length() > 0L }
        }
        val context = Injekt.get<Application>()
        val document = UniFile.fromUri(context, uri) ?: return null
        val name = document.name?.substringBeforeLast('.') ?: return null
        val sidecar = document.parentFile
            ?.listFiles()
            ?.firstOrNull { it.name == "$name.ar.srt" && (it.length() ?: 0L) > 0L }
            ?: return null
        val target = File(context.cacheDir, "sidecar.ar.srt")
        val copied = runCatching {
            sidecar.openInputStream()?.use { input -> target.outputStream().use { input.copyTo(it) } }
        }.isSuccess
        return target.takeIf { copied && it.length() > 0L }
    }

    /** Puts a subtitle file on whichever engine is playing, and tells a cast about it. */

    /**
     * Translates the subtitle that is selected into Arabic and attaches the result as a real track.
     *
     * The source has to be something the player holds as a file: a sidecar, a file he picked, one
     * that was fetched, or a URL that is downloaded first. A track inside the video file is out - it
     * cannot be read without unpacking the container - and the sheet says so rather than offering a
     * button that does nothing.
     *
     * Pressing it again while it runs stops it: a download that is going to take a while on a slow
     * connection must be something he can walk away from.
     */
    fun translateSubtitles() {
        if (translationJob?.isActive == true) {
            translationJob?.cancel()
            _translationState.value = TranslationState.Idle
            return
        }
        val selected = _selectedSubtitles.value.first
        // The «Off» row is not a track to translate: it is what «nothing selected» reads as, and
        // counted here it fell through to the line about a subtitle inside the video file.
        val track = subtitleTracks.value.firstOrNull { it.id >= 0 && it.id == selected }
        // Nothing selected is not the same thing as a track inside the video file: the first has
        // nothing to translate yet, and the line about a track in the file explains the wrong thing.
        if (track == null) {
            _translationState.value = TranslationState.Idle
            return
        }
        val source = addedTracks.firstOrNull { !it.isAudio && it.label == track.name }
        val videoUrl = currentVideo.value?.videoUrl
        if (source == null || videoUrl == null) {
            _translationState.value = TranslationState.Embedded
            return
        }
        val token = itemLoadToken
        translationJob = viewModelScope.launchIO {
            val file = translationSource(source)
            if (file == null) {
                _translationState.value = TranslationState.Failed(SubtitleTranslation.Reason.Failed)
                return@launchIO
            }
            // Said only once the subtitle file itself is in hand: it used to name the model download
            // while the track behind a URL was still being fetched.
            _translationState.value = TranslationState.Downloading
            val translated = SubtitleTranslation.file(
                preferences = Injekt.get<SubtitlePreferences>(),
                videoUrl = videoUrl,
                sourceTrackKey = source.label,
                // The episode the translation is for: the same series' other episodes share an
                // address without its query, and a key without the episode handed one episode's
                // translation to another.
                episodeId = currentEpisode.value?.id ?: -1L,
                sourceFile = file,
                onState = { state ->
                    _translationState.value = when (state) {
                        is SubtitleTranslation.ModelState.Failed -> TranslationState.Failed(state.reason)
                        is SubtitleTranslation.ModelState.Downloading -> TranslationState.Downloading
                        else -> _translationState.value
                    }
                },
                onProgress = { done, total -> _translationState.value = TranslationState.Working(done, total) },
            )
            if (translated == null) {
                if (_translationState.value !is TranslationState.Failed) {
                    _translationState.value = TranslationState.Failed(SubtitleTranslation.Reason.Failed)
                }
                return@launchIO
            }
            // The episode it was made for, not the one playing now: a translation outlives the load it
            // started under, and attaching it here put one episode's Arabic on the next.
            if (token != itemLoadToken) {
                // The load moved on and this run is discarded. The state goes with it: leaving it as
                // it was kept the sheet saying «translating» for good after a quality or server switch.
                _translationState.value = TranslationState.Idle
                return@launchIO
            }
            // The job can be cancelled between the last cue and this line; ensureActive makes that
            // cancellation land here rather than after the file is attached.
            ensureActive()
            // The label names the track it came from, so a second translation in the same episode is
            // its own track instead of deduping onto the first and never playing.
            addSubtitleFile(translated, SubtitleSources.machineLabel(source.label), SubtitleSources.MACHINE)
            // Marked only once the track is really there: a failed run leaves the action in place, and
            // a label written before the attach would hide the row with no track behind it.
            _translatedFromLabel.value = source.label
            _translationState.value = TranslationState.Idle
        }
    }

    /**
     * The file to translate: the one the player was handed, or the one behind a URL.
     *
     * A URL is fetched once into the cache and translated from there, because the translator reads a
     * file's cues and an address is not a file. Nothing is fetched for a track that is already local.
     */
    private suspend fun translationSource(track: AddedTrack): File? = withContext(Dispatchers.IO) {
        if (!track.uri.startsWith("http")) {
            return@withContext track.uri.removePrefix("file://").let { File(Uri.parse(it).path ?: it) }
        }
        val target = File(activity.cacheDir, "translate-" + track.uri.hashCode() + ".sub")
        if (target.length() > 0L) return@withContext target
        runCatching {
            val request = Request.Builder().url(track.uri).build()
            Injekt.get<NetworkHelper>().client.newCall(request).execute().use { response ->
                val body = response.body ?: return@use null
                if (!response.isSuccessful) return@use null
                // The same rule as the translated file: written beside the target and moved onto it,
                // so a download that stopped half way is not read next time as the whole track.
                val partial = File(target.absolutePath + ".part")
                partial.outputStream().use { out -> body.byteStream().copyTo(out) }
                // A 403, a throttle page or a JSON error is not a track: kept, it was read as the
                // source on every later press and the sheet said «failed» until the cache was
                // cleared, with nothing asking the address again.
                if (!SubtitleText.looksLikeTrack(runCatching { partial.readBytes() }.getOrDefault(ByteArray(0)))) {
                    partial.delete()
                    return@use null
                }
                if (!partial.renameTo(target)) {
                    partial.delete()
                    return@use null
                }
                target
            }
        }.getOrNull()
    }

    private fun addSubtitleFile(file: File, label: String, source: String) {
        SubtitleSources.note(label, source)
        val uri = Uri.fromFile(file).toString()
        // Recorded like a file he picked: the cast reads its path from here, and an engine switch
        // puts it back. It was only handed to the engine, so both looked for it and found nothing -
        // a cast of an episode carrying the Arabic sidecar sent an embedded index that cannot exist,
        // and switching engines mid-episode dropped the subtitle for good.
        if (addedTracks.none { !it.isAudio && it.label == label }) {
            addedTracks.add(AddedTrack(uri, label, SubtitleMime.of(file.name), isAudio = false))
        }
        // Through the one place that adds and records: issuing sub-add here as well left the guard
        // empty, so the item's own restore added the same file a second time and every quality or
        // server switch added it again - and a duplicated name made the restore-by-name give up, so
        // the subtitle he had selected was not put back after an engine switch.
        applySubtitle(Uri.fromFile(file), label, SubtitleMime.of(file.name), file.absolutePath)
        // The same rule as a picked file: what arrived is what is drawn - unless he has turned
        // subtitles off for this item. Then the file is still added above and still recorded, so a
        // restore has it and he can pick it from the sheet, but it is not selected and «off» stands.
        // The auto-fetched Arabic subtitle lands on every load, so it used to draw itself back after
        // he turned subtitles off.
        if (!subtitlesOffByUser) {
            selectAddedSubtitle(label)
        }
        CastSubtitleSource.current = CastSubtitle(
            videoUrl = currentVideo.value?.videoUrl.orEmpty(),
            filePath = file.absolutePath,
            fontSize = castSubtitleFontSize(),
        )
    }

    private fun fetchArabicSubtitle(video: Video, loadToken: Int) {
        val preferences = Injekt.get<SubtitlePreferences>()
        if (!preferences.autoArabicSubtitles().get()) return
        if (preferences.openSubtitlesApiKey().get().isBlank()) return
        val anime = currentAnime.value ?: return
        val episode = currentEpisode.value ?: return
        viewModelScope.launchIO {
            // A downloaded episode carries its subtitle next to it, so nothing is fetched for it.
            val sidecar = sidecarSubtitle(video.videoUrl)
            if (sidecar != null) {
                // Attached only to the item it was found for: the fetch outlives the item when he
                // changes episode while it runs, and the result used to land on whatever was
                // playing by then - one episode's Arabic sidecar attached to the next.
                if (loadToken == itemLoadToken) {
                    addSubtitleFile(sidecar, SIDECAR_LABEL, SubtitleSources.SIDECAR)
                }
                return@launchIO
            }
            val file = ArabicSubtitles.fetch(
                context = Injekt.get<Application>(),
                preferences = preferences,
                seriesName = anime.title,
                // The season the series is filed under, which is what the catalogue knows it by.
                // It used to be null, so a multi-season series could be given another season's
                // episode of the same number; the episode-number guard narrowed that, this closes
                // it where the season is known. Zero means the source never said.
                season = anime.seasonNumber.takeIf { it > 0 }?.toInt(),
                episode = episode.episode_number.toInt(),
                videoUrl = video.videoUrl,
                // The id is what keeps one episode's subtitle off another: an episode the database
                // has not given an id yet is its own key, never a shared one.
                episodeId = episode.id ?: -1L,
            ) ?: return@launchIO
            if (loadToken == itemLoadToken) {
                addSubtitleFile(file, OPEN_SUBTITLES_LABEL, SubtitleSources.OPEN_SUBTITLES)
            }
        }
    }

    private suspend fun loadVideo(source: AnimeSource?, video: Video, hosterIndex: Int, videoIndex: Int): Boolean {
        val selectedHosterState = (_hosterState.value[hosterIndex] as? HosterState.Ready) ?: return false
        updateIsLoadingEpisode(true)

        val oldSelectedIndex = _selectedHosterVideoIndex.value
        _selectedHosterVideoIndex.update { _ -> Pair(hosterIndex, videoIndex) }

        _hosterState.updateAt(
            hosterIndex,
            selectedHosterState.getChangedAt(videoIndex, video, Video.State.LOAD_VIDEO),
        )

        // Pause until everything has loaded
        updatePausedState()
        pause()

        val resolvedVideo = if (selectedHosterState.videoState[videoIndex] != Video.State.READY) {
            HosterLoader.getResolvedVideo(source, video)
        } else {
            video
        }

        if (resolvedVideo == null || resolvedVideo.videoUrl.isEmpty()) {
            if (currentVideo.value == null) {
                _hosterState.updateAt(
                    hosterIndex,
                    selectedHosterState.getChangedAt(videoIndex, video, Video.State.ERROR),
                )

                // The retry reads the same order the first pick did, so a video that fails cannot
                // land him on a server he hid or a quality he demoted. The video that just failed
                // is marked ERROR by now, and the pick skips those.
                val picked = pickInSavedOrder(source)
                if (picked == null) {
                    if (_hosterState.value.any { it is HosterState.Loading }) {
                        _selectedHosterVideoIndex.update { _ -> Pair(-1, -1) }
                        // No video was found, so nothing is loading any more. Leaving the flag on is
                        // what used to pin the loading circle and block the position save.
                        updateIsLoadingEpisode(false)
                        return false
                    } else {
                        updateIsLoadingEpisode(false)
                        throw ExceptionWithStringResource("No available videos", AYMR.strings.no_available_videos)
                    }
                }

                val (newHosterIdx, newVideoIdx) = picked
                val newVideo = (hosterState.value[newHosterIdx] as HosterState.Ready).videoList[newVideoIdx]

                return loadVideo(source, newVideo, newHosterIdx, newVideoIdx)
            } else {
                _selectedHosterVideoIndex.update { _ -> oldSelectedIndex }
                _hosterState.updateAt(
                    hosterIndex,
                    selectedHosterState.getChangedAt(videoIndex, video, Video.State.ERROR),
                )
                updateIsLoadingEpisode(false)
                return false
            }
        }

        _hosterState.updateAt(
            hosterIndex,
            selectedHosterState.getChangedAt(videoIndex, resolvedVideo, Video.State.READY),
        )

        // An episode that is being downloaded is played from the part already on the phone, and
        // follows the download as it grows. Anything that cannot be served - not enough of it here,
        // the switch off, an index that is not there yet - leaves the stream exactly as it was.
        // mpv reads a file's length once and stops there, so a download that grows underneath it -
        // or pauses, or finishes - stops the picture with no way back to the stream. Until that is
        // supported there, mpv opens the origin and only Media3 is offered the partial.
        val partialUrl = if (_engineType.value != PlayerEngineType.MEDIA3) {
            null
        } else {
            currentEpisode.value?.id?.let { episodeId ->
                val app = Injekt.get<Application>()
                // The title is part of the download's own fingerprint, so the partial is only offered
                // when the bytes here really are this video - not another quality or source.
                PartialStreamServer.urlFor(app, episodeId, resolvedVideo.videoUrl, resolvedVideo.videoTitle)
                    // An HLS download has no file to stream, so it is served as a playlist instead:
                    // the segments that are here from the phone, the rest from the source.
                    ?: HybridHls.urlFor(
                        app,
                        episodeId,
                        resolvedVideo.videoUrl,
                        resolvedVideo.headers,
                        resolvedVideo.videoTitle,
                    )
            }
        }
        val playable = if (partialUrl != null) resolvedVideo.copy(videoUrl = partialUrl) else resolvedVideo

        // He asked to know which of the two he is watching, and only while it matters: an episode
        // that is not being downloaded says nothing at all.
        val downloading = currentEpisode.value?.id?.let {
            downloadManager.getQueuedDownloadOrNull(it) != null
        } == true
        if (downloading) {
            val message = if (partialUrl != null) {
                AYMR.strings.player_playing_from_download
            } else {
                AYMR.strings.player_playing_online
            }
            withUIContext { Injekt.get<Application>().toast(message) }
        }

        _currentVideo.update { _ -> playable }

        qualityIndex = Pair(hosterIndex, videoIndex)

        viewModelScope.launchIO {
            loadThumbnails(resolvedVideo, source)
        }

        // The playable copy, not the resolved one: when the episode is being downloaded this is
        // the address of the part already on the phone, which is what the toast above promises and
        // what the engine-switch path already re-opens through `currentVideo`. Handing the player
        // the resolved address instead meant the partial-stream path never ran at all.
        // A new item, so the files of this episode have to be put back on it once it is ready.
        // Applied from here they would arrive before the item and be cleared by it: setVideo only
        // launches its coroutine, which is why a quality switch dropped what an engine switch kept.
        // Bumped before the subtitle fetch, so the fetch can tell whether the item it was asked for
        // is still the one playing when it answers.
        itemLoadToken++
        val loadToken = itemLoadToken
        // The pick is owed again from this moment, not from the track list: mpv's aid and sid
        // observers fire while the file is loading, and what they report is the engine's own pick,
        // not his. Ungated, a quality or server switch wrote mpv's re-pick into the record as his
        // choice - and the branch that should have put his track back then saw the engine's pick
        // «still there» and re-asserted nothing.
        subtitlePickPending = true
        audioPickPending = true
        // Asked for before the player is handed the video, not after: a subtitle already on disk is
        // then waiting when the item opens and is attached with it, instead of being added to a
        // playing player and rebuilding it for a re-buffer a second into the episode. It is told
        // which item it is for, because it outlives it when he changes episode while it runs.
        fetchArabicSubtitle(playable, loadToken)
        // The episode that was just opened starts at its own second, named here rather than left to
        // the player to work out from the position it is showing: that position is stamped with the
        // current episode id on every engine emission, so the first one after a load made the old
        // episode's minute look like this episode's.
        val startAt = pendingStartPositionMs
        pendingStartPositionMs = null
        activity.setVideo(playable, startAt)
        // Recorded here, at the line that hands the video to the player, and nowhere earlier: a
        // video that was resolved and then failed never reaches this line, so the download row can
        // never learn a quality that did not play. Names rather than indices, because the indices
        // move the moment he rearranges his order.
        currentAnime.value?.id?.let { id ->
            val hoster = _hosterState.value.getOrNull(hosterIndex)?.name.orEmpty()
            if (hoster.isNotBlank() && video.videoTitle.isNotBlank()) {
                playerPreferences.lastPlayedVideo(id).set("$hoster\u001F${video.videoTitle}")
            }
        }
        // The link is resolved and the player has it. Clearing this here is what makes the rest of
        // the player work on Media3: libmpv's own events (track-list, file-loaded) were the only
        // thing that ever cleared it, and they never fire when Media3 is the engine, so the flag
        // stayed true for the whole session. Everything that asks "is the episode still loading"
        // then answered yes forever, and the first of those is the position report below the
        // player's controls: nothing was ever saved, so every episode opened at 0.
        updateIsLoadingEpisode(false)
        return true
    }

    /**
     * The name of the server the playing video came from. It is part of the buffer's key, so the
     * same episode from the same server is found again however its link was signed.
     */
    val currentHosterName: String
        get() {
            val index = selectedHosterVideoIndex.value.first
            return _hosterState.value.getOrNull(index)?.name.orEmpty()
        }

    fun updateVideo(video: Video) {
        // The address the item had before this update, which is the address its subtitle record was
        // written with.
        val previousUrl = currentVideo.value?.videoUrl
        _currentVideo.update { _ -> video }
        // Re-pointed at the address the player really has, not rebuilt from the selection: a source
        // that serves through this app's own server rewrites the address after the subtitle was
        // written down, and the cast matches a subtitle to its item by exact address. Rebuilding
        // read `_selectedSubtitles`, which for a subtitle the player added is usually still -1, so a
        // good record was replaced with «no subtitle».
        // Only the record of the item being updated is re-pointed: rewriting whichever record was
        // there relabelled the previous episode's subtitle to this address, and a cast of the new
        // item then burned the old file.
        val existing = CastSubtitleSource.current
        if (existing != null && existing.hasSomething && existing.videoUrl == previousUrl) {
            CastSubtitleSource.current = existing.copy(videoUrl = video.videoUrl)
        } else {
            publishCastSubtitle()
        }
    }

    fun onVideoClicked(hosterIndex: Int, videoIndex: Int) {
        val hosterState = _hosterState.value[hosterIndex] as? HosterState.Ready
        val video = hosterState?.videoList
            ?.getOrNull(videoIndex)
            ?: return // Shouldn't happen, but just in case™

        val videoState = hosterState.videoState
            .getOrNull(videoIndex)
            ?: return

        if (videoState == Video.State.ERROR) {
            return
        }

        // A server or a quality he hid is still drawn in the sheet, with its eye button, so he can
        // unhide it; but tapping it does not play it. Hidden means not this one, and the order he
        // set says so everywhere else already.
        if (isHiddenSelection(hosterIndex, videoIndex)) {
            // A toast is shown on the UI context, which is suspend work: it is started from the
            // scope rather than called straight out of this function.
            viewModelScope.launchIO {
                withUIContext { Injekt.get<Application>().toast(AYMR.strings.hidden_video_refused) }
            }
            return
        }

        viewModelScope.launchIO {
            // A load that throws used to take the process down: this coroutine has no handler, and
            // «no available videos» is something that happens - a source whose links all expired -
            // not a crash. He is told what the other path tells him, and the player stays up.
            val success = runCatching { loadVideo(currentSource.value, video, hosterIndex, videoIndex) }
                .getOrElse { error ->
                    if (error is CancellationException) throw error
                    logcat(LogPriority.ERROR, error) { "player: could not load the picked video" }
                    val message = if (error is ExceptionWithStringResource) {
                        error.stringResource
                    } else {
                        AYMR.strings.no_available_videos
                    }
                    withUIContext { Injekt.get<Application>().toast(message) }
                    false
                }
            if (success) {
                if (sheetShown.value == Sheets.QualityTracks) {
                    dismissSheet()
                }
            } else {
                updateIsLoadingEpisode(false)
            }
        }
    }

    /** Whether the server or the quality at these indices is one he hid for this series. */
    private fun isHiddenSelection(hosterIndex: Int, videoIndex: Int): Boolean {
        val anime = currentAnime.value ?: return false
        val sourceId = currentSource.value?.id ?: anime.source
        val serverName = hosterList.value.getOrNull(hosterIndex)?.hosterName ?: return false
        // The same name the eye writes its rule under: an untitled quality is stored as its quality
        // or its address, so reading the raw title here found nothing and a row whose eye was closed
        // played anyway.
        val videoTitle = (hosterState.value.getOrNull(hosterIndex) as? HosterState.Ready)
            ?.videoList?.getOrNull(videoIndex)?.let { VideoRowLabel.key(it) } ?: return false
        val rules = playerPreferences.visibilityRules().get()
        return serverName in Visibility.hiddenNames(rules, Visibility.SERVERS, anime.id, sourceId) ||
            videoTitle in Visibility.hiddenNames(rules, Visibility.QUALITIES, anime.id, sourceId)
    }

    fun onHosterClicked(index: Int) {
        when (hosterState.value[index]) {
            is HosterState.Ready -> {
                _hosterExpandedList.updateAt(index, !_hosterExpandedList.value[index])
            }
            is HosterState.Idle -> {
                val hosterName = hosterList.value[index].hosterName
                _hosterState.updateAt(index, HosterState.Loading(hosterName))

                viewModelScope.launchIO {
                    val source = currentSource.value!!
                    val hosterState = EpisodeLoader.loadHosterVideos(
                        source = source,
                        hoster = hosterList.value[index],
                        episodeId = currentEpisode.value?.id ?: -1L,
                        force = true,
                    )
                    _hosterState.updateAt(index, hosterState)
                    // A server that was only loaded now gets its sizes now, one per quality.
                    if (hosterState is HosterState.Ready) {
                        resolveVideoSizes(source, hosterState.videoList)
                    }
                }
            }
            is HosterState.Loading, is HosterState.Error -> {}
        }
    }

    suspend fun loadThumbnails(video: Video, source: AnimeSource?) {
        if (source is AnimeHttpSource) {
            try {
                val thumbInfo = source.getVideoThumbnails(video)
                if (thumbInfo != null) {
                    thumbnailInfo.update { _ ->
                        ThumbnailInfo(
                            tileInfo = thumbInfo.tileInfo.sortedBy { it.timeMs },
                            imageTileUrls = thumbInfo.imageTileUrls,
                        )
                    }

                    // Preload first 2 tilemaps
                    thumbInfo.imageTileUrls.take(2).forEachIndexed { index, tileUrl ->
                        val bitmap = source.getImageTile(tileUrl)
                        if (bitmap != null) {
                            thumbnailTileCache[index] = bitmap
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logcat(LogPriority.ERROR, e) { "Failed to fetch thumbnails" }
            }
        }
    }

    private fun <T> MutableStateFlow<List<T>>.updateAt(index: Int, newValue: T) {
        this.update { values ->
            // A load that lands after the list has been replaced by another episode's is dropped:
            // writing past its end threw, and the player lost the whole list with it.
            if (index !in values.indices) return@update values
            values.toMutableList().apply {
                this[index] = newValue
            }
        }
    }

    data class EpisodeLoadResult(
        val hosterList: List<Hoster>?,
        val episodeTitle: String,
        val source: AnimeSource,
    )

    suspend fun loadEpisode(episodeId: Long?): EpisodeLoadResult? {
        val anime = currentAnime.value ?: return null
        val source = sourceManager.getOrStub(anime.source)

        val chosenEpisode = currentPlaylist.value.firstOrNull { ep -> ep.id == episodeId } ?: return null

        _currentEpisode.update { _ -> chosenEpisode }
        // Every episode starts from its own saved position, and from the beginning when it has none.
        // This field is the player's live position and the next episode inherited it: pressing next
        // at minute 20 loaded the new episode and then started it at minute 20 as well, instead of at
        // its own second. The rule is the one the phone, the cast and the external players share.
        episodePosition = EpisodeResume.positionMs(
            chosenEpisode.last_second_seen,
            chosenEpisode.total_seconds,
            playerPreferences.preserveWatchingPosition().get(),
        )
        _posEpisodeId.update { null }
        // What the player is told to start at, before anything else can speak for this episode.
        pendingStartPositionMs = episodePosition
        updateEpisode(chosenEpisode)

        return withIOContext {
            try {
                val currentEpisode =
                    currentEpisode.value
                        ?: throw ExceptionWithStringResource("No episode loaded", AYMR.strings.no_episode_loaded)
                currentHosterList = EpisodeLoader.getHosters(
                    currentEpisode.toDomainEpisode()!!,
                    anime,
                    source,
                )

                // The lists offer a hide for this series, this extension or everything, so the
                // series and the extension are written down where every list can read them.
                VisibilityScope.animeId = anime.id
                VisibilityScope.sourceId = source.id
                this@PlayerViewModel.episodeId = currentEpisode.id!!
                // A choice made for one episode ends with it.
                clearEpisodeAspect()
                episodeOrientation = null
                completedEpisodeId.set(null)
                // The crossing belongs to the load it happened in, like the completion latch above it.
                // It was never cleared, so a second load of the same episode inside one player session
                // still read as a crossing: twenty seconds of a rewatch and leaving ran the whole end
                // of episode work again - the tracker pushed a second time and the file he was watching
                // again went in the delete queue.
                crossedMarkEpisodeId = null
            } catch (e: Exception) {
                // A load that was cancelled is not a load that failed: reporting it as one put an
                // error in the log for every episode the player moved away from.
                if (e is CancellationException) throw e
                logcat(LogPriority.ERROR, e) { e.message ?: "Error getting links" }
            }

            EpisodeLoadResult(
                hosterList = currentHosterList,
                episodeTitle = anime.title + " - " + chosenEpisode.name,
                source = source,
            )
        }
    }

    /**
     * Called every time a second is reached in the player. Used to mark the flag of episode being
     * seen, update tracking services, enqueue downloaded episode deletion and download next episode.
     */
    private fun onSecondReached(position: Int, duration: Int) {
        if (isLoadingEpisode.value) return
        val currentEp = currentEpisode.value ?: return
        if (episodeId == -1L) return

        val seconds = position * 1000L
        val totalSeconds = duration * 1000L
        // Save last second seen and mark as seen if needed
        currentEp.last_second_seen = seconds
        // A length the engine never reported is not written over one it did report, and the position
        // is written either way: a stream of unknown length used to be dropped here whole, so it was
        // never saved at all and the row could not show it.
        if (totalSeconds > 0L) currentEp.total_seconds = totalSeconds

        episodePosition = seconds

        saveWatchingProgress(currentEp)

        // Without a length there is no end to have reached.
        if (totalSeconds <= 0L) return
        // Reaching the mark is the end of the episode, here, at the moment it happens. The decision
        // used to be deferred to leaving the player on his own earlier instruction, and he has
        // overruled it from the phone. Carrying the work on the leave was wrong twice over: a crossing
        // followed by a rewind was never marked watched at all, and an app killed instead of left
        // lost the tracker push, the duplicate mark and the deletion queues with it.
        //
        // Only an episode that was not watched can cross: a rewatch of one already marked seen is not
        // a crossing, so the delete-after-watching rule is never handed the file of an episode he is
        // watching again. The file of a real crossing is queued, not deleted - the queue lives on disk
        // and is drained as he leaves or at the next start, so nothing removes the file under the
        // picture.
        val crossed = !currentEp.seen && reachedEnd(seconds, totalSeconds, watchedFraction())
        if (crossed) {
            crossedMarkEpisodeId = currentEp.id
            currentEp.seen = true
        }
        afterTheSecond(seconds, totalSeconds, completed = crossed)
    }

    /**
     * What a second of playback starts, whoever is playing it: the local engine, or a TV that is
     * casting. The end-of-episode work and the download ahead are here and nowhere else, so a third
     * way of playing cannot miss them.
     *
     * [completed] is decided by the caller, because "the episode is over" means different things:
     * on the phone his watched threshold is enough, since the local copy is the one being watched,
     * while a cast keeps playing to the end and only its own end counts. Deleting the file a
     * downloaded episode is being relayed from at 85% would break the TV's own playback.
     */
    private fun afterTheSecond(seconds: Long, totalSeconds: Long, completed: Boolean) {
        val currentEp = currentEpisode.value ?: return
        // Once per episode: the TV reports its end on every status until something else is sent.
        if (completed && completedEpisodeId.getAndSet(currentEp.id) != currentEp.id) {
            val shouldTrack = !incognitoMode || hasTrackers
            if (shouldTrack) {
                launchLeaving {
                    updateEpisodeProgressOnComplete(currentEp)
                }
            }
        }

        if (totalSeconds > 0L && seconds.toDouble() / totalSeconds > DOWNLOAD_AHEAD_FRACTION) {
            downloadNextEpisodes()
        }
    }

    /**
     * The TV reached the end of the episode: the same work the phone does at its own end, so a
     * deletion after watching happens whichever screen played it.
     */
    /** The mark this series counts as watched at: its own when it has one, the app-wide one after. */
    private fun watchedFraction(): Float =
        currentAnimeId()?.let { playerPreferences.seriesProgress(it) }
            ?: playerPreferences.progressPreference().get()

    /**
     * Keeps a mark he set on the seek bar for this series alone.
     *
     * A mark dragged to the far left is no mark at all: it drops the series' own value and the
     * app-wide one comes back, which is the only way out of a series that was set once.
     */
    fun setSeriesWatchedFraction(fraction: Float) {
        val animeId = currentAnimeId() ?: return
        playerPreferences.setSeriesProgress(animeId, fraction.takeIf { it > 0f })
    }

    /**
     * Marks the episode watched if he left it at or past the mark.
     *
     * Called as the player goes away, from the position the engine last reported, so the answer is
     * the one the picture showed: the same test the deletion after watching uses, because both read
     * this decision.
     */
    private suspend fun decideWatchedOnLeave(episode: Episode?) {
        if (episode == null) return
        // While it casts, the TV is what is being watched and its own end is the end.
        if (CastController.isCastingFromPlayer()) return
        // A length the episode row never got is not a reason to decide nothing: the engine knows it
        // now, and the guard below used to return here and leave the episode unmarked for ever.
        val total = if (episode.total_seconds > 0L) {
            episode.total_seconds
        } else {
            liveDurationMs()?.also { episode.total_seconds = it } ?: 0L
        }
        if (total <= 0L) return
        // The same rule the cards read: the threshold, or within a few seconds of the end. At a 100%
        // threshold the literal last millisecond was required here while every screen already called
        // the episode finished, so it was never marked and its file never went.
        // A session that crossed the mark counts as watched however it ends: he watched past the
        // mark and rewound, and the crossing already did the work. The test is the crossing this
        // session made, not the row's seen flag - a rewatch of an old episode is seen and is not a
        // crossing, and reading the flag here would queue the file of the episode he is watching
        // again.
        val crossed = crossedMarkEpisodeId == episode.id
        if (!crossed && !reachedEnd(episode.last_second_seen, total, watchedFraction())) return
        if (completedEpisodeId.getAndSet(episode.id) != episode.id) {
            updateEpisodeProgressOnComplete(episode)
        }
        // His rule: the file goes as soon as he leaves the player. The queue is emptied here, after
        // the completion that put it there, not at the next app start - and the drain is outside the
        // latch, because a crossing that already did its work still has a queue waiting.
        downloadManager.deletePendingEpisodes()
    }

    fun onCastEpisodeFinished(episodeId: Long) {
        val episode = currentEpisode.value ?: return
        // The player can have moved on while the TV was finishing the old episode - picking an
        // episode from the list does exactly that - so the end of that episode is not applied to
        // this one. The same check the cast's own watched mark makes.
        if (episode.id != episodeId) return
        val total = if (duration.value > 0f) (duration.value * 1000L).toLong() else episode.total_seconds
        // The same test as the phone's, against the TV's own last position: the phone's copy is
        // paused while it casts, so reading it said the episode had barely started and a cast that
        // played to the end delivered nothing at all.
        val tvPosition = maxOf((_pos.value * 1000f).toLong(), episode.last_second_seen)
        // The same rule the phone and the cards use, so a cast stopped inside the last few seconds
        // is finished here too instead of being the one reader that says otherwise.
        if (!reachedEnd(tvPosition, total, watchedFraction())) return
        afterTheSecond(tvPosition, total, completed = true)
    }

    private suspend fun updateEpisodeProgressOnComplete(currentEp: Episode) {
        val anime = currentAnime.value ?: return
        currentEp.seen = true
        // Nothing is downloaded ahead for an episode that has just been finished.
        episodeToDownload = null
        // The five steps live in one place now, and the cast calls the same one. The playlist is
        // handed over as the order they run over, so «the episode N back» keeps meaning what it means
        // on this screen; a caller with no screen passes nothing and the series' own order is read.
        completeEpisodeWatching.await(
            anime,
            currentEp.id!!,
            // The playlist is the player's own Episode model, not the domain one: the routine is
            // handed the converted list, the same conversion the download manager is given elsewhere.
            order = currentPlaylist.value.mapNotNull { it.toDomainEpisode() },
        )
    }

    private fun downloadNextEpisodes() {
        if (downloadAheadAmount == 0) return
        val anime = currentAnime.value ?: return

        // Only download ahead if current + next episode is already downloaded too to avoid jank
        if (getCurrentEpisodeIndex() == currentPlaylist.value.lastIndex) return
        val currentEpisode = currentEpisode.value ?: return

        val nextEpisode = currentPlaylist.value[getCurrentEpisodeIndex() + 1]
        val episodesAreDownloaded =
            EpisodeLoader.isDownload(currentEpisode.toDomainEpisode()!!, anime) &&
                EpisodeLoader.isDownload(nextEpisode.toDomainEpisode()!!, anime)

        viewModelScope.launchIO {
            if (!episodesAreDownloaded) {
                return@launchIO
            }
            val episodesToDownload = getNextEpisodes.await(anime.id, nextEpisode.id!!)
                .take(downloadAheadAmount)
            downloadManager.downloadEpisodes(anime, episodesToDownload)
        }
    }

    /** The episode whose watched mark is already written, so the work is done once. */
    /**
     * The episode whose completion has already run.
     *
     * Atomic because the leaving work runs on IO coroutines: two quick presses of next could both
     * read the old value, both decide nothing had completed, and push the tracker and enqueue the
     * file twice.
     */
    private val completedEpisodeId = java.util.concurrent.atomic.AtomicReference<Long?>(null)

    /**
     * The episode this session crossed its watched mark on.
     *
     * Leaving the player decides nothing on its own: a crossing followed by a rewind ends below the
     * mark, and the leave gate used to return there and lose the whole end-of-episode path. The gate
     * reads this, so a session that crossed is answered as crossed however it ends - and a rewatch
     * never sets it, so an old episode's file is never queued by leaving it.
     */
    private var crossedMarkEpisodeId: Long? = null

    /**
     * Removes what was queued while watching, once the player is gone. The queue lives in the
     * download manager's own store and is emptied here, at app start, and after a cast finishes: it
     * used to be here alone, and a player that was killed carried the queue to the next start with
     * nothing left to empty it.
     */
    private fun flushWatchedEpisodes() {
        downloadManager.deletePendingEpisodes()
    }

    fun saveCurrentEpisodeWatchingProgress() {
        val episode = currentEpisode.value ?: return
        // The engine's own position, not the one the last tick happened to write: a drag of the bar
        // and an exit inside the same second used to save the position from before the drag, and a
        // length the engine knows now is written with it.
        val position = livePositionMs()
        if (position != null) {
            episode.last_second_seen = position
            liveDurationMs()?.let { episode.total_seconds = it }
            episodePosition = position
        }
        saveWatchingProgress(episode)
    }

    /**
     * Where the playing engine is right now, in milliseconds, or null when it has nothing to say.
     *
     * The mpv engine publishes its position on a half-second poll, so at the moment of a save its
     * published value can be behind the picture; the view it reads is asked directly on that engine,
     * and Media3's own state is already the live position.
     */
    private fun livePositionMs(): Long? {
        val engine = playerEngine ?: return null
        val state = engine.state.value
        val position = if (engine.type == PlayerEngineType.MPV) {
            // The view the engine itself reads, so a save at the moment of a drag is not the last
            // polled value; zero from it is a real position - he dragged to the very start.
            (activity.player.timePos?.let { it * 1000L }) ?: state.positionMs
        } else {
            state.positionMs
        }
        // Nothing loaded and nothing played: that is what unknown looks like, not a position of zero.
        if (!state.isReady && position <= 0L) return null
        return position
    }

    /**
     * Where he actually left it: the engine's own position whenever it answers, and the position the
     * player tracked every second only when it does not.
     *
     * The engine is the truth, and it is the only one that knows he rewound: the tracked position is
     * written once a second, so taking the later of the two would call an episode watched - and
     * delete its file - when he seeked back near the mark and left inside that second. His own rule
     * is that reaching the mark and then rewinding is not watched, and only the engine can honour it.
     */
    private fun leavingPositionMs(): Long? = livePositionMs() ?: episodePosition?.takeIf { it > 0L }

    /** The length the engine knows right now, in milliseconds, or null when it has none. */
    private fun liveDurationMs(): Long? {
        val engine = playerEngine ?: return null
        val state = engine.state.value
        val duration = if (engine.type == PlayerEngineType.MPV) {
            ((activity.player.duration ?: 0) * 1000L).takeIf { it > 0L } ?: state.durationMs
        } else {
            state.durationMs
        }
        return duration.takeIf { it > 0L }
    }

    /**
     * Called when episode is changed in player or when activity is paused.
     */
    private fun saveWatchingProgress(episode: Episode) {
        viewModelScope.launchNonCancellable {
            saveEpisodeProgress(episode)
            saveEpisodeHistory(episode)
        }
    }

    /**
     * Saves this [episode] progress (last second seen and whether it's seen).
     * If incognito mode isn't on or has at least 1 tracker
     */
    private suspend fun saveEpisodeProgress(episode: Episode) {
        if (!incognitoMode || hasTrackers) {
            updateEpisode.await(
                EpisodeUpdate(
                    id = episode.id!!,
                    seen = episode.seen,
                    bookmark = episode.bookmark,
                    fillermark = episode.fillermark,
                    lastSecondSeen = episode.last_second_seen,
                    totalSeconds = episode.total_seconds,
                ),
            )
        }
    }

    /**
     * Saves this [episode] last seen history if incognito mode isn't on.
     */
    private suspend fun saveEpisodeHistory(episode: Episode) {
        if (!incognitoMode) {
            val episodeId = episode.id!!
            val seenAt = Date()
            upsertHistory.await(
                AnimeHistoryUpdate(episodeId, seenAt),
            )
        }
    }

    /**
     * Bookmarks the currently active episode.
     */
    fun bookmarkEpisode(episodeId: Long?, bookmarked: Boolean) {
        viewModelScope.launchNonCancellable {
            updateEpisode.await(
                EpisodeUpdate(
                    id = episodeId!!,
                    bookmark = bookmarked,
                ),
            )
        }
    }

    /**
     * Fillermarks the currently active episode.
     */
    fun fillermarkEpisode(episodeId: Long?, fillermarked: Boolean) {
        viewModelScope.launchNonCancellable {
            updateEpisode.await(
                EpisodeUpdate(
                    id = episodeId!!,
                    fillermark = fillermarked,
                ),
            )
        }
    }

    fun takeScreenshot(cachePath: String, showSubtitles: Boolean): InputStream {
        val media3 = media3Engine() as? Media3PlayerEngine
        if (media3 != null) {
            val media3File = File("$cachePath/media3_screenshot.png")
            media3File.delete()
            // The switch decides whether the picture is taken with the subtitles drawn over it: the
            // engine copies the window when it is on, and the video surface alone when it is off.
            if (!media3.captureFrame(media3File, showSubtitles)) throw ScreenshotFailed()
            return media3File.inputStream()
        }

        val filename = cachePath + "/${System.currentTimeMillis()}_mpv_screenshot_tmp.png"
        val subtitleFlag = if (showSubtitles) "subtitles" else "video"

        MPVLib.command(arrayOf("screenshot-to-file", filename, subtitleFlag))
        val tempFile = File(filename).takeIf { it.exists() } ?: throw ScreenshotFailed()
        val newFile = File("$cachePath/mpv_screenshot.png")

        newFile.delete()
        tempFile.renameTo(newFile)
        return newFile.takeIf { it.exists() }?.inputStream() ?: throw ScreenshotFailed()
    }

    /**
     * A capture that produced nothing.
     *
     * Thrown from [takeScreenshot] rather than returned as null, because the capture now runs inside
     * the consumer's own coroutine: that is what keeps it off the main thread and alive when the
     * sheet is dismissed while it runs, and an exception is what a lambda can say there.
     */
    class ScreenshotFailed : Exception("screenshot failed")

    /**
     * Saves the screenshot on the pictures directory and notifies the UI of the result.
     * There's also a notification to allow sharing the image somewhere else or deleting it.
     */
    fun saveImage(imageStream: () -> InputStream, timePos: Int?) {
        val anime = currentAnime.value ?: return

        val context = Injekt.get<Application>()
        val notifier = SaveImageNotifier(context)
        notifier.onClear()

        val seconds = timePos?.let { Utils.prettyTime(it) } ?: return
        val filename = generateFilename(anime, seconds) ?: return

        // Pictures directory.
        val relativePath = DiskUtil.buildValidFilename(anime.title)

        // Copy file in background. The screenshot is taken lazily inside the block below, and
        // Media3 waits for a frame that is delivered on the main thread, so the copy cannot run on
        // the main thread or the capture times out after freezing the UI.
        viewModelScope.launchNonCancellable {
            try {
                // The picture is taken once. The saver reads the stream twice - once to find the
                // type, once to copy it - and on Media3 every read is a PixelCopy of up to three
                // seconds, so each save captured the screenshot twice.
                val bytes = withIOContext { imageStream().use { it.readBytes() } }
                val uri = withIOContext {
                    imageSaver.save(
                        image = Image.Page(
                            inputStream = { bytes.inputStream() },
                            name = filename,
                            location = Location.Pictures(relativePath),
                        ),
                    )
                }
                notifier.onComplete(uri)
                eventChannel.send(Event.SavedImage(SaveImageResult.Success(uri)))
            } catch (e: Throwable) {
                if (e is ScreenshotFailed) Injekt.get<Application>().toast(AYMR.strings.screenshot_failed)
                notifier.onError(e.message)
                eventChannel.send(Event.SavedImage(SaveImageResult.Error(e)))
            }
        }
    }

    /**
     * Shares the screenshot and notifies the UI with the path of the file to share.
     * The image must be first copied to the internal partition because there are many possible
     * formats it can come from, like a zipped chapter, in which case it's not possible to directly
     * get a path to the file and it has to be decompressed somewhere first. Only the last shared
     * image will be kept so it won't be taking lots of internal disk space.
     */
    fun shareImage(imageStream: () -> InputStream, timePos: Int?) {
        val anime = currentAnime.value ?: return

        val context = Injekt.get<Application>()
        val destDir = context.cacheImageDir

        val seconds = timePos?.let { Utils.prettyTime(it) } ?: return
        val filename = generateFilename(anime, seconds) ?: return

        viewModelScope.launchIO {
            // The try sits inside the coroutine: the screenshot lambda runs here, and a failed
            // capture throws from inside it, where a try around the launch could not catch it.
            try {
                destDir.deleteRecursively()
                // Once, for the same reason as in saveImage: the saver reads it twice.
                val bytes = imageStream().use { it.readBytes() }
                val uri = imageSaver.save(
                    image = Image.Page(
                        inputStream = { bytes.inputStream() },
                        name = filename,
                        location = Location.Cache,
                    ),
                )
                eventChannel.send(Event.ShareImage(uri, seconds))
            } catch (e: Throwable) {
                logcat(LogPriority.ERROR, e)
                // A share that failed said nothing at all unless the capture itself failed, so the
                // tap looked like it had done nothing. A failed save is told apart from a failed
                // capture, the way the save path tells them apart.
                withUIContext {
                    context.toast(
                        if (e is ScreenshotFailed) {
                            AYMR.strings.screenshot_failed
                        } else {
                            AYMR.strings.screenshot_save_failed
                        },
                    )
                }
            }
        }
    }

    /**
     * Sets the screenshot as art and notifies the UI of the result.
     */
    fun setAsArt(artType: ArtType, imageStream: () -> InputStream) {
        val anime = currentAnime.value ?: return
        val episode = currentEpisode.value ?: return

        viewModelScope.launchNonCancellable {
            val result = try {
                // The image stream is opened here and it is the player screenshot, so this work
                // stays off the main thread for the same reason as in saveImage.
                withIOContext {
                    when (artType) {
                        ArtType.Cover -> anime.editCover(Injekt.get(), imageStream())
                        ArtType.Background -> anime.editBackground(Injekt.get(), imageStream())
                        ArtType.Thumbnail -> episode.editThumbnail(anime, Injekt.get(), imageStream())
                    }
                }

                if (anime.isLocal() || anime.favorite) {
                    SetAsArt.Success
                } else {
                    SetAsArt.AddToLibraryFirst
                }
            } catch (e: Exception) {
                SetAsArt.Error
            }
            eventChannel.send(Event.SetArtResult(result, artType))
        }
    }

    /**
     * Results of the save image feature.
     */
    sealed class SaveImageResult {
        class Success(val uri: Uri) : SaveImageResult()
        class Error(val error: Throwable) : SaveImageResult()
    }

    /**
     * Deletes all the pending episodes. This operation will run in a background thread and errors
     * are ignored.
     */
    fun deletePendingEpisodes() {
        // Nothing is drained while an episode is still playing: a crossing of the watched mark queues
        // the file at the moment it happens, so a drain from picture-in-picture would delete the file
        // under the picture. It goes as he leaves, where the queue is drained from the leaving path
        // itself, or at the next start.
        if (isPlaying) return
        viewModelScope.launchNonCancellable {
            downloadManager.deletePendingEpisodes()
        }
    }

    /**
     * Returns the skipIntroLength used by this anime or the default one.
     */
    fun getAnimeSkipIntroLength(): Int {
        val default = gesturePreferences.defaultIntroLength().get()
        val anime = currentAnime.value ?: return default
        val skipIntroLength = anime.skipIntroLength
        val skipIntroDisable = anime.skipIntroDisable
        return when {
            skipIntroDisable -> 0
            skipIntroLength <= 0 -> default
            else -> anime.skipIntroLength
        }
    }

    /**
     * Updates the skipIntroLength for the open anime.
     */
    fun setAnimeSkipIntroLength(skipIntroLength: Long) {
        val anime = currentAnime.value ?: return
        if (!anime.favorite) return
        // Skip unnecessary database operation
        if (skipIntroLength == getAnimeSkipIntroLength().toLong()) return
        viewModelScope.launchIO {
            setAnimeViewerFlags.awaitSetSkipIntroLength(anime.id, skipIntroLength)
            _currentAnime.update { _ -> getAnime.await(anime.id) }
        }
    }

    /**
     * Generate a filename for the given [anime] and [timePos]
     */
    private fun generateFilename(
        anime: Anime,
        timePos: String,
    ): String? {
        val episode = currentEpisode.value ?: return null
        val filenameSuffix = " - $timePos"
        return DiskUtil.buildValidFilename(
            "${anime.title} - ${episode.name}".takeBytes(
                DiskUtil.MAX_FILE_NAME_BYTES - filenameSuffix.byteSize(),
            ),
        ) +
            filenameSuffix
    }

    /**
     * Returns the response of the AniSkipApi for this episode.
     * just works if tracking is enabled.
     */
    suspend fun aniSkipResponse(playerDuration: Int?): List<TimeStamp>? {
        val animeId = currentAnime.value?.id ?: return null
        val episodeNumber = currentEpisode.value?.episode_number?.toInt() ?: return null
        val duration = playerDuration ?: return null
        val tracks = getTracks.await(animeId)
        if (tracks.isEmpty()) {
            logcat { "AniSkip: No tracks found for anime $animeId" }
            return null
        }
        val trackerManager = Injekt.get<TrackerManager>()
        val api = AniSkipApi()
        // Every linked tracker is asked, not only the first one in the list. A MAL link gives the
        // MyAnimeList id AniSkip wants directly, and an AniList link gives it through its own query;
        // whichever of them answers first is the one used, so a series linked to both is not left
        // without skip times because of the order the tracks happen to be in.
        tracks.forEach { track ->
            val tracker = trackerManager.get(track.trackerId)
            val malId = when (tracker) {
                is MyAnimeList -> track.remoteId
                is Anilist -> api.getMalIdFromAL(track.remoteId)
                else -> null
            }?.takeIf { it > 0 } ?: return@forEach
            api.getResult(malId.toInt(), episodeNumber, duration.toLong())?.let { return it }
        }
        return null
    }

    val introSkipEnabled = playerPreferences.enableSkipIntro().get()
    private val autoSkip = playerPreferences.autoSkipIntro().get()
    private val netflixStyle = playerPreferences.enableNetflixStyleIntroSkip().get()

    private val defaultWaitingTime = playerPreferences.waitingTimeIntroSkip().get()
    var waitingSkipIntro = defaultWaitingTime

    fun setChapter(position: Float) {
        getCurrentChapter(position)?.let { (chapterIndex, chapter) ->
            val chapterChanged = currentChapter.value != chapter
            if (chapterChanged) {
                _currentChapter.update { _ -> chapter }
            }

            if (!introSkipEnabled) {
                return
            }

            if (chapter.chapterType == ChapterType.Other) {
                _skipIntroText.update { _ -> null }
                waitingSkipIntro = defaultWaitingTime
            } else {
                // A typed chapter that has just been entered starts the countdown again. It used to
                // reset only when a chapter of the other kind was reached, so seeking back into an
                // intro after the countdown had run out left the button on "don't skip" for the
                // rest of the episode.
                if (chapterChanged) {
                    waitingSkipIntro = defaultWaitingTime
                }
                val nextChapterPos = chapters.value.getOrNull(chapterIndex + 1)?.start ?: pos.value

                if (netflixStyle) {
                    // show a toast with the seconds before the skip
                    if (waitingSkipIntro == defaultWaitingTime) {
                        activity.showToast(
                            activity.stringResource(
                                AYMR.strings.player_aniskip_skip_intro_toast,
                                activity.stringResource(
                                    AYMR.strings.player_aniskip_dontskip_toast,
                                    chapter.name,
                                    waitingSkipIntro,
                                ),
                            ),
                        )
                    }
                    showSkipIntroButton(chapter, nextChapterPos, waitingSkipIntro)
                    waitingSkipIntro--
                } else if (autoSkip) {
                    // Once per chapter. Both engines call this every second, and the skip-times
                    // answer can land in the same second as a tick, so without this the same
                    // chapter could be skipped twice and the second seek would fight the first.
                    if (autoSkippedChapters.add(chapter.start)) {
                        seekToWithText(
                            seekValue = nextChapterPos.toInt(),
                            text = activity.stringResource(AYMR.strings.player_intro_skipped, chapter.name),
                        )
                    }
                } else {
                    updateSkipIntroButton(chapter.chapterType)
                }
            }
        }
    }

    private fun updateSkipIntroButton(chapterType: ChapterType) {
        val skipButtonString = chapterType.getStringRes()

        _skipIntroText.update { _ ->
            skipButtonString?.let {
                activity.stringResource(
                    AYMR.strings.player_skip_action,
                    activity.stringResource(skipButtonString),
                )
            }
        }
    }

    private fun showSkipIntroButton(chapter: IndexedSegment, nextChapterPos: Float, waitingTime: Int) {
        if (waitingTime > -1) {
            if (waitingTime > 0) {
                _skipIntroText.update { _ -> activity.stringResource(AYMR.strings.player_aniskip_dontskip) }
            } else {
                seekToWithText(
                    seekValue = nextChapterPos.toInt(),
                    text = activity.stringResource(AYMR.strings.player_aniskip_skip, chapter.name),
                )
            }
        } else {
            // when waitingTime is -1, it means that the user cancelled the skip
            updateSkipIntroButton(chapter.chapterType)
        }
    }

    fun onSkipIntro() {
        getCurrentChapter()?.let { (chapterIndex, chapter) ->
            // this stops the counter
            if (waitingSkipIntro > 0 && netflixStyle) {
                waitingSkipIntro = -1
                return
            }

            val nextChapterPos = chapters.value.getOrNull(chapterIndex + 1)?.start ?: pos.value

            seekToWithText(
                seekValue = nextChapterPos.toInt(),
                text = activity.stringResource(AYMR.strings.player_aniskip_skip, chapter.name),
            )
        }
    }

    private fun getCurrentChapter(position: Float? = null): IndexedValue<IndexedSegment>? {
        return chapters.value.withIndex()
            .filter { it.value.start <= (position ?: pos.value) }
            .maxByOrNull { it.value.start }
    }

    fun setPrimaryCustomButtonTitle(button: CustomButton) {
        _primaryButtonTitle.update { _ -> button.name }
    }

    sealed class Event {
        data class SetArtResult(val result: SetAsArt, val artType: ArtType) : Event()
        data class SavedImage(val result: SaveImageResult) : Event()
        data class ShareImage(val uri: Uri, val seconds: String) : Event()
    }
}

fun CustomButton.execute() {
    MPVLib.command(arrayOf("script-message", "call_button_$id"))
}

fun CustomButton.executeLongPress() {
    MPVLib.command(arrayOf("script-message", "call_button_${id}_long"))
}

fun Float.normalize(inMin: Float, inMax: Float, outMin: Float, outMax: Float): Float {
    return (this - inMin) * (outMax - outMin) / (inMax - inMin) + outMin
}
