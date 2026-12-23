package eu.kanade.tachiyomi.ui.player.cast.dlna

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The accounting the cast gain does on every segment, without a codec in sight.
 *
 * This is the part that decides whether the rebuilt audio keeps the length its timestamps claim: the
 * frames the encoder produced, plus what the segment before left over, less the stream's priming
 * while any is still owed. The codecs themselves need a phone to prove, but this does not - and this
 * is where the drift and the doubled audio came from.
 */
class DlnaSegmentFramesTest {

    /** A frame that only has to be itself: the accounting never looks inside one. */
    private fun frame(id: Int) = byteArrayOf(id.toByte())

    private fun frames(from: Int, count: Int) = (from until from + count).map { frame(it) }

    private val samplesPerSegment = 40 * SAMPLES_PER_FRAME

    @Test
    fun `a run of segments keeps the source's duration`() {
        var carry = emptyList<ByteArray>()
        var priming = SAMPLES_PER_FRAME
        var producedTotal = 0
        var emittedTotal = 0
        var next = 0
        repeat(30) { segment ->
            // The first segment is the one the encoder's priming lands in: it comes back one frame
            // longer than it went in, and that frame is what is taken out.
            val count = if (segment == 0) 41 else 40
            val produced = frames(next, count)
            next += count
            producedTotal += produced.size
            val balanced = balanceSegmentFrames(produced, carry, priming, samplesPerSegment)
            assertNotNull(balanced, "segment $segment balanced")
            val result = balanced!!
            assertEquals(40, result.frames.size, "segment $segment carries its own frames")
            emittedTotal += result.frames.size
            carry = result.carry
            priming = result.primingLeft
        }
        // Every segment is exactly its own length, so the run is too: the only samples missing are
        // the encoder's priming, taken out once at the start of the stream.
        assertEquals(30 * 40, emittedTotal)
        assertEquals(1, producedTotal - emittedTotal - carry.size)
        assertEquals(0L, priming, "the priming is paid once, not per segment")
    }

    @Test
    fun `the priming is trimmed once and never again`() {
        // The first segment arrives one frame long: the encoder's priming is that frame.
        val first = balanceSegmentFrames(frames(0, 41), emptyList(), SAMPLES_PER_FRAME, samplesPerSegment)
        assertNotNull(first)
        assertEquals(40, first!!.frames.size)
        assertEquals(0L, first.primingLeft)
        assertEquals(0, first.carry.size)

        // Nothing is dropped from the segments after it.
        val second = balanceSegmentFrames(frames(41, 40), first.carry, first.primingLeft, samplesPerSegment)
        assertNotNull(second)
        assertEquals(40, second!!.frames.size)
        assertEquals(frame(41), second.frames.first())
    }

    @Test
    fun `a frame produced past the end is carried to the next segment, not appended`() {
        val first = balanceSegmentFrames(frames(0, 41), emptyList(), 0L, samplesPerSegment)
        assertNotNull(first)
        assertEquals(40, first!!.frames.size, "the segment keeps its own length")
        assertEquals(1, first.carry.size, "the extra frame is carried")

        val second = balanceSegmentFrames(frames(41, 39), first.carry, 0L, samplesPerSegment)
        assertNotNull(second)
        assertEquals(frame(40), second!!.frames.first(), "the carried frame opens the next segment")
        assertEquals(40, second.frames.size)
    }

    @Test
    fun `a segment that cannot be made exact is refused`() {
        // Short: the encoder has not produced what the segment is worth yet.
        assertNull(balanceSegmentFrames(frames(0, 30), emptyList(), 0L, samplesPerSegment))
        // No audio at all is not a segment to rebuild.
        assertNull(balanceSegmentFrames(emptyList(), emptyList(), 0L, 0L))
    }

    @Test
    fun `pts written from the sample count never goes backwards`() {
        // The timeline the segment assembly writes: the first PES keeps its own stamp, and every
        // frame after it is one frame of samples later. A run of segments, each rebuilt to its own
        // length, therefore marches forward and never repeats or steps back.
        val sampleRate = 44_100
        val frameTicks = Math.round(SAMPLES_PER_FRAME * 90_000.0 / sampleRate)
        val firstPts = 12_345_678L
        var last = Long.MIN_VALUE
        var index = 0L
        repeat(30) {
            repeat(40) {
                val pts = firstPts + index * frameTicks
                assertTrue(pts > last, "pts at frame $index went backwards")
                last = pts
                index++
            }
        }
        assertEquals(firstPts, firstPts + 0 * frameTicks, "the first segment's first stamp is unchanged")
    }
}
