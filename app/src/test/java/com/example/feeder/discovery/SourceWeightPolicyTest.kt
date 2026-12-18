package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceWeightPolicyTest {

    @Test
    fun emptyMeansEqual() {
        assertEquals(SourceWeightPolicy.EQUAL, SourceWeightPolicy.sanitize(emptyMap()))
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
        assertEquals(0.0, clean["TIKTOK"]!!, 1e-9)
        assertEquals(0.0, clean["REDDIT"]!!, 1e-9)
        assertTrue("UNKNOWN" !in clean)
    }

    @Test
    fun allZeroFallsBackToEqual() {
        val zero = SourceWeightPolicy.SOURCES.associateWith { 0.0 }
        assertEquals(SourceWeightPolicy.EQUAL, SourceWeightPolicy.sanitize(zero))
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
        val effective = SourceWeightPolicy.effective(weights, setOf("REDDIT", "TIKTOK"))
        assertEquals(0.6, effective["REDDIT"]!!, 1e-9)
        assertEquals(0.4, effective["TIKTOK"]!!, 1e-9)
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
    fun intWeightsAndActiveSources() {
        val weights = mapOf("YOUTUBE" to 0.5, "TIKTOK" to 0.25)
        val ints = SourceWeightPolicy.toIntWeights(weights)
        assertEquals(50, ints["YOUTUBE"])
        assertEquals(25, ints["TIKTOK"])
        assertEquals(setOf("YOUTUBE", "TIKTOK"), SourceWeightPolicy.activeSources(weights))
    }
}
