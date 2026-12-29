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
        val failed = readFailed(nowMs).toMutableSet()
        failed += clean
        val encoded = failed.joinToString("\n") { "$it:${nowMs + FAILED_TTL_MS}" }
        prefs.edit().putString(KEY_FAILED, encoded).apply()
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
        private const val FAILED_TTL_MS = 30L * 60L * 1000L
    }
}

/**
 * Persistent run counter used to rotate bare menu topic assignment across
 * platforms between consecutive Refeeds (metadata only, no user secrets).
 */
class MenuRotationStore(context: Context) {
    private val prefs: SharedPreferences = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Returns current offset and advances the persisted counter. */
    @Synchronized
    fun nextOffset(): Int {
        val current = prefs.getInt(KEY_OFFSET, 0).coerceAtLeast(0)
        val next = (current + 1) % MODULUS
        prefs.edit().putInt(KEY_OFFSET, next).apply()
        return current
    }

    /** Read-only current offset (does not advance). */
    fun currentOffset(): Int = prefs.getInt(KEY_OFFSET, 0).coerceAtLeast(0) % MODULUS

    companion object {
        private const val PREFS = "discovery_menu_rotation"
        private const val KEY_OFFSET = "offset"
        private const val MODULUS = 1_000_000
    }
}

/**
 * Rolling cooldown history for open-discovery free queries (last 150 terms).
 * Passed to [QueryMixPolicy.mix] so repeated fetches/refills never recycle the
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
    private val prefs: SharedPreferences = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Legacy-compatible rolling query strings (last [COOLDOWN] entries). */
    fun recent(): List<String> = recentEntries().map { it.query }.takeLast(COOLDOWN)

    /** Rich history with optional graph cooldown metadata; legacy entries decode with defaults. */
    fun recentEntries(): List<QueryHistoryEntry> = QueryHistoryCodec.decode(
        entriesJson = prefs.getString(KEY_ENTRIES, ""),
        legacyRaw = prefs.getString(KEY, ""),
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

    /** Appends rich graph-planner records (used by Phase 3.4 wiring / tests). */
    fun appendEntries(entries: Collection<QueryHistoryEntry>) {
        val merged = QueryHistoryCodec.merge(recentEntries(), entries)
        persist(merged)
    }

    /** Replaces the complete history snapshot, e.g. from planner.recordEmitted persistence. */
    fun replaceEntries(entries: Collection<QueryHistoryEntry>) {
        val clean = entries.mapNotNull(QueryHistoryCodec::sanitize)
            .takeLast(QueryHistoryCodec.MAX_ENTRIES)
        persist(clean)
    }

    fun clear() {
        prefs.edit().remove(KEY).remove(KEY_ENTRIES).apply()
    }

    private fun persist(entries: List<QueryHistoryEntry>) {
        val edit = prefs.edit()
        if (entries.isEmpty()) {
            edit.remove(KEY).remove(KEY_ENTRIES)
        } else {
            edit.putString(KEY, QueryHistoryCodec.legacyQueries(entries, COOLDOWN))
            edit.putString(KEY_ENTRIES, QueryHistoryCodec.encode(entries))
        }
        edit.apply()
    }

    companion object {
        private const val PREFS = "discovery_query_history"
        private const val KEY = "recent"
        private const val KEY_ENTRIES = "recent_entries_v1"
        const val COOLDOWN = FallbackQueryPolicy.COOLDOWN_SIZE
    }
}
