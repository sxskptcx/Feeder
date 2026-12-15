package com.example.feeder.ai

import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.EvidencePolicy
import com.example.feeder.storage.StoredEatEvent
import kotlinx.serialization.Serializable
import java.security.MessageDigest

/**
 * Sidecar metadata for eats that were captured before (or without) the
 * embedded evidence card (2.9a.1).
 *
 * Why a sidecar instead of rewriting eat_events.json:
 *  - eat_events.json is the append-only source of truth; enrichment must never
 *    rewrite or risk the user's signal.
 *  - The hot log and monthly archive shards stay small and immutable.
 *  - The sidecar is derived data: it can be pruned, rebuilt or deleted without
 *    losing a single eat.
 *
 * Entries are keyed by [EatEnrichmentPolicy.eventKey], a deterministic
 * timestamp+URL identity shared with the eat event. Reads overlay the sidecar
 * on the event's embedded evidence.
 */
@Serializable
data class StoredEatEnrichment(
    val format: String = EatEnrichmentPolicy.FORMAT,
    val version: Int = EatEnrichmentPolicy.VERSION,
    val items: List<StoredEnrichmentEntry> = emptyList(),
)

/** One enriched evidence card, keyed to one eat event identity. */
@Serializable
data class StoredEnrichmentEntry(
    val key: String = "",
    val evidence: EatEvidence = EatEvidence(),
    val updatedAt: Long = 0,
)

/**
 * Pure, JVM-testable rules for the enrichment sidecar: identity, bounds,
 * newest-wins merging and pruning against the live eat history.
 */
object EatEnrichmentPolicy {

    const val FORMAT: String = "feeder-eat-enrichment"
    const val VERSION: Int = 1

    /** Bounded cache: derived data for the newest eats is enough. */
    const val MAX_ENTRIES: Int = 5_000

    /** Readable keys stay readable; only absurd URLs are hashed. */
    const val MAX_KEY_CHARS: Int = 512
    private const val HASHED_KEY_CHARS: Int = 32

    private const val HEX = "0123456789abcdef"

    /**
     * Stable identity of an eat event: timestamp + page URL. Two events with
     * the same identity are the same eat (the archive merge dedupes them the
     * same way), so the sidecar can never attach evidence to the wrong video.
     */
    fun eventKey(event: StoredEatEvent): String {
        val raw = "${event.timestamp}|${event.pageUrl}"
        if (raw.length <= MAX_KEY_CHARS) return raw
        return "${event.timestamp}|${sha256(raw).take(HASHED_KEY_CHARS)}"
    }

    /** Cleans one entry; returns null when there is no usable identity. */
    fun sanitize(raw: StoredEnrichmentEntry): StoredEnrichmentEntry? {
        val key = cleanKey(raw.key)
        if (key.isEmpty()) return null
        return StoredEnrichmentEntry(
            key = key,
            evidence = EvidencePolicy.sanitize(raw.evidence),
            updatedAt = raw.updatedAt.coerceAtLeast(0),
        )
    }

    /**
     * Deduplicates by key (newest updatedAt wins), sanitizes and sorts by key
     * so the on-disk document is deterministic.
     */
    fun merge(entries: List<StoredEnrichmentEntry>): List<StoredEnrichmentEntry> {
        val byKey = LinkedHashMap<String, StoredEnrichmentEntry>()
        for (entry in entries) {
            val clean = sanitize(entry) ?: continue
            val existing = byKey[clean.key]
            if (existing == null || clean.updatedAt >= existing.updatedAt) {
                byKey[clean.key] = clean
            }
        }
        return byKey.values.sortedBy { it.key }
    }

    /** Inserts or replaces one entry, keeping the document merged. */
    fun upsert(
        entries: List<StoredEnrichmentEntry>,
        entry: StoredEnrichmentEntry,
    ): List<StoredEnrichmentEntry> {
        val clean = sanitize(entry) ?: return merge(entries)
        return merge(entries.filterNot { it.key == clean.key } + clean)
    }

    /**
     * Drops entries whose eat event no longer exists and bounds the newest
     * [maxEntries]. An EMPTY [liveKeys] is treated as "unknown" and only
     * merged: a corrupt/empty read must never wipe the sidecar.
     */
    fun prune(
        entries: List<StoredEnrichmentEntry>,
        liveKeys: Set<String>,
        maxEntries: Int = MAX_ENTRIES,
    ): List<StoredEnrichmentEntry> {
        val merged = merge(entries)
        if (liveKeys.isEmpty()) return merged
        if (maxEntries <= 0) return emptyList()
        val live = merged.filter { it.key in liveKeys }
        if (live.size <= maxEntries) return live
        return live
            .sortedWith(
                compareByDescending<StoredEnrichmentEntry> { it.updatedAt }
                    .thenBy { it.key },
            )
            .take(maxEntries)
            .sortedBy { it.key }
    }

    /** What the next backfill run should process and where to resume. */
    data class BackfillSelection(
        val events: List<StoredEatEvent> = emptyList(),
        val nextCursor: Int = 0,
        val pending: Int = 0,
    )

    /**
     * Picks up to [maxPerRun] legacy eats (no embedded evidence, no sidecar
     * entry yet), rotating from [cursor] so a dead URL cannot block the rest.
     * Pure so the worker's scheduling rules are unit-testable.
     */
    fun selectBackfill(
        events: List<StoredEatEvent>,
        enrichedKeys: Set<String>,
        cursor: Int,
        maxPerRun: Int,
    ): BackfillSelection {
        if (maxPerRun <= 0) return BackfillSelection()
        val eligible = events.filter {
            eventKey(it) !in enrichedKeys &&
                (it.evidence == null || !hasResolverMetadata(it.evidence))
        }
        if (eligible.isEmpty()) return BackfillSelection()
        val start = Math.floorMod(cursor, eligible.size)
        val rotated = eligible.drop(start) + eligible.take(start)
        val batch = rotated.take(maxPerRun)
        return BackfillSelection(
            events = batch,
            nextCursor = (start + batch.size) % eligible.size,
            pending = eligible.size,
        )
    }

    /**
     * True when the embedded card already carries something the resolver
     * contributed. Thin cards (title-only capture) are eligible for one
     * backfill attempt; the resulting sidecar entry then marks them done, so
     * a platform that exposes nothing is never retried forever.
     */
    fun hasResolverMetadata(evidence: EatEvidence): Boolean =
        evidence.tags.isNotEmpty() ||
            evidence.categories.isNotEmpty() ||
            evidence.language.isNotBlank() ||
            evidence.creatorSubscribers > 0 ||
            evidence.enrichmentSource.contains(EvidencePolicy.SOURCE_RESOLVER_METADATA)

    /**
     * The evidence the AI should read for [event]: embedded card, sidecar card,
     * or both merged. Returns null when neither exists.
     */
    fun overlay(
        event: StoredEatEvent,
        enrichment: Map<String, StoredEnrichmentEntry>,
    ): EatEvidence? {
        val base = event.evidence
        val extra = enrichment[eventKey(event)]?.evidence
        return when {
            base == null -> extra
            extra == null -> base
            else -> EvidencePolicy.merge(base, extra)
        }
    }

    private fun cleanKey(raw: String): String =
        raw
            .filter { it.code >= 0x20 && it.code != 0x7F }
            .trim()
            .take(MAX_KEY_CHARS)

    private fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
        return buildString(digest.size * 2) {
            for (byte in digest) {
                val value = byte.toInt() and 0xFF
                append(HEX[value ushr 4])
                append(HEX[value and 0x0F])
            }
        }
    }
}
