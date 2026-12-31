package com.example.feeder.discovery

/**
 * C5 - bounded, thread-safe TTL cache for successful search-engine pages.
 *
 * A Brave burst is scarce (rolling per-IP window), so an identical query
 * within [ttlMs] - most likely a repeated creator/topic query - must not
 * spend another request. Only successful fetches are stored; a 429 or a
 * network error never enters the cache. Access-ordered LRU with a hard
 * [maxEntries] bound. Pure JVM and deterministic with an injected clock.
 */
internal class SerpCache(
    private val maxEntries: Int = 32,
    private val ttlMs: Long = 30L * 60L * 1000L,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val entries = object : LinkedHashMap<String, Pair<Long, List<String>>>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, Pair<Long, List<String>>>,
        ): Boolean = size > maxEntries
    }

    init {
        register(this)
    }

    companion object {
        private val instances = java.util.Collections.newSetFromMap(
            java.util.WeakHashMap<SerpCache, Boolean>(),
        )

        @Synchronized
        private fun register(cache: SerpCache) {
            instances += cache
        }

        @Synchronized
        fun clearAll() {
            instances.forEach { it.clear() }
        }
    }

    @Synchronized
    fun get(key: String): List<String>? {
        val (at, value) = entries[key] ?: return null
        if (clock() - at > ttlMs) {
            entries.remove(key)
            return null
        }
        return value
    }

    @Synchronized
    fun put(key: String, value: List<String>) {
        entries[key] = clock() to value
    }

    @Synchronized
    fun clear() = entries.clear()

    @Synchronized
    fun size(): Int = entries.size
}
