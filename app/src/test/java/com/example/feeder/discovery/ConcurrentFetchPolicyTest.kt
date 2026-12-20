package com.example.feeder.discovery

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ConcurrentFetchPolicyTest {

    @Test
    fun stopsAtQuotaAndBoundsConcurrency() = runBlocking {
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val calls = AtomicInteger(0)
        val result = ConcurrentFetchPolicy.fetchConcurrentUntilQuota(
            jobs = (1..12).toList(),
            concurrency = 3,
            quota = 7,
            fetch = { job ->
                calls.incrementAndGet()
                val now = active.incrementAndGet()
                maxActive.accumulateAndGet(now, ::maxOf)
                delay(20)
                active.decrementAndGet()
                listOf("item-$job-a", "item-$job-b")
            },
        )
        assertEquals(7, result.size)
        assertTrue("maxActive=${maxActive.get()}", maxActive.get() <= 3)
        // Quota reached after the first finishing batches, not all 24 items.
        assertTrue(calls.get() < 12)
    }

    @Test
    fun deadlinesStopSlowJobsWithoutBlockingFastOnes() = runBlocking {
        val start = System.currentTimeMillis()
        val result = ConcurrentFetchPolicy.fetchConcurrentUntilQuota(
            jobs = listOf("fast-1", "fast-2", "slow"),
            concurrency = 3,
            quota = 5,
            deadlineAtMs = start + 300,
            fetch = { job ->
                if (job == "slow") {
                    delay(5_000)
                    listOf("never")
                } else {
                    delay(20)
                    listOf("$job-a", "$job-b")
                }
            },
        )
        val elapsed = System.currentTimeMillis() - start
        assertTrue("elapsed=$elapsed", elapsed < 1_500)
        assertEquals(4, result.size)
        assertTrue(result.none { it == "never" })
    }

    @Test
    fun zeroQuotaOrEmptyJobsDoNoWork() = runBlocking {
        val calls = AtomicInteger(0)
        assertTrue(
            ConcurrentFetchPolicy.fetchConcurrentUntilQuota(
                jobs = listOf(1, 2),
                concurrency = 2,
                quota = 0,
                fetch = { calls.incrementAndGet(); listOf("x") },
            ).isEmpty(),
        )
        assertTrue(
            ConcurrentFetchPolicy.fetchConcurrentUntilQuota(
                jobs = emptyList<Int>(),
                concurrency = 2,
                quota = 5,
                fetch = { calls.incrementAndGet(); listOf("x") },
            ).isEmpty(),
        )
        assertEquals(0, calls.get())
    }
}
