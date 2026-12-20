package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FetchBudgetPolicyTest {

    @Test
    fun perSourceBudgetsAreBoundedByTheHardDeadline() {
        for (source in SourceWeightPolicy.SOURCES) {
            val budget = FetchBudgetPolicy.forSource(source, nowMs = 1_000L)
            assertTrue(budget.deadlineMs in 1_000..FetchBudgetPolicy.HARD_DEADLINE_MS)
            assertTrue(budget.connectTimeoutMs in 1_000..4_000)
            assertTrue(budget.readTimeoutMs in 5_000..8_000)
            assertTrue(budget.maxConcurrency in 1..FetchBudgetPolicy.MAX_CONCURRENCY)
            assertTrue(budget.maxAttempts >= 1)
            assertEquals(budget, FetchBudgetPolicy.forSource(source, nowMs = 1_000L))
        }
        // A hostile override is clamped.
        val huge = FetchBudgetPolicy.forSource("YOUTUBE", 0L, deadlineOverrideMs = 999_999L)
        assertEquals(FetchBudgetPolicy.HARD_DEADLINE_MS, huge.deadlineMs)
        val tiny = FetchBudgetPolicy.forSource("YOUTUBE", 0L, deadlineOverrideMs = 1L)
        assertEquals(1_000L, tiny.deadlineMs)
    }

    @Test
    fun earlyExitAtQuotaOrDeadline() {
        val now = 10_000L
        val deadline = now + 5_000L
        assertTrue(FetchBudgetPolicy.shouldExit(accepted = 20, quota = 20, deadlineAtMs = deadline, nowMs = now))
        assertTrue(FetchBudgetPolicy.shouldExit(accepted = 0, quota = 20, deadlineAtMs = deadline, nowMs = deadline))
        assertFalse(FetchBudgetPolicy.shouldExit(accepted = 19, quota = 20, deadlineAtMs = deadline, nowMs = now))
        assertEquals(5_000L, FetchBudgetPolicy.remainingMs(deadline, now))
        assertEquals(0L, FetchBudgetPolicy.remainingMs(deadline, deadline + 50))
    }

    @Test
    fun retryOnlyWhenEmptyOrBelowQuotaAndAttemptsRemain() {
        val now = 1_000L
        val deadline = now + 5_000L
        assertTrue(
            FetchBudgetPolicy.shouldRetry(
                attempt = 1, yield = 0, quota = 20, throttled = false,
                deadlineAtMs = deadline, nowMs = now, maxAttempts = 2,
            ),
        )
        assertTrue(
            FetchBudgetPolicy.shouldRetry(
                attempt = 1, yield = 5, quota = 20, throttled = false,
                deadlineAtMs = deadline, nowMs = now, maxAttempts = 2,
            ),
        )
        assertFalse(
            FetchBudgetPolicy.shouldRetry(
                attempt = 2, yield = 0, quota = 20, throttled = false,
                deadlineAtMs = deadline, nowMs = now, maxAttempts = 2,
            ),
        )
        assertFalse(
            FetchBudgetPolicy.shouldRetry(
                attempt = 1, yield = 20, quota = 20, throttled = false,
                deadlineAtMs = deadline, nowMs = now, maxAttempts = 2,
            ),
        )
        assertFalse(
            FetchBudgetPolicy.shouldRetry(
                attempt = 0, yield = 0, quota = 20, throttled = false,
                deadlineAtMs = deadline, nowMs = deadline, maxAttempts = 2,
            ),
        )
        // Throttle near the deadline is not retried.
        assertFalse(
            FetchBudgetPolicy.shouldRetry(
                attempt = 1, yield = 0, quota = 20, throttled = true,
                deadlineAtMs = deadline, nowMs = deadline - 100, maxAttempts = 2,
            ),
        )
    }

    @Test
    fun requestTimeoutsShrinkToRemainingBudget() {
        val deadline = 10_000L
        val (connect, read) = FetchBudgetPolicy.requestTimeouts(
            connectTimeoutMs = 3_500,
            readTimeoutMs = 7_000,
            deadlineAtMs = deadline,
            nowMs = 7_000L,
        )
        assertEquals(3_000, connect)
        assertEquals(3_000, read)
        val normal = FetchBudgetPolicy.requestTimeouts(3_500, 7_000, deadline, 1_000L)
        assertEquals(3_500 to 7_000, normal)
        val expired = FetchBudgetPolicy.requestTimeouts(3_500, 7_000, deadline, 12_000L)
        assertEquals(0 to 0, expired)
    }
}
