package eu.kanade.tachiyomi.util

import android.app.Application
import java.util.Locale
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * The language the app is set to, which is not always the phone's.
 *
 * The app switches its own language with `setApplicationLocales`, and that leaves
 * `Locale.getDefault()` on the phone's language. Everything read from it - a formatted date, a
 * description's language - came out in the phone's language while the app was in another one: the
 * guide's next-episode row and the series page's own line named the same episode in two languages,
 * and catalog descriptions arrived in the wrong one. The app's own resources carry the locale that
 * is really in force.
 */
object AppLocale {

    fun current(): Locale = runCatching {
        Injekt.get<Application>().resources.configuration.locales[0]
    }.getOrNull() ?: Locale.getDefault()

    fun language(): String = current().language.ifBlank { "en" }
}
