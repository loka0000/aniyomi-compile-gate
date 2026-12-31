package eu.kanade.tachiyomi.data.library.anime

import android.content.Context
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import eu.kanade.tachiyomi.data.notification.Notifications
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.library.service.LibraryPreferences
import eu.kanade.tachiyomi.util.system.notify
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * The bell on آخر التحديثات: a series whose next episode has not come out yet, kept until it does.
 *
 * The page already knows the date each series is next expected to air. A bell on that row keeps the
 * series and the date, and the same scheduled work that refreshes the library checks them: when the
 * date has passed and the series is in the library with a newer episode than the one it had when he
 * rang the bell, he is told, and the bell stops. Nothing here adds a second notion of an episode -
 * the library's own episodes decide, by id, whether something really arrived.
 */
object UpcomingSubscriptions {

    /** One line per subscription: id, title, the date he rang it for, and the newest episode then. */
    private const val SEPARATOR = "\u001F"

    fun isSubscribed(animeId: Long): Boolean = entries().any { it.animeId == animeId }

    /**
     * Rings or unrings the bell for [anime].
     *
     * The newest episode it has now is kept with it, so a release is a new episode and not merely a
     * date that has gone by: a source that has not answered yet must not be announced as an episode.
     */
    suspend fun toggle(anime: Anime) {
        // The newest episode it has now, read here rather than asked for: the release is a new
        // episode, and a bell rung with no starting point would announce the ones already out.
        val newestEpisodeId = runCatching {
            Injekt.get<tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId>()
                .await(anime.id)
                .maxByOrNull { it.id }
                ?.id
        }.getOrNull() ?: 0L
        val preferences = Injekt.get<LibraryPreferences>()
        val kept = entries().filterNot { it.animeId == anime.id }
        val ringing = kept.size == entries().size
        val next = if (ringing) {
            kept + Entry(
                animeId = anime.id,
                title = anime.title,
                expected = anime.expectedNextUpdate?.toEpochMilli() ?: 0L,
                newestEpisodeId = newestEpisodeId,
            )
        } else {
            kept
        }
        preferences.upcomingSubscriptions().set(next.map { it.encode() }.toSet())
    }

    /**
     * Called by the library update: a bell whose date has passed and whose series has a newer
     * episode than it had is told once and then goes quiet.
     */
    suspend fun check(context: Context) {
        val episodes = Injekt.get<tachiyomi.domain.items.episode.interactor.GetEpisodesByAnimeId>()
        val preferences = Injekt.get<LibraryPreferences>()
        val entries = entries()
        if (entries.isEmpty()) return
        // A series he took out of the library is not one he is waiting on: its bell goes without a
        // notice, rather than telling him about a series he no longer keeps.
        val inLibrary = runCatching {
            Injekt.get<tachiyomi.domain.entries.anime.interactor.GetLibraryAnime>()
                .await()
                .mapTo(mutableSetOf()) { it.id }
        }.getOrNull()
        val today = LocalDate.now().toString()
        val kept = mutableListOf<Entry>()
        entries.forEach { entry ->
            if (inLibrary != null && entry.animeId !in inLibrary) return@forEach
            val expected = entry.expected
                .takeIf { it > 0L }
                ?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate().toString() }
            val released = expected != null && expected <= today
            // The library's own episodes decide, by id: a date that has gone by is not an episode.
            val newest = runCatching { episodes.await(entry.animeId) }.getOrNull()
                ?.maxByOrNull { it.id }
            val arrived = newest != null && newest.id != entry.newestEpisodeId && newest.id > 0L
            when {
                // Nothing has arrived and the date has not passed: still waiting.
                !released && !arrived -> kept += entry
                // The date passed and the library has the episode: he is told, and the bell is done.
                arrived -> notify(context, entry, newest.episodeNumber)
                // The date passed and nothing new is there: kept, so it is told when it does arrive
                // rather than ringing a date the source has not answered for.
                else -> kept += entry
            }
        }
        preferences.upcomingSubscriptions().set(kept.map { it.encode() }.toSet())
    }

    private fun notify(context: Context, entry: Entry, episodeNumber: Double?) {
        val number = episodeNumber?.let { formatNumber(it) }
        // Its own id, beside the updater's card rather than over it: a bell he rang is one series,
        // and it must not replace the list of everything the update brought.
        // One id per series: a single fixed id made the second bell of an update replace the first,
        // and both were dropped from the stored set, so he was told about one and lost the other.
        val id = (Notifications.ID_UPCOMING_RELEASED.toLong() - entry.animeId).toInt()
        context.notify(id, Notifications.CHANNEL_NEW_CHAPTERS_EPISODES) {
            setContentTitle(context.stringResource(AYMR.strings.upcoming_released_title, entry.title))
            setContentText(
                if (number != null) {
                    context.stringResource(AYMR.strings.upcoming_released_episode, number)
                } else {
                    context.stringResource(AYMR.strings.upcoming_released_no_number)
                },
            )
            setSmallIcon(R.drawable.ic_ani)
            setContentIntent(NotificationReceiver.openAnimeEntryPendingActivity(context, entry.animeId))
            setAutoCancel(true)
        }
    }

    private fun formatNumber(value: Double): String =
        if (value == value.toLong().toDouble()) value.toLong().toString() else value.toString()

    private fun entries(): List<Entry> = Injekt.get<LibraryPreferences>()
        .upcomingSubscriptions()
        .get()
        .mapNotNull { Entry.decode(it) }

    private data class Entry(
        val animeId: Long,
        val title: String,
        val expected: Long,
        val newestEpisodeId: Long,
    ) {
        fun encode(): String = listOf(animeId, expected, newestEpisodeId, title).joinToString(SEPARATOR)

        companion object {
            fun decode(line: String): Entry? {
                val parts = line.split(SEPARATOR)
                if (parts.size < 4) return null
                val id = parts[0].toLongOrNull() ?: return null
                return Entry(
                    animeId = id,
                    title = parts.drop(3).joinToString(SEPARATOR),
                    expected = parts[1].toLongOrNull() ?: 0L,
                    newestEpisodeId = parts[2].toLongOrNull() ?: 0L,
                )
            }
        }
    }
}
