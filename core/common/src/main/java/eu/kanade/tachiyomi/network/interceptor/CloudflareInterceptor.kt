package eu.kanade.tachiyomi.network.interceptor

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.core.content.ContextCompat
import eu.kanade.tachiyomi.network.AndroidCookieJar
import eu.kanade.tachiyomi.network.AutoInterceptors
import eu.kanade.tachiyomi.util.system.isOutdated
import eu.kanade.tachiyomi.util.system.toast
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import java.io.IOException
import java.util.concurrent.CountDownLatch

class CloudflareInterceptor(
    private val context: Context,
    private val cookieManager: AndroidCookieJar,
    defaultUserAgentProvider: () -> String,
) : WebViewInterceptor(context, defaultUserAgentProvider) {

    private val executor = ContextCompat.getMainExecutor(context)

    override fun shouldIntercept(response: Response): Boolean {
        if (response.code !in ERROR_CODES) return false
        val body = runCatching { response.peekBody(16 * 1024).string() }.getOrDefault("")
        // A hard block - a refusal by geo, IP or rate, or a maintenance page - is not a challenge:
        // no window solves it, and this interceptor deletes the clearance before it tries. Tested
        // before anything else, so a challenge string elsewhere on a block page cannot pull it into
        // the WebView path. The automatic bypass makes the same decision; this interceptor is
        // installed before it, so without this it overrode that decision and the caller saw an
        // IOException instead of the site's own 403.
        if (HARD_BLOCK_MARKERS.any { body.contains(it, ignoreCase = true) }) return false
        // The Server header alone proves nothing: it says Cloudflare fronts the site, not that this
        // page is solvable. Only the page's own markers are evidence of a challenge.
        return CHALLENGE_MARKERS.any { body.contains(it) }
    }

    /**
     * A challenge is solved in a browser, so only a page is worth one. A refused picture or video is
     * refused for its own reason: opening a browser for it removes the site's clearance and breaks
     * the session that was working, which is what left the lists without their posters.
     */
    override fun shouldIntercept(request: Request, response: Response): Boolean {
        return request.isChallengePage() && shouldIntercept(response)
    }

    override fun intercept(chain: Interceptor.Chain, request: Request, response: Response): Response {
        try {
            response.close()
            cookieManager.remove(request.url, COOKIE_NAMES, 0)
            val oldCookie = cookieManager.get(request.url)
                .firstOrNull { it.name == "cf_clearance" }
            // One fingerprint for the site: the window presents the browser the app's own requests
            // present, so the clearance it earns is presented afterwards by the same browser and not
            // by a stranger holding it.
            val browserRequest = request.withBrowserUserAgent()
            resolveWithWebView(browserRequest, oldCookie)

            // Solved by hand: keep the clearance the same way the automatic bypass keeps its own.
            AutoInterceptors.afterManualBypass?.invoke(browserRequest.url, browserRequest.header("User-Agent"))

            return chain.proceed(browserRequest)
        }
        // Because OkHttp's enqueue only handles IOExceptions, wrap the exception so that
        // we don't crash the entire app
        catch (e: CloudflareBypassException) {
            throw IOException(context.stringResource(MR.strings.information_cloudflare_bypass_failure), e)
        } catch (e: Exception) {
            throw IOException(e)
        }
    }

    /** The request as the browser would send it, which is the browser the window presents. */
    private fun Request.withBrowserUserAgent(): Request {
        // The bypass's own browser first, the WebView's only when the app has not set one: the
        // clearance this window earns is presented by every request after it, and a clearance
        // belongs to the browser that earned it.
        val agent = runCatching { AutoInterceptors.browserUserAgent?.invoke(url) }.getOrNull()
            ?: runCatching { WebSettings.getDefaultUserAgent(context) }.getOrNull()
            ?: return this
        if (header("User-Agent") == agent) return this
        return newBuilder().header("User-Agent", agent).build()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun resolveWithWebView(originalRequest: Request, oldCookie: Cookie?) {
        // We need to lock this thread until the WebView finds the challenge solution url, because
        // OkHttp doesn't support asynchronous interceptors.
        val latch = CountDownLatch(1)

        var webview: WebView? = null

        var challengeFound = false
        var cloudflareBypassed = false
        var isWebViewOutdated = false

        val origRequestUrl = originalRequest.url.toString()
        val headers = parseHeaders(originalRequest.headers)

        executor.execute {
            webview = createWebView(originalRequest)

            webview?.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    fun isCloudFlareBypassed(): Boolean {
                        return cookieManager.get(origRequestUrl.toHttpUrl())
                            .firstOrNull { it.name == "cf_clearance" }
                            .let { it != null && it != oldCookie }
                    }

                    if (isCloudFlareBypassed()) {
                        cloudflareBypassed = true
                        latch.countDown()
                    }

                    if (url == origRequestUrl && !challengeFound) {
                        // The first request didn't return the challenge, abort.
                        latch.countDown()
                    }
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) {
                        if (error.errorCode in ERROR_CODES) {
                            // Found the Cloudflare challenge page.
                            challengeFound = true
                        } else {
                            // Unlock thread, the challenge wasn't found.
                            latch.countDown()
                        }
                    }
                }
            }

            webview?.loadUrl(origRequestUrl, headers)
        }

        latch.awaitFor30Seconds()

        executor.execute {
            if (!cloudflareBypassed) {
                isWebViewOutdated = webview?.isOutdated() == true
            }

            webview?.run {
                stopLoading()
                destroy()
            }
        }

        // Throw exception if we failed to bypass Cloudflare
        if (!cloudflareBypassed) {
            // Prompt user to update WebView if it seems too outdated
            if (isWebViewOutdated) {
                context.toast(MR.strings.information_webview_outdated, Toast.LENGTH_LONG)
            }

            throw CloudflareBypassException()
        }
    }
}

private val ERROR_CODES = listOf(403, 503)

/** The page's own evidence that it is a challenge a browser window can solve. */
private val CHALLENGE_MARKERS = listOf("__cf_chl", "cf_chl_opt", "challenges.cloudflare.com")

/** The page's own evidence that it is a hard block, which no browser can solve. */
private val HARD_BLOCK_MARKERS = listOf(
    "Sorry, you have been blocked",
    "cf-error-details",
    "Error 1020",
    "Access denied",
)
private val COOKIE_NAMES = listOf("cf_clearance")

private class CloudflareBypassException : Exception()
