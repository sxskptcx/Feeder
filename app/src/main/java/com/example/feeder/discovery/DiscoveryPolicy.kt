package com.example.feeder.discovery

import kotlin.random.Random

/**
 * Pure planning helpers for discovery: rolling buffer sizing, weighted slot
 * allocation, and randomized archive time windows. Kept Android-free so they
 * can be unit-tested on the JVM.
 */
object DiscoveryPolicy {

    /**
     * Pool contract (see [PoolQuotaPolicy]):
     *  - Target [HIGH_WATER_MARK] = 100 unplayed candidates split by
     *    normalized source weights (default equal = 20/20/20/20/20).
     *  - Refill starts whenever an active source is below its quota or the
     *    active total drops below [LOW_WATER_MARK] (~90).
     *  - A fill computes exact per-source deficits and fills all of them; the
     *    old 60/100/60 trap that stopped at 60-99 unplayed is gone.
     */
    const val LOW_WATER_MARK = PoolQuotaPolicy.LOW_WATER_MARK
    const val HIGH_WATER_MARK = PoolQuotaPolicy.TOTAL
    const val BATCH_SIZE = PoolQuotaPolicy.TOTAL

    /** Number of slots a worker run should request to reach the 100 target. */
    fun batchSizeFor(unplayedCount: Int): Int {
        val room = HIGH_WATER_MARK - unplayedCount.coerceAtLeast(0)
        if (room <= 0) return 0
        return minOf(BATCH_SIZE, room)
    }

    /**
     * Allocates [totalNeeded] slots across [weights] proportionally, rounding
     * down then giving the remainder to the highest-weight sources in stable
     * order. Returns zero-valued entries for all sources.
     */
    fun allocateSlots(
        totalNeeded: Int,
        weights: Map<String, Int>,
    ): Map<String, Int> {
        val raw = linkedMapOf<String, Int>()
        if (totalNeeded <= 0 || weights.isEmpty()) {
            weights.keys.forEach { raw[it] = 0 }
            return raw
        }
        val totalWeight = weights.values.sum()
        if (totalWeight <= 0) {
            weights.keys.forEach { raw[it] = 0 }
            return raw
        }
        for ((source, weight) in weights) {
            raw[source] = (totalNeeded.toLong() * weight / totalWeight).toInt().coerceAtLeast(0)
        }
        var allocated = raw.values.sum()
        val remainder = totalNeeded - allocated
        if (remainder > 0) {
            val sorted = weights.entries.sortedWith(
                compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key },
            )
            for (index in 0 until remainder) {
                val source = sorted[index % sorted.size].key
                raw[source] = (raw[source] ?: 0) + 1
            }
            allocated = raw.values.sum()
        }
        return raw
    }

    /** Earliest archive timestamp sampled for Reddit discovery: 2018-01-01 UTC.
     * Reddit's native v.redd.it video hosting launched in 2017; sampling 2015-
     * 2016 windows returned posts that can never have reddit_video media. */
    const val ARCHIVE_MIN_EPOCH_SEC = 1_514_764_800L

    /**
     * Picks a random time window in the Reddit archive. Half the time samples
     * the recent 30 days (fresh uploads), half samples the deep archive
     * (2018 -> 30 days ago, when native Reddit video hosting existed), so
     * old/low-popularity videos are equally possible.
     * Returns `afterSec to beforeSec` with `afterSec < beforeSec <= nowSec`.
     */
    fun randomArchiveWindow(
        nowSec: Long,
        random: Random,
    ): Pair<Long, Long> {
        val safeNow = maxOf(nowSec, ARCHIVE_MIN_EPOCH_SEC + 86_400L)
        val latest = safeNow - random.nextLong(60L * 60L) // avoid unindexed last hour
        val maxWindow = (latest - ARCHIVE_MIN_EPOCH_SEC).coerceAtLeast(1L)
        val windowMin = 6L * 60L * 60L
        val windowMax = 7L * 24L * 60L * 60L
        val span = (windowMax - windowMin).coerceAtLeast(0L)
        val randomWindow = windowMin + if (span > 0) random.nextLong(span + 1) else 0L
        val window = randomWindow.coerceAtMost(maxWindow)

        val recentCutoff = safeNow - 30L * 24L * 60L * 60L
        val canUseRecent = recentCutoff > ARCHIVE_MIN_EPOCH_SEC + window && latest > recentCutoff
        val useRecent = canUseRecent && random.nextBoolean()
        val lower: Long
        val upper: Long
        if (useRecent) {
            // Uniform sample over the last 30 days (fresh uploads).
            lower = recentCutoff
            upper = latest
        } else {
            // Uniform sample over the whole deep archive (2015 -> 30 days ago).
            lower = ARCHIVE_MIN_EPOCH_SEC + window
            upper = maxOf(lower + 1, minOf(recentCutoff, latest))
        }
        val range = (upper - lower).coerceAtLeast(1L)
        val before = lower + random.nextLong(range)
        val after = maxOf(ARCHIVE_MIN_EPOCH_SEC, before - window)
        return after to before
    }
}
