package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.SyncState
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Sync state status constants stored in `sync_state.status`. */
object SyncStatus {
    const val IDLE = "idle"
    const val SYNCING = "syncing"
    const val OK = "ok"
    const val ERROR = "error"
}

/** Typed sync checkpoint over `sync_state` + cursor envelope validators/counts. */
data class SyncCheckpoint(
    val source: String,
    val cursor: String = "",
    val etag: String? = null,
    val lastModified: String? = null,
    val lastSuccessAt: Long = 0L,
    val nextAllowedAt: Long = 0L,
    val status: String = SyncStatus.IDLE,
    val error: String = "",
    val updatedAt: Long = 0L,
    val itemCount: Int = 0,
    val totalCount: Int = 0,
)

@Serializable
private data class CursorEnvelope(
    val v: Int = 1,
    val cursor: String = "",
    val etag: String? = null,
    val lastModified: String? = null,
    val itemCount: Int = 0,
    val totalCount: Int = 0,
)

/**
 * Thin typed helpers over [EntityGraphCore]'s existing `sync_state` table.
 *
 * `cursor` stores pagination/update cursors; when validators (`etag`,
 * `lastModified`) or counts are present they are serialized into the existing
 * `cursor` text column as a small versioned JSON envelope. Legacy plain-text
 * cursors (e.g. `"cursor-live"` from 2.4 tests) remain readable unchanged, so
 * no schema migration is required.
 */
class SyncCursorStore(
    private val core: EntityGraphCore,
    private val clock: RateClock = RateClock { System.currentTimeMillis() },
) {
    fun read(source: String): SyncCheckpoint? {
        val state = core.loadSyncState(source) ?: return null
        return decode(source, state)
    }

    fun loadOrEmpty(source: String): SyncCheckpoint =
        read(source) ?: SyncCheckpoint(source = source)

    fun updateCursor(
        source: String,
        cursor: String,
        etag: String? = null,
        lastModified: String? = null,
        itemCount: Int? = null,
        totalCount: Int? = null,
        nowMs: Long = clock.nowMs(),
    ): SyncCheckpoint {
        val existing = loadOrEmpty(source)
        val next = existing.copy(
            cursor = cursor,
            etag = etag?.takeIf { it.isNotBlank() } ?: existing.etag,
            lastModified = lastModified?.takeIf { it.isNotBlank() } ?: existing.lastModified,
            itemCount = (itemCount ?: existing.itemCount).coerceAtLeast(0),
            totalCount = (totalCount ?: existing.totalCount).coerceAtLeast(0),
            updatedAt = nowMs.coerceAtLeast(0L),
        )
        save(next)
        return next
    }

    /** Replaces (or clears, when null/blank) the HTTP validators for [source]. */
    fun updateValidator(
        source: String,
        etag: String?,
        lastModified: String?,
        nowMs: Long = clock.nowMs(),
    ): SyncCheckpoint {
        val existing = loadOrEmpty(source)
        val next = existing.copy(
            etag = etag?.takeIf { it.isNotBlank() },
            lastModified = lastModified?.takeIf { it.isNotBlank() },
            updatedAt = nowMs.coerceAtLeast(0L),
        )
        save(next)
        return next
    }

    fun markSyncing(
        source: String,
        nowMs: Long = clock.nowMs(),
    ): SyncCheckpoint {
        val existing = loadOrEmpty(source)
        val next = existing.copy(
            status = SyncStatus.SYNCING,
            updatedAt = nowMs.coerceAtLeast(0L),
        )
        save(next)
        return next
    }

    fun markSuccess(
        source: String,
        nowMs: Long = clock.nowMs(),
        cursor: String? = null,
        etag: String? = null,
        lastModified: String? = null,
        itemCount: Int? = null,
        totalCount: Int? = null,
        status: String = SyncStatus.OK,
    ): SyncCheckpoint {
        val existing = loadOrEmpty(source)
        val next = existing.copy(
            cursor = cursor ?: existing.cursor,
            etag = etag?.takeIf { it.isNotBlank() } ?: existing.etag,
            lastModified = lastModified?.takeIf { it.isNotBlank() } ?: existing.lastModified,
            itemCount = (itemCount ?: existing.itemCount).coerceAtLeast(0),
            totalCount = (totalCount ?: existing.totalCount).coerceAtLeast(0),
            lastSuccessAt = nowMs.coerceAtLeast(0L),
            nextAllowedAt = 0L,
            status = status,
            error = "",
            updatedAt = nowMs.coerceAtLeast(0L),
        )
        save(next)
        return next
    }

    fun markFailure(
        source: String,
        error: String,
        nowMs: Long = clock.nowMs(),
        retryAfterMs: Long = 0L,
    ): SyncCheckpoint {
        val existing = loadOrEmpty(source)
        val safeNow = nowMs.coerceAtLeast(0L)
        val next = existing.copy(
            status = SyncStatus.ERROR,
            error = conciseError(error),
            nextAllowedAt = safeNow + retryAfterMs.coerceAtLeast(0L),
            updatedAt = safeNow,
        )
        save(next)
        return next
    }

    fun backoffRemainingMs(source: String, nowMs: Long = clock.nowMs()): Long {
        val state = core.loadSyncState(source) ?: return 0L
        return (state.nextAllowedAt - nowMs.coerceAtLeast(0L)).coerceAtLeast(0L)
    }

    fun isBackoffActive(source: String, nowMs: Long = clock.nowMs()): Boolean =
        backoffRemainingMs(source, nowMs) > 0L

    fun reset(source: String) {
        core.deleteSyncState(source)
    }

    private fun save(checkpoint: SyncCheckpoint) {
        core.saveSyncState(
            SyncState(
                source = checkpoint.source,
                cursor = encodeCursor(checkpoint),
                lastSyncedAt = checkpoint.lastSuccessAt.coerceAtLeast(0L),
                nextAllowedAt = checkpoint.nextAllowedAt.coerceAtLeast(0L),
                status = checkpoint.status,
                error = checkpoint.error,
                updatedAt = checkpoint.updatedAt.coerceAtLeast(0L),
            ),
        )
    }

    private fun encodeCursor(checkpoint: SyncCheckpoint): String {
        val hasExtras = checkpoint.etag != null ||
            checkpoint.lastModified != null ||
            checkpoint.itemCount != 0 ||
            checkpoint.totalCount != 0
        if (!hasExtras) return checkpoint.cursor
        return json.encodeToString(
            CursorEnvelope(
                cursor = checkpoint.cursor,
                etag = checkpoint.etag,
                lastModified = checkpoint.lastModified,
                itemCount = checkpoint.itemCount,
                totalCount = checkpoint.totalCount,
            ),
        )
    }

    private fun decode(source: String, state: SyncState): SyncCheckpoint {
        val rawCursor = state.cursor
        val envelope = if (rawCursor.startsWith("{\"v\":1")) {
            runCatching { json.decodeFromString<CursorEnvelope>(rawCursor) }.getOrNull()
        } else {
            null
        }
        return SyncCheckpoint(
            source = source,
            cursor = envelope?.cursor ?: rawCursor,
            etag = envelope?.etag,
            lastModified = envelope?.lastModified,
            lastSuccessAt = state.lastSyncedAt,
            nextAllowedAt = state.nextAllowedAt,
            status = state.status,
            error = state.error,
            updatedAt = state.updatedAt,
            itemCount = envelope?.itemCount ?: 0,
            totalCount = envelope?.totalCount ?: 0,
        )
    }

    private fun conciseError(raw: String): String =
        raw.replace(Regex("(?s)<[^>]*>"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(200)

    private companion object {
        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
}
