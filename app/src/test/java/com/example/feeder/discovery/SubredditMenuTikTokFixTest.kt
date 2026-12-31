package com.example.feeder.discovery

import com.example.feeder.discovery.reddit.EmbedRedditSource
import com.example.feeder.discovery.reddit.RedditFetchOutcome
import com.example.feeder.discovery.reddit.ShredditHttpResponse
import com.example.feeder.discovery.reddit.ShredditProtocol
import com.example.feeder.discovery.reddit.ShredditWebExecutor
import com.example.feeder.discovery.reddit.ShredditWebViewSource
import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SubredditMenuTikTokFixTest {

    @Test
    fun `r prefixed menu items parse and stay budgeted by MenuBalancePolicy`() {
        assertEquals("LSD", PlatformQueryHygiene.managedSubreddit("r/LSD"))
        assertEquals("videos", PlatformQueryHygiene.managedSubreddit("/r/videos"))
        assertTrue(PlatformQueryHygiene.isSubredditRef("r/LSD"))
        assertTrue(PlatformQueryHygiene.isSubredditRef("r/videos"))

        val counts = MenuBalancePolicy.balancedCounts(
            count = 3,
            budget = 7,
            random = Random(1),
        )
        assertEquals(7, counts.sum())
        assertTrue(counts.max() - counts.min() <= 1)

        // Capped r/ items cannot absorb their share; the healthy item receives
        // the redistributed slots while r/LSD and r/videos keep one each.
        val redistributed = MenuBalancePolicy.balancedCountsCapped(
            count = 3,
            budget = 8,
            caps = intArrayOf(1, 1, 8),
            random = Random(2),
        )
        assertEquals(8, redistributed.sum())
        assertEquals(1, redistributed[0])
        assertEquals(1, redistributed[1])
        assertEquals(6, redistributed[2])

        val mix = QueryMixPolicy.mix(
            menu = listOf(
                QueryMixPolicy.MenuSeed("r/LSD", 0.5),
                QueryMixPolicy.MenuSeed("r/videos", 0.5),
                QueryMixPolicy.MenuSeed("Coffee", 0.5),
            ),
            comfort = 0.2,
            formatMix = 0.5,
            count = 100,
            random = Random(4),
            nowMs = 1_800_000_000_000L,
        )
        val menu = mix.queries.filter { it.reason == QueryMixPolicy.REASON_MENU }
        val byItem = menu.groupingBy { it.menuItem }.eachCount()
        assertEquals(setOf("r/LSD", "r/videos", "Coffee"), byItem.keys)
        assertTrue(byItem.values.max() - byItem.values.min() <= 1)
    }

    @Test
    fun `stage balanced by menu item includes r prefixed items instead of dumping them as free`() {
        val items = listOf(
            FeedItem(0, "https://www.reddit.com/r/LSD/comments/a1/x/", "REDDIT", "a", "u/a", 10, discoveryQuery = "r/LSD"),
            FeedItem(0, "https://www.reddit.com/r/LSD/comments/a2/x/", "REDDIT", "b", "u/b", 10, discoveryQuery = "r/LSD"),
            FeedItem(0, "https://www.reddit.com/r/videos/comments/b1/x/", "REDDIT", "c", "u/c", 10, discoveryQuery = "r/videos"),
            FeedItem(0, "https://www.reddit.com/r/videos/comments/b2/x/", "REDDIT", "d", "u/d", 10, discoveryQuery = "r/videos"),
        )
        val staged = DiscoveryStagingPolicy.stageBalancedByMenuItem(
            source = "REDDIT",
            items = items,
            remainingSlots = 4,
            menuItems = listOf("r/LSD", "r/videos"),
            menuItemOf = { item ->
                if (item.pageUrl.contains("/r/LSD/")) "r/LSD" else "r/videos"
            },
            random = Random(3),
        )
        assertEquals(4, staged.size)
        assertEquals(2, staged.count { it.pageUrl.contains("/r/LSD/") })
        assertEquals(2, staged.count { it.pageUrl.contains("/r/videos/") })
    }

    @Test
    fun `reddit post search is disabled and makes zero network calls`() = runBlocking {
        var fetchCalls = 0
        val source = EmbedRedditSource(fetch = { _, _, _, _ ->
            fetchCalls++
            error("post search must not fetch")
        })
        val result = source.search("videos", "nature", "relevance", "year", 10)
        assertEquals(RedditFetchOutcome.UNAVAILABLE, result.outcome)
        assertEquals("POST_SEARCH_REMOVED", result.errorCode)
        assertEquals(0, fetchCalls)
        assertTrue(result.items.isEmpty())
    }

    @Test
    fun `r prefixed menu queries are stripped for TikTok and other non Reddit platforms`() {
        assertEquals("LSD", PlatformQueryHygiene.normalizeForSource("TIKTOK", "r/LSD"))
        assertEquals("videos nature", PlatformQueryHygiene.normalizeForSource("TIKTOK", "r/videos nature"))
        assertEquals("r/LSD", PlatformQueryHygiene.normalizeForSource("REDDIT", "r/LSD"))

        val queries = listOf(
            QueryMixPolicy.Query("r/LSD", 1.0, QueryMixPolicy.REASON_MENU, "r/LSD"),
            QueryMixPolicy.Query("r/videos", 1.0, QueryMixPolicy.REASON_MENU, "r/videos"),
            QueryMixPolicy.Query("nature", 1.0, QueryMixPolicy.REASON_MENU, "nature"),
        )
        val plan = SourceFetchPlanPolicy.plan(
            source = "TIKTOK",
            quota = 9,
            queries = queries,
            random = Random(5),
        )
        assertTrue(plan.queries.isNotEmpty())
        assertTrue(plan.queries.none { it.text.contains(Regex("(?i)(^|\\s)/?r/")) })
        assertTrue(plan.queries.any { it.text.equals("LSD", ignoreCase = true) || it.text.contains("LSD", ignoreCase = true) })
        assertFalse(plan.queries.any { it.text.equals("r/LSD", ignoreCase = true) })
        assertFalse(plan.queries.any { it.text.equals("r/videos", ignoreCase = true) })
    }

    @Test
    fun `LSD app shell fallback route does not poison the Reddit session`() = runBlocking {
        val calls = ArrayList<String>()
        val postHtml = """
            <shreddit-post id="t3_fresh1" post-title="Fresh LSD nature clip"
              permalink="/r/LSD/comments/fresh1/fresh_clip/"
              author="tester" subreddit-prefixed-name="r/LSD" post-type="video"
              created-timestamp="2026-12-20T10:00:00Z">
              <shreddit-player src="https://v.redd.it/fresh1/HLSPlaylist.m3u8"></shreddit-player>
            </shreddit-post>
        """.trimIndent()
        val executor = object : ShredditWebExecutor {
            override suspend fun fetch(url: String, accept: String, timeoutMs: Long): ShredditHttpResponse {
                calls += url
                return if (url.contains("/svc/shreddit/community-more-posts/")) {
                    ShredditHttpResponse(
                        status = 200,
                        finalUrl = url,
                        // Full app shell JS mentions captcha; no <shreddit-post>.
                        body = "<html><shreddit-app>${
                            "x".repeat(130_000)
                        }<script>captcha</script></shreddit-app></html>",
                    )
                } else {
                    ShredditHttpResponse(status = 200, finalUrl = url, body = postHtml)
                }
            }
        }
        val source = ShredditWebViewSource(
            executor = executor,
            sessionConnected = { true },
            jitterMs = 0L..0L,
        )
        val result = source.browse("LSD", "hot", 5)
        assertEquals(2, calls.size)
        assertTrue(calls[1].lowercase().contains("/r/lsd/hot/"))
        assertEquals(RedditFetchOutcome.SUCCESS, result.outcome)
        assertFalse(result.authFailure)
        assertEquals("Fresh LSD nature clip", result.items.single().title)
    }
}
