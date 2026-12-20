package com.example.feeder.feed

/**
 * Pure state transition for removing a page that failed at runtime.
 *
 * The failed page must leave the visible list in the same synchronous state
 * update that drops its stream (never after a suspending quarantine write),
 * otherwise a cancelled playback-error effect can leave a page in the pager
 * without a resolved stream (black spinner + URL forever).
 */
object FeedFailurePolicy {

    data class Removal<T>(
        val remaining: List<T>,
        val targetPage: Int,
    )

    fun <T> planRemoval(
        items: List<T>,
        isFailed: (T) -> Boolean,
    ): Removal<T>? {
        val index = items.indexOfFirst(isFailed)
        if (index < 0) return null
        val remaining = items.toMutableList().also { it.removeAt(index) }
        val target = index.coerceAtMost((remaining.size - 1).coerceAtLeast(0))
        return Removal(remaining, target)
    }
}
