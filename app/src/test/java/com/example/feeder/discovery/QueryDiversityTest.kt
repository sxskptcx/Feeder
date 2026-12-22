package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class QueryDiversityTest {

    @Test
    fun `fallback pool is large and no longer dominated by animation or pottery`() {
        val pool = FallbackQueryPolicy.expandedPool(0.5, 0.5)
        assertTrue("pool=${pool.size}", pool.size >= 500)
        assertTrue(pool.all { QueryMixPolicy.isRealQuery(it) })
        assertTrue(pool.none { it.contains("animation", ignoreCase = true) })
        assertTrue(pool.none { it.contains("pottery", ignoreCase = true) })
        val categories = FallbackQueryPolicy.TOPIC_POOL.map { it.second }.toSet()
        assertTrue("categories=$categories", categories.size >= 20)
    }

    @Test
    fun `fallback pool excludes recent queries until cooldown moves`() {
        val all = FallbackQueryPolicy.expandedPool(0.5, 0.5)
        val recent = all.take(40)
        val pool = FallbackQueryPolicy.pool(
            formatMix = 0.5,
            random = Random(3),
            recent = recent,
        )
        val recentLower = recent.mapTo(HashSet()) { it.lowercase() }
        assertTrue(pool.none { it.lowercase() in recentLower })
        assertEquals(all.size - recent.size, pool.size)
    }

    @Test
    fun `mix no longer collapses to animation or pottery across seeds`() {
        val gathered = LinkedHashSet<String>()
        for (seed in 0 until 8) {
            val result = QueryMixPolicy.mix(
                menu = emptyList(),
                comfort = 0.0,
                formatMix = 0.5,
                count = 100,
                random = Random(seed),
            )
            assertEquals(100, result.queries.size)
            assertTrue(result.queries.none { it.text.contains("animation", ignoreCase = true) })
            assertTrue(result.queries.none { it.text.contains("pottery", ignoreCase = true) })
            gathered += result.queries.map { it.text }
        }
        assertTrue("distinct=${gathered.size}", gathered.size >= 300)
    }

    @Test
    fun `mix respects recent query cooldown`() {
        val first = QueryMixPolicy.mix(
            menu = emptyList(),
            comfort = 0.0,
            formatMix = 0.5,
            count = 40,
            random = Random(5),
        )
        val recent = first.queries.map { it.text }
        val second = QueryMixPolicy.mix(
            menu = emptyList(),
            comfort = 0.0,
            formatMix = 0.5,
            count = 40,
            random = Random(6),
            recentQueries = recent,
        )
        val recentLower = recent.mapTo(HashSet()) { it.lowercase() }
        assertTrue(second.queries.none { it.text.lowercase() in recentLower })
    }

    @Test
    fun `menu combos no longer recycle the same tiny keyword list for every topic`() {
        val result = QueryMixPolicy.mix(
            menu = listOf(
                QueryMixPolicy.MenuSeed("Minecraft", 1.0, "Gaming"),
                QueryMixPolicy.MenuSeed("Sourdough", 1.0, "Cooking"),
                QueryMixPolicy.MenuSeed("Telescope", 1.0, "Space"),
            ),
            comfort = 1.0,
            formatMix = 0.5,
            count = 100,
            random = Random(9),
        )
        val firstSuffixes = result.queries
            .filter { it.menuItem == "Minecraft" && !it.text.equals("Minecraft", true) }
            .map { it.text.substringAfter(' ') }
            .toSet()
        val otherSuffixes = result.queries
            .filter { it.menuItem == "Sourdough" && !it.text.equals("Sourdough", true) }
            .map { it.text.substringAfter(' ') }
            .toSet()
        assertTrue(firstSuffixes.isNotEmpty())
        assertTrue(otherSuffixes.isNotEmpty())
        assertNotEquals(firstSuffixes, otherSuffixes + firstSuffixes.intersect(otherSuffixes))
        assertTrue(result.queries.none { it.text.contains("animation", true) })
    }

    @Test
    fun `source query router uses fresh randomness per call and stays deterministic with injected random`() {
        val input = QueryMixPolicy.mix(
            menu = listOf(QueryMixPolicy.MenuSeed("Minecraft", 0.8, "Gaming")),
            comfort = 0.5,
            formatMix = 0.5,
            count = 100,
            random = Random(1),
        ).queries
        val a = SourceQueryRouter.route(input, SourceWeightPolicy.EQUAL, random = Random(1))
        val b = SourceQueryRouter.route(input, SourceWeightPolicy.EQUAL, random = Random(2))
        val aAgain = SourceQueryRouter.route(input, SourceWeightPolicy.EQUAL, random = Random(1))
        assertEquals(a, aAgain)
        assertNotEquals(
            a.routes.values.map { slice -> slice.map { it.text } },
            b.routes.values.map { slice -> slice.map { it.text } },
        )
        // Default entropy-backed routing must not lock to the old 0x5EED seed.
        val first = SourceQueryRouter.route(input, SourceWeightPolicy.EQUAL)
        val second = SourceQueryRouter.route(input, SourceWeightPolicy.EQUAL)
        assertNotEquals(
            first.routes.values.map { slice -> slice.map { it.text } },
            second.routes.values.map { slice -> slice.map { it.text } },
        )
    }

    @Test
    fun `fetch plan samples fresh query subsets across rounds and keeps only-theme scope`() {
        val queries = QueryMixPolicy.mix(
            menu = listOf(QueryMixPolicy.MenuSeed("Minecraft", 1.0, "Gaming")),
            comfort = 1.0,
            formatMix = 0.5,
            count = 100,
            random = Random(2),
        ).queries
        val one = SourceFetchPlanPolicy.plan("REDDIT", 20, queries, random = Random(1))
        val two = SourceFetchPlanPolicy.plan("REDDIT", 20, queries, random = Random(2))
        assertNotEquals(
            one.queries.map { it.text },
            two.queries.map { it.text },
        )
        val scoped = SourceFetchPlanPolicy.plan("YOUTUBE", 10, queries, random = Random(3))
        assertTrue(scoped.queries.all { it.text.contains("Minecraft", ignoreCase = true) })
        assertTrue(scoped.queries.all { it.reason == QueryMixPolicy.REASON_MENU })
    }
}
