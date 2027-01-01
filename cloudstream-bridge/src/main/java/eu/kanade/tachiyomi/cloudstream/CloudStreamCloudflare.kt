package eu.kanade.tachiyomi.cloudstream

import okhttp3.Response

/**
 * The way a bridge provider's challenge reaches the app's own Cloudflare pass.
 *
 * A provider that uses CloudStream's own Cloudflare interceptor solves its challenge in that
 * interceptor's WebView, which knows nothing about the app's pass: a second clearance store, a second
 * browser per site and a second window. The app installs its own solver here, and the interceptor asks
 * it first - so the bridge and the extension sources share one clearance store and one browser per
 * site, which is what a site ties its clearance to.
 */
object CloudStreamCloudflare {

    /**
     * Answers the browser the app's own pass earned the clearance with for this address, or null
     * when it did not solve it. The caller presents that browser and the clearance it left in the
     * cookie store: a site ties a clearance to the browser that earned it, so the app's own agent
     * with that cookie is a stranger and gets a fresh challenge instead of the page.
     */
    @Volatile
    var solve: ((url: String) -> String?)? = null

    /** Whether a response is the challenge page rather than the page that was asked for. */
    @Volatile
    var isChallenge: ((response: Response) -> Boolean)? = null
}
