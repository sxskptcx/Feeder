package com.example.feeder.feed

import java.net.URLEncoder

/**
 * Chooses the web downloader opened by the long-press "Download" action.
 *
 * Cobalt (https://cobalt.tools) is the single target for every platform: it is
 * open source and ad-free. SaveFrom.net was removed (ads, tracking and a
 * third-party redirect); YouTube links now go to Cobalt like everything else,
 * even though the official instance may refuse YouTube without cookies.
 */
object DownloaderPolicy {

    const val COBALT_BASE = "https://cobalt.tools/"

    /** Full downloader URL with the video link prefilled when possible. */
    fun downloaderUrl(pageUrl: String, source: String): String {
        val url = pageUrl.trim()
        if (url.isEmpty()) return COBALT_BASE
        return "$COBALT_BASE?u=${encode(url)}"
    }

    /** RFC 3986 query-component encoding (`+` is not a space in a URL). */
    fun encode(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")
}
