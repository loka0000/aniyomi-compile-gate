package eu.kanade.tachiyomi.data.download.anime

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.io.File

/**
 * One span of bytes that is already written to a partial file.
 */
@Serializable
data class ByteRangePart(val start: Long, val end: Long) {
    val length: Long get() = end - start + 1
}

/**
 * How far a download has got, so it can carry on from there after a dropped connection, a pause or
 * an app restart instead of starting the file again.
 *
 * [fingerprint] says which file the bytes belong to. It is the quality title plus the URL path
 * without the query string, because a source hands out a fresh signed query every time and the
 * same episode has to keep matching its own partial file.
 */
@Serializable
data class PartialDownloadState(
    val fingerprint: String = "",
    /**
     * Which playlist the saved segments belong to, when the download is a playlist.
     *
     * Its own field, not part of [fingerprint]: the fingerprint is also what the play-while-
     * downloading path compares against, and a value carrying a suffix there never matched, so a
     * download already on the phone was refused as "another rendition" every time.
     */
    val playlistHash: Int? = null,
    val totalBytes: Long = 0L,
    val etag: String? = null,
    val lastModified: String? = null,
    val ranges: List<ByteRangePart> = emptyList(),
    val segments: List<Int> = emptyList(),
) {
    fun completedBytes(): Long = ranges.sumOf { it.length }

    /** The first byte at or after [start] that still has to be fetched. */
    fun coversFrom(start: Long): Long {
        ranges.forEach { range ->
            if (start in range.start..range.end) return range.end + 1
        }
        return start
    }

    /** Records a finished span, merging it with its neighbours so the map stays small. */
    fun withRange(start: Long, end: Long): PartialDownloadState {
        if (end < start) return this
        val merged = mutableListOf<ByteRangePart>()
        var newStart = start
        var newEnd = end
        ranges.sortedBy { it.start }.forEach { range ->
            when {
                range.end + 1 < newStart -> merged += range
                range.start > newEnd + 1 -> {
                    merged += ByteRangePart(newStart, newEnd)
                    newStart = range.start
                    newEnd = range.end
                }
                else -> {
                    newStart = minOf(newStart, range.start)
                    newEnd = maxOf(newEnd, range.end)
                }
            }
        }
        merged += ByteRangePart(newStart, newEnd)
        return copy(ranges = merged)
    }

    fun withSegment(index: Int): PartialDownloadState =
        if (index in segments) this else copy(segments = (segments + index).sorted())
}

/**
 * Keeps partial downloads in the app's own storage, keyed by episode, so they outlive a restart.
 * The download itself is random access, which the downloads folder (a document provider) cannot
 * do, so the bytes are collected here and copied over once they are complete.
 */
class PartialDownloadStore(
    private val context: Context,
    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    },
) {
    /**
     * App specific external storage when it is there: it is a real directory, so a partial can be
     * written at an offset, and it is normally on the same volume as the downloads folder.
     */
    val rootDir: File
        get() = File(context.getExternalFilesDir(null) ?: context.filesDir, ROOT)

    fun dir(key: String): File = File(rootDir, key)

    fun dataFile(key: String): File = File(dir(key), DATA)

    /**
     * The state of [key], read from its file.
     *
     * The answer is kept against the file's own stamp, because the player asks for it on every read
     * of the partial stream - every 64 KB - and parsing the same JSON again and again for a file
     * that has not changed is work the phone pays for nothing.
     */
    fun load(key: String): PartialDownloadState? {
        return try {
            val file = File(dir(key), STATE)
            if (!file.exists()) return null
            val modified = file.lastModified()
            val length = file.length()
            cached[key]?.let { if (it.modified == modified && it.length == length) return it.state }
            val state = json.decodeFromString<PartialDownloadState>(file.readText())
            if (cached.size > CACHE_KEEP) cached.clear()
            cached[key] = Cached(modified, length, state)
            state
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Could not read the partial download state of $key" }
            null
        }
    }

    /** One parsed state, kept against the stamp of the file it came from. */
    private data class Cached(val modified: Long, val length: Long, val state: PartialDownloadState)

    private val cached = java.util.concurrent.ConcurrentHashMap<String, Cached>()

    fun save(key: String, state: PartialDownloadState) {
        cached.remove(key)
        try {
            val dir = dir(key).apply { mkdirs() }
            val temp = File(dir, "$STATE.tmp")
            temp.writeText(json.encodeToString(state))
            if (!temp.renameTo(File(dir, STATE))) {
                File(dir, STATE).writeText(json.encodeToString(state))
                temp.delete()
            }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Could not save the partial download state of $key" }
        }
    }

    fun clear(key: String) {
        dir(key).deleteRecursively()
    }

    fun clearAll() {
        rootDir.deleteRecursively()
    }

    private companion object {
        const val ROOT = "download_partials"
        const val DATA = "data"
        const val STATE = "state.json"

        /** How many parsed states are kept before the map is emptied. */
        private const val CACHE_KEEP = 16
    }
}

/**
 * Identifies the file a partial belongs to.
 *
 * The quality title plus the file name: a source signs a fresh query string on every link and may
 * even change the path in front of the name, but the name of the file itself stays the same. The
 * size is checked separately before a partial is continued, so a same named file of a different
 * length is still refused.
 */
fun partialFingerprint(videoTitle: String, url: String): String {
    val path = url.substringBefore('?').substringBefore('#')
    // The whole path, not only its last segment. A playlist served as .../1080/index.m3u8 and
    // .../720/index.m3u8 - or .../index.m3u8 and .../playlist.m3u8 - is two different files, and the
    // last segment alone gave them one fingerprint, so a partial fetched for one rendition was
    // served for the other. A segment that is only a signature changes on every resolve, so it is
    // dropped instead of being made part of the identity.
    val cleaned = path.split('/').joinToString("/") { part ->
        if (part.length >= 24 && part.all { it.isLetterOrDigit() || it == '_' || it == '-' }) "_" else part
    }
    return "$videoTitle|$cleaned"
}
