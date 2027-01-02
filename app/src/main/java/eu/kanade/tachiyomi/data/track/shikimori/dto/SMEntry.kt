package eu.kanade.tachiyomi.data.track.shikimori.dto

import eu.kanade.tachiyomi.data.track.model.AnimeTrackSearch
import eu.kanade.tachiyomi.data.track.model.MangaTrackSearch
import eu.kanade.tachiyomi.data.track.shikimori.ShikimoriApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class SMEntry(
    val id: Long,
    val name: String,
    val chapters: Long? = null,
    val episodes: Long? = null,
    val image: SUEntryCover,
    /**
     * Shikimori states null for an entry nobody has scored, a music video for one: as a plain double
     * the whole search died on that one row and none of the results were shown.
     */
    val score: Double? = null,
    val url: String,
    val status: String,
    val kind: String,
    @SerialName("aired_on")
    val airedOn: String?,
) {
    fun toMangaTrack(trackId: Long): MangaTrackSearch {
        return MangaTrackSearch.create(trackId).apply {
            remote_id = this@SMEntry.id
            title = name
            total_chapters = chapters ?: 0L
            cover_url = ShikimoriApi.BASE_URL + image.preview
            summary = ""
            score = this@SMEntry.score ?: -1.0
            tracking_url = ShikimoriApi.BASE_URL + url
            publishing_status = this@SMEntry.status
            publishing_type = kind
            start_date = airedOn ?: ""
        }
    }

    fun toAnimeTrack(trackId: Long): AnimeTrackSearch {
        return AnimeTrackSearch.create(trackId).apply {
            remote_id = this@SMEntry.id
            title = name
            total_episodes = episodes ?: 0L
            cover_url = ShikimoriApi.BASE_URL + image.preview
            summary = ""
            score = this@SMEntry.score ?: -1.0
            tracking_url = ShikimoriApi.BASE_URL + url
            publishing_status = this@SMEntry.status
            publishing_type = kind
            start_date = airedOn ?: ""
        }
    }
}

@Serializable
data class SUEntryCover(
    val preview: String,
)
