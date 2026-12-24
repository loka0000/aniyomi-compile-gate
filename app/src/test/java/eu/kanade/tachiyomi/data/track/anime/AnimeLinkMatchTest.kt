package eu.kanade.tachiyomi.data.track.anime

import eu.kanade.tachiyomi.data.track.model.AnimeTrackSearch
import org.junit.jupiter.api.Assertions.assertEquals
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
        // A substantial local name and the catalogue's longer one, with the same count.
        val score = matchScore(
            target("That Time I Got Reincarnated as a Slime"),
            candidate("That Time I Got Reincarnated as a Slime Season 2", 12),
        )
        assertTrue(score >= 0.75, "a long name with more after it should clear the floor: $score")
    }

    @Test
    fun `an exact name is the top tier`() {
        assertEquals(1.0, matchScore(target("Shingeki no Kyojin"), candidate("Shingeki no Kyojin", 25)))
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
}
