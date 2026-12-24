package eu.kanade.tachiyomi.data.trailer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The popup opens a YouTube search and then plays the video he taps. Both steps are decided by the
 * two pure functions here: the search link, and the video id read out of the link YouTube navigates
 * to. These cases are the ones that decide whether a tap plays the video or leaves the page.
 */
class TrailerFinderTest {

    @Test
    fun `the search opens on youtube with the title and the word trailer`() {
        val url = TrailerFinder.searchUrl("Sousou no Frieren")

        assertEquals(
            "https://m.youtube.com/results?search_query=Sousou+no+Frieren+trailer",
            url,
        )
    }

    @Test
    fun `an arabic title is encoded and stays on youtube`() {
        val url = TrailerFinder.searchUrl("قاتل الشياطين")

        assertTrue(url.startsWith("https://m.youtube.com/results?search_query="))
        assertTrue(url.contains("%D8%A7%D9%84%D8%B4%D9%8A%D8%A7%D8%B7%D9%8A%D9%86"))
        assertFalse(url.contains(" "))
    }

    @Test
    fun `a picked video is played in the popup's own window`() {
        assertEquals(
            "https://www.youtube.com/embed/b2jK8O5a0bE?autoplay=1&rel=0",
            TrailerFinder.embedUrl("b2jK8O5a0bE"),
        )
    }

    @Test
    fun `a watch link from either youtube site gives its video`() {
        assertEquals(
            "dQw4w9WgXcQ",
            TrailerFinder.videoIdFromUrl("https://m.youtube.com/watch?v=dQw4w9WgXcQ&pp=ygUIdHJhaWxlcg"),
        )
        assertEquals(
            "dQw4w9WgXcQ",
            TrailerFinder.videoIdFromUrl("https://www.youtube.com/watch?app=desktop&v=dQw4w9WgXcQ&t=30s"),
        )
        assertEquals(
            "dQw4w9WgXcQ",
            TrailerFinder.videoIdFromUrl("https://youtube.com/watch?v=dQw4w9WgXcQ"),
        )
    }

    @Test
    fun `the short, shorts and embed shapes give their video too`() {
        assertEquals("dQw4w9WgXcQ", TrailerFinder.videoIdFromUrl("https://youtu.be/dQw4w9WgXcQ?t=30"))
        assertEquals("dQw4w9WgXcQ", TrailerFinder.videoIdFromUrl("https://www.youtube.com/shorts/dQw4w9WgXcQ"))
        assertEquals(
            "dQw4w9WgXcQ",
            TrailerFinder.videoIdFromUrl("https://www.youtube.com/embed/dQw4w9WgXcQ?autoplay=1&rel=0"),
        )
    }

    @Test
    fun `a page that is not one video is left to load as it is`() {
        assertNull(TrailerFinder.videoIdFromUrl("https://m.youtube.com/results?search_query=frieren+trailer"))
        assertNull(TrailerFinder.videoIdFromUrl("https://www.youtube.com/@somechannel"))
        assertNull(TrailerFinder.videoIdFromUrl("https://www.youtube.com/playlist?list=PL123456"))
        assertNull(TrailerFinder.videoIdFromUrl("https://m.youtube.com/watch?app=desktop"))
    }

    @Test
    fun `another site is never taken for youtube`() {
        assertNull(TrailerFinder.videoIdFromUrl("https://notyoutube.com/watch?v=dQw4w9WgXcQ"))
        assertNull(TrailerFinder.videoIdFromUrl("https://youtube.com.example.org/watch?v=dQw4w9WgXcQ"))
    }

    @Test
    fun `something that is not a video id is not played`() {
        assertNull(TrailerFinder.videoIdFromUrl("https://www.youtube.com/watch?v=short"))
        assertNull(TrailerFinder.videoIdFromUrl("https://www.youtube.com/watch?v="))
        assertNull(TrailerFinder.videoIdFromUrl("https://youtu.be/"))
        assertNull(TrailerFinder.videoIdFromUrl(""))
        assertNull(TrailerFinder.videoIdFromUrl("not a url at all"))
    }
}
