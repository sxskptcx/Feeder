package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class MenuDistributionTest {

    private fun seeds(count: Int): List<QueryMixPolicy.MenuSeed> =
        listOf("Minecraft", "Kotlin", "Coffee", "Formula 1", "Octopus")
            .take(count)
            .mapIndexed { index, topic ->
                QueryMixPolicy.MenuSeed(topic, 0.5, if (index == 0) "Gaming" else "General")
            }

    private fun feedItem(source: String, query: String, url: String) = FeedItem(
        id = 0L,
        pageUrl = url,
        source = source,
        title = query,
        creator = "creator",
        durationSec = 20,
        discoveryQuery = query,
    )

    private fun assertBalanced(label: String, counts: Map<String, Int>, items: Int) {
        for (item in 0 until items) {
            val count = counts.values.toList().sorted()[item]
            val min = counts.values.minOrNull() ?: 0
            val max = counts.values.maxOrNull() ?: 0
            assertTrue(
                "$label counts=$counts min=$min max=$max",
                max - min <= 1,
            )
            assertTrue("$label starved item: $counts", count > 0)
        }
    }

    @Test
    fun `global mix and every platform route balance 2 3 and 5 active menu items`() {
        for (itemCount in listOf(2, 3, 5)) {
            val menu = seeds(itemCount)
            val active = menu.map { it.topic }.toSet()
            val mix = QueryMixPolicy.mix(
                menu = menu,
                comfort = 0.5,
                formatMix = 0.5,
                count = 100,
                random = Random(10 + itemCount),
                nowMs = 1_800_000_000_000L,
            )
            val menuQueries = mix.queries.filter { it.reason == QueryMixPolicy.REASON_MENU }
            val globalCounts = menuQueries.groupingBy { it.menuItem }.eachCount()
            assertEquals(active, globalCounts.keys)
            assertBalanced("global n=$itemCount", globalCounts, itemCount)

            val plan = SourceQueryRouter.route(
                queries = mix.queries,
                weights = SourceWeightPolicy.EQUAL,
                available = SourceWeightPolicy.SOURCES.toSet(),
                quotaShares = SourceFetchPlanPolicy.FIXED_QUOTAS.mapValues { it.value.toDouble() },
                random = Random(20 + itemCount),
                menuRotationOffset = itemCount,
                preferDistinctVariants = true,
            )
            for (source in SourceWeightPolicy.SOURCES) {
                val routedMenu = plan.routes[source].orEmpty()
                    .filter { it.reason == QueryMixPolicy.REASON_MENU }
                val counts = routedMenu.groupingBy { it.menuItem }.eachCount()
                assertEquals("$source n=$itemCount counts=$counts", active, counts.keys)
                assertBalanced("$source n=$itemCount", counts, itemCount)
            }
        }
    }

    @Test
    fun `random seeds change item ordering and remainder recipients while staying balanced`() {
        val menu = seeds(3)
        val sequences = LinkedHashSet<List<String>>()
        val remainderLosers = HashSet<String>()
        for (seed in 1..24) {
            val mix = QueryMixPolicy.mix(
                menu = menu,
                comfort = 0.08, // target menu 8 over 3 items -> 3,3,2 remainder
                formatMix = 0.5,
                count = 100,
                random = Random(seed),
                nowMs = 1_800_000_000_000L,
            )
            val menuQueries = mix.queries.filter { it.reason == QueryMixPolicy.REASON_MENU }
            val counts = menuQueries.groupingBy { it.menuItem }.eachCount()
            assertEquals(8, menuQueries.size)
            assertBalanced("seed=$seed", counts, 3)
            sequences += menuQueries.map { it.menuItem }
            remainderLosers += counts.filterValues { it == 2 }.keys
        }
        assertTrue("menu item sequence never changed across seeds", sequences.size > 1)
        assertEquals(setOf("Minecraft", "Kotlin", "Coffee"), remainderLosers)
    }

    @Test
    fun `router ordering changes across consecutive cycles with balance preserved`() {
        val mix = QueryMixPolicy.mix(
            menu = seeds(3),
            comfort = 0.5,
            formatMix = 0.5,
            count = 100,
            random = Random(7),
            nowMs = 1_800_000_000_000L,
        )
        val orders = HashSet<List<String>>()
        for (cycle in 0 until 12) {
            val plan = SourceQueryRouter.route(
                queries = mix.queries,
                weights = SourceWeightPolicy.EQUAL,
                available = SourceWeightPolicy.SOURCES.toSet(),
                quotaShares = SourceFetchPlanPolicy.FIXED_QUOTAS.mapValues { it.value.toDouble() },
                random = Random(100 + cycle),
                menuRotationOffset = cycle,
                preferDistinctVariants = true,
            )
            val routed = plan.routes.getValue("YOUTUBE")
                .filter { it.reason == QueryMixPolicy.REASON_MENU }
            val counts = routed.groupingBy { it.menuItem }.eachCount()
            assertEquals(3, counts.size)
            assertBalanced("cycle=$cycle", counts, 3)
            orders += routed.map { it.menuItem }
        }
        assertTrue("router order stuck", orders.size > 1)
    }

    @Test
    fun `menu proper nouns with q not followed by u survive platform planning`() {
        val menu = listOf(
            QueryMixPolicy.MenuSeed("FiFqo", 0.5),
            QueryMixPolicy.MenuSeed("Slovakia", 0.5),
            QueryMixPolicy.MenuSeed("Coffee", 0.5),
        )
        val mix = QueryMixPolicy.mix(
            menu = menu,
            comfort = 1.0,
            formatMix = 0.5,
            count = 100,
            random = Random(5),
            nowMs = 1_800_000_000_000L,
            relaxCooldowns = true,
        )
        val routes = SourceQueryRouter.route(
            queries = mix.queries,
            weights = SourceWeightPolicy.EQUAL,
            available = SourceWeightPolicy.SOURCES.toSet(),
            quotaShares = SourceFetchPlanPolicy.FIXED_QUOTAS.mapValues { it.value.toDouble() },
            random = Random(6),
            preferDistinctVariants = true,
        ).routes
        val plan = SourceFetchPlanPolicy.plan(
            source = "YOUTUBE",
            quota = 10,
            queries = routes.getValue("YOUTUBE"),
            random = Random(7),
            targetQuota = 10,
            shortfallExpansion = true,
            menuTopics = menu.map {
                RedditDiscoveryPolicy.MenuTopic(
                    query = it.topic,
                    menuItem = it.topic,
                    category = it.category,
                    weight = it.weight,
                    searchInSubreddits = false,
                )
            },
        )
        assertTrue(
            "FiFqo menu queries were screened out: ${plan.queries.map { it.text }}",
            plan.queries.any { it.menuItem == "FiFqo" && it.text.contains("FiFqo", ignoreCase = true) },
        )
    }

    @Test
    fun `staging balances per menu item and healthy items backfill shortfall`() {
        val alpha = (1..12).map {
            feedItem("YOUTUBE", "Alpha topic", "https://example.com/alpha/$it")
        }
        val betaSix = (1..6).map {
            feedItem("YOUTUBE", "Beta topic", "https://example.com/beta/$it")
        }
        val balanced = DiscoveryStagingPolicy.stageBalancedByMenuItem(
            source = "YOUTUBE",
            items = alpha + betaSix,
            remainingSlots = 10,
            menuItems = listOf("Alpha", "Beta"),
            menuItemOf = { if (it.discoveryQuery.startsWith("Alpha")) "Alpha" else "Beta" },
            random = Random(1),
        )
        assertEquals(10, balanced.size)
        assertEquals(10, balanced.map { it.pageUrl }.distinct().size)
        assertEquals(
            mapOf("Alpha" to 5, "Beta" to 5),
            balanced.groupingBy {
                if (it.discoveryQuery.startsWith("Alpha")) "Alpha" else "Beta"
            }.eachCount(),
        )

        val betaTwo = betaSix.take(2)
        val backfilled = DiscoveryStagingPolicy.stageBalancedByMenuItem(
            source = "YOUTUBE",
            items = alpha + betaTwo,
            remainingSlots = 10,
            menuItems = listOf("Alpha", "Beta"),
            menuItemOf = { if (it.discoveryQuery.startsWith("Alpha")) "Alpha" else "Beta" },
            random = Random(2),
        )
        assertEquals(10, backfilled.size)
        assertEquals(10, backfilled.map { it.pageUrl }.distinct().size)
        assertEquals(
            mapOf("Alpha" to 8, "Beta" to 2),
            backfilled.groupingBy {
                if (it.discoveryQuery.startsWith("Alpha")) "Alpha" else "Beta"
            }.eachCount(),
        )
    }

    @Test
    fun `mixed three item menu balances full YouTube pool before quota truncation`() {
        val menu = listOf("nature", "Minecraft", "cooking")
        fun itemFor(topic: String, index: Int) = feedItem(
            "YOUTUBE",
            topic,
            "https://example.com/$topic/$index",
        ).copy(title = "$topic video $index", creator = "creator")
        // Early raw slice is Minecraft-heavy after filtering/exclusion, while
        // later candidates still contain the remaining nature/cooking pool.
        val early = (1..7).map { itemFor("Minecraft", it) } +
            (1..2).map { itemFor("nature", it) } +
            (1..1).map { itemFor("cooking", it) }
        val later = (8..10).map { itemFor("Minecraft", it) } +
            (3..10).map { itemFor("nature", it) } +
            (2..10).map { itemFor("cooking", it) }
        val raw = early + later

        val oldPool = SeenUrlGate.selectForStaging(raw, emptySet(), emptyMap(), remaining = 10)
        val oldStaged = DiscoveryStagingPolicy.stageBalancedByMenuItem(
            source = "YOUTUBE",
            items = oldPool,
            remainingSlots = 10,
            menuItems = menu,
            menuItemOf = { it.discoveryQuery },
            random = Random(7),
        )
        assertEquals(
            mapOf("Minecraft" to 7, "nature" to 2, "cooking" to 1),
            oldStaged.groupingBy { it.discoveryQuery }.eachCount(),
        )

        val staged = DiscoveryStagingPolicy.stageBalancedSelection(
            source = "YOUTUBE",
            items = raw,
            remainingSlots = 10,
            menuItems = menu,
            menuItemOf = { it.discoveryQuery },
            hardBlocked = emptySet(),
            staleEligible = emptyMap(),
            random = Random(7),
        )
        assertEquals(10, staged.size)
        assertEquals(10, staged.map { it.pageUrl }.distinct().size)
        val counts = staged.groupingBy { it.discoveryQuery }.eachCount()
        assertEquals(setOf("nature", "Minecraft", "cooking"), counts.keys)
        assertBalanced("mixed youtube", counts, 3)
    }

    @Test
    fun `mixed three item menu deficit backfills after each item fair share`() {
        val menu = listOf("nature", "Minecraft", "cooking")
        val raw = (1..10).map { feedItem("YOUTUBE", "Minecraft", "https://example.com/m/$it") } +
            listOf(feedItem("YOUTUBE", "nature", "https://example.com/n/1")) +
            listOf(feedItem("YOUTUBE", "cooking", "https://example.com/c/1"))
        val staged = DiscoveryStagingPolicy.stageBalancedSelection(
            source = "YOUTUBE",
            items = raw,
            remainingSlots = 10,
            menuItems = menu,
            menuItemOf = { it.discoveryQuery },
            hardBlocked = emptySet(),
            staleEligible = emptyMap(),
            random = Random(11),
        )
        assertEquals(
            mapOf("Minecraft" to 8, "nature" to 1, "cooking" to 1),
            staged.groupingBy { it.discoveryQuery }.eachCount(),
        )
    }

    @Test
    fun `narrow one item menu and repeated mixed runs stay balanced`() {
        val single = (1..10).map {
            feedItem("YOUTUBE", "Minecraft", "https://example.com/single/$it")
        }
        val narrow = DiscoveryStagingPolicy.stageBalancedSelection(
            source = "YOUTUBE",
            items = single,
            remainingSlots = 10,
            menuItems = listOf("Minecraft"),
            menuItemOf = { it.discoveryQuery },
            hardBlocked = emptySet(),
            staleEligible = emptyMap(),
            random = Random(3),
        )
        assertEquals(10, narrow.size)
        assertTrue(narrow.all { it.discoveryQuery == "Minecraft" })

        val menu = listOf("nature", "Minecraft", "cooking")
        for (seed in 1..12) {
            val raw = menu.flatMap { topic ->
                (1..10).map { feedItem("YOUTUBE", topic, "https://example.com/$topic/$seed/$it") }
            }.shuffled(Random(seed))
            val staged = DiscoveryStagingPolicy.stageBalancedSelection(
                source = "YOUTUBE",
                items = raw,
                remainingSlots = 10,
                menuItems = menu,
                menuItemOf = { it.discoveryQuery },
                hardBlocked = emptySet(),
                staleEligible = emptyMap(),
                random = Random(100 + seed),
            )
            val counts = staged.groupingBy { it.discoveryQuery }.eachCount()
            assertEquals(10, staged.size)
            assertEquals(setOf("nature", "Minecraft", "cooking"), counts.keys)
            assertBalanced("repeat seed=$seed", counts, 3)
        }
    }

    @Test
    fun `stale fallback fills only remaining deficit oldest first stays balanced`() {
        val now = 10_000_000L
        val stale = mapOf(
            "https://example.com/stale-old" to now - 30 * 60_000L,
            "https://example.com/stale-new" to now - 20 * 60_000L,
        )
        val items = listOf(
            feedItem("YOUTUBE", "nature", "https://example.com/fresh-nature"),
        ) + listOf(
            feedItem("YOUTUBE", "Minecraft", "https://example.com/stale-new"),
            feedItem("YOUTUBE", "Minecraft", "https://example.com/stale-old"),
        )
        val freshEnough = DiscoveryStagingPolicy.stageBalancedSelection(
            source = "YOUTUBE",
            items = items,
            remainingSlots = 1,
            menuItems = listOf("nature", "Minecraft"),
            menuItemOf = { it.discoveryQuery },
            hardBlocked = emptySet(),
            staleEligible = stale,
            random = Random(5),
        )
        assertEquals(listOf("https://example.com/fresh-nature"), freshEnough.map { it.pageUrl })

        val withStale = DiscoveryStagingPolicy.stageBalancedSelection(
            source = "YOUTUBE",
            items = items,
            remainingSlots = 3,
            menuItems = listOf("nature", "Minecraft"),
            menuItemOf = { it.discoveryQuery },
            hardBlocked = emptySet(),
            staleEligible = stale,
            random = Random(5),
        )
        assertEquals(3, withStale.size)
        assertEquals(
            listOf(
                "https://example.com/fresh-nature",
                "https://example.com/stale-old",
                "https://example.com/stale-new",
            ),
            withStale.map { it.pageUrl },
        )
    }

    @Test
    fun `single item menu still fills full 50 pool with unique urls`() = runBlocking {
        val allOn = SourceWeightPolicy.sanitize(emptyMap())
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
                    menuTopics = listOf(
                        RedditDiscoveryPolicy.MenuTopic(
                            query = "Fortnite",
                            menuItem = "Fortnite",
                            category = "Gaming",
                            weight = 1.0,
                            searchInSubreddits = false,
                        ),
                    ),
                )
                val raw = plan.queries.flatMapIndexed { queryIndex, query ->
                    (0 until 4).map { offset ->
                        feedItem(
                            source,
                            query.text,
                            "https://example.com/${source.lowercase()}/$queryIndex/$offset",
                        )
                    }
                }
                val staged = DiscoveryStagingPolicy.stageBalancedByMenuItem(
                    source = source,
                    items = raw,
                    remainingSlots = quota,
                    menuItems = listOf("Fortnite"),
                    menuItemOf = { item ->
                        if (item.discoveryQuery.contains("Fortnite", ignoreCase = true)) "Fortnite" else ""
                    },
                    random = Random(14),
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
        assertTrue("single item fill incomplete: ${commit.deficits}", commit.complete)
        assertEquals(50, commit.items.size)
        assertEquals(50, commit.items.map { it.pageUrl }.distinct().size)
    }
}
