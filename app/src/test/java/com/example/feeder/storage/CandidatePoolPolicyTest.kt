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
        playedAt: Long = 0,
        rejected: Boolean = false,
    ) = FeedItem(
        id = id,
        pageUrl = url,
        source = "YOUTUBE",
        title = "item $id",
        creator = "creator",
        durationSec = 10,
        played = played,
        playedAt = playedAt,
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
        assertTrue(assigned.none { it.played || it.rejected || it.playedAt != 0L })
    }

    @Test
    fun `mergeAndPrune deduplicates and preserves existing order`() {
        val existing = listOf(item(1, "https://example.com/a"), item(2, "https://example.com/b"))
        val incoming = listOf(
            item(3, "https://example.com/b"),
            item(4, "https://example.com/c"),
            item(5, "https://example.com/c"),
        )
        val merged = CandidatePoolPolicy.mergeAndPrune(existing, incoming)
        assertEquals(listOf(1L, 2L, 4L), merged.map { it.id })
    }

    @Test
    fun `played rows older than the cutoff are dropped with legacy rows`() {
        val rows = listOf(
            item(1, played = true, playedAt = 100),
            item(2, played = true, playedAt = 500),
            item(3, played = true), // legacy row, no timestamp
            item(4),
            item(5, rejected = true),
        )
        val pruned = CandidatePoolPolicy.mergeAndPrune(rows, emptyList(), playedCutoffMs = 400)
        assertEquals(listOf(2L, 4L, 5L), pruned.map { it.id })
    }

    @Test
    fun `rejected cache keeps the newest rows only`() {
        val rows = listOf(
            item(1, rejected = true),
            item(2, rejected = true),
            item(3, rejected = true),
            item(4, rejected = true),
            item(5),
        )
        val pruned = CandidatePoolPolicy.mergeAndPrune(rows, emptyList(), rejectedKeep = 2)
        assertEquals(listOf(3L, 4L, 5L), pruned.map { it.id })
        assertEquals(2, pruned.count { it.rejected })
    }

    @Test
    fun `trimUnplayedToTargets keeps history and trims each source to quota`() {
        val rows = listOf(
            item(1, "https://example.com/yt1").copy(source = "YOUTUBE"),
            item(2, "https://example.com/yt2").copy(source = "YOUTUBE"),
            item(3, "https://example.com/yt3").copy(source = "YOUTUBE"),
            item(4, "https://example.com/ig1").copy(source = "INSTAGRAM"),
            item(5, "https://example.com/ig2").copy(source = "INSTAGRAM"),
            item(6, "https://example.com/ig3").copy(source = "INSTAGRAM"),
            item(7, "https://example.com/ig4", played = true).copy(source = "INSTAGRAM"),
            item(8, "https://example.com/ig5", rejected = true).copy(source = "INSTAGRAM"),
            item(9, "https://example.com/tt1").copy(source = "TIKTOK"),
            item(10, "https://example.com/x1").copy(source = "X"),
        )
        val trimmed = CandidatePoolPolicy.trimUnplayedToTargets(
            rows,
            mapOf("YOUTUBE" to 2, "INSTAGRAM" to 1, "TIKTOK" to 0, "X" to 1),
        )
        assertEquals(listOf(1L, 2L, 4L, 7L, 8L, 10L), trimmed.map { it.id })
        assertEquals(2, trimmed.count { !it.played && !it.rejected && it.source == "YOUTUBE" })
        assertEquals(1, trimmed.count { !it.played && !it.rejected && it.source == "INSTAGRAM" })
        assertEquals(0, trimmed.count { !it.played && !it.rejected && it.source == "TIKTOK" })
        // Played/rejected rows are never removed by quota trimming.
        assertTrue(trimmed.any { it.id == 7L && it.played })
        assertTrue(trimmed.any { it.id == 8L && it.rejected })
    }

    @Test
    fun `unplayed content is never capped`() {
        val rows = (1L..10L).map { item(it) }
        val pruned = CandidatePoolPolicy.mergeAndPrune(rows, emptyList(), rejectedKeep = 0)
        assertEquals(10, pruned.size)
        assertEquals(rows.map { it.id }, pruned.map { it.id })
        assertFalse(pruned.any { it.played || it.rejected })
    }

    @Test
    fun `played and rejected rows are compacted but unplayed metadata is kept`() {
        val rows = listOf(
            item(1, played = true, playedAt = 1),
            item(2, rejected = true),
            item(3),
        )
        val pruned = CandidatePoolPolicy.mergeAndPrune(rows, emptyList())
        assertEquals(listOf("", "", "item 3"), pruned.map { it.title })
        assertEquals(listOf(1L, 2L, 3L), pruned.map { it.id })
        assertEquals("https://example.com/1", pruned.first().pageUrl)
    }
}
