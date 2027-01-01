package eu.kanade.tachiyomi.util
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.data.tmdb.TmdbClient
import eu.kanade.tachiyomi.data.tmdb.TmdbLink
import eu.kanade.tachiyomi.data.track.anilist.Anilist
import eu.kanade.tachiyomi.data.track.myanimelist.MyAnimeList
import eu.kanade.tachiyomi.data.track.simkl.Simkl
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.jsonMime
import eu.kanade.tachiyomi.ui.entries.anime.track.AnimeTrackItem
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.entries.anime.model.Anime
import tachiyomi.domain.tmdb.service.TmdbPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.Calendar

/**
 * The next episode to air: its number, when it airs in epoch seconds, and whether only the date is
 * known. A date-only value is shown as a date and is never counted down as if a time of day had
 * been stated.
 */
data class AiringInfo(
    val episodeNumber: Int,
    val airsAt: Long,
    val dateOnly: Boolean = false,
)

class AniChartApi {
    private val client = OkHttpClient()

    private companion object {
        /** A next episode further out than this is a broken value, not a date. */
        const val FARTHEST_NEXT_EPISODE_SECONDS = 400L * 24L * 60L * 60L
    }

    internal suspend fun loadAiringTime(
        anime: Anime,
        trackItems: List<AnimeTrackItem>,
        manualFetch: Boolean,
    ): AiringInfo {
        // A stored moment years away is a broken value, not a next episode: his page counted to
        // 7 February 2106 from a stored 4294967296 seconds. It is dropped here, so every surface falls
        // back to the day the catalogue states instead of counting to it.
        val stored = AiringInfo(anime.nextEpisodeToAir, anime.nextEpisodeAiringAt)
            .takeIf { it.isPlausible() } ?: AiringInfo(1, 0L)
        if (anime.status == SAnime.COMPLETED.toLong() && !manualFetch) return stored

        return withIOContext {
            val matchingTrackItem = trackItems.firstOrNull {
                (it.tracker is Anilist && it.track != null) ||
                    (it.tracker is MyAnimeList && it.track != null) ||
                    (it.tracker is Simkl && it.track != null)
            }
            if (matchingTrackItem != null) {
                val track = matchingTrackItem.track!!
                val airing = when (matchingTrackItem.tracker) {
                    is Anilist -> getAnilistAiringEpisodeData(track.remoteId)
                    is MyAnimeList -> getAnilistAiringEpisodeData(getAlIdFromMal(track.remoteId))
                    is Simkl -> getSimklAiringEpisodeData(track.remoteId)
                    else -> Pair(1, 0L)
                }
                if (airing.second > 0L) return@withIOContext AiringInfo(airing.first, airing.second)
            }

            // No AniList, MAL or Simkl entry answered, so the old code returned nothing and the
            // countdown row vanished. Keep the next airing this device already holds while it is
            // still ahead, then ask the TMDB title he linked: the row stays whatever is linked.
            if (stored.airsAt > System.currentTimeMillis() / 1000L) return@withIOContext stored
            return@withIOContext tmdbAiring(anime) ?: AiringInfo(1, 0L)
        }
    }

    /**
     * The next episode the linked TMDB title has an air date for. TMDB states the date and not the
     * time of day, so the result is marked date only: the row prints the date instead of counting
     * down to a time nobody gave.
     */
    private suspend fun tmdbAiring(anime: Anime): AiringInfo? {
        val choice = TmdbLink.get(anime.id) ?: return null
        val preferences = Injekt.get<TmdbPreferences>()
        if (!preferences.enabled().get()) return null
        val key = TmdbClient.key(preferences.apiKey().get())
        if (key.isBlank()) return null
        val title = TmdbClient.details(key, choice.kind, choice.id) ?: return null
        val number = title.nextEpisodeNumber ?: return null
        val date = title.nextEpisodeAirDate?.let {
            try {
                LocalDate.parse(it)
            } catch (e: Exception) {
                null
            }
        } ?: return null
        // The end of that day, so the row stays up through the day it airs.
        val airsAt = date.atTime(LocalTime.of(23, 59, 59))
            .atZone(ZoneId.systemDefault())
            .toEpochSecond()
        return AiringInfo(number, airsAt, dateOnly = true)
    }

    /** Whether a stored moment can be a next episode at all, or is a value that wrapped. */
    private fun AiringInfo.isPlausible(): Boolean {
        if (airsAt <= 0L) return false
        val nowSeconds = System.currentTimeMillis() / 1000L
        return airsAt - nowSeconds <= FARTHEST_NEXT_EPISODE_SECONDS
    }

    private suspend fun getAlIdFromMal(idMal: Long): Long {
        return withIOContext {
            val query = """
                query {
                    Media(idMal:$idMal,type: ANIME) {
                        id
                    }
                }
            """.trimMargin()

            val response = try {
                client.newCall(
                    POST(
                        "https://graphql.anilist.co",
                        body = buildJsonObject { put("query", query) }.toString()
                            .toRequestBody(jsonMime),
                    ),
                ).execute()
            } catch (e: Exception) {
                return@withIOContext 0L
            }
            return@withIOContext response.body.string().substringAfter("id\":")
                .substringBefore("}")
                .toLongOrNull() ?: 0L
        }
    }

    private suspend fun getAnilistAiringEpisodeData(id: Long): Pair<Int, Long> {
        return withIOContext {
            val query = """
                query {
                    Media(id:$id) {
                        nextAiringEpisode {
                            episode
                            airingAt
                        }
                    }
                }
            """.trimMargin()
            val response = try {
                client.newCall(
                    POST(
                        "https://graphql.anilist.co",
                        body = buildJsonObject { put("query", query) }.toString()
                            .toRequestBody(jsonMime),
                    ),
                ).execute()
            } catch (e: Exception) {
                return@withIOContext Pair(1, 0L)
            }
            val data = response.body.string()
            val episodeNumber = data.substringAfter("episode\":").substringBefore(",").toIntOrNull() ?: 1
            val airingAt = data.substringAfter("airingAt\":").substringBefore("}").toLongOrNull() ?: 0L

            return@withIOContext Pair(episodeNumber, airingAt)
        }
    }

    private suspend fun getSimklAiringEpisodeData(id: Long): Pair<Int, Long> {
        var episodeNumber = 1
        var airingAt = 0L
        return withIOContext {
            val calendarTypes = listOf("anime", "tv", "movie_release")
            calendarTypes.forEach {
                val response = try {
                    client.newCall(GET("https://data.simkl.in/calendar/$it.json")).execute()
                } catch (e: Exception) {
                    return@withIOContext Pair(1, 0L)
                }

                val body = response.body.string()

                val data = removeAiredSimkl(body)

                val malId = data.substringAfter("\"simkl_id\":$id,", "").substringAfter(
                    "\"mal\":\"",
                ).substringBefore("\"").toLongOrNull() ?: 0L
                if (malId != 0L) {
                    return@withIOContext getAnilistAiringEpisodeData(
                        getAlIdFromMal(malId),
                    )
                }

                val epNum = data.substringAfter("\"simkl_id\":$id,", "").substringBefore("\"}}").substringAfterLast(
                    "\"episode\":",
                )
                episodeNumber = epNum.substringBefore(",").toIntOrNull() ?: episodeNumber

                val date = data.substringBefore("\"simkl_id\":$id,", "").substringAfterLast(
                    "\"date\":\"",
                ).substringBefore("\"")
                airingAt = if (date.isNotBlank()) toUnixTimestamp(date) else airingAt

                if (airingAt != 0L) return@withIOContext Pair(episodeNumber, airingAt)
            }
            return@withIOContext Pair(episodeNumber, airingAt)
        }
    }

    private fun removeAiredSimkl(body: String): String {
        val currentTimeInMillis = Calendar.getInstance().timeInMillis
        // Character offsets, not chunk indexes: the old code took the position of the chunk among
        // the split parts and used it as an index into the whole body, so nothing was ever trimmed
        // and an already-aired episode could be reported as the next one.
        val marker = "\"date\":\""
        var from = 0
        while (true) {
            val at = body.indexOf(marker, from)
            if (at < 0) return ""
            val date = body.substring(at + marker.length).substringBefore("\"")
            // A date with no offset is not a parse failure worth a crash: it is an entry this
            // cannot place, and it is skipped.
            val time = runCatching { if (date.isNotBlank()) toUnixTimestamp(date) else 0L }.getOrDefault(0L)
            if (time * 1000 > currentTimeInMillis) return body.substring(at)
            from = at + marker.length
        }
    }

    private fun toUnixTimestamp(dateFormat: String): Long {
        val offsetDateTime = OffsetDateTime.parse(dateFormat)
        val instant = offsetDateTime.toInstant()
        return instant.epochSecond
    }
}
