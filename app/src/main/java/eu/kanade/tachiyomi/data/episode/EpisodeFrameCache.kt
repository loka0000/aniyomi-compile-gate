package eu.kanade.tachiyomi.data.episode

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import eu.kanade.domain.items.episode.model.toSEpisode
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadProvider
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.feature.service.FeaturePreferences
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The picture beside an episode, taken from the episode itself.
 *
 * A series opens and every row is a picture of its own episode: the rows on the screen are made
 * first, and the rest follow in the background, three at a time, so scrolling a series shows frames
 * already made instead of starting the work. Until a frame is there - or when there is none to be
 * had - the source's own picture, or the series cover, stays where it is: a row is never blank and
 * never a black frame.
 *
 * A frame comes from the episode's own file when it is downloaded, and from the stream when it is
 * not: a playlist is read for the segment thirty seconds in and that segment is decoded, and a plain
 * video is handed to the retriever by its link with the source's own headers, so a host behind
 * Cloudflare or a referer check answers the app the way it answers the extension. A frame that comes
 * out black is not kept: the next time in the episode is tried, up to three, and after that the cover
 * stands.
 *
 * The frames are kept as small jpegs on the phone, and the ones the player takes for free while an
 * episode plays are kept the same way, so an episode he watched never needs the network for its
 * picture.
 */
object EpisodeFrameCache {

    private const val DIR = "episode-frames"

    /** How long one episode's frame is given before it is left for the next visit. */
    private const val TIMEOUT_MS = 25_000L

    /** Three at a time: a list that scrolls fast does not become a queue of thirty downloads. */
    private const val PARALLEL = 3

    /** Where in the episode a frame is taken, in milliseconds, tried in this order. */
    private val TRIES_MS = longArrayOf(30_000L, 60_000L, 90_000L)

    /** A frame wider than this is a picture nobody sees at its full size, and a big file. */
    private const val TARGET_WIDTH = 480

    /** Below this average brightness a frame is black, and a black frame is no picture at all. */
    private const val BLACK_LUMA = 22.0

    private const val KEEP_FILES = 800
    private const val KEEP_BYTES = 100L * 1024 * 1024
    private const val KEEP_MS = 30L * 24 * 60 * 60 * 1000L

    /** An episode that failed this many times in one run is left alone until the app is opened again. */
    private const val MAX_FAILS = 3

    /**
     * How long an episode that gave no frame at all is left alone before it is tried again.
     *
     * Without this, a series whose episodes give no frame was asked for again from the first episode
     * every time the app opened: the count of failures lived only in memory, so a new start forgot
     * them and paid for the same segments again. A week is long enough that opening a series is
     * cheap, and short enough that an episode whose source came back is not lost for good.
     */
    private const val RETRY_MS = 7L * 24 * 60 * 60 * 1000L

    /** How often a frame that is already made has its timestamp renewed for the pruning. */
    private const val TOUCH_INTERVAL_MS = 60L * 60 * 1000L

    /**
     * How many episodes of a series are made when it opens; the rest are made as they are reached.
     *
     * Ten, not sixty: a frame costs the source's server list, its quality list and a piece of the
     * episode itself, so sixty warmed episodes were up to a hundred and twenty extension requests
     * per page open, through the Cloudflare path and on his own data, for pictures he may never
     * scroll to. The rows on the screen are asked for by their own row, ahead of this, so what he
     * sees is still filled first.
     */
    private const val MAX_WARM = 10

    /** Changes every time a frame lands, so a row showing the cover knows to look again. */
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    // One signal per episode, not one at a time: a conflated channel lets only the first of three
    // idle workers wake, and a list of thirty episodes would then be made one after another while
    // two workers slept.
    private val signal = Channel<Unit>(Channel.UNLIMITED)
    private val started = AtomicBoolean(false)

    /** Episode ids that are queued or being made, so a row that composes twice is asked once. */
    private val queued = ConcurrentHashMap.newKeySet<Long>()
    private val jobs = ConcurrentHashMap<Long, Job>()
    private val first = ArrayDeque<Long>()
    private val rest = ArrayDeque<Long>()

    /** How many times an episode failed in this run, so a site that refuses is not asked forever. */
    private val failures = ConcurrentHashMap<Long, Int>()
    private val gaveUp = ConcurrentHashMap.newKeySet<Long>()

    @Volatile private var appContext: Context? = null

    private val features by lazy { Injekt.get<FeaturePreferences>() }

    private data class Job(val anime: Anime, val episode: Episode)

    private data class Segment(val uri: String, val startMs: Long)

    private fun dir(context: Context): File = File(context.filesDir, DIR).apply { mkdirs() }

    private fun fileFor(context: Context, episodeId: Long): File = File(dir(context), "$episodeId.jpg")

    /** Frames known to be on disk, so showing one costs no stat per composition. */
    private val known: MutableSet<Long> = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())

    /** When each frame was last touched, so the touch costs no stat either. */
    private val touched: MutableMap<Long, Long> = ConcurrentHashMap()

    /** Episodes known to have given no frame recently, so their rows cost no stat at all. */
    private val askedNow: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    /** Marks an episode that was asked for and gave no frame, so the next start does not ask again. */
    private fun noneFileFor(context: Context, episodeId: Long): File = File(dir(context), "$episodeId.none")

    private fun askedRecently(context: Context, episodeId: Long): Boolean {
        // Once it is known, it is known for the life of the process: the marker is only fresh for a
        // week, and a row was paying a stat and a mtime for it on every composition.
        if (episodeId in askedNow) return true
        val marker = noneFileFor(context, episodeId)
        if (!marker.exists()) return false
        if (System.currentTimeMillis() - marker.lastModified() >= RETRY_MS) return false
        askedNow.add(episodeId)
        return true
    }

    /** The frame already made for this episode, as a link the image loader can read. */
    fun cached(context: Context, episodeId: Long): String? {
        val file = fileFor(context, episodeId)
        // The stat is what a composition per row was paying for, and it only has to be paid once:
        // a frame that is known to be on disk stays there until the pruning removes it, and the
        // pruning is what empties this set.
        if (episodeId !in known) {
            if (file.length() <= 0L) return null
            known.add(episodeId)
            // Its timestamp comes with the stat that proved it is there, so the touch below needs no
            // stat of its own.
            touched[episodeId] = file.lastModified()
        }
        // The touch only feeds the cache's own pruning, and it was a stat and a write on the main
        // thread for every row on every composition - and again on every row the moment a frame
        // landed anywhere and the list recomposed. Once an hour is plenty for a timestamp that
        // decides what to delete days from now, and the last touch is remembered here instead.
        val now = System.currentTimeMillis()
        val last = touched[episodeId] ?: 0L
        if (now - last > TOUCH_INTERVAL_MS) {
            touched[episodeId] = now
            runCatching { file.setLastModified(now) }
        }
        return Uri.fromFile(file).toString()
    }

    /**
     * Asks for the frame of one episode. [priority] puts it in front of the queue: the row on the
     * screen is worth more than the thirty rows under it that he has not scrolled to yet.
     */
    fun request(context: Context, anime: Anime, episode: Episode, priority: Boolean) {
        if (!features.episodeFrames().get()) return
        if (cached(context, episode.id) != null) return
        if (askedRecently(context, episode.id)) return
        if ((failures[episode.id] ?: 0) >= MAX_FAILS) return
        appContext = context.applicationContext
        startWorkers()
        synchronized(lock) {
            if (!queued.add(episode.id)) {
                // Already waiting: a row that just came on screen moves to the front.
                if (priority && rest.remove(episode.id)) first.addLast(episode.id)
                return
            }
            jobs[episode.id] = Job(anime, episode)
            if (priority) first.addLast(episode.id) else rest.addLast(episode.id)
        }
        signal.trySend(Unit)
    }

    /**
     * Asks for the frames of a whole series, behind whatever is on the screen.
     *
     * Only the first [MAX_WARM] episodes: a frame costs a segment of the episode, and a series of
     * hundreds would be hundreds of megabytes of traffic for pictures he may never scroll to. The
     * rest are asked for by their own row the moment he reaches it, the same way.
     */
    fun warm(context: Context, anime: Anime, episodes: List<Episode>) {
        if (!features.episodeFrames().get()) return
        // The previews of this series are what the frames are for: with them turned off no row draws
        // one, so warming ten episodes spent the source's requests and a segment of each episode on
        // his data for pictures nothing shows. The row itself already respects the switch.
        if (!anime.showPreviews()) return
        episodes.take(MAX_WARM).forEach { request(context, anime, it, priority = false) }
    }

    /**
     * Keeps a frame the player already has. Playing an episode decodes it anyway, so the picture of
     * the episode he is watching costs nothing at all.
     */
    suspend fun storeFromPlayer(context: Context, episodeId: Long, image: File): Boolean =
        withContext(Dispatchers.IO) {
            // The feature's own switch, the same one every other way in checks: with the frames
            // turned off, playing an episode still wrote one to the cache and left it there.
            if (!features.episodeFrames().get()) return@withContext false
            val bitmap = runCatching { BitmapFactory.decodeFile(image.absolutePath) }.getOrNull()
                ?: return@withContext false
            // A frame of the opening that is still black is no better than the cover: it is dropped
            // and the frame already there, if any, stays.
            if (isBlack(bitmap)) {
                bitmap.recycle()
                return@withContext false
            }
            val saved = saveFrame(context, episodeId, bitmap)
            bitmap.recycle()
            saved
        }

    private fun startWorkers() {
        if (!started.compareAndSet(false, true)) return
        repeat(PARALLEL) {
            scope.launch {
                while (true) {
                    val id = nextId()
                    if (id == null) {
                        signal.receive()
                        continue
                    }
                    val job = jobs.remove(id) ?: continue
                    val context = appContext
                    try {
                        if (context != null) withTimeoutOrNull(TIMEOUT_MS) { generate(context, job) }
                    } catch (e: Exception) {
                        logcat(LogPriority.DEBUG, e) { "episode frame: ${job.episode.id} could not be made" }
                    } finally {
                        synchronized(lock) { queued.remove(id) }
                    }
                }
            }
        }
    }

    private fun nextId(): Long? = synchronized(lock) {
        first.removeFirstOrNull() ?: rest.removeFirstOrNull()
    }

    private suspend fun generate(context: Context, job: Job) {
        val id = job.episode.id
        if (cached(context, id) != null) return
        val bitmap = frameFor(context, job.anime, job.episode)
        if (bitmap == null) {
            recordFailure(context, id)
            return
        }
        val saved = saveFrame(context, id, bitmap)
        bitmap.recycle()
        if (!saved) recordFailure(context, id)
    }

    private fun recordFailure(context: Context, episodeId: Long) {
        val count = failures.merge(episodeId, 1, Int::plus) ?: 1
        if (count >= MAX_FAILS && gaveUp.add(episodeId)) {
            logcat(LogPriority.DEBUG) {
                "episode frame: episode $episodeId has no frame after $count tries, the cover stays"
            }
            // Written once, when the episode is given up on, so the next start reads it instead of
            // paying for the same segments again.
            runCatching { noneFileFor(context, episodeId).writeText("") }
            askedNow.add(episodeId)
        }
    }

    private fun saveFrame(context: Context, episodeId: Long, bitmap: Bitmap): Boolean {
        val scaled = scale(bitmap)
        val saved = runCatching {
            fileFor(context, episodeId).outputStream().use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
            }
        }.isSuccess
        if (scaled !== bitmap) scaled.recycle()
        if (saved) {
            known.add(episodeId)
            prune(context)
            _version.update { it + 1 }
        }
        return saved
    }

    /** A frame as wide as a row ever draws it, and no wider. */
    private fun scale(bitmap: Bitmap): Bitmap {
        val width = bitmap.width
        if (width <= TARGET_WIDTH || width <= 0) return bitmap
        val height = (bitmap.height.toFloat() * TARGET_WIDTH / width).toInt().coerceAtLeast(1)
        return runCatching { Bitmap.createScaledBitmap(bitmap, TARGET_WIDTH, height, true) }
            .getOrDefault(bitmap)
    }

    private suspend fun frameFor(context: Context, anime: Anime, episode: Episode): Bitmap? {
        downloadedFile(context, anime, episode)?.let { file ->
            frameOfFile(file)?.let { return it }
        }
        val source = runCatching { Injekt.get<AnimeSourceManager>().get(anime.source) }.getOrNull()
            ?: return null
        val video = videoFor(source, episode) ?: return null
        val client = (source as? AnimeHttpSource)?.client ?: Injekt.get<NetworkHelper>().client
        val headers = headersFor(source, video)
        return if (isPlaylist(video.videoUrl)) {
            frameOfPlaylist(client, video.videoUrl, headers)
        } else {
            frameOfUrl(video.videoUrl, headers)
        }
    }

    /** The episode's own file, when it is downloaded on this phone. */
    private fun downloadedFile(context: Context, anime: Anime, episode: Episode): File? = runCatching {
        val provider = Injekt.get<AnimeDownloadProvider>()
        val source = Injekt.get<AnimeSourceManager>().get(anime.source) ?: return@runCatching null
        val dir = provider.findEpisodeDir(
            episode.name,
            episode.scanlator,
            anime.title,
            source,
        ) ?: return@runCatching null
        dir.listFiles()?.maxByOrNull { it.length() }?.filePath?.let(::File)
    }.getOrNull()

    private suspend fun videoFor(
        source: AnimeSource,
        episode: Episode,
    ): Video? = runCatching {
        val hosters = source.getHosterList(episode.toSEpisode())
        val videos: List<Video> = hosters.firstOrNull()?.let { source.getVideoList(it) }.orEmpty()
        videos.firstOrNull { it.videoUrl.startsWith("http") }
    }.getOrNull()

    /**
     * The headers the extension itself would send. Without them a host behind a referer check or
     * Cloudflare answers the app with a refusal, and a refused stream is a frame that never comes.
     */
    private fun headersFor(
        source: AnimeSource,
        video: Video,
    ): Headers {
        val builder = Headers.Builder()
        runCatching { (source as? AnimeHttpSource)?.headers }.getOrNull()?.let { sourceHeaders ->
            for (index in 0 until sourceHeaders.size) builder.add(sourceHeaders.name(index), sourceHeaders.value(index))
        }
        video.headers?.let { videoHeaders ->
            for (index in 0 until videoHeaders.size) builder.set(videoHeaders.name(index), videoHeaders.value(index))
        }
        if (builder.get("User-Agent").isNullOrBlank()) {
            runCatching { (source as? AnimeHttpSource)?.headers?.get("User-Agent") }.getOrNull()
                ?.let { builder.set("User-Agent", it) }
        }
        return builder.build()
    }

    /** A frame out of a file on the phone, trying each timestamp until one is not black. */
    private fun frameOfFile(file: File): Bitmap? = withRetriever { retriever ->
        retriever.setDataSource(file.absolutePath)
        bestFrame(retriever)
    }

    /** A frame out of a plain video link: the retriever asks the server for what it needs itself. */
    private fun frameOfUrl(url: String, headers: Headers): Bitmap? = withRetriever { retriever ->
        retriever.setDataSource(url, headers.toMapOfStrings())
        bestFrame(retriever)
    }

    private fun withRetriever(block: (MediaMetadataRetriever) -> Bitmap?): Bitmap? = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            block(retriever)
        } finally {
            runCatching { retriever.release() }
        }
    }.onFailure { logcat(LogPriority.DEBUG, it) { "episode frame: no frame in the video" } }
        .getOrNull()

    private fun bestFrame(retriever: MediaMetadataRetriever): Bitmap? {
        for (at in TRIES_MS) {
            val frame = runCatching {
                retriever.getFrameAtTime(at * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }.getOrNull() ?: continue
            if (!isBlack(frame)) return frame
            frame.recycle()
        }
        return null
    }

    /**
     * A frame out of a playlist: the segment that holds the moment is read, not the whole episode.
     * A playlist is a list of segments with their lengths, so the moment is a segment number and
     * the price of one frame is one segment.
     */
    private suspend fun frameOfPlaylist(
        client: OkHttpClient,
        playlistUrl: String,
        headers: Headers,
    ): Bitmap? = withContext(Dispatchers.IO) {
        val playlist = fetchText(client, playlistUrl, headers) ?: return@withContext null
        val variant = variantOf(playlist)
        val media = if (variant != null) {
            fetchText(client, resolve(playlistUrl, variant), headers) ?: return@withContext null
        } else {
            playlist
        }
        val base = if (variant != null) resolve(playlistUrl, variant) else playlistUrl
        val segments = segmentsOf(media)
        if (segments.isEmpty()) return@withContext null
        val init = initOf(media)?.let { resolve(base, it) }
        val context = appContext ?: return@withContext null
        for (at in TRIES_MS) {
            val segment = segmentAt(segments, at) ?: continue
            val file = runCatching {
                File.createTempFile("episode-segment", ".ts", File(context.cacheDir, DIR).apply { mkdirs() })
            }.getOrNull() ?: return@withContext null
            val written = runCatching {
                file.outputStream().use { out ->
                    (init == null || appendTo(client, init, headers, out)) &&
                        appendTo(client, resolve(base, segment.uri), headers, out)
                }
            }.getOrDefault(false)
            if (!written) {
                file.delete()
                continue
            }
            val frame = frameOfSegment(file)
            file.delete()
            if (frame != null) return@withContext frame
        }
        null
    }

    private fun frameOfSegment(file: File): Bitmap? = withRetriever { retriever ->
        retriever.setDataSource(file.absolutePath)
        val frame = runCatching {
            retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        }.getOrNull()
        if (frame != null && isBlack(frame)) {
            frame.recycle()
            // The first frame of a segment can be the cut, so a second inside it is tried as well.
            runCatching {
                retriever.getFrameAtTime(2_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }.getOrNull()?.takeIf { !isBlack(it) }
        } else {
            frame
        }
    }

    /** A frame that is nearly all black is no picture: the row would be a black rectangle. */
    private fun isBlack(bitmap: Bitmap): Boolean = runCatching {
        val small = Bitmap.createScaledBitmap(bitmap, 8, 8, true)
        var total = 0.0
        for (x in 0 until 8) {
            for (y in 0 until 8) {
                val pixel = small.getPixel(x, y)
                val red = (pixel shr 16) and 0xFF
                val green = (pixel shr 8) and 0xFF
                val blue = pixel and 0xFF
                total += 0.299 * red + 0.587 * green + 0.114 * blue
            }
        }
        if (small !== bitmap) small.recycle()
        total / 64.0 < BLACK_LUMA
    }.getOrDefault(false)

    private fun isPlaylist(url: String): Boolean =
        url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)

    private fun resolve(base: String, relative: String): String = runCatching {
        base.toHttpUrlOrNull()?.resolve(relative)?.toString()
    }.getOrNull() ?: relative

    private fun variantOf(playlist: String): String? {
        val lines = playlist.lines()
        val index = lines.indexOfFirst { it.startsWith("#EXT-X-STREAM-INF") }
        if (index < 0) return null
        return lines.drop(index + 1)
            .firstOrNull { it.isNotBlank() && !it.startsWith("#") }
            ?.trim()
    }

    private fun initOf(playlist: String): String? =
        Regex("""#EXT-X-MAP:URI="([^"]+)"""").find(playlist)?.groupValues?.getOrNull(1)

    private fun segmentsOf(playlist: String): List<Segment> {
        val segments = mutableListOf<Segment>()
        var start = 0L
        var length = 0.0
        playlist.lineSequence().forEach { raw ->
            val line = raw.trim()
            when {
                line.startsWith("#EXTINF:") -> {
                    length = line.removePrefix("#EXTINF:").substringBefore(',').toDoubleOrNull() ?: 0.0
                }
                line.isNotEmpty() && !line.startsWith("#") -> {
                    segments += Segment(line, start)
                    start += (length * 1000).toLong()
                    length = 0.0
                }
            }
        }
        return segments
    }

    /** The segment that holds [atMs], or the last one when the episode is shorter than that. */
    private fun segmentAt(segments: List<Segment>, atMs: Long): Segment? =
        segments.lastOrNull { it.startMs <= atMs } ?: segments.firstOrNull()

    private fun fetchText(client: OkHttpClient, url: String, headers: Headers): String? = runCatching {
        val request = Request.Builder().url(url).apply { header("Accept-Encoding", "identity") }
        headers.toRequestHeaders(request)
        client.newCall(request.build()).execute().use { response ->
            if (!response.isSuccessful) return@runCatching null
            response.body.string()
        }
    }.getOrNull()

    private fun appendTo(client: OkHttpClient, url: String, headers: Headers, out: OutputStream): Boolean =
        runCatching {
            val request = Request.Builder().url(url).apply { header("Accept-Encoding", "identity") }
            headers.toRequestHeaders(request)
            client.newCall(request.build()).execute().use { response ->
                if (!response.isSuccessful) return@runCatching false
                response.body.byteStream().use { it.copyTo(out) }
                true
            }
        }.getOrDefault(false)

    private fun Headers.toMapOfStrings(): Map<String, String> {
        val map = LinkedHashMap<String, String>(size)
        for (index in 0 until size) map[name(index)] = value(index)
        return map
    }

    private fun Headers.toRequestHeaders(builder: Request.Builder) {
        for (index in 0 until size) builder.header(name(index), value(index))
    }

    /** Keeps the newest frames, by count, by age, and by the room they all take. */
    private fun prune(context: Context) {
        runCatching {
            val files = dir(context).listFiles()?.sortedByDescending { it.lastModified() } ?: return
            val now = System.currentTimeMillis()
            var kept = 0L
            files.forEachIndexed { index, file ->
                val limit = if (file.name.endsWith(".none")) RETRY_MS else KEEP_MS
                val old = now - file.lastModified() > limit
                if (old || index >= KEEP_FILES || kept + file.length() > KEEP_BYTES) {
                    file.delete()
                    // Whatever it removed is no longer known to be there, so the next look stats.
                    known.clear()
                    touched.clear()
                    askedNow.clear()
                } else {
                    kept += file.length()
                }
            }
        }
    }
}
