package com.example.feeder.graph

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
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

/**
 * Real 402,792-entity seed test for [EntityLinker] over the fixed 30-eat Cook fixture.
 * Reads `app/src/test/resources/benchmarks/cook_before.json` read-only (never writes `cook_after.json`; that
 * belongs to slice 4.7) and prints per-eat top links plus total batch latency.
 */
class EntityLinkerRealSeedTest {

    @Test
    fun `real seed links all 30 cook fixture eats sensibly without junk and under 2s`() {
        val events = loadFixtureEvents()
        assertEquals(30, events.size)
        val inputs = events.map { EntityLinkInput.fromEat(it) }
        val linker = EntityLinker(
            core,
            EntityLinkerConfig(maxResultsPerInput = 4),
        )

        val started = System.nanoTime()
        val results = linker.linkBatch(inputs)
        val totalMs = ((System.nanoTime() - started).coerceAtLeast(0L) / 1_000_000L)

        assertEquals(30, results.size)

        val table = StringBuilder()
        table.appendLine("EntityLinkerRealSeedTest: 30-eat Cook fixture top links")
        for ((event, links) in events.zip(results)) {
            val rendered = links.joinToString("; ") { link ->
                String.format(
                    Locale.US,
                    "%s[%s/%s %s span='%s' %.2f]",
                    link.name,
                    link.kind,
                    link.domain,
                    link.matchType,
                    link.matchedSpan,
                    link.confidence,
                )
            }.ifEmpty { "<no link>" }
            table.appendLine("  ${event.videoId}: \"${event.title}\" -> $rendered")
        }
        table.appendLine(
            String.format(
                Locale.US,
                "EntityLinkerRealSeedTest: 30 eats linked in %dms (budget 2000ms), " +
                    "links=%d, db=%d entities",
                totalMs,
                results.sumOf { it.size },
                core.countEntities(),
            ),
        )
        print(table)

        assertTrue(
            "expected 30-eat batch linking well under 2000ms, got ${totalMs}ms",
            totalMs < 2_000L,
        )

        val byId = events.map { it.videoId }.zip(results).toMap()

        fun assertTop(id: String, expectedKind: String, normalized: String? = null) {
            val links = byId.getValue(id)
            assertTrue("expected non-empty links for $id", links.isNotEmpty())
            val first = links.first()
            assertEquals("top kind for $id (got $links)", expectedKind, first.kind)
            if (normalized != null) {
                assertEquals("top normalized name for $id (got $links)", normalized, first.normalizedName)
            }
        }

        // Known games / indie games present in the 402k seed.
        assertTop("eat_01", EntityKinds.GAME, "minecraft")
        assertTop("eat_02", EntityKinds.GAME, "minecraft")
        assertTop("eat_03", EntityKinds.GAME, "minecraft")
        assertTop("eat_04", EntityKinds.GAME, "minecraft")
        assertTop("eat_05", EntityKinds.GAME, "elden ring")
        assertTop("eat_06", EntityKinds.GAME, "elden ring")
        assertTop("eat_07", EntityKinds.GAME, "hades ii")
        assertTop("eat_08", EntityKinds.GAME, "hades ii")
        assertTop("eat_09", EntityKinds.GAME, "stardew valley")
        assertTop("eat_10", EntityKinds.GAME, "baldur s gate 3")
        assertTop("eat_11", EntityKinds.GAME, "signalis")
        assertTop("eat_12", EntityKinds.GAME, "signalis")
        assertTop("eat_13", EntityKinds.GAME, "outer wilds")
        assertTop("eat_14", EntityKinds.GAME, "outer wilds")
        assertTop("eat_15", EntityKinds.GAME)
        assertTrue(
            "expected Disco Elysium game link, got ${byId.getValue("eat_15")}",
            byId.getValue("eat_15").first().normalizedName.contains("disco elysium"),
        )
        assertTop("eat_16", EntityKinds.GAME, "tunic")
        assertTop("eat_18", EntityKinds.GAME, "celeste")
        assertTop("eat_28", EntityKinds.GAME, "fortnite")
        assertTop("eat_29", EntityKinds.GAME, "fortnite")

        // Music artists and album releases present in the seed (underground artists via albums
        // where the seed only carries the release, e.g. Space 1.8 / Through the Looking Glass).
        fun assertContains(id: String, expectedKind: String, normalized: String) {
            val links = byId.getValue(id)
            assertTrue(
                "expected $id to include $normalized[$expectedKind], got $links",
                links.any { it.kind == expectedKind && it.normalizedName == normalized },
            )
        }
        assertContains("eat_21", EntityKinds.MUSIC_ARTIST, "aphex twin")
        assertContains("eat_22", EntityKinds.MUSIC_ARTIST, "aphex twin")
        assertTop("eat_23", EntityKinds.ALBUM, "space 1 8")
        assertTop("eat_24", EntityKinds.ALBUM, "through the looking glass")
        assertContains("eat_25", EntityKinds.MUSIC_ARTIST, "king gizzard and the lizard wizard")
        assertContains("eat_26", EntityKinds.MUSIC_ARTIST, "brian eno")

        // Longest-span subsumption and exact-name boost over variants.
        for (id in listOf("eat_05", "eat_06")) {
            val links = byId.getValue(id)
            assertTrue("Elden Ring must suppress bare Ring for $id: $links", links.none { it.normalizedName == "ring" })
        }
        for ((id, links) in events.map { it.videoId }.zip(results)) {
            for (link in links) {
                assertFalse("raw headline entity leaked into $id: $link", link.source in EntityQueryGuards.RAW_HEADLINE_SOURCES)
                assertFalse("URL/domain entity leaked into $id: $link", EntityQueryGuards.isUrlOrDomain(link.name))
                assertFalse("bare year/code entity leaked into $id: $link", EntityQueryGuards.looksLikeBareYearOrCode(link.name))
                assertTrue("confidence out of bounds for $id: $link", link.confidence in 0.0..0.99)
                assertTrue("blank span/name for $id: $link", link.matchedSpan.isNotBlank() && link.normalizedName.isNotBlank())
                val spanWords = link.matchedSpan.split(' ').filter { it.isNotBlank() }
                assertTrue("span longer than 5 words for $id: $link", spanWords.size in 1..5)
                assertFalse("junk span for $id: $link", link.matchedSpan in JUNK_SPANS)
                assertFalse("junk normalized entity for $id: $link", link.normalizedName in JUNK_ENTITIES)
                val lowerSpan = link.matchedSpan.lowercase()
                assertFalse("url fragment in span for $id: $link", lowerSpan.contains("http") || lowerSpan.contains("www"))
                assertFalse("domain fragment in span for $id: $link", lowerSpan.contains(".com") || lowerSpan.contains(".org"))
            }
        }
        assertTrue(
            "no eat should link MinecraftEdu or Chapterhouse Dune",
            results.flatten().none { it.normalizedName == "minecraftedu" || it.normalizedName == "chapterhouse dune" },
        )
    }

    private fun loadFixtureEvents(): List<StoredEatEvent> {
        val root = Json.parseToJsonElement(fixtureFile().readText()).jsonObject
        val eats = root.getValue("fixture").jsonObject.getValue("eats").jsonArray
        return eats.map { element ->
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
    }

    companion object {
        private val JUNK_SPANS: Set<String> = setOf(
            "official video", "gameplay", "tutorial", "full album", "album", "review",
            "trailer", "story", "news", "update", "highlights", "boss fight", "no hit",
            "full story", "world record", "speedrun", "full episode", "part 2",
            "storytime", "ambient", "music", "music video", "official audio",
        )
        private val JUNK_ENTITIES: Set<String> = setOf(
            "the", "how", "new", "live", "game", "music", "tutorial", "ring",
            "official video", "gameplay", "review", "trailer", "2024",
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

        private fun fixtureFile(): File =
            File(repoRoot(), "app/src/test/resources/benchmarks/cook_before.json")

        private fun assetFile(): File =
            File(repoRoot(), "app/src/main/assets/entities_seed.bin")

        @JvmStatic
        @BeforeClass
        fun importRealSeedOnce() {
            dbFile = File.createTempFile("feeder_entity_linker_seed_", ".db")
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
                "EntityLinkerRealSeedTest: imported ${core.countEntities()} entities / " +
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
