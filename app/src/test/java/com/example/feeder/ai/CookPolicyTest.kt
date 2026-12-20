package com.example.feeder.ai

import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.StoredEatEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CookPolicyTest {

    private fun event(
        index: Int,
        title: String = "Title $index",
        timestamp: Long = index.toLong(),
    ) = StoredEatEvent(
        videoId = "$index",
        platform = "YOUTUBE",
        pageUrl = "https://example.com/$index",
        title = title,
        creator = "Creator $index",
        timestamp = timestamp,
        foodEmoji = "🍕",
    )

    @Test
    fun evidenceLineCarriesMetadataAndDropsUrls() {
        val line = CookPolicy.evidenceLine(
            event(1, "Minecraft build https://youtube.com/watch?v=x"),
            EatEvidence(
                durationSec = 754,
                language = "en",
                tags = listOf("minecraft", "building", ""),
                categories = listOf("Gaming"),
                description = "A long build video https://t.co/x",
            ),
        )
        assertTrue(line.contains("Minecraft build"))
        assertTrue(line.contains("Creator 1"))
        assertTrue(line.contains("12m"))
        assertTrue(line.contains("tags=minecraft,building"))
        assertTrue(line.contains("categories=Gaming"))
        assertTrue(!line.contains("http"))
        assertTrue(!line.contains("youtube.com"))
    }

    @Test
    fun evidenceLineIsBoundedAndHandlesMissingData() {
        val line = CookPolicy.evidenceLine(
            event(1, "x".repeat(500)),
            EatEvidence(description = "d".repeat(500)),
        )
        assertTrue(line.length <= 220)
        val bare = CookPolicy.evidenceLine(event(2, "  "), null)
        assertTrue(bare.contains("(untitled)"))
        assertTrue(bare.contains("[YOUTUBE]"))
    }

    @Test
    fun batchesAreChronologicalCappedAndComplete() {
        val events = (1..95).map { event(it) }.shuffled()
        val batches = CookPolicy.batches(events, contextTokens = 8192, batchEats = 40)
        assertEquals(3, batches.size)
        assertEquals(95, batches.sumOf { it.eats.size })
        val flattened = batches.flatMap { it.eats }
        assertEquals(flattened.sortedBy { it.timestamp }, flattened)
        assertTrue(batches.all { it.eats.size <= 40 })
    }

    @Test
    fun batchesRespectTheContextBudget() {
        val events = (1..50).map {
            event(it, title = "t".repeat(150))
        }
        val small = CookPolicy.batches(events, contextTokens = 4096, batchEats = 100)
        val large = CookPolicy.batches(events, contextTokens = 8192, batchEats = 100)
        assertTrue(small.size > large.size)
        assertTrue(small.all { it.chars <= CookPolicy.batchCharBudget(4096) || it.eats.size == 1 })
    }

    @Test
    fun anOversizedEatIsBatchedAloneNeverDropped() {
        val events = listOf(event(1, "x".repeat(219)), event(2, "y".repeat(219)))
        val batches = CookPolicy.batches(events, contextTokens = 512, batchEats = 100)
        assertEquals(2, batches.size)
        assertEquals(2, batches.sumOf { it.eats.size })
    }

    @Test
    fun emptyLogHasNoBatches() {
        assertTrue(CookPolicy.batches(emptyList(), 8192).isEmpty())
    }

    @Test
    fun progressComputesEtaAndBounds() {
        val first = CookPolicy.progress("stage", step = 0, totalSteps = 4, 1000, 5000)
        assertEquals(-1, first.etaMs)
        assertEquals(0, first.percent)
        val half = CookPolicy.progress("stage", step = 2, totalSteps = 4, 1000, 5000)
        assertEquals(4000, half.elapsedMs)
        assertEquals(4000, half.etaMs)
        assertEquals(50, half.percent)
        val over = CookPolicy.progress("stage", step = 9, totalSteps = 4, 1000, 5000)
        assertEquals(4, over.step)
        assertEquals(100, over.percent)
        val none = CookPolicy.progress("stage", step = 0, totalSteps = 0, 1000, 5000)
        assertEquals(0, none.percent)
        val clockSkew = CookPolicy.progress("stage", step = 1, totalSteps = 2, 5000, 1000)
        assertEquals(0, clockSkew.elapsedMs)
    }

    @Test
    fun labelsAreHumanReadable() {
        assertEquals("estimating…", CookPolicy.formatEta(-1))
        assertEquals("almost done", CookPolicy.formatEta(5_000))
        assertEquals("20 s left", CookPolicy.formatEta(20_000))
        assertEquals("2 min left", CookPolicy.formatEta(120_000))
        assertEquals("45s", CookPolicy.durationLabel(45))
        assertEquals("2m", CookPolicy.durationLabel(125))
        assertEquals("1h 1m", CookPolicy.durationLabel(3_700))
        assertEquals("?", CookPolicy.durationLabel(0))
    }

    @Test
    fun cleanRemovesControlCharactersAndUrls() {
        val text = CookPolicy.clean("a\u0000b\u0007 https://x.com/y  c\nd", 100)
        assertEquals("ab c d", text)
        assertTrue(CookPolicy.clean("x".repeat(100), 10).length <= 10)
        assertEquals("", CookPolicy.clean("anything", 0))
    }

    @Test
    fun tokenBudgetAndViewBudgetStayPositive() {
        assertTrue(CookPolicy.tokenBudget(4096) > 0)
        assertTrue(CookPolicy.tokenBudget(1) > 0)
        assertTrue(CookPolicy.viewCharBudget(4096, 10_000) >= 2_000)
        assertTrue(CookPolicy.batchCharBudget(8192) > CookPolicy.batchCharBudget(4096))
    }

    @Test
    fun rawEatDigestUsesEvidenceLinesForOneEatAndFallback() {
        val one = event(1, "Minecraft castle", timestamp = 10)
        val text = CookPolicy.rawEatDigest(
            listOf(one),
            evidenceFor = { EatEvidence(tags = listOf("minecraft"), language = "en") },
        )
        assertTrue(text.startsWith("Raw eaten videos (1)"))
        assertTrue(text.contains("\"Minecraft castle\""))
        assertTrue(text.contains("tags=minecraft"))
        assertTrue(text.contains("lang") || text.contains("en"))
        assertEquals("", CookPolicy.rawEatDigest(emptyList()))
    }

    @Test
    fun rawEatDigestIsBounded() {
        val events = (1..100).map { event(it, "Title $it " + "x".repeat(200)) }
        val text = CookPolicy.rawEatDigest(events, maxChars = 500)
        assertTrue(text.length <= 500)
    }

    @Test
    fun stagesReportRealStepCounts() {
        val stage = CookPolicy.stageProgress(CookPolicy.Stage.POLISH, 1000, 5000)
        assertEquals(CookPolicy.TOTAL_STAGES, stage.totalSteps)
        assertEquals(2, stage.step)
        assertEquals(50, stage.percent)
        assertEquals(3, CookPolicy.stageProgress(CookPolicy.Stage.APPLY, 1000, 5000).step)
        assertTrue(CookPolicy.OVERALL_TIMEOUT_MS > CookPolicy.CALL_TIMEOUT_MS)
    }
}
