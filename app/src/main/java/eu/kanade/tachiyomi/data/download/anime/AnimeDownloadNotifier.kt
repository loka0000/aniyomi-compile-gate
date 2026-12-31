package eu.kanade.tachiyomi.data.download.anime

import android.app.PendingIntent
import android.content.Context
import android.graphics.BitmapFactory
import androidx.core.app.NotificationCompat
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload
import eu.kanade.tachiyomi.data.notification.NotificationHandler
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.lang.chop
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notificationManager
import eu.kanade.tachiyomi.util.system.notify
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.injectLazy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.regex.Pattern

/**
 * DownloadNotifier is used to show notifications when downloading one or multiple chapters.
 *
 * @param context context of application
 */
internal class AnimeDownloadNotifier(private val context: Context) {

    private val preferences: SecurityPreferences by injectLazy()

    private val progressNotificationBuilder by lazy {
        context.notificationBuilder(Notifications.CHANNEL_DOWNLOADER_PROGRESS) {
            setLargeIcon(BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher))
            setAutoCancel(false)
            setOnlyAlertOnce(true)
        }
    }

    /**
     * A fresh builder for one error or warning notification.
     *
     * The two used to share one builder, so an error inherited whatever the warning before it had
     * set: its big-text style, its timeout, and the auto-cancel flag it never set itself.
     */
    private fun errorBuilder(): NotificationCompat.Builder =
        context.notificationBuilder(Notifications.CHANNEL_DOWNLOADER_ERROR) {
            setAutoCancel(true)
        }

    /**
     * Status of download. Used for correct notification icon.
     */
    private var isDownloading = false

    /**
     * The card each failure is drawn on.
     *
     * One id for all of them meant every failed episode replaced the card before it, so five
     * failures left one card naming the last. The slots are a small ring: past it the oldest card's
     * place is taken by the newest failure, so a broken source cannot fill the shade.
     */
    private val errorCardIds = ConcurrentHashMap<String, Int>()
    private val nextErrorCard = AtomicInteger(0)

    private fun errorCardIdFor(key: String): Int = errorCardIds.getOrPut(key) {
        Notifications.ID_DOWNLOAD_EPISODE_ERROR_FIRST - (nextErrorCard.getAndIncrement() % ERROR_CARD_SLOTS)
    }

    /**
     * Shows a notification from this builder.
     *
     * @param id the id of the notification.
     */
    private fun NotificationCompat.Builder.show(id: Int) {
        context.notify(id, build())
    }

    /**
     * Dismiss the downloader's notification. Downloader error notifications use a different id, so
     * those can only be dismissed by the user.
     */
    fun dismissProgress() {
        context.notificationManager.cancel(Notifications.ID_DOWNLOAD_EPISODE_PROGRESS)
    }

    /**
     * Called when download progress changes.
     *
     * @param download download object containing download information.
     */
    fun onProgressChange(download: AnimeDownload) {
        with(progressNotificationBuilder) {
            if (!isDownloading) {
                setSmallIcon(android.R.drawable.stat_sys_download)
                // Open download manager when clicked
                setContentIntent(
                    NotificationHandler.openAnimeDownloadManagerPendingActivity(context),
                )
                isDownloading = true
            }
            // Both actions are rebuilt for this card on every change. They used to be added once,
            // inside the block above, with the first series of the run - so «show anime» on a card
            // for a second series opened the first one.
            clearActions()
            addAction(
                R.drawable.ic_pause_24dp,
                // It pauses, and the next notification offers to resume: the word said stop, one
                // tap away from «إلغاء الكل», which is what actually stops everything.
                context.stringResource(MR.strings.action_pause),
                NotificationReceiver.pauseAnimeDownloadsPendingBroadcast(context),
            )
            addAction(
                R.drawable.ic_book_24dp,
                context.stringResource(AYMR.strings.action_show_anime),
                NotificationReceiver.openAnimeEntryPendingActivity(context, download.anime.id),
            )

            // A transfer that is sitting out a delay is still downloading: it says so instead of
            // looking stuck at a percentage that is not moving.
            val downloadingProgressText = when {
                download.waiting -> context.stringResource(AYMR.strings.episode_download_waiting)
                // A server that declares no length leaves the percentage at -1, which read as
                // "-1%" on the lock screen and on the row for the whole transfer.
                download.progress < 0 ->
                    context.stringResource(MR.strings.update_check_notification_download_in_progress)
                download.progress == 0 ->
                    context.stringResource(MR.strings.update_check_notification_download_in_progress)
                else -> context.stringResource(AYMR.strings.episode_downloading_progress, download.progress)
            }

            // The same figures the episode list and the download queue show: how much of how much,
            // how fast, and how long is left.
            val transferText = DownloadStatsFormatter.format(context, download.stats)
            val progressWithTransfer = if (transferText != null) {
                "$downloadingProgressText · $transferText"
            } else {
                downloadingProgressText
            }

            if (preferences.hideNotificationContent().get()) {
                setContentTitle(downloadingProgressText)
                setContentText(null)
            } else {
                val title = download.anime.title.chop(15)
                val quotedTitle = Pattern.quote(title)
                val episode = download.episode.name.replaceFirst(
                    "$quotedTitle[\\s]*[-]*[\\s]*".toRegex(RegexOption.IGNORE_CASE),
                    "",
                )
                setContentTitle("$title - $episode".chop(30))
                setContentText(progressWithTransfer)
            }
            if (download.progress <= 0) {
                setProgress(100, download.progress.coerceAtLeast(0), true)
            } else {
                setProgress(100, download.progress, false)
            }
            setOngoing(true)

            show(Notifications.ID_DOWNLOAD_EPISODE_PROGRESS)
        }
    }

    /**
     * Show notification when download is paused.
     */
    fun onPaused() {
        with(progressNotificationBuilder) {
            setContentTitle(context.stringResource(AYMR.strings.download_paused))
            setContentText(context.stringResource(AYMR.strings.download_notifier_download_paused_episodes))
            setSmallIcon(R.drawable.ic_pause_24dp)
            setProgress(0, 0, false)
            setOngoing(false)
            clearActions()
            // Open download manager when clicked
            setContentIntent(NotificationHandler.openAnimeDownloadManagerPendingActivity(context))
            // Resume action
            addAction(
                R.drawable.ic_play_arrow_24dp,
                context.stringResource(MR.strings.action_resume),
                NotificationReceiver.resumeAnimeDownloadsPendingBroadcast(context),
            )
            // Clear action
            addAction(
                R.drawable.ic_close_24dp,
                context.stringResource(MR.strings.action_cancel_all),
                NotificationReceiver.clearAnimeDownloadsPendingBroadcast(context),
            )

            show(Notifications.ID_DOWNLOAD_EPISODE_PROGRESS)
        }

        // Reset initial values
        isDownloading = false
    }

    /**
     *  Resets the state once downloads are completed.
     */
    fun onComplete() {
        dismissProgress()

        // Reset states to default
        isDownloading = false
    }

    /**
     * Called when the downloader receives a warning.
     *
     * @param reason the text to show.
     * @param timeout duration after which to automatically dismiss the notification.
     * @param animeId the id of the entry being warned about
     */
    fun onWarning(reason: String, timeout: Long? = null, contentIntent: PendingIntent? = null, animeId: Long? = null) {
        // The progress notification goes with it: a pause left it in the shade saying «downloading
        // 45%» for ever, frozen, beside the warning that says why it stopped.
        dismissProgress()
        with(errorBuilder()) {
            setContentTitle(context.stringResource(MR.strings.download_notifier_downloader_title))
            setStyle(NotificationCompat.BigTextStyle().bigText(reason))
            setSmallIcon(R.drawable.ic_warning_white_24dp)
            setAutoCancel(true)
            clearActions()
            setContentIntent(NotificationHandler.openAnimeDownloadManagerPendingActivity(context))
            if (animeId != null) {
                addAction(
                    R.drawable.ic_book_24dp,
                    context.stringResource(AYMR.strings.action_show_anime),
                    NotificationReceiver.openAnimeEntryPendingActivity(context, animeId),
                )
            }
            setProgress(0, 0, false)
            timeout?.let { setTimeoutAfter(it) }
            contentIntent?.let { setContentIntent(it) }

            show(errorCardIdFor("warning:$reason"))
        }

        // Reset download information
        isDownloading = false
    }

    /**
     * Called when the downloader receives an error. It's shown as a separate notification to avoid
     * being overwritten.
     *
     * @param error string containing error information.
     * @param episode string containing episode title.
     * @param animeId the id of the entry that the error occurred on
     */
    fun onError(error: String? = null, episode: String? = null, animeTitle: String? = null, animeId: Long? = null) {
        // Create notification
        with(errorBuilder()) {
            setContentTitle(
                animeTitle?.plus(": $episode") ?: context.stringResource(
                    MR.strings.download_notifier_downloader_title,
                ),
            )
            setContentText(error ?: context.stringResource(MR.strings.download_notifier_unknown_error))
            setSmallIcon(R.drawable.ic_warning_white_24dp)
            clearActions()
            setContentIntent(NotificationHandler.openAnimeDownloadManagerPendingActivity(context))
            if (animeId != null) {
                addAction(
                    R.drawable.ic_book_24dp,
                    context.stringResource(AYMR.strings.action_show_anime),
                    NotificationReceiver.openAnimeEntryPendingActivity(context, animeId),
                )
            }
            setProgress(0, 0, false)

            // Its own card: the episode that failed, not whichever one failed before it.
            show(errorCardIdFor("error:${animeTitle.orEmpty()}:${episode.orEmpty()}"))
        }

        // Reset download information
        isDownloading = false
    }

    private companion object {
        /** How many failure cards are kept before the oldest one's place is taken. */
        const val ERROR_CARD_SLOTS = 8
    }
}
