package eu.kanade.presentation.browse.anime.components

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * The badge may only say what the site's own name says, so these cases pin both directions:
 * every spelling that should be read, and the titles that must stay bare.
 */
class PosterQualityTest {

    @Test
    fun `cinema recordings are read in both languages`() {
        assertEquals("تصوير سينما", posterQualityLabel("فيلم كذا تصوير سينما"))
        assertEquals("تصوير سينما", posterQualityLabel("فيلم كذا كام"))
        assertEquals("تصوير سينما", posterQualityLabel("Movie.2024.HDCAM.x264"))
        assertEquals("تصوير سينما", posterQualityLabel("Movie 2024 CAM"))
        assertEquals("تصوير سينما", posterQualityLabel("Movie 2024 CAMRip"))
    }

    @Test
    fun `release sources are read`() {
        assertEquals("BluRay", posterQualityLabel("Movie.2024.BluRay.1080p"))
        assertEquals("BluRay", posterQualityLabel("Movie 2024 Blu-Ray"))
        assertEquals("BluRay", posterQualityLabel("Movie 2024 BDRip"))
        assertEquals("BluRay", posterQualityLabel("Movie 2024 BRRip"))
        assertEquals("WEB-DL", posterQualityLabel("Movie.2024.WEB-DL.1080p"))
        assertEquals("WEB-DL", posterQualityLabel("Movie 2024 WEB.DL"))
        assertEquals("WEBRip", posterQualityLabel("Movie 2024 WEBRip"))
    }

    @Test
    fun `early release copies are read`() {
        assertEquals("TS", posterQualityLabel("Movie 2024 TS"))
        assertEquals("TS", posterQualityLabel("Movie 2024 TELESYNC"))
        assertEquals("TS", posterQualityLabel("Movie 2024 Tele-Sync"))
        assertEquals("TS", posterQualityLabel("فيلم كذا تلي سين"))
        assertEquals("SCR", posterQualityLabel("Movie 2024 SCR"))
        assertEquals("SCR", posterQualityLabel("Movie 2024 SCRip"))
        assertEquals("SCR", posterQualityLabel("Movie 2024 Screener"))
        assertEquals("SCR", posterQualityLabel("Movie 2024 DVDScr"))
    }

    @Test
    fun `disc and rip sources are read`() {
        assertEquals("DVD", posterQualityLabel("Movie 2024 DVD"))
        assertEquals("DVD", posterQualityLabel("Movie.2024.DVDRip"))
        assertEquals("DVD", posterQualityLabel("Movie 2024 DVD Rip"))
        assertEquals("HDRip", posterQualityLabel("Movie 2024 HDRip"))
    }

    @Test
    fun `resolutions are read`() {
        assertEquals("4K", posterQualityLabel("Movie 2024 4K"))
        assertEquals("4K", posterQualityLabel("Movie 2024 UHD"))
        assertEquals("4K", posterQualityLabel("Movie 2024 2160p"))
        assertEquals("1080p", posterQualityLabel("Movie 2024 1080p"))
        assertEquals("720p", posterQualityLabel("Movie 2024 720p"))
        assertEquals("480p", posterQualityLabel("Movie 2024 480p"))
        assertEquals("360p", posterQualityLabel("Movie 2024 360p"))
        assertEquals("FHD", posterQualityLabel("Movie 2024 FHD"))
        assertEquals("HD", posterQualityLabel("Movie 2024 HD"))
    }

    @Test
    fun `a higher quality wins when the name states several`() {
        assertEquals("BluRay", posterQualityLabel("Movie 2024 BluRay 1080p"))
        assertEquals("4K", posterQualityLabel("Movie 2024 4K BluRay"))
        assertEquals("تصوير سينما", posterQualityLabel("Movie 2024 CAM 720p"))
        assertEquals("TS", posterQualityLabel("Movie 2024 TS 1080p"))
        assertEquals("DVD", posterQualityLabel("Movie 2024 DVD 720p"))
        assertEquals("HDRip", posterQualityLabel("Movie 2024 HDRip 480p"))
    }

    @Test
    fun `whole words only`() {
        assertNull(posterQualityLabel("FHDrip is not a label"))
        assertNull(posterQualityLabel("Web of Lies"))
        assertNull(posterQualityLabel("Hollow"))
        assertNull(posterQualityLabel("Shadows"))
        assertNull(posterQualityLabel("Tshirts of Doom"))
    }

    @Test
    fun `a bare web needs a resolution beside it`() {
        assertEquals("WEB-DL", posterQualityLabel("Movie 2024 WEB 1080p"))
        assertNull(posterQualityLabel("Movie 2024 WEB"))
    }

    @Test
    fun `names that state no quality get no badge`() {
        assertNull(posterQualityLabel("Fool Night"))
        assertNull(posterQualityLabel("عالم افتراضي"))
        assertNull(posterQualityLabel(""))
        assertNull(posterQualityLabel(null))
    }
}
