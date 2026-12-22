package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RedditEmbedParseTest {

    private val feedHtml = """
        <div id="embed-feed-post-t3_abc123">
        <faceplate-tracker data-postdata="{&quot;id&quot;:&quot;t3_abc123&quot;,&quot;nsfw&quot;:false,&quot;url&quot;:&quot;https://www.reddit.com/r/Slovakia/comments/abc123/test_video/&quot;,&quot;created_timestamp&quot;:1797882340662,&quot;type&quot;:&quot;multi_media&quot;,&quot;promoted&quot;:false}">
        <span data-testid="user-name">SomeUser</span>
        <div data-testid="post-title">Test <b>video</b> title</div>
        <shreddit-player src="https://cf.v.redd.it/135dby29vy8i1/HLSPlaylist.m3u8?a=1&amp;b=2" poster="https://external-preview.redd.it/p.jpg?format=pjpg&amp;auto=webp"
          packaged-media-json="{&quot;playbackMp4s&quot;:{&quot;duration&quot;:9,&quot;permutations&quot;:[]}}">
        </shreddit-player>
        </div>
        <div id="embed-feed-post-t3_def456">
        <faceplate-tracker data-postdata="{&quot;id&quot;:&quot;t3_def456&quot;,&quot;nsfw&quot;:false,&quot;url&quot;:&quot;https://www.reddit.com/r/Slovakia/comments/def456/only_text/&quot;,&quot;type&quot;:&quot;text&quot;,&quot;promoted&quot;:false}">
        <div data-testid="post-title">Only text post</div>
        </div>
    """.trimIndent()

    private val postHtml = """
        <html><body>
        <faceplate-tracker data-faceplate-tracking-context="{&quot;post&quot;:{&quot;id&quot;:&quot;t3_abc123&quot;,&quot;url&quot;:&quot;https://v.redd.it/135dby29vy8i1&quot;,&quot;nsfw&quot;:false,&quot;type&quot;:&quot;video&quot;}}">
        </faceplate-tracker>
        <a href="https://www.reddit.com/r/Slovakia/comments/abc123/test_video/">x</a>
        <a href="https://www.reddit.com/user/SomeUser/">u</a>
        <h1 class="x">Test video title</h1>
        <shreddit-player src="https://cf.v.redd.it/135dby29vy8i1/HLSPlaylist.m3u8?a=1&amp;b=2" poster="https://external-preview.redd.it/p.jpg"
          packaged-media-json="{&quot;playbackMp4s&quot;:{&quot;duration&quot;:9,&quot;permutations&quot;:[{&quot;source&quot;:{&quot;url&quot;:&quot;https://packaged-media.redd.it/135dby29vy8i1/pb/m2-res_480p.mp4&quot;}}]}}">
        </shreddit-player>
        </body></html>
    """.trimIndent()

    @Test
    fun `embed feed keeps only player video posts and decodes metadata`() {
        val items = parseRedditEmbedFeed(feedHtml, "Slovakia")
        assertEquals(1, items.size)
        val item = items.single()
        assertEquals("https://www.reddit.com/r/Slovakia/comments/abc123/test_video/", item.pageUrl)
        assertEquals("Test video title", item.title)
        assertEquals("u/SomeUser", item.creator)
        assertEquals(9, item.durationSec)
        assertEquals("REDDIT", item.source)
        assertTrue(item.thumbnailUrl.startsWith("https://external-preview.redd.it/p.jpg?format=pjpg&auto=webp"))
    }

    @Test
    fun `embed post parses HLS player URL title author duration and nsfw`() {
        val post = parseRedditEmbedPost(postHtml)
        assertNotNull(post)
        post!!
        assertEquals("abc123", post.postId)
        assertEquals("Slovakia", post.subreddit)
        assertEquals("Test video title", post.title)
        assertEquals("SomeUser", post.author)
        assertEquals(9, post.durationSec)
        assertEquals("https://cf.v.redd.it/135dby29vy8i1/HLSPlaylist.m3u8?a=1&b=2", post.streamUrl)
        assertFalse(post.nsfw)
    }

    @Test
    fun `embed feed keeps over18 flagged posts on non-nsfw subreddits`() {
        val html = """
            <div id="embed-feed-post-t3_over180">
            <faceplate-tracker data-postdata="{&quot;id&quot;:&quot;t3_over180&quot;,&quot;over_18&quot;:true,&quot;url&quot;:&quot;https://www.reddit.com/r/gardening/comments/over180/nsfw_clip/&quot;,&quot;created_timestamp&quot;:1797882340662,&quot;type&quot;:&quot;multi_media&quot;,&quot;promoted&quot;:false}">
            <span data-testid="user-name">SomeUser</span>
            <div data-testid="post-title">Flagged clip</div>
            <shreddit-player src="https://cf.v.redd.it/abc/HLSPlaylist.m3u8" poster="https://external-preview.redd.it/p.jpg"></shreddit-player>
            </div>
            <div id="embed-feed-post-t3_safe1">
            <faceplate-tracker data-postdata="{&quot;id&quot;:&quot;t3_safe1&quot;,&quot;over_18&quot;:false,&quot;url&quot;:&quot;https://www.reddit.com/r/gardening/comments/safe1/safe_clip/&quot;,&quot;created_timestamp&quot;:1797882340662,&quot;type&quot;:&quot;multi_media&quot;,&quot;promoted&quot;:false}">
            <span data-testid="user-name">Other</span>
            <div data-testid="post-title">Safe clip</div>
            <shreddit-player src="https://cf.v.redd.it/def/HLSPlaylist.m3u8" poster="https://external-preview.redd.it/q.jpg"></shreddit-player>
            </div>
        """.trimIndent()
        val items = parseRedditEmbedFeed(html, "gardening")
        assertEquals(2, items.size)
        val flagged = items.first { it.pageUrl.contains("/over180/") }
        assertTrue(flagged.isNsfw)
        val safe = items.first { it.pageUrl.contains("/safe1/") }
        assertFalse(safe.isNsfw)
        val visible = RedditNsfwPolicy.filterRedditBatch(items, hideRedditNsfw = true)
        assertEquals(1, visible.size)
        assertEquals(safe.pageUrl, visible.single().pageUrl)
        // Off mode keeps NSFW within the 1-in-7 ratio cap (need >=7 Reddit rows).
        val withSafeRows = items + (1..6).map { index ->
            safe.copy(
                pageUrl = "https://www.reddit.com/r/gardening/comments/safe$index/clip/",
            )
        }
        val allowed = RedditNsfwPolicy.filterRedditBatch(withSafeRows, hideRedditNsfw = false)
        assertEquals(withSafeRows.size, allowed.size)
        assertEquals(1, allowed.count { RedditNsfwPolicy.isNsfw(it) })
    }

    @Test
    fun `embed feed rejects shell pages and post refs extractor dedupes`() {
        assertTrue(parseRedditEmbedFeed("<html><title>Reddit</title></html>", "Slovakia").isEmpty())
        val refs = extractRedditPostRefs(
            """<a href="https://www.reddit.com/r/Slovakia/comments/abc123/x/">a</a>
               <a href="https://reddit.com/r/slovakiamemes/comments/def456/y/">b</a>
               <a href="https://www.reddit.com/r/Slovakia/comments/abc123/dup/">dup</a>""",
        )
        assertEquals(listOf("Slovakia" to "abc123", "slovakiamemes" to "def456"), refs)
    }
}
