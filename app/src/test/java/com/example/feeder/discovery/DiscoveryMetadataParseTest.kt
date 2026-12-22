package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryMetadataParseTest {

    @Test
    fun `arctic shift parser reads over_18 and ai flags`() {
        val body = """
            {"data":[
              {"id":"a1","subreddit":"nature","permalink":"/r/nature/comments/a1/clean/",
               "title":"Clean clip","author":"bob","score":12,"over_18":false,
               "created_utc":1797500000,
               "media":{"reddit_video":{"duration":12,"fallback_url":"https://v.redd.it/a1/CMAF_720.mp4"}}},
              {"id":"a2","subreddit":"gonewild","permalink":"/r/gonewild/comments/a2/nsfw/",
               "title":"NSFW clip","author":"eve","score":99,"over_18":true,
               "created_utc":1797490000,
               "media":{"reddit_video":{"duration":9,"fallback_url":"https://v.redd.it/a2/CMAF_720.mp4"}}},
              {"id":"a3","subreddit":"nature","permalink":"/r/nature/comments/a3/ai/",
               "title":"Made with AI","author":"amy","score":44,"over_18":false,
               "is_ai_generated":true,"created_utc":1797480000,
               "media":{"reddit_video":{"duration":8,"fallback_url":"https://v.redd.it/a3/CMAF_720.mp4"}}}
            ]}
        """.trimIndent()
        val items = parseArcticShiftPosts(body)
        assertEquals(3, items.size)
        val clean = items[0]
        assertFalse(clean.isNsfw)
        assertFalse(clean.isAiGenerated)
        assertEquals(1797500000_000L, clean.publishedAt)
        assertTrue(items[1].isNsfw)
        assertTrue(items[2].isAiGenerated)
        assertFalse(items[2].isNsfw)
    }

    @Test
    fun `embed feed marks nsfw and ai metadata`() {
        val html = """
            <div id="embed-feed-post-t3_abc123">
            <faceplate-tracker data-postdata="{&quot;id&quot;:&quot;t3_abc123&quot;,&quot;nsfw&quot;:true,&quot;subreddit_over_18&quot;:true,&quot;url&quot;:&quot;https://www.reddit.com/r/gonewild/comments/abc123/test/&quot;,&quot;created_timestamp&quot;:1797882340662,&quot;is_ai_generated&quot;:true,&quot;promoted&quot;:false}">
            <span data-testid="user-name">SomeUser</span>
            <div data-testid="post-title">Test video title</div>
            <shreddit-player src="https://cf.v.redd.it/x/HLSPlaylist.m3u8" poster="https://p.jpg">
            </shreddit-player>
            </div>
        """.trimIndent()
        val items = parseRedditEmbedFeed(html, "gonewild")
        assertEquals(1, items.size)
        val item = items.single()
        assertTrue(item.isNsfw)
        assertTrue(item.isAiGenerated)
        assertEquals(1797882340662L, item.publishedAt)
    }

    @Test
    fun `x vx fx and syndication parsers populate real timestamps only when present`() {
        val vx = """
            {"tweetID":"123","tweetURL":"https://x.com/a/status/123","text":"Clip",
             "author_screen_name":"a","created_timestamp":1797552000,
             "media_extended":[{"url":"https://video.twimg.com/x.mp4","type":"video","thumbnail_url":"https://p.jpg"}]}
        """.trimIndent()
        val vxItem = parseVxTwitterPost(vx)
        assertNotNull(vxItem)
        assertEquals(1_797_552_000_000L, vxItem!!.publishedAt)

        val vxIso = """
            {"tweetURL":"https://x.com/a/status/124","text":"Clip",
             "author_screen_name":"a","created_at":"2026-12-18T12:00:00Z",
             "media_extended":[{"url":"https://video.twimg.com/x2.mp4","type":"video"}]}
        """.trimIndent()
        assertEquals(1_797_595_200_000L, parseVxTwitterPost(vxIso)!!.publishedAt)

        val fxV2 = """
            {"status":{"text":"Clip","url":"https://x.com/a/status/125",
             "created_at":"2026-12-18T12:00:00Z",
             "author":{"screen_name":"a"},
             "media":{"videos":[{"url":"https://video.twimg.com/x.mp4","duration":12}]}}}
        """.trimIndent()
        val fxItem = parseFxTwitterPost(fxV2)
        assertNotNull(fxItem)
        assertEquals(1_797_595_200_000L, fxItem!!.publishedAt)

        val syn = """
            {"id_str":"126","text":"Clip","created_at":"2026-12-18T12:00:00Z",
             "user":{"screen_name":"a"},
             "mediaDetails":[{"media_url_https":"https://p.jpg",
               "video_info":{"variants":[{"url":"https://video.twimg.com/x.mp4","bitrate":832000}]}}]}
        """.trimIndent()
        assertEquals(1_797_595_200_000L, parseXSyndication(syn)!!.publishedAt)

        val missing = """
            {"tweetURL":"https://x.com/a/status/127","text":"Clip","author_screen_name":"a",
             "media_extended":[{"url":"https://video.twimg.com/x.mp4","type":"video"}]}
        """.trimIndent()
        assertEquals(0L, parseVxTwitterPost(missing)!!.publishedAt)
    }

    @Test
    fun `parse timestamp helper accepts seconds milliseconds and iso only`() {
        assertEquals(1_797_552_000_000L, parseTimestampMs("1797552000"))
        assertEquals(1_797_552_000_000L, parseTimestampMs("1797552000000"))
        assertEquals(1_797_595_200_000L, parseTimestampMs("2026-12-18T12:00:00Z"))
        assertEquals(0L, parseTimestampMs(""))
        assertEquals(0L, parseTimestampMs("not-a-date"))
        assertEquals(0L, parseTimestampMs("-5"))
    }
}
