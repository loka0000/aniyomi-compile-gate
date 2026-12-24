package eu.kanade.tachiyomi.ui.player.controls

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import eu.kanade.presentation.theme.TachiyomiPreviewTheme
import eu.kanade.tachiyomi.ui.player.PlayerChangeScope
import eu.kanade.tachiyomi.ui.player.VideoAspect
import eu.kanade.tachiyomi.ui.player.controls.components.ChoiceScopeDialog
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tachiyomi.i18n.aniyomi.AYMR

/**
 * The aspect-ratio menu, at the height that broke it.
 *
 * The long press opens [ChoiceScopeDialog] with every resize mode in it. On a landscape player the
 * dialog is shorter than the list, and the list did not scroll: the last modes were cut and there was
 * no way to reach them. These two pictures are the same dialog before and after a swipe - the first
 * must show the list starting at the first mode, the second must show the last mode reachable and the
 * Cancel button still where it was.
 *
 * The height is the point: 360dp is a landscape phone, where seven rows do not fit under a title.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "ar-rEG-w720dp-h360dp-night-xhdpi")
class AspectChoiceDialogScreenshotTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun showDialog() {
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                TachiyomiPreviewTheme {
                    ChoiceScopeDialog(
                        titleRes = AYMR.strings.player_sheets_aspect_ratio_title,
                        choices = VideoAspect.entries.map { it to it.titleRes },
                        onSelect = { _: VideoAspect, _: PlayerChangeScope -> },
                        onDismissRequest = {},
                    )
                }
            }
        }
    }

    @Test
    fun aDialogAtTheTop() {
        showDialog()
        composeRule.onNode(isDialog()).captureRoboImage("build/outputs/roborazzi/a-aspect-dialog-top.png")
    }

    @Test
    fun bDialogScrolledToTheEnd() {
        showDialog()
        // One swipe is enough for one row's worth of overflow; the last mode is what has to be seen.
        composeRule.onNode(isDialog()).performTouchInput { swipeUp() }
        composeRule.onNode(isDialog()).captureRoboImage("build/outputs/roborazzi/b-aspect-dialog-end.png")
    }
}
