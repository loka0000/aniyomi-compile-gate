package eu.kanade.tachiyomi.ui.player.cast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.media.app.NotificationCompat.MediaStyle
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.ui.player.controls.CastStatus
import eu.kanade.tachiyomi.ui.player.controls.CastStatusHolder
import eu.kanade.tachiyomi.util.system.notificationBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.aniyomi.AYMR
import kotlin.math.abs

/**
 * The cast in the phone's shade: the episode, where it is, and the bar's own buttons, so the cast is
 * driven without opening the app.
 *
 * It is a foreground service for a reason past the notification: the phone serves the file to the TV
 * and polls the set, so the process has to stay alive while the app is in the background. Without
 * this, the relay and the polling die with the process and the TV stops.
 */
class CastNotificationService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var session: MediaSessionCompat? = null
    private var statusJob: Job? = null

    // The phone is the one serving the TV, so it may not go to sleep on the job: with the screen off
    // the processor dozes and the wifi is parked, and the set's next request for a segment is never
    // answered - which is the cast that stops by itself after a while in the background.
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    // The shade counts from what it last asked for, the way the bar does: the TV reports its own
    // volume and mute a second or more later, and two quick presses have to be two presses.
    private var commandedVolume: Float? = null

    /** How far one press asks the set to move, doubled when the set ignored the last press. */
    private var stepSize = VOLUME_STEP

    /** The volume before the last press, so the next status can say whether the set moved at all. */
    private var pendingVolume: Float? = null
    private var commandedMute: Boolean? = null

    /** Whether the cast has ever reported. Nothing is known about it before the first report. */
    private var hadStatus = false

    override fun onCreate() {
        super.onCreate()
        // The contract first. A service started with startForegroundService has a few seconds to
        // reach the foreground, and everything that used to run before that - the media session,
        // and the first emission of the status flow, which stops the service when there is no cast
        // yet - could run past the deadline. That is what took the app down with a
        // ForegroundServiceDidNotStartInTimeException. The card goes up empty here and the flow
        // replaces it the moment there is a cast to show.
        ensureChannel()
        startForegroundNow(buildPlaceholder())
        holdThePhoneAwake()

        val mediaSession = MediaSessionCompat(this, "CastNotification").apply {
            setCallback(
                object : MediaSessionCompat.Callback() {
                    override fun onPlay() = CastController.resume()

                    override fun onPause() = CastController.pause()

                    override fun onSkipToNext() = CastController.nextEpisode()

                    override fun onSkipToPrevious() = CastController.previousEpisode()

                    override fun onSeekTo(pos: Long) = CastController.seekTo(pos)

                    // The shade's own buttons. Android 13 and later build a media card's buttons
                    // from the session, not from the notification's action list: these are what it
                    // draws after play or pause, and nothing else of ours is ever shown.
                    override fun onCustomAction(action: String?, extras: Bundle?) {
                        when (action) {
                            ACTION_PREVIOUS -> CastController.previousEpisode()
                            ACTION_NEXT -> CastController.nextEpisode()
                            ACTION_VOLUME_UP -> stepVolume(1)
                            ACTION_VOLUME_DOWN -> stepVolume(-1)
                            ACTION_STOP -> {
                                CastController.stop()
                                finish()
                            }
                        }
                    }

                    override fun onStop() {
                        CastController.stop()
                        stopSelf()
                    }
                },
            )
            isActive = true
        }
        session = mediaSession
        // The bar already holds the truth about the cast, so the shade is drawn from the same state
        // and follows the TV a second at a time, exactly as the bar does.
        statusJob = CastStatusHolder.state
            .onEach { status ->
                if (status == null) {
                    // The card belongs to the session, not to the last report. A report that goes
                    // quiet while the set is still connected - the screen is closed, the set is
                    // rebuffering, the app is in the background - used to take the card down and end
                    // the service, which is the cast that kept playing on the TV with nothing left
                    // to control it on the phone. Only a cast that is really over ends the card.
                    if (hadStatus && !CastController.isConnected) {
                        finish()
                    } else {
                        startForegroundNow(buildPlaceholder())
                    }
                } else {
                    hadStatus = true
                    // The set is connected now, whatever the order of the two was.
                    holdThePhoneAwake()
                    // And when the cast is not this phone serving a DLNA set any more - it moved to a
                    // Chromecast, or the set is gone - the locks go: they were only ever released
                    // with the service, so a cast that moved kept a wake lock and a low-latency wifi
                    // lock for the whole of the next one.
                    if (!CastController.isServingTheStream) releaseThePhone()
                    // What the set did with the last press decides the next step, and the comparison
                    // is against the level it was at BEFORE the command: a set that moved took the
                    // press, and one that stayed exactly where it was ignored it because its own
                    // steps are coarser than one percent. Comparing against the level that was
                    // asked for was backwards - a fine set that reached the target looked ignored
                    // (the step grew to 25%) and a coarse set that stayed put looked obeyed.
                    pendingVolume?.let { before ->
                        stepSize = if (abs(status.volume - before) < VOLUME_EPSILON) {
                            (stepSize * 2).coerceAtMost(MAX_VOLUME_STEP)
                        } else {
                            VOLUME_STEP
                        }
                        pendingVolume = null
                    }
                    // The TV has spoken, so what it says is what the next press counts from.
                    commandedVolume = null
                    commandedMute = null
                    publish(mediaSession, status)
                }
            }
            .launchIn(scope)
        // A cast that never reports is a cast that never started: its card is not left behind.
        scope.launch {
            delay(NO_STATUS_TIMEOUT_MS)
            if (!hadStatus && !CastController.isConnected) finish()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                CastController.stop()
                finish()
                return START_NOT_STICKY
            }
            // A phone that lets the card be swiped away while the cast runs gets it back rather than
            // a cast that keeps going with nothing to control it. The card ends from the X only.
            ACTION_KEEP -> Unit
            ACTION_PREVIOUS -> CastController.previousEpisode()
            ACTION_NEXT -> CastController.nextEpisode()
            ACTION_TOGGLE -> {
                val status = CastStatusHolder.state.value
                if (status != null) {
                    if (status.playing) CastController.pause() else CastController.resume()
                }
            }
            ACTION_VOLUME_UP -> stepVolume(1)
            ACTION_VOLUME_DOWN -> stepVolume(-1)
        }
        // A start has to reach the foreground at once, even in the moment between the cast being
        // remembered and the bar publishing it, and a status with no session yet used to fall
        // through both branches and leave the service with no card at all, which the platform
        // counts as never having started.
        val status = CastStatusHolder.state.value
        val mediaSession = session
        if (status != null && mediaSession != null) {
            publish(mediaSession, status)
        } else {
            startForegroundNow(buildPlaceholder())
        }
        // A service the system stopped in the background is restarted with the cast still running,
        // so the card comes back with it instead of the cast going on with nothing to control it.
        return START_STICKY
    }

    /**
     * The card is put back when the task is swiped away: the cast does not end with a swipe, so the
     * card that ends it has no business ending with one either.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (CastController.isConnected) {
            startForegroundNow(buildPlaceholder())
            return
        }
        finish()
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        // A card that outlives the service is a cast that looks alive after it ended: the shade is
        // cleared here as well as in finish(), whichever way the service goes.
        stopForegroundNow()
        releaseThePhone()
        statusJob?.cancel()
        session?.let {
            it.isActive = false
            it.release()
        }
        session = null
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Keeps the processor and the wifi up while a DLNA set is reading the stream from this phone.
     *
     * The TV pulls the stream from this phone one segment at a time, and every request has to be
     * answered there and then: a dozing processor answers late, and a parked wifi does not answer at
     * all. Both are released with the service, so nothing is held past the cast.
     *
     * A Chromecast fetches the link itself and this phone serves it nothing, so a Google cast takes
     * neither: the card was holding a partial wake lock and a low-latency wifi lock for the whole of
     * a cast that needed none of it.
     */
    @Suppress("DEPRECATION")
    private fun holdThePhoneAwake() {
        // Asked again on every report, not only when the service starts: the service can be up
        // before the set is connected, and a Chromecast needs neither lock at all.
        if (!CastController.isServingTheStream || wakeLock?.isHeld == true) return
        runCatching {
            wakeLock = getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, CAST_WAKE_LOCK_TAG)
                ?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            val wifi = applicationContext.getSystemService(WifiManager::class.java)
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wifi?.createWifiLock(mode, CAST_WAKE_LOCK_TAG)?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.onFailure { logcat(LogPriority.WARN, it) { "cast: the phone could not be kept awake" } }
    }

    /** Lets the phone sleep again, once there is nothing left to serve. */
    private fun releaseThePhone() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wakeLock = null
        wifiLock = null
    }

    /**
     * Takes the card down and ends the service. A foreground service that is stopped without this
     * leaves its card behind on some phones, which is a cast that looks alive after it was unlinked.
     */
    private fun finish() {
        stopForegroundNow()
        stopSelf()
    }

    private fun stopForegroundNow() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
        runCatching {
            getSystemService(NotificationManager::class.java)?.cancel(Notifications.ID_CAST)
        }
    }

    /** One press of the shade's volume buttons is one unit, the same step the bar takes. */
    private fun stepVolume(direction: Int) {
        val status = CastStatusHolder.state.value ?: return
        // Turning it up on a muted set means he wants to hear it again.
        if (direction > 0 && (commandedMute ?: status.muted)) {
            commandedMute = false
            CastController.setMuted(false)
        }
        val from = commandedVolume ?: status.volume
        val target = (from + direction * stepSize).coerceIn(0f, 1f)
        commandedVolume = target
        // The level before the command, so the next status can say whether the set moved at all.
        pendingVolume = from
        CastController.setVolume(target)
    }

    private fun publish(mediaSession: MediaSessionCompat, status: CastStatus) {
        mediaSession.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, status.title)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, status.subtitle)
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, status.durationMs)
                .build(),
        )
        // The session is what puts the seek bar in the shade: it takes the position, the length and
        // the speed, so the bar moves on its own between the reports from the TV. Its custom actions
        // are the card's own buttons on Android 13 and later, where the notification's action list
        // is not read at all.
        val playback = PlaybackStateCompat.Builder()
            .setActions(ACTIONS)
            .setState(
                if (status.playing) {
                    PlaybackStateCompat.STATE_PLAYING
                } else {
                    PlaybackStateCompat.STATE_PAUSED
                },
                status.positionMs,
                if (status.playing) 1f else 0f,
            )
            // The episode before comes first, the way the bar has it: the session's actions are the
            // card's buttons from Android 13 on, and without this one the card offered only "next".
            .addCustomAction(
                PlaybackStateCompat.CustomAction.Builder(
                    ACTION_PREVIOUS,
                    stringResource(AYMR.strings.pref_cast_previous),
                    R.drawable.ic_skip_previous_24dp,
                ).build(),
            )
            .addCustomAction(
                PlaybackStateCompat.CustomAction.Builder(
                    ACTION_NEXT,
                    stringResource(AYMR.strings.pref_cast_next),
                    R.drawable.ic_skip_next_24dp,
                ).build(),
            )
        // A set with no volume service answers nothing about its volume: the two buttons were still
        // offered and every press was dropped.
        if (status.volumeSupported) {
            playback.addCustomAction(
                PlaybackStateCompat.CustomAction.Builder(
                    ACTION_VOLUME_UP,
                    stringResource(AYMR.strings.pref_cast_volume_up),
                    R.drawable.ic_volume_up_24dp,
                ).build(),
            )
            playback.addCustomAction(
                PlaybackStateCompat.CustomAction.Builder(
                    ACTION_VOLUME_DOWN,
                    stringResource(AYMR.strings.pref_cast_volume_down),
                    R.drawable.ic_volume_down_24dp,
                ).build(),
            )
        }
        playback.addCustomAction(
            PlaybackStateCompat.CustomAction.Builder(
                ACTION_STOP,
                stringResource(AYMR.strings.pref_cast_unlink),
                R.drawable.ic_close_24dp,
            ).build(),
        )
        mediaSession.setPlaybackState(playback.build())
        startForegroundNow(build(mediaSession, status))
    }

    private fun build(mediaSession: MediaSessionCompat, status: CastStatus): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val style = MediaStyle()
            .setMediaSession(mediaSession.sessionToken)
            // The three the bar puts in the middle: the episode before, play or pause, the one
            // after. They have to be the first three actions added below, in that order - they were
            // next, play and volume up, because no previous button was added at all.
            .setShowActionsInCompactView(0, 1, 2)
        return notificationBuilder(Notifications.CHANNEL_CAST) {
            setContentTitle(status.title)
            // A copy of the sound being made is work that goes on while the app is away, so it is
            // said here: the shade is the only place that is visible with the app in the background.
            setContentText(status.subtitle)
            status.gainPreparing?.let {
                setSubText(stringResource(AYMR.strings.cast_notification_preparing, it))
            }
            setSmallIcon(R.drawable.ic_play_arrow_24dp)
            setContentIntent(open)
            // The card belongs to the cast: it is not swiped away while the cast runs, and the way
            // out is the X, which unlinks. Swiping it on a phone that allows it only puts it back.
            setDeleteIntent(action(ACTION_KEEP, REQUEST_KEEP))
            setOngoing(true)
            setOnlyAlertOnce(true)
            setShowWhen(false)
            setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            // Phones before Android 13 draw these as they are added. From 13 the card is built from
            // the session instead, and the six are: the episode before, play or pause, the episode
            // after, volume up, volume down and the way out.
            addAction(R.drawable.ic_skip_previous_24dp, null, action(ACTION_PREVIOUS, REQUEST_PREVIOUS))
            addAction(
                if (status.playing) R.drawable.ic_pause_24dp else R.drawable.ic_play_arrow_24dp,
                null,
                action(ACTION_TOGGLE, REQUEST_TOGGLE),
            )
            addAction(R.drawable.ic_skip_next_24dp, null, action(ACTION_NEXT, REQUEST_NEXT))
            // The same rule as the session's own actions: no volume service, no volume buttons.
            if (status.volumeSupported) {
                addAction(R.drawable.ic_volume_up_24dp, null, action(ACTION_VOLUME_UP, REQUEST_VOLUME_UP))
                addAction(R.drawable.ic_volume_down_24dp, null, action(ACTION_VOLUME_DOWN, REQUEST_VOLUME_DOWN))
            }
            addAction(R.drawable.ic_close_24dp, null, action(ACTION_STOP, REQUEST_STOP))
            setStyle(style)
        }.build()
    }

    /** The card the service shows for the instant before the bar has a status to give it. */
    private fun buildPlaceholder(): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return notificationBuilder(Notifications.CHANNEL_CAST) {
            setContentTitle(stringResource(AYMR.strings.cast_notification_channel))
            setContentText(stringResource(AYMR.strings.cast_notification_connected))
            setSmallIcon(R.drawable.ic_play_arrow_24dp)
            setContentIntent(open)
            setOngoing(true)
            setOnlyAlertOnce(true)
            setShowWhen(false)
            // The card that is shown while the set has not reported yet still has to end the cast:
            // a card with no X is a cast the phone cannot stop.
            addAction(R.drawable.ic_close_24dp, null, action(ACTION_STOP, REQUEST_STOP))
        }.build()
    }

    private fun action(action: String, request: Int): PendingIntent = PendingIntent.getService(
        this,
        request,
        Intent(this, CastNotificationService::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /**
     * The cast channel, made here as well as at app start: a card built for a channel that is not
     * there cannot be posted, and a foreground service whose card cannot be posted fails.
     */
    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(Notifications.CHANNEL_CAST) != null) return
            manager.createNotificationChannel(
                NotificationChannel(
                    Notifications.CHANNEL_CAST,
                    stringResource(AYMR.strings.cast_notification_channel),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply { setShowBadge(false) },
            )
        }
    }

    private fun startForegroundNow(notification: Notification) {
        // Called again with a newer card it is an update, which is what the platform expects: the
        // same id, a fresh notification, and the service stays in the foreground either way.
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    Notifications.ID_CAST,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                )
            } else {
                startForeground(Notifications.ID_CAST, notification)
            }
        }.onFailure { logcat(LogPriority.ERROR, it) { "cast: the notification service could not start" } }
            .isSuccess
        // A phone that refuses the foreground does not get a service that is alive but invisible.
        if (!started) stopSelf()
    }

    companion object {
        /**
         * Says a cast that was running is not running any more, and offers the episode again.
         *
         * The stream comes from this phone, so a cast cannot outlive the process that serves it. What
         * the app can do is say so plainly instead of opening as if nothing had ever been cast, and
         * put the episode back in one press, where it left off.
         */
        fun showStopped(context: Context, last: eu.kanade.tachiyomi.ui.player.cast.CastRecord.Last) {
            runCatching {
                val resume = eu.kanade.tachiyomi.ui.player.PlayerActivity.newIntent(
                    context,
                    last.animeId,
                    last.episodeId,
                ).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
                val open = PendingIntent.getActivity(
                    context,
                    Notifications.ID_CAST,
                    resume,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val notification = context.notificationBuilder(Notifications.CHANNEL_CAST) {
                    setSmallIcon(R.drawable.ic_play_arrow_24dp)
                    setContentTitle(context.stringResource(AYMR.strings.cast_stopped_title))
                    setContentText(
                        context.stringResource(
                            AYMR.strings.cast_stopped_text,
                            last.animeTitle,
                            last.episodeName,
                        ),
                    )
                    setContentIntent(open)
                    setAutoCancel(true)
                    setOnlyAlertOnce(true)
                }.build()
                NotificationManagerCompat.from(context)
                    .notify(Notifications.ID_CAST, notification)
            }
        }

        /** Takes the cast's card down at once, for a cast that was unlinked from anywhere. */
        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, CastNotificationService::class.java)) }
            runCatching {
                context.getSystemService(NotificationManager::class.java)?.cancel(Notifications.ID_CAST)
            }
        }

        /**
         * Starts the cast notification, and with it the process that serves the TV.
         *
         * Only from the foreground: a foreground service started from the background is refused by
         * the platform, and a refusal here ends with the process taken down for not reaching the
         * foreground in time. The card is put back the next time the app is opened, which is where
         * a cast that outlived its process is picked up.
         */
        fun start(context: Context) {
            if (!ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                return
            }
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, CastNotificationService::class.java),
                )
            }
        }
    }
}

/** One unit of the set's hundred, the step the bar's own buttons take. */
private const val VOLUME_STEP = 0.01f

/** The most one press asks for, once the doubling has run its course. */
private const val MAX_VOLUME_STEP = 0.25f

/** Two volumes closer than this are the same volume: the set did not move. */
private const val VOLUME_EPSILON = 0.001f

/** How long a cast that has reported nothing keeps its card up before the service lets go. */
private const val NO_STATUS_TIMEOUT_MS = 90_000L

/** Names the locks in the system's own battery screen, so a held lock can be traced to the cast. */
private const val CAST_WAKE_LOCK_TAG = "aniyomi:cast"

private const val ACTION_TOGGLE = "eu.kanade.tachiyomi.CAST_TOGGLE"
private const val ACTION_PREVIOUS = "eu.kanade.tachiyomi.CAST_PREVIOUS"
private const val ACTION_NEXT = "eu.kanade.tachiyomi.CAST_NEXT"
private const val ACTION_STOP = "eu.kanade.tachiyomi.CAST_STOP"
private const val ACTION_VOLUME_UP = "eu.kanade.tachiyomi.CAST_VOLUME_UP"
private const val ACTION_VOLUME_DOWN = "eu.kanade.tachiyomi.CAST_VOLUME_DOWN"
private const val ACTION_KEEP = "eu.kanade.tachiyomi.CAST_KEEP"

private const val REQUEST_PREVIOUS = 1
private const val REQUEST_TOGGLE = 2
private const val REQUEST_NEXT = 3
private const val REQUEST_STOP = 4
private const val REQUEST_VOLUME_DOWN = 6
private const val REQUEST_VOLUME_UP = 7
private const val REQUEST_KEEP = 10

// No skip-to-next or skip-to-previous: those two commands take two of the card's five slots, and
// the episode's own next and previous are on the set's remote and in the bar. Leaving them out is
// what makes room for the four buttons the card is asked for.
private val ACTIONS = PlaybackStateCompat.ACTION_PLAY or
    PlaybackStateCompat.ACTION_PAUSE or
    PlaybackStateCompat.ACTION_PLAY_PAUSE or
    PlaybackStateCompat.ACTION_SEEK_TO or
    PlaybackStateCompat.ACTION_STOP
