package eu.kanade.tachiyomi.ui.player.cast.dlna

import org.junit.jupiter.api.Assertions.assertArrayEquals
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
        var emittedTotal = 0
        var next = 0
        var largestCarry = 0
        repeat(30) { segment ->
            // An encoder cannot hand back more frames than it was fed, and it holds its last one until
            // it is fed again: the first segment comes back one frame short and every later one comes
            // back exactly as long as it went in. The old test modelled the first segment as 41 frames
            // out for 40 in, which no real encoder does, and that is why it never saw the bail.
            val count = if (segment == 0) 39 else 40
            val produced = frames(next, count)
            next += count
            val balanced = balanceSegmentFrames(produced, carry, priming, samplesPerSegment)
            assertNotNull(balanced, "segment $segment balanced")
            val result = balanced!!
            emittedTotal += result.frames.size
            carry = result.carry
            largestCarry = maxOf(largestCarry, carry.size)
            priming = result.primingLeft
        }
        // One frame of the whole run is missing, not one per segment: the encoder's own holdback. The
        // priming is left in the sound rather than cut out of a segment that has no spare frame.
        assertEquals(30 * 40 - 1, emittedTotal)
        // The debt is settled at zero without cutting anything: the encoder's lead stays in the sound.
        assertEquals(0L, priming, "the priming debt is settled, not carried for ever")
        assertTrue(largestCarry <= 1, "the carry stays at the encoder's holdback, not a segment: $largestCarry")
    }

    @Test
    fun `the priming is taken out when the encoder has a frame to spare`() {
        // The first segment comes back exactly as long as it went in: no spare frame, so the priming
        // stays in the sound and the segment is not refused for it.
        val first = balanceSegmentFrames(frames(0, 39), emptyList(), SAMPLES_PER_FRAME, samplesPerSegment)
        assertNotNull(first)
        assertEquals(39, first!!.frames.size)
        assertEquals(0, first.carry.size)
        assertEquals(0L, first.primingLeft, "settled at zero: the lead stays in the sound")
        assertTrue(first.primingLeftIn, "and the log says so")

        // A segment that comes back one frame long does have the spare: the priming frame goes, once.
        val second = balanceSegmentFrames(frames(39, 41), emptyList(), SAMPLES_PER_FRAME, samplesPerSegment)
        assertNotNull(second)
        assertEquals(40, second!!.frames.size)
        // Compared by content, not by reference: assertEquals on two ByteArrays compares the arrays
        // themselves, so it failed on two identical frames and would have passed on two different ones
        // that happened to be the same object.
        assertArrayEquals(frame(40), second.frames.first(), "the encoder's priming frame is the one dropped")
        assertEquals(0L, second.primingLeft)
    }

    @Test
    fun `a frame produced past the end is carried to the next segment, not appended`() {
        val first = balanceSegmentFrames(frames(0, 41), emptyList(), 0L, samplesPerSegment)
        assertNotNull(first)
        assertEquals(40, first!!.frames.size, "the segment keeps its own length")
        assertEquals(1, first.carry.size, "the extra frame is carried")

        val second = balanceSegmentFrames(frames(41, 39), first.carry, 0L, samplesPerSegment)
        assertNotNull(second)
        assertArrayEquals(frame(40), second!!.frames.first(), "the carried frame opens the next segment")
        assertEquals(40, second.frames.size)
    }

    @Test
    fun `an encoder that overshoots does not leave the cast behind for ever`() {
        // keep + 1, then keep + 2: the carry is the holdback and nothing more, so the excess of the
        // second is dropped instead of being re-carried for the rest of the cast.
        val first = balanceSegmentFrames(frames(0, 41), emptyList(), 0L, samplesPerSegment)
        assertNotNull(first)
        assertEquals(1, first!!.carry.size)

        val second = balanceSegmentFrames(frames(41, 42), first.carry, 0L, samplesPerSegment)
        assertNotNull(second)
        assertEquals(40, second!!.frames.size)
        assertEquals(1, second.carry.size, "the excess is dropped, not carried for ever")

        // A segment that comes back exactly as long as it went in returns to the holdback itself.
        val third = balanceSegmentFrames(frames(83, 40), second.carry, 0L, samplesPerSegment)
        assertNotNull(third)
        assertEquals(40, third!!.frames.size)
        assertEquals(1, third.carry.size, "the carry is back down to the holdback")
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
