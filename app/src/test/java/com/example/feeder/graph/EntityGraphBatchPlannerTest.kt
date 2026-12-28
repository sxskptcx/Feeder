package com.example.feeder.graph

import com.example.feeder.discovery.QueryHistoryEntry
import com.example.feeder.discovery.QueryMixPolicy
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EntityGraphBatchPlannerTest {

    private val sources = listOf("steam", "wikidata", "tvmaze", "musicbrainz", "open_library")

    private fun open(): Pair<EntityGraphCore, JdbcSqlDriver> {
        val driver = JdbcSqlDriver.inMemory()
        val core = EntityGraphCore(driver)
        core.initialize()
        return core to driver
    }

    private fun EntityGraphCore.addEntity(
        name: String,
        kind: String,
        index: Int = 0,
        popularity: Double = when (index % 3) {
            0 -> 0.12
            1 -> 0.36
            else -> 0.72
        },
        releaseYear: Int? = when (index % 4) {
            0 -> 2010
            1 -> 2020
            2 -> 2025
            else -> null
        },
        source: String = sources[index % sources.size],
        categories: List<String> = emptyList(),
    ): Long = upsertEntity(
        EntityRecord(
            source = source,
            sourceId = "id:$kind:$name:$index",
            name = name,
            kind = kind,
            categories = categories,
            popularity = popularity,
            releaseYear = releaseYear,
        ),
    )

    private fun fakeWord(index: Int): String {
        val first = listOf(
            "Ka", "Lo", "Mi", "Ta", "Ve", "Ro", "Ni", "Sa", "Du", "Fe", "Bi", "Go", "Ha", "Ju", "Pe", "Da",
        )
        val second = listOf("ra", "mi", "lo", "ta", "ne", "vi", "ro", "sa", "du", "fe", "ka", "po")
        val third = listOf("na", "ri", "ta", "mo", "se", "li", "ka", "do", "va", "ne", "ri", "su")
        val a = first[index % first.size]
        val b = second[(index / first.size) % second.size]
        val c = third[(index / (first.size * second.size)) % third.size]
        return a + b + c
    }

    private fun assertAllValid(candidates: List<GraphQueryCandidate>) {
        for (candidate in candidates) {
            assertTrue(candidate.query, QueryMixPolicy.isPlausibleQuery(candidate.query))
            assertTrue(candidate.query, QueryMixPolicy.isKeywordQuery(candidate.query))
            val words = candidate.query.split(' ').filter { it.isNotBlank() }
            assertTrue("${candidate.query} words=${words.size}", words.size in 2..4)
            assertFalse(candidate.query, EntityQueryGuards.isUrlOrDomain(candidate.query))
            assertFalse(candidate.query, EntityQueryGuards.looksLikeBareYearOrCode(candidate.query))
            assertFalse(candidate.query, candidate.source in EntityQueryGuards.RAW_HEADLINE_SOURCES)
            assertFalse(
                candidate.query,
                candidate.viaPredicate in EntityQueryGuards.EXCLUDED_HUB_PREDICATES,
            )
            assertTrue(candidate.query, candidate.popularityScore in 0.0..1.0)
            assertTrue(candidate.query, candidate.samplingPath.isNotBlank())
        }
    }

    @Test
    fun `empty menu batch spans core domains including smaller anime science sports and games`() {
        val (core, driver) = open()
        driver.use {
            val kinds = listOf(
                EntityKinds.GAME,
                EntityKinds.MUSIC_ARTIST,
                EntityKinds.TV_SHOW,
                EntityKinds.ANIME,
                EntityKinds.BOOK,
                EntityKinds.TEAM,
                EntityKinds.SCIENCE,
                EntityKinds.TECH,
                EntityKinds.HISTORY,
            )
            var seq = 0
            for (kind in kinds) {
                repeat(12) { index ->
                    core.addEntity(
                        name = "${fakeWord(seq)} ${fakeWord(seq + 500)}",
                        kind = kind,
                        index = seq,
                        categories = listOf(kind),
                    )
                    seq++
                }
            }
            val planner = EntityGraphBatchPlanner(core, Random(11))
            val result = planner.plan(
                profile = GraphSamplingProfile(popularityMix = 0.5, noveltyMix = 0.5, referenceYear = 2026),
                targetCount = 45,
                nowMs = 10_000L,
                random = Random(21),
            )
            assertEquals(45, result.candidates.size)
            assertEquals(45, result.candidates.map { it.query.lowercase() }.distinct().size)
            assertAllValid(result.candidates)
            val counts = result.stats.countsByDomain
            for (domain in GraphDiversityDomains.CORE_EMPTY_MENU_DOMAINS) {
                assertTrue("missing core domain $domain in $counts", (counts[domain] ?: 0) > 0)
            }
            assertTrue("anime=${counts["Anime"]}", (counts["Anime"] ?: 0) > 0)
            assertTrue("science=${counts["Science"]}", (counts["Science"] ?: 0) > 0)
            assertTrue("sports=${counts["Sports"]}", (counts["Sports"] ?: 0) > 0)
            assertTrue("games=${counts["Games"]}", (counts["Games"] ?: 0) > 0)
            val maxShare = counts.values.maxOrNull()!!.toDouble() / result.candidates.size
            assertTrue("max domain share=$maxShare counts=$counts", maxShare <= 0.25)
            assertTrue(result.stats.poolSize > 45)
        }
    }

    @Test
    fun `single topic menu relaxes softly and still hits requested count`() {
        val (core, driver) = open()
        driver.use {
            core.addEntity("Nebula Quest", EntityKinds.GAME, index = 0, categories = listOf("Gaming"))
            for (i in 1..110) {
                core.addEntity(
                    name = "${fakeWord(i)} ${fakeWord(i + 700)}",
                    kind = EntityKinds.GAME,
                    index = i,
                    categories = listOf("Gaming"),
                )
            }
            val planner = EntityGraphBatchPlanner(core, Random(13))
            val result = planner.plan(
                profile = GraphSamplingProfile(popularityMix = 0.5, noveltyMix = 0.5, referenceYear = 2026),
                targetCount = 50,
                topics = listOf(EntityGraphQueryBuilder.QueryTopicSeed("Nebula Quest", "Gaming")),
                nowMs = 20_000L,
                random = Random(31),
            )
            assertEquals(50, result.candidates.size)
            assertEquals(50, result.candidates.map { it.query.lowercase() }.distinct().size)
            assertAllValid(result.candidates)
            assertTrue(
                "expected soft relaxation, got ${result.stats.relaxationStepsUsed}",
                result.stats.relaxationStepsUsed.isNotEmpty(),
            )
            val topicCount = result.candidates.count { it.matchedTopic.equals("Nebula Quest", ignoreCase = true) }
            assertTrue("topic count=$topicCount (strict topic cap would starve at 15)", topicCount > 15)
        }
    }

    @Test
    fun `in-batch dedupe rejects exact and near duplicate variations`() {
        val (core, driver) = open()
        driver.use {
            core.addEntity("Inmost", EntityKinds.GAME, index = 0, categories = listOf("Gaming"))
            core.addEntity("Nebula Quest", EntityKinds.GAME, index = 1, categories = listOf("Gaming"))
            for (i in 2..120) {
                core.addEntity(
                    name = "${fakeWord(i)} ${fakeWord(i + 800)}",
                    kind = EntityKinds.GAME,
                    index = i,
                    categories = listOf("Gaming"),
                )
            }
            val planner = EntityGraphBatchPlanner(core, Random(17))
            val result = planner.plan(
                profile = GraphSamplingProfile(popularityMix = 0.5, noveltyMix = 0.5, referenceYear = 2026),
                targetCount = 40,
                topics = listOf(
                    EntityGraphQueryBuilder.QueryTopicSeed("Inmost", "Gaming"),
                    EntityGraphQueryBuilder.QueryTopicSeed("Nebula Quest", "Gaming"),
                ),
                nowMs = 30_000L,
                random = Random(41),
            )
            assertEquals(40, result.candidates.size)
            val normalized = result.candidates.map { QueryTextKey.of(it.query).normalized }
            assertEquals(normalized.size, normalized.toSet().size)
            for (i in result.candidates.indices) {
                for (j in i + 1 until result.candidates.size) {
                    val a = result.candidates[i]
                    val b = result.candidates[j]
                    val sameEntity = a.targetEntityId != 0L && a.targetEntityId == b.targetEntityId
                    assertFalse(
                        "near duplicate '${a.query}' / '${b.query}'",
                        GraphQueryDedupePolicy.isNearDuplicate(
                            QueryTextKey.of(a.query),
                            QueryTextKey.of(b.query),
                            sameEntity,
                        ),
                    )
                }
            }
            assertTrue(result.stats.skippedDedupe > 0)
            assertAllValid(result.candidates)
        }
    }

    @Test
    fun `head token and hub caps prevent single topic or mega hub floods`() {
        // Head-token flood cap: 20 "minecraft ..." entities must not dominate a broad batch.
        val (headCore, headDriver) = open()
        headDriver.use {
            repeat(20) { i ->
                headCore.addEntity("Minecraft Wonder $i", EntityKinds.GAME, index = i, categories = listOf("Gaming"))
            }
            for (i in 20..70) {
                headCore.addEntity(
                    name = "${fakeWord(i)} ${fakeWord(i + 900)}",
                    kind = EntityKinds.GAME,
                    index = i,
                    categories = listOf("Gaming"),
                )
            }
            val planner = EntityGraphBatchPlanner(
                core = headCore,
                random = Random(19),
                config = EntityGraphPlannerConfig(
                    strictMaxDomainShare = 1.0,
                    relaxedMaxDomainShare = 1.0,
                    maxPerSourceFraction = 1.0,
                ),
            )
            val result = planner.plan(
                profile = GraphSamplingProfile(popularityMix = 0.5, noveltyMix = 0.5, referenceYear = 2026),
                targetCount = 30,
                nowMs = 40_000L,
                random = Random(51),
            )
            assertEquals(30, result.candidates.size)
            val minecraftHead = result.candidates.count { QueryTextKey.of(it.query).headToken == "minecraft" }
            assertTrue("minecraft head flood=$minecraftHead", minecraftHead <= 3)
            assertTrue(minecraftHead > 0)
            assertAllValid(result.candidates)
        }

        // Hub cap: one AMC network hub must not monopolize a seeded TV batch.
        val (hubCore, hubDriver) = open()
        hubDriver.use {
            val seedId = hubCore.addEntity("Center Show", EntityKinds.TV_SHOW, index = 0, categories = listOf("Film & TV"))
            val hubId = hubCore.addEntity(
                "AMC",
                EntityKinds.CREATOR,
                index = 1,
                source = "tvmaze",
                categories = listOf("Film & TV"),
            )
            hubCore.insertRelation(seedId, "network", hubId, 0.9)
            for (i in 1..20) {
                val sibling = hubCore.addEntity(
                    "Sibling Show $i",
                    EntityKinds.TV_SHOW,
                    index = i + 1,
                    categories = listOf("Film & TV"),
                )
                hubCore.insertRelation(sibling, "network", hubId, 0.9)
            }
            for (i in 0..60) {
                hubCore.addEntity(
                    name = "${fakeWord(i + 50)} ${fakeWord(i + 950)}",
                    kind = EntityKinds.TV_SHOW,
                    index = i + 30,
                    categories = listOf("Film & TV"),
                )
            }
            val planner = EntityGraphBatchPlanner(
                core = hubCore,
                random = Random(23),
                config = EntityGraphPlannerConfig(
                    maxPerHubFraction = 0.10,
                    maxPerMatchedTopicFraction = 1.0,
                    maxPerSeedEntityFraction = 1.0,
                    strictMaxDomainShare = 1.0,
                    relaxedMaxDomainShare = 1.0,
                    maxPerSourceFraction = 1.0,
                    seededExplorationShare = 0.0,
                ),
            )
            val result = planner.plan(
                profile = GraphSamplingProfile(popularityMix = 0.5, noveltyMix = 0.5, referenceYear = 2026),
                targetCount = 30,
                topics = listOf(EntityGraphQueryBuilder.QueryTopicSeed("Center Show", "Film & TV")),
                nowMs = 50_000L,
                random = Random(61),
            )
            assertEquals(30, result.candidates.size)
            val amcQueries = result.candidates.count { it.hubEntityId == hubId || it.hubName.equals("AMC", true) }
            assertTrue("AMC hub flood=$amcQueries", amcQueries <= 3)
            assertTrue("expected some AMC hub provenance", amcQueries > 0)
            assertAllValid(result.candidates)
        }
    }

    @Test
    fun `consecutive batches shift from seed toward hop and fallback while staying unique`() {
        val (core, driver) = open()
        driver.use {
            val seedId = core.addEntity("Nebula Quest", EntityKinds.GAME, index = 0, categories = listOf("Gaming"))
            val hubId = core.addEntity(
                "Star Forge",
                EntityKinds.CREATOR,
                index = 1,
                source = "wikidata",
                categories = listOf("Gaming"),
            )
            core.insertRelation(seedId, "developer", hubId, 0.9)
            for (i in 1..14) {
                val sibling = core.addEntity(
                    "Sibling Tale $i",
                    EntityKinds.GAME,
                    index = i + 1,
                    categories = listOf("Gaming"),
                )
                core.insertRelation(sibling, "developer", hubId, 0.9)
            }
            for (i in 20..170) {
                core.addEntity(
                    name = "${fakeWord(i)} ${fakeWord(i + 700)}",
                    kind = EntityKinds.GAME,
                    index = i,
                    categories = listOf("Gaming"),
                )
            }
            val config = EntityGraphPlannerConfig(
                maxPerMatchedTopicFraction = 0.5,
                maxPerSeedEntityFraction = 0.5,
                strictMaxDomainShare = 1.0,
                relaxedMaxDomainShare = 1.0,
                maxPerSourceFraction = 1.0,
                seededExplorationShare = 0.30,
            )
            val planner = EntityGraphBatchPlanner(core, Random(29), config = config)
            val nowMs = 100_000L
            val batches = ArrayList<EntityGraphPlanResult>()
            for (batch in 0 until 3) {
                val result = planner.plan(
                    profile = GraphSamplingProfile(popularityMix = 0.5, noveltyMix = 0.5, referenceYear = 2026),
                    targetCount = 20,
                    topics = listOf(EntityGraphQueryBuilder.QueryTopicSeed("Nebula Quest", "Gaming")),
                    nowMs = nowMs,
                    random = Random(111 + batch),
                )
                assertEquals(20, result.candidates.size)
                assertAllValid(result.candidates)
                batches += result
                planner.recordEmitted(result.candidates, nowMs)
            }
            val seedCounts = batches.map { it.stats.countsBySamplingPath[EntitySamplingPath.SEED] ?: 0 }
            val explorationCounts = batches.map { batch ->
                20 - (batch.stats.countsBySamplingPath[EntitySamplingPath.SEED] ?: 0)
            }
            assertTrue("expected seed hop in batch 1, paths=${batches[0].stats.countsBySamplingPath}", seedCounts[0] > 0)
            assertTrue("seed counts must drop under cooldown: $seedCounts", seedCounts[2] < seedCounts[0])
            assertTrue(
                "exploration share should stay non-decreasing: $explorationCounts",
                explorationCounts[2] >= explorationCounts[0],
            )
            assertTrue(
                "expected hop/fallback paths across batches: ${batches.map { it.stats.countsBySamplingPath }}",
                batches.sumOf {
                    (it.stats.countsBySamplingPath[EntitySamplingPath.HOP1] ?: 0) +
                        (it.stats.countsBySamplingPath[EntitySamplingPath.HOP2] ?: 0) +
                        (it.stats.countsBySamplingPath[EntitySamplingPath.BUCKET_FALLBACK] ?: 0)
                } > 0,
            )
            val allQueries = batches.flatMap { it.candidates }.map { it.query.lowercase() }
            assertEquals(60, allQueries.size)
            assertEquals(60, allQueries.toSet().size)
            val allTargets = batches.flatMap { it.candidates }.map { it.targetEntityId }
            assertEquals(allTargets.size, allTargets.toSet().size)
            assertTrue(planner.historySnapshot().size == 60)
        }
    }

    @Test
    fun `recordEmitted commits rich history metadata through the persistence callback`() {
        val (core, driver) = open()
        driver.use {
            var seq = 0
            for (kind in listOf(EntityKinds.GAME, EntityKinds.BOOK, EntityKinds.ANIME)) {
                repeat(10) {
                    core.addEntity(
                        name = "${fakeWord(seq)} ${fakeWord(seq + 400)}",
                        kind = kind,
                        index = seq,
                        categories = listOf(kind),
                    )
                    seq++
                }
            }
            var persisted: List<com.example.feeder.discovery.QueryHistoryEntry> = emptyList()
            val planner = EntityGraphBatchPlanner(
                core = core,
                random = Random(41),
                historyPersister = { persisted = it },
            )
            val nowMs = 500_000L
            val result = planner.plan(
                profile = GraphSamplingProfile(popularityMix = 0.5, noveltyMix = 0.5, referenceYear = 2026),
                targetCount = 12,
                nowMs = nowMs,
                random = Random(77),
            )
            assertEquals(12, result.candidates.size)
            assertTrue(persisted.isEmpty())
            planner.recordEmitted(result.candidates, nowMs)
            assertEquals(12, persisted.size)
            assertEquals(planner.historySnapshot(), persisted)
            assertTrue(persisted.all { it.lastUsedAtMs == nowMs })
            assertTrue(persisted.all { it.targetEntityId != 0L && it.query.isNotBlank() })
            assertEquals(result.candidates.map { it.query }, persisted.map { it.query })
        }
    }

    @Test
    fun `deterministic random nowMs and history snapshot reproduce identical batch and stats`() {
        val (core, driver) = open()
        driver.use {
            var seq = 0
            for (kind in listOf(EntityKinds.GAME, EntityKinds.MUSIC_ARTIST, EntityKinds.BOOK, EntityKinds.ANIME)) {
                repeat(15) {
                    core.addEntity(
                        name = "${fakeWord(seq)} ${fakeWord(seq + 1000)}",
                        kind = kind,
                        index = seq,
                        categories = listOf(kind),
                    )
                    seq++
                }
            }
            val history = listOf(
                QueryHistoryEntry(
                    query = "old query one",
                    lastUsedAtMs = 50_000L,
                    seedEntityId = 1,
                    targetEntityId = 1,
                    matchedTopic = "Old",
                    domain = "Gaming",
                ),
            )
            val nowMs = 200_000L
            val config = EntityGraphPlannerConfig(seededExplorationShare = 0.25)
            val firstPlanner = EntityGraphBatchPlanner(core, Random(37), config = config, historyEntries = history)
            val secondPlanner = EntityGraphBatchPlanner(core, Random(37), config = config, historyEntries = history)
            val first = firstPlanner.plan(
                profile = GraphSamplingProfile(popularityMix = 0.3, noveltyMix = 0.4, referenceYear = 2026),
                targetCount = 25,
                nowMs = nowMs,
                random = Random(987),
            )
            val second = secondPlanner.plan(
                profile = GraphSamplingProfile(popularityMix = 0.3, noveltyMix = 0.4, referenceYear = 2026),
                targetCount = 25,
                nowMs = nowMs,
                random = Random(987),
            )
            assertEquals(first, second)
            assertEquals(first.candidates.map { it.query }, second.candidates.map { it.query })
            assertEquals(first.stats, second.stats)
            assertNotNull(first.stats.countsBySamplingPath)
            assertAllValid(first.candidates)
        }
    }
}
