package com.example.feeder.storage

/**
 * Pure candidate-pool merge, id-assignment and pruning rules. Kept Android-free
 * so concurrency-independent edge cases can be unit-tested on the JVM while
 * [FeedStorage] provides the mutex/journal serialization around them.
 *
 * Phase 2.8 removed the old 1200-row hard cap. There is no product limit on
 * feed content: unplayed rows are never dropped. Only derived lifecycle rows
 * are reclaimed:
 *  - PLAYED rows older than the user's watch-history retention (or all of
 *    them when history is off), because the retention setting is exactly the
 *    promise made to the user;
 *  - the oldest REJECTED quarantine rows above [FeedStorage.REJECTED_KEEP],
 *    a dead-link cache that can always be rebuilt by trying the URL again.
 */
internal object CandidatePoolPolicy {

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
            .map { it.copy(id = nextId++, played = false, rejected = false, playedAt = 0) }
    }

    /**
     * Appends deduplicated [incoming] rows to [existing], then reclaims derived
     * rows. Relative ordering of kept rows is preserved.
     *
     * @param playedCutoffMs when non-null, played rows with a known timestamp
     *   older than this are dropped (legacy rows without a timestamp are
     *   treated as oldest). Pass null to keep played rows forever.
     * @param rejectedKeep maximum rejected rows to keep (newest ids win).
     *   [Int.MAX_VALUE] keeps all.
     */
    fun mergeAndPrune(
        existing: List<FeedItem>,
        incoming: List<FeedItem>,
        playedCutoffMs: Long? = null,
        rejectedKeep: Int = Int.MAX_VALUE,
    ): List<FeedItem> {
        val existingUrls = existing.mapTo(HashSet()) { it.pageUrl }
        val newOnes = incoming
            .filter { it.pageUrl !in existingUrls }
            .distinctBy { it.pageUrl }
        var merged = existing + newOnes

        if (playedCutoffMs != null) {
            merged = merged.filterNot { row ->
                row.played && (row.playedAt <= 0L || row.playedAt < playedCutoffMs)
            }
        }

        if (rejectedKeep < Int.MAX_VALUE) {
            val rejectedIds = merged.filter { it.rejected }.map { it.id }.sorted()
            if (rejectedIds.size > rejectedKeep) {
                val drop = rejectedIds
                    .take(rejectedIds.size - rejectedKeep.coerceAtLeast(0))
                    .toHashSet()
                if (drop.isNotEmpty()) merged = merged.filterNot { it.id in drop }
            }
        }
        // Played and rejected rows are never shown again: keep only the fields
        // that matter (identity + flags), so years of history stay small.
        return merged.map { row ->
            if (row.played || row.rejected) {
                row.copy(
                    title = "",
                    creator = "",
                    durationSec = 0,
                    thumbnailUrl = "",
                    viewCount = 0,
                    likeCount = 0,
                    description = "",
                )
            } else {
                row
            }
        }
    }
}
