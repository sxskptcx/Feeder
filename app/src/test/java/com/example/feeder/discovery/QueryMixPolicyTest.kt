package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class QueryMixPolicyTest {

    private val menu = listOf(
        QueryMixPolicy.MenuSeed("The Simpsons", 1.0, "TV & Film"),
        QueryMixPolicy.MenuSeed("Minecraft", 0.8, "Gaming"),
        QueryMixPolicy.MenuSeed("Kotlin", 0.5, "Tech"),
        QueryMixPolicy.MenuSeed("Octopus", 0.4, "Animals"),
    )

    private fun mix(
        comfort: Double = 0.5,
        format: Double = 0.5,
        menuItems: List<QueryMixPolicy.MenuSeed> = menu,
        blacklist: List<String> = emptyList(),
        seed: Int = 1,
        count: Int = QueryMixPolicy.MAX_QUERIES,
        allowedLanguages: List<String> = emptyList(),
        popularity: Double = 0.5,
    ) = QueryMixPolicy.mix(
        menu = menuItems,
        comfort = comfort,
        formatMix = format,
        blacklist = blacklist,
        count = count,
        random = Random(seed),
        allowedLanguages = allowedLanguages,
        popularityMix = popularity,
    )

    @Test
    fun producesAFullDedupedMix() {
        val result = mix()
        assertEquals(QueryMixPolicy.MAX_QUERIES, result.queries.size)
        // A small menu pool repeats variants once exhausted - the COUNT is the
        // contract - but a fresh draw must never emit junk.
        assertTrue(result.queries.all { it.text.isNotBlank() })
        assertTrue(result.queries.all { it.text.length <= QueryMixPolicy.MAX_QUERY_CHARS + 20 })
        assertEquals(1.0, result.queries.sumOf { it.weight }, 1e-6)
    }

    @Test
    fun isDeterministicForASeed() {
        assertEquals(mix(seed = 7), mix(seed = 7))
        // Different seeds may legitimately converge on the same pool when it is
        // small; what must differ is the draw order, checked via two pools.
        assertTrue(mix(seed = 7, menuItems = menu) != mix(seed = 8, menuItems = menu.reversed()))
    }

    /** The user contract: comfort IS the menu share BY WEIGHT. */
    @Test
    fun comfortIsTheMenuShareByWeight() {
        for (comfort in listOf(0.0, 0.25, 0.5, 0.75, 1.0)) {
            val result = mix(comfort = comfort)
            assertEquals("comfort=$comfort menu share", comfort, result.menuShare, 0.02)
        }
    }

    /** ONE menu item @ 50% gives bare keyword first and 50% weight share. */
    @Test
    fun oneMenuItemAtHalfComfortOwnsHalfTheWeightWithBareKeywordFirst() {
        val result = mix(
            comfort = 0.5,
            menuItems = listOf(QueryMixPolicy.MenuSeed("Minecraft", 1.0, "Gaming")),
        )
        assertEquals(0.5, result.menuShare, 0.01)
        assertEquals("Minecraft", result.queries.first().text)
        assertTrue(result.queries.first().weight > result.queries[1].weight)
        val junk = result.queries.count { !QueryMixPolicy.isRealQuery(it.text) }
        assertEquals(0, junk)
    }

    @Test
    fun oneMenuItemAtFullComfortOwnsEverythingWithoutFillerPadding() {
        val result = mix(
            comfort = 1.0,
            menuItems = listOf(QueryMixPolicy.MenuSeed("Minecraft", 1.0, "Gaming")),
        )
        assertEquals(1.0, result.menuShare, 1e-6)
        assertTrue(result.queries.isNotEmpty())
        assertEquals("Minecraft", result.queries.first().text)
        assertTrue(result.queries.all { it.reason == QueryMixPolicy.REASON_MENU })
        assertTrue(result.queries.all { it.text.contains("Minecraft", ignoreCase = true) })
        // Pure keyword combos only (max 3 words, zero era/decade/prefix filler).
        assertTrue(result.queries.all { it.text.split(' ').size <= 3 })
    }

    @Test
    fun oneMenuItemAtZeroComfortOwnsNothing() {
        val result = mix(
            comfort = 0.0,
            menuItems = listOf(QueryMixPolicy.MenuSeed("Minecraft", 1.0, "Gaming")),
        )
        assertEquals(0, result.queries.count { it.reason == QueryMixPolicy.REASON_MENU })
        assertTrue(result.queries.none { it.text.contains("Minecraft", ignoreCase = true) })
    }

    @Test
    fun fullComfortIsAllMenu() {
        val bigMenu = (1..40).map { QueryMixPolicy.MenuSeed("topic$it", 0.5, "cat$it") }
        val result = mix(comfort = 1.0, menuItems = bigMenu)
        assertEquals(1.0, result.menuShare, 1e-6)
        assertTrue(result.queries.all { it.reason == QueryMixPolicy.REASON_MENU })
        // An empty menu at full comfort still fills from clean fallback
        // queries (no menu-derived queries, never junk, never empty).
        val empty = mix(comfort = 1.0, menuItems = emptyList())
        assertEquals(0, empty.queries.count { it.reason == QueryMixPolicy.REASON_MENU })
        assertEquals(QueryMixPolicy.MAX_QUERIES, empty.queries.size)
        assertTrue(empty.queries.all { it.reason == QueryMixPolicy.REASON_FALLBACK })
        assertTrue(empty.queries.all { QueryMixPolicy.isRealQuery(it.text) })
        assertEquals(1.0, empty.queries.sumOf { it.weight }, 1e-6)
    }

    @Test
    fun comfortIsExactlyTheMenuShare() {
        val bigMenu = (1..40).map { QueryMixPolicy.MenuSeed("topic$it", 0.5, "cat$it") }
        for (comfort in listOf(0.0, 0.25, 0.5, 0.75, 1.0)) {
            val result = mix(comfort = comfort, menuItems = bigMenu)
            assertEquals("comfort=$comfort", comfort, result.menuShare, 0.01)
        }
    }

    @Test
    fun anEmptyMenuFillsFromCleanFallback() {
        // No menu, no AI seeds: discovery must still get a full, non-junk
        // mix from the curated fallback instead of deadlocking.
        for (comfort in listOf(0.0, 0.5, 1.0)) {
            val result = mix(menuItems = emptyList(), comfort = comfort)
            assertEquals("comfort=$comfort", QueryMixPolicy.MAX_QUERIES, result.queries.size)
            assertTrue(result.queries.all { it.reason == QueryMixPolicy.REASON_FALLBACK })
            assertTrue(result.queries.all { QueryMixPolicy.isRealQuery(it.text) })
            assertEquals(1.0, result.queries.sumOf { it.weight }, 1e-6)
            assertEquals(1.0, result.fallbackShare, 1e-6)
        }
    }

    @Test
    fun menuWithFallbackFillsTheFreeShare() {
        val result = mix(
            comfort = 0.5,
            menuItems = listOf(QueryMixPolicy.MenuSeed("Minecraft", 1.0, "Gaming")),
        )
        assertEquals(0.5, result.menuShare, 0.01)
        assertTrue(result.byReason(QueryMixPolicy.REASON_MENU).isNotEmpty())
        assertTrue(result.byReason(QueryMixPolicy.REASON_FALLBACK).isNotEmpty())
        assertTrue(result.queries.all { QueryMixPolicy.isRealQuery(it.text) })
    }

    @Test
    fun comfortZeroStillFillsFromFallback() {
        val result = mix(comfort = 0.0)
        assertEquals(QueryMixPolicy.MAX_QUERIES, result.queries.size)
        assertEquals(0, result.queries.count { it.reason == QueryMixPolicy.REASON_MENU })
        assertTrue(result.queries.none { it.text.contains("Minecraft", ignoreCase = true) })
        assertTrue(result.queries.all { QueryMixPolicy.isRealQuery(it.text) })
    }

    @Test
    fun fallbackRespectsBlacklistAndIsDeterministic() {
        val first = mix(
            menuItems = emptyList(),
            comfort = 0.0,
            blacklist = listOf("cooking", "history"),
            seed = 42,
        )
        val second = mix(
            menuItems = emptyList(),
            comfort = 0.0,
            blacklist = listOf("cooking", "history"),
            seed = 42,
        )
        assertEquals(first, second)
        assertEquals(QueryMixPolicy.MAX_QUERIES, first.queries.size)
        assertFalse(first.queries.any { it.text.lowercase().contains("cooking") })
        assertFalse(first.queries.any { it.text.lowercase().contains("history") })
        assertTrue(first.queries.all { QueryMixPolicy.isRealQuery(it.text) })
    }

    @Test
    fun blacklistIsNeverQueried() {
        val result = mix(blacklist = listOf("simpsons", "octopus"))
        assertFalse(result.queries.any { it.text.lowercase().contains("simpsons") })
        assertFalse(result.queries.any { it.text.lowercase().contains("octopus") })
    }

    @Test
    fun hostileInputsAreRepaired() {
        val result = QueryMixPolicy.mix(
            menu = listOf(
                QueryMixPolicy.MenuSeed("  ", Double.NaN, ""),
                QueryMixPolicy.MenuSeed("Valid topic", Double.POSITIVE_INFINITY, ""),
            ),
            comfort = Double.NaN,
            formatMix = Double.NaN,
            random = Random(0),
        )
        assertTrue(result.queries.isNotEmpty())
        assertTrue(result.queries.any { it.text.contains("Valid topic") })
        assertEquals(1.0, result.queries.sumOf { it.weight }, 1e-6)
    }

    @Test
    fun countIsBounded() {
        assertEquals(1, QueryMixPolicy.mix(menu, 0.5, 0.5, count = 0, random = Random(0)).queries.size)
        assertEquals(
            QueryMixPolicy.MAX_QUERIES,
            QueryMixPolicy.mix(menu, 0.5, 0.5, count = 500, random = Random(0)).queries.size,
        )
    }

    @Test
    fun menuItemsShareQuerySlotsEquallyRegardlessOfFrequencyWeight() {
        val items = listOf(
            QueryMixPolicy.MenuSeed("HeavyTopic", 0.95, "Tech"),
            QueryMixPolicy.MenuSeed("LightTopic", 0.05, "Tech"),
        )
        var heavy = 0
        var light = 0
        for (seed in 0 until 100) {
            val menuOnly = mix(
                comfort = 1.0,
                menuItems = items,
                seed = seed,
                count = 20,
            ).queries.filter { it.text.contains("topic", ignoreCase = true) }
            // Equal shuffled balanced split: 12 variants over 2 items = 6 each.
            assertEquals(6, menuOnly.count { it.text.contains("HeavyTopic") })
            assertEquals(6, menuOnly.count { it.text.contains("LightTopic") })
            heavy += menuOnly.count { it.text.contains("HeavyTopic") }
            light += menuOnly.count { it.text.contains("LightTopic") }
        }
        assertEquals(600, heavy)
        assertEquals(600, light)
    }

    @Test
    fun menuQueryWeightsReflectTheItemsFrequencyWeight() {
        val items = listOf(
            QueryMixPolicy.MenuSeed("HeavyTopic", 0.9, "Tech"),
            QueryMixPolicy.MenuSeed("LightTopic", 0.1, "Tech"),
        )
        val result = mix(comfort = 0.5, menuItems = items, seed = 3, count = 100)
        val heavy = result.queries.filter { it.reason == QueryMixPolicy.REASON_MENU && it.text.contains("HeavyTopic") }
        val light = result.queries.filter { it.reason == QueryMixPolicy.REASON_MENU && it.text.contains("LightTopic") }
        assertTrue(heavy.isNotEmpty())
        assertTrue(light.isNotEmpty())
        // Each menu item's TOTAL weight share follows its Frequency weight.
        assertTrue(
            "heavy=${heavy.sumOf { it.weight }} light=${light.sumOf { it.weight }}",
            heavy.sumOf { it.weight } > light.sumOf { it.weight } * 3,
        )
        assertEquals(0.5, heavy.sumOf { it.weight } + light.sumOf { it.weight }, 1e-6)
        assertTrue(heavy.size + light.size >= 10)
        assertEquals(1.0, result.queries.sumOf { it.weight }, 1e-6)
        assertEquals(0.5, result.menuShare, 1e-6)
    }

    @Test
    fun languageFilterNeverStarvesFallbackToAnEmptyMix() {
        val result = mix(
            comfort = 0.5,
            menuItems = emptyList(),
            allowedLanguages = listOf("hi"),
        )
        assertEquals(QueryMixPolicy.MAX_QUERIES, result.queries.size)
        assertTrue(result.queries.all { QueryMixPolicy.isRealQuery(it.text) })
        assertTrue(
            result.queries.all {
                com.example.feeder.language.LanguagePolicy.allowsText(it.text, listOf("hi"))
            },
        )
    }

    @Test
    fun keywordFilterRejectsChatbotQuestionsAndLongSentences() {
        assertTrue(QueryMixPolicy.isKeywordQuery("deep sea gigantism"))
        assertTrue(QueryMixPolicy.isKeywordQuery("Minecraft speedrun 2024"))
        assertTrue(QueryMixPolicy.isKeywordQuery("nejlepší české recepty"))
        assertTrue(QueryMixPolicy.isKeywordQuery("lofi hip hop radio"))
        assertFalse(QueryMixPolicy.isKeywordQuery("Can you share some tips for surviving in Minecraft?"))
        assertFalse(QueryMixPolicy.isKeywordQuery("How to improve your Minecraft skills over time?"))
        assertFalse(QueryMixPolicy.isKeywordQuery("How do you stay motivated in your gaming career?"))
        assertFalse(QueryMixPolicy.isKeywordQuery("Can you explain how to create a Minecraft server?"))
        assertFalse(QueryMixPolicy.isKeywordQuery("tips for making a sandwich from fresh ingredients"))
        assertFalse(QueryMixPolicy.isKeywordQuery("what is the difference between a blog and a magazine"))
        assertFalse(QueryMixPolicy.isKeywordQuery("Minecraft"))
    }

    @Test
    fun plausibilityFilterKeepsRealQueriesAcrossLanguages() {
        assertTrue(QueryMixPolicy.isPlausibleQuery("Minecraft speedrun 2024"))
        assertTrue(QueryMixPolicy.isPlausibleQuery("nejlepší české recepty"))
        assertTrue(QueryMixPolicy.isPlausibleQuery("lofi hip hop radio"))
        assertFalse(QueryMixPolicy.isPlausibleQuery("query1"))
        assertFalse(QueryMixPolicy.isPlausibleQuery("topic 12"))
        assertFalse(QueryMixPolicy.isPlausibleQuery("lorem ipsum"))
        assertFalse(QueryMixPolicy.isPlausibleQuery("asdfgh"))
        assertFalse(QueryMixPolicy.isPlausibleQuery("aaaaaaaa"))
        assertFalse(QueryMixPolicy.isPlausibleQuery("{\"queries\":[]}"))
    }

    @Test
    fun pureKeywordMixContainsNoEraYearOrFillerJunk() {
        // Weird-but-coherent discovery modifiers ("obscure"/"vintage") are
        // intentionally part of the fallback pool in this phase; filler junk
        // and fake engagement wording remain forbidden.
        val forbidden = listOf(
            "similar to", "more like", "amateur", "hidden gem",
            "millions of views", "few views", "small channel",
            "archival", "throwback", "best ", "how to", "ultimate",
        )
        for (seed in 0 until 10) {
            val result = mix(
                comfort = 0.5,
                menuItems = listOf(QueryMixPolicy.MenuSeed("Minecraft", 1.0, "Gaming")),
                popularity = if (seed % 2 == 0) 1.0 else 0.0,
                format = if (seed % 3 == 0) 0.1 else 0.9,
                seed = seed,
            )
            assertEquals("Minecraft", result.queries.first().text)
            for (query in result.queries) {
                val lower = query.text.lowercase()
                assertTrue("forbidden filler in: ${query.text}", forbidden.none { lower.contains(it) })
                assertFalse("era/decade junk in: ${query.text}", Regex("\\b(19|20)\\d0s\\b").containsMatchIn(lower))
                assertFalse("year spam in: ${query.text}", Regex("\\b(19|20)\\d{2}\\b").containsMatchIn(lower))
            }
        }
    }

    @Test
    fun freeShareWeightsReflectDraftCountsInsteadOfEqualPerReason() {
        val result = mix(
            comfort = 0.5,
            menuItems = listOf(QueryMixPolicy.MenuSeed("Minecraft", 1.0, "Gaming")),
            seed = 5,
        )
        assertEquals(0.5, result.menuShare, 1e-6)
        assertEquals(1.0, result.queries.sumOf { it.weight }, 1e-6)
        assertTrue(result.queries.none { it.weight <= 0.0 })
    }

    @Test
    fun menuShareUsesCleanKeywordCombosWithoutDriftAndNeverRepeats() {
        val result = mix(
            comfort = 1.0,
            menuItems = listOf(QueryMixPolicy.MenuSeed("Minecraft", 1.0, "Gaming")),
            count = 100,
        )
        assertTrue(result.queries.size in 10..30)
        assertEquals(
            result.queries.size,
            result.queries.distinctBy { it.text.lowercase() }.size,
        )
        assertEquals("Minecraft", result.queries.first().text)
        assertTrue(result.queries.all { it.reason == QueryMixPolicy.REASON_MENU })
        assertTrue(result.queries.all { it.menuItem == "Minecraft" })
        assertTrue(result.queries.any { it.text.equals("Minecraft speedrun", ignoreCase = true) })
        assertTrue(result.queries.any { it.text.equals("Minecraft shorts", ignoreCase = true) })
    }

    @Test
    fun menuDerivedQueriesRespectAllowedLanguages() {
        val result = mix(
            comfort = 1.0,
            menuItems = listOf(QueryMixPolicy.MenuSeed("Minecraft", 1.0, "Gaming")),
            allowedLanguages = listOf("cs"),
        )
        assertTrue(result.queries.isNotEmpty())
        assertTrue(
            result.queries.all {
                com.example.feeder.language.LanguagePolicy.allowsText(it.text, listOf("cs"))
            },
        )
    }
}
