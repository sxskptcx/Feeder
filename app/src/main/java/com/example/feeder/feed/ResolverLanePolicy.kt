package com.example.feeder.feed

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** Two physically isolated resolver lanes: HTTP never waits behind yt-dlp. */
enum class ResolverLane {
    /** TikWM/TikTok page, FxTwitter/X, Reddit v.redd.it HLS — pure HTTP. */
    FAST,
    /** YouTube, Instagram, rare fallbacks — embedded Python/QuickJS yt-dlp. */
    YTDLP,
}

/** Smaller rank = higher priority. */
enum class ResolvePriority(val rank: Int) {
    VISIBLE(0),
    NEXT(1),
    AHEAD(2),
    BEHIND(3),
    BACKGROUND(4),
}

/** Pure-JVM policy for lane assignment, priority ordering, windows and timeouts. */
object ResolverLanePolicy {
    const val FAST_CONCURRENCY: Int = 4
    const val YTDLP_CONCURRENCY: Int = 2

    /** Active/visible page hard timeout (~7-8 s), then skip/fallback smoothly. */
    const val VISIBLE_TIMEOUT_MS: Long = 8_000L
    /** Background prefetch cap (~10-12 s). */
    const val PREFETCH_TIMEOUT_MS: Long = 12_000L

    const val WINDOW_BEHIND: Int = 1
    const val WINDOW_AHEAD: Int = 4

    /**
     * Bug 3: YouTube InnerTube player retries. Interactive card resolution
     * (visible / next / ahead / behind) must NEVER stall the initial swap on
     * 10 sequential HTTP 403 preflight retries — it falls back to yt-dlp after
     * a short cap, while background prefetch keeps the longer retry budget.
     */
    const val INTERACTIVE_PLAYER_URL_ATTEMPTS: Int = 3
    const val BACKGROUND_PLAYER_URL_ATTEMPTS: Int = 10

    fun maxPlayerUrlAttempts(priority: ResolvePriority): Int =
        if (priority == ResolvePriority.BACKGROUND) {
            BACKGROUND_PLAYER_URL_ATTEMPTS
        } else {
            INTERACTIVE_PLAYER_URL_ATTEMPTS
        }

    fun laneFor(url: String): ResolverLane {
        val lower = url.lowercase()
        return when {
            lower.contains("reddit.com", ignoreCase = true) ||
                lower.contains("redd.it", ignoreCase = true) ||
                lower.contains("x.com/", ignoreCase = true) ||
                lower.contains("twitter.com/", ignoreCase = true) ||
                lower.contains("tiktok.com/", ignoreCase = true) -> ResolverLane.FAST
            lower.contains("youtube.com/", ignoreCase = true) ||
                lower.contains("youtu.be/", ignoreCase = true) ||
                lower.contains("instagram.com/", ignoreCase = true) -> ResolverLane.YTDLP
            else -> ResolverLane.YTDLP
        }
    }

    fun priorityForDistance(distance: Int): ResolvePriority = when {
        distance == 0 -> ResolvePriority.VISIBLE
        distance < 0 -> if (distance >= -WINDOW_BEHIND) {
            ResolvePriority.BEHIND
        } else {
            ResolvePriority.BACKGROUND
        }
        distance == 1 -> ResolvePriority.NEXT
        distance <= 3 -> ResolvePriority.AHEAD
        distance <= WINDOW_AHEAD -> ResolvePriority.AHEAD
        else -> ResolvePriority.BACKGROUND
    }

    fun priorityFor(currentIndex: Int, targetIndex: Int): ResolvePriority =
        priorityForDistance(targetIndex - currentIndex)

    fun withinWindow(currentIndex: Int, targetIndex: Int): Boolean {
        val distance = targetIndex - currentIndex
        return distance in -WINDOW_BEHIND..WINDOW_AHEAD
    }

    fun shouldCancelStale(currentIndex: Int, targetIndex: Int): Boolean =
        !withinWindow(currentIndex, targetIndex)

    /** tv_samsung yt-dlp fallback needs ~11-14 s for EJS on-device. */
    const val YOUTUBE_YTDLP_TIMEOUT_MS: Long = 16_000L

    fun timeoutFor(priority: ResolvePriority, pageUrl: String? = null): Long {
        val base = when (priority) {
            ResolvePriority.VISIBLE -> VISIBLE_TIMEOUT_MS
            else -> PREFETCH_TIMEOUT_MS
        }
        val lower = pageUrl.orEmpty().lowercase()
        return if (lower.contains("youtube.com/") || lower.contains("youtu.be/")) {
            maxOf(base, YOUTUBE_YTDLP_TIMEOUT_MS)
        } else {
            base
        }
    }
}

/**
 * Small cancellable priority permit gate (FIFO within the same priority).
 * Used once per resolver lane so the visible page always jumps ahead of
 * off-screen prefetch jobs and cancellation removes queued waiters cleanly.
 */
class PriorityPermitLane(
    private val maxPermits: Int,
    val name: String = "lane",
) {
    private val lock = Any()
    private var active = 0
    private var sequence = 0L
    private val queue = ArrayList<Waiter>()

    private data class Waiter(
        val priority: Int,
        val seq: Long,
        val continuation: CancellableContinuation<Unit>,
    )

    val activeCount: Int get() = synchronized(lock) { active }
    val queuedCount: Int get() = synchronized(lock) { queue.size }

    suspend fun <T> withPermit(priority: Int, block: suspend () -> T): T {
        acquire(priority)
        try {
            return block()
        } finally {
            release()
        }
    }

    private suspend fun acquire(priority: Int) {
        suspendCancellableCoroutine<Unit> { continuation ->
            synchronized(lock) {
                if (active < maxPermits.coerceAtLeast(1)) {
                    active++
                    continuation.resume(Unit)
                } else {
                    val waiter = Waiter(priority, sequence++, continuation)
                    queue += waiter
                    continuation.invokeOnCancellation {
                        synchronized(lock) { queue.remove(waiter) }
                    }
                }
            }
        }
    }

    private fun release() {
        var toResume: CancellableContinuation<Unit>? = null
        synchronized(lock) {
            while (queue.isNotEmpty()) {
                val next = queue.minWithOrNull(
                    compareBy<Waiter> { it.priority }.thenBy { it.seq },
                ) ?: break
                queue.remove(next)
                if (next.continuation.isActive) {
                    toResume = next.continuation
                    break
                }
            }
            if (toResume == null) active = (active - 1).coerceAtLeast(0)
        }
        toResume?.resume(Unit)
    }
}
