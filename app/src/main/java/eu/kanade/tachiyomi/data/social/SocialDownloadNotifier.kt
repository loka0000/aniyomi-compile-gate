package eu.kanade.tachiyomi.data.social

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.graphics.BitmapFactory
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.core.security.SecurityPreferences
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

/**
 * The card a download from a link leaves in the phone's notification shade.
 *
 * The dialog that starts the download is gone a second later - he shares to the app, presses
 * Download and goes back to the site he came from - so the progress cannot live in the dialog. The
 * service runs the download and this draws it, in the downloader's own channels and the same shape
 * as the anime downloader's card: ongoing while it runs, the finished card with the file's name, and
 * an error card when nothing was saved.
 */
internal class SocialDownloadNotifier(private val context: Context) {

    private val preferences: SecurityPreferences by injectLazy()

    /**
     * What the card says as its title.
     *
     * The video's own name is what he recognises in the shade; the generic title is what is left when
     * the link gave no name, and what he gets when he asked the app to keep notification content off
     * his lock screen.
     */
    private fun titleOf(title: String?): String {
        val hidden = preferences.hideNotificationContent().get()
        return if (hidden || title.isNullOrBlank()) {
            context.stringResource(AYMR.strings.social_download_title)
        } else {
            title.chop(40)
        }
    }

    private val hidden: Boolean
        get() = preferences.hideNotificationContent().get()

    /** The card while the download runs. The service posts it as its own foreground card. */
    fun progress(title: String?, progress: Float, cancelIntent: PendingIntent?): Notification {
        val percent = (progress * 100).toInt().coerceIn(0, 100)
        return context.notificationBuilder(Notifications.CHANNEL_DOWNLOADER_PROGRESS) {
            setLargeIcon(BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher))
            setAutoCancel(false)
            setOnlyAlertOnce(true)
            setSmallIcon(android.R.drawable.stat_sys_download)
            // A tap is «show me the app», because there is no screen of this download to open.
            setContentIntent(NotificationHandler.openAppPendingActivity(context))
            setContentTitle(titleOf(title))
            if (!hidden) {
                setContentText("${context.stringResource(AYMR.strings.social_download_downloading)} $percent%")
            }
            // A server that declares no length leaves the progress at zero for a while, and a bar
            // sitting at 0% reads as stuck: it spins instead until the first real figure arrives.
            if (progress <= 0f) {
                setProgress(100, 0, true)
            } else {
                setProgress(100, percent, false)
            }
            setOngoing(true)
            clearActions()
            cancelIntent?.let {
                addAction(
                    R.drawable.ic_close_24dp,
                    context.stringResource(MR.strings.action_cancel),
                    it,
                )
            }
        }.build()
    }

    /** The card that takes its place once the file is in the folder. */
    fun complete(
        title: String?,
        fileName: String,
        animeId: Long?,
        id: Int = Notifications.ID_SOCIAL_DOWNLOAD_PROGRESS,
        libraryMissing: Boolean = false,
    ) {
        context.notificationManager.cancel(id)
        val notification = context.notificationBuilder(Notifications.CHANNEL_DOWNLOADER_PROGRESS) {
            setLargeIcon(BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher))
            setAutoCancel(true)
            setOnlyAlertOnce(true)
            setSmallIcon(android.R.drawable.stat_sys_download_done)
            // The video is a row of the «Aniyomi videos» entry, so the finished card opens that
            // entry - the same place the download notifications already open - and the app itself
            // when the entry could not be found.
            setContentIntent(
                animeId?.let { NotificationReceiver.openAnimeEntryPendingActivity(context, it) }
                    ?: NotificationHandler.openAppPendingActivity(context),
            )
            setContentTitle(titleOf(title))
            if (!hidden) {
                // The file is saved either way; what the card must not do is say "done" and leave
                // him with a video he cannot find, so a download whose entry could not be made says
                // exactly that.
                setContentText(
                    context.stringResource(
                        if (libraryMissing) {
                            AYMR.strings.social_download_saved_no_library
                        } else {
                            AYMR.strings.social_download_done
                        },
                        fileName.chop(40),
                    ),
                )
            }
            setProgress(0, 0, false)
        }.build()
        context.notify(Notifications.ID_SOCIAL_DOWNLOAD_COMPLETE, notification)
    }

    /** The card that says the download did not happen. */
    fun failed(reason: String? = null, id: Int = Notifications.ID_SOCIAL_DOWNLOAD_PROGRESS) {
        context.notificationManager.cancel(id)
        val notification = context.notificationBuilder(Notifications.CHANNEL_DOWNLOADER_ERROR) {
            setAutoCancel(true)
            setSmallIcon(R.drawable.ic_warning_white_24dp)
            setContentIntent(NotificationHandler.openAppPendingActivity(context))
            setContentTitle(context.stringResource(AYMR.strings.social_download_title))
            setContentText(reason ?: context.stringResource(AYMR.strings.social_download_failed))
        }.build()
        context.notify(Notifications.ID_SOCIAL_DOWNLOAD_ERROR, notification)
    }

    /** Takes the running card down without leaving anything behind, for a download he stopped. */
    fun dismissProgress(id: Int = Notifications.ID_SOCIAL_DOWNLOAD_PROGRESS) {
        context.notificationManager.cancel(id)
    }
}
