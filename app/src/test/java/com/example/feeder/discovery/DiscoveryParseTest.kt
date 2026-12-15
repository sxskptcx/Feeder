package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the discovery JSON parsers (pure functions, captured
 * payloads from the real endpoints). These verify that each platform's
 * response shape maps to clean FeedItem page URLs + metadata.
 */
class DiscoveryParseTest {

    @Test
    fun `invidious search maps video entries only`() {
        val body = """
            [
              {"type":"video","videoId":"aqz-KE-bpKQ","title":"Big Buck Bunny","author":"Blender","lengthSeconds":596,"viewCount":9000000,"videoThumbnails":[{"quality":"medium","url":"https://i.ytimg.com/vi/aqz-KE-bpKQ/mq.jpg"}]},
              {"type":"channel","author":"SomeChannel"},
              {"type":"video","videoId":"dQw4w9WgXcQ","title":"Doc","author":"Docs","lengthSeconds":7200,"viewCount":42,"videoThumbnails":[]}
            ]
        """.trimIndent()
        val items = parseInvidiousVideoArray(body)
        assertEquals(2, items.size)
        val first = items[0]
        assertEquals("YOUTUBE", first.source)
        assertEquals("https://www.youtube.com/watch?v=aqz-KE-bpKQ", first.pageUrl)
        assertEquals("Big Buck Bunny", first.title)
        assertEquals("Blender", first.creator)
        assertEquals(596, first.durationSec)
        assertEquals(9_000_000L, first.viewCount)
        assertTrue(first.thumbnailUrl.startsWith("https://"))
        assertEquals(7200, items[1].durationSec)
    }

    @Test
    fun `arctic shift keeps only video posts`() {
        val body = """
            {"data":[
              {"permalink":"/r/nextfuckinglevel/comments/1yds5zn/one_of_the_best_shots/","title":"Best shot","author":"bob","score":50234,"is_video":true,"thumbnail":"https://b.thumbs.redditmedia.com/x.jpg","media":{"reddit_video":{"duration":24,"hls_url":"https://v.redd.it/x/HLSPlaylist.m3u8"}}},
              {"permalink":"/r/AskReddit/comments/abc/text_post/","title":"Text post","author":"amy","score":10,"is_video":false}
            ]}
        """.trimIndent()
        val items = parseArcticShiftPosts(body)
        assertEquals(1, items.size)
        val post = items[0]
        assertEquals("REDDIT", post.source)
        assertEquals(
            "https://www.reddit.com/r/nextfuckinglevel/comments/1yds5zn/one_of_the_best_shots/",
            post.pageUrl,
        )
        assertEquals("u/bob", post.creator)
        assertEquals(24, post.durationSec)
        assertEquals(50234L, post.viewCount)
    }

    @Test
    fun `syndication timeline keeps only tweets with video media`() {
        val body = """
            {"body":{"items":[
              {"id_str":"2104595426099728734","text":"Starship reentering","favorite_count":9000,
               "user":{"screen_name":"SpaceX","name":"SpaceX"},
               "mediaDetails":[
                 {"type":"photo","media_url_https":"https://pbs.twimg.com/p.jpg"},
                 {"type":"video","media_url_https":"https://pbs.twimg.com/v.jpg","video_info":{"duration_millis":9516}}
               ]},
              {"id_str":"111","text":"text only tweet","user":{"screen_name":"SpaceX"}}
            ]}}
        """.trimIndent()
        val items = parseSyndicationTimeline(body)
        assertEquals(1, items.size)
        val tweet = items[0]
        assertEquals("X", tweet.source)
        assertEquals("https://x.com/SpaceX/status/2104595426099728734", tweet.pageUrl)
        assertEquals("@SpaceX", tweet.creator)
        assertEquals(9, tweet.durationSec) // 9516 ms -> 9 s
        assertEquals(9000L, tweet.viewCount)
    }

    @Test
    fun `tikwm search maps videos and rejects error codes`() {
        val ok = """
            {"code":0,"data":[
              {"video_id":"7332342275151760642","title":"Summer","cover":"https://cdn.tikwm.com/c.jpg","play_count":80000000,"duration":30,"author":{"unique_id":"looooooooch","nickname":"Loch"}}
            ]}
        """.trimIndent()
        val items = parseTikwmSearch(ok)
        assertEquals(1, items.size)
        val v = items[0]
        assertEquals("TIKTOK", v.source)
        assertEquals("https://www.tiktok.com/@looooooooch/video/7332342275151760642", v.pageUrl)
        assertEquals("@looooooooch", v.creator)
        assertEquals(30, v.durationSec)
        assertEquals(80000000L, v.viewCount)

        val err = """{"code":-1,"msg":"rate limited"}"""
        assertTrue(parseTikwmSearch(err).isEmpty())
    }

    @Test
    fun `syndication next-data html variant parses video tweets`() {
        val tweetJson = """
            {"props":{"pageProps":{"timeline":{"entries":[
              {"type":"tweet","content":{"tweet":{
                "id_str":"2132163081526493577",
                "full_text":"Close look at the launch pad",
                "favorite_count":5300,
                "user":{"screen_name":"NASA"},
                "extended_entities":{"media":[
                  {"type":"video","media_url_https":"https://pbs.twimg.com/v.jpg","video_info":{"duration_millis":12000}}
                ]}
              }}},
              {"type":"tweet","content":{"tweet":{
                "id_str":"2130037478379663637","full_text":"Seven images","user":{"screen_name":"NASA"},
                "entities":{"media":[{"type":"photo","media_url_https":"https://pbs.twimg.com/p.jpg"}]}
              }}}
            ]}}}}
        """.trimIndent()
        val html = """<html><head></head><body><script id="__NEXT_DATA__" type="application/json">$tweetJson</script></body></html>"""
        val items = parseSyndicationTimeline(html)
        assertEquals(1, items.size)
        val t = items[0]
        assertEquals("X", t.source)
        assertEquals("https://x.com/NASA/status/2132163081526493577", t.pageUrl)
        assertEquals("@NASA", t.creator)
        assertEquals(12, t.durationSec)
        assertEquals(5300L, t.viewCount)
        assertEquals("Close look at the launch pad", t.title)
    }

    @Test
    fun `duckduckgo lite reel links are extracted`() {
        val html = """
            <a class="result-link" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fwww.instagram.com%2Freel%2FDfrnryxvGcK%2F">reel</a>
            <a href="https://www.instagram.com/reel/DfuetMrCEud/">x</a>
            <a href="https://www.instagram.com/reel/DfrnryxvGcK/">dup</a>
            <a href="https://example.com/reel/nope">not ig host in path ok but regex still matches path</a>
        """.trimIndent()
        val items = parseDuckDuckGoReelLinks(html, 10)
        assertEquals(2, items.size)
        assertTrue(items.all { it.source == "INSTAGRAM" })
        val urls = items.map { it.pageUrl }.toSet()
        assertTrue(urls.contains("https://www.instagram.com/reel/DfrnryxvGcK/"))
        assertTrue(urls.contains("https://www.instagram.com/reel/DfuetMrCEud/"))
    }

    @Test
    fun `flat playlist rebuilds tiktok url from uploader_url and id`() {
        val body = """
            {"entries":[
              {"id":"7719178386123312398","extractor":"TikTok","uploader":"nasa","uploader_url":"https://www.tiktok.com/@nasa","title":"Mars","duration":21,"view_count":900000},
              {"webpage_url":"https://example.com/x","id":"1"}
            ]}
        """.trimIndent()
        val items = parseFlatPlaylist(body)
        assertEquals(1, items.size)
        assertEquals("TIKTOK", items[0].source)
        assertEquals("https://www.tiktok.com/@nasa/video/7719178386123312398", items[0].pageUrl)
        assertEquals(21, items[0].durationSec)
        assertEquals(900000L, items[0].viewCount)
    }

    @Test
    fun `flat playlist maps entries and skips unsupported urls`() {
        val body = """
            {"entries":[
              {"webpage_url":"https://www.instagram.com/reel/DJ4MEPMsSH7/","title":"Reel","uploader":"natgeo","duration":15,"view_count":1234,"thumbnail":"https://scontent.cdn/t.jpg"},
              {"url":"https://www.tiktok.com/@someone/video/123","title":"TT","uploader":"someone","duration":9},
              {"webpage_url":"https://example.com/not-a-platform","title":"nope"}
            ]}
        """.trimIndent()
        val items = parseFlatPlaylist(body)
        assertEquals(2, items.size)
        assertEquals("INSTAGRAM", items[0].source)
        assertEquals("https://www.instagram.com/reel/DJ4MEPMsSH7/", items[0].pageUrl)
        assertEquals(15, items[0].durationSec)
        assertEquals("TIKTOK", items[1].source)
        assertEquals("https://www.tiktok.com/@someone/video/123", items[1].pageUrl)
    }
}
