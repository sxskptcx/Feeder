package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityRecord
import com.example.feeder.graph.EntityTextPolicy
import kotlinx.coroutines.CancellationException

/** Persisted/resumable cursor plus HTTP validators handed to a source adapter. */
data class SyncCursor(
    val cursor: String = "",
    val etag: String? = null,
    val lastModified: String? = null,
) {
    val page: Int? get() = cursor.toIntOrNull()
}

/** Canonical entity identity inside a parsed batch: the same (kind, normalized_name) key as SQLite. */
data class EntityKey(
    val kind: String,
    val normalizedName: String,
) {
    companion object {
        fun of(kind: String, name: String): EntityKey =
            EntityKey(kind.trim().lowercase(), EntityTextPolicy.normalizeName(name))

        fun of(record: EntityRecord): EntityKey =
            EntityKey(
                record.kind.trim().lowercase(),
                EntityTextPolicy.normalizeName(record.normalizedName.ifBlank { record.name }),
            )
    }
}

/** Relation whose endpoints are resolved to database ids after batch upsert. */
data class EntityRelationDraft(
    val subjectKey: EntityKey,
    val predicate: String,
    val objectKey: EntityKey,
    val weight: Double = 0.5,
)

/** Clean outcome of one adapter sync call. */
sealed interface EntitySyncResult {
    data class Batch(
        val entities: List<EntityRecord>,
        val relations: List<EntityRelationDraft> = emptyList(),
        val nextCursor: SyncCursor? = null,
        val hasMore: Boolean = false,
        val etag: String? = null,
        val lastModified: String? = null,
        val skippedCount: Int = 0,
        val rawCount: Int = 0,
    ) : EntitySyncResult

    data class NotModified(
        val etag: String? = null,
        val lastModified: String? = null,
    ) : EntitySyncResult

    data class RateLimited(val retryAfterMs: Long) : EntitySyncResult

    data class Unavailable(val reason: String) : EntitySyncResult

    data class Failed(val reason: String, val retryable: Boolean = false) : EntitySyncResult
}

/**
 * Shared contract for every live knowledge-graph source adapter (2.6a/b/c, 2.7).
 *
 * Adapters own the HTTP request shape and pure parser; they never touch the DB.
 * [EntityBatchApplier] / the sync worker upserts the returned batch.
 */
interface EntitySourceAdapter {
    val sourceId: String
    val bucketKey: String
    val defaultCadenceMs: Long
    val enabledByDefault: Boolean
    val attributionNote: String? get() = null
    val disabledReason: String? get() = null

    suspend fun fetchBatch(cursor: SyncCursor?, httpClient: EntityHttpClient): EntitySyncResult
}

internal data class AdapterPage(
    val parsed: ParsedSourceBatch,
    val nextCursor: SyncCursor? = null,
    val hasMore: Boolean = false,
)

internal class EntityParseException(message: String) : IllegalArgumentException(message)

/**
 * Shared HTTP/result translation for adapters: conditional GET, 304, persisted
 * 429/503 cooldown reporting, parse failure isolation and cancellation passthrough.
 */
internal suspend fun fetchParsedSource(
    httpClient: EntityHttpClient,
    request: EntityHttpRequest,
    bucketKey: String,
    notFoundResult: (() -> EntitySyncResult)? = null,
    parse: (String) -> AdapterPage,
): EntitySyncResult {
    val result = try {
        httpClient.execute(request.copy(bucket = bucketKey))
    } catch (cancelled: CancellationException) {
        throw cancelled
    }
    return when (result) {
        is EntityHttpResult.NotModified -> EntitySyncResult.NotModified(
            etag = result.etag,
            lastModified = result.lastModified,
        )
        is EntityHttpResult.Failure -> {
            if (result.status == 404 && notFoundResult != null) {
                notFoundResult()
            } else if (result.status == 429 || result.status == 503) {
                val persistedCooldown = httpClient.cooldownRemainingMs(bucketKey)
                EntitySyncResult.RateLimited(maxOf(result.retryAfterMs, persistedCooldown))
            } else {
                EntitySyncResult.Failed(
                    reason = result.error,
                    retryable = result.retryable,
                )
            }
        }
        is EntityHttpResult.Success -> {
            val page = try {
                parse(result.body)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val detail = error.message?.replace(Regex("\\s+"), " ")?.trim()?.take(160)
                return EntitySyncResult.Failed(
                    reason = if (detail.isNullOrBlank()) "Invalid response payload" else detail,
                    retryable = false,
                )
            }
            EntitySyncResult.Batch(
                entities = page.parsed.entities,
                relations = page.parsed.relations,
                nextCursor = page.nextCursor,
                hasMore = page.hasMore,
                etag = result.etag,
                lastModified = result.lastModified,
                skippedCount = page.parsed.skippedCount,
                rawCount = page.parsed.rawCount,
            )
        }
    }
}
