package com.example.feeder.feed

/**
 * Pure-JVM UI state contract for the normal feed and transactional Refeed.
 *
 * Refeed is silent: the current video keeps playing, the visible feed stays
 * scrollable and non-empty, and no progress/status/skeleton surface appears.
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
     * Drop pages ahead of the pager only after the staged generation commits,
     * never on the Refeed button press.
     */
    fun shouldDropPagesAhead(
        refeedRequested: Boolean,
        generationBefore: Long,
        currentGeneration: Long,
        refeedPending: Boolean,
    ): Boolean = refeedRequested && !refeedPending && currentGeneration > generationBefore
}
