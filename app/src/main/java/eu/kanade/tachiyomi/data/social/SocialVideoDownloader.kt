package eu.kanade.tachiyomi.data.social

import android.content.Context
import android.webkit.CookieManager
import com.hippo.unifile.UniFile
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.mapper.VideoFormat
import com.yausername.youtubedl_android.mapper.VideoInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What the user is shown before a download starts: the title the file will take, the site it came
 * from, and the picture yt-dlp reports for it.
 *
 * The same object is written next to the downloaded video as a small json file, so the «Aniyomi
 * videos» folder can show the video's real name and description long after the download is done.
 */
@Serializable
data class SocialVideoInfo(
    val title: String,
    val description: String? = null,
    val thumbnailUrl: String? = null,
    val site: String? = null,
    /** How big the file for each quality will be, keyed by the quality's name. */
    val sizes: Map<String, Long> = emptyMap(),
) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** The file the details of a video are kept in, next to the video itself. */
        const val SIDECAR_SUFFIX = ".info.json"

        /** The picture kept next to a video, used as its poster. */
        const val THUMBNAIL_SUFFIX = "-thumbnail.jpg"

        fun encode(info: SocialVideoInfo): String = json.encodeToString(SocialVideoInfo.serializer(), info)

        fun decode(text: String): SocialVideoInfo? = runCatching {
            json.decodeFromString(SocialVideoInfo.serializer(), text)
        }.getOrNull()
    }
}

/**
 * Downloads a video from a social link with yt-dlp.
 *
 * yt-dlp is the extractor engine: it knows the sites and is updated when they change, which hand
 * written extractors never survive. The file is fetched into the app's own cache and then moved into
 * the «Aniyomi videos» folder, so no storage permission is involved.
 *
 * Starting the engine and reading a link each cost a whole yt-dlp process, which is where the wait
 * before a download came from. The engine is now started once, the link is read while the user is
 * still choosing, and the download itself is a single process that names the file from the video's
 * own title.
 */
object SocialVideoDownloader {

    private val initialized = AtomicBoolean(false)

    /** The details of links already read, so the same link is never read twice. */
    private val knownInfo = ConcurrentHashMap<String, SocialVideoInfo>()

    /**
     * The yt-dlp process of every download running now, by the link it is fetching.
     *
     * One field held the process of whichever download started last, so stopping one could kill the
     * other, and a download finishing cleared the id of a download still running.
     */
    private val runningProcesses = ConcurrentHashMap<String, String>()

    /** The qualities offered before a download starts, highest first. */
    val qualities: List<SocialQuality> = listOf(
        SocialQuality.Highest,
        SocialQuality.P2160,
        SocialQuality.P1440,
        SocialQuality.P1080,
        SocialQuality.P720,
        SocialQuality.P480,
        SocialQuality.P360,
        SocialQuality.AudioOnly,
    )

    /** Prepares yt-dlp once per process. */
    suspend fun ensureInitialized(context: Context) = withContext(Dispatchers.IO) {
        if (initialized.get()) return@withContext
        try {
            YoutubeDL.getInstance().init(context.applicationContext)
            initialized.set(true)
        } catch (e: CancellationException) {
            // The download was cancelled; that is not a failure to start the engine.
            throw e
        } catch (e: LinkageError) {
            // The engine's own classes could not be loaded or initialised. That is an Error and not
            // an Exception, which is why the first attempt killed the app instead of failing here.
            logcat(LogPriority.ERROR, e) { "Could not start yt-dlp" }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Could not start yt-dlp" }
        }
    }

    /** Reads the title, description and thumbnail of a link without downloading it. */
    suspend fun info(context: Context, url: String): SocialVideoInfo? = withContext(Dispatchers.IO) {
        knownInfo[url]?.let { return@withContext it }
        ensureInitialized(context)
        runCatching {
            val videoInfo = YoutubeDL.getInstance().getInfo(url)
            val title = (videoInfo.title as String?)?.takeIf { it.isNotBlank() }
                ?: (videoInfo.fulltitle as String?)?.takeIf { it.isNotBlank() }
                ?: url.substringAfterLast('/').ifBlank { "video" }
            SocialVideoInfo(
                title = cleanVideoTitle(title),
                description = videoInfo.description as String?,
                thumbnailUrl = videoInfo.thumbnail as String?,
                site = videoInfo.extractor as String?,
                // The link already lists every format it has and how big each one is, so the size
                // of a quality is known before anything is downloaded.
                sizes = SocialQuality.values()
                    .mapNotNull { quality -> sizeOf(quality, videoInfo)?.let { quality.name to it } }
                    .toMap(),
            )
        }
            .onFailure { logcat(LogPriority.WARN, it) { "Could not read the link" } }
            .getOrNull()
            ?.also { knownInfo[url] = it }
    }

    /** Stops the download of [url]. The file never reaches the folder. */
    fun cancel(url: String) {
        val processId = runningProcesses.remove(url) ?: return
        runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
            .onFailure { logcat(LogPriority.WARN, it) { "Could not stop the download" } }
    }

    /**
     * Downloads [url] into [folder] under the video's own title.
     *
     * [knownInfo] is what the dialog already read from the link; when it is missing the download
     * still works, because yt-dlp names the file from the video's title as it writes it.
     *
     * @param onProgress progress from 0 to 1, and the estimated seconds left.
     * @return the file name it was saved under, or null when nothing was saved.
     */
    suspend fun download(
        context: Context,
        url: String,
        quality: SocialQuality,
        folder: UniFile,
        knownInfo: SocialVideoInfo? = null,
        onProgress: (progress: Float, etaSeconds: Long) -> Unit = { _, _ -> },
    ): String? = withContext(Dispatchers.IO) {
        ensureInitialized(context)
        // The engine did not start, so there is nothing to call: fail the download, not the app.
        if (!initialized.get()) return@withContext null

        val info = knownInfo ?: this@SocialVideoDownloader.knownInfo[url]

        // One directory per download: two downloads at once used to share one folder, wipe each
        // other's file when they started, and then take whichever file was largest - which could be
        // the other video, saved under this one's name.
        val processId = "social-${System.currentTimeMillis()}-${url.hashCode().toUInt()}"
        val tempDir = File(context.cacheDir, "social-download/$processId").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            // The output is named after the video's own title, so the name on disk is the real one
            // even when reading the page first failed.
            // The name is taken from the link's own title with the counters dropped, so the file on
            // the phone is the video's name and not the row of numbers a social site puts first.
            val wanted = info?.title?.takeIf { it.isNotBlank() }
                ?.let { fileNameFor(it, "%(ext)s") }
                ?: "%(title)s.%(ext)s"
            val request = YoutubeDLRequest(url).apply {
                addOption("-o", File(tempDir, wanted).absolutePath)
                addOption("--no-mtime")
                addOption("--no-playlist")
                addOption("--no-part")
                quality.formatSelector?.let { addOption("-f", it) }
                // A link that only plays for someone signed in works from the session he already
                // has in the app's own web view, instead of failing with a general error.
                cookiesFile(context, url)?.let { addOption("--cookies", it.absolutePath) }
            }

            // One process per link: a second download of the same link used to overwrite the id
            // cancel stops, so cancel stopped only the newer one and the older process kept writing
            // the file the newer one replaces.
            if (runningProcesses.putIfAbsent(url, processId) != null) return@withContext null
            // The process id is what cancel(url) stops, so a download that is taking too long can be
            // dropped from the dialog instead of locking it until it finishes.
            YoutubeDL.getInstance().execute(request, processId) { progress, eta, _ ->
                onProgress(progress / 100f, eta)
            }

            val downloaded = tempDir.listFiles()
                ?.filter { it.isFile && it.length() > 0 }
                ?.maxByOrNull { it.length() }
                ?: return@withContext null

            val title = info?.title?.takeIf { it.isNotBlank() }
                ?: cleanVideoTitle(downloaded.nameWithoutExtension)
            // A file with this name may belong to a different video whose title sanitises to the
            // same string: the old one was deleted and the new one took its place, so one of the two
            // videos disappeared with nothing said. The name is kept when the file there is this same
            // video - its sidecar says which title it was saved under - and a short suffix taken from
            // the title is added when it is not. The suffix is deterministic, so a re-download of the
            // same video finds its own file again, and no file already on disk is renamed.
            val name = targetNameFor(folder, fileNameFor(title, downloaded.extension), title)
            val base = name.substringBeforeLast('.')

            // The old file goes only once the new one exists: deleting first left him with neither
            // if creating the new one failed.
            val previous = folder.findFile(name)
            val created = folder.createFile(name) ?: return@withContext null
            val wrote = runCatching {
                downloaded.inputStream().use { input ->
                    // A stream that could not be opened used to leave an empty file behind and the
                    // download was still reported as done.
                    val output = created.openOutputStream() ?: return@runCatching false
                    output.use { stream -> input.copyTo(stream) }
                    true
                }
            }.getOrDefault(false)
            if (!wrote) {
                runCatching { created.delete() }
                return@withContext null
            }
            if (previous != null && previous.uri != created.uri) runCatching { previous.delete() }

            // The poster and the details stay next to the video, so the folder can show a picture
            // and a real description for every video it holds.
            info?.let { saveDetails(folder, base, it) }
            saveThumbnail(folder, base, info?.thumbnailUrl)

            name
        } catch (e: CancellationException) {
            throw e
        } catch (e: LinkageError) {
            logcat(LogPriority.ERROR, e) { "Social download failed" }
            null
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Social download failed" }
            null
        } finally {
            // Only this download's own id goes, not whichever one was written last.
            runningProcesses.remove(url, processId)
            tempDir.deleteRecursively()
        }
    }

    /**
     * The cookies this app's web view already holds for the link's site, written where the engine can
     * read them.
     *
     * A social site that only plays for someone signed in answers the engine with a sign-in page, and
     * that used to end as a general error. The session he signed in with inside the app is the same
     * one, so its cookies are handed over as they are; a site he never signed in to gives no cookie
     * and the download runs exactly as before.
     */
    fun cookiesFile(context: Context, url: String): File? {
        val cookies = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
        if (cookies.isNullOrBlank()) return null
        val host = runCatching { URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        val lines = cookies.split(";").mapNotNull { part ->
            val name = part.substringBefore("=").trim()
            val value = part.substringAfter("=", "").trim()
            if (name.isEmpty()) null else "$host\tFALSE\t/\tFALSE\t0\t$name\t$value"
        }
        if (lines.isEmpty()) return null
        return runCatching {
            File(context.cacheDir, "social-cookies.txt").apply {
                writeText("# Netscape HTTP Cookie File\n" + lines.joinToString("\n") + "\n")
            }
        }.getOrNull()
    }

    /** Keeps the details of the video in a small json file next to it. */
    private fun saveDetails(folder: UniFile, base: String, info: SocialVideoInfo) {
        runCatching {
            val fileName = "$base${SocialVideoInfo.SIDECAR_SUFFIX}"
            val file = folder.findFile(fileName) ?: folder.createFile(fileName) ?: return
            file.openOutputStream()?.use { it.write(SocialVideoInfo.encode(info).toByteArray()) }
        }.onFailure { logcat(LogPriority.WARN, it) { "Could not keep the details of the video" } }
    }

    /** Saves the video's own thumbnail next to it, as its poster. */
    private fun saveThumbnail(folder: UniFile, base: String, thumbnailUrl: String?) {
        if (thumbnailUrl.isNullOrBlank()) return
        runCatching {
            val connection = (URL(thumbnailUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            try {
                // A social CDN answers a stale link with a page or an error, and that answer used to
                // be written out as the picture: the row then had a file it could not draw, which
                // reads as a broken picture and hides the frame the video itself could give.
                if (connection.responseCode !in 200..299) return
                if (!connection.contentType.orEmpty().startsWith("image/", ignoreCase = true)) return
                val bytes = connection.inputStream.use { it.readBytes() }
                if (!looksLikeImage(bytes)) return
                val fileName = "$base${SocialVideoInfo.THUMBNAIL_SUFFIX}"
                val file = folder.findFile(fileName) ?: folder.createFile(fileName) ?: return
                file.openOutputStream()?.use { output -> output.write(bytes) }
            } finally {
                connection.disconnect()
            }
        }.onFailure { logcat(LogPriority.WARN, it) { "Could not keep the poster of the video" } }
    }

    /**
     * The name this download may take: its own when the folder has nothing under it, or when what it
     * has is this same video, and the first free suffix otherwise.
     */
    private fun targetNameFor(folder: UniFile, name: String, title: String): String {
        val base = name.substringBeforeLast('.')
        val extension = name.substringAfterLast('.', "")
        val existing = folder.findFile(name)
        if (existing == null || sidecarTitle(folder, base) == title) return name
        val stem = "$base-${title.hashCode().toUInt().toString(16).take(6)}"
        var candidate = "$stem.$extension"
        var counter = 2
        while (folder.findFile(candidate) != null) {
            candidate = "$stem-$counter.$extension"
            counter++
        }
        return candidate
    }

    /** The title the sidecar beside a file records, or null when there is none to read. */
    private fun sidecarTitle(folder: UniFile, base: String): String? = runCatching {
        val file = folder.findFile("$base${SocialVideoInfo.SIDECAR_SUFFIX}") ?: return null
        val text = file.openInputStream()?.bufferedReader()?.use { it.readText() } ?: return null
        SocialVideoInfo.decode(text)?.title
    }.getOrNull()

    /** The video's title as a file name the folder can hold. */
    private fun fileNameFor(title: String?, extension: String): String {
        val raw = title?.takeIf { it.isNotBlank() } ?: "video"
        val safe = raw
            .replace(Regex("[\\\\/:*?\"<>|]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(120)
            .ifBlank { "video" }
        return "$safe.$extension"
    }

    /**
     * How big the file [quality] will be, from what the link said before anything was downloaded.
     *
     * The selectors ask for one file that already carries both the picture and the sound, so only
     * those formats are counted, and the one yt-dlp would pick is the one measured: the tallest
     * within the quality's height, mp4 first, the higher bitrate between two of the same height.
     * Null when the link gives no size: a live or segmented stream has no length until it is
     * fetched, and a size is never invented for it.
     */
    private fun sizeOf(quality: SocialQuality, info: VideoInfo): Long? {
        if (quality.audioOnly) {
            // The sound-only quality is measured against the sound streams, not the files that
            // carry a picture too.
            val audio = info.formats.orEmpty().filter {
                it.acodec != "none" && it.vcodec == "none"
            }
            val best = audio.maxByOrNull { it.tbr?.toDouble() ?: 0.0 } ?: return null
            return sizeFrom(best.fileSize, best.fileSizeApproximate)
        }
        val single = info.formats.orEmpty().filter {
            it.height > 0 && it.vcodec != "none" && it.acodec != "none"
        }
        // A link that hands out one ready file and no format list: that file is every quality's.
        if (single.isEmpty()) return sizeFrom(info.fileSize, info.fileSizeApproximate)
        val cap = quality.height
        val within = if (cap == null) single else single.filter { it.height <= cap }
        // A link whose qualities stop below the one asked for still downloads the best it has.
        val pool = within.ifEmpty { single }
        val mp4 = pool.filter { it.ext.equals("mp4", ignoreCase = true) }
        val best = (mp4.ifEmpty { pool }).maxWithOrNull(
            compareBy<VideoFormat>({ it.height }, { it.tbr }),
        )
            ?: return null
        return sizeFrom(best.fileSize, best.fileSizeApproximate)
    }

    private fun sizeFrom(exact: Long, approximate: Long): Long? =
        exact.takeIf { it > 0 } ?: approximate.takeIf { it > 0 }

    /** A quality the user can pick, translated into a yt-dlp format selector. */
    enum class SocialQuality(val height: Int?, val audioOnly: Boolean = false) {
        Highest(null),
        P2160(2160),
        P1440(1440),
        P1080(1080),
        P720(720),
        P480(480),
        P360(360),
        AudioOnly(null, audioOnly = true),
        ;

        /**
         * One ready-made file only: separate video and audio streams would need merging, and the
         * player keeps ffmpeg for that elsewhere. The sound-only quality asks for the sound stream
         * alone, which is the one case where a stream with no picture is the whole point.
         */
        val formatSelector: String?
            get() = when {
                audioOnly -> "ba[ext=m4a]/ba"
                height == null -> "b[ext=mp4]/b"
                else -> "b[height<=$height][ext=mp4]/b[height<=$height]/b"
            }
    }
}

/** Whether these bytes are a picture an image loader can open, whatever the link claimed. */
fun looksLikeImage(bytes: ByteArray): Boolean {
    if (bytes.size < 12) return false
    fun at(i: Int) = bytes[i].toInt() and 0xFF
    val jpeg = at(0) == 0xFF && at(1) == 0xD8 && at(2) == 0xFF
    val png = at(0) == 0x89 && at(1) == 0x50 && at(2) == 0x4E && at(3) == 0x47
    val gif = at(0) == 0x47 && at(1) == 0x49 && at(2) == 0x46
    val webp = at(0) == 0x52 &&
        at(1) == 0x49 &&
        at(2) == 0x46 &&
        at(3) == 0x46 &&
        at(8) == 0x57 &&
        at(9) == 0x45 &&
        at(10) == 0x42 &&
        at(11) == 0x50
    return jpeg || png || gif || webp
}

/**
 * The video's own name, without the counters a social site puts in front of it.
 *
 * A Facebook title reads «5.8M views · 145K reactions | اهو النبر ده ...». Only the parts that are
 * nothing but a number and what it counts are dropped, so a title that happens to start with a
 * number of its own is left alone, and the rest is kept exactly as it was written.
 */
fun cleanVideoTitle(raw: String?): String {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty()) return text
    val parts = text.split('|').map { it.trim() }.filter { it.isNotEmpty() }
    val kept = parts.dropWhile { part -> part.split('·').all { it.isCounter() } }
    return (kept.ifEmpty { parts }).joinToString(" | ")
}

/** The words a counter is made of, in the titles social sites write. */
private val COUNTER_WORDS = setOf(
    "view", "views", "reaction", "reactions", "like", "likes", "comment", "comments",
    "share", "shares", "play", "plays", "watch", "watches", "follower", "followers",
    "subscriber", "subscribers",
)

/** Whether a piece of a title is only a number and what it counts, such as «5.8M views». */
private fun String.isCounter(): Boolean {
    val words = trim().lowercase().split(' ').filter { it.isNotEmpty() }
    if (words.isEmpty() || words.size > 3) return false
    val word = words.first().trimEnd(',', '.')
    val number = word.removeSuffix("mn").removeSuffix("m").removeSuffix("k").removeSuffix("b")
    // A bare number is a year or a name, not a counter: only one that was shortened to «5.8M»
    // stands for a count on its own.
    val shortened = number.length < word.length
    if (number.isEmpty() || number.any { !it.isDigit() && it != '.' && it != ',' }) return false
    val rest = words.drop(1).joinToString(" ").trimEnd('.', ',')
    return rest in COUNTER_WORDS || (rest.isEmpty() && shortened)
}
