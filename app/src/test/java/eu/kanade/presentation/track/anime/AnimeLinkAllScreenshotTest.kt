package eu.kanade.presentation.track.anime

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import eu.kanade.presentation.theme.TachiyomiPreviewTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The six states of «اربط الكل», drawn from the real composable.
 *
 * Each test renders [AnimeLinkAllSection] exactly as the sheet draws it - Arabic, right to left, on
 * the app's dark theme, at a phone's size - and writes one PNG. Nothing here is a mockup: the
 * composable, the theme and the strings are the ones that ship, so a picture that looks wrong is a
 * screen that is wrong.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// h800dp as well as the phone's own size: onRoot() photographs the visible viewport, and at 640x940
// the refused-count line of a three-season series sat on the bottom edge with its lower half outside
// the frame. The picture is of the screen, so the screen is given room to hold the sheet.
@Config(sdk = [34], qualifiers = "ar-rEG-h800dp-night-xhdpi")
class AnimeLinkAllScreenshotTest {

    @get:Rule
    val composeRule = createComposeRule()

    /** The series used in every picture: three seasons and a special, the way the sheet meets them. */
    private val boxes = listOf(
        LinkAllBox(
            season = 1,
            part = 1,
            title = "هجوم العمالقة",
            rows = listOf(
                LinkAllRow(service = "MyAnimeList", title = "Shingeki no Kyojin", detail = "Shingeki no Kyojin · 25"),
                LinkAllRow(service = "AniList", title = "Shingeki no Kyojin", detail = "Shingeki no Kyojin · 25"),
                LinkAllRow(service = "Kitsu", title = "Attack on Titan", detail = "Attack on Titan · 25"),
                LinkAllRow(service = "Shikimori", title = "Shingeki no Kyojin", detail = "Shingeki no Kyojin · 25"),
                LinkAllRow(service = "Bangumi", title = "进击的巨人", detail = "进击的巨人 · 25"),
                LinkAllRow(service = "Simkl", title = "Attack on Titan", detail = "Attack on Titan · 25"),
            ),
            unmatched = emptyList(),
            serviceIds = listOf(1L, 2L, 3L, 4L, 5L, 101L),
            remoteIds = listOf(16498L, 16498L, 7442L, 16498L, 265L, 16498L),
        ),
        LinkAllBox(
            season = 2,
            part = 1,
            title = "هجوم العمالقة — الموسم الثاني",
            rows = listOf(
                LinkAllRow(service = "MyAnimeList", title = "Shingeki no Kyojin Season 2", detail = "Season 2 · 12"),
                LinkAllRow(service = "AniList", title = "Shingeki no Kyojin Season 2", detail = "Season 2 · 12"),
                LinkAllRow(service = "Simkl", title = "Attack on Titan Season 2", detail = "Season 2 · 12"),
            ),
            unmatched = emptyList(),
            serviceIds = listOf(1L, 2L, 101L),
            remoteIds = listOf(25777L, 25777L, 25777L),
        ),
        LinkAllBox(
            season = 3,
            part = 1,
            title = "هجوم العمالقة — الموسم الثالث",
            rows = listOf(
                LinkAllRow(service = "MyAnimeList", title = "Shingeki no Kyojin Season 3", detail = "Season 3 · 22"),
                LinkAllRow(service = "AniList", title = "Shingeki no Kyojin Season 3", detail = "Season 3 · 22"),
            ),
            // The season one service shipped as an entry with no season in its name: no confident
            // match, so it is named here instead of being linked to a stranger.
            unmatched = listOf("Kitsu", "Bangumi"),
            serviceIds = listOf(1L, 2L),
            remoteIds = listOf(35760L, 35760L),
        ),
    )

    private fun render(content: @Composable () -> Unit) {
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                // The dark theme comes from the `night` qualifier above: the preview theme follows the system.
                TachiyomiPreviewTheme {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                            .padding(12.dp),
                    ) {
                        // The sheet itself scrolls (AnimeTrackInfoDialogHome wraps everything in a
                        // verticalScroll Column), so the picture is taken the same way: a series with
                        // three seasons is taller than the phone, and a capture that clipped the third
                        // box was the capture, not the screen.
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState()),
                        ) {
                            content()
                        }
                    }
                }
            }
        }
    }

    private fun capture(name: String) {
        composeRule.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }

    /**
     * The confirm dialog itself, for a state with a dialog over the sheet.
     *
     * With the dialog open there are two roots and onRoot() refuses to choose between them, so nothing
     * was written at all. The dialog's own node is photographed instead: the sheet behind it is not in
     * the picture, which is the trade taken rather than a third variant of the locator.
     */
    private fun captureDialog(name: String) {
        composeRule.onNode(isDialog()).captureRoboImage("build/outputs/roborazzi/$name.png")
    }

    private fun section(state: LinkAllState, rejectedCount: Int = 0): @Composable () -> Unit = {
        AnimeLinkAllSection(
            title = "هجوم العمالقة",
            onTitleChange = {},
            state = state,
            rejectedCount = rejectedCount,
            onLinkAll = {},
            onClearRejections = {},
            onRemoveBox = {},
        )
    }

    @Test
    fun aBeforePressing() {
        render(section(LinkAllState.Idle))
        capture("a-tracker-link-all-before")
    }

    @Test
    fun bSearching() {
        render(section(LinkAllState.Searching("Shikimori")))
        capture("b-tracker-link-all-searching")
    }

    @Test
    fun cStripsFilled() {
        render(section(LinkAllState.Done(boxes)))
        capture("c-tracker-link-all-done")
    }

    @Test
    fun dPartWithNoMatch() {
        render(section(LinkAllState.Done(boxes.takeLast(1))))
        capture("d-tracker-link-all-no-match")
    }

    @Test
    fun eRemoveConfirm() {
        render(section(LinkAllState.Done(boxes)))
        // The long press on the third season's box, which is the one that asks to be removed. Pressed
        // by its tag, not by its Arabic copy: the header's text is merged into the box's own node and
        // sits below the fold, so matching the words found nothing. Scrolled to first, because a box
        // that is not on screen cannot be pressed.
        composeRule.onNodeWithTag(linkAllBoxTag(boxes[2].key), useUnmergedTree = true)
            .performScrollTo()
            .performTouchInput { longClick() }
        captureDialog("e-tracker-link-all-remove-confirm")
    }

    @Test
    fun fAfterRemoval() {
        render(section(LinkAllState.Done(boxes.take(2)), rejectedCount = 2))
        capture("f-tracker-link-all-after-removal")
    }
}
