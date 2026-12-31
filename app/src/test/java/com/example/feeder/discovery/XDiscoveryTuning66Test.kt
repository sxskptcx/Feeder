package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline fixtures captured by the live curl probes recorded in
 * historical phase 6.6 verification notes (single video status 2129025464563871747
 * via FxTwitter v2 + vxTwitter, non-video text/photo status, and search HTML).
 */
class XDiscoveryTuning66Test {

    private val fxVideoFixture = """
        {"code":200,"status":{"url":"https://x.com/nexta_tv/status/2129025464563871747",
        "id":"2129025464563871747","text":"Cat takes social media by storm with its daily patrols around the house.",
        "replies":69,"likes":16243,"views":2294451,"lang":"en","created_timestamp":1796434200,
        "author":{"screen_name":"nexta_tv","name":"NEXTA","followers":1336213},
        "media":{"videos":[{"url":"https://video.twimg.com/amplify_video/2128945091108626432/vid/avc1/1276x718/1x5k4V0tM27Nr914.mp4?tag=29",
        "thumbnail_url":"https://pbs.twimg.com/amplify_video_thumb/2128945091108626432/img/mU7yFj5J3nNIfoys.jpg",
        "duration":21.966,"type":"video","formats":[
        {"url":"https://video.twimg.com/amplify_video/2128945091108626432/pl/Nhq5BU78gmZ8NBCa.m3u8?tag=29","container":"m3u8"},
        {"url":"https://video.twimg.com/amplify_video/2128945091108626432/vid/avc1/1276x718/1x5k4V0tM27Nr914.mp4?tag=29","container":"mp4","codec":"h264"}]}]}},
        "thread":null,"code2":null}
    """.trimIndent()

    private val vxVideoFixture = """
        {"allSameType":true,"date":"Sat Dec 05 01:30:00 +0000 2026","date_epoch":1796434200,
        "fetched_on":1798584259,"hasMedia":true,"lang":"en","likes":16243,
        "mediaURLs":["https://video.twimg.com/amplify_video/2128945091108626432/vid/avc1/1276x718/1x5k4V0tM27Nr914.mp4"],
        "media_extended":[{"duration_millis":21966,"thumbnail_url":"https://pbs.twimg.com/amplify_video_thumb/x.jpg",
        "type":"video","url":"https://video.twimg.com/amplify_video/2128945091108626432/vid/avc1/1276x718/1x5k4V0tM27Nr914.mp4"}],
        "replies":69,"retweets":1247,"text":"Cat takes social media by storm.",
        "tweetID":"2129025464563871747","tweetURL":"https://twitter.com/nexta_tv/status/2129025464563871747",
        "user_name":"NEXTA","user_screen_name":"nexta_tv"}
    """.trimIndent()

    private val fxTextFixture = """
        {"code":200,"status":{"url":"https://x.com/jack/status/20","id":"20","text":"just setting up my twttr",
        "replies":19275,"reposts":125179,"likes":324356,"views":123456,"lang":"en",
        "created_timestamp":1159200000,"author":{"screen_name":"jack","name":"jack","followers":12440465},
        "media":{}},"thread":null}
    """.trimIndent()

    @Test
    fun `canonicalizes x twitter mobile subdomains to numeric status ids`() {
        val variants = listOf(
            "https://x.com/nexta_tv/status/2129025464563871747",
            "https://twitter.com/nexta_tv/status/2129025464563871747?s=20",
            "https://www.x.com/nexta_tv/status/2129025464563871747",
            "https://mobile.twitter.com/nexta_tv/status/2129025464563871747#frag",
            "https://m.x.com/nexta_tv/status/2129025464563871747/",
        )
        for (url in variants) {
            val ref = XResolverPolicy.parseStatusUrl(url)
            assertNotNull(url, ref)
            assertEquals("2129025464563871747", ref!!.statusId)
            assertEquals("https://x.com/nexta_tv/status/2129025464563871747", ref.canonicalUrl)
        }
    }

    @Test
    fun `rejects non-status paths and quote-only params`() {
        val rejected = listOf(
            "https://x.com/i/status/2129025464563871747",
            "https://x.com/search?q=fortnite",
            "https://x.com/hashtag/fortnite",
            "https://x.com/intent/tweet?url=https://x.com/a/status/2129025464563871747",
            "https://x.com/nexta_tv",
            "https://x.com/nexta_tv/status/2129025464563871747/photo/1",
            "https://x.com/nexta_tv/status/2129025464563871747/quote",
            "https://x.com/nexta_tv/status/2129025464563871747?quote=1",
            "https://example.com/nexta_tv/status/2129025464563871747",
            "https://x.com/nexta_tv/status/1234",
        )
        for (url in rejected) {
            assertNull(url, XResolverPolicy.parseStatusUrl(url))
        }
    }

    @Test
    fun `extracts canonical status urls and drops non-status noise`() {
        val html = """
            <a href="https://twitter.com/SpaceX/status/2104595426099728734">one</a>
            <a href="https://mobile.x.com/SpaceX/status/2104595426099728734?s=20">dup</a>
            <a href="https://x.com/i/status/2104595426099728734">i path</a>
            <a href="https://x.com/search?q=SpaceX">search</a>
            <a href="https://x.com/hashtag/space">tag</a>
            <a href="https://x.com/intent/tweet?text=hi">intent</a>
            <a href="https://x.com/SpaceX">profile</a>
            <a href="https://x.com/NASA/status/1234567890123456789/photo/1">photo</a>
        """.trimIndent()
        assertEquals(
            listOf("https://x.com/SpaceX/status/2104595426099728734"),
            extractTweetUrls(html),
        )
    }

    @Test
    fun `prefilters dedupes and drops already seen played or rejected ids before resolution`() {
        val seen = HashSet<String>()
        val first = XDiscoveryPolicy.prefilterStatusUrls(
            urls = listOf(
                "https://x.com/a/status/100001",
                "https://twitter.com/a/status/100001?s=20", // duplicate canonical id within batch
                "https://mobile.x.com/b/status/100002",
                "https://x.com/search?q=noise",
            ),
            excludedStatusIds = setOf("100002"),
            excludedUrls = emptySet(),
            seenStatusIds = seen,
        )
        assertEquals(listOf("https://x.com/a/status/100001"), first.fresh.map { it.canonicalUrl })
        assertEquals(1, first.deduped)
        assertEquals(1, first.filteredSeen)
        assertEquals(1, first.rejectedNonStatus)

        // Second surface/query returning the same ID and a previously excluded raw URL.
        val second = XDiscoveryPolicy.prefilterStatusUrls(
            urls = listOf(
                "https://x.com/a/status/100001",
                "https://x.com/c/status/100003",
            ),
            excludedStatusIds = emptySet(),
            excludedUrls = setOf("https://x.com/c/status/100003"),
            seenStatusIds = seen,
        )
        assertEquals(1, second.deduped)
        assertEquals(1, second.filteredSeen)
        assertTrue(second.fresh.isEmpty())
    }

    @Test
    fun `oversize cap never resolves 120 candidates for asked 25`() {
        assertEquals(63, XDiscoveryPolicy.fxResolveBudget(25))
        assertTrue(XDiscoveryPolicy.fxResolveBudget(25) < 120)
        assertTrue(XDiscoveryPolicy.fxResolveBudget(25) <= XDiscoveryPolicy.FX_MAX_RESOLVES)
        assertEquals(64, XDiscoveryPolicy.fxResolveBudget(60))
        assertEquals(63, XDiscoveryPolicy.fxResolveCapForRemaining(25))
        assertEquals(0, XDiscoveryPolicy.fxResolveCapForRemaining(0))
        // As slots fill, the dynamic headroom shrinks with remaining need.
        assertTrue(XDiscoveryPolicy.fxResolveCapForRemaining(5) < XDiscoveryPolicy.fxResolveCapForRemaining(25))
    }

    @Test
    fun `remaining budget guard skips slow yt-dlp fallback`() {
        assertTrue(XResolverPolicy.shouldFallbackToYtDlp(4_500L))
        assertTrue(XResolverPolicy.shouldFallbackToYtDlp(8_000L))
        assertFalse(XResolverPolicy.shouldFallbackToYtDlp(4_499L))
        assertFalse(XResolverPolicy.shouldFallbackToYtDlp(3_000L))
        assertFalse(XResolverPolicy.shouldFallbackToYtDlp(0L))
        assertTrue(XResolverPolicy.shouldTryVxFallback(800L))
        assertFalse(XResolverPolicy.shouldTryVxFallback(799L))
    }

    @Test
    fun `positive and negative cache obey ttls and consecutive refeeds skip cached ids`() {
        val cache = XStatusResolutionCache(
            positiveTtlMs = 1_000L,
            negativeTtlMs = 2_000L,
        )
        val item = parseFxTwitterPost(fxVideoFixture)!!
        cache.putPositive("2129025464563871747", item, nowMs = 10_000L)
        val hit = cache.getPositive("2129025464563871747", nowMs = 10_500L)
        assertNotNull(hit)
        assertEquals("https://x.com/nexta_tv/status/2129025464563871747", hit!!.pageUrl)
        assertNull(cache.getPositive("2129025464563871747", nowMs = 11_000L))

        cache.putNegative("20", XStatusResolutionCache.NegativeKind.NON_VIDEO, nowMs = 10_000L)
        cache.putNegative("404", XStatusResolutionCache.NegativeKind.NOT_FOUND, nowMs = 10_000L)
        cache.putNegative("401", XStatusResolutionCache.NegativeKind.PRIVATE, nowMs = 10_000L)
        // Consecutive Refeed in the same session: all are skipped from cache.
        assertEquals(
            XStatusResolutionCache.NegativeKind.NON_VIDEO,
            cache.negativeKind("20", nowMs = 11_000L),
        )
        assertEquals(
            XStatusResolutionCache.NegativeKind.NOT_FOUND,
            cache.negativeKind("404", nowMs = 11_000L),
        )
        assertEquals(
            XStatusResolutionCache.NegativeKind.PRIVATE,
            cache.negativeKind("401", nowMs = 11_000L),
        )
        assertNull(cache.negativeKind("20", nowMs = 12_000L))
        assertNull(cache.negativeKind("404", nowMs = 12_000L))
    }

    @Test
    fun `fx vx fixture parsing preserves metadata and unknown vx view count`() {
        val fx = parseFxTwitterPost(fxVideoFixture)!!
        assertEquals("https://x.com/nexta_tv/status/2129025464563871747", fx.pageUrl)
        assertEquals("@nexta_tv", fx.creator)
        assertEquals(21, fx.durationSec)
        assertEquals(2_294_451L, fx.viewCount)
        assertEquals(16_243L, fx.likeCount)
        assertEquals(69L, fx.commentCount)
        assertEquals("en", fx.videoLanguage)
        assertEquals(1_796_434_200_000L, fx.publishedAt)

        val vx = parseVxTwitterPost(vxVideoFixture, "https://x.com/nexta_tv/status/2129025464563871747")!!
        assertEquals("https://x.com/nexta_tv/status/2129025464563871747", vx.pageUrl)
        assertEquals("@nexta_tv", vx.creator)
        assertEquals(21, vx.durationSec)
        // vxTwitter has no viewCount: 0 means unknown, never a fabricated value.
        assertEquals(0L, vx.viewCount)
        assertEquals(16_243L, vx.likeCount)
        assertEquals(69L, vx.commentCount)
        assertEquals("en", vx.videoLanguage)
        assertEquals(1_796_434_200_000L, vx.publishedAt)

        assertNull(parseFxTwitterPost(fxTextFixture))
        val vxText = """{"tweetURL":"https://x.com/jack/status/20","text":"text","hasMedia":false,"mediaURLs":[]}"""
        assertNull(parseVxTwitterPost(vxText))
    }

    @Test
    fun `single post 401 and 404 are isolated from platform circuit while 429 and 5xx are not`() {
        assertFalse(XResolverPolicy.affectsPlatformCircuit(401))
        assertFalse(XResolverPolicy.affectsPlatformCircuit(403))
        assertFalse(XResolverPolicy.affectsPlatformCircuit(404))
        assertFalse(XResolverPolicy.affectsPlatformCircuit(410))
        assertTrue(XResolverPolicy.affectsPlatformCircuit(429))
        assertTrue(XResolverPolicy.affectsPlatformCircuit(500))
        assertTrue(XResolverPolicy.affectsPlatformCircuit(503))
        assertEquals(
            XStatusResolutionCache.NegativeKind.PRIVATE,
            XResolverPolicy.negativeKindForStatus(401),
        )
        assertEquals(
            XStatusResolutionCache.NegativeKind.NOT_FOUND,
            XResolverPolicy.negativeKindForStatus(404),
        )
        assertNull(XResolverPolicy.negativeKindForStatus(429))
        assertNull(XResolverPolicy.negativeKindForStatus(500))
    }

    @Test
    fun `surface telemetry line and yield counters are accurate`() {
        val telemetry = XDiscoveryPolicy.PhaseTelemetry(
            asked = 25,
            urlsFound = 80,
            deduped = 12,
            filteredSeen = 4,
            cachedNeg = 7,
            cachedPos = 2,
            resolveAttempted = 50,
            resolvedVideo = 15,
            nonVideoSkipped = 20,
            notFound = 5,
            fxTimeout = 3,
            vxFallback = 4,
            ytdlpFallback = 0,
            elapsedMs = 1234L,
        )
        assertEquals(30.0, telemetry.yieldPct, 0.0001)
        assertEquals(
            "x phase: asked=25 urlsFound=80 deduped=12 filteredSeen=4 cachedNeg=7 cachedPos=2 " +
                "resolveAttempted=50 resolvedVideo=15 nonVideoSkipped=20 notFound=5 fxTimeout=3 " +
                "vxFallback=4 ytdlpFallback=0 elapsedMs=1234 yieldPct=30.0 " +
                "hedgeStarts=0 hedgeVxWins=0 fxWins=0 fxLatencyMs=n0/-/-/-/- " +
                "vxLatencyMs=n0/-/-/-/- searchLatencyMs=n0/-/-/-/-",
            telemetry.format(),
        )
        assertEquals(0.0, XDiscoveryPolicy.PhaseTelemetry(asked = 25).yieldPct, 0.0001)
        assertTrue(XDiscoveryPolicy.isSearchChallengePage("<html>please verify you are human</html>"))
        assertTrue(XDiscoveryPolicy.isSearchChallengePage("<html>unusual traffic detected</html>"))
        assertFalse(XDiscoveryPolicy.isSearchChallengePage("<html>normal results</html>"))
    }
}
