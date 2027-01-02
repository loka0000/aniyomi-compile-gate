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
    fun toMangaTrack(trackId: Long, manga: SMEntry): MangaTrack {
        return MangaTrack.create(trackId).apply {
            title = manga.name
            remote_id = this@SMUserListEntry.id
            total_chapters = manga.chapters ?: 0L
            library_id = this@SMUserListEntry.id
            last_chapter_read = this@SMUserListEntry.chapters ?: last_chapter_read
            score = (this@SMUserListEntry.score ?: 0).toDouble()
            status = toTrackStatus(this@SMUserListEntry.status)
            tracking_url = ShikimoriApi.BASE_URL + manga.url
        }
    }

    fun toAnimeTrack(trackId: Long, anime: SMEntry): AnimeTrack {
        return AnimeTrack.create(trackId).apply {
            title = anime.name
            remote_id = this@SMUserListEntry.id
            total_episodes = anime.episodes ?: 0L
            library_id = this@SMUserListEntry.id
            last_episode_seen = this@SMUserListEntry.episodes ?: last_episode_seen
            score = (this@SMUserListEntry.score ?: 0).toDouble()
            status = toTrackStatus(this@SMUserListEntry.status)
            tracking_url = ShikimoriApi.BASE_URL + anime.url
        }
    }
}
