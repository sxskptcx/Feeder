package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InstagramRecoveryDiagnosticsTest {
    @Test
    fun `refeed cooldown blocks rapid repeats and honors after interval`() {
        val start = 1_000_000L
        assertEquals(20_000L, RefeedCooldownPolicy.remainingMs(start, start))
        assertFalse(RefeedCooldownPolicy.canStart(start, start + 5_000L))
        assertEquals(15_000L, RefeedCooldownPolicy.remainingMs(start, start + 5_000L))
        assertTrue(RefeedCooldownPolicy.canStart(start, start + 20_000L))
        assertEquals(0L, RefeedCooldownPolicy.remainingMs(0L, start))
    }

    @Test
    fun `cooldown diagnostics and status copy are explicit`() {
        var state = DiscoveryDiagnosticsPolicy.empty()
        state = DiscoveryDiagnosticsPolicy.platformFinished(
            state = state,
            source = "INSTAGRAM",
            fetched = 0,
            inserted = 0,
            filteredOut = 0,
            languageHistogram = emptyMap(),
            queries = listOf("nature"),
            error = null,
            throttled = true,
            now = 50_000L,
            cooldownMs = 40_000L,
        )
        val ig = state.platforms.getValue("INSTAGRAM")
        assertEquals(PlatformState.THROTTLED, ig.state)
        assertEquals(40_000L, ig.cooldownRemainingMs)
        assertTrue(ig.lastError.orEmpty().contains("429"))
        assertEquals(30_000L, DiscoveryDiagnosticsPolicy.instagramCooldownRemainingMs(state, 60_000L))
        assertEquals(0L, DiscoveryDiagnosticsPolicy.instagramCooldownRemainingMs(state, 95_000L))

        assertTrue(
            DiscoveryDiagnosticsPolicy.instagramStatusLine("CONNECTED", null, 12_500L)
                .contains("retry in 13s"),
        )
        assertTrue(
            DiscoveryDiagnosticsPolicy.instagramStatusLine("EXPIRED_OR_CHALLENGED", "COOKIES_MISSING", 0L)
                .contains("cookies incomplete"),
        )
        assertTrue(
            DiscoveryDiagnosticsPolicy.instagramStatusLine("EXPIRED_OR_CHALLENGED", "CHALLENGE_REDIRECT", 0L)
                .contains("checkpoint"),
        )
        assertTrue(
            DiscoveryDiagnosticsPolicy.instagramStatusLine("EXPIRED_OR_CHALLENGED", "HTTP_403", 0L)
                .contains("401/403"),
        )
        assertTrue(
            DiscoveryDiagnosticsPolicy.instagramStatusLine("LOGGED_OUT", null, 0L)
                .contains("opt-in login required"),
        )
    }
}
