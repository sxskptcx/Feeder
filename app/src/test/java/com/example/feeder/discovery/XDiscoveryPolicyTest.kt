package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XDiscoveryPolicyTest {

    @Test
    fun `searchable queries drop chaos and duplicate entries`() {
        assertEquals(
            listOf("minecraft castle", "1990s television"),
            XDiscoveryPolicy.searchableQueries(
                listOf(" minecraft castle ", "🐢", "1990s television", "minecraft castle", "a a"),
            ),
        )
        assertTrue(XDiscoveryPolicy.searchableQueries(listOf("🐢", "# z", "")).isEmpty())
    }

    @Test
    fun `google decode budget scales with target and stays bounded`() {
        assertEquals(XDiscoveryPolicy.GOOGLE_NEWS_MIN_DECODES, XDiscoveryPolicy.googleDecodeBudget(1))
        assertEquals(68, XDiscoveryPolicy.googleDecodeBudget(17))
        assertEquals(80, XDiscoveryPolicy.googleDecodeBudget(20))
        assertEquals(XDiscoveryPolicy.GOOGLE_NEWS_MAX_DECODES, XDiscoveryPolicy.googleDecodeBudget(60))
    }

    @Test
    fun `fx resolve budget scales with target and stays bounded`() {
        assertEquals(XDiscoveryPolicy.FX_MIN_RESOLVES, XDiscoveryPolicy.fxResolveBudget(1))
        assertEquals(XDiscoveryPolicy.FX_MIN_RESOLVES, XDiscoveryPolicy.fxResolveBudget(5))
        assertEquals(102, XDiscoveryPolicy.fxResolveBudget(17))
        assertEquals(120, XDiscoveryPolicy.fxResolveBudget(20))
        assertEquals(XDiscoveryPolicy.FX_MAX_RESOLVES, XDiscoveryPolicy.fxResolveBudget(60))
    }

    @Test
    fun `video intent is added only when the query lacks one`() {
        assertEquals("Science video", XDiscoveryPolicy.videoIntentQuery("Science"))
        assertEquals("minecraft clips", XDiscoveryPolicy.videoIntentQuery("minecraft clips"))
        assertEquals("cooking Documentary", XDiscoveryPolicy.videoIntentQuery("cooking Documentary"))
        assertEquals("videogame history video", XDiscoveryPolicy.videoIntentQuery("videogame history"))
        assertEquals("", XDiscoveryPolicy.videoIntentQuery("   "))
    }

    @Test
    fun `bing news url encodes query, video intent and page`() {
        val url = XDiscoveryPolicy.bingNewsUrl("cute cat", 21)
        assertTrue(url.startsWith("https://www.bing.com/news/search?q="))
        assertTrue(url.contains("site%3Ax.com+cute+cat+video"))
        assertTrue(url.contains("first=21"))
        assertTrue(url.contains("setlang=en-US"))
    }

    @Test
    fun `google news rss url preserves quoted query`() {
        val url = XDiscoveryPolicy.googleNewsRssUrl("\"cute cat\"")
        assertTrue(url.startsWith("https://news.google.com/rss/search?q="))
        assertTrue(url.contains("site%3Ax.com"))
        assertTrue(url.contains("ceid=US:en"))
    }

    @Test
    fun `engine order starts with chosen primary then other ready surfaces`() {
        val all = EndpointBudgetPolicy.X_SEARCH_ENDPOINTS.toSet()
        assertEquals(
            listOf(
                EndpointBudgetPolicy.X_BING_NEWS,
                EndpointBudgetPolicy.X_GOOGLE_NEWS,
                EndpointBudgetPolicy.X_BRAVE_SEARCH,
                EndpointBudgetPolicy.X_DDG_SEARCH,
            ),
            XDiscoveryPolicy.engineOrder(EndpointBudgetPolicy.X_BING_NEWS, all),
        )
        assertEquals(
            listOf(
                EndpointBudgetPolicy.X_DDG_SEARCH,
                EndpointBudgetPolicy.X_GOOGLE_NEWS,
            ),
            XDiscoveryPolicy.engineOrder(
                EndpointBudgetPolicy.X_DDG_SEARCH,
                setOf(EndpointBudgetPolicy.X_DDG_SEARCH, EndpointBudgetPolicy.X_GOOGLE_NEWS),
            ),
        )
        // A cooling primary is never forced back in.
        assertEquals(
            listOf(EndpointBudgetPolicy.X_GOOGLE_NEWS),
            XDiscoveryPolicy.engineOrder(
                EndpointBudgetPolicy.X_BING_NEWS,
                setOf(EndpointBudgetPolicy.X_GOOGLE_NEWS),
            ),
        )
        assertTrue(XDiscoveryPolicy.engineOrder("fxtwitter", all).none { it == "fxtwitter" })
        assertTrue(XDiscoveryPolicy.engineOrder(null, emptySet()).isEmpty())
        assertFalse(EndpointBudgetPolicy.X_SEARCH_ENDPOINTS.isEmpty())
    }
}
