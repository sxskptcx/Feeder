package com.example.feeder.discovery

import com.example.feeder.graph.GraphQueryCandidate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class Phase64QueryDedupeTest {

    private data class SimRun(
        val run: Int,
        val mix: QueryMixPolicy.Mix,
        val routes: Map<String, List<QueryMixPolicy.Query>>,
    )

    private fun simulate(
        topics: List<String>,
        runs: Int = 3,
        includeGraphCandidates: List<String> = emptyList(),
    ): Pair<List<SimRun>, List<QueryHistoryEntry>> {
        val baseNow = 1_800_000_000_000L
        var history: List<QueryHistoryEntry> = emptyList()
        val out = ArrayList<SimRun>(runs)
        for (run in 1..runs) {
            val now = baseNow + (run - 1) * 60_000L
            val graphPool = if (includeGraphCandidates.isEmpty()) {
                null
            } else {
                GraphQueryPool(
                    candidates = includeGraphCandidates.mapIndexed { index, text ->
                        GraphQueryCandidate(
                            query = text,
                            seedEntityId = index + 1L,
                            targetEntityId = 100L + index,
                            matchedTopic = topics.firstOrNull().orEmpty(),
                            hopDepth = 0,
                            viaPredicate = "",
                            kind = "game",
                            domain = "Gaming",
                            popularityScore = 0.5,
                            releaseYear = 2020,
                            source = "test",
                            templateId = "phase64",
                        )
                    },
                )
            }
            val mix = QueryMixPolicy.mix(
                menu = topics.map {
                    QueryMixPolicy.MenuSeed(topic = it, weight = 1.0)
                },
                comfort = 0.5,
                formatMix = 0.5,
                allowedLanguages = emptyList(),
                popularityMix = 0.5,
                count = 100,
                random = Random(6400 + run),
                recentEntries = history,
                nowMs = now,
                graphPool = graphPool,
            )
            val routes = SourceQueryRouter.route(
                queries = mix.queries,
                weights = SourceWeightPolicy.BALANCED,
                available = SourceWeightPolicy.SOURCES.toSet(),
                allowedLanguages = emptyList(),
                random = Random(6500 + run),
                menuRotationOffset = run - 1,
                preferDistinctVariants = true,
            ).routes
            // Mirrors DiscoveryWorker.loadSnapshot rich recording of routed
            // menu/fallback queries only.
            history = QueryHistoryCodec.merge(
                history,
                QueryHistoryCodec.dispatchedMenuFallbackEntries(routes, now),
            )
            out += SimRun(run, mix, routes)
        }
        return out to history
    }

    private fun menuSlots(run: SimRun): List<Pair<String, QueryMixPolicy.Query>> =
        run.routes.entries.flatMap { (source, list) ->
            list.filter { it.reason == QueryMixPolicy.REASON_MENU }
                .map { source to it }
        }

    @Test
    fun `routed menu and fallback queries are recorded rich while unrouted graph candidates are not`() {
        val (runs, history) = simulate(
            topics = listOf("Fortnite"),
            runs = 1,
            includeGraphCandidates = listOf("unrouted nebula candidate", "unrouted harbor candidate"),
        )
        val run = runs.single()
        val routedMenuTexts = menuSlots(run).map { QueryHistoryCodec.normalizedKey(it.second.text) }.toSet()
        assertTrue(routedMenuTexts.isNotEmpty())
        for (key in routedMenuTexts) {
            val entry = history.lastOrNull { QueryHistoryCodec.normalizedKey(it.query) == key }
            assertNotNull("missing routed menu history for $key", entry)
            assertEquals("Fortnite", entry!!.matchedTopic)
            assertEquals(1_800_000_000_000L, entry.lastUsedAtMs)
        }
        val routedFallback = run.routes.values.flatten()
            .filter { it.reason == QueryMixPolicy.REASON_FALLBACK }
            .map { QueryHistoryCodec.normalizedKey(it.text) }
            .toSet()
        assertTrue(routedFallback.isNotEmpty())
        for (key in routedFallback) {
            val entry = history.lastOrNull { QueryHistoryCodec.normalizedKey(it.query) == key }
            assertNotNull("missing routed fallback history for $key", entry)
            assertEquals("", entry!!.matchedTopic)
            assertTrue(entry.lastUsedAtMs > 0L)
        }
        // Neither unrouted graph candidate can enter the rich history.
        assertTrue(history.none { it.query.contains("unrouted", ignoreCase = true) })
        // If a graph candidate is unrouted, only routed slices are recorded.
        val routedKeys = run.routes.values.flatten()
            .mapTo(HashSet()) { QueryHistoryCodec.normalizedKey(it.text) }
        assertTrue(
            run.routes.values.flatten().none { query ->
                query.provenance.source == QueryMixPolicy.QueryProvenance.GRAPH &&
                    QueryHistoryCodec.normalizedKey(query.text) !in routedKeys
            },
        )
    }

    @Test
    fun `single item menu rotates combos and bare platform across three consecutive refeeds`() {
        val (runs, history) = simulate(listOf("Fortnite"), runs = 3)
        val comboRuns = runs.map { run ->
            menuSlots(run)
                .filter { !it.second.text.equals("Fortnite", ignoreCase = true) }
                .map { QueryHistoryCodec.normalizedKey(it.second.text) }
                .toSet()
        }
        for (run in runs) {
            assertEquals(0, run.mix.menuStats.fallbackRepeats)
            assertTrue(run.mix.menuStats.selectedCombos > 0)
        }
        for (i in comboRuns.indices) {
            for (j in i + 1 until comboRuns.size) {
                assertTrue(
                    "combo overlap runs ${i + 1}/${j + 1}: ${comboRuns[i] intersect comboRuns[j]}",
                    (comboRuns[i] intersect comboRuns[j]).isEmpty(),
                )
            }
        }
        val barePlatformByRun = runs.map { run ->
            val bare = menuSlots(run).filter { it.second.text.equals("Fortnite", ignoreCase = true) }
            assertEquals(1, bare.size)
            bare.single().first
        }
        assertEquals(3, barePlatformByRun.toSet().size)
        // No cross-run same-platform menu repeat at all.
        val perPlatform = runs.flatMap { run ->
            menuSlots(run).map { (source, q) -> source to QueryHistoryCodec.normalizedKey(q.text) }
        }
        assertEquals(perPlatform.size, perPlatform.distinct().size)
        assertTrue(history.any { it.query.equals("Fortnite", ignoreCase = true) })
        assertTrue(history.size > 10)

        // Fourth Refeed exhausts the fresh 10-combo pool and logs the unavoidable repeat.
        val (fourth, _) = simulate(listOf("Fortnite"), runs = 4)
        assertTrue(fourth[3].mix.menuStats.fallbackRepeats > 0)
        assertTrue(fourth[3].mix.menuStats.fallbackReason.contains("exhausted_menu_pool"))
    }

    @Test
    fun `three item menu rotates bare platforms and keeps combination cooldown across refeeds`() {
        val topics = listOf("Fortnite", "Minecraft", "Dune")
        val (runs, history) = simulate(topics, runs = 3)
        val comboRuns = runs.map { run ->
            menuSlots(run)
                .filter { (_, q) -> topics.none { q.text.equals(it, ignoreCase = true) } }
                .map { QueryHistoryCodec.normalizedKey(it.second.text) }
                .toSet()
        }
        for (run in runs) {
            assertEquals(0, run.mix.menuStats.fallbackRepeats)
        }
        for (i in comboRuns.indices) {
            for (j in i + 1 until comboRuns.size) {
                assertTrue(
                    "combo overlap runs ${i + 1}/${j + 1}",
                    (comboRuns[i] intersect comboRuns[j]).isEmpty(),
                )
            }
        }
        val bareMappings = runs.map { run ->
            topics.associateWith { topic ->
                val bare = menuSlots(run).filter { it.second.text.equals(topic, ignoreCase = true) }
                assertEquals("$topic bare slots in run ${run.run}", 1, bare.size)
                bare.single().first
            }
        }
        for (mapping in bareMappings) {
            // Distinct platforms within one run: no multi-platform bare duplicates.
            assertEquals(topics.size, mapping.values.toSet().size)
        }
        for (topic in topics) {
            val platforms = bareMappings.map { it.getValue(topic) }
            assertEquals(3, platforms.toSet().size)
        }
        val menuByPlatform = runs.flatMap { run ->
            menuSlots(run).map { (source, q) -> source to QueryHistoryCodec.normalizedKey(q.text) }
        }
        assertEquals(menuByPlatform.size, menuByPlatform.distinct().size)
        assertTrue(history.any { it.matchedTopic == "Dune" })
        assertTrue(history.any { it.matchedTopic == "Minecraft" })
    }

    @Test
    fun `rich 600 entry history is used instead of last 150 legacy strings`() {
        val now = 2_000_000L
        val old = QueryHistoryEntry(
            query = "needle topic",
            lastUsedAtMs = now - 1_000L,
            matchedTopic = "needle",
        )
        val filler = (1..350).map { index ->
            QueryHistoryEntry(
                query = "filler topic $index",
                lastUsedAtMs = now - 500L + index,
            )
        }
        val entries = listOf(old) + filler
        assertEquals(351, entries.size)
        val pool = GraphQueryPool(
            candidates = listOf(
                GraphQueryCandidate(
                    query = "needle topic",
                    seedEntityId = 1L,
                    targetEntityId = 2L,
                    matchedTopic = "needle",
                    hopDepth = 0,
                    viaPredicate = "",
                    kind = "game",
                    domain = "Gaming",
                    popularityScore = 0.5,
                    releaseYear = 2020,
                    source = "test",
                    templateId = "phase64",
                ),
            ),
        )
        val fullHistoryMix = QueryMixPolicy.mix(
            menu = emptyList(),
            comfort = 0.0,
            formatMix = 0.5,
            count = 1,
            random = Random(1),
            recentEntries = entries,
            nowMs = now,
            graphPool = pool,
        )
        assertTrue(fullHistoryMix.queries.none { it.text == "needle topic" })
        // The old 150-string window would have dropped the oldest entry and
        // re-emitted the graph candidate; verify that contrast explicitly.
        val legacy150 = entries.takeLast(150).map { it.query }
        val legacyMix = QueryMixPolicy.mix(
            menu = emptyList(),
            comfort = 0.0,
            formatMix = 0.5,
            count = 1,
            random = Random(1),
            recentQueries = legacy150,
            graphPool = pool,
        )
        assertEquals("needle topic", legacyMix.queries.single().text)
    }

    @Test
    fun `normalized history merge and lookup match case whitespace and basic stems`() {
        val merged = QueryHistoryCodec.merge(
            existing = listOf(
                QueryHistoryEntry("Fortnite edits", lastUsedAtMs = 100L, matchedTopic = "Fortnite"),
                QueryHistoryEntry("other query", lastUsedAtMs = 50L),
            ),
            incoming = listOf(
                QueryHistoryEntry("  FORTNITE   edit ", lastUsedAtMs = 400L, matchedTopic = "Fortnite"),
            ),
        )
        assertEquals(2, merged.size)
        assertEquals("FORTNITE edit", merged.last().query)
        assertEquals(400L, merged.last().lastUsedAtMs)
        assertEquals("Fortnite", merged.last().matchedTopic)
        assertEquals(merged.last(), QueryHistoryCodec.find(merged, "fortnite edits"))
        assertEquals(600, QueryHistoryCodec.MAX_ENTRIES)
    }

    @Test
    fun `expanded fallback pool is cached and audit results are reused`() {
        val first = FallbackQueryPolicy.expandedPool(0.5, 0.5)
        val second = FallbackQueryPolicy.expandedPool(0.5, 0.5)
        assertSame(first, second)
        assertEquals(first, second)
        val audit1 = TopicSuffixPolicy.audit("crystal growing slow motion")
        val audit2 = TopicSuffixPolicy.audit("crystal growing slow motion")
        assertSame(audit1, audit2)
        val started = System.nanoTime()
        repeat(100) {
            FallbackQueryPolicy.expandedPool(0.5, 0.5)
            TopicSuffixPolicy.audit("crystal growing slow motion")
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue("cached calls took ${elapsedMs}ms", elapsedMs < 100L)
    }

    @Test
    fun `cached reddit random query selection is fast and cancellation-aware entry point works`() = runBlocking {
        val warm = RedditDiscoveryPolicy.selectRandomQueries(
            seedQueries = emptyList(),
            count = 3,
            formatMix = 0.5,
            random = Random(5),
        )
        assertEquals(3, warm.size)
        val fallbackCacheBefore = FallbackQueryPolicy.expandedPoolCacheSize()
        val auditedCacheBefore = RedditDiscoveryPolicy.auditedFallbackCacheSize()
        assertTrue(fallbackCacheBefore >= 1)
        assertTrue(auditedCacheBefore >= 1)
        val started = System.nanoTime()
        val again = RedditDiscoveryPolicy.selectRandomQueries(
            seedQueries = emptyList(),
            count = 3,
            formatMix = 0.5,
            random = Random(6),
        )
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertEquals(3, again.size)
        assertTrue("cached selectRandomQueries took ${elapsedMs}ms", elapsedMs < 100L)
        assertEquals(fallbackCacheBefore, FallbackQueryPolicy.expandedPoolCacheSize())
        assertEquals(auditedCacheBefore, RedditDiscoveryPolicy.auditedFallbackCacheSize())
    }

    @Test
    fun `round two is skipped when remaining fill budget is below minimal fetch threshold`() = runBlocking {
        var now = 1_000L
        val calls = ArrayList<Int>()
        val result = DiscoveryFillPolicy.fill(
            weights = SourceWeightPolicy.EQUAL,
            currentCounts = emptyMap(),
            overallDeadlineMs = 5_000L,
            perSourceDeadlineMs = 5_000L,
            maxRounds = 3,
            minRoundBudgetMs = 3_000L,
            nowMs = { now },
            fetch = { source, quota, round ->
                calls += round
                if (round == 1) {
                    // Round 1 consumes most of the overall budget leaving < 3 s.
                    now = 4_000L
                    FetchResult(
                        source = source,
                        items = emptyList(),
                        requested = quota,
                        error = "empty",
                    )
                } else {
                    FetchResult(
                        source = source,
                        items = (1..quota).map { index ->
                            com.example.feeder.storage.FeedItem(
                                id = 0L,
                                pageUrl = "https://example.com/${source.lowercase()}/$index",
                                source = source,
                                title = "video $index",
                                creator = "creator",
                                durationSec = 10,
                            )
                        },
                        requested = quota,
                    )
                }
            },
        )
        assertEquals(setOf(1), calls.toSet())
        assertEquals(1, result.rounds)
        assertFalse(result.complete)
    }
}
