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
    ) = QueryMixPolicy.mix(
        menu = menuItems,
        comfort = comfort,
        formatMix = format,
        blacklist = blacklist,
        aiSeeds = ai,
        random = Random(seed),
    )

    @Test
    fun producesAFullDedupedMix() {
        val result = mix()
        assertEquals(QueryMixPolicy.MAX_QUERIES, result.queries.size)
        val texts = result.queries.map { it.text.lowercase() }
        assertEquals(texts.size, texts.distinct().size)
        assertTrue(result.queries.all { it.text.isNotBlank() })
        assertTrue(result.queries.all { it.text.length <= QueryMixPolicy.MAX_QUERY_CHARS + 20 })
        assertEquals(1.0, result.queries.sumOf { it.weight }, 1e-6)
    }

    @Test
    fun isDeterministicForASeed() {
        assertEquals(mix(seed = 7), mix(seed = 7))
        assertTrue(mix(seed = 7) != mix(seed = 8))
    }

    @Test
    fun chaosAlwaysExistsEvenAtFullComfort() {
        val result = mix(comfort = 1.0)
        assertTrue(result.chaosShare > 0.0)
        assertTrue(result.byReason(QueryMixPolicy.REASON_CHAOS).isNotEmpty())
        // The bank contains single characters and nonsense on purpose.
        assertTrue(
            QueryMixPolicy.mix(menu, 1.0, 0.5, count = 100, random = Random(3))
                .byReason(QueryMixPolicy.REASON_CHAOS)
                .any { it.text.length <= 3 },
        )
    }

    @Test
    fun comfortFavoursTheMenuAndRandomnessFavoursChaos() {
        val comfort = mix(comfort = 1.0)
        val random = mix(comfort = 0.0)
        assertTrue(comfort.menuShare > 0.5)
        assertTrue(random.menuShare < comfort.menuShare)
        assertTrue(random.chaosShare > comfort.chaosShare)
    }

    @Test
    fun anEmptyMenuStillFillsTheMix() {
        val result = mix(menuItems = emptyList())
        assertEquals(QueryMixPolicy.MAX_QUERIES, result.queries.size)
        assertEquals(0.0, result.menuShare, 1e-9)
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
        assertTrue(
            result.queries.any { it.text == "deep sea gigantism" },
        )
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
