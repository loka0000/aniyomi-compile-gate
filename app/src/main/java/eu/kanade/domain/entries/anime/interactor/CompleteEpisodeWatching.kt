package eu.kanade.domain.entries.anime.interactor

import android.app.Application
import eu.kanade.domain.source.anime.interactor.GetAnimeIncognitoState
import eu.kanade.domain.track.anime.interactor.TrackEpisode
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.cancelNotification
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.domain.items.episode.interactor.UpdateEpisode
import tachiyomi.domain.items.episode.model.Episode
import tachiyomi.domain.items.episode.model.EpisodeUpdate
import tachiyomi.domain.items.episode.service.getEpisodeSort
import tachiyomi.domain.library.service.LibraryPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Everything that happens to an episode once it has been watched to its end, in one place.
 *
 * The phone's player had all five steps and a cast had two of them written again beside it, so an
 * episode finished on a TV could be marked seen and pushed to the trackers while the two deletion
 * rules and the duplicate mark never ran - the difference he asked about. Both now call this.
 *
 * The five steps, in the order they run:
 *  1. the row is marked seen, because both deletion rules read that flag;
 *  2. the episode [DownloadPreferences.removeAfterReadSlots] back is queued for deletion;
 *  3. the episode itself is queued for deletion when «delete after watched» is on;
 *  4. the episode is pushed to the trackers when «update trackers automatically» is on;
 *  5. the episodes sharing its number are marked seen, when that library rule is on.
 *
 * The tracker push sits behind the two queues on purpose: it is a network round trip, and the queue
 * writes used to be independent coroutines that never waited for it.
 *
 * Nothing here unlinks a file: the deletions are queued and the download manager does the rest, so
 * this is safe to run while something is still reading the file.
 */
class CompleteEpisodeWatching(
    private val updateEpisode: UpdateEpisode,
    private val getEpisodesByAnimeId: GetEpisodesByAnimeId,
    private val trackEpisode: TrackEpisode,
    private val downloadManager: AnimeDownloadManager,
    private val trackPreferences: TrackPreferences,
    private val downloadPreferences: DownloadPreferences,
    private val libraryPreferences: LibraryPreferences,
) {

    /**
     * Runs the five steps for [episodeId] of [anime].
     *
     * [order] is the list the caller knows the episode in, and the one the steps that look at
     * neighbours run over: the player passes the playlist it is showing, so «the episode N back»
     * means what it means on his screen. A caller with no screen passes nothing and the series' own
     * order is read from the database, which is the only order that exists for an episode finished on
     * a TV with the app closed.
     *
     * Answers whether the episode was found and the steps were handed over, not that every write
     * reached the database: a tracker push that fails is left to its own offline retry, exactly as it
     * is when the player runs it.
     *
     * Incognito keeps nothing, and every step that writes history is skipped here - the seen flag, the
     * tracker push and the duplicate mark on the other episodes of the series. The two deletions still
     * run: a downloaded file is not history, which is what the phone did before this was one routine.
     *
     * A cast never reaches this in incognito anyway: both cast call sites return before it - advance()
     * gates on keepNothing, and settleCastEnd only gets here after saveCastProgress, which answers
     * false in incognito. So the deletions this routine makes in incognito are the phone's alone.
     */
    suspend fun await(anime: Anime, episodeId: Long, order: List<Episode>? = null): Boolean {
        // The database's episode query has no ORDER BY, so its rows come back in the order they were
        // written. «The episode N back» is a position in the series, so a caller with no screen gets
        // the sorter the episode list itself uses, ascending - the same one the external-player path
        // was given after a rewatch there deleted the next episode's file instead of the previous
        // one's.
        val episodes = order ?: runCatching { getEpisodesByAnimeId.await(anime.id) }
            .getOrNull()
            ?.let { unsorted ->
                val sort = getEpisodeSort(anime, sortDescending = false)
                unsorted.sortedWith { a, b -> sort(a, b) }
            }
            ?: return false
        val episode = episodes.firstOrNull { it.id == episodeId } ?: return false
        // The same answer the player uses: the global switch, or this series' extension being
        // marked incognito. Read globally here, an extension marked incognito still wrote the seen
        // flag, pushed the tracker and duplicated the mark on the other episodes.
        val incognito = Injekt.get<GetAnimeIncognitoState>().await(anime.source)

        // 1. Seen before anything is queued: the download manager decides what to remove from the row
        // it reads, and an episode still unseen in a series set to keep what has been read can lose
        // its file. The copy handed to the deleter carries the flag this step makes true.
        if (!incognito && !episode.seen) {
            runCatching { updateEpisode.await(EpisodeUpdate(id = episodeId, seen = true)) }
                .onFailure { logcat(LogPriority.ERROR, it) { "Could not mark the episode seen" } }
        }
        val seen = if (episode.seen) episode else episode.copy(seen = true)

        // The bell for this series has done its job the moment the episode is seen. Nothing else
        // cancelled it: marking an episode seen, here or from a cast or the list, left the card in
        // the shade until he swiped it away. Cancelling an id with no card is a no-op, so this runs
        // in incognito too - the card is not history.
        runCatching { Injekt.get<Application>().cancelNotification(Notifications.upcomingReleasedId(anime.id)) }
            .onFailure { logcat(LogPriority.ERROR, it) { "Could not clear the release notice" } }

        // 2. «Delete N episodes back»: the one that many places before this one in the order, and
        // only when it has been seen - the same guard the player always had.
        val slots = downloadPreferences.removeAfterReadSlots().get()
        if (slots != -1) {
            val index = episodes.indexOfFirst { it.id == episodeId }
            val behind = episodes.getOrNull(index - slots)
            // At zero slots the episode behind is the one just watched, and the row read here was a
            // snapshot taken before step 1 wrote the flag: it is the [seen] copy that goes to the
            // deleter, not that stale one, or the queue would be handed a file still marked unseen.
            if (behind != null && (behind.seen || behind.id == episodeId)) {
                val queued = if (behind.id == episodeId) seen else behind
                runCatching { downloadManager.enqueueEpisodesToDelete(listOf(queued), anime) }
                    .onFailure { logcat(LogPriority.ERROR, it) { "Could not queue the episode behind for deletion" } }
            }
        }

        // 3. The episode that was just watched.
        if (downloadPreferences.removeAfterMarkedAsRead().get()) {
            runCatching { downloadManager.enqueueEpisodesToDelete(listOf(seen), anime) }
                .onFailure { logcat(LogPriority.ERROR, it) { "Could not queue the watched episode for deletion" } }
        }

        // 4. The tracker push, after the two deletions on purpose: it is a network round trip over every
        // logged-in service, and both enqueues used to be fire-and-forget coroutines of their own, so
        // a slow tracker must not be able to hold them back - a player killed in that window would
        // lose a queue write the old code had already made. Only the seen write has to come first.
        // Without a logged-in tracker this does nothing at all, so it needs no check of its own.
        if (!incognito && trackPreferences.autoUpdateTrack().get()) {
            runCatching {
                trackEpisode.await(Injekt.get<Application>(), anime.id, episode.episodeNumber)
            }.onFailure { logcat(LogPriority.ERROR, it) { "Could not push the episode to the trackers" } }
        }

        // 5. The same episode number in other qualities or languages, when that rule is on.
        val duplicates = libraryPreferences.markDuplicateSeenEpisodeAsSeen().get()
            .contains(LibraryPreferences.MARK_DUPLICATE_EPISODE_SEEN_EXISTING)
        if (duplicates && !incognito) {
            val unseen = episodes
                .filter {
                    it.id != episodeId &&
                        !it.seen &&
                        it.isRecognizedNumber &&
                        it.episodeNumber == episode.episodeNumber
                }
                .mapNotNull { other -> other.id?.let { id -> EpisodeUpdate(id = id, seen = true) } }
            updateEpisode.awaitAll(unseen)
        }

        return true
    }
}
