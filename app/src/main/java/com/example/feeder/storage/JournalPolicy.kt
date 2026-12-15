package com.example.feeder.storage

/**
 * Phase 2.8 - when an append-only journal should be folded back into its base
 * document.
 *
 * The journal makes a write O(new bytes) instead of O(whole document), but it
 * may not grow forever: compaction rewrites the base once and truncates the
 * journal. The thresholds below keep the journal a small fraction of the base
 * document, so the amortized cost of a write stays low at any pool size.
 *
 * Pure JVM policy so the boundaries are unit-tested (JournalPolicyTest).
 */
object JournalPolicy {

    /** Compact after this many appended operations at the latest. */
    const val MAX_ENTRIES: Int = 512

    /** Never let a journal grow beyond this many bytes. */
    const val MAX_BYTES: Long = 512L * 1024L

    /** Small documents still get a useful amount of batching before a rewrite. */
    const val MIN_BYTES: Long = 64L * 1024L

    /**
     * True when [entries] / [journalBytes] are large enough to justify folding
     * the journal into a base document of [baseChars] characters.
     *
     * A big base document compacts earlier (its rewrite is more expensive, so
     * the journal is allowed to be proportionally smaller); a small base waits
     * for [MIN_BYTES] so a burst of appends is not rewritten after every one.
     */
    fun shouldCompact(entries: Int, journalBytes: Long, baseChars: Int): Boolean {
        if (entries <= 0) return false
        if (entries >= MAX_ENTRIES) return true
        if (journalBytes <= 0) return false
        val proportional = (baseChars.coerceAtLeast(0).toLong() / 2L)
            .coerceIn(MIN_BYTES, MAX_BYTES)
        return journalBytes >= proportional
    }
}
