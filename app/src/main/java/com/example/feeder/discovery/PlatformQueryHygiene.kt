package com.example.feeder.discovery

/**
 * Platform-specific query normalization shared by routing, planning and
 * fetchers. User menu items may use Reddit's `r/name` syntax; non-Reddit
 * platforms must never receive the literal `r/name` token as a search query
 * (it poisons TikTok/Instagram/X/YouTube results). Reddit keeps the original
 * subreddit reference for its scoped slot planner.
 */
internal object PlatformQueryHygiene {
    private val SUBREDDIT_REF = Regex("""(?i)(?<![\p{L}\p{N}])/?r/([A-Za-z0-9_]{2,21})\b""")
    private val WHITESPACE = Regex("\\s+")

    /** Extracts the subreddit name from a bare `r/name` or `/r/name` value. */
    fun managedSubreddit(raw: String): String? {
        val match = Regex("""(?i)^\s*/?r/([A-Za-z0-9_]{2,21})\s*$""").matchEntire(raw)
            ?: return null
        return match.groupValues[1]
    }

    fun isSubredditRef(raw: String): Boolean = managedSubreddit(raw) != null

    /** True when [query] contains a Reddit `r/...` subreddit reference token. */
    fun containsSubredditRef(query: String): Boolean = SUBREDDIT_REF.containsMatchIn(query)

    /**
     * Normalizes [query] for [source]. Reddit keeps `r/name` intact; every
     * other platform strips the prefix ("r/LSD" -> "LSD", "r/videos clips" ->
     * "videos clips") so the searchable topic survives without literal noise.
     */
    fun normalizeForSource(source: String, query: String): String {
        val clean = WHITESPACE.replace(query.trim(), " ")
        if (clean.isEmpty()) return ""
        if (source.equals("REDDIT", ignoreCase = true)) return clean
        if (!containsSubredditRef(clean)) return clean
        return SUBREDDIT_REF.replace(clean) { it.groupValues[1] }
            .trim()
            .let { WHITESPACE.replace(it, " ") }
    }
}
