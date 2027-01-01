package eu.kanade.tachiyomi.data.library

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import eu.kanade.tachiyomi.data.library.anime.AnimeLibraryUpdateJob
import eu.kanade.tachiyomi.data.library.manga.MangaLibraryUpdateJob
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import tachiyomi.domain.library.service.LibraryPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * The library update, kept honest on a phone that does not keep it.
 *
 * The periodic work is the ordinary road, but a job is the first thing a manufacturer's battery
 * manager suspends - MagicOS does it as soon as the app is swiped from recents - and Doze holds it
 * until a maintenance window. So two things happen beside it: an update that is already due runs
 * when the app is opened, and an alarm re-arms itself and asks for the update, because an alarm
 * survives Doze where a job waits. Neither one replaces the periodic work, and neither changes what
 * the interval means: it is still the number of hours he set.
 */
object LibraryUpdateScheduler {

    private const val REQUEST_CODE = 4711

    /** Called once at app start: a missed update runs now, and the alarm is armed again. */
    fun onStart(context: Context) {
        val preferences = Injekt.get<LibraryPreferences>()
        // The anime side has its own stamp now, and a phone that has not finished an anime run since
        // this build draws «آخر تحديث» on آخر التحديثات from 0, which reads as a 1970 date - and with
        // updates off, or a run that keeps failing, it would stay that way. The shared stamp is what
        // the old build wrote for both sides, so it is the answer for the anime side until one runs.
        if (preferences.animeLastUpdatedTimestamp().get() <= 0L) {
            preferences.animeLastUpdatedTimestamp().set(preferences.lastUpdatedTimestamp().get())
        }
        val interval = preferences.autoUpdateInterval().get()
        if (interval <= 0) {
            cancel(context)
            return
        }
        // The older of the two stamps: the shared one is written by both jobs, so a manga run that
        // finished while the anime one failed still read as «updated» here and the anime side was
        // skipped until the next alarm.
        val last = minOf(
            preferences.lastUpdatedTimestamp().get(),
            preferences.animeLastUpdatedTimestamp().get(),
        )
        val period = interval * 60L * 60L * 1000L
        if (last <= 0L || System.currentTimeMillis() - last >= period) runNow(context)
        arm(context, interval)
    }

    /**
     * Watches the interval, so a new one reaches the alarm.
     *
     * The periodic work reads the preference every time it is set up, but the alarm carries the
     * interval in its own extras and re-arms with them: with nothing listening, a new interval was
     * followed by the job and ignored by the alarm, which kept waking on the old period.
     */
    fun watchInterval(scope: kotlinx.coroutines.CoroutineScope, context: Context) {
        Injekt.get<LibraryPreferences>().autoUpdateInterval().changes()
            .onEach { onIntervalChanged(context, it) }
            .launchIn(scope)
    }

    /** The interval changed: the alarm follows it, or goes when the update is off. */
    fun onIntervalChanged(context: Context, interval: Int) {
        if (interval <= 0) cancel(context) else arm(context, interval)
    }

    fun runNow(context: Context) {
        AnimeLibraryUpdateJob.startNow(context)
        MangaLibraryUpdateJob.startNow(context)
    }

    private fun arm(context: Context, intervalHours: Int) {
        val manager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val at = System.currentTimeMillis() + intervalHours * 60L * 60L * 1000L
        runCatching {
            // Inexact and allowed while idle: no permission, no exact-time budget, and it is the one
            // scheduling the platform does not put off for an app it has decided to keep asleep.
            manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(context, intervalHours))
        }
    }

    private fun cancel(context: Context) {
        val manager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        runCatching { manager.cancel(pending(context, 0)) }
    }

    private fun pending(context: Context, intervalHours: Int): PendingIntent {
        val intent = Intent(context, LibraryUpdateAlarmReceiver::class.java)
            .putExtra(LibraryUpdateAlarmReceiver.EXTRA_INTERVAL, intervalHours)
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

/** The alarm's own end: ask for the update, then arm the next one. */
/**
 * Puts the update back after a restart.
 *
 * An alarm does not survive a reboot, and neither does WorkManager's schedule on a phone that has
 * suspended it: without this, the first update after a restart waits for him to open the app, which
 * is the thing he reported. What runs here is [LibraryUpdateScheduler.onStart], which arms the alarm
 * again and runs an update that is already due - a restart is a reason to catch up, not to run a
 * full pass on every boot.
 */
class BootCompletedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        // Only the action the system sends. A quick-boot action is not protected by the framework,
        // so listening for it let any app on the phone start an update.
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        LibraryUpdateScheduler.onStart(context)
    }
}

class LibraryUpdateAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val interval = intent.getIntExtra(EXTRA_INTERVAL, 0)
            .takeIf { it > 0 }
            ?: Injekt.get<LibraryPreferences>().autoUpdateInterval().get()
        if (interval <= 0) return
        LibraryUpdateScheduler.runNow(context)
        LibraryUpdateScheduler.onIntervalChanged(context, interval)
    }

    companion object {
        const val EXTRA_INTERVAL = "interval"
    }
}
