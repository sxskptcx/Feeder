package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceWeightPolicyTest {

    @Test
    fun emptyMeansBalancedCoreQuarterPlusIgTikTokHalf() {
        assertEquals(SourceWeightPolicy.BALANCED, SourceWeightPolicy.sanitize(emptyMap()))
        val balanced = SourceWeightPolicy.BALANCED
        assertEquals(1.0, balanced.getValue("YOUTUBE"), 1e-9)
        assertEquals(1.0, balanced.getValue("REDDIT"), 1e-9)
        assertEquals(1.0, balanced.getValue("X"), 1e-9)
        assertEquals(1.0, balanced.getValue("INSTAGRAM"), 1e-9)
        assertEquals(1.0, balanced.getValue("TIKTOK"), 1e-9)
        assertEquals(5.0, balanced.values.sum(), 1e-9)
        // The legacy explicit equal map remains available for tools/tests.
        assertTrue(SourceWeightPolicy.EQUAL.values.all { it == 0.2 })
    }

    @Test
    fun sanitizeClampsDropsUnknownAndFillsMissing() {
        val clean = SourceWeightPolicy.sanitize(
            mapOf(
                "YOUTUBE" to 2.0,
                "TIKTOK" to Double.NaN,
                "UNKNOWN" to 1.0,
                "REDDIT" to -1.0,
            ),
        )
        assertEquals(SourceWeightPolicy.SOURCES, clean.keys.toList())
        assertEquals(1.0, clean["YOUTUBE"]!!, 1e-9)
        // Non-finite/negative/missing toggle to off; any positive value to on.
        assertEquals(0.0, clean["TIKTOK"]!!, 1e-9)
        assertEquals(0.0, clean["REDDIT"]!!, 1e-9)
        assertEquals(0.0, clean["X"]!!, 1e-9)
        assertTrue("UNKNOWN" !in clean)
    }

    @Test
    fun allZeroFallsBackToBalanced() {
        val zero = SourceWeightPolicy.SOURCES.associateWith { 0.0 }
        assertEquals(SourceWeightPolicy.BALANCED, SourceWeightPolicy.sanitize(zero))
    }

    @Test
    fun menuMatchBoostsBestSourceWithoutBreakingZeroOrStrict() {
        val base = SourceWeightPolicy.BALANCED
        val preferred = SourceWeightPolicy.withMenuPreference(
            base,
            mapOf("YOUTUBE" to 1.0, "REDDIT" to 0.0),
        )
        assertEquals(1.0, preferred.values.sum(), 1e-9)
        val neutralShare = 1.0 / SourceWeightPolicy.SOURCES.size
        assertTrue(preferred.getValue("YOUTUBE") > neutralShare)
        assertTrue(preferred.getValue("REDDIT") < neutralShare)
        // No menu scores => exact base weights.
        assertEquals(base, SourceWeightPolicy.withMenuPreference(base, emptyMap()))

        val zeroed = mapOf(
            "YOUTUBE" to 1.0,
            "REDDIT" to 1.0,
            "X" to 0.0,
            "INSTAGRAM" to 0.0,
            "TIKTOK" to 0.0,
        )
        val withZero = SourceWeightPolicy.withMenuPreference(
            zeroed,
            mapOf("X" to 1.0, "YOUTUBE" to 0.0),
        )
        assertEquals(0.0, withZero.getValue("X"), 0.0)
        assertTrue(withZero.getValue("YOUTUBE") > 0.0)

        val strict = SourceWeightPolicy.SOURCES.associateWith {
            if (it == "TIKTOK") 1.0 else 0.0
        }
        val strictPreferred = SourceWeightPolicy.withMenuPreference(
            strict,
            mapOf("TIKTOK" to 1.0, "YOUTUBE" to 1.0),
        )
        assertEquals(1.0, strictPreferred.getValue("TIKTOK"), 1e-9)
        assertEquals(0.0, strictPreferred.getValue("YOUTUBE"), 0.0)

        val hostile = SourceWeightPolicy.withMenuPreference(
            base,
            mapOf("YOUTUBE" to Double.NaN, "REDDIT" to 9.0),
        )
        assertEquals(1.0, hostile.values.sum(), 1e-9)
        assertTrue(hostile.values.all { it.isFinite() })
    }

    @Test
    fun strictSourceIsThePinnedOne() {
        val tiktokOnly = SourceWeightPolicy.SOURCES.associateWith {
            if (it == "TIKTOK") 1.0 else 0.0
        }
        assertEquals("TIKTOK", SourceWeightPolicy.strictSource(tiktokOnly))
        assertNull(SourceWeightPolicy.strictSource(SourceWeightPolicy.EQUAL))
        assertNull(SourceWeightPolicy.strictSource(emptyMap()))
    }

    @Test
    fun effectiveRenormalizesOverAvailableSources() {
        val weights = mapOf(
            "YOUTUBE" to 0.5,
            "REDDIT" to 0.3,
            "TIKTOK" to 0.2,
        )
        // Source weights are on/off toggles now: both enabled sources share equally.
        val effective = SourceWeightPolicy.effective(weights, setOf("REDDIT", "TIKTOK"))
        assertEquals(0.5, effective["REDDIT"]!!, 1e-9)
        assertEquals(0.5, effective["TIKTOK"]!!, 1e-9)
        assertTrue("YOUTUBE" !in effective)
    }

    @Test
    fun effectiveWithNoWeightedSourceSplitsEvenly() {
        val weights = mapOf("YOUTUBE" to 1.0)
        val effective = SourceWeightPolicy.effective(weights, setOf("REDDIT", "TIKTOK"))
        assertEquals(0.5, effective["REDDIT"]!!, 1e-9)
        assertEquals(0.5, effective["TIKTOK"]!!, 1e-9)
    }

    @Test
    fun activeSourcesDropsZeroWeights() {
        val weights = mapOf("YOUTUBE" to 0.5, "TIKTOK" to 0.25)
        assertEquals(setOf("YOUTUBE", "TIKTOK"), SourceWeightPolicy.activeSources(weights))
    }
}
