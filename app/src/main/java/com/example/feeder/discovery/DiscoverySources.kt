package com.example.feeder.discovery

/**
 * Live-verified YouTube discovery endpoints (probed on Galaxy Z Fold 6).
 *
 * Primary: direct keyless YouTube InnerTube WEB search
 * (`POST https://www.youtube.com/youtubei/v1/search?prettyPrint=false`).
 * Backups: live Piped & Invidious instances used only when InnerTube fails.
 */
object DiscoverySources {

    const val YOUTUBE_INNERTUBE_SEARCH_URL =
        "https://www.youtube.com/youtubei/v1/search?prettyPrint=false"

    /** Live-verified keyless Piped API backup instances. */
    val PIPED_BASES = listOf(
        "https://api.piped.private.coffee",
        "https://pipedapi.ducks.party",
    )

    fun pipedBaseFor(endpointId: String): String? = when (endpointId) {
        "piped-1" -> PIPED_BASES.getOrNull(0)
        "piped-2" -> PIPED_BASES.getOrNull(1)
        else -> null
    }

    /** Live-verified keyless Invidious backup instances. */
    val INVIDIOUS_BASES = listOf(
        "https://yt.chocolatemoo53.com",
        "https://invidious.f5.si",
    )

    fun invidiousBaseFor(endpointId: String): String? = when (endpointId) {
        "invidious-1" -> INVIDIOUS_BASES.getOrNull(0)
        "invidious-2" -> INVIDIOUS_BASES.getOrNull(1)
        else -> null
    }
}
