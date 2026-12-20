package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class RequestPacingPolicyTest {

    @Test
    fun jitterIsBoundedAndDeterministicForSeed() {
        val a = RequestPacingPolicy.jitteredDelayMs(200L, 100L, Random(7))
        val b = RequestPacingPolicy.jitteredDelayMs(200L, 100L, Random(7))
        assertEquals(a, b)
        assertTrue(a in 200L..300L)
        repeat(20) { seed ->
            val delay = RequestPacingPolicy.jitteredDelayMs(450L, 200L, Random(seed))
            assertTrue("delay=$delay", delay in 450L..650L)
        }
        assertEquals(180L, RequestPacingPolicy.jitteredDelayMs(180L, 0L, Random(1)))
        assertEquals(0L, RequestPacingPolicy.jitteredDelayMs(-50L, -10L, Random(1)))
        assertEquals(0L, RequestPacingPolicy.jitteredDelayMs(0L, 0L, Random(1)))
    }

    @Test
    fun ceasesPacingImmediatelyWhenQuotaMetOrDeadlineElapsed() {
        assertFalse(RequestPacingPolicy.shouldPace(produced = 20, quota = 20, deadlineAtMs = null))
        assertFalse(RequestPacingPolicy.shouldPace(produced = 25, quota = 20, deadlineAtMs = null))
        assertTrue(RequestPacingPolicy.shouldPace(produced = 19, quota = 20, deadlineAtMs = null))
        val deadline = 10_000L
        assertFalse(
            RequestPacingPolicy.shouldPace(
                produced = 0,
                quota = 20,
                deadlineAtMs = deadline,
                nowMs = deadline,
            ),
        )
        assertFalse(
            RequestPacingPolicy.shouldPace(
                produced = 0,
                quota = 20,
                deadlineAtMs = deadline,
                nowMs = deadline + 500,
            ),
        )
        assertTrue(
            RequestPacingPolicy.shouldPace(
                produced = 0,
                quota = 20,
                deadlineAtMs = deadline,
                nowMs = deadline - 1,
            ),
        )
        // A zero quota stops immediately.
        assertFalse(RequestPacingPolicy.shouldPace(produced = 0, quota = 0, deadlineAtMs = null))
    }

    @Test
    fun boundedJitterStaysInsideItsWindow() {
        repeat(20) { seed ->
            assertEquals(0L, RequestPacingPolicy.boundedJitter(0L, Random(seed)))
            val jitter = RequestPacingPolicy.boundedJitter(150L, Random(seed))
            assertTrue("jitter=$jitter", jitter in 0L..150L)
        }
    }
}
