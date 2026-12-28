package com.example.feeder.discovery

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * One persisted discovery query history record.
 *
 * The first four fields beyond [query] are optional metadata used by the Phase 3.3
 * graph cooldown/dedupe planner. All defaults keep legacy stored query strings
 * decodable without metadata.
 */
@Serializable
data class QueryHistoryEntry(
    val query: String,
    val lastUsedAtMs: Long = 0L,
    val seedEntityId: Long = 0L,
    val targetEntityId: Long = 0L,
    val matchedTopic: String = "",
    val domain: String = "",
)

/**
 * Pure-JVM codec for [QueryHistoryEntry] plus the legacy newline-separated
 * `recent` query-string key used before Phase 3.3.
 *
 * Decoding is intentionally forgiving: missing/unknown JSON fields fall back to
 * defaults (`ignoreUnknownKeys = true`) and corrupt metadata falls back to the
 * legacy query list so existing stored history never blocks discovery.
 */
object QueryHistoryCodec {
    /** Rich metadata history cap (larger than the legacy 150-term rolling query window). */
    const val MAX_ENTRIES: Int = 600

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val MULTI_SPACE = Regex("\\s+")

    fun cleanQuery(raw: String): String =
        raw.trim().replace(MULTI_SPACE, " ").take(QueryMixPolicy.MAX_QUERY_CHARS).trim()

    fun sanitize(entry: QueryHistoryEntry): QueryHistoryEntry? {
        val clean = cleanQuery(entry.query)
        if (clean.isEmpty()) return null
        return entry.copy(
            query = clean,
            lastUsedAtMs = entry.lastUsedAtMs.coerceAtLeast(0L),
            seedEntityId = entry.seedEntityId.coerceAtLeast(0L),
            targetEntityId = entry.targetEntityId.coerceAtLeast(0L),
            matchedTopic = entry.matchedTopic.trim().replace(MULTI_SPACE, " "),
            domain = entry.domain.trim(),
        )
    }

    fun decodeLegacy(raw: String?): List<QueryHistoryEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split('\n')
            .map(::cleanQuery)
            .filter { it.isNotEmpty() }
            .map { QueryHistoryEntry(query = it) }
            .takeLast(MAX_ENTRIES)
    }

    fun decode(entriesJson: String?, legacyRaw: String?): List<QueryHistoryEntry> {
        val parsed = entriesJson
            ?.takeIf { it.isNotBlank() }
            ?.let { raw ->
                runCatching { json.decodeFromString<List<QueryHistoryEntry>>(raw) }.getOrNull()
            }
            ?.mapNotNull(::sanitize)
            ?.takeLast(MAX_ENTRIES)
            .orEmpty()
        if (parsed.isNotEmpty()) return parsed
        return decodeLegacy(legacyRaw)
    }

    fun encode(entries: Collection<QueryHistoryEntry>): String {
        val clean = entries.mapNotNull(::sanitize).takeLast(MAX_ENTRIES)
        return json.encodeToString(clean)
    }

    fun legacyQueries(entries: Collection<QueryHistoryEntry>, limit: Int = FallbackQueryPolicy.COOLDOWN_SIZE): String =
        entries.mapNotNull(::sanitize)
            .takeLast(limit.coerceAtLeast(1))
            .joinToString("\n") { it.query }

    /** Merge new entries by case-insensitive query key (newest occurrence wins). */
    fun merge(
        existing: Collection<QueryHistoryEntry>,
        incoming: Collection<QueryHistoryEntry>,
    ): List<QueryHistoryEntry> {
        val merged = ArrayList<QueryHistoryEntry>()
        for (entry in existing) sanitize(entry)?.let { merged += it }
        for (raw in incoming) {
            val entry = sanitize(raw) ?: continue
            val key = entry.query.lowercase()
            merged.removeAll { it.query.equals(key, ignoreCase = true) }
            merged += entry
        }
        return merged.takeLast(MAX_ENTRIES)
    }
}
