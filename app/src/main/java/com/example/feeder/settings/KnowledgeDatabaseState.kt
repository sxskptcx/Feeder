package com.example.feeder.settings

import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.EntitySeedImporter
import com.example.feeder.graph.SeedImportPhase
import com.example.feeder.graph.sync.EntityHydrationStatus
import com.example.feeder.graph.sync.EntitySourceAdapter
import com.example.feeder.graph.sync.EntitySourceRegistry
import com.example.feeder.graph.sync.EntitySourceSnapshot
import com.example.feeder.graph.sync.SyncCursorStore
import com.example.feeder.graph.sync.SyncStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Seed hydration state shown in the Settings "Knowledge database" card. */
enum class KnowledgeSeedStatus {
    EMPTY,
    SEEDED,
    IMPORTING,
    ERROR,
}

/** One entity kind/count row, sorted by count descending. */
data class EntityKindCount(
    val kind: String,
    val count: Long,
)

/** One source row in the expandable per-source breakdown. */
data class KnowledgeSourceRow(
    val sourceId: String,
    val enabled: Boolean,
    val statusLabel: String,
    val ingestedLabel: String? = null,
    val cooldownLabel: String? = null,
    val lastSyncedLabel: String? = null,
    val error: String? = null,
    val disabledReason: String? = null,
)

/** Immutable UI state rendered by [KnowledgeDatabaseCard]. */
data class KnowledgeDatabaseUiState(
    val loading: Boolean = true,
    val totalEntities: Long = 0L,
    val totalRelations: Long = 0L,
    val kinds: List<EntityKindCount> = emptyList(),
    val seedStatus: KnowledgeSeedStatus = KnowledgeSeedStatus.EMPTY,
    val seedVersion: Int? = null,
    val seedImportedAt: Long? = null,
    val lastSyncedAt: Long = 0L,
    val lastSyncedLabel: String = "Never",
    val sources: List<KnowledgeSourceRow> = emptyList(),
    val disabledSources: List<KnowledgeSourceRow> = emptyList(),
    val attributions: List<String> = emptyList(),
    val hydrationLabel: String = "Ready",
    val hydrationDetail: String? = null,
    val hydrationProgress: Float? = null,
    val hydrationBusy: Boolean = false,
    val hydrationIsError: Boolean = false,
    val loadError: String? = null,
)

/** Presentation of [EntityHydrationStatus] for the card header/progress bar. */
data class KnowledgeHydrationPresentation(
    val label: String,
    val detail: String? = null,
    val progress: Float? = null,
    val busy: Boolean = false,
    val isError: Boolean = false,
)

/** Pure formatting/state-mapping helpers (JVM-testable, no Android dependencies). */
object KnowledgeDatabaseFormat {
    fun formatCount(count: Long): String = String.format(Locale.US, "%,d", count)

    fun formatLastSynced(timestampMs: Long, nowMs: Long): String {
        if (timestampMs <= 0L) return "Never"
        val delta = (nowMs - timestampMs).coerceAtLeast(0L)
        return when {
            delta < 60_000L -> "Just now"
            delta < 3_600_000L -> "${delta / 60_000L}m ago"
            delta < 86_400_000L -> "${delta / 3_600_000L}h ago"
            delta < 7L * 86_400_000L -> "${delta / 86_400_000L}d ago"
            else -> Instant.ofEpochMilli(timestampMs)
                .atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.getDefault()))
        }
    }

    /** Null when not cooling; otherwise a compact countdown such as `2m 5s`. */
    fun formatCooldownRemaining(remainingMs: Long): String? {
        if (remainingMs <= 0L) return null
        val totalSeconds = (remainingMs + 999L) / 1000L
        val days = totalSeconds / 86_400L
        val hours = (totalSeconds % 86_400L) / 3_600L
        val minutes = (totalSeconds % 3_600L) / 60L
        val seconds = totalSeconds % 60L
        return when {
            days > 0L -> if (hours > 0L) "${days}d ${hours}h" else "${days}d"
            hours > 0L -> if (minutes > 0L) "${hours}h ${minutes}m" else "${hours}h"
            minutes > 0L -> if (seconds > 0L) "${minutes}m ${seconds}s" else "${minutes}m"
            else -> "${seconds}s"
        }
    }

    /**
     * Never surfaces raw HTML or stack frames in Settings: strips tags/entities,
     * collapses whitespace, drops stack-trace tails and truncates to [maxChars].
     */
    fun sanitizeError(raw: String, maxChars: Int = 140): String {
        if (raw.isBlank() || maxChars <= 0) return ""
        var text = raw
            .replace(Regex("(?is)<(script|style)[^>]*>.*?</\\1>"), " ")
            .replace(Regex("(?is)<[^>]*>"), " ")
            .replace("&nbsp;", " ", ignoreCase = true)
            .replace("&amp;", "&", ignoreCase = true)
            .replace("&lt;", " ", ignoreCase = true)
            .replace("&gt;", " ", ignoreCase = true)
            .replace("&quot;", "\"", ignoreCase = true)
            .replace("&#39;", "'", ignoreCase = true)
            .replace(Regex("\\s+"), " ")
            .trim()
        val stackCut = Regex("\\s+(?:at\\s+[\\w.$]+\\([^)]*\\)|Caused by:)").find(text)
        if (stackCut != null) {
            text = text.substring(0, stackCut.range.first).trim()
        }
        if (text.isEmpty()) return ""
        return if (text.length <= maxChars) {
            text
        } else {
            text.take(maxChars - 1).trimEnd() + "…"
        }
    }

    fun present(status: EntityHydrationStatus): KnowledgeHydrationPresentation = when (status) {
        EntityHydrationStatus.Idle -> KnowledgeHydrationPresentation(label = "Ready")
        is EntityHydrationStatus.Seeding -> presentSeeding(status.phase)
        is EntityHydrationStatus.Syncing -> KnowledgeHydrationPresentation(
            label = "Syncing ${status.sourceId}",
            detail = "${status.completed} / ${status.total} sources",
            progress = if (status.total > 0) {
                (status.completed.toFloat() / status.total.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            },
            busy = true,
        )
        is EntityHydrationStatus.Complete -> KnowledgeHydrationPresentation(
            label = "Up to date",
            detail = summaryDetail(status),
        )
        is EntityHydrationStatus.Error -> KnowledgeHydrationPresentation(
            label = "Error",
            detail = sanitizeError(status.reason).ifBlank { "Sync failed" },
            isError = true,
        )
    }

    private fun presentSeeding(phase: SeedImportPhase): KnowledgeHydrationPresentation = when (phase) {
        SeedImportPhase.Idle -> KnowledgeHydrationPresentation(
            label = "Importing seed",
            detail = "Preparing bundled seed…",
            busy = true,
        )
        SeedImportPhase.Checking -> KnowledgeHydrationPresentation(
            label = "Importing seed",
            detail = "Checking bundled seed…",
            busy = true,
        )
        is SeedImportPhase.Importing -> {
            val total = phase.totalEntities.toLong() + phase.totalRelations.toLong()
            val done = phase.entities.toLong() + phase.relations.toLong()
            KnowledgeHydrationPresentation(
                label = "Importing seed",
                detail = "Importing seed · ${formatCount(phase.entities.toLong())} / " +
                    "${formatCount(phase.totalEntities.toLong())} entities",
                progress = if (total > 0L) (done.toFloat() / total.toFloat()).coerceIn(0f, 1f) else null,
                busy = true,
            )
        }
        SeedImportPhase.IndexingFts -> KnowledgeHydrationPresentation(
            label = "Importing seed",
            detail = "Indexing search…",
            busy = true,
        )
        SeedImportPhase.Complete -> KnowledgeHydrationPresentation(
            label = "Up to date",
            detail = "Bundled seed ready",
            progress = 1f,
        )
        is SeedImportPhase.Failed -> KnowledgeHydrationPresentation(
            label = "Seed error",
            detail = sanitizeError(phase.reason).ifBlank { "Seed import failed" },
            isError = true,
        )
    }

    private fun summaryDetail(status: EntityHydrationStatus.Complete): String {
        val summary = status.summary
        if (summary.mode == null) return "Bundled seed ready"
        val parts = ArrayList<String>()
        parts += "${summary.syncedCount} synced"
        if (summary.notModifiedCount > 0) parts += "${summary.notModifiedCount} unchanged"
        if (summary.rateLimitedCount > 0) parts += "${summary.rateLimitedCount} rate-limited"
        if (summary.unavailableCount > 0) parts += "${summary.unavailableCount} unavailable"
        if (summary.failedCount > 0) parts += "${summary.failedCount} failed"
        if (summary.skippedCount > 0) parts += "${summary.skippedCount} skipped"
        return parts.joinToString(" · ")
    }
}

/** Reads live database/source metadata into [KnowledgeDatabaseUiState] on [Dispatchers.IO]. */
class KnowledgeDatabaseStateLoader(
    private val openCore: suspend () -> EntityGraphCore,
    private val statusProvider: () -> EntityHydrationStatus = { EntityHydrationStatus.Idle },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val adaptersProvider: () -> List<EntitySourceAdapter> = { EntitySourceRegistry.allAdapters() },
) {
    suspend fun load(): KnowledgeDatabaseUiState = withContext(Dispatchers.IO) {
        KnowledgeDatabaseStateMapper.fromCore(
            core = openCore(),
            status = statusProvider(),
            nowMs = clock(),
            adapters = adaptersProvider(),
        )
    }
}

/** Pure mapper from the production graph core to the Settings card state. */
object KnowledgeDatabaseStateMapper {
    fun fromCore(
        core: EntityGraphCore,
        status: EntityHydrationStatus,
        nowMs: Long,
        adapters: List<EntitySourceAdapter> = EntitySourceRegistry.allAdapters(),
    ): KnowledgeDatabaseUiState {
        val counts = EntitySourceRegistry.entityCounts(core)
        val cursorStore = SyncCursorStore(core)
        val snapshots = EntitySourceRegistry.snapshots(
            core = core,
            adapters = adapters,
            cursorStore = cursorStore,
        )
        val kinds = counts.byKind.entries
            .sortedWith(compareByDescending<Map.Entry<String, Long>> { it.value }.thenBy { it.key })
            .map { EntityKindCount(kind = it.key, count = it.value) }

        val seedVersion = core.meta(EntitySeedImporter.META_SEED_SCHEMA_VERSION)?.toIntOrNull()
        val seedImportedAt = core.meta(EntitySeedImporter.META_SEED_IMPORTED_AT)?.toLongOrNull()
        val seedMetaPresent = seedVersion != null ||
            seedImportedAt != null ||
            core.meta(EntitySeedImporter.META_SEED_ENTITY_COUNT) != null
        val seedStatus = when {
            status is EntityHydrationStatus.Seeding && status.phase is SeedImportPhase.Failed ->
                KnowledgeSeedStatus.ERROR
            status is EntityHydrationStatus.Seeding -> KnowledgeSeedStatus.IMPORTING
            status is EntityHydrationStatus.Error -> KnowledgeSeedStatus.ERROR
            seedMetaPresent || counts.totalEntities > 0L -> KnowledgeSeedStatus.SEEDED
            else -> KnowledgeSeedStatus.EMPTY
        }

        val sourceRows = snapshots.map { sourceRow(it, nowMs) }
        val activeSources = sourceRows.filter { it.enabled }
        val disabledSources = sourceRows.filterNot { it.enabled }

        val lastSyncedAt = snapshots
            .filter { it.descriptor.isEnabled }
            .mapNotNull { it.checkpoint?.lastSuccessAt }
            .filter { it > 0L }
            .maxOrNull() ?: 0L

        val attributions = adapters
            .asSequence()
            .filter { it.enabledByDefault }
            .mapNotNull { it.attributionNote?.trim()?.takeIf { note -> note.isNotEmpty() } }
            .distinct()
            .toList()

        val hydration = KnowledgeDatabaseFormat.present(status)
        return KnowledgeDatabaseUiState(
            loading = false,
            totalEntities = counts.totalEntities,
            totalRelations = counts.totalRelations,
            kinds = kinds,
            seedStatus = seedStatus,
            seedVersion = seedVersion,
            seedImportedAt = seedImportedAt,
            lastSyncedAt = lastSyncedAt,
            lastSyncedLabel = KnowledgeDatabaseFormat.formatLastSynced(lastSyncedAt, nowMs),
            sources = activeSources,
            disabledSources = disabledSources,
            attributions = attributions,
            hydrationLabel = hydration.label,
            hydrationDetail = hydration.detail,
            hydrationProgress = hydration.progress,
            hydrationBusy = hydration.busy,
            hydrationIsError = hydration.isError,
        )
    }

    private fun sourceRow(snapshot: EntitySourceSnapshot, nowMs: Long): KnowledgeSourceRow {
        val descriptor = snapshot.descriptor
        if (!descriptor.isEnabled) {
            return KnowledgeSourceRow(
                sourceId = descriptor.sourceId,
                enabled = false,
                statusLabel = "Disabled",
                disabledReason = KnowledgeDatabaseFormat
                    .sanitizeError(descriptor.disabledReason ?: "Disabled by default")
                    .ifBlank { "Disabled by default" },
            )
        }
        val checkpoint = snapshot.checkpoint
        val statusLabel = when {
            checkpoint == null -> "Not synced yet"
            checkpoint.status == SyncStatus.OK -> "Synced"
            checkpoint.status == SyncStatus.ERROR -> "Error"
            checkpoint.status == SyncStatus.SYNCING -> "Syncing"
            else -> "Idle"
        }
        val ingestedLabel = if (checkpoint != null && (checkpoint.itemCount > 0 || checkpoint.totalCount > 0)) {
            if (checkpoint.totalCount > 0) {
                "${KnowledgeDatabaseFormat.formatCount(checkpoint.itemCount.toLong())} / " +
                    "${KnowledgeDatabaseFormat.formatCount(checkpoint.totalCount.toLong())} ingested"
            } else {
                "${KnowledgeDatabaseFormat.formatCount(checkpoint.itemCount.toLong())} ingested"
            }
        } else {
            null
        }
        val coolingUntil = maxOf(
            snapshot.backoffUntilAt,
            snapshot.nextAllowedAt,
            checkpoint?.nextAllowedAt ?: 0L,
        )
        val cooldownLabel = KnowledgeDatabaseFormat
            .formatCooldownRemaining(coolingUntil - nowMs)
            ?.let { "Cooling down · $it" }
        val error = if (checkpoint != null && checkpoint.status == SyncStatus.ERROR && checkpoint.error.isNotBlank()) {
            KnowledgeDatabaseFormat.sanitizeError(checkpoint.error).ifBlank { null }
        } else {
            null
        }
        val lastSyncedLabel = checkpoint?.lastSuccessAt
            ?.takeIf { it > 0L }
            ?.let { KnowledgeDatabaseFormat.formatLastSynced(it, nowMs) }
        return KnowledgeSourceRow(
            sourceId = descriptor.sourceId,
            enabled = true,
            statusLabel = statusLabel,
            ingestedLabel = ingestedLabel,
            cooldownLabel = cooldownLabel,
            lastSyncedLabel = lastSyncedLabel,
            error = error,
        )
    }
}
