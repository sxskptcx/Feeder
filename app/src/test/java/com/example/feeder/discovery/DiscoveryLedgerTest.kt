package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryLedgerTest {

    @Test
    fun ledgerStateRoundTripsAndKeepsPendingDeficitsAndGeneration() {
        val state = DiscoveryLedgerState(
            generation = 4L,
            refeedPending = true,
            pendingDeficits = mapOf("INSTAGRAM" to 12, "TIKTOK" to 4),
            round = 2,
            updatedAt = 1234L,
            lastCommitAt = 1000L,
            queryFailures = mapOf("bad query" to 2),
            surfaceYield = mapOf(
                "bing-news" to SurfaceYieldEntry(attempts = 2, successes = 2, items = 17),
                "brave-search" to SurfaceYieldEntry(attempts = 3, empties = 2, throttles = 1),
            ),
            sourceMenuMatch = mapOf("YOUTUBE" to 0.85, "REDDIT" to 0.2, "X" to 0.0),
        )
        val encoded = DiscoveryLedger.encode(state)
        assertEquals(state, DiscoveryLedger.decode(encoded))
        assertTrue(encoded.contains("INSTAGRAM"))
        assertTrue(encoded.contains("refeedPending"))
    }

    @Test
    fun corruptOrLegacyLedgerPayloadDegradesToFreshState() {
        assertEquals(DiscoveryLedgerState(), DiscoveryLedger.decode("not-json"))
        assertEquals(DiscoveryLedgerState(), DiscoveryLedger.decode("{}"))
        assertEquals(0L, DiscoveryLedger.decode("{}").generation)
        assertTrue(DiscoveryLedger.decode("{}").pendingDeficits.isEmpty())
    }
}
