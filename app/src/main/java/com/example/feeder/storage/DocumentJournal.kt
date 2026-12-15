package com.example.feeder.storage

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Phase 2.8 - crash-safe append-only journal for one Feeder document.
 *
 * Each line is a self-checking record:
 *
 * ```json
 * {"sha256":"<hex>","payload":"<the document-specific operation>"}
 * ```
 *
 * Why a journal:
 *  - an append writes only the new bytes (true append on the app-private
 *    backend) instead of re-serializing the whole document;
 *  - a torn/corrupt last line is detected by the checksum and ignored, so a
 *    crash mid-append never loses earlier operations;
 *  - [com.example.feeder.storage.FeedStorage] periodically folds the journal
 *    into the base document and truncates it ([JournalPolicy]).
 *
 * The journal is an implementation detail of the working store: it is NOT a
 * Feeder data document (never mirrored to the durable vault, never exported).
 * The base document is always the AI-readable JSON contract.
 *
 * Callers serialize appends and compaction (FeedStorage does it under its
 * single I/O mutex); the class itself is stateless and not thread-safe.
 *
 * Pure JVM (no Android imports) so recovery is unit-tested with
 * [FileStorageBackend] (DocumentJournalTest).
 */
class DocumentJournal(
    private val backend: StorageBackend,
    val documentName: String,
) {

    val name: String = documentName + SUFFIX

    /** Result of reading the journal. */
    data class Snapshot(
        val entries: List<String> = emptyList(),
        val invalidLines: Int = 0,
        val bytes: Long = 0,
    ) {
        val isEmpty: Boolean get() = entries.isEmpty()
    }

    @Serializable
    private data class Line(
        val sha256: String,
        val payload: String,
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /**
     * Appends [payloads] as separate journal lines. Throws when the backend
     * cannot write, so the caller keeps its in-memory state pending instead of
     * believing a lost operation was persisted.
     */
    suspend fun append(payloads: List<String>) {
        if (payloads.isEmpty()) return
        val text = buildString {
            for (payload in payloads) {
                append(json.encodeToString(Line(StorageIntegrity.sha256(payload), payload)))
                append('\n')
            }
        }
        backend.append(name, text)
    }

    suspend fun append(payload: String) = append(listOf(payload))

    /**
     * Reads every valid entry in append order. Invalid lines (torn tail, bit
     * rot in a single record) are skipped and counted; they never abort the
     * replay of the remaining records.
     */
    suspend fun read(): Snapshot {
        val text = try {
            backend.read(name)
        } catch (_: Exception) {
            null
        } ?: return Snapshot()
        val entries = ArrayList<String>()
        var invalid = 0
        for (line in text.lineSequence()) {
            if (line.isBlank()) continue
            val decoded = try {
                json.decodeFromString<Line>(line)
            } catch (_: Exception) {
                null
            }
            if (decoded == null || decoded.sha256 != StorageIntegrity.sha256(decoded.payload)) {
                invalid++
                continue
            }
            entries += decoded.payload
        }
        val bytes = try {
            backend.size(name)
        } catch (_: Exception) {
            null
        } ?: text.length.toLong()
        return Snapshot(entries = entries, invalidLines = invalid, bytes = bytes)
    }

    /** Removes the journal after it has been folded into the base document. */
    suspend fun clear() {
        try {
            backend.delete(name)
        } catch (_: Exception) {
            // A leftover journal is replayed idempotently and retried on the
            // next compaction; it can never lose data.
        }
    }

    companion object {
        const val SUFFIX = ".journal"
    }
}
