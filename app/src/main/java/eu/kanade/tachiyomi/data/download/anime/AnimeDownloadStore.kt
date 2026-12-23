package eu.kanade.tachiyomi.data.download.anime

import android.content.Context
import androidx.core.content.edit
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload
import eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager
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
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.items.episode.interactor.GetEpisode
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.time.Duration.Companion.seconds

/**
 * This class is used to persist active downloads across application restarts.
 */
class AnimeDownloadStore(
    context: Context,
    private val extensionManager: AnimeExtensionManager = Injekt.get(),
    private val sourceManager: AnimeSourceManager = Injekt.get(),
    private val json: Json = Injekt.get(),
    private val getAnime: GetAnime = Injekt.get(),
    private val getEpisode: GetEpisode = Injekt.get(),
) {

    /**
     * Preference file where active downloads are stored.
     */
    private val preferences = context.getSharedPreferences("active_downloads", Context.MODE_PRIVATE)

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
    fun addAll(downloads: List<AnimeDownload>) {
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
    fun update(download: AnimeDownload) {
        update(listOf(download))
    }

    /**
     * Rewrites these entries where they already sit, in one edit.
     *
     * It used to be one edit per row, and every edit copies the whole preference map: a 300-row rewrite was
     * tens of thousands of map-entry copies and 600 JSON operations, on the caller's thread - and the
     * callers are the notification receiver, the queue page and the player closing.
     */
    fun update(downloads: List<AnimeDownload>) {
        if (downloads.isEmpty()) return
        preferences.edit {
            downloads.forEach { download ->
                val key = getKey(download)
                val order = preferences.getString(key, null)
                    ?.let { deserialize(it) }
                    ?.order
                    ?: counter++
                putString(key, serialize(download, order))
            }
        }
        publishCount()
    }

    /**
     * Removes a download from the store.
     *
     * @param download the download to remove.
     */
    fun remove(download: AnimeDownload) {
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
    fun removeAll(downloads: List<AnimeDownload>) {
        preferences.edit {
            downloads.forEach { remove(getKey(it)) }
        }
        publishCount()
    }

    /**
     * Removes all the downloads from the store.
     */

    /**
     * Removes every stored row that [resolved] does not account for - the rows this launch could not
     * resolve. The rows the queue is showing are left alone, so this is not the same thing as [clear].
     */
    fun removeUnresolvable(resolved: List<AnimeDownload>) {
        val keep = resolved.mapTo(mutableSetOf()) { getKey(it) }
        val stale = preferences.all.keys.filterNot { it in keep }
        if (stale.isEmpty()) return
        preferences.edit {
            stale.forEach { remove(it) }
        }
        publishCount()
    }

    /** Republishes the row count, after the caller has put the rows a restore produced into the queue. */
    fun refreshCount() = publishCount()

    /** Whether the file holds any row at all, including ones this launch could not resolve. */
    fun hasEntries(): Boolean = preferences.all.isNotEmpty()

    /** How many rows the store holds, resolvable this launch or not. */
    fun entryCount(): Int = preferences.all.size

    fun clear() {
        preferences.edit {
            clear()
        }
        publishCount()
    }

    /**
     * Returns the preference's key for the given download.
     *
     * @param download the download.
     */
    private fun getKey(download: AnimeDownload): String {
        return download.episode.id.toString()
    }

    /**
     * Returns the list of downloads to restore. It should be called in a background thread.
     */
    fun restore(): List<AnimeDownload> {
        // An entry that does not decode at all is removed; one that decodes but cannot be resolved
        // stays where it is - a cold start can reach here before the sources are registered, and a
        // row that fails to resolve today is not a row that is gone.
        val undecodable = preferences.all
            .filterValues { (it as? String)?.let { value -> deserialize(value) } == null }
            .keys
        val objs = preferences.all
            .mapNotNull { it.value as? String }
            .mapNotNull { deserialize(it) }
            .sortedBy { it.order }

        // The counter is the order, and it started at 0 on every cold start: a restored queue whose rows
        // held order 0..9 took the new rows at 0,1,2 and they landed ahead of everything already waiting.
        counter = (objs.maxOfOrNull { it.order } ?: -1) + 1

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

        val downloads = mutableListOf<AnimeDownload>()
        if (objs.isNotEmpty()) {
            val cachedAnime = mutableMapOf<Long, Anime?>()
            for (obj in objs) {
                val anime = cachedAnime.getOrPut(obj.animeId) {
                    runBlocking { getAnime.await(obj.animeId) }
                } ?: continue
                val source = sourceManager.get(anime.source) as? AnimeHttpSource ?: continue
                val episode = runBlocking { getEpisode.await(obj.episodeId) } ?: continue
                val download = AnimeDownload(
                    source,
                    anime,
                    episode,
                    changeDownloader = obj.changeDownloader,
                )
                // A download he paused before closing the app comes back paused, not queued: the
                // queue being restored is not him asking it to carry on.
                // A row the downloader gave up on comes back given up on. Stored as «not paused», it
                // came back QUEUE and was tried again on every start, which is what ERROR exists to
                // stop - and the row's own retry button is the way back.
                if (obj.failed) download.status = AnimeDownload.State.ERROR
                if (obj.paused) {
                    download.status = AnimeDownload.State.PAUSED
                    // A pause the network made comes back as one the downloader may lift; his own
                    // comes back as his.
                    download.pausedByUser = obj.pausedByUser
                }
                downloads.add(download)
            }
        }

        // What was taken is removed, plus anything that does not decode. A decoded row that could not
        // be resolved stays, so an extension that is not registered yet does not cost him the queue.
        // Only what does not decode is removed; the rows that were taken are rewritten by the caller
        // under the same keys.
        if (undecodable.isNotEmpty()) {
            preferences.edit { undecodable.forEach { remove(it) } }
        }
        // Not published here: the caller publishes once the rows are actually in the queue, so the app bar
        // cannot offer «cancel all» while the page is still showing «no downloads».
        return downloads
    }

    /**
     * Converts a download to a string.
     *
     * @param download the download to serialize.
     */
    private fun serialize(download: AnimeDownload, order: Int = counter++): String {
        val obj = AnimeDownloadObject(
            animeId = download.anime.id,
            episodeId = download.episode.id!!,
            order = order,
            paused = download.status == AnimeDownload.State.PAUSED,
            pausedByUser = download.pausedByUser,
            failed = download.status == AnimeDownload.State.ERROR,
            changeDownloader = download.changeDownloader,
        )
        return json.encodeToString(obj)
    }

    /**
     * Restore a download from a string.
     *
     * @param string the download as string.
     */
    private fun deserialize(string: String): AnimeDownloadObject? {
        return try {
            json.decodeFromString<AnimeDownloadObject>(string)
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * Class used for download serialization
 *
 * @param animeId the id of the anime.
 * @param episodeId the id of the episode.
 * @param order the order of the download in the queue.
 */
@Serializable
private data class AnimeDownloadObject(
    val animeId: Long,
    val episodeId: Long,
    val order: Int,
    /** Whether it was paused, so it comes back paused. */
    val paused: Boolean = false,
    /** Whether that pause was his, so it is not lifted on the next start. */
    val pausedByUser: Boolean = false,
    /** Whether the downloader had given up on it, so it comes back in ERROR rather than QUEUE. */
    val failed: Boolean = false,
    /**
     * Whether this row asked for the other downloader than the one the preference picks.
     *
     * Not written down, a row queued for the in-app downloader while the external one was on came back
     * asking for the external one: restore rebuilt it with the default false, and the road is
     * `useExternalDownloader() == changeDownloader`, so the flag alone flipped it. Rows written before
     * this field decode to false - the road the preference by itself picks.
     */
    val changeDownloader: Boolean = false,
)
