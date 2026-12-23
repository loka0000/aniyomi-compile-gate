package eu.kanade.domain.download.manga.interactor

import eu.kanade.tachiyomi.data.download.manga.MangaDownloadManager
import tachiyomi.core.common.util.lang.withNonCancellableContext
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.model.Chapter
import tachiyomi.domain.source.manga.service.MangaSourceManager

class DeleteChapterDownload(
    private val sourceManager: MangaSourceManager,
    private val downloadManager: MangaDownloadManager,
) {

    suspend fun awaitAll(manga: Manga, vararg chapters: Chapter) = withNonCancellableContext {
        sourceManager.get(manga.source)?.let { source ->
            // The read road: this is the deletion that follows marking read, so the excluded
            // category's «only what has not been read» rule and the bookmark rule apply to it.
            downloadManager.deleteChapters(chapters.toList(), manga, source, onRead = true)
        }
    }
}
