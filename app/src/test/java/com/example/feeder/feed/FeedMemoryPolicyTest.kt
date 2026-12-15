package com.example.feeder.feed

import com.example.feeder.storage.FeedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Bounded feed memory: window arithmetic, incremental pruning, stable identity. */
class FeedMemoryPolicyTest {

    private fun item(id: Long, description: String = "", thumbnail: String = "") = FeedItem(
        id = id,
        pageUrl = "https://example.com/$id",
        source = "YOUTUBE",
        title = "video $id",
        creator = "creator",
        durationSec = 60,
        thumbnailUrl = thumbnail,
        description = description,
    )

    @Test
    fun `cutoff keeps a window behind the settled page`() {
        assertEquals(0, FeedMemoryPolicy.cutoff(currentPage = 0, size = 100))
        assertEquals(0, FeedMemoryPolicy.cutoff(currentPage = 10, size = 100))
        assertEquals(1, FeedMemoryPolicy.cutoff(currentPage = 25, size = 100))
        assertEquals(75, FeedMemoryPolicy.cutoff(currentPage = 99, size = 100))
        // Empty / out-of-range pages clamp instead of throwing.
        assertEquals(0, FeedMemoryPolicy.cutoff(currentPage = 5, size = 0))
        assertEquals(0, FeedMemoryPolicy.cutoff(currentPage = -3, size = 10))
        assertEquals(6, FeedMemoryPolicy.cutoff(currentPage = 999, size = 10, keepBehind = 3))
    }

    @Test
    fun `plan prunes incrementally and reports released streams`() {
        val items = (0L..40L).map { item(it, description = "d".repeat(100), thumbnail = "t$it") }
        val first = FeedMemoryPolicy.plan(items, currentPage = 30, prunedThrough = 0)
        assertEquals(6, first.prunedThrough)
        assertEquals(items.take(6).map { it.pageUrl }, first.prunedUrls)
        assertTrue(first.items.subList(0, 6).all { it.pruned && it.description.isEmpty() && it.thumbnailUrl.isEmpty() })
        assertFalse(first.items[6].pruned)
        // Identity fields survive so the pager and re-resolution still work.
        assertEquals(items[0].id, first.items[0].id)
        assertEquals(items[0].pageUrl, first.items[0].pageUrl)
        assertEquals(items[0].title, first.items[0].title)

        val second = FeedMemoryPolicy.plan(first.items, currentPage = 32, prunedThrough = first.prunedThrough)
        assertEquals(8, second.prunedThrough)
        assertEquals(items.subList(6, 8).map { it.pageUrl }, second.prunedUrls)
    }

    @Test
    fun `plan is a no-op when nothing new is behind the window`() {
        val items = (0L..10L).map { item(it, description = "desc") }
        val plan = FeedMemoryPolicy.plan(items, currentPage = 5, prunedThrough = 0)
        assertSame(items, plan.items)
        assertTrue(plan.prunedUrls.isEmpty())
        assertEquals(0, plan.prunedThrough)
        // Re-running at the same page never repeats work.
        val again = FeedMemoryPolicy.plan(items, currentPage = 5, prunedThrough = 5)
        assertSame(items, again.items)
        assertEquals(5, again.prunedThrough)
    }

    @Test
    fun `already pruned items are not compacted again`() {
        val pruned = FeedMemoryPolicy.compact(item(1, description = "desc", thumbnail = "t"))
        val items = listOf(pruned) + (2L..30L).map { item(it, description = "d") }
        // Index 0 is behind the window: its stream pointer is released once,
        // but the tombstone itself is left untouched (no double compaction).
        val plan = FeedMemoryPolicy.plan(items, currentPage = 30, prunedThrough = 0)
        assertSame(pruned, plan.items[0])
        assertTrue(pruned.pageUrl in plan.prunedUrls)
        // Once the index has been processed, it is never reported again.
        val again = FeedMemoryPolicy.plan(plan.items, currentPage = 30, prunedThrough = plan.prunedThrough)
        assertSame(plan.items, again.items)
        assertTrue(again.prunedUrls.isEmpty())
    }

    @Test
    fun `items without heavy fields still release their stream`() {
        val items = (0L..40L).map { item(it) }
        val plan = FeedMemoryPolicy.plan(items, currentPage = 30, prunedThrough = 0)
        assertSame(items, plan.items)
        assertEquals(items.take(6).map { it.pageUrl }, plan.prunedUrls)
        assertFalse(plan.items[0].pruned)
    }

    @Test
    fun `compact is idempotent and marks the tombstone`() {
        val original = item(7, description = "long text", thumbnail = "thumb")
        val once = FeedMemoryPolicy.compact(original)
        val twice = FeedMemoryPolicy.compact(once)
        assertSame(once, twice)
        assertTrue(FeedMemoryPolicy.isCompacted(once))
        assertTrue(once.description.isEmpty())
        assertTrue(once.thumbnailUrl.isEmpty())
        assertFalse(FeedMemoryPolicy.shouldCompact(once))
    }
}
