package com.example.feeder.menu

import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.EntitySeedImporter
import com.example.feeder.graph.JdbcSqlDriver
import com.example.feeder.graph.SeedImportResult
import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

/**
 * Real 402k-seed AutoCook smoke over the fixed 30-eat Cook fixture.
 * Reads `app/src/test/resources/benchmarks/cook_before.json` read-only and never writes
 * `cook_after.json` or any other benchmark artifact.
 */
class AutoCookServiceRealSeedTest {

    @Test
    fun `real seed AutoCook proposal apply undo is deterministic and under 2s`() = runBlocking {
        val fixtureBytesBefore = fixtureFile().readBytes()
        val fixture = loadFixture()
        assertEquals(30, fixture.events.size)

        val initialMenu = StoredUserProfile(
            menuItems = listOf(
                StoredMenuItem(
                    id = "user_mc",
                    topic = "Minecraft",
                    weight = 0.9,
                    source = "USER",
                    aliases = listOf("My Blocks"),
                    category = "My Games",
                    categorySource = MenuPolicy.CATEGORY_SOURCE_USER,
                    subcategory = "Sandbox",
                    support = 4,
                    locked = true,
                ),
                StoredMenuItem(
                    id = "ai_legacy_elden",
                    topic = "Elden Ring",
                    weight = 0.75,
                    source = "AI",
                    locked = true,
                    category = "My Souls",
                    categorySource = MenuPolicy.CATEGORY_SOURCE_USER,
                    subcategory = "Bosses",
                    support = 2,
                ),
            ),
        )

        // Warm up JIT/classes without touching the measured fixture state.
        val warmStore = CookStateStore(MemoryCookKeyValueStore())
        val warmService = AutoCookService(
            menuReader = { StoredUserProfile() },
            menuWriter = {},
            eatReader = { emptyList() },
            blacklistReader = { emptyList() },
            graphProvider = { core },
            stateStore = warmStore,
            clock = { FIXED_NOW },
        )
        warmService.preview(manual = true, nowMs = FIXED_NOW)

        var menu = initialMenu
        var stateStore = CookStateStore(MemoryCookKeyValueStore())
        val service = AutoCookService(
            menuReader = { menu },
            menuWriter = { menu = it },
            eatReader = { fixture.events },
            blacklistReader = { fixture.blacklist },
            graphProvider = { core },
            stateStore = stateStore,
            clock = { FIXED_NOW },
        )

        val preview1 = service.preview(manual = true, nowMs = FIXED_NOW)
        val preview2 = service.preview(manual = true, nowMs = FIXED_NOW)
        assertNotNull(preview1)
        assertEquals(
            preview1!!.copy(diagnostics = preview1.diagnostics.copy(elapsedMs = 0L)),
            preview2!!.copy(diagnostics = preview2.diagnostics.copy(elapsedMs = 0L)),
        )
        assertTrue(preview1.diagnostics.graphAvailable)
        assertTrue(preview1.ops.isNotEmpty())
        assertEquals(initialMenu, menu)
        assertNull(stateStore.readCursor())

        val started = System.nanoTime()
        val proposal = service.propose(manual = true, nowMs = FIXED_NOW)!!
        val applied = service.applyProposal(proposal, nowMs = FIXED_NOW + 1_000L)
        // Per-eat ledger (Bug 1): applied ops burn their eats; unchecked or
        // never-proposed eats keep the cursor in place instead of a blanket burn.
        val burnedAfterApply = CookProcessedEatsPolicy.sanitize(
            stateStore.readProcessedEatKeys(),
        )
        val cursorAfterApply = stateStore.readCursor()
        val undone = service.undoLastApply(nowMs = FIXED_NOW + 2_000L)
        val totalMs = ((System.nanoTime() - started).coerceAtLeast(0L) / 1_000_000L)

        println(
            String.format(
                Locale.US,
                "AutoCookServiceRealSeedTest: %d ops, %d clusters on 30-eat fixture; " +
                    "proposal+apply+undo %dms (budget <2000ms), diagnostics=%s",
                proposal.ops.size,
                proposal.ops.size,
                totalMs,
                proposal.diagnostics,
            ),
        )
        assertTrue("expected proposal+apply+undo under 2000ms, got ${totalMs}ms", totalMs < 2_000L)
        assertEquals(CookApplyStatus.APPLIED, applied.status)
        assertTrue(applied.applied)
        assertTrue("expected real graph clustering", proposal.diagnostics.graphAvailable)
        assertEquals(30, proposal.diagnostics.deltaEatCount)
        assertTrue("applied ops burn their source eats", burnedAfterApply.isNotEmpty())
        assertTrue(
            "cursor advances only when every inspected eat is burned",
            cursorAfterApply == null || burnedAfterApply.size >= 30,
        )
        assertTrue(undone.undone)
        assertEquals(initialMenu.menuItems, menu.menuItems)
        assertNull(stateStore.readCursor())
        assertTrue("undo restores eats to pending", stateStore.readProcessedEatKeys().isEmpty())
        assertNull(stateStore.readPendingProposal())

        // Protected legacy/user rows preserved exactly; zero blacklist leaks.
        val protectedItems = initialMenu.menuItems.filter(MenuPolicy::isProtected)
        for (protected in protectedItems) {
            assertEquals(protected, menu.menuItems.single { it.id == protected.id })
        }
        for (op in proposal.ops) {
            if (op.type == CookOpType.REMOVE_STALE) continue
            val labels = listOf(op.topic, op.category, op.subcategory) + op.aliases
            for (label in labels) {
                val tokens = label.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
                assertFalse("fortnite leaked in '$label'", "fortnite" in tokens)
                assertFalse("gacha leaked in '$label'", "gacha" in tokens)
            }
        }
        assertTrue(
            "cook_before.json must stay read-only",
            fixtureBytesBefore.contentEquals(fixtureFile().readBytes()),
        )
    }

    private class Fixture(
        val events: List<StoredEatEvent>,
        val blacklist: List<String>,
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
        return Fixture(events, blacklist)
    }

    companion object {
        private const val FIXED_NOW = 1_760_000_000_000L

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
            dbFile = File.createTempFile("feeder_autocook_seed_", ".db")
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
                "AutoCookServiceRealSeedTest: imported ${core.countEntities()} entities / " +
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
