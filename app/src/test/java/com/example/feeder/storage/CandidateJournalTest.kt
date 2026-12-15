package com.example.feeder.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CandidateJournalTest {

    private fun item(
        id: Long,
        played: Boolean = false,
        playedAt: Long = 0,
        rejected: Boolean = false,
    ) = FeedItem(
        id = id,
        pageUrl = "https://example.com/$id",
        source = "YOUTUBE",
        title = "item $id",
        creator = "creator",
        durationSec = 10,
        played = played,
        playedAt = playedAt,
        rejected = rejected,
    )

    @Test
    fun `put entries are replayed in append order`() {
        val entries = listOf(
            CandidateJournalCodec.put(item(1)),
            CandidateJournalCodec.put(item(2)),
        )
        val replayed = CandidateJournalCodec.replay(emptyList(), entries)
        assertEquals(listOf(1L, 2L), replayed.map { it.id })
    }

    @Test
    fun `a repeated put replaces in place instead of duplicating`() {
        val entries = listOf(
            CandidateJournalCodec.put(item(1)),
            CandidateJournalCodec.put(item(2)),
            CandidateJournalCodec.put(item(1).copy(title = "updated")),
        )
        val replayed = CandidateJournalCodec.replay(emptyList(), entries)
        assertEquals(listOf(1L, 2L), replayed.map { it.id })
        assertEquals("updated", replayed.first().title)
    }

    @Test
    fun `flag batches set played and rejected and stamp playedAt once`() {
        val base = listOf(item(1), item(2), item(3))
        val entries = listOf(
            CandidateJournalCodec.flags(played = listOf(1, 2), rejected = listOf(2), at = 500)!!,
            CandidateJournalCodec.flags(played = listOf(1), rejected = emptyList(), at = 900)!!,
        )
        val replayed = CandidateJournalCodec.replay(base, entries)
        val one = replayed.first { it.id == 1L }
        val two = replayed.first { it.id == 2L }
        assertEquals(500L, one.playedAt) // first stamp wins
        assertTrue(one.played)
        assertTrue(two.played && two.rejected)
        assertEquals(0L, replayed.first { it.id == 3L }.playedAt)
    }

    @Test
    fun `flags for unknown ids and malformed entries are ignored`() {
        val base = listOf(item(1))
        val entries = listOf(
            "not json",
            """{"kind":"flags","played":[99],"rejected":[99],"at":1}""",
            """{"kind":"mystery"}""",
            CandidateJournalCodec.put(item(2)),
        )
        val replayed = CandidateJournalCodec.replay(base, entries)
        assertEquals(listOf(1L, 2L), replayed.map { it.id })
    }

    @Test
    fun `empty flag batch is not encoded`() {
        assertEquals(null, CandidateJournalCodec.flags(emptyList(), emptyList(), at = 1))
    }
}
