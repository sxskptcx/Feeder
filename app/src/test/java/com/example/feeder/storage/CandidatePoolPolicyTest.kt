package com.example.feeder.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CandidatePoolPolicyTest {

    private fun item(
        id: Long,
        url: String = "https://example.com/$id",
        played: Boolean = false,
        rejected: Boolean = false,
    ) = FeedItem(
        id = id,
        pageUrl = url,
        source = "YOUTUBE",
        title = "item $id",
        creator = "creator",
        durationSec = 10,
        played = played,
        rejected = rejected,
    )

    @Test
    fun `assignNewIds deduplicates existing and incoming and resets flags`() {
        val existing = listOf(
            item(1, "https://example.com/a", played = true),
            item(5, "https://example.com/b", rejected = true),
        )
        val incoming = listOf(
            item(0, "https://example.com/a"),
            item(0, "https://example.com/c", played = true, rejected = true),
            item(0, "https://example.com/c"),
            item(0, "https://example.com/d"),
        )
        val assigned = CandidatePoolPolicy.assignNewIds(existing, incoming)
        assertEquals(listOf(6L, 7L), assigned.map { it.id })
        assertEquals(
            listOf("https://example.com/c", "https://example.com/d"),
            assigned.map { it.pageUrl },
        )
        assertTrue(assigned.none { it.played || it.rejected })
    }

    @Test
    fun `mergeAndPrune deduplicates and preserves existing order`() {
        val existing = listOf(item(1, "https://example.com/a"), item(2, "https://example.com/b"))
        val incoming = listOf(
            item(3, "https://example.com/b"),
            item(4, "https://example.com/c"),
            item(5, "https://example.com/c"),
        )
        val merged = CandidatePoolPolicy.mergeAndPrune(existing, incoming, maxRows = 100)
        assertEquals(listOf(1L, 2L, 4L), merged.map { it.id })
        assertEquals(1200, CandidatePoolPolicy.MAX_ROWS)
    }

    @Test
    fun `pruning drops oldest rejected first then oldest played and keeps unplayed`() {
        val rows = listOf(
            item(1, played = true),
            item(2, rejected = true),
            item(3, played = true),
            item(4, rejected = true),
            item(5),
            item(6),
            item(7),
            item(8, played = true),
            item(9),
            item(10),
        )
        // Need to drop 3: both rejected rows (2, 4) then oldest played (1).
        val pruned = CandidatePoolPolicy.mergeAndPrune(rows, emptyList(), maxRows = 7)
        assertEquals(listOf(3L, 5L, 6L, 7L, 8L, 9L, 10L), pruned.map { it.id })
        assertFalse(pruned.any { it.rejected })
        assertEquals(5, pruned.count { !it.played })
    }

    @Test
    fun `hard cap is honoured even when every row is unplayed`() {
        val rows = (1L..10L).map { item(it) }
        val pruned = CandidatePoolPolicy.mergeAndPrune(rows, emptyList(), maxRows = 4)
        assertEquals(4, pruned.size)
        assertEquals(listOf(7L, 8L, 9L, 10L), pruned.map { it.id })
    }
}
