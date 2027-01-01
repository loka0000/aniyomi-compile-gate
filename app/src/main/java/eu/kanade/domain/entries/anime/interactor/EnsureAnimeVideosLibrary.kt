package eu.kanade.domain.entries.anime.interactor

import eu.kanade.domain.entries.anime.model.toDomainAnime
import eu.kanade.tachiyomi.source.anime.AnimeVideosSource
import logcat.LogPriority
import mihon.domain.source.interactor.UpdateAnimeFromRemote
import tachiyomi.core.common.util.lang.withNonCancellableContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.anime.repository.AnimeCategoryRepository
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.entries.anime.model.AnimeUpdate
import tachiyomi.domain.entries.anime.repository.AnimeRepository
import tachiyomi.domain.feature.service.FeaturePreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.Instant

/**
 * Keeps the «Aniyomi videos» folder in the library: the folder is one entry among his saved series,
 * so the videos downloaded from a link sit with the rest of his library instead of taking a shelf of
 * their own.
 *
 * Nothing here deletes anything. It only writes what is missing, so calling it again after the user
 * has removed the entry puts it back and never disturbs the rest of the library.
 */
class EnsureAnimeVideosLibrary(
    private val animeRepository: AnimeRepository,
    private val categoryRepository: AnimeCategoryRepository,
    private val libraryPreferences: LibraryPreferences,
    private val sourceManager: AnimeSourceManager,
    private val updateAnimeFromRemote: UpdateAnimeFromRemote,
) {

    /**
     * Makes sure the folder entry exists in the library, and returns it, or null when the folder
     * source is not available at all.
     */
    suspend fun await(): Anime? = withNonCancellableContext {
        // The folder entry is a feature with its own switch, and that switch is his choice: off means
        // the app makes no entry for it and leaves the videos already in the folder exactly where
        // they are.
        val features = Injekt.get<FeaturePreferences>()
        if (!features.animeVideosFolder().get()) {
            return@withNonCancellableContext null
        }
        try {
            ensure()
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            null
        }
    }

    /**
     * Same as [await], then reads the folder again so a video that was just downloaded appears as an
     * episode right away instead of on the next library update, and the entry takes the poster of
     * that video.
     */
    suspend fun awaitWithRefresh(): Anime? = withNonCancellableContext {
        val anime = await() ?: return@withNonCancellableContext null
        updateAnimeFromRemote.awaitEpisodesUpdate(
            anime = anime,
            fetchDetails = true,
            fetchEpisodes = true,
        )
        animeRepository.getAnimeById(anime.id)
    }

    private suspend fun ensure(): Anime? {
        val source = sourceManager.get(AnimeVideosSource.ID) as? AnimeVideosSource ?: return null
        dropOwnShelf(source.name)
        return ensureEntry(source)
    }

    /**
     * The folder used to be a library category of its own, which put a tab above the library. It now
     * sits in the library like a saved series, so the category this class created is removed once:
     * the entry leaves it first, and the category itself goes only when it is the one we made.
     */
    private suspend fun dropOwnShelf(shelfName: String) {
        val storedId = libraryPreferences.animeVideosCategoryId().get()
        if (storedId <= 0L) return
        val category = categoryRepository.getAnimeCategory(storedId)
        if (category == null) {
            libraryPreferences.animeVideosCategoryId().set(0L)
            return
        }
        // Only the shelf this class created, recognised by the name it gave it. A category that now
        // carries another name is one he made or renamed, and it is never touched.
        if (category.name != shelfName) return
        libraryPreferences.animeVideosCategoryId().set(0L)
        runCatching {
            val entry = animeRepository.getAnimeByUrlAndSourceId(
                url = AnimeVideosSource.FOLDER_NAME,
                sourceId = AnimeVideosSource.ID,
            )
            if (entry != null) {
                val others = categoryRepository.getCategoriesByAnimeId(entry.id)
                    .map { it.id }
                    .filterNot { it == storedId }
                animeRepository.setAnimeCategories(entry.id, others)
            }
            categoryRepository.deleteAnimeCategory(storedId)
        }.onFailure { logcat(LogPriority.ERROR, it) { "Could not remove the old videos shelf" } }
    }

    /**
     * The folder as a library entry. If it was removed from the library it is put back, because the
     * folder is meant to stay reachable; an entry that is already there is left alone.
     */
    private suspend fun ensureEntry(source: AnimeVideosSource): Anime? {
        val existing = animeRepository.getAnimeByUrlAndSourceId(
            url = AnimeVideosSource.FOLDER_NAME,
            sourceId = AnimeVideosSource.ID,
        )

        if (existing == null) {
            val id = animeRepository.insertAnime(
                source.folderAnime()
                    .toDomainAnime(AnimeVideosSource.ID)
                    .copy(
                        favorite = true,
                        dateAdded = Instant.now().toEpochMilli(),
                    ),
            ) ?: return null
            return animeRepository.getAnimeById(id)
        }

        if (!existing.favorite) {
            // The folder is permanent: it is never out of the library. It used to be removable, and
            // the removal was written down so it would stay removed - which is how one removal hid
            // every video downloaded afterwards. There is no such flag any more. An entry that is
            // not a favourite goes back as one, rather than being inserted a second time, so its
            // episodes, its history and its place stay the ones it already had.
            // A real date, not zero: the entry goes back into the library, and an entry added with
            // no date sorts as the oldest thing there and shows nothing under «أضيف».
            animeRepository.updateAnime(
                AnimeUpdate(id = existing.id, favorite = true, dateAdded = Instant.now().toEpochMilli()),
            )
            return animeRepository.getAnimeById(existing.id)
        }
        return existing
    }
}
