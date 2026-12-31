package com.example.feeder.discovery

import com.example.feeder.preference.MenuMatcher
import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.StoredMenuItem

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
private val TIKTOK_GENERIC_TITLE_REGEX = Regex("""^TikTok by @[A-Za-z0-9_.]+$""")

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

    /**
     * Explicit menu-match strength for one fetched item (0..1). Only the
     * video's own title/creator/description are checked against the user's
     * menu topics with the same token-boundary & specificity weights used by
     * curation; discovery provenance is never used to self-validate.
     */
    private val REDDIT_SUBREDDIT_REGEX = Regex("""reddit\.com/r/([A-Za-z0-9_]+)""", RegexOption.IGNORE_CASE)

    private fun subredditFor(item: FeedItem): String =
        if (item.source.equals("REDDIT", ignoreCase = true)) {
            REDDIT_SUBREDDIT_REGEX.find(item.pageUrl)?.groupValues?.getOrNull(1).orEmpty()
        } else {
            ""
        }

    fun menuMatchScore(item: FeedItem, menuItems: List<StoredMenuItem>): Double {
        if (menuItems.isEmpty()) return 0.0
        val text = listOf(item.title, item.creator, item.description, subredditFor(item))
            .filter { it.isNotBlank() }
            .joinToString(" ")
        if (text.isBlank()) return 0.0
        return MenuMatcher.score(text, menuItems).coerceIn(0.0, 1.0)
    }

    /**
     * How well a platform's fetched batch matches the current menu (0..1).
     * Combines hit rate (how many items mention a menu topic) with average
     * match strength. URL-only placeholder metadata naturally scores low until
     * it can be substantively matched; that is honest, not hidden.
     */
    fun menuMatchQuality(items: List<FeedItem>, menuItems: List<StoredMenuItem>): Double {
        if (items.isEmpty() || menuItems.isEmpty()) return 0.0
        var matched = 0
        var total = 0.0
        for (item in items) {
            val score = menuMatchScore(item, menuItems)
            if (score > 0.0) matched++
            total += score
        }
        val count = items.size.coerceAtLeast(1)
        val rate = matched.toDouble() / count
        val average = (total / count).coerceIn(0.0, 1.0)
        return (0.6 * rate + 0.4 * average).coerceIn(0.0, 1.0)
    }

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
    fun matchesMenuTopic(
        item: FeedItem,
        menuTopic: String,
        requireMetadata: Boolean = false,
    ): Boolean {
        val tokens = topicTokens(menuTopic)
        if (tokens.isEmpty()) return true
        if (!requireMetadata && !hasSubstantiveMetadata(item)) return true
        val haystack = listOf(item.title, item.creator, item.description, subredditFor(item))
            .joinToString(" ")
            .lowercase()
        if (haystack.isBlank()) return false
        return tokens.any { token ->
            if (haystack.contains(token)) return@any true
            // Allow simple singular/plural variants ("Cars" topic matches a
            // tweet that only says "car"; "Games" matches "game").
            if (token.length >= 4) {
                if (token.endsWith("s") && haystack.contains(token.dropLast(1))) {
                    return@any true
                }
                if (!token.endsWith("s") && haystack.contains(token + "s")) {
                    return@any true
                }
            }
            // Stem/prefix-aware match ("nature" matches "natural"/"naturally").
            if (RedditDiscoveryPolicy.matchQuery(token, haystack).matched) return@any true
            false
        }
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
            TIKTOK_GENERIC_TITLE_REGEX.matches(title)
        ) {
            return false
        }
        return true
    }
}
