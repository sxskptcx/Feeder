package com.example.feeder.discovery

/**
 * Pure-JVM wall-clock and request budget rules for discovery fetches.
 *
 * One slow source must never hold up the others: every source job gets its own
 * bounded deadline and per-request timeouts derived from the remaining budget.
 */
object FetchBudgetPolicy {

    const val CONNECT_TIMEOUT_MS: Int = 3_500
    const val READ_TIMEOUT_MS: Int = 7_000

    /** Target per-source wall-clock budget (~10-15 s) for background fills. */
    const val SOURCE_DEADLINE_MS: Long = 15_000L

    /** Hard cap for any source or fill round in background fills. */
    const val HARD_DEADLINE_MS: Long = 20_000L

    /**
     * Interactive Refeed wall budget (Bug 3): the visible update chip/spinner
     * must never block behind the slowest or dead source for 10-30 s. Slow
     * top-ups and retries continue in background fills after the Refeed.
     */
    const val REFEED_HARD_DEADLINE_MS: Long = 9_000L

    /** Round 2+ is skipped when the remaining overall fill budget is below this. */
    const val MIN_FETCH_BUDGET_MS: Long = 4_000L

    const val MAX_CONCURRENCY: Int = 6
    const val MAX_ATTEMPTS_WHEN_EMPTY: Int = 2
    const val MAX_ATTEMPTS_WHEN_UNDER_QUOTA: Int = 2

    data class Budget(
        val deadlineMs: Long,
        val connectTimeoutMs: Int,
        val readTimeoutMs: Int,
        val maxConcurrency: Int,
        val maxAttempts: Int,
    )

    fun forSource(
        source: String,
        nowMs: Long,
        deadlineOverrideMs: Long? = null,
    ): Budget {
        val deadline = (deadlineOverrideMs ?: sourceDeadlineMs(source))
            .coerceIn(1_000L, HARD_DEADLINE_MS)
        return Budget(
            deadlineMs = deadline,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            readTimeoutMs = READ_TIMEOUT_MS,
            maxConcurrency = concurrencyFor(source),
            maxAttempts = maxAttemptsFor(source),
        )
    }

    fun sourceDeadlineMs(source: String): Long = when (source.uppercase()) {
        // Reddit provider chain and X video validation run concurrently with
        // fast sources (which commit in ~3-5 s). Bounds keep the perceived
        // Refeed wall within the 8-15 s targets even when a login-walled source
        // is slow: legacy 15-19 s deadlines let Instagram alone hold the fill.
        "REDDIT" -> 12_000L
        // X's non-video rate needs a bounded resolve window beyond search;
        // still well inside the 20 s overall fill cap.
        "X" -> 13_000L
        "INSTAGRAM" -> 8_000L
        "YOUTUBE" -> 10_000L
        // Two tag/Yahoo chunks plus a retry need more than the legacy 8 s
        // single-pass window; still bounded by the 20 s overall fill cap.
        "TIKTOK" -> 15_000L
        else -> 8_000L
    }

    /**
     * Per-source blocking deadline for an interactive Refeed (Bug 3): every
     * source gets a short wall budget so the first batch surfaces fast and the
     * Refeed completes without waiting on a slow/dead platform's retry loops.
     */
    fun refeedSourceDeadlineMs(source: String): Long = when (source.uppercase()) {
        "YOUTUBE" -> 6_000L
        "REDDIT" -> 8_000L
        "X" -> 9_000L
        "TIKTOK" -> 8_000L
        "INSTAGRAM" -> 6_000L
        else -> 6_000L
    }

    /** Rounds allowed per source during an interactive Refeed (single bounded pass). */
    fun refeedMaxRounds(source: String): Int = 1

    fun concurrencyFor(source: String): Int = when (source.uppercase()) {
        "YOUTUBE" -> 4
        "REDDIT" -> 2
        "X" -> 3
        "INSTAGRAM" -> 6
        "TIKTOK" -> 2
        else -> 2
    }

    fun maxAttemptsFor(source: String): Int = when (source.uppercase()) {
        "YOUTUBE" -> 2
        "REDDIT" -> 3
        "X" -> 2
        "INSTAGRAM" -> 2
        "TIKTOK" -> 2
        else -> 2
    }

    fun remainingMs(deadlineAtMs: Long, nowMs: Long): Long =
        (deadlineAtMs - nowMs).coerceAtLeast(0L)

    fun deadlineFrom(nowMs: Long, budget: Budget): Long = nowMs + budget.deadlineMs

    /** True once the quota is met: stop fetching immediately. */
    fun shouldExit(accepted: Int, quota: Int, deadlineAtMs: Long, nowMs: Long): Boolean =
        accepted >= quota.coerceAtLeast(0) || nowMs >= deadlineAtMs

    /**
     * Retry when the previous attempt produced nothing or left a quota deficit,
     * bounded by [Budget.maxAttempts]. Throttled attempts (429) are retried
     * only if there is time left; they never grow into permanent locks.
     */
    fun shouldRetry(
        attempt: Int,
        yield: Int,
        quota: Int,
        throttled: Boolean,
        deadlineAtMs: Long,
        nowMs: Long,
        maxAttempts: Int = MAX_ATTEMPTS_WHEN_EMPTY,
    ): Boolean {
        if (nowMs >= deadlineAtMs) return false
        if (yield >= quota && quota > 0) return false
        if (attempt >= maxAttempts.coerceAtLeast(1)) return false
        if (throttled && remainingMs(deadlineAtMs, nowMs) < 500L) return false
        return yield <= 0 || yield < quota
    }

    /**
     * Timeout for one request, shrunk to the remaining source budget so a
     * late request cannot outlive its source job.
     */
    fun requestTimeouts(
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        deadlineAtMs: Long,
        nowMs: Long,
    ): Pair<Int, Int> {
        val remaining = remainingMs(deadlineAtMs, nowMs).toInt()
        if (remaining <= 0) return 0 to 0
        val connect = minOf(connectTimeoutMs.coerceAtLeast(100), remaining).coerceAtLeast(100)
        val read = minOf(readTimeoutMs.coerceAtLeast(100), remaining).coerceAtLeast(100)
        return connect to read
    }
}
