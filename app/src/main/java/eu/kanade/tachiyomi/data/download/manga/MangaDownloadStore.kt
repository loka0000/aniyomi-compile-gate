package eu.kanade.tachiyomi.data.download.manga

import android.content.Context
import androidx.core.content.edit
import eu.kanade.tachiyomi.data.download.manga.model.MangaDownload
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.interactor.GetChapter
import tachiyomi.domain.source.manga.service.MangaSourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * This class is used to persist active downloads across application restarts.
 */
class MangaDownloadStore(
    context: Context,
    private val sourceManager: MangaSourceManager = Injekt.get(),
    private val json: Json = Injekt.get(),
    private val getManga: GetManga = Injekt.get(),
    private val getChapter: GetChapter = Injekt.get(),
) {

    /**
     * Preference file where active downloads are stored.
     */
    // Its own file: the anime store opened this same name, the two key by chapter id and episode id
    // in id spaces that have nothing to do with each other, and restore() cleared the whole file - so
    // opening the downloads page, which builds both managers, made one queue read the other's rows
    // and then delete them.
    private val preferences = context.getSharedPreferences("active_downloads_manga", Context.MODE_PRIVATE)

    /**
     * The file both stores used to share. Read once, for the queue that is already on his phone when
     * he upgrades: entries written by this store carry a chapterId and are taken, entries written by
     * the anime store carry an episodeId and do not decode here.
     */
    private val legacyPreferences = context.getSharedPreferences("active_downloads", Context.MODE_PRIVATE)

    /**
     * Counter used to keep the queue order.
     */
    private var counter = 0

    /** Set once the queue in the old shared file has been read. Never read twice. */
    private companion object {
        const val MIGRATED_KEY = "legacy_migrated"
    }

    /**
     * Adds a list of downloads to the store.
     *
     * @param downloads the list of downloads to add.
     */
    fun addAll(downloads: List<MangaDownload>) {
        preferences.edit {
            downloads.forEach { putString(getKey(it), serialize(it)) }
        }
    }

    /**
     * Rewrites one entry where it already sits.
     *
     * Pausing and resuming used to be written back through [addAll], which numbers the entry again
     * and therefore moved a paused download to the end of the queue after a restart.
     */
    fun update(download: MangaDownload) {
        val key = getKey(download)
        val order = preferences.getString(key, null)
            ?.let { deserialize(it) }
            ?.order
            ?: counter++
        preferences.edit { putString(key, serialize(download, order)) }
    }

    /** Rewrites these entries where they already sit. */
    fun update(downloads: List<MangaDownload>) {
        downloads.forEach { update(it) }
    }

    /**
     * Removes a download from the store.
     *
     * @param download the download to remove.
     */
    fun remove(download: MangaDownload) {
        preferences.edit {
            remove(getKey(download))
        }
    }

    /**
     * Removes a list of downloads from the store.
     *
     * @param downloads the download to remove.
     */
    fun removeAll(downloads: List<MangaDownload>) {
        preferences.edit {
            downloads.forEach { remove(getKey(it)) }
        }
    }

    /**
     * Removes all the downloads from the store.
     */
    fun clear() {
        preferences.edit {
            clear()
        }
    }

    /**
     * Returns the preference's key for the given download.
     *
     * @param download the download.
     */
    private fun getKey(download: MangaDownload): String {
        return download.chapter.id.toString()
    }

    /**
     * Returns the list of downloads to restore. It should be called in a background thread.
     */
    fun restore(): List<MangaDownload> {
        val stored = preferences.all
            .mapNotNull { it.value as? String }
            .mapNotNull { deserialize(it) }
        // The shared file is read exactly once, and only while this store has never migrated.
        // Falling back on emptiness alone resurrected a queue he had finished or cleared on every
        // launch: nothing ever removed the old rows, so the first launch copied them, the queue
        // emptied, and the next launch copied them again.
        val objs = if (!preferences.getBoolean(MIGRATED_KEY, false)) {
            val legacy = legacyPreferences.all
                .mapNotNull { it.value as? String }
                .mapNotNull { deserialize(it) }
            // Taken out of the shared file as they are copied: what has been migrated is not left
            // behind to be migrated again. Only this store's keys go - the anime store's rows in the
            // same file do not decode here and are left where they are.
            legacyPreferences.edit { legacy.forEach { remove(it.chapterId.toString()) } }
            preferences.edit { putBoolean(MIGRATED_KEY, true) }
            legacy.sortedBy { it.order }
        } else {
            stored.sortedBy { it.order }
        }

        val downloads = mutableListOf<MangaDownload>()
        if (objs.isNotEmpty()) {
            val cachedManga = mutableMapOf<Long, Manga?>()
            for (obj in objs) {
                val manga = cachedManga.getOrPut(obj.mangaId) {
                    runBlocking { getManga.await(obj.mangaId) }
                } ?: continue
                val source = sourceManager.get(manga.source) as? HttpSource ?: continue
                val chapter = runBlocking { getChapter.await(obj.chapterId) } ?: continue
                val download = MangaDownload(source, manga, chapter)
                // A download he paused before closing the app comes back paused, not queued: the
                // queue being restored is not him asking it to carry on.
                // A row the downloader gave up on comes back given up on. Stored as «not paused», it
                // came back QUEUE and was tried again on every start, which is what ERROR exists to
                // stop.
                if (obj.failed) download.status = MangaDownload.State.ERROR
                if (obj.paused) {
                    download.status = MangaDownload.State.PAUSED
                    // A pause the network made comes back as one the downloader may lift; his own
                    // comes back as his.
                    download.pausedByUser = obj.pausedByUser
                }
                downloads.add(download)
            }
        }

        // Clear the store, downloads will be added again immediately.
        clear()
        return downloads
    }

    /**
     * Converts a download to a string.
     *
     * @param download the download to serialize.
     */
    private fun serialize(download: MangaDownload, order: Int = counter++): String {
        val obj = DownloadObject(
            mangaId = download.manga.id,
            chapterId = download.chapter.id,
            order = order,
            paused = download.status == MangaDownload.State.PAUSED,
            pausedByUser = download.pausedByUser,
            failed = download.status == MangaDownload.State.ERROR,
        )
        return json.encodeToString(obj)
    }

    /**
     * Restore a download from a string.
     *
     * @param string the download as string.
     */
    private fun deserialize(string: String): DownloadObject? {
        return try {
            json.decodeFromString<DownloadObject>(string)
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * Class used for download serialization
 *
 * @param mangaId the id of the manga.
 * @param chapterId the id of the chapter.
 * @param order the order of the download in the queue.
 */
@Serializable
private data class DownloadObject(
    val mangaId: Long,
    val chapterId: Long,
    val order: Int,
    /** Whether it was paused, so it comes back paused. */
    val paused: Boolean = false,
    /** Whether that pause was his, so it is not lifted on the next start. */
    val pausedByUser: Boolean = false,
    /** Whether the downloader had given up on it, so it comes back in ERROR rather than QUEUE. */
    val failed: Boolean = false,
)
