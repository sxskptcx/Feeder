package com.example.feeder.feed

import com.example.feeder.storage.FeedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReleaseDateTest {

    private val dec18Seconds = 1_797_552_000L
    private val dec18Ms = 1_797_552_000_000L

    @Test
    fun `formatReleaseDate normalizes seconds and milliseconds and formats concisely`() {
        assertEquals("Dec 18, 2026", VideoMetadata.formatReleaseDate(dec18Seconds))
        assertEquals("Dec 18, 2026", VideoMetadata.formatReleaseDate(dec18Ms))
        assertEquals("Jan 2, 2025", VideoMetadata.formatReleaseDate(1_735_776_000L))
    }

    @Test
    fun `formatReleaseDate omits zero negative and invalid timestamps`() {
        assertNull(VideoMetadata.formatReleaseDate(0L))
        assertNull(VideoMetadata.formatReleaseDate(-5L))
        assertNull(VideoMetadata.formatReleaseDate(Long.MAX_VALUE))
    }

    @Test
    fun `statsText joins views likes and release date with no stray separators`() {
        assertEquals(
            "52.4K views  ·  821 likes  ·  Dec 18, 2026",
            VideoMetadata.statsText(52_400L, 821L, dec18Ms),
        )
        assertEquals(
            "821 likes  ·  Dec 18, 2026",
            VideoMetadata.statsText(0L, 821L, dec18Ms),
        )
        assertEquals(
            "52.4K views  ·  Dec 18, 2026",
            VideoMetadata.statsText(52_400L, 0L, dec18Seconds),
        )
        assertEquals(
            "Dec 18, 2026",
            VideoMetadata.statsText(0L, 0L, dec18Ms),
        )
        assertEquals(
            "52.4K views  ·  821 likes",
            VideoMetadata.statsText(52_400L, 821L, 0L),
        )
        assertEquals("", VideoMetadata.statsText(0L, 0L, 0L))
    }

    @Test
    fun `merge carries stream release date and ai metadata`() {
        val candidate = FeedItem(
            id = 1L,
            pageUrl = "https://example.com/v",
            source = "TIKTOK",
            title = "Candidate",
            creator = "@a",
            durationSec = 10,
            publishedAt = 0L,
        )
        val stream = ResolvedStream(
            pageUrl = "https://example.com/v",
            streamUrl = "https://cdn.example.com/v.mp4",
            title = "Resolved",
            creator = "@a",
            durationSec = 10,
            publishedAt = dec18Ms,
            isAiGenerated = true,
        )
        val merged = VideoMetadata.merge(candidate, stream)
        assertEquals(dec18Ms, merged.publishedAt)
        assertEquals(true, merged.isAiGenerated)
        // Missing stream date keeps the discovery timestamp honestly.
        val kept = VideoMetadata.merge(
            candidate.copy(publishedAt = dec18Seconds * 1000L),
            stream.copy(publishedAt = 0L),
        )
        assertEquals(dec18Ms, kept.publishedAt)
    }
}
