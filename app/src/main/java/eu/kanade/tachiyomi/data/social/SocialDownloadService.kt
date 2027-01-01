package eu.kanade.tachiyomi.data.social

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import eu.kanade.domain.entries.anime.interactor.EnsureAnimeVideosLibrary
import eu.kanade.tachiyomi.data.download.DownloadFailure
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.source.anime.AnimeVideosSource
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import logcat.LogPriority
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.source.anime.service.AnimeSourceManager
import tachiyomi.domain.feature.service.FeaturePreferences
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs a download from a link somewhere the dialog cannot take it with it.
 *
 * The dialog used to run the whole download in its own scope, so the work was tied to the screen: he
 * shares to the app, presses Download, goes back to Facebook, and the activity behind the dialog is
 * recreated - the job died with it and the file was gone with nothing said. This service is the
 * thing that outlives the screen. It is a foreground service, so it also carries the progress card
 * he was missing while it runs.
 */
class SocialDownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val notifier by lazy { SocialDownloadNotifier(this) }

    /** The download running for each link, so the card's cancel stops that one and not another. */
    private val jobs = ConcurrentHashMap<String, Job>()

    /** How many downloads this service is carrying, so the last one to finish stops it. */
    private val running = AtomicInteger(0)

    /** The links he stopped from the card, so a stopped download is not reported as a failure. */
    private val cancelled = ConcurrentHashMap.newKeySet<String>()

    /**
     * How far each link's card has got, so a second share can put the same card back up.
     *
     * A start that came through startForegroundService has a few seconds to reach startForeground or
     * the process is killed, and the duplicate-share refusal has to make that call itself - with the
     * progress the card already shows, or the card would jump back to zero.
     */
    private val progressByUrl = ConcurrentHashMap<String, Float>()

    /**
     * What each link is called, so a card always names its own download.
     *
     * When one link finished and another was put in front, the promoted card was drawn with the
     * finishing download's title: it named the wrong video until the next progress tick rewrote it.
     */
    private val titlesByUrl = ConcurrentHashMap<String, String>()

    /** The card each link is drawn on, and the one the service holds in front. */
    private val cardIds = ConcurrentHashMap<String, Int>()
    private val nextCardId = AtomicInteger(0)

    @Volatile private var foregroundCard: Int? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            val url = intent.getStringExtra(EXTRA_URL)
            if (url != null) {
                cancelled.add(url)
                // The engine's own process goes, which is what actually stops the transfer; the
                // coroutine is cancelled as well so nothing is written after he asked it to stop.
                SocialVideoDownloader.cancel(url)
                jobs.remove(url)?.cancel()
            }
            if (running.get() <= 0) {
                notifier.dismissProgress()
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }

        val url = intent?.getStringExtra(EXTRA_URL)?.takeIf { it.isNotBlank() }
        if (url == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val title = intent?.getStringExtra(EXTRA_TITLE)
        val quality = intent?.getStringExtra(EXTRA_QUALITY)
            ?.let { name -> SocialVideoDownloader.qualities.firstOrNull { it.name == name } }
            ?: SocialVideoDownloader.SocialQuality.Highest

        // The card exists before the work does: a foreground service has to show one, and he should
        // see the download the moment he presses the button. It is put up before the duplicate check
        // and not after it: this start came through startForegroundService, which gives the service a
        // few seconds to call startForeground or the process is killed - and the one thing that would
        // have cleared it in time is the running download's next whole-percent callback, which is
        // exactly what is not firing when the card looks stuck and he shares the link again.
        showCard(url, title, progressByUrl[url] ?: 0f)

        // One link is one download. Sharing the same link again while it is running used to overwrite
        // jobs[url]: the first download kept running with nothing holding it, cancel stopped only the
        // newer one, and the older one then deleted the file the newer one had written. The second
        // share is refused, not started, and the service is not stopped either - stopSelf here took
        // the service down under the download that is still running.
        if (jobs.containsKey(url)) {
            logcat(LogPriority.INFO) {
                "That link is already downloading; refused the second share and kept the card"
            }
            // Said on the screen: the dialog has closed by now, so a refusal with no word looked
            // like a share that did nothing.
            scope.launch { withUIContext { toast(AYMR.strings.social_download_already) } }
            return START_NOT_STICKY
        }
        running.incrementAndGet()
        jobs[url] = scope.launch { download(url, quality, title) }
        return START_NOT_STICKY
    }

    private suspend fun download(url: String, quality: SocialVideoDownloader.SocialQuality, title: String?) {
        try {
            val folder = (Injekt.get<AnimeSourceManager>().get(AnimeVideosSource.ID) as? AnimeVideosSource)
                ?.folder()
            if (folder == null) {
                logcat(LogPriority.ERROR) { "The videos folder is not available" }
                notifier.failed()
                return
            }
            var lastPercent = -1
            val name = SocialVideoDownloader.download(
                context = this,
                url = url,
                quality = quality,
                folder = folder,
                onProgress = { value, _ ->
                    val percent = (value * 100).toInt()
                    // One update per whole percent: the engine reports far more often than a card can
                    // be redrawn, and every redraw is a call across the binder.
                    if (percent != lastPercent) {
                        lastPercent = percent
                        progressByUrl[url] = value
                        showCard(url, title, value)
                    }
                },
            )
            if (url in cancelled) return
            if (name == null) {
                notifier.failed(id = cardIdFor(url))
                return
            }
            // The new file belongs on the «Aniyomi videos» shelf straight away, and the entry it
            // lands in is what the finished card opens.
            // The file is saved whether or not the shelf can be read back: a refresh that throws
            // used to report a finished download as a failure, and the card never appeared.
            // A finished download is a deliberate act: the latch that hid the folder after one
            // removal is forgotten here, and the entry goes back, so the video he just fetched is
            // findable. The switch is not touched - with it off there is no entry to make, and the
            // card is not told the entry failed when he is the one who turned it off.
            val folderWanted = Injekt.get<FeaturePreferences>().animeVideosFolder().get()
            val anime = runCatching {
                Injekt.get<EnsureAnimeVideosLibrary>().awaitWithRefresh()
            }
                .onFailure { logcat(LogPriority.ERROR, it) { "The videos folder entry could not be made" } }
                .getOrNull()
            notifier.complete(title, name, anime?.id, cardIdFor(url), libraryMissing = folderWanted && anime == null)
        } catch (e: CancellationException) {
            // He stopped it from the card; that is not a failure to report.
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Social download failed" }
            // The card says which kind of failure it was, instead of only that one happened.
            notifier.failed(DownloadFailure.message(this, e), cardIdFor(url))
        } finally {
            // Whether it was cancelled, failed or finished, this link is done: left in the set, the
            // next share of the same link would download the file and then return before the card
            // and the library refresh.
            cancelled.remove(url)
            jobs.remove(url)
            progressByUrl.remove(url)
            // This link's card goes, and a download still running takes the front of the service
            // over from it: one card for all of them meant the one that finished took the other's
            // card, and its Cancel, with it.
            closeCard(url)
            titlesByUrl.remove(url)
            // The foreground card goes only when the last download this service carries is done.
            if (running.decrementAndGet() <= 0) {
                stopForegroundNow()
                stopSelf()
            }
        }
    }

    /** The card id of a link, handed out once and kept for as long as it downloads. */
    private fun cardIdFor(url: String): Int = cardIds.getOrPut(url) {
        // Kept inside the social downloader's own band: counting down with no floor ran into the
        // next family's ids after a few dozen links.
        Notifications.ID_SOCIAL_DOWNLOAD_PROGRESS_FIRST -
            (nextCardId.getAndIncrement() % Notifications.ID_SOCIAL_DOWNLOAD_PROGRESS_SLOTS)
    }

    /**
     * Draws one download's card.
     *
     * A foreground service has a single card of its own, so the first download holds that one and
     * the rest are cards of their own beside it - each with the Cancel that belongs to its link.
     */
    private fun showCard(url: String, title: String?, value: Float) {
        val id = cardIdFor(url)
        titlesByUrl[url] = title.orEmpty()
        val notification = notifier.progress(title, value, cancelIntent(url))
        if (foregroundCard == null || foregroundCard == id) {
            foregroundCard = id
            startForeground(id, notification)
        } else {
            getSystemService(NotificationManager::class.java)?.notify(id, notification)
        }
    }

    /** Takes a finished link's card down, and puts a download that is still running in front. */
    private fun closeCard(url: String) {
        val id = cardIds.remove(url) ?: return
        if (foregroundCard != id) {
            notifier.dismissProgress(id)
            return
        }
        foregroundCard = null
        val next = cardIds.entries.firstOrNull()
        if (next == null) {
            stopForegroundNow()
        } else {
            foregroundCard = next.value
            // The promoted card carries its own name, not the finished download's.
            val title = titlesByUrl[next.key]?.takeIf { it.isNotEmpty() }
            startForeground(
                next.value,
                notifier.progress(title, progressByUrl[next.key] ?: 0f, cancelIntent(next.key)),
            )
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** Takes the card down with the service, on both sides of API 24. */
    private fun stopForegroundNow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun cancelIntent(url: String): PendingIntent {
        val intent = Intent(this, SocialDownloadService::class.java).apply {
            action = ACTION_CANCEL
            putExtra(EXTRA_URL, url)
        }
        return PendingIntent.getService(
            this,
            url.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        private const val ACTION_CANCEL = "eu.kanade.tachiyomi.SOCIAL_DOWNLOAD_CANCEL"
        private const val EXTRA_URL = "url"
        private const val EXTRA_QUALITY = "quality"
        private const val EXTRA_TITLE = "title"

        /**
         * Starts a download that belongs to the app, not to the screen it was started from.
         *
         * [title] is what the link was read as in the dialog, so the card can name the video from
         * the first second instead of waiting for the engine to say its name again.
         */
        fun start(
            context: Context,
            url: String,
            quality: SocialVideoDownloader.SocialQuality,
            title: String?,
        ) {
            val intent = Intent(context, SocialDownloadService::class.java).apply {
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_QUALITY, quality.name)
                putExtra(EXTRA_TITLE, title)
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
