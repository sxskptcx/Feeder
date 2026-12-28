package com.example.feeder.graph

import com.example.feeder.discovery.QueryMixPolicy
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import kotlin.random.Random
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

/**
 * Offline host-JVM consecutive-batch test of [EntityGraphBatchPlanner] against the real
 * 402,792-entity seed. Runs 3 consecutive 100-query batches per mode/profile while
 * recording emitted queries into cooldown history, checking cross-batch uniqueness,
 * domain spread, sampling-path shift, 2D profile alignment, validity and latency.
 */
class EntityGraphBatchPlannerRealSeedTest {

    private data class Profile(val popularityMix: Double, val noveltyMix: Double) {
        val label: String get() = String.format(Locale.US, "pop=%.2f,nov=%.2f", popularityMix, noveltyMix)
    }

    private data class ComboRun(
        val mode: String,
        val profile: Profile,
        val batches: List<EntityGraphPlanResult>,
        val latenciesMs: List<Long>,
    )

    @Test
    fun `real seed three consecutive 100 query batches stay unique diverse and profile aligned`() {
        val profiles = listOf(
            Profile(0.15, 0.10),
            Profile(0.85, 0.90),
        )
        val menuTopics = listOf(
            EntityGraphQueryBuilder.QueryTopicSeed("Minecraft", "Gaming"),
            EntityGraphQueryBuilder.QueryTopicSeed("Radiohead", "Music"),
            EntityGraphQueryBuilder.QueryTopicSeed("Breaking Bad", "Film & TV"),
            EntityGraphQueryBuilder.QueryTopicSeed("Naruto", "Film & TV"),
            EntityGraphQueryBuilder.QueryTopicSeed("Dune", "Books & Words"),
        )
        val baseNowMs = 1_800_000_000_000L
        val runs = ArrayList<ComboRun>()

        for (mode in listOf("empty_menu", "seeded_menu")) {
            for ((profileIndex, profile) in profiles.withIndex()) {
                val planner = EntityGraphBatchPlanner(core, Random(3026 + profileIndex * 17))
                val batches = ArrayList<EntityGraphPlanResult>()
                val latencies = ArrayList<Long>()
                for (batch in 0 until 3) {
                    val nowMs = baseNowMs + batch * 60_000L
                    val randomSeed = 9000 + profileIndex * 100 + mode.length * 31 + batch * 7
                    val started = System.nanoTime()
                    val result = planner.plan(
                        profile = GraphSamplingProfile(
                            popularityMix = profile.popularityMix,
                            noveltyMix = profile.noveltyMix,
                            referenceYear = REFERENCE_YEAR,
                        ),
                        targetCount = 100,
                        topics = if (mode == "empty_menu") emptyList() else menuTopics,
                        nowMs = nowMs,
                        random = Random(randomSeed),
                    )
                    val elapsedMs = (System.nanoTime() - started) / 1_000_000L
                    assertEquals("$mode ${profile.label} batch=$batch count", 100, result.candidates.size)
                    for (candidate in result.candidates) {
                        assertValidCandidate(candidate)
                    }
                    assertEquals(
                        "$mode ${profile.label} batch=$batch in-batch unique",
                        100,
                        result.candidates.map { QueryTextKey.of(it.query).normalized }.distinct().size,
                    )
                    batches += result
                    latencies += elapsedMs
                    planner.recordEmitted(result.candidates, nowMs)
                }
                val run = ComboRun(mode, profile, batches, latencies)
                runs += run

                val flat = batches.flatMap { it.candidates }
                val uniqueQueries = flat.map { QueryTextKey.of(it.query).normalized }.distinct().size
                val uniqueTargets = flat.map { it.targetEntityId }.distinct().size
                val entityRepeatRate = (flat.size - uniqueTargets).toDouble() / flat.size
                val uniqueDomains = batches.map { it.stats.countsByDomain.keys.size }
                val maxDomainShares = batches.map { batch ->
                    val maxCount = batch.stats.countsByDomain.values.maxOrNull() ?: 0
                    maxCount.toDouble() / batch.candidates.size
                }
                val pathCounts = batches.map { it.stats.countsBySamplingPath }
                val mediansPop = batches.map { medianPopularity(it.candidates) }
                val mediansYear = batches.map { medianReleaseYear(it.candidates) }
                println(
                    "EntityGraphBatchPlannerRealSeedTest: mode=$mode ${profile.label} " +
                        "uniqueQueries=$uniqueQueries/300 uniqueTargets=$uniqueTargets/300 " +
                        "entityRepeatRate=${String.format(Locale.US, "%.4f", entityRepeatRate)} " +
                        "distinctDomains=$uniqueDomains maxDomainShares=" +
                        maxDomainShares.map { String.format(Locale.US, "%.2f", it) } +
                        " domainCounts=${batches.map { it.stats.countsByDomain }}" +
                        " paths=$pathCounts " +
                        "medianPop=" + mediansPop.map { String.format(Locale.US, "%.3f", it) } +
                        " medianYear=$mediansYear " +
                        "latencyMs=${latencies.map { "${it}ms" }} " +
                        "skippedCooldown=${batches.map { it.stats.skippedCooldown }} " +
                        "skippedDedupe=${batches.map { it.stats.skippedDedupe }} " +
                        "skippedQuota=${batches.map { it.stats.skippedQuota }} " +
                        "relax=${batches.map { it.stats.relaxationStepsUsed }} " +
                        "sample=${batches.last().candidates.take(4).joinToString { it.query }}",
                )

                assertTrue(
                    "$mode ${profile.label} cross-batch unique queries $uniqueQueries/300",
                    uniqueQueries >= 297,
                )
                assertTrue(
                    "$mode ${profile.label} entity repeat rate $entityRepeatRate",
                    entityRepeatRate <= 0.01,
                )
                if (mode == "empty_menu") {
                    batches.forEachIndexed { index, batch ->
                        val missing = GraphDiversityDomains.CORE_EMPTY_MENU_DOMAINS -
                            batch.stats.countsByDomain.keys
                        assertTrue(
                            "empty-menu batch $index missing core domains $missing: ${batch.stats.countsByDomain}",
                            missing.isEmpty(),
                        )
                    }
                } else {
                    assertTrue(
                        "$mode ${profile.label} expected multiple domains per batch: $uniqueDomains",
                        uniqueDomains.all { it >= 4 },
                    )
                }
                assertTrue(
                    "$mode ${profile.label} max domain share $maxDomainShares",
                    maxDomainShares.all { it <= if (mode == "empty_menu") 0.25 else 0.30 },
                )
                assertTrue(
                    "$mode ${profile.label} expected cooldown skips in later batches: " +
                        batches.map { it.stats.skippedCooldown },
                    batches.drop(1).sumOf { it.stats.skippedCooldown } > 0,
                )

                if (mode == "seeded_menu") {
                    val seedPath = batches.map { it.stats.countsBySamplingPath[EntitySamplingPath.SEED] ?: 0 }
                    val fallbackPath = batches.map {
                        it.stats.countsBySamplingPath[EntitySamplingPath.BUCKET_FALLBACK] ?: 0
                    }
                    val nonSeedPath = batches.map { batch ->
                        100 - (batch.stats.countsBySamplingPath[EntitySamplingPath.SEED] ?: 0)
                    }
                    assertTrue("seeded batch 1 should include seed hop: $pathCounts", seedPath[0] > 0)
                    assertTrue("seed hop should drop under cooldown: $seedPath", seedPath[2] < seedPath[0])
                    assertTrue(
                        "exploration share should not shrink: $nonSeedPath",
                        nonSeedPath[2] >= nonSeedPath[0],
                    )
                    assertTrue(
                        "fallback/hop shift expected: seed=$seedPath fallback=$fallbackPath",
                        fallbackPath[2] >= fallbackPath[0],
                    )
                    assertTrue(
                        "expected hop/fallback mix across batches: $pathCounts",
                        batches.sumOf {
                            (it.stats.countsBySamplingPath[EntitySamplingPath.HOP1] ?: 0) +
                                (it.stats.countsBySamplingPath[EntitySamplingPath.HOP2] ?: 0) +
                                (it.stats.countsBySamplingPath[EntitySamplingPath.BUCKET_FALLBACK] ?: 0)
                        } > 0,
                    )
                }
            }
        }

        // 2D profile alignment must survive cooldown, quotas and relaxation.
        for (mode in listOf("empty_menu", "seeded_menu")) {
            val modeRuns = runs.filter { it.mode == mode }
            val low = modeRuns.first { it.profile.popularityMix < 0.5 }
            val high = modeRuns.first { it.profile.popularityMix > 0.5 }
            val lowPops = low.batches.map { medianPopularity(it.candidates) }
            val highPops = high.batches.map { medianPopularity(it.candidates) }
            val lowYears = low.batches.map { medianReleaseYear(it.candidates) }
            val highYears = high.batches.map { medianReleaseYear(it.candidates) }
            assertTrue(
                "$mode low profile popularity medians too high: $lowPops",
                lowPops.all { it < 0.35 },
            )
            assertTrue(
                "$mode high profile popularity medians too low: $highPops",
                highPops.all { it > 0.45 },
            )
            assertTrue(
                "$mode pop medians low=$lowPops high=$highPops",
                lowPops.indices.all { highPops[it] > lowPops[it] + 0.15 },
            )
            assertTrue(
                "$mode low archive median years expected <=2017: $lowYears",
                lowYears.all { it != null && it <= 2017 },
            )
            assertTrue(
                "$mode high fresh median years expected >=2020 under cooldown: $highYears",
                highYears.all { it != null && it >= 2020 },
            )
            assertTrue(
                "$mode median years low=$lowYears high=$highYears",
                lowYears.indices.all {
                    val lowYear = lowYears[it]
                    val highYear = highYears[it]
                    lowYear != null && highYear != null && highYear > lowYear + 5
                },
            )
        }

        val allLatencies = runs.flatMap { it.latenciesMs }
        println(
            "EntityGraphBatchPlannerRealSeedTest: latencies ms per 100 queries " +
                runs.joinToString { run ->
                    "${run.mode}/${run.profile.label}=${run.latenciesMs.joinToString(",") { "${it}ms" }}"
                } +
                " (p50=${allLatencies.sorted()[allLatencies.size / 2]}ms max=${allLatencies.max()}ms; " +
                "db entities=${core.countEntities()} relations=${core.countRelations()})",
        )
        assertTrue(
            "expected every 100-query planned batch under 5000 ms, got ${allLatencies.max()}ms",
            allLatencies.all { it < 5_000L },
        )
    }

    private fun assertValidCandidate(candidate: GraphQueryCandidate) {
        assertTrue("${candidate.query} plausible", QueryMixPolicy.isPlausibleQuery(candidate.query))
        assertTrue("${candidate.query} keyword", QueryMixPolicy.isKeywordQuery(candidate.query))
        val words = candidate.query.split(' ').filter { it.isNotBlank() }
        assertTrue("${candidate.query} words=${words.size}", words.size in 2..4)
        assertFalse("${candidate.query} url", EntityQueryGuards.isUrlOrDomain(candidate.query))
        assertFalse("${candidate.query} code", EntityQueryGuards.looksLikeBareYearOrCode(candidate.query))
        assertFalse(
            "${candidate.query} headline source ${candidate.source}",
            candidate.source in EntityQueryGuards.RAW_HEADLINE_SOURCES,
        )
        assertFalse(
            "${candidate.query} excluded predicate ${candidate.viaPredicate}",
            candidate.viaPredicate in EntityQueryGuards.EXCLUDED_HUB_PREDICATES,
        )
        assertFalse(candidate.query.contains("http"))
        assertFalse(candidate.query.contains("www."))
        assertFalse(candidate.query.contains(".com"))
        assertFalse(candidate.query.contains(".org"))
        assertTrue(candidate.query, candidate.popularityScore in 0.0..1.0)
        assertTrue(candidate.query, candidate.kind.isNotBlank())
        assertTrue(candidate.query, candidate.domain.isNotBlank())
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

    companion object {
        private const val REFERENCE_YEAR = 2026

        private lateinit var dbFile: File
        private lateinit var driver: JdbcSqlDriver
        private lateinit var core: EntityGraphCore

        private fun assetFile(): File {
            var root = File("").absoluteFile
            while (!File(root, "settings.gradle.kts").exists()) {
                val parent = root.parentFile ?: break
                root = parent
            }
            return File(root, "app/src/main/assets/entities_seed.bin")
        }

        private fun medianPopularity(queries: List<GraphQueryCandidate>): Double {
            val values = queries.map { it.popularityScore }.sorted()
            val mid = values.size / 2
            return if (values.size % 2 == 1) values[mid] else (values[mid - 1] + values[mid]) / 2.0
        }

        private fun medianReleaseYear(queries: List<GraphQueryCandidate>): Int? {
            val values = queries.mapNotNull { it.releaseYear }.sorted()
            if (values.isEmpty()) return null
            return values[values.size / 2]
        }

        @JvmStatic
        @BeforeClass
        fun importRealSeedOnce() {
            dbFile = File.createTempFile("feeder_planner_seed_", ".db")
            dbFile.delete()
            File(dbFile.path + "-wal").delete()
            File(dbFile.path + "-shm").delete()
            driver = JdbcSqlDriver.file(dbFile)
            core = EntityGraphCore(driver)
            core.initialize()
            val started = System.nanoTime()
            val result = EntitySeedImporter(core, driver).import(FileInputStream(assetFile()))
            val elapsed = (System.nanoTime() - started) / 1_000_000L
            assertTrue("real seed import failed: $result", result is SeedImportResult.Imported)
            assertTrue(core.countEntities() >= 380_000L)
            println(
                "EntityGraphBatchPlannerRealSeedTest: imported ${core.countEntities()} entities / " +
                    "${core.countRelations()} relations in ${elapsed}ms",
            )
        }

        @JvmStatic
        @AfterClass
        fun closeRealSeed() {
            if (::driver.isInitialized) driver.close()
            if (::dbFile.isInitialized) {
                dbFile.delete()
                File(dbFile.path + "-wal").delete()
                File(dbFile.path + "-shm").delete()
            }
        }
    }
}
