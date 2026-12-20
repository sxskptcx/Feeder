package com.example.feeder.feed

/**
 * Pure-JVM UI state contract for the normal feed and progressive Refeed.
 *
 * Refeed updates per platform: the current video keeps playing, the visible
 * feed stays non-empty, pages ahead drop on each generation bump, and a small
 * update chip is shown while the Refeed is pending.
 */
object RefeedUiPolicy {

    /** Cold start with zero candidates may show loading; a Refeed keeps feed items. */
    fun shouldShowInitialLoading(feedSize: Int, refeedInProgress: Boolean): Boolean =
        feedSize <= 0

    /** Refeed must leave existing visible feed items non-empty. */
    fun feedStaysVisibleAfterRefeed(
        feedSizeBeforeRequest: Int,
        visibleAfterRequest: Int,
    ): Boolean = feedSizeBeforeRequest <= 0 || visibleAfterRequest > 0

    /** Skeleton placeholders are hidden while a Refeed generation is pending. */
    fun allowSkeletonPlaceholders(feedSize: Int, refeedInProgress: Boolean): Boolean =
        feedSize > 0 && !refeedInProgress

    /** Normal feed never shows the pool status line; debug overlay owns stats. */
    fun showPoolStatusInNormalFeed(): Boolean = false

    /**
     * A lightweight status chip is allowed ONLY while a manual Refeed or
     * Menu-change regeneration is in progress; the normal feed stays clean.
     */
    fun shouldShowUpdateChip(
        refeedRequested: Boolean,
        refeedPending: Boolean,
    ): Boolean = refeedRequested || refeedPending

    /**
     * Drop pages ahead of the pager as soon as ANY healthy platform commits a
     * new generation, not only after every platform finishes. Each progressive
     * commit bumps the generation, so edited Menu settings become visible
     * immediately without waiting for slow platforms.
     */
    fun shouldDropPagesAhead(
        refeedRequested: Boolean,
        generationBefore: Long,
        currentGeneration: Long,
    ): Boolean = refeedRequested && currentGeneration > generationBefore
}
