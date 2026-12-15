package com.example.feeder.feed

import java.net.URLEncoder

/**
 * Chooses the web downloader opened by the long-press "Download" action.
 *
 * Cobalt (https://cobalt.tools) is the universal target: it is open source,
 * ad-free and supports Reddit, X, Instagram and TikTok on its official
 * instance. YouTube downloads are disabled on the official Cobalt instance,
 * so YouTube links go to SaveFrom's ssyoutube shortcut (with a URL-prefilled
 * SaveFrom page as fallback).
 */
object DownloaderPolicy {

    const val COBALT_BASE = "https://cobalt.tools/"

    /** Full downloader URL with the video link prefilled when possible. */
    fun downloaderUrl(pageUrl: String, source: String): String {
        val url = pageUrl.trim()
        if (url.isEmpty()) return COBALT_BASE
        return when (source.trim().uppercase()) {
            "YOUTUBE" -> youtubeDownloaderUrl(url)
            else -> "$COBALT_BASE?u=${encode(url)}"
        }
    }

    private fun youtubeDownloaderUrl(pageUrl: String): String {
        val videoId = YOUTUBE_ID_REGEX.find(pageUrl)?.groupValues?.get(1)
        return if (videoId != null) {
            "https://ssyoutube.com/watch?v=$videoId"
        } else {
            // Not a recognizable video URL: SaveFrom accepts a prefixed URL.
            "https://en.savefrom.net/1/${encode(pageUrl)}.html"
        }
    }

    /** RFC 3986 query-component encoding (`+` is not a space in a URL). */
    fun encode(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private val YOUTUBE_ID_REGEX = Regex(
        """(?:[?&]v=|youtu\.be/|/shorts/|/embed/|/live/)([A-Za-z0-9_-]{11})""",
    )
}
