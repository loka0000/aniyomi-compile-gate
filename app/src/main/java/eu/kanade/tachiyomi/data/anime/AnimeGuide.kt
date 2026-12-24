package eu.kanade.tachiyomi.data.anime

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import tachiyomi.core.common.preference.PreferenceStore

/**
 * The seasons, parts, films and specials he picked in «دليل المسلسلات», kept per series.
 *
 * A pick belongs to one series and nothing else: two series never share a list, and a series he
 * never opened the guide on has none. What is stored is the line itself, so the strip can draw it
 * before any tracker answers and keeps drawing it when one of them is down.
 */
class AnimeGuide(
    private val preferenceStore: PreferenceStore,
) {
    /** One line he picked: what the tracker said about it, and where it came from. */
    data class Pick(
        val source: String,
        val remoteId: Long,
        val season: Int,
        val part: Int,
        val title: String,
        val episodes: Int?,
        /** What it is: a season, a part, a film, an OVA or a special. */
        val kind: String,
        val state: String,
        val startDate: String?,
        val aired: Int?,
        val nextAirDate: String?,
        /** The moment that day lands, when the catalogue stated one; kept so a pick counts like its part. */
        val nextAirMillis: Long? = null,
        /**
         * Whether this is the line of the entry he ticked, or one of the chain around it.
         *
         * The box shows everything the chain holds - a season, its second cour, the one after it - and
         * he has to be able to tell which of them he actually chose, or the line he picked is lost among
         * the ones it brought with it.
         */
        val chosen: Boolean = false,
    ) {
        /**
         * What makes two picks one drawn line.
         *
         * A season and a part are the line, whatever each service calls it: the same season picked
         * from two catalogues is one fact, and drawing it twice is the duplicate he rejected. A
         * one-off - a film, an OVA, a special - has no season of its own to tell it apart from the
         * one beside it, so its own name is what makes it one line.
         *
         * Drawing, saving and removing all read this one key, so a line cannot be drawn once and
         * removed twice, or drawn twice and removed once.
         */
        val lineKey: String
            get() = if (kind != "part" && kind != "series") {
                "one|${title.trim().lowercase()}"
            } else {
                "part|$season|$part"
            }
    }

    /** The lines he picked for [animeId], in the order he confirmed them. */
    fun picks(animeId: Long): List<Pick> = parse(preferenceStore.getString(key(animeId), "").get())

    /**
     * The same lines, as they change.
     *
     * The guide is saved from the tracking sheet and drawn in two places - the sheet itself and the
     * golden strip of the series page - so the lines are read from here by both of them and neither
     * has to be told that the other one changed something.
     */
    fun picksFlow(animeId: Long): Flow<List<Pick>> =
        preferenceStore.getString(key(animeId), "").changes().map(::parse)

    private fun parse(raw: String): List<Pick> = runCatching {
        if (raw.isBlank()) return emptyList()
        val array = JSONArray(raw)
        (0 until array.length()).mapNotNull { index -> array.optJSONObject(index)?.toPick() }
    }.getOrDefault(emptyList())

    /** Keep [picks] for [animeId], replacing whatever was there before. */
    fun save(animeId: Long, picks: List<Pick>) {
        val array = JSONArray()
        picks.forEach { array.put(it.toJson()) }
        preferenceStore.getString(key(animeId), "").set(array.toString())
    }

    /**
     * Takes one drawn line out and leaves every other line as it was.
     *
     * What he picks adds up across openings and across services, so the only way back until now was
     * clearing the whole guide: one wrong tap cost him every line of the series.
     *
     * A line is drawn once even when two services both list it, so removing the line has to take
     * every pick behind it. Removing only the pick the line was drawn from left the other one in
     * place, and the line came straight back under the other service's name. [Pick.lineKey] is the
     * key both the drawing and this removal go by.
     */
    fun remove(animeId: Long, pick: Pick) {
        save(animeId, picks(animeId).filterNot { it.lineKey == pick.lineKey })
    }

    fun clear(animeId: Long) {
        preferenceStore.getString(key(animeId), "").set("")
    }

    private fun key(animeId: Long) = "pref_anime_guide_$animeId"

    private fun Pick.toJson(): JSONObject = JSONObject()
        .put("source", source)
        .put("remoteId", remoteId)
        .put("season", season)
        .put("part", part)
        .put("title", title)
        .put("episodes", episodes ?: JSONObject.NULL)
        .put("kind", kind)
        .put("state", state)
        .put("startDate", startDate ?: JSONObject.NULL)
        .put("aired", aired ?: JSONObject.NULL)
        .put("nextAirDate", nextAirDate ?: JSONObject.NULL)
        .put("nextAirMillis", nextAirMillis ?: JSONObject.NULL)
        .put("chosen", chosen)

    private fun JSONObject.toPick(): Pick? {
        val source = optString("source")
        val remoteId = optLong("remoteId")
        if (source.isBlank() || remoteId <= 0L) return null
        return Pick(
            source = source,
            remoteId = remoteId,
            season = optInt("season"),
            part = optInt("part"),
            title = optString("title"),
            episodes = if (isNull("episodes")) null else optInt("episodes").takeIf { it > 0 },
            kind = optString("kind"),
            state = optString("state"),
            startDate = optString("startDate").takeIf { it.isNotBlank() },
            aired = if (isNull("aired")) null else optInt("aired"),
            nextAirDate = optString("nextAirDate").takeIf { it.isNotBlank() },
            nextAirMillis = if (isNull("nextAirMillis")) null else optLong("nextAirMillis").takeIf { it > 0L },
            chosen = optBoolean("chosen"),
        )
    }
}
