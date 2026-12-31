package com.example.feeder.discovery

/**
 * Live-verified YouTube discovery endpoint.
 *
 * Primary: direct keyless YouTube InnerTube WEB search
 * (`POST https://www.youtube.com/youtubei/v1/search?prettyPrint=false`).
 * The legacy Piped/Invidious backup helpers were removed with the dead
 * `fetchYoutubeBackup` path; search-engine fallback lives in PlatformFetchers.
 */
object DiscoverySources {
    const val YOUTUBE_INNERTUBE_SEARCH_URL =
        "https://www.youtube.com/youtubei/v1/search?prettyPrint=false"
}
