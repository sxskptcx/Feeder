package com.example.feeder.storage

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EvidenceMetadata65Test {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun `old eat_events json without chapters or transcript loads with empty defaults`() {
        val old = """
            {"videoId":"v","platform":"YOUTUBE","pageUrl":"https://youtu.be/x",
             "title":"Old eat","creator":"c","timestamp":1,"foodEmoji":"🍕",
             "evidence":{"version":1,"description":"desc","tags":["minecraft"],
             "categories":["Gaming"],"durationSec":30,"language":"en",
             "viewCount":10,"likeCount":2,"creatorSubscribers":100,
             "platformId":"x","platformContext":"","platformExtras":{},"enrichedAt":1,
             "enrichmentSource":"resolver-metadata"}}
        """.trimIndent()
        val event = json.decodeFromString<StoredEatEvent>(old)
        assertEquals(listOf("minecraft"), event.evidence?.tags)
        assertTrue(event.evidence!!.chapters.isEmpty())
        assertEquals("", event.evidence!!.transcriptSnippet)
    }

    @Test
    fun `new optional metadata round-trips and is bounded`() {
        val event = StoredEatEvent(
            videoId = "v",
            platform = "YOUTUBE",
            pageUrl = "https://www.youtube.com/watch?v=aqz-KE-bpKQ",
            title = "Rust",
            creator = "Fireship",
            timestamp = 1,
            foodEmoji = "🍕",
            evidence = EvidencePolicy.from(
                item = FeedItem(
                    id = 1,
                    pageUrl = "https://www.youtube.com/watch?v=aqz-KE-bpKQ",
                    source = "YOUTUBE",
                    title = "Rust",
                    creator = "Fireship",
                    durationSec = 100,
                ),
                nowMs = 2,
                chapters = (0 until 20).map { "Chapter $it " + "x".repeat(120) },
                transcriptSnippet = "  Rust ownership   and lifetimes\r\n" + "y".repeat(2_000),
                creatorSubscribers = 3_100_000,
            ),
        )
        val decoded = json.decodeFromString<StoredEatEvent>(json.encodeToString(event))
        assertEquals(event, decoded)
        val evidence = decoded.evidence!!
        assertEquals(EvidencePolicy.MAX_CHAPTERS, evidence.chapters.size)
        assertTrue(evidence.chapters.all { it.length <= EvidencePolicy.MAX_CHAPTER_CHARS })
        assertTrue(evidence.transcriptSnippet.length <= EvidencePolicy.MAX_TRANSCRIPT_CHARS)
        assertTrue(EvidencePolicy.totalChars(evidence) <= EvidencePolicy.MAX_TOTAL_CHARS)
        assertEquals(3_100_000L, evidence.creatorSubscribers)
        assertEquals(EvidencePolicy.SOURCE_RESOLVER_METADATA, evidence.enrichmentSource)
    }

    @Test
    fun `merge combines chapters and keeps longer transcript`() {
        val base = EatEvidence(
            chapters = listOf("Intro", "Setup"),
            transcriptSnippet = "short",
            description = "base",
        )
        val overlay = EatEvidence(
            chapters = listOf("setup", "Boss"),
            transcriptSnippet = "a much longer transcript snippet",
            description = "overlay",
        )
        val merged = EvidencePolicy.merge(base, overlay)
        assertEquals(listOf("Intro", "Setup", "Boss"), merged.chapters)
        assertEquals("a much longer transcript snippet", merged.transcriptSnippet)
        assertTrue(EvidencePolicy.totalChars(merged) <= EvidencePolicy.MAX_TOTAL_CHARS)
    }
}
