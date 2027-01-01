package tachiyomi.domain.download.service

import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

class DownloadPreferences(
    private val preferenceStore: PreferenceStore,
) {

    fun downloadOnlyOverWifi() = preferenceStore.getBoolean(
        "pref_download_only_over_wifi_key",
        true,
    )

    /** Waits for the charger before a queued download starts. */
    fun downloadOnlyWhileCharging() = preferenceStore.getBoolean("pref_download_only_charging", false)

    /** Waits for the night window before a queued download starts. */
    fun downloadOnlyAtNight() = preferenceStore.getBoolean("pref_download_only_at_night", false)

    /** The first minute of the night window, counted from midnight (22:00 by default). */
    fun downloadNightStart() = preferenceStore.getInt("pref_download_night_start", 22 * 60)
        .also { nightMinutes(it) }

    /** The last minute of the night window, counted from midnight (06:00 by default). */
    fun downloadNightEnd() = preferenceStore.getInt("pref_download_night_end", 6 * 60)
        .also { nightMinutes(it) }

    /**
     * A night end stored as the hour itself, read and written back as minutes.
     *
     * An earlier build offered 0 to 23 and stored the hour, while the rows are keyed by minutes now:
     * a stored 22 is not one of the keys, so the row showed "null", and "only at night" read the
     * window as starting twenty-two minutes past midnight - which is the whole day minus a slice. The
     * rows only ever offer whole hours, so a value below a day cannot be a minute the user chose.
     */
    private fun nightMinutes(preference: Preference<Int>): Int {
        val value = preference.get()
        if (value !in 1..23) return value
        val minutes = value * 60
        preference.set(minutes)
        return minutes
    }

    fun useExternalDownloader() = preferenceStore.getBoolean("use_external_downloader", false)

    /**
     * How many connections a video download may open at once, from 1 to 20.
     *
     * The default of 12 is CloudStream's automatic value.
     */
    fun downloadConnections() = preferenceStore.getInt("pref_download_connections", 12)

    /** How many episodes are downloaded at the same time, from 1 to 10. */
    fun downloadSlots(): Preference<Int> {
        val slots = preferenceStore.getInt("pref_download_slots", 3)
        // The count used to live under "download_slots" with a default of one, and the key changed
        // without a migration: a number he had set was silently dropped and every install came back
        // at three. It is carried over the first time this is asked for, once.
        if (!slots.isSet()) {
            val old = preferenceStore.getInt(OLD_DOWNLOAD_SLOTS_KEY, 1)
            if (old.isSet()) {
                slots.set(old.get())
                old.delete()
            }
        }
        return slots
    }

    fun externalDownloaderSelection() = preferenceStore.getString(
        "external_downloader_selection",
        "",
    )

    fun saveChaptersAsCBZ() = preferenceStore.getBoolean("save_chapter_as_cbz", true)

    fun splitTallImages() = preferenceStore.getBoolean("split_tall_images", true)

    fun autoDownloadWhileReading() = preferenceStore.getInt("auto_download_while_reading", 0)
    fun autoDownloadWhileWatching() = preferenceStore.getInt("auto_download_while_watching", 0)

    fun removeAfterReadSlots() = preferenceStore.getInt("remove_after_read_slots", -1)

    fun removeAfterMarkedAsRead() = preferenceStore.getBoolean(
        "pref_remove_after_marked_as_read_key",
        true,
    )

    fun removeBookmarkedChapters() = preferenceStore.getBoolean("pref_remove_bookmarked", false)

    /**
     * Whether deleting downloaded files asks first.
     *
     * It guards the deletions he starts by hand - the series page and the library. The paths that
     * delete as he watches never consult it: the player's own deletion, and a notification's «mark as
     * seen», which deletes the file whatever this says because a notification has nowhere to ask.
     * The automatic deletion after watching does not consult it either: that one is queued and
     * carried out with nothing to answer. It does not change what [removeAfterMarkedAsRead] means.
     */
    fun confirmBeforeDeleteDownloads() = preferenceStore.getBoolean(
        "pref_confirm_before_delete_downloads",
        true,
    )

    fun downloadFillermarkedItems() = preferenceStore.getBoolean("pref_download_fillermarked", false)

    fun removeExcludeCategories() = preferenceStore.getStringSet(
        REMOVE_EXCLUDE_MANGA_CATEGORIES_PREF_KEY,
        emptySet(),
    )
    fun removeExcludeAnimeCategories() = preferenceStore.getStringSet(
        REMOVE_EXCLUDE_ANIME_CATEGORIES_PREF_KEY,
        emptySet(),
    )

    fun downloadNewChapters() = preferenceStore.getBoolean("download_new", false)
    fun downloadNewEpisodes() = preferenceStore.getBoolean("download_new_episode", false)

    fun downloadNewChapterCategories() = preferenceStore.getStringSet(
        DOWNLOAD_NEW_MANGA_CATEGORIES_PREF_KEY,
        emptySet(),
    )
    fun downloadNewEpisodeCategories() = preferenceStore.getStringSet(
        DOWNLOAD_NEW_ANIME_CATEGORIES_PREF_KEY,
        emptySet(),
    )

    fun downloadNewChapterCategoriesExclude() = preferenceStore.getStringSet(
        DOWNLOAD_NEW_MANGA_CATEGORIES_EXCLUDE_PREF_KEY,
        emptySet(),
    )
    fun downloadNewEpisodeCategoriesExclude() = preferenceStore.getStringSet(
        DOWNLOAD_NEW_ANIME_CATEGORIES_EXCLUDE_PREF_KEY,
        emptySet(),
    )

    fun downloadSpeedLimit() = preferenceStore.getInt("download_speed_limit", 0)

    fun downloadNewUnreadChaptersOnly() = preferenceStore.getBoolean("download_new_unread_chapters_only", false)
    fun downloadNewUnseenEpisodesOnly() = preferenceStore.getBoolean("download_new_unread_episodes_only", false)

    companion object {
        /** Where the number of downloads used to be stored, before the key was renamed. */
        private const val OLD_DOWNLOAD_SLOTS_KEY = "download_slots"

        private const val REMOVE_EXCLUDE_MANGA_CATEGORIES_PREF_KEY = "remove_exclude_categories"
        private const val REMOVE_EXCLUDE_ANIME_CATEGORIES_PREF_KEY = "remove_exclude_anime_categories"
        private const val DOWNLOAD_NEW_MANGA_CATEGORIES_PREF_KEY = "download_new_categories"
        private const val DOWNLOAD_NEW_ANIME_CATEGORIES_PREF_KEY = "download_new_anime_categories"
        private const val DOWNLOAD_NEW_MANGA_CATEGORIES_EXCLUDE_PREF_KEY = "download_new_categories_exclude"
        private const val DOWNLOAD_NEW_ANIME_CATEGORIES_EXCLUDE_PREF_KEY = "download_new_anime_categories_exclude"

        val categoryPreferenceKeys = setOf(
            REMOVE_EXCLUDE_MANGA_CATEGORIES_PREF_KEY,
            REMOVE_EXCLUDE_ANIME_CATEGORIES_PREF_KEY,
            DOWNLOAD_NEW_MANGA_CATEGORIES_PREF_KEY,
            DOWNLOAD_NEW_ANIME_CATEGORIES_PREF_KEY,
            DOWNLOAD_NEW_MANGA_CATEGORIES_EXCLUDE_PREF_KEY,
            DOWNLOAD_NEW_ANIME_CATEGORIES_EXCLUDE_PREF_KEY,
        )
    }
}
