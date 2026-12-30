package eu.kanade.tachiyomi.data.cloudflare

import eu.kanade.tachiyomi.network.interceptor.isChallengeCandidate
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Sits in front of the manual bypass: a page that comes back with a Cloudflare challenge is solved
 * quietly by [CloudflareBypass] and sent once more.
 *
 * Everything but the media itself is attempted. A picture, a video or a sound file is refused for its
 * own reason and a browser cannot solve it, so those are handed straight back - but a JSON body or an
 * API call is exactly where most sites put their challenge, and it is attempted.
 *
 * Everything here is best effort. When the site cannot be solved quietly, the challenge response is
 * returned untouched, so CloudflareInterceptor handles it exactly the way it always has.
 */
class AutoCloudflareInterceptor : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        // One browser per site: every request to a site this bypass looks after presents the browser
        // the challenge is solved in, so the site never sees a second visitor with the same cookie.
        val request = CloudflareBypass.withBrowserUserAgent(chain.request())
        val response = chain.proceed(request)

        if (!request.isChallengeCandidate()) return response
        // A ranged request is a stream being read, not a page: the video and the cast keep the path
        // they have always had, whatever the link looks like.
        if (request.header("Range") != null) return response
        if (!CloudflareBypass.shouldRunOn(request.url.host)) return response
        if (!CloudflareBypass.isChallenge(response)) return response

        if (!CloudflareBypass.solveBlocking(request.url, request.header("User-Agent"))) {
            return response
        }

        response.close()
        return chain.proceed(CloudflareBypass.withBrowserUserAgent(request))
    }
}
