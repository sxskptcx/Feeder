package com.example.feeder.storage

/**
 * Pure candidate-pool merge, id-assignment and pruning rules. Kept Android-free
 * so concurrency-independent edge cases can be unit-tested on the JVM while
 * [FeedStorage] provides the mutex/atomic-file serialization around them.
 */
internal object CandidatePoolPolicy {

    /** Hard cap on stored candidate rows (played history + rejected quarantine). */
    const val MAX_ROWS = 1200

    /**
     * Assigns fresh sequential ids to incoming candidates not already present,
     * deduplicates by pageUrl, and resets lifecycle flags. Existing rows win on
     * pageUrl collisions.
     */
    fun assignNewIds(
        existing: List<FeedItem>,
        incoming: List<FeedItem>,
    ): List<FeedItem> {
        if (incoming.isEmpty()) return emptyList()
        val existingUrls = existing.mapTo(HashSet()) { it.pageUrl }
        var nextId = (existing.maxOfOrNull { it.id } ?: 0L) + 1L
        return incoming
            .filter { it.pageUrl !in existingUrls }
            .distinctBy { it.pageUrl }
            .map { it.copy(id = nextId++, played = false, rejected = false) }
    }

    /**
     * Appends deduplicated [incoming] rows to [existing], then bounds the file
     * to [maxRows] by dropping the oldest REJECTED rows first and the oldest
     * PLAYED rows second. Only if still above the cap (defensive, impossible
     * under the 500 high-water mark) are oldest remaining rows dropped.
     * Relative ordering of kept rows is preserved.
     */
    fun mergeAndPrune(
        existing: List<FeedItem>,
        incoming: List<FeedItem>,
        maxRows: Int = MAX_ROWS,
    ): List<FeedItem> {
        val existingUrls = existing.mapTo(HashSet()) { it.pageUrl }
        val newOnes = incoming
            .filter { it.pageUrl !in existingUrls }
            .distinctBy { it.pageUrl }
        var merged = existing + newOnes
        if (merged.size <= maxRows) return merged

        var toDrop = merged.size - maxRows
        val dropIds = linkedSetOf<Long>()
        val rejected = merged.filter { it.rejected }.sortedBy { it.id }
        for (row in rejected) {
            if (toDrop <= 0) break
            dropIds += row.id
            toDrop--
        }
        if (toDrop > 0) {
            val played = merged
                .filter { it.played && it.id !in dropIds }
                .sortedBy { it.id }
            for (row in played) {
                if (toDrop <= 0) break
                dropIds += row.id
                toDrop--
            }
        }
        if (toDrop > 0) {
            // Defensive fallback only (high-water 500 makes >1200 unplayed
            // impossible in normal use): still honour the hard storage cap.
            val remaining = merged
                .filter { it.id !in dropIds }
                .sortedBy { it.id }
            for (row in remaining) {
                if (toDrop <= 0) break
                dropIds += row.id
                toDrop--
            }
        }
        if (dropIds.isNotEmpty()) {
            merged = merged.filter { it.id !in dropIds }
        }
        return merged
    }
}
