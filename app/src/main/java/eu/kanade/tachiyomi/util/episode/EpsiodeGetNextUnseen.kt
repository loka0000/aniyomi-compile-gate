package eu.kanade.tachiyomi.util.episode

import eu.kanade.domain.items.episode.model.applyFilters
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.ui.entries.anime.EpisodeList
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.model.isFinished
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * The episode he is on, with the view's filters applied.
 *
 * Every screen that opens an episode for him - the play button on a poster in the library, the one
 * on the series page, the cast list - asks this, so they all open the same one.
 */
fun List<Episode>.getEpisodeHeIsOn(anime: Anime, downloadManager: AnimeDownloadManager): Episode? {
    return applyFilters(anime, downloadManager).episodeHeIsOn(progressThreshold(anime))
}

/** The episode he is on, with the view's filters applied. */
fun List<EpisodeList.Item>.getEpisodeHeIsOn(anime: Anime): Episode? {
    return applyFilters(anime).map { it.episode }.toList().episodeHeIsOn(progressThreshold(anime))
}

/**
 * The episode he is on.
 *
 * An episode he started and has not finished wins, the furthest of them first: that is where he
 * stopped, and it is where play has to go back to. Only when there is none does it fall to the
 * first episode he has not watched, counted up from the beginning of the series.
 *
 * It used to be the first unseen episode and nothing else, so an episode marked watched at the
 * player's threshold - the last minutes still unwatched, the rest of it not - was skipped, and play
 * landed on the episode after it: eleven episodes, the tenth half watched, and play opened the
 * eleventh. Nothing here reads the list's order either, because a list sorted newest first ends on
 * the first episode and not on the one he is in the middle of.
 *
 * [threshold] is the progress he chose for "mark as watched", and an episode past it is finished
 * even with its end unwatched.
 */
fun List<Episode>.episodeHeIsOn(threshold: Float): Episode? {
    val started = asSequence()
        .filter { it.lastSecondSeen > 0L && !it.isFinished(threshold) }
        .maxByOrNull { it.episodeNumber }
    if (started != null) return started
    return asSequence()
        .filter { !it.seen }
        .minByOrNull { it.episodeNumber }
}

/** The progress at which he counts an episode as watched, as the player and the screens read it. */
private fun progressThreshold(anime: Anime): Float =
    Injekt.get<PlayerPreferences>().watchedFraction(anime.id)
