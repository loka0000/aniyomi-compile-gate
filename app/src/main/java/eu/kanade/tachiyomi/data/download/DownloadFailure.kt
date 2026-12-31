package eu.kanade.tachiyomi.data.download

import android.content.Context
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.aniyomi.AYMR
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Why a download failed, in the app's own words.
 *
 * The failure used to reach the notification as the exception's own message, so an Arabic app told
 * him «HTTP 503», or the name of a Java class, in the one place he looks to find out what happened.
 * The kind of failure is what matters, so that is what is named.
 */
object DownloadFailure {

    /** The sentence for [throwable]: no network, a refused request, a full disk, or none of those. */
    fun message(context: Context, throwable: Throwable): String = when (kind(throwable)) {
        Kind.NETWORK -> context.stringResource(AYMR.strings.download_failed_network)
        // Empty rather than null: this branch is only reached with a code, and the sentence takes
        // a string where the code cannot be read.
        Kind.HTTP -> context.stringResource(AYMR.strings.download_failed_http, httpCode(throwable).orEmpty())
        Kind.STORAGE -> context.stringResource(AYMR.strings.download_failed_storage)
        Kind.UNKNOWN -> context.stringResource(AYMR.strings.download_failed_unknown)
    }

    private enum class Kind { NETWORK, HTTP, STORAGE, UNKNOWN }

    private fun kind(throwable: Throwable): Kind = when {
        throwable is UnknownHostException ||
            throwable is SocketTimeoutException ||
            throwable is ConnectException -> Kind.NETWORK
        throwable is IOException && throwable.message?.contains("No space", true) == true -> Kind.STORAGE
        httpCode(throwable) != null -> Kind.HTTP
        throwable is IOException -> Kind.NETWORK
        else -> Kind.UNKNOWN
    }

    /** The code of a failed request, from the message the downloader builds, when there is one. */
    private fun httpCode(throwable: Throwable): String? =
        HTTP.find(throwable.message.orEmpty())?.groupValues?.getOrNull(1)

    private val HTTP = Regex("""(?:HTTP|code)\D{0,3}(\d{3})""", RegexOption.IGNORE_CASE)
}
