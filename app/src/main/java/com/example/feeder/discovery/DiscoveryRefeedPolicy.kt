package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem

/**
 * Pure-JVM helpers for Refeed pool retention.
 *
 * A strict single-source Refeed replaces that source's unplayed generation;
 * its own unplayed URLs must not be treated as global duplicates (HTTP-cached
 * SERPs return the exact same candidates), and if the source delivers nothing
 * its existing unplayed rows must be retained instead of wiped.
 */
object DiscoveryRefeedPolicy {

    /** Only the newest manual request may perform a buffered Refeed pass. */
    fun isLatestRefeedRequest(requestId: Long, latestRequestId: Long): Boolean =
        latestRequestId <= 0L || requestId == latestRequestId

    /**
     * URLs that block re-insertion. During a Refeed, unplayed rows belonging
     * to an active replacement source are NOT blockers; played and rejected
     * rows still are.
     */
    fun existingUrlsFor(
        rows: List<FeedItem>,
        refeed: Boolean,
        activeSources: Set<String>,
    ): Set<String> {
        val active = activeSources.mapTo(HashSet()) { it.uppercase() }
        return rows.asSequence()
            .filter { row ->
                !(refeed && !row.played && !row.rejected &&
                    row.source.uppercase() in active)
            }
            .mapTo(HashSet()) { it.pageUrl }
    }

    /** Retains a non-delivering source's existing unplayed rows up to target. */
    fun retainedForNonDelivering(
        existingRows: List<FeedItem>,
        source: String,
        target: Int,
    ): List<FeedItem> = existingRows
        .filter {
            it.source.equals(source, ignoreCase = true) && !it.played && !it.rejected
        }
        .take(target.coerceAtLeast(0))
}
