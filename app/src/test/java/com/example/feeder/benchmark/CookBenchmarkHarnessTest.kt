package com.example.feeder.benchmark

import com.example.feeder.ai.CookPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CookBenchmarkHarnessTest {

    @Test
    fun fixtureHasThirtyEatsAndCurrentBaselineArtifacts() {
        val eats = CookBenchmarkHarness.fixtureEats()
        assertEquals(30, eats.size)
        assertTrue(eats.all { it.evidence != null })
        assertTrue(CookBenchmarkHarness.BLACKLIST_HIT_TITLES.size == 3)
        assertTrue(CookBenchmarkHarness.DUPLICATE_GROUPS.all { group ->
            group.all { title -> eats.any { it.title == title } }
        })
        assertTrue(CookBenchmarkHarness.TUTORIAL_TITLES.all { title -> eats.any { it.title == title } })
        val digest = CookPolicy.rawEatDigest(eats, evidenceFor = { it.evidence })
        assertTrue(digest.startsWith("Raw eaten videos (30)"))
        assertTrue(digest.length <= 6000)
    }

    @Test
    fun writesCookBenchmarkJsonWhenOutputPropertyIsSet() {
        val out = System.getProperty("feeder.cookbenchmark.out").orEmpty()
        if (out.isBlank()) return
        val json = CookBenchmarkHarness.toJson()
        val file = File(out)
        if (!file.isAbsolute) {
            var root = File("").absoluteFile
            while (!File(root, "settings.gradle.kts").exists() && root.parentFile != null) {
                root = root.parentFile!!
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
