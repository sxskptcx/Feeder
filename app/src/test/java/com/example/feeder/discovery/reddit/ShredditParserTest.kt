package com.example.feeder.discovery.reddit

import com.example.feeder.feed.ResolvedStream
import com.example.feeder.feed.VideoMetadata
import com.example.feeder.storage.EvidencePolicy
import com.example.feeder.storage.FeedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShredditParserTest {

    private val videoHtml = """
        <html><body>
        <shreddit-post id="t3_abc123" post-title="Sunset nature clip" permalink="/r/videos/comments/abc123/sunset_nature_clip/" content-href="https://v.redd.it/vid123" author="naturefan" subreddit-prefixed-name="r/videos" score="1234" comment-count="56" created-timestamp="2026-12-20T10:15:30Z" post-type="video" link-flair-text="Nature" nsfw="false">
          <div slot="text-body">A calm <b>river</b> at dusk &amp; more</div>
          <shreddit-player-2 src="https://v.redd.it/vid123/HLSPlaylist.m3u8"></shreddit-player-2>
          <faceplate-partial slot="load-after" src="/svc/shreddit/community-more-posts/hot/?after=t3_next99"></faceplate-partial>
        </shreddit-post>
        <shreddit-post id="t3_txt1" post-title="Text only post" permalink="/r/videos/comments/txt1/text_only/" author="writer" subreddit-prefixed-name="r/videos" post-type="self">
          <div slot="text-body">Just text</div>
        </shreddit-post>
        <shreddit-post id="t3_img1" post-title="Image post" permalink="/r/videos/comments/img1/image/" author="pics" subreddit-prefixed-name="r/videos" post-type="image">
          <faceplate-img src="https://i.redd.it/pic.jpg"></faceplate-img>
        </shreddit-post>
        <shreddit-post id="t3_gal1" post-title="Gallery post" permalink="/r/videos/comments/gal1/gallery/" author="pics" subreddit-prefixed-name="r/videos" post-type="gallery">
          <gallery></gallery>
        </shreddit-post>
        </body></html>
    """.trimIndent()

    @Test
    fun `video post fixture parses rich metadata and filters non-video posts`() {
        val parsed = ShredditProtocol.parsePosts(videoHtml, subredditHint = "videos", allowNsfw = false, limit = 20)
        assertEquals(4, parsed.totalPostTags)
        assertEquals(1, parsed.videoPostCount)
        assertEquals(3, parsed.nonVideoSkipped)
        assertEquals(1, parsed.items.size)
        val item = parsed.items.single()
        assertEquals("ABC123".lowercase(), "abc123")
        assertTrue(item.pageUrl.startsWith("https://www.reddit.com/r/videos/comments/abc123/"))
        assertEquals("Sunset nature clip", item.title)
        assertEquals("u/naturefan", item.creator)
        assertEquals("A calm river at dusk & more", item.description)
        assertEquals(listOf("Nature"), item.categories)
        assertEquals(1234L, item.likeCount)
        assertEquals(56L, item.commentCount)
        assertTrue(item.publishedAt > 0L)
        assertEquals("https://v.redd.it/vid123/HLSPlaylist.m3u8", item.mediaUrl)
        assertFalse(item.isNsfw)
        assertEquals("t3_next99", parsed.afterCursor)
    }

    @Test
    fun `packaged media json and shreddit-player variants are video posts`() {
        val html = """
            <shreddit-post id="t3_pack1" post-title="Packaged" permalink="/r/videos/comments/pack1/packaged/" author="a" subreddit-prefixed-name="r/videos" score="12" comment-count="3" created-timestamp="2026-12-21T00:00:00Z" post-type="video" packaged-media-json="{&quot;playbackMp4s&quot;:{&quot;permutations&quot;:[{&quot;source&quot;:{&quot;url&quot;:&quot;https://v.redd.it/xyz/DASH_720.mp4&quot;}}]},&quot;duration&quot;:42}">
            </shreddit-post>
            <shreddit-post id="t3_play1" post-title="Player only" permalink="/r/videos/comments/play1/player/" author="b" subreddit-prefixed-name="r/videos" post-type="link">
              <shreddit-player src="https://v.redd.it/play/HLSPlaylist.m3u8"></shreddit-player>
            </shreddit-post>
            <shreddit-post id="t3_vid1" post-title="Video type only" permalink="/r/videos/comments/vid1/video/" author="c" subreddit-prefixed-name="r/videos" post-type="video">
            </shreddit-post>
        """.trimIndent()
        val parsed = ShredditProtocol.parsePosts(html, "videos", allowNsfw = false, limit = 20)
        assertEquals(3, parsed.items.size)
        val packaged = parsed.items[0]
        assertEquals(42, packaged.durationSec)
        assertEquals("https://v.redd.it/xyz/HLSPlaylist.m3u8", packaged.mediaUrl)
        assertEquals("https://v.redd.it/play/HLSPlaylist.m3u8", parsed.items[1].mediaUrl)
        assertEquals("", parsed.items[2].mediaUrl)
    }

    @Test
    fun `nsfw post is filtered when allowNsfw false and kept when true`() {
        val html = """
            <shreddit-post id="t3_nsfw1" post-title="NSFW clip" permalink="/r/videos/comments/nsfw1/clip/" author="x" subreddit-prefixed-name="r/videos" post-type="video" nsfw="true">
              <shreddit-player src="https://v.redd.it/nsfw/HLSPlaylist.m3u8"></shreddit-player>
            </shreddit-post>
            <shreddit-post id="t3_ok1" post-title="Safe clip" permalink="/r/videos/comments/ok1/clip/" author="y" subreddit-prefixed-name="r/videos" post-type="video">
              <shreddit-player src="https://v.redd.it/safe/HLSPlaylist.m3u8"></shreddit-player>
            </shreddit-post>
        """.trimIndent()
        val sfw = ShredditProtocol.parsePosts(html, "videos", allowNsfw = false, limit = 20)
        assertEquals(1, sfw.items.size)
        assertEquals("Safe clip", sfw.items.single().title)
        assertEquals(1, sfw.nsfwSkipped)
        val all = ShredditProtocol.parsePosts(html, "videos", allowNsfw = true, limit = 20)
        assertEquals(2, all.items.size)
        assertTrue(all.items.any { it.isNsfw && it.title == "NSFW clip" })
    }

    @Test
    fun `pagination cursor extracted from faceplate partial load-after`() {
        val html = """<faceplate-partial slot="load-after" src="/svc/shreddit/community-more-posts/hot/?after=t3_cursor42&amp;foo=1"></faceplate-partial>"""
        assertEquals("t3_cursor42", ShredditProtocol.extractAfterCursor(html))
        assertEquals(null, ShredditProtocol.extractAfterCursor("<html>no pagination</html>"))
    }

    @Test
    fun `challenge login wall and empty 200 classification is strict`() {
        assertEquals(
            RedditFetchOutcome.CHALLENGED,
            ShredditProtocol.classifyResponse(403, "https://www.reddit.com/svc/x", "captcha g-recaptcha", 0),
        )
        assertEquals(
            RedditFetchOutcome.CHALLENGED,
            ShredditProtocol.classifyResponse(200, "https://www.reddit.com/r/videos/", "<html></html>", 0),
        )
        assertEquals(
            RedditFetchOutcome.EXPIRED,
            ShredditProtocol.classifyResponse(401, "https://www.reddit.com/svc/x", "", 0),
        )
        assertEquals(
            RedditFetchOutcome.EXPIRED,
            ShredditProtocol.classifyResponse(200, "https://www.reddit.com/login/", "", 0),
        )
        assertEquals(
            RedditFetchOutcome.EXPIRED,
            ShredditProtocol.classifyResponse(200, "https://www.reddit.com/r/x/", "<form id=\"login-form\"></form>", 0),
        )
        assertEquals(
            RedditFetchOutcome.EMPTY,
            ShredditProtocol.classifyResponse(
                200,
                "https://www.reddit.com/r/empty/",
                "<div>there doesn't seem to be anything here</div>",
                0,
            ),
        )
        assertEquals(
            RedditFetchOutcome.THROTTLED,
            ShredditProtocol.classifyResponse(429, "https://www.reddit.com/svc/x", "", 0),
        )
        // Posts present: never treated as a wall.
        assertEquals(
            null,
            ShredditProtocol.classifyResponse(200, "https://www.reddit.com/r/videos/", "captcha footer", 1),
        )
    }

    @Test
    fun `route builders keep shreddit urls modern and scoped params intact`() {
        val search = ShredditProtocol.searchRoutes("videos", "nature", "relevance", "year", 25)
        assertTrue(search.first().startsWith("https://www.reddit.com/r/videos/search/"))
        assertTrue(search.first().contains("q=nature"))
        assertTrue(search.first().contains("restrict_sr=on"))
        assertTrue(search.any { it.contains("https://www.reddit.com/svc/shreddit/r/videos/search/") })
        assertFalse(search.any { it.contains("old.reddit.com") })
        val browse = ShredditProtocol.browseRoutes("videos", "hot", 25, "t3_cursor")
        assertTrue(browse.first().startsWith("https://www.reddit.com/svc/shreddit/community-more-posts/hot/"))
        assertTrue(browse.first().contains("name=videos"))
        assertTrue(browse.first().contains("t=DAY"))
        assertTrue(browse.first().contains("after=t3_cursor"))
        assertTrue(browse.any { it.startsWith("https://www.reddit.com/r/videos/hot/") })
        assertFalse((search + browse).any { it.contains("old.reddit.com") })
    }

    @Test
    fun `search page SDUI units parse and external video link posts are admitted`() {
        val html = """
            <div data-testid="search-post-unit">
              <search-telemetry-tracker data-faceplate-tracking-context="{&quot;action_info&quot;:{&quot;type&quot;:&quot;post&quot;},&quot;post&quot;:{&quot;id&quot;:&quot;t3_abc123&quot;,&quot;nsfw&quot;:false,&quot;title&quot;:&quot;Nature clip&quot;},&quot;profile&quot;:{&quot;name&quot;:&quot;author1&quot;},&quot;subreddit&quot;:{&quot;name&quot;:&quot;videos&quot;}}"></search-telemetry-tracker>
              <h2><a data-testid="post-title" href="/r/videos/comments/abc123/nature_clip/">Nature clip</a></h2>
            </div>
            <div data-testid="search-post-unit">
              <search-telemetry-tracker data-faceplate-tracking-context="{&quot;post&quot;:{&quot;id&quot;:&quot;t3_def456&quot;,&quot;nsfw&quot;:true,&quot;title&quot;:&quot;NSFW clip&quot;},&quot;profile&quot;:{&quot;name&quot;:&quot;author2&quot;},&quot;subreddit&quot;:{&quot;name&quot;:&quot;videos&quot;}}"></search-telemetry-tracker>
              <h2><a data-testid="post-title" href="/r/videos/comments/def456/nsfw_clip/">NSFW clip</a></h2>
            </div>
        """.trimIndent()
        val hits = ShredditProtocol.parseSearchPage(html, subredditHint = "videos", limit = 10)
        assertEquals(2, hits.size)
        assertEquals("abc123", hits[0].postId)
        assertEquals("Nature clip", hits[0].title)
        assertEquals("author1", hits[0].author)
        assertEquals("https://www.reddit.com/r/videos/comments/abc123/nature_clip/", hits[0].pageUrl)
        assertTrue(hits[1].nsfw)

        val linkPost = """
            <shreddit-post id="t3_link1" post-title="External nature video" permalink="/r/videos/comments/link1/external_nature_video/" content-href="https://www.youtube.com/watch?v=abc123XYZ00" domain="youtube.com" author="uploader" subreddit-prefixed-name="r/videos" post-type="link" score="55" comment-count="4" created-timestamp="2026-12-20T10:00:00Z" link-flair-text="Nature">
            </shreddit-post>
        """.trimIndent()
        val parsed = ShredditProtocol.parsePosts(linkPost, "videos", allowNsfw = false, limit = 10)
        assertEquals(1, parsed.items.size)
        assertEquals("External nature video", parsed.items.single().title)
        assertEquals("", parsed.items.single().mediaUrl)
        assertEquals(55L, parsed.items.single().likeCount)
    }

    @Test
    fun `metadata flow carries score description categories and subreddit through evidence and merge`() {
        val parsed = ShredditProtocol.parsePosts(videoHtml, "videos", allowNsfw = false, limit = 20).items.single()
        val evidence = EvidencePolicy.from(parsed, nowMs = 1234L)
        assertEquals("A calm river at dusk & more", evidence.description)
        assertEquals(listOf("Nature"), evidence.categories)
        assertEquals(1234L, evidence.likeCount)
        assertEquals("abc123", evidence.platformId)
        assertEquals("r/videos", evidence.platformContext)

        val thinStream = ResolvedStream(
            pageUrl = parsed.pageUrl,
            streamUrl = "https://v.redd.it/vid123/HLSPlaylist.m3u8",
            title = "Sunset nature clip",
            creator = "u/naturefan",
            durationSec = 10,
            description = "nsfw",
            categories = emptyList(),
            likeCount = 0,
        )
        val merged = VideoMetadata.merge(parsed, thinStream)
        assertEquals("A calm river at dusk & more", merged.description)
        assertEquals(listOf("Nature"), merged.categories)
        assertEquals(1234L, merged.likeCount)
        assertEquals("https://v.redd.it/vid123/HLSPlaylist.m3u8", merged.mediaUrl)
        assertNotNull(merged)
    }
}
