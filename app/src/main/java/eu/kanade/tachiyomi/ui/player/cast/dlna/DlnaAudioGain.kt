package eu.kanade.tachiyomi.ui.player.cast.dlna

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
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
     * The longest a segment waits its turn before it is served as it came.
     *
     * A prefetching set asks for several segments at once, each on its own thread, and one rebuild
     * can take the stage's own segment timeout: waiting for a turn that long is what left the set
     * with segments that never arrived. A few seconds covers the ordinary case, where the segments
     * come one after another, and no segment can stall the set.
     */
    private const val WAIT_FOR_TURN_MS = 4_000L

    /** The longest the end of a cast waits for a rebuild in flight before it frees the pair anyway. */
    private const val RELEASE_WAIT_MS = 10_000L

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

        /**
         * The stream is being gained, but this segment was served exactly as it came: it could not
         * be made exact. The level is in the sound around it and not in that one segment, and the
         * bar says which of the two it is looking at.
         */
        PARTIAL,

        /** A rebuild failed on a segment: the original bytes went through for it. */
        FAILED,
    }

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
        // The gain stage belongs to the stream that was playing, not to the app: a decoder, an
        // encoder, the priming still owed and the frames carried over are all the last episode's.
        // Left in place, the next episode inherited them - and an episode at a different sample rate
        // was then read as a stream that changed format mid-way, which failed the stage for the rest
        // of the cast.
        // Under the rebuild lock: a worker may be inside doRebuild or encode on another thread, and
        // resetting the codecs under it made that worker throw - caught as a stage failure, after
        // which the level silently stopped applying for the rest of the cast.
        if (!withRebuildLock(WAIT_FOR_TURN_MS, stage::reset)) {
            // The worker inside the rebuild is the only thread allowed to touch the codecs; the close
            // is handed to it, and taken back here if it has already left.
            closePairAfterWait("a rebuild outlasted the new stream")
        }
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
        if (releasePending) {
            // The bar stops claiming the level is in the sound: this segment goes out as it came.
            noteServedUntouched()
            return null
        }
        // One rebuild at a time. NanoHTTPD answers segment requests on several threads: two rebuilds
        // at once meant two codec pairs on a phone that usually has one, and `mode`/`detail` written
        // from both.
        //
        // The wait is bounded, and a segment whose turn does not come is served as it came. Waiting
        // for the whole rebuild put the set's own request thread behind a rebuild of up to a minute,
        // and a set that prefetches four segments could have three of them queued behind rebuilds
        // while it waited for a segment that never arrived. One segment at the wrong loudness is a
        // far smaller harm than a stall.
        if (!rebuildLock.tryLock(WAIT_FOR_TURN_MS, TimeUnit.MILLISECONDS)) {
            // Served at full level while the segments around it are gained, and nothing was rebuilt
            // for it: said here the way the Range path says it, or the bar claims the level is in a
            // sound it is not in.
            noteServedUntouched()
            return null
        }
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
                // Three different things, said as three: a stream this stage cannot rebuild at all,
                // a stage that has given up for the rest of the cast, and one segment that could not
                // be made exact while the stream around it is being gained.
                if (stage.failed) {
                    mode = Mode.FAILED
                } else if (mode == Mode.REMUX || mode == Mode.PARTIAL) {
                    mode = Mode.PARTIAL
                }
                // READY stays READY: a segment that failed before anything has been rebuilt says
                // nothing about the stream yet, and UNSUPPORTED is what makes appliedLevel read
                // 100%, gainGivenUp read true, and a press take the set's own volume road. The
                // stream is only called unrebuildable once a segment has actually been parsed and
                // found to be outside what this stage handles.
            } else {
                mode = Mode.REMUX
            }
            return result
        } finally {
            // The last thing done while still holding the lock, on the only thread that may touch the
            // codecs.
            drainPendingRelease()
            rebuildLock.unlock()
        }
    }

    /**
     * A segment that goes through without a rebuild being tried at all.
     *
     * A seek asks for a Range and is served exactly as it came, so nothing was rebuilt for it and the
     * level is not in it. Left unsaid, the bar claimed the level was applied while the set played one
     * segment at full volume.
     */
    fun noteServedUntouched() {
        if (mode == Mode.REMUX || mode == Mode.PARTIAL) mode = Mode.PARTIAL
    }

    /**
     * A problem with this segment, not with the stream.
     *
     * A segment without a PAT, without two audio PES, or whose audio is not ADTS AAC says nothing
     * about the one after it. The stream is only called unrebuildable when nothing has ever been
     * rebuilt from it; once something has, this is one segment served untouched and it is reported
     * as that - otherwise a single bad segment told him the whole feature was off, and a press in
     * that window took the set's own road for the rest of the cast.
     */
    private fun segmentUnrebuildable(reason: String) {
        detail = reason
        mode = if (mode == Mode.REMUX || mode == Mode.PARTIAL) Mode.PARTIAL else Mode.UNSUPPORTED
    }

    /** One rebuild at a time: two at once meant two codec pairs and shared state written twice. */
    private val rebuildLock = ReentrantLock()

    /**
     * Set when the pair had to be freed but the lock was held: the worker does it as it leaves.
     *
     * Until then the stage is unusable and every segment is served exactly as it came - the honest
     * state, and the one that cannot turn a close into a stage failure on a set that cannot turn
     * itself down.
     */
    @Volatile
    private var releasePending = false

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
            segmentUnrebuildable("no ADTS AAC audio")
            return null
        }

        // collect the audio PES packets: a PES owns only the packets of the audio pid
        val audioPacket = BooleanArray(count)
        val pesList = ArrayList<Pes>()
        /** Where each PES that was read at all sits, so the ones that are rebuilt can be marked. */
        val pesSpan = HashMap<Int, Int>()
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
                    pesSpan[open] = last
                }
            }
            open = -1
            buffer = ByteArray(0)
        }

        for (i in 0 until count) {
            if (pidAt(i) != audioPid) continue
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
            segmentUnrebuildable("no audio PES")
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

        // Only a PES this stage really rebuilds leaves the output. Every packet of the audio pid
        // used to be flagged here and then skipped, so a PES that failed to parse - or one that
        // ended with no frames to carry - had its audio taken out of the segment instead of being
        // copied through as it came.
        for ((first, last) in pesSpan) {
            if (!byFirst.containsKey(first)) continue
            for (i in first..last) audioPacket[i] = true
        }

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

    /**
     * The gain stage for this cast: one decoder and one encoder, alive for the whole stream.
     *
     * They used to be built and thrown away for every segment, and an AAC encoder pays its priming
     * and its padding once per encode - so the stream grew a few milliseconds longer every two
     * seconds and the set played audio that had drifted out of step with its own timestamps.
     * [DlnaAacGainStage] holds the pair across segments and balances each one against the samples it
     * brought.
     */
    private val stage = DlnaAacGainStage()

    /** Releases the stream's codecs. Called when the cast ends, never between segments. */
    fun releaseStage() {
        // Under the same lock, for the same reason: releasing a MediaCodec a worker is inside threw
        // there, the throw was caught as a stage failure, and the level stopped applying for the rest
        // of the cast on a set that cannot turn itself down. The wait is longer than a segment's
        // because nothing is waiting on this one, and the pair is still freed if it runs out - the
        // codec instances have to be back before the next cast.
        // Never released from this thread while a worker may be inside encode: that threw in the
        // worker's codec call, encode caught it as a stage failure, and the level stopped applying for
        // the rest of the cast. A stage's own segment budget is 20s, so a wait short enough to be safe
        // is not long enough to be sure - the close is handed over instead.
        if (!withRebuildLock(RELEASE_WAIT_MS, stage::release)) {
            closePairAfterWait("a rebuild outlasted the cast")
        }
    }

    /**
     * Hands the close to the worker, and takes it back if the worker has already left.
     *
     * The flag alone could strand itself: a worker may read it a moment before it is set and unlock
     * without freeing, and then nobody takes the lock again - rebuild() answers null for ever, the
     * level never applies on any cast again, and the bar goes on saying it does. Taking the lock once
     * more either finds it free, and frees the pair here, or leaves the job to the worker inside.
     */
    private fun closePairAfterWait(why: String) {
        releasePending = true
        if (withRebuildLock(WAIT_FOR_TURN_MS, ::drainPendingRelease)) {
            logcat(LogPriority.INFO) { "cast audio gain: $why; the pair was freed after it" }
            return
        }
        logcat(LogPriority.WARN) { "cast audio gain: $why; it frees the pair as it leaves" }
    }

    /** Frees the pair if a close was left pending. Called only with the rebuild lock held. */
    private fun drainPendingRelease() {
        if (!releasePending) return
        releasePending = false
        runCatching { stage.release() }
    }

    /**
     * Runs [block] with the rebuild lock held, waiting up to [waitMs].
     *
     * Every touch of the codecs goes through here. False when the wait ran out, and the caller then
     * says so and does the work anyway rather than leaking a codec pair.
     */
    private fun withRebuildLock(waitMs: Long, block: () -> Unit): Boolean {
        if (!rebuildLock.tryLock(waitMs, TimeUnit.MILLISECONDS)) return false
        try {
            block()
        } finally {
            rebuildLock.unlock()
        }
        return true
    }

    /**
     * Rebuilds the audio of one segment.
     *
     * The answer is the same number of samples the segment brought, so the segment keeps its own
     * duration and its own PES timestamps. Null means this segment is served exactly as it came: a
     * codec refused its configuration, the sample count did not balance, or the stream is not one
     * this stage can rebuild.
     */
    private fun encodeAdts(pesList: List<Pes>, gain: Float): Triple<List<ByteArray>, Int, Int>? {
        val adts = java.io.ByteArrayOutputStream()
        for (pes in pesList) adts.write(pes.adts)
        val result = stage.encode(adts.toByteArray(), gain)
        if (result == null) {
            if (stage.failed) {
                mode = Mode.FAILED
                detail = stage.failureDetail
            } else if (stage.failureDetail.isNotEmpty()) {
                // The segment is served as it came, and what is said is what the cast bar shows: the
                // gain is not in effect for this stream, not that it is.
                detail = stage.failureDetail
            }
            return null
        }
        return Triple(result.frames, result.sampleRate, result.channels)
    }

    /** Multiplies the 16 bit PCM in [buffer] by [gain], clipping instead of wrapping. */
    internal fun attenuate(buffer: ByteBuffer, offset: Int, size: Int, gain: Float) {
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
    internal fun attenuateFloats(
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
internal fun pcmEncodingOf(format: MediaFormat?): Int {
    if (format == null || !format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
        return AudioFormat.ENCODING_PCM_16BIT
    }
    return runCatching { format.getInteger(MediaFormat.KEY_PCM_ENCODING) }
        .getOrDefault(AudioFormat.ENCODING_PCM_16BIT)
}
