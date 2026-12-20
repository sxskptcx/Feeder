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
    fun failuresBackOffExponentiallyButNeverDisablePermanently() {
        var e = endpoint("a")
        e = EndpointBudgetPolicy.record(e, success = false, nowMs = 10)
        assertEquals(1, e.consecutiveFailures)
        assertEquals(60_000L, e.cooldownMs)
        e = EndpointBudgetPolicy.record(e, success = false, nowMs = 20)
        assertEquals(120_000L, e.cooldownMs) // base * 2^2, never compounding
        e = EndpointBudgetPolicy.record(e, success = false, nowMs = 30)
        assertEquals(240_000L, e.cooldownMs)
        repeat(10) { e = EndpointBudgetPolicy.record(e, success = false, nowMs = 40) }
        assertTrue(!e.disabled)
        assertEquals(
            EndpointBudgetPolicy.backoff(30_000, EndpointBudgetPolicy.MAX_FAILURES),
            e.cooldownMs,
        )
        assertTrue(e.cooldownMs <= EndpointBudgetPolicy.MAX_BACKOFF_MS)
        // After the capped cooldown elapses, the endpoint is selectable again.
        val decision = EndpointBudgetPolicy.choose(
            "YOUTUBE",
            listOf(e),
            nowMs = 40 + e.cooldownMs,
        )
        assertEquals("a", decision.endpoint?.id)
        // A success also recovers immediately and decays the backoff.
        val recovered = EndpointBudgetPolicy.record(e, success = true, nowMs = 100)
        assertTrue(!recovered.disabled)
        assertEquals(0, recovered.consecutiveFailures)
        assertTrue(recovered.cooldownMs < EndpointBudgetPolicy.MAX_BACKOFF_MS)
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
    fun transientThrottlesUseShortBackoffAndNeverDisable() {
        var e = endpoint("a", base = 30_000)
        repeat(12) {
            e = EndpointBudgetPolicy.record(e, success = false, nowMs = 10L * it, transient = true)
        }
        assertTrue(!e.disabled)
        // A 429 backs off briefly (capped at 2 min), never hours.
        assertTrue(e.cooldownMs <= EndpointBudgetPolicy.TRANSIENT_MAX_BACKOFF_MS)
        assertEquals(EndpointBudgetPolicy.TRANSIENT_MAX_BACKOFF_MS, e.cooldownMs)
        // A hard failure grows to the hourly cap but still never disables.
        e = EndpointBudgetPolicy.record(e, success = false, nowMs = 300)
        assertTrue(!e.disabled)
        assertTrue(e.cooldownMs <= EndpointBudgetPolicy.MAX_BACKOFF_MS)
        // Success clears the failure count and decays the cooldown.
        val recovered = EndpointBudgetPolicy.record(e, success = true, nowMs = 400)
        assertTrue(!recovered.disabled)
        assertEquals(0, recovered.consecutiveFailures)
        assertTrue(recovered.cooldownMs < e.cooldownMs)
    }

    @Test
    fun recordOutcomeSeparatesEmptyYieldFromThrottleAndNetworkErrors() {
        val base = endpoint("a", base = 30_000)
        val empty = EndpointBudgetPolicy.recordOutcome(
            base,
            EndpointBudgetPolicy.Outcome.EMPTY,
            nowMs = 100,
        )
        assertEquals(100, empty.lastUsedAt)
        assertEquals(0, empty.consecutiveFailures)
        assertEquals(30_000L, empty.cooldownMs)
        val throttled = EndpointBudgetPolicy.recordOutcome(
            base,
            EndpointBudgetPolicy.Outcome.THROTTLE,
            nowMs = 100,
        )
        assertEquals(1, throttled.consecutiveFailures)
        assertTrue(throttled.cooldownMs <= EndpointBudgetPolicy.TRANSIENT_MAX_BACKOFF_MS)
        val network = EndpointBudgetPolicy.recordOutcome(
            base,
            EndpointBudgetPolicy.Outcome.NETWORK_ERROR,
            nowMs = 100,
        )
        assertEquals(1, network.consecutiveFailures)
        assertEquals(60_000L, network.cooldownMs)
        val ok = EndpointBudgetPolicy.recordOutcome(
            network,
            EndpointBudgetPolicy.Outcome.SUCCESS,
            nowMs = 200,
        )
        assertEquals(0, ok.consecutiveFailures)
    }

    @Test
    fun repeatedLowYieldCoolsDownBrieflyAndRecoversOnSuccess() {
        val now = 1_000_000L
        var e = endpoint("a", base = 30_000)
        e = EndpointBudgetPolicy.recordOutcome(e, EndpointBudgetPolicy.Outcome.EMPTY, nowMs = now)
        assertEquals(1, e.consecutiveLowYield)
        assertEquals(30_000L, e.cooldownMs)
        e = EndpointBudgetPolicy.recordOutcome(e, EndpointBudgetPolicy.Outcome.EMPTY, nowMs = now + 1)
        assertEquals(2, e.consecutiveLowYield)
        assertEquals(60_000L, e.cooldownMs)
        e = EndpointBudgetPolicy.recordOutcome(e, EndpointBudgetPolicy.Outcome.EMPTY, nowMs = now + 2)
        assertEquals(3, e.consecutiveLowYield)
        assertEquals(120_000L, e.cooldownMs)
        // Cooling surface is skipped until its short cooldown elapses.
        assertNull(EndpointBudgetPolicy.choose("YOUTUBE", listOf(e), nowMs = now + 100).endpoint)
        assertEquals(
            "a",
            EndpointBudgetPolicy.choose(
                "YOUTUBE",
                listOf(e),
                nowMs = now + 2 + e.cooldownMs + 1,
            ).endpoint?.id,
        )
        repeat(12) {
            e = EndpointBudgetPolicy.recordOutcome(e, EndpointBudgetPolicy.Outcome.EMPTY, nowMs = now + 200 + it)
        }
        assertTrue(e.cooldownMs <= EndpointBudgetPolicy.LOW_YIELD_COOLDOWN_CAP_MS)
        assertEquals(EndpointBudgetPolicy.LOW_YIELD_COOLDOWN_CAP_MS, e.cooldownMs)
        assertTrue(!e.disabled)
        val recovered = EndpointBudgetPolicy.recordOutcome(
            e,
            EndpointBudgetPolicy.Outcome.SUCCESS,
            nowMs = now + 500,
        )
        assertEquals(0, recovered.consecutiveLowYield)
        assertTrue(recovered.cooldownMs < e.cooldownMs)
    }

    @Test
    fun chooseCanBypassCooldownForRefeed() {
        val now = 1_000_000L
        val cooling = endpoint("a", lastUsed = now - 1, cooldown = 3_600_000)
        assertNull(EndpointBudgetPolicy.choose("YOUTUBE", listOf(cooling), now).endpoint)
        assertEquals(
            "a",
            EndpointBudgetPolicy.choose("YOUTUBE", listOf(cooling), now, ignoreCooldown = true)
                .endpoint?.id,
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

    @Test
    fun xPoolContainsQuerySurfacesButNotTheResolver() {
        val ids = EndpointBudgetPolicy.DEFAULT_POOLS.getValue("X").map { it.id }
        assertEquals(EndpointBudgetPolicy.X_SEARCH_ENDPOINTS, ids)
        assertTrue(EndpointBudgetPolicy.X_RESOLVER !in ids)
    }

    @Test
    fun vestigialEndpointsAreRemovedAndLiveQuerySurfacesExist() {
        val ids = EndpointBudgetPolicy.DEFAULT_POOLS.values.flatten().map { it.id }.toSet()
        val removed = setOf(
            "ytdlp-search",
            "rxddit",
            "ytdlp-reel",
            "tiktok-creator-1",
            "tiktok-creator-2",
            "brave-search",
            "ddg-search",
            "google-news",
        )
        assertTrue(ids.intersect(removed).isEmpty())
        assertTrue(EndpointBudgetPolicy.YT_INNERTUBE in ids)
        assertTrue(EndpointBudgetPolicy.REDDIT_PULLPUSH in ids)
        assertTrue(EndpointBudgetPolicy.X_BING_NEWS in ids)
        assertTrue(EndpointBudgetPolicy.TIKTOK_TAG in ids)
        assertTrue(EndpointBudgetPolicy.TIKTOK_YAHOO_VIDEO in ids)
        assertTrue(EndpointBudgetPolicy.IG_YAHOO_VIDEO in ids)
    }
}
