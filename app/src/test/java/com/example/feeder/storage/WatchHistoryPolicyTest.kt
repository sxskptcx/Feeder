package com.example.feeder.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchHistoryPolicyTest {

    private val day = 24L * 60L * 60L * 1000L
    private val now = 1_800_000_000_000L

    private fun record(candidateId: Long, watchedAt: Long, seconds: Int = 10) =
        StoredWatchHistory(
            candidateId = candidateId,
            watchedAt = watchedAt,
            watchDurationSec = seconds,
            completed = false,
        )

    @Test
    fun `none keeps nothing`() {
        val records = listOf(record(1, now), record(2, now - 1000))
        assertTrue(WatchHistoryPolicy.prune(records, WatchHistoryRetention.NONE, now).isEmpty())
    }

    @Test
    fun `week keeps the exact boundary and drops older rows`() {
        val records = listOf(
            record(1, now - 8 * day),
            record(2, now - 7 * day),
            record(3, now - day),
        )
        val pruned = WatchHistoryPolicy.prune(records, WatchHistoryRetention.WEEK, now)
        assertEquals(listOf(2L, 3L), pruned.map { it.candidateId })
    }

    @Test
    fun `month and year use their documented ages`() {
        val records = listOf(record(1, now - 10 * day), record(2, now - 300 * day))
        assertEquals(
            listOf(1L),
            WatchHistoryPolicy.prune(records, WatchHistoryRetention.MONTH, now)
                .map { it.candidateId },
        )
        assertEquals(
            listOf(2L, 1L),
            WatchHistoryPolicy.prune(records, WatchHistoryRetention.YEAR, now)
                .map { it.candidateId },
        )
    }

    @Test
    fun `forever keeps everything but still deduplicates`() {
        val records = listOf(record(1, 10), record(1, 10), record(2, 20))
        val pruned = WatchHistoryPolicy.prune(records, WatchHistoryRetention.FOREVER, now)
        assertEquals(listOf(1L, 2L), pruned.map { it.candidateId })
    }

    @Test
    fun `merge is idempotent and ordered`() {
        val existing = listOf(record(2, 20), record(1, 10))
        val incoming = listOf(record(2, 20), record(3, 30))
        val merged = WatchHistoryPolicy.merge(existing, incoming)
        assertEquals(listOf(1L, 2L, 3L), merged.map { it.candidateId })
    }

    @Test
    fun `future timestamps survive and unusable ones are dropped by finite retention`() {
        val records = listOf(record(1, now + day), record(2, 0), record(3, -5))
        val pruned = WatchHistoryPolicy.prune(records, WatchHistoryRetention.WEEK, now)
        assertEquals(listOf(1L), pruned.map { it.candidateId })
    }

    @Test
    fun `unknown stored values fall back to month`() {
        assertEquals(
            WatchHistoryRetention.MONTH,
            WatchHistoryRetention.fromStorage("something-else"),
        )
        assertEquals(
            WatchHistoryRetention.MONTH,
            WatchHistoryRetention.fromStorage(null),
        )
        assertEquals(
            WatchHistoryRetention.YEAR,
            WatchHistoryRetention.fromStorage("year"),
        )
    }
}
