package eu.kanade.tachiyomi.data.track.anime

import eu.kanade.tachiyomi.data.track.model.AnimeTrackSearch
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The name matching behind «اربط الكل», on its own.
 *
 * A wrong match is written to his public list on every service at once, so the matcher is tested
 * like the audio accounting is: the cases that must not match matter more than the ones that must.
 * All of it is pure - a title and an episode count in, a score out - so none of it needs a phone.
 */
class AnimeLinkMatchTest {

    private fun target(title: String, season: Int = 1, part: Int = 1, episodes: Int? = 12) =
        AnimeLinkAll.Target(season = season, part = part, title = title, episodes = episodes)

    private fun candidate(title: String, episodes: Long = 12L): AnimeTrackSearch =
        AnimeTrackSearch.create(1L).apply {
            this.title = title
            this.total_episodes = episodes
            this.remote_id = 42L
        }

    @Test
    fun `a bare first word is not the same series`() {
        // The exact harm the class exists to prevent: «Fate» is the first word of two different shows.
        assertEquals(0.0, matchScore(target("Fate"), candidate("Fate/stay night", 24)))
        assertEquals(0.0, matchScore(target("Fate"), candidate("Fate/Zero", 12)))
    }

    @Test
    fun `the same name with a subtitle is a match`() {
        // A substantial local name and the catalogue's longer one, with the same count and the same
        // season. It cannot be «Season 2» on the candidate: the season marker is stripped from the
        // name, so the two names are equal, and the season then decides - a season 2 entry is not the
        // season 1 target, whatever the name says.
        val score = matchScore(
            target("That Time I Got Reincarnated as a Slime"),
            candidate("That Time I Got Reincarnated as a Slime Specials", 12),
        )
        assertTrue(score >= 0.75, "a long name with more after it should clear the floor: $score")
    }

    @Test
    fun `an exact name is the top tier`() {
        // The counts have to agree: the episode penalty is deliberate and takes 0.35 off a count that
        // is far off, which put this pair under the floor. The test had 12 against 25.
        assertEquals(
            1.0,
            matchScore(target("Shingeki no Kyojin", episodes = 25), candidate("Shingeki no Kyojin", 25)),
        )
    }

    @Test
    fun `a prefix without an equal episode count is not a match`() {
        // Substantial enough to be a prefix - the names differ, so it is the prefix tier and not the
        // exact one - but the two entries do not agree on how long they are.
        assertEquals(
            0.0,
            matchScore(
                target("That Time I Got Reincarnated as a Slime", episodes = 24),
                candidate("That Time I Got Reincarnated as a Slime the Movie", 12),
            ),
        )
    }

    @Test
    fun `the season marker does not change the name`() {
        assertEquals(
            1.0,
            matchScore(target("Shingeki no Kyojin Season 2", 2), candidate("Shingeki no Kyojin Season 2", 12)),
        )
        // And a season 2 target does not take the season 1 entry.
        assertEquals(0.0, matchScore(target("Shingeki no Kyojin Season 2", 2), candidate("Shingeki no Kyojin", 25)))
    }

    @Test
    fun `two unrelated long names are not the same series`() {
        // The prefix tier measured the length of the shorter name and never asked whether one name
        // starts the other, so any two long names with the same season and the same count matched:
        // one press then wrote the series to the wrong show on six services at once.
        assertEquals(0.0, matchScore(target("Shingeki no Kyojin"), candidate("Kimetsu no Yaiba", 12)))
        // Worse on an Arabic title, which is long and multi-word by construction.
        assertEquals(0.0, matchScore(target("قاتل الشياطين"), candidate("هجوم العمالقة", 12)))
    }

    @Test
    fun `the second pass does not take a bare first word either`() {
        // The case the first fix was about, in the pass that still had the old rule: «Fate» alone,
        // 24 episodes, against the one entry called «Fate/stay night» with 24.
        assertNull(
            unmarkedMatch(
                seriesName = normalizeTitle("Fate"),
                target = target("Fate", episodes = 24),
                candidates = listOf(candidate("Fate/stay night", 24)),
                rejected = emptySet(),
                animeId = 1L,
                serviceId = 1L,
            ),
        )
    }

    @Test
    fun `the second pass links a season the service does not mark`() {
        val seriesName = normalizeTitle("That Time I Got Reincarnated as a Slime")
        assertNotNull(
            unmarkedMatch(
                seriesName = seriesName,
                target = target("That Time I Got Reincarnated as a Slime", episodes = 12),
                candidates = listOf(candidate("That Time I Got Reincarnated as a Slime Specials", 12)),
                rejected = emptySet(),
                animeId = 1L,
                serviceId = 1L,
            ),
        )
    }

    @Test
    fun `the second pass is only for the first season`() {
        // A season-2 target must not take the series' single unmarked entry: on a 12/12 split that is
        // the season-1 entry linked a second time.
        assertNull(
            unmarkedMatch(
                seriesName = normalizeTitle("That Time I Got Reincarnated as a Slime"),
                target = target("That Time I Got Reincarnated as a Slime Season 2", season = 2, episodes = 12),
                candidates = listOf(candidate("That Time I Got Reincarnated as a Slime Specials", 12)),
                rejected = emptySet(),
                animeId = 1L,
                serviceId = 1L,
            ),
        )
    }

    @Test
    fun `an ordinal season is the season it names`() {
        // «3rd Season» is the third season. Read as the ordinal plus one it said season 4, and since
        // the marker is stripped from the name, the season number is the only guard left - so a
        // season 3 target linked to the season 4 entry at 1.0 and was refused against season 3.
        assertEquals(3, seasonOf("Shingeki no Kyojin 3rd Season"))
        assertEquals(1, seasonOf("Shingeki no Kyojin 1st Season"))
        assertEquals(
            0.0,
            matchScore(
                target("Shingeki no Kyojin 3rd Season", season = 3, episodes = 22),
                candidate("Shingeki no Kyojin Season 4", 22),
            ),
        )
        assertEquals(
            1.0,
            matchScore(
                target("Shingeki no Kyojin 3rd Season", season = 3, episodes = 22),
                candidate("Shingeki no Kyojin Season 3", 22),
            ),
        )
    }

    @Test
    fun `an exact name links when the counts disagree, and the counts still rank`() {
        val cour = target("Shingeki no Kyojin", episodes = 12)
        val name = normalizeTitle("Shingeki no Kyojin")
        // A guide counting the cour against a catalogue counting the season total: the penalty stays
        // in the score, and the only entry with the series' own name still links.
        assertEquals(0.65, matchScore(cour, candidate("Shingeki no Kyojin", 25)), 0.0001)
        assertNotNull(bestCandidate(cour, name, listOf(candidate("Shingeki no Kyojin", 25))))
        // Two entries of the same name: the counts decide, and the one that agrees wins.
        val chosen = bestCandidate(
            cour,
            name,
            listOf(candidate("Shingeki no Kyojin", 25), candidate("Shingeki no Kyojin", 12)),
        )
        assertEquals(12L, chosen?.total_episodes)
        // Two that both disagree leave nothing to choose between: no link rather than a coin toss.
        assertNull(
            bestCandidate(
                cour,
                name,
                listOf(candidate("Shingeki no Kyojin", 25), candidate("Shingeki no Kyojin", 30)),
            ),
        )
    }
}
