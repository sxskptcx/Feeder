package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EndpointBudgetPolicyTest {

    private fun endpoint(
        id: String,
        source: String = "YOUTUBE",
        cooldown: Long = EndpointBudgetPolicy.COOLDOWN_SEARCH,
        lastUsed: Long = 0,
        failures: Int = 0,
        disabled: Boolean = false,
    ) = EndpointBudgetPolicy.Endpoint(
        id = id,
        source = source,
        cooldownMs = cooldown,
        lastUsedAt = lastUsed,
        consecutiveFailures = failures,
        disabled = disabled,
    )

    @Test
    fun picksTheLeastRecentlyUsedReadyEndpoint() {
        val now = 1_000_000L
        val endpoints = listOf(
            endpoint("a", lastUsed = now - 100_000),
            endpoint("b", lastUsed = now - 200_000),
            endpoint("c", lastUsed = now - 50_000),
        )
        val decision = EndpointBudgetPolicy.choose("YOUTUBE", endpoints, now)
        assertEquals("b", decision.endpoint?.id)
        assertEquals(0, decision.waitMs)
    }

    @Test
    fun respectsPerEndpointCooldowns() {
        val now = 1_000_000L
        val endpoints = listOf(
            endpoint("a", lastUsed = now - 10_000),
            endpoint("b", lastUsed = now - 5_000),
        )
        val decision = EndpointBudgetPolicy.choose("YOUTUBE", endpoints, now)
        assertNull(decision.endpoint)
        assertTrue(decision.waitMs > 0)
        assertTrue(decision.reason.contains("cooling"))
    }

    @Test
    fun oneReadyEndpointUnlocksThePlatform() {
        val now = 1_000_000L
        val endpoints = listOf(
            endpoint("slow", lastUsed = now - 10_000, cooldown = 3_600_000),
            endpoint("fast", lastUsed = now - 40_000),
        )
        assertEquals(
            "fast",
            EndpointBudgetPolicy.choose("YOUTUBE", endpoints, now).endpoint?.id,
        )
        assertEquals(1, EndpointBudgetPolicy.readyCount("YOUTUBE", endpoints, now))
    }

    @Test
    fun disabledAndForeignEndpointsAreIgnored() {
        val now = 1_000_000L
        val endpoints = listOf(
            endpoint("off", disabled = true),
            endpoint("reddit", source = "REDDIT"),
        )
        val decision = EndpointBudgetPolicy.choose("YOUTUBE", endpoints, now)
        assertNull(decision.endpoint)
        assertEquals(-1, decision.waitMs)
    }

    @Test
    fun failuresBackOffExponentiallyAndDisable() {
        var e = endpoint("a")
        e = EndpointBudgetPolicy.record(e, success = false, nowMs = 10)
        assertEquals(1, e.consecutiveFailures)
        assertEquals(60_000L, e.cooldownMs)
        e = EndpointBudgetPolicy.record(e, success = false, nowMs = 20)
        assertEquals(240_000L, e.cooldownMs) // doubles from the current cooldown
        repeat(10) { e = EndpointBudgetPolicy.record(e, success = false, nowMs = 30) }
        assertTrue(e.disabled)
        assertEquals(EndpointBudgetPolicy.MAX_BACKOFF_MS, e.cooldownMs)
    }

    @Test
    fun successResetsFailuresAndKeepsTheCooldown() {
        val failed = endpoint("a", failures = 3, cooldown = 240_000)
        val recovered = EndpointBudgetPolicy.record(failed, success = true, nowMs = 99)
        assertEquals(0, recovered.consecutiveFailures)
        assertEquals(240_000L, recovered.cooldownMs)
        assertTrue(!recovered.disabled)
    }

    @Test
    fun backoffIsBoundedAndMonotonic() {
        assertEquals(30_000L, EndpointBudgetPolicy.backoff(30_000, 0))
        assertEquals(60_000L, EndpointBudgetPolicy.backoff(30_000, 1))
        assertEquals(120_000L, EndpointBudgetPolicy.backoff(30_000, 2))
        assertTrue(
            EndpointBudgetPolicy.backoff(30_000, 20) <= EndpointBudgetPolicy.MAX_BACKOFF_MS,
        )
        assertEquals(
            EndpointBudgetPolicy.MAX_BACKOFF_MS,
            EndpointBudgetPolicy.backoff(Long.MAX_VALUE, 2),
        )
    }

    @Test
    fun defaultPoolsCoverAllFivePlatforms() {
        for (source in SourceWeightPolicy.SOURCES) {
            val pool = EndpointBudgetPolicy.DEFAULT_POOLS[source]
            assertTrue("$source has no endpoints", !pool.isNullOrEmpty())
            assertTrue(pool!!.all { it.source == source })
            assertTrue(pool.map { it.id }.distinct().size == pool.size)
        }
    }
}
