package com.example.feeder.graph

import java.io.File
import java.io.FileInputStream
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

/** Real 402k-entity autocomplete smoke test (read-only, host latency budget <50 ms). */
class EntityAutocompleteRealSeedTest {

    @Test
    fun `real seed autocomplete top hits are sensible clean and fast`() = runBlocking {
        val autocomplete = EntityAutocomplete(core)
        // Warm up without measuring the first SQLite/JIT touch.
        autocomplete.suggest("mine", 8)

        val queries = listOf("mine", "radio", "dune", "elden", "break", "naru")
        val report = StringBuilder("EntityAutocompleteRealSeedTest: real seed latency\n")
        var totalMs = 0L
        val resultsByQuery = LinkedHashMap<String, List<EntitySuggestion>>()
        for (query in queries) {
            val started = System.nanoTime()
            val results = autocomplete.suggest(query, 8)
            val elapsedMs = ((System.nanoTime() - started).coerceAtLeast(0L) / 1_000_000L)
            totalMs += elapsedMs
            resultsByQuery[query] = results
            report.appendLine(
                String.format(
                    Locale.US,
                    "  %s -> %d hits in %d ms: %s",
                    query,
                    results.size,
                    elapsedMs,
                    results.joinToString("; ") { "${it.name}[${it.kind}/${it.matchType}]" },
                ),
            )
            assertTrue("expected autocomplete hits for '$query'", results.isNotEmpty())
            assertTrue(
                "autocomplete for '$query' took ${elapsedMs}ms (budget <50ms)",
                elapsedMs < 50L,
            )
            for (suggestion in results) {
                assertFalse(suggestion.name.isBlank())
                assertFalse(suggestion.kind.isBlank())
                assertFalse(suggestion.domain.isBlank())
                assertFalse(suggestion.suggestedCategory.isBlank())
                assertFalse(
                    "raw headline source leaked for '$query': $suggestion",
                    suggestion.source in EntityQueryGuards.RAW_HEADLINE_SOURCES,
                )
                assertFalse(
                    "URL/domain leaked for '$query': $suggestion",
                    EntityQueryGuards.isUrlOrDomain(suggestion.name),
                )
                assertFalse(
                    "bare year/code leaked for '$query': $suggestion",
                    EntityQueryGuards.looksLikeBareYearOrCode(suggestion.name),
                )
                assertFalse(
                    "punctuation junk leaked for '$query': $suggestion",
                    EntityQueryGuards.hasPunctuationSpam(suggestion.name),
                )
            }
        }
        report.appendLine("  total=$totalMs ms across ${queries.size} queries")
        print(report)

        // Exact-name boost keeps exact matches ahead of prefix/token matches wherever the
        // seed has an exact title; the expected franchise hits must still be present.
        for ((query, results) in resultsByQuery) {
            val firstExact = results.indexOfFirst {
                it.matchType == EntityAutocompleteMatchTypes.EXACT_NAME
            }
            val firstPrefix = results.indexOfFirst {
                it.matchType == EntityAutocompleteMatchTypes.PREFIX
            }
            if (firstExact >= 0 && firstPrefix >= 0) {
                assertTrue(
                    "exact matches must outrank prefix matches for '$query': $results",
                    firstExact < firstPrefix,
                )
            }
        }
        val mine = resultsByQuery.getValue("mine")
        assertTrue(
            "expected exact 'Mine' ordering plus Minecraft for 'mine', got $mine",
            mine.first().matchType == EntityAutocompleteMatchTypes.EXACT_NAME &&
                mine.any { it.name.contains("Minecraft", ignoreCase = true) },
        )
        val radio = resultsByQuery.getValue("radio")
        assertTrue(
            "expected a Radio-prefixed sensible top hit for 'radio', got $radio",
            radio.first().name.contains("radio", ignoreCase = true),
        )
        val dune = resultsByQuery.getValue("dune")
        assertEquals("Dune", dune.first().name)
        assertEquals(EntityAutocompleteMatchTypes.EXACT_NAME, dune.first().matchType)
        assertEquals("Books & Words", dune.first().suggestedCategory)
        val elden = resultsByQuery.getValue("elden")
        assertTrue(
            "expected Elden Ring hit for 'elden', got $elden",
            elden.first().name.contains("Elden", ignoreCase = true) &&
                elden.any { it.name.contains("Elden Ring", ignoreCase = true) },
        )
        val breakResult = resultsByQuery.getValue("break")
        assertTrue(
            "expected Break-ish top hit for 'break', got $breakResult",
            breakResult.first().name.contains("Break", ignoreCase = true),
        )
        val naru = resultsByQuery.getValue("naru")
        assertTrue(
            "expected Naruto-ish top hit for 'naru', got $naru",
            naru.first().name.contains("Naru", ignoreCase = true),
        )
    }

    companion object {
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

        private fun assetFile(): File =
            File(repoRoot(), "app/src/main/assets/entities_seed.bin")

        @JvmStatic
        @BeforeClass
        fun importRealSeedOnce() {
            dbFile = File.createTempFile("feeder_entity_autocomplete_seed_", ".db")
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
                "EntityAutocompleteRealSeedTest: imported ${core.countEntities()} entities / " +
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
