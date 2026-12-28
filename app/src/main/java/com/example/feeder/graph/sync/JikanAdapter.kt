package com.example.feeder.graph.sync

/**
 * Jikan fallback stub: Phase 2.2 probes timed out twice at 15 s. Disabled by
 * default and makes zero HTTP calls; AniList is the primary anime source.
 */
class JikanAdapter : EntitySourceAdapter {
    override val sourceId: String = "jikan"
    override val bucketKey: String = EntityRatePolicies.JIKAN
    override val defaultCadenceMs: Long = 86_400_000L
    override val enabledByDefault: Boolean = false
    override val attributionNote: String? =
        "Jikan (https://jikan.moe/) unofficial MyAnimeList API — disabled fallback; AniList is primary."
    override val disabledReason: String = DISABLED_REASON

    override suspend fun fetchBatch(cursor: SyncCursor?, httpClient: EntityHttpClient): EntitySyncResult =
        EntitySyncResult.Unavailable(DISABLED_REASON)

    companion object {
        const val DISABLED_REASON: String =
            "Disabled by default: Jikan timed out twice at 15 s in Phase 2.2 probes; AniList is primary"
    }
}
