package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
import com.example.feeder.storage.TimeRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimeWindowPolicyTest {

    private fun item(id: Int, publishedAt: Long) = FeedItem(
        id = id.toLong(),
        pageUrl = "https://example.com/$id",
        source = "YOUTUBE",
        title = "t$id",
        creator = "c",
        durationSec = 10,
        publishedAt = publishedAt,
    )

    @Test
    fun `cutoff math matches Day Week Month Year windows`() {
        val now = 1_800_000_000_000L
        assertEquals(now - 86_400_000L, TimeRange.DAY.cutoffEpochMs(now))
        assertEquals(now - 7L * 86_400_000L, TimeRange.WEEK.cutoffEpochMs(now))
        assertEquals(now - 30L * 86_400_000L, TimeRange.MONTH.cutoffEpochMs(now))
        assertEquals(now - 365L * 86_400_000L, TimeRange.YEAR.cutoffEpochMs(now))
        assertEquals(0L, TimeRange.ALL.cutoffEpochMs(now))
        assertEquals("All time", TimeRange.ALL.subtitle)
        assertEquals("Past 24 hours", TimeRange.DAY.subtitle)
        assertEquals("Past 7 days", TimeRange.WEEK.subtitle)
        assertEquals("Past 30 days", TimeRange.MONTH.subtitle)
        assertEquals("Past 12 months", TimeRange.YEAR.subtitle)
        assertEquals(TimeRange.YEAR, TimeRange.fromStorage(null))
        assertEquals(TimeRange.DAY, TimeRange.fromStorage("day"))
        assertEquals(TimeRange.ALL, TimeRange.fromStorage("all"))
        assertEquals(TimeRange.YEAR, TimeRange.fromStorage("bogus"))
    }

    @Test
    fun `parses relative ages used by YouTube cards`() {
        val now = 1_800_000_000_000L
        assertEquals(now - 3 * 3_600_000L, TimeWindowPolicy.parseRelativeAgeMs("3 hours ago", now))
        assertEquals(now - 2 * 86_400_000L, TimeWindowPolicy.parseRelativeAgeMs("2 days ago", now))
        assertEquals(now - 4 * 30 * 86_400_000L, TimeWindowPolicy.parseRelativeAgeMs("4 months ago", now))
        assertEquals(now - 2 * 7 * 86_400_000L, TimeWindowPolicy.parseRelativeAgeMs("2w ago", now))
        assertNull(TimeWindowPolicy.parseRelativeAgeMs("", now))
        assertNull(TimeWindowPolicy.parseRelativeAgeMs("LIVE", now))
    }

    @Test
    fun `filters out out-of-window timestamps and counts unknown ages honestly`() {
        val now = 1_800_000_000_000L
        val cutoff = TimeRange.WEEK.cutoffEpochMs(now)
        val items = listOf(
            item(1, now - 1000L), // in window
            item(2, cutoff - 1L), // just older than window
            item(3, 0L), // unknown age
        )
        val result = TimeWindowPolicy.filterByCutoff(items, cutoff)
        assertEquals(listOf(1L, 3L), result.kept.map { it.id })
        assertEquals(1, result.droppedOlder)
        assertEquals(1, result.unknownAge)
        assertTrue(TimeWindowPolicy.isOlderThan(items[1], cutoff))
    }
}
