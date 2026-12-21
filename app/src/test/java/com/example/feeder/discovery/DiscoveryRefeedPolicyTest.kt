package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryRefeedPolicyTest {

    private fun row(index: Int, source: String = "INSTAGRAM") = FeedItem(
        id = index.toLong(),
        pageUrl = "https://www.instagram.com/p/Cached$index/",
        source = source,
        title = "Cached $index",
        creator = "ig",
        durationSec = 30,
    )

    @Test
    fun `strict single-source Refeed with duplicate cached URLs does not wipe that source pool`() = runBlocking {
        val existing = (1..20).map { row(it) }
        val active = setOf("INSTAGRAM")
        val existingUrls = DiscoveryRefeedPolicy.existingUrlsFor(
            rows = existing,
            refeed = true,
            activeSources = active,
        )
        assertTrue("active source unplayed URLs must not block refeed", existingUrls.isEmpty())

        // The fetch returns the EXACT cached URLs from the previous generation.
        val fetched = existing.map { it.copy(id = 0) }
        val weights = mapOf(
            "YOUTUBE" to 0.0,
            "REDDIT" to 0.0,
            "X" to 0.0,
            "INSTAGRAM" to 1.0,
            "TIKTOK" to 0.0,
        )
        val fill = DiscoveryFillPolicy.fill(
            weights = weights,
            currentCounts = emptyMap(),
            totalTarget = 20,
            existingUrls = existingUrls,
            maxRounds = 1,
            nowMs = { 100L },
            fetch = { source, quota, _ ->
                FetchResult(source = source, items = fetched.take(quota), requested = quota)
            },
        )
        assertEquals(20, fill.itemsBySource["INSTAGRAM"]?.size)
        assertEquals(20, fill.items.size)
        assertEquals(emptyMap<String, Int>(), fill.deficits.filterValues { it > 0 })
    }

    @Test
    fun `rendered unplayed rows are retained when a refeed source delivers nothing`() {
        val existing = (1..20).map { row(it) }
        val existingUrls = DiscoveryRefeedPolicy.existingUrlsFor(
            rows = existing,
            refeed = true,
            activeSources = setOf("INSTAGRAM"),
        )
        assertTrue(existingUrls.isEmpty())
        val retained = DiscoveryRefeedPolicy.retainedForNonDelivering(
            existingRows = existing,
            source = "INSTAGRAM",
            target = 20,
        )
        assertEquals(20, retained.size)
        assertEquals(existing.map { it.pageUrl }, retained.map { it.pageUrl })
        // Played/rejected rows are never resurrected.
        val mixed = existing.map { if (it.id == 1L) it.copy(played = true) else it }
        assertEquals(19, DiscoveryRefeedPolicy.retainedForNonDelivering(mixed, "INSTAGRAM", 20).size)
    }

    @Test
    fun `played and rejected URLs still block insertion during refeed`() {
        val rows = listOf(
            row(1).copy(played = true),
            row(2).copy(rejected = true),
            row(3),
        )
        val urls = DiscoveryRefeedPolicy.existingUrlsFor(
            rows = rows,
            refeed = true,
            activeSources = setOf("INSTAGRAM"),
        )
        assertEquals(setOf(rows[0].pageUrl, rows[1].pageUrl), urls)
    }
}
