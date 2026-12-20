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
    fun `batch size fills the 100 pool contract instead of stopping at 60`() {
        assertEquals(100, DiscoveryPolicy.BATCH_SIZE)
        assertEquals(100, DiscoveryPolicy.batchSizeFor(0))
        assertEquals(60, DiscoveryPolicy.batchSizeFor(40))
        assertEquals(50, DiscoveryPolicy.batchSizeFor(50))
        assertEquals(40, DiscoveryPolicy.batchSizeFor(60))
        assertEquals(1, DiscoveryPolicy.batchSizeFor(99))
        assertEquals(0, DiscoveryPolicy.batchSizeFor(DiscoveryPolicy.HIGH_WATER_MARK))
        assertEquals(0, DiscoveryPolicy.batchSizeFor(900))
        assertEquals(100, DiscoveryPolicy.batchSizeFor(-5))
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
