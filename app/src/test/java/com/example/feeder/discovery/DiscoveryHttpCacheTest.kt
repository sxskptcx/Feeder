package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class DiscoveryHttpCacheTest {

    @Before
    fun clearCache() = DiscoveryHttpCache.clear()

    @Test
    fun storesAndReturnsBodies() {
        val key = DiscoveryHttpCache.key("https://example.com/a", "ua")
        assertNull(DiscoveryHttpCache.get(key, now = 1_000))
        DiscoveryHttpCache.put(key, "body", now = 1_000)
        assertEquals("body", DiscoveryHttpCache.get(key, now = 1_100))
    }

    @Test
    fun keyIncludesTheUserAgent() {
        assertNotEquals(
            DiscoveryHttpCache.key("https://example.com/a", "ua1"),
            DiscoveryHttpCache.key("https://example.com/a", "ua2"),
        )
    }

    @Test
    fun entriesExpireAfterTheTtl() {
        DiscoveryHttpCache.put("k", "body", now = 1_000)
        assertEquals(
            "body",
            DiscoveryHttpCache.get("k", now = 1_000 + DiscoveryHttpCache.TTL_MS),
        )
        assertNull(
            DiscoveryHttpCache.get("k", now = 1_001 + DiscoveryHttpCache.TTL_MS),
        )
        assertEquals(0, DiscoveryHttpCache.size())
    }

    @Test
    fun oversizedBodiesAreNotCached() {
        DiscoveryHttpCache.put(
            "big",
            "x".repeat(DiscoveryHttpCache.MAX_BODY_CHARS + 1),
            now = 1,
        )
        assertNull(DiscoveryHttpCache.get("big", now = 2))
    }

    @Test
    fun evictsTheLeastRecentlyUsedEntry() {
        repeat(DiscoveryHttpCache.MAX_ENTRIES) {
            DiscoveryHttpCache.put("k$it", "v$it", now = 1)
        }
        DiscoveryHttpCache.get("k0", now = 2) // k0 is now the most recently used
        DiscoveryHttpCache.put("new", "v", now = 3)
        assertEquals("v0", DiscoveryHttpCache.get("k0", now = 4))
        assertNull(DiscoveryHttpCache.get("k1", now = 4))
        assertEquals(DiscoveryHttpCache.MAX_ENTRIES, DiscoveryHttpCache.size())
    }
}
