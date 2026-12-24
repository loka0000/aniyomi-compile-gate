package eu.kanade.tachiyomi.data.download.manga

import android.content.Context
import androidx.core.content.edit
import eu.kanade.tachiyomi.data.download.manga.model.MangaDownload
import eu.kanade.tachiyomi.extension.manga.MangaExtensionManager
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import tachiyomi.domain.entries.manga.interactor.GetManga
import tachiyomi.domain.entries.manga.model.Manga
import tachiyomi.domain.items.chapter.interactor.GetChapter
import tachiyomi.domain.source.manga.service.MangaSourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds

/**
 * This class is used to persist active downloads across application restarts.
 */
class MangaDownloadStore(
    context: Context,
    private val extensionManager: MangaExtensionManager = Injekt.get(),
    private val sourceManager: MangaSourceManager = Injekt.get(),
    private val json: Json = Injekt.get(),
    private val getManga: GetManga = Injekt.get(),
    private val getChapter: GetChapter = Injekt.get(),
) {

    /**
     * Preference file where active downloads are stored.
     *
     * Its own file: the anime store used to open the same name, the two key by chapter id and episode
     * id in id spaces that have nothing to do with each other, and restore() cleared the whole file -
     * so opening the downloads page, which builds both managers, made one queue read the other's rows
     * and then delete them.
     */
    private val preferences = context.getSharedPreferences("active_downloads_manga", Context.MODE_PRIVATE)

    /**
     * Counter used to keep the queue order.
     */
    private var counter = 0

    /**
     * How many rows the file holds, as a flow. The queue page explains an empty list from this, so it
     * has to change when the store does: a plain function read at composition time never did, and the
     * page kept its stale count after «Clear».
     */
    // Zero, not preferences.all.size: getSharedPreferences does not load the file, the first getAll()
    // does, and both managers are built on the main thread - so reading the count here moved the first
    // XML parse of the queue file onto it. The end of restore() publishes the real number, and the
    // queue page suppresses the notice until then.
    private val _count = MutableStateFlow(0)
    val count: StateFlow<Int> = _count.asStateFlow()

    /**
     * Bumped by [clear]. A restore that was already running when the queue was cleared must not write
     * its snapshot back: the rows it holds were cleared, and writing them back undid the clear. The
     * notification's cancel-all reaches clearQueue on the receiver while a restore can be blocked for up
     * to thirty seconds waiting for the source map, and the guard has to live here - a screen cannot
     * cover that path.
     */
    private val clearEpoch = AtomicLong(0)

    private fun publishCount() {
        // Inside the flow's CAS retry loop: a plain read-then-assign is not atomic with the mutation, and
        // two threads do mutate this store - the downloader job on IO finishing a row, the UI clearing or
        // reordering. A could read 3, B publish 4, then A publish 3 and leave the flow stale until the
        // next mutation. update() forces a re-read when a conflicting publish lands, so 3 cannot win.
        _count.update { preferences.all.size }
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
        publishCount()
    }

    /**
     * Rewrites one entry where it already sits.
     *
     * Pausing and resuming used to be written back through [addAll], which numbers the entry again
     * and therefore moved a paused download to the end of the queue after a restart.
     */
    fun update(download: MangaDownload) {
        write(download)
        publishCount()
    }

    /**
     * Rewrites these entries where they already sit, publishing the count once at the end: per-row
     * publishing copied the whole preference map for every row, so a reorder of five hundred rows did
     * five hundred map copies on the caller's thread.
     */
    fun update(downloads: List<MangaDownload>) {
        downloads.forEach { write(it) }
        publishCount()
    }

    private fun write(download: MangaDownload) {
        val key = getKey(download)
        val order = preferences.getString(key, null)
            ?.let { deserialize(it) }
            ?.order
            ?: counter++
        preferences.edit { putString(key, serialize(download, order)) }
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
        publishCount()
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
        publishCount()
    }

    /** Whether the file holds any row at all, including ones this launch could not resolve. */
    fun hasEntries(): Boolean = preferences.all.isNotEmpty()

    /** How many rows the store holds, resolvable this launch or not. */
    fun entryCount(): Int = preferences.all.size

    /**
     * Removes all the downloads from the store.
     */
    fun clear() {
        preferences.edit {
            clear()
        }
        clearEpoch.incrementAndGet()
        publishCount()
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
        // Anything cleared from here on is newer than this snapshot.
        val epoch = clearEpoch.get()
        // Its own rows, and nothing else. The queue the old shared file held is not migrated: a
        // migration that resurrected a finished queue and then, once gated, dropped every queue on
        // every restart is not worth the one upgrade's pending chapters it carried across. On the
        // first launch after the update the queue starts empty and the chapters already downloaded
        // are untouched, which is the whole of what is lost.
        // An entry that does not decode at all is removed; one that decodes but cannot be resolved
        // stays where it is. The source map is filled by an IO coroutine and a cold start reaches
        // here before it is ready, so a row that fails to resolve is not a row that is gone.
        val undecodable = preferences.all
            .filterValues { (it as? String)?.let { value -> deserialize(value) } == null }
            .keys
        val objs = preferences.all
            .mapNotNull { it.value as? String }
            .mapNotNull { deserialize(it) }
            .sortedBy { it.order }

        // The source map is filled by an IO coroutine at startup and this restore can reach it first.
        // Without the wait every row failed to resolve and the queue came back empty; the timeout is
        // the ceiling, not a failure - whatever is registered by then is what is used.
        // runBlocking for the same reason the row resolution below uses it: restore() is a plain fun
        // called from the downloader's init, and withTimeoutOrNull is suspend.
        runBlocking {
            withTimeoutOrNull(30.seconds) {
                extensionManager.isInitialized.first { it }
                sourceManager.isInitialized.first { it }
            }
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

        // What was taken is removed, and what could not be resolved is left to be tried again on the
        // next launch - the caller rewrites the rows it holds, so clearing the file here would delete
        // an episode whose extension was not registered yet.
        // Only what does not decode is removed. The caller rewrites the rows it holds under the same
        // keys, so deleting the resolved ones here bought nothing and opened a window: a kill between
        // this and the caller's write lost the rows.
        if (undecodable.isNotEmpty()) {
            preferences.edit { undecodable.forEach { remove(it) } }
        }
        if (clearEpoch.get() != epoch) {
            // «Clear» ran while this restore was blocked: these rows are gone, and returning them would
            // let the init write them back and download them again.
            publishCount()
            return emptyList()
        }
        publishCount()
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
