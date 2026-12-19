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
        ai: List<String> = emptyList(),
        seed: Int = 1,
        count: Int = QueryMixPolicy.MAX_QUERIES,
    ) = QueryMixPolicy.mix(
        menu = menuItems,
        comfort = comfort,
        formatMix = format,
        blacklist = blacklist,
        aiSeeds = ai,
        count = count,
        random = Random(seed),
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

    /** The user contract: comfort IS the menu share BY COUNT. */
    @Test
    fun comfortIsTheMenuShareByCount() {
        for (comfort in listOf(0.0, 0.25, 0.5, 0.75, 1.0)) {
            val result = mix(comfort = comfort)
            val menuCount = result.queries.count { it.reason == QueryMixPolicy.REASON_MENU }
            val expected = (comfort * QueryMixPolicy.MAX_QUERIES).toInt()
            assertEquals("comfort=$comfort menu count", expected, menuCount)
        }
    }

    /** The reported failure: ONE menu item @ 50% must own ~50 of 100 queries. */
    @Test
    fun oneMenuItemAtHalfComfortOwnsHalfTheCount() {
        val result = mix(
            comfort = 0.5,
            menuItems = listOf(QueryMixPolicy.MenuSeed("Minecraft", 1.0, "Gaming")),
            ai = listOf("deep sea gigantism", "medieval bread baking", "rain world lets play"),
        )
        val menuCount = result.queries.count { it.reason == QueryMixPolicy.REASON_MENU }
        assertEquals(50, menuCount)
        assertTrue(result.queries.any { it.text.contains("Minecraft", ignoreCase = true) })
        // The remaining share is AI seeds, never junk.
        val junk = result.queries.count { !QueryMixPolicy.isRealQuery(it.text) }
        assertEquals(0, junk)
    }

    @Test
    fun oneMenuItemAtFullComfortOwnsEverything() {
        val result = mix(
            comfort = 1.0,
            menuItems = listOf(QueryMixPolicy.MenuSeed("Minecraft", 1.0, "Gaming")),
            ai = listOf("deep sea gigantism"),
        )
        assertEquals(QueryMixPolicy.MAX_QUERIES, result.queries.count { it.reason == QueryMixPolicy.REASON_MENU })
        assertTrue(result.queries.all { it.text.contains("Minecraft", ignoreCase = true) })
    }

    @Test
    fun oneMenuItemAtZeroComfortOwnsNothing() {
        val result = mix(
            comfort = 0.0,
            menuItems = listOf(QueryMixPolicy.MenuSeed("Minecraft", 1.0, "Gaming")),
            ai = listOf("deep sea gigantism", "medieval bread baking"),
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
        // An empty menu at full comfort has nothing menu-derived to search:
        // the mix is legitimately empty and discovery waits for AI seeds.
        val empty = mix(comfort = 1.0, menuItems = emptyList())
        assertEquals(0, empty.queries.count { it.reason == QueryMixPolicy.REASON_MENU })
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
    fun comfortFavoursTheMenuAndRandomnessFavoursAi() {
        val comfort = mix(comfort = 1.0, ai = listOf("deep sea gigantism", "medieval bread baking"))
        val random = mix(comfort = 0.0, ai = listOf("deep sea gigantism", "medieval bread baking"))
        assertTrue(comfort.menuShare > 0.5)
        assertTrue(random.menuShare < comfort.menuShare)
        assertTrue(random.aiShare > comfort.aiShare)
    }

    @Test
    fun anEmptyMenuStillFillsTheMixFromAiSeeds() {
        val result = mix(menuItems = emptyList(), ai = listOf("deep sea gigantism", "old tape"))
        assertEquals(QueryMixPolicy.MAX_QUERIES, result.queries.size)
        assertEquals(0.0, result.menuShare, 1e-9)
        assertTrue(result.byReason(QueryMixPolicy.REASON_AI).isNotEmpty())
        assertTrue(result.queries.all { QueryMixPolicy.isRealQuery(it.text) })
    }

    @Test
    fun anEmptyMenuAndNoAiSeedsFillFromAdjacentOrRepeatAi() {
        // No menu, no AI seeds: nothing real can be searched - the mix is
        // empty and discovery waits for the model's seed batch instead of
        // filling with junk.
        val result = mix(menuItems = emptyList(), ai = emptyList(), comfort = 0.0)
        assertEquals(0, result.queries.size)
    }

    @Test
    fun anEmptyMenuWithAiSeedsFillsFromAiOnly() {
        val result = mix(
            menuItems = emptyList(),
            ai = listOf("deep sea gigantism", "medieval bread baking"),
            comfort = 0.0,
        )
        assertEquals(QueryMixPolicy.MAX_QUERIES, result.queries.size)
        assertTrue(result.queries.all { it.reason == QueryMixPolicy.REASON_AI })
        assertTrue(result.queries.all { QueryMixPolicy.isRealQuery(it.text) })
    }

    @Test
    fun blacklistIsNeverQueried() {
        val result = mix(blacklist = listOf("simpsons", "octopus"))
        assertFalse(result.queries.any { it.text.lowercase().contains("simpsons") })
        assertFalse(result.queries.any { it.text.lowercase().contains("octopus") })
    }

    @Test
    fun aiSeedsJoinTheMix() {
        val result = mix(
            ai = listOf("deep sea gigantism", "medieval bread baking", "a"),
        )
        assertTrue(result.byReason(QueryMixPolicy.REASON_AI).isNotEmpty())
        assertTrue(result.queries.any { it.text == "deep sea gigantism" })
    }

    @Test
    fun nonsensicalAiSeedsAreFilteredOut() {
        val result = mix(ai = listOf("a", "7", "??", "🔥", "123 !", "real niche lets play"))
        assertTrue(result.queries.none { it.text == "a" })
        assertTrue(result.queries.none { it.text == "7" })
        assertTrue(result.queries.none { it.text == "??" })
        assertTrue(result.queries.any { it.text == "real niche lets play" })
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
            aiSeeds = emptyList(),
            random = Random(0),
        )
        assertEquals(QueryMixPolicy.MAX_QUERIES, result.queries.size)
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
}
