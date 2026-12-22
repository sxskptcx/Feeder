package com.example.feeder.saved

import com.example.feeder.storage.SourcePlatform
import com.example.feeder.storage.StoredSavedLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SavedLinkFormatTest {

    private fun link(url: String, source: String = "") = StoredSavedLink(
        pageUrl = url,
        title = "Title",
        creator = "Creator",
        source = source,
    )

    @Test
    fun `platform inferred from explicit field then source then URL`() {
        assertEquals(
            SourcePlatform.REDDIT,
            SavedLinkFormat.inferPlatform(
                link("https://www.youtube.com/watch?v=12345678901").copy(
                    platform = SourcePlatform.REDDIT,
                ),
            ),
        )
        assertEquals(
            SourcePlatform.YOUTUBE,
            SavedLinkFormat.inferPlatform(link("https://youtu.be/abc", source = "YOUTUBE")),
        )
        assertEquals(
            SourcePlatform.TIKTOK,
            SavedLinkFormat.inferPlatform(link("https://www.tiktok.com/@a/video/1")),
        )
        assertEquals(
            SourcePlatform.INSTAGRAM,
            SavedLinkFormat.inferPlatform(link("https://www.instagram.com/reel/xyz/")),
        )
        assertEquals(
            SourcePlatform.X,
            SavedLinkFormat.inferPlatform(link("https://x.com/user/status/42")),
        )
        assertEquals(
            SourcePlatform.REDDIT,
            SavedLinkFormat.inferPlatform(link("https://www.reddit.com/r/a/comments/xyz/t/")),
        )
        assertNull(SavedLinkFormat.inferPlatform(link("https://example.com/video")))
    }

    @Test
    fun `platform tags are tiny and stable`() {
        assertEquals("YT", SavedLinkFormat.platformTag(SourcePlatform.YOUTUBE))
        assertEquals("TT", SavedLinkFormat.platformTag(SourcePlatform.TIKTOK))
        assertEquals("IG", SavedLinkFormat.platformTag(SourcePlatform.INSTAGRAM))
        assertEquals("X", SavedLinkFormat.platformTag(SourcePlatform.X))
        assertEquals("R", SavedLinkFormat.platformTag(SourcePlatform.REDDIT))
        assertEquals("", SavedLinkFormat.platformTag(null))
    }

    @Test
    fun `duration formatting omits unknown and never renders zero`() {
        assertNull(SavedLinkFormat.formatDuration(null))
        assertNull(SavedLinkFormat.formatDuration(0L))
        assertNull(SavedLinkFormat.formatDuration(-500L))
        assertEquals("0:01", SavedLinkFormat.formatDuration(1_000L))
        assertEquals("1:24", SavedLinkFormat.formatDuration(84_000L))
        assertEquals("12:05", SavedLinkFormat.formatDuration(725_000L))
        assertEquals("1:02:03", SavedLinkFormat.formatDuration(3_723_000L))
    }

    @Test
    fun `compact counts format thousands millions billions or stay null`() {
        assertNull(SavedLinkFormat.formatCompactCount(null))
        assertNull(SavedLinkFormat.formatCompactCount(-1L))
        assertNull(SavedLinkFormat.formatCompactCount(0L))
        assertEquals("999", SavedLinkFormat.formatCompactCount(999L))
        assertEquals("1K", SavedLinkFormat.formatCompactCount(1_000L))
        assertEquals("1.2K", SavedLinkFormat.formatCompactCount(1_234L))
        assertEquals("42K", SavedLinkFormat.formatCompactCount(42_000L))
        assertEquals("3.1M", SavedLinkFormat.formatCompactCount(3_100_000L))
        assertEquals("1.2B", SavedLinkFormat.formatCompactCount(1_200_000_000L))
    }

    @Test
    fun `stats line includes only known fields and omits a fake 0 views or 0 colon 00`() {
        val empty = SavedLinkFormat.statsLine(link("https://x.com/a/status/1"))
        assertEquals("", empty)
        val full = SavedLinkFormat.statsLine(
            link("https://x.com/a/status/1").copy(
                durationMs = 84_000L,
                viewCount = 42_000L,
                likeCount = 3_100L,
            ),
        )
        assertEquals("1:24 · 42K views · 3.1K likes", full)
        val partial = SavedLinkFormat.statsLine(
            link("https://x.com/a/status/1").copy(
                durationMs = 0L,
                viewCount = 0L,
                likeCount = 500L,
            ),
        )
        assertEquals("500 likes", partial)
    }

    @Test
    fun `short display link strips scheme and www`() {
        assertEquals(
            "youtube.com/watch?v=abc",
            SavedLinkFormat.shortDisplayLink("https://www.youtube.com/watch?v=abc"),
        )
        assertEquals(
            "x.com/user/status/42",
            SavedLinkFormat.shortDisplayLink("http://x.com/user/status/42/"),
        )
        val long = SavedLinkFormat.shortDisplayLink("https://example.com/" + "a".repeat(100))
        assertEquals(48, long.length)
    }

    @Test
    fun `thumb file name is deterministic sha256 prefix with jpg extension`() {
        val a = SavedLinkFormat.thumbFileName("https://x.com/a/status/1")
        val b = SavedLinkFormat.thumbFileName("https://x.com/a/status/1")
        val c = SavedLinkFormat.thumbFileName("https://x.com/a/status/2")
        assertEquals(a, b)
        assertTrue(a != c)
        assertEquals(20, a.length)
        assertTrue(a.matches(Regex("[0-9a-f]{16}\\.jpg")))
    }
}
