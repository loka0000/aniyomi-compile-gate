package eu.kanade.presentation.track.anime

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import eu.kanade.presentation.entries.anime.PartLineText
import eu.kanade.presentation.entries.anime.nextEpisodeText
import eu.kanade.presentation.entries.anime.partLines
import eu.kanade.presentation.theme.TachiyomiPreviewTheme
import eu.kanade.tachiyomi.data.anime.AnimeParts
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.ZoneId

/**
 * The tracking sheet's per-service seasons, drawn from the real composable.
 *
 * The bug this exists for is that only one service's chain ever appeared: every service was asked and
 * every answer but the fullest was thrown away, so a series linked to three services showed one
 * service's seasons and the other boxes had nothing behind them. The picture that proves it fixed is
 * two services open at the same time, which is why the two-expanded state is here beside the ordinary
 * one.
 *
 * The service names above each block are the test's own labels - the sheet draws its title row with
 * the tracker's logo and its status box, and that row needs the app's dependency container, which this
 * harness does not have. Everything below the label is the shipping composable, with lines built by the
 * shipping partLines().
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "ar-rEG-h800dp-night-xhdpi")
class TrackerSheetScreenshotTest {

    @get:Rule
    val composeRule = createComposeRule()

    /** Ao Ashi's shape, as the catalogues state it: two seasons, the second split in two cours. */
    private val malSeasons = listOf(
        AnimeParts.Season(
            number = 1,
            parts = listOf(
                AnimeParts.Part(
                    title = "Ao Ashi",
                    episodes = 24,
                    state = AnimeParts.State.FINISHED,
                    startDate = "2022-04-09",
                    nextEpisode = null,
                    nextAirDate = null,
                    seasonKey = "s1",
                    aired = 24,
                ),
            ),
        ),
        AnimeParts.Season(
            number = 2,
            parts = listOf(
                AnimeParts.Part(
                    title = "Ao Ashi Season 2 Part 1",
                    episodes = 12,
                    state = AnimeParts.State.FINISHED,
                    startDate = "2026-10-04",
                    nextEpisode = null,
                    nextAirDate = null,
                    seasonKey = "s2",
                    aired = 12,
                    partNumber = 1,
                ),
                AnimeParts.Part(
                    title = "Ao Ashi Season 2 Part 2",
                    episodes = 1,
                    state = AnimeParts.State.AIRING,
                    startDate = "2027-01-10",
                    nextEpisode = 1,
                    nextAirDate = "2027-04-01",
                    seasonKey = "s2",
                    aired = 0,
                    partNumber = 2,
                ),
            ),
        ),
    )

    /** A second service, with its own shape: two seasons and no split. */
    private val shikimoriSeasons = listOf(
        AnimeParts.Season(
            number = 1,
            parts = listOf(
                AnimeParts.Part(
                    title = "Ao Ashi",
                    episodes = 24,
                    state = AnimeParts.State.FINISHED,
                    startDate = "2022-04-09",
                    nextEpisode = null,
                    nextAirDate = null,
                    seasonKey = "s1",
                    aired = 24,
                ),
            ),
        ),
        AnimeParts.Season(
            number = 2,
            parts = listOf(
                AnimeParts.Part(
                    title = "Ao Ashi 2nd Season",
                    episodes = 13,
                    state = AnimeParts.State.AIRING,
                    startDate = "2026-10-04",
                    nextEpisode = 7,
                    nextAirDate = "2027-04-01",
                    seasonKey = "s2",
                    aired = 6,
                ),
            ),
        ),
    )

    /** A third service that answered with nothing: its row is there and there is nothing to open. */
    private val simklSeasons = emptyList<AnimeParts.Season>()

    /** Black Clover as the sheet draws it: season 2 of 13, nine aired, the tenth dated. */
    private val blackCloverSeasons = listOf(
        AnimeParts.Season(
            number = 2,
            parts = listOf(
                AnimeParts.Part(
                    title = "Black Clover",
                    episodes = 13,
                    state = AnimeParts.State.AIRING,
                    startDate = "2017-10-03",
                    nextEpisode = 10,
                    nextAirDate = "2027-03-05",
                    seasonKey = "s2",
                    aired = 9,
                ),
            ),
        ),
    )

    /**
     * The same season as a service that answered thinly: a count and nothing else. This is the shape
     * that used to read «aired … of 13 · next ep …» - two ellipses where the information should be.
     */
    private val thinSeasons = listOf(
        AnimeParts.Season(
            number = 2,
            parts = listOf(
                AnimeParts.Part(
                    title = "Black Clover",
                    episodes = 13,
                    state = AnimeParts.State.AIRING,
                    startDate = null,
                    nextEpisode = null,
                    nextAirDate = null,
                    seasonKey = "s2",
                    aired = null,
                ),
            ),
        ),
    )

    @Composable
    private fun sheet(expanded: List<String>) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
            TachiyomiPreviewTheme {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background)
                        .padding(12.dp),
                ) {
                    serviceBlock("MyAnimeList", malSeasons, "MyAnimeList" in expanded)
                    serviceBlock("Shikimori", shikimoriSeasons, "Shikimori" in expanded)
                    serviceBlock("Simkl", simklSeasons, "Simkl" in expanded)
                }
            }
        }
    }

    @Composable
    private fun serviceBlock(name: String, seasons: List<AnimeParts.Season>, expanded: Boolean) {
        Text(
            text = name,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(top = 8.dp, start = 16.dp),
        )
        val lines: List<PartLineText> = if (seasons.isEmpty()) {
            emptyList()
        } else {
            partLines(seasons, approximate = false, libraryMaxEpisode = null, partial = false)
        }
        if (lines.isNotEmpty()) {
            ServicePartLines(lines = lines, expanded = expanded, onToggle = {})
        }
    }

    /** One instant, so a picture of a countdown is the same picture on every machine. */
    private fun at(year: Int, month: Int, day: Int, hour: Int): Long = LocalDate.of(year, month, day)
        .atTime(hour, 0)
        .atZone(ZoneId.systemDefault())
        .toInstant()
        .toEpochMilli()

    /**
     * A collapsed service row as the sheet draws it: the name on one side, the red next-episode text in
     * the empty slot on the other. The red text is the shipping composable, fed by the shipping
     * nextEpisodeText().
     */
    @Composable
    private fun nextEpisodeRow(name: String, nextAirDate: String?, nowMs: Long) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = name,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 16.dp),
            )
            if (nextAirDate != null) {
                nextEpisodeText(nextAirDate, nowMs)?.let { serviceNextEpisode(text = it) }
            }
        }
    }

    private fun capture(name: String) {
        composeRule.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }

    @Test
    fun aNothingExpanded() {
        composeRule.setContent { sheet(emptyList()) }
        capture("a-tracker-sheet-collapsed")
    }

    @Test
    fun bOneExpanded() {
        composeRule.setContent { sheet(listOf("MyAnimeList")) }
        capture("b-tracker-sheet-one-open")
    }

    @Test
    fun cTwoExpanded() {
        // The picture the bug is about: two services open at once, each with its own chain.
        composeRule.setContent { sheet(listOf("MyAnimeList", "Shikimori")) }
        capture("c-tracker-sheet-two-open")
    }

    @Test
    fun dSingleService() {
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                TachiyomiPreviewTheme {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                            .padding(12.dp),
                    ) {
                        serviceBlock("MyAnimeList", malSeasons, expanded = true)
                    }
                }
            }
        }
        capture("d-tracker-sheet-single-service")
    }

    @Test
    fun eFinishedNextToRunning() {
        // The strike, with its contrast in one block: season 1 is over and struck through, season 2 is
        // still running and is not. Same gold on both - done, not disabled.
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                TachiyomiPreviewTheme {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                            .padding(12.dp),
                    ) {
                        serviceBlock("Shikimori", shikimoriSeasons, expanded = true)
                    }
                }
            }
        }
        capture("e-tracker-sheet-finished-struck")
    }

    @Test
    fun fNextEpisodeCounting() {
        // The slot at two distances, and the service that has nothing scheduled: three days and five
        // hours reads in days, thirty-nine days and five hours still reads in days, and the third row
        // has nothing in the slot at all.
        val now = at(2027, 3, 1, 19)
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                TachiyomiPreviewTheme {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                            .padding(12.dp),
                    ) {
                        nextEpisodeRow("MyAnimeList", "2027-03-05", now)
                        nextEpisodeRow("Shikimori", "2027-04-10", now)
                        nextEpisodeRow("Simkl", null, now)
                    }
                }
            }
        }
        capture("f-tracker-sheet-next-episode")
    }

    @Test
    fun gNextEpisodeWording() {
        // The wording at every count that can occur: one day, two days, three to ten, eleven and up,
        // the exact-day case with no hours to add, and hours alone when it lands today.
        val now = at(2027, 3, 1, 19)
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                TachiyomiPreviewTheme {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                            .padding(12.dp),
                    ) {
                        nextEpisodeRow("Five days exactly", "2027-03-06", at(2027, 3, 1, 0))
                        nextEpisodeRow("One day", "2027-03-03", now)
                        nextEpisodeRow("Two days", "2027-03-04", now)
                        nextEpisodeRow("Eleven days", "2027-03-13", at(2027, 3, 1, 22))
                        nextEpisodeRow("Today", "2027-03-02", now)
                    }
                }
            }
        }
        capture("g-tracker-sheet-next-episode-wording")
    }

    @Test
    fun hSeasonLineAsHeSeesIt() {
        // The line he photographed: a full season, and beneath it the same season as a service that
        // answered with a count alone. The second one is the fix - no dots, only what is known.
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                TachiyomiPreviewTheme {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                            .padding(12.dp),
                    ) {
                        serviceBlock("MyAnimeList", blackCloverSeasons, expanded = true)
                        serviceBlock("Shikimori", thinSeasons, expanded = true)
                    }
                }
            }
        }
        capture("h-tracker-sheet-season-line")
    }

    @Test
    @Config(qualifiers = "ar-rEG-w320dp-h800dp-night-xhdpi")
    fun iSeasonLineNarrow() {
        // The same two lines on a 320dp screen: both wrap, neither ends in an ellipsis.
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                TachiyomiPreviewTheme {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                            .padding(12.dp),
                    ) {
                        serviceBlock("MyAnimeList", blackCloverSeasons, expanded = true)
                        serviceBlock("Shikimori", thinSeasons, expanded = true)
                    }
                }
            }
        }
        capture("i-tracker-sheet-season-line-narrow")
    }

    @Test
    @Config(qualifiers = "ar-rEG-w320dp-h800dp-night-xhdpi")
    fun jServiceRowNarrow() {
        // The service row itself on a narrow screen: a long service name beside the red next-episode
        // slot. Both wrap; neither is cut.
        val now = at(2027, 3, 1, 19)
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                TachiyomiPreviewTheme {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                            .padding(12.dp),
                    ) {
                        nextEpisodeRow("MyAnimeList - Season 2", "2027-03-05", now)
                        nextEpisodeRow("Shikimori", "2027-04-10", now)
                    }
                }
            }
        }
        capture("j-tracker-sheet-service-row-narrow")
    }
}
