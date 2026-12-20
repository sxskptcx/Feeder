package com.example.feeder.discovery

/**
 * Pure-JVM rolling Instagram reel backlog.
 *
 * Discovery surfaces are index-dependent and intermittently throttled. Freshly
 * discovered public reel/tv URLs are appended (deduped by canonical URL) so a
 * later Refeed can still fill Instagram's quota from the backlog while fresh
 * surfaces are unavailable. Display/playback uses the standard resolver; the
 * backlog stores only public page URLs/metadata discovered normally.
 */
object InstagramBacklogPolicy {

    const val MAX_ENTRIES: Int = 300

    fun merge(
        existing: List<String>,
        incoming: List<String>,
        cap: Int = MAX_ENTRIES,
    ): List<String> {
        val limit = cap.coerceAtLeast(0)
        if (limit == 0) return emptyList()
        val out = LinkedHashSet<String>()
        for (url in incoming) {
            val canonical = canonical(url) ?: continue
            out += canonical
            if (out.size >= limit) return out.toList()
        }
        for (url in existing) {
            val canonical = canonical(url) ?: continue
            out += canonical
            if (out.size >= limit) break
        }
        return out.toList()
    }

    /**
     * Normalizes public /reel/, /tv/ and (video-search-probed) /p/ URLs with a
     * trailing slash. /p/ posts are admitted only when they came from a video
     * search surface; non-video photos are silently quarantined downstream.
     */
    fun canonical(raw: String): String? {
        val match = Regex(
            """instagram\.com/(reel|tv|p)/([A-Za-z0-9_-]+)""",
            RegexOption.IGNORE_CASE,
        ).find(raw.trim()) ?: return null
        val shape = match.groupValues[1].lowercase()
        val code = match.groupValues[2]
        return "https://www.instagram.com/$shape/$code/"
    }
}
