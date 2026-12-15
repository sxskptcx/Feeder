package com.example.feeder.storage

/**
 * Phase 2.8 - how long the local watch history is kept.
 *
 * Watch history is a plain playback record (what was shown, for how long and
 * whether it finished). It is NEVER a preference signal: the algorithm learns
 * only from explicit eats (README section 1). Users choose how much of it is
 * kept, from nothing to forever, and the choice is explained in Settings.
 */
enum class WatchHistoryRetention(
    val storageValue: String,
    val label: String,
    val description: String,
) {
    NONE(
        "NONE",
        "Don't keep history",
        "Nothing is stored. Your eats and the topics learned from them stay.",
    ),
    WEEK(
        "WEEK",
        "1 week",
        "Records older than a week are deleted automatically.",
    ),
    MONTH(
        "MONTH",
        "30 days",
        "Records older than 30 days are deleted automatically.",
    ),
    YEAR(
        "YEAR",
        "1 year",
        "Records older than a year are deleted automatically.",
    ),
    FOREVER(
        "FOREVER",
        "Keep forever",
        "Nothing is deleted automatically, but you can clear it anytime.",
    ),
    ;

    companion object {
        /** Unknown/corrupt values fall back to the privacy-friendly default. */
        fun fromStorage(value: String?): WatchHistoryRetention =
            WatchHistoryRetention.entries.firstOrNull {
                it.storageValue.equals(value, ignoreCase = true)
            } ?: MONTH
    }
}

/**
 * Pure retention rules for [StoredWatchHistory]. Kept Android-free so every
 * boundary (exact cutoff, clock skew, hostile timestamps, idempotent merges)
 * is unit-tested (WatchHistoryPolicyTest).
 */
object WatchHistoryPolicy {

    private const val DAY_MS = 24L * 60L * 60L * 1000L

    /** Age limit for [retention], or null when nothing is deleted by time. */
    fun retentionMs(retention: WatchHistoryRetention): Long? = when (retention) {
        WatchHistoryRetention.NONE -> 0L
        WatchHistoryRetention.WEEK -> 7L * DAY_MS
        WatchHistoryRetention.MONTH -> 30L * DAY_MS
        WatchHistoryRetention.YEAR -> 365L * DAY_MS
        WatchHistoryRetention.FOREVER -> null
    }

    /** First timestamp that is still kept (inclusive), or null for "keep all". */
    fun cutoffMs(retention: WatchHistoryRetention, nowMs: Long): Long? {
        if (retention == WatchHistoryRetention.NONE) return null
        val age = retentionMs(retention) ?: return null
        return nowMs - age
    }

    /** Stable identity used to make journal replay idempotent. */
    fun recordKey(record: StoredWatchHistory): String =
        "${record.candidateId}|${record.watchedAt}|${record.watchDurationSec}|${record.completed}"

    /** Deduplicated, oldest-first union (stable for equal timestamps). */
    fun merge(
        existing: List<StoredWatchHistory>,
        incoming: List<StoredWatchHistory>,
    ): List<StoredWatchHistory> {
        if (incoming.isEmpty()) return existing
        val seen = HashSet<String>(existing.size + incoming.size)
        val merged = ArrayList<StoredWatchHistory>(existing.size + incoming.size)
        for (record in existing) {
            if (seen.add(recordKey(record))) merged += record
        }
        for (record in incoming) {
            if (seen.add(recordKey(record))) merged += record
        }
        merged.sortBy { it.watchedAt }
        return merged
    }

    /**
     * Applies [retention] at [nowMs]. NONE keeps nothing; FOREVER only
     * deduplicates. Records with a non-positive timestamp cannot be aged and
     * are dropped by every finite policy (this is derived data, not the eat
     * source of truth), while future timestamps are kept (clock skew must not
     * silently delete a fresh record).
     */
    fun prune(
        records: List<StoredWatchHistory>,
        retention: WatchHistoryRetention,
        nowMs: Long,
    ): List<StoredWatchHistory> {
        if (retention == WatchHistoryRetention.NONE) return emptyList()
        val deduped = merge(emptyList(), records)
        val cutoff = cutoffMs(retention, nowMs) ?: return deduped
        return deduped.filter { it.watchedAt >= cutoff }
    }
}
