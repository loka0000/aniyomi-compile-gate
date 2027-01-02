package eu.kanade.tachiyomi.data.track.shikimori.dto

import eu.kanade.tachiyomi.data.database.models.anime.AnimeTrack
import eu.kanade.tachiyomi.data.database.models.manga.MangaTrack
import eu.kanade.tachiyomi.data.track.shikimori.ShikimoriApi
import eu.kanade.tachiyomi.data.track.shikimori.toTrackStatus
import kotlinx.serialization.Serializable

@Serializable
data class SMUserListEntry(
    val id: Long,
    // The same tolerance as an entry's own numbers: a list row with no score, or one whose progress
    // was never stated, is a row without that number and not a failed read of his whole list.
    val chapters: Double? = null,
    val episodes: Double? = null,
    val score: Int? = null,
    val status: String,
) {
    fun toMangaTrack(trackId: Long, manga: SMEntry, local: MangaTrack? = null): MangaTrack {
        return MangaTrack.create(trackId).apply {
            title = manga.name
            remote_id = this@SMUserListEntry.id
            total_chapters = manga.chapters ?: 0L
            library_id = this@SMUserListEntry.id
            // A rate the service states nothing for is not a rate of zero: the number this device
            // already had stands, or a refresh wiped his progress off the row.
            last_chapter_read = this@SMUserListEntry.chapters ?: local?.last_chapter_read ?: 0.0
            score = this@SMUserListEntry.score?.toDouble() ?: local?.score ?: 0.0
            status = toTrackStatus(this@SMUserListEntry.status)
            tracking_url = ShikimoriApi.BASE_URL + manga.url
        }
    }

    fun toAnimeTrack(trackId: Long, anime: SMEntry, local: AnimeTrack? = null): AnimeTrack {
        return AnimeTrack.create(trackId).apply {
            title = anime.name
            remote_id = this@SMUserListEntry.id
            total_episodes = anime.episodes ?: 0L
            library_id = this@SMUserListEntry.id
            last_episode_seen = this@SMUserListEntry.episodes ?: local?.last_episode_seen ?: 0.0
            score = this@SMUserListEntry.score?.toDouble() ?: local?.score ?: 0.0
            status = toTrackStatus(this@SMUserListEntry.status)
            tracking_url = ShikimoriApi.BASE_URL + anime.url
        }
    }
}
