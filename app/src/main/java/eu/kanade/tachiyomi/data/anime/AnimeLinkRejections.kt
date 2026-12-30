package eu.kanade.tachiyomi.data.anime

import tachiyomi.core.common.preference.PreferenceStore

/**
 * The links he told the app are wrong.
 *
 * «اربط الكل» links a whole series across every service in one press, and a press that links a
 * season to the wrong entry is not something he should have to undo by hand every time he presses
 * it again. A link he removed is written down here - the series, the service and the entry that
 * service gave - and the press skips it from then on, across restarts, until he clears it.
 *
 * Keyed by the remote entry and not by the title: the same service can return two entries with one
 * name, and the one he rejected is the one that must not come back, not every entry with that name.
 */
class AnimeLinkRejections(
    private val preferenceStore: PreferenceStore,
) {
    /** One rejected link: the series it was rejected on, the service, and the entry. */
    data class Key(
        val animeId: Long,
        val serviceId: Long,
        val remoteId: Long,
    )

    /** The links rejected for one series. */
    fun rejectedFor(animeId: Long): Set<Key> = all().filterTo(mutableSetOf()) { it.animeId == animeId }

    /** Whether this exact link was rejected. */
    fun isRejected(animeId: Long, serviceId: Long, remoteId: Long): Boolean =
        Key(animeId, serviceId, remoteId) in rejectedFor(animeId)

    /** Writes one rejected link down. Rejecting the same link twice keeps one entry. */
    fun reject(key: Key) {
        val entries = all().toMutableList()
        if (key in entries) return
        entries.add(key)
        // The oldest go first: a link he rejected long ago and never met again is not worth the
        // read on every press, and the store is read in full each time.
        store(entries.takeLast(MAX_REJECTIONS))
    }

    /** Forgets every rejected link of one series, for the line that clears them. */
    fun forget(animeId: Long) {
        store(all().filterNot { it.animeId == animeId })
    }

    /** Every rejected link, oldest first. */
    fun all(): List<Key> = parse(preferenceStore.getString(KEY, "").get())

    /** How many links are rejected for one series, for the line that says so. */
    fun countFor(animeId: Long): Int = all().count { it.animeId == animeId }

    private fun store(entries: List<Key>) {
        preferenceStore.getString(KEY, "").set(entries.joinToString(SEPARATOR) { encode(it) })
    }

    private fun encode(key: Key): String = "${key.animeId}$FIELD${key.serviceId}$FIELD${key.remoteId}"

    private fun parse(raw: String): List<Key> {
        if (raw.isBlank()) return emptyList()
        return raw.split(SEPARATOR).mapNotNull { entry ->
            val parts = entry.split(FIELD)
            if (parts.size != 3) return@mapNotNull null
            val animeId = parts[0].toLongOrNull() ?: return@mapNotNull null
            val serviceId = parts[1].toLongOrNull() ?: return@mapNotNull null
            val remoteId = parts[2].toLongOrNull() ?: return@mapNotNull null
            Key(animeId, serviceId, remoteId)
        }
    }

    private companion object {
        const val KEY = "pref_anime_link_rejections"
        const val SEPARATOR = ","
        const val FIELD = "|"

        /** The most rejected links kept: the store is read whole on every «اربط الكل». */
        const val MAX_REJECTIONS = 500
    }
}
