package com.example.feeder.storage

import java.time.Instant
import java.time.ZoneOffset

/**
 * Phase 2.7.1 - monthly archiving of the append-only eat log.
 *
 * `eat_events.json` is the source of truth for everything the menu learns, so
 * it can never be truncated. Keeping every eat in one document forever would
 * eventually hit the envelope size guard and make every append rewrite the
 * whole history. Instead the hot document keeps the current and previous
 * month, and older eats move to immutable monthly shards
 * (`eat_archive-YYYY-MM.json`) that are read together with the hot log.
 *
 * Pure JVM policy (no Android) so every boundary is unit-tested:
 *  - events are bucketed by UTC month of their timestamp;
 *  - events with an unusable timestamp stay hot (never lose a signal);
 *  - merging shards is idempotent (a crash between the shard write and the hot
 *    rewrite must not duplicate eats on the next read).
 */
object EatArchivePolicy {

    const val PREFIX = "eat_archive-"
    const val SUFFIX = ".json"

    /** Months kept in the hot document (current + previous). */
    const val HOT_KEEP_MONTHS = 2

    private val NAME_PATTERN = Regex("""^eat_archive-(\d{4})-(0[1-9]|1[0-2])\.json$""")
    private val MONTH_KEY_PATTERN = Regex("""^\d{4}-(0[1-9]|1[0-2])$""")

    /** True for a canonical archive shard name (never for foreign files). */
    fun isArchiveName(name: String): Boolean = NAME_PATTERN.matches(name)

    fun archiveName(monthKey: String): String {
        require(MONTH_KEY_PATTERN.matches(monthKey)) { "Invalid eat archive month: $monthKey" }
        return "$PREFIX$monthKey$SUFFIX"
    }

    /** UTC month key ("2026-12") or null when the timestamp cannot be represented. */
    fun monthKeyOrNull(timestampMs: Long): String? = try {
        val date = Instant.ofEpochMilli(timestampMs).atZone(ZoneOffset.UTC).toLocalDate()
        if (date.year !in 1..9999) null else "%04d-%02d".format(date.year, date.monthValue)
    } catch (_: Exception) {
        null
    }

    /**
     * First instant still considered hot: the start of the month
     * [keepMonths]-1 months before the month of [nowMs] (UTC).
     * With the default of 2: on 2026-12-15 the cutoff is 2026-11-01.
     */
    fun hotCutoffMs(nowMs: Long, keepMonths: Int = HOT_KEEP_MONTHS): Long {
        val keep = keepMonths.coerceAtLeast(1)
        val month = Instant.ofEpochMilli(nowMs).atZone(ZoneOffset.UTC).toLocalDate()
            .withDayOfMonth(1)
            .minusMonths((keep - 1).toLong())
        return month.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    }

    data class ArchiveSplit(
        val hot: List<StoredEatEvent>,
        val archive: Map<String, List<StoredEatEvent>>,
    ) {
        val hasArchive: Boolean get() = archive.isNotEmpty()
    }

    /** Splits [events] into the hot tail and per-month archive buckets. */
    fun splitForArchive(
        events: List<StoredEatEvent>,
        cutoffMs: Long,
    ): ArchiveSplit {
        if (events.isEmpty()) return ArchiveSplit(emptyList(), emptyMap())
        val hot = ArrayList<StoredEatEvent>(events.size)
        val archive = sortedMapOf<String, MutableList<StoredEatEvent>>()
        for (event in events) {
            val month = monthKeyOrNull(event.timestamp)
            if (month == null || event.timestamp >= cutoffMs) {
                hot += event
            } else {
                archive.getOrPut(month) { mutableListOf() } += event
            }
        }
        return ArchiveSplit(hot, archive.mapValues { it.value.toList() })
    }

    /** Stable identity used to make shard merges idempotent. */
    fun eventKey(event: StoredEatEvent): String =
        "${event.videoId}|${event.pageUrl}|${event.timestamp}"

    /** Deduplicated, timestamp-ordered union (stable for equal timestamps). */
    fun merge(
        existing: List<StoredEatEvent>,
        incoming: List<StoredEatEvent>,
    ): List<StoredEatEvent> {
        if (incoming.isEmpty()) return existing
        val seen = HashSet<String>(existing.size + incoming.size)
        val merged = ArrayList<StoredEatEvent>(existing.size + incoming.size)
        for (event in existing) {
            if (seen.add(eventKey(event))) merged += event
        }
        for (event in incoming) {
            if (seen.add(eventKey(event))) merged += event
        }
        merged.sortBy { it.timestamp }
        return merged
    }
}
