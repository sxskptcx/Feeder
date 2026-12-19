package com.example.feeder.discovery

/**
 * Process-wide cache of decoded Google News article ids -> original X status
 * URL. Google News RSS repeats the same top items across runs; caching the
 * decode avoids both the article GET (signature) and the batchexecute POST.
 *
 * Only successful decodes are stored, TTL-bounded and LRU-capped.
 */
internal object GoogleNewsDecodeCache {

    const val MAX_ENTRIES: Int = 512
    const val TTL_MS: Long = 6L * 60L * 60L * 1000L

    private data class Entry(val url: String, val at: Long)

    private val entries = object : LinkedHashMap<String, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, Entry>,
        ): Boolean = size > MAX_ENTRIES
    }

    @Synchronized
    fun get(articleId: String, now: Long = System.currentTimeMillis()): String? {
        val entry = entries[articleId] ?: return null
        if (now - entry.at > TTL_MS) {
            entries.remove(articleId)
            return null
        }
        return entry.url
    }

    @Synchronized
    fun put(articleId: String, url: String, now: Long = System.currentTimeMillis()) {
        if (articleId.isBlank() || !url.startsWith("http")) return
        entries[articleId] = Entry(url, now)
    }

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun clear() = entries.clear()
}
