package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SerpCacheTest {

    @Test
    fun storesAndReturnsValues() {
        val cache = SerpCache()
        assertNull(cache.get("q"))
        cache.put("q", listOf("https://www.tiktok.com/@a/video/7418621174009105694"))
        assertEquals(listOf("https://www.tiktok.com/@a/video/7418621174009105694"), cache.get("q"))
        cache.put("q", emptyList())
        assertEquals(emptyList<String>(), cache.get("q"))
    }

    @Test
    fun entriesExpireAfterTheTtl() {
        var now = 1_000L
        val cache = SerpCache(ttlMs = 500, clock = { now })
        cache.put("q", listOf("x"))
        now = 1_400L
        assertEquals(listOf("x"), cache.get("q"))
        now = 1_600L
        assertNull(cache.get("q"))
        assertEquals(0, cache.size())
    }

    @Test
    fun evictsTheLeastRecentlyUsedEntry() {
        val cache = SerpCache(maxEntries = 2)
        cache.put("a", listOf("1"))
        cache.put("b", listOf("2"))
        cache.get("a") // a is now the most recently used
        cache.put("c", listOf("3"))
        assertEquals(listOf("1"), cache.get("a"))
        assertNull(cache.get("b"))
        assertEquals(listOf("3"), cache.get("c"))
    }

    @Test
    fun clearDropsEverything() {
        val cache = SerpCache()
        cache.put("a", listOf("1"))
        cache.clear()
        assertEquals(0, cache.size())
        assertNull(cache.get("a"))
    }
}
