package eu.kanade.tachiyomi.data.download

import android.content.Context
import eu.kanade.tachiyomi.util.system.isCharging
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.i18n.aniyomi.AYMR
import java.util.Calendar

/**
 * The charger and the night window: the two conditions a download can be told to wait for.
 *
 * The settings are presented once, for downloads as a whole, so both queues have to honour them.
 * Only the anime queue did: "only while charging" and "only at night" did nothing at all for manga,
 * which went on downloading in the middle of the day on battery.
 */
internal object DownloadSchedule {

    /** How long a queue waits between checks while the charger or the night is still missing. */
    const val RECHECK_MS = 60_000L

    /**
     * Whether the conditions the user asked for allow a download right now. [onHold] is told why
     * when they do not, so the queue says what it is waiting for instead of looking stalled.
     */
    fun met(context: Context, preferences: DownloadPreferences, onHold: (String) -> Unit): Boolean {
        if (preferences.downloadOnlyWhileCharging().get() && !context.isCharging()) {
            onHold(context.stringResource(AYMR.strings.download_notifier_waiting_charging))
            return false
        }
        if (preferences.downloadOnlyAtNight().get() && !isNightNow(preferences)) {
            onHold(context.stringResource(AYMR.strings.download_notifier_waiting_night))
            return false
        }
        return true
    }

    private fun isNightNow(preferences: DownloadPreferences): Boolean {
        val calendar = Calendar.getInstance()
        val minute = calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
        val start = preferences.downloadNightStart().get()
        val end = preferences.downloadNightEnd().get()
        // A window that starts and ends on the same side of midnight is still a window.
        return when {
            // Both ends on the same minute is not a window at all: `in start until end` is empty,
            // so "only at night" waited for a night that never came and downloads never ran. It is
            // read as the whole day, which is what turning the switch off would do.
            start == end -> true
            start < end -> minute in start until end
            else -> minute >= start || minute < end
        }
    }
}
