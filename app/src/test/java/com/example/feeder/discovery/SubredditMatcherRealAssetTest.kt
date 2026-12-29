package com.example.feeder.discovery

import java.io.File
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

/**
 * Focused regression checks against the real bundled `subreddits_index.bin`
 * (read-only). Covers Phase 6.2 ranking, 2-letter matching and SFW filtering.
 */
class SubredditMatcherRealAssetTest {

    @Test
    fun `real asset ranks dominant high-confidence communities first`() = runBlocking {
        val fortnite = SubredditMatcher.match(entries, SubredditMenuTarget("Fortnite"), limit = 4)
        assertEquals("FortNiteBR", fortnite.first().entry.name)
        assertTrue(fortnite.any { it.entry.name == "FORTnITE" })
        assertTrue(fortnite.indexOfFirst { it.entry.name == "FortNiteBR" } <
            fortnite.indexOfFirst { it.entry.name == "FORTnITE" })

        val apex = SubredditMatcher.match(entries, SubredditMenuTarget("Apex"), limit = 4)
        assertEquals("apexlegends", apex.first().entry.name)
        assertFalse(apex.first().entry.name == "apex")

        val counterStrike = SubredditMatcher.match(entries, SubredditMenuTarget("Counter-Strike"), limit = 4)
        assertEquals("GlobalOffensive", counterStrike.first().entry.name)
        assertTrue(counterStrike.indexOfFirst { it.entry.name == "GlobalOffensive" } <
            counterStrike.indexOfFirst { it.entry.name == "counterstrike" })

        assertEquals(
            "Minecraft",
            SubredditMatcher.match(entries, SubredditMenuTarget("Minecraft"), limit = 4).first().entry.name,
        )
        assertEquals(
            "dune",
            SubredditMatcher.match(entries, SubredditMenuTarget("Dune"), limit = 4).first().entry.name,
        )
        val rust = SubredditMatcher.match(entries, SubredditMenuTarget("Rust"), limit = 4)
        assertEquals("rust", rust.first().entry.name)
        assertTrue(rust.any { it.entry.name == "playrust" })

        val league = SubredditMatcher.match(entries, SubredditMenuTarget("League of Legends"), limit = 4)
        assertEquals("leagueoflegends", league.first().entry.name)
        assertTrue(league.none { it.entry.name in setOf("PremierLeague", "RocketLeague", "championsleague") })

        val go = SubredditMatcher.match(entries, SubredditMenuTarget("Go"), limit = 4)
        assertTrue(go.isNotEmpty())
        assertEquals("golang", go.first().entry.name)
        assertTrue(go.any { it.entry.name == "gogame" })
        assertTrue(go.none { it.entry.name == "Google" })

        assertEquals(
            "cars",
            SubredditMatcher.match(entries, SubredditMenuTarget("cars"), limit = 1).first().entry.name,
        )
        assertEquals(
            "Slovakia",
            SubredditMatcher.match(entries, SubredditMenuTarget("Slovakia"), limit = 1).first().entry.name,
        )
        assertEquals(
            "Games",
            SubredditMatcher.match(entries, SubredditMenuTarget("Games"), limit = 1).first().entry.name,
        )
    }

    @Test
    fun `real asset nsfw flags and sfw filtering cover fortnite and league nsfw subs`() = runBlocking {
        val byLower = entries.associateBy { it.name.lowercase() }
        val nsfwNames = listOf("fortnitepornonly", "fortnitensfw", "leagueoflegendsnsfw")
        for (name in nsfwNames) {
            val entry = byLower[name]
            assertTrue("expected $name in bundled asset", entry != null)
            assertTrue("expected $name over18=true in bundled asset", entry!!.over18)
        }

        val fortniteSfw = SubredditMatcher.match(
            entries,
            SubredditMenuTarget("Fortnite"),
            limit = 4,
            allowNsfw = false,
        )
        assertTrue(fortniteSfw.isNotEmpty())
        assertTrue(fortniteSfw.none { it.entry.over18 })
        assertTrue(fortniteSfw.none { it.entry.name.lowercase() in nsfwNames })

        val leagueSfw = SubredditMatcher.match(
            entries,
            SubredditMenuTarget("League of Legends"),
            limit = 4,
            allowNsfw = false,
        )
        assertEquals("leagueoflegends", leagueSfw.first().entry.name)
        assertTrue(leagueSfw.none { it.entry.over18 })
        assertTrue(leagueSfw.none { it.entry.name.lowercase() in nsfwNames })

        val directNsfw = SubredditMatcher.match(
            entries,
            SubredditMenuTarget("FortnitePornOnly"),
            limit = 4,
            allowNsfw = false,
        )
        assertTrue(directNsfw.none { it.entry.over18 })
        assertTrue(directNsfw.none { it.entry.name.lowercase() in nsfwNames })
    }

    companion object {
        private lateinit var entries: List<SubredditEntry>

        private fun repoRoot(): File {
            var root = File("").absoluteFile
            while (!File(root, "settings.gradle.kts").exists()) {
                root = root.parentFile ?: break
            }
            return root
        }

        @JvmStatic
        @BeforeClass
        fun loadAsset() {
            val file = File(repoRoot(), "app/src/main/assets/subreddits_index.bin")
            GZIPInputStream(file.inputStream(), 1 shl 15).bufferedReader(Charsets.UTF_8).use { reader ->
                entries = SubredditIndex.parseLines(reader.lineSequence())
            }
        }
    }
}
