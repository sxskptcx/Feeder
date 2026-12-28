package com.example.feeder.evidence

import com.example.feeder.storage.EatEvidence
import com.example.feeder.storage.EvidencePolicy
import com.example.feeder.storage.StoredEatEvent
import com.example.feeder.storage.StorageFiles
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EatEnrichmentPolicyTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun eatEvent(
        timestamp: Long = 1L,
        pageUrl: String = "https://example.com/video",
    ) = StoredEatEvent(
        videoId = "v",
        platform = "YOUTUBE",
        pageUrl = pageUrl,
        title = "Rain World",
        creator = "Someone",
        timestamp = timestamp,
        foodEmoji = "🍕",
    )

    private fun entry(
        key: String,
        updatedAt: Long = 0,
        description: String = "",
    ) = StoredEnrichmentEntry(
        key = key,
        evidence = EatEvidence(description = description),
        updatedAt = updatedAt,
    )

    @Test
    fun `event key is readable stable and identity based`() {
        val event = eatEvent(timestamp = 123L, pageUrl = "https://example.com/v")
        assertEquals("123|https://example.com/v", EatEnrichmentPolicy.eventKey(event))
        // Title/creator changes must not move the evidence to another event.
        assertEquals(
            EatEnrichmentPolicy.eventKey(event),
            EatEnrichmentPolicy.eventKey(event.copy(title = "changed", creator = "other")),
        )
        assertNotEquals(
            EatEnrichmentPolicy.eventKey(event),
            EatEnrichmentPolicy.eventKey(event.copy(timestamp = 124L)),
        )
        assertNotEquals(
            EatEnrichmentPolicy.eventKey(event),
            EatEnrichmentPolicy.eventKey(event.copy(pageUrl = "https://example.com/w")),
        )
    }

    @Test
    fun `absurd urls become bounded deterministic hashed keys`() {
        val event = eatEvent(
            timestamp = 9L,
            pageUrl = "https://example.com/" + "a".repeat(600),
        )
        val key = EatEnrichmentPolicy.eventKey(event)
        assertEquals("9|".length + 32, key.length)
        assertTrue(Regex("^9\\|[0-9a-f]{32}$").matches(key))
        assertEquals(key, EatEnrichmentPolicy.eventKey(event.copy(title = "changed")))
    }

    @Test
    fun `sanitize rejects blank keys and bounds evidence`() {
        assertNull(EatEnrichmentPolicy.sanitize(StoredEnrichmentEntry(key = "  \u0000 ")))
        val clean = EatEnrichmentPolicy.sanitize(
            StoredEnrichmentEntry(
                key = "  k  ",
                evidence = EatEvidence(
                    description = "x".repeat(5_000),
                    tags = (0 until 100).map { "tag$it" },
                ),
                updatedAt = -5,
            ),
        )
        assertEquals("k", clean?.key)
        assertEquals(EvidencePolicy.MAX_DESCRIPTION_CHARS, clean?.evidence?.description?.length)
        assertEquals(EvidencePolicy.MAX_TAGS, clean?.evidence?.tags?.size)
        assertEquals(0L, clean?.updatedAt)
    }

    @Test
    fun `merge keeps the newest entry per key and sorts by key`() {
        val merged = EatEnrichmentPolicy.merge(
            listOf(
                entry("b", updatedAt = 1, description = "old"),
                entry("a", updatedAt = 3, description = "a"),
                entry("b", updatedAt = 5, description = "new"),
            ),
        )
        assertEquals(listOf("a", "b"), merged.map { it.key })
        assertEquals("new", merged.first { it.key == "b" }.evidence.description)
    }

    @Test
    fun `merge keeps the last entry on an updatedAt tie`() {
        val merged = EatEnrichmentPolicy.merge(
            listOf(
                entry("a", updatedAt = 2, description = "first"),
                entry("a", updatedAt = 2, description = "second"),
            ),
        )
        assertEquals("second", merged.single().evidence.description)
    }

    @Test
    fun `upsert replaces by key and keeps the document merged`() {
        val entries = listOf(entry("a", 1), entry("b", 2))
        val updated = EatEnrichmentPolicy.upsert(entries, entry("a", 5, "new"))
        assertEquals(listOf("a", "b"), updated.map { it.key })
        assertEquals("new", updated.first { it.key == "a" }.evidence.description)
        assertEquals(5L, updated.first { it.key == "a" }.updatedAt)
    }

    @Test
    fun `prune drops dead keys and bounds the newest entries`() {
        val entries = listOf(entry("a", 1), entry("b", 2), entry("c", 3))
        assertEquals(
            listOf("a", "c"),
            EatEnrichmentPolicy.prune(entries, setOf("a", "c")).map { it.key },
        )
        assertEquals(
            listOf("c"),
            EatEnrichmentPolicy.prune(entries, setOf("a", "b", "c"), maxEntries = 1).map { it.key },
        )
        assertEquals(
            emptyList<String>(),
            EatEnrichmentPolicy.prune(entries, setOf("a"), maxEntries = 0),
        )
    }

    @Test
    fun `prune with unknown live keys never wipes the sidecar`() {
        val entries = listOf(entry("a", 1), entry("b", 2))
        assertEquals(
            listOf("a", "b"),
            EatEnrichmentPolicy.prune(entries, emptySet()).map { it.key },
        )
    }

    @Test
    fun `overlay merges embedded and sidecar evidence`() {
        val event = eatEvent(timestamp = 7L, pageUrl = "https://example.com/v")
            .copy(evidence = EatEvidence(tags = listOf("base"), viewCount = 5))
        val extra = StoredEnrichmentEntry(
            key = EatEnrichmentPolicy.eventKey(event),
            evidence = EatEvidence(tags = listOf("extra"), language = "en", viewCount = 9),
            updatedAt = 2,
        )
        val merged = EatEnrichmentPolicy.overlay(event, mapOf(extra.key to extra))
        assertEquals(listOf("base", "extra"), merged?.tags)
        assertEquals("en", merged?.language)
        assertEquals(9L, merged?.viewCount)

        assertEquals(event.evidence, EatEnrichmentPolicy.overlay(event, emptyMap()))
        assertEquals(
            EvidencePolicy.sanitize(extra.evidence),
            EatEnrichmentPolicy.overlay(event.copy(evidence = null), mapOf(extra.key to extra)),
        )
        assertNull(
            EatEnrichmentPolicy.overlay(event.copy(evidence = null), emptyMap()),
        )
    }

    @Test
    fun `backfill selection skips enriched events and rotates`() {
        val a = eatEvent(timestamp = 1L).copy(pageUrl = "https://e/a")
        val b = eatEvent(timestamp = 2L).copy(pageUrl = "https://e/b")
        val c = eatEvent(timestamp = 3L).copy(pageUrl = "https://e/c")
        val withEvidence = eatEvent(timestamp = 4L).copy(
            pageUrl = "https://e/d",
            evidence = EatEvidence(platformId = "already", tags = listOf("resolver")),
        )
        val events = listOf(a, b, c, withEvidence)
        val enrichedKeys = setOf(EatEnrichmentPolicy.eventKey(b))

        val first = EatEnrichmentPolicy.selectBackfill(
            events, enrichedKeys, cursor = 0, maxPerRun = 2,
        )
        assertEquals(listOf(1L, 3L), first.events.map { it.timestamp })
        assertEquals(2, first.pending)
        assertEquals(0, first.nextCursor)

        val second = EatEnrichmentPolicy.selectBackfill(
            events, enrichedKeys, cursor = 1, maxPerRun = 1,
        )
        assertEquals(listOf(3L), second.events.map { it.timestamp })
        assertEquals(0, second.nextCursor)

        val wrapped = EatEnrichmentPolicy.selectBackfill(
            events, enrichedKeys, cursor = 99, maxPerRun = 1,
        )
        assertEquals(listOf(3L), wrapped.events.map { it.timestamp })
    }

    @Test
    fun `thin embedded evidence is eligible exactly once`() {
        val thin = eatEvent(timestamp = 1L).copy(
            pageUrl = "https://e/a",
            evidence = EatEvidence(platformId = "id"),
        )
        assertEquals(
            listOf(thin),
            EatEnrichmentPolicy.selectBackfill(
                listOf(thin), emptySet(), cursor = 0, maxPerRun = 3,
            ).events,
        )
        assertTrue(
            EatEnrichmentPolicy.selectBackfill(
                listOf(thin),
                setOf(EatEnrichmentPolicy.eventKey(thin)),
                cursor = 0,
                maxPerRun = 3,
            ).events.isEmpty(),
        )
    }

    @Test
    fun `resolver metadata detection accepts any resolver field`() {
        assertTrue(EatEnrichmentPolicy.hasResolverMetadata(EatEvidence(tags = listOf("a"))))
        assertTrue(EatEnrichmentPolicy.hasResolverMetadata(EatEvidence(categories = listOf("a"))))
        assertTrue(EatEnrichmentPolicy.hasResolverMetadata(EatEvidence(language = "en")))
        assertTrue(EatEnrichmentPolicy.hasResolverMetadata(EatEvidence(creatorSubscribers = 1)))
        assertTrue(
            EatEnrichmentPolicy.hasResolverMetadata(
                EatEvidence(enrichmentSource = EvidencePolicy.SOURCE_RESOLVER_METADATA),
            ),
        )
        assertTrue(
            !EatEnrichmentPolicy.hasResolverMetadata(
                EatEvidence(platformId = "id", enrichmentSource = EvidencePolicy.SOURCE_FEED_METADATA),
            ),
        )
    }

    @Test
    fun `backfill selection handles empty zero and negative cursors`() {
        assertTrue(
            EatEnrichmentPolicy.selectBackfill(emptyList(), emptySet(), 0, 3).events.isEmpty(),
        )
        val event = eatEvent()
        assertTrue(
            EatEnrichmentPolicy.selectBackfill(listOf(event), emptySet(), 0, 0).events.isEmpty(),
        )
        assertEquals(
            listOf(event),
            EatEnrichmentPolicy.selectBackfill(listOf(event), emptySet(), -7, 3).events,
        )
    }

    @Test
    fun `enrichment document round-trips through json`() {
        val document = StoredEatEnrichment(
            items = listOf(
                entry("a", 1, "first"),
                entry("b", 2, "second"),
            ),
        )
        val decoded = json.decodeFromString<StoredEatEnrichment>(
            json.encodeToString(document),
        )
        assertEquals(document, decoded)
    }

    @Test
    fun `enrichment document is a first class storage document`() {
        assertTrue(StorageFiles.EAT_ENRICHMENT in StorageFiles.all)
        assertTrue(StorageFiles.isDataFile(StorageFiles.EAT_ENRICHMENT))
    }
}
