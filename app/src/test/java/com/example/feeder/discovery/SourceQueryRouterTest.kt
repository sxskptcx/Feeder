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
        val tiktok = SourceWeightPolicy.SOURCES.associateWith {
            if (it == "TIKTOK") 1.0 else 0.0
        }
        val plan = SourceQueryRouter.route(queries(), tiktok)
        assertEquals("TIKTOK", plan.strictSource)
        assertEquals(30, plan.routes["TIKTOK"]!!.size)
        assertTrue(plan.routes.filterKeys { it != "TIKTOK" }.values.all { it.isEmpty() })
        assertEquals(70, plan.dropped)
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
        val first = SourceQueryRouter.route(queries(), SourceWeightPolicy.EQUAL)
        val second = SourceQueryRouter.route(queries(), SourceWeightPolicy.EQUAL)
        assertEquals(first, second)
        assertTrue(first.routes.values.all { it.size <= SourceQueryRouter.MAX_PER_SOURCE })
        // Each platform's slice is deduped internally; the same query may
        // legitimately reach two platforms.
        first.routes.values.forEach { slice ->
            assertEquals(slice.size, slice.distinctBy { it.lowercase() }.size)
        }
    }

    @Test
    fun perSourceCapLeavesTheRestOut() {
        val plan = SourceQueryRouter.route(
            queries(),
            SourceWeightPolicy.EQUAL,
            maxPerSource = 3,
        )
        assertTrue(plan.routes.values.all { it.size <= 3 })
        assertEquals(15, plan.total)
        assertEquals(85, plan.dropped)
    }
}
