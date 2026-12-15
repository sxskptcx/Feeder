package com.example.feeder.storage

/**
 * Phase 2.7.1 - coalesces candidate flag writes.
 *
 * Every settled page used to rewrite the whole candidate document just to set
 * `played = true`, and every failed resolution did the same for `rejected`.
 * This buffer collects those flags in memory and lets [FeedStorage] persist
 * them as one read-modify-write per burst. Reads apply the pending flags in
 * memory, so the UI observes them immediately (read-your-writes), and the
 * buffer is flushed on app stop so nothing is lost in normal use.
 *
 * Thread-safe: marks arrive from the UI and discovery coroutines while the
 * flush runs on the storage dispatcher.
 */
class PendingCandidateFlags {

    private val played = LinkedHashSet<Long>()
    private val rejected = LinkedHashSet<Long>()

    @Synchronized
    fun markPlayed(id: Long): Int {
        played += id
        return sizeLocked()
    }

    @Synchronized
    fun markRejected(id: Long): Int {
        rejected += id
        return sizeLocked()
    }

    private fun sizeLocked(): Int = played.size + rejected.size

    @Synchronized
    fun size(): Int = sizeLocked()

    @Synchronized
    fun isEmpty(): Boolean = played.isEmpty() && rejected.isEmpty()

    /**
     * Returns [items] with pending flags applied. Returns the SAME list
     * instance when nothing changed, so callers do not allocate on hot paths.
     * Newly played rows get [at] as their playedAt timestamp (for retention).
     */
    @Synchronized
    fun applyTo(items: List<FeedItem>, at: Long = System.currentTimeMillis()): List<FeedItem> =
        snapshot().applyTo(items, at)

    /** A point-in-time view handed to the flush; clears exactly this set on success. */
    data class Snapshot(
        val played: List<Long> = emptyList(),
        val rejected: List<Long> = emptyList(),
    ) {
        val isEmpty: Boolean get() = played.isEmpty() && rejected.isEmpty()
        val size: Int get() = played.size + rejected.size

        /** Applies exactly this snapshot (new marks that arrive later are untouched). */
        fun applyTo(items: List<FeedItem>, at: Long = System.currentTimeMillis()): List<FeedItem> {
            if (isEmpty) return items
            val playedIds = played.toHashSet()
            val rejectedIds = rejected.toHashSet()
            var changed = false
            val updated = items.map { item ->
                val isPlayed = item.played || item.id in playedIds
                val isRejected = item.rejected || item.id in rejectedIds
                // Stamp only a row this snapshot newly turned played: legacy
                // played rows without a timestamp must stay "oldest" so a
                // finite retention can reclaim them.
                val newlyPlayed = !item.played && isPlayed
                val playedAt = if (newlyPlayed && item.playedAt <= 0L) at else item.playedAt
                if (isPlayed != item.played || isRejected != item.rejected || playedAt != item.playedAt) {
                    changed = true
                    item.copy(played = isPlayed, rejected = isRejected, playedAt = playedAt)
                } else {
                    item
                }
            }
            return if (changed) updated else items
        }
    }

    @Synchronized
    fun snapshot(): Snapshot = Snapshot(played.toList(), rejected.toList())

    /** Removes exactly the snapshot's ids; marks that arrived meanwhile are kept. */
    @Synchronized
    fun clear(snapshot: Snapshot) {
        played.removeAll(snapshot.played.toSet())
        rejected.removeAll(snapshot.rejected.toSet())
    }
}
