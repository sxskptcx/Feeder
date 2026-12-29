package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem

/**
 * Bounded immutable-status resolution cache (slice 6.6).
 *
 * Tweets are immutable except engagement counts, so a resolved video card can
 * be reused briefly without another FxTwitter/vxTwitter round-trip, while
 * definitive non-video / deleted / private / unsupported statuses stay cached
 * longer so consecutive Refeeds never re-check dead IDs.
 *
 * Pure JVM with an injectable clock: unit tests cover TTL expiry and eviction
 * with zero network access.
 */
class XStatusResolutionCache(
    private val positiveTtlMs: Long = POSITIVE_TTL_MS,
    private val negativeTtlMs: Long = NEGATIVE_TTL_MS,
    private val maxPositiveEntries: Int = MAX_POSITIVE_ENTRIES,
    private val maxNegativeEntries: Int = MAX_NEGATIVE_ENTRIES,
) {
    enum class NegativeKind {
        NON_VIDEO,
        NOT_FOUND,
        PRIVATE,
        UNSUPPORTED,
    }

    data class NegativeEntry(
        val statusId: String,
        val kind: NegativeKind,
        val timestampMs: Long,
    )

    private data class PositiveEntry(
        val item: FeedItem,
        val timestampMs: Long,
    )

    private data class NegativeValue(
        val kind: NegativeKind,
        val timestampMs: Long,
    )

    private val positives = LinkedHashMap<String, PositiveEntry>()
    private val negatives = LinkedHashMap<String, NegativeValue>()

    @Synchronized
    fun getPositive(statusId: String, nowMs: Long): FeedItem? {
        val entry = positives[statusId] ?: return null
        if (nowMs - entry.timestampMs >= positiveTtlMs) {
            positives.remove(statusId)
            return null
        }
        return entry.item.copy(id = 0L, played = false, discoveryQuery = "")
    }

    @Synchronized
    fun putPositive(statusId: String, item: FeedItem, nowMs: Long) {
        prunePositives(nowMs)
        positives.remove(statusId)
        positives[statusId] = PositiveEntry(
            item = item.copy(id = 0L, played = false, discoveryQuery = ""),
            timestampMs = nowMs,
        )
        while (positives.size > maxPositiveEntries.coerceAtLeast(1)) {
            val oldest = positives.entries.minByOrNull { it.value.timestampMs }?.key ?: break
            positives.remove(oldest)
        }
    }

    @Synchronized
    fun negativeKind(statusId: String, nowMs: Long): NegativeKind? {
        val entry = negatives[statusId] ?: return null
        if (nowMs - entry.timestampMs >= negativeTtlMs) {
            negatives.remove(statusId)
            return null
        }
        return entry.kind
    }

    @Synchronized
    fun putNegative(statusId: String, kind: NegativeKind, nowMs: Long) {
        pruneNegatives(nowMs)
        negatives.remove(statusId)
        negatives[statusId] = NegativeValue(kind, nowMs)
        while (negatives.size > maxNegativeEntries.coerceAtLeast(1)) {
            val oldest = negatives.entries.minByOrNull { it.value.timestampMs }?.key ?: break
            negatives.remove(oldest)
        }
    }

    @Synchronized
    fun restoreNegative(statusId: String, kind: NegativeKind, timestampMs: Long, nowMs: Long) {
        if (nowMs - timestampMs >= negativeTtlMs) return
        negatives[statusId] = NegativeValue(kind, timestampMs)
        while (negatives.size > maxNegativeEntries.coerceAtLeast(1)) {
            val oldest = negatives.entries.minByOrNull { it.value.timestampMs }?.key ?: break
            negatives.remove(oldest)
        }
    }

    @Synchronized
    fun negativeSnapshot(nowMs: Long): List<NegativeEntry> {
        pruneNegatives(nowMs)
        return negatives.entries
            .map { (id, value) -> NegativeEntry(id, value.kind, value.timestampMs) }
            .sortedByDescending { it.timestampMs }
            .take(maxNegativeEntries.coerceAtLeast(1))
    }

    @Synchronized
    fun clear() {
        positives.clear()
        negatives.clear()
    }

    @Synchronized
    fun positiveSize(nowMs: Long): Int {
        prunePositives(nowMs)
        return positives.size
    }

    @Synchronized
    fun negativeSize(nowMs: Long): Int {
        pruneNegatives(nowMs)
        return negatives.size
    }

    private fun prunePositives(nowMs: Long) {
        if (positives.isEmpty()) return
        val expired = positives.entries.filter { nowMs - it.value.timestampMs >= positiveTtlMs }
        for (entry in expired) positives.remove(entry.key)
    }

    private fun pruneNegatives(nowMs: Long) {
        if (negatives.isEmpty()) return
        val expired = negatives.entries.filter { nowMs - it.value.timestampMs >= negativeTtlMs }
        for (entry in expired) negatives.remove(entry.key)
    }

    companion object {
        /** Short-to-medium in-memory TTL for immutable video cards. */
        const val POSITIVE_TTL_MS: Long = 15L * 60L * 1000L

        /** 45-minute TTL for definitive non-video / deleted / private IDs. */
        const val NEGATIVE_TTL_MS: Long = 45L * 60L * 1000L

        const val MAX_POSITIVE_ENTRIES: Int = 400
        const val MAX_NEGATIVE_ENTRIES: Int = 1_200
    }
}
