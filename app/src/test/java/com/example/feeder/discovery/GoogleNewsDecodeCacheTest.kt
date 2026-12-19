package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class GoogleNewsDecodeCacheTest {

    @Before
    fun clearCache() = GoogleNewsDecodeCache.clear()

    @Test
    fun storesAndExpiresDecodedUrls() {
        assertNull(GoogleNewsDecodeCache.get("a", now = 1_000))
        GoogleNewsDecodeCache.put("a", "https://x.com/NASA/status/2132163081526493577", now = 1_000)
        assertEquals(
            "https://x.com/NASA/status/2132163081526493577",
            GoogleNewsDecodeCache.get("a", now = 1_000 + GoogleNewsDecodeCache.TTL_MS),
        )
        assertNull(
            GoogleNewsDecodeCache.get("a", now = 1_001 + GoogleNewsDecodeCache.TTL_MS),
        )
        assertEquals(0, GoogleNewsDecodeCache.size())
    }

    @Test
    fun rejectsBlankIdsAndNonHttpUrls() {
        GoogleNewsDecodeCache.put("", "https://x.com/a/status/1234567890123456789", now = 1)
        GoogleNewsDecodeCache.put("b", "not-a-url", now = 1)
        assertEquals(0, GoogleNewsDecodeCache.size())
    }
}
