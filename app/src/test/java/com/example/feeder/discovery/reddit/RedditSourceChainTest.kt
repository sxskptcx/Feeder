package com.example.feeder.discovery.reddit

import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RedditSourceChainTest {

    private fun item(id: String, sub: String = "videos", publishedAt: Long = 0L) = FeedItem(
        id = 0L,
        pageUrl = "https://www.reddit.com/r/$sub/comments/$id/clip/",
        source = "REDDIT",
        title = "Clip $id",
        creator = "u/test",
        durationSec = 12,
        publishedAt = publishedAt,
    )

    private class FakeSource(
        override val mode: RedditSourceMode,
        var available: Boolean = true,
        var result: RedditFetchResult,
    ) : RedditSubredditSource {
        var calls = 0
        var lastQuery: String? = null
        var lastSubreddit: String? = null
        override fun isAvailable(): Boolean = available
        override suspend fun browse(
            subreddit: String,
            sort: String,
            limit: Int,
            afterCursor: String?,
        ): RedditFetchResult {
            calls++
            lastSubreddit = subreddit
            return result
        }
        override suspend fun search(
            subreddit: String,
            query: String,
            sort: String,
            timeWindow: String,
            limit: Int,
            afterCursor: String?,
        ): RedditFetchResult {
            calls++
            lastSubreddit = subreddit
            lastQuery = query
            return result
        }
    }

    private fun ok(mode: RedditSourceMode, vararg items: FeedItem) = RedditFetchResult(
        items = items.toList(),
        mode = mode,
        outcome = RedditFetchOutcome.SUCCESS,
        statusCode = 200,
    )

    @Test
    fun `logged out browse skips shreddit and uses embed`() = runBlocking {
        val shreddit = FakeSource(
            RedditSourceMode.AUTHENTICATED_SHREDDIT,
            available = false,
            result = ok(RedditSourceMode.AUTHENTICATED_SHREDDIT, item("s1")),
        )
        val embed = FakeSource(RedditSourceMode.EMBED, result = ok(RedditSourceMode.EMBED, item("e1")))
        val chain = RedditSourceChain(shreddit = shreddit, embed = embed, timeoutMs = 2_000)
        val result = chain.browse("videos", "hot", 10)
        assertEquals(0, shreddit.calls)
        assertEquals(1, embed.calls)
        assertEquals(RedditSourceMode.EMBED, result.mode)
        assertEquals("e1", result.items.single().pageUrl.substringAfter("/comments/").substringBefore("/"))
    }

    @Test
    fun `logged out search uses search engine fallback and skips shreddit`() = runBlocking {
        val shreddit = FakeSource(RedditSourceMode.AUTHENTICATED_SHREDDIT, available = false, result = ok(RedditSourceMode.AUTHENTICATED_SHREDDIT))
        val searchEngine = FakeSource(RedditSourceMode.SEARCH_ENGINE, result = ok(RedditSourceMode.SEARCH_ENGINE, item("se1")))
        val chain = RedditSourceChain(shreddit = shreddit, searchEngine = searchEngine, timeoutMs = 2_000)
        val result = chain.search("videos", "nature", "relevance", "year", 10)
        assertEquals(0, shreddit.calls)
        assertEquals(1, searchEngine.calls)
        assertEquals("nature", searchEngine.lastQuery)
        assertEquals("videos", searchEngine.lastSubreddit)
        assertEquals(RedditSourceMode.SEARCH_ENGINE, result.mode)
        assertTrue(result.items.isNotEmpty())
    }

    @Test
    fun `authenticated shreddit success is primary and stops fallback`() = runBlocking {
        var healthy = 0
        val shreddit = FakeSource(RedditSourceMode.AUTHENTICATED_SHREDDIT, result = ok(RedditSourceMode.AUTHENTICATED_SHREDDIT, item("a1")))
        val searchEngine = FakeSource(RedditSourceMode.SEARCH_ENGINE, result = ok(RedditSourceMode.SEARCH_ENGINE, item("se1")))
        val embed = FakeSource(RedditSourceMode.EMBED, result = ok(RedditSourceMode.EMBED, item("e1")))
        val chain = RedditSourceChain(
            shreddit = shreddit,
            searchEngine = searchEngine,
            embed = embed,
            callbacks = RedditSessionCallbacks(onHealthy = { healthy++ }),
            timeoutMs = 2_000,
        )
        val result = chain.search("videos", "nature", "relevance", "year", 10)
        assertEquals(RedditSourceMode.AUTHENTICATED_SHREDDIT, result.mode)
        assertEquals(1, shreddit.calls)
        assertEquals(0, searchEngine.calls)
        assertEquals(0, embed.calls)
        assertEquals(1, healthy)
    }

    @Test
    fun `expired shreddit triggers fallback and reports failure without throwing`() = runBlocking {
        var failedOutcome: RedditFetchOutcome? = null
        val shreddit = FakeSource(
            RedditSourceMode.AUTHENTICATED_SHREDDIT,
            result = RedditFetchResult(
                mode = RedditSourceMode.AUTHENTICATED_SHREDDIT,
                outcome = RedditFetchOutcome.EXPIRED,
                statusCode = 401,
                errorCode = "HTTP_401",
            ),
        )
        val searchEngine = FakeSource(RedditSourceMode.SEARCH_ENGINE, result = ok(RedditSourceMode.SEARCH_ENGINE, item("se2")))
        val embed = FakeSource(RedditSourceMode.EMBED, result = ok(RedditSourceMode.EMBED, item("e2")))
        val chain = RedditSourceChain(
            shreddit = shreddit,
            searchEngine = searchEngine,
            embed = embed,
            callbacks = RedditSessionCallbacks(onFailure = { outcome, _ -> failedOutcome = outcome }),
            timeoutMs = 2_000,
        )
        val result = chain.search("videos", "nature", "relevance", "year", 10)
        assertEquals(RedditFetchOutcome.EXPIRED, failedOutcome)
        assertEquals(RedditSourceMode.SEARCH_ENGINE, result.mode)
    }

    @Test
    fun `shreddit source returns typed failure for 200 zero posts without empty state`() = runBlocking {
        val executor = object : ShredditWebExecutor {
            override suspend fun fetch(url: String, accept: String, timeoutMs: Long) =
                ShredditHttpResponse(status = 200, finalUrl = url, body = "<html><body>nothing</body></html>")
        }
        val source = ShredditWebViewSource(
            executor = executor,
            sessionConnected = { true },
            jitterMs = 0L..0L,
        )
        val result = source.browse("videos", "hot", 10)
        assertEquals(RedditFetchOutcome.CHALLENGED, result.outcome)
        assertTrue(result.items.isEmpty())
    }

    @Test
    fun `shreddit source maps 401 to expired and 403 captcha to challenged`() = runBlocking {
        val executor401 = object : ShredditWebExecutor {
            override suspend fun fetch(url: String, accept: String, timeoutMs: Long) =
                ShredditHttpResponse(status = 401, finalUrl = url, body = "")
        }
        val expired = ShredditWebViewSource(
            executor = executor401,
            sessionConnected = { true },
            jitterMs = 0L..0L,
        ).browse("videos", "hot", 10)
        assertEquals(RedditFetchOutcome.EXPIRED, expired.outcome)

        val executor403 = object : ShredditWebExecutor {
            override suspend fun fetch(url: String, accept: String, timeoutMs: Long) =
                ShredditHttpResponse(status = 403, finalUrl = url, body = "verify you are human captcha")
        }
        val challenged = ShredditWebViewSource(
            executor = executor403,
            sessionConnected = { true },
            jitterMs = 0L..0L,
        ).browse("videos", "hot", 10)
        assertEquals(RedditFetchOutcome.CHALLENGED, challenged.outcome)
    }

    @Test
    fun `429 applies backoff cooldown without looping`() = runBlocking {
        var now = 1_000_000L
        var calls = 0
        val executor = object : ShredditWebExecutor {
            override suspend fun fetch(url: String, accept: String, timeoutMs: Long): ShredditHttpResponse {
                calls++
                return ShredditHttpResponse(status = 429, finalUrl = url, body = "", retryAfterSec = 90L)
            }
        }
        val source = ShredditWebViewSource(
            executor = executor,
            sessionConnected = { true },
            clockMs = { now },
            jitterMs = 0L..0L,
        )
        val first = source.browse("videos", "hot", 10)
        assertEquals(RedditFetchOutcome.THROTTLED, first.outcome)
        assertEquals(1, calls)
        assertFalse(source.isAvailable())
        now += 30_000L
        assertFalse(source.isAvailable())
        val skipped = source.browse("videos", "hot", 10)
        assertEquals(RedditFetchOutcome.THROTTLED, skipped.outcome)
        assertEquals("COOLDOWN", skipped.errorCode)
        assertEquals(1, calls)
        now += 70_000L
        assertTrue(source.isAvailable())
    }

    @Test
    fun `shreddit success returns parsed video items and after cursor`() = runBlocking {
        val html = """
            <shreddit-post id="t3_live1" post-title="Live nature" permalink="/r/videos/comments/live1/live_nature/" author="a" subreddit-prefixed-name="r/videos" score="9" comment-count="2" created-timestamp="2026-12-20T00:00:00Z" post-type="video" link-flair-text="Nature">
              <shreddit-player src="https://v.redd.it/live1/HLSPlaylist.m3u8"></shreddit-player>
              <faceplate-partial slot="load-after" src="/more?after=t3_more1"></faceplate-partial>
            </shreddit-post>
        """.trimIndent()
        var seenUrl = ""
        val executor = object : ShredditWebExecutor {
            override suspend fun fetch(url: String, accept: String, timeoutMs: Long): ShredditHttpResponse {
                seenUrl = url
                return ShredditHttpResponse(status = 200, finalUrl = url, body = html)
            }
        }
        val source = ShredditWebViewSource(
            executor = executor,
            sessionConnected = { true },
            jitterMs = 0L..0L,
        )
        val result = source.search("videos", "nature", "relevance", "year", 10)
        assertEquals(RedditFetchOutcome.SUCCESS, result.outcome)
        assertEquals(RedditSourceMode.AUTHENTICATED_SHREDDIT, result.mode)
        assertEquals(1, result.items.size)
        assertEquals("t3_more1", result.afterCursor)
        assertTrue(seenUrl.contains("/r/videos/search/"))
        assertEquals(9L, result.items.single().likeCount)
        assertEquals(listOf("Nature"), result.items.single().categories)
    }
}
