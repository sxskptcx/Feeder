package com.example.feeder.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Coalesced candidate flags: read-your-writes, identity fast path, snapshot semantics. */
class PendingCandidateFlagsTest {

    private fun item(id: Long, played: Boolean = false, rejected: Boolean = false) = FeedItem(
        id = id,
        pageUrl = "https://example.com/$id",
        source = "YOUTUBE",
        title = "video $id",
        creator = "creator",
        durationSec = 60,
        played = played,
        rejected = rejected,
    )

    @Test
    fun `empty buffer returns the same list instance`() {
        val flags = PendingCandidateFlags()
        val items = listOf(item(1), item(2))
        assertTrue(flags.isEmpty())
        assertSame(items, flags.applyTo(items))
    }

    @Test
    fun `marks apply in memory without touching storage`() {
        val flags = PendingCandidateFlags()
        assertEquals(1, flags.markPlayed(1))
        assertEquals(2, flags.markRejected(2))
        val updated = flags.applyTo(listOf(item(1), item(2), item(3)))
        assertTrue(updated[0].played)
        assertTrue(updated[1].rejected)
        assertFalse(updated[2].played)
        assertFalse(updated[2].rejected)
        assertEquals(2, flags.size())
    }

    @Test
    fun `both flags can be set on one row`() {
        val flags = PendingCandidateFlags()
        flags.markPlayed(7)
        flags.markRejected(7)
        val row = flags.applyTo(listOf(item(7))).single()
        assertTrue(row.played)
        assertTrue(row.rejected)
    }

    @Test
    fun `existing flags are preserved and no duplicate work happens`() {
        val flags = PendingCandidateFlags()
        flags.markPlayed(1)
        val row = flags.applyTo(listOf(item(1, played = true))).single()
        assertTrue(row.played)
    }

    @Test
    fun `snapshot clears only what was flushed`() {
        val flags = PendingCandidateFlags()
        flags.markPlayed(1)
        val snapshot = flags.snapshot()
        // A new mark arrives while the flush is writing.
        flags.markRejected(2)
        flags.clear(snapshot)
        assertEquals(1, flags.size())
        val remaining = flags.applyTo(listOf(item(1), item(2)))
        assertFalse(remaining[0].played)
        assertTrue(remaining[1].rejected)
    }

    @Test
    fun `empty snapshot is a no-op`() {
        val flags = PendingCandidateFlags()
        flags.markPlayed(3)
        flags.clear(PendingCandidateFlags.Snapshot())
        assertFalse(flags.isEmpty())
    }

    @Test
    fun `played flags get a retention timestamp and keep an existing one`() {
        val flags = PendingCandidateFlags()
        flags.markPlayed(1)
        val fresh = flags.applyTo(listOf(item(1)), at = 1234L).single()
        assertEquals(1234L, fresh.playedAt)
        val existing = flags.applyTo(listOf(item(1).copy(playedAt = 99L)), at = 1234L).single()
        assertEquals(99L, existing.playedAt)
    }

    @Test
    fun `duplicate marks do not grow the buffer`() {
        val flags = PendingCandidateFlags()
        repeat(5) { flags.markPlayed(9) }
        repeat(3) { flags.markRejected(9) }
        assertEquals(2, flags.size())
        assertEquals(2, flags.snapshot().size)
    }
}
