package com.example.feeder.graph

import com.example.feeder.discovery.QueryMixPolicy
import com.example.feeder.discovery.TopicSuffixPolicy
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EntityGraphSamplerTest {

    private fun open(): Pair<EntityGraphCore, JdbcSqlDriver> {
        val driver = JdbcSqlDriver.inMemory()
        val core = EntityGraphCore(driver)
        core.initialize()
        return core to driver
    }

    private fun EntityGraphCore.add(
        name: String,
        kind: String,
        source: String = "seed",
        popularity: Double = 0.5,
        releaseYear: Int? = null,
        tags: List<String> = emptyList(),
        categories: List<String> = listOf("Gaming"),
        extra: String = "",
    ): Long = upsertEntity(
        EntityRecord(
            source = source,
            sourceId = "id:$kind:$name",
            name = name,
            kind = kind,
            tags = tags,
            categories = categories,
            popularity = popularity,
            releaseYear = releaseYear,
            extra = extra,
        ),
    )

    private data class SyntheticGrid(
        val core: EntityGraphCore,
        val farFutureIds: Set<Long>,
    )

    /** 3 popularity tiers x 5 novelty buckets (+ far-future placeholders), 20 games each. */
    private fun syntheticGrid(): SyntheticGrid {
        val driver = JdbcSqlDriver.inMemory()
        val core = EntityGraphCore(driver)
        core.initialize()
        val popScores = linkedMapOf(
            PopularityTierPolicy.OBSCURE to 0.12,
            PopularityTierPolicy.MID to 0.36,
            PopularityTierPolicy.MAINSTREAM to 0.72,
        )
        val noveltyYears = linkedMapOf<NoveltyTier, Int?>(
            NoveltyTier.ARCHIVE to 2008,
            NoveltyTier.MODERN to 2020,
            NoveltyTier.FRESH to 2025,
            NoveltyTier.UPCOMING to 2027,
            NoveltyTier.EVERGREEN to null,
            NoveltyTier.FAR_FUTURE to 2033,
        )
        val farFuture = HashSet<Long>()
        var index = 1
        for ((_, score) in popScores) {
            for ((tier, year) in noveltyYears) {
                repeat(20) {
                    val id = core.add(
                        name = "Catalog $index",
                        kind = EntityKinds.GAME,
                        popularity = score,
                        releaseYear = year,
                        tags = if (tier == NoveltyTier.UPCOMING) listOf("upcoming") else emptyList(),
                    )
                    if (tier == NoveltyTier.FAR_FUTURE) farFuture += id
                    index++
                }
            }
        }
        // Persist the driver so the caller can close it via returned core? Tests close grid driver separately.
        // Attach driver handle via a tiny holder to avoid leaking in-memory connections.
        gridDrivers += driver
        return SyntheticGrid(core, farFuture)
    }

    private val gridDrivers = ArrayList<JdbcSqlDriver>()

    private fun closeGridDrivers() {
        gridDrivers.forEach { it.close() }
        gridDrivers.clear()
    }

    private fun EntityGraphSampler.generate(profile: GraphSamplingProfile, count: Int, seed: Int): List<GraphQueryCandidate> =
        buildQueries(
            topics = emptyList(),
            profile = profile,
            maxQueries = count,
            random = Random(seed),
        )

    private fun assertAllValid(candidates: List<GraphQueryCandidate>) {
        for (candidate in candidates) {
            assertTrue(candidate.query, QueryMixPolicy.isPlausibleQuery(candidate.query))
            assertTrue(candidate.query, QueryMixPolicy.isKeywordQuery(candidate.query))
            assertTrue(candidate.query, EntityQueryGuards.isUrlOrDomain(candidate.query).not())
            assertTrue(candidate.query, EntityQueryGuards.looksLikeBareYearOrCode(candidate.query).not())
            assertFalse(candidate.query, candidate.source in EntityQueryGuards.RAW_HEADLINE_SOURCES)
            assertFalse(
                candidate.query,
                candidate.viaPredicate in EntityQueryGuards.EXCLUDED_HUB_PREDICATES,
            )
            val words = candidate.query.split(' ').filter { it.isNotBlank() }
            assertTrue(candidate.query, words.size in 2..4)
            assertTrue(candidate.query, candidate.popularityTier in PopularityTierPolicy.ALL_TIERS)
            assertTrue(candidate.query, candidate.noveltyTier in NoveltyTier.entries.map { it.id })
            assertTrue(
                candidate.query,
                candidate.samplingPath in setOf(
                    EntitySamplingPath.SEED,
                    EntitySamplingPath.HOP1,
                    EntitySamplingPath.HOP2,
                    EntitySamplingPath.BUCKET_FALLBACK,
                ),
            )
        }
    }

    @Test
    fun `smooth monotonic skew across popularityMix and noveltyMix`() {
        val grid = syntheticGrid()
        try {
            val core = grid.core
            val p0 = PopularityTierPolicy.weights(0.0)
            val p5 = PopularityTierPolicy.weights(0.5)
            val p1 = PopularityTierPolicy.weights(1.0)
            assertTrue(p0.getValue(PopularityTierPolicy.OBSCURE) > p5.getValue(PopularityTierPolicy.OBSCURE))
            assertTrue(p5.getValue(PopularityTierPolicy.OBSCURE) > p1.getValue(PopularityTierPolicy.OBSCURE))
            assertTrue(p0.getValue(PopularityTierPolicy.MAINSTREAM) < p5.getValue(PopularityTierPolicy.MAINSTREAM))
            assertTrue(p5.getValue(PopularityTierPolicy.MAINSTREAM) < p1.getValue(PopularityTierPolicy.MAINSTREAM))
            assertEquals(1.0, p0.values.sum(), 1e-9)
            assertEquals(1.0, p5.values.sum(), 1e-9)
            assertEquals(1.0, p1.values.sum(), 1e-9)

            val n0 = NoveltyTierPolicy.weights(0.0)
            val n5 = NoveltyTierPolicy.weights(0.5)
            val n1 = NoveltyTierPolicy.weights(1.0)
            assertTrue(n0.getValue(NoveltyTier.ARCHIVE) > n5.getValue(NoveltyTier.ARCHIVE))
            assertTrue(n5.getValue(NoveltyTier.ARCHIVE) > n1.getValue(NoveltyTier.ARCHIVE))
            val fresh0 = n0.getValue(NoveltyTier.FRESH) + n0.getValue(NoveltyTier.UPCOMING)
            val fresh5 = n5.getValue(NoveltyTier.FRESH) + n5.getValue(NoveltyTier.UPCOMING)
            val fresh1 = n1.getValue(NoveltyTier.FRESH) + n1.getValue(NoveltyTier.UPCOMING)
            assertTrue(fresh0 < fresh5 && fresh5 < fresh1)
            assertTrue(n5.getValue(NoveltyTier.EVERGREEN) > n0.getValue(NoveltyTier.EVERGREEN))
            assertTrue(n5.getValue(NoveltyTier.EVERGREEN) > n1.getValue(NoveltyTier.EVERGREEN))

            val sampler = EntityGraphSampler(core, random = Random(1))
            val queriesByPop = listOf(0.0, 0.5, 1.0).associateWith { mix ->
                sampler.generate(
                    GraphSamplingProfile(popularityMix = mix, noveltyMix = 0.5, referenceYear = 2026),
                    count = 140,
                    seed = 100,
                )
            }
            val candidatesByPop = queriesByPop.mapValues { (_, list) -> list.filter { it.samplingPath == EntitySamplingPath.BUCKET_FALLBACK } }
            assertTrue(candidatesByPop.values.all { it.size >= 100 })
            val obscureShare = queriesByPop.mapValues { (_, list) ->
                list.count { PopularityTierPolicy.classify(it.popularityScore) == PopularityTierPolicy.OBSCURE }.toDouble() / list.size
            }
            val mainstreamShare = queriesByPop.mapValues { (_, list) ->
                list.count { PopularityTierPolicy.classify(it.popularityScore) == PopularityTierPolicy.MAINSTREAM }.toDouble() / list.size
            }
            val averagePop = queriesByPop.mapValues { (_, list) -> list.map { it.popularityScore }.average() }
            assertTrue("obscure shares $obscureShare", obscureShare.getValue(0.0) > obscureShare.getValue(0.5))
            assertTrue("obscure shares $obscureShare", obscureShare.getValue(0.5) > obscureShare.getValue(1.0))
            assertTrue("mainstream shares $mainstreamShare", mainstreamShare.getValue(0.0) < mainstreamShare.getValue(0.5))
            assertTrue("mainstream shares $mainstreamShare", mainstreamShare.getValue(0.5) < mainstreamShare.getValue(1.0))
            assertTrue("average pop $averagePop", averagePop.getValue(0.0) < averagePop.getValue(0.5))
            assertTrue("average pop $averagePop", averagePop.getValue(0.5) < averagePop.getValue(1.0))
            queriesByPop.values.forEach { assertAllValid(it) }

            val noveltyQueries = listOf(0.0, 0.5, 1.0).associateWith { mix ->
                sampler.generate(
                    GraphSamplingProfile(popularityMix = 0.5, noveltyMix = mix, referenceYear = 2026),
                    count = 140,
                    seed = 200,
                )
            }
            val archiveShare = noveltyQueries.mapValues { (_, list) ->
                list.count { it.noveltyTier == NoveltyTier.ARCHIVE.id }.toDouble() / list.size
            }
            val freshUpcomingShare = noveltyQueries.mapValues { (_, list) ->
                list.count {
                    it.noveltyTier == NoveltyTier.FRESH.id || it.noveltyTier == NoveltyTier.UPCOMING.id
                }.toDouble() / list.size
            }
            val evergreenShare = noveltyQueries.mapValues { (_, list) ->
                list.count { it.noveltyTier == NoveltyTier.EVERGREEN.id }.toDouble() / list.size
            }
            assertTrue("archive $archiveShare", archiveShare.getValue(0.0) > archiveShare.getValue(0.5))
            assertTrue("archive $archiveShare", archiveShare.getValue(0.5) > archiveShare.getValue(1.0))
            assertTrue("fresh/upcoming $freshUpcomingShare", freshUpcomingShare.getValue(0.0) < freshUpcomingShare.getValue(0.5))
            assertTrue("fresh/upcoming $freshUpcomingShare", freshUpcomingShare.getValue(0.5) < freshUpcomingShare.getValue(1.0))
            assertTrue("archive at 0 should dominate: $archiveShare", archiveShare.getValue(0.0) > 0.70)
            assertTrue("fresh/upcoming at 1 should dominate: $freshUpcomingShare", freshUpcomingShare.getValue(1.0) > 0.70)
            assertTrue("evergreen balanced: $evergreenShare", evergreenShare.getValue(0.5) > evergreenShare.getValue(0.0))
            assertTrue("evergreen balanced: $evergreenShare", evergreenShare.getValue(0.5) > evergreenShare.getValue(1.0))
            assertTrue("evergreen at 0 demoted: $evergreenShare", evergreenShare.getValue(0.0) < 0.08)
            assertTrue("evergreen at 1 demoted: $evergreenShare", evergreenShare.getValue(1.0) < 0.08)
            fun medianYear(mix: Double): Double = noveltyQueries.getValue(mix)
                .mapNotNull { it.releaseYear }
                .map { it.toDouble() }
                .sorted()
                .let { values -> values[values.size / 2] }
            val medianYears = listOf(0.0, 0.5, 1.0).map(::medianYear)
            assertEquals(3, medianYears.size)
            assertTrue("median years $medianYears", medianYears[0] < medianYears[1])
            assertTrue("median years $medianYears", medianYears[1] < medianYears[2])
            noveltyQueries.values.forEach { assertAllValid(it) }
            println(
                "EntityGraphSamplerTest synthetic: obscure=$obscureShare mainstream=$mainstreamShare " +
                    "archive=$archiveShare fresh=$freshUpcomingShare evergreen=$evergreenShare medianYears=$medianYears",
            )
        } finally {
            closeGridDrivers()
        }
    }

    @Test
    fun `far future placeholders are excluded from fresh and upcoming buckets`() {
        val grid = syntheticGrid()
        try {
            assertEquals(
                NoveltyTier.FAR_FUTURE,
                NoveltyTierPolicy.classify(2033, hasUpcomingSignal = true, referenceYear = 2026),
            )
            assertTrue(grid.farFutureIds.isNotEmpty())
            val sampler = EntityGraphSampler(grid.core, Random(3))
            val queries = sampler.generate(
                GraphSamplingProfile(popularityMix = 0.5, noveltyMix = 1.0, referenceYear = 2026),
                count = 150,
                seed = 11,
            )
            assertTrue(queries.isNotEmpty())
            assertTrue(queries.all { it.targetEntityId !in grid.farFutureIds })
            assertTrue(queries.none { it.noveltyTier == NoveltyTier.FAR_FUTURE.id })
            assertTrue(queries.none { it.releaseYear != null && it.releaseYear > 2028 })
            assertTrue(queries.any { it.noveltyTier == NoveltyTier.UPCOMING.id })
            assertAllValid(queries)
        } finally {
            closeGridDrivers()
        }
    }

    @Test
    fun `isolated seed falls back to same-kind 2D bucket entities without returning empty`() {
        val driver = JdbcSqlDriver.inMemory()
        val core = EntityGraphCore(driver)
        core.initialize()
        driver.use {
            val seedId = core.add(
                name = "Inmost",
                kind = EntityKinds.GAME,
                popularity = 0.20,
                releaseYear = 2020,
            )
            val mainstreamFreshGames = (1..12).map { i ->
                core.add("Mainstream Game $i", EntityKinds.GAME, popularity = 0.72, releaseYear = 2025)
            }
            // Other-kind entities in the same bucket must not be chosen for a GAME seed.
            val books = (1..12).map { i ->
                core.add(
                    "Mainstream Book $i",
                    EntityKinds.BOOK,
                    popularity = 0.72,
                    releaseYear = 2025,
                    categories = listOf("Books & Words"),
                )
            }
            val sampler = EntityGraphSampler(core, Random(4))
            val queries = sampler.buildQueries(
                topic = "Inmost",
                category = "Gaming",
                profile = GraphSamplingProfile(popularityMix = 0.9, noveltyMix = 1.0, referenceYear = 2026),
                maxQueries = 10,
                random = Random(42),
            )
            assertEquals(10, queries.size)
            assertAllValid(queries)
            assertTrue(queries.all { it.samplingPath == EntitySamplingPath.BUCKET_FALLBACK })
            assertTrue(queries.all { it.kind == EntityKinds.GAME && it.domain == "Gaming" })
            assertTrue(queries.none { it.targetEntityId == seedId })
            assertTrue(queries.any { it.targetEntityId in mainstreamFreshGames })
            assertTrue(queries.none { it.targetEntityId in books })
            assertTrue(queries.any { it.noveltyTier == NoveltyTier.FRESH.id })
        }
    }

    @Test
    fun `progressive widening finds entities when exact tier and bucket are empty`() {
        val driver = JdbcSqlDriver.inMemory()
        val core = EntityGraphCore(driver)
        core.initialize()
        driver.use {
            core.add("Inmost", EntityKinds.GAME, popularity = 0.20, releaseYear = 2020)
            // Only MID + FRESH entities exist; profile asks for MAINSTREAM fresh/upcoming buckets.
            val widenedIds = (1..12).map { i ->
                core.add("Mid Fresh Game $i", EntityKinds.GAME, popularity = 0.36, releaseYear = 2025)
            }
            val sampler = EntityGraphSampler(core, Random(6))
            val queries = sampler.buildQueries(
                topic = "Inmost",
                category = "Gaming",
                profile = GraphSamplingProfile(popularityMix = 0.9, noveltyMix = 1.0, referenceYear = 2026),
                maxQueries = 8,
                random = Random(77),
            )
            assertEquals(8, queries.size)
            assertAllValid(queries)
            assertTrue(queries.all { it.samplingPath == EntitySamplingPath.BUCKET_FALLBACK })
            assertTrue(queries.all { it.popularityTier == PopularityTierPolicy.MID })
            assertTrue(queries.all { it.noveltyTier == NoveltyTier.FRESH.id })
            assertTrue(queries.all { it.targetEntityId in widenedIds })

            // Widening orders are deterministic and start with the requested tier.
            assertTrue(NoveltyTierPolicy.widenOrder(NoveltyTier.ARCHIVE, 0.0).first() == NoveltyTier.ARCHIVE)
            assertEquals(
                NoveltyTier.MODERN,
                NoveltyTierPolicy.widenOrder(NoveltyTier.ARCHIVE, 0.0)[1],
            )
            assertEquals(
                PopularityTierPolicy.MID,
                PopularityTierPolicy.widenOrder(PopularityTierPolicy.OBSCURE, 0.0)[1],
            )
        }
    }

    @Test
    fun `novelty suffixes are category-valid and preferred where available`() {
        val gamingFresh = NoveltySuffixPolicy.orderedSuffixes(
            domain = "Gaming",
            topic = "catalog one",
            tier = NoveltyTier.FRESH,
            random = Random(1),
        )
        assertTrue(gamingFresh.isNotEmpty())
        assertEquals("gameplay", gamingFresh.first())
        assertTrue(gamingFresh.all { TopicSuffixPolicy.isSuffixAllowed("Gaming", "catalog one", it) })

        val filmArchive = NoveltySuffixPolicy.orderedSuffixes(
            domain = "Film & TV",
            topic = "catalog one",
            tier = NoveltyTier.ARCHIVE,
            random = Random(1),
        )
        assertEquals("documentary", filmArchive.first())
        assertTrue(filmArchive.all { TopicSuffixPolicy.isSuffixAllowed("Film & TV", "catalog one", it) })

        val grid = syntheticGrid()
        try {
            val sampler = EntityGraphSampler(grid.core, Random(8))
            val queries = sampler.generate(
                GraphSamplingProfile(popularityMix = 0.5, noveltyMix = 1.0, referenceYear = 2026),
                count = 140,
                seed = 33,
            )
            assertAllValid(queries)
            val suffixQueries = queries.filter {
                it.templateId.endsWith("_suffix")
            }
            assertTrue("expected suffix variants", suffixQueries.isNotEmpty())
            for (candidate in suffixQueries) {
                val entity = grid.core.entityById(candidate.targetEntityId)!!
                val phrase = EntityQueryGuards.toQueryPhrase(entity.name)
                assertTrue(candidate.query.startsWith("$phrase "))
                val suffix = candidate.query.removePrefix("$phrase ").trim()
                assertTrue(
                    "invalid suffix '$suffix' for ${candidate.query} (${candidate.domain})",
                    TopicSuffixPolicy.isSuffixAllowed(candidate.domain, phrase, suffix),
                )
                assertTrue(QueryMixPolicy.isPlausibleQuery(candidate.query))
                assertTrue(QueryMixPolicy.isKeywordQuery(candidate.query))
            }
        } finally {
            closeGridDrivers()
        }
    }

    @Test
    fun `deterministic reproducibility and indexed bucket plan`() {
        val grid = syntheticGrid()
        try {
            val profile = GraphSamplingProfile(popularityMix = 0.25, noveltyMix = 0.6, referenceYear = 2026)
            val first = EntityGraphSampler(grid.core, Random(9)).generate(profile, count = 60, seed = 1234)
            val second = EntityGraphSampler(grid.core, Random(9)).generate(profile, count = 60, seed = 1234)
            assertTrue(first.isNotEmpty())
            assertEquals(first, second)
            assertAllValid(first)

            val singleKindPlan = grid.core.explainBucketSamplePlan(
                EntityBucketQuery(
                    kinds = listOf(EntityKinds.GAME),
                    minPopularity = 0.0,
                    maxPopularity = 0.25,
                    maxPopularityInclusive = false,
                    minReleaseYear = 2025,
                    maxReleaseYear = 2027,
                ),
            )
            assertTrue("plan=$singleKindPlan", singleKindPlan.any { it.contains("USING INDEX idx_entities_kind_popularity_year") })
            assertTrue("plan=$singleKindPlan", singleKindPlan.none { it.contains("SCAN entities") })

            val allKindPlan = grid.core.explainBucketSamplePlan(
                EntityBucketQuery(
                    kinds = emptyList(),
                    minPopularity = 0.55,
                    maxPopularity = 1.0,
                    maxPopularityInclusive = true,
                    requireNullReleaseYear = true,
                ),
            )
            assertTrue("plan=$allKindPlan", allKindPlan.any { it.contains("idx_entities_popularity_year") })
            assertTrue("plan=$allKindPlan", allKindPlan.none { it.contains("SCAN entities") })
        } finally {
            closeGridDrivers()
        }
    }

    @Test
    fun `seeded hop1 hub is emitted through one-step popularity widening`() {
        val driver = JdbcSqlDriver.inMemory()
        val core = EntityGraphCore(driver)
        core.initialize()
        driver.use {
            val seedId = core.add(
                name = "Alpha Quest",
                kind = EntityKinds.GAME,
                popularity = 0.70,
                releaseYear = 2022,
            )
            val hubId = core.add(
                name = "Hub Studio",
                kind = EntityKinds.CREATOR,
                popularity = 0.30,
                categories = listOf("Games"),
            )
            core.insertRelation(seedId, "developer", hubId, 0.9)
            val sampler = EntityGraphSampler(core, Random(17))
            val queries = sampler.buildQueries(
                topic = "Alpha Quest",
                category = "Gaming",
                profile = GraphSamplingProfile(popularityMix = 0.0, noveltyMix = 0.5, referenceYear = 2026),
                maxQueries = 6,
                random = Random(11),
            )
            assertTrue("expected widened hop1 hub candidates", queries.isNotEmpty())
            assertAllValid(queries)
            val hop1 = queries.filter { it.samplingPath == EntitySamplingPath.HOP1 }
            assertTrue("expected at least one widened hop1 candidate", hop1.isNotEmpty())
            assertTrue(hop1.all { it.hopDepth == 1 && it.targetEntityId == hubId })
            assertTrue(hop1.all { it.seedEntityId == seedId && it.viaPredicate == "developer" })
            assertTrue(hop1.all { it.popularityTier == PopularityTierPolicy.MID })
            assertTrue(hop1.all { it.noveltyTier == NoveltyTier.EVERGREEN.id })
            assertTrue(queries.none { it.samplingPath == EntitySamplingPath.BUCKET_FALLBACK })
        }
    }

    @Test
    fun `connected exact-name alternate seed wins over isolated preferred kind`() {
        val driver = JdbcSqlDriver.inMemory()
        val core = EntityGraphCore(driver)
        core.initialize()
        driver.use {
            val isolatedHistory = core.add(
                name = "World War II",
                kind = EntityKinds.HISTORY,
                popularity = 0.70,
                categories = listOf("History"),
            )
            val bookSeed = core.add(
                name = "World War II",
                kind = EntityKinds.BOOK,
                popularity = 0.30,
                releaseYear = 2006,
                categories = listOf("History"),
            )
            val hubId = core.add(
                name = "War Author",
                kind = EntityKinds.CREATOR,
                popularity = 0.30,
                categories = listOf("Books"),
            )
            val siblingBook = core.add(
                name = "World War II Atlas",
                kind = EntityKinds.BOOK,
                popularity = 0.31,
                releaseYear = 2007,
                categories = listOf("History"),
            )
            core.insertRelation(bookSeed, "author", hubId, 0.9)
            core.insertRelation(siblingBook, "author", hubId, 0.8)

            val sampler = EntityGraphSampler(core, Random(23))
            val queries = sampler.buildQueries(
                topic = "World War II",
                category = "History",
                profile = GraphSamplingProfile(popularityMix = 0.5, noveltyMix = 0.5, referenceYear = 2026),
                maxQueries = 10,
                random = Random(29),
            )
            assertTrue("expected queries from connected exact-name seed", queries.isNotEmpty())
            assertAllValid(queries)
            assertTrue(queries.all { it.seedEntityId == bookSeed })
            assertTrue(queries.none { it.seedEntityId == isolatedHistory })
            assertTrue("expected hop1 hub", queries.any { it.samplingPath == EntitySamplingPath.HOP1 })
            assertTrue("expected hop2 sibling", queries.any { it.samplingPath == EntitySamplingPath.HOP2 })
            assertTrue(
                queries.filter { it.hopDepth == 2 }.all {
                    it.targetEntityId == siblingBook && it.hubEntityId == hubId &&
                        it.viaPredicate == "author"
                },
            )
        }
    }

    @Test
    fun `candidateFilter hook rejects and is respected`() {
        val driver = JdbcSqlDriver.inMemory()
        val core = EntityGraphCore(driver)
        core.initialize()
        driver.use {
            core.add("Inmost", EntityKinds.GAME, popularity = 0.20, releaseYear = 2020)
            (1..12).forEach { i ->
                core.add("Mainstream Game $i", EntityKinds.GAME, popularity = 0.72, releaseYear = 2025)
            }
            var invocations = 0
            val sampler = EntityGraphSampler(core, Random(5))
            val queries = sampler.buildQueries(
                topic = "Inmost",
                category = "Gaming",
                profile = GraphSamplingProfile(popularityMix = 0.9, noveltyMix = 1.0, referenceYear = 2026),
                maxQueries = 6,
                random = Random(55),
                candidateFilter = { candidate ->
                    invocations++
                    candidate.query.split(' ').none { it == "1" }
                },
            )
            assertEquals(6, queries.size)
            assertTrue(invocations > 0)
            assertTrue(queries.none { it.query.split(' ').contains("1") })
            assertAllValid(queries)
        }
    }
}
