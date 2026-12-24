package eu.kanade.presentation.cast

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import eu.kanade.presentation.theme.TachiyomiPreviewTheme
import eu.kanade.tachiyomi.ui.player.controls.CastStatus
import eu.kanade.tachiyomi.ui.player.controls.CastStatusHolder
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tachiyomi.domain.feature.service.FeaturePreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * The cast bar's subtitle row, drawn from the real bar in an Arabic layout.
 *
 * The row is the one part of the expanded bar that carries a whole sentence rather than an icon or a
 * number, so it is the one part that can be laid out against the wrong side: the rows above it are
 * pinned left to right and the level row under it keeps the paragraph's own direction. The pictures
 * here are what says the row sits with the rows around it, and that a sentence laid out against the
 * wrong side reads as if its words had been reversed.
 *
 * The status is set straight on the holder, so no cast session is needed: the bar reads it and draws.
 * The three states are the three the control can be in - a track he turned off, a set that has no
 * subtitle tracks in its protocol at all, and a load that carried no track to switch.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "ar-rEG-h800dp-night-xhdpi")
class CastBarScreenshotTest {

    @get:Rule
    val composeRule = createComposeRule()

    @After
    fun clearStatus() {
        CastStatusHolder.state.value = null
    }

    /** What every state shares: a set that is playing an episode, with its own volume. */
    private fun status(
        subtitleTrackLoaded: Boolean?,
        subtitlesOn: Boolean,
    ) = CastStatus(
        deviceName = "Salon TV",
        title = "Ao Ashi",
        subtitle = "الحلقة 12",
        positionMs = 12 * 60_000L,
        durationMs = 24 * 60_000L,
        playing = true,
        volume = 0.6f,
        canSwitch = true,
        posterUrl = null,
        subtitleTrackLoaded = subtitleTrackLoaded,
        subtitlesOn = subtitlesOn,
    )

    private fun capture(name: String, status: CastStatus) {
        // The subtitle row lives in the expanded shape, and the bar opens in whatever shape the
        // preference says. Set here so the picture is of the expanded bar and not of the short row.
        Injekt.get<FeaturePreferences>().castBarExpanded().set(true)
        CastStatusHolder.state.value = status
        composeRule.setContent {
            TachiyomiPreviewTheme {
                CastBar(pinned = true)
            }
        }
        composeRule.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }

    @Test
    fun aTrackLoadedSubtitlesOff() {
        // The ordinary state he leaves it in: one track, turned off.
        capture("a-cast-bar-subtitles-off", status(subtitleTrackLoaded = true, subtitlesOn = false))
    }

    @Test
    fun bDlnaCannotSwitch() {
        // Null: a set with no subtitle tracks in its protocol.
        capture("b-cast-bar-dlna-no-subtitles", status(subtitleTrackLoaded = null, subtitlesOn = false))
    }

    @Test
    fun cNoTrackWasSent() {
        // False: a Chromecast whose load carried no track, so there is nothing to switch.
        capture("c-cast-bar-no-track-sent", status(subtitleTrackLoaded = false, subtitlesOn = false))
    }
}
