package com.lagradost.cloudstream3.network

import android.util.Log
import android.webkit.CookieManager
import androidx.annotation.AnyThread
import com.lagradost.cloudstream3.mvvm.debugWarning
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.nicehttp.Requests.Companion.await
import com.lagradost.nicehttp.cookies
import eu.kanade.tachiyomi.cloudstream.CloudStreamCloudflare
import eu.kanade.tachiyomi.network.interceptor.isChallengeCandidate
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * CloudStream's Cloudflare interceptor, copied so the two providers in his repository that reach for
 * it keep their third tier.
 *
 * It solves a challenge in a WebView and re-sends the request with the cookies that come out of it.
 * The WebView work itself ([WebViewResolver]) is part of CloudStream's library and comes in with the
 * artifact; this class is the piece that lives in CloudStream's app module.
 */
@AnyThread
class CloudflareKiller : Interceptor {
    companion object {
        const val TAG = "CloudflareKiller"
        private val ERROR_CODES = listOf(403, 503)
        private val CLOUDFLARE_SERVERS = listOf("cloudflare-nginx", "cloudflare")
        fun parseCookieMap(cookie: String): Map<String, String> {
            return cookie.split(";").associate {
                // Two parts, not all of them: a session cookie is very often base64 with "=" padding,
                // and splitting on every "=" cut it in half - so the bridge sent half a session and
                // a provider that had been working went blank or asked him to sign in again.
                val split = it.split("=", limit = 2)
                (split.getOrNull(0)?.trim() ?: "") to (split.getOrNull(1)?.trim() ?: "")
            }.filter { it.key.isNotBlank() && it.value.isNotBlank() }
        }
    }

    val savedCookies: MutableMap<String, Map<String, String>> = mutableMapOf()

    /** The client the re-sent request goes through, where CloudStream would have used its shared one. */
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /**
     * Gets the headers with cookies, webview user agent included!
     */
    fun getCookieHeaders(url: String): Headers {
        val userAgentHeaders = WebViewResolver.webViewUserAgent?.let {
            mapOf("user-agent" to it)
        } ?: emptyMap()

        return getHeaders(userAgentHeaders, savedCookies[URI(url).host] ?: emptyMap())
    }

    override fun intercept(chain: Interceptor.Chain): Response = runBlocking {
        val request = chain.request()

        // What an earlier solve kept for this host. It is presented first, but it is not trusted: a
        // cf_clearance lives hours at most and this cache lives as long as the app, so a challenge
        // coming back means it is spent - it is dropped here and the same request goes through the
        // solve path below, instead of handing the provider the challenge page as its answer.
        savedCookies[request.url.host]?.let { cached ->
            val retried = runCatching { proceed(request, cached) }.getOrNull()
            if (retried != null && !isChallengeResponse(request, retried)) return@runBlocking retried
            savedCookies.remove(request.url.host)
            retried?.close()
        }

        when (val cookies = savedCookies[request.url.host]) {
            null -> {
                val response = chain.proceed(request)
                if (!isChallengeResponse(request, response)) {
                    return@runBlocking response
                } else {
                    // The app's own pass first: one clearance store, one browser per site and the panel
                    // he has already seen. CloudStream's own WebView is what is left when that fails.
                    // The retry goes through this class's own client, because a chain may be proceeded
                    // exactly once, and it presents what the pass earned: the clearance from the
                    // cookie store and the browser that earned it. Re-sending with an empty cookie jar
                    // and the app's own agent asked the site a question it had already answered, and
                    // what came back was the challenge page, which then looked like the page.
                    val solvedAgent = CloudStreamCloudflare.solve?.invoke(request.url.toString())
                    if (solvedAgent != null) {
                        val clearance = getWebViewCookie(request.url.toString())
                        if (clearance != null && clearance.contains("cf_clearance")) {
                            val retried = runCatching {
                                client.newCall(
                                    request.newBuilder()
                                        .header("User-Agent", solvedAgent)
                                        .header("Cookie", clearance)
                                        .build(),
                                ).await()
                            }.getOrNull()
                            // A challenge is not an answer: it falls through to the fallback below.
                            if (retried != null && CloudStreamCloudflare.isChallenge?.invoke(retried) == false) {
                                Log.d(TAG, "The app's pass solved cloudflare: ${request.url}")
                                return@runBlocking retried
                            }
                            retried?.close()
                        }
                    }
                    response.close()
                    bypassCloudflare(request)?.let {
                        Log.d(TAG, "Succeeded bypassing cloudflare: ${request.url}")
                        return@runBlocking it
                    }
                }
            }
            else -> {
                return@runBlocking proceed(request, cookies)
            }
        }

        debugWarning({ true }) { "Failed cloudflare at: ${request.url}" }
        return@runBlocking chain.proceed(request)
    }

    /**
     * Whether this response is a challenge the app's pass should be asked about.
     *
     * It used to be CloudStream's own test here - a 403 or a 503 behind a Cloudflare server header -
     * and that missed the case this app already knows about: a site that serves its challenge as an
     * ordinary 200 page. A bridge provider was being handed that page as if it were the answer, and
     * the app's pass was never asked, because the response was not an error.
     *
     * The media is excluded before anything reads a body: the app's test looks at the start of the
     * page, and that must never sit in front of a video or a stream being read.
     */
    private fun isChallengeResponse(request: Request, response: Response): Boolean {
        if (!request.isChallengeCandidate()) return false
        // A ranged request is a stream being read, not a page: never a challenge, whatever it says.
        if (request.header("Range") != null) return false
        val appTest = CloudStreamCloudflare.isChallenge
        if (appTest != null) return appTest(response)
        // Nothing installed the app's own test: CloudStream's condition is all there is to go on.
        return response.header("Server") in CLOUDFLARE_SERVERS && response.code in ERROR_CODES
    }

    private fun getWebViewCookie(url: String): String? {
        return safe {
            CookieManager.getInstance()?.getCookie(url)
        }
    }

    /**
     * Returns true if the cf cookies were successfully fetched from the CookieManager
     * Also saves the cookies.
     */
    private fun trySolveWithSavedCookies(request: Request): Boolean {
        return getWebViewCookie(request.url.toString())?.let { cookie ->
            cookie.contains("cf_clearance").also { solved ->
                if (solved) savedCookies[request.url.host] = parseCookieMap(cookie)
            }
        } ?: false
    }

    private suspend fun proceed(request: Request, cookies: Map<String, String>): Response {
        val userAgentMap = WebViewResolver.getWebViewUserAgent()?.let {
            mapOf("user-agent" to it)
        } ?: emptyMap()

        val headers = getHeaders(request.headers.toMap() + userAgentMap, cookies + request.cookies)
        return client.newCall(
            request.newBuilder()
                .headers(headers)
                .build(),
        ).await()
    }

    private suspend fun bypassCloudflare(request: Request): Response? {
        val url = request.url.toString()

        if (!trySolveWithSavedCookies(request)) {
            Log.d(TAG, "Loading webview to solve cloudflare for ${request.url}")
            WebViewResolver(
                Regex(".^"),
                userAgent = null,
                useOkhttp = false,
                additionalUrls = listOf(Regex(".")),
            ).resolveUsingWebView(
                url,
            ) {
                trySolveWithSavedCookies(request)
            }
        }

        val cookies = savedCookies[request.url.host] ?: return null
        return proceed(request, cookies)
    }
}
