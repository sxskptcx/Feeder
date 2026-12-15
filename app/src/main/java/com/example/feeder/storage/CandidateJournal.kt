package com.example.feeder.storage

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Phase 2.8 - the operation format written to the candidate journal.
 *
 * Two operations are enough to cover every candidate mutation:
 *  - `put`: a complete candidate row (discovery append or metadata refresh);
 *  - `flags`: played/rejected marks for a batch of ids (the coalesced
 *    [PendingCandidateFlags] flush).
 *
 * Replay is idempotent and order-preserving: a crash after the base document
 * was written but before the journal was truncated simply replays the same
 * operations, and a `put` replaces the row in place instead of duplicating it.
 */
@Serializable
internal data class CandidateJournalEntry(
    val kind: String,
    val item: FeedItem? = null,
    val played: List<Long> = emptyList(),
    val rejected: List<Long> = emptyList(),
    /** When the played flags were observed (for watch-history retention). */
    val at: Long = 0,
)

/** Pure encode/replay rules for [CandidateJournalEntry]. */
internal object CandidateJournalCodec {

    const val KIND_PUT = "put"
    const val KIND_FLAGS = "flags"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    fun put(item: FeedItem): String =
        json.encodeToString(CandidateJournalEntry(kind = KIND_PUT, item = item))

    fun flags(played: List<Long>, rejected: List<Long>, at: Long): String? {
        if (played.isEmpty() && rejected.isEmpty()) return null
        return json.encodeToString(
            CandidateJournalEntry(
                kind = KIND_FLAGS,
                played = played,
                rejected = rejected,
                at = at,
            ),
        )
    }

    /**
     * Applies [entries] on top of [base] (the last compacted document).
     * Malformed entries are skipped: a corrupt journal record must never take
     * the whole pool down with it.
     */
    fun replay(base: List<FeedItem>, entries: List<String>): List<FeedItem> {
        if (entries.isEmpty()) return base
        val rows = LinkedHashMap<Long, FeedItem>(base.size + entries.size)
        for (item in base) rows[item.id] = item
        for (raw in entries) {
            val entry = try {
                json.decodeFromString<CandidateJournalEntry>(raw)
            } catch (_: Exception) {
                continue
            }
            when (entry.kind) {
                KIND_PUT -> entry.item?.takeIf { it.id > 0L }?.let { rows[it.id] = it }
                KIND_FLAGS -> {
                    for (id in entry.played) {
                        val row = rows[id] ?: continue
                        rows[id] = row.copy(
                            played = true,
                            playedAt = if (row.playedAt > 0) row.playedAt else entry.at,
                        )
                    }
                    for (id in entry.rejected) {
                        val row = rows[id] ?: continue
                        rows[id] = row.copy(rejected = true)
                    }
                }
                else -> Unit
            }
        }
        return rows.values.toList()
    }
}
