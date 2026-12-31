package com.example.feeder.discovery

import android.content.Context
import android.content.SharedPreferences

/**
 * Tiny SharedPreferences persistence for the Reddit subreddit deck:
 *  - remaining deck order (so a process restart continues the same shuffled
 *    Fisher-Yates cycle),
 *  - rolling cooldown of the last [SubredditDeckPolicy.COOLDOWN_SIZE] names,
 *  - short-lived failed/empty subreddit cooldown.
 *
 * This is discovery bookkeeping only (never preference/engagement data) and
 * lives outside the StorageIntegrity envelopes.
 */
class SubredditDeckStore(context: Context) {
    private val prefs: SharedPreferences = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    data class State(
        val cooldown: List<String> = emptyList(),
        val remainingSfw: List<String> = emptyList(),
        val remainingNsfw: List<String> = emptyList(),
        val failedSubreddits: Set<String> = emptySet(),
    )

    fun load(nowMs: Long = System.currentTimeMillis()): State {
        // One-time upgrade cleanup: pre-7.2 failure lists accumulated hundreds
        // of permanent-feeling entries; reset them once so the now-strict
        // cooldown/failed gates start from a clean post-7.2 failure window.
        if (!prefs.getBoolean(KEY_V2_FAILED_CLEARED, false)) {
            prefs.edit()
                .remove(KEY_FAILED)
                .putBoolean(KEY_V2_FAILED_CLEARED, true)
                .apply()
        }
        val failed = readFailed(nowMs)
        val cooldown = readList(KEY_COOLDOWN).toMutableList()
        for (name in failed) if (name !in cooldown) cooldown += name
        return State(
            cooldown = cooldown.takeLast(SubredditDeckPolicy.COOLDOWN_SIZE + failed.size)
                .distinct(),
            remainingSfw = readList(KEY_REMAINING_SFW),
            remainingNsfw = readList(KEY_REMAINING_NSFW),
            failedSubreddits = failed,
        )
    }

    fun recordFetch(
        drawn: Collection<String>,
        remainingSfw: Collection<String>,
        remainingNsfw: Collection<String>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val current = readList(KEY_COOLDOWN).toMutableList()
        for (name in drawn) {
            val clean = name.trim().lowercase()
            if (clean.isEmpty()) continue
            current.remove(clean)
            current += clean
        }
        val prunedCooldown = current.takeLast(SubredditDeckPolicy.COOLDOWN_SIZE)
        val failed = readFailed(nowMs)
        prefs.edit()
            .putString(KEY_COOLDOWN, prunedCooldown.joinToString("\n"))
            .putString(KEY_REMAINING_SFW, remainingSfw.joinToString("\n"))
            .putString(KEY_REMAINING_NSFW, remainingNsfw.joinToString("\n"))
            .apply()
    }

    /** Puts a failed/empty subreddit on temporary cooldown (not permanent). */
    fun recordFailed(name: String, nowMs: Long = System.currentTimeMillis()) {
        val clean = name.trim().lowercase()
        if (clean.isEmpty()) return
        val entries = LinkedHashMap<String, Long>()
        val raw = prefs.getString(KEY_FAILED, "").orEmpty()
        for (token in raw.split('\n')) {
            val sep = token.lastIndexOf(':')
            if (sep <= 0) continue
            val key = token.substring(0, sep).trim().lowercase()
            val expiry = token.substring(sep + 1).toLongOrNull() ?: 0L
            if (key.isNotEmpty() && expiry > nowMs) entries[key] = expiry
        }
        entries.remove(clean)
        entries[clean] = nowMs + FAILED_TTL_MS
        // Bounded rolling failed window: never grow into a permanent
        // whole-pool exclusion list. Keeps the newest failures.
        val bounded = entries.entries
            .sortedBy { it.value }
            .takeLast(MAX_FAILED_ENTRIES)
            .sortedBy { it.value }
        prefs.edit()
            .putString(KEY_FAILED, bounded.joinToString("\n") { "${it.key}:${it.value}" })
            .apply()
    }

    fun clearFailed() {
        prefs.edit().remove(KEY_FAILED).apply()
    }

    private fun readFailed(nowMs: Long): Set<String> {
        val raw = prefs.getString(KEY_FAILED, "").orEmpty()
        if (raw.isBlank()) return emptySet()
        val active = LinkedHashSet<String>()
        val survivors = ArrayList<String>()
        for (token in raw.split('\n')) {
            val sep = token.lastIndexOf(':')
            if (sep <= 0) continue
            val name = token.substring(0, sep).trim().lowercase()
            val expiry = token.substring(sep + 1).toLongOrNull() ?: 0L
            if (name.isEmpty()) continue
            if (expiry > nowMs) {
                active += name
                survivors += "$name:$expiry"
            }
        }
        if (survivors.size * 2 < raw.count { it == '\n' } + 1 || survivors.isEmpty()) {
            prefs.edit().putString(KEY_FAILED, survivors.joinToString("\n")).apply()
        }
        return active
    }

    private fun readList(key: String): List<String> {
        val raw = prefs.getString(key, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    companion object {
        private const val PREFS = "discovery_subreddit_deck"
        private const val KEY_COOLDOWN = "cooldown"
        private const val KEY_REMAINING_SFW = "remaining_sfw"
        private const val KEY_REMAINING_NSFW = "remaining_nsfw"
        private const val KEY_FAILED = "failed"
        private const val KEY_V2_FAILED_CLEARED = "deck_v2_failed_cleared"
        private const val FAILED_TTL_MS = 30L * 60L * 1000L
        private const val MAX_FAILED_ENTRIES = 160
    }
}

/**
 * Rolling cooldown history for open-discovery free queries (last 150 terms).
 * Passed to the legacy query mixer / fallback selection so repeated fetches never recycle the
 * same random queries until the rolling window has moved past them.
 *
 * Intentional failed-vs-succeeded behavior: queries are recorded when the
 * per-run query mix is generated, before network outcomes are known. A query
 * that failed (timeout/empty/error) therefore cools down exactly like a
 * succeeded one for the rolling window, preventing later runs from repeatedly
 * hammering the same dead query; within a single discovery run [DiscoveryWorker]
 * additionally tracks `dispatchedInRun[platform]` so Rounds 2+ advance to fresh
 * untried pool entries before any reuse.
 */
class QueryHistoryStore(context: Context) {
    private val appContext: Context = context.applicationContext
    private val prefs: SharedPreferences = appContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Legacy-compatible rolling query strings (last [COOLDOWN] entries). */
    fun recent(): List<String> = recentEntries().map { it.query }.takeLast(COOLDOWN)

    /**
     * One-time v2 migration: pre-7.2 routed history (origin blank, including
     * permanent legacy timestamp=0 entries and stale deleted-menu topics) is
     * expired cleanly instead of blocking wire-only cooldown.
     */
    private fun ensureMigrated() {
        if (migratedChecked) return
        synchronized(storeLock) {
            if (migratedChecked) return
            if (!prefs.getBoolean(KEY_V2_MIGRATED, false)) {
                val decoded = QueryHistoryCodec.decode(
                    entriesJson = prefs.getString(KEY_ENTRIES, ""),
                    legacyRaw = prefs.getString(KEY, ""),
                )
                val now = System.currentTimeMillis()
                val repeatedTopics = decoded
                    .filter { it.origin.isBlank() }
                    .groupBy { normalizeMenuTopic(it.matchedTopic) }
                    .filter { (topic, rows) -> topic.isNotEmpty() && rows.size >= 3 }
                    .keys
                if (repeatedTopics.isNotEmpty()) {
                    runCatching {
                        MenuTopicTombstoneStore(appContext).recordDeleted(repeatedTopics, emptyMap(), now)
                    }
                }
                val kept = QueryHistoryCodec.pruneSanitized(decoded, now, QueryHistoryCodec.TTL_MS)
                    .filter { it.origin.isNotBlank() }
                persistLocked(kept)
                prefs.edit().putBoolean(KEY_V2_MIGRATED, true).apply()
            }
            migratedChecked = true
        }
    }

    /**
     * Rich history with optional graph cooldown metadata; legacy entries decode
     * with defaults and expired/legacy-zero entries are pruned by the 48h TTL
     * so they can never block discovery permanently. Decoded/sanitized entries
     * are cached process-wide by the exact stored JSON string, so the large
     * 2,000-entry document is parsed and sanitized once per mutation instead
     * of once per call/worker/source.
     */
    fun recentEntries(nowMs: Long = System.currentTimeMillis()): List<QueryHistoryEntry> {
        val sanitized = entriesRaw()
        val ttl = QueryHistoryCodec.TTL_MS.coerceAtLeast(0L)
        return sanitized.filter { entry ->
            val stamp = entry.lastUsedAtMs
            stamp > 0L && nowMs < stamp + ttl
        }
    }

    fun entriesRaw(): List<QueryHistoryEntry> {
        ensureMigrated()
        val entriesJson = prefs.getString(KEY_ENTRIES, "").orEmpty()
        val legacyRaw = prefs.getString(KEY, "").orEmpty()
        val cached = cachedEntries
        if (cached != null && cachedEntriesJson == entriesJson && cachedLegacy == legacyRaw) {
            return cached
        }
        synchronized(storeLock) {
            val again = cachedEntries
            if (again != null && cachedEntriesJson == entriesJson && cachedLegacy == legacyRaw) {
                return again
            }
            val decoded = QueryHistoryCodec.decode(entriesJson, legacyRaw)
            val sanitized = decoded.mapNotNull(QueryHistoryCodec::sanitize)
            cachedEntriesJson = entriesJson
            cachedLegacy = legacyRaw
            cachedEntries = sanitized
            return sanitized
        }
    }

    fun purgeMatching(predicate: (QueryHistoryEntry) -> Boolean): Int = synchronized(storeLock) {
        val existing = entriesRaw()
        if (existing.isEmpty()) return 0
        val kept = existing.filterNot(predicate)
        val removed = existing.size - kept.size
        if (removed > 0) persistLocked(kept)
        removed
    }

    fun subredditHistory(nowMs: Long = System.currentTimeMillis()): Set<String> =
        QueryHistoryCodec.subredditHistory(
            entries = recentEntries(nowMs),
            nowMs = nowMs,
            window = SUBREDDIT_HISTORY_WINDOW,
        )

    fun record(
        queries: Collection<String>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val entries = queries.mapNotNull { raw ->
            val clean = QueryHistoryCodec.cleanQuery(raw)
            if (clean.isEmpty()) {
                null
            } else {
                QueryHistoryEntry(query = clean, lastUsedAtMs = nowMs.coerceAtLeast(0L))
            }
        }
        appendEntries(entries)
    }

    /** Appends rich wire-dispatched records. */
    fun appendEntries(entries: Collection<QueryHistoryEntry>) {
        if (entries.isEmpty()) return
        synchronized(storeLock) {
            val now = System.currentTimeMillis()
            val merged = QueryHistoryCodec.mergeSanitized(entriesRaw(), entries)
            persistLocked(QueryHistoryCodec.pruneSanitized(merged, now, QueryHistoryCodec.TTL_MS))
        }
    }

    /** Replaces the complete history snapshot, e.g. from planner.recordEmitted persistence. */
    fun replaceEntries(entries: Collection<QueryHistoryEntry>) {
        synchronized(storeLock) {
            val clean = QueryHistoryCodec.prune(
                entries,
                System.currentTimeMillis(),
                QueryHistoryCodec.TTL_MS,
            ).takeLast(QueryHistoryCodec.MAX_ENTRIES)
            persistLocked(clean)
        }
    }

    /** Drops the decoded in-memory copy; persisted history is untouched. */
    fun clearDecodedCache() {
        synchronized(storeLock) {
            cachedEntriesJson = null
            cachedLegacy = null
            cachedEntries = null
        }
    }

    fun clear() {
        synchronized(storeLock) {
            prefs.edit().remove(KEY).remove(KEY_ENTRIES).apply()
            cachedEntriesJson = ""
            cachedLegacy = ""
            cachedEntries = emptyList()
        }
    }

    private fun persist(entries: List<QueryHistoryEntry>) {
        synchronized(storeLock) { persistLocked(entries) }
    }

    private fun persistLocked(entries: List<QueryHistoryEntry>) {
        val edit = prefs.edit()
        val entriesJson = if (entries.isEmpty()) "" else QueryHistoryCodec.encodeSanitized(entries)
        val legacy = if (entries.isEmpty()) "" else QueryHistoryCodec.legacyQueriesSanitized(entries, COOLDOWN)
        if (entries.isEmpty()) {
            edit.remove(KEY).remove(KEY_ENTRIES)
        } else {
            edit.putString(KEY, legacy)
            edit.putString(KEY_ENTRIES, entriesJson)
        }
        edit.apply()
        synchronized(storeLock) {
            cachedEntriesJson = entriesJson
            cachedLegacy = legacy
            cachedEntries = entries.toList()
        }
    }

    companion object {
        private val storeLock = Any()
        private const val PREFS = "discovery_query_history"
        private const val KEY = "recent"
        private const val KEY_ENTRIES = "recent_entries_v1"
        private const val KEY_V2_MIGRATED = "wire_only_v2_migrated"
        @Volatile @JvmStatic private var migratedChecked: Boolean = false
        @Volatile @JvmStatic private var cachedEntriesJson: String? = null
        @Volatile @JvmStatic private var cachedLegacy: String? = null
        @Volatile @JvmStatic private var cachedEntries: List<QueryHistoryEntry>? = null

        /** Drops the decoded history cache without touching persisted history. */
        @JvmStatic
        fun dropCachedEntries() {
            synchronized(storeLock) {
                cachedEntriesJson = null
                cachedLegacy = null
                cachedEntries = null
            }
        }
        const val COOLDOWN = FallbackQueryPolicy.COOLDOWN_SIZE
        const val RETENTION_ENTRIES = QueryHistoryCodec.MAX_ENTRIES
        const val TTL_MS = QueryHistoryCodec.TTL_MS
        const val SUBREDDIT_HISTORY_WINDOW = 120
    }
}
