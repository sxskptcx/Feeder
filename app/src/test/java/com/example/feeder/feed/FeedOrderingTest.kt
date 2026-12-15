package com.example.feeder.feed

import com.example.feeder.storage.FeedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class FeedOrderingTest {

    private fun item(id: Long, source: String) = FeedItem(
        id = id,
        pageUrl = "https://example.com/$source/$id",
        source = source,
        title = "item $id",
        creator = "creator",
        durationSec = 10,
    )

    @Test
    fun `shuffleAndInterleave preserves every item exactly once`() {
        val items = buildList {
            repeat(12) { add(item(it.toLong(), "YOUTUBE")) }
            repeat(7) { add(item(100L + it, "REDDIT")) }
            repeat(5) { add(item(200L + it, "X")) }
        }
        val ordered = FeedOrdering.shuffleAndInterleave(items, Random(42))
        assertEquals(items.size, ordered.size)
        assertEquals(items.map { it.pageUrl }.toSet(), ordered.map { it.pageUrl }.toSet())
    }

    @Test
    fun `balanced pools do not produce long same-source runs`() {
        val items = buildList {
            repeat(10) { add(item(it.toLong(), "YOUTUBE")) }
            repeat(10) { add(item(100L + it, "REDDIT")) }
            repeat(10) { add(item(200L + it, "X")) }
        }
        val ordered = FeedOrdering.shuffleAndInterleave(items, Random(7))
        var run = 1
        var maxRun = 1
        for (index in 1 until ordered.size) {
            if (ordered[index].source == ordered[index - 1].source) {
                run++
                maxRun = maxOf(maxRun, run)
            } else {
                run = 1
            }
        }
        assertTrue("max same-source run was $maxRun", maxRun <= 2)
    }

    @Test
    fun `same seed is deterministic and different seeds vary`() {
        val items = (0 until 20).map { item(it.toLong(), listOf("YOUTUBE", "REDDIT", "X")[it % 3]) }
        val a = FeedOrdering.shuffleAndInterleave(items, Random(99))
        val b = FeedOrdering.shuffleAndInterleave(items, Random(99))
        val c = FeedOrdering.shuffleAndInterleave(items, Random(100))
        assertEquals(a.map { it.pageUrl }, b.map { it.pageUrl })
        assertNotEquals(a.map { it.pageUrl }, c.map { it.pageUrl })
    }

    @Test
    fun `appendMixed keeps the existing prefix stable and deduplicates`() {
        val existing = listOf(item(1, "YOUTUBE"), item(2, "REDDIT"))
        val fresh = listOf(
            item(1, "YOUTUBE"), // duplicate of existing
            item(3, "YOUTUBE"),
            item(3, "YOUTUBE"), // duplicate within batch
            item(4, "REDDIT"),
            item(5, "X"),
        )
        val merged = FeedOrdering.appendMixed(existing, fresh, Random(5))
        assertEquals(existing, merged.take(existing.size))
        assertEquals(merged.size, merged.map { it.pageUrl }.toSet().size)
        assertEquals(5, merged.size)
        assertEquals("REDDIT", merged[1].source)
        assertNotEquals(merged[1].source, merged[2].source)
    }

    @Test
    fun `appendMixed handles empty inputs`() {
        assertTrue(FeedOrdering.appendMixed(emptyList(), emptyList()).isEmpty())
        val single = listOf(item(1, "YOUTUBE"))
        assertEquals(single, FeedOrdering.appendMixed(emptyList(), single))
        assertEquals(single, FeedOrdering.appendMixed(single, emptyList()))
    }

    @Test
    fun `single source input is returned in full`() {
        val items = (0 until 5).map { item(it.toLong(), "TIKTOK") }
        val ordered = FeedOrdering.shuffleAndInterleave(items, Random(1))
        assertEquals(items.size, ordered.size)
        assertTrue(ordered.all { it.source == "TIKTOK" })
    }

    @Test
    fun `appendMixed rotates first fresh source away from session tail`() {
        val existing = listOf(item(1, "YOUTUBE"), item(2, "YOUTUBE"))
        val fresh = listOf(
            item(3, "YOUTUBE"),
            item(4, "YOUTUBE"),
            item(5, "REDDIT"),
            item(6, "X"),
        )
        repeat(20) { seed ->
            val merged = FeedOrdering.appendMixed(existing, fresh, Random(seed))
            assertEquals(existing, merged.take(existing.size))
            assertNotEquals("YOUTUBE", merged[existing.size].source)
            assertEquals(6, merged.size)
        }
    }

    @Test
    fun `no third consecutive item while another source remains`() {
        val items = listOf(
            item(1, "YOUTUBE"), item(2, "YOUTUBE"), item(3, "YOUTUBE"), item(4, "YOUTUBE"),
            item(5, "X"), item(6, "X"), item(7, "REDDIT"), item(8, "REDDIT"),
        )
        repeat(50) { seed ->
            val ordered = FeedOrdering.shuffleAndInterleave(items, Random(seed))
            assertEquals(8, ordered.size)
            var run = 1
            for (i in 1 until ordered.size) {
                if (ordered[i].source == ordered[i - 1].source) {
                    run++
                    if (run >= 3) {
                        val source = ordered[i].source
                        assertTrue(
                            "seed=$seed started a run of $source while alternatives remained",
                            ordered.drop(i).all { it.source == source },
                        )
                    }
                } else {
                    run = 1
                }
            }
        }
    }
}
