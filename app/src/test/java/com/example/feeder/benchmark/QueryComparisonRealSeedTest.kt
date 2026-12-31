package com.example.feeder.benchmark

import com.example.feeder.discovery.QueryMixPolicy
import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.EntityQueryGuards
import com.example.feeder.graph.EntitySamplingPath
import com.example.feeder.graph.JdbcSqlDriver
import com.example.feeder.graph.SeedImportResult
import com.example.feeder.graph.EntitySeedImporter
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale

/**
 * Phase 3.5: real-seed before/after query comparison.
 *
 * Imports the 402,792-entity seed into a temporary host sqlite-jdbc database once,
 * keeps the pure `graphPool = null` baseline untouched, runs the five Phase 0
 * profiles through the graph planner + mix + router, runs the supplemental
 * novelty sweep, and (when `-Dfeeder.comparison.out=...` is supplied) writes
 * `queries_after.json`.
 */
class QueryComparisonRealSeedTest {

    @Test
    fun `real seed after profiles beat phase zero and novelty sweep stays accurate`() {
        val harness = QueryComparisonHarness
        val afterRaw = harness.runAfterProfiles(realCore)
        val sweepRaw = harness.runNoveltySweep(realCore)
        val (beforeQueries, beforeByProfile) = harness.runPureProfiles()
        val phase1ByProfile = harness.loadPhase1Queries(projectRoot())
        val afterByProfile = afterRaw.associate { it.profile.name to it.queries }

        val phase1Ordered = QueryBenchmarkHarness.profiles().associate { profile ->
            profile.name to phase1ByProfile.getValue(profile.name)
        }
        val allTexts = beforeQueries.map { it.text } +
            phase1Ordered.values.flatten().map { it.text } +
            afterRaw.flatMap { run -> run.queries.map { it.text } } +
            sweepRaw.flatMap { run -> run.queries.map { it.text } }
        val matcher = QueryComparisonHarness.EntityMatcher.load(
            driver = realDriver,
            queries = allTexts,
            referenceYear = harness.REFERENCE_YEAR,
        )
        val after = afterRaw.map { harness.withMetrics(it, matcher) }
        val sweep = sweepRaw.map { harness.withMetrics(it, matcher) }

        val deterministicProfile = QueryBenchmarkHarness.profiles().first {
            it.name == "gaming_music_menu"
        }
        val deterministicRerun = harness.runAfter(
            profile = deterministicProfile,
            core = realCore,
            noveltyMix = harness.GRAPH_NOVELTY_MIX,
            referenceYear = harness.REFERENCE_YEAR,
            nowMs = harness.FIXED_NOW_MS,
            planRandomSeed = deterministicProfile.seed + 3_500,
            mixRandomSeed = deterministicProfile.seed,
            routingRandomSeed = deterministicProfile.seed + 17,
        )
        val deterministicOriginal = afterRaw.first {
            it.profile.name == deterministicProfile.name
        }
        assertEquals(
            "same seeds must reproduce identical queries + provenance",
            deterministicOriginal.queries,
            deterministicRerun.queries,
        )
        assertEquals(
            deterministicOriginal.samplingPathCounts,
            deterministicRerun.samplingPathCounts,
        )

        val profiles = QueryBenchmarkHarness.profiles()
        val beforeAggregate = harness.aggregateMetrics(
            profiles,
            beforeQueries,
            matcher,
            harness.REFERENCE_YEAR,
        )
        val afterAggregate = harness.aggregateMetrics(
            profiles,
            after.flatMap { it.queries },
            matcher,
            harness.REFERENCE_YEAR,
        )

        // Print concise evidence for the report + tests.
        println(
            "QueryComparison: before aggregate " +
                "specific=${beforeAggregate["specific_entity_query_pct"]}% " +
                "obscure=${beforeAggregate["obscure_long_tail_pct"]}% " +
                "strict2to4=${beforeAggregate["strict_2_to_4_valid_pct"]}% " +
                "junk=${beforeAggregate["junk_pct"]}%",
        )
        println(
            "QueryComparison: after aggregate " +
                "specific=${afterAggregate["specific_entity_query_pct"]}% " +
                "obscure=${afterAggregate["obscure_long_tail_pct"]}% " +
                "strict2to4=${afterAggregate["strict_2_to_4_valid_pct"]}% " +
                "junk=${afterAggregate["junk_pct"]}%",
        )
        for (run in after) {
            val m = run.metrics
            println(
                "QueryComparison: profile=${run.profile.name} " +
                    "distinct=${m["distinctness_pct"]} " +
                    "plausible=${m["plausible_pct"]} " +
                    "keyword=${m["keyword_2_to_4_valid_pct"]} " +
                    "strict=${m["strict_2_to_4_valid_pct"]} " +
                    "specific=${m["specific_entity_query_pct"]} " +
                    "distinctEntities=${m["specific_entity_distinct_count"]} " +
                    "obscure=${m["obscure_long_tail_pct"]} " +
                    "graphObscure=${m["graph_obscure_long_tail_pct"]} " +
                    "graph=${run.samplingPathCounts} " +
                    "poolPaths=${run.pool.stats?.countsBySamplingPath} " +
                    "seeds=${run.pool.seedTopics.map { it.topic }} " +
                    "hops=${run.hopDepthCounts} " +
                    "fallback=${m["raw_headline_source_pct"]}/${m["noisy_hub_predicate_pct"]} " +
                    "graphNovelty=${m["graph_novelty"]} " +
                    "timing=${run.totalGenerationMs}ms(plan ${run.pool.elapsedMs}ms)",
            )
        }
        for (run in sweep) {
            val m = run.metrics
            val novelty = m["graph_novelty"] as Map<*, *>
            println(
                "QueryComparison: sweep profile=${run.profile.name} " +
                    "nov=${run.noveltyMix} " +
                    "archive=${novelty["archive_pct"]} " +
                    "modern=${novelty["modern_pct"]} " +
                    "freshUpcoming=${novelty["fresh_plus_upcoming_pct"]} " +
                    "evergreen=${novelty["evergreen_pct"]} " +
                    "farFuture=${m["graph_far_future_count"]} " +
                    "medianYear=${novelty["median_release_year"]} " +
                    "specific=${m["specific_entity_query_pct"]} " +
                    "paths=${run.pool.stats?.countsBySamplingPath}",
            )
        }

        for (run in after) {
            assertEquals("${run.profile.name} count", 100, run.queries.size)
            assertEquals(
                "${run.profile.name} distinct texts",
                100,
                run.queries.map { it.text.lowercase() }.distinct().size,
            )
            assertEquals(0.0, run.metrics["junk_pct"] as Double, 1e-9)
            assertEquals(0.0, run.metrics["raw_headline_source_pct"] as Double, 1e-9)
            assertEquals(0.0, run.metrics["noisy_hub_predicate_pct"] as Double, 1e-9)
            for (q in run.queries) {
                assertTrue("${q.text} plausible", QueryMixPolicy.isPlausibleQuery(q.text))
                assertFalse("${q.text} URL/domain", EntityQueryGuards.isUrlOrDomain(q.text))
                if (q.provenance.source == QueryMixPolicy.QueryProvenance.GRAPH) {
                    assertTrue("${q.text} keyword", QueryMixPolicy.isKeywordQuery(q.text))
                    val words = q.text.split(' ').filter { it.isNotBlank() }
                    assertTrue("${q.text} words=${words.size}", words.size in 2..4)
                    val candidate = q.candidate
                    assertTrue("${q.text} missing candidate provenance", candidate != null)
                    assertFalse(
                        "${q.text} raw headline source ${candidate!!.source}",
                        candidate.source in EntityQueryGuards.RAW_HEADLINE_SOURCES,
                    )
                    assertFalse(
                        "${q.text} noisy hub ${candidate.viaPredicate}",
                        candidate.viaPredicate in EntityQueryGuards.EXCLUDED_HUB_PREDICATES,
                    )
                    assertTrue("${q.text} popularity", candidate.popularityScore in 0.0..1.0)
                    val path = q.provenance.samplingPath
                    if (path == EntitySamplingPath.HOP1) {
                        assertEquals("${q.text} hop1 depth", 1, q.provenance.hopDepth)
                        assertTrue("${q.text} hop1 hub", q.provenance.hubEntityId != 0L)
                        assertTrue(
                            "${q.text} hop1 seed!=target",
                            q.provenance.seedEntityId != q.provenance.targetEntityId,
                        )
                        assertTrue(
                            "${q.text} hop1 predicate ${q.provenance.viaPredicate}",
                            q.provenance.viaPredicate in EntityQueryGuards.HIGH_SIGNAL_PREDICATES,
                        )
                    }
                    if (path == EntitySamplingPath.HOP2) {
                        assertEquals("${q.text} hop2 depth", 2, q.provenance.hopDepth)
                        assertTrue("${q.text} hop2 hub", q.provenance.hubEntityId != 0L)
                        assertTrue(
                            "${q.text} hop2 target!=seed",
                            q.provenance.targetEntityId != q.provenance.seedEntityId,
                        )
                        assertTrue(
                            "${q.text} hop2 target!=hub",
                            q.provenance.targetEntityId != q.provenance.hubEntityId,
                        )
                        assertTrue(
                            "${q.text} hop2 predicate ${q.provenance.viaPredicate}",
                            q.provenance.viaPredicate in EntityQueryGuards.HIGH_SIGNAL_PREDICATES,
                        )
                    }
                }
            }
            if (run.profile.menu.isNotEmpty()) {
                val hop1 = run.samplingPathCounts[EntitySamplingPath.HOP1] ?: 0
                val hop2 = run.samplingPathCounts[EntitySamplingPath.HOP2] ?: 0
                println("QueryComparison: seeded ${run.profile.name} hop1=$hop1 hop2=$hop2")
                assertTrue("${run.profile.name} expected genuine hop1", hop1 > 0)
                assertTrue("${run.profile.name} expected genuine hop2 sibling", hop2 > 0)
            }
        }

        assertTrue(
            "specific entity ratio must beat Phase 0: before=${beforeAggregate["specific_entity_query_pct"]} " +
                "after=${afterAggregate["specific_entity_query_pct"]}",
            (afterAggregate["specific_entity_query_pct"] as Double) >
                (beforeAggregate["specific_entity_query_pct"] as Double),
        )
        assertTrue(
            "obscure long-tail coverage must beat Phase 0: before=${beforeAggregate["obscure_long_tail_pct"]} " +
                "after=${afterAggregate["obscure_long_tail_pct"]}",
            (afterAggregate["obscure_long_tail_pct"] as Double) >
                (beforeAggregate["obscure_long_tail_pct"] as Double),
        )
        assertTrue(
            "2-4 word naturalness must beat Phase 0: before=${beforeAggregate["strict_2_to_4_valid_pct"]} " +
                "after=${afterAggregate["strict_2_to_4_valid_pct"]}",
            (afterAggregate["strict_2_to_4_valid_pct"] as Double) >
                (beforeAggregate["strict_2_to_4_valid_pct"] as Double),
        )

        val sweepByKey = sweep.associateBy { it.profile.name to it.noveltyMix }
        for (profileName in listOf("empty_menu", "gaming_music_menu")) {
            fun novelty(nov: Double): Map<*, *> =
                sweepByKey.getValue(profileName to nov).metrics.getValue("graph_novelty") as Map<*, *>
            val archive0 = novelty(0.0)["archive_pct"] as Double
            val archive5 = novelty(0.5)["archive_pct"] as Double
            val archive1 = novelty(1.0)["archive_pct"] as Double
            val fresh0 = novelty(0.0)["fresh_plus_upcoming_pct"] as Double
            val fresh5 = novelty(0.5)["fresh_plus_upcoming_pct"] as Double
            val fresh1 = novelty(1.0)["fresh_plus_upcoming_pct"] as Double
            assertTrue(
                "$profileName archive novelty 0>0.5>1: $archive0/$archive5/$archive1",
                archive0 > archive5 && archive5 > archive1,
            )
            assertTrue(
                "$profileName fresh+upcoming novelty 0<0.5<1: $fresh0/$fresh5/$fresh1",
                fresh0 < fresh5 && fresh5 < fresh1,
            )
            for (nov in listOf(0.0, 0.5, 1.0)) {
                val m = sweepByKey.getValue(profileName to nov).metrics
                assertEquals("$profileName nov=$nov far future", 0, m["graph_far_future_count"])
                assertEquals("$profileName nov=$nov junk", 0.0, m["junk_pct"] as Double, 1e-9)
            }
        }

        val out = System.getProperty("feeder.comparison.out").orEmpty()
        if (out.isNotBlank()) {
            val json = harness.toJson(
                root = projectRoot(),
                seedEntities = realEntities,
                seedRelations = realRelations,
                afterRuns = after,
                noveltyRuns = sweep,
                beforeQueries = beforeQueries,
                beforeByProfile = beforeByProfile,
                phase1ByProfile = phase1ByProfile,
                afterByProfile = afterByProfile,
                matcher = matcher,
                seedAssetSha256 = sha256(assetFile()),
            )
            val target = if (File(out).isAbsolute) {
                File(out)
            } else {
                File(projectRoot(), out)
            }
            target.parentFile?.mkdirs()
            target.writeText(json + "\n")
            println(
                "QueryComparison: wrote ${target.relativeTo(projectRoot())} " +
                    "(${target.length()} bytes)",
            )
        }
    }

    @Test
    fun `pure graphPool null benchmark stays byte compatible with captured baseline and phase one`() {
        val expected = QueryBenchmarkHarness.runAll()
        val profiles = QueryBenchmarkHarness.profiles()
        val phase1 = QueryComparisonHarness.loadPhase1Queries(projectRoot())
        for (result in expected) {
            val capturedBefore = capturedQueries("queries_before.json", result.profile.name)
            val capturedPhase1 = benchQueryEntries(phase1.getValue(result.profile.name))
            assertEquals(
                "${result.profile.name} queries_phase1 must equal captured baseline",
                capturedBefore,
                capturedPhase1,
            )
            assertEquals(
                "${result.profile.name} pure graphPool=null output must equal baseline",
                capturedBefore,
                generatedQueryEntries(result.queries),
            )
        }
        assertEquals(5, profiles.size)
    }

    private fun benchQueryEntries(queries: List<QueryComparisonHarness.BenchQuery>): List<String> =
        queries.map { q ->
            String.format(
                Locale.US,
                "%s|%s|%.6f|%s|%s",
                q.text,
                q.reason,
                q.weight,
                q.menuItem,
                q.routedSources.joinToString(","),
            )
        }

    private fun generatedQueryEntries(queries: List<QueryBenchmarkHarness.GeneratedQuery>): List<String> =
        queries.map { q ->
            String.format(
                Locale.US,
                "%s|%s|%.6f|%s|%s",
                q.text,
                q.reason,
                q.weight,
                q.menuItem,
                q.routedSources.joinToString(","),
            )
        }

    private fun capturedQueries(fileName: String, profileName: String): List<String> {
        val file = File(projectRoot(), "app/src/test/resources/benchmarks/$fileName")
        val root = kotlinx.serialization.json.Json.parseToJsonElement(file.readText())
            .jsonObject
        val profile = root.getValue("profiles").jsonArray
            .map { it.jsonObject }
            .first { it.getValue("name").jsonPrimitive.content == profileName }
        return profile.getValue("queries").jsonArray.map { element ->
            val q = element.jsonObject
            String.format(
                Locale.US,
                "%s|%s|%.6f|%s|%s",
                q.getValue("text").jsonPrimitive.content,
                q.getValue("reason").jsonPrimitive.content,
                q.getValue("weight").jsonPrimitive.content.toDouble(),
                q.getValue("menuItem").jsonPrimitive.content,
                q.getValue("routedSources").jsonArray.joinToString(",") {
                    it.jsonPrimitive.content
                },
            )
        }
    }

    companion object {
        private lateinit var dbFile: File
        private lateinit var realDriver: JdbcSqlDriver
        private lateinit var realCore: EntityGraphCore
        private var realEntities: Long = 0L
        private var realRelations: Long = 0L

        private fun projectRoot(): File {
            var root = File("").absoluteFile
            while (!File(root, "settings.gradle.kts").exists()) {
                val parent = root.parentFile ?: break
                root = parent
            }
            return root
        }

        private fun assetFile(): File =
            File(projectRoot(), "app/src/main/assets/entities_seed.bin")

        private fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        @JvmStatic
        @BeforeClass
        fun importRealSeedOnce() {
            dbFile = File.createTempFile("feeder_comparison_seed_", ".db")
            dbFile.delete()
            File(dbFile.path + "-wal").delete()
            File(dbFile.path + "-shm").delete()
            realDriver = JdbcSqlDriver.file(dbFile)
            realCore = EntityGraphCore(realDriver)
            realCore.initialize()
            val started = System.nanoTime()
            val result = EntitySeedImporter(realCore, realDriver)
                .import(FileInputStream(assetFile()))
            val elapsed = (System.nanoTime() - started) / 1_000_000L
            assertTrue("real seed import failed: $result", result is SeedImportResult.Imported)
            realEntities = realCore.countEntities()
            realRelations = realCore.countRelations()
            println(
                "QueryComparisonRealSeedTest: imported $realEntities entities / " +
                    "$realRelations relations in ${elapsed}ms",
            )
        }

        @JvmStatic
        @AfterClass
        fun closeRealSeed() {
            if (::realDriver.isInitialized) realDriver.close()
            if (::dbFile.isInitialized) {
                dbFile.delete()
                File(dbFile.path + "-wal").delete()
                File(dbFile.path + "-shm").delete()
            }
        }
    }
}
