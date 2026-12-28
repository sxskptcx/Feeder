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
 * Offline host-JVM smoke test of the 2D sampler against the real 402,792-entity seed.
 * Generates 100 queries for each of 5 profiles in both empty-menu and seeded-menu modes,
 * checking quantitative bucket separation, query validity and batch latency.
 */
class EntityGraphSamplerRealSeedTest {

    private data class Profile(val popularityMix: Double, val noveltyMix: Double) {
        val label: String get() = String.format(Locale.US, "pop=%.1f,nov=%.1f", popularityMix, noveltyMix)
    }

    private data class RunResult(
        val mode: String,
        val profile: Profile,
        val queries: List<GraphQueryCandidate>,
        val elapsedMs: Long,
    )

    @Test
    fun `real seed two dimensional sampler separates profiles and validates 100 queries per run`() {
        val profiles = listOf(
            Profile(0.1, 0.0),
            Profile(0.1, 0.5),
            Profile(0.1, 1.0),
            Profile(0.9, 0.5),
            Profile(0.9, 1.0),
        )
        val bucketPlan = core.explainBucketSamplePlan(
            EntityBucketQuery(
                kinds = listOf(EntityKinds.GAME),
                minPopularity = 0.0,
                maxPopularity = 0.25,
                maxPopularityInclusive = false,
                minReleaseYear = REFERENCE_YEAR - 1,
                maxReleaseYear = REFERENCE_YEAR + 1,
            ),
        )
        assertTrue("real-seed bucket plan=$bucketPlan", bucketPlan.any { it.contains("idx_entities_kind_popularity_year") })
        assertTrue("real-seed bucket plan=$bucketPlan", bucketPlan.none { it.contains("SCAN entities") })
        val allKindPlan = core.explainBucketSamplePlan(
            EntityBucketQuery(
                kinds = emptyList(),
                minPopularity = 0.55,
                maxPopularity = 1.0,
                maxPopularityInclusive = true,
                requireNullReleaseYear = true,
            ),
        )
        assertTrue("real-seed bucket plan=$allKindPlan", allKindPlan.any { it.contains("idx_entities_popularity_year") })
        assertTrue("real-seed bucket plan=$allKindPlan", allKindPlan.none { it.contains("SCAN entities") })
        val builder = EntityGraphQueryBuilder(core, Random(2026), referenceYear = REFERENCE_YEAR)
        val sampler = EntityGraphSampler(core, builder, Random(0))
        val menuTopics = listOf(
            EntityGraphQueryBuilder.QueryTopicSeed("Minecraft", "Gaming"),
            EntityGraphQueryBuilder.QueryTopicSeed("Radiohead", "Music"),
            EntityGraphQueryBuilder.QueryTopicSeed("Breaking Bad", "Film & TV"),
            EntityGraphQueryBuilder.QueryTopicSeed("Naruto", "Film & TV"),
            EntityGraphQueryBuilder.QueryTopicSeed("Dune", "Books & Words"),
            EntityGraphQueryBuilder.QueryTopicSeed("Gate 88", "Gaming"),
            EntityGraphQueryBuilder.QueryTopicSeed("Inmost", "Gaming"),
        )

        val runs = ArrayList<RunResult>()
        for (mode in listOf("empty_menu", "seeded_menu")) {
            for ((profileIndex, profile) in profiles.withIndex()) {
                val started = System.nanoTime()
                val queries = sampler.buildQueries(
                    topics = if (mode == "empty_menu") emptyList() else menuTopics,
                    profile = GraphSamplingProfile(
                        popularityMix = profile.popularityMix,
                        noveltyMix = profile.noveltyMix,
                        referenceYear = REFERENCE_YEAR,
                    ),
                    maxQueries = 100,
                    random = Random(2026 + profileIndex * 17 + mode.length),
                )
                val elapsedMs = (System.nanoTime() - started) / 1_000_000L
                assertEquals("$mode ${profile.label} query count", 100, queries.size)
                assertEquals("$mode ${profile.label} unique queries", 100, queries.map { it.query }.distinct().size)
                for (candidate in queries) {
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
                    assertFalse(candidate.query, candidate.query.contains("http"))
                    assertFalse(candidate.query, candidate.query.contains("www."))
                    assertFalse(candidate.query, candidate.query.contains(".com"))
                    assertFalse(candidate.query, candidate.query.contains(".org"))
                }
                val result = RunResult(mode, profile, queries, elapsedMs)
                runs += result
                println(
                    "EntityGraphSamplerRealSeedTest: mode=$mode ${profile.label} " +
                        "count=${queries.size} ${elapsedMs}ms " +
                        "medianPop=${String.format(Locale.US, "%.3f", medianPopularity(queries))} " +
                        "medianYear=${medianReleaseYear(queries)} " +
                        "archive=${pct(queries) { it.noveltyTier == NoveltyTier.ARCHIVE.id }}% " +
                        "freshUpcoming=${pct(queries) { it.noveltyTier == NoveltyTier.FRESH.id || it.noveltyTier == NoveltyTier.UPCOMING.id }}% " +
                        "evergreen=${pct(queries) { it.noveltyTier == NoveltyTier.EVERGREEN.id }}% " +
                        "paths=${queries.groupingBy { it.samplingPath }.eachCount()} " +
                        "sample=${queries.take(4).joinToString { it.query }}",
                )
            }
        }

        for (mode in listOf("empty_menu", "seeded_menu")) {
            val byProfile = runs.filter { it.mode == mode }.associateBy { it.profile }
            fun run(pop: Double, nov: Double): RunResult =
                byProfile.getValue(Profile(pop, nov))
            fun archivePct(result: RunResult): Double =
                fraction(result.queries) { it.noveltyTier == NoveltyTier.ARCHIVE.id }
            fun freshPct(result: RunResult): Double =
                fraction(result.queries) {
                    it.noveltyTier == NoveltyTier.FRESH.id || it.noveltyTier == NoveltyTier.UPCOMING.id
                }
            fun evergreenPct(result: RunResult): Double =
                fraction(result.queries) { it.noveltyTier == NoveltyTier.EVERGREEN.id }

            val lowNovZero = run(0.1, 0.0)
            val lowNovHalf = run(0.1, 0.5)
            val lowNovOne = run(0.1, 1.0)
            val highNovHalf = run(0.9, 0.5)
            val highNovOne = run(0.9, 1.0)

            val lowPopMedian = medianPopularity(lowNovHalf.queries)
            val highPopMedian = medianPopularity(highNovHalf.queries)
            val lowPopMedianOne = medianPopularity(lowNovOne.queries)
            val highPopMedianOne = medianPopularity(highNovOne.queries)
            assertTrue(
                "$mode pop median separation at nov=0.5: $lowPopMedian vs $highPopMedian",
                highPopMedian > lowPopMedian + 0.20,
            )
            assertTrue(
                "$mode pop median separation at nov=1.0: $lowPopMedianOne vs $highPopMedianOne",
                highPopMedianOne > lowPopMedianOne + 0.20,
            )
            // Pop 0.1 novelty separation across 0.0 -> 0.5 -> 1.0.
            assertTrue(
                "$mode archive monotonic nov 0/0.5/1: ${archivePct(lowNovZero)}/${archivePct(lowNovHalf)}/${archivePct(lowNovOne)}",
                archivePct(lowNovZero) > archivePct(lowNovHalf) &&
                    archivePct(lowNovHalf) > archivePct(lowNovOne),
            )
            assertTrue(
                "$mode fresh/upcoming monotonic nov 0/0.5/1: ${freshPct(lowNovZero)}/${freshPct(lowNovHalf)}/${freshPct(lowNovOne)}",
                freshPct(lowNovZero) < freshPct(lowNovHalf) && freshPct(lowNovHalf) < freshPct(lowNovOne),
            )
            val yearsLow = listOf(lowNovZero, lowNovHalf, lowNovOne).map { medianReleaseYear(it.queries) }
            val lowYear0 = yearsLow[0]
            val lowYear5 = yearsLow[1]
            val lowYear1 = yearsLow[2]
            assertTrue(
                "$mode median years nov 0/0.5/1: $yearsLow",
                lowYear0 != null && lowYear5 != null && lowYear1 != null &&
                    lowYear0 < lowYear5 && lowYear5 < lowYear1,
            )
            assertTrue("$mode archive at nov=0 too low: ${archivePct(lowNovZero)}", archivePct(lowNovZero) >= 0.65)
            assertTrue("$mode fresh/upcoming at nov=1 too low: ${freshPct(lowNovOne)}", freshPct(lowNovOne) >= 0.65)
            assertTrue("$mode archive at nov=1 too high: ${archivePct(lowNovOne)}", archivePct(lowNovOne) <= 0.05)
            assertTrue("$mode fresh/upcoming at nov=0 too high: ${freshPct(lowNovZero)}", freshPct(lowNovZero) <= 0.10)
            assertTrue(
                "$mode evergreen balanced at nov=0.5: ${evergreenPct(lowNovHalf)} vs ${evergreenPct(lowNovZero)}/${evergreenPct(lowNovOne)}",
                evergreenPct(lowNovHalf) > evergreenPct(lowNovZero) &&
                    evergreenPct(lowNovHalf) > evergreenPct(lowNovOne),
            )

            // Pop 0.9: available novelty profiles 0.5 vs 1.0 must separate the same way.
            assertTrue(
                "$mode archive monotonic pop 0.9: ${archivePct(highNovHalf)} -> ${archivePct(highNovOne)}",
                archivePct(highNovHalf) > archivePct(highNovOne),
            )
            assertTrue(
                "$mode fresh/upcoming monotonic pop 0.9: ${freshPct(highNovHalf)} -> ${freshPct(highNovOne)}",
                freshPct(highNovHalf) < freshPct(highNovOne),
            )
            val yearsHigh = listOf(highNovHalf, highNovOne).map { medianReleaseYear(it.queries) }
            val highYear5 = yearsHigh[0]
            val highYear1 = yearsHigh[1]
            assertTrue(
                "$mode median years pop 0.9 nov 0.5/1: $yearsHigh",
                highYear5 != null && highYear1 != null && highYear5 < highYear1,
            )
            assertTrue("$mode fresh/upcoming at pop 0.9 nov=1 too low: ${freshPct(highNovOne)}", freshPct(highNovOne) >= 0.65)
            assertTrue("$mode archive at pop 0.9 nov=1 too high: ${archivePct(highNovOne)}", archivePct(highNovOne) <= 0.05)
            assertTrue(
                "$mode evergreen balanced pop 0.9: ${evergreenPct(highNovHalf)} vs ${evergreenPct(highNovOne)}",
                evergreenPct(highNovHalf) > evergreenPct(highNovOne),
            )
        }

        val latencies = runs.map { it.elapsedMs }
        println(
            "EntityGraphSamplerRealSeedTest: latencies ms per 100 queries " +
                runs.joinToString { "${it.mode}/${it.profile.label}=${it.elapsedMs}ms" } +
                " (p50=${latencies.sorted()[latencies.size / 2]}ms max=${latencies.max()}ms; " +
                "db entities=${core.countEntities()} relations=${core.countRelations()})",
        )
        assertTrue("expected every 100-query batch under 5000 ms, got ${latencies.max()}ms", latencies.all { it < 5_000L })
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

        private fun fraction(
            queries: List<GraphQueryCandidate>,
            predicate: (GraphQueryCandidate) -> Boolean,
        ): Double = queries.count(predicate).toDouble() / queries.size.coerceAtLeast(1)

        private fun pct(
            queries: List<GraphQueryCandidate>,
            predicate: (GraphQueryCandidate) -> Boolean,
        ): String = String.format(Locale.US, "%.1f", fraction(queries, predicate) * 100.0)

        @JvmStatic
        @BeforeClass
        fun importRealSeedOnce() {
            dbFile = File.createTempFile("feeder_sampler_seed_", ".db")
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
                "EntityGraphSamplerRealSeedTest: imported ${core.countEntities()} entities / " +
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
