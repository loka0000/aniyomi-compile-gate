package eu.kanade.tachiyomi.data.track

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * The line an extra entry is stored as, on its own.
 *
 * The store rewrites the whole list on every episode and every refresh, so a decode that does not
 * return exactly what was encoded grows the title a little on every write - and a season guessed out
 * of an old title is a number that never existed. Encoding, decoding and encoding again has to be
 * byte-identical, for every shape the store can hold.
 */
class ExtraTrackLinkEntryTest {

    private fun roundTrip(entry: ExtraTrackLink.Entry): String {
        val once = entry.encoded
        val back = ExtraTrackLink.decode(once).single()
        assertEquals(once, back.encoded, "encode -> decode -> encode is identical")
        return once
    }

    @Test
    fun `a record with no season and a title holding a separator`() {
        val entry = ExtraTrackLink.Entry(
            trackerId = 1L,
            remoteId = 42L,
            totalEpisodes = 12L,
            lastEpisodeSeen = 3.0,
            title = "Attack on Titan | Final",
        )
        val line = roundTrip(entry)
        assertNull(ExtraTrackLink.decode(line).single().season)
        assertEquals("Attack on Titan | Final", ExtraTrackLink.decode(line).single().title)
    }

    @Test
    fun `a record with no season and an empty title`() {
        val entry = ExtraTrackLink.Entry(1L, 42L, 0L, 0.0, "", null)
        roundTrip(entry)
    }

    @Test
    fun `a season with a title holding two separators`() {
        val entry = ExtraTrackLink.Entry(1L, 42L, 12L, 5.5, "Show | Season 2 | Uncut", 2)
        val line = roundTrip(entry)
        val back = ExtraTrackLink.decode(line).single()
        assertEquals(2, back.season)
        assertEquals("Show | Season 2 | Uncut", back.title)
    }

    @Test
    fun `an old record is read exactly and gains a season field when it is written again`() {
        // Five fields, no marker, and a title that starts with a number small enough to be read as a
        // season: it is a title, not a season.
        val old = "1|42|12|3.0|2|Attack on Titan"
        val read = ExtraTrackLink.decode(old).single()
        assertNull(read.season, "an old record has no season field to read")
        assertEquals("2|Attack on Titan", read.title)
        // And the next write of it is a versioned record that reads back the same way.
        roundTrip(read)
        assertEquals("2|Attack on Titan", ExtraTrackLink.decode(read.encoded).single().title)
    }
}
