package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SurfaceYieldPolicyTest {

    @Test
    fun unseenSurfaceIsNeutralAndProductiveSurfaceRanksHigher() {
        assertEquals(0.5, SurfaceYieldPolicy.score(null), 0.0001)
        val fresh = SurfaceYieldEntry()
        assertEquals(0.5, SurfaceYieldPolicy.score(fresh), 0.0001)
        val productive = SurfaceYieldEntry(attempts = 1, successes = 1, items = 9)
        val empty = SurfaceYieldEntry(attempts = 1, empties = 1)
        assertTrue(SurfaceYieldPolicy.score(productive) > SurfaceYieldPolicy.score(null))
        assertTrue(SurfaceYieldPolicy.score(empty) < SurfaceYieldPolicy.score(null))
        assertTrue(SurfaceYieldPolicy.score(productive) > SurfaceYieldPolicy.score(empty))
    }

    @Test
    fun recordTracksPerSurfaceOutcomesSeparately() {
        var state = SurfaceYieldPolicy.record(
            null,
            itemsProduced = 6,
            outcome = EndpointBudgetPolicy.Outcome.SUCCESS,
        )
        assertEquals(1, state.attempts)
        assertEquals(1, state.successes)
        assertEquals(6, state.items)
        state = SurfaceYieldPolicy.record(
            state,
            itemsProduced = 0,
            outcome = EndpointBudgetPolicy.Outcome.THROTTLE,
        )
        state = SurfaceYieldPolicy.record(
            state,
            itemsProduced = 0,
            outcome = EndpointBudgetPolicy.Outcome.EMPTY,
        )
        assertEquals(3, state.attempts)
        assertEquals(1, state.successes)
        assertEquals(1, state.throttles)
        assertEquals(1, state.empties)
        assertEquals(6, state.items)
        // Negative/absurd counts are clamped.
        val clamped = SurfaceYieldPolicy.record(
            state,
            itemsProduced = -4,
            outcome = EndpointBudgetPolicy.Outcome.SUCCESS,
        )
        assertEquals(6, clamped.items)
        assertEquals(4, clamped.attempts)
    }

    @Test
    fun orderPrefersMeasuredYieldAndKeepsTieBreakOrder() {
        val default = listOf("a", "b", "c", "d")
        assertEquals(default, SurfaceYieldPolicy.order(default, emptyMap()))
        assertEquals(
            listOf("c", "a", "b", "d"),
            SurfaceYieldPolicy.order(
                default,
                mapOf("c" to 0.9, "a" to 0.5, "b" to 0.5),
            ),
        )
        // Unknown surfaces are neutral, not zero: they beat a measured empty surface.
        assertEquals(
            listOf("c", "b", "a"),
            SurfaceYieldPolicy.order(
                listOf("a", "b", "c"),
                mapOf("a" to SurfaceYieldPolicy.score(SurfaceYieldEntry(attempts = 4)), "b" to 0.4),
            ),
        )
    }
}
