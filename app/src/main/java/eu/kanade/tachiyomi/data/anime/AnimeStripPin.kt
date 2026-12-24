package eu.kanade.tachiyomi.data.anime

import tachiyomi.core.common.preference.PreferenceStore

/**
 * How the golden strip of one series was left after a long press: open, shut, or not pinned at all.
 *
 * The pin belongs to the series, not to the app. He pins the series he is following, and every other
 * series keeps opening the way it always does; a global pin would have carried one series' choice
 * onto all of them. A series with no pin keeps the default, which is the strip folded, and that fold
 * is never remembered past the screen it was opened on.
 */
class AnimeStripPin(
    private val preferenceStore: PreferenceStore,
) {
    enum class Pin { OPEN, CLOSED }

    /** What the last long press on this series left behind, or null when it was never pinned. */
    fun pin(animeId: Long): Pin? = read(preferenceStore.getString(key(animeId), "").get())

    /** Pin the strip of [animeId] in the state it is in now. */
    fun save(animeId: Long, pin: Pin) {
        preferenceStore.getString(key(animeId), "").set(if (pin == Pin.OPEN) OPEN else CLOSED)
    }

    /** Let the strip of [animeId] go back to the default: folded, and folded again next time. */
    fun clear(animeId: Long) {
        preferenceStore.getString(key(animeId), "").set("")
    }

    private fun read(raw: String): Pin? = when (raw) {
        OPEN -> Pin.OPEN
        CLOSED -> Pin.CLOSED
        else -> null
    }

    private fun key(animeId: Long) = "pref_anime_strip_pin_$animeId"

    private companion object {
        const val OPEN = "open"
        const val CLOSED = "closed"
    }
}
