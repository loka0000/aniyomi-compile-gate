package eu.kanade.tachiyomi.ui.player.cast

import org.json.JSONObject
import tachiyomi.core.common.preference.PreferenceStore

/**
 * What the last cast was, so a phone that lost the app can say what it lost.
 *
 * The cast itself lives in the process and cannot survive it: the stream the television plays comes
 * from this phone, so a process the system takes ends the cast with it. What can survive is the
 * record of it - the series, the episode and where it reached - and a card that says the cast
 * stopped and offers to carry on from there instead of leaving him with an app that starts fresh.
 */
class CastRecord(
    private val preferenceStore: PreferenceStore,
) {
    /** One cast, as much as a card needs to name it and to carry on from it. */
    data class Last(
        val animeId: Long,
        val episodeId: Long,
        val animeTitle: String,
        val episodeName: String,
        val position: Long,
        val at: Long,
    )

    fun last(): Last? = runCatching {
        val raw = preferenceStore.getString(KEY, "").get()
        if (raw.isBlank()) return null
        val json = JSONObject(raw)
        val animeId = json.optLong("animeId")
        val episodeId = json.optLong("episodeId")
        if (animeId <= 0L || episodeId <= 0L) return null
        Last(
            animeId = animeId,
            episodeId = episodeId,
            animeTitle = json.optString("animeTitle"),
            episodeName = json.optString("episodeName"),
            position = json.optLong("position"),
            at = json.optLong("at"),
        )
    }.getOrNull()

    fun save(last: Last) {
        val json = JSONObject()
            .put("animeId", last.animeId)
            .put("episodeId", last.episodeId)
            .put("animeTitle", last.animeTitle)
            .put("episodeName", last.episodeName)
            .put("position", last.position)
            .put("at", last.at)
        preferenceStore.getString(KEY, "").set(json.toString())
    }

    fun clear() {
        preferenceStore.getString(KEY, "").set("")
    }

    private companion object {
        const val KEY = "pref_cast_last"
    }
}
