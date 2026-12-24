package eu.kanade.presentation.util

import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

/**
 * The formatter chapter and episode numbers are written with, rebuilt when the language changes.
 *
 * The symbols are where the digits come from: Arabic writes ١٢ where English writes 12. They were
 * read once, the first time this file was touched, and kept for the life of the process, so after
 * switching the app's language every number kept the digits of the language it started in.
 */
private var formatterLocale: Locale? = null
private var formatter: DecimalFormat? = null

private fun formatter(): DecimalFormat {
    val locale = Locale.getDefault()
    formatter?.let { if (formatterLocale == locale) return it }
    // The decimal separator stays a point: the digits are the language's, the number is the same.
    return DecimalFormat("#.###", DecimalFormatSymbols(locale).apply { decimalSeparator = '.' })
        .also {
            formatter = it
            formatterLocale = locale
        }
}

fun formatChapterNumber(chapterNumber: Double): String {
    return formatter().format(chapterNumber)
}

fun formatEpisodeNumber(episodeNumber: Double): String {
    return formatter().format(episodeNumber)
}
