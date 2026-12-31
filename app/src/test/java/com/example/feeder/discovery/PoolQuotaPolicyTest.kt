package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PoolQuotaPolicyTest {

    private val allOn = SourceWeightPolicy.sanitize(emptyMap())

    @Test
    fun fixedQuotaTableIsSingleSourceOfTruthAndSumsTo50() {
        val fixed = SourceFetchPlanPolicy.FIXED_QUOTAS
        assertEquals(10, fixed["YOUTUBE"])
        assertEquals(13, fixed["REDDIT"])
        assertEquals(9, fixed["X"])
        assertEquals(9, fixed["INSTAGRAM"])
        assertEquals(9, fixed["TIKTOK"])
        assertEquals(50, fixed.values.sum())
        assertEquals(fixed, PoolQuotaPolicy.FIXED_TARGETS)

        val targets = PoolQuotaPolicy.targets(allOn)
        assertEquals(50, targets.values.sum())
        assertEquals(10, targets.getValue("YOUTUBE"))
        assertEquals(13, targets.getValue("REDDIT"))
        assertEquals(9, targets.getValue("X"))
        assertEquals(9, targets.getValue("INSTAGRAM"))
        assertEquals(9, targets.getValue("TIKTOK"))
    }

    @Test
    fun legacySliderFractionsAreIgnoredAndMapToEnabledToggles() {
        // 1.0.0 stored fractional slider shares. They must NOT change quotas.
        val legacy = mapOf(
            "YOUTUBE" to 0.2960064113140106,
            "REDDIT" to 0.25,
            "X" to 0.1462005078792572,
            "INSTAGRAM" to 0.125,
            "TIKTOK" to 0.125,
        )
        val sanitized = SourceWeightPolicy.sanitize(legacy)
        assertTrue(sanitized.values.all { it == 1.0 })
        val targets = PoolQuotaPolicy.targets(legacy)
        assertEquals(10, targets.getValue("YOUTUBE"))
        assertEquals(13, targets.getValue("REDDIT"))
        assertEquals(9, targets.getValue("X"))
        assertEquals(9, targets.getValue("INSTAGRAM"))
        assertEquals(9, targets.getValue("TIKTOK"))
    }

    @Test
    fun mutedSourceRedistributesItsSlotsProportionally() {
        val noX = allOn + ("X" to 0.0)
        val targets = PoolQuotaPolicy.targets(noX)
        assertEquals(50, targets.values.sum())
        assertEquals(0, targets.getValue("X"))
        assertEquals(12, targets.getValue("YOUTUBE"))
        assertEquals(16, targets.getValue("REDDIT"))
        assertEquals(11, targets.getValue("INSTAGRAM"))
        assertEquals(11, targets.getValue("TIKTOK"))
        // Largest active base keeps the largest share.
        assertTrue(targets.getValue("REDDIT") >= targets.getValue("YOUTUBE"))
        assertTrue(targets.getValue("YOUTUBE") >= targets.getValue("INSTAGRAM"))
        assertTrue(targets.getValue("INSTAGRAM") >= targets.getValue("TIKTOK"))
    }

    @Test
    fun strictSingleSourceOwnsAllSlotsAndOthersZero() {
        val strict = SourceWeightPolicy.SOURCES.associateWith {
            if (it == "INSTAGRAM") 1.0 else 0.0
        }
        val targets = PoolQuotaPolicy.targets(strict)
        assertEquals(50, targets.getValue("INSTAGRAM"))
        for (source in SourceWeightPolicy.SOURCES - "INSTAGRAM") {
            assertEquals(0, targets.getValue(source))
        }
        val counts = SourceWeightPolicy.SOURCES.associateWith {
            if (it == "INSTAGRAM") 50 else 0
        }
        assertTrue(PoolQuotaPolicy.deficits(counts, strict).values.all { it == 0 })
        assertTrue(PoolQuotaPolicy.isBalanced(counts, strict))
    }

    @Test
    fun zeroWeightSourcesGetZeroAndNeverReceiveDeficits() {
        val weights = mapOf("YOUTUBE" to 1.0, "TIKTOK" to 0.0)
        val targets = PoolQuotaPolicy.targets(weights)
        assertEquals(50, targets.getValue("YOUTUBE"))
        assertEquals(0, targets.getValue("TIKTOK"))
        val deficits = PoolQuotaPolicy.deficits(
            mapOf("YOUTUBE" to 10, "TIKTOK" to 0),
            weights,
        )
        assertEquals(40, deficits.getValue("YOUTUBE"))
        assertEquals(0, deficits.getValue("TIKTOK"))
    }

    @Test
    fun largestRemainderStillWorksForArbitraryToolWeightMaps() {
        val weights = linkedMapOf("A" to 1.0, "B" to 1.0, "C" to 1.0)
        val targets = PoolQuotaPolicy.targets(weights, total = 100)
        assertEquals(100, targets.values.sum())
        assertEquals(34, targets["A"])
        assertEquals(33, targets["B"])
        assertEquals(33, targets["C"])
    }

    @Test
    fun deficitsAreExactNeverNegativeAndClampOverTargetSources() {
        val counts = mapOf(
            "YOUTUBE" to 40,
            "REDDIT" to 10,
            "X" to 0,
            "INSTAGRAM" to 12,
            "TIKTOK" to 5,
        )
        val deficits = PoolQuotaPolicy.deficits(counts, allOn)
        assertEquals(0, deficits.getValue("YOUTUBE"))
        assertEquals(3, deficits.getValue("REDDIT"))
        assertEquals(9, deficits.getValue("X"))
        assertEquals(0, deficits.getValue("INSTAGRAM"))
        assertEquals(4, deficits.getValue("TIKTOK"))
        assertTrue(deficits.values.all { it >= 0 })
        assertFalse(PoolQuotaPolicy.isBalanced(counts, allOn))
        assertTrue(PoolQuotaPolicy.needsRefill(counts, allOn))

        val hostile = PoolQuotaPolicy.deficits(
            mapOf("YOUTUBE" to -50, "UNKNOWN" to 999),
            allOn,
        )
        assertEquals(10, hostile.getValue("YOUTUBE"))
        assertEquals(13, hostile.getValue("REDDIT"))
        assertEquals(50, hostile.values.sum())
    }

    @Test
    fun balancedRequiresEveryActiveSourceAtQuotaAndRefillTriggersBelowLowWater() {
        val full = PoolQuotaPolicy.targets(allOn)
        assertTrue(PoolQuotaPolicy.isBalanced(full, allOn))
        assertFalse(PoolQuotaPolicy.needsRefill(full, allOn))

        val skewed = mapOf(
            "YOUTUBE" to 50,
            "REDDIT" to 25,
            "X" to 5,
            "INSTAGRAM" to 10,
            "TIKTOK" to 10,
        )
        assertEquals(100, PoolQuotaPolicy.activeCount(skewed, allOn))
        assertFalse(PoolQuotaPolicy.isBalanced(skewed, allOn))
        assertTrue(PoolQuotaPolicy.needsRefill(skewed, allOn))

        val low = SourceWeightPolicy.SOURCES.associateWith { 8 }
        assertTrue(PoolQuotaPolicy.activeCount(low, allOn) < PoolQuotaPolicy.LOW_WATER_MARK)
        assertTrue(PoolQuotaPolicy.needsRefill(low, allOn))
    }
}
