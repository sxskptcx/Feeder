package com.example.feeder.ai

import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.StoredEatEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeuristicProfileEngineTest {

    private val engine = HeuristicProfileEngine()

    private fun event(
        title: String = "Rain World speedrun part 12",
        creator: String = "Some Creator",
        platform: String = "YOUTUBE",
        timestamp: Long = 1_000,
    ) = StoredEatEvent(
        videoId = "v",
        platform = platform,
        pageUrl = "https://example.com/v",
        title = title,
        creator = creator,
        timestamp = timestamp,
        foodEmoji = "🍕",
    )

    @Test
    fun `extracts subject form creator and context`() {
        val evidence = EatEvidence(
            tags = listOf("platformer"),
            durationSec = 1_200,
            language = "en",
        )
        val observed = engine.observe(event(), evidence)

        val labels = observed.observations.map { it.label }
        assertTrue(labels.contains("rain world speedrun"))
        assertTrue(labels.contains("Let's play"))
        assertTrue(labels.contains("Some Creator"))
        assertTrue(labels.contains("platformer"))
        assertEquals(
            FacetKind.SUBJECT,
            observed.observations.first { it.label == "rain world speedrun" }.kind,
        )
        assertEquals("lets_play", observed.format)
        assertEquals(1_200, observed.durationSec)
        assertEquals("en", observed.language)
        assertEquals("YOUTUBE", observed.platform)
        assertEquals(EatEnrichmentPolicy.eventKey(event()), observed.exemplar)
        assertEquals(
            observed.observations.size,
            observed.observations
                .map { it.kind to UserImagePolicy.canonicalLabel(it.label) }
                .distinct()
                .size,
        )
    }

    @Test
    fun `classifies forms by intent priority`() {
        assertEquals("tutorial", engine.classifyForm("How to mod Rain World")?.key)
        assertEquals("documentary", engine.classifyForm("Rain World documentary")?.key)
        assertEquals("review", engine.classifyForm("iPhone review")?.key)
        assertEquals("rant", engine.classifyForm("Why this is bad - rant")?.key)
        assertEquals("lets_play", engine.classifyForm("Minecraft let's play")?.key)
        assertNull(engine.classifyForm("random clip"))
    }

    @Test
    fun `legacy eat without evidence still learns from title`() {
        val observed = engine.observe(event(title = "Rain World part 12"), null)
        assertTrue(observed.observations.any { it.kind == FacetKind.SUBJECT })
        assertEquals(0, observed.durationSec)
        assertEquals("", observed.language)
        assertEquals("", observed.format)
    }

    @Test
    fun `creator is not duplicated when it is already a phrase`() {
        val observed = engine.observe(
            event(title = "PewDiePie documentary", creator = "PewDiePie"),
            null,
        )
        assertEquals(
            0,
            observed.observations.count { it.kind == FacetKind.CREATOR },
        )
    }

    @Test
    fun `evidence tags become distinct modifier observations`() {
        val observed = engine.observe(
            event(),
            EatEvidence(tags = listOf("platformer", "indie", "platformer")),
        )
        assertEquals(
            listOf("platformer", "indie"),
            observed.observations
                .filter { it.kind == FacetKind.MODIFIER }
                .map { it.label },
        )
    }

    @Test
    fun `empty and hostile text is bounded and never throws`() {
        val emptyEvent = event(title = "", creator = "")
        val empty = engine.observe(emptyEvent, null)
        assertTrue(empty.observations.isEmpty())

        val hostile = engine.observe(
            event(title = "x".repeat(10_000), creator = "c".repeat(500)),
            EatEvidence(tags = (0 until 100).map { "tag$it" }),
        )
        assertTrue(hostile.observations.size <= 12)
        assertTrue(hostile.observations.all { it.label.length <= UserImagePolicy.MAX_LABEL_CHARS })
        assertTrue(hostile.observations.all { it.label.isNotBlank() })
    }
}
