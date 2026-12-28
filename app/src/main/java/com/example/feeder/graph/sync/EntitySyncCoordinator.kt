package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityGraphComponents
import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.EntitySeedImporter
import com.example.feeder.graph.SeedImportPhase
import com.example.feeder.graph.SeedImportResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** Manual vs scheduled sync semantics; both always honor persisted cooldowns/backoffs. */
enum class SyncMode {
    /** Periodic/default: skip sources whose `defaultCadenceMs` has not elapsed yet. */
    DELTA,

    /** "Update now": ignores `defaultCadenceMs` but still honors host backoff/rate limits. */
    MANUAL,
}

/** Lightweight hydration/sync state for the future Settings card (2.8). */
sealed interface EntityHydrationStatus {
    data object Idle : EntityHydrationStatus
    data class Seeding(val phase: SeedImportPhase) : EntityHydrationStatus
    data class Syncing(
        val sourceId: String,
        val completed: Int,
        val total: Int,
    ) : EntityHydrationStatus
    data class Complete(val summary: SyncRunSummary) : EntityHydrationStatus
    data class Error(val reason: String) : EntityHydrationStatus
}

/** Outcome class of one source invocation inside a coordinator run. */
enum class SourceSyncStatus {
    SYNCED,
    NOT_MODIFIED,
    RATE_LIMITED,
    UNAVAILABLE,
    FAILED,
    TIMED_OUT,
    SKIPPED_NOT_DUE,
    SKIPPED_BACKOFF,
    SKIPPED_BUDGET,
}

val SourceSyncStatus.wasAttempted: Boolean
    get() = when (this) {
        SourceSyncStatus.SYNCED,
        SourceSyncStatus.NOT_MODIFIED,
        SourceSyncStatus.RATE_LIMITED,
        SourceSyncStatus.UNAVAILABLE,
        SourceSyncStatus.FAILED,
        SourceSyncStatus.TIMED_OUT,
        -> true
        SourceSyncStatus.SKIPPED_NOT_DUE,
        SourceSyncStatus.SKIPPED_BACKOFF,
        SourceSyncStatus.SKIPPED_BUDGET,
        -> false
    }

/** Per-source result with applied counts and persisted cursor summary. */
data class SourceSyncOutcome(
    val sourceId: String,
    val status: SourceSyncStatus,
    val retryable: Boolean = false,
    val error: String = "",
    val appliedEntities: Int = 0,
    val appliedRelations: Int = 0,
    val skippedRelations: Int = 0,
    val skippedItems: Int = 0,
    val rawCount: Int = 0,
    val hasMore: Boolean = false,
    val cursor: String = "",
    val etag: String? = null,
    val lastModified: String? = null,
    val nextDueAt: Long = 0L,
    val coolingUntilAt: Long = 0L,
)

/** Result of one serialized seed/sync run. */
data class SyncRunSummary(
    val mode: SyncMode?,
    val seedResult: SeedImportResult,
    val outcomes: List<SourceSyncOutcome>,
    val startedAt: Long,
    val finishedAt: Long,
    val durationMs: Long,
    val finalEntityCount: Long,
    val finalRelationCount: Long,
) {
    val syncedCount: Int get() = outcomes.count { it.status == SourceSyncStatus.SYNCED }
    val notModifiedCount: Int get() = outcomes.count { it.status == SourceSyncStatus.NOT_MODIFIED }
    val skippedCount: Int get() = outcomes.count { !it.status.wasAttempted }
    val failedCount: Int get() = outcomes.count {
        it.status == SourceSyncStatus.FAILED || it.status == SourceSyncStatus.TIMED_OUT
    }
    val rateLimitedCount: Int get() = outcomes.count { it.status == SourceSyncStatus.RATE_LIMITED }
    val unavailableCount: Int get() = outcomes.count { it.status == SourceSyncStatus.UNAVAILABLE }
}

enum class SyncRetryDecision { SUCCESS, RETRY }

/**
 * Single serialized coordinator/hydrator over `entity_graph.db`.
 *
 * A coroutine [Mutex] guarantees seed import and live adapter sync never overlap.
 * Every run first ensures the bundled seed is current (`AlreadyCurrent` is a
 * no-op), then executes at most one bounded batch per due/enabled source,
 * committing each successful batch + checkpoint immediately. Failures are
 * isolated per source; cancellation always propagates.
 */
class EntitySyncCoordinator(
    private val openGraph: suspend () -> EntityGraphComponents,
    private val adapterProvider: () -> List<EntitySourceAdapter> = {
        EntitySourceRegistry.enabledAdapters()
    },
    private val clock: RateClock = RateClock { System.currentTimeMillis() },
    private val sleeper: RateSleeper = RateSleeper { delay(it) },
    private val perSourceTimeoutMs: Long = DEFAULT_PER_SOURCE_TIMEOUT_MS,
    private val runBudgetMs: Long = DEFAULT_RUN_BUDGET_MS,
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    private val httpPolicy: EntityHttpPolicy = EntityHttpPolicy(),
) {
    private val runMutex = Mutex()
    private val _status = MutableStateFlow<EntityHydrationStatus>(EntityHydrationStatus.Idle)
    val status: StateFlow<EntityHydrationStatus> = _status.asStateFlow()

    /** Seed-only first-boot hydration (always idempotent). */
    suspend fun hydrateSeed(): SyncRunSummary = runMutex.withLock {
        runSyncLocked(mode = null, sourceIds = null, existingGraph = null)
    }

    /**
     * Seed (if needed) then sync each selected enabled adapter once.
     * [sourceIds] null means all adapters from [adapterProvider]; an empty set
     * runs seed hydration only without contacting any source.
     */
    suspend fun runSync(
        mode: SyncMode = SyncMode.DELTA,
        sourceIds: Set<String>? = null,
    ): SyncRunSummary = runMutex.withLock {
        runSyncLocked(mode = mode, sourceIds = sourceIds, existingGraph = null)
    }

    /**
     * Destructive reset helper: clears graph rows, seed metadata and
     * sync/quota state, then re-imports the bundled seed only (no network
     * sync, so "Last synced" returns to Never until "Update now"/periodic
     * sync runs). Serialized with every other coordinator entry point.
     */
    suspend fun resetAndRebuild(): SyncRunSummary = runMutex.withLock {
        val graph = try {
            openGraph()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return@withLock openFailureSummary(
                mode = SyncMode.DELTA,
                startedAt = clock.nowMs(),
                startedNanos = System.nanoTime(),
                error = error,
            )
        }
        try {
            graph.core.transaction {
                graph.core.clearAll()
                for (key in SEED_META_KEYS) graph.core.deleteMeta(key)
            }
            graph.core.checkpointWal()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return@withLock openFailureSummary(
                mode = SyncMode.DELTA,
                startedAt = clock.nowMs(),
                startedNanos = System.nanoTime(),
                error = error,
            )
        }
        return try {
            runSyncLocked(mode = null, sourceIds = null, existingGraph = graph)
        } finally {
            graph.core.checkpointWal()
        }
    }

    private suspend fun runSyncLocked(
        mode: SyncMode?,
        sourceIds: Set<String>?,
        existingGraph: EntityGraphComponents?,
    ): SyncRunSummary {
        val startedAt = clock.nowMs()
        val startedNanos = System.nanoTime()
        val graph = existingGraph ?: try {
            openGraph()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return openFailureSummary(mode, startedAt, startedNanos, error)
        }
        val core = graph.core
        val seedResult = try {
            importSeed(graph)
        } catch (cancelled: CancellationException) {
            throw cancelled
        }
        if (seedResult is SeedImportResult.Failed) {
            _status.value = EntityHydrationStatus.Error(seedResult.reason)
            return SyncRunSummary(
                mode = mode,
                seedResult = seedResult,
                outcomes = emptyList(),
                startedAt = startedAt,
                finishedAt = clock.nowMs(),
                durationMs = elapsedMs(startedNanos),
                finalEntityCount = core.countEntities(),
                finalRelationCount = core.countRelations(),
            )
        }
        if (mode == null) {
            val summary = SyncRunSummary(
                mode = null,
                seedResult = seedResult,
                outcomes = emptyList(),
                startedAt = startedAt,
                finishedAt = clock.nowMs(),
                durationMs = elapsedMs(startedNanos),
                finalEntityCount = core.countEntities(),
                finalRelationCount = core.countRelations(),
            )
            _status.value = EntityHydrationStatus.Complete(summary)
            return summary
        }

        val adapters = adapterProvider().let { configured ->
            if (sourceIds == null) configured else configured.filter { it.sourceId in sourceIds }
        }
        val cursorStore = SyncCursorStore(core, clock)
        val rateLimiter = HostRateLimiter(core, clock, sleeper)
        val httpClient = EntityHttpClient(rateLimiter, httpPolicy, clock)
        val outcomes = ArrayList<SourceSyncOutcome>(adapters.size)
        val total = adapters.size
        for ((index, adapter) in adapters.withIndex()) {
            _status.value = EntityHydrationStatus.Syncing(
                sourceId = adapter.sourceId,
                completed = index,
                total = total,
            )
            val remainingMs = runBudgetMs - elapsedMs(startedNanos)
            if (remainingMs <= 0L) {
                outcomes += skipOutcome(adapter.sourceId, SourceSyncStatus.SKIPPED_BUDGET, 0L, "Run budget exhausted")
                continue
            }
            outcomes += syncOne(
                adapter = adapter,
                mode = mode,
                core = core,
                cursorStore = cursorStore,
                rateLimiter = rateLimiter,
                httpClient = httpClient,
                timeoutMs = minOf(perSourceTimeoutMs.coerceAtLeast(1L), remainingMs),
            )
        }
        val summary = SyncRunSummary(
            mode = mode,
            seedResult = seedResult,
            outcomes = outcomes,
            startedAt = startedAt,
            finishedAt = clock.nowMs(),
            durationMs = elapsedMs(startedNanos),
            finalEntityCount = core.countEntities(),
            finalRelationCount = core.countRelations(),
        )
        _status.value = EntityHydrationStatus.Complete(summary)
        return summary
    }

    private suspend fun importSeed(graph: EntityGraphComponents): SeedImportResult {
        _status.value = EntityHydrationStatus.Seeding(graph.seedImporter.phase.value)
        return try {
            graph.seedImporter.importOnIo(
                inputProvider = graph.seedInputProvider,
                nowMs = clock.nowMs(),
                onProgress = { phase ->
                    _status.value = EntityHydrationStatus.Seeding(phase)
                },
            )
        } catch (cancelled: CancellationException) {
            _status.value = EntityHydrationStatus.Idle
            throw cancelled
        }
    }

    private suspend fun syncOne(
        adapter: EntitySourceAdapter,
        mode: SyncMode,
        core: EntityGraphCore,
        cursorStore: SyncCursorStore,
        rateLimiter: HostRateLimiter,
        httpClient: EntityHttpClient,
        timeoutMs: Long,
    ): SourceSyncOutcome {
        val source = adapter.sourceId
        val now = clock.nowMs()
        val checkpoint = cursorStore.read(source)
        val persistedNextAllowed = checkpoint?.nextAllowedAt ?: 0L
        val hostBackoff = rateLimiter.backoffUntil(adapter.bucketKey)
        val hostNextAllowed = rateLimiter.nextAllowedAt(adapter.bucketKey)
        val coolingUntil = maxOf(persistedNextAllowed, hostBackoff, hostNextAllowed)
        if (coolingUntil > now) {
            return skipOutcome(
                sourceId = source,
                status = SourceSyncStatus.SKIPPED_BACKOFF,
                timestamp = coolingUntil,
                reason = "Cooling down until $coolingUntil",
            )
        }
        if (mode == SyncMode.DELTA && checkpoint != null && checkpoint.lastSuccessAt > 0L) {
            val dueAt = checkpoint.lastSuccessAt + adapter.defaultCadenceMs.coerceAtLeast(0L)
            if (now < dueAt) {
                return skipOutcome(
                    sourceId = source,
                    status = SourceSyncStatus.SKIPPED_NOT_DUE,
                    timestamp = dueAt,
                    reason = "Not due until $dueAt",
                )
            }
        }
        val cursor = effectiveCursor(adapter, checkpoint)
        try {
            cursorStore.markSyncing(source, nowMs = clock.nowMs())
            val result = withTimeoutOrNull(timeoutMs) {
                adapter.fetchBatch(cursor, httpClient)
            }
            if (result == null) {
                val reason = "Timed out after ${timeoutMs}ms"
                cursorStore.markFailure(source, reason, nowMs = clock.nowMs())
                return SourceSyncOutcome(
                    sourceId = source,
                    status = SourceSyncStatus.TIMED_OUT,
                    retryable = true,
                    error = reason,
                    coolingUntilAt = clock.nowMs(),
                )
            }
            return when (result) {
                is EntitySyncResult.Batch -> {
                    val nowMs = clock.nowMs()
                    val applied = EntityBatchApplier.apply(core, result, nowMs = nowMs)
                    val saved = cursorStore.markSuccess(
                        source = source,
                        nowMs = nowMs,
                        cursor = result.nextCursor?.cursor ?: "",
                        etag = result.etag,
                        lastModified = result.lastModified,
                        itemCount = applied.entityCount,
                        totalCount = maxOf(result.rawCount, applied.entityCount),
                    )
                    SourceSyncOutcome(
                        sourceId = source,
                        status = SourceSyncStatus.SYNCED,
                        appliedEntities = applied.entityCount,
                        appliedRelations = applied.relationCount,
                        skippedRelations = applied.skippedRelations,
                        skippedItems = result.skippedCount,
                        rawCount = result.rawCount,
                        hasMore = result.hasMore,
                        cursor = saved.cursor,
                        etag = result.etag,
                        lastModified = result.lastModified,
                        coolingUntilAt = cursorStore.read(source)?.nextAllowedAt ?: 0L,
                    )
                }

                is EntitySyncResult.NotModified -> {
                    val saved = cursorStore.markSuccess(
                        source = source,
                        nowMs = clock.nowMs(),
                        etag = result.etag,
                        lastModified = result.lastModified,
                    )
                    SourceSyncOutcome(
                        sourceId = source,
                        status = SourceSyncStatus.NOT_MODIFIED,
                        cursor = saved.cursor,
                        etag = saved.etag,
                        lastModified = saved.lastModified,
                    )
                }

                is EntitySyncResult.RateLimited -> {
                    val delayMs = result.retryAfterMs.coerceAtLeast(0L)
                    val nowMs = clock.nowMs()
                    if (delayMs > 0L) {
                        rateLimiter.recordBackoff(adapter.bucketKey, delayMs, nowMs = nowMs)
                    }
                    val reason = "Rate limited: retry after ${delayMs}ms"
                    val saved = cursorStore.markFailure(
                        source = source,
                        error = reason,
                        nowMs = nowMs,
                        retryAfterMs = delayMs,
                    )
                    SourceSyncOutcome(
                        sourceId = source,
                        status = SourceSyncStatus.RATE_LIMITED,
                        retryable = false,
                        error = reason,
                        coolingUntilAt = maxOf(saved.nextAllowedAt, nowMs + delayMs),
                    )
                }

                is EntitySyncResult.Unavailable -> {
                    val reason = result.reason.ifBlank { "Source unavailable" }
                    cursorStore.markFailure(
                        source = source,
                        error = "Unavailable: $reason",
                        nowMs = clock.nowMs(),
                    )
                    SourceSyncOutcome(
                        sourceId = source,
                        status = SourceSyncStatus.UNAVAILABLE,
                        retryable = false,
                        error = reason,
                    )
                }

                is EntitySyncResult.Failed -> {
                    val reason = result.reason.ifBlank { "Source failed" }
                    cursorStore.markFailure(source, reason, nowMs = clock.nowMs())
                    SourceSyncOutcome(
                        sourceId = source,
                        status = SourceSyncStatus.FAILED,
                        retryable = result.retryable,
                        error = reason,
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            _status.value = EntityHydrationStatus.Idle
            throw cancelled
        } catch (error: IOException) {
            val reason = error.conciseReason()
            cursorStore.markFailure(source, reason, nowMs = clock.nowMs())
            return SourceSyncOutcome(
                sourceId = source,
                status = SourceSyncStatus.FAILED,
                retryable = true,
                error = reason,
            )
        } catch (error: Exception) {
            val reason = error.conciseReason()
            cursorStore.markFailure(source, reason, nowMs = clock.nowMs())
            return SourceSyncOutcome(
                sourceId = source,
                status = SourceSyncStatus.FAILED,
                retryable = false,
                error = reason,
            )
        }
    }

    /**
     * TVmaze exposes an update feed in addition to full show pages. Once a
     * successful checkpoint exists, prefer the bounded `updates:week` delta
     * cursor (which the existing adapter resumes by offset) over restarting the
     * full show-page crawl. Other sources already return update/page cursors.
     */
    private fun effectiveCursor(
        adapter: EntitySourceAdapter,
        checkpoint: SyncCheckpoint?,
    ): SyncCursor? {
        val stored = checkpoint?.let {
            if (it.cursor.isBlank() && it.etag == null && it.lastModified == null) null
            else SyncCursor(cursor = it.cursor, etag = it.etag, lastModified = it.lastModified)
        }
        if (adapter.sourceId == TVMAZE_SOURCE_ID &&
            checkpoint != null &&
            checkpoint.lastSuccessAt > 0L &&
            !checkpoint.cursor.startsWith(TVMAZE_UPDATE_PREFIX)
        ) {
            return SyncCursor(cursor = TVMAZE_WEEK_UPDATE_CURSOR)
        }
        return stored
    }

    private fun skipOutcome(
        sourceId: String,
        status: SourceSyncStatus,
        timestamp: Long,
        reason: String,
    ): SourceSyncOutcome = SourceSyncOutcome(
        sourceId = sourceId,
        status = status,
        error = reason,
        nextDueAt = if (status == SourceSyncStatus.SKIPPED_NOT_DUE) timestamp else 0L,
        coolingUntilAt = if (status == SourceSyncStatus.SKIPPED_BACKOFF) timestamp else 0L,
    )

    private fun openFailureSummary(
        mode: SyncMode?,
        startedAt: Long,
        startedNanos: Long,
        error: Exception,
    ): SyncRunSummary {
        val reason = error.conciseReason()
        _status.value = EntityHydrationStatus.Error(reason)
        return SyncRunSummary(
            mode = mode,
            seedResult = SeedImportResult.Failed(reason, error),
            outcomes = emptyList(),
            startedAt = startedAt,
            finishedAt = clock.nowMs(),
            durationMs = elapsedMs(startedNanos),
            finalEntityCount = 0L,
            finalRelationCount = 0L,
        )
    }

    private fun Exception.conciseReason(): String =
        message?.replace(Regex("\\s+"), " ")?.trim()?.take(200)
            ?.takeIf { it.isNotEmpty() }
            ?: javaClass.simpleName

    private fun elapsedMs(startedNanos: Long): Long =
        ((System.nanoTime() - startedNanos).coerceAtLeast(0L)) / 1_000_000L

    companion object {
        const val TVMAZE_SOURCE_ID: String = "tvmaze"
        const val TVMAZE_UPDATE_PREFIX: String = "updates:"
        const val TVMAZE_WEEK_UPDATE_CURSOR: String = "updates:week:0"

        const val DEFAULT_PER_SOURCE_TIMEOUT_MS: Long = 45_000L
        const val DEFAULT_RUN_BUDGET_MS: Long = 180_000L
        const val DEFAULT_MAX_ATTEMPTS: Int = 5

        private val SEED_META_KEYS = listOf(
            EntitySeedImporter.META_SEED_SCHEMA_VERSION,
            EntitySeedImporter.META_SEED_CONTENT_SHA256,
            EntitySeedImporter.META_SEED_FILE_SHA256,
            EntitySeedImporter.META_SEED_ENTITY_COUNT,
            EntitySeedImporter.META_SEED_RELATION_COUNT,
            EntitySeedImporter.META_SEED_IMPORTED_AT,
        )

        /**
         * Retry only on transient seed failure or when every attempted source
         * failed retryably (partial success or all skipped/cooling/not-due is
         * SUCCESS), bounded by [maxAttempts] total WorkManager attempts.
         */
        fun retryDecision(
            summary: SyncRunSummary,
            runAttemptCount: Int,
            maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
        ): SyncRetryDecision {
            if (runAttemptCount + 1 >= maxAttempts.coerceAtLeast(1)) {
                return SyncRetryDecision.SUCCESS
            }
            if (summary.seedResult is SeedImportResult.Failed) {
                return SyncRetryDecision.RETRY
            }
            val attempted = summary.outcomes.filter { it.status.wasAttempted }
            if (attempted.isEmpty()) return SyncRetryDecision.SUCCESS
            val hasProgress = summary.outcomes.any {
                it.status == SourceSyncStatus.SYNCED || it.status == SourceSyncStatus.NOT_MODIFIED
            }
            if (hasProgress) return SyncRetryDecision.SUCCESS
            return if (attempted.all { it.retryable }) {
                SyncRetryDecision.RETRY
            } else {
                SyncRetryDecision.SUCCESS
            }
        }
    }
}
