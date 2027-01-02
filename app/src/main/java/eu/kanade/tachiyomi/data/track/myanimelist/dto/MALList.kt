package eu.kanade.tachiyomi.data.track.myanimelist.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class MALListAnimeItem(
    @SerialName("num_episodes")
    val numEpisodes: Long? = null,
    @SerialName("my_list_status")
    val myListStatus: MALListAnimeItemStatus?,
)

@Serializable
data class MALListAnimeItemStatus(
    @SerialName("is_rewatching")
    val isRewatching: Boolean? = null,
    val status: String,
    @SerialName("num_episodes_watched")
    val numEpisodesWatched: Double? = null,
    val score: Int? = null,
    @SerialName("start_date")
    val startDate: String?,
    @SerialName("finish_date")
    val finishDate: String?,
)

@Serializable
data class MALListMangaItem(
    @SerialName("num_chapters")
    val numChapters: Long? = null,
    @SerialName("my_list_status")
    val myListStatus: MALListMangaItemStatus?,
)

@Serializable
data class MALListMangaItemStatus(
    @SerialName("is_rereading")
    val isRereading: Boolean? = null,
    val status: String,
    @SerialName("num_chapters_read")
    val numChaptersRead: Double? = null,
    val score: Int? = null,
    @SerialName("start_date")
    val startDate: String?,
    @SerialName("finish_date")
    val finishDate: String?,
)
