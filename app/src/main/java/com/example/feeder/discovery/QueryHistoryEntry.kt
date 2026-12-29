package com.example.feeder.discovery

import com.example.feeder.graph.QueryTextKey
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

    /**
     * Normalized lookup/merge key: lowercase, punctuation/whitespace
     * normalized, and basic stemmed per token. "Fortnite edits" and
     * "  fortnite   edit " therefore share the same key.
     */
    fun normalizedKey(raw: String): String {
        val clean = cleanQuery(raw)
        if (clean.isEmpty()) return ""
        return QueryTextKey.of(clean).stems
            .filter { it.isNotEmpty() }
            .joinToString(" ")
    }

    /** Newest entry matching [query] by normalized key, or null. */
    fun find(entries: Collection<QueryHistoryEntry>, query: String): QueryHistoryEntry? {
        val key = normalizedKey(query)
        if (key.isEmpty()) return null
        return entries.lastOrNull { normalizedKey(it.query) == key }
    }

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

    /**
     * Rich history entries for actually routed/dispatched menu and fallback
     * queries only. Unrouted generated graph candidates are deliberately absent
     * (graph candidates are persisted through GraphQueryProvider.recordDispatched).
     */
    fun dispatchedMenuFallbackEntries(
        routes: Map<String, Collection<QueryMixPolicy.Query>>,
        nowMs: Long,
    ): List<QueryHistoryEntry> = routes.values
        .asSequence()
        .flatten()
        .filter {
            it.reason == QueryMixPolicy.REASON_MENU ||
                it.reason == QueryMixPolicy.REASON_FALLBACK
        }
        .distinctBy { normalizedKey(it.text) }
        .map { query ->
            QueryHistoryEntry(
                query = cleanQuery(query.text),
                lastUsedAtMs = nowMs.coerceAtLeast(0L),
                matchedTopic = if (query.reason == QueryMixPolicy.REASON_MENU) {
                    query.menuItem
                } else {
                    ""
                },
            )
        }
        .toList()

    /** Merge new entries by normalized (case/whitespace/stem) query key (newest wins), O(n). */
    fun merge(
        existing: Collection<QueryHistoryEntry>,
        incoming: Collection<QueryHistoryEntry>,
    ): List<QueryHistoryEntry> {
        val merged = LinkedHashMap<String, QueryHistoryEntry>()
        for (entry in existing) {
            val clean = sanitize(entry) ?: continue
            val key = normalizedKey(clean.query)
            merged.remove(key)
            merged[key] = clean
        }
        for (raw in incoming) {
            val entry = sanitize(raw) ?: continue
            val key = normalizedKey(entry.query)
            merged.remove(key)
            merged[key] = entry
        }
        return merged.values.toList().takeLast(MAX_ENTRIES)
    }
}
