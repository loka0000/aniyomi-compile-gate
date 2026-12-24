package tachiyomi.core.common.util.lang

import java.text.Collator
import java.util.Locale

/**
 * The collator for the language the app is in now, rebuilt when that language changes.
 *
 * It used to be built once for the process, so switching the app to Arabic left the library, the
 * seasons, the episode names and the sources in the order of the language the app started in, and
 * the order only changed on the next cold start - the library silently re-sorting itself.
 */
private var cachedCollator: Collator? = null
private var cachedLocale: Locale? = null

private fun collator(): Collator {
    val locale = Locale.getDefault()
    val current = cachedCollator
    if (current != null && cachedLocale == locale) return current
    val built = Collator.getInstance(locale).apply {
        strength = Collator.PRIMARY
    }
    cachedCollator = built
    cachedLocale = locale
    return built
}

fun String.compareToWithCollator(other: String): Int {
    return collator().compare(this, other)
}
