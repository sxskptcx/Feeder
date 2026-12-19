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
        base: Long? = null,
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
        baseCooldownMs = base ?: cooldown,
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
        assertEquals(120_000L, e.cooldownMs) // base * 2^2, never compounding
        e = EndpointBudgetPolicy.record(e, success = false, nowMs = 30)
        assertEquals(240_000L, e.cooldownMs)
        repeat(10) { e = EndpointBudgetPolicy.record(e, success = false, nowMs = 40) }
        assertTrue(e.disabled)
        assertEquals(EndpointBudgetPolicy.MAX_BACKOFF_MS, e.cooldownMs)
    }

    @Test
    fun failureBackoffStartsFromBaseNotFromGrownCooldown() {
        // A previously grown cooldown (240s) with a 30s base must still use
        // the base for the next exponential step (30s * 2^3 = 240s), not
        // compound 240s * 2^3 and jump straight to the cap.
        val failed = endpoint("a", failures = 2, cooldown = 120_000, base = 30_000)
        val next = EndpointBudgetPolicy.record(failed, success = false, nowMs = 50)
        assertEquals(3, next.consecutiveFailures)
        assertEquals(240_000L, next.cooldownMs)
    }

    @Test
    fun successHalvesTheGrownCooldownTowardItsBase() {
        val failed = endpoint("a", failures = 3, cooldown = 240_000, base = 30_000)
        val once = EndpointBudgetPolicy.record(failed, success = true, nowMs = 99)
        assertEquals(0, once.consecutiveFailures)
        assertEquals(120_000L, once.cooldownMs)
        val twice = EndpointBudgetPolicy.record(once, success = true, nowMs = 100)
        assertEquals(60_000L, twice.cooldownMs)
        val thrice = EndpointBudgetPolicy.record(twice, success = true, nowMs = 101)
        assertEquals(30_000L, thrice.cooldownMs)
        // Never below the configured base, even after more successes.
        val atBase = EndpointBudgetPolicy.record(thrice, success = true, nowMs = 102)
        assertEquals(30_000L, atBase.cooldownMs)
        assertTrue(!atBase.disabled)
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
    fun transientFailuresBackOffButNeverDisable() {
        var e = endpoint("a", base = 30_000)
        repeat(12) {
            e = EndpointBudgetPolicy.record(e, success = false, nowMs = 10L * it, transient = true)
        }
        assertTrue(!e.disabled)
        // Transient failures cap one step below the disable threshold.
        assertEquals(
            EndpointBudgetPolicy.backoff(
                30_000,
                EndpointBudgetPolicy.MAX_FAILURES - 1,
            ),
            e.cooldownMs,
        )
        // A hard failure still reaches the disable threshold.
        e = EndpointBudgetPolicy.record(e, success = false, nowMs = 300)
        assertTrue(e.disabled)
        // Success clears both the count and the disabled flag.
        val recovered = EndpointBudgetPolicy.record(e, success = true, nowMs = 400)
        assertTrue(!recovered.disabled)
        assertEquals(0, recovered.consecutiveFailures)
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

    @Test
    fun xPoolContainsQuerySurfacesButNotTheResolver() {
        val ids = EndpointBudgetPolicy.DEFAULT_POOLS.getValue("X").map { it.id }
        assertEquals(EndpointBudgetPolicy.X_SEARCH_ENDPOINTS, ids)
        assertTrue(EndpointBudgetPolicy.X_RESOLVER !in ids)
    }
}
