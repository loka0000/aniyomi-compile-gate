package eu.kanade.tachiyomi.ui.player.cast.dlna

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * The sound a DLNA set cannot turn down.
 *
 * A set that is loud at its own lowest step has no finer volume to give. The phone already serves
 * every byte of the stream to the TV ([DlnaRelay]), so the level can be lowered for real on the way
 * through: the segment's audio is decoded, multiplied by one gain and encoded back to AAC on the
 * source's own timestamps, and the segment is rebuilt with the new audio in place of the old.
 *
 * The rebuild never re-encodes or re-times the video: the segment's PAT, PMT, PCR and every video
 * packet are copied byte for byte, and only the packets of the audio PID are replaced. The
 * container, the PIDs and the timeline are therefore exactly the source's, which is what keeps
 * picture and sound locked and seeking untouched.
 *
 * It is deliberately conservative. Anything that is not MPEG-TS with ADTS AAC audio and an H.264
 * video track, or any failure in a decoder, encoder or the rebuild, makes [rebuild] return null and
 * the proxy serves the original bytes untouched - exactly the behaviour before this existed.
 * [mode] says which of the two is happening, and the cast bar shows it instead of pretending.
 */
object DlnaAudioGain {
    private const val PACKET = 188

    /** How much ADTS one PES may carry: its sixteen-bit length, less the header written with it. */
    private const val MAX_PES_BODY = 0xFFFF - 8

    /**
     * The most one segment's sound may take to be decoded and encoded again.
     *
     * A decoder that never reports the end of its stream never lets the encoder be told the sound
     * ended, and the loop below then spins on a zero-timeout dequeue with two codecs held, on the
     * thread the television's request is waiting on - so the request never completes and the set
     * hangs on a black screen. The same shape as the burn's own wait: give it a deadline, then give
     * up and let the caller use the original bytes.
     */
    private const val REBUILD_TIMEOUT_MS = 60_000L

    /**
     * The longest a segment waits its turn before it is served as it came.
     *
     * A prefetching set asks for several segments at once, each on its own thread, and one rebuild
     * can take up to [REBUILD_TIMEOUT_MS]: waiting for a turn that long is what left the set with
     * segments that never arrived. A few seconds covers the ordinary case, where the segments come
     * one after another, and no segment can stall the set.
     */
    private const val WAIT_FOR_TURN_MS = 4_000L

    /** What [detail] says when the stream is a single file, which no segment of is ever rebuilt. */
    private const val PROGRESSIVE_DETAIL = "progressive stream"

    /** What [detail] says when the segments are not MPEG-TS, which this stage cannot rebuild. */
    private const val FRAGMENTED_DETAIL = "segments are not mpeg-ts"

    /** What the gain stage is doing right now. */
    enum class Mode {
        /** 100%: nothing is touched, the bytes go through as they always did. */
        OFF,

        /** Below 100% and no segment has come through yet, so nothing is known. */
        READY,

        /** Segments are being rebuilt with the gain. */
        REMUX,

        /** This stream cannot be rebuilt (not TS+ADTS AAC, no video): original bytes. */
        UNSUPPORTED,

        /** A rebuild failed on a segment: the original bytes went through for it. */
        FAILED,
    }

    /** Where a segment's audio is written while it is decoded and encoded again. */
    var cacheDir: File? = null

    @Volatile
    var percent: Int = 100
        private set

    @Volatile
    var mode: Mode = Mode.OFF
        private set

    /** Short technical note about the last decision, for the log - never shown to him. */
    @Volatile
    var detail: String = ""
        private set

    /**
     * Whether the stream being relayed arrives as segments this stage can rebuild, or as one file
     * asked for in ranges. Null until the cast has published its link.
     */
    @Volatile
    private var segmented: Boolean? = null

    /**
     * Whether the segments being relayed are MPEG-TS, the only kind rebuilt here.
     *
     * A stream can be segmented and still be fMP4 - the .m4s fragments most sources use now - and
     * those go through untouched. Read as rebuildable, the mode stayed READY, setQuiet answered
     * "the phone is doing it", and the bar reported a level that nothing applied: the set stayed
     * loud and nothing said why.
     */
    @Volatile
    private var transportStream: Boolean = true

    /**
     * Says what the cast is serving, so the level is not looked for where it cannot be.
     *
     * A progressive file is asked for in byte ranges, and a range is a seek: it goes through exactly
     * as it came, so no segment of it is ever rebuilt here. Knowing that up front is what lets the
     * set be asked for the level instead of the press being lost in silence.
     */
    fun noteStream(isSegmented: Boolean?) {
        segmented = isSegmented
        if (percent < 100 && isSegmented == false) {
            mode = Mode.UNSUPPORTED
            detail = PROGRESSIVE_DETAIL
        }
    }

    /** Whether the stream being relayed arrives as segments: null while nothing has said yet. */
    fun isSegmented(): Boolean? = segmented

    /**
     * Forgets what the last episode's stream was.
     *
     * These two are process-global and were never cleared between episodes: an episode change from a
     * downloaded file to a playlist whose type could not be probed kept the previous episode's answer,
     * so a press was routed onto a road the new stream does not have and ended in a refusal. A new
     * episode is a new address, a new probe and a new rebuild.
     */
    fun resetStream() {
        segmented = null
        transportStream = true
        if (percent < 100) {
            mode = Mode.READY
            detail = ""
        }
    }

    /**
     * Whether a segment of this stream is going to be rebuilt.
     *
     * The relay's own mode is not enough to answer a press with "the phone is doing it": READY is
     * also what an address nothing could say anything about looks like, and for a single file served
     * in ranges no segment is ever rebuilt at all - the press was answered, the level was stored, and
     * the bar said "preparing" for the rest of a cast whose sound never moved.
     */
    fun canRebuild(): Boolean = segmented == true && transportStream

    /**
     * Says what the playlist of the stream being relayed names.
     *
     * Called when a playlist is rewritten, because that is where the segment type is visible. A
     * stream of fragments this stage cannot rebuild is marked unsupported there and then, so the
     * level falls to the set's own volume instead of being reported as applied.
     */
    fun noteSegments(areTransportStream: Boolean) {
        transportStream = areTransportStream
        // A playlist the relay actually received settles what the address could not: the stream is
        // segmented, whatever it was called. An address with no .m3u8 on it - …/master, a playlist
        // behind a query, a signed redirect - was recorded as one file, and nothing could undo that,
        // so the level button fell into the copy path, failed, and the bar still showed it applied.
        segmented = true
        if (percent < 100 && !areTransportStream) {
            mode = Mode.UNSUPPORTED
            detail = FRAGMENTED_DETAIL
        } else if (percent < 100 && mode == Mode.UNSUPPORTED) {
            mode = Mode.READY
            detail = ""
        }
    }

    fun setPercent(value: Int) {
        val level = value.coerceIn(1, 100)
        if (level == percent) return
        percent = level
        mode = when {
            percent >= 100 -> Mode.OFF
            segmented == false -> Mode.UNSUPPORTED
            !transportStream -> Mode.UNSUPPORTED
            else -> Mode.READY
        }
        detail = when (mode) {
            Mode.UNSUPPORTED -> if (segmented == false) PROGRESSIVE_DETAIL else FRAGMENTED_DETAIL
            else -> ""
        }
    }

    fun active(): Boolean = percent < 100

    private fun gain(): Float = gainFactor()

    /** The level as a multiplier, for the whole-file copy that takes the sound down the same way. */
    fun gainFactor(): Float = percent.coerceIn(1, 100) / 100f

    /**
     * Rebuilds [body] (one TS segment) with its audio attenuated. Returns the new segment, or null
     * when this segment has to be served untouched.
     */
    fun rebuild(body: ByteArray): ByteArray? {
        if (!active() || !transportStream) return null
        // One rebuild at a time. NanoHTTPD answers segment requests on several threads: two rebuilds
        // at once meant two codec pairs on a phone that usually has one, and `mode`/`detail` written
        // from both.
        //
        // The wait is bounded, and a segment whose turn does not come is served as it came. Waiting
        // for the whole rebuild put the set's own request thread behind a rebuild of up to a minute,
        // and a set that prefetches four segments could have three of them queued behind rebuilds
        // while it waited for a segment that never arrived. One segment at the wrong loudness is a
        // far smaller harm than a stall.
        if (!rebuildLock.tryLock(WAIT_FOR_TURN_MS, TimeUnit.MILLISECONDS)) return null
        try {
            val result = try {
                doRebuild(body, gain())
            } catch (t: Throwable) {
                logcat(LogPriority.ERROR, t) { "cast audio gain" }
                detail = t.message.orEmpty()
                mode = Mode.FAILED
                return null
            }
            if (result == null) {
                if (mode == Mode.READY) mode = Mode.UNSUPPORTED
                if (mode == Mode.REMUX) mode = Mode.FAILED
            } else {
                mode = Mode.REMUX
            }
            return result
        } finally {
            rebuildLock.unlock()
        }
    }

    /** One rebuild at a time: two at once meant two codec pairs and shared state written twice. */
    private val rebuildLock = ReentrantLock()

    // ---------------------------------------------------------------- the rebuild

    private class Pes(val firstPacket: Int, val streamId: Int, val pts: Long, val adts: ByteArray)

    private fun doRebuild(seg: ByteArray, gain: Float): ByteArray? {
        val count = seg.size / PACKET
        if (count < 4) return null
        fun pidAt(i: Int): Int = ((seg[i * PACKET + 1].toInt() and 0x1F) shl 8) or
            (seg[i * PACKET + 2].toInt() and 0xFF)

        fun pusiAt(i: Int): Boolean = (seg[i * PACKET + 1].toInt() and 0x40) != 0

        fun payloadAt(i: Int): ByteArray {
            val base = i * PACKET
            val afc = (seg[base + 3].toInt() shr 4) and 0x3
            return when (afc) {
                1 -> seg.copyOfRange(base + 4, base + PACKET)
                3 -> {
                    val afl = seg[base + 4].toInt() and 0xFF
                    val start = base + 5 + afl
                    if (start >= base + PACKET) ByteArray(0) else seg.copyOfRange(start, base + PACKET)
                }

                else -> ByteArray(0)
            }
        }

        // PAT -> PMT pid
        var pmtPid = -1
        for (i in 0 until count) {
            if (pidAt(i) != 0 || !pusiAt(i)) continue
            val pl = payloadAt(i)
            if (pl.size < 12) break
            val p = 1 + (pl[0].toInt() and 0xFF)
            if (p + 12 > pl.size || pl[p].toInt() != 0) break
            val sectionLength = ((pl[p + 1].toInt() and 0x0F) shl 8) or
                (pl[p + 2].toInt() and 0xFF)
            if (sectionLength >= 13) {
                pmtPid = ((pl[p + 10].toInt() and 0x1F) shl 8) or (pl[p + 11].toInt() and 0xFF)
            }
            break
        }
        if (pmtPid < 0) return null

        // PMT -> audio pid (ADTS AAC only) and video pid
        var audioPid = -1
        var videoPid = -1
        for (i in 0 until count) {
            if (pidAt(i) != pmtPid || !pusiAt(i)) continue
            val pl = payloadAt(i)
            if (pl.size < 12) break
            val p = 1 + (pl[0].toInt() and 0xFF)
            if (p + 12 > pl.size || pl[p].toInt() != 0x02) break
            val sectionLength = ((pl[p + 1].toInt() and 0x0F) shl 8) or
                (pl[p + 2].toInt() and 0xFF)
            val programInfoLength = ((pl[p + 10].toInt() and 0x0F) shl 8) or
                (pl[p + 11].toInt() and 0xFF)
            var at = p + 12 + programInfoLength
            val end = minOf(pl.size, p + 3 + sectionLength - 4)
            while (at + 5 <= end) {
                val streamType = pl[at].toInt() and 0xFF
                val pid = ((pl[at + 1].toInt() and 0x1F) shl 8) or (pl[at + 2].toInt() and 0xFF)
                val esLength = ((pl[at + 3].toInt() and 0x0F) shl 8) or
                    (pl[at + 4].toInt() and 0xFF)
                if (streamType == 0x0F) audioPid = pid
                if (streamType == 0x1B || streamType == 0x24) videoPid = pid
                at += 5 + esLength
            }
            break
        }
        // only ADTS AAC and an H.264 track are handled. Anything else is served as it is.
        if (audioPid < 0 || videoPid < 0) {
            mode = Mode.UNSUPPORTED
            detail = "no ADTS AAC audio"
            return null
        }

        // collect the audio PES packets: a PES owns only the packets of the audio pid
        val audioPacket = BooleanArray(count)
        val pesList = ArrayList<Pes>()
        var open: Int = -1
        var streamId = 0xC0
        var buffer = ByteArray(0)
        fun closeOpen(last: Int) {
            if (open < 0) return
            val parsed = parsePes(buffer)
            if (parsed != null) {
                val (id, pts, adts) = parsed
                streamId = id
                if (pts != null && adts.isNotEmpty()) {
                    pesList.add(Pes(open, id, pts, adts))
                }
            }
            open = -1
            buffer = ByteArray(0)
        }

        for (i in 0 until count) {
            if (pidAt(i) != audioPid) continue
            audioPacket[i] = true
            if (pusiAt(i)) {
                closeOpen(i)
                open = i
                buffer = payloadAt(i)
            } else if (open >= 0) {
                buffer += payloadAt(i)
            }
        }
        closeOpen(count - 1)
        if (pesList.size < 2) {
            mode = Mode.UNSUPPORTED
            detail = "no audio PES"
            return null
        }

        // decode, attenuate, encode
        val encoded = encodeAdts(pesList, gain) ?: return null
        val (frames, sampleRate, channels) = encoded

        // assign the new frames to the original PES boundaries by time
        val tick = 90_000L
        val frameTicks = Math.round(1024.0 * tick / sampleRate)
        val start = pesList.first().pts
        // each new PES keeps the original PES's own PTS, so the timeline never moves.
        // Keyed by the packet it starts on, so a PES that ends up empty cannot shift the rest.
        val byFirst = HashMap<Int, Pair<Long, ByteArray>>()
        var frameAt = 0
        for (k in pesList.indices) {
            val next = if (k + 1 < pesList.size) pesList[k + 1].pts else null
            val chunk = java.io.ByteArrayOutputStream()
            while (frameAt < frames.size) {
                val time = start + frameAt * frameTicks
                if (next != null && time >= next) break
                chunk.write(adtsHeader(frames[frameAt].size, sampleRate, channels))
                chunk.write(frames[frameAt])
                frameAt++
            }
            if (chunk.size() > 0) {
                byFirst[pesList[k].firstPacket] = pesList[k].pts to chunk.toByteArray()
            }
        }
        // frames left over (the encoder's tail) go into the last PES of the segment
        if (frameAt < frames.size) {
            val last = pesList.last()
            val chunk = java.io.ByteArrayOutputStream()
            byFirst[last.firstPacket]?.let { chunk.write(it.second) }
            while (frameAt < frames.size) {
                chunk.write(adtsHeader(frames[frameAt].size, sampleRate, channels))
                chunk.write(frames[frameAt])
                frameAt++
            }
            byFirst[last.firstPacket] = last.pts to chunk.toByteArray()
        }
        if (byFirst.isEmpty()) return null

        // rebuild: everything copied, only the audio packets replaced
        val out = java.io.ByteArrayOutputStream(seg.size + 64 * 1024)
        var continuity = -1
        for (i in 0 until count) {
            val base = i * PACKET
            val replacement = byFirst[i]
            if (replacement != null) {
                if (continuity < 0) continuity = seg[base + 3].toInt() and 0x0F
                // One PES carries its length in sixteen bits, so a chunk over 64 KiB goes out as
                // several PES packets: a length of zero is only legal for a video stream id, and a
                // demuxer that checks the length drops an audio packet that claims to be endless.
                for (pes in pesPackets(streamId, replacement.first, replacement.second)) {
                    val packets = tsPackets(audioPid, pes, continuity)
                    for (packet in packets) out.write(packet)
                    continuity = (continuity + packets.size) and 0x0F
                }
            }
            if (audioPacket[i]) continue
            out.write(seg, base, PACKET)
        }
        val result = out.toByteArray()
        return if (result.size > PACKET) result else null
    }

    /**
     * The PES packets that carry [adts]: one per [MAX_PES_BODY] of it, the first with the PTS.
     *
     * Everything after the first goes without a PTS, which is what a demuxer expects: the stamp is
     * on the packet that starts the audio, and the rest continue it.
     */
    private fun pesPackets(streamId: Int, pts: Long, adts: ByteArray): List<ByteArray> =
        splitAdts(adts).mapIndexed { index, body ->
            pesPacket(streamId, if (index == 0) pts else null, body)
        }

    /**
     * [adts] cut into pieces that fit one PES each, on frame boundaries.
     *
     * A cut in the middle of a frame leaves the decoder with a header it cannot use, so the cut is
     * made where one frame ends and the next begins. When the walk cannot read a frame - a malformed
     * one - what is left is cut by bytes instead: the length of a PES still has to fit its sixteen
     * bits, and a cut inside a broken frame is the smaller harm.
     */
    private fun splitAdts(adts: ByteArray): List<ByteArray> {
        if (adts.size <= MAX_PES_BODY) return listOf(adts)
        val pieces = ArrayList<ByteArray>()
        var start = 0
        var offset = 0
        while (offset + 7 <= adts.size) {
            val frameLength = ((adts[offset + 3].toInt() and 0x03) shl 11) or
                ((adts[offset + 4].toInt() and 0xFF) shl 3) or
                ((adts[offset + 5].toInt() and 0xE0) shr 5)
            val end = offset + frameLength
            if (frameLength < 7 || end > adts.size) break
            if (end - start > MAX_PES_BODY) {
                pieces.add(adts.copyOfRange(start, offset))
                start = offset
            }
            offset = end
        }
        var tail = start
        while (tail < adts.size) {
            val end = minOf(tail + MAX_PES_BODY, adts.size)
            pieces.add(adts.copyOfRange(tail, end))
            tail = end
        }
        return pieces
    }

    /** The PES payload of one audio PES: the PTS when there is one, then the ADTS bytes. */
    private fun pesPacket(streamId: Int, pts: Long?, adts: ByteArray): ByteArray {
        val headerSize = if (pts != null) 3 + 5 else 3
        val body = ByteArray(headerSize + adts.size)
        if (pts != null) {
            body[0] = 0x80.toByte()
            body[1] = 0x80.toByte()
            body[2] = 0x05
            val stamp = pts and 0x1FFFFFFFFL
            body[3] = (0x21 or (((stamp shr 30) and 0x07).toInt() shl 1)).toByte()
            body[4] = ((stamp shr 22) and 0xFF).toByte()
            body[5] = (0x01 or (((stamp shr 15) and 0x7F).toInt() shl 1)).toByte()
            body[6] = ((stamp shr 7) and 0xFF).toByte()
            body[7] = (0x01 or ((stamp and 0x7F).toInt() shl 1)).toByte()
        } else {
            body[0] = 0x80.toByte()
            body[1] = 0x00.toByte()
            body[2] = 0x00
        }
        System.arraycopy(adts, 0, body, headerSize, adts.size)
        val length = body.size
        val header = byteArrayOf(
            0x00,
            0x00,
            0x01,
            streamId.toByte(),
            ((length shr 8) and 0xFF).toByte(),
            (length and 0xFF).toByte(),
        )
        return header + body
    }

    /** Splits a PES into 188 byte TS packets, stuffing the last one. */
    private fun tsPackets(pid: Int, pes: ByteArray, ccStart: Int): List<ByteArray> {
        val packets = ArrayList<ByteArray>()
        var cc = ccStart
        var offset = 0
        var first = true
        while (offset < pes.size || first) {
            val chunk = minOf(PACKET - 4, pes.size - offset)
            val packet = ByteArray(PACKET)
            packet[0] = 0x47
            packet[1] = ((if (first) 0x40 else 0) or ((pid shr 8) and 0x1F)).toByte()
            packet[2] = (pid and 0xFF).toByte()
            if (chunk < PACKET - 4) {
                val stuffing = PACKET - 4 - 1 - chunk
                if (stuffing <= 0) {
                    // a one byte adaptation field with no data still counts, so the packet is 188
                    packet[3] = (0x30 or cc).toByte()
                    packet[4] = 0
                    System.arraycopy(pes, offset, packet, 5, chunk)
                } else {
                    packet[3] = (0x30 or cc).toByte()
                    packet[4] = stuffing.toByte()
                    // The adaptation field's first byte is its flags, not stuffing. Filling it with
                    // 0xFF made every one of these packets claim a discontinuity, a PCR, an OPCR, a
                    // splice point and a private-data block it has no room for - and this branch is
                    // the last packet of nearly every audio PES. A demuxer that checks drops the
                    // packet (a click at every PES boundary); one that does not reads stuffing as a
                    // PCR. No flags, then stuffing.
                    packet[5] = 0
                    for (k in 1 until stuffing) packet[5 + k] = 0xFF.toByte()
                    System.arraycopy(pes, offset, packet, 5 + stuffing, chunk)
                }
            } else {
                packet[3] = (0x10 or cc).toByte()
                System.arraycopy(pes, offset, packet, 4, chunk)
            }
            packets.add(packet)
            offset += chunk
            cc = (cc + 1) and 0x0F
            first = false
        }
        return packets
    }

    /** stream id, PTS and ADTS payload of one PES packet, or null when it is not audio. */
    private fun parsePes(data: ByteArray): Triple<Int, Long?, ByteArray>? {
        if (data.size < 9) return null
        if (data[0].toInt() != 0 || data[1].toInt() != 0 || data[2].toInt() != 1) return null
        val streamId = data[3].toInt() and 0xFF
        val flags = data[7].toInt() and 0xFF
        val headerLength = data[8].toInt() and 0xFF
        var pts: Long? = null
        if (flags and 0x80 != 0 && data.size >= 14) {
            val a = (data[9].toLong() shr 1) and 0x07
            val b = (data[10].toLong() and 0xFF) shl 22
            val c = (data[11].toLong() shr 1 and 0x7F) shl 15
            val d = (data[12].toLong() and 0xFF) shl 7
            val e = data[13].toLong() shr 1 and 0x7F
            pts = (a shl 30) or b or c or d or e
        }
        val start = 9 + headerLength
        if (start >= data.size) return Triple(streamId, pts, ByteArray(0))
        return Triple(streamId, pts, data.copyOfRange(start, data.size))
    }

    private fun adtsHeader(size: Int, sampleRate: Int, channels: Int): ByteArray {
        val rates = intArrayOf(
            96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
            16000, 12000, 11025, 8000, 7350,
        )
        var index = rates.indexOfFirst { it == sampleRate }
        if (index < 0) index = 4
        val frameLength = size + 7
        return byteArrayOf(
            0xFF.toByte(),
            0xF1.toByte(),
            (((2 - 1) shl 6) or (index shl 2) or ((channels shr 2) and 0x01)).toByte(),
            (((channels and 0x03) shl 6) or ((frameLength shr 11) and 0x03)).toByte(),
            ((frameLength shr 3) and 0xFF).toByte(),
            (((frameLength and 0x07) shl 5) or 0x1F).toByte(),
            0xFC.toByte(),
        )
    }

    // ---------------------------------------------------------------- audio codec

    /** Decodes the segment's AAC, attenuates it and encodes it back. Frames, rate, channels. */
    private fun encodeAdts(
        pesList: List<Pes>,
        gain: Float,
    ): Triple<List<ByteArray>, Int, Int>? {
        val cache = cacheDir ?: return null
        val source = File.createTempFile("cast-gain", ".aac", cache)
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var extractor: MediaExtractor? = null
        try {
            java.io.FileOutputStream(source).use { stream ->
                for (pes in pesList) stream.write(pes.adts)
            }
            extractor = MediaExtractor()
            extractor.setDataSource(source.absolutePath)
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(i)
                val mime = candidate.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
                    track = i
                    format = candidate
                    break
                }
            }
            if (track < 0 || format == null) {
                mode = Mode.UNSUPPORTED
                detail = "audio is not AAC"
                return null
            }
            val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val bitrate = if (format.containsKey(MediaFormat.KEY_BIT_RATE)) {
                format.getInteger(MediaFormat.KEY_BIT_RATE).coerceIn(64_000, 320_000)
            } else {
                128_000
            }

            decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            // The gain is arithmetic on 16-bit samples, so the decoder is told to answer in 16-bit
            // rather than being left to choose: a decoder returning float samples would be read as
            // integers and the television would get noise on time instead of sound.
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            decoder.configure(format, null, null, 0)
            decoder.start()

            val outFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                sampleRate,
                channels,
            ).apply {
                setInteger(
                    MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC,
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 32 * 1024)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder.configure(outFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            val frames = ArrayList<ByteArray>()
            val info = MediaCodec.BufferInfo()
            // The encoder's own description. It shared [info] with the decoder, and draining the
            // encoder overwrote the flags of the decoder buffer being handled - so the decoder's
            // end-of-stream could be read as the encoder's and missed, and the loop then ran to the
            // 60 second rebuild timeout before failing a segment that was fine.
            val encInfo = MediaCodec.BufferInfo()
            val pcm = ByteBuffer.allocateDirect(64 * 1024)
            // What the decoder actually answers in, filled in when it says.
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
            extractor.selectTrack(track)
            var inputDone = false
            var decoderDone = false
            var encoderDone = false

            /**
             * Takes whatever the encoder has finished, which is what frees an input buffer.
             *
             * Called from the loop and from the wait for an input buffer below: the wait used to
             * give up after five seconds and drop the decoded block, and a dropped block is an
             * audible gap at a segment boundary - while the other two implementations of this same
             * job wait and drain instead.
             */
            fun drainEncoder() {
                var encIndex = encoder.dequeueOutputBuffer(encInfo, 0)
                while (encIndex >= 0) {
                    val buffer = encoder.getOutputBuffer(encIndex)!!
                    if (encInfo.size > 0) {
                        buffer.position(encInfo.offset)
                        buffer.limit(encInfo.offset + encInfo.size)
                        val data = ByteArray(encInfo.size)
                        buffer.get(data)
                        frames.add(data)
                    }
                    val eos = encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    encoder.releaseOutputBuffer(encIndex, false)
                    if (eos) encoderDone = true
                    encIndex = encoder.dequeueOutputBuffer(encInfo, 0)
                }
            }

            val deadline = System.currentTimeMillis() + REBUILD_TIMEOUT_MS
            while (!encoderDone) {
                if (System.currentTimeMillis() > deadline) {
                    mode = Mode.FAILED
                    detail = "the rebuild did not finish in ${REBUILD_TIMEOUT_MS / 1000}s"
                    return null
                }
                if (!inputDone) {
                    val index = decoder.dequeueInputBuffer(5_000)
                    if (index >= 0) {
                        val buffer = decoder.getInputBuffer(index)!!
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(
                                index,
                                0,
                                0,
                                0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                if (!decoderDone) {
                    val index = decoder.dequeueOutputBuffer(info, 5_000)
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        pcmEncoding = pcmEncodingOf(decoder.outputFormat)
                        if (pcmEncoding != AudioFormat.ENCODING_PCM_16BIT &&
                            pcmEncoding != AudioFormat.ENCODING_PCM_FLOAT
                        ) {
                            mode = Mode.UNSUPPORTED
                            detail = "the decoder answered in PCM encoding $pcmEncoding"
                            return null
                        }
                    }
                    if (index >= 0) {
                        val buffer = decoder.getOutputBuffer(index)!!
                        // Read before anything else touches [info]: the wait for an encoder input
                        // buffer below drains the encoder, and the PTS and the end-of-stream flag of
                        // this decoder buffer are what the encoder has to be given.
                        val pts = info.presentationTimeUs
                        val decEos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        if (info.size > 0) {
                            pcm.clear()
                            if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                                val bytes = attenuateFloats(buffer, info.offset, info.size, gain, pcm)
                                pcm.position(0)
                                pcm.limit(bytes)
                            } else {
                                attenuate(buffer, info.offset, info.size, gain)
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                pcm.put(buffer)
                                pcm.flip()
                            }
                            var encIndex = encoder.dequeueInputBuffer(5_000)
                            while (encIndex < 0 && System.currentTimeMillis() < deadline) {
                                drainEncoder()
                                encIndex = encoder.dequeueInputBuffer(5_000)
                            }
                            if (encIndex >= 0) {
                                val encBuffer = encoder.getInputBuffer(encIndex)!!
                                encBuffer.clear()
                                encBuffer.put(pcm)
                                encoder.queueInputBuffer(
                                    encIndex,
                                    0,
                                    pcm.limit(),
                                    pts,
                                    0,
                                )
                            }
                        }
                        decoder.releaseOutputBuffer(index, false)
                        if (decEos) {
                            decoderDone = true
                            // Waited for, not taken if it happens to be free: an encoder with every
                            // input buffer in use would otherwise never be told the sound ended, and
                            // the loop would run to the rebuild timeout with nothing to do.
                            var encIndex = encoder.dequeueInputBuffer(5_000)
                            while (encIndex < 0 && System.currentTimeMillis() < deadline) {
                                drainEncoder()
                                encIndex = encoder.dequeueInputBuffer(5_000)
                            }
                            if (encIndex >= 0) {
                                encoder.queueInputBuffer(
                                    encIndex,
                                    0,
                                    0,
                                    0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                            }
                        }
                    }
                }
                drainEncoder()
                if (frames.size > 8000) break
            }
            if (frames.isEmpty()) {
                mode = Mode.FAILED
                detail = "no encoded frames"
                return null
            }
            return Triple(frames, sampleRate, channels)
        } catch (t: Throwable) {
            logcat(LogPriority.ERROR, t) { "cast audio gain" }
            detail = t.message.orEmpty()
            mode = Mode.FAILED
            return null
        } finally {
            runCatching { source.delete() }
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { extractor?.release() }
        }
    }

    /** Multiplies the 16 bit PCM in [buffer] by [gain], clipping instead of wrapping. */
    private fun attenuate(buffer: ByteBuffer, offset: Int, size: Int, gain: Float) {
        if (gain >= 1f || size < 2) return
        // The view is made over a copy put back to the buffer's start: [offset] counts from there,
        // while asShortBuffer() starts at the buffer's own position. A decoder that hands its output
        // back with a non-zero position would otherwise shift every sample by that much, and the
        // sound would be quietly wrong instead of failing.
        val shorts = buffer.duplicate().apply { position(0) }.order(ByteOrder.nativeOrder()).asShortBuffer()
        val start = offset / 2
        val total = size / 2
        for (i in 0 until total) {
            val index = start + i
            if (index >= shorts.limit()) break
            val value = (shorts.get(index) * gain).toInt().coerceIn(-32768, 32767)
            shorts.put(index, value.toShort())
        }
    }

    /**
     * Writes the float samples in [source] into [pcm] as 16 bit, scaled by [gain], and answers how
     * many bytes it wrote. This is what a decoder that ignored the request for 16 bit gets: its
     * samples are converted here, so what reaches the encoder is always 16 bit.
     */
    private fun attenuateFloats(
        source: ByteBuffer,
        offset: Int,
        size: Int,
        gain: Float,
        pcm: ByteBuffer,
    ): Int {
        // Same as [attenuate]: [offset] is measured from the start of the buffer, not from its
        // position, so the view is made over a copy positioned there.
        val floats = source.duplicate().apply { position(0) }.order(ByteOrder.nativeOrder()).asFloatBuffer()
        val start = offset / 4
        val available = (floats.limit() - start).coerceAtLeast(0)
        val count = minOf(size / 4, available, pcm.capacity() / 2)
        val shorts = pcm.order(ByteOrder.nativeOrder()).asShortBuffer()
        for (i in 0 until count) {
            val value = (floats.get(start + i) * gain * 32767f).toInt().coerceIn(-32768, 32767)
            shorts.put(i, value.toShort())
        }
        return count * 2
    }
}

/**
 * The PCM encoding a decoder actually reports, or 16 bit when it says nothing.
 *
 * Asking for 16 bit in the configure format is a request, not a guarantee: a decoder is free to
 * answer in float, and float bytes read as shorts are noise at the right time.
 */
private fun pcmEncodingOf(format: MediaFormat?): Int {
    if (format == null || !format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
        return AudioFormat.ENCODING_PCM_16BIT
    }
    return runCatching { format.getInteger(MediaFormat.KEY_PCM_ENCODING) }
        .getOrDefault(AudioFormat.ENCODING_PCM_16BIT)
}
