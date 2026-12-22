package com.example.feeder.feed

import com.example.feeder.storage.FeedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoMetadataTest {

    private fun candidate(
        title: String = "Discovered title",
        creator: String = "Discovered creator",
        duration: Int = 30,
        views: Long = 100,
        likes: Long = 10,
        description: String = "old description",
    ): FeedItem = FeedItem(
        id = 1L,
        pageUrl = "https://example.com/v",
        source = "YOUTUBE",
        title = title,
        creator = creator,
        durationSec = duration,
        viewCount = views,
        likeCount = likes,
        description = description,
    )

    private fun stream(
        title: String = "Resolved title",
        creator: String = "Resolved creator",
        duration: Int = 60,
        views: Long = 200,
        likes: Long = 20,
        description: String = "new description",
    ): ResolvedStream = ResolvedStream(
        pageUrl = "https://example.com/v",
        streamUrl = "https://cdn.example.com/v.mp4",
        title = title,
        creator = creator,
        durationSec = duration,
        viewCount = views,
        likeCount = likes,
        description = description,
    )

    @Test
    fun `compact count hides unknown values`() {
        assertEquals("", VideoMetadata.compactCount(0))
        assertEquals("", VideoMetadata.compactCount(-42))
    }

    @Test
    fun `compact count keeps small numbers exact`() {
        assertEquals("1", VideoMetadata.compactCount(1))
        assertEquals("999", VideoMetadata.compactCount(999))
    }

    @Test
    fun `compact count uses K M B suffixes`() {
        assertEquals("1K", VideoMetadata.compactCount(1_000))
        assertEquals("1.2K", VideoMetadata.compactCount(1_234))
        assertEquals("1M", VideoMetadata.compactCount(1_000_000))
        assertEquals("1.2M", VideoMetadata.compactCount(1_240_000))
        assertEquals("1B", VideoMetadata.compactCount(1_000_000_000))
    }

    @Test
    fun `compact count promotes values rounded to the next unit`() {
        assertEquals("999.9K", VideoMetadata.compactCount(999_949))
        assertEquals("1M", VideoMetadata.compactCount(999_950))
    }

    @Test
    fun `compact count never overflows for Long MAX`() {
        val text = VideoMetadata.compactCount(Long.MAX_VALUE)
        assertTrue(text.isNotBlank())
        assertTrue(text.endsWith("B"))
    }

    @Test
    fun `stats text omits missing counts`() {
        assertEquals("", VideoMetadata.statsText(0, 0))
        assertEquals("1 view", VideoMetadata.statsText(1, 0))
        assertEquals("1 like", VideoMetadata.statsText(0, 1))
        assertEquals("500 likes", VideoMetadata.statsText(0, 500))
        assertEquals(
            "1.2K views  ·  34K likes",
            VideoMetadata.statsText(1_200, 34_000),
        )
    }

    @Test
    fun `clean description handles blank and whitespace`() {
        assertEquals("", VideoMetadata.cleanDescription("   \n\t  "))
        assertEquals(
            "hello\n\nworld",
            VideoMetadata.cleanDescription("  hello\r\n\r\n\r\nworld\t "),
        )
    }

    @Test
    fun `clean description strips control characters`() {
        assertEquals(
            "abc",
            VideoMetadata.cleanDescription("a\u0000b\u0007c"),
        )
    }

    @Test
    fun `clean description bounds long text on a word boundary`() {
        val text = (1..200).joinToString(" ") { "word$it" }
        val cleaned = VideoMetadata.cleanDescription(text, maxChars = 40)
        assertTrue(cleaned.length <= 41)
        assertTrue(cleaned.endsWith("…"))
        assertTrue(!cleaned.contains("  "))
    }

    @Test
    fun `clean description bounds a single long token`() {
        val cleaned = VideoMetadata.cleanDescription("x".repeat(100), maxChars = 20)
        assertEquals("x".repeat(20) + "…", cleaned)
    }

    @Test
    fun `clean description drops archived placeholders`() {
        assertEquals("", VideoMetadata.cleanDescription("[deleted]"))
        assertEquals("", VideoMetadata.cleanDescription(" [removed] "))
        assertEquals("a real caption", VideoMetadata.cleanDescription("a real caption"))
    }

    @Test
    fun `clean description rejects non-positive limit`() {
        assertEquals("", VideoMetadata.cleanDescription("hello", maxChars = 0))
    }

    @Test
    fun `merge prefers fresh extractor metadata`() {
        val merged = VideoMetadata.merge(candidate(), stream())
        assertEquals("Resolved title", merged.title)
        assertEquals("Resolved creator", merged.creator)
        assertEquals(60, merged.durationSec)
        assertEquals(200L, merged.viewCount)
        assertEquals(20L, merged.likeCount)
        assertEquals("new description", merged.description)
    }

    @Test
    fun `merge keeps discovery data when extractor is empty`() {
        val merged = VideoMetadata.merge(
            candidate(),
            stream(
                title = "(untitled)",
                creator = "Unknown creator",
                duration = 0,
                views = 0,
                likes = 0,
                description = "",
            ),
        )
        assertEquals("Discovered title", merged.title)
        assertEquals("Discovered creator", merged.creator)
        assertEquals(30, merged.durationSec)
        assertEquals(100L, merged.viewCount)
        assertEquals(10L, merged.likeCount)
        assertEquals("old description", merged.description)
    }

    @Test
    fun `merge trusts extractor zeros when it reports the other count`() {
        // Legacy rows stored Reddit score / X likes in viewCount. Once the
        // extractor reports likes but no views, the old view number must go.
        val merged = VideoMetadata.merge(
            candidate(views = 50_000, likes = 0),
            stream(views = 0, likes = 50_000),
        )
        assertEquals(0L, merged.viewCount)
        assertEquals(50_000L, merged.likeCount)
    }

    @Test
    fun `overlay helpers format reddit subreddit only when known`() {
        assertEquals(
            "r/videos",
            VideoMetadata.redditSubredditLine(
                source = "REDDIT",
                pageUrl = "https://www.reddit.com/r/videos/comments/abc123/title/",
            ),
        )
        assertEquals(
            "r/ArcticShift",
            VideoMetadata.redditSubredditLine(
                source = "reddit",
                pageUrl = "https://embed.reddit.com/r/ArcticShift/comments/1/v/",
            ),
        )
        assertEquals(
            "",
            VideoMetadata.redditSubredditLine(
                source = "YOUTUBE",
                pageUrl = "https://www.reddit.com/r/videos/comments/abc123/title/",
            ),
        )
        assertEquals(
            "",
            VideoMetadata.redditSubredditLine(
                source = "REDDIT",
                pageUrl = "https://www.reddit.com/comments/abc123",
            ),
        )
        assertEquals(
            "",
            VideoMetadata.redditSubredditLine(
                source = "REDDIT",
                pageUrl = "https://www.reddit.com/r/unknown/comments/abc123",
            ),
        )
    }

    @Test
    fun `overlay discovery query line trims and omits blanks`() {
        assertEquals("🔍 street art gameplay", VideoMetadata.discoveryQueryLine("  street art   gameplay  "))
        assertEquals("", VideoMetadata.discoveryQueryLine(""))
        assertEquals("", VideoMetadata.discoveryQueryLine("   "))
    }

    @Test
    fun `creator duration line formats minutes and hours`() {
        assertEquals("The Transport Enthusiast · 10:10", VideoMetadata.creatorDurationLine("The Transport Enthusiast", 610))
        assertEquals("Doc · 1:02:03", VideoMetadata.creatorDurationLine("Doc", 3723))
        assertEquals("--:--", VideoMetadata.creatorDurationLine("", 0))
    }

    @Test
    fun `merge never keeps negative counts`() {
        val merged = VideoMetadata.merge(
            candidate(views = -5, likes = -2),
            stream(views = -3, likes = -1),
        )
        assertEquals(0L, merged.viewCount)
        assertEquals(0L, merged.likeCount)
    }
}
