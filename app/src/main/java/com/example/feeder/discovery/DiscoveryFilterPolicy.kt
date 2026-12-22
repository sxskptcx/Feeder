package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.StoredAppSettings

/** Snapshot of the two user-controlled discovery filters. */
data class DiscoveryFilterSettings(
    val hideRedditNsfw: Boolean = true,
    val hideAiGenerated: Boolean = false,
) {
    companion object {
        fun from(settings: StoredAppSettings): DiscoveryFilterSettings =
            DiscoveryFilterSettings(
                hideRedditNsfw = settings.hideRedditNsfw,
                hideAiGenerated = settings.hideAiGenerated,
            )
    }
}

/**
 * Pure queue-filtering rules for the user-controlled NSFW (Reddit only) and
 * AI-generated toggles. Used both at discovery ingestion and when refreshing
 * the live unplayed queue/upcoming feed rows in place.
 *
 *  - AI filter applies to all 5 platforms via [AiContentFilterPolicy].
 *  - NSFW filter applies ONLY to Reddit via [RedditNsfwPolicy].
 *  - When Reddit NSFW is allowed, the surviving queue is bounded by
 *    [RedditNsfwPolicy.MAX_REDDIT_NSFW_RATIO] and never has two NSFW Reddit
 *    items back-to-back.
 *  - [protectedCount] leading rows (the currently playing/played head of a
 *    live feed) are always preserved untouched.
 */
object DiscoveryFilterPolicy {

    fun allows(item: FeedItem, settings: DiscoveryFilterSettings): Boolean {
        if (settings.hideAiGenerated && AiContentFilterPolicy.isAiGenerated(item)) return false
        if (settings.hideRedditNsfw && RedditNsfwPolicy.isNsfw(item)) return false
        return true
    }

    fun filterQueue(
        items: List<FeedItem>,
        settings: DiscoveryFilterSettings,
        protectedCount: Int = 0,
    ): List<FeedItem> {
        if (items.isEmpty()) return items
        val protectedSize = protectedCount.coerceIn(0, items.size)

        // Pass 1: per-item metadata/hash filter, preserving protected head.
        val firstPass = ArrayList<FeedItem>(items.size)
        val protectedFlags = BooleanArray(items.size)
        for ((index, item) in items.withIndex()) {
            if (index < protectedSize) {
                firstPass += item
                protectedFlags[firstPass.lastIndex] = true
                continue
            }
            if (settings.hideAiGenerated && AiContentFilterPolicy.isAiGenerated(item)) continue
            if (settings.hideRedditNsfw && RedditNsfwPolicy.isNsfw(item)) continue
            firstPass += item
        }
        if (settings.hideRedditNsfw) return firstPass

        // Pass 2: NSFW allowed on Reddit -> enforce ratio cap + no adjacency.
        val redditCount = firstPass.count { it.source.equals("REDDIT", ignoreCase = true) }
        if (redditCount == 0) return firstPass
        val allowedNsfw = RedditNsfwPolicy.capFor(redditCount)
        val out = ArrayList<FeedItem>(firstPass.size)
        var usedNsfw = 0
        var lastKeptNsfw = false
        for ((index, item) in firstPass.withIndex()) {
            val isProtected = protectedFlags.getOrElse(index) { false }
            if (!item.source.equals("REDDIT", ignoreCase = true)) {
                out += item
                lastKeptNsfw = false
                continue
            }
            val nsfw = RedditNsfwPolicy.isNsfw(item)
            if (!nsfw) {
                out += item
                lastKeptNsfw = false
                continue
            }
            if (isProtected) {
                out += item
                usedNsfw++
                lastKeptNsfw = true
                continue
            }
            if (usedNsfw < allowedNsfw && !lastKeptNsfw) {
                out += item
                usedNsfw++
                lastKeptNsfw = true
            }
            // else: over ratio cap or would be back-to-back NSFW Reddit rows.
        }
        return out
    }

    fun filterQueue(
        items: List<FeedItem>,
        hideRedditNsfw: Boolean,
        hideAiGenerated: Boolean,
        protectedCount: Int = 0,
    ): List<FeedItem> = filterQueue(
        items = items,
        settings = DiscoveryFilterSettings(hideRedditNsfw, hideAiGenerated),
        protectedCount = protectedCount,
    )

    /** Filters only rows after [protectedHead], preserving that head in place. */
    fun filterUpcoming(
        protectedHead: List<FeedItem>,
        upcoming: List<FeedItem>,
        settings: DiscoveryFilterSettings,
    ): List<FeedItem> {
        if (upcoming.isEmpty()) return upcoming
        val combined = filterQueue(
            items = protectedHead + upcoming,
            settings = settings,
            protectedCount = protectedHead.size,
        )
        return combined.drop(protectedHead.size)
    }
}
