package eu.kanade.tachiyomi.cloudstream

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

    /** Answers whether the app's own pass solved the challenge for this address. */
    @Volatile
    var solve: ((url: String) -> Boolean)? = null
}
