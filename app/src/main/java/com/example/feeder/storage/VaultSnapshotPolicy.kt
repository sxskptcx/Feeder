package com.example.feeder.storage

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Phase 2.7.1 - rotating snapshots of the durable folder.
 *
 * The vault normally keeps one previous generation per document, so a
 * logically bad write would only be recoverable for two generations. A daily
 * ZIP snapshot of the folder (same plain-payload layout as the export) keeps a
 * week of history. Snapshots live next to the documents and are pruned by this
 * policy, which only ever recognises Feeder's own strict name pattern - the
 * app must never delete a foreign file from the user's folder.
 *
 * Pure JVM so naming, parsing and pruning are unit-tested.
 */
object VaultSnapshotPolicy {

    const val PREFIX = "feeder-snapshot-"
    const val SUFFIX = ".zip"

    /** How many snapshots are kept (one per day at most). */
    const val KEEP = 7

    /** Minimum distance between two snapshots. */
    const val INTERVAL_MS = 24L * 60L * 60L * 1000L

    private val NAME_PATTERN = Regex("""^feeder-snapshot-\d{8}-\d{4}\.zip$""")
    private val STAMP_PATTERN = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm")

    fun isSnapshotName(name: String): Boolean = NAME_PATTERN.matches(name)

    /** Deterministic, zero-padded name (UTC so device timezone changes never reorder). */
    fun snapshotName(nowMs: Long): String =
        PREFIX + STAMP_PATTERN.format(LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), ZoneOffset.UTC)) +
            SUFFIX

    /** Epoch millis encoded in a snapshot name, or null for foreign/malformed names. */
    fun timestampOf(name: String): Long? {
        if (!isSnapshotName(name)) return null
        return try {
            val stamp = name.removePrefix(PREFIX).removeSuffix(SUFFIX)
            LocalDateTime.parse(stamp, STAMP_PATTERN).toInstant(ZoneOffset.UTC).toEpochMilli()
        } catch (_: Exception) {
            null
        }
    }

    /** Valid snapshots as (name, timestamp), oldest first. */
    fun snapshots(names: List<String>): List<Pair<String, Long>> =
        names.mapNotNull { name -> timestampOf(name)?.let { name to it } }
            .sortedBy { it.second }

    /** True when no snapshot exists or the newest one is at least [intervalMs] old. */
    fun shouldSnapshot(
        names: List<String>,
        nowMs: Long,
        intervalMs: Long = INTERVAL_MS,
    ): Boolean {
        val newest = snapshots(names).lastOrNull()?.second ?: return true
        return nowMs - newest >= intervalMs
    }

    /** Names to delete so at most [keep] snapshots remain (oldest first). */
    fun prune(names: List<String>, keep: Int = KEEP): List<String> {
        val limit = keep.coerceAtLeast(0)
        val snapshots = snapshots(names)
        if (snapshots.size <= limit) return emptyList()
        return snapshots.take(snapshots.size - limit).map { it.first }.distinct()
    }
}
