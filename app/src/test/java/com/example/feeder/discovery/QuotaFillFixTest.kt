package com.example.feeder.discovery

import com.example.feeder.graph.EntitySamplingPath
import com.example.feeder.graph.GraphQueryCandidate
import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class QuotaFillFixTest {

    private val allOn = SourceWeightPolicy.sanitize(emptyMap())

    private fun item(source: String, query: String, url: String): FeedItem = FeedItem(
        id = 0L,
        pageUrl = url,
        source = source,
        title = "$query video",
        creator = "creator",
        durationSec = 15,
        discoveryQuery = query,
    )

    private fun fortniteTopic(category: String = "Gaming") =
        RedditDiscoveryPolicy.MenuTopic(
            query = "Fortnite",
            menuItem = "Fortnite",
            category = category,
            weight = 1.0,
            searchInSubreddits = false,
        )

    @Test
    fun `single item menu fills target quotas with unique urls per platform`() = runBlocking {
        val mix = QueryMixPolicy.mix(
            menu = listOf(QueryMixPolicy.MenuSeed("Fortnite", 1.0, "Gaming")),
            comfort = 0.6,
            formatMix = 0.5,
            count = 100,
            random = Random(11),
            relaxCooldowns = true,
        )
        val routes = SourceQueryRouter.route(
            queries = mix.queries,
            weights = allOn,
            available = SourceWeightPolicy.SOURCES.toSet(),
            random = Random(12),
            preferDistinctVariants = true,
            quotaShares = SourceFetchPlanPolicy.FIXED_QUOTAS.mapValues { it.value.toDouble() },
        ).routes
        val plannedMenuSources = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val commit = DiscoveryFillPolicy.fill(
            weights = allOn,
            currentCounts = emptyMap(),
            maxRounds = 2,
            existingUrls = emptySet(),
            nowMs = { 1_000L },
            fetch = { source, quota, _ ->
                val target = SourceFetchPlanPolicy.FIXED_QUOTAS.getValue(source)
                val plan = SourceFetchPlanPolicy.plan(
                    source = source,
                    quota = quota,
                    queries = routes[source].orEmpty(),
                    dials = SourceFetchPlanPolicy.FetchDials(comfortMix = 0.6),
                    random = Random(13),
                    targetQuota = target,
                    shortfallExpansion = true,
                    menuTopics = listOf(fortniteTopic()),
                )
                if (plan.queries.any { it.text.contains("Fortnite", ignoreCase = true) }) {
                    plannedMenuSources += source
                }
                // Simulate a sparse source: one query returns many candidates.
                val raw = plan.queries.flatMapIndexed { queryIndex, query ->
                    (0 until 4).map { offset ->
                        item(
                            source,
                            query.text,
                            "https://example.com/${source.lowercase()}/$queryIndex/$offset",
                        )
                    }
                }
                val staged = DiscoveryStagingPolicy.capForFill(
                    source = source,
                    items = raw,
                    usedCounts = HashMap(),
                    remainingSlots = quota,
                )
                FetchResult(
                    source = source,
                    items = staged,
                    requested = quota,
                    attempted = raw.size,
                    queries = plan.queries.map { it.text },
                )
            },
        )
        assertTrue("fill should complete: ${commit.deficits}", commit.complete)
        assertTrue(commit.committed)
        assertEquals(50, commit.items.size)
        assertEquals(50, commit.items.map { it.pageUrl }.distinct().size)
        for (source in SourceWeightPolicy.SOURCES) {
            val target = SourceFetchPlanPolicy.FIXED_QUOTAS.getValue(source)
            assertEquals("$source target", target, commit.targets[source])
            assertEquals("$source staged", target, commit.itemsBySource[source]?.size ?: 0)
            assertEquals(
                "$source unique urls",
                target,
                commit.itemsBySource[source]!!.map { it.pageUrl }.distinct().size,
            )
        }
        assertTrue(commit.targets.getValue("X") in 8..10)
        assertEquals(
            "every platform should get topic-scoped Fortnite attempts",
            SourceWeightPolicy.SOURCES.toSet(),
            plannedMenuSources,
        )
    }

    @Test
    fun `adaptive per query cap fans out one query and keeps diversity with many`() {
        val ids = (1..12).map { item("X", "Fortnite", "https://x.com/a/status/100$it") }
        val used = HashMap<String, Int>()
        val single = DiscoveryStagingPolicy.capForFill("X", ids, used, remainingSlots = 9)
        assertEquals(9, single.size)
        assertEquals(9, single.map { it.pageUrl }.distinct().size)

        val diverse = HashMap<String, Int>()
        val mixed = (1..8).flatMap { q ->
            (1..3).map { i -> item("YOUTUBE", "Fortnite q$q", "https://youtu.be/q${q}_$i") }
        }
        val capped = DiscoveryStagingPolicy.capForFill("YOUTUBE", mixed, diverse, remainingSlots = 8)
        assertEquals(8, capped.size)
        assertEquals(8, capped.map { it.discoveryQuery.lowercase() }.distinct().size)
        assertEquals(8, capped.map { it.pageUrl }.distinct().size)
    }

    @Test
    fun `relaxed cooldowns keep a full mix instead of collapsing to four cards`() {
        val now = 1_800_000_000_000L
        val cooled = FallbackQueryPolicy.expandedPool(0.5, 0.5).map {
            QueryHistoryEntry(query = it, lastUsedAtMs = now - 1_000L)
        }
        val relaxed = QueryMixPolicy.mix(
            menu = listOf(QueryMixPolicy.MenuSeed("Fortnite", 1.0, "Gaming")),
            comfort = 0.6,
            formatMix = 0.5,
            count = 100,
            random = Random(21),
            recentEntries = cooled,
            nowMs = now,
            relaxCooldowns = true,
        )
        assertEquals(QueryMixPolicy.MAX_QUERIES, relaxed.queries.size)
        assertTrue(relaxed.byReason(QueryMixPolicy.REASON_MENU).isNotEmpty())
        assertTrue(relaxed.byReason(QueryMixPolicy.REASON_FALLBACK).isNotEmpty())
        assertEquals(relaxed.queries.size, relaxed.queries.distinctBy { it.text.lowercase() }.size)
        // Pure 100% comfort still cannot starve to menu-only 4 cards when
        // the bounded menu forms are exhausted.
        val pure = QueryMixPolicy.mix(
            menu = listOf(QueryMixPolicy.MenuSeed("Fortnite", 1.0, "Gaming")),
            comfort = 1.0,
            formatMix = 0.5,
            count = 100,
            random = Random(22),
            recentEntries = cooled,
            nowMs = now,
            relaxCooldowns = true,
        )
        assertEquals(100, pure.queries.size)
        assertTrue(pure.queries.any { it.reason != QueryMixPolicy.REASON_MENU })
        assertTrue(pure.queries.all { it.weight > 0.0 })
    }

    @Test
    fun `plan relaxes no-wrap only when fresh pool is exhausted and under quota`() {
        val now = 1_800_000_000_000L
        val cooled = FallbackQueryPolicy.expandedPool(0.5, 0.5).map {
            QueryHistoryEntry(query = it, lastUsedAtMs = now - 1_000L)
        }
        val original = listOf(
            QueryMixPolicy.Query("Fortnite funny", 0.5, QueryMixPolicy.REASON_MENU, "Fortnite"),
            QueryMixPolicy.Query("Fortnite edits", 0.5, QueryMixPolicy.REASON_MENU, "Fortnite"),
        )
        val attempted = original.map { QueryHistoryCodec.normalizedKey(it.text) }
        val strict = SourceFetchPlanPolicy.plan(
            source = "X",
            quota = 1,
            queries = original,
            random = Random(31),
            attemptedQueries = attempted,
            recentHistoryEntries = cooled,
            nowMs = now,
        )
        assertTrue("legacy strict no-wrap must stay empty", strict.queries.isEmpty())

        val relaxed = SourceFetchPlanPolicy.plan(
            source = "X",
            quota = 1,
            queries = original,
            random = Random(31),
            attemptedQueries = attempted,
            recentHistoryEntries = cooled,
            nowMs = now,
            targetQuota = 9,
            shortfallExpansion = true,
        )
        assertTrue("shortfall plan must recover bounded attempts", relaxed.queries.isNotEmpty())
        assertTrue(relaxed.queries.size <= 24)
        assertEquals(relaxed.queries.size, relaxed.queries.distinctBy { it.text.lowercase() }.size)
    }

    @Test
    fun `fill retries a partial source round while quota remains`() = runBlocking {
        val calls = ArrayList<Int>()
        val commit = DiscoveryFillPolicy.fill(
            weights = mapOf("X" to 1.0, "YOUTUBE" to 1.0),
            currentCounts = emptyMap(),
            totalTarget = 19,
            maxRounds = 3,
            nowMs = { 1_000L },
            fetch = { source, quota, round ->
                synchronized(calls) { calls += round }
                if (source == "X" && round == 1) {
                    FetchResult(
                        source = source,
                        items = listOf(item("X", "Fortnite", "https://x.com/a/status/1")),
                        requested = quota,
                    )
                } else {
                    FetchResult(
                        source = source,
                        items = (1..quota).map { i ->
                            item(source, "Fortnite", "https://example.com/${source.lowercase()}/$round/$i")
                        },
                        requested = quota,
                    )
                }
            },
        )
        assertTrue(commit.complete)
        assertTrue("expected a follow-up round", calls.contains(2))
        assertEquals(19, commit.items.size)
        assertEquals(19, commit.items.map { it.pageUrl }.distinct().size)
    }

    @Test
    fun `x quota and headroom stay bounded and vx 429 pause is respected`() {
        val quotas = SourceFetchPlanPolicy.FIXED_QUOTAS
        assertEquals(50, quotas.values.sum())
        val xTarget = quotas.getValue("X")
        assertTrue("X target=$xTarget", xTarget in 8..10)
        assertEquals(xTarget, PoolQuotaPolicy.targets(allOn).getValue("X"))

        val now = 1_800_000_000_000L
        val queries = (1..6).map {
            QueryMixPolicy.Query("Fortnite variant $it", 0.1, QueryMixPolicy.REASON_MENU, "Fortnite")
        }
        val plan = SourceFetchPlanPolicy.plan(
            source = "X",
            quota = 1,
            queries = queries,
            random = Random(41),
            targetQuota = xTarget,
            shortfallExpansion = true,
            menuTopics = listOf(fortniteTopic()),
            nowMs = now,
        )
        assertEquals(xTarget, plan.targetQuota)
        assertEquals(xTarget * 4, plan.overFetchTarget)
        assertTrue(plan.queries.size > 1)
        assertTrue(plan.queries.size <= 24)
        assertEquals(plan.queries.size, plan.queries.distinctBy { it.text.lowercase() }.size)
        assertTrue(XDiscoveryPolicy.fxResolveBudget(plan.overFetchTarget) <= XDiscoveryPolicy.FX_MAX_RESOLVES)
        assertEquals(16, XDiscoveryPolicy.perQueryResolveCap(64, 1))
        assertEquals(5, XDiscoveryPolicy.perQueryResolveCap(64, 24))
        assertTrue(
            XDiscoveryPolicy.perQueryResolveCap(64, 4) in
                XDiscoveryPolicy.MIN_RESOLVE_ATTEMPTS_PER_QUERY..XDiscoveryPolicy.MAX_RESOLVE_ATTEMPTS_PER_QUERY,
        )
        assertTrue(FetchBudgetPolicy.sourceDeadlineMs("X") <= FetchBudgetPolicy.HARD_DEADLINE_MS)
        assertTrue(
            FetchBudgetPolicy.sourceDeadlineMs("X") >
                FetchBudgetPolicy.refeedSourceDeadlineMs("X"),
        )
        assertFalse(
            XResolverPolicy.shouldStartVxHedge(
                now + 1_000L,
                now + XResolverPolicy.VX_THROTTLE_COOLDOWN_MS,
            ),
        )
        assertTrue(
            XResolverPolicy.shouldStartVxHedge(
                now + XResolverPolicy.VX_THROTTLE_COOLDOWN_MS,
                now + XResolverPolicy.VX_THROTTLE_COOLDOWN_MS,
            ),
        )
    }

    @Test
    fun `fill stops a throttled source for the round without blocking healthy ones`() = runBlocking {
        val calls = LinkedHashMap<String, Int>()
        val commit = DiscoveryFillPolicy.fill(
            weights = SourceWeightPolicy.EQUAL,
            currentCounts = emptyMap(),
            maxRounds = 3,
            perSourceDeadlineMs = 1_000L,
            nowMs = { 1_000L },
            fetch = { source, quota, _ ->
                synchronized(calls) { calls[source] = (calls[source] ?: 0) + 1 }
                when (source) {
                    "YOUTUBE" -> FetchResult(
                        source = source,
                        requested = quota,
                        error = "HTTP 429",
                        throttled = true,
                    )
                    "TIKTOK" -> FetchResult(source = source, requested = quota, error = "empty")
                    else -> FetchResult(
                        source = source,
                        items = (1..quota).map { i ->
                            item(source, "q", "https://example.com/${source.lowercase()}/$i")
                        },
                        requested = quota,
                    )
                }
            },
        )
        assertEquals("throttled source must not retry", 1, calls["YOUTUBE"])
        assertEquals(3, calls["TIKTOK"])
        for ((source, count) in calls) {
            assertTrue("$source calls=$count", count <= 3)
        }
        assertEquals(5, calls.size)
        assertFalse(commit.complete)
        val healthyTotal = listOf("REDDIT", "X", "INSTAGRAM")
            .sumOf { SourceFetchPlanPolicy.FIXED_QUOTAS.getValue(it) }
        assertEquals(healthyTotal, commit.items.size)
        assertEquals(
            SourceFetchPlanPolicy.FIXED_QUOTAS.getValue("YOUTUBE"),
            commit.deficits.getValue("YOUTUBE"),
        )
    }

    @Test
    fun `related graph neighbors expand a menu topic only when graph has them`() {
        fun candidate(query: String, hop: Int, topic: String = "Fortnite") = GraphQueryCandidate(
            query = query,
            seedEntityId = 1L,
            targetEntityId = 2L + hop,
            matchedTopic = topic,
            hopDepth = hop,
            viaPredicate = "genre",
            kind = "game",
            domain = "Gaming",
            popularityScore = 0.5,
            releaseYear = 2020,
            source = "test",
            templateId = if (hop == 0) "seed_bare" else "neighbor_bare",
            samplingPath = EntitySamplingPath.HOP1,
        )
        val pool = GraphQueryPool(
            candidates = listOf(
                candidate("Fortnite", hop = 0),
                candidate("Apex Legends", hop = 1),
                candidate("Rocket League", hop = 1),
                candidate("Other Topic", hop = 1, topic = "Elsewhere"),
            ),
        )
        val related = QueryMixPolicy.relatedNeighborQueries(pool, listOf("Fortnite"))
        assertEquals(listOf("Apex Legends", "Rocket League"), related.map { it.text })
        assertTrue(related.all { it.reason == QueryMixPolicy.REASON_GRAPH })
        assertTrue(QueryMixPolicy.relatedNeighborQueries(null, listOf("Fortnite")).isEmpty())
    }
}
