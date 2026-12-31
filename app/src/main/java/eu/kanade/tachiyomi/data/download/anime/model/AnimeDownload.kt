package eu.kanade.tachiyomi.data.download.anime.model

import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.ProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import tachiyomi.domain.entries.anime.interactor.GetAnime
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.items.episode.interactor.GetEpisode
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

data class AnimeDownload(
    // Any source that can answer with videos, not only an HTTP one: a CloudStream plugin and the
    // catalogue source are not AnimeHttpSource, and pressing download on their episodes used to do
    // nothing at all - no row, no message.
    val source: AnimeSource,
    val anime: Anime,
    val episode: Episode,
    val changeDownloader: Boolean = false,
    var video: Video? = null,
) : ProgressListener {

    @Transient
    private val _statusFlow = MutableStateFlow(State.NOT_DOWNLOADED)

    /**
     * Whether the pause on this row was his, and only he lifts it.
     *
     * A row paused by the network going, by the wifi-only rule or by the schedule is not his pause:
     * it carries on by itself when the condition comes back. Kept out of the constructor on purpose -
     * a field in the data class would join equals/hashCode, and this class is a map key.
     */
    var pausedByUser: Boolean = false

    @Transient
    val statusFlow = _statusFlow.asStateFlow()
    var status: State
        get() = _statusFlow.value
        set(status) {
            _statusFlow.value = status
        }

    @Transient
    private val progressStateFlow = MutableStateFlow(0)

    @Transient
    val progressFlow = progressStateFlow.asStateFlow()
    var progress: Int
        get() = progressStateFlow.value
        set(value) {
            progressStateFlow.value = value
        }

    /**
     * Updates the status of the download
     *
     * @param bytesRead the updated TOTAL number of bytes read (not a partial increment)
     * @param contentLength the updated content length
     * @param done whether progress has completed or not
     */
    override fun update(bytesRead: Long, contentLength: Long, done: Boolean) {
        val newProgress = if (contentLength > 0) {
            (100 * bytesRead / contentLength).toInt()
        } else {
            -1
        }
        if (progress != newProgress) progress = newProgress

        // Speed is the bytes that arrived since the last report over the time since it, softened a
        // little so the figure does not jump, and the time left follows from it.
        val now = System.currentTimeMillis()
        val previous = _stats.value
        val elapsedMs = now - previous.sampledAt
        val delta = bytesRead - previous.bytesRead

        val speed = when {
            previous.sampledAt == 0L -> 0L
            elapsedMs <= 0L -> previous.bytesPerSecond
            delta > 0L -> {
                val current = delta * 1000 / elapsedMs
                if (previous.bytesPerSecond > 0L) {
                    (previous.bytesPerSecond + current * 2) / 3
                } else {
                    current
                }
            }
            elapsedMs > STALL_MS -> 0L
            else -> previous.bytesPerSecond
        }

        val remaining = if (speed > 0L && contentLength > bytesRead) {
            (contentLength - bytesRead) / speed
        } else {
            -1L
        }

        _stats.value = DownloadStats(
            bytesRead = bytesRead,
            totalBytes = contentLength,
            bytesPerSecond = speed,
            remainingSeconds = if (done) 0L else remaining,
            sampledAt = now,
        )
    }

    @Transient
    private val _stats = MutableStateFlow(DownloadStats())

    @Transient
    val statsFlow = _stats.asStateFlow()

    /** How far the transfer has got, how fast and how long is left. */
    val stats: DownloadStats
        get() = _stats.value

    @Transient
    private val _waitingFlow = MutableStateFlow(false)

    @Transient
    val waitingFlow = _waitingFlow.asStateFlow()

    /**
     * True while the transfer is sitting out a delay: stopped for now, still downloading as far as
     * the queue is concerned, so it is shown as waiting and not as a failure.
     */
    var waiting: Boolean
        get() = _waitingFlow.value
        set(value) {
            _waitingFlow.value = value
        }

    enum class State(val value: Int) {
        NOT_DOWNLOADED(0),
        QUEUE(1),
        DOWNLOADING(2),
        DOWNLOADED(3),
        ERROR(4),

        /**
         * Stopped on purpose, and still in the queue.
         *
         * Its number is above DOWNLOADING so the downloader's "is this one to work on" test leaves
         * it alone, and it keeps its place and its bytes until he starts it again.
         */
        PAUSED(5),
    }

    companion object {
        private const val STALL_MS = 5_000L

        suspend fun fromEpisodeId(
            episodeId: Long,
            getEpisode: GetEpisode = Injekt.get(),
            getAnimeById: GetAnime = Injekt.get(),
            sourceManager: AnimeSourceManager = Injekt.get(),
        ): AnimeDownload? {
            val episode = getEpisode.await(episodeId) ?: return null
            val anime = getAnimeById.await(episode.animeId) ?: return null
            val source = sourceManager.get(anime.source) ?: return null

            return AnimeDownload(source, anime, episode)
        }
    }
}

/** Transfer figures for a download that is running. */
data class DownloadStats(
    val bytesRead: Long = 0L,
    val totalBytes: Long = 0L,
    val bytesPerSecond: Long = 0L,
    val remainingSeconds: Long = -1L,
    val sampledAt: Long = 0L,
)
