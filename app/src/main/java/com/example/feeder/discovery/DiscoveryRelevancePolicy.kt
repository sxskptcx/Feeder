package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem

/**
 * Pure-JVM relevance gate for menu-share results.
 *
 * Menu-derived queries promise videos about the selected menu topic. Search
 * engines and archives sometimes return off-topic drift; a candidate surfaced
 * by a menu query must mention at least one meaningful topic token in its
 * title, creator or description. Free/exploration share results are not gated.
 * Provenance (discoveryQuery) is deliberately excluded from the haystack so a
 * query containing the topic can never self-validate an off-topic video.
 */
object DiscoveryRelevancePolicy {

    private val TOKEN_SPLIT = Regex("[^\\p{L}\\p{N}]+")
    private val STOP_WORDS = setOf(
        "the", "and", "for", "with", "from", "into", "that", "this", "your",
        "you", "are", "was", "were", "how", "why", "what", "best", "top",
        "video", "videos", "shorts", "short", "clips", "clip", "tutorial",
        "guide", "explained", "gameplay", "documentary", "history", "review",
        "series", "full", "episode", "part", "new", "latest", "popular",
        "viral", "trending", "niche", "obscure", "rare", "similar", "more",
        "like", "amateur", "behind", "scenes",
    )

    fun topicTokens(topic: String): List<String> =
        TOKEN_SPLIT.split(topic.lowercase())
            .map { it.trim() }
            .filter { it.length >= 2 }
            .filter { it !in STOP_WORDS }
            .distinct()

    /**
     * True when [item]'s title/creator/description mentions a meaningful token
     * of [menuTopic]. A topic whose tokens are all stop words/short symbols is
     * not gated (returns true) so a proper-noun-less item cannot starve.
     */
    fun matchesMenuTopic(item: FeedItem, menuTopic: String): Boolean {
        val tokens = topicTokens(menuTopic)
        if (tokens.isEmpty()) return true
        if (!hasSubstantiveMetadata(item)) return true
        val haystack = listOf(item.title, item.creator, item.description)
            .joinToString(" ")
            .lowercase()
        if (haystack.isBlank()) return false
        return tokens.any { token -> haystack.contains(token) }
    }

    /**
     * URL-only discovery surfaces (Instagram search results, TikTok search
     * results) have no page metadata until playback. Their topic relevance is
     * enforced by the search query that surfaced them; treat placeholder
     * metadata as unverifiable and pass it instead of starving those sources.
     */
    fun hasSubstantiveMetadata(item: FeedItem): Boolean {
        if (item.description.isNotBlank()) return true
        val title = item.title.trim()
        if (title.isBlank()) return false
        val creator = item.creator.trim()
        if (title.equals("Instagram reel", ignoreCase = true) ||
            title.equals("Instagram post", ignoreCase = true) ||
            creator.equals("Instagram", ignoreCase = true) && title.startsWith("Instagram")
        ) {
            return false
        }
        if (title.equals("TikTok video", ignoreCase = true) ||
            Regex("""^TikTok by @[A-Za-z0-9_.]+$""").matches(title)
        ) {
            return false
        }
        return true
    }
}
