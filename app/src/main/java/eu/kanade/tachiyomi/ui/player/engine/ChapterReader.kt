package eu.kanade.tachiyomi.ui.player.engine

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One chapter found inside the media container. */
data class ContainerChapter(
    val title: String,
    val startSeconds: Float,
)

/**
 * Reads chapters out of the media container itself, because Media3 does not expose them.
 *
 * MP4 is read both ways it carries chapters: the `chpl` (Nero) box, which lives inside `moov/udta`,
 * and a QuickTime chapter track, whose samples are the titles and whose `stco` chunk offsets are
 * absolute positions in the file. MKV is read through its own EBML chapters. Anything else returns
 * an empty list instead of failing, so the player simply shows no chapters for it.
 */
@UnstableApi
object ChapterReader {

    private const val MAX_MOOV_BYTES = 64L * 1024 * 1024

    fun readChapters(context: Context, uri: String, headers: Map<String, String>): List<ContainerChapter> {
        val mp4 = runCatching { readMp4Chapters(context, uri, headers) }.getOrElse { emptyList() }
        if (mp4.isNotEmpty()) return mp4
        return runCatching { readMkvChapters(context, uri, headers) }.getOrElse { emptyList() }
    }

    private fun readMp4Chapters(
        context: Context,
        uri: String,
        headers: Map<String, String>,
    ): List<ContainerChapter> {
        val supported = uri.startsWith("http", ignoreCase = true) ||
            uri.startsWith("file", ignoreCase = true) ||
            uri.startsWith("content", ignoreCase = true)
        if (!supported) {
            return emptyList()
        }

        val factory = DefaultDataSource.Factory(context)
        val moov = readMoov(context, factory, uri, headers)?.first ?: return emptyList()
        val nero = parseChpl(moov)
        if (nero.isNotEmpty()) return nero
        // The other way an MP4 carries chapters: a chapter track of its own, which the `chpl` box
        // above knows nothing about. Files usually carry one or the other.
        return QuickTimeChapters.read(moov) { position, length ->
            readAt(factory, uri, headers, position, length)
        }
    }

    /** Walks the top-level boxes and returns the payload of `moov`, if there is one. */
    private fun readMoov(
        context: Context,
        factory: DataSource.Factory,
        uri: String,
        headers: Map<String, String>,
    ): Pair<ByteArray, Long>? {
        var position = 0L
        repeat(MAX_BOXES) {
            val header = readAt(factory, uri, headers, position, 16) ?: return null
            if (header.size < 8) return null
            val buffer = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
            var size = buffer.int.toLong() and 0xFFFFFFFFL
            val type = String(header, 4, 4, Charsets.US_ASCII)
            var headerSize = 8L
            if (size == 1L) {
                if (header.size < 16) return null
                size = buffer.getLong(8)
                headerSize = 16L
            } else if (size == 0L) {
                return null
            }
            if (type == "moov") {
                val payloadSize = (size - headerSize).coerceAtMost(MAX_MOOV_BYTES)
                if (payloadSize <= 0L) return null
                val payload = readAt(factory, uri, headers, position + headerSize, payloadSize.toInt())
                    ?: return null
                return payload to (position + headerSize)
            }
            position += size
        }
        return null
    }

    private fun readAt(
        factory: DataSource.Factory,
        uri: String,
        headers: Map<String, String>,
        position: Long,
        length: Int,
    ): ByteArray? {
        val dataSource = factory.createDataSource()
        return try {
            val spec = DataSpec.Builder()
                .setUri(uri)
                .setPosition(position)
                .setLength(length.toLong())
                .setHttpRequestHeaders(headers)
                .build()
            dataSource.open(spec)
            val out = ByteArray(length)
            var read = 0
            while (read < length) {
                val count = dataSource.read(out, read, length - read)
                if (count == -1) break
                read += count
            }
            if (read == 0) null else out.copyOf(read)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { dataSource.close() }
        }
    }

    /**
     * Parses the `chpl` box out of a `moov` payload, and out of its `udta` box.
     *
     * The Nero box is written inside `moov/udta`, not at the top of `moov`, so a file that carries
     * its chapters only that way showed none at all. Anything else in `udta` is skipped.
     */
    private fun parseChpl(moov: ByteArray): List<ContainerChapter> = findChpl(moov, 0, moov.size)

    private fun findChpl(data: ByteArray, start: Int, end: Int): List<ContainerChapter> {
        var offset = start
        while (offset + 8 <= end) {
            val buffer = ByteBuffer.wrap(data, offset, end - offset).order(ByteOrder.BIG_ENDIAN)
            val size = buffer.int.toLong() and 0xFFFFFFFFL
            val type = String(data, offset + 4, 4, Charsets.US_ASCII)
            if (size < 8 || offset + size > end) break
            when (type) {
                "chpl" -> return parseChplPayload(data, offset + 8, (offset + size).toInt())
                "udta" -> {
                    val found = findChpl(data, offset + 8, (offset + size).toInt())
                    if (found.isNotEmpty()) return found
                }
            }
            offset += size.toInt()
        }
        return emptyList()
    }

    private fun parseChplPayload(data: ByteArray, start: Int, end: Int): List<ContainerChapter> {
        if (end - start < 5) return emptyList()
        val buffer = ByteBuffer.wrap(data, start, end - start).order(ByteOrder.BIG_ENDIAN)
        val version = buffer.get().toInt() and 0xFF
        buffer.get()
        buffer.get()
        buffer.get()
        if (version == 1) {
            if (buffer.remaining() < 5) return emptyList()
            buffer.int
        }
        if (buffer.remaining() < 1) return emptyList()
        var count = buffer.get().toInt() and 0xFF
        if (count == 0 && buffer.remaining() >= 4) {
            count = buffer.int
        }
        val chapters = mutableListOf<ContainerChapter>()
        repeat(count) {
            if (buffer.remaining() < 9) return@repeat
            val startTime = buffer.long
            val titleLength = buffer.get().toInt() and 0xFF
            if (buffer.remaining() < titleLength) return@repeat
            val titleBytes = ByteArray(titleLength)
            buffer.get(titleBytes)
            val title = String(titleBytes, Charsets.UTF_8).trim()
            chapters.add(
                ContainerChapter(
                    title = title.ifEmpty { "Chapter ${chapters.size + 1}" },
                    startSeconds = (startTime / 10_000_000.0).toFloat(),
                ),
            )
        }
        return chapters.filter { it.startSeconds >= 0f }.sortedBy { it.startSeconds }
    }

    private const val MAX_BOXES = 128

    // ====== Matroska (EBML) ======

    private const val EBML_ID = 0x1A45DFA3L
    private const val SEGMENT_ID = 0x18538067L
    private const val CHAPTERS_ID = 0x1043A770L
    private const val CLUSTER_ID = 0x1F43B675L
    private const val EDITION_ENTRY_ID = 0x45B9L
    private const val CHAPTER_ATOM_ID = 0xB6L
    private const val CHAPTER_TIME_START_ID = 0x91L
    private const val CHAPTER_DISPLAY_ID = 0x80L
    private const val CHAPTER_STRING_ID = 0x85L
    private const val MKV_WINDOW_BYTES = 8 * 1024 * 1024

    private fun readMkvChapters(
        context: Context,
        uri: String,
        headers: Map<String, String>,
    ): List<ContainerChapter> {
        val head = readAt(DefaultDataSource.Factory(context), uri, headers, 0, MKV_WINDOW_BYTES)
            ?: return emptyList()
        if (head.size < 4) return emptyList()
        if ((head[0].toInt() and 0xFF) != 0x1A || (head[1].toInt() and 0xFF) != 0x45) return emptyList()

        var position = 0
        while (position < head.size) {
            val id = readElementId(head, position) ?: return emptyList()
            val size = readElementSize(head, position + id.length) ?: return emptyList()
            val dataStart = position + id.length + size.length
            if (id.value == SEGMENT_ID) {
                val end = (dataStart + size.value).coerceAtMost(head.size.toLong()).toInt()
                return parseMkvSegment(head, dataStart, end)
            }
            val next = dataStart + size.value
            if (next <= position || next >= head.size) return emptyList()
            position = next.toInt()
        }
        return emptyList()
    }

    private fun parseMkvSegment(data: ByteArray, start: Int, end: Int): List<ContainerChapter> {
        var position = start
        while (position < end) {
            val id = readElementId(data, position) ?: return emptyList()
            val size = readElementSize(data, position + id.length) ?: return emptyList()
            val dataStart = position + id.length + size.length
            when (id.value) {
                CHAPTERS_ID -> {
                    val chaptersEnd = (dataStart + size.value).coerceAtMost(end.toLong()).toInt()
                    return parseMkvChapters(data, dataStart, chaptersEnd)
                }
                CLUSTER_ID -> return emptyList()
            }
            val next = dataStart + size.value
            if (next <= position || next >= end) return emptyList()
            position = next.toInt()
        }
        return emptyList()
    }

    private fun parseMkvChapters(data: ByteArray, start: Int, end: Int): List<ContainerChapter> {
        val chapters = mutableListOf<ContainerChapter>()
        var pendingStartSeconds: Float? = null
        var position = start
        while (position < end) {
            val id = readElementId(data, position) ?: break
            val size = readElementSize(data, position + id.length) ?: break
            val dataStart = position + id.length + size.length
            val dataEnd = (dataStart + size.value).coerceAtMost(end.toLong()).toInt()
            when (id.value) {
                CHAPTER_TIME_START_ID -> {
                    val nanoseconds = readUnsigned(data, dataStart, dataEnd)
                    pendingStartSeconds = (nanoseconds / 1_000_000_000.0).toFloat()
                    position = dataEnd
                    continue
                }
                CHAPTER_STRING_ID -> {
                    val title = String(data, dataStart, dataEnd - dataStart, Charsets.UTF_8).trim()
                    val chapterStart = pendingStartSeconds
                    if (chapterStart != null && title.isNotEmpty()) {
                        chapters.add(ContainerChapter(title, chapterStart))
                        pendingStartSeconds = null
                    }
                    position = dataEnd
                    continue
                }
                EDITION_ENTRY_ID, CHAPTER_ATOM_ID, CHAPTER_DISPLAY_ID -> {
                    position = dataStart
                    continue
                }
            }
            if (dataEnd <= position) break
            position = dataEnd
        }
        return chapters.filter { it.startSeconds >= 0f }.sortedBy { it.startSeconds }
    }

    private data class EbmlElement(val value: Long, val length: Int)

    /** Reads an EBML id, keeping the length marker because ids are compared with it. */
    private fun readElementId(data: ByteArray, offset: Int): EbmlElement? {
        if (offset >= data.size) return null
        val first = data[offset].toInt() and 0xFF
        if (first == 0) return null
        var length = 1
        var mask = 0x80
        while (length <= 4 && (first and mask) == 0) {
            mask = mask shr 1
            length++
        }
        if (length > 4 || offset + length > data.size) return null
        var value = 0L
        for (i in 0 until length) {
            value = (value shl 8) or (data[offset + i].toLong() and 0xFF)
        }
        return EbmlElement(value, length)
    }

    /** Reads an EBML size field (the marker bit is stripped). */
    private fun readElementSize(data: ByteArray, offset: Int): EbmlElement? {
        if (offset >= data.size) return null
        val first = data[offset].toInt() and 0xFF
        if (first == 0) return null
        var length = 1
        var mask = 0x80
        while (length <= 8 && (first and mask) == 0) {
            mask = mask shr 1
            length++
        }
        if (length > 8 || offset + length > data.size) return null
        var value = (first and (mask - 1)).toLong()
        for (i in 1 until length) {
            value = (value shl 8) or (data[offset + i].toLong() and 0xFF)
        }
        return EbmlElement(value, length)
    }

    private fun readUnsigned(data: ByteArray, start: Int, end: Int): Long {
        var value = 0L
        for (i in start until end.coerceAtMost(data.size)) {
            value = (value shl 8) or (data[i].toLong() and 0xFF)
        }
        return value
    }
}
