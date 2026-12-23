package eu.kanade.tachiyomi.network

import okhttp3.HttpUrl
import okhttp3.Interceptor

/**
 * An interceptor the app fills in when it starts, so a feature that lives outside this module can
 * see a site's own answer. It sits behind the manual Cloudflare bypass, so it sees the challenge
 * response first and the manual bypass only sees what it hands back. Empty until the app sets it.
 */
object AutoInterceptors {
    @Volatile
    var beforeCloudflare: Interceptor? = null

    /**
     * Called after the manual bypass has solved a site, with the site's url and the user agent its
     * WebView presented. Lets the app keep that clearance the same way it keeps its own. Empty until
     * the app sets it.
     */
    @Volatile
    var afterManualBypass: ((HttpUrl, String?) -> Unit)? = null
}
