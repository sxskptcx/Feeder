package com.example.feeder.discovery

import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.EntityGraphPlanStats
import com.example.feeder.graph.EntityKinds
import com.example.feeder.graph.EntityRecord
import com.example.feeder.graph.EntitySamplingPath
import com.example.feeder.graph.GraphQueryCandidate
import com.example.feeder.graph.GraphSamplingProfile
import com.example.feeder.graph.JdbcSqlDriver
import com.example.feeder.graph.PopularityTierPolicy
import com.example.feeder.graph.QueryTextKey
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class GraphQueryProviderTest {

    private val sources = listOf("steam", "wikidata", "tvmaze", "musicbrainz", "open_library")

    private fun open(): Pair<EntityGraphCore, JdbcSqlDriver> {
        val driver = JdbcSqlDriver.inMemory()
        val core = EntityGraphCore(driver)
        core.initialize()
        return core to driver
    }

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

    private fun EntityGraphCore.addEntity(
        name: String,
        kind: String,
        index: Int,
        popularity: Double = when (((index / 6) + (index % 6) * 5) % 6) {
            0 -> 0.08
            1 -> 0.18
            2 -> 0.34
            3 -> 0.46
            4 -> 0.62
            else -> 0.84
        },
        releaseYear: Int? = when (index % 6) {
            0 -> 2008
            1 -> 2014
            2 -> 2020
            3 -> 2024
            4 -> 2025
            else -> 2026
        },
        categories: List<String> = listOf(kind),
    ): Long = upsertEntity(
        EntityRecord(
            source = sources[index % sources.size],
            sourceId = "id:$kind:$name:$index",
            name = name,
            kind = kind,
            categories = categories,
            popularity = popularity,
            releaseYear = releaseYear,
        ),
    )

    private fun populateRichCore(core: EntityGraphCore, perKind: Int = 12) {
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
            repeat(perKind) {
                core.addEntity(
                    name = "${fakeWord(seq)} ${fakeWord(seq + 800)}",
                    kind = kind,
                    index = seq,
                )
                seq++
            }
        }
    }

    private fun candidate(
        query: String,
        seedId: Long = 1L,
        targetId: Long = 11L,
        matchedTopic: String = "Seed",
        hopDepth: Int = 0,
        viaPredicate: String = "",
        kind: String = EntityKinds.GAME,
        domain: String = "Gaming",
        popularity: Double = 0.2,
        releaseYear: Int? = 2020,
        popularityTier: String = PopularityTierPolicy.OBSCURE,
        noveltyTier: String = "MODERN",
        samplingPath: String = EntitySamplingPath.SEED,
        hubEntityId: Long = 0L,
    ): GraphQueryCandidate = GraphQueryCandidate(
        query = query,
        seedEntityId = seedId,
        targetEntityId = targetId,
        matchedTopic = matchedTopic,
        hopDepth = hopDepth,
        viaPredicate = viaPredicate,
        kind = kind,
        domain = domain,
        popularityScore = popularity,
        releaseYear = releaseYear,
        source = "steam",
        templateId = "test",
        popularityTier = popularityTier,
        noveltyTier = noveltyTier,
        samplingPath = samplingPath,
        hubEntityId = hubEntityId,
    )

    @Test
    fun `populated graph mixes real candidates into free slots while pure mix stays fallback`() = runBlocking {
        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver).also { it.initialize() }
            populateRichCore(core)
            var history = emptyList<QueryHistoryEntry>()
            val provider = GraphQueryProvider(
                openCore = { core },
                historyReader = { history },
                historyAppender = { incoming ->
                    history = QueryHistoryCodec.merge(history, incoming)
                },
            )
            val profile = StoredUserProfile(popularityMix = 0.5)
            val pool = provider.planForProfile(
                profile = profile,
                targetCount = 60,
                noveltyMix = 0.5,
                referenceYear = 2026,
                nowMs = 10_000L,
                random = Random(42),
            )
            assertTrue(pool.candidates.isNotEmpty())
            assertTrue(pool.fallbackReason.isBlank())

            val pure = QueryMixPolicy.mix(
                menu = emptyList(),
                comfort = 0.0,
                formatMix = 0.5,
                count = 100,
                random = Random(7),
                popularityMix = 0.5,
                graphPool = null,
            )
            assertTrue(pure.queries.all { it.reason == QueryMixPolicy.REASON_FALLBACK })
            assertTrue(pure.queries.all { it.provenance.source == QueryMixPolicy.QueryProvenance.FALLBACK })
            assertEquals(0, pure.queries.count { it.provenance.source == QueryMixPolicy.QueryProvenance.GRAPH })
            assertEquals(0.0, pure.graphShare, 0.0)

            val mixed = QueryMixPolicy.mix(
                menu = emptyList(),
                comfort = 0.0,
                formatMix = 0.5,
                count = 100,
                random = Random(7),
                popularityMix = 0.5,
                graphPool = pool,
            )
            assertEquals(100, mixed.queries.size)
            assertEquals(100, mixed.queries.map { it.text.lowercase() }.toSet().size)
            val graphQueries = mixed.queries.filter { it.reason == QueryMixPolicy.REASON_GRAPH }
            val fallbackQueries = mixed.queries.filter { it.reason == QueryMixPolicy.REASON_FALLBACK }
            assertEquals(pool.candidates.size.coerceAtMost(100), graphQueries.size)
            assertTrue(fallbackQueries.isNotEmpty())
            assertTrue(mixed.graphShare > 0.0)
            assertTrue(mixed.fallbackShare > 0.0)

            val byText = pool.candidates.associateBy { it.query }
            for (query in graphQueries) {
                val origin = byText.getValue(query.text)
                val expected = QueryMixPolicy.QueryProvenance.fromCandidate(origin)
                assertEquals(expected, query.provenance)
                assertEquals(QueryMixPolicy.QueryProvenance.GRAPH, query.provenance.source)
                assertEquals(origin.samplingPath, query.provenance.samplingPath)
                assertEquals(origin.hopDepth, query.provenance.hopDepth)
                assertEquals(origin.domain, query.provenance.domain)
                assertEquals(origin.kind, query.provenance.kind)
                assertEquals(origin.popularityTier, query.provenance.popularityTier)
                assertEquals(origin.noveltyTier, query.provenance.noveltyTier)
                assertEquals(origin.seedEntityId, query.provenance.seedEntityId)
                assertEquals(origin.targetEntityId, query.provenance.targetEntityId)
                assertEquals(origin.hubEntityId, query.provenance.hubEntityId)
                assertEquals(origin.viaPredicate, query.provenance.viaPredicate)
            }
        }
    }

    @Test
    fun `empty missing busy and sqlite-error graphs fall back to deterministic pool`() = runBlocking {
        JdbcSqlDriver.inMemory().use { driver ->
            val emptyCore = EntityGraphCore(driver).also { it.initialize() }
            val emptyProvider = GraphQueryProvider(openCore = { emptyCore })
            val emptyPool = emptyProvider.planForProfile(
                profile = StoredUserProfile(),
                targetCount = 40,
                nowMs = 5_000L,
                random = Random(3),
            )
            assertEquals("empty", emptyPool.fallbackReason)
            assertTrue(emptyPool.candidates.isEmpty())
            val pure = QueryMixPolicy.mix(
                menu = emptyList(),
                comfort = 0.0,
                formatMix = 0.5,
                count = 40,
                random = Random(9),
                graphPool = null,
            )
            val withPool = QueryMixPolicy.mix(
                menu = emptyList(),
                comfort = 0.0,
                formatMix = 0.5,
                count = 40,
                random = Random(9),
                graphPool = emptyPool,
            )
            assertEquals(pure, withPool)
            assertTrue(withPool.queries.all { it.provenance.source == QueryMixPolicy.QueryProvenance.FALLBACK })

            var openCalled = false
            val busyProvider = GraphQueryProvider(
                openCore = {
                    openCalled = true
                    emptyCore
                },
                isGraphBusy = { true },
            )
            val busyPool = busyProvider.planForProfile(
                profile = StoredUserProfile(),
                targetCount = 20,
                nowMs = 5_000L,
                random = Random(3),
            )
            assertEquals("seeding", busyPool.fallbackReason)
            assertFalse(openCalled)
            assertTrue(busyPool.candidates.isEmpty())

            val missingProvider = GraphQueryProvider(openCore = { null })
            val missingPool = missingProvider.planForProfile(
                profile = StoredUserProfile(),
                targetCount = 20,
                nowMs = 5_000L,
                random = Random(3),
            )
            assertEquals("missing", missingPool.fallbackReason)
            assertTrue(missingPool.candidates.isEmpty())

            val sqliteProvider = GraphQueryProvider(
                openCore = { throw android.database.SQLException("database is locked") },
            )
            val sqlitePool = sqliteProvider.planForProfile(
                profile = StoredUserProfile(),
                targetCount = 20,
                nowMs = 5_000L,
                random = Random(3),
            )
            assertTrue(sqlitePool.fallbackReason.isNotBlank())
            assertTrue(sqlitePool.candidates.isEmpty())
            val afterSqlite = QueryMixPolicy.mix(
                menu = emptyList(),
                comfort = 0.0,
                formatMix = 0.5,
                count = 50,
                random = Random(9),
                graphPool = sqlitePool,
            )
            assertEquals(50, afterSqlite.queries.size)
            assertTrue(afterSqlite.queries.all { it.reason == QueryMixPolicy.REASON_FALLBACK })

            val cancelProvider = GraphQueryProvider(
                openCore = { throw CancellationException("cancelled") },
            )
            var cancelled = false
            try {
                cancelProvider.planForProfile(
                    profile = StoredUserProfile(),
                    targetCount = 20,
                    nowMs = 5_000L,
                    random = Random(3),
                )
            } catch (expected: CancellationException) {
                cancelled = true
            }
            assertTrue("CancellationException must propagate", cancelled)
        }
    }

    @Test
    fun `graph reads and history persistence run on IO not caller thread`() = runBlocking {
        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver).also { it.initialize() }
            populateRichCore(core, perKind = 4)
            val caller = Thread.currentThread()
            var openThread: Thread? = null
            var readThread: Thread? = null
            var writeThread: Thread? = null
            var history = emptyList<QueryHistoryEntry>()
            val provider = GraphQueryProvider(
                openCore = {
                    openThread = Thread.currentThread()
                    core
                },
                historyReader = {
                    readThread = Thread.currentThread()
                    history
                },
                historyAppender = { incoming ->
                    writeThread = Thread.currentThread()
                    history = QueryHistoryCodec.merge(history, incoming)
                },
                clock = { 50_000L },
            )
            val pool = provider.planForProfile(
                profile = StoredUserProfile(popularityMix = 0.5),
                targetCount = 15,
                referenceYear = 2026,
                nowMs = 50_000L,
                random = Random(5),
            )
            assertNotNull(openThread)
            assertNotNull(readThread)
            assertNotEquals(caller, openThread)
            assertNotEquals(caller, readThread)
            assertTrue(pool.candidates.isNotEmpty())
            provider.recordDispatched(pool, pool.candidates.take(2))
            assertNotNull(writeThread)
            assertNotEquals(caller, writeThread)
            assertEquals(2, history.size)
        }
    }

    @Test
    fun `shortfall graph pool pads the remainder with unique deterministic fallback`() {
        val pool = GraphQueryPool(
            candidates = listOf(
                candidate("nebula quest", seedId = 1, targetId = 11),
                candidate("starlight detective", seedId = 2, targetId = 12),
                candidate("orchard silence", seedId = 3, targetId = 13),
                candidate("harbor lantern", seedId = 4, targetId = 14),
            ),
            profile = GraphSamplingProfile(popularityMix = 0.5, noveltyMix = 0.5, referenceYear = 2026),
        )
        val mixed = QueryMixPolicy.mix(
            menu = emptyList(),
            comfort = 0.0,
            formatMix = 0.5,
            count = 100,
            random = Random(13),
            graphPool = pool,
        )
        assertEquals(100, mixed.queries.size)
        assertEquals(100, mixed.queries.map { it.text.lowercase() }.toSet().size)
        assertEquals(4, mixed.queries.count { it.reason == QueryMixPolicy.REASON_GRAPH })
        assertEquals(96, mixed.queries.count { it.reason == QueryMixPolicy.REASON_FALLBACK })
        val graphTexts = mixed.queries
            .filter { it.reason == QueryMixPolicy.REASON_GRAPH }
            .map { it.text.lowercase() }
            .toSet()
        val fallbackTexts = mixed.queries
            .filter { it.reason == QueryMixPolicy.REASON_FALLBACK }
            .map { it.text.lowercase() }
            .toSet()
        assertTrue((graphTexts intersect fallbackTexts).isEmpty())
        assertEquals(1.0, mixed.queries.sumOf { it.weight }, 1e-6)
    }

    @Test
    fun `popularity and novelty dials shift tiers and novelty override maps cleanly`() = runBlocking {
        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver).also { it.initialize() }
            populateRichCore(core, perKind = 36)
            val provider = GraphQueryProvider(openCore = { core })
            val referenceYear = 2026

            val lowPop = provider.planForProfile(
                profile = StoredUserProfile(popularityMix = 0.1),
                targetCount = 90,
                noveltyMix = 0.5,
                referenceYear = referenceYear,
                nowMs = 5_000L,
                random = Random(21),
            )
            val highPop = provider.planForProfile(
                profile = StoredUserProfile(popularityMix = 0.9),
                targetCount = 90,
                noveltyMix = 0.5,
                referenceYear = referenceYear,
                nowMs = 5_000L,
                random = Random(21),
            )
            assertTrue(lowPop.candidates.isNotEmpty() && highPop.candidates.isNotEmpty())
            val lowObscure = lowPop.candidates.count {
                it.popularityTier == PopularityTierPolicy.OBSCURE
            }
            val highObscure = highPop.candidates.count {
                it.popularityTier == PopularityTierPolicy.OBSCURE
            }
            val lowMainstream = lowPop.candidates.count {
                it.popularityTier == PopularityTierPolicy.MAINSTREAM
            }
            val highMainstream = highPop.candidates.count {
                it.popularityTier == PopularityTierPolicy.MAINSTREAM
            }
            assertTrue("lowObscure=$lowObscure highObscure=$highObscure", lowObscure > highObscure)
            assertTrue("lowMainstream=$lowMainstream highMainstream=$highMainstream", highMainstream > lowMainstream)

            val archiveProfile = provider.planForProfile(
                profile = StoredUserProfile(popularityMix = 0.5),
                targetCount = 90,
                noveltyMix = 0.05,
                referenceYear = referenceYear,
                nowMs = 5_000L,
                random = Random(22),
            )
            val freshProfile = provider.planForProfile(
                profile = StoredUserProfile(popularityMix = 0.5),
                targetCount = 90,
                noveltyMix = 0.95,
                referenceYear = referenceYear,
                nowMs = 5_000L,
                random = Random(22),
            )
            val archiveLow = archiveProfile.candidates.count { it.noveltyTier == "ARCHIVE" }
            val archiveHigh = freshProfile.candidates.count { it.noveltyTier == "ARCHIVE" }
            val freshLow = archiveProfile.candidates.count { it.noveltyTier == "FRESH" }
            val freshHigh = freshProfile.candidates.count { it.noveltyTier == "FRESH" }
            val lowTiers = archiveProfile.candidates.groupingBy { it.noveltyTier }.eachCount()
            val highTiers = freshProfile.candidates.groupingBy { it.noveltyTier }.eachCount()
            assertTrue(
                "archiveLow=$archiveLow archiveHigh=$archiveHigh low=$lowTiers high=$highTiers",
                archiveLow > archiveHigh,
            )
            assertTrue(
                "freshLow=$freshLow freshHigh=$freshHigh low=$lowTiers high=$highTiers",
                freshHigh > freshLow,
            )

            val mapped = GraphQueryProfilePolicy.samplingProfile(
                profile = StoredUserProfile(popularityMix = 0.3),
                noveltyMix = 0.8,
                referenceYear = 2031,
            )
            assertEquals(0.3, mapped.popularityMix, 1e-9)
            assertEquals(0.8, mapped.noveltyMix, 1e-9)
            assertEquals(2031, mapped.referenceYear)
        }
    }

    @Test
    fun `blacklisted menu topics never become graph seeds and preferred kinds carry through`() = runBlocking {
        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver).also { it.initialize() }
            populateRichCore(core, perKind = 6)
            val profile = StoredUserProfile(
                menuItems = listOf(
                    StoredMenuItem(
                        id = "1",
                        topic = "Nebula Quest",
                        weight = 0.9,
                        category = "Gaming",
                    ),
                    StoredMenuItem(
                        id = "2",
                        topic = "Quasar Drift",
                        weight = 0.7,
                        category = "Gaming",
                    ),
                ),
            )
            val seeds = GraphQueryProfilePolicy.menuSeedTopics(profile, listOf("nebula quest"))
            assertEquals(listOf("Quasar Drift"), seeds.map { it.topic })
            assertEquals(listOf(EntityKinds.GAME), seeds.single().preferredKinds)

            val provider = GraphQueryProvider(openCore = { core })
            val pool = provider.planForProfile(
                profile = profile,
                blacklist = listOf("NEBULA QUEST"),
                targetCount = 20,
                referenceYear = 2026,
                nowMs = 5_000L,
                random = Random(31),
            )
            assertEquals(listOf("Quasar Drift"), pool.seedTopics.map { it.topic })
            assertTrue(pool.seedTopics.none { it.topic.contains("nebula", ignoreCase = true) })
            assertEquals(listOf(EntityKinds.GAME), pool.seedTopics.single().preferredKinds)

            val allBlacklisted = provider.planForProfile(
                profile = profile,
                blacklist = listOf("nebula quest", "quasar drift"),
                targetCount = 20,
                referenceYear = 2026,
                nowMs = 5_000L,
                random = Random(31),
            )
            assertTrue(allBlacklisted.seedTopics.isEmpty())
            assertTrue(allBlacklisted.candidates.isNotEmpty())
        }
    }

    @Test
    fun `source router routes multi-domain graph queries cleanly with provenance intact`() {
        val specs = listOf(
            Triple("nebula quest", "Gaming", EntityKinds.GAME),
            Triple("starlight orbit", "Gaming", EntityKinds.GAME),
            Triple("orchard silence", "Music", EntityKinds.MUSIC_ARTIST),
            Triple("velvet chorus", "Music", EntityKinds.ALBUM),
            Triple("harbor lantern", "Movies & TV", EntityKinds.TV_SHOW),
            Triple("midnight harbor", "Movies & TV", EntityKinds.FILM),
            Triple("winter comet", "Anime", EntityKinds.ANIME),
            Triple("paper kingdom", "Books", EntityKinds.BOOK),
            Triple("silver relay", "Sports", EntityKinds.TEAM),
            Triple("quantum lattice", "Science", EntityKinds.SCIENCE),
            Triple("kernel forge", "Tech", EntityKinds.TECH),
            Triple("bronze archive", "History", EntityKinds.HISTORY),
        )
        val candidates = specs.mapIndexed { index, (query, domain, kind) ->
            candidate(
                query = query,
                seedId = 100L + index,
                targetId = 200L + index,
                matchedTopic = "Seed $index",
                hopDepth = index % 3,
                viaPredicate = if (index % 3 == 0) "" else "genre",
                kind = kind,
                domain = domain,
                popularity = 0.1 + index * 0.06,
                releaseYear = 2010 + index,
                popularityTier = PopularityTierPolicy.classify(0.1 + index * 0.06),
                noveltyTier = "MODERN",
                samplingPath = listOf(
                    EntitySamplingPath.SEED,
                    EntitySamplingPath.HOP1,
                    EntitySamplingPath.HOP2,
                )[index % 3],
                hubEntityId = if (index % 3 == 0) 0L else 500L + index,
            )
        }
        val mixed = QueryMixPolicy.mix(
            menu = emptyList(),
            comfort = 0.0,
            formatMix = 0.5,
            count = candidates.size,
            random = Random(4),
            graphPool = GraphQueryPool(candidates = candidates),
        )
        assertEquals(candidates.size, mixed.queries.size)
        assertTrue(mixed.queries.all { it.reason == QueryMixPolicy.REASON_GRAPH })

        val strictWeights = SourceWeightPolicy.SOURCES.associateWith {
            if (it == "YOUTUBE") 1.0 else 0.0
        }
        val strict = SourceQueryRouter.route(
            queries = mixed.queries,
            weights = strictWeights,
            maxPerSource = 50,
            random = Random(8),
        )
        assertEquals("YOUTUBE", strict.strictSource)
        val routed = strict.routes.getValue("YOUTUBE")
        assertEquals(mixed.queries.size, routed.size)
        assertEquals(0, strict.dropped)
        val sourceText = mixed.queries.associateBy { it.text }
        for (query in routed) {
            assertEquals(QueryMixPolicy.QueryProvenance.GRAPH, query.provenance.source)
            assertEquals(sourceText.getValue(query.text).provenance, query.provenance)
        }
        val domains = routed.map { it.provenance.domain }.toSet()
        assertEquals(specs.map { it.second }.toSet(), domains)

        val balanced = SourceQueryRouter.route(
            queries = mixed.queries,
            weights = SourceWeightPolicy.EQUAL,
            maxPerSource = 30,
            random = Random(8),
        )
        val balancedRouted = balanced.routes.values.flatten()
        assertTrue(balancedRouted.isNotEmpty())
        for (query in balancedRouted) {
            assertEquals(QueryMixPolicy.QueryProvenance.GRAPH, query.provenance.source)
            assertTrue(query.provenance.domain.isNotBlank())
            assertTrue(query.provenance.kind.isNotBlank())
        }
    }

    @Test
    fun `recordEmitted persists only dispatched candidates preserves legacy and prevents next run repeat`() = runBlocking {
        JdbcSqlDriver.inMemory().use { driver ->
            val core = EntityGraphCore(driver).also { it.initialize() }
            populateRichCore(core)
            val caller = Thread.currentThread()
            var appenderThread: Thread? = null
            val legacy = QueryHistoryEntry(
                query = "legacy cooking query",
                lastUsedAtMs = 1_000L,
                matchedTopic = "Cooking",
                domain = "Food",
            )
            var history = listOf(legacy)
            val provider = GraphQueryProvider(
                openCore = { core },
                historyReader = { history },
                historyAppender = { incoming ->
                    appenderThread = Thread.currentThread()
                    history = QueryHistoryCodec.merge(history, incoming)
                },
                clock = { 150_000L },
                referenceYear = 2026,
            )
            val profile = StoredUserProfile(popularityMix = 0.5)
            val first = provider.planForProfile(
                profile = profile,
                targetCount = 30,
                noveltyMix = 0.5,
                nowMs = 100_000L,
                random = Random(11),
            )
            assertTrue(first.candidates.size >= 6)
            val dispatched = first.candidates.take(5)
            val nonDispatched = first.candidates.drop(5)
            provider.recordDispatched(first, dispatched)
            assertNotNull(appenderThread)
            assertNotEquals(caller, appenderThread)
            assertEquals(6, history.size)
            assertTrue(history.any { it.query == legacy.query && it.lastUsedAtMs == legacy.lastUsedAtMs })
            val historyQueries = history.map { it.query }.toSet()
            for (candidate in dispatched) assertTrue(candidate.query in historyQueries)
            for (candidate in nonDispatched) {
                assertFalse("non-dispatched candidate persisted: ${candidate.query}", candidate.query in historyQueries)
            }
            val dispatchedNormalized = dispatched.map { QueryTextKey.of(it.query).normalized }.toSet()
            assertTrue("recorded entries carry rich metadata", history
                .filter { it.query in dispatched.map { c -> c.query } }
                .all { it.lastUsedAtMs == 150_000L && it.targetEntityId != 0L })

            val second = provider.planForProfile(
                profile = profile,
                targetCount = 30,
                noveltyMix = 0.5,
                nowMs = 200_000L,
                random = Random(12),
            )
            assertTrue(second.candidates.isNotEmpty())
            val secondNormalized = second.candidates.map { QueryTextKey.of(it.query).normalized }.toSet()
            assertTrue(
                "second run repeated dispatched queries: ${dispatchedNormalized intersect secondNormalized}",
                (dispatchedNormalized intersect secondNormalized).isEmpty(),
            )
            assertTrue(history.any { it.query == legacy.query })
        }
    }

    @Test
    fun `provenance summary reports graph fallback sampling path and hop depth counts`() {
        val seeds = listOf(
            com.example.feeder.graph.EntityGraphQueryBuilder.QueryTopicSeed("Seed Topic", "Gaming"),
        )
        val stats = EntityGraphPlanStats(
            countsByDomain = mapOf("Gaming" to 2, "Music" to 1),
            countsBySamplingPath = mapOf(
                EntitySamplingPath.SEED to 1,
                EntitySamplingPath.HOP1 to 1,
                EntitySamplingPath.HOP2 to 1,
                EntitySamplingPath.BUCKET_FALLBACK to 1,
            ),
            skippedCooldown = 2,
            skippedDedupe = 3,
            skippedQuota = 4,
            relaxationStepsUsed = listOf("relax_category_cap"),
            poolSize = 20,
            targetCount = 10,
        )
        val pool = GraphQueryPool(
            candidates = listOf(
                candidate(
                    "nebula quest",
                    hopDepth = 0,
                    samplingPath = EntitySamplingPath.SEED,
                    domain = "Gaming",
                    kind = EntityKinds.GAME,
                ),
                candidate(
                    "starlight detective",
                    hopDepth = 1,
                    samplingPath = EntitySamplingPath.HOP1,
                    domain = "Movies & TV",
                    kind = EntityKinds.TV_SHOW,
                    viaPredicate = "network",
                    hubEntityId = 77L,
                ),
                candidate(
                    "orchard silence",
                    hopDepth = 2,
                    samplingPath = EntitySamplingPath.HOP2,
                    domain = "Music",
                    kind = EntityKinds.MUSIC_ARTIST,
                    viaPredicate = "genre",
                    hubEntityId = 88L,
                ),
                candidate(
                    "harbor lantern",
                    hopDepth = 0,
                    samplingPath = EntitySamplingPath.BUCKET_FALLBACK,
                    domain = "Books",
                    kind = EntityKinds.BOOK,
                ),
            ),
            stats = stats,
            profile = GraphSamplingProfile(popularityMix = 0.2, noveltyMix = 0.7, referenceYear = 2026),
            seedTopics = seeds,
            dbOpenMs = 12L,
            indexEnsureMs = 5L,
        )
        val mix = QueryMixPolicy.mix(
            menu = emptyList(),
            comfort = 0.0,
            formatMix = 0.5,
            count = 5,
            random = Random(1),
            graphPool = pool,
        )
        val summary = GraphQuerySummary.from(mix = mix, pool = pool, elapsedMs = 1234L)
        assertEquals(4, summary.graphCount)
        assertEquals(1, summary.fallbackCount)
        assertEquals(0, summary.menuCount)
        assertEquals(1, summary.seedCount)
        assertEquals(0.2, summary.popularityMix, 1e-9)
        assertEquals(0.7, summary.noveltyMix, 1e-9)
        assertEquals(1, summary.samplingPathCounts[EntitySamplingPath.SEED])
        assertEquals(1, summary.samplingPathCounts[EntitySamplingPath.HOP1])
        assertEquals(1, summary.samplingPathCounts[EntitySamplingPath.HOP2])
        assertEquals(1, summary.samplingPathCounts[EntitySamplingPath.BUCKET_FALLBACK])
        assertEquals(2, summary.hopDepthCounts[0])
        assertEquals(1, summary.hopDepthCounts[1])
        assertEquals(1, summary.hopDepthCounts[2])
        assertEquals(4, summary.distinctDomains)
        assertEquals(listOf("relax_category_cap"), summary.relaxationStepsUsed)
        assertEquals(2, summary.skippedCooldown)
        assertEquals(3, summary.skippedDedupe)
        assertEquals(4, summary.skippedQuota)
        assertEquals(20, summary.poolSize)
        assertEquals(10, summary.targetCount)
        assertEquals(1234L, summary.elapsedMs)
        assertEquals(12L, summary.dbOpenMs)
        assertEquals(5L, summary.indexEnsureMs)
        val line = summary.toLogLine()
        assertTrue(line.contains("graphCount=4"))
        assertTrue(line.contains("fallbackCount=1"))
        assertTrue(line.contains("seedCount=1"))
        assertTrue(line.contains("samplingPath=seed:1,hop1:1,hop2:1,bucket_fallback:1"))
        assertTrue(line.contains("hopDepth=0:2,1:1,2:1"))
        assertTrue(line.contains("domains=4"))
        assertTrue(line.contains("relaxationStepsUsed=relax_category_cap"))
        assertTrue(line.contains("skippedCooldown=2"))
        assertTrue(line.contains("skippedDedupe=3"))
        assertTrue(line.contains("skippedQuota=4"))
        assertTrue(line.contains("elapsedMs=1234"))
        assertTrue(line.contains("dbOpenMs=12"))
        assertTrue(line.contains("indexEnsureMs=5"))
    }
}
