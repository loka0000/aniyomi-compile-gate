package eu.kanade.domain.items.episode.interactor

import eu.kanade.domain.download.anime.interactor.DeleteEpisodeDownload
import logcat.LogPriority
import tachiyomi.core.common.util.lang.withNonCancellableContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.model.EpisodeUpdate
import tachiyomi.domain.items.episode.repository.EpisodeRepository

class SetSeenStatus(
    private val downloadPreferences: DownloadPreferences,
    private val deleteDownload: DeleteEpisodeDownload,
    private val animeRepository: AnimeRepository,
    private val episodeRepository: EpisodeRepository,
) {

    private val mapper = { episode: Episode, read: Boolean ->
        EpisodeUpdate(
            seen = read,
            lastSecondSeen = if (!read) 0 else null,
            id = episode.id,
        )
    }

    /**
     * @param deleteDownloads whether marking watched also deletes the file. False when he answered
     * the confirmation with «keep the files»: the mark is what he asked for, and the deletion is the
     * side effect the question was about.
     */
    suspend fun await(
        seen: Boolean,
        vararg episodes: Episode,
        deleteDownloads: Boolean = true,
    ): Result = withNonCancellableContext {
        val episodesToUpdate = episodes.filter {
            when (seen) {
                true -> !it.seen
                false -> it.seen || it.lastSecondSeen > 0
            }
        }
        if (episodesToUpdate.isEmpty()) {
            return@withNonCancellableContext Result.NoEpisodes
        }

        try {
            episodeRepository.updateAllEpisodes(
                episodesToUpdate.map { mapper(it, seen) },
            )
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            return@withNonCancellableContext Result.InternalError(e)
        }

        if (seen && deleteDownloads && downloadPreferences.removeAfterMarkedAsRead().get()) {
            // The downloader's rule is «delete what has been seen», and these objects still say
            // seen = false: the write went to the database, not to them. So a series in a category
            // excluded from deletion was still deleted on this path while the setting promised it
            // would not be. The state the write just produced is what the rule is given.
            episodesToUpdate
                .map { it.copy(seen = true) }
                .groupBy { it.animeId }
                .forEach { (animeId, episodes) ->
                    deleteDownload.awaitAll(
                        anime = animeRepository.getAnimeById(animeId),
                        episodes = episodes.toTypedArray(),
                    )
                }
        }

        Result.Success
    }

    suspend fun await(animeId: Long, seen: Boolean, deleteDownloads: Boolean = true): Result =
        withNonCancellableContext {
            await(
                seen = seen,
                episodes = episodeRepository
                    .getEpisodeByAnimeId(animeId)
                    .toTypedArray(),
                deleteDownloads = deleteDownloads,
            )
        }

    suspend fun await(anime: Anime, seen: Boolean, deleteDownloads: Boolean = true) =
        await(anime.id, seen, deleteDownloads)

    sealed interface Result {
        data object Success : Result
        data object NoEpisodes : Result
        data class InternalError(val error: Throwable) : Result
    }
}
