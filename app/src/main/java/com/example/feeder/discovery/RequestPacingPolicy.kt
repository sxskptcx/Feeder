package com.example.feeder.discovery

import kotlin.random.Random

/**
 * Pure-JVM pacing rules for discovery requests.
 *
 * Per-request pauses are jittered inside a bounded window so parallel workers
 * and repeated refill rounds do not synchronize on the same throttling cadence.
 * Pacing never delays once the quota is met or the source deadline elapsed.
 */
object RequestPacingPolicy {

    /** Jitter window [0, jitterMs] added to baseMs. Negative inputs clamp to 0. */
    fun jitteredDelayMs(
        baseMs: Long,
        jitterMs: Long = 0L,
        random: Random = Random.Default,
    ): Long {
        val base = baseMs.coerceAtLeast(0L)
        val jitter = jitterMs.coerceAtLeast(0L)
        if (jitter == 0L) return base
        // nextLong(bound) requires bound > 0; +1 makes the upper bound inclusive safely.
        val extra = if (jitter == Long.MAX_VALUE) {
            0L
        } else {
            random.nextLong(jitter + 1L)
        }
        return if (base > Long.MAX_VALUE - extra) Long.MAX_VALUE else base + extra
    }

    /**
     * True only while the source still needs candidates and has time left.
     * Used at every per-request pacing point so quota completion stops work
     * immediately instead of sleeping after the last useful request.
     */
    fun shouldPace(
        produced: Int,
        quota: Int,
        deadlineAtMs: Long?,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (produced >= quota.coerceAtLeast(0)) return false
        if (deadlineAtMs != null && nowMs >= deadlineAtMs) return false
        return true
    }

    /** Deterministic jitter for a fixed hedge/stagger slot without exceeding maxMs. */
    fun boundedJitter(maxMs: Long, random: Random = Random.Default): Long {
        val max = maxMs.coerceAtLeast(0L)
        if (max == 0L) return 0L
        return if (max == Long.MAX_VALUE) random.nextLong(max) else random.nextLong(max + 1L)
    }
}
