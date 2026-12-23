package eu.kanade.tachiyomi.ui.player

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.track.anime.model.toDbTrack
import eu.kanade.domain.track.anime.service.DelayedAnimeTrackingUpdateJob
import eu.kanade.domain.track.anime.store.DelayedAnimeTrackingStore
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.track.AnimeTracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.ui.player.loader.EpisodeLoader
import eu.kanade.tachiyomi.ui.player.loader.HosterLoader
import eu.kanade.tachiyomi.ui.player.settings.OrderNetwork
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.ui.player.settings.Visibility
import eu.kanade.tachiyomi.util.system.LocaleHelper
import eu.kanade.tachiyomi.util.system.isOnline
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import logcat.LogPriority
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.launchUI
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.history.anime.interactor.UpsertAnimeHistory
import tachiyomi.domain.history.anime.model.AnimeHistoryUpdate
import tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.domain.items.episode.interactor.UpdateEpisode
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.model.EpisodeUpdate
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.track.anime.interactor.GetAnimeTracks
import tachiyomi.domain.track.anime.interactor.InsertAnimeTrack
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.source.local.entries.anime.LocalAnimeSource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.util.Date

class ExternalIntents {

    /**
     * The common variables
     * Used to dictate what video is sent an external player.
     */
    lateinit var anime: Anime
    lateinit var source: AnimeSource
    lateinit var episode: Episode

    var animeId: Long? = null
    var episodeId: Long? = null

    /**
     * Returns the [Intent] to be sent to an external player.
     *
     * @param context the application context.
     * @param animeId the id of the anime.
     * @param episodeId the id of the episode.
     */
    suspend fun getExternalIntent(
        context: Context,
        animeId: Long,
        episodeId: Long,
        chosenVideo: Video?,
    ): Intent? {
        if (!initAnime(animeId, episodeId)) return null
        val hosters = EpisodeLoader.getHosters(episode, anime, source)

        // What an external player opens is chosen the way this app chooses: the order he arranged,
        // with every server and quality he hid skipped, and an extension's preferred flag no longer
        // jumping that queue. Same rule, the other door.
        val video = chosenVideo ?: run {
            val network = OrderNetwork.key(context, playerPreferences)
            val rules = playerPreferences.visibilityRules().get()
            HosterLoader.getBestVideo(
                source = source,
                hosterList = hosters,
                preferredFirst = false,
                qualityOrder = playerPreferences.qualityOrder(network).get(),
                serverOrder = playerPreferences.serverOrder(network).get(),
                hiddenServers = Visibility.hiddenNames(rules, Visibility.SERVERS, anime.id, source.id),
                hiddenQualities = Visibility.hiddenNames(rules, Visibility.QUALITIES, anime.id, source.id),
            )
        } ?: throw Exception("Video list is empty")

        var videoUrl = getVideoUrl(source, context, video) ?: return null

        if (video.usesHttpServer()) {
            val (success, port) = MainActivity.startHttpServerService(context, source.id)
            if (!success) {
                launchUI {
                    context.toast(AYMR.strings.http_server_start_failure)
                }
                return null
            }

            videoUrl = getVideoUrl(source, context, video.copyHttpServer(port)) ?: return null
        }

        val pkgName = playerPreferences.externalPlayerPreference().get()

        return if (pkgName.isEmpty()) {
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndTypeAndNormalize(videoUrl, getMime(videoUrl))
                addExtrasAndFlags(false, this)
                addVideoHeaders(false, video, this)
            }
        } else {
            getIntentForPackage(pkgName, context, videoUrl, video)
        }
    }

    suspend fun initAnime(animeId: Long, episodeId: Long): Boolean {
        anime = getAnime.await(animeId) ?: return false
        source = sourceManager.get(anime.source) ?: return false
        episode = getEpisodesByAnimeId.await(anime.id).find { it.id == episodeId } ?: return false

        this.animeId = animeId
        this.episodeId = episodeId

        return true
    }

    /**
     * Returns the [Uri] of the given video.
     *
     * @param context the application context.
     * @param video the video being sent to the external player.
     */
    private suspend fun getVideoUrl(source: AnimeSource, context: Context, video: Video): Uri? {
        val resolvedVideo = HosterLoader.getResolvedVideo(source, video)

        if (resolvedVideo == null || resolvedVideo.videoUrl.isEmpty()) {
            makeErrorToast(context, Exception("Video URL is empty."))
            return null
        } else {
            val uri = resolvedVideo.videoUrl.toUri()

            val isOnDevice = if (anime.source == LocalAnimeSource.ID) {
                true
            } else {
                downloadManager.isEpisodeDownloaded(
                    episodeName = episode.name,
                    episodeScanlator = episode.scanlator,
                    animeTitle = anime.title,
                    sourceId = anime.source,
                    skipCache = true,
                )
            }

            return if (isOnDevice && uri.scheme != "content") {
                FileProvider.getUriForFile(
                    context,
                    context.applicationContext.packageName + ".provider",
                    File(uri.path!!),
                )
            } else {
                uri
            }
        }
    }

    /**
     * Returns the position, in milliseconds, to start the external player at.
     *
     * Milliseconds on both legs, checked against the two players this file builds components for:
     * Next Player's own PLAYER_API.md states that the request position and the returned position and
     * duration are in milliseconds, and VLC's Android player intent documentation says the same for
     * `position`, `extra_position` and `extra_duration`. This road used to divide by a thousand on
     * the way out and multiply on the way back, so an episode left at 12:00 opened at 0.72 seconds
     * and came back a thousand times too far in.
     */
    private fun getLastPositionMs(): Long {
        val preserveWatchPos = playerPreferences.preserveWatchingPosition().get()
        // The same rule the player itself follows, so the setting says the same thing on both roads:
        // the position is kept unless the episode is at its very end and the setting is off. The
        // watched flag is not consulted - it is set at 85%, and a quarter of an hour still to watch
        // is not a reason to start over.
        val atTheEnd = episode.totalSeconds > 0L &&
            episode.lastSecondSeen.toDouble() >= episode.totalSeconds * END_OF_EPISODE_FRACTION

        return if (atTheEnd && !preserveWatchPos) {
            // One second in, not zero: an external player reads «0» as no position at all.
            1_000L
        } else {
            // Already milliseconds: the episode, the player and the cast all keep it that way.
            episode.lastSecondSeen
        }
    }

    /**
     * One of the extras an external player answers with, in milliseconds, whichever box it came in:
     * the players send these as an Int or a Long depending on the app.
     */
    private fun millisExtra(intent: Intent, key: String): Long {
        val extra = intent.extras?.get(key)
        return if (extra is Int) extra.toLong() else extra as? Long ?: 0L
    }

    /**
     * Display an error toast in this [context].
     *
     * @param context the application context.
     * @param e the exception error to be displayed.
     */
    private suspend fun makeErrorToast(context: Context, e: Exception?) {
        withUIContext { context.toast(e?.message ?: "Cannot open episode") }
    }

    /**
     * Returns the [Intent] with added data to send to the given external player.
     *
     * @param pkgName the name of the package to send the [Intent] to.
     * @param context the application context.
     * @param uri the path data of the video.
     * @param video the video being sent to the external player.
     */
    private fun getIntentForPackage(pkgName: String, context: Context, uri: Uri, video: Video): Intent {
        return when (pkgName) {
            WEB_VIDEO_CASTER -> webVideoCasterIntent(pkgName, context, uri, video)
            else -> standardIntentForPackage(pkgName, context, uri, video)
        }
    }

    private fun webVideoCasterIntent(pkgName: String, context: Context, uri: Uri, video: Video): Intent {
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/*")
            if (isPackageInstalled(pkgName, context.packageManager)) setPackage(WEB_VIDEO_CASTER)
            addExtrasAndFlags(true, this)

            val headers = Bundle()
            video.headers?.forEach {
                headers.putString(it.first, it.second)
            }

            val localLangName = LocaleHelper.getSimpleLocaleDisplayName()
            video.subtitleTracks.firstOrNull {
                it.lang.contains(localLangName, true)
            }?.let {
                putExtra("subtitle", it.url)
            } ?: video.subtitleTracks.firstOrNull()?.let {
                putExtra("subtitle", it.url)
            }

            putExtra("android.media.intent.extra.HTTP_HEADERS", headers)
            putExtra("secure_uri", true)
        }
    }

    /**
     * Returns the [Intent] with added data to send to the given external player.
     *
     * @param pkgName the name of the package to send the [Intent] to.
     * @param context the application context.
     * @param uri the path data of the video.
     * @param video the video being sent to the external player.
     */
    private fun standardIntentForPackage(pkgName: String, context: Context, uri: Uri, video: Video): Intent {
        return Intent(Intent.ACTION_VIEW).apply {
            if (isPackageInstalled(pkgName, context.packageManager)) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && pkgName.contains("vlc")) {
                    setPackage(pkgName)
                } else {
                    component = getComponent(pkgName)
                }
            }
            setDataAndType(uri, "video/*")
            addExtrasAndFlags(true, this)
            addVideoHeaders(true, video, this)

            // Add support for Subtitles to external players

            val localLangName = LocaleHelper.getSimpleLocaleDisplayName()
            val langIndex = video.subtitleTracks.indexOfFirst {
                it.lang.contains(localLangName, true)
            }
            val requestedLanguage = if (langIndex == -1) 0 else langIndex
            val requestedUrl = video.subtitleTracks.getOrNull(requestedLanguage)?.url

            // Just, Next, MX Player, mpv
            putExtra("subs", video.subtitleTracks.map { it.url.toUri() }.toTypedArray())
            putExtra("subs.name", video.subtitleTracks.map { it.lang }.toTypedArray())
            putExtra("subs.enable", requestedUrl?.let { arrayOf(it.toUri()) } ?: emptyArray())

            // VLC - seems to only work for local sub files
            requestedUrl?.let { putExtra("subtitles_location", it) }
        }
    }

    /**
     * Adds extras and flags to the given [Intent].
     *
     * @param isSupportedPlayer is it a supported external player.
     * @param intent the [Intent] that the extras and flags are added to.
     */
    private fun addExtrasAndFlags(isSupportedPlayer: Boolean, intent: Intent): Intent {
        return intent.apply {
            putExtra("title", anime.title + " - " + episode.name)
            // Milliseconds, as an int, for every player. Upstream sent an int and the whole list
            // reads one: mpv-android and Next Player document an int and Next Player says outright
            // that a Long is not a substitute, MX Player's presence-forces-resume is an int, and
            // Just Player and VLC read it with getInt. Sending a Long for «everything else» meant
            // the default path - no component at all, so no package to choose by - handed a Long to
            // whatever player he picked, and the episode opened at 0:00.
            putExtra("position", getLastPositionMs().toInt())
            putExtra("return_result", true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (isSupportedPlayer) putExtra("secure_uri", true)
        }
    }

    /**
     * Adds the headers of the video to the given [Intent].
     *
     * @param isSupportedPlayer is it a supported external player.
     * @param video the [Video] to get the headers from.
     * @param intent the [Intent] that the headers are added to.
     */
    private fun addVideoHeaders(isSupportedPlayer: Boolean, video: Video, intent: Intent): Intent {
        return intent.apply {
            val headers = video.headers ?: (source as? AnimeHttpSource)?.headers
            if (headers != null) {
                var headersArray = arrayOf<String>()
                for (header in headers) {
                    headersArray += arrayOf(header.first, header.second)
                }
                putExtra("headers", headersArray)
                val headersString = headersArray.drop(2).joinToString(": ")
                if (!isSupportedPlayer) putExtra("http-header-fields", headersString)
            }
        }
    }

    /**
     * Returns the MIME type based on the video's extension.
     *
     * @param uri the path data of the video.
     */
    private fun getMime(uri: Uri): String {
        return when (uri.path?.substringAfterLast(".")) {
            "mp4" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "m3u8" -> "application/x-mpegURL"
            else -> "video/any"
        }
    }

    /**
     * Returns the specific activity to be called.
     * If the package is a part of the supported external players
     *
     * @param packageName the name of the package.
     */
    private fun getComponent(packageName: String): ComponentName? {
        return when (packageName) {
            MPV_PLAYER -> ComponentName(packageName, "$packageName.MPVActivity")
            MX_PLAYER, MX_PLAYER_FREE, MX_PLAYER_PRO -> ComponentName(
                packageName,
                "$packageName.ActivityScreen",
            )
            VLC_PLAYER -> ComponentName(packageName, "$packageName.gui.video.VideoPlayerActivity")
            MPV_KT, MPV_KT_PREVIEW -> ComponentName(packageName, "live.mehiz.mpvkt.ui.player.PlayerActivity")
            MPV_REMOTE -> ComponentName(packageName, "$packageName.MainActivity")
            JUST_PLAYER -> ComponentName(packageName, "$packageName.PlayerActivity")
            NEXT_PLAYER -> ComponentName(packageName, "$packageName.feature.player.PlayerActivity")
            X_PLAYER -> ComponentName(packageName, "com.inshot.xplayer.activities.PlayerActivity")
            else -> null
        }
    }

    /**
     * Returns true if the given package is installed on the device.
     *
     * @param packageName the name of the package to be found.
     * @param packageManager the instance of the package manager provided by the device.
     */
    private fun isPackageInstalled(packageName: String, packageManager: PackageManager): Boolean {
        return try {
            packageManager.getPackageInfo(packageName, 0)
            true
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }
    }

    /**
     * Saves the episode's data based on whats returned by the external player.
     *
     * @param intent the [Intent] that contains the episode's position and duration.
     */
    @OptIn(DelicateCoroutinesApi::class)
    @Suppress("DEPRECATION")
    fun onActivityResult(intent: Intent?) {
        val data = intent ?: return
        if (animeId == null || episodeId == null) return

        val anime = anime
        val currentExtEpisode = episode
        val currentPosition: Long
        val duration: Long
        val cause = data.getStringExtra("end_by") ?: ""

        // Both legs are milliseconds: Next Player and VLC both document `position`,
        // `extra_position` and `extra_duration` that way, and the episode stores milliseconds, so
        // nothing is scaled here. Scaling the return by a thousand is what made a saved position
        // read as past the end of its episode.
        if (cause.isNotEmpty()) {
            currentPosition = millisExtra(data, "position")
            duration = millisExtra(data, "duration")
        } else {
            if (data.extras?.get("extra_position") != null) {
                currentPosition = data.getLongExtra("extra_position", 0L)
                duration = data.getLongExtra("extra_duration", 0L)
            } else {
                currentPosition = millisExtra(data, "position")
                duration = millisExtra(data, "duration")
            }
        }

        // Whether the player said anything about where he stopped at all. A player that hands
        // nothing back gave 0/0, the completion test below read that as «finished», and the episode
        // was saved as fully watched with its position moved to the end - which also fired
        // delete-after-watch on an episode he had only opened.
        val hasPosition = data.hasExtra("position") || data.hasExtra("extra_position")

        // Update the episode's progress and history
        launchIO {
            if (cause == "playback_completion") {
                // The length the player itself reported, not the stored one: a first watch through
                // an external player has nothing stored yet, so total_seconds is 0 and a real
                // completion was written as 0/0 - never read as finished, never marked watched.
                val end = duration.takeIf { it > 0L } ?: currentExtEpisode.totalSeconds
                saveEpisodeProgress(currentExtEpisode, anime, end, end)
                // A completion did learn something, so it keeps its history row.
                saveEpisodeHistory(currentExtEpisode)
            } else if (hasPosition) {
                saveEpisodeProgress(currentExtEpisode, anime, currentPosition, duration)
                saveEpisodeHistory(currentExtEpisode)
            }
            // Nothing back means nothing to say: no position written, and no history row either. A
            // player that learned nothing used to leave a row saying he had watched at 0:00.
        }
    }

    // List of all the required Injectable classes
    private val upsertHistory: UpsertAnimeHistory = Injekt.get()
    private val updateEpisode: UpdateEpisode = Injekt.get()
    private val getAnime: GetAnime = Injekt.get()
    private val sourceManager: AnimeSourceManager = Injekt.get()
    private val getEpisodesByAnimeId: GetEpisodesByAnimeId = Injekt.get()
    private val getTracks: GetAnimeTracks = Injekt.get()
    private val insertTrack: InsertAnimeTrack = Injekt.get()
    private val downloadManager: AnimeDownloadManager by injectLazy()
    private val delayedTrackingStore: DelayedAnimeTrackingStore = Injekt.get()
    private val playerPreferences: PlayerPreferences = Injekt.get()
    private val downloadPreferences: DownloadPreferences = Injekt.get()
    private val trackPreferences: TrackPreferences = Injekt.get()
    private val basePreferences: BasePreferences by injectLazy()

    /**
     * Saves this episode's last seen history if incognito mode isn't on.
     *
     * @param currentEpisode the episode to update.
     */
    private suspend fun saveEpisodeHistory(currentEpisode: Episode) {
        if (basePreferences.incognitoMode().get()) return
        upsertHistory.await(
            AnimeHistoryUpdate(currentEpisode.id, Date()),
        )
    }

    /**
     * Saves this episode's progress (last seen second and whether it's seen).
     * Only if incognito mode isn't on
     *
     * @param currentEpisode the episode to update.
     * @param anime the anime of the episode.
     * @param lastSecondSeen the position of the episode.
     * @param totalSeconds the duration of the episode.
     */
    private suspend fun saveEpisodeProgress(
        currentEpisode: Episode?,
        anime: Anime,
        lastSecondSeen: Long,
        totalSeconds: Long,
    ) {
        if (basePreferences.incognitoMode().get()) return
        val currEp = currentEpisode ?: return

        if (totalSeconds > 0L) {
            val progress = playerPreferences.progressPreference().get()
            val seen = if (!currEp.seen) lastSecondSeen >= totalSeconds * progress else true
            updateEpisode.await(
                EpisodeUpdate(
                    id = currEp.id,
                    seen = seen,
                    bookmark = currEp.bookmark,
                    fillermark = currEp.fillermark,
                    lastSecondSeen = lastSecondSeen,
                    totalSeconds = totalSeconds,
                ),
            )
            // The write above is what makes it seen: the row read here still says false on a first
            // watch, and gating on it meant the external player - the path he uses most - never moved
            // his tracker the first time an episode was watched, so MAL or AniList stopped wherever
            // the internal player last left it. The state the write produced is what decides.
            if (trackPreferences.autoUpdateTrack().get() && seen) {
                updateTrackEpisodeSeen(currEp.episodeNumber.toDouble(), anime)
            }
            if (seen) {
                deleteEpisodeIfNeeded(currentEpisode, anime)
            }
        }
    }

    /**
     * Determines if deleting option is enabled and nth to last episode actually exists.
     * If both conditions are satisfied enqueues episode for delete
     *
     * @param episode the episode, which is going to be marked as seen.
     * @param anime the anime of the episode.
     */
    private suspend fun deleteEpisodeIfNeeded(episode: Episode, anime: Anime) {
        // Determine which episode should be deleted and enqueue
        val sortFunction: (Episode, Episode) -> Int = when (anime.sorting) {
            Anime.EPISODE_SORTING_SOURCE -> { c1, c2 -> c2.sourceOrder.compareTo(c1.sourceOrder) }
            Anime.EPISODE_SORTING_NUMBER -> { c1, c2 -> c1.episodeNumber.compareTo(c2.episodeNumber) }
            Anime.EPISODE_SORTING_UPLOAD_DATE -> { c1, c2 -> c1.dateUpload.compareTo(c2.dateUpload) }
            else -> throw NotImplementedError("Unknown sorting method")
        }

        val episodes = getEpisodesByAnimeId.await(anime.id)
            .sortedWith { e1, e2 -> sortFunction(e1, e2) }

        // By id, not by the whole object: the list is read again after the seen and progress write,
        // so the object from before it no longer equals any row - the index came back -1, the
        // getOrNull below found nothing, and an episode watched in the external player kept its file
        // for ever with delete-after-watched on.
        val currentEpisodePosition = episodes.indexOfFirst { it.id == episode.id }
        val removeAfterSeenSlots = downloadPreferences.removeAfterReadSlots().get()
        val episodeToDelete = episodes.getOrNull(currentEpisodePosition - removeAfterSeenSlots)

        // Check if deleting option is enabled and episode exists
        if (removeAfterSeenSlots != -1 && episodeToDelete != null) {
            enqueueDeleteSeenEpisodes(episodeToDelete, anime)
        }
    }

    /**
     * Starts the service that updates the last episode seen in sync services.
     * This operation will run in a background thread and errors are ignored.
     *
     * @param episodeNumber the episode number to be updated.
     * @param anime the anime of the episode.
     */
    private suspend fun updateTrackEpisodeSeen(episodeNumber: Double, anime: Anime) {
        if (!trackPreferences.autoUpdateTrack().get()) return

        val trackerManager = Injekt.get<TrackerManager>()
        val context = Injekt.get<Application>()

        withIOContext {
            getTracks.await(anime.id)
                .mapNotNull { track ->
                    val tracker = trackerManager.get(track.trackerId)
                    if (tracker != null &&
                        tracker.isLoggedIn &&
                        tracker is AnimeTracker &&
                        episodeNumber > track.lastEpisodeSeen
                    ) {
                        val updatedTrack = track.copy(lastEpisodeSeen = episodeNumber)

                        // We want these to execute even if the presenter is destroyed and leaks
                        // for a while. The view can still be garbage collected.
                        async {
                            runCatching {
                                if (context.isOnline()) {
                                    tracker.animeService.update(updatedTrack.toDbTrack(), true)
                                    insertTrack.await(updatedTrack)
                                } else {
                                    // Keyed by the row, not by the series: the store and the
                                    // drain resolve with getTracks.awaitOne(trackId) against
                                    // anime_sync._id. With the anime id the drain usually found no
                                    // row and dropped the item, losing the offline update - and
                                    // where an anime id happened to equal a row id it resolved to
                                    // another show and wrote this number onto it.
                                    delayedTrackingStore.addAnime(track.id, lastEpisodeSeen = episodeNumber)
                                    DelayedAnimeTrackingUpdateJob.setupTask(context)
                                }
                            }
                        }
                    } else {
                        null
                    }
                }
                .awaitAll()
                .mapNotNull { it.exceptionOrNull() }
                .forEach { logcat(LogPriority.INFO, it) }
        }
    }

    /**
     * Enqueues an [Episode] to be deleted later.
     *
     * @param episode the episode being deleted.
     * @param anime the anime of the episode.
     */
    private suspend fun enqueueDeleteSeenEpisodes(episode: Episode, anime: Anime) {
        if (episode.seen) {
            withIOContext {
                downloadManager.enqueueEpisodesToDelete(
                    listOf(episode),
                    anime,
                )
            }
        }
    }

    companion object {

        val externalIntents: ExternalIntents by injectLazy()

        /**
         * Used to direct the [Intent] of a chosen episode to an external player.
         *
         * @param context the application context.
         * @param animeId the id of the anime.
         * @param episodeId the id of the episode.
         */
        suspend fun newIntent(context: Context, animeId: Long, episodeId: Long, video: Video?): Intent? {
            return externalIntents.getExternalIntent(context, animeId, episodeId, video)
        }
    }
}

// List of supported external players and their packages
const val MPV_PLAYER = "is.xyz.mpv"
const val MX_PLAYER = "com.mxtech.videoplayer"
const val MX_PLAYER_FREE = "com.mxtech.videoplayer.ad"
const val MX_PLAYER_PRO = "com.mxtech.videoplayer.pro"
const val VLC_PLAYER = "org.videolan.vlc"
const val MPV_KT = "live.mehiz.mpvkt"
const val MPV_KT_PREVIEW = "live.mehiz.mpvkt.preview"
const val MPV_REMOTE = "com.husudosu.mpvremote"
const val JUST_PLAYER = "com.brouken.player"
const val NEXT_PLAYER = "dev.anilbeesetti.nextplayer"
const val X_PLAYER = "video.player.videoplayer"
const val WEB_VIDEO_CASTER = "com.instantbits.cast.webvideo"
