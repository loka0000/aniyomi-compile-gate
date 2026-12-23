package eu.kanade.domain.items.chapter.interactor

import eu.kanade.domain.download.manga.interactor.DeleteChapterDownload
import logcat.LogPriority
import tachiyomi.core.common.util.lang.withNonCancellableContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.entries.manga.repository.MangaRepository
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.items.chapter.model.ChapterUpdate
import tachiyomi.domain.items.chapter.repository.ChapterRepository

class SetReadStatus(
    private val downloadPreferences: DownloadPreferences,
    private val deleteDownload: DeleteChapterDownload,
    private val mangaRepository: MangaRepository,
    private val chapterRepository: ChapterRepository,
) {

    private val mapper = { chapter: Chapter, read: Boolean ->
        ChapterUpdate(
            read = read,
            lastPageRead = if (!read) 0 else null,
            id = chapter.id,
        )
    }

    /**
     * @param deleteDownloads whether marking read also deletes the file. False when he answered the
     * confirmation with «keep the files»: the mark is what he asked for, and the deletion is the
     * side effect the question was about.
     */
    suspend fun await(
        read: Boolean,
        vararg chapters: Chapter,
        deleteDownloads: Boolean = true,
    ): Result = withNonCancellableContext {
        val chaptersToUpdate = chapters.filter {
            when (read) {
                true -> !it.read
                false -> it.read || it.lastPageRead > 0
            }
        }
        if (chaptersToUpdate.isEmpty()) {
            return@withNonCancellableContext Result.NoChapters
        }

        try {
            chapterRepository.updateAllChapters(
                chaptersToUpdate.map { mapper(it, read) },
            )
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            return@withNonCancellableContext Result.InternalError(e)
        }

        if (read && deleteDownloads && downloadPreferences.removeAfterMarkedAsRead().get()) {
            // The downloader's rule is «delete what has not been read», and these objects still say
            // read = false: the write went to the database, not to them. So a series in a category
            // excluded from deletion was still deleted on this path while the setting promised it
            // would not be. The state the write just produced is what the rule is given.
            chaptersToUpdate
                .map { it.copy(read = true) }
                .groupBy { it.mangaId }
                .forEach { (mangaId, chapters) ->
                    deleteDownload.awaitAll(
                        manga = mangaRepository.getMangaById(mangaId),
                        chapters = chapters.toTypedArray(),
                    )
                }
        }

        Result.Success
    }

    suspend fun await(mangaId: Long, read: Boolean, deleteDownloads: Boolean = true): Result =
        withNonCancellableContext {
            await(
                read = read,
                chapters = chapterRepository
                    .getChapterByMangaId(mangaId)
                    .toTypedArray(),
                deleteDownloads = deleteDownloads,
            )
        }

    suspend fun await(manga: Manga, read: Boolean, deleteDownloads: Boolean = true) =
        await(manga.id, read, deleteDownloads)

    sealed interface Result {
        data object Success : Result
        data object NoChapters : Result
        data class InternalError(val error: Throwable) : Result
    }
}
