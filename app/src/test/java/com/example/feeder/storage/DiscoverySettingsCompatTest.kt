package com.example.feeder.storage

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoverySettingsCompatTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val encodingJson = Json { encodeDefaults = true }

    @Test
    fun `legacy app settings decode cleanly with new filter defaults`() {
        val legacy = """{"schema":2,"watchHistoryRetention":"month","updatedAt":123}"""
        val decoded = json.decodeFromString<StoredAppSettings>(legacy)
        assertTrue(decoded.hideRedditNsfw)
        assertFalse(decoded.hideAiGenerated)
        assertFalse(decoded.debugMode)
        assertEquals("month", decoded.watchHistoryRetention)
    }

    @Test
    fun `debug mode defaults off and round trips when enabled`() {
        assertFalse(StoredAppSettings().debugMode)
        assertFalse(StoredAppSettings(hideAiGenerated = true).debugMode)
        val encoded = encodingJson.encodeToString(
            StoredAppSettings.serializer(),
            StoredAppSettings(debugMode = true),
        )
        assertTrue(json.decodeFromString<StoredAppSettings>(encoded).debugMode)
    }

    @Test
    fun `legacy candidate rows decode with false nsfw and ai flags`() {
        val legacy = """
            {"id":1,"pageUrl":"https://example.com/v","source":"REDDIT",
             "title":"Old row","creator":"u/a","durationSec":12}
        """.trimIndent()
        val decoded = json.decodeFromString<FeedItem>(legacy)
        assertFalse(decoded.isNsfw)
        assertFalse(decoded.isAiGenerated)
        assertEquals(0L, decoded.publishedAt)
    }

    @Test
    fun `new filter fields round trip in app settings`() {
        val settings = StoredAppSettings(
            hideRedditNsfw = false,
            hideAiGenerated = true,
        )
        val encoded = encodingJson.encodeToString(StoredAppSettings.serializer(), settings)
        val decoded = json.decodeFromString<StoredAppSettings>(encoded)
        assertFalse(decoded.hideRedditNsfw)
        assertTrue(decoded.hideAiGenerated)
    }
}
