package com.example.feeder.menu

import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.EntityLinker
import com.example.feeder.graph.EntityLinkerConfig
import com.example.feeder.graph.EntityQueryGuards
import com.example.feeder.graph.EntitySeedImporter
import com.example.feeder.graph.EntityTextPolicy
import com.example.feeder.graph.JdbcSqlDriver
import com.example.feeder.graph.SeedImportResult
import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.StoredEatEvent
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

/**
 * Real 402k-seed end-to-end clustering smoke over the fixed 30-eat Cook fixture.
 * Reads `app/src/test/resources/benchmarks/cook_before.json` read-only and never writes `cook_after.json`.
 */
class TopicClusteringRealSeedTest {

    @Test
    fun `real seed clusters all 30 cook fixture eats cleanly under 2s`() {
        val fixture = loadFixture()
        assertEquals(30, fixture.events.size)
        val linker = EntityLinker(core, EntityLinkerConfig(maxResultsPerInput = 4))
        val engine = TopicClusteringEngine()

        // Warm up classes/JIT without changing the measured fixture work.
        engine.cluster(
            events = fixture.events.take(1),
            linker = linker,
            blacklist = fixture.blacklist,
        )

        val started = System.nanoTime()
        val result = engine.cluster(
            events = fixture.events,
            linker = linker,
            blacklist = fixture.blacklist,
        )
        val totalMs = (System.nanoTime() - started).coerceAtLeast(0L) / 1_000_000L

        val table = StringBuilder()
        table.appendLine(
            "TopicClusteringRealSeedTest: 30-eat Cook fixture clusters " +
                "(${result.clusters.size} clusters)",
        )
        table.appendLine(
            "  topic | category | subcategory | support | weight | provenance | sourceEatIds",
        )
        for (cluster in result.clusters) {
            table.appendLine(
                String.format(
                    Locale.US,
                    "  %s | %s | %s | %d | %.2f | %s | %s",
                    cluster.topic,
                    cluster.category,
                    cluster.subcategory ?: "-",
                    cluster.support,
                    cluster.weight,
                    cluster.provenance,
                    cluster.sourceEatIds.joinToString(","),
                ),
            )
        }
        table.appendLine("  diagnostics=${result.diagnostics}")
        table.appendLine(
            String.format(
                Locale.US,
                "TopicClusteringRealSeedTest: end-to-end 4.1+4.2+4.3 in %dms " +
                    "(budget <2000ms), entities=%d",
                totalMs,
                core.countEntities(),
            ),
        )
        print(table)

        assertTrue(
            "expected end-to-end 4.1+4.2+4.3 well under 2000ms, got ${totalMs}ms",
            totalMs < 2_000L,
        )
        assertTrue("expected clusters for fixture", result.clusters.isNotEmpty())

        // Hard blacklist invariant: zero leaks in topics/aliases/subcategories.
        fun tokenize(text: String): List<String> =
            text.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
        for (cluster in result.clusters) {
            val labels = listOfNotNull(cluster.topic, cluster.normalizedTopic, cluster.subcategory) +
                cluster.aliases + cluster.category
            for (label in labels) {
                val tokens = tokenize(label)
                for (blocked in fixture.blacklist.map { it.lowercase() }) {
                    assertFalse(
                        "blacklist '$blocked' leaked in '$label' (cluster ${cluster.topic})",
                        blocked in tokens,
                    )
                }
                assertFalse("URL/domain junk in '$label'", EntityQueryGuards.isUrlOrDomain(label))
                assertFalse("bare year/code junk in '$label'", EntityQueryGuards.looksLikeBareYearOrCode(label))
                assertFalse(
                    "stopword/boilerplate topic junk '$label'",
                    tokens.isNotEmpty() && tokens.all { it in JUNK_TOKENS },
                )
                assertFalse(
                    "edition/boilerplate label junk '$label'",
                    label.lowercase() in JUNK_LABELS,
                )
            }
        }

        // All five duplicate pairs fold into the same cluster and do not inflate support.
        for (group in fixture.duplicateGroups) {
            assertEquals(2, group.size)
            val ids = group.map { title ->
                fixture.events.first { it.title == title }.videoId
            }
            val clusters = result.clusters.filter { cluster ->
                ids.all { it in cluster.sourceEatIds }
            }
            assertEquals(
                "duplicate group $group should fold into exactly one cluster, got $clusters",
                1,
                clusters.size,
            )
        }
        assertEquals(
            "exactly the 5 fixture duplicate groups should collapse",
            5,
            result.diagnostics.mergedDuplicates,
        )
        val aphex = result.clusters.single { cluster ->
            val ids = fixture.duplicateGroups[4].map { title ->
                fixture.events.first { it.title == title }.videoId
            }
            ids.all { it in cluster.sourceEatIds }
        }
        assertEquals("Aphex review + album pair should count as one evidence unit", 1, aphex.support)
        assertEquals(2, aphex.sourceEatIds.size)
        val minecraft = result.clusters.single { it.normalizedTopic == "minecraft" }
        assertEquals("Minecraft", minecraft.topic)
        assertEquals("Gaming", minecraft.category)
        assertEquals(3, minecraft.support)
        assertEquals(4, minecraft.sourceEatIds.size)
        assertTrue(minecraft.sourceEatIds.containsAll(listOf("eat_01", "eat_02", "eat_03", "eat_04")))

        // Tutorial eats are tagged but must not create tutorial/guide topics.
        assertTrue(
            "expected both tutorial eats tagged, got ${result.diagnostics.tutorialEatsTagged}",
            result.diagnostics.tutorialEatsTagged >= 2,
        )
        for (cluster in result.clusters) {
            val labels = listOf(cluster.topic, cluster.normalizedTopic) + cluster.aliases
            for (label in labels) {
                val tokens = tokenize(label)
                assertFalse("tutorial junk topic '$label'", "tutorial" in tokens)
                assertFalse("guide junk topic '$label'", "guide" in tokens)
                assertFalse("how-to junk topic '$label'", label.contains("how to", ignoreCase = true) || "howto" in tokens)
            }
        }
        val elden = result.clusters.single { it.normalizedTopic == "elden ring" }
        assertTrue(elden.sourceEatIds.containsAll(listOf("eat_05", "eat_06")))
        assertEquals(2, elden.support)

        // Expected entity coverage through the 4.1 linker on the same fixture.
        val links = linker.linkEatBatch(fixture.events)
        val linkedNames = links.flatten().map { it.normalizedName }.toMutableSet()
        fun covered(expected: String): Boolean {
            val normalized = EntityTextPolicy.normalizeName(expected)
            return linkedNames.any { actual ->
                actual == normalized || actual.startsWith("$normalized ")
            }
        }
        val missing = fixture.expectedEntities.filterNot(::covered)
        val absentFromSeed = missing.filter { name ->
            core.entitiesByNormalizedName(EntityTextPolicy.normalizeName(name), limit = 1).isEmpty()
        }
        val presentExpected = fixture.expectedEntities.filter { expected ->
            covered(expected) ||
                core.entitiesByNormalizedName(EntityTextPolicy.normalizeName(expected), limit = 1).isNotEmpty()
        }
        val coveredPresent = presentExpected.count(::covered)
        println(
            "TopicClusteringRealSeedTest: expected_entities linked " +
                "$coveredPresent/${presentExpected.size} present " +
                "(seed-absent=$absentFromSeed)",
        )
        assertTrue(
            "expected every seed-present expected entity to be linked, missing=$missing " +
                "present=$presentExpected absent=$absentFromSeed",
            presentExpected.all(::covered),
        )
        assertTrue(
            "expected high expected_entities linked coverage, got $coveredPresent/${presentExpected.size}",
            coveredPresent >= 13 && coveredPresent * 10 >= presentExpected.size * 9,
        )
        assertNotNull(result.clusters.firstOrNull {
            it.normalizedTopic == "king gizzard" ||
                it.normalizedTopic == "king gizzard and the lizard wizard"
        })
    }

    private class Fixture(
        val events: List<StoredEatEvent>,
        val blacklist: List<String>,
        val expectedEntities: List<String>,
        val duplicateGroups: List<List<String>>,
    )

    private fun loadFixture(): Fixture {
        val root = Json.parseToJsonElement(fixtureFile().readText()).jsonObject
        val fixture = root.getValue("fixture").jsonObject
        val events = fixture.getValue("eats").jsonArray.map { element ->
            val obj = element.jsonObject
            val evidence = obj["evidence"]?.jsonObject?.let { ev ->
                EatEvidence(
                    description = ev["description"]?.jsonPrimitive?.content.orEmpty(),
                    tags = ev["tags"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
                    categories = ev["categories"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
                    durationSec = ev["durationSec"]?.jsonPrimitive?.intOrNull ?: 0,
                    language = ev["language"]?.jsonPrimitive?.content.orEmpty(),
                    enrichmentSource = ev["enrichmentSource"]?.jsonPrimitive?.content.orEmpty(),
                )
            }
            StoredEatEvent(
                videoId = obj.getValue("videoId").jsonPrimitive.content,
                platform = obj.getValue("platform").jsonPrimitive.content,
                pageUrl = obj.getValue("pageUrl").jsonPrimitive.content,
                title = obj.getValue("title").jsonPrimitive.content,
                creator = obj.getValue("creator").jsonPrimitive.content,
                timestamp = obj.getValue("timestamp").jsonPrimitive.content.toLong(),
                foodEmoji = obj["foodEmoji"]?.jsonPrimitive?.content.orEmpty(),
                evidence = evidence,
            )
        }
        val blacklist = fixture.getValue("blacklist").jsonArray.map { it.jsonPrimitive.content }
        val expectedEntities = fixture.getValue("expected_entities").jsonArray.map {
            it.jsonObject.getValue("entity").jsonPrimitive.content
        }
        val duplicateGroups = fixture.getValue("duplicate_groups").jsonArray.map { group ->
            group.jsonArray.map { it.jsonPrimitive.content }
        }
        return Fixture(events, blacklist, expectedEntities, duplicateGroups)
    }

    companion object {
        private val JUNK_TOKENS: Set<String> = setOf(
            "tutorial", "tutorials", "guide", "guides", "full", "album", "explained",
            "review", "reviews", "live", "gameplay", "how", "to", "story", "missed",
            "episode", "part", "highlights", "walkthrough", "playthrough", "reaction",
            "trailer", "teaser", "official", "video", "audio",
        )
        private val JUNK_LABELS: Set<String> = setOf(
            "tutorial", "guide", "full album", "album", "explained", "review", "live",
            "gameplay", "how to", "story missed", "the story you missed", "story",
            "episode", "part", "highlights", "walkthrough", "playthrough",
            "official video", "official audio", "music video", "full story",
        )

        private lateinit var dbFile: File
        private lateinit var driver: JdbcSqlDriver
        private lateinit var core: EntityGraphCore

        private fun repoRoot(): File {
            var root = File("").absoluteFile
            while (!File(root, "settings.gradle.kts").exists()) {
                val parent = root.parentFile ?: break
                root = parent
            }
            return root
        }

        private fun fixtureFile(): File = File(repoRoot(), "app/src/test/resources/benchmarks/cook_before.json")

        private fun assetFile(): File =
            File(repoRoot(), "app/src/main/assets/entities_seed.bin")

        @JvmStatic
        @BeforeClass
        fun importRealSeedOnce() {
            dbFile = File.createTempFile("feeder_topic_cluster_seed_", ".db")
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
                "TopicClusteringRealSeedTest: imported ${core.countEntities()} entities / " +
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
