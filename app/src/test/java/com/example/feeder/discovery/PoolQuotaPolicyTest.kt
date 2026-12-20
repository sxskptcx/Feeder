package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PoolQuotaPolicyTest {

    private val equal = SourceWeightPolicy.EQUAL

    @Test
    fun equalWeightsProduceExactlyTwentyEachAndOneHundredTotal() {
        val targets = PoolQuotaPolicy.targets(equal)
        assertEquals(100, targets.values.sum())
        for (source in SourceWeightPolicy.SOURCES) {
            assertEquals("$source target", 20, targets[source])
        }
    }

    @Test
    fun balancedDefaultProducesTwentyFiveTwentyFiveTwentyFiveAndSplitTail() {
        val targets = PoolQuotaPolicy.targets(SourceWeightPolicy.BALANCED)
        assertEquals(100, targets.values.sum())
        assertEquals(25, targets.getValue("YOUTUBE"))
        assertEquals(25, targets.getValue("REDDIT"))
        assertEquals(25, targets.getValue("X"))
        assertEquals(25, targets.getValue("INSTAGRAM") + targets.getValue("TIKTOK"))
        assertTrue(targets.getValue("INSTAGRAM") in 12..13)
        assertTrue(targets.getValue("TIKTOK") in 12..13)
    }

    @Test
    fun largestRemainderDistributesTheRemainderDeterministically() {
        val weights = linkedMapOf(
            "A" to 1.0,
            "B" to 1.0,
            "C" to 1.0,
        )
        val targets = PoolQuotaPolicy.targets(weights, total = 100)
        assertEquals(100, targets.values.sum())
        assertEquals(34, targets["A"])
        assertEquals(33, targets["B"])
        assertEquals(33, targets["C"])

        val weighted = linkedMapOf(
            "YOUTUBE" to 0.38,
            "REDDIT" to 0.22,
            "X" to 0.20,
            "INSTAGRAM" to 0.12,
            "TIKTOK" to 0.08,
        )
        val result = PoolQuotaPolicy.targets(weighted)
        assertEquals(100, result.values.sum())
        assertEquals(38, result["YOUTUBE"])
        assertEquals(22, result["REDDIT"])
        assertEquals(20, result["X"])
        assertEquals(12, result["INSTAGRAM"])
        assertEquals(8, result["TIKTOK"])
    }

    @Test
    fun strictSingleSourceOwnsAllSlotsAndOthersZero() {
        val strict = SourceWeightPolicy.SOURCES.associateWith {
            if (it == "INSTAGRAM") 1.0 else 0.0
        }
        val targets = PoolQuotaPolicy.targets(strict)
        assertEquals(100, targets.getValue("INSTAGRAM"))
        for (source in SourceWeightPolicy.SOURCES - "INSTAGRAM") {
            assertEquals(0, targets.getValue(source))
        }
        // Strict-mode target also has no deficit once it owns 100.
        val counts = SourceWeightPolicy.SOURCES.associateWith {
            if (it == "INSTAGRAM") 100 else 0
        }
        assertTrue(PoolQuotaPolicy.deficits(counts, strict).values.all { it == 0 })
        assertTrue(PoolQuotaPolicy.isBalanced(counts, strict))
    }

    @Test
    fun zeroWeightSourcesGetZeroAndNeverReceiveDeficits() {
        val weights = mapOf("YOUTUBE" to 1.0, "TIKTOK" to 0.0)
        val targets = PoolQuotaPolicy.targets(weights)
        assertEquals(100, targets.getValue("YOUTUBE"))
        assertEquals(0, targets.getValue("TIKTOK"))
        val deficits = PoolQuotaPolicy.deficits(
            mapOf("YOUTUBE" to 10, "TIKTOK" to 0),
            weights,
        )
        assertEquals(90, deficits.getValue("YOUTUBE"))
        assertEquals(0, deficits.getValue("TIKTOK"))
    }

    @Test
    fun deficitsAreExactNeverNegativeAndClampOverTargetSources() {
        val counts = mapOf(
            "YOUTUBE" to 30, // over target 20
            "REDDIT" to 10,
            "X" to 0,
            "INSTAGRAM" to 19,
            "TIKTOK" to 5,
        )
        val deficits = PoolQuotaPolicy.deficits(counts, equal)
        assertEquals(0, deficits.getValue("YOUTUBE"))
        assertEquals(10, deficits.getValue("REDDIT"))
        assertEquals(20, deficits.getValue("X"))
        assertEquals(1, deficits.getValue("INSTAGRAM"))
        assertEquals(15, deficits.getValue("TIKTOK"))
        assertTrue(deficits.values.all { it >= 0 })
        assertFalse(PoolQuotaPolicy.isBalanced(counts, equal))
        assertTrue(PoolQuotaPolicy.needsRefill(counts, equal))

        // Hostile negative/unknown counts are treated as zero.
        val hostile = PoolQuotaPolicy.deficits(
            mapOf("YOUTUBE" to -50, "UNKNOWN" to 999),
            equal,
        )
        assertEquals(20, hostile.getValue("YOUTUBE"))
        assertEquals(20, hostile.getValue("REDDIT"))
        assertEquals(100, hostile.values.sum())
    }

    @Test
    fun balancedRequiresEveryActiveSourceAtQuotaAndRefillTriggersBelowLowWater() {
        val full = SourceWeightPolicy.SOURCES.associateWith { 20 }
        assertTrue(PoolQuotaPolicy.isBalanced(full, equal))
        assertFalse(PoolQuotaPolicy.needsRefill(full, equal))

        val skewed = mapOf(
            "YOUTUBE" to 40,
            "REDDIT" to 15,
            "X" to 15,
            "INSTAGRAM" to 15,
            "TIKTOK" to 15,
        )
        assertEquals(100, PoolQuotaPolicy.activeCount(skewed, equal))
        assertFalse(PoolQuotaPolicy.isBalanced(skewed, equal))
        assertTrue(PoolQuotaPolicy.needsRefill(skewed, equal))

        // Total below ~90 triggers refill even if counts look evenly spread.
        val low = SourceWeightPolicy.SOURCES.associateWith { 17 }
        assertTrue(PoolQuotaPolicy.activeCount(low, equal) < PoolQuotaPolicy.LOW_WATER_MARK)
        assertTrue(PoolQuotaPolicy.needsRefill(low, equal))

        // Inactive/unknown rows do not count toward active total.
        val withInactive = mapOf("YOUTUBE" to 20, "REDDIT" to 20, "X" to 20, "INSTAGRAM" to 20, "TIKTOK" to 20)
        assertFalse(PoolQuotaPolicy.needsRefill(withInactive, equal))
        assertTrue(PoolQuotaPolicy.deficits(emptyMap(), equal).values.all { it == 20 })
    }
}
