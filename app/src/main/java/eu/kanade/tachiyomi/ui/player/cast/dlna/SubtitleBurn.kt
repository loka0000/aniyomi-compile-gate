package eu.kanade.tachiyomi.ui.player.cast.dlna

import android.content.Context
import android.net.Uri
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFprobeKit
import eu.kanade.tachiyomi.ui.player.cast.SubtitleText
import eu.kanade.tachiyomi.ui.player.engine.PlayerBufferCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import logcat.LogPriority
import okhttp3.Headers
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * The subtitle a cast is asked to carry.
 *
 * A set is handed a link and nothing else: DLNA has no sidecar subtitle it would read, so the only
 * way a subtitle reaches the screen is inside the picture. [embeddedIndex] is the subtitle track of
 * the file itself, counted from zero among the file's subtitle streams - not the player's own track
 * id, which is mpv's on libmpv and an index only on Media3 - [filePath] a subtitle file the player
 * already opened, and both are null when the player has no subtitle selected at all.
 */
data class CastSubtitle(
    val videoUrl: String,
    val embeddedIndex: Int? = null,
    val filePath: String? = null,
    val fontSize: Int? = null,
) {
    val hasSomething: Boolean get() = embeddedIndex != null || filePath != null
}

/**
 * Where the player says which subtitle it has selected, so a cast can carry it.
 *
 * The cast is started from places that only know the video, and the subtitle is chosen in the
 * player, so the player writes it down here and the cast reads it when it starts. Nothing here
 * outlives the selection it describes: a new video or a cleared selection replaces it.
 */
object CastSubtitleSource {
    @Volatile
    var current: CastSubtitle? = null
}

/**
 * A copy of the episode with the subtitle burned into the picture.
 *
 * Burning is a re-encode of the picture, which is why it is a path of its own and not part of the
 * live stream: a live stream is handed over byte by byte as it is made, and a burned picture cannot
 * be made that way without re-encoding everything ahead of it. So this runs before the set is moved
 * onto it, the set keeps playing what it has meanwhile, and the copy is cached like the sound-only
 * copy is.
 *
 * The sound is re-encoded at the same ceiling the sound copy uses, so a burned cast is not louder
 * than the source either. Everything fails softly: no ffmpeg, a subtitle that cannot be read, a
 * process that fails - the cast stays on the original stream with no subtitle and says so.
 */
object SubtitleBurn {
    /** The size libass draws at for a scale of 1, and the bounds the panel offers around it. */
    private const val BASE_FONT_SIZE = 22
    private const val MIN_FONT_SIZE = 12
    private const val MAX_FONT_SIZE = 64

    /**
     * The size a burn draws at, from the player's own subtitle scale.
     *
     * The scale is what both engines honour, and 1.0 is the ordinary size. It was never passed to
     * the burn, so every television drew the 22 the code names while the phone drew the size he set.
     */
    fun fontSizeFor(scale: Float): Int =
        (BASE_FONT_SIZE * scale).roundToInt().coerceIn(MIN_FONT_SIZE, MAX_FONT_SIZE)


    private const val DIR = "cast-subs"

    /** The most the burned copies may take between casts. */
    private const val KEEP_BYTES = 2L * 1024 * 1024 * 1024

    private const val KEEP_COPIES = 4

    private const val KEEP_MS = 3 * 24 * 60 * 60 * 1000L

    private const val AUDIO_BITRATE = 160_000

    /** The font the burned picture is drawn with, and the folder libass reads it from. */
    private const val FONT_ASSET_DIR = "fonts"

    private const val FONT_FILE = "NotoSansArabic-Regular.ttf"

    private const val FONT_LICENSE = "NotoSansArabic-LICENSE.txt"

    private const val FONT_FAMILY = "Noto Sans Arabic"

    /** How much of an embedded track is read to see whether there is text in it at all. */
    private const val SAMPLE_SECONDS = 300

    /** The most of a subtitle file that is read to look for text. */
    private const val SUBTITLE_READ_BYTES = 4 * 1024 * 1024

    /** Subtitle files that are pictures: nothing to read, and nothing that needs a font. */
    private val BITMAP_FILES = listOf("sup", "sub", "idx", "vob")

    /** Subtitle codecs that are pictures: libass draws text, so these would burn in as nothing. */
    private val BITMAP_CODECS = listOf("hdmv_pgs_subtitle", "dvd_subtitle", "dvb_subtitle", "xsub")

    /**
     * Who holds the one-at-a-time flag: 0 for nobody, otherwise the burn's own id.
     *
     * One number, not a flag beside an id. As two fields they had to be set and cleared together,
     * and the wait loop read the id while the completion callback cleared only the flag: a burn
     * that succeeded left its id behind, so its own wait never saw it end, spun to the 45 minute
     * cap and returned null - the burned copy was written and thrown away. A single value cannot
     * disagree with itself.
     */
    private val holder = AtomicLong(0L)

    private val burnCount = AtomicLong(0L)

    /** Guards the read and the take together, so two burns cannot both see it free. */
    private val burnLock = Any()

    /** Takes the one-at-a-time slot, or null when another burn holds it. */
    private fun takeRunning(): Long? = synchronized(burnLock) {
        if (holder.get() != 0L) return null
        val id = burnCount.incrementAndGet()
        holder.set(id)
        id
    }

    private fun releaseRunning(id: Long) {
        synchronized(burnLock) { holder.compareAndSet(id, 0L) }
    }

    /** True while [id] still holds the slot, which is false the moment its burn has finished. */
    private fun holding(id: Long): Boolean = holder.get() == id

    /** Where a burned copy lives between casts. */
    private fun dir(context: Context): File = File(context.filesDir, DIR).apply { mkdirs() }

    /**
     * The name a copy is kept under.
     *
     * Not the link as it stands: a source that signs its links hands out a new one on every
     * resolve, and a key that carried the token would never be found again, so the same episode
     * would be re-encoded for every cast. The address is taken the way the player's own buffer
     * takes it - without the query and without a segment that is only a signature - so both agree
     * on what the same file is.
     */
    private fun key(subtitle: CastSubtitle, levelPercent: Int, episodeId: Long): String {
        val address = PlayerBufferCache.keyOf(subtitle.videoUrl)
        // The level is part of the name: a copy made at 50% is not the copy for 100%, and reusing it
        // would hand the set a file that is quiet at a level he has moved on from.
        // The episode is part of the name for the same reason as the audio copy: the cleaned
        // address is not an identity when a source signs its links in the path, and two episodes
        // would then share one burned file.
        // The size is part of the name too: a copy burned at the old size is not the copy for the
        // size he has moved to, and it would be reused and look wrong.
        val raw = "$address|${subtitle.embeddedIndex}|${subtitle.filePath}|$levelPercent|$episodeId|${subtitle.fontSize}"
        val digest = MessageDigest.getInstance("SHA-1").digest(raw.toByteArray())
        return digest.joinToString("") { String.format(java.util.Locale.ROOT, "%02x", it) }.take(16)
    }

    /** The copy already made for this subtitle, or null. */
    fun cachedFile(
        context: Context,
        subtitle: CastSubtitle,
        levelPercent: Int = 100,
        episodeId: Long = 0L,
    ): File? {
        val file = File(dir(context), "${key(subtitle, levelPercent, episodeId)}.mp4")
        return file.takeIf { it.length() > 0L }?.also {
            runCatching { it.setLastModified(System.currentTimeMillis()) }
        }
    }

    /**
     * Makes the burned copy, or returns null when it cannot be made.
     *
     * @param headers what the player sends this source, when the source asks for it: a link that
     * only answers with its Referer or its cookie is not read by ffmpeg without them, and the burn
     * used to fail there without saying so.
     * @param onProgress how far the encode has got, from 0 to 1 when it can be measured, and -1
     * when it cannot: a streamed or content:// video has no length to measure against and no size to
     * read, and reporting nothing at all left a caller's bar sitting at zero for the whole burn
     * instead of showing that the work is running without a figure.
     */
    suspend fun await(
        context: Context,
        subtitle: CastSubtitle,
        headers: Headers? = null,
        levelPercent: Int = 100,
        episodeId: Long = 0L,
        onProgress: (Float) -> Unit = {},
        /** True when the cast this burn is for has been closed under it. */
        isCancelled: () -> Boolean = { false },
    ): File? = withContext(Dispatchers.IO) {
        if (!subtitle.hasSomething) return@withContext null
        val level = levelPercent.coerceIn(1, 100)
        cachedFile(context, subtitle, level, episodeId)?.let { return@withContext it }
        // One burn at a time: a second one on a phone that is already encoding is what makes both
        // of them useless.
        // The flag belongs to this burn: the completion callback runs on ffmpeg's own thread and can
        // land after this one returned and the next one started, and it used to release that one's
        // flag. A burn only ever releases the flag it took.
        val burnId = takeRunning() ?: return@withContext null
        // The running burn, so a cast that ends can stop it: the flag below only stops the waiting.
        var burnSessionId: Long? = null
        val target = File(dir(context), "${key(subtitle, level, episodeId)}.mp4")
        val partial = File(dir(context), "${key(subtitle, level, episodeId)}.part.mp4")
        try {
            // Where ffmpeg is told to read the video. A content:// address - a video in the
            // downloads folder is one - is not something ffmpeg can open at all, so it is handed a
            // token for a file this app has already opened instead.
            val input = inputFor(context, subtitle.videoUrl) ?: return@withContext null
            val filter = subtitleFilter(context, subtitle, input) ?: return@withContext null
            // A burn over a track with nothing to draw finishes green and hands the set a picture
            // with no subtitle on it - the cast then says it carried the subtitle and he waits for
            // one that never comes. Read before the encode, not after.
            if (!canDraw(context, subtitle, input, headers)) {
                logcat(LogPriority.WARN) { "cast subtitles: the selected subtitle has nothing to draw" }
                return@withContext null
            }
            val command = buildList {
                add("-y")
                // Only a link takes headers: they are an option of ffmpeg's own network reader, and
                // asking for them on a file is a command ffmpeg refuses outright. A file on this
                // phone needs none anyway.
                if (input.startsWith("http")) {
                    // Unquoted: this list goes to ffmpeg as an array, and that call strips nothing.
                    headerArgument(headers, quoted = false)?.let { addAll(listOf("-headers", it)) }
                }
                add("-i")
                add(tokenOf(input, quoted = false))
                add("-vf")
                add(filter)
                // The picture has to be re-encoded for the subtitle to be in it; veryfast keeps that
                // affordable on a phone that is also serving the stream.
                addAll(listOf("-c:v", "libx264", "-preset", "veryfast", "-crf", "23"))
                // The level he set is in the copy's own sound: the set is moved onto this file and
                // off the stream this phone was making, so a copy without it would turn the sound
                // back up under a bar that still says it is down.
                if (level < 100) addAll(listOf("-af", "volume=${level / 100.0}"))
                addAll(listOf("-c:a", "aac", "-b:a", AUDIO_BITRATE.toString()))
                addAll(listOf("-movflags", "+faststart"))
                add(partial.absolutePath)
            }

            // How far the burn has got, as ffmpeg itself reports it: the encode writes a file whose
            // size says nothing about when it will end, and for a streamed or content:// video there
            // is no file to measure at all - the bar sat at zero for the whole burn.
            // Written from ffmpeg's own thread and read from the loop below, so it is an atomic and
            // not a plain local: @Volatile is not a target a local variable has.
            val doneMs = AtomicLong(0L)
            val totalMs = durationMsOf(context, subtitle, headers)
            // The arguments as an array, not one joined string: ffmpeg-kit splits a string itself
            // and throws the quotes away, so the single quotes around force_style never reached
            // ffmpeg - the first comma in it ended the subtitles filter, "FontSize=22" was read as a
            // filter name and every burn failed with "Error parsing filterchain". Handed the
            // arguments as they are, the quotes survive and libass reads the style.
            val session = FFmpegKit.executeWithArgumentsAsync(
                command.toTypedArray(),
                { session ->
                    val failed = session.returnCode?.isValueSuccess != true
                    if (!failed) {
                        runCatching {
                            if (target.exists()) target.delete()
                            partial.renameTo(target)
                        }
                    } else {
                        // The code and nothing else: the command carries the link, and a link with a
                        // token in it has no place in a log.
                        logcat(LogPriority.WARN) { "cast subtitles: the burn failed (${session.returnCode?.value})" }
                        runCatching { partial.delete() }
                    }
                    releaseRunning(burnId)
                },
                null,
            ) { statistics ->
                // FFmpegKit reports time as a Double.
                doneMs.set(statistics.time.toLong())
            }
            burnSessionId = session.sessionId
            var waited = 0L
            // Its own burn, not the process-wide flag: a later burn taking the flag while this one
            // was still waiting ended this wait and returned null for a burn that was still running.
            // The cast can end while this runs - he presses stop during a burn of a whole episode -
            // and the wait used to run to the 45 minute cap: the stop was queued behind the burn
            // because the burn runs under the session's own lock.
            while (holding(burnId) && waited < BURN_TIMEOUT_MS && !isCancelled()) {
                kotlinx.coroutines.delay(1_000)
                waited += 1_000
                val measurable = totalMs > 0L || expectedBytes(subtitle) > 1f
                val done = if (totalMs > 0L) {
                    doneMs.get().toFloat() / totalMs
                } else if (partial.exists() && measurable) {
                    partial.length().toFloat() / expectedBytes(subtitle)
                } else {
                    -1f
                }
                if (done in 0f..1f) {
                    onProgress(done.coerceIn(0f, 0.99f))
                } else if (!measurable) {
                    // Nothing to measure against: said out loud rather than as silence, so the caller
                    // can draw a bar that is moving without a figure.
                    onProgress(-1f)
                }
            }
            if (holding(burnId)) {
                FFmpegKit.cancel(session.sessionId)
                releaseRunning(burnId)
                runCatching { partial.delete() }
                return@withContext null
            }
            target.takeIf { it.length() > 0L }?.also { prune(context) }
        } catch (e: Exception) {
            // The coroutine is cancelled when the cast ends or another series is opened, and the
            // flag alone left ffmpeg re-encoding the whole episode at full CPU with the screen off
            // for up to the 45 minute cap - and, because the flag was reset, a second burn could
            // start beside it. The session is cancelled here the same way the timeout path does.
            runCatching { burnSessionId?.let { FFmpegKit.cancel(it) } }
            logcat(LogPriority.WARN, e) { "cast subtitles: the burn could not run" }
            releaseRunning(burnId)
            runCatching { partial.delete() }
            null
        } finally {
            // Every way out of this function releases the one-at-a-time flag. Two early returns
            // inside the try did not, and the flag is process-wide: one burn that could not open its
            // input - a content:// download ffmpeg cannot tokenize, the case this feature is most
            // useful for - turned every later burn in the process into an immediate null, silently,
            // until the app was killed.
            releaseRunning(burnId)
        }
    }

    /**
     * The address ffmpeg is given for the video.
     *
     * A content:// address cannot be opened by ffmpeg at all: it is a file this app is allowed to
     * read through the resolver, not a path. ffmpeg-kit keeps a reader for exactly that case - the
     * file is opened here and ffmpeg is handed a token for the open handle - which is what the
     * downloader already uses for its own files. A file:// address is handed over as the path it
     * holds, and a link is handed over as it is.
     */
    private fun inputFor(context: Context, url: String): String? {
        val resolved = when {
            url.startsWith("content://") -> runCatching {
                FFmpegKitConfig.getSafParameter(context, Uri.parse(url), "r")
            }.getOrNull()
            url.startsWith("file://") -> Uri.parse(url).path
            else -> url
        }
        if (resolved.isNullOrBlank()) {
            // The scheme, never the address: the address of a download is a private path and the
            // address of a link can carry a token.
            logcat(LogPriority.WARN) { "cast subtitles: ffmpeg cannot open a ${url.substringBefore(':')} video" }
            return null
        }
        return resolved
    }

    /**
     * The headers as ffmpeg takes them, or null when there are none.
     *
     * ffmpeg reads them from one value with a line break between the headers. [quoted] says whether
     * that value has to survive a command string that is split afterwards: the two probes build a
     * string and are split, so they need the quotes. The burn hands ffmpeg an argument array, and
     * that call does not split or unquote anything - a quoted header line reached the server
     * starting with an apostrophe, the CDN answered 400, and every burn of a link with headers
     * failed. A quote inside a value is dropped either way, so it cannot end the value early.
     */
    private fun headerArgument(headers: Headers?, quoted: Boolean = true): String? {
        if (headers == null || headers.size == 0) return null
        val lines = (0 until headers.size).joinToString("\r\n") { index ->
            "${headers.name(index)}: ${headers.value(index)}"
        }
        if (lines.isBlank()) return null
        val clean = lines.replace("'", "")
        return if (quoted) "'$clean\r\n'" else "$clean\r\n"
    }

    /**
     * A value as one word of the command: quoted only when it holds a space, and only when the
     * command is a string that is split afterwards. In an array it is already one word.
     */
    private fun tokenOf(value: String, quoted: Boolean = true): String = when {
        !quoted -> value.replace("'", "")
        value.any { it == ' ' } -> "'${value.replace("'", "")}'"
        else -> value
    }

    /**
     * How long the video is, so the burn's own clock can be read as a fraction of it.
     *
     * Read from the file or the stream itself, which is the only thing that knows: the bytes on the
     * phone are a size, not a length.
     */
    private fun durationMsOf(context: Context, subtitle: CastSubtitle, headers: Headers?): Long {
        val retriever = android.media.MediaMetadataRetriever()
        return runCatching {
            val url = subtitle.videoUrl
            when {
                url.startsWith("content://") -> retriever.setDataSource(context, Uri.parse(url))
                url.startsWith("file://") -> retriever.setDataSource(url.removePrefix("file://"))
                else -> retriever.setDataSource(
                    url,
                    (0 until (headers?.size ?: 0)).associate { headers!!.name(it) to headers.value(it) },
                )
            }
            retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
        }.getOrDefault(0L).also { runCatching { retriever.release() } }
    }

    /** A rough size to measure the encode against, so the bar can move while it runs. */
    private fun expectedBytes(subtitle: CastSubtitle): Float {
        val source = File(subtitle.videoUrl.removePrefix("file://")).length()
        return if (source > 0L) source.toFloat() else 1f
    }

    /**
     * The ffmpeg filter that draws the subtitle into the picture.
     *
     * The style follows the bar the player already has: its size and its place on the screen, so a
     * burned subtitle sits where he put the one he watches on the phone.
     */
    private fun subtitleFilter(context: Context, subtitle: CastSubtitle, input: String): String? {
        val source = when {
            subtitle.filePath != null -> subtitle.filePath
            // A track of the file itself is read from the same place the picture is read from.
            subtitle.embeddedIndex != null -> input
            else -> return null
        }
        val index = subtitle.embeddedIndex?.let { ":si=$it" } ?: ""
        // ffmpeg's subtitle reader assumes UTF-8 and refuses anything else unless it is told, so an
        // Arabic .srt in Windows-1256 failed the whole burn ("Invalid UTF-8 in decoded subtitles
        // text") and the cast played with no subtitle at all. The charset the app detected goes into
        // the filter, and a UTF-8 file needs nothing said.
        val charset = subtitle.filePath
            ?.let { path -> runCatching { SubtitleText.charsetOf(File(path)) }.getOrNull() }
            ?.takeIf { it != "UTF-8" }
            ?.let { ":charenc=$it" }
            ?: ""
        val size = subtitle.fontSize?.coerceIn(MIN_FONT_SIZE, MAX_FONT_SIZE) ?: BASE_FONT_SIZE
        // The font travels with the app and the style names it: the encoder has none of the phone's
        // fonts, so an Arabic subtitle was drawn in whatever it fell back to - empty boxes for the
        // letters it had no glyph for - and the burn looked like a subtitle that had not been
        // carried. libass reads a folder, not an asset, so the font is unpacked first.
        val fonts = fontDir(context)?.let { ":fontsdir='${escapeFilterPath(it.absolutePath)}'" } ?: ""
        return "subtitles='${escapeFilterPath(source)}'$index$charset$fonts" +
            ":force_style='FontName=$FONT_FAMILY,FontSize=$size,Outline=1,Shadow=0'"
    }

    /** A path as ffmpeg's own filter syntax takes it: a colon or a quote would end the filter. */
    private fun escapeFilterPath(path: String): String = path
        .replace("\\", "\\\\")
        .replace(":", "\\:")
        .replace("'", "\\'")

    /**
     * The folder libass reads its fonts from, unpacked from the app's assets.
     *
     * Unpacked once and kept: the file is the same one every burn, and copying a quarter of a
     * megabyte before every cast would be work for nothing.
     */
    private fun fontDir(context: Context): File? {
        val dir = File(dir(context), FONT_ASSET_DIR)
        val font = File(dir, FONT_FILE)
        if (font.length() > 0L) return dir
        return runCatching {
            dir.mkdirs()
            listOf(FONT_FILE, FONT_LICENSE).forEach { name ->
                val target = File(dir, name)
                context.assets.open("$FONT_ASSET_DIR/$name").use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
            }
            dir.takeIf { font.length() > 0L }
        }.getOrNull()
    }

    /**
     * Whether the chosen subtitle has something to draw.
     *
     * What cannot be judged is not failed: a probe that does not answer, or a file that cannot be
     * read, leaves the burn to run as it did before.
     */
    private suspend fun canDraw(
        context: Context,
        subtitle: CastSubtitle,
        input: String,
        headers: Headers?,
    ): Boolean {
        val file = subtitle.filePath
        if (file != null) {
            val extension = file.substringAfterLast('.', "")
            if (BITMAP_FILES.any { it.equals(extension, ignoreCase = true) }) return true
            val text = runCatching { readSubtitleFile(context, file) }.getOrNull() ?: return true
            return textDraws(text.text)
        }
        val index = subtitle.embeddedIndex ?: return false
        val codec = subtitleCodec(input, headers, index) ?: return true
        if (BITMAP_CODECS.any { codec.startsWith(it) }) return false
        val sample = sampleSubtitle(context, input, headers, index) ?: return true
        if (textDraws(sample)) return true
        // Nothing in the first minutes is not an empty track: a film can open on five silent
        // minutes and talk for the next hour, and the burn was refused on that sample alone. A
        // second sample from the middle of the episode decides before it is refused.
        val middle = durationMsOf(context, subtitle, headers) / 2_000L
        if (middle <= SAMPLE_SECONDS) return false
        val later = sampleSubtitle(context, input, headers, index, startSeconds = middle) ?: return true
        return textDraws(later)
    }

    /** A subtitle file's text, whichever way it is addressed. */
    private fun readSubtitleFile(context: Context, file: String): SubtitleText.Subtitle? {
        val stream = when {
            file.startsWith("content://") -> context.contentResolver.openInputStream(Uri.parse(file))
            else -> File(file.removePrefix("file://")).inputStream()
        } ?: return null
        return stream.use { input ->
            val bytes = ByteArray(SUBTITLE_READ_BYTES)
            var read = 0
            while (read < bytes.size) {
                val count = input.read(bytes, read, bytes.size - read)
                if (count <= 0) break
                read += count
            }
            // The same picked file the cast path reads, so the same rule applies: the charset it is
            // written in, not UTF-8 assumed.
            SubtitleText.decode(bytes, read)
        }
    }

    /** Whether a subtitle's text holds at least one cue that puts something on the screen. */
    private fun textDraws(text: String): Boolean = text.lineSequence().any { raw ->
        var line = raw.trim()
        // Structure, not speech: a section header, a comment, a WebVTT marker, a cue's number, or
        // its timing.
        if (line.isEmpty()) return@any false
        if (line.startsWith("[") && line.endsWith("]")) return@any false
        if (line.startsWith(";")) return@any false
        if (line.startsWith("WEBVTT")) return@any false
        if (line.all { it.isDigit() }) return@any false
        if (line.contains("-->")) return@any false
        // An event line of an ASS file carries nine fields before the text it draws.
        if (line.startsWith("Dialogue:", ignoreCase = true)) {
            var commas = 0
            var cut = 0
            line.forEachIndexed { index, character ->
                if (character == ',' && commas < 9) {
                    commas++
                    cut = index + 1
                }
            }
            if (commas < 9) return@any false
            line = line.substring(cut)
        }
        // Override tags and markup draw nothing on their own.
        line = line.replace(Regex("\\{[^}]*\\}"), " ").replace(Regex("<[^>]*>"), " ")
        line.any { it.isLetterOrDigit() }
    }

    /** The codec of one subtitle stream of the video, or null when the probe does not say. */
    private suspend fun subtitleCodec(input: String, headers: Headers?, index: Int): String? =
        suspendCancellableCoroutine { continuation ->
            val command = buildList {
                add("-v quiet")
                if (input.startsWith("http")) {
                    headerArgument(headers)?.let { addAll(listOf("-headers", it)) }
                }
                addAll(listOf("-select_streams", "s:$index"))
                addAll(listOf("-show_entries", "stream=codec_name"))
                addAll(listOf("-of", "default=noprint_wrappers=1:nokey=1"))
                add(tokenOf(input))
            }.joinToString(" ")
            val session = FFprobeKit.executeWithArgumentsAsync(FFmpegKitConfig.parseArguments(command)) {
                val codec = if (it.returnCode?.isValueSuccess == true) {
                    it.output.lineSequence().map(String::trim).firstOrNull { line -> line.isNotEmpty() }
                } else {
                    null
                }
                continuation.resume(codec)
            }
            continuation.invokeOnCancellation { runCatching { session.cancel() } }
        }

    /** The first minutes of an embedded track as text, or null when they cannot be read. */
    private suspend fun sampleSubtitle(
        context: Context,
        input: String,
        headers: Headers?,
        index: Int,
        startSeconds: Long = 0L,
    ): String? {
        val sample = File(context.cacheDir, "cast-sub-sample-${System.nanoTime()}.srt")
        return try {
            val command = buildList {
                add("-y -v quiet")
                if (input.startsWith("http")) {
                    headerArgument(headers)?.let { addAll(listOf("-headers", it)) }
                }
                // A sample from the middle seeks on the input, which is what makes it cheap: the
                // decoder skips ahead instead of reading the first half hour.
                if (startSeconds > 0L) addAll(listOf("-ss", startSeconds.toString()))
                addAll(listOf("-i", tokenOf(input)))
                addAll(listOf("-map", "0:s:$index"))
                // A sample, not the episode: five minutes of a dialogue track say whether there is
                // text in it, and reading the whole file here would read it twice before the burn.
                addAll(listOf("-t", SAMPLE_SECONDS.toString()))
                addAll(listOf("-f", "srt"))
                add(sample.absolutePath)
            }.joinToString(" ")
            val read = suspendCancellableCoroutine { continuation ->
                val session = FFmpegKit.executeAsync(
                    command,
                    { done -> continuation.resume(done.returnCode?.isValueSuccess == true) },
                    null,
                )
                continuation.invokeOnCancellation { runCatching { FFmpegKit.cancel(session.sessionId) } }
            }
            sample.takeIf { read && it.length() > 0L }?.let { SubtitleText.read(it).text }
        } finally {
            runCatching { sample.delete() }
        }
    }

    /** Keeps the newest burned copies, and drops the rest so the cache has a bound. */
    private fun prune(context: Context) {
        runCatching {
            val files = dir(context).listFiles()?.sortedByDescending { it.lastModified() } ?: return
            val now = System.currentTimeMillis()
            var kept = 0L
            files.forEachIndexed { index, file ->
                val old = now - file.lastModified() > KEEP_MS
                if (old || index >= KEEP_COPIES || kept + file.length() > KEEP_BYTES) {
                    file.delete()
                } else {
                    kept += file.length()
                }
            }
        }
    }

    private const val BURN_TIMEOUT_MS = 45 * 60 * 1000L
}
