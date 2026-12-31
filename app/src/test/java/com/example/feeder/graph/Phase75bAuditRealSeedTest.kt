package com.example.feeder.graph

import com.example.feeder.discovery.MenuTopicTombstones
import com.example.feeder.discovery.QueryHistoryCodec
import com.example.feeder.discovery.QueryHistoryEntry
import com.example.feeder.discovery.QueryMixPolicy
import com.example.feeder.discovery.SourceFetchPlanPolicy
import com.example.feeder.discovery.SourceQueryRouter
import com.example.feeder.discovery.SourceWeightPolicy
import com.example.feeder.discovery.TopicSuffixPolicy
import com.example.feeder.discovery.normalizeMenuTopic
import com.example.feeder.language.LanguagePolicy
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
import com.example.feeder.discovery.mix
import com.example.feeder.discovery.route
import com.example.feeder.discovery.plan

/**
 * Phase 7.5b real-seed audit: 5 consecutive empty-menu Refeed plans on the
 * b4dfc026 seed (allowedLanguages=["en"]) must have zero exact/near/entity
 * repeats, suffix share <=20% with <=1 suffix per entity, zero broken
 * contractions / mixed-script / NSFW / non-English queries, plus indexed
 * EXPLAIN QUERY PLAN coverage for buckets, sampling, normalized-name lookup
 * and relation traversal.
 */
class Phase75bAuditRealSeedTest {

    @Test
    fun `five consecutive empty menu plans have zero repeats clean queries suffix cap and latency`() {
        val baseNow = 1_805_000_000_000L
        var history: List<QueryHistoryEntry> = emptyList()
        val allDispatched = ArrayList<Pair<QueryHistoryEntry, GraphQueryCandidate?>>()
        val runCounts = ArrayList<Int>()
        val latencies = ArrayList<Long>()
        for (run in 0 until 5) {
            val started = System.nanoTime()
            val now = baseNow + run * 60_000L
            val planner = EntityGraphBatchPlanner(
                core = core,
                random = Random(75100 + run),
                historyEntries = history,
            )
            val plan = planner.plan(
                profile = GraphSamplingProfile(
                    popularityMix = 0.5,
                    noveltyMix = 0.5,
                    referenceYear = REFERENCE_YEAR,
                ),
                targetCount = 100,
                topics = emptyList(),
                nowMs = now,
                random = Random(75200 + run),
                tombstones = MenuTopicTombstones.EMPTY,
            )
            assertEquals("run=${run + 1} plan size", 100, plan.candidates.size)
            val candidateByKey = plan.candidates.associateBy {
                QueryHistoryCodec.normalizedKey(it.query)
            }
            val mix = QueryMixPolicy.mix(
                menu = emptyList(),
                comfort = 0.0,
                formatMix = 0.5,
                count = 100,
                allowedLanguages = listOf("en"),
                random = Random(75300 + run),
                recentEntries = history,
                nowMs = now,
                graphPool = com.example.feeder.discovery.GraphQueryPool(
                    candidates = plan.candidates,
                ),
            )
            val routes = SourceQueryRouter.route(
                queries = mix.queries,
                weights = SourceWeightPolicy.BALANCED,
                available = SourceWeightPolicy.SOURCES.toSet(),
                allowedLanguages = listOf("en"),
                quotaShares = SourceFetchPlanPolicy.FIXED_QUOTAS.mapValues { it.value.toDouble() },
                random = Random(75400 + run),
                menuRotationOffset = run,
                preferDistinctVariants = true,
            ).routes
            val dispatched = ArrayList<Pair<QueryHistoryEntry, GraphQueryCandidate?>>()
            val perPlatform = LinkedHashMap<String, Int>()
            for (source in SourceWeightPolicy.SOURCES) {
                val sourcePlan = SourceFetchPlanPolicy.plan(
                    source = source,
                    quota = SourceFetchPlanPolicy.FIXED_QUOTAS[source] ?: 13,
                    queries = routes[source].orEmpty(),
                    dials = SourceFetchPlanPolicy.FetchDials(
                        allowedLanguages = listOf("en"),
                        timeRange = com.example.feeder.storage.TimeRange.YEAR,
                        timeRangeCutoffMs = now - 365L * 24 * 60 * 60 * 1000L,
                    ),
                    random = Random(75500 + run * 7 + source.hashCode()),
                    recentHistoryEntries = history,
                    nowMs = now,
                )
                perPlatform[source] = sourcePlan.queries.size
                for (query in sourcePlan.queries) {
                    val text = QueryHistoryCodec.cleanQuery(query.text)
                    val key = QueryHistoryCodec.normalizedKey(text)
                    val candidate = candidateByKey[key]
                    val matchedTopic = candidate?.matchedTopic.orEmpty()
                    val entry = QueryHistoryEntry(
                        query = text,
                        lastUsedAtMs = now,
                        seedEntityId = candidate?.seedEntityId ?: query.provenance.seedEntityId,
                        targetEntityId = candidate?.targetEntityId ?: query.provenance.targetEntityId,
                        matchedTopic = matchedTopic,
                        domain = candidate?.domain ?: query.provenance.domain,
                        normalizedKey = key,
                        wireQuery = text,
                        platform = source.uppercase(),
                        normalizedEntityName = normalizeMenuTopic(
                            candidate?.targetEntityName?.ifBlank { candidate.matchedTopic } ?: matchedTopic,
                        ),
                        origin = if (query.reason == QueryMixPolicy.REASON_GRAPH) "graph" else query.reason,
                    )
                    dispatched += entry to candidate
                }
            }
            latencies += (System.nanoTime() - started) / 1_000_000L
            println("Phase75bAuditRealSeedTest run=${run + 1} mix=${mix.queries.size} routes=${routes.mapValues { it.value.size }} plans=$perPlatform")
            // Within-run checks.
            val runKeys = dispatched.map { it.first.normalizedKey }
            assertEquals("within-run exact repeat run=${run + 1}", runKeys.size, runKeys.distinct().size)
            val runNames = dispatched.map { it.first.normalizedEntityName }.filter { it.isNotEmpty() }
            assertEquals("within-run entity-name repeat run=${run + 1}", runNames.size, runNames.distinct().size)
            // Query quality on every wire query actually emitted.
            for ((entry, _) in dispatched) {
                val text = entry.query
                assertTrue(
                    "plausible run=${run + 1} '$text'",
                    QueryMixPolicy.isPlausibleQuery(text),
                )
                assertTrue(
                    "screened run=${run + 1} '$text'",
                    EntityQueryGuards.screenGeneratedQuery(text, listOf("en")),
                )
                assertTrue(
                    "language run=${run + 1} '$text'",
                    LanguagePolicy.allowsText(text, listOf("en")),
                )
                assertFalse("broken contraction '$text'", Regex("\\b[a-z]+ [tsd]\\b").containsMatchIn(text))
                assertFalse("mixed script '$text'", EntityQueryGuards.isMixedScript(text))
                assertFalse("nsfw '$text'", EntityQueryGuards.isNsfwQuery(text))
                assertFalse("non-english '$text'", EntityQueryGuards.looksNonEnglish(text))
                assertFalse("junk '$text'", EntityQueryGuards.isTestOrCodeJunk(text))
                assertFalse("generic homograph '$text'", EntityQueryGuards.isGenericHomographName(text))
            }
            // Suffix share <=20% and <=1 suffix variant per target entity.
            val suffixCandidates = dispatched.mapNotNull { it.second }
                .filter { it.templateId.endsWith("_suffix") }
            val suffixShare = suffixCandidates.size.toDouble() /
                dispatched.size.coerceAtLeast(1).toDouble()
            assertTrue(
                "run=${run + 1} suffix share $suffixShare (${suffixCandidates.size}/${dispatched.size})",
                suffixShare <= 0.20 + 1e-9,
            )
            val suffixPerEntity = suffixCandidates.groupBy { it.targetEntityId }
            assertTrue(
                "run=${run + 1} suffix variants per entity: " +
                    suffixPerEntity.filterValues { it.size > 1 }.mapValues { it.value.map { c -> c.query } },
                suffixPerEntity.values.all { it.size <= 1 },
            )
            // Only dispatched queries enter persisted history.
            history = QueryHistoryCodec.merge(history, dispatched.map { it.first })
            allDispatched += dispatched
            runCounts += dispatched.size
        }
        // Across all five runs: zero exact, near-stem, or same-entity-name repeats.
        val allKeys = allDispatched.map { it.first.normalizedKey }
        assertEquals(allKeys.size, allKeys.distinct().size)
        for (i in allDispatched.indices) {
            val a = QueryTextKey.of(allDispatched[i].first.query)
            for (j in i + 1 until allDispatched.size) {
                val b = QueryTextKey.of(allDispatched[j].first.query)
                assertFalse(
                    "near-stem repeat: '${allDispatched[i].first.query}' / '${allDispatched[j].first.query}'",
                    GraphQueryDedupePolicy.isNearDuplicate(a, b, sameEntity = false),
                )
            }
        }
        val entityGroups = allDispatched
            .map { it.first }
            .filter { it.normalizedEntityName.isNotEmpty() }
            .groupBy { it.normalizedEntityName }
        for ((name, entries) in entityGroups) {
            assertEquals("same entity name across runs: $name", 1, entries.size)
        }
        val sortedLatencies = latencies.sorted()
        val p50 = sortedLatencies[sortedLatencies.size / 2]
        val p95 = sortedLatencies[((sortedLatencies.size - 1) * 95) / 100]
        println(
            "Phase75bAuditRealSeedTest: runs=${runCounts} total=${allDispatched.size} " +
                "suffixShare=${String.format(Locale.US, "%.3f", allDispatched.count { it.second?.templateId?.endsWith("_suffix") == true }.toDouble() / allDispatched.size)} " +
                "latencyMs=$latencies p50=${p50}ms p95=${p95}ms max=${sortedLatencies.last()}ms " +
                "sample=${allDispatched.takeLast(8).joinToString(" | ") { it.first.query }}",
        )
        assertTrue("expected p50 < 2000ms got $p50", p50 < 2_000L)
        assertTrue("expected p95 < 4000ms got $p95", p95 < 4_000L)
        assertTrue("wire dispatch count reasonable: $runCounts", runCounts.sum() >= 300)
    }

    @Test
    fun `every seed source key has an in-app attribution note and CC BY-SA is present`() {
        val manifest = java.util.zip.GZIPInputStream(FileInputStream(assetFile())).use { gzip ->
            gzip.bufferedReader(Charsets.UTF_8).use { reader ->
                reader.readLine()
                val line = reader.readLine()
                assertTrue(line.startsWith("M\t"))
                kotlinx.serialization.json.Json
                    .parseToJsonElement(line.substring(2))
                    .let { it as kotlinx.serialization.json.JsonObject }
            }
        }
        val sourceKeys = LinkedHashSet<String>()
        for (field in listOf("source_breakdown", "raw_source_breakdown")) {
            val obj = manifest[field] as kotlinx.serialization.json.JsonObject
            sourceKeys += obj.keys
        }
        val adapters = com.example.feeder.graph.sync.EntitySourceRegistry.enabledAdapters()
        val adaptersById = adapters.associateBy { it.sourceId }
        for (key in sourceKeys) {
            val adapter = adaptersById[key]
            assertTrue("seed source '$key' missing enabled adapter/attribution", adapter != null)
            assertTrue(
                "seed source '$key' has blank in-app attribution",
                !adapter!!.attributionNote.isNullOrBlank(),
            )
        }
        val notesById = adapters.associate { it.sourceId to it.attributionNote.orEmpty() }
        assertTrue("TVmaze CC BY-SA 4.0 missing", notesById["tvmaze"].orEmpty().contains("CC BY-SA 4.0"))
        assertTrue("Wikipedia CC BY-SA 4.0 missing", notesById["wikipedia"].orEmpty().contains("CC BY-SA 4.0"))
        assertTrue("Wikidata CC0 missing", notesById["wikidata"].orEmpty().contains("CC0"))
        assertTrue("MusicBrainz CC0 missing", notesById["musicbrainz"].orEmpty().contains("CC0"))
        assertTrue("FreeToGame attribution missing", notesById["freetogame"].orEmpty().contains("FreeToGame"))
        // Knowledge database card collects every enabled attribution string.
        val shown = adapters.mapNotNull { it.attributionNote?.trim()?.takeIf(String::isNotEmpty) }.distinct()
        assertTrue(shown.any { it.contains("CC BY-SA 4.0") })
        assertTrue(shown.size >= sourceKeys.size)
    }

    @Test
    fun `explain query plan uses indexes for bucket normalized-name and relation lookups`() {
        val kindBucket = EntityBucketQuery(
            kinds = listOf(EntityKinds.GAME),
            minPopularity = 0.0,
            maxPopularity = 0.25,
            maxPopularityInclusive = false,
            minReleaseYear = REFERENCE_YEAR - 1,
            maxReleaseYear = REFERENCE_YEAR + 1,
        )
        val allKindBucket = EntityBucketQuery(
            kinds = emptyList(),
            minPopularity = 0.55,
            maxPopularity = 1.0,
            maxPopularityInclusive = true,
            requireNullReleaseYear = true,
        )
        val countPlan = core.explainBucketCountPlan(kindBucket)
        val samplePlan = core.explainBucketSamplePlan(kindBucket)
        val allKindCountPlan = core.explainBucketCountPlan(allKindBucket)
        val allKindSamplePlan = core.explainBucketSamplePlan(allKindBucket)
        val namePlan = core.explainNormalizedNameLookupPlan("Minecraft")
        val outgoingPlan = core.explainOutgoingNeighborPlan(listOf("genre", "developer"))
        val siblingPlan = core.explainSiblingByObjectPlan(
            listOf(EntityKinds.GAME),
            listOf("genre"),
        )
        val plans = mapOf(
            "bucket_count_single_kind" to countPlan,
            "bucket_sample_single_kind" to samplePlan,
            "bucket_count_all_kinds" to allKindCountPlan,
            "bucket_sample_all_kinds" to allKindSamplePlan,
            "normalized_name_lookup" to namePlan,
            "outgoing_relation" to outgoingPlan,
            "sibling_relation" to siblingPlan,
        )
        for ((label, plan) in plans) {
            println("Phase75bAuditRealSeedTest explain $label -> ${plan.joinToString(" ; ")}")
            assertTrue("$label empty plan", plan.isNotEmpty())
            assertFalse("$label full table scan: $plan", plan.any { it.contains("SCAN entities") })
            assertFalse("$label full relation scan: $plan", plan.any { it.contains("SCAN relations") })
            assertTrue(
                "$label expected SEARCH/index usage: $plan",
                plan.any { it.contains("USING INDEX") || it.contains("USING COVERING INDEX") || it.contains("USING INTEGER PRIMARY KEY") },
            )
        }
        assertTrue("bucket count single kind plan=$countPlan", countPlan.any { it.contains("idx_entities_kind_popularity_year") })
        assertTrue("bucket sample single kind plan=$samplePlan", samplePlan.any { it.contains("idx_entities_kind_popularity_year") })
        assertTrue("bucket count all kinds plan=$allKindCountPlan", allKindCountPlan.any { it.contains("idx_entities_popularity_year") })
        assertTrue("bucket sample all kinds plan=$allKindSamplePlan", allKindSamplePlan.any { it.contains("idx_entities_popularity_year") })
        assertTrue("normalized name plan=$namePlan", namePlan.any { it.contains("idx_entities_normalized_name") })
        assertTrue("outgoing plan=$outgoingPlan", outgoingPlan.any { it.contains("idx_relations_subject_predicate") })
        assertTrue("sibling plan=$siblingPlan", siblingPlan.any { it.contains("idx_relations_object_predicate") })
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

        @JvmStatic
        @BeforeClass
        fun importRealSeedOnce() {
            dbFile = File.createTempFile("feeder_audit75b_seed_", ".db")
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
            println(
                "Phase75bAuditRealSeedTest: imported ${core.countEntities()} entities / " +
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
