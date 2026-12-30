package eu.kanade.tachiyomi.ui.player.engine

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Chapters an MP4 carries in a QuickTime chapter track instead of a `chpl` box.
 *
 * An MP4 can hold its chapters in a second track of its own: a `trak` whose `tref` box names the
 * video track it belongs to with a `chap` entry. That track's samples are the chapter titles, one
 * per sample, and its own timescale gives when each of them starts. The `chpl` box that
 * [ChapterReader] already reads is the other way of doing the same thing, and files carry one or the
 * other, rarely both.
 *
 * Everything here works on the `moov` payload that was already read, plus one read of the chapter
 * samples themselves. Anything that does not look the way this expects returns an empty list, so a
 * file with an unusual layout simply shows no chapters instead of failing.
 */
@UnstableApi
object QuickTimeChapters {

    private const val MAX_SAMPLE_READ = 4 * 1024 * 1024

    /** Reads the chapter track of an MP4 `moov`, or an empty list when it has none. */
    fun read(
        moov: ByteArray,
        readRange: (position: Long, length: Int) -> ByteArray?,
    ): List<ContainerChapter> {
        val boxes = parseBoxes(moov, 0, moov.size)
        val traks = boxes.filter { it.type == "trak" }
        if (traks.isEmpty()) return emptyList()

        // The track each chapter track belongs to, from the `tref` box of the trak it is attached to.
        val chapterTrackIds = traks.mapNotNull { trak ->
            val children = parseBoxes(moov, trak.payloadStart, trak.payloadEnd)
            val tref = children.firstOrNull { it.type == "tref" } ?: return@mapNotNull null
            val refs = parseBoxes(moov, tref.payloadStart, tref.payloadEnd)
            val chap = refs.firstOrNull { it.type == "chap" } ?: return@mapNotNull null
            readInts(moov, chap.payloadStart, chap.payloadEnd).toSet()
        }.flatten().toSet()
        if (chapterTrackIds.isEmpty()) return emptyList()

        val chapterTrak = traks.firstOrNull { trak ->
            val id = trackId(moov, trak)
            id != null && id in chapterTrackIds
        } ?: return emptyList()

        val children = parseBoxes(moov, chapterTrak.payloadStart, chapterTrak.payloadEnd)
        val mdia = children.firstOrNull { it.type == "mdia" } ?: return emptyList()
        val mdiaChildren = parseBoxes(moov, mdia.payloadStart, mdia.payloadEnd)
        val mdhd = mdiaChildren.firstOrNull { it.type == "mdhd" } ?: return emptyList()
        val timescale = mediaTimescale(moov, mdhd).takeIf { it > 0 } ?: return emptyList()
        val minf = mdiaChildren.firstOrNull { it.type == "minf" } ?: return emptyList()
        val stbl = parseBoxes(moov, minf.payloadStart, minf.payloadEnd)
            .firstOrNull { it.type == "stbl" } ?: return emptyList()
        val stblChildren = parseBoxes(moov, stbl.payloadStart, stbl.payloadEnd)

        val stts = stblChildren.firstOrNull { it.type == "stts" } ?: return emptyList()
        val stsz = stblChildren.firstOrNull { it.type == "stsz" } ?: return emptyList()
        val stsc = stblChildren.firstOrNull { it.type == "stsc" } ?: return emptyList()
        val chunkOffsets = stblChildren.firstOrNull { it.type == "stco" }?.let { stco(moov, it) }
            ?: stblChildren.firstOrNull { it.type == "co64" }?.let { co64(moov, it) }
            ?: return emptyList()

        val sizes = sampleSizes(moov, stsz)
        if (sizes.isEmpty()) return emptyList()
        val starts = sampleStarts(moov, stts, timescale, sizes.size)
        val offsets = sampleOffsets(moov, stsc, chunkOffsets, sizes)
        if (offsets.isEmpty()) return emptyList()

        // The samples are read in one range instead of one at a time: they sit together in `mdat`
        // and each of them is a title.
        val first = offsets.first()
        val last = offsets.indices.maxOf { offsets[it] + (sizes[it.toLong()] ?: 0) }
        if (last - first <= 0 || last - first > MAX_SAMPLE_READ) return emptyList()
        // The chunk offsets in `stco` are positions in the file already, so this read is absolute
        // too. Adding where `moov` sits counted that distance twice, which is why a file whose
        // chapters live in a chapter track came back with garbage names or none at all.
        val data = readRange(first, (last - first).toInt()) ?: return emptyList()

        return offsets.mapIndexedNotNull { index, offset ->
            val relative = (offset - first).toInt()
            val size = sizes[index.toLong()] ?: return@mapIndexedNotNull null
            if (relative < 0 || size <= 0 || relative + size > data.size) return@mapIndexedNotNull null
            val title = chapterText(data, relative, size).ifBlank { "Chapter ${index + 1}" }
            ContainerChapter(title = title, startSeconds = starts.getOrDefault(index, 0f))
        }.filter { it.startSeconds >= 0f }
    }

    /** A box header inside a payload: where its type sits and where its contents start. */
    private data class Box(val type: String, val payloadStart: Int, val payloadEnd: Int)

    private fun parseBoxes(data: ByteArray, start: Int, end: Int): List<Box> {
        val boxes = mutableListOf<Box>()
        var position = start
        while (position + 8 <= end) {
            val buffer = ByteBuffer.wrap(data, position, end - position).order(ByteOrder.BIG_ENDIAN)
            var size = buffer.int.toLong() and 0xFFFFFFFFL
            val type = String(data, position + 4, 4, Charsets.US_ASCII)
            var headerSize = 8
            if (size == 1L) {
                if (position + 16 > end) break
                // The 64-bit size sits eight bytes after this box's start. A wrapped buffer's
                // absolute index counts from the start of the array, not from the box, so reading it
                // at 8 read the first box's bytes for every box that does not start at 0.
                size = buffer.getLong(position + 8)
                headerSize = 16
            } else if (size == 0L) {
                // A box with no size runs to the end of what it is in.
                boxes.add(Box(type, position + headerSize, end))
                break
            }
            if (size < headerSize || position + size > end) break
            boxes.add(Box(type, position + headerSize, (position + size).toInt()))
            position += size.toInt()
        }
        return boxes
    }

    private fun trackId(data: ByteArray, trak: Box): Long? {
        val tkhd = parseBoxes(data, trak.payloadStart, trak.payloadEnd)
            .firstOrNull { it.type == "tkhd" } ?: return null
        val start = tkhd.payloadStart
        if (start + 4 > tkhd.payloadEnd) return null
        val version = data[start].toInt() and 0xFF
        val offset = if (version == 1) start + 4 + 16 else start + 4 + 8
        if (offset + 4 > tkhd.payloadEnd) return null
        return ByteBuffer.wrap(data, offset, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
    }

    private fun mediaTimescale(data: ByteArray, mdhd: Box): Int {
        val start = mdhd.payloadStart
        if (start + 4 > mdhd.payloadEnd) return 0
        val version = data[start].toInt() and 0xFF
        val offset = if (version == 1) start + 4 + 16 else start + 4 + 8
        if (offset + 4 > mdhd.payloadEnd) return 0
        return ByteBuffer.wrap(data, offset, 4).order(ByteOrder.BIG_ENDIAN).int
    }

    private fun readInts(data: ByteArray, start: Int, end: Int): List<Long> {
        val values = mutableListOf<Long>()
        var position = start
        while (position + 4 <= end) {
            values.add(ByteBuffer.wrap(data, position, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL)
            position += 4
        }
        return values
    }

    private fun stco(data: ByteArray, box: Box): List<Long> = readInts(data, box.payloadStart + 8, box.payloadEnd)

    private fun co64(data: ByteArray, box: Box): List<Long> {
        val values = mutableListOf<Long>()
        var position = box.payloadStart + 8
        while (position + 8 <= box.payloadEnd) {
            values.add(ByteBuffer.wrap(data, position, 8).order(ByteOrder.BIG_ENDIAN).long)
            position += 8
        }
        return values
    }

    /** The size of every sample, in order. */
    private fun sampleSizes(data: ByteArray, stsz: Box): Map<Long, Int> {
        val start = stsz.payloadStart
        if (start + 12 > stsz.payloadEnd) return emptyMap()
        val buffer = ByteBuffer.wrap(data, start, stsz.payloadEnd - start).order(ByteOrder.BIG_ENDIAN)
        buffer.int // version and flags
        val constant = buffer.int
        val count = buffer.int
        if (count <= 0) return emptyMap()
        val sizes = LinkedHashMap<Long, Int>(count)
        if (constant > 0) {
            repeat(count) { index -> sizes[0L + index] = constant }
            return sizes
        }
        for (index in 0 until count) {
            if (buffer.remaining() < 4) break
            sizes[0L + index] = buffer.int
        }
        return sizes
    }

    /** The start of every sample in seconds, from the time-to-sample box. */
    private fun sampleStarts(data: ByteArray, stts: Box, timescale: Int, count: Int): Map<Int, Float> {
        val start = stts.payloadStart
        if (start + 8 > stts.payloadEnd) return emptyMap()
        val buffer = ByteBuffer.wrap(data, start, stts.payloadEnd - start).order(ByteOrder.BIG_ENDIAN)
        buffer.int // version and flags
        val entries = buffer.int
        val starts = mutableMapOf<Int, Float>()
        var sample = 0
        var time = 0L
        repeat(entries) {
            if (buffer.remaining() < 8) return@repeat
            val sampleCount = buffer.int
            val delta = buffer.int.toLong() and 0xFFFFFFFFL
            repeat(sampleCount) {
                if (sample >= count) return@repeat
                starts[sample] = (time.toDouble() / timescale).toFloat()
                time += delta
                sample++
            }
        }
        return starts
    }

    /** Where each sample starts in the file, from the sample-to-chunk and chunk offset boxes. */
    private fun sampleOffsets(
        data: ByteArray,
        stsc: Box,
        chunkOffsets: List<Long>,
        sizes: Map<Long, Int>,
    ): List<Long> {
        val start = stsc.payloadStart
        if (start + 8 > stsc.payloadEnd) return emptyList()
        val buffer = ByteBuffer.wrap(data, start, stsc.payloadEnd - start).order(ByteOrder.BIG_ENDIAN)
        buffer.int // version and flags
        val entries = buffer.int
        // One entry per run of chunks: the chunk it starts at, and how many samples each has.
        val runs = mutableListOf<Pair<Int, Int>>()
        repeat(entries) {
            if (buffer.remaining() < 12) return@repeat
            val firstChunk = buffer.int
            val samplesPerChunk = buffer.int
            buffer.int // sample description index
            runs.add(firstChunk to samplesPerChunk)
        }
        if (runs.isEmpty()) return emptyList()

        val offsets = mutableListOf<Long>()
        var sample = 0L
        chunkOffsets.forEachIndexed { index, chunkOffset ->
            val chunk = index + 1
            val run = runs.lastOrNull { it.first <= chunk } ?: return@forEachIndexed
            var offset = chunkOffset
            repeat(run.second) {
                val size = sizes[sample] ?: return offsets
                offsets.add(offset)
                offset += size
                sample++
            }
        }
        return offsets
    }

    /** One chapter sample: a two-byte length, then the title itself. */
    private fun chapterText(data: ByteArray, offset: Int, size: Int): String {
        if (size <= 2) return ""
        val length = ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
        val textSize = length.coerceAtMost(size - 2).coerceAtLeast(0)
        if (textSize == 0) return ""
        val bytes = data.copyOfRange(offset + 2, offset + 2 + textSize)
        return runCatching { String(bytes, Charsets.UTF_8) }
            .getOrElse { String(bytes, Charsets.ISO_8859_1) }
            .replace('\u0000', ' ')
            .trim()
    }
}
