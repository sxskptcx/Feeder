package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class DiscoveryPolicyTest {

    private val weights = mapOf(
        "YOUTUBE" to 38,
        "REDDIT" to 22,
        "X" to 20,
        "INSTAGRAM" to 12,
        "TIKTOK" to 8,
    )

    @Test
    fun `batch size rolls between low and high water marks`() {
        assertEquals(DiscoveryPolicy.BATCH_SIZE, DiscoveryPolicy.batchSizeFor(0))
        assertEquals(DiscoveryPolicy.BATCH_SIZE, DiscoveryPolicy.batchSizeFor(40))
        assertEquals(50, DiscoveryPolicy.batchSizeFor(50))
        assertEquals(40, DiscoveryPolicy.batchSizeFor(60))
        assertEquals(0, DiscoveryPolicy.batchSizeFor(DiscoveryPolicy.HIGH_WATER_MARK))
        assertEquals(0, DiscoveryPolicy.batchSizeFor(900))
        assertEquals(DiscoveryPolicy.BATCH_SIZE, DiscoveryPolicy.batchSizeFor(-5))
    }

    @Test
    fun `allocation sums exactly to requested batch`() {
        for (requested in listOf(1, 5, 17, 60, 120, 499)) {
            val allocation = DiscoveryPolicy.allocateSlots(requested, weights)
            assertEquals("requested=$requested", requested, allocation.values.sum())
            assertEquals(weights.keys, allocation.keys)
        }
    }

    @Test
    fun `allocation follows weights approximately`() {
        val allocation = DiscoveryPolicy.allocateSlots(100, weights)
        assertEquals(38, allocation.getValue("YOUTUBE"))
        assertEquals(22, allocation.getValue("REDDIT"))
        assertEquals(20, allocation.getValue("X"))
        assertEquals(12, allocation.getValue("INSTAGRAM"))
        assertEquals(8, allocation.getValue("TIKTOK"))
    }

    @Test
    fun `zero or invalid totals produce zero slots`() {
        assertTrue(DiscoveryPolicy.allocateSlots(0, weights).values.all { it == 0 })
        assertTrue(DiscoveryPolicy.allocateSlots(-10, weights).values.all { it == 0 })
        assertTrue(DiscoveryPolicy.allocateSlots(10, emptyMap()).isEmpty())
        assertTrue(
            DiscoveryPolicy.allocateSlots(10, mapOf("A" to 0, "B" to 0)).values.all { it == 0 },
        )
    }

    @Test
    fun `deficit allocation pulls lagging sources up`() {
        val equal = mapOf("A" to 1, "B" to 1, "C" to 1)
        // Pool A=100, B=10, C=10: B and C are behind and get the whole batch.
        val allocation = DiscoveryPolicy.allocateByDeficit(
            30,
            equal,
            mapOf("A" to 100, "B" to 10, "C" to 10),
        )
        assertEquals(30, allocation.values.sum())
        assertEquals(0, allocation.getValue("A"))
        assertEquals(15, allocation.getValue("B"))
        assertEquals(15, allocation.getValue("C"))
    }

    @Test
    fun `deficit allocation falls back to weights without data`() {
        val equal = mapOf("A" to 1, "B" to 1)
        assertEquals(
            DiscoveryPolicy.allocateSlots(10, equal),
            DiscoveryPolicy.allocateByDeficit(10, equal, emptyMap()),
        )
        // Every source already at its share: the weighted split applies.
        val balanced = DiscoveryPolicy.allocateByDeficit(10, equal, mapOf("A" to 5, "B" to 5))
        assertEquals(10, balanced.values.sum())
        assertEquals(5, balanced.getValue("A"))
        assertEquals(5, balanced.getValue("B"))
    }

    @Test
    fun `deficit allocation respects zero weights and hostile counts`() {
        val weights = mapOf("A" to 1, "B" to 0)
        val allocation = DiscoveryPolicy.allocateByDeficit(
            10,
            weights,
            mapOf("A" to 0, "B" to 50),
        )
        assertEquals(10, allocation.getValue("A"))
        assertEquals(0, allocation.getValue("B"))
        assertTrue(DiscoveryPolicy.allocateByDeficit(0, weights, emptyMap()).values.all { it == 0 })
        assertTrue(DiscoveryPolicy.allocateByDeficit(10, emptyMap(), emptyMap()).isEmpty())
        val hostile = DiscoveryPolicy.allocateByDeficit(
            10,
            mapOf("A" to 1, "B" to 1),
            mapOf("A" to -5, "B" to 1),
        )
        assertEquals(10, hostile.values.sum())
        assertEquals(weights.keys, allocation.keys)
    }

    @Test
    fun `archive windows stay inside archive and requested bounds`() {
        val now = 1_795_000_000L
        val random = Random(123)
        repeat(500) {
            val (after, before) = DiscoveryPolicy.randomArchiveWindow(now, random)
            assertTrue("after=$after before=$before", after < before)
            assertTrue("after=$after", after >= DiscoveryPolicy.ARCHIVE_MIN_EPOCH_SEC)
            assertTrue("before=$before now=$now", before <= now)
            val window = before - after
            assertTrue("window=$window", window in 6 * 60 * 60..7 * 24 * 60 * 60)
        }
    }

    @Test
    fun `archive windows cover both recent and deep archive`() {
        val now = 1_795_000_000L
        val random = Random(55)
        var recent = 0
        var deep = 0
        repeat(500) {
            val (_, before) = DiscoveryPolicy.randomArchiveWindow(now, random)
            if (before >= now - 31L * 24 * 60 * 60) recent++ else deep++
        }
        assertTrue("recent=$recent deep=$deep", recent > 100)
        assertTrue("recent=$recent deep=$deep", deep > 100)
    }

    @Test
    fun `tiny or malformed now still produces a valid window`() {
        val (after, before) = DiscoveryPolicy.randomArchiveWindow(0L, Random(1))
        assertTrue(after < before)
        assertTrue(after >= DiscoveryPolicy.ARCHIVE_MIN_EPOCH_SEC)
    }
}
