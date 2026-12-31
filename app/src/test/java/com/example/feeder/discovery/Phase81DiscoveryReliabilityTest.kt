package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase81DiscoveryReliabilityTest {

    @Test
    fun `instagram failures never disable the source or redistribute its quota`() {
        val now = 10_000_000L
        val failed = DiscoveryDiagnosticsPolicy.recordRuntimeError(
            DiscoveryDiagnostics(),
            "INSTAGRAM",
            "instagram-login-wall: login required",
            now,
        )
        assertFalse(failed.instagramPaused)
        assertFalse(SourceHealthPolicy.isInstagramPaused(failed))
        assertEquals(null, SourceHealthPolicy.pausedLabel(failed))
        val weights = SourceHealthPolicy.discoveryWeights(
            SourceWeightPolicy.BALANCED,
            failed,
            now,
        )
        assertEquals(1.0, weights.getValue("INSTAGRAM"), 0.0)
        val targets = PoolQuotaPolicy.targets(weights)
        assertEquals(PoolQuotaPolicy.TOTAL, targets.values.sum())
        assertEquals(9, targets.getValue("INSTAGRAM"))
        assertEquals(10, targets.getValue("YOUTUBE"))
        assertEquals(13, targets.getValue("REDDIT"))
        for (later in listOf(1_000L, 5L * 60L * 1000L, 24L * 60L * 60L * 1000L)) {
            assertEquals(
                1.0,
                SourceHealthPolicy.discoveryWeights(
                    SourceWeightPolicy.BALANCED,
                    failed,
                    now + later,
                ).getValue("INSTAGRAM"),
                0.0,
            )
        }
        val timeout = DiscoveryDiagnosticsPolicy.recordRuntimeError(
            failed,
            "INSTAGRAM",
            "instagram-resolve-timeout: deadline",
            now + 1,
        )
        assertFalse(SourceHealthPolicy.isInstagramPaused(timeout))
        assertTrue(SourceHealthPolicy.isInstagramUnavailable("instagram-resolve-timeout: deadline"))
    }

    @Test
    fun `manual retry probe clears recorded errors without pausing on failure`() {
        val failed = DiscoveryDiagnostics(
            runtimeErrors = mapOf("INSTAGRAM" to "instagram-login-wall: login required"),
            runtimeErrorAt = mapOf("INSTAGRAM" to 1234L),
        )
        val probing = DiscoveryDiagnosticsPolicy.requestInstagramProbe(failed)
        assertTrue(probing.runtimeErrors.isEmpty())
        assertFalse(probing.instagramPaused)
        val stillFailed = DiscoveryDiagnosticsPolicy.recordRuntimeError(
            probing,
            "INSTAGRAM",
            "instagram-login-wall: probe yielded no playable reels",
            2000L,
        )
        assertFalse(stillFailed.instagramPaused)
        assertFalse(SourceHealthPolicy.isInstagramPaused(stillFailed))
        assertEquals(
            1.0,
            SourceHealthPolicy.discoveryWeights(
                SourceWeightPolicy.BALANCED,
                stillFailed,
                2000L,
            ).getValue("INSTAGRAM"),
            0.0,
        )
        val recovered = DiscoveryDiagnosticsPolicy.clearRuntimeError(stillFailed, "INSTAGRAM")
        assertTrue(recovered.runtimeErrors.isEmpty())
        assertTrue(recovered.runtimeErrorAt.isEmpty())
        assertFalse(SourceHealthPolicy.isInstagramPaused(recovered))
    }

    @Test
    fun `yahoo and bing each get an independent query resolution slot`() {
        val bing = XDiscoveryPolicy.resolutionQueryKey("bing-news", "Space Video")
        val yahoo = XDiscoveryPolicy.resolutionQueryKey("yahoo-x", "Space Video")
        assertEquals("bing-news:space video", bing)
        assertEquals("yahoo-x:space video", yahoo)
        assertFalse(bing == yahoo)
    }

    @Test
    fun `vx 429 circuit pauses hedges then recovers`() {
        assertTrue(XResolverPolicy.shouldStartVxHedge(1000L, 0L))
        assertFalse(XResolverPolicy.shouldStartVxHedge(1000L, 2000L))
        assertTrue(XResolverPolicy.shouldStartVxHedge(2000L, 2000L))
        assertEquals(60_000L, XResolverPolicy.VX_THROTTLE_COOLDOWN_MS)
    }

    @Test
    fun `only latest refeed request runs and process restart does not deadlock`() {
        assertTrue(DiscoveryRefeedPolicy.isLatestRefeedRequest(2L, 2L))
        assertFalse(DiscoveryRefeedPolicy.isLatestRefeedRequest(1L, 2L))
        assertTrue(DiscoveryRefeedPolicy.isLatestRefeedRequest(2L, 0L))
    }

    @Test
    fun `tiktok retry window remains bounded by overall deadline`() {
        assertEquals(15_000L, FetchBudgetPolicy.sourceDeadlineMs("TIKTOK"))
        assertTrue(FetchBudgetPolicy.sourceDeadlineMs("TIKTOK") <= FetchBudgetPolicy.HARD_DEADLINE_MS)
    }
}
