package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SourceQueryRouterTest {

    private fun queries(count: Int = 100) = QueryMixPolicy.mix(
        menu = listOf(QueryMixPolicy.MenuSeed("The Simpsons")),
        comfort = 0.5,
        formatMix = 0.5,
        count = count,
        random = Random(1),
    ).queries

    @Test
    fun equalWeightsSplitEvenly() {
        val plan = SourceQueryRouter.route(queries(), SourceWeightPolicy.EQUAL)
        assertEquals(SourceWeightPolicy.SOURCES.toSet(), plan.routes.filterValues { it.isNotEmpty() }.keys)
        // Duplicate queries are deduped per source; slices stay balanced.
        val sizes = plan.routes.values.map { it.size }
        assertTrue(sizes.all { it <= 20 })
        assertTrue(plan.total <= 100)
        assertNull(plan.strictSource)
    }

    @Test
    fun strictModeRoutesEverythingToOne() {
        val input = queries()
        val tiktok = SourceWeightPolicy.SOURCES.associateWith {
            if (it == "TIKTOK") 1.0 else 0.0
        }
        val plan = SourceQueryRouter.route(input, tiktok)
        assertEquals("TIKTOK", plan.strictSource)
        assertEquals(minOf(SourceQueryRouter.MAX_PER_SOURCE, input.size), plan.routes["TIKTOK"]!!.size)
        assertTrue(plan.routes.filterKeys { it != "TIKTOK" }.values.all { it.isEmpty() })
        assertEquals((input.size - plan.routes["TIKTOK"]!!.size).coerceAtLeast(0), plan.dropped)
    }

    @Test
    fun zeroWeightNeverGetsAQuery() {
        val weights = mapOf("YOUTUBE" to 1.0, "REDDIT" to 0.0)
        val plan = SourceQueryRouter.route(queries(), weights)
        assertTrue(plan.routes["REDDIT"]!!.isEmpty())
        assertTrue(plan.routes["TIKTOK"]!!.isEmpty())
        assertTrue(plan.routes["YOUTUBE"]!!.isNotEmpty())
    }

    @Test
    fun availableSourcesRenormalize() {
        val plan = SourceQueryRouter.route(
            queries(),
            SourceWeightPolicy.EQUAL,
            available = setOf("REDDIT", "TIKTOK"),
        )
        assertEquals(setOf("REDDIT", "TIKTOK"), plan.routes.filterValues { it.isNotEmpty() }.keys)
        assertTrue(plan.routes.values.all { it.size <= SourceQueryRouter.MAX_PER_SOURCE })
    }

    @Test
    fun emptyInputsAreSafe() {
        assertEquals(0, SourceQueryRouter.route(emptyList(), SourceWeightPolicy.EQUAL).total)
        assertEquals(
            0,
            SourceQueryRouter.route(queries(), SourceWeightPolicy.EQUAL, available = emptySet()).total,
        )
        assertEquals(
            0,
            SourceQueryRouter.route(queries(), SourceWeightPolicy.EQUAL, maxPerSource = 0).total,
        )
    }

    @Test
    fun isDeterministicAndBounded() {
        val first = SourceQueryRouter.route(queries(), SourceWeightPolicy.EQUAL, random = Random(42))
        val second = SourceQueryRouter.route(queries(), SourceWeightPolicy.EQUAL, random = Random(42))
        assertEquals(first, second)
        assertTrue(first.routes.values.all { it.size <= SourceQueryRouter.MAX_PER_SOURCE })
        // Each platform's slice is deduped internally; the same query may
        // legitimately reach two platforms.
        first.routes.values.forEach { slice ->
            assertEquals(slice.size, slice.distinctBy { it.text.lowercase() }.size)
        }
    }

    @Test
    fun carriesWeightAndReasonInsteadOfPlainStrings() {
        val input = queries()
        val plan = SourceQueryRouter.route(input, SourceWeightPolicy.EQUAL)
        val routed = plan.routes.values.flatten()
        val byText = input.associateBy { it.text }
        assertTrue(routed.isNotEmpty())
        for (query in routed) {
            val original = byText.getValue(query.text)
            assertEquals(original.weight, query.weight, 1e-9)
            assertEquals(original.reason, query.reason)
            assertTrue(query.reason.isNotBlank())
            assertTrue(query.weight > 0.0)
        }
    }

    @Test
    fun strictModeKeepsTheHeaviestQueriesInOrder() {
        val input = queries()
        val tiktok = SourceWeightPolicy.SOURCES.associateWith {
            if (it == "TIKTOK") 1.0 else 0.0
        }
        val plan = SourceQueryRouter.route(input, tiktok, maxPerSource = 5)
        val routed = plan.routes.getValue("TIKTOK")
        assertEquals(5, routed.size)
        assertEquals(input.maxOf { it.weight }, routed.first().weight, 1e-9)
        assertEquals(routed, routed.sortedByDescending { it.weight })
    }

    @Test
    fun languageFilterDropsConfidentOffLanguageButKeepsUnknownProperNouns() {
        val input = listOf(
            QueryMixPolicy.Query(
                "The best castle tutorial you will ever see",
                0.5,
                QueryMixPolicy.REASON_FALLBACK,
            ),
            QueryMixPolicy.Query("Nejlepší hrad v Minecraftu", 0.3, QueryMixPolicy.REASON_FALLBACK),
            QueryMixPolicy.Query("Minecraft", 0.2, QueryMixPolicy.REASON_MENU),
        )
        val weights = SourceWeightPolicy.SOURCES.associateWith {
            if (it == "YOUTUBE") 1.0 else 0.0
        }
        val plan = SourceQueryRouter.route(
            input,
            weights,
            allowedLanguages = listOf("cs"),
        )
        val routed = plan.routes.values.flatten().map { it.text }
        assertTrue(routed.contains("Nejlepší hrad v Minecraftu"))
        assertTrue(routed.contains("Minecraft"))
        assertTrue(routed.none { it.contains("The best", ignoreCase = true) })
    }

    @Test
    fun everySourceSliceCarriesDistinctMenuVariantsAndWeightedMenuIdentity() {
        val input = QueryMixPolicy.mix(
            menu = listOf(
                QueryMixPolicy.MenuSeed("Minecraft", 0.8, "Gaming"),
                QueryMixPolicy.MenuSeed("Kotlin", 0.2, "Tech"),
            ),
            comfort = 0.5,
            formatMix = 0.5,
            count = 100,
            random = Random(4),
        ).queries
        val plan = SourceQueryRouter.route(
            input,
            SourceWeightPolicy.EQUAL,
            preferDistinctVariants = true,
        )
        val active = plan.routes.filterValues { it.isNotEmpty() }
        assertEquals(SourceWeightPolicy.SOURCES.toSet(), active.keys)
        val menuTexts = ArrayList<String>()
        for ((source, slice) in active) {
            assertTrue("$source slice empty", slice.size >= 10)
            val menu = slice.filter { it.reason == QueryMixPolicy.REASON_MENU }
            val free = slice.size - menu.size
            assertTrue("$source menu=${menu.size} free=$free", menu.isNotEmpty() && free > 0)
            assertEquals(slice.size, slice.distinctBy { it.text.lowercase() }.size)
            assertTrue(menu.all { it.menuItem.isNotBlank() })
            menuTexts += menu.map { QueryHistoryCodec.normalizedKey(it.text) }
        }
        // Cross-platform variants are distributed distinctly when available.
        assertEquals(menuTexts.size, menuTexts.toSet().size)
        val allMenu = plan.routes.values.flatten().filter { it.reason == QueryMixPolicy.REASON_MENU }
        val minecraft = allMenu.count { it.menuItem == "Minecraft" }
        val kotlin = allMenu.count { it.menuItem == "Kotlin" }
        assertTrue("minecraft=$minecraft kotlin=$kotlin", minecraft > 0 && kotlin > 0)
        assertTrue("minecraft=$minecraft kotlin=$kotlin", Math.abs(minecraft - kotlin) <= 1)
    }

    @Test
    fun perSourceCapLeavesTheRestOut() {
        val input = queries()
        val plan = SourceQueryRouter.route(
            input,
            SourceWeightPolicy.EQUAL,
            maxPerSource = 3,
        )
        assertTrue(plan.routes.values.all { it.size <= 3 })
        assertEquals(15, plan.total)
        assertEquals((input.size - 15).coerceAtLeast(0), plan.dropped)
    }
}
