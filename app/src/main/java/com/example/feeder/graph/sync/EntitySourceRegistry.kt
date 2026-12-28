package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.EntityKinds
import java.time.LocalDate

/** Static metadata for one implemented knowledge-graph source adapter. */
data class EntitySourceDescriptor(
    val sourceId: String,
    val bucketKey: String,
    val defaultCadenceMs: Long,
    val enabledByDefault: Boolean,
    val attributionNote: String?,
    val disabledReason: String?,
) {
    val isEnabled: Boolean get() = enabledByDefault
}

/** Persisted sync_state + sync_quotas view of one source, ready for the 2.8 Settings card. */
data class EntitySourceSnapshot(
    val descriptor: EntitySourceDescriptor,
    val checkpoint: SyncCheckpoint?,
    val backoffUntilAt: Long = 0L,
    val nextAllowedAt: Long = 0L,
    val rateUsed: Int = 0,
    val rateLimit: Int = 0,
    val rateWindowResetAt: Long = 0L,
)

/** Entity graph row counts overall, by kind and by broad domain. */
data class EntityGraphCounts(
    val totalEntities: Long,
    val totalRelations: Long,
    val byKind: Map<String, Long>,
    val byDomain: Map<String, Long>,
)

/** Broad display domains over the stored entity kinds. */
object EntityDomains {
    const val GAMING = "gaming"
    const val MEDIA = "media"
    const val SPORTS = "sports"
    const val KNOWLEDGE = "knowledge"

    val ALL: List<String> = listOf(GAMING, MEDIA, SPORTS, KNOWLEDGE)

    fun ofKind(kind: String): String = when (kind.trim().lowercase()) {
        EntityKinds.GAME -> GAMING
        EntityKinds.MUSIC_ARTIST,
        EntityKinds.ALBUM,
        EntityKinds.TV_SHOW,
        EntityKinds.ANIME,
        EntityKinds.FILM,
        EntityKinds.BOOK,
        -> MEDIA
        EntityKinds.ATHLETE, EntityKinds.TEAM -> SPORTS
        else -> KNOWLEDGE
    }
}

/**
 * Central registry of every source adapter implemented in 2.6a-2.6c2.
 *
 * Default scheduling/sync only uses adapters with `enabledByDefault == true`
 * (so blocked `itchio` and disabled fallback `jikan` stay skipped unless
 * explicitly requested). The metadata helpers read persisted state directly so
 * the Settings "Knowledge database" card can render counts/status/cooldowns
 * without changing this layer.
 */
object EntitySourceRegistry {
    fun createDefaultAdapters(today: LocalDate = currentUtcDate()): List<EntitySourceAdapter> = listOf(
        // Gaming / play (2.6a)
        SteamSpyAdapter(today = today),
        SteamStoreAdapter(today = today),
        FreeToGameAdapter(today = today),
        CheapSharkAdapter(today = today),
        ItchIoAdapter(),
        // Music / TV / anime / books (2.6b)
        MusicBrainzAdapter(today = today),
        TvmazeAdapter(today = today),
        AnilistAdapter(today = today),
        JikanAdapter(),
        ItunesRssAdapter(today = today),
        ItunesSearchAdapter(today = today),
        // Knowledge / news / science (2.6c1)
        WikidataAdapter(today = today),
        WikipediaAdapter(today = today),
        OpenLibraryAdapter(today = today),
        HackerNewsFirebaseAdapter(today = today),
        HackerNewsAlgoliaAdapter(today = today),
        ArxivAdapter(today = today),
        // Sports (2.6c2)
        TheSportsDBAdapter(today = today),
        OpenF1Adapter(today = today),
        JolpicaAdapter(today = today),
        NhlAdapter(today = today),
        MlbAdapter(today = today),
        OpenLigaDBAdapter(today = today),
    )

    fun allAdapters(today: LocalDate = currentUtcDate()): List<EntitySourceAdapter> =
        createDefaultAdapters(today)

    /** Enabled-by-default adapters in stable registry order. */
    fun enabledAdapters(today: LocalDate = currentUtcDate()): List<EntitySourceAdapter> =
        createDefaultAdapters(today).filter { it.enabledByDefault }

    /**
     * Explicitly requested source ids are allowed through even when disabled by
     * default; [includeDisabled] returns the full catalog for Settings.
     */
    fun adaptersFor(
        requestedSourceIds: Set<String> = emptySet(),
        includeDisabled: Boolean = false,
        today: LocalDate = currentUtcDate(),
    ): List<EntitySourceAdapter> =
        createDefaultAdapters(today).filter {
            includeDisabled || it.enabledByDefault || it.sourceId in requestedSourceIds
        }

    fun adapterById(
        sourceId: String,
        includeDisabled: Boolean = true,
        today: LocalDate = currentUtcDate(),
    ): EntitySourceAdapter? =
        createDefaultAdapters(today).firstOrNull {
            it.sourceId == sourceId && (includeDisabled || it.enabledByDefault)
        }

    fun descriptor(adapter: EntitySourceAdapter): EntitySourceDescriptor = EntitySourceDescriptor(
        sourceId = adapter.sourceId,
        bucketKey = adapter.bucketKey,
        defaultCadenceMs = adapter.defaultCadenceMs,
        enabledByDefault = adapter.enabledByDefault,
        attributionNote = adapter.attributionNote,
        disabledReason = adapter.disabledReason,
    )

    fun listSources(
        includeDisabled: Boolean = false,
        today: LocalDate = currentUtcDate(),
    ): List<EntitySourceDescriptor> =
        createDefaultAdapters(today)
            .filter { includeDisabled || it.enabledByDefault }
            .map(::descriptor)

    fun snapshots(
        core: EntityGraphCore,
        adapters: List<EntitySourceAdapter> = enabledAdapters(),
        cursorStore: SyncCursorStore = SyncCursorStore(core),
    ): List<EntitySourceSnapshot> = adapters.map { snapshot(core, it, cursorStore) }

    fun snapshot(
        core: EntityGraphCore,
        adapter: EntitySourceAdapter,
        cursorStore: SyncCursorStore = SyncCursorStore(core),
    ): EntitySourceSnapshot {
        val bucket = EntityRatePolicies.canonicalBucket(adapter.bucketKey)
        val backoff = core.loadQuota(bucket, HostRateLimiter.WINDOW_BACKOFF)
        val nextAllowed = core.loadQuota(bucket, HostRateLimiter.WINDOW_NEXT_ALLOWED)
        val rate = core.loadQuota(bucket, HostRateLimiter.WINDOW_RATE)
        return EntitySourceSnapshot(
            descriptor = descriptor(adapter),
            checkpoint = cursorStore.read(adapter.sourceId),
            backoffUntilAt = backoff?.resetAt ?: 0L,
            nextAllowedAt = nextAllowed?.resetAt ?: 0L,
            rateUsed = rate?.used ?: 0,
            rateLimit = rate?.limit ?: 0,
            rateWindowResetAt = rate?.resetAt ?: 0L,
        )
    }

    fun entityCounts(core: EntityGraphCore): EntityGraphCounts {
        val byKind = core.countEntitiesByKind()
        val byDomain = LinkedHashMap<String, Long>()
        for ((kind, count) in byKind) {
            val domain = EntityDomains.ofKind(kind)
            byDomain[domain] = (byDomain[domain] ?: 0L) + count
        }
        return EntityGraphCounts(
            totalEntities = core.countEntities(),
            totalRelations = core.countRelations(),
            byKind = byKind,
            byDomain = byDomain,
        )
    }
}
