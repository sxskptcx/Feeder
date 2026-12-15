package com.example.feeder.storage

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JournalPolicyTest {

    @Test
    fun `empty journal never compacts`() {
        assertFalse(JournalPolicy.shouldCompact(entries = 0, journalBytes = 1_000_000, baseChars = 0))
    }

    @Test
    fun `entry limit forces compaction`() {
        assertTrue(
            JournalPolicy.shouldCompact(
                entries = JournalPolicy.MAX_ENTRIES,
                journalBytes = 1,
                baseChars = 0,
            ),
        )
    }

    @Test
    fun `small journal of a small document stays batched`() {
        assertFalse(JournalPolicy.shouldCompact(entries = 3, journalBytes = 1_000, baseChars = 1_000))
    }

    @Test
    fun `large base document compacts at the minimum threshold`() {
        // 10 MB base -> proportional target is clamped to MAX_BYTES (512 KB).
        assertTrue(
            JournalPolicy.shouldCompact(
                entries = 10,
                journalBytes = JournalPolicy.MAX_BYTES,
                baseChars = 10_000_000,
            ),
        )
        assertFalse(
            JournalPolicy.shouldCompact(
                entries = 10,
                journalBytes = JournalPolicy.MIN_BYTES - 1,
                baseChars = 10_000_000,
            ),
        )
    }

    @Test
    fun `tiny base waits for the minimum batching threshold`() {
        assertFalse(
            JournalPolicy.shouldCompact(
                entries = 10,
                journalBytes = JournalPolicy.MIN_BYTES - 1,
                baseChars = 0,
            ),
        )
        assertTrue(
            JournalPolicy.shouldCompact(
                entries = 10,
                journalBytes = JournalPolicy.MIN_BYTES,
                baseChars = 0,
            ),
        )
    }
}
