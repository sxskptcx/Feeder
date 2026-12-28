package com.example.feeder.benchmark

import com.example.feeder.discovery.QueryMixPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class QueryBenchmarkHarnessTest {

    @Test
    fun generatesFiveDeterministicProfilesWithFullMixes() {
        val results = QueryBenchmarkHarness.runAll()
        assertEquals(5, results.size)
        assertEquals(
            listOf(
                "empty_menu",
                "gaming_music_menu",
                "niche_low_popularity",
                "long_form_format",
                "mainstream",
            ),
            results.map { it.profile.name },
        )
        for (result in results) {
            assertEquals(QueryBenchmarkHarness.QUERIES_PER_PROFILE, result.queries.size)
            assertTrue("${result.profile.name} has routing", result.routingTotal > 0)
            assertTrue("${result.profile.name} not all zero weights", result.queries.all { it.weight >= 0.0 })
            assertEquals(1.0, result.queries.sumOf { it.weight }, 1e-5)
            val junk = result.queries.count { !QueryMixPolicy.isPlausibleQuery(it.text) }
            assertEquals("${result.profile.name} junk", 0, junk)
            // Metrics present and finite
            assertEquals(100.0, result.metrics["plausible_pct"] as Double, 1e-9)
            val distinct = result.metrics["distinctness_pct"] as Double
            assertTrue("${result.profile.name} distinctness", distinct > 0.0)
        }
        // Determinism: identical seed -> identical output.
        assertEquals(QueryBenchmarkHarness.runAll(), results)
    }

    @Test
    fun writesBenchmarkJsonWhenOutputPropertyIsSet() {
        val out = System.getProperty("feeder.benchmark.out").orEmpty()
        if (out.isBlank()) return
        val json = QueryBenchmarkHarness.toJson()
        val file = File(out)
        if (!file.isAbsolute) {
            var root = File("").absoluteFile
            while (!File(root, "settings.gradle.kts").exists() && root.parentFile != null) {
                root = root.parentFile
            }
            val target = File(root, out)
            target.parentFile?.mkdirs()
            target.writeText(json + "\n")
        } else {
            file.parentFile?.mkdirs()
            file.writeText(json + "\n")
        }
    }
}
