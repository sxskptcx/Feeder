package com.example.feeder.discovery

import com.example.feeder.storage.CandidatePoolPolicy
import com.example.feeder.storage.FeedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests: Instagram is a normal enabled platform. Real per-post
 * failures (login wall, timeout, photo post) never pause the source or
 * redistribute its quota; only the user's on/off toggle controls it.
 */
class InstagramPausePolicyTest {

    private fun item(source: String, index: Int) = FeedItem(
        id = 0L,
        pageUrl = "https://example.com/${source.lowercase()}/$index",
        source = source,
        title = "$source video $index",
        creator = "creator",
        durationSec = 30,
    )

    @Test
    fun `default instagram is enabled and healthy`() {
        val weights = SourceHealthPolicy.discoveryWeights(
            SourceWeightPolicy.BALANCED,
            DiscoveryDiagnostics(),
            1_234L,
        )
        assertEquals(1.0, weights.getValue("INSTAGRAM"), 0.0)
        assertTrue("INSTAGRAM" in SourceWeightPolicy.activeSources(weights))
        assertEquals(9, PoolQuotaPolicy.targets(weights).getValue("INSTAGRAM"))
        assertTrue(PrefetchBufferPolicy.targetSlots(weights).containsKey("INSTAGRAM"))
    }

    @Test
    fun `instagram runtime failure never zeroes quota or trims the source`() {
        val diagnostics = DiscoveryDiagnostics(
            runtimeErrors = mapOf("INSTAGRAM" to "instagram-login-wall: login required"),
            runtimeErrorAt = mapOf("INSTAGRAM" to 1_000L),
        )
        val weights = SourceHealthPolicy.discoveryWeights(
            SourceWeightPolicy.BALANCED,
            diagnostics,
            1_234L,
        )
        assertEquals(1.0, weights.getValue("INSTAGRAM"), 0.0)
        assertEquals(
            setOf("YOUTUBE", "REDDIT", "X", "INSTAGRAM", "TIKTOK"),
            SourceWeightPolicy.activeSources(weights),
        )

        val targets = PoolQuotaPolicy.targets(weights)
        assertEquals(PoolQuotaPolicy.TOTAL, targets.values.sum())
        assertEquals(9, targets.getValue("INSTAGRAM"))
        assertTrue(PrefetchBufferPolicy.targetSlots(weights).containsKey("INSTAGRAM"))

        val rows = listOf(
            item("INSTAGRAM", 1),
            item("INSTAGRAM", 2),
            item("YOUTUBE", 1),
            item("REDDIT", 1),
            item("INSTAGRAM", 3).copy(played = true),
            item("INSTAGRAM", 4).copy(rejected = true),
        )
        val trimmed = CandidatePoolPolicy.trimUnplayedToTargets(rows, targets)
        assertEquals(2, trimmed.count { it.source == "INSTAGRAM" && !it.played && !it.rejected })
        assertTrue(trimmed.any { it.source == "YOUTUBE" })
        assertTrue(trimmed.any { it.source == "REDDIT" })
    }

    @Test
    fun `repeated failures never pause and manual probe clears errors`() {
        var diagnostics = DiscoveryDiagnostics(
            runtimeErrors = mapOf("INSTAGRAM" to "instagram-login-wall: login required"),
            runtimeErrorAt = mapOf("INSTAGRAM" to 10_000L),
        )
        repeat(20) { round ->
            val weights = SourceHealthPolicy.discoveryWeights(
                SourceWeightPolicy.BALANCED,
                diagnostics,
                10_000L + round * 60_000L,
            )
            assertEquals(1.0, weights.getValue("INSTAGRAM"), 0.0)
            assertEquals(9, PoolQuotaPolicy.targets(weights).getValue("INSTAGRAM"))
            diagnostics = DiscoveryDiagnosticsPolicy.ensurePlatforms(diagnostics)
        }
        assertFalse(SourceHealthPolicy.isInstagramPaused(diagnostics))
        assertEquals(null, SourceHealthPolicy.pausedLabel(diagnostics))

        val probing = DiscoveryDiagnosticsPolicy.requestInstagramProbe(diagnostics)
        assertTrue(probing.runtimeErrors.isEmpty())
        assertFalse(probing.instagramPaused)
    }

    @Test
    fun `logged out or expired instagram is skipped with zero quota and no prefetch probes`() {
        val weights = SourceHealthPolicy.discoveryWeights(
            SourceWeightPolicy.BALANCED,
            DiscoveryDiagnostics(),
            1_234L,
            instagramConnected = false,
        )
        assertEquals(0.0, weights.getValue("INSTAGRAM"), 0.0)
        assertFalse("INSTAGRAM" in SourceWeightPolicy.activeSources(weights))
        val targets = PoolQuotaPolicy.targets(weights)
        assertEquals(0, targets.getValue("INSTAGRAM"))
        assertEquals(PoolQuotaPolicy.TOTAL, targets.values.sum())
        assertFalse(PrefetchBufferPolicy.targetSlots(weights).containsKey("INSTAGRAM"))
        assertTrue(SourceWeightPolicy.activeSources(weights).containsAll(listOf("YOUTUBE", "REDDIT", "X", "TIKTOK")))
    }
}
