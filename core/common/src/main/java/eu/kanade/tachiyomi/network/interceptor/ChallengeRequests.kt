package eu.kanade.tachiyomi.network.interceptor

import okhttp3.Request

/** The extensions a path can end with and still be a page a browser can be opened for. */
private val PAGE_EXTENSIONS = listOf(".html", ".htm", ".php", ".asp", ".aspx", ".jsp", ".do")

/** A media file. The bypass is never pointed at one: a browser cannot solve a video's refusal. */
private val MEDIA_EXTENSIONS = listOf(
    ".mp4", ".mkv", ".webm", ".m4v", ".mov", ".avi", ".ts", ".m4s", ".m3u8", ".mpd",
    ".mp3", ".m4a", ".aac", ".ogg", ".opus", ".flac", ".wav",
    ".jpg", ".jpeg", ".png", ".webp", ".gif", ".avif", ".bmp",
)

/**
 * Whether a request is a page. A Cloudflare challenge is solved in a browser, and a browser is only
 * ever opened for a page: a picture, a video, an audio file or a JSON body is refused for its own
 * reason, and opening a browser for it solves nothing while costing the session the site had given.
 *
 * The answer comes from what the request says it accepts first, and from the shape of the path when
 * it says nothing useful.
 */

/**
 * Whether the automatic bypass may attempt this request.
 *
 * Everything is a candidate except the media itself: a picture, a video or a sound file is refused
 * for its own reason and a browser cannot talk the site out of it, so those are never touched - the
 * video and the cast keep the path they have always had. A JSON body or an API call is attempted:
 * that is where most sites put their challenge, and refusing to look there is what made the bypass
 * miss the sites it was written for.
 */
fun Request.isChallengeCandidate(): Boolean {
    val accept = header("Accept").orEmpty().lowercase()
    if (accept.contains("image/") || accept.contains("video/") || accept.contains("audio/")) {
        return false
    }
    val name = url.encodedPath.lowercase().substringAfterLast('/')
    if (MEDIA_EXTENSIONS.any { name.endsWith(it) }) return false
    return true
}

fun Request.isChallengePage(): Boolean {
    val accept = header("Accept").orEmpty().lowercase()
    if (accept.contains("image/") ||
        accept.contains("video/") ||
        accept.contains("audio/") ||
        accept.contains("application/json") ||
        accept.contains("application/octet-stream")
    ) {
        return false
    }
    val name = url.encodedPath.lowercase().substringAfterLast('/')
    val dot = name.lastIndexOf('.')
    if (dot > 0 && dot < name.length - 1) {
        return PAGE_EXTENSIONS.any { name.endsWith(it) }
    }
    // A path with no extension is a page, and so is one that says it takes html or anything.
    return accept.isEmpty() ||
        accept.contains("text/html") ||
        accept.contains("application/xhtml") ||
        accept.contains("*/*")
}
