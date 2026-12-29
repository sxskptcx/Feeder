package com.example.feeder.discovery.reddit

import com.example.feeder.discovery.RedditFetchBudgetPolicy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShredditSearchPrefilterTest {

    private fun unit(
        id: String,
        title: String,
        extraPostJson: String = "",
        extraUnitHtml: String = "",
    ): String {
        val extra = if (extraPostJson.isBlank()) {
            ""
        } else {
            "," + extraPostJson.replace("\"", "&quot;")
        }
        return """
            <div data-testid="search-post-unit">
              <search-telemetry-tracker data-faceplate-tracking-context="{&quot;post&quot;:{&quot;id&quot;:&quot;t3_$id&quot;,&quot;nsfw&quot;:false,&quot;title&quot;:&quot;$title&quot;$extra},&quot;profile&quot;:{&quot;name&quot;:&quot;author1&quot;},&quot;subreddit&quot;:{&quot;name&quot;:&quot;videos&quot;}}"></search-telemetry-tracker>
              <h2><a data-testid="post-title" href="/r/videos/comments/$id/$title/">$title</a></h2>
              $extraUnitHtml
            </div>
        """.trimIndent()
    }

    private fun canonicalHtml(id: String, title: String, video: Boolean = true): String {
        val body = if (video) {
            """<shreddit-player src="https://v.redd.it/$id/HLSPlaylist.m3u8"></shreddit-player>"""
        } else {
            """<div slot="text-body">just text</div>"""
        }
        val type = if (video) "video" else "self"
        return """
            <shreddit-post id="t3_$id" post-title="$title" permalink="/r/videos/comments/$id/clip/" author="a" subreddit-prefixed-name="r/videos" score="9" comment-count="2" created-timestamp="2026-12-20T00:00:00Z" post-type="$type">
              $body
            </shreddit-post>
        """.trimIndent()
    }

    @Test
    fun `search page parser classifies obvious video image self and gallery units`() {
        val html = listOf(
            unit(
                "vid00001",
                "Video clip",
                "\"type\":\"video\",\"score\":42",
                "<img src=\"https://preview.redd.it/thumb.jpg\">",
            ),
            unit("ext00001", "External clip", "\"url\":\"https://www.youtube.com/watch?v=abc\""),
            unit("img00001", "Image post", "\"type\":\"image\",\"url\":\"https://i.redd.it/x.jpg\""),
            unit("gal00001", "Gallery post", "\"is_gallery\":true"),
            unit("slf00001", "Self post", "\"type\":\"self\",\"selftext\":\"hello\""),
            unit("unk00001", "Unknown clip"),
        ).joinToString("\n")
        val hits = ShredditProtocol.parseSearchPage(html, subredditHint = "videos", limit = 20)
        assertEquals(6, hits.size)
        val byId = hits.associateBy { it.postId }
        assertTrue(byId.getValue("vid00001").isVideoHint)
        assertFalse(byId.getValue("vid00001").isNonVideoHint)
        assertTrue(byId.getValue("ext00001").isVideoHint)
        assertFalse(byId.getValue("img00001").isVideoHint)
        assertTrue(byId.getValue("img00001").isNonVideoHint)
        assertTrue(byId.getValue("gal00001").isNonVideoHint)
        assertTrue(byId.getValue("slf00001").isNonVideoHint)
        val unknown = byId.getValue("unk00001")
        assertFalse(unknown.isVideoHint)
        assertFalse(unknown.isNonVideoHint)
        assertEquals(42L, byId.getValue("vid00001").score)
    }

    @Test
    fun `canonical prefilter skips obvious non-video and already-seen units and caps fetches`() = runBlocking {
        val searchHtml = listOf(
            unit("vid00001", "Video one", "\"type\":\"video\",\"score\":90"),
            unit("vid00002", "Video two", "\"type\":\"video\",\"score\":80"),
            unit("ext00001", "External video", "\"url\":\"https://youtu.be/abc\",\"score\":95"),
            unit("unk00001", "Unknown one", "\"score\":10"),
            unit("vid00003", "Video three", "\"type\":\"video\",\"score\":5"),
            unit("img00001", "Image post", "\"type\":\"image\",\"url\":\"https://i.redd.it/x.jpg\""),
            unit("gal00001", "Gallery post", "\"is_gallery\":true"),
            unit("slf00001", "Self post", "\"type\":\"self\""),
            unit("seen0001", "Already seen video", "\"type\":\"video\",\"score\":100"),
        ).joinToString("\n")
        val canonicalUrls = ArrayList<String>()
        val executor = object : ShredditWebExecutor {
            override suspend fun fetch(url: String, accept: String, timeoutMs: Long): ShredditHttpResponse {
                if (url.contains("/search/")) {
                    return ShredditHttpResponse(status = 200, finalUrl = url, body = searchHtml)
                }
                canonicalUrls += url
                val id = Regex("""/comments/([a-z0-9]+)/""").find(url)?.groupValues?.getOrNull(1) ?: "x"
                return ShredditHttpResponse(
                    status = 200,
                    finalUrl = url,
                    body = canonicalHtml(id, "Title $id"),
                )
            }
        }
        val source = ShredditWebViewSource(
            executor = executor,
            sessionConnected = { true },
            jitterMs = 0L..0L,
            maxSearchCandidates = 3,
        )
        val result = source.search(
            subreddit = "videos",
            query = "nature",
            sort = "relevance",
            timeWindow = "year",
            limit = 3,
            afterCursor = null,
            excludedPostIds = setOf("seen0001"),
        )
        assertEquals(RedditFetchOutcome.SUCCESS, result.outcome)
        assertEquals(3, result.items.size)
        // Only the 3 best unseen video-likely/unknown candidates were resolved.
        assertEquals(3, canonicalUrls.size)
        assertTrue(canonicalUrls.none { it.contains("/img00001/") || it.contains("/gal00001/") || it.contains("/slf00001/") || it.contains("/seen0001/") })
        assertTrue(canonicalUrls.any { it.contains("/vid00001/") })
        assertTrue(canonicalUrls.any { it.contains("/vid00002/") })
        assertTrue(canonicalUrls.any { it.contains("/ext00001/") })
        assertTrue(source.canonicalCacheSize() >= 3)

        // A repeated search within the same session reuses canonical cache entries.
        val before = canonicalUrls.size
        val second = source.search(
            subreddit = "videos",
            query = "nature",
            sort = "relevance",
            timeWindow = "year",
            limit = 3,
            afterCursor = null,
            excludedPostIds = setOf("seen0001"),
        )
        assertEquals(RedditFetchOutcome.SUCCESS, second.outcome)
        assertEquals(before, canonicalUrls.size)
    }

    @Test
    fun `search page with only obvious non-video units skips all canonical fetches`() = runBlocking {
        val searchHtml = listOf(
            unit("img00001", "Image post", "\"type\":\"image\",\"url\":\"https://i.redd.it/x.jpg\""),
            unit("gal00001", "Gallery post", "\"is_gallery\":true"),
            unit("slf00001", "Self post", "\"type\":\"self\",\"selftext\":\"words\""),
        ).joinToString("\n")
        var canonicalCalls = 0
        val executor = object : ShredditWebExecutor {
            override suspend fun fetch(url: String, accept: String, timeoutMs: Long): ShredditHttpResponse {
                if (url.contains("/comments/")) canonicalCalls++
                return ShredditHttpResponse(
                    status = 200,
                    finalUrl = url,
                    body = if (url.contains("/search/")) searchHtml else canonicalHtml("x", "x", video = false),
                )
            }
        }
        val source = ShredditWebViewSource(
            executor = executor,
            sessionConnected = { true },
            jitterMs = 0L..0L,
        )
        val result = source.search("videos", "nature", "relevance", "year", 3)
        assertEquals(RedditFetchOutcome.EMPTY, result.outcome)
        assertEquals("NO_VIDEO_POSTS", result.errorCode)
        assertEquals(0, canonicalCalls)
    }

    @Test
    fun `search sub-budget stops canonical fetches when page fetch consumes budget`() = runBlocking {
        var now = 1_000_000L
        var canonicalCalls = 0
        val searchHtml = listOf(
            unit("vid00001", "Video one", "\"type\":\"video\""),
            unit("vid00002", "Video two", "\"type\":\"video\""),
        ).joinToString("\n")
        val executor = object : ShredditWebExecutor {
            override suspend fun fetch(url: String, accept: String, timeoutMs: Long): ShredditHttpResponse {
                if (url.contains("/search/")) {
                    now += 5_000L
                    return ShredditHttpResponse(status = 200, finalUrl = url, body = searchHtml)
                }
                canonicalCalls++
                return ShredditHttpResponse(
                    status = 200,
                    finalUrl = url,
                    body = canonicalHtml("vid00001", "Video one"),
                )
            }
        }
        val source = ShredditWebViewSource(
            executor = executor,
            sessionConnected = { true },
            clockMs = { now },
            jitterMs = 0L..0L,
        )
        val result = source.search("videos", "nature", "relevance", "year", 3)
        assertEquals(RedditFetchOutcome.EMPTY, result.outcome)
        assertEquals(0, canonicalCalls)
        assertTrue(result.latencyMs >= 5_000L)
    }

    @Test
    fun `search sub-budget hands off remaining quota to browse policy`() {
        val runStart = 1_000L
        val sourceDeadline = 18_000L
        val searchDeadline = RedditFetchBudgetPolicy.searchDeadlineAt(runStart, sourceDeadline)
        assertEquals(runStart + RedditFetchBudgetPolicy.SCOPED_SEARCH_SUB_BUDGET_MS, searchDeadline)
        assertTrue(searchDeadline < sourceDeadline)
        assertEquals(26, RedditFetchBudgetPolicy.remainingQuotaAfterSearch(30, 4))
        assertTrue(RedditFetchBudgetPolicy.needsEmbedTopUp(30, 26))
        assertFalse(RedditFetchBudgetPolicy.needsEmbedTopUp(30, 30))
    }
}
