package com.lagradost.cloudstream3.network

import com.lagradost.cloudstream3.USER_AGENT
import okhttp3.Headers
import okhttp3.Headers.Companion.toHeaders

private val DEFAULT_HEADERS = mapOf("user-agent" to USER_AGENT)

/**
 * Set headers > Set cookies > Default headers, as CloudStream's own helper does it.
 *
 * Copied with [CloudflareKiller], which calls it: the original lives in CloudStream's app module
 * beside code that builds its HTTP client, and this is only the header merge.
 */
fun getHeaders(
    headers: Map<String, String>,
    cookie: Map<String, String>,
): Headers {
    val cookieMap = if (cookie.isNotEmpty()) {
        mapOf(
            "Cookie" to cookie.entries.joinToString(" ") { "${it.key}=${it.value};" },
        )
    } else {
        mapOf()
    }
    val tempHeaders = (DEFAULT_HEADERS + headers + cookieMap)
    return tempHeaders.toHeaders()
}
