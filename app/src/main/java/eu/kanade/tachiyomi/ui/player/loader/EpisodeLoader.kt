package eu.kanade.tachiyomi.ui.player.loader

import eu.kanade.domain.items.episode.model.toSEpisode
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.animesource.online.ParsedAnimeHttpSource
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.HosterState
import kotlinx.coroutines.CancellationException
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.source.local.entries.anime.LocalAnimeSource
import tachiyomi.source.local.io.anime.LocalAnimeSourceFileSystem
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.ConcurrentHashMap

/**
 * Loader used to retrieve the hosters for a given episode.
 */
class EpisodeLoader {
    /**
     * The episode says it is downloaded, but the file it points at is not there: the folder was
     * deleted, the card was unmounted, or the grant that reached it was revoked.
     *
     * The list came back empty and the player said «مفيش سيرفرات للحلقة دي دلوقتي», which reads as
     * the extension's fault. It is not the extension's fault, and it is not a server problem.
     *
     * A class of its own, not of the companion: the player catches it by this name from another
     * package, and a class inside the companion is not reached that way.
     */
    class DownloadedFileMissing(val reason: Throwable?) :
        IllegalStateException("the downloaded file is not there", reason)

    companion object {

        /** How many resolved hoster lists are kept before the cache is dropped. */
        private const val MAX_CACHED_LISTS = 64

        /**
         * Returns a list of hosters of an [episode] based on the type of [source] used.
         *
         * @param episode the episode being parsed.
         * @param anime the anime of the episode.
         * @param source the source of the anime.
         */

        suspend fun getHosters(episode: Episode, anime: Anime, source: AnimeSource): List<Hoster> {
            val isDownloaded = isDownload(episode, anime)
            return when {
                isDownloaded -> getHostersOnDownloaded(episode, anime, source)
                source is AnimeHttpSource -> getHostersOnHttp(episode, source)
                source is LocalAnimeSource -> getHostersOnLocal(episode)
                else -> getHostersFromSource(episode, source)
            }
        }

        /**
         * Returns true if the given [episode] is downloaded.
         *
         * @param episode the episode being parsed.
         * @param anime the anime of the episode.
         */
        fun isDownload(episode: Episode, anime: Anime): Boolean {
            val downloadManager: AnimeDownloadManager = Injekt.get()
            return downloadManager.isEpisodeDownloaded(
                episode.name,
                episode.scanlator,
                anime.title,
                anime.source,
                skipCache = true,
            )
        }

        /**
         * A source that is neither an online extension nor the local one, such as the «Aniyomi
         * videos» folder, keeps its own videos: ask it for them.
         *
         * This used to end at "source not supported", which is why a video sitting in that folder
         * could not be opened: the player failed before it ever asked the source for the file.
         */
        private suspend fun getHostersFromSource(episode: Episode, source: AnimeSource): List<Hoster> {
            return runCatching { source.getHosterList(episode.toSEpisode()) }
                .onFailure { logcat(LogPriority.ERROR, it) { "Could not read the videos of this episode" } }
                .getOrDefault(emptyList())
        }

        private fun checkHasHosters(source: AnimeHttpSource): Boolean {
            var current: Class<in AnimeHttpSource> = source.javaClass
            while (true) {
                if (current == ParsedAnimeHttpSource::class.java ||
                    current == AnimeHttpSource::class.java ||
                    current == AnimeSource::class.java
                ) {
                    return false
                }
                if (current.declaredMethods.any {
                        it.name in
                            listOf("getHosterList", "hosterListRequest", "hosterListParse")
                    }
                ) {
                    return true
                }
                current = current.superclass ?: return false
            }
        }

        /**
         * Returns a list of hosters when the [episode] is online.
         *
         * @param episode the episode being parsed.
         * @param source the online source of the episode.
         */
        private suspend fun getHostersOnHttp(episode: Episode, source: AnimeHttpSource): List<Hoster> {
            // TODO(1.6): Remove else block when dropping support for ext lib <1.6
            // A source with a server list of its own is asked for it first. When that list comes back
            // empty, or the call behind it fails, the qualities are still in the video list, and that
            // is the list the player itself would ask for; dropping it here is what made a source show
            // no servers while the same episode still played.
            if (checkHasHosters(source)) {
                val hosters = runCatching { source.getHosterList(episode.toSEpisode()) }.getOrNull()
                if (!hosters.isNullOrEmpty()) {
                    return source.run { hosters.sortHosters() }
                }
            }
            return source.getVideoList(episode.toSEpisode())
                .let { source.run { it.sortVideos() } }
                .toHosterList()
        }

        /**
         * Returns the hoster when the [episode] is downloaded.
         *
         * @param episode the episode being parsed.
         * @param anime the anime of the episode.
         * @param source the source of the anime.
         */
        private fun getHostersOnDownloaded(
            episode: Episode,
            anime: Anime,
            source: AnimeSource,
        ): List<Hoster> {
            val downloadManager: AnimeDownloadManager = Injekt.get()
            return try {
                val video = downloadManager.buildVideo(source, anime, episode)
                listOf(video).toHosterList()
            } catch (e: Throwable) {
                // Said as what it is: the download is gone, not that the episode has no servers.
                throw DownloadedFileMissing(e)
            }
        }

        /**
         * Returns the hoster when the [episode] is from local source.
         *
         * @param episode the episode being parsed.
         */
        private fun getHostersOnLocal(
            episode: Episode,
        ): List<Hoster> {
            return try {
                val (animeDirName, episodeName) = episode.url.split('/', limit = 2)
                val fileSystem: LocalAnimeSourceFileSystem = Injekt.get()
                val videoFile = fileSystem.getBaseDirectory()
                    ?.findFile(animeDirName)
                    ?.findFile(episodeName)
                val videoUri = videoFile!!.uri

                val video = Video(
                    videoUri.toString(),
                    "Local source: ${episode.url}",
                )
                listOf(video).toHosterList()
            } catch (e: Exception) {
                emptyList()
            }
        }

        /**
         * Returns a list of videos of a [hoster] based on the type of [source] used.
         * Note that for every type of episode except non-downloaded online, `videoList`
         * will be set to null.
         *
         * @param source the source of the anime.
         * @param hoster the hoster.
         */
        private suspend fun getVideos(source: AnimeSource, hoster: Hoster): List<Video> {
            val videos = when {
                hoster.videoList != null && source is AnimeHttpSource -> hoster.videoList!!.parseVideoUrls(source)
                hoster.videoList != null -> hoster.videoList!!
                source is AnimeHttpSource -> getVideosOnHttp(source, hoster)
                else -> error("source not supported")
            }

            return if (source is AnimeHttpSource) {
                source.run { videos.sortVideos() }
            } else {
                videos
            }
        }

        /**
         * Returns a list of hosters when the [episode] is online.
         *
         * @param source the online source of the episode.
         * @param hoster the hoster.
         */
        private suspend fun getVideosOnHttp(source: AnimeHttpSource, hoster: Hoster): List<Video> {
            return source.getVideoList(hoster)
                .parseVideoUrls(source)
        }

        // TODO(1.6): Remove after ext lib bump
        private suspend fun List<Video>.parseVideoUrls(source: AnimeHttpSource): List<Video> {
            return this.map { video ->
                if (video.videoUrl != "null") return@map video

                val newVideoUrl = source.getVideoUrl(video)
                video.copy(videoUrl = newVideoUrl)
            }
        }

        /**
         * Video lists already resolved in this session, so a source is asked once for a hoster.
         *
         * The servers sheet reads every server's qualities to label them, and the player read the
         * one he picked all over again: two full resolves of the same hoster for one press, each one
         * a request to the source through its own Cloudflare path.
         */
        private val resolvedVideos = ConcurrentHashMap<String, List<Video>>()

        /**
         * What identifies one hoster's video list, or null when nothing does.
         *
         * The hoster's own address and the links it already carries are both per episode for a
         * source that has a server list or hands back every quality at once. A hoster that carries
         * neither says nothing about which episode it belongs to, and is not cached: handing the
         * next episode's list to this one is worse than asking twice.
         */
        private fun cacheKey(source: AnimeSource, episodeId: Long, hoster: Hoster): String? {
            // The episode is part of it, and without one there is no key: a source whose hoster
            // carries the same address or internalData for every episode of a series - or keeps its
            // per-episode state in memo - would otherwise hand episode one's qualities to episode
            // five, which is a wrong stream under the right title.
            if (episodeId <= 0L) return null
            val address = hoster.hosterUrl.trim()
            val videos = hoster.videoList?.joinToString("|") { it.videoUrl }.orEmpty()
            return "${source.id}|$episodeId|${hoster.hosterName}|$address|${hoster.internalData}|" +
                "${hoster.memo}|$videos"
        }

        /**
         * The list already resolved for this hoster, without asking the source again.
         *
         * The servers sheet labels every server with its qualities, and the player resolves the one
         * he picked: this is what lets the sheet take the player's answer instead of asking for it a
         * second time.
         */

        /**
         * Forgets what was resolved for one episode, before that episode is opened again.
         *
         * The cache is per session so the servers sheet and the player ask the source once, but a
         * signed address the source hands back has its own life: a second open of the same episode
         * was given the first open's links, and a link that had expired came back dead with no
         * second ask. Dropping this episode's entries at the start of an open keeps the cache doing
         * its job within that open and makes the next one resolve fresh.
         */
        fun forgetEpisode(episodeId: Long) {
            if (episodeId <= 0L) return
            // The key carries the episode between two separators, so this matches that segment and
            // not a longer number that happens to start with it.
            resolvedVideos.keys.removeAll { it.contains("|$episodeId|") }
        }

        fun cachedHosterVideos(source: AnimeSource, hoster: Hoster, episodeId: Long): List<Video>? =
            cacheKey(source, episodeId, hoster)?.let { resolvedVideos[it] }

        suspend fun loadHosterVideos(
            source: AnimeSource,
            hoster: Hoster,
            episodeId: Long = -1L,
            force: Boolean = false,
        ): HosterState {
            if (!force && hoster.lazy) {
                return HosterState.Idle(hoster.hosterName)
            }
            val key = cacheKey(source, episodeId, hoster)
            if (!force && key != null) {
                resolvedVideos[key]?.let { videos ->
                    return HosterState.Ready(hoster.hosterName, videos, List(videos.size) { Video.State.QUEUE })
                }
            }

            return try {
                val videos = getVideos(source, hoster)
                if (key != null) {
                    // A list per episode and server is small, but a long session adds up: the cache
                    // is dropped rather than trimmed, and the next ask refills what it needs.
                    if (resolvedVideos.size > MAX_CACHED_LISTS) resolvedVideos.clear()
                    resolvedVideos[key] = videos
                }
                HosterState.Ready(hoster.hosterName, videos, List(videos.size) { Video.State.QUEUE })
            } catch (e: Exception) {
                if (e is CancellationException) {
                    throw e
                }
                HosterState.Error(hoster.hosterName)
            }
        }
    }
}
