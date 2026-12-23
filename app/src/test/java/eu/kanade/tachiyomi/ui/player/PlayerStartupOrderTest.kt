package eu.kanade.tachiyomi.ui.player

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * mpv has to be initialised before anything touches the view model: the view model reads mpv
 * properties in its constructor, and mpv is only created by setupPlayerMPV(). v1 called
 * setupPlayerEngine() first, which builds the view model, and the player crashed on open.
 */
class PlayerStartupOrderTest {

    @Test
    fun `mpv is set up before the view model is touched`() {
        val source = playerActivitySource()
        val onCreate = source.substringAfter("override fun onCreate")
        val mpv = onCreate.indexOf("setupPlayerMPV()")
        val engine = onCreate.indexOf("setupPlayerEngine()")
        assertTrue(mpv >= 0, "setupPlayerMPV() is no longer called from onCreate")
        assertTrue(engine >= 0, "setupPlayerEngine() is no longer called from onCreate")
        assertTrue(
            mpv < engine,
            "setupPlayerEngine() now runs before setupPlayerMPV(); it builds PlayerViewModel, " +
                "which reads mpv properties that do not exist yet.",
        )
    }

    private fun playerActivitySource(): String {
        val relative = "src/main/java/eu/kanade/tachiyomi/ui/player/PlayerActivity.kt"
        var dir = File(System.getProperty("user.dir")).absoluteFile
        while (true) {
            for (candidate in listOf(File(dir, relative), File(dir, "app/$relative"))) {
                if (candidate.isFile) return candidate.readText()
            }
            dir = dir.parentFile ?: throw AssertionError("PlayerActivity.kt not found")
        }
    }
}
