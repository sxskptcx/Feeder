package com.example.feeder.discovery

import com.example.feeder.graph.QueryTextKey
import com.example.feeder.storage.StorageIntegrity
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
    /** Normalized stem lookup key for this wire query. */
    val normalizedKey: String = "",
    /** Exact query/target actually sent over the wire on the platform. */
    val wireQuery: String = "",
    /** Platform that dispatched this entry (YOUTUBE, REDDIT, X, ...). */
    val platform: String = "",
    /** Reddit target subreddit slug when this entry came from a Reddit slot. */
    val subreddit: String = "",
    /** Normalized entity/topic name used for cross-ID cooldown. */
    val normalizedEntityName: String = "",
    /** Menu / graph / fallback / reddit_browse / ... */
    val origin: String = "",
    /** Result page URLs returned for this dispatched query/subreddit. */
    val resultUrls: List<String> = emptyList(),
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
    const val MAX_ENTRIES: Int = 2000

    /** Wire-history TTL window retained by [QueryHistoryStore]. */
    const val TTL_MS: Long = 48L * 60L * 60L * 1000L

    /** QueryHistory cooldown for repeated menu/scoped searches. */
    const val MENU_COOLDOWN_MS: Long = 20L * 60L * 1000L

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val MULTI_SPACE = Regex("\\s+")

    fun cleanQuery(raw: String): String =
        StorageIntegrity.sanitizeUnicode(
            raw.trim().replace(MULTI_SPACE, " ").take(QueryMixPolicy.MAX_QUERY_CHARS).trim(),
        )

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
    /** Stored normalized key when present (wire entries always carry it). */
    fun entryKey(entry: QueryHistoryEntry): String =
        entry.normalizedKey.ifBlank { normalizedKey(entry.query) }

    fun find(entries: Collection<QueryHistoryEntry>, query: String): QueryHistoryEntry? {
        val key = normalizedKey(query)
        if (key.isEmpty()) return null
        return entries.lastOrNull { entryKey(it) == key }
    }

    fun sanitize(entry: QueryHistoryEntry): QueryHistoryEntry? {
        val clean = cleanQuery(entry.query)
        if (clean.isEmpty()) return null
        return entry.copy(
            query = clean,
            lastUsedAtMs = entry.lastUsedAtMs.coerceAtLeast(0L),
            seedEntityId = entry.seedEntityId.coerceAtLeast(0L),
            targetEntityId = entry.targetEntityId.coerceAtLeast(0L),
            matchedTopic = StorageIntegrity.sanitizeUnicode(
                entry.matchedTopic.trim().replace(MULTI_SPACE, " "),
            ),
            domain = entry.domain.trim(),
            normalizedKey = entry.normalizedKey.trim().take(160),
            wireQuery = if (entry.wireQuery.isBlank()) "" else cleanQuery(entry.wireQuery),
            platform = entry.platform.trim().uppercase(),
            subreddit = entry.subreddit.trim().lowercase().removePrefix("r/"),
            normalizedEntityName = entry.normalizedEntityName.trim().lowercase(),
            origin = entry.origin.trim().lowercase(),
            resultUrls = entry.resultUrls.asSequence()
                .map { StorageIntegrity.sanitizeUnicode(it.trim()) }
                .filter { it.isNotEmpty() }
                .distinct()
                .take(40)
                .toList(),
        )
    }

    /**
     * Drops legacy entries without timestamps and entries outside the 48h TTL
     * so old history can never block discovery permanently.
     */
    fun prune(
        entries: Collection<QueryHistoryEntry>,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = TTL_MS,
    ): List<QueryHistoryEntry> {
        if (nowMs <= 0L) return entries.mapNotNull(::sanitize)
        val safeTtl = ttlMs.coerceAtLeast(0L)
        return entries.asSequence()
            .mapNotNull(::sanitize)
            .filter { entry ->
                val stamp = entry.lastUsedAtMs
                stamp > 0L && nowMs < stamp + safeTtl
            }
            .toList()
    }

    /**
     * Newest distinct Reddit target subreddits still live at [nowMs], bounded
     * to [window] (default 180): a rolling exclusion window much larger than
     * the 60-name deck cooldown so consecutive Refeeds do not repeat targets
     * while the 400-subreddit curated pool is never permanently exhausted.
     * Sorted by timestamp, never by raw storage order.
     */
    fun subredditHistory(
        entries: Collection<QueryHistoryEntry>,
        nowMs: Long = System.currentTimeMillis(),
        window: Int = 120,
        ttlMs: Long = TTL_MS,
    ): Set<String> {
        if (window <= 0) return emptySet()
        val safeTtl = ttlMs.coerceAtLeast(0L)
        return entries.asSequence()
            .mapNotNull(::sanitize)
            .filter {
                it.platform.equals("REDDIT", ignoreCase = true) &&
                    it.subreddit.isNotBlank() &&
                    (nowMs <= 0L || (it.lastUsedAtMs > 0L && nowMs < it.lastUsedAtMs + safeTtl))
            }
            .sortedByDescending { it.lastUsedAtMs }
            .map { it.subreddit.lowercase() }
            .distinct()
            .take(window)
            .toCollection(LinkedHashSet())
    }

    /** Normalized keys of entries still inside [windowMs] at [nowMs]. */
    fun activeCooldownKeys(
        entries: Collection<QueryHistoryEntry>,
        windowMs: Long,
        nowMs: Long,
    ): Set<String> {
        if (nowMs <= 0L || windowMs <= 0L) return emptySet()
        val out = HashSet<String>()
        for (entry in entries) {
            val stamp = entry.lastUsedAtMs
            if (stamp <= 0L || nowMs >= stamp + windowMs) continue
            val key = entryKey(entry)
            if (key.isNotEmpty()) out += key
        }
        return out
    }

    fun activeMenuCooldownKeys(
        entries: Collection<QueryHistoryEntry>,
        nowMs: Long,
        windowMs: Long = MENU_COOLDOWN_MS,
    ): Set<String> = activeCooldownKeys(entries, windowMs, nowMs)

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
     * queries only. Unrouted generated candidates are deliberately absent.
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

    /** Fast merge when existing entries are already sanitized (store cache path). */
    fun mergeSanitized(
        existing: Collection<QueryHistoryEntry>,
        incoming: Collection<QueryHistoryEntry>,
        maxEntries: Int = MAX_ENTRIES,
    ): List<QueryHistoryEntry> {
        val merged = LinkedHashMap<String, QueryHistoryEntry>()
        for (entry in existing) {
            val key = entryKey(entry)
            merged.remove(key)
            merged[key] = entry
        }
        for (raw in incoming) {
            val entry = sanitize(raw) ?: continue
            val key = entryKey(entry)
            merged.remove(key)
            merged[key] = entry
        }
        return merged.values.toList().takeLast(maxEntries.coerceAtLeast(1))
    }

    /** Prune when every entry is already sanitized (no re-sanitization copies). */
    fun pruneSanitized(
        entries: Collection<QueryHistoryEntry>,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = TTL_MS,
    ): List<QueryHistoryEntry> {
        if (nowMs <= 0L) return entries.toList()
        val safeTtl = ttlMs.coerceAtLeast(0L)
        return entries.filter { entry ->
            val stamp = entry.lastUsedAtMs
            stamp > 0L && nowMs < stamp + safeTtl
        }
    }

    fun encodeSanitized(entries: Collection<QueryHistoryEntry>): String =
        json.encodeToString(entries.toList().takeLast(MAX_ENTRIES))

    fun legacyQueriesSanitized(entries: Collection<QueryHistoryEntry>, limit: Int): String =
        entries.toList().takeLast(limit.coerceAtLeast(1)).joinToString("\n") { it.query }

    /** Merge new entries by normalized (case/whitespace/stem) query key (newest wins), O(n). */
    fun merge(
        existing: Collection<QueryHistoryEntry>,
        incoming: Collection<QueryHistoryEntry>,
        maxEntries: Int = MAX_ENTRIES,
    ): List<QueryHistoryEntry> {
        val merged = LinkedHashMap<String, QueryHistoryEntry>()
        for (entry in existing) {
            val clean = sanitize(entry) ?: continue
            val key = entryKey(clean)
            merged.remove(key)
            merged[key] = clean
        }
        for (raw in incoming) {
            val entry = sanitize(raw) ?: continue
            val key = entryKey(entry)
            merged.remove(key)
            merged[key] = entry
        }
        return merged.values.toList().takeLast(maxEntries.coerceAtLeast(1))
    }
}
