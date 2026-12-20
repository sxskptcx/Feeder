package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XDiscoveryPolicyTest {

    @Test
    fun `fx resolve budget scales with target and stays bounded`() {
        assertEquals(XDiscoveryPolicy.FX_MIN_RESOLVES, XDiscoveryPolicy.fxResolveBudget(1))
        assertEquals(XDiscoveryPolicy.FX_MIN_RESOLVES, XDiscoveryPolicy.fxResolveBudget(4))
        assertEquals(50, XDiscoveryPolicy.fxResolveBudget(10))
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
    fun `yahoo video url encodes x query`() {
        val url = XDiscoveryPolicy.yahooVideoUrl("minecraft")
        assertTrue(url.startsWith("https://video.search.yahoo.com/search/video?p="))
        assertTrue(url.contains("x.com+minecraft"))
    }

    @Test
    fun `engine order starts with chosen primary then other ready surfaces`() {
        val all = EndpointBudgetPolicy.X_SEARCH_ENDPOINTS.toSet()
        assertEquals(
            listOf(
                EndpointBudgetPolicy.X_BING_NEWS,
                EndpointBudgetPolicy.X_YAHOO_VIDEO,
            ),
            XDiscoveryPolicy.engineOrder(EndpointBudgetPolicy.X_BING_NEWS, all),
        )
        assertEquals(
            listOf(EndpointBudgetPolicy.X_YAHOO_VIDEO),
            XDiscoveryPolicy.engineOrder(
                EndpointBudgetPolicy.X_BING_NEWS,
                setOf(EndpointBudgetPolicy.X_YAHOO_VIDEO),
            ),
        )
        assertTrue(XDiscoveryPolicy.engineOrder("fxtwitter", all).none { it == "fxtwitter" })
        assertTrue(XDiscoveryPolicy.engineOrder(null, emptySet()).isEmpty())
        assertFalse(EndpointBudgetPolicy.X_SEARCH_ENDPOINTS.isEmpty())
    }

    @Test
    fun `engine order prefers surfaces by measured yield`() {
        val all = EndpointBudgetPolicy.X_SEARCH_ENDPOINTS.toSet()
        val ordered = XDiscoveryPolicy.engineOrder(
            primary = EndpointBudgetPolicy.X_BING_NEWS,
            ready = all,
            yieldScores = mapOf(
                EndpointBudgetPolicy.X_BING_NEWS to 0.2,
                EndpointBudgetPolicy.X_YAHOO_VIDEO to 0.85,
            ),
        )
        assertEquals(
            listOf(
                EndpointBudgetPolicy.X_YAHOO_VIDEO,
                EndpointBudgetPolicy.X_BING_NEWS,
            ),
            ordered,
        )
    }

    @Test
    fun compactQueryAndVariantsProduceSearchablePhrases() {
        assertEquals(
            "make pizza flour",
            XDiscoveryPolicy.compactQuery("how to make a pizza with no flour"),
        )
        assertEquals(
            "make pizza",
            XDiscoveryPolicy.compactQuery("how to make a pizza with no flour", 2),
        )
        val variants = XDiscoveryPolicy.queryVariants(
            listOf("minecraft", "minecraft tutorial", "🐢"),
        )
        assertEquals(listOf("minecraft", "minecraft tutorial"), variants)
    }

    @Test
    fun parserFixturesCoverFxTwitterV1V2AndVxTwitter() {
        val fxV1 = """
            {"tweet":{"url":"https://x.com/nasa/status/123456789","text":"Mars clip",
            "author":{"screen_name":"nasa"},
            "media":{"videos":[{"url":"https://video.twimg.com/x.mp4","thumbnail_url":"https://pbs.twimg.com/x.jpg","duration":21.4}]}}}
        """.trimIndent()
        val item = parseFxTwitterPost(fxV1)
        assertNotNull(item)
        assertEquals("https://x.com/nasa/status/123456789", item!!.pageUrl)
        assertEquals("@nasa", item.creator)
        assertEquals(21, item.durationSec)

        val vx = """
            {"tweetID":"123456789","tweetURL":"https://x.com/nasa/status/123456789",
            "author_screen_name":"nasa","text":"Mars clip",
            "mediaURLs":["https://video.twimg.com/x.mp4"],
            "media_extended":[{"url":"https://video.twimg.com/x.mp4","thumbnail_url":"https://pbs.twimg.com/x.jpg","duration_millis":21400,"type":"video"}]}
        """.trimIndent()
        val vxItem = parseVxTwitterPost(vx)
        assertNotNull(vxItem)
        assertEquals("https://x.com/nasa/status/123456789", vxItem!!.pageUrl)
        assertEquals("@nasa", vxItem.creator)
        assertEquals(21, vxItem.durationSec)
        assertEquals(
            "https://api.vxtwitter.com/nasa/status/123456789",
            XDiscoveryPolicy.vxTwitterApiUrl("https://x.com/nasa/status/123456789"),
        )
    }
}
