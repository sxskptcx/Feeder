package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem

/**
 * Structured result of one source fetch, used by worker telemetry, the
 * discovery ledger and pure-JVM policy tests.
 */
data class FetchResult(
    val source: String,
    val items: List<FeedItem> = emptyList(),
    /** Quota slots requested from this source. */
    val requested: Int = 0,
    /** Candidate slots/requests actually attempted by the fetcher. */
    val attempted: Int = 0,
    /** Candidates dropped as duplicates of the pool/staging or within the batch. */
    val deduped: Int = 0,
    /** Candidates dropped by the insert-time language filter. */
    val languageFiltered: Int = 0,
    /** Per-surface outcome: true = produced usable items, false = empty/failed. */
    val surfaceOutcomes: Map<String, Boolean> = emptyMap(),
    val elapsedMs: Long = 0L,
    val error: String? = null,
    val throttled: Boolean = false,
    /** Menu-share candidates dropped by the topic relevance gate. */
    val relevanceFiltered: Int = 0,
    /** Actual queries sent by the fetcher (for worker telemetry). */
    val queries: List<String> = emptyList(),
    /** Normalized query text -> originating menu item for this plan. */
    val menuItemByQuery: Map<String, String> = emptyMap(),
    /** Detected-language histogram of fetched candidates. */
    val languageHistogram: Map<String, Int> = emptyMap(),
    /** Endpoint ids actually used by this attempt. */
    val endpointsUsed: List<String> = emptyList(),
    /** Per-endpoint health outcomes reported by fetchers. */
    val endpointOutcomes: Map<String, EndpointBudgetPolicy.Outcome> = emptyMap(),
    /** Skip reason when a source was intentionally not run (cooldown, etc.). */
    val skipReason: String? = null,
)
