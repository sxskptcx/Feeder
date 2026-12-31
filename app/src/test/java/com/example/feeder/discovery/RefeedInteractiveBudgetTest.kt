package com.example.feeder.discovery

import com.example.feeder.feed.ResolvePriority
import com.example.feeder.feed.ResolverLanePolicy
import com.example.feeder.storage.FeedItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Bug 3 regression tests: interactive Refeed wall-time bounding (short
 * per-source deadlines, single bounded pass, capped YouTube retries, and fast
 * first-batch delivery while a dead source is cut at its budget).
 */
class RefeedInteractiveBudgetTest {

    private fun item(source: String, index: Int) = FeedItem(
        id = 0L,
        pageUrl = "https://example.com/${source.lowercase()}/$index",
        source = source,
        title = "$source video $index",
        creator = "creator",
        durationSec = 30,
    )

    @Test
    fun `interactive refeed budgets are strictly shorter than background deadlines`() {
        assertTrue(FetchBudgetPolicy.REFEED_HARD_DEADLINE_MS <= 10_000L)
        assertTrue(
            FetchBudgetPolicy.REFEED_HARD_DEADLINE_MS < FetchBudgetPolicy.HARD_DEADLINE_MS,
        )
        for (source in SourceWeightPolicy.SOURCES) {
            val refeed = FetchBudgetPolicy.refeedSourceDeadlineMs(source)
            val background = FetchBudgetPolicy.sourceDeadlineMs(source)
            assertTrue("$source refeed=$refeed background=$background", refeed < background)
            assertTrue(
                "$source refeed=$refeed cap=${FetchBudgetPolicy.REFEED_HARD_DEADLINE_MS}",
                refeed <= FetchBudgetPolicy.REFEED_HARD_DEADLINE_MS,
            )
            assertEquals("single bounded pass", 1, FetchBudgetPolicy.refeedMaxRounds(source))
        }
        // TikTok's 15 s x 2 Refeed rounds are gone.
        assertEquals(15_000L, FetchBudgetPolicy.sourceDeadlineMs("TIKTOK"))
        assertEquals(8_000L, FetchBudgetPolicy.refeedSourceDeadlineMs("TIKTOK"))
    }

    @Test
    fun `interactive youtube resolution caps inner tube retries so swap never stalls`() {
        for (priority in listOf(
            ResolvePriority.VISIBLE,
            ResolvePriority.NEXT,
            ResolvePriority.AHEAD,
            ResolvePriority.BEHIND,
        )) {
            assertTrue(
                "$priority attempts",
                ResolverLanePolicy.maxPlayerUrlAttempts(priority) <= 3,
            )
        }
        assertEquals(
            ResolverLanePolicy.BACKGROUND_PLAYER_URL_ATTEMPTS,
            ResolverLanePolicy.maxPlayerUrlAttempts(ResolvePriority.BACKGROUND),
        )
        assertEquals(10, ResolverLanePolicy.BACKGROUND_PLAYER_URL_ATTEMPTS)
    }

    @Test
    fun `interactive refeed surfaces fast sources while a dead source is cut at its budget`() = runBlocking {
        val fastDeliveredAt = HashMap<String, Long>()
        val started = System.currentTimeMillis()
        val result = DiscoveryFillPolicy.fill(
            weights = SourceWeightPolicy.BALANCED,
            currentCounts = emptyMap(),
            totalTarget = 100,
            overallDeadlineMs = 600L,
            deadlineForSource = { source ->
                if (source == "YOUTUBE") 250L else 80L
            },
            maxRounds = 3,
            maxRoundsBySource = SourceWeightPolicy.SOURCES.associateWith { 1 },
            nowMs = { System.currentTimeMillis() },
            onSourceResult = { r ->
                fastDeliveredAt[r.source.uppercase()] = System.currentTimeMillis() - started
            },
            fetch = { source, quota, _ ->
                if (source == "YOUTUBE") {
                    // Dead/slow source hangs far past the interactive budget.
                    delay(5_000L)
                    FetchResult(source = source, requested = quota)
                } else {
                    delay(5L)
                    FetchResult(
                        source = source,
                        items = (1..quota).map { item(source, it) },
                        requested = quota,
                    )
                }
            },
        )
        val elapsed = System.currentTimeMillis() - started
        assertTrue("refeed fill wall=$elapsed ms must be bounded", elapsed < 1_500L)
        // Fast sources arrived quickly without waiting for dead YouTube.
        for (source in listOf("REDDIT", "X", "TIKTOK", "INSTAGRAM")) {
            val at = fastDeliveredAt[source]
            assertTrue("$source delivered first", at != null && at < 200L)
        }
        assertTrue(fastDeliveredAt.getValue("YOUTUBE") >= 230L)
        assertTrue("dead YouTube cut short", elapsed < 1_000L)
        // Single pass per source: no round 2 retry loops during Refeed.
        assertTrue(result.sourceResults.values.all { it.size <= 1 })
        assertTrue(result.itemsBySource["YOUTUBE"].orEmpty().isEmpty())
        assertTrue(result.itemsBySource.getValue("REDDIT").isNotEmpty())
    }
}
