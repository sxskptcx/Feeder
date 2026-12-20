package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
        assertEquals(136, XDiscoveryPolicy.fxResolveBudget(17))
        assertEquals(160, XDiscoveryPolicy.fxResolveBudget(20))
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

    @Test
    fun `engine order prefers surfaces by measured yield`() {
        val all = EndpointBudgetPolicy.X_SEARCH_ENDPOINTS.toSet()
        val ordered = XDiscoveryPolicy.engineOrder(
            primary = EndpointBudgetPolicy.X_BING_NEWS,
            ready = all,
            yieldScores = mapOf(
                EndpointBudgetPolicy.X_BING_NEWS to SurfaceYieldPolicy.score(
                    SurfaceYieldEntry(attempts = 5, successes = 1, empties = 4, items = 1),
                ),
                EndpointBudgetPolicy.X_GOOGLE_NEWS to 0.85,
                EndpointBudgetPolicy.X_BRAVE_SEARCH to 0.6,
                EndpointBudgetPolicy.X_DDG_SEARCH to SurfaceYieldPolicy.score(
                    SurfaceYieldEntry(attempts = 1, items = 0),
                ),
            ),
        )
        assertEquals(
            listOf(
                EndpointBudgetPolicy.X_GOOGLE_NEWS,
                EndpointBudgetPolicy.X_BRAVE_SEARCH,
                EndpointBudgetPolicy.X_DDG_SEARCH,
                EndpointBudgetPolicy.X_BING_NEWS,
            ),
            ordered,
        )
        // Measured ordering never forces a cooling surface back in.
        assertEquals(
            listOf(EndpointBudgetPolicy.X_GOOGLE_NEWS),
            XDiscoveryPolicy.engineOrder(
                primary = EndpointBudgetPolicy.X_BING_NEWS,
                ready = setOf(EndpointBudgetPolicy.X_GOOGLE_NEWS),
                yieldScores = mapOf(EndpointBudgetPolicy.X_BING_NEWS to 0.99),
            ),
        )
        // Both scores derived from the same ledger helper rank productive > empty.
        assertTrue(
            XDiscoveryPolicy.yieldScore(SurfaceYieldEntry(attempts = 1, items = 8)) >
                XDiscoveryPolicy.yieldScore(SurfaceYieldEntry(attempts = 2)),
        )
    }

    @Test
    fun videoIntentQueryAddsIntentOnlyOnce() {
        assertEquals("minecraft speedrun video", XDiscoveryPolicy.videoIntentQuery("minecraft speedrun"))
        assertEquals("minecraft video", XDiscoveryPolicy.videoIntentQuery("minecraft video"))
        assertEquals("short clip", XDiscoveryPolicy.videoIntentQuery("short clip"))
    }

    @Test
    fun compactQueryAndVariantsProduceSearchablePhrases() {
        assertEquals(
            "make pizza flour",
            XDiscoveryPolicy.compactQuery("how to make a pizza with no flour moments"),
        )
        assertEquals(
            "make pizza",
            XDiscoveryPolicy.compactQuery("how to make a pizza with no flour", 2),
        )
        val variants = XDiscoveryPolicy.queryVariants(
            listOf("how to make a pizza with no flour moments", "minecraft tutorial"),
        )
        assertTrue(variants.contains("make pizza flour"))
        assertTrue(variants.contains("make pizza"))
        assertTrue(variants.contains("minecraft tutorial"))
        assertTrue(variants.all { it.isNotBlank() })
        assertEquals(variants.size, variants.distinctBy { it.lowercase() }.size)
    }

    @Test
    fun googleNewsDecodedUrlsKeepPerArticleQueryProvenance() {
        val attributed = XDiscoveryPolicy.attributeGoogleNewsUrls(
            listOf("https://x.com/a/status/11111111111", "https://x.com/b/status/22222222222"),
            listOf("minecraft tutorial", "kotlin coroutines"),
        )
        assertEquals(
            listOf(
                "https://x.com/a/status/11111111111" to "minecraft tutorial",
                "https://x.com/b/status/22222222222" to "kotlin coroutines",
            ),
            attributed,
        )
        val mismatched = XDiscoveryPolicy.attributeGoogleNewsUrls(
            listOf("https://x.com/a/status/1", "https://x.com/b/status/2", "https://x.com/c/status/3"),
            listOf("q1", "q2"),
        )
        assertEquals(listOf("q1", "q2", "q1"), mismatched.map { it.second })
        assertTrue(XDiscoveryPolicy.attributeGoogleNewsUrls(emptyList(), listOf("q")).isEmpty())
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

        val fxv2 = """
            {"code":200,"message":"OK","tweet":{"id":"987654321","url":"https://x.com/spacex/status/987654321",
            "text":"Launch video","author":{"screen_name":"SpaceX"},
            "media":{"videos":[{"url":"https://video.twimg.com/y.mp4","thumbnail_url":"https://pbs.twimg.com/y.jpg","duration":45}]}}}
        """.trimIndent()
        val v2item = parseFxTwitterPost(fxv2)
        assertNotNull(v2item)
        assertEquals("@SpaceX", v2item!!.creator)
        assertEquals(45, v2item.durationSec)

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
        assertFalse(parseVxTwitterPost("{}") != null)
        // Photo-only tweets are not video candidates.
        val vxPhoto = """
            {"tweetURL":"https://x.com/nasa/status/123","text":"photo","mediaURLs":["https://pbs.twimg.com/media/x.jpg"],
            "media_extended":[{"url":"https://pbs.twimg.com/media/x.jpg","type":"image"}]}
        """.trimIndent()
        assertFalse(parseVxTwitterPost(vxPhoto) != null)
        assertEquals(
            "https://api.vxtwitter.com/nasa/status/123456789",
            XDiscoveryPolicy.vxTwitterApiUrl("https://x.com/nasa/status/123456789"),
        )
    }
}
