package com.example.feeder.feed

import com.example.feeder.storage.FeedItem
import kotlin.random.Random

/**
 * Pure ordering helpers for the feed session.
 *
 * Discovery inserts candidates source-by-source (YouTube, Reddit, X, ...), so
 * storage order is grouped by platform. The UI must never replay that raw
 * order: each session gets a randomized, source-balanced order while keeping
 * every already-visible item at its index (append-only infinite scroll).
 */
object FeedOrdering {

    /** Soft cap on consecutive items from the same source when alternatives exist. */
    private const val MAX_CONSECUTIVE_SAME_SOURCE = 2

    /**
     * Shuffles [items] within each source and interleaves sources using a
     * weighted draw proportional to remaining counts. Every input item is
     * returned exactly once. Avoids long same-source runs unless only one
     * source remains.
     */
    fun shuffleAndInterleave(
        items: List<FeedItem>,
        random: Random = Random.Default,
    ): List<FeedItem> {
        if (items.isEmpty()) return emptyList()
        val queues = items
            .groupBy { it.source }
            .mapValues { (_, sourceItems) -> sourceItems.shuffled(random).toMutableList() }
            .toMutableMap()
        val result = ArrayList<FeedItem>(items.size)
        var lastSource: String? = null
        var runLength = 0

        while (result.size < items.size) {
            val available = queues.filterValues { it.isNotEmpty() }.keys
            if (available.isEmpty()) break
            val nonRepeating = if (runLength >= MAX_CONSECUTIVE_SAME_SOURCE) {
                available.filter { it != lastSource }
            } else {
                available.toList()
            }
            val pool = if (nonRepeating.isNotEmpty()) nonRepeating else available.toList()
            val orderedPool = pool.sorted() // deterministic iteration for tests/seeds
            val totalWeight = orderedPool.sumOf { queues.getValue(it).size }
            var pick = random.nextInt(totalWeight)
            var chosen = orderedPool.last()
            for (source in orderedPool) {
                val weight = queues.getValue(source).size
                if (pick < weight) {
                    chosen = source
                    break
                }
                pick -= weight
            }
            val item = queues.getValue(chosen).removeAt(0)
            result += item
            if (chosen == lastSource) {
                runLength++
            } else {
                lastSource = chosen
                runLength = 1
            }
        }
        return result
    }

    /**
     * Appends newly discovered items after an existing live session without
     * reordering the existing prefix (pager indices stay stable). New items
     * are deduplicated by pageUrl, shuffled/interleaved, and rotated if needed
     * so they do not start with the same source the session ended on.
     */
    fun appendMixed(
        existing: List<FeedItem>,
        fresh: List<FeedItem>,
        random: Random = Random.Default,
    ): List<FeedItem> {
        val known = existing.mapTo(HashSet()) { it.pageUrl }
        val unseen = fresh
            .filter { it.pageUrl !in known }
            .distinctBy { it.pageUrl }
        if (unseen.isEmpty()) return existing
        val mixed = shuffleAndInterleave(unseen, random).toMutableList()
        val lastSource = existing.lastOrNull()?.source
        if (lastSource != null && mixed.size > 1 && mixed.first().source == lastSource) {
            val firstDifferent = mixed.indexOfFirst { it.source != lastSource }
            if (firstDifferent > 0) {
                val item = mixed.removeAt(firstDifferent)
                mixed.add(0, item)
            }
        }
        return existing + mixed
    }
}
