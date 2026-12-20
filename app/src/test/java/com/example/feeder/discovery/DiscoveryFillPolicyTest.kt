package com.example.feeder.discovery

import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class DiscoveryFillPolicyTest {

    private fun item(source: String, index: Int) = FeedItem(
        id = 0L,
        pageUrl = "https://example.com/${source.lowercase()}/$index",
        source = source,
        title = "$source video $index",
        creator = "creator",
        durationSec = 30,
    )

    private val equal = SourceWeightPolicy.EQUAL

    @Test
    fun fillsExactQuotasAcrossAllSourcesAndDedupes() = runBlocking {
        val seenCalls = ArrayList<String>()
        val result = DiscoveryFillPolicy.fill(
            weights = equal,
            currentCounts = emptyMap(),
            existingUrls = setOf("https://example.com/youtube/0"),
            nowMs = { 1_000L },
            fetch = { source, quota, _ ->
                synchronized(seenCalls) { seenCalls += "$source:$quota" }
                val items = buildList {
                    // Duplicate one item within the batch and one existing URL.
                    add(item(source, 0))
                    add(item(source, 0))
                    for (i in 1..(quota + 2)) add(item(source, i))
                }
                FetchResult(source = source, items = items, requested = quota, attempted = items.size)
            },
        )
        assertTrue(result.complete)
        assertTrue(result.committed)
        assertEquals(100, result.items.size)
        assertEquals(100, result.targets.values.sum())
        for (source in SourceWeightPolicy.SOURCES) {
            assertEquals(20, result.targets[source])
            assertEquals("$source accepted", 20, result.itemsBySource[source]?.size ?: 0)
            // Never over quota.
            assertTrue(result.itemsBySource[source]!!.size <= 20)
            // Dedupe counted for the duplicated rows / existing URL.
            val deduped = result.sourceResults.getValue(source).sumOf { it.deduped }
            assertTrue("$source deduped=$deduped", deduped >= 1)
        }
        assertEquals(emptyMap<String, Int>(), result.deficits.filterValues { it > 0 })
        assertEquals(1, result.rounds)
        assertEquals(1, seenCalls.count { it.startsWith("YOUTUBE:20") }) // round 1 overfill trimmed
    }

    @Test
    fun retriesOnlyTheDeficitAfterPartialSourceFailure() = runBlocking {
        val calls = LinkedHashMap<String, MutableList<Int>>()
        val round2 = AtomicInteger(0)
        val result = DiscoveryFillPolicy.fill(
            weights = equal,
            currentCounts = emptyMap(),
            overallDeadlineMs = 5_000L,
            perSourceDeadlineMs = 1_000L,
            maxRounds = 2,
            nowMs = { 1_000L },
            fetch = { source, quota, round ->
                synchronized(calls) {
                    calls.getOrPut(source) { ArrayList() } += quota
                }
                when {
                    // Instagram fails every round; it must not corrupt others.
                    source == "INSTAGRAM" -> FetchResult(
                        source = source,
                        requested = quota,
                        error = "HTTP 503",
                    )
                    source == "TIKTOK" && round == 1 -> {
                        val roundNumber = round2.incrementAndGet()
                        FetchResult(source = source, items = emptyList(), requested = quota, error = "empty")
                    }
                    source == "TIKTOK" -> {
                        // Second round fills only the 20 missing slots.
                        FetchResult(
                            source = source,
                            items = (100..119).map { item(source, it) },
                            requested = quota,
                        )
                    }
                    else -> FetchResult(
                        source = source,
                        items = (1..quota).map { item(source, it + round * 1000) },
                        requested = quota,
                    )
                }
            },
        )
        // All 5 launched concurrently in round 1 with their exact deficits.
        for (source in SourceWeightPolicy.SOURCES) {
            assertEquals(20, calls.getValue(source).first())
        }
        // Only the two short sources retried.
        assertEquals(2, calls.getValue("INSTAGRAM").size)
        assertEquals(2, calls.getValue("TIKTOK").size)
        assertEquals(listOf(20, 20), calls.getValue("TIKTOK"))
        assertEquals(listOf(20, 20), calls.getValue("INSTAGRAM"))
        assertEquals(listOf(20), calls.getValue("YOUTUBE"))
        assertEquals(80, result.items.size)
        assertEquals(0, result.deficits.getValue("YOUTUBE"))
        assertEquals(20, result.deficits.getValue("INSTAGRAM"))
        assertEquals(0, result.deficits.getValue("TIKTOK"))
        // 80 staged across 4 responding sources at 20 each is a balanced partial.
        assertFalse(result.complete)
        assertTrue(result.balancedPartial)
        assertTrue(result.committed)
        assertEquals(20, result.itemsBySource.getValue("YOUTUBE").size)
    }

    @Test
    fun slowSourceIsCancelledAtItsDeadlineAndNeverBlocksOthers() = runBlocking {
        val start = System.currentTimeMillis()
        val result = DiscoveryFillPolicy.fill(
            weights = equal,
            currentCounts = emptyMap(),
            overallDeadlineMs = 2_000L,
            perSourceDeadlineMs = 250L,
            maxRounds = 1,
            nowMs = { System.currentTimeMillis() },
            fetch = { source, quota, _ ->
                if (source == "INSTAGRAM") {
                    delay(10_000L)
                    FetchResult(source = source, items = (1..quota).map { item(source, it) })
                } else {
                    FetchResult(
                        source = source,
                        items = (1..quota).map { item(source, it) },
                        requested = quota,
                    )
                }
            },
        )
        val elapsed = System.currentTimeMillis() - start
        assertTrue("elapsed=$elapsed", elapsed < 1_500L)
        // Instagram timed out; the other four still delivered.
        assertEquals(80, result.items.size)
        assertEquals(20, result.deficits.getValue("INSTAGRAM"))
        assertEquals(20, result.itemsBySource.getValue("REDDIT").size)
        val instagramResult = result.sourceResults.getValue("INSTAGRAM").single()
        assertEquals("source deadline exceeded", instagramResult.error)
        assertTrue(result.balancedPartial)
    }

    @Test
    fun tinySingleSourcePartialIsNotCommitted() = runBlocking {
        val result = DiscoveryFillPolicy.fill(
            weights = equal,
            currentCounts = emptyMap(),
            overallDeadlineMs = 5_000L,
            maxRounds = 1,
            nowMs = { 1_000L },
            fetch = { source, quota, _ ->
                if (source == "YOUTUBE") {
                    FetchResult(
                        source = source,
                        items = (1..11).map { item(source, it) },
                        requested = quota,
                    )
                } else {
                    FetchResult(source = source, requested = quota, error = "deadline")
                }
            },
        )
        assertEquals(11, result.items.size)
        assertFalse(result.complete)
        assertFalse(result.balancedPartial)
        assertFalse(result.committed)
    }

    @Test
    fun alreadyFullPoolRunsNoFetches() = runBlocking {
        val calls = AtomicInteger(0)
        val result = DiscoveryFillPolicy.fill(
            weights = equal,
            currentCounts = SourceWeightPolicy.SOURCES.associateWith { 20 },
            nowMs = { 0L },
            fetch = { source, quota, _ ->
                calls.incrementAndGet()
                FetchResult(source = source)
            },
        )
        assertEquals(0, calls.get())
        assertTrue(result.complete)
        assertTrue(result.items.isEmpty())
        assertEquals(0, result.rounds)
    }

    @Test
    fun weightedStrictModeFillsOnlyThePinnedSource() = runBlocking {
        val strict = SourceWeightPolicy.SOURCES.associateWith {
            if (it == "REDDIT") 1.0 else 0.0
        }
        val calls = ArrayList<String>()
        val result = DiscoveryFillPolicy.fill(
            weights = strict,
            currentCounts = emptyMap(),
            nowMs = { 0L },
            fetch = { source, quota, _ ->
                synchronized(calls) { calls += source }
                FetchResult(
                    source = source,
                    items = (1..quota).map { item(source, it) },
                    requested = quota,
                )
            },
        )
        assertEquals(listOf("REDDIT"), calls)
        assertEquals(listOf("REDDIT"), result.itemsBySource.keys.toList())
        assertEquals(100, result.items.size)
        assertTrue(result.complete)
    }

    @Test
    fun refeedCommitsCompleteOrEmptyPoolBalancedPartialOnly() {
        // Existing visible pool: an incomplete refeed must not replace it.
        assertFalse(
            RefeedCommitPolicy.shouldCommit(
                refeed = true,
                oldUnplayed = 40,
                fillComplete = false,
                balancedPartial = true,
            ),
        )
        assertTrue(
            RefeedCommitPolicy.shouldCommit(
                refeed = true,
                oldUnplayed = 40,
                fillComplete = true,
                balancedPartial = false,
            ),
        )
        // Empty pool (e.g. right after Reset): commit a balanced partial so the
        // feed becomes usable and background retries top up the rest.
        assertTrue(
            RefeedCommitPolicy.shouldCommit(
                refeed = true,
                oldUnplayed = 0,
                fillComplete = false,
                balancedPartial = true,
            ),
        )
        assertFalse(
            RefeedCommitPolicy.shouldCommit(
                refeed = true,
                oldUnplayed = 0,
                fillComplete = false,
                balancedPartial = false,
            ),
        )
        // Normal fills commit complete or balanced partial regardless of pool size.
        assertTrue(RefeedCommitPolicy.shouldCommit(false, 0, false, true))
        assertTrue(RefeedCommitPolicy.shouldCommit(false, 50, true, false))
        assertFalse(RefeedCommitPolicy.shouldCommit(false, 50, false, false))
    }
}
