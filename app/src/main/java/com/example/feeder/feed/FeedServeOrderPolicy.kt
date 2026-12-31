package com.example.feeder.feed

/**
 * Keeps asynchronous resolver completions in the weighted source schedule.
 * A fast later candidate may fill the end of the list temporarily, but an
 * earlier reserved candidate is inserted ahead of it when it becomes ready.
 * The settled page and every page behind it are never moved.
 */
object FeedServeOrderPolicy {
    fun insertionIndex(
        feedSize: Int,
        settledPage: Int,
        estimatedPage: Int,
    ): Int {
        val size = feedSize.coerceAtLeast(0)
        val firstMovable = (settledPage + 1).coerceIn(0, size)
        return estimatedPage.coerceIn(firstMovable, size)
    }
}
