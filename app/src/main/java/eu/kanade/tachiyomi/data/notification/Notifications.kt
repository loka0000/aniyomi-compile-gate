package eu.kanade.tachiyomi.data.notification

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.NotificationManagerCompat.IMPORTANCE_DEFAULT
import androidx.core.app.NotificationManagerCompat.IMPORTANCE_HIGH
import androidx.core.app.NotificationManagerCompat.IMPORTANCE_LOW
import eu.kanade.tachiyomi.util.system.buildNotificationChannel
import eu.kanade.tachiyomi.util.system.buildNotificationChannelGroup
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR

/**
 * Class to manage the basic information of all the notifications used in the app.
 */
object Notifications {

    /**
     * Common notification channel and ids used anywhere.
     */
    const val CHANNEL_COMMON = "common_channel"
    const val ID_DOWNLOAD_IMAGE = 2

    /**
     * Notification channel and ids used by the library updater.
     */
    private const val GROUP_LIBRARY = "group_library"
    const val CHANNEL_LIBRARY_PROGRESS = "library_progress_channel"
    const val ID_LIBRARY_PROGRESS = -101
    const val ID_LIBRARY_SIZE_WARNING = -103
    const val CHANNEL_LIBRARY_ERROR = "library_errors_channel"
    const val ID_LIBRARY_ERROR = -102

    /**
     * Notification channel and ids used by the downloader.
     */
    private const val GROUP_DOWNLOADER = "group_downloader"
    const val CHANNEL_DOWNLOADER_PROGRESS = "downloader_progress_channel"
    const val ID_DOWNLOAD_CHAPTER_PROGRESS = -201
    const val ID_DOWNLOAD_EPISODE_PROGRESS = -203
    const val CHANNEL_DOWNLOADER_ERROR = "downloader_error_channel"
    const val ID_DOWNLOAD_CHAPTER_ERROR = -202
    const val ID_DOWNLOAD_EPISODE_ERROR = -204

    /**
     * Notification ids used by a download from a link. It runs in its own service and is not one of
     * the downloader's own rows, so it keeps three ids of its own: the card while it runs, the one
     * that takes its place when the file is saved, and the error when it is not.
     */
    const val ID_SOCIAL_DOWNLOAD_PROGRESS = -205
    const val ID_SOCIAL_DOWNLOAD_COMPLETE = -206
    const val ID_SOCIAL_DOWNLOAD_ERROR = -207

    /**
     * The first of the per-download cards of the social downloader.
     *
     * Each link gets its own id from here down, because one id for all of them meant two downloads
     * fought over one card and whichever finished first cancelled the other's.
     */
    const val ID_SOCIAL_DOWNLOAD_PROGRESS_FIRST = -208

    /**
     * How many cards the social downloader hands out before it starts again at the first.
     *
     * The band is bounded so it cannot run into the next family's ids, whatever he shares: with no
     * floor the ninety-third link landed on the new-episodes card.
     */
    const val ID_SOCIAL_DOWNLOAD_PROGRESS_SLOTS = 16

    /**
     * The first of the per-episode error cards of the downloader.
     *
     * Every failure was drawn on one id, so five failures left a single card naming the last of
     * them. Each failure gets a card of its own from here down, in a band of its own: -209 was the
     * social downloader's second card, so a failure took a running social download's card away.
     */
    const val ID_DOWNLOAD_EPISODE_ERROR_FIRST = -240

    /**
     * The first of the per-chapter error cards of the manga downloader.
     *
     * The same fault the anime side had: one id for every failure, so each failed chapter replaced
     * the card before it and five failures left one card naming the last. Its own band, away from the
     * episode cards and from the social downloader's.
     */
    const val ID_DOWNLOAD_CHAPTER_ERROR_FIRST = -260

    /**
     * Notification channel and ids used by the library updater.
     */
    const val CHANNEL_NEW_CHAPTERS_EPISODES = "new_chapters_episodes_channel"
    const val ID_NEW_CHAPTERS = -301
    const val ID_NEW_EPISODES = -1301

    /** The bell on آخر التحديثات: one card when a series he rung for has a new episode out. */
    const val ID_UPCOMING_RELEASED = -1302

    /**
     * The card one series' bell makes: one id per series, so two bells in one update never replace
     * each other. Shared, because the places that clear the card have to name the same id the bell
     * wrote - marking the episode watched, opening the series page, and opening the episode in the
     * player all clear it, and it used to sit in the shade until he swiped it away.
     */
    fun upcomingReleasedId(animeId: Long): Int = (ID_UPCOMING_RELEASED.toLong() - animeId).toInt()
    const val GROUP_NEW_CHAPTERS = "eu.kanade.tachiyomi.NEW_CHAPTERS"
    const val GROUP_NEW_EPISODES = "eu.kanade.tachiyomi.NEW_EPISODES"

    /**
     * Notification channel and ids used by the backup/restore system.
     */
    private const val GROUP_BACKUP_RESTORE = "group_backup_restore"
    const val CHANNEL_BACKUP_RESTORE_PROGRESS = "backup_restore_progress_channel"
    const val ID_BACKUP_PROGRESS = -501
    const val ID_RESTORE_PROGRESS = -503
    const val CHANNEL_BACKUP_RESTORE_COMPLETE = "backup_restore_complete_channel_v2"
    const val ID_BACKUP_COMPLETE = -502
    const val ID_RESTORE_COMPLETE = -504

    /**
     * Notification channel used for Incognito Mode
     */
    const val CHANNEL_INCOGNITO_MODE = "incognito_mode_channel"
    const val ID_INCOGNITO_MODE = -701

    /**
     * Notification channel and id used by the cast. The id has to stay unique among every
     * notification the app posts: two notifications sharing one id replace each other, and the
     * cast one is the card of a foreground service, so it must not be anyone else's.
     */
    const val CHANNEL_CAST = "cast_channel"
    const val ID_CAST = -802

    /**
     * Notification channel and ids used for torrent server
     */
    const val CHANNEL_TORRENT_SERVER = "torrent_server_channel"
    const val ID_TORRENT_SERVER = -801

    /**
     * Notification channel and ids used for http server
     */
    const val CHANNEL_HTTP_SERVER = "http_server_channel"
    const val ID_HTTP_SERVER = -901

    /**
     * Notification channel and ids used for app and extension updates.
     */
    private const val GROUP_APK_UPDATES = "group_apk_updates"
    const val CHANNEL_APP_UPDATE = "app_apk_update_channel"
    const val ID_APP_UPDATER = 1
    const val ID_APP_UPDATE_PROMPT = 2
    const val ID_APP_UPDATE_ERROR = 3
    const val CHANNEL_EXTENSIONS_UPDATE = "ext_apk_update_channel"
    const val ID_UPDATES_TO_EXTS = -401
    const val ID_EXTENSION_INSTALLER = -402

    private val deprecatedChannels = listOf(
        "downloader_channel",
        "downloader_complete_channel",
        "backup_restore_complete_channel",
        "library_channel",
        "library_progress_channel",
        "updates_ext_channel",
        "downloader_cache_renewal",
        "crash_logs_channel",
        "library_skipped_channel",
    )

    /**
     * Creates the notification channels introduced in Android Oreo.
     * This won't do anything on Android versions that don't support notification channels.
     *
     * @param context The application context.
     */
    fun createChannels(context: Context) {
        val notificationManager = NotificationManagerCompat.from(context)

        // Delete old notification channels
        deprecatedChannels.forEach(notificationManager::deleteNotificationChannel)

        notificationManager.createNotificationChannelGroupsCompat(
            listOf(
                buildNotificationChannelGroup(GROUP_BACKUP_RESTORE) {
                    setName(context.stringResource(MR.strings.label_backup))
                },
                buildNotificationChannelGroup(GROUP_DOWNLOADER) {
                    setName(context.stringResource(MR.strings.download_notifier_downloader_title))
                },
                buildNotificationChannelGroup(GROUP_LIBRARY) {
                    setName(context.stringResource(MR.strings.label_library))
                },
                buildNotificationChannelGroup(GROUP_APK_UPDATES) {
                    setName(context.stringResource(MR.strings.label_recent_updates))
                },
            ),
        )

        notificationManager.createNotificationChannelsCompat(
            listOf(
                buildNotificationChannel(CHANNEL_COMMON, IMPORTANCE_LOW) {
                    setName(context.stringResource(MR.strings.channel_common))
                },
                buildNotificationChannel(CHANNEL_LIBRARY_PROGRESS, IMPORTANCE_LOW) {
                    setName(context.stringResource(MR.strings.channel_progress))
                    setGroup(GROUP_LIBRARY)
                    setShowBadge(false)
                },
                buildNotificationChannel(CHANNEL_LIBRARY_ERROR, IMPORTANCE_LOW) {
                    setName(context.stringResource(MR.strings.channel_errors))
                    setGroup(GROUP_LIBRARY)
                    setShowBadge(false)
                },
                buildNotificationChannel(CHANNEL_NEW_CHAPTERS_EPISODES, IMPORTANCE_DEFAULT) {
                    setName(context.stringResource(AYMR.strings.channel_new_chapters_episodes))
                },
                buildNotificationChannel(CHANNEL_DOWNLOADER_PROGRESS, IMPORTANCE_LOW) {
                    setName(context.stringResource(MR.strings.channel_progress))
                    setGroup(GROUP_DOWNLOADER)
                    setShowBadge(false)
                },
                buildNotificationChannel(CHANNEL_DOWNLOADER_ERROR, IMPORTANCE_LOW) {
                    setName(context.stringResource(MR.strings.channel_errors))
                    setGroup(GROUP_DOWNLOADER)
                    setShowBadge(false)
                },
                buildNotificationChannel(CHANNEL_BACKUP_RESTORE_PROGRESS, IMPORTANCE_LOW) {
                    setName(context.stringResource(MR.strings.channel_progress))
                    setGroup(GROUP_BACKUP_RESTORE)
                    setShowBadge(false)
                },
                buildNotificationChannel(CHANNEL_BACKUP_RESTORE_COMPLETE, IMPORTANCE_HIGH) {
                    setName(context.stringResource(MR.strings.channel_complete))
                    setGroup(GROUP_BACKUP_RESTORE)
                    setShowBadge(false)
                    setSound(null, null)
                },
                buildNotificationChannel(CHANNEL_INCOGNITO_MODE, IMPORTANCE_LOW) {
                    setName(context.stringResource(MR.strings.pref_incognito_mode))
                },
                buildNotificationChannel(CHANNEL_TORRENT_SERVER, IMPORTANCE_LOW) {
                    setName(context.stringResource(AYMR.strings.pref_category_torrentserver))
                    setShowBadge(false)
                },
                buildNotificationChannel(CHANNEL_HTTP_SERVER, IMPORTANCE_LOW) {
                    setName(context.stringResource(AYMR.strings.pref_http_server_name))
                    setShowBadge(false)
                },
                buildNotificationChannel(CHANNEL_CAST, IMPORTANCE_LOW) {
                    setName(context.stringResource(AYMR.strings.cast_notification_channel))
                    setShowBadge(false)
                },
                buildNotificationChannel(CHANNEL_APP_UPDATE, IMPORTANCE_DEFAULT) {
                    setGroup(GROUP_APK_UPDATES)
                    setName(context.stringResource(MR.strings.channel_app_updates))
                },
                buildNotificationChannel(CHANNEL_EXTENSIONS_UPDATE, IMPORTANCE_DEFAULT) {
                    setGroup(GROUP_APK_UPDATES)
                    setName(context.stringResource(MR.strings.channel_ext_updates))
                },
            ),
        )
    }
}
