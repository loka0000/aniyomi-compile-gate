package eu.kanade.tachiyomi.data.download.anime

import android.content.Context
import android.text.format.Formatter
import eu.kanade.tachiyomi.data.download.anime.model.DownloadStats
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.isolateLtr

/**
 * One line of transfer figures for a download that is running: how much has been written of how
 * much, how fast, and how long is left.
 *
 * The episode list, the download queue and the notification all use this, so the numbers read the
 * same everywhere. Anything the server did not tell us is left out rather than shown as a zero.
 */
object DownloadStatsFormatter {

    fun format(context: Context, stats: DownloadStats): String? {
        val parts = mutableListOf<String>()

        if (stats.totalBytes > 0L) {
            parts += "${Formatter.formatShortFileSize(context, stats.bytesRead)} / " +
                Formatter.formatShortFileSize(context, stats.totalBytes)
        } else if (stats.bytesRead > 0L) {
            parts += Formatter.formatShortFileSize(context, stats.bytesRead)
        }

        if (stats.bytesPerSecond > 0L) {
            parts += context.stringResource(
                AYMR.strings.episode_download_speed,
                Formatter.formatShortFileSize(context, stats.bytesPerSecond),
            )
        }

        if (stats.remainingSeconds > 0L) {
            parts += context.stringResource(
                AYMR.strings.episode_download_remaining,
                formatDuration(stats.remainingSeconds),
            )
        }

        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    /** Hours are only shown when there are any, so a normal episode reads as 3:12. */
    fun formatDuration(seconds: Long): String {
        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        val rest = seconds % 60
        // Isolated: colons are neutral, so «3:12» in an Arabic paragraph drew as «12:3».
        return isolateLtr(
            if (hours > 0) {
                "%d:%02d:%02d".format(hours, minutes, rest)
            } else {
                "%d:%02d".format(minutes, rest)
            },
        )
    }
}
