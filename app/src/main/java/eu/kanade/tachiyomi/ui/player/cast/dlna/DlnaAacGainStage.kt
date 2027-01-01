package eu.kanade.tachiyomi.ui.player.cast.dlna

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.nio.ByteBuffer

/** One AAC frame is 1024 samples at any rate. */
internal const val SAMPLES_PER_FRAME = 1024L

/**
 * The most the encoder's holdback may carry into the next segment: one frame.
 *
 * At file level beside [SAMPLES_PER_FRAME], because [balanceSegmentFrames] is a top-level function and
 * has no companion to resolve against - declared in the class's private companion it was an unresolved
 * reference and the gate went red on it.
 */
internal const val MAX_CARRY_FRAMES = 1

/** What one segment's frames come to once the stream's priming and the encoder's carry are counted. */
internal data class SegmentFrames(
    val frames: List<ByteArray>,
    val carry: List<ByteArray>,
    val primingLeft: Long,
    /** True when the encoder's priming could not be trimmed and was left in the sound. */
    val primingLeftIn: Boolean = false,
)

/**
 * Balances one segment's frames against the samples it brought.
 *
 * This is the whole of the accounting, kept out of the codec code so it can be tested without a
 * phone: the frames the encoder produced, plus whatever the last segment left over, gives the frames
 * this segment is worth. Anything past that is carried into the next segment rather than appended to
 * this one - a segment that carried more audio than its own timestamps claim is how the sound slid
 * out of step with the picture in the first place.
 *
 * Returns null only when the encoder is more than its own holdback short, and the caller then serves
 * the segment as it came.
 */
internal fun balanceSegmentFrames(
    produced: List<ByteArray>,
    carry: List<ByteArray>,
    primingLeft: Long,
    inputSamples: Long,
): SegmentFrames? {
    if (inputSamples <= 0L) return null
    val all = carry + produced
    val keep = (inputSamples / SAMPLES_PER_FRAME).toInt()
    if (keep <= 0) return null
    // Never demand a frame the encoder cannot have produced. A MediaCodec encoder cannot hand back
    // more frames than it was fed, and it holds its last one until it is fed again, so a first segment
    // that brought N frames comes back with N-1 and no spare frame at all. The old rule required
    // (carry + produced) minus one priming frame to be at least N: impossible on the first segment and
    // one short for ever after, so every segment was served as it came, the carry grew to about N-2
    // frames, and the set played the previous segment's sound under this one's timestamps.
    //
    // One frame short is that holdback and is accepted: the frame arrives with the next segment, where
    // the carry and the new frames are counted together.
    if (all.size + 1 < keep) return null
    // The priming is taken out of the encoder's own first frames when there is a frame to spare, and
    // left in the sound when there is not: 23ms of silence at the very start of the stream is not
    // audible, a segment of lag for the whole cast is.
    val spare = all.size - keep
    val drop = if (primingLeft > 0 && spare > 0) {
        minOf(primingLeft / SAMPLES_PER_FRAME, spare.toLong()).toInt()
    } else {
        0
    }
    // The debt is never paid by cutting a frame out of a later segment. The encoder's priming is
    // already in the sound at the head of the stream; if the head segment had no spare frame the lead
    // stays in and the debt is settled at zero, because the alternative is dropping 23ms of real audio
    // at the first segment that overshoots - about eight seconds into every cast. Nobody hears 23ms of
    // lead; everybody hears a cut.
    val primingLeftIn = primingLeft > 0 && drop == 0
    val priming = if (drop > 0) primingLeft - drop * SAMPLES_PER_FRAME else 0L
    val usable = all.drop(drop)
    val take = minOf(keep, usable.size)
    // The carry is the encoder's holdback and nothing more. An encoder that came back with more than
    // one frame past the segment's own length has already shipped more audio than the stamps claim,
    // and carrying all of it left the rest of the cast permanently behind - a bounded lag, but one
    // that never comes back. The excess is dropped, the way a segment served untouched contributes
    // nothing: 23ms of one segment's tail against a cast that stays in step with the picture.
    val carried = usable.drop(take).take(MAX_CARRY_FRAMES)
    return SegmentFrames(usable.take(take), carried, priming, primingLeftIn)
}

/**
 * The gain stage for one cast, alive for the whole stream.
 *
 * A decoder and an encoder used to be created for every segment and thrown away with it. An AAC
 * encoder adds its priming at the start of an encode and pads the end of it, so a stream rebuilt two
 * seconds at a time collected those samples once per segment: the audio grew a little longer than
 * the timestamps it sat in, every boundary clicked, and the set played sound that had drifted out of
 * step with the picture - the crackling, slow, unintelligible audio that was reported.
 *
 * Here the pair is built once and kept: the priming is paid once at the start of the stream instead
 * of once per segment, the encoder's output stays continuous, and each segment is asked to give back
 * exactly as many samples as it was given. When it cannot - a codec refuses its configuration, the
 * sample count does not balance, the encoder stalls - [encode] returns null and the segment is served
 * exactly as it came. Corrupted audio is worse than loud audio: the set can always be turned down.
 *
 * Everything is single threaded by the caller's own lock ([DlnaAudioGain] rebuilds one segment at a
 * time), so no state here is guarded.
 */
internal class DlnaAacGainStage {

    private var decoder: MediaCodec? = null
    private var encoder: MediaCodec? = null
    private var sampleRate = 0
    private var channels = 0
    private var bitrate = 128_000

    /** What the decoder answers with, which is what the encoder is built at. */
    private var outputRate = 0
    private var outputChannels = 0

    /** The real PCM samples this segment brought, counted from the decoder's buffers. */
    private var segmentSamples = 0L
    private var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

    /** How many of the encoder's first samples are its own priming and are not sound he should hear. */
    private var primingLeft = PRIMING_SAMPLES

    /** Set when the stage has failed in a way that will not improve: every segment is served as it came. */
    var failed: Boolean = false
        private set

    /** Why [failed] is set, for the cast bar. */
    var failureDetail: String = ""
        private set

    /**
     * Rebuilds one segment's ADTS audio with [gain] applied, or null when it cannot be done exactly.
     *
     * [adts] is the audio of the segment as it arrived, frame by frame; the answer is the same audio
     * with the same number of samples, so the segment it goes back into keeps its own duration and
     * its own timestamps.
     */
    fun encode(adts: ByteArray, gain: Float): Result? {
        if (failed) return null
        val frames = framesOf(adts)
        if (frames.isEmpty()) return null
        val format = formatOf(frames.first())
            ?: if (decoder != null && sampleRate > 0) {
                // A channel configuration of 0 is legal AAC and says nothing a codec can be built
                // from. Once the stream's format is known the segment is rebuilt at that format, and
                // before it is, the segment is served as it came. One odd segment is not a reason to
                // give the gain up for the rest of the cast, which is what fail() did here.
                AacFormat(sampleRate, channels, bitrate)
            } else {
                return bail("the audio header could not be read")
            }
        if (!ensureCodecs(format)) return null
        val decoder = decoder ?: return null
        // The encoder is built on the decoder's first output format, so it may not exist yet: every
        // place that uses it takes the field and returns early when it is still missing.

        // Filled while the segment is decoded; the frames the ADTS header counted are only the
        // encoder's side of the same arithmetic.
        segmentSamples = 0L
        var inputSamples = 0L
        // Only this segment's own frames are collected here; the frames carried over from the last
        // one are handed to the accounting separately, so that a segment which cannot be balanced
        // leaves them where they were instead of losing them.
        val out = ArrayList<ByteArray>(frames.size + 2)
        val info = MediaCodec.BufferInfo()
        val encInfo = MediaCodec.BufferInfo()
        val pcm = ByteBuffer.allocateDirect(PCM_BYTES)
        val deadline = System.currentTimeMillis() + SEGMENT_TIMEOUT_MS

        fun drainEncoder() {
            val enc = encoder ?: return
            while (true) {
                val index = enc.dequeueOutputBuffer(encInfo, 0)
                if (index < 0) return
                val buffer = enc.getOutputBuffer(index) ?: continue
                // csd-0 and the like are configuration, not sound: written into the stream as an
                // ADTS frame they would be counted as samples and played as noise.
                if (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                    encInfo.size = 0
                }
                if (encInfo.size > 0) {
                    buffer.position(encInfo.offset)
                    buffer.limit(encInfo.offset + encInfo.size)
                    val data = ByteArray(encInfo.size)
                    buffer.get(data)
                    out.add(data)
                }
                enc.releaseOutputBuffer(index, false)
            }
        }

        try {
            for (frame in frames) {
                var index = decoder.dequeueInputBuffer(INPUT_TIMEOUT_US)
                while (index < 0 && System.currentTimeMillis() < deadline) {
                    index = decoder.dequeueInputBuffer(INPUT_TIMEOUT_US)
                }
                if (index < 0) return bail("the decoder took no input")
                val input = decoder.getInputBuffer(index) ?: return bail("the decoder gave no buffer")
                input.clear()
                input.put(frame)
                // A timestamp is not carried through: the segment's own PES stamps are kept, and the
                // frame times inside it come from the sample count, which is what makes them agree
                // with the audio the encoder actually produced.
                decoder.queueInputBuffer(index, 0, frame.size, 0, 0)

                while (true) {
                    val outIndex = decoder.dequeueOutputBuffer(info, INPUT_TIMEOUT_US)
                    if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (!configureEncoder(decoder.outputFormat)) return null
                        pcmEncoding = pcmEncodingOf(decoder.outputFormat)
                        if (pcmEncoding != AudioFormat.ENCODING_PCM_16BIT &&
                            pcmEncoding != AudioFormat.ENCODING_PCM_FLOAT
                        ) {
                            fail("the decoder answered in PCM encoding $pcmEncoding")
                            return null
                        }
                        continue
                    }
                    if (outIndex < 0) break
                    val buffer = decoder.getOutputBuffer(outIndex) ?: continue
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (info.size > 0) {
                        // Counted from the decoder's own buffer: HE-AAC answers with 2048 samples per
                        // frame at twice the header's rate, and assuming 1024 per frame made the
                        // segment worth half the audio it really was.
                        segmentSamples += samplesIn(info.size)
                        val samples = queueToEncoder(buffer, info, gain, pcm, encInfo, out, deadline)
                        if (!samples) {
                            decoder.releaseOutputBuffer(outIndex, false)
                            return bail("the encoder took no input")
                        }
                    }
                    decoder.releaseOutputBuffer(outIndex, false)
                    drainEncoder()
                }
            }
            drainEncoder()
            inputSamples = segmentSamples

            // What the segment must give back: as many samples as it brought. Nothing is waited for
            // here. The encoder holds its last frame until it is fed again, so waiting for it in this
            // segment could not produce it: the loop spun for the whole segment timeout, the set's
            // request hung behind it, and the segment then went out untouched with about a full
            // segment of audio carried into the next one. The accounting accepts the holdback.
            drainEncoder()
            val balanced = balanceSegmentFrames(out, carry, primingLeft, inputSamples)
            if (balanced == null) {
                // The frames this segment produced go with it, exactly as the two other bail paths do.
                // Appending them to the carry played that stretch twice - the segment went out with
                // its own audio and its rebuilt frames came back in the next one - and every segment
                // after it then took its frames off the front of a full carry, so the rest of the cast
                // ran about two seconds behind its timestamps with nothing to re-anchor it. A segment
                // served untouched contributes nothing to the carry.
                return bail("the segment came back short of the samples it brought")
            }
            val answer = balanced.frames
            carry = balanced.carry
            primingLeft = balanced.primingLeft
            // One line on the first segment, for the device pass: what the stream is, how much of the
            // encoder's priming was taken out, and whether the segment balanced. Nothing per segment
            // after that - a cast would fill the log with it.
            if (!reported) {
                reported = true
                val framesIn = inputSamples / SAMPLES_PER_FRAME
                val primingSaid = if (balanced.primingLeftIn) {
                    "priming left in (23ms of encoder lead, not removable)"
                } else {
                    "priming trimmed ${PRIMING_SAMPLES - primingLeft} samples"
                }
                logcat(LogPriority.INFO) {
                    // What it measures, said as frames: the audio the segment brought, the frames the
                    // encoder produced for it, what was kept and what was carried. A device that never
                    // emits the held frame shows up here as produced pinned one short of the input.
                    "cast gain: ${outputRate}Hz ${outputChannels}ch " +
                        "(header ${sampleRate}Hz ${channels}ch), " +
                        "$primingSaid, " +
                        "segment: $framesIn frame(s) in, ${out.size} frame(s) produced, " +
                        "${answer.size} kept, ${carry.size} carried"
                }
            }
            return Result(answer, outputRate, outputChannels)
        } catch (t: Throwable) {
            logcat(LogPriority.ERROR, t) { "cast audio gain" }
            fail(t.message.orEmpty())
            return null
        }
    }

    /** Frames the encoder produced past the end of the segment that was asked for. */
    private var carry: List<ByteArray> = emptyList()

    /** Whether the one-line report of the stream has been written. */
    private var reported = false

    private fun queueToEncoder(
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo,
        gain: Float,
        pcm: ByteBuffer,
        encInfo: MediaCodec.BufferInfo,
        out: MutableList<ByteArray>,
        deadline: Long,
    ): Boolean {
        val encoder = encoder ?: return false
        // The decoder can answer with more than one buffer's worth - a 7.1 stream, or a decoder that
        // hands back more than a frame - so what it gives is fed in as many buffers as it needs,
        // whole samples at a time. Copying it into one buffer threw BufferOverflowException, which
        // the outer catch turned into fail() - the permanent kind, every later segment served as it
        // came - and clamping it instead would have dropped the tail of the sound. The float path
        // and this one now do the same thing.
        val perSample = if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
        val end = info.offset + info.size
        var offset = info.offset
        do {
            val chunk = ((minOf(PCM_BYTES, end - offset)) / perSample) * perSample
            // Not even one whole sample left: there is nothing to queue and nothing to advance by.
            if (chunk <= 0) break
            pcm.clear()
            if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                val bytes = DlnaAudioGain.attenuateFloats(buffer, offset, chunk, gain, pcm)
                pcm.position(0)
                pcm.limit(bytes)
            } else {
                DlnaAudioGain.attenuate(buffer, offset, chunk, gain)
                // A view, so the decoder's own buffer keeps its position and limit: attenuate reads
                // it from the start, and a limit left behind by this loop would cut the next chunk.
                val view = buffer.duplicate()
                view.position(offset)
                view.limit(offset + chunk)
                pcm.put(view)
                pcm.flip()
            }
            if (!queueOne(encoder, pcm, encInfo, out, deadline)) return false
            offset += chunk
        } while (offset < end)
        return true
    }

    /** Queues everything [pcm] holds, across as many of the encoder's own buffers as it takes. */
    private fun queueOne(
        encoder: MediaCodec,
        pcm: ByteBuffer,
        encInfo: MediaCodec.BufferInfo,
        out: MutableList<ByteArray>,
        deadline: Long,
    ): Boolean {
        while (pcm.hasRemaining()) {
            var index = encoder.dequeueInputBuffer(INPUT_TIMEOUT_US)
            while (index < 0 && System.currentTimeMillis() < deadline) {
                drainInto(encoder, encInfo, out)
                index = encoder.dequeueInputBuffer(INPUT_TIMEOUT_US)
            }
            if (index < 0) return false
            val input = encoder.getInputBuffer(index) ?: return false
            input.clear()
            // The encoder's own buffer is the bound, whatever this stage prepared: writing past it
            // throws, and the exception took the level down for the rest of the cast.
            val size = minOf(pcm.remaining(), input.remaining())
            val view = pcm.duplicate()
            view.limit(pcm.position() + size)
            input.put(view)
            pcm.position(pcm.position() + size)
            encoder.queueInputBuffer(index, 0, size, 0, 0)
        }
        return true
    }

    private fun drainInto(
        encoder: MediaCodec,
        encInfo: MediaCodec.BufferInfo,
        out: MutableList<ByteArray>,
    ) {
        while (true) {
            val index = encoder.dequeueOutputBuffer(encInfo, 0)
            if (index < 0) return
            val buffer = encoder.getOutputBuffer(index) ?: continue
            if (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) encInfo.size = 0
            if (encInfo.size > 0) {
                buffer.position(encInfo.offset)
                buffer.limit(encInfo.offset + encInfo.size)
                val data = ByteArray(encInfo.size)
                buffer.get(data)
                out.add(data)
            }
            encoder.releaseOutputBuffer(index, false)
        }
    }

    /** Builds the pair once, and only ever for the format the stream actually is. */
    private fun ensureCodecs(format: AacFormat): Boolean {
        if (decoder != null) {
            // The decoder alone is the test: the encoder is built later, from the decoder's first
            // output format, so the pair is incomplete on purpose for the first segment - and gating
            // the reuse on both of them took this branch there and replaced a working decoder without
            // releasing it, one codec instance per segment.
            //
            // A stream that changes its rate or its channels mid-way is not this stage's to rebuild:
            // the timestamps already written assume one format, and silently resampling is exactly
            // the wrong-pitch sound this is here to prevent.
            return if (format.sampleRate == sampleRate && format.channels == channels) {
                true
            } else {
                fail("the audio changed format mid-stream")
                false
            }
        }
        // Anything held is released before it is replaced, never overwritten.
        runCatching { decoder?.stop() }
        runCatching { decoder?.release() }
        runCatching { encoder?.stop() }
        runCatching { encoder?.release() }
        decoder = null
        encoder = null
        return try {
            val decoderFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                format.sampleRate,
                format.channels,
            ).apply {
                setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            }
            val newDecoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            newDecoder.configure(decoderFormat, null, null, 0)
            newDecoder.start()

            decoder = newDecoder
            sampleRate = format.sampleRate
            channels = format.channels
            bitrate = format.bitrate
            // The encoder is not built yet: it is built from what the decoder answers, because an
            // HE-AAC stream names half its real rate in the ADTS header and the decoder then hands
            // back twice the samples per frame at twice the rate. Built from the header, the encoder
            // took those samples at the wrong rate and the set played the first half of every
            // segment an octave low - garbled, with the duration intact.
            encoder = null
            outputRate = 0
            outputChannels = 0
            true
        } catch (t: Throwable) {
            logcat(LogPriority.ERROR, t) { "cast audio gain" }
            fail(t.message.orEmpty())
            false
        }
    }

    /**
     * Builds the encoder at the rate and the channels the decoder actually answers with.
     *
     * The first answer builds it. A second answer that names a different rate means the stream
     * changed shape under the timeline already written, and that segment goes out untouched rather
     * than resampled.
     */
    private fun configureEncoder(output: MediaFormat?): Boolean {
        val rate = output?.getInteger(MediaFormat.KEY_SAMPLE_RATE) ?: return true
        val channelCount = output.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        if (encoder != null) {
            return if (rate == outputRate && channelCount == outputChannels) {
                true
            } else {
                bail("the decoder's output changed rate mid-stream")
                false
            }
        }
        return try {
            val encoderFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                rate,
                channelCount,
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate.coerceIn(64_000, 320_000))
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, PCM_BYTES)
            }
            val newEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            newEncoder.configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            newEncoder.start()
            encoder = newEncoder
            outputRate = rate
            outputChannels = channelCount
            true
        } catch (t: Throwable) {
            logcat(LogPriority.ERROR, t) { "cast audio gain" }
            fail(t.message.orEmpty())
            false
        }
    }

    /** The samples in a decoder buffer of [bytes], for the format it is answering in. */
    private fun samplesIn(bytes: Int): Long {
        val perSample = if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
        val channelCount = outputChannels.takeIf { it > 0 } ?: channels
        return (bytes / (perSample * channelCount)).toLong()
    }

    /** Releases the pair. Called when the cast ends, not per segment. */
    fun release() {
        runCatching { decoder?.stop() }
        runCatching { decoder?.release() }
        runCatching { encoder?.stop() }
        runCatching { encoder?.release() }
        decoder = null
        encoder = null
        clearAccounting()
    }

    /**
     * Forgets the stream entirely: the codecs and everything counted against them.
     *
     * A new episode is a new stream even when the sample rate is the same, so the priming is owed
     * again and nothing of the last one's audio is carried into it.
     */
    fun reset() {
        release()
    }

    private fun clearAccounting() {
        primingLeft = PRIMING_SAMPLES
        carry = emptyList()
        failed = false
        failureDetail = ""
        reported = false
        sampleRate = 0
        channels = 0
        outputRate = 0
        outputChannels = 0
        segmentSamples = 0L
        bitrate = 128_000
    }

    /** Whether this stage is still able to do its job, for the cast bar. */
    private fun fail(detail: String) {
        failed = true
        failureDetail = detail
    }

    private fun bail(detail: String): Result? {
        // Not a permanent failure: the next segment may well balance. The segment is served as it
        // came and the bar says the gain is not in effect for what is playing.
        failureDetail = detail
        return null
    }

    data class Result(
        val frames: List<ByteArray>,
        val sampleRate: Int,
        val channels: Int,
    )

    private data class AacFormat(val sampleRate: Int, val channels: Int, val bitrate: Int)

    /**
     * The ADTS frames in [adts], one buffer each.
     *
     * The decoder is fed one frame at a time, the way an ADTS stream is defined: each header carries
     * its own length in thirteen bits, so the stream is walked rather than guessed at. A frame that
     * claims a length past the end is dropped, and the walk stops there instead of reading on into
     * whatever follows.
     */
    private fun framesOf(adts: ByteArray): List<ByteArray> {
        val frames = ArrayList<ByteArray>()
        var offset = 0
        while (offset + 7 <= adts.size) {
            if ((adts[offset].toInt() and 0xFF) != 0xFF || (adts[offset + 1].toInt() and 0xF0) != 0xF0) {
                // Not a sync word: the audio of this segment cannot be walked, so none of it is used.
                return emptyList()
            }
            val length = ((adts[offset + 3].toInt() and 0x03) shl 11) or
                ((adts[offset + 4].toInt() and 0xFF) shl 3) or
                ((adts[offset + 5].toInt() and 0xE0) shr 5)
            if (length < 7 || offset + length > adts.size) return emptyList()
            frames.add(adts.copyOfRange(offset, offset + length))
            offset += length
        }
        return frames
    }

    /** Reads the sample rate, the channels and the bitrate out of one ADTS header. */
    private fun formatOf(frame: ByteArray): AacFormat? {
        if (frame.size < 7) return null
        val b2 = frame[2].toInt() and 0xFF
        val b3 = frame[3].toInt() and 0xFF
        val rateIndex = (b2 and 0x3C) shr 2
        val rate = ADTS_RATES.getOrNull(rateIndex) ?: return null
        val channelConfig = ((b2 and 0x01) shl 2) or ((b3 and 0xC0) shr 6)
        if (channelConfig == 0) return null
        return AacFormat(rate, channelConfig, 128_000)
    }

    private companion object {
        /**
         * What an AAC-LC encoder puts in front of the sound: one frame of priming, which is dropped
         * once at the start of the stream instead of being left inside every segment.
         */
        const val PRIMING_SAMPLES = SAMPLES_PER_FRAME

        const val INPUT_TIMEOUT_US = 10_000L

        /**
         * What one pass of PCM may be: the encoder's own input buffer.
         *
         * The PCM buffer was 64 KB while the encoder was told to expect 32 KB, so a 5.1 decoder
         * answering in float could hand back more than the encoder's buffer holds, input.put threw
         * and the level stayed off for the rest of the cast.
         */
        const val PCM_BYTES = 32 * 1024
        const val SEGMENT_TIMEOUT_MS = 20_000L

        /** The sample rates an ADTS header can name, by its four-bit index. */
        val ADTS_RATES = intArrayOf(
            96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
            16000, 12000, 11025, 8000, 7350, 0, 0, 0,
        )
    }
}
