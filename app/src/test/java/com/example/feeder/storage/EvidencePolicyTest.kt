package com.example.feeder.storage

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EvidencePolicyTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun item(
        pageUrl: String = "https://www.youtube.com/watch?v=aqz-KE-bpKQ",
        source: String = "YOUTUBE",
        title: String = "Rain World speedrun #rainworld #gaming",
        creator: String = "Some Creator",
        durationSec: Int = 754,
        viewCount: Long = 12_345,
        likeCount: Long = 678,
        description: String = "A fast run through the game.\r\n\r\n#speedrun",
    ) = FeedItem(
        id = 1,
        pageUrl = pageUrl,
        source = source,
        title = title,
        creator = creator,
        durationSec = durationSec,
        viewCount = viewCount,
        likeCount = likeCount,
        description = description,
    )

    private fun uniqueLong(prefix: Char, index: Int): String =
        prefix + index.toString().padStart(2, '0') + "-" + "x".repeat(36)

    @Test
    fun `from captures the local feed metadata`() {
        val evidence = EvidencePolicy.from(
            item(title = "Rain World #gaming", description = "desc #speedrun"),
            nowMs = 42L,
        )
        assertEquals(EvidencePolicy.VERSION, evidence.version)
        assertEquals("desc #speedrun", evidence.description)
        assertEquals(listOf("gaming", "speedrun"), evidence.tags)
        assertEquals(754, evidence.durationSec)
        assertEquals(12_345L, evidence.viewCount)
        assertEquals(678L, evidence.likeCount)
        assertEquals("aqz-KE-bpKQ", evidence.platformId)
        assertEquals("", evidence.platformContext)
        assertEquals(42L, evidence.enrichedAt)
        assertEquals(EvidencePolicy.SOURCE_FEED_METADATA, evidence.enrichmentSource)
        // Remote-only fields stay unknown until 2.9a.1.
        assertEquals("", evidence.language)
        assertTrue(evidence.categories.isEmpty())
        assertTrue(evidence.platformExtras.isEmpty())
    }

    @Test
    fun `platform identity is derived for all five platforms`() {
        data class Case(val url: String, val id: String, val context: String)

        val cases = listOf(
            Case("https://www.youtube.com/watch?v=aqz-KE-bpKQ&t=10", "aqz-KE-bpKQ", ""),
            Case("https://youtu.be/aqz-KE-bpKQ?t=1", "aqz-KE-bpKQ", ""),
            Case("https://www.youtube.com/shorts/abc123DEF45", "abc123DEF45", ""),
            Case(
                "https://www.reddit.com/r/nextfuckinglevel/comments/1yds5zn/title/",
                "1yds5zn",
                "r/nextfuckinglevel",
            ),
            Case("https://reddit.com/comments/abc123/title", "abc123", "reddit.com"),
            Case("https://x.com/SpaceX/status/2104595426099728734", "2104595426099728734", "@SpaceX"),
            Case("https://twitter.com/foo/status/123", "123", "@foo"),
            Case("https://www.instagram.com/reel/DJ4MEPMsSH7/", "DJ4MEPMsSH7", ""),
            Case(
                "https://www.tiktok.com/@looooooooch/video/7332342275151760642",
                "7332342275151760642",
                "@looooooooch",
            ),
            Case("https://example.com/a/b", "", "example.com"),
        )
        for (case in cases) {
            val identity = EvidencePolicy.platformIdentity(case.url)
            assertEquals(case.url, case.id, identity.id)
            assertEquals(case.url, case.context, identity.context)
        }
    }

    @Test
    fun `platform identity never throws on malformed input`() {
        assertEquals(EvidencePolicy.PlatformIdentity(), EvidencePolicy.platformIdentity(""))
        assertEquals(EvidencePolicy.PlatformIdentity(), EvidencePolicy.platformIdentity("not a url"))
        assertEquals(
            "",
            EvidencePolicy.platformIdentity("https://youtube.com/watch?v=short").id,
        )
        // Must not throw for URI-hostile input.
        EvidencePolicy.platformIdentity("https://[::1")
        EvidencePolicy.platformIdentity("https://youtu.be/\u0000abc")
    }

    @Test
    fun `hashtags are unicode aware, deduplicated and capped`() {
        assertEquals(
            listOf("Café", "日本語", "game_2"),
            EvidencePolicy.hashtags("#Café #café #日本語 #game_2"),
        )
        val many = (0 until 100).joinToString(" ") { "#tag$it" }
        assertEquals(EvidencePolicy.MAX_TAGS, EvidencePolicy.hashtags(many).size)
        val long = "#" + "a".repeat(EvidencePolicy.MAX_TAG_CHARS + 20)
        assertEquals(EvidencePolicy.MAX_TAG_CHARS, EvidencePolicy.hashtags(long).single().length)
    }

    @Test
    fun `sanitize strips control characters and normalizes text`() {
        val clean = EvidencePolicy.sanitize(
            EatEvidence(
                description = "  line\u0000 one\r\n\r\n\r\nline\ttwo  ",
                tags = listOf("  #Game ", "game", "", "bad\u0007tag"),
                platformExtras = mapOf(" k " to " v\n "),
            ),
        )
        assertEquals("line one\n\nline two", clean.description)
        assertEquals(listOf("Game", "badtag"), clean.tags)
        assertEquals(mapOf("k" to "v"), clean.platformExtras)
    }

    @Test
    fun `sanitize bounds every field`() {
        val clean = EvidencePolicy.sanitize(
            EatEvidence(
                description = "x".repeat(10_000),
                tags = (0 until 100).map { "tag-$it" },
                categories = (0 until 100).map { "cat-$it" },
                language = "l".repeat(100),
                platformId = "i".repeat(500),
                platformContext = "c".repeat(500),
                platformExtras = (0 until 100).associate { "key-$it" to "value-$it" },
                enrichmentSource = "s".repeat(500),
            ),
        )
        assertEquals(EvidencePolicy.MAX_DESCRIPTION_CHARS, clean.description.length)
        assertEquals(EvidencePolicy.MAX_TAGS, clean.tags.size)
        assertEquals(EvidencePolicy.MAX_CATEGORIES, clean.categories.size)
        assertEquals(EvidencePolicy.MAX_LANGUAGE_CHARS, clean.language.length)
        assertEquals(EvidencePolicy.MAX_PLATFORM_ID_CHARS, clean.platformId.length)
        assertEquals(EvidencePolicy.MAX_PLATFORM_CONTEXT_CHARS, clean.platformContext.length)
        assertEquals(EvidencePolicy.MAX_EXTRAS, clean.platformExtras.size)
        assertEquals(EvidencePolicy.MAX_ENRICHMENT_SOURCE_CHARS, clean.enrichmentSource.length)
        assertTrue(EvidencePolicy.totalChars(clean) <= EvidencePolicy.MAX_TOTAL_CHARS)
    }

    @Test
    fun `sanitize keeps the total budget by dropping extras then categories first`() {
        val clean = EvidencePolicy.sanitize(
            EatEvidence(
                description = "d".repeat(EvidencePolicy.MAX_DESCRIPTION_CHARS),
                tags = (0 until EvidencePolicy.MAX_TAGS).map { uniqueLong('t', it) },
                categories = (0 until EvidencePolicy.MAX_CATEGORIES).map { uniqueLong('c', it) },
                language = "en",
                platformId = "i".repeat(EvidencePolicy.MAX_PLATFORM_ID_CHARS),
                platformContext = "p".repeat(EvidencePolicy.MAX_PLATFORM_CONTEXT_CHARS),
                platformExtras = (0 until EvidencePolicy.MAX_EXTRAS).associate {
                    "k${it.toString().padStart(2, '0')}${"y".repeat(21)}" to "v".repeat(
                        EvidencePolicy.MAX_EXTRA_VALUE_CHARS,
                    )
                },
                enrichmentSource = EvidencePolicy.SOURCE_FEED_METADATA,
            ),
        )
        assertTrue(EvidencePolicy.totalChars(clean) <= EvidencePolicy.MAX_TOTAL_CHARS)
        assertTrue(clean.platformExtras.isEmpty())
        assertTrue(clean.categories.size < EvidencePolicy.MAX_CATEGORIES)
        assertEquals(EvidencePolicy.MAX_TAGS, clean.tags.size)
        assertEquals(EvidencePolicy.MAX_DESCRIPTION_CHARS, clean.description.length)
    }

    @Test
    fun `sanitize is idempotent`() {
        val messy = EatEvidence(
            description = ("  a\r\n\r\n\r\n" + "b".repeat(2_000)),
            tags = (0 until 60).map { "#tag-$it" },
            categories = (0 until 20).map { "cat-$it" },
            durationSec = -5,
            viewCount = -1,
            platformId = "  id  ",
            platformExtras = (0 until 20).associate { "key-$it" to "value-$it" },
            enrichmentSource = " test ",
        )
        val once = EvidencePolicy.sanitize(messy)
        assertEquals(once, EvidencePolicy.sanitize(once))
    }

    @Test
    fun `sanitize clamps hostile numbers`() {
        val clean = EvidencePolicy.sanitize(
            EatEvidence(
                durationSec = Int.MIN_VALUE,
                viewCount = Long.MIN_VALUE,
                likeCount = -1,
                creatorSubscribers = Long.MIN_VALUE,
                enrichedAt = -1,
            ),
        )
        assertEquals(0, clean.durationSec)
        assertEquals(0L, clean.viewCount)
        assertEquals(0L, clean.likeCount)
        assertEquals(0L, clean.creatorSubscribers)
        assertEquals(0L, clean.enrichedAt)
    }

    @Test
    fun `truncation never splits a surrogate pair`() {
        val description = "a".repeat(EvidencePolicy.MAX_DESCRIPTION_CHARS - 1) + "\uD83D\uDE00"
        val clean = EvidencePolicy.sanitize(EatEvidence(description = description))
        assertEquals(EvidencePolicy.MAX_DESCRIPTION_CHARS - 1, clean.description.length)
        assertFalse(Character.isHighSurrogate(clean.description.last()))
    }

    @Test
    fun `from merges resolver metadata and marks its source`() {
        val evidence = EvidencePolicy.from(
            item = item(title = "Rain World", description = ""),
            nowMs = 7L,
            tags = listOf("platformer", "platformer", " ", "indie"),
            categories = listOf("Gaming"),
            language = "en",
            creatorSubscribers = 12_000L,
        )
        assertEquals(listOf("platformer", "indie"), evidence.tags)
        assertEquals(listOf("Gaming"), evidence.categories)
        assertEquals("en", evidence.language)
        assertEquals(12_000L, evidence.creatorSubscribers)
        assertEquals(EvidencePolicy.SOURCE_RESOLVER_METADATA, evidence.enrichmentSource)
    }

    @Test
    fun `from bounds hostile resolver metadata`() {
        val evidence = EvidencePolicy.from(
            item = item(),
            nowMs = 1L,
            tags = (0 until 100).map { "tag$it" },
            categories = (0 until 100).map { "cat$it" },
            language = "x".repeat(100),
            creatorSubscribers = -5L,
        )
        assertEquals(EvidencePolicy.MAX_TAGS, evidence.tags.size)
        assertEquals(EvidencePolicy.MAX_CATEGORIES, evidence.categories.size)
        assertEquals(EvidencePolicy.MAX_LANGUAGE_CHARS, evidence.language.length)
        assertEquals(0L, evidence.creatorSubscribers)
        assertTrue(EvidencePolicy.totalChars(evidence) <= EvidencePolicy.MAX_TOTAL_CHARS)
    }

    @Test
    fun `merge unions lists and prefers fresher overlay values`() {
        val base = EatEvidence(
            description = "short",
            tags = listOf("a"),
            durationSec = 10,
            viewCount = 5,
            platformId = "id1",
            enrichmentSource = "feed-metadata",
            enrichedAt = 1,
        )
        val overlay = EatEvidence(
            description = "a much longer description",
            tags = listOf("a", "b"),
            categories = listOf("Gaming"),
            durationSec = 20,
            language = "en",
            viewCount = 0,
            likeCount = 7,
            platformContext = "r/x",
            enrichmentSource = "resolver-metadata",
            enrichedAt = 2,
        )
        val merged = EvidencePolicy.merge(base, overlay)
        assertEquals("a much longer description", merged.description)
        assertEquals(listOf("a", "b"), merged.tags)
        assertEquals(listOf("Gaming"), merged.categories)
        assertEquals(20, merged.durationSec)
        assertEquals("en", merged.language)
        assertEquals(5L, merged.viewCount)
        assertEquals(7L, merged.likeCount)
        assertEquals("id1", merged.platformId)
        assertEquals("r/x", merged.platformContext)
        assertEquals("feed-metadata+resolver-metadata", merged.enrichmentSource)
        assertEquals(2L, merged.enrichedAt)

        assertEquals(EvidencePolicy.sanitize(base), EvidencePolicy.merge(base, EatEvidence()))
        assertEquals(EvidencePolicy.sanitize(overlay), EvidencePolicy.merge(EatEvidence(), overlay))
    }

    @Test
    fun `legacy eat events decode without evidence`() {
        val legacy = """
            {"videoId":"v","platform":"YOUTUBE","pageUrl":"https://youtu.be/x",
             "title":"t","creator":"c","timestamp":1,"foodEmoji":"🍕"}
        """.trimIndent()
        val event = json.decodeFromString<StoredEatEvent>(legacy)
        assertNull(event.evidence)
    }

    @Test
    fun `unknown future evidence fields are ignored on read`() {
        val future = """
            {"videoId":"v","platform":"YOUTUBE","pageUrl":"https://youtu.be/x",
             "title":"t","creator":"c","timestamp":1,"foodEmoji":"🍕",
             "evidence":{"version":2,"brandNewField":"x","tags":["ai"]}}
        """.trimIndent()
        val event = json.decodeFromString<StoredEatEvent>(future)
        assertEquals(2, event.evidence?.version)
        assertEquals(listOf("ai"), event.evidence?.tags)
    }

    @Test
    fun `eat events with evidence round-trip through json`() {
        val event = StoredEatEvent(
            videoId = "v",
            platform = "YOUTUBE",
            pageUrl = "https://www.youtube.com/watch?v=aqz-KE-bpKQ",
            title = "Rain World #gaming",
            creator = "Some Creator",
            timestamp = 123L,
            foodEmoji = "🍕",
            evidence = EvidencePolicy.from(item(), nowMs = 456L),
        )
        val decoded = json.decodeFromString<StoredEatEvent>(json.encodeToString(event))
        assertEquals(event, decoded)
    }
}
