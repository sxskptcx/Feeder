package com.example.feeder.graph.sync

/**
 * itch.io feed adapter intentionally blocked: Phase 2.2 probes returned HTTP 404
 * HTML for every RSS path (newest.rss, games.rss) and no official JSON/RSS feed.
 * It makes zero network calls and never scrapes brittle HTML.
 */
class ItchIoAdapter : EntitySourceAdapter {
    override val sourceId: String = "itchio"
    override val bucketKey: String = EntityRatePolicies.ITCH
    override val defaultCadenceMs: Long = 86_400_000L
    override val enabledByDefault: Boolean = false
    override val attributionNote: String? = "itch.io (blocked pending an official feed)."
    override val disabledReason: String = BLOCKED_REASON

    override suspend fun fetchBatch(cursor: SyncCursor?, httpClient: EntityHttpClient): EntitySyncResult =
        EntitySyncResult.Unavailable(BLOCKED_REASON)

    companion object {
        const val BLOCKED_REASON: String =
            "Blocked: RSS endpoints returned HTTP 404 HTML in Phase 2.2 probes; official feed required"
    }
}
