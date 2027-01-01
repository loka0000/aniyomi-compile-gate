package eu.kanade.domain.entries.anime.interactor

import eu.kanade.tachiyomi.source.anime.AnimeVideosSource
import tachiyomi.domain.entries.anime.interactor.AnimeFetchInterval
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.model.AnimeUpdate
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import java.time.Instant
import java.time.ZonedDateTime

class UpdateAnime(
    private val animeRepository: AnimeRepository,
    private val animeFetchInterval: AnimeFetchInterval,
) {

    suspend fun await(animeUpdate: AnimeUpdate): Boolean {
        return animeRepository.updateAnime(animeUpdate)
    }

    suspend fun awaitAll(animeUpdates: List<AnimeUpdate>): Boolean {
        // The «Aniyomi videos» folder is a permanent entry: it is never taken out of the library,
        // and every path that removes entries comes through here. The updates that would remove it
        // are dropped, and the rest go through untouched.
        val kept = animeUpdates.filterNot { update -> update.favorite == false && isVideosFolder(update.id) }
        if (kept.isEmpty()) return false
        return animeRepository.updateAllAnime(kept)
    }

    /**
     * Whether [animeId] is the «Aniyomi videos» folder.
     *
     * The folder holds the videos downloaded from a link and is the only entry the app keeps whether
     * or not he wants it: removing it is how a finished download became a file he could not find.
     * It is asked only when an update would take an entry out of the library.
     */
    private suspend fun isVideosFolder(animeId: Long): Boolean =
        animeRepository.getAnimeById(animeId)?.source == AnimeVideosSource.ID

    suspend fun awaitUpdateFetchInterval(
        anime: Anime,
        dateTime: ZonedDateTime = ZonedDateTime.now(),
        window: Pair<Long, Long> = animeFetchInterval.getWindow(dateTime),
    ): Boolean {
        return animeRepository.updateAnime(
            animeFetchInterval.toAnimeUpdate(anime, dateTime, window),
        )
    }

    suspend fun awaitUpdateLastUpdate(animeId: Long): Boolean {
        return animeRepository.updateAnime(AnimeUpdate(id = animeId, lastUpdate = Instant.now().toEpochMilli()))
    }

    suspend fun awaitUpdateCoverLastModified(animeId: Long): Boolean {
        return animeRepository.updateAnime(
            AnimeUpdate(id = animeId, coverLastModified = Instant.now().toEpochMilli()),
        )
    }

    suspend fun awaitUpdateBackgroundLastModified(animeId: Long): Boolean {
        return animeRepository.updateAnime(
            AnimeUpdate(id = animeId, backgroundLastModified = Instant.now().toEpochMilli()),
        )
    }

    suspend fun awaitUpdateFavorite(animeId: Long, favorite: Boolean): Boolean {
        // Adding is always allowed; taking the videos folder out of the library never is. False
        // rather than a silent true: the screen that asked has to know it did not happen.
        if (!favorite && isVideosFolder(animeId)) return false
        val dateAdded = when (favorite) {
            true -> Instant.now().toEpochMilli()
            false -> 0
        }
        return animeRepository.updateAnime(
            AnimeUpdate(id = animeId, favorite = favorite, dateAdded = dateAdded),
        )
    }
}
