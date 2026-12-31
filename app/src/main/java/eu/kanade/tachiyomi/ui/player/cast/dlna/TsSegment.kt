package eu.kanade.tachiyomi.ui.player.cast.dlna

import android.media.MediaCodec
import android.media.MediaFormat
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer

/** One codec-configuration buffer out of a [MediaFormat], copied out of its own position. */
private fun MediaFormat.copyOf(key: String): ByteArray = runCatching {
    getByteBuffer(key)?.let { buffer ->
        val copy = ByteArray(buffer.remaining())
        buffer.duplicate().get(copy)
        copy
    }
}.getOrNull() ?: ByteArray(0)

/**
 * One MPEG-TS segment: the container an HLS playlist asks for, written here because nothing in this
 * tree can write it.
 *
 * MediaMuxer writes MP4 and nothing else - its OutputFormat holds MPEG_4, WEBM, 3GPP, HEIF and OGG,
 * and a whole MP4 per segment (index at the end, no init segment) is not something a set demuxes as
 * HLS. Media3's muxer artifact is not on this app's classpath either. The packets are therefore
 * written here: a PAT and a PMT, one video PID carrying Annex-B AVC in PES packets with a PCR, and
 * one audio PID carrying ADTS-framed AAC. That is the same container the relay's rebuild stage
 * already parses, and the only one both ends of this road agree on.
 *
 * Every write is wrapped by the caller: a segment this class cannot finish is a segment that is
 * dropped, not a cast that dies.
 */
internal class TsSegment(
    file: File,
    videoFormat: MediaFormat,
    audioFormat: MediaFormat,
) {
    private val sampleRateIndex: Int = RATES.indexOf(audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE))
        .takeIf { it >= 0 }
        ?: throw IllegalStateException(
            "cast live: a sample rate no ADTS header can name - the sound would play at the wrong speed",
        )
    private val channels: Int = audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 7)

    /** How many bytes a sample's NAL unit length takes, when the samples are length-prefixed. */
    private val lengthSize: Int

    /** The SPS and PPS in Annex-B, written ahead of every key frame. Empty when the source has none. */
    private val videoConfig: ByteArray

    /**
     * How this stream's picture samples are framed.
     *
     * Decided from the sample bytes themselves, not from whether a configuration buffer exists: the
     * bytes are the only evidence about this stream. A source with no csd-0 at all is common among TS
     * sources, and their samples are plain Annex-B - while an MP4 source hands over length-prefixed
     * samples and a configuration record. [UNKNOWN] until the first sample says.
     */
    private var framing = Framing.UNKNOWN

    /**
     * The length size the samples turned out to use, once [classify] has decided.
     *
     * Not [lengthSize]. That one is only what the configuration record claims, and a source whose
     * record says two or three bytes while its samples are four-byte prefixed is exactly the case
     * [classify]'s fallback exists for. The decision keeps the number it decided with, so the writer
     * slices with the same one the classifier validated: deciding with one size and writing with the
     * other turns the picture into a delimiter with no NAL at all, and nothing throws.
     */
    private var effectiveLengthSize = 0

    private enum class Framing { UNKNOWN, ANNEX_B, LENGTH_PREFIXED }

    init {
        val csd = videoFormat.copyOf("csd-0")
        val csd1 = videoFormat.copyOf("csd-1")
        // The configuration buffer is only ever used for the parameter sets and the length size; which
        // framing the samples use is decided from the samples below.
        val startsWithStartCode = csd.size >= 4 &&
            csd[0].toInt() == 0x00 &&
            csd[1].toInt() == 0x00 &&
            (csd[2].toInt() == 0x01 || (csd[2].toInt() == 0x00 && csd[3].toInt() == 0x01))
        when {
            startsWithStartCode -> {
                lengthSize = 4
                videoConfig = csd + csd1
            }
            csd.size >= 7 -> {
                lengthSize = (csd[4].toInt() and 0x03) + 1
                videoConfig = annexBFromConfig(csd, csd1)
            }
            else -> {
                lengthSize = 4
                videoConfig = ByteArray(0)
            }
        }
    }

    /**
     * The segment file, opened last.
     *
     * Everything above this line is computed and validated first, because several of those values can
     * refuse the stream outright - a sample rate ADTS cannot name, a configuration buffer this class
     * cannot read. Opening the file ahead of them would leave a descriptor and an empty segment behind
     * for every refusal, and a refusal is meant to cost nothing: the caller drops the segment and the
     * press falls through to the other roads. So the checks run while nothing is open, and a failure
     * here means nothing was opened and nothing needs closing.
     */
    private val out: OutputStream = BufferedOutputStream(FileOutputStream(file), 64 * 1024)

    private val continuity = HashMap<Int, Int>()
    private var started = false

    /**
     * The highest clock value written into a packet header so far, in microseconds.
     *
     * The PCR is a sample of the system clock, and 13818-1 requires it never to run backwards. The
     * source's presentation times arrive in decode order and do reorder - a stream with B-frames hands
     * over 0, 3, 1, 2 frame-times - so writing the raw presentation time as the clock re-locks the set
     * backwards on every B-frame: a stutter at best, a dropped stream at worst. The PES PTS keeps the
     * source's own value, because a PTS is allowed to reorder; the clock is held to the highest value
     * written so far.
     */
    private var lastPcrUs = Long.MIN_VALUE

    /** One picture sample, in the stream's own timeline ([MediaCodec.BufferInfo.presentationTimeUs]). */
    fun writeVideo(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        start()
        val sample = ByteArray(info.size)
        val copy = buffer.duplicate()
        copy.position(info.offset)
        copy.get(sample, 0, info.size)
        val keyFrame = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        // The picture's own presentation time stays the PES PTS; the clock written into the header is
        // the highest one seen, so it never decreases.
        val clockUs = maxOf(lastPcrUs, info.presentationTimeUs)
        lastPcrUs = clockUs
        writePes(VIDEO_PID, picture(sample, keyFrame), info.presentationTimeUs, pcr = clockUs)
    }

    /**
     * The access unit in Annex-B, which is what a PES packet carries.
     *
     * An access unit delimiter first, then - on a key frame, which is where a set may start reading -
     * the SPS and PPS, then the sample itself. A sample that arrives length-prefixed is converted here
     * NAL by NAL: a set that finds a four-byte length where it expects a start code shows nothing.
     */
    private fun picture(sample: ByteArray, keyFrame: Boolean): ByteArray {
        if (framing == Framing.UNKNOWN) framing = classify(sample)
        val out = java.io.ByteArrayOutputStream(sample.size + videoConfig.size + 16)
        out.write(ACCESS_UNIT_DELIMITER)
        if (keyFrame && videoConfig.isNotEmpty()) {
            out.write(videoConfig)
        } else if (keyFrame) {
            // Nothing came from the source's configuration buffer, so the parameter sets have to be in
            // the key frame itself - a TS source without csd-0 is the case this exists for. Checked
            // from the bytes rather than hoped for: a picture with no SPS and no PPS is a set showing
            // nothing, and that is worse than falling back to the other roads.
            requireInBandParameterSets(sample)
        }
        if (framing == Framing.ANNEX_B) {
            out.write(sample)
            return out.toByteArray()
        }
        var at = 0
        while (at + effectiveLengthSize <= sample.size) {
            var length = 0
            for (i in 0 until effectiveLengthSize) {
                length = (length shl 8) or (sample[at + i].toInt() and 0xFF)
            }
            at += effectiveLengthSize
            if (length <= 0 || at + length > sample.size) break
            out.write(START_CODE)
            out.write(sample, at, length)
            at += length
        }
        return out.toByteArray()
    }

    /**
     * Fails unless this access unit carries both parameter sets itself.
     *
     * The scan follows whichever framing was just decided: start codes for Annex-B, the stated length
     * for a length-prefixed sample. NAL unit type 7 is an SPS and 8 is a PPS.
     */
    private fun requireInBandParameterSets(sample: ByteArray) {
        var sps = false
        var pps = false
        if (framing == Framing.ANNEX_B) {
            var at = 0
            while (at + 3 < sample.size) {
                val startCode = sample[at].toInt() == 0x00 &&
                    sample[at + 1].toInt() == 0x00 &&
                    (
                        sample[at + 2].toInt() == 0x01 ||
                            (sample[at + 2].toInt() == 0x00 && sample[at + 3].toInt() == 0x01)
                        )
                if (!startCode) {
                    at += 1
                    continue
                }
                val header = at + if (sample[at + 2].toInt() == 0x01) 3 else 4
                if (header < sample.size) {
                    when (sample[header].toInt() and 0x1F) {
                        7 -> sps = true
                        8 -> pps = true
                    }
                }
                at = header
            }
        } else {
            var at = 0
            while (at + effectiveLengthSize < sample.size) {
                var length = 0
                for (i in 0 until effectiveLengthSize) {
                    length = (length shl 8) or (sample[at + i].toInt() and 0xFF)
                }
                at += effectiveLengthSize
                if (length <= 0 || at + length > sample.size) break
                when (sample[at].toInt() and 0x1F) {
                    7 -> sps = true
                    8 -> pps = true
                }
                at += length
            }
        }
        if (!sps || !pps) {
            throw IllegalStateException("cast live: a key frame with no parameter sets anywhere")
        }
    }

    /**
     * Which framing the samples use, read off the first one.
     *
     * A start code is a start code; otherwise the leading bytes are read as a length in the size the
     * configuration record states - or in four, when that size does not classify the sample - and that
     * length has to be a real one: positive and smaller than the sample it describes. A sample that is neither is not guessed at: the road is dropped
     * here, before the set has been touched, and the press falls back to the other roads instead of
     * showing a blank screen.
     */
    private fun classify(sample: ByteArray): Framing {
        if (sample.size >= 4 &&
            sample[0].toInt() == 0x00 &&
            sample[1].toInt() == 0x00 &&
            (sample[2].toInt() == 0x01 || (sample[2].toInt() == 0x00 && sample[3].toInt() == 0x01))
        ) {
            return Framing.ANNEX_B
        }
        // The length is read in the size the configuration record gave - one to four bytes - because
        // that is the size the source writes. Reading four always was wrong for a record that states
        // two or three: the first bytes then read as a length of millions, the sample was refused, and
        // a perfectly framed stream took the whole road down with it.
        if (isLengthPrefixed(sample, lengthSize)) {
            effectiveLengthSize = lengthSize
            return Framing.LENGTH_PREFIXED
        }
        // Four is tried only when the stated size does not classify the sample, which is the case for
        // a source that handed over no record to read a size from. The fallback's answer is kept, not
        // discarded: the writer uses it from here on.
        if (lengthSize != 4 && isLengthPrefixed(sample, 4)) {
            effectiveLengthSize = 4
            return Framing.LENGTH_PREFIXED
        }
        throw IllegalStateException("cast live: the picture is neither annex-b nor length-prefixed")
    }

    /**
     * Whether the sample states its first NAL's length in [size] bytes.
     *
     * The length has to be a real one: positive, and strictly smaller than the sample that carries it,
     * because a prefix claiming the whole sample leaves an access unit with nothing after its
     * delimiter.
     */
    private fun isLengthPrefixed(sample: ByteArray, size: Int): Boolean {
        if (size !in 1..4 || sample.size <= size) return false
        var length = 0
        for (at in 0 until size) {
            length = (length shl 8) or (sample[at].toInt() and 0xFF)
        }
        return length > 0 && length < sample.size
    }

    /** One finished AAC sample, in the stream's own timeline. */
    fun writeAudio(sample: ByteArray, info: MediaCodec.BufferInfo) {
        start()
        val frame = adts(sample)
        writePes(AUDIO_PID, frame, info.presentationTimeUs, pcr = null)
    }

    fun close() {
        runCatching { out.flush() }
        runCatching { out.close() }
    }

    /** The tables a set reads before it can make sense of either stream. Written once, at the front. */
    private fun start() {
        if (started) return
        started = true
        writePat()
        writePmt()
    }

    private fun writePat() {
        val body = byteArrayOf(
            // transport_stream_id
            0x00, 0x01,
            // reserved, version 0, current_next 1
            0xC1.toByte(),
            // section_number, last_section_number
            0x00, 0x00,
            // program_number 1
            0x00, 0x01,
            // reserved 111 and the 13-bit program_map_PID: two bytes, the PID's top five bits under
            // the three reserved ones, then its low eight
            (0xE0 or ((PMT_PID shr 8) and 0x1F)).toByte(), (PMT_PID and 0xFF).toByte(),
        )
        // A one-program PAT body is 5 bytes of table header and 4 for the program. Any other length is
        // a table a set discards, and a discarded PAT leaves the set with no PID map: it decodes
        // nothing while this class still counts the segments as written, which is a blank screen
        // instead of the quiet fallback this road is built around. Caught here, not on a television.
        require(body.size == 9) { "cast live: a PAT body of ${body.size} bytes is not the 9 a one-program PAT has" }
        writeSection(PAT_PID, 0x00, body)
    }

    private fun writePmt() {
        val body = byteArrayOf(
            // program_number
            0x00, 0x01,
            0xC1.toByte(),
            0x00, 0x00,
            // PCR_PID: the video stream carries the clock. Two bytes, reserved 111 over the PID.
            (0xE0 or ((VIDEO_PID shr 8) and 0x1F)).toByte(), (VIDEO_PID and 0xFF).toByte(),
            // program_info_length
            (0xF0.toByte()), 0x00,
            // stream_type 0x1B: AVC video
            0x1B,
            (0xE0 or ((VIDEO_PID shr 8) and 0x1F)).toByte(), (VIDEO_PID and 0xFF).toByte(),
            (0xF0.toByte()), 0x00,
            // stream_type 0x0F: AAC audio in ADTS
            0x0F,
            (0xE0 or ((AUDIO_PID shr 8) and 0x1F)).toByte(), (AUDIO_PID and 0xFF).toByte(),
            (0xF0.toByte()), 0x00,
        )
        // A two-stream PMT body is 9 bytes of program header and 5 per stream. The same guard as the
        // PAT: a wrong length here is a section a set throws away, and a thrown-away PMT is a set that
        // shows nothing.
        require(body.size == 19) { "cast live: a PMT body of ${body.size} bytes is not the 19 a two-stream PMT has" }
        writeSection(PMT_PID, 0x02, body)
    }

    /** A PSI section in TS packets, with the CRC a set checks before it trusts the table. */
    private fun writeSection(pid: Int, tableId: Int, body: ByteArray) {
        val length = body.size + 4
        val section = ByteArray(3 + length)
        section[0] = tableId.toByte()
        section[1] = (0xB0 or ((length shr 8) and 0x0F)).toByte()
        section[2] = (length and 0xFF).toByte()
        body.copyInto(section, 3)
        val crc = crc32(section, 0, 3 + body.size)
        section[3 + body.size] = (crc shr 24).toByte()
        section[3 + body.size + 1] = (crc shr 16).toByte()
        section[3 + body.size + 2] = (crc shr 8).toByte()
        section[3 + body.size + 3] = crc.toByte()

        var offset = 0
        var first = true
        while (offset < section.size) {
            val room = if (first) 184 - 1 else 184
            val take = minOf(room, section.size - offset)
            val packet = ByteArray(188) { 0xFF.toByte() }
            packet[0] = SYNC
            packet[1] = (((if (first) 0x40 else 0x00) or ((pid shr 8) and 0x1F))).toByte()
            packet[2] = (pid and 0xFF).toByte()
            val cc = nextContinuity(pid)
            var at = 4
            if (first) {
                // pointer_field: no bytes of the previous section are finished in this packet
                packet[3] = (0x10 or cc).toByte()
                packet[4] = 0x00
                at = 5
            } else {
                packet[3] = (0x10 or cc).toByte()
            }
            section.copyInto(packet, at, offset, offset + take)
            out.write(packet)
            offset += take
            first = false
        }
    }

    /**
     * One PES packet, cut into TS packets.
     *
     * The clock is written on the first packet of the video PES and nowhere else: a set takes its
     * timeline from the PCR, and repeating it on the audio stream as well makes two clocks that
     * disagree by however far the sound is held behind the picture.
     */
    private fun writePes(pid: Int, payload: ByteArray, ptsUs: Long, pcr: Long?) {
        // A presentation stamp and nothing else. MediaExtractor states a presentation time and no
        // decode time at all, so writing DTS = PTS would tell a decoder that every frame is decoded in
        // the order it is shown - true only for a stream with no reordering, and the picture here is
        // copied from the source, B-frames and all. A PES that states only a PTS is legal, and the
        // decoder takes its reordering from the stream's own SPS.
        val headerSize = 5
        val pes = ByteArray(9 + headerSize + payload.size)
        pes[0] = 0x00
        pes[1] = 0x00
        pes[2] = 0x01
        pes[3] = if (pid == VIDEO_PID) 0xE0.toByte() else 0xC0.toByte()
        val packetLength = 3 + headerSize + payload.size
        // A video PES may state 0 and run as long as it likes; an audio one has to say its length.
        val stated = if (pid == VIDEO_PID && packetLength > 0xFFFF) 0 else packetLength
        pes[4] = ((stated shr 8) and 0xFF).toByte()
        pes[5] = (stated and 0xFF).toByte()
        pes[6] = 0x80.toByte()
        pes[7] = 0x80.toByte()
        pes[8] = headerSize.toByte()
        writeTimestamp(pes, 9, ptsTicks(ptsUs), marker = 0x20)
        payload.copyInto(pes, 9 + headerSize)

        var offset = 0
        var first = true
        while (offset < pes.size) {
            val needPcr = first && pcr != null
            // The adaptation field takes 2 bytes plus 6 for the clock, so the payload of that packet
            // is smaller by that much.
            val overhead = 4 + (if (needPcr) 8 else 0)
            val room = 188 - overhead
            val take = minOf(room, pes.size - offset)
            val stuffing = room - take
            val packet = ByteArray(188) { 0xFF.toByte() }
            packet[0] = SYNC
            packet[1] = (((if (first) 0x40 else 0x00) or ((pid shr 8) and 0x1F))).toByte()
            packet[2] = (pid and 0xFF).toByte()
            val cc = nextContinuity(pid)
            var at = 4
            when {
                needPcr -> {
                    packet[3] = (0x30 or cc).toByte()
                    packet[4] = (7 + stuffing).toByte()
                    packet[5] = 0x10
                    writePcr(packet, 6, pcr ?: 0L)
                    at = 12
                    // The stuffing lives inside the adaptation field, after the clock.
                    for (i in 0 until stuffing) packet[at + i] = 0xFF.toByte()
                    at += stuffing
                }
                stuffing > 0 -> {
                    packet[3] = (0x30 or cc).toByte()
                    packet[4] = (stuffing - 1).toByte()
                    packet[5] = 0x00
                    for (i in 0 until stuffing - 2) packet[6 + i] = 0xFF.toByte()
                    at = 4 + stuffing
                }
                else -> packet[3] = (0x10 or cc).toByte()
            }
            pes.copyInto(packet, at, offset, offset + take)
            out.write(packet)
            offset += take
            first = false
        }
    }

    /**
     * The SPS and PPS out of an AVCDecoderConfigurationRecord, as Annex-B.
     *
     * An MP4 source states its parameter sets in this record rather than in the sample stream, and
     * [csd1] - the PPS - is where some sources put the second one instead. A key frame without them is
     * a picture no set will draw.
     */
    private fun annexBFromConfig(config: ByteArray, csd1: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(config.size + csd1.size + 16)
        // The record is: version, profile, compatibility, level, length-size byte, then the count of
        // sequence parameter sets - five bits of it - and then each set as a two-byte length and its
        // bytes.
        var at = 6
        val spsCount = config[5].toInt() and 0x1F
        repeat(spsCount) {
            if (at + 2 > config.size) return@repeat
            val length = ((config[at].toInt() and 0xFF) shl 8) or (config[at + 1].toInt() and 0xFF)
            at += 2
            if (length <= 0 || at + length > config.size) return@repeat
            out.write(START_CODE)
            out.write(config, at, length)
            at += length
        }
        if (at < config.size) {
            val ppsCount = config[at].toInt() and 0xFF
            at += 1
            repeat(ppsCount) {
                if (at + 2 > config.size) return@repeat
                val length = ((config[at].toInt() and 0xFF) shl 8) or (config[at + 1].toInt() and 0xFF)
                at += 2
                if (length <= 0 || at + length > config.size) return@repeat
                out.write(START_CODE)
                out.write(config, at, length)
                at += length
            }
        }
        if (csd1.isNotEmpty()) {
            if (csd1.size >= 4 && csd1[0].toInt() == 0x00 && csd1[1].toInt() == 0x00) {
                out.write(csd1)
            } else {
                out.write(START_CODE)
                out.write(csd1)
            }
        }
        return out.toByteArray()
    }

    /** The 33-bit clock, in 90 kHz ticks, the way a TS header states it. */
    private fun ptsTicks(us: Long): Long = ((us.coerceAtLeast(0L) * 90L) / 1_000L) and 0x1FFFFFFFFL

    private fun writeTimestamp(target: ByteArray, at: Int, value: Long, marker: Int) {
        // marker(4) | PTS[32..30](3) | marker(1): the three bits sit in the middle of the byte, with a
        // marker bit of their own after them. Written flush against the marker they landed one place
        // too low and the set read the top of the clock wrong.
        target[at] = ((marker or ((((value shr 30) and 0x07).toInt()) shl 1) or 0x01)).toByte()
        target[at + 1] = (((value shr 22) and 0xFF).toInt()).toByte()
        // The same shift the byte above and the byte below have: without it the middle seven bits
        // of the clock were written one bit low, so the stamp came out short and stepped backwards.
        target[at + 2] = (((((value shr 15) and 0x7F).toInt()) shl 1) or 0x01).toByte()
        target[at + 3] = (((value shr 7) and 0xFF).toInt()).toByte()
        target[at + 4] = ((((value shl 1) and 0xFE) or 0x01).toInt()).toByte()
    }

    /** The 42-bit clock: 33 bits of 90 kHz base and 9 bits of extension. */
    private fun writePcr(target: ByteArray, at: Int, us: Long) {
        val base = ptsTicks(us)
        target[at] = (base shr 25).toByte()
        target[at + 1] = (base shr 17).toByte()
        target[at + 2] = (base shr 9).toByte()
        target[at + 3] = (base shr 1).toByte()
        target[at + 4] = ((((base and 0x01) shl 7) or 0x7E).toByte())
        target[at + 5] = 0x00
    }

    /** An ADTS header in front of the raw AAC frame, which is what a TS audio stream carries. */
    private fun adts(sample: ByteArray): ByteArray {
        val frameLength = sample.size + 7
        val header = ByteArray(7)
        header[0] = 0xFF.toByte()
        header[1] = 0xF1.toByte()
        // profile: AAC-LC is object type 2, and the header states it as 1
        header[2] = (((1 shl 6) or (sampleRateIndex shl 2) or ((channels shr 2) and 0x01))).toByte()
        header[3] = ((((channels and 0x03) shl 6) or ((frameLength shr 11) and 0x03))).toByte()
        header[4] = ((frameLength shr 3) and 0xFF).toByte()
        header[5] = ((((frameLength and 0x07) shl 5) or 0x1F)).toByte()
        header[6] = 0xFC.toByte()
        return header + sample
    }

    private fun nextContinuity(pid: Int): Int {
        val next = ((continuity[pid] ?: -1) + 1) and 0x0F
        continuity[pid] = next
        return next
    }

    private fun crc32(data: ByteArray, offset: Int, length: Int): Int {
        var crc = -1
        for (i in offset until offset + length) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 24)
            repeat(8) {
                crc = if (crc and 0x80000000.toInt() != 0) {
                    (crc shl 1) xor 0x04C11DB7
                } else {
                    crc shl 1
                }
            }
        }
        return crc
    }

    private companion object {
        val START_CODE = byteArrayOf(0x00, 0x00, 0x00, 0x01)
        val ACCESS_UNIT_DELIMITER = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x09, 0xF0.toByte())

        const val SYNC: Byte = 0x47
        const val PAT_PID = 0x0000
        const val PMT_PID = 0x1000
        const val VIDEO_PID = 0x1011
        const val AUDIO_PID = 0x1012

        /** The sample rates an ADTS header can name, in the order their index counts them. */
        val RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
    }
}
