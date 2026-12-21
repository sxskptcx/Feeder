package com.example.feeder.feed

/**
 * Slice 8 - pure-JVM rules for the feed's prefetch window.
 *
 * The feed keeps a bounded number of validated pages ahead of the settled page
 * and shows skeleton placeholders while those pages resolve. Semantic candidate
 * embedding is only useful for candidates that can be served next, so the ONNX
 * drain is gated to an open prefetch window and foreground state.
 */
object PrefetchPolicy {

    /**
     * Validated pages kept ahead of the current page. Matches the resolver
     * priority window [current - 1, current + 4] so prefetch jobs are never
     * immediately cancelled as stale.
     */
    const val AHEAD = 4

    /** Best curated candidates considered for semantic embedding ahead of the pager. */
    const val SEMANTIC_WINDOW = 24

    /** Size of the feed (resolved + in-flight slots) needed from [currentPage]. */
    fun targetSize(currentPage: Int, ahead: Int = AHEAD): Int =
        currentPage.coerceAtLeast(0) + 1 + ahead.coerceAtLeast(0)

    /** True while the resolved feed has fewer pages than the prefetch target. */
    fun needsItems(feedSize: Int, currentPage: Int, ahead: Int = AHEAD): Boolean =
        feedSize.coerceAtLeast(0) < targetSize(currentPage, ahead)

    /**
     * Skeleton placeholder pages to reserve at the end of the pager while the
     * resolver works. Bounded by the open window, available candidates, and
     * [ahead] so placeholders never outlive a starved pool.
     */
    fun placeholderSlots(
        feedSize: Int,
        currentPage: Int,
        availableCandidates: Int,
        ahead: Int = AHEAD,
    ): Int {
        if (availableCandidates <= 0) return 0
        val need = targetSize(currentPage, ahead) - feedSize.coerceAtLeast(0)
        if (need <= 0) return 0
        return minOf(need, availableCandidates, ahead.coerceAtLeast(0))
    }

    /**
     * ONNX candidate draining is allowed only while foregrounded, with queued
     * work, and while the prefetch window is open. Full windows and background
     * state do zero embedding work.
     */
    fun shouldDrainSemantics(
        feedSize: Int,
        currentPage: Int,
        pending: Int,
        foreground: Boolean,
        ahead: Int = AHEAD,
    ): Boolean = foreground && pending > 0 && needsItems(feedSize, currentPage, ahead)
}
