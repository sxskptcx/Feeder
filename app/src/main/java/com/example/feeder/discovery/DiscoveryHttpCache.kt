package com.example.feeder.discovery

/**
 * C6 - shared bounded TTL cache for discovery GET responses.
 *
 * Discovery requests are idempotent reads, and several paths repeat the exact
 * same URL within a session (a creator embed polled again, the same Wayback
 * CDX prefix, a repeated dork). One process-wide cache serves every fetcher.
 *
 * - Keyed by URL + User-Agent: engines serve different HTML per client, so the
 *   two must never be mixed.
 * - Only successful bodies under [MAX_BODY_CHARS] are stored; errors are never
 *   cached (a 429 must stay a 429 for the caller's backoff).
 * - Access-ordered LRU with a hard entry bound and a short TTL, so a stale
 *   video list can only be minutes old.
 */
internal object DiscoveryHttpCache {

    const val MAX_ENTRIES: Int = 64
    const val MAX_BODY_CHARS: Int = 512 * 1024
    const val TTL_MS: Long = 10L * 60L * 1000L

    private data class Entry(val at: Long, val body: String)

    private val entries = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, Entry>,
        ): Boolean = size > MAX_ENTRIES
    }

    fun key(url: String, userAgent: String): String = "$userAgent|$url"

    @Synchronized
    fun get(key: String, now: Long = System.currentTimeMillis()): String? {
        val entry = entries[key] ?: return null
        if (now - entry.at > TTL_MS) {
            entries.remove(key)
            return null
        }
        return entry.body
    }

    @Synchronized
    fun put(key: String, body: String, now: Long = System.currentTimeMillis()) {
        if (body.length > MAX_BODY_CHARS) return
        entries[key] = Entry(now, body)
    }

    @Synchronized
    fun clear() = entries.clear()

    @Synchronized
    fun size(): Int = entries.size
}
