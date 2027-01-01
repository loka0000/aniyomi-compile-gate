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

    /**
     * The browser the automatic bypass presents to a site it looks after, so the manual window earns
     * its clearance with the same one. The window used to present the WebView's own agent while every
     * request after it presented another, and a clearance is tied to the browser that earned it: a
     * site he solved by hand challenged again on the next request. It is asked with the url the
     * window is about to open, so a site with its own browser gets its own, not another site's.
     * Empty until the app sets it.
     */
    @Volatile
    var browserUserAgent: ((HttpUrl?) -> String?)? = null
}
