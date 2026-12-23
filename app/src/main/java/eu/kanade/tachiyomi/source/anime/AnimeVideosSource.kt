package eu.kanade.tachiyomi.source.anime

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import com.arthenica.ffmpegkit.FFmpegKit
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.UnmeteredSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeRelation
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SAnimeEpisodeUpdate
import eu.kanade.tachiyomi.animesource.model.SAnimeSeasonUpdate
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.data.social.SocialVideoInfo
import eu.kanade.tachiyomi.data.social.cleanVideoTitle
import eu.kanade.tachiyomi.data.social.looksLikeImage
import eu.kanade.tachiyomi.util.storage.toFFmpegString
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.storage.nameWithoutExtension
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.source.local.io.anime.LocalAnimeSourceFileSystem
import uy.kohesive.injekt.injectLazy
import java.io.File

/**
 * The «Aniyomi videos» folder as a library entry.
 *
 * Everything downloaded from a social link lands in one folder and this source presents that folder
 * as a single series, with one episode per video. It is always there: an empty folder still gives one
 * entry, so it can be opened, and it never disappears on its own.
 *
 * Each video also carries its own details and its own picture: the download writes a small json file
 * and a thumbnail next to it, and a video that has neither gets a frame taken from the video itself,
 * so neither the shelf nor the video list is left with a blank square.
 */
class AnimeVideosSource(
    private val context: Context,
) : AnimeSource, UnmeteredSource {

    private val fileSystem: LocalAnimeSourceFileSystem by injectLazy()

    override val id: Long = ID

    override val name: String = context.stringResource(AYMR.strings.anime_videos_source_name)

    override val lang: String = "other"

    override val supportsLatest: Boolean = false

    override fun toString(): String = name

    // Browse: the folder is the only entry this source has.

    override suspend fun getPopularAnime(page: Int): AnimesPage = folderPage(page)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = folderPage(page)

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage = folderPage(page)

    // Taking a poster out of a video is disk work, so browsing does not do it on the caller's thread.
    private suspend fun folderPage(page: Int): AnimesPage = withIOContext {
        if (page > 1) return@withIOContext AnimesPage(emptyList(), hasNextPage = false)
        AnimesPage(listOf(folderAnime()), hasNextPage = false)
    }

    /** The single entry this source presents: the folder itself. */
    fun folderAnime(): SAnime = SAnime.create().apply {
        url = FOLDER_NAME
        title = name
        thumbnail_url = posterUrl()
        initialized = true
    }

    override suspend fun getAnimeEpisodeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeEpisodeUpdate = withIOContext {
        val dir = folder(create = false)
        val files = videoFiles()
        // A video removed from anywhere - the player, the library, a file manager - takes its picture
        // and its details with it, so the folder never keeps a poster for a video that is gone.
        if (dir != null) pruneSidecars(dir, files)
        SAnimeEpisodeUpdate(
            anime = if (fetchDetails) folderAnime() else anime,
            episodes = if (fetchEpisodes) {
                files.mapIndexed { index, file ->
                    val details = detailsOf(dir, file)
                    SEpisode.create().apply {
                        url = file.name ?: "video-$index"
                        // The name the video has, not the name the file was given: a download made
                        // before the title was cleaned still sits under the counters the site put
                        // in front of it, and its own details carry the real name.
                        name = cleanVideoTitle(
                            details?.title ?: file.nameWithoutExtension ?: (file.name ?: "video-$index"),
                        )
                        episode_number = (index + 1).toFloat()
                        // What the video actually is, from the details saved next to it.
                        summary = details?.description?.takeIf { it.isNotBlank() }
                        // A picture of the video itself, so the list is not a column of blank rows.
                        preview_url = posterOf(dir, file)
                    }
                }
            } else {
                episodes
            },
        )
    }

    override suspend fun getAnimeSeasonUpdate(
        anime: SAnime,
        seasons: List<SAnime>,
        fetchDetails: Boolean,
        fetchSeasons: Boolean,
    ): SAnimeSeasonUpdate = SAnimeSeasonUpdate(
        anime = if (fetchDetails) folderAnime() else anime,
        seasons = if (fetchSeasons) emptyList() else seasons,
    )

    override suspend fun getRelatedAnimeList(anime: SAnime): List<AnimeRelation> = emptyList()

    // Playback: the episode is a file in the folder.

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> = withIOContext {
        val file = videoFiles().firstOrNull { it.name == episode.url }
            ?: return@withIOContext emptyList()
        listOf(
            Hoster(
                hosterName = name,
                videoList = listOf(file.toVideo()),
            ),
        )
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> = hoster.videoList ?: emptyList()

    private fun UniFile.toVideo(): Video = Video(
        videoUrl = uri.toString(),
        videoTitle = nameWithoutExtension ?: (name ?: ""),
    )

    /** The videos in the folder, oldest name first. */
    fun videoFiles(): List<UniFile> {
        val dir = folder(create = false) ?: return emptyList()
        return dir.listFiles()
            ?.filter { it.isFile && it.name?.substringAfterLast('.')?.lowercase() in VIDEO_EXTENSIONS }
            ?.sortedBy { it.name?.lowercase() }
            ?: emptyList()
    }

    /**
     * The cover of the folder entry. An image the user put in the folder himself wins, so he can
     * choose his own. Otherwise the app ships the «downloaded videos» cover: a still from the newest
     * video was used here before, and the shelf ended up showing a frame of one film with nothing on
     * it to say that the folder is videos saved on this phone.
     */
    private fun posterUrl(): String {
        val dir = folder(create = false)
        val userImage = dir?.listFiles()
            ?.filter { it.isFile }
            ?.firstOrNull { file ->
                val fileName = file.name ?: return@firstOrNull false
                fileName.substringAfterLast('.').lowercase() in IMAGE_EXTENSIONS &&
                    !fileName.endsWith(SocialVideoInfo.THUMBNAIL_SUFFIX)
            }
            ?.uri
            ?.toString()
        if (userImage != null) return userImage

        // The numeric id form: that is the only shape the image loader reads. It parses the last
        // path segment as an integer id and rejects the "drawable/name" form outright, which is
        // why this cover was drawn as the error placeholder instead of the picture it ships with.
        return "android.resource://${context.packageName}/${R.drawable.aniyomi_videos_cover}"
    }

    /**
     * The picture of one video: the thumbnail saved next to it when the download had one, otherwise
     * a frame taken from the video itself. Null when no picture can be made at all.
     */
    private fun posterOf(dir: UniFile?, video: UniFile): String? {
        if (dir == null) return null
        val base = video.name?.substringBeforeLast('.') ?: return null
        val saved = dir.findFile("$base${SocialVideoInfo.THUMBNAIL_SUFFIX}")
        if (saved != null) {
            if (saved.holdsPicture()) return saved.uri.toString()
            // A file that is not a picture can only be drawn as a broken one, and it hides the
            // frame the video itself can give: it is dropped and the frame takes its place.
            saved.delete()
        }
        return frameFromVideo(dir, video, base)
    }

    /** Whether the file starts with the bytes of a picture an image loader can open. */
    private fun UniFile.holdsPicture(): Boolean = runCatching {
        openInputStream()?.use { input ->
            val head = ByteArray(12)
            input.read(head) >= head.size && looksLikeImage(head)
        } ?: false
    }.getOrDefault(false)

    /**
     * Takes one frame out of the middle of the video and keeps it next to it.
     *
     * The platform's own extractor is asked first: the video is a file on this phone, which is the
     * one thing it opens best. ffmpeg stays behind it for a file the platform refuses.
     */
    private fun frameFromVideo(dir: UniFile, video: UniFile, base: String): String? {
        val frame = frameFrom(video) ?: return null
        return try {
            val fileName = "$base${SocialVideoInfo.THUMBNAIL_SUFFIX}"
            val target = dir.findFile(fileName) ?: dir.createFile(fileName) ?: return null
            target.openOutputStream()?.use { output -> frame.inputStream().use { it.copyTo(output) } }
            target.uri.toString()
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Could not keep the picture of the video" }
            null
        } finally {
            frame.delete()
        }
    }

    /** The middle frame of a video in a temporary file, or null when no frame can be read. */
    private fun frameFrom(video: UniFile): File? {
        val atMs = durationOf(video) / 2
        return frameWithExtractor(video, atMs) ?: frameWithFfmpeg(video, atMs)
    }

    private fun durationOf(video: UniFile): Long = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, video.uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } finally {
            retriever.release()
        }
    }.getOrDefault(0L)

    private fun frameWithExtractor(video: UniFile, atMs: Long): File? = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, video.uri)
            val bitmap = retriever.getFrameAtTime(
                atMs * 1000L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
            ) ?: return@runCatching null
            val file = File.createTempFile("poster", ".jpg", context.cacheDir)
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            bitmap.recycle()
            file.takeIf { it.length() > 0L }
        } finally {
            retriever.release()
        }
    }.getOrNull()

    private fun frameWithFfmpeg(video: UniFile, atMs: Long): File? = runCatching {
        val source = video.toFFmpegString(context)
        val second = (atMs / 1000L).coerceAtLeast(0L)
        val frame = File.createTempFile("poster", ".jpg", context.cacheDir)
        FFmpegKit.execute("-ss $second -i \"$source\" -frames:v 1 -update true \"${frame.absolutePath}\" -y")
        if (frame.length() == 0L) return@runCatching null
        frame
    }
        .onFailure { logcat(LogPriority.WARN, it) { "Could not take a picture from the video" } }
        .getOrNull()

    /**
     * Removes the picture and the details whose video is no longer in the folder. Only the two
     * suffixes this app writes are touched, so nothing else in the folder is affected.
     */
    private fun pruneSidecars(dir: UniFile, videos: List<UniFile>) {
        // An empty list is not «nothing is there»: a listing that failed, or a folder whose only
        // video has an extension this app does not list, would have wiped the pictures and the
        // details of files that are still on the phone.
        if (videos.isEmpty()) return
        val present = videos.mapNotNull { it.name?.substringBeforeLast('.') }.toSet()
        runCatching {
            dir.listFiles()
                ?.filter { it.isFile }
                ?.forEach { file ->
                    val fileName = file.name ?: return@forEach
                    val base = when {
                        fileName.endsWith(SocialVideoInfo.SIDECAR_SUFFIX) ->
                            fileName.removeSuffix(SocialVideoInfo.SIDECAR_SUFFIX)

                        fileName.endsWith(SocialVideoInfo.THUMBNAIL_SUFFIX) ->
                            fileName.removeSuffix(SocialVideoInfo.THUMBNAIL_SUFFIX)

                        else -> return@forEach
                    }
                    if (base !in present) file.delete()
                }
        }.onFailure { logcat(LogPriority.WARN, it) { "Could not tidy the videos folder" } }
    }

    /** The details the download saved next to the video, if it saved any. */
    private fun detailsOf(dir: UniFile?, video: UniFile): SocialVideoInfo? {
        if (dir == null) return null
        val base = video.name?.substringBeforeLast('.') ?: return null
        val file = dir.findFile("$base${SocialVideoInfo.SIDECAR_SUFFIX}") ?: return null
        return runCatching {
            SocialVideoInfo.decode(file.openInputStream().readBytes().decodeToString())
        }.getOrNull()
    }

    /**
     * Removes one video from the folder, used when it is marked watched and deleted, together with
     * the picture and the details that were saved next to it so they are not left behind.
     */
    fun deleteVideo(name: String): Boolean {
        val dir = folder(create = false) ?: return false
        val file = dir.findFile(name) ?: return false
        val base = name.substringBeforeLast('.')
        dir.findFile("$base${SocialVideoInfo.THUMBNAIL_SUFFIX}")?.delete()
        dir.findFile("$base${SocialVideoInfo.SIDECAR_SUFFIX}")?.delete()
        return file.delete()
    }

    /** The folder itself, created on first use so it is always there to download into. */
    fun folder(create: Boolean = true): UniFile? {
        val base = fileSystem.getBaseDirectory() ?: return null
        return if (create) base.createDirectory(FOLDER_NAME) else base.findFile(FOLDER_NAME)
    }

    companion object {
        /** A fixed id, far from the ids extensions use. */
        const val ID: Long = 9_000_000_001L

        const val FOLDER_NAME = "فيديوهات أنيومي"

        private val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "webm", "m4v", "mov", "avi", "ts", "3gp")
        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")
    }
}

/**
 * Whether this entry is the «Aniyomi videos» folder rather than a series that came from a source.
 * Its episodes are files the user saved on the phone, so they are deleted from the folder itself.
 */
fun Anime.isVideosFolder(): Boolean = source == AnimeVideosSource.ID
