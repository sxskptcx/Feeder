package com.example.feeder.feed

import com.example.feeder.storage.FeedItem

/**
 * Phase 2.7.1 - bounds the feed's in-memory footprint while keeping pager
 * indices stable.
 *
 * The visible feed is append-only for the whole session, so items behind the
 * current page can never disappear from the list without shifting indices.
 * Instead, pages more than [KEEP_BEHIND] behind are "compacted": their large
 * strings (descriptions up to 4000 chars, thumbnail URLs) are dropped, their
 * resolved stream is released, and a lightweight tombstone keeps id/pageUrl/
 * title. If the user scrolls back that far, the page re-resolves on demand.
 *
 * Pure JVM so the window arithmetic and idempotence are unit-tested.
 */
object FeedMemoryPolicy {

    /** Pages kept fully in memory behind the settled page. */
    const val KEEP_BEHIND = 24

    /** First index that may be pruned, given the settled page. */
    fun cutoff(currentPage: Int, size: Int, keepBehind: Int = KEEP_BEHIND): Int {
        if (size <= 0) return 0
        val page = currentPage.coerceIn(0, size - 1)
        return (page - keepBehind.coerceAtLeast(0)).coerceAtLeast(0)
    }

    fun shouldCompact(item: FeedItem): Boolean =
        !item.pruned && (item.description.isNotEmpty() || item.thumbnailUrl.isNotEmpty())

    fun compact(item: FeedItem): FeedItem =
        if (item.pruned) item else item.copy(description = "", thumbnailUrl = "", pruned = true)

    fun isCompacted(item: FeedItem): Boolean = item.pruned

    /**
     * Incremental prune plan: compacts indices in
     * `[prunedThrough, cutoff)` and reports every page URL whose resolved
     * stream can be released.
     */
    data class Compaction(
        val items: List<FeedItem>,
        val prunedUrls: List<String>,
        val prunedThrough: Int,
    )

    fun plan(
        items: List<FeedItem>,
        currentPage: Int,
        prunedThrough: Int,
        keepBehind: Int = KEEP_BEHIND,
    ): Compaction {
        val from = prunedThrough.coerceAtLeast(0)
        val cutoff = cutoff(currentPage, items.size, keepBehind)
        if (cutoff <= from) return Compaction(items, emptyList(), from)
        val updated = items.toMutableList()
        val urls = ArrayList<String>(cutoff - from)
        var changed = false
        for (index in from until cutoff) {
            val item = updated[index]
            urls += item.pageUrl
            if (shouldCompact(item)) {
                updated[index] = compact(item)
                changed = true
            }
        }
        return Compaction(if (changed) updated else items, urls, cutoff)
    }
}
