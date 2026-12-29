package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.random.Random

class RedditDiscoveryPolicyTest {

    private fun item(
        sub: String,
        id: String,
        query: String = "wildlife photography behind the scenes",
        url: String? = null,
    ): FeedItem = FeedItem(
        id = id.hashCode().toLong(),
        pageUrl = url ?: "https://www.reddit.com/r/$sub/comments/$id/clip/",
        source = "REDDIT",
        title = "Clip $id",
        creator = "u/test",
        durationSec = 10,
        discoveryQuery = query,
    )

    @Test
    fun `random mode keeps at most one video per result subreddit across merged backends`() {
        val merged = listOf(
            item("bmx", "a1"), item("bmx", "a2"), item("spacex", "b1"),
            item("microscopy", "c1"), item("bmx", "a3"), item("mtb", "d1"),
            item("spacex", "b2"), item("microscopy", "c2"),
        )
        val selection = RedditDiscoveryPolicy.enforceUniqueResultSubreddits(
            items = merged,
            limit = 4,
            randomMode = true,
            allowSubReuseFallback = true,
        )
        assertEquals(4, selection.items.size)
        assertEquals(4, selection.items.map { RedditDiscoveryPolicy.resultSubredditOf(it) }.distinct().size)
        assertEquals(listOf("bmx", "spacex", "microscopy", "mtb"), selection.items.map {
            RedditDiscoveryPolicy.resultSubredditOf(it)
        })
        assertEquals(2, selection.duplicateSubredditDropped)
        assertFalse(selection.subReuseFallback)
    }

    @Test
    fun `excluded pool and recent subreddits are dropped before uniqueness`() {
        val items = listOf(
            item("bmx", "a1"), item("spacex", "b1"), item("mtb", "c1"),
        )
        val selection = RedditDiscoveryPolicy.enforceUniqueResultSubreddits(
            items = items,
            limit = 3,
            excludedSubreddits = setOf("r/SpaceX"),
            randomMode = true,
        )
        assertEquals(listOf("bmx", "mtb"), selection.items.map {
            RedditDiscoveryPolicy.resultSubredditOf(it)
        })
        assertEquals(1, selection.excludedSubredditDropped)
        assertFalse(selection.subReuseFallback)
    }

    @Test
    fun `sub reuse fallback only fires after unique candidates exhausted and never floods`() {
        val items = listOf(
            item("bmx", "a1"), item("bmx", "a2"), item("bmx", "a3"),
            item("bmx", "a4"), item("spacex", "b1"), item("bmx", "a5"),
        )
        val selection = RedditDiscoveryPolicy.enforceUniqueResultSubreddits(
            items = items,
            limit = 5,
            randomMode = true,
            allowSubReuseFallback = true,
        )
        assertTrue(selection.subReuseFallback)
        assertTrue(selection.reason.contains(RedditDiscoveryPolicy.SUB_REUSE_REASON))
        assertTrue(selection.fallbackCount >= 1)
        val bmxCount = selection.items.count { RedditDiscoveryPolicy.resultSubredditOf(it) == "bmx" }
        assertTrue("bmx flooded: $bmxCount", bmxCount <= RedditDiscoveryPolicy.MAX_ITEMS_PER_SUBREDDIT_FALLBACK)
        assertEquals(3, selection.items.size)

        val singleSub = (1..8).map { item("bmx", "x$it") }
        val exhausted = RedditDiscoveryPolicy.enforceUniqueResultSubreddits(
            items = singleSub,
            limit = 8,
            randomMode = true,
            allowSubReuseFallback = true,
        )
        assertTrue(exhausted.subReuseFallback)
        assertEquals(RedditDiscoveryPolicy.MAX_ITEMS_PER_SUBREDDIT_FALLBACK, exhausted.items.size)
    }

    @Test
    fun `menu targeted mode permits multiple videos from the same matched subreddit`() {
        val menuQuery = "minecraft build"
        val items = (1..4).map { item("Minecraft", "m$it", query = menuQuery) }
        val selection = RedditDiscoveryPolicy.enforceUniqueResultSubreddits(
            items = items,
            limit = 4,
            randomMode = true,
            menuQueries = setOf(menuQuery),
            allowSubReuseFallback = true,
        )
        assertEquals(4, selection.items.size)
        assertEquals(0, selection.duplicateSubredditDropped)
        assertFalse(selection.subReuseFallback)

        val menuOnly = RedditDiscoveryPolicy.enforceUniqueResultSubreddits(
            items = items,
            limit = 4,
            randomMode = false,
        )
        assertEquals(4, menuOnly.items.size)
    }

    @Test
    fun `full coherent multi-word queries are selected without mid-phrase truncation`() = runBlocking {
        val full = listOf(
            "cabin build before and after",
            "crystal growing slow motion",
            "travel vlog street tour",
        )
        for (query in full) {
            assertEquals(query, RedditDiscoveryPolicy.normalizeQuery("  $query  "))
        }
        val pool = FallbackQueryPolicy.expandedPool(0.5, 0.5)
        assertTrue(pool.contains("cabin build before and after"))
        assertTrue(pool.contains("crystal growing slow motion"))
        assertTrue(pool.contains("travel vlog street tour"))
        assertFalse(pool.contains("cabin build before"))
        assertFalse(pool.contains("crystal growing slow"))
        assertFalse(pool.contains("travel vlog street"))

        val seeds = full.map { QueryMixPolicy.Query(it, 1.0, QueryMixPolicy.REASON_FALLBACK) }
        val selected = RedditDiscoveryPolicy.selectRandomQueries(
            seedQueries = seeds,
            count = 3,
            random = Random(7),
            recent = emptyList(),
            attempted = emptySet(),
        )
        assertEquals(full.toSet(), selected.map { it.text }.toSet())
    }

    @Test
    fun `cross-round random query selection advances through untried pool entries`() = runBlocking {
        val attempted = HashSet<String>()
        val first = RedditDiscoveryPolicy.selectRandomQueries(
            seedQueries = emptyList(),
            count = 10,
            random = Random(3),
            attempted = attempted,
        )
        assertEquals(10, first.size)
        first.forEach { attempted += RedditDiscoveryPolicy.queryKey(it.text) }
        val second = RedditDiscoveryPolicy.selectRandomQueries(
            seedQueries = emptyList(),
            count = 10,
            random = Random(4),
            attempted = attempted,
        )
        assertEquals(10, second.size)
        assertTrue(second.none { RedditDiscoveryPolicy.queryKey(it.text) in attempted })
    }

    @Test
    fun `upstream circuit breaker opens on repeated failures and closes after cooldown`() {
        var now = 1_000L
        val breaker = EndpointCircuitBreaker(
            failureThreshold = 2,
            cooldownMs = 5_000L,
            clockMs = { now },
        )
        assertFalse(breaker.isOpen())
        assertFalse(breaker.recordFailure("http_500"))
        assertFalse(breaker.isOpen())
        assertTrue(breaker.recordFailure("http_500"))
        assertTrue(breaker.isOpen())
        assertEquals(5_000L, breaker.remainingMs())
        now += 5_001L
        assertFalse(breaker.isOpen())
        breaker.recordSuccess()
        assertFalse(breaker.isOpen())
        assertEquals("", breaker.lastFailureReason())
    }
}
