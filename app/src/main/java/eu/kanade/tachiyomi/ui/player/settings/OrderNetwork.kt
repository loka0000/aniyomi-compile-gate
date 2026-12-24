package eu.kanade.tachiyomi.ui.player.settings

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.content.getSystemService

/**
 * Which network the order of the lists belongs to. He keeps one order on Wi-Fi and another on mobile
 * data, because the server that answers fast at home is not the one that answers fast on a phone
 * network. With no network at all the last one he was on is used, and before that Wi-Fi, so the list
 * still has an order to read instead of falling back to nothing.
 */
object OrderNetwork {

    const val WIFI = "wifi"
    const val MOBILE = "mobile"

    /** The key the order is stored under right now: the active network, else the last one known. */
    fun key(context: Context, preferences: PlayerPreferences): String = when (transport(context)) {
        NetworkCapabilities.TRANSPORT_WIFI -> WIFI
        NetworkCapabilities.TRANSPORT_CELLULAR -> MOBILE
        else -> preferences.lastOrderNetwork().get().ifBlank { WIFI }
    }

    /**
     * What carries the connection right now, or null when nothing does. A device that refuses the
     * question is treated the same as one with no network rather than taking the app down with it.
     */
    private fun transport(context: Context): Int? = runCatching {
        val manager = context.getSystemService<ConnectivityManager>() ?: return@runCatching null
        val network = manager.activeNetwork ?: return@runCatching null
        val capabilities = manager.getNetworkCapabilities(network) ?: return@runCatching null
        when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkCapabilities.TRANSPORT_WIFI
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkCapabilities.TRANSPORT_CELLULAR
            else -> null
        }
    }.getOrNull()
}
