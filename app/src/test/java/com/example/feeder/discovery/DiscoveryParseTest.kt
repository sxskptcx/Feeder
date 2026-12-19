package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
              {"type":"video","videoId":"aqz-KE-bpKQ","title":"Big Buck Bunny","author":"Blender","lengthSeconds":596,"viewCount":9000000,"description":"A giant rabbit short.","videoThumbnails":[{"quality":"medium","url":"https://i.ytimg.com/vi/aqz-KE-bpKQ/mq.jpg"}]},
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
        assertEquals("A giant rabbit short.", first.description)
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
        assertEquals(0L, post.viewCount)
        assertEquals(50234L, post.likeCount)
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
        assertEquals(0L, tweet.viewCount)
        assertEquals(9000L, tweet.likeCount)
    }

    @Test
    fun `tikwm search maps videos and rejects error codes`() {
        val ok = """
            {"code":0,"data":[
              {"video_id":"7332342275151760642","title":"Summer","cover":"https://cdn.tikwm.com/c.jpg","play_count":80000000,"digg_count":1234567,"duration":30,"author":{"unique_id":"looooooooch","nickname":"Loch"}}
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
        assertEquals(1234567L, v.likeCount)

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
        assertEquals(5300L, t.likeCount)
        assertEquals("Close look at the launch pad", t.title)
    }

    @Test
    fun `syndication real embed shape uses id_str and extended entities video`() {
        val tweetJson = """
            {"props":{"pageProps":{"timeline":{"entries":[
              {"type":"tweet","entry_id":"tweet-2132551060375933140","content":{"tweet":{
                "id":0,"id_str":"2132551060375933140","full_text":"Launch replay",
                "favorite_count":12593,"user":{"screen_name":"SpaceX"},
                "entities":{"media":[{"type":"video","media_url_https":"https://pbs.twimg.com/v.jpg"}]},
                "extended_entities":{"media":[
                  {"type":"video","media_url_https":"https://pbs.twimg.com/v.jpg","video_info":{"duration_millis":9516}}
                ]}
              }}},
              {"type":"tweet","entry_id":"tweet-999","content":{"tweet":{
                "id":0,"id_str":"0","permalink":"NASA/status/999","full_text":"No user object",
                "extended_entities":{"media":[
                  {"type":"video","media_url_https":"https://pbs.twimg.com/v2.jpg"}
                ]}
              }}}
            ]}}}}
        """.trimIndent()
        val html = """<html><body><script id="__NEXT_DATA__" type="application/json">$tweetJson</script></body></html>"""
        val items = parseSyndicationTimeline(html)
        assertEquals(2, items.size)
        assertEquals("https://x.com/SpaceX/status/2132551060375933140", items[0].pageUrl)
        assertEquals("https://x.com/NASA/status/999", items[1].pageUrl)
    }

    @Test
    fun `arctic shift treats explicit null fields as absent not removed`() {
        val body = """
            {"data":[
              {"permalink":"/r/a/comments/ok/live/","title":"Has null removal","author":"bob",
               "score":5,"removed_by_category":null,"is_video":true,
               "media":{"reddit_video":{"duration":8,"fallback_url":"https://v.redd.it/y/CMAF_720.mp4"}}},
              {"permalink":"/r/a/comments/nullmedia/","title":"Null media","author":"amy",
               "score":9,"removed_by_category":null,"is_video":true,"media":null}
            ]}
        """.trimIndent()
        val items = parseArcticShiftPosts(body)
        assertEquals(1, items.size)
        assertEquals("Has null removal", items[0].title)
    }

    @Test
    fun `syndication tolerates reordered script attributes and empty mediaDetails`() {
        val tweetJson = """
            {"props":{"pageProps":{"timeline":{"entries":[
              {"type":"tweet","entry_id":"tweet-123","content":{"tweet":{
                "id":0,"id_str":"0","full_text":"Fallback media","permalink":"NASA/status/123",
                "mediaDetails":[],
                "extended_entities":{"media":[
                  {"type":"video","media_url_https":"https://pbs.twimg.com/v.jpg","video_info":{"duration_millis":5000}}
                ]}
              }}}
            ]}}}}
        """.trimIndent()
        val html = """<html><body><script type="application/json" id='__NEXT_DATA__'>$tweetJson</script></body></html>"""
        val items = parseSyndicationTimeline(html)
        assertEquals(1, items.size)
        assertEquals("https://x.com/NASA/status/123", items[0].pageUrl)
        assertEquals(5, items[0].durationSec)
    }

    @Test
    fun `instagram links are extracted in every post shape`() {
        val html = """
            <a class="result-link" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fwww.instagram.com%2Freel%2FDfrnryxvGcK%2F">reel</a>
            <a href="https://www.instagram.com/reel/DfuetMrCEud/">x</a>
            <a href="https://www.instagram.com/p/C65aP5srgwn/">post</a>
            <a href="https://www.instagram.com/tv/AbCdEf/">igtv</a>
            <a href="https://www.instagram.com/reel/DfrnryxvGcK/">dup</a>
        """.trimIndent()
        val items = parseInstagramLinks(html, 10)
        assertEquals(4, items.size)
        assertTrue(items.all { it.source == "INSTAGRAM" })
        // Reels fill the batch before /p/ and /tv/ posts.
        assertEquals("https://www.instagram.com/reel/DfuetMrCEud/", items[0].pageUrl)
        val urls = items.map { it.pageUrl }.toSet()
        assertTrue(urls.contains("https://www.instagram.com/reel/DfuetMrCEud/"))
        assertTrue(urls.contains("https://www.instagram.com/p/C65aP5srgwn/"))
        assertTrue(urls.contains("https://www.instagram.com/tv/AbCdEf/"))
    }

    @Test
    fun `flat playlist rebuilds tiktok url from uploader_url and id`() {
        val body = """
            {"entries":[
              {"id":"7719178386123312398","extractor":"TikTok","uploader":"nasa","uploader_url":"https://www.tiktok.com/@nasa","title":"Mars","duration":21,"view_count":900000,"like_count":45000,"description":"  Mars landing recap  "},
              {"webpage_url":"https://example.com/x","id":"1"}
            ]}
        """.trimIndent()
        val items = parseFlatPlaylist(body)
        assertEquals(1, items.size)
        assertEquals("TIKTOK", items[0].source)
        assertEquals("https://www.tiktok.com/@nasa/video/7719178386123312398", items[0].pageUrl)
        assertEquals(21, items[0].durationSec)
        assertEquals(900000L, items[0].viewCount)
        assertEquals(45000L, items[0].likeCount)
        assertEquals("Mars landing recap", items[0].description)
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

    @Test
    fun `arctic shift requires real playable reddit video media`() {
        val body = """
            {"data":[
              {"permalink":"/r/a/comments/ok/fallback/","title":"Fallback only","author":"bob","score":5,"is_video":true,
               "media":{"reddit_video":{"duration":12,"fallback_url":"https://v.redd.it/x/CMAF_720.mp4"}}},
              {"permalink":"/r/a/comments/no_video_media/","title":"Flag only","author":"amy","score":99,"is_video":true,"media":null},
              {"permalink":"/r/a/comments/no_urls/","title":"Empty rv","author":"ann","score":10,"is_video":true,
               "media":{"reddit_video":{"duration":0}}},
              {"permalink":"/r/a/comments/removed/","title":"Removed","author":"rem","score":3,"is_video":true,
               "removed_by_category":"moderator","media":{"reddit_video":{"hls_url":"https://v.redd.it/r/HLSPlaylist.m3u8"}}},
              {"permalink":"/r/a/comments/deleted/","title":"[removed]","author":"del","score":3,"is_video":true,
               "media":{"reddit_video":{"hls_url":"https://v.redd.it/d/HLSPlaylist.m3u8"}}},
              {"permalink":"not-a-reddit-permalink","title":"Bad link","author":"x","score":3,"is_video":true,
               "media":{"reddit_video":{"hls_url":"https://v.redd.it/b/HLSPlaylist.m3u8"}}}
            ]}
        """.trimIndent()
        val items = parseArcticShiftPosts(body)
        assertEquals(1, items.size)
        assertEquals("Fallback only", items[0].title)
        assertEquals(12, items[0].durationSec)
    }

    @Test
    fun `invidious skips live premium paid and malformed entries`() {
        val body = """
            [
              {"type":"video","videoId":"aqz-KE-bpKQ","title":"Good","author":"A","lengthSeconds":60},
              {"type":"video","videoId":"dQw4w9WgXcQ","title":"Live","author":"B","liveNow":true},
              {"type":"video","videoId":"aaaaaaaaaaa","title":"Paid","author":"C","paid":true},
              {"type":"video","videoId":"bbbbbbbbbbb","title":"Premium","author":"D","premium":true},
              {"type":"video","videoId":"not11chars","title":"Bad id","author":"E"}
            ]
        """.trimIndent()
        val items = parseInvidiousVideoArray(body)
        assertEquals(1, items.size)
        assertEquals("https://www.youtube.com/watch?v=aqz-KE-bpKQ", items[0].pageUrl)
    }

    @Test
    fun `extracts normalized deduped tweet urls from search html`() {
        val html = """
            <a href="https://x.com/SpaceX/status/2104595426099728734">one</a>
            <a href="https://twitter.com/SpaceX/status/2104595426099728734">dup</a>
            <a href="https://www.x.com/NASA/status/1234567890123456789">two</a>
            <a href="https://x.com/i/status/999">too short</a>
            <a href="https://example.com/SpaceX/status/123">other host</a>
        """.trimIndent()
        assertEquals(
            listOf(
                "https://x.com/SpaceX/status/2104595426099728734",
                "https://x.com/NASA/status/1234567890123456789",
            ),
            extractTweetUrls(html),
        )
        assertTrue(extractTweetUrls("").isEmpty())
        assertTrue(extractTweetUrls("<html>no tweets</html>").isEmpty())
    }

    @Test
    fun `parses a fxtwitter video tweet and rejects the rest`() {
        val json = """{"code":200,"tweet":{"url":"https://x.com/a/status/1","text":"A dog and a cat","author":{"screen_name":"someone"},"media":{"videos":[{"url":"https://video.twimg.com/x.mp4","thumbnail_url":"https://pbs.twimg.com/t.jpg","duration":12.5}]}}}"""
        val item = parseFxTwitterPost(json, "https://x.com/fallback/status/1")
        assertTrue(item != null)
        assertEquals("X", item!!.source)
        assertEquals("@someone", item.creator)
        assertEquals(12, item.durationSec)
        assertEquals("https://x.com/a/status/1", item.pageUrl)
        assertTrue(parseFxTwitterPost("""{"code":404}""", "x") == null)
        assertTrue(parseFxTwitterPost("not json", "x") == null)
    }

    @Test
    fun `extracts literal and percent-encoded tiktok urls`() {
        val html = """
            <a href="https://www.tiktok.com/@minecraft/video/7418621174009105694">a</a>
            <a href="https://www.tiktok.com/@minecraft/video/7418621174009105694">dup</a>
            <a href="https://search.brave.com/redirect?u=https%3A%2F%2Fwww.tiktok.com%2F%40colonallive%2Fvideo%2F7370397033221442859">r</a>
            <a href="https://www.tiktok.com/@x/video/123">too short</a>
            <a href="https://example.com/@x/video/1234567890123456789">other host</a>
        """.trimIndent()
        assertEquals(
            listOf(
                "https://www.tiktok.com/@minecraft/video/7418621174009105694",
                "https://www.tiktok.com/@colonallive/video/7370397033221442859",
            ),
            extractTikTokUrls(html),
        )
        assertTrue(extractTikTokUrls("").isEmpty())
    }

    @Test
    fun `extracts brave go wrappers without decoding them`() {
        val html = """
            <a href="https://search.brave.com/go/v1/AbC-123_x">a</a>
            <a href="/go/v1/AbC-123_x">dup</a>
            <a href="/go/v1/Zz9">query</a>
            <a href="https://example.com/go/v1/nope">other</a>
        """.trimIndent()
        assertEquals(
            listOf(
                "https://search.brave.com/go/v1/AbC-123_x",
                "https://search.brave.com/go/v1/Zz9",
            ),
            extractBraveGoLinks(html),
        )
        assertTrue(extractBraveGoLinks("").isEmpty())
    }

    @Test
    fun `normalizes a resolved tiktok location and rejects other destinations`() {
        assertEquals(
            "https://www.tiktok.com/@nasa/video/7675478347278863629",
            tiktokVideoUrl("https://www.tiktok.com/@nasa/video/7675478347278863629?is_from_webapp=1"),
        )
        assertEquals(
            "https://www.tiktok.com/@minecraft/video/7418621174009105694",
            tiktokVideoUrl("https://m.tiktok.com/@minecraft/video/7418621174009105694"),
        )
        // Real /go/v1 destinations from the Brave probe: ads and scraper pages.
        assertNull(tiktokVideoUrl("https://socq.ai/apis/tiktok/videos"))
        assertNull(tiktokVideoUrl("https://apify.com/steadyfetch/tiktok-comments-scraper"))
        // A creator page is not a video.
        assertNull(tiktokVideoUrl("https://www.tiktok.com/@nasa"))
        assertNull(tiktokVideoUrl(""))
    }

    @Test
    fun `searchable query filters chaos entries`() {
        assertTrue(isSearchableQuery("minecraft castle"))
        assertTrue(isSearchableQuery("1990s television"))
        assertTrue(!isSearchableQuery("🐢"))
        assertTrue(!isSearchableQuery("# z"))
        assertTrue(!isSearchableQuery("a a"))
        assertTrue(!isSearchableQuery("123 !"))
        assertTrue(!isSearchableQuery(""))
    }

    @Test
    fun `batch execute answer yields the original url`() {
        val body = """)]}'

            87
            [["wrb.fr","Fbv4je","[\"garturlres\",\"https://x.com/notch\",1]",null,null,null,"generic"]]"""
        assertEquals("https://x.com/notch", parseBatchExecuteUrl(body))
        assertNull(parseBatchExecuteUrl("no marker"))
        assertNull(parseBatchExecuteUrl("""["garturlres","https://news.google.com/rss"]"""))
    }

    @Test
    fun `extracts tiktok urls from wayback cdx rows`() {
        val cdx = """
            com,tiktok)/@nasa/video/7665358680627399966?_r=1&_t=zs-99 20261009080617 https://www.tiktok.com/@nasa/video/7665358680627399966?_r=1&_t=ZS-99 text/html 200 ABC 83817
            com,tiktok)/@nasa/video/7665725247332601118 20260730131206 https://www.tiktok.com/@nasa/video/7665725247332601118 text/html 200 DEF 92193
        """.trimIndent()
        assertEquals(
            listOf(
                "https://www.tiktok.com/@nasa/video/7665358680627399966",
                "https://www.tiktok.com/@nasa/video/7665725247332601118",
            ),
            extractTikTokUrls(cdx),
        )
    }

    @Test
    fun `google news rss links are extracted`() {
        val rss = """
            <rss><channel>
            <item><title>a</title><link>https://news.google.com/rss/articles/ABC123?oc=5</link></item>
            <item><title>b</title><link>https://news.google.com/rss/articles/DEF456</link></item>
            <item><title>dup</title><link>https://news.google.com/rss/articles/ABC123?oc=5</link></item>
            <item><title>c</title><link>https://example.com/x</link></item>
            </channel></rss>
        """.trimIndent()
        assertEquals(
            listOf(
                "https://news.google.com/rss/articles/ABC123?oc=5",
                "https://news.google.com/rss/articles/DEF456",
            ),
            parseGoogleNewsLinks(rss),
        )
        assertTrue(parseGoogleNewsLinks("").isEmpty())
    }

    @Test
    fun `google news decode request is sanitized`() {
        val freq = googleNewsDecodeFreq("""AB"C_D-E""", "12345", """sg_'x""")
        assertTrue(freq.startsWith("""[[["Fbv4je","""))
        assertTrue(freq.contains("ABC_D-E"))
        assertTrue(freq.contains("12345"))
        assertTrue(freq.contains("sg_x"))
        assertTrue(!freq.contains("""AB"C"""))
    }

    @Test
    fun `google news batch decode request carries multiple sanitized entries`() {
        val articles = listOf(
            GoogleNewsArticle("""AB"C_D""", "12345", """sg_'x"""),
            GoogleNewsArticle("DEF-456", "67890", "sig_y"),
        )
        val freq = googleNewsDecodeBatchFreq(articles)
        assertTrue(freq.startsWith("""[[["Fbv4je","""))
        assertTrue(freq.contains("""],["Fbv4je","""))
        assertTrue(freq.contains("ABC_D"))
        assertTrue(freq.contains("DEF-456"))
        assertTrue(freq.contains("12345"))
        assertTrue(freq.contains("67890"))
        assertTrue(freq.contains("sg_x"))
        assertTrue(freq.contains("sig_y"))
        assertTrue(!freq.contains("""AB"C"""))
        assertEquals("[]", googleNewsDecodeBatchFreq(emptyList()))
    }

    @Test
    fun `google news article signature attributes are parsed`() {
        val html = """
            <html><body><div data-n-a-id="CBMiABC" data-n-a-ts="1797678758"
            data-n-a-sg="AcrgZTDwVK-nakkIRk2Er8jB3iKi"></div></body></html>
        """.trimIndent()
        val article = parseGoogleNewsArticle(html, "LINK_ID")
        assertEquals("LINK_ID", article?.articleId)
        assertEquals("1797678758", article?.timestamp)
        assertEquals("AcrgZTDwVK-nakkIRk2Er8jB3iKi", article?.signature)
        assertEquals("CBMiABC", parseGoogleNewsArticle(html)?.articleId)
        assertNull(parseGoogleNewsArticle("<html>no attrs</html>"))
        assertEquals(
            "CBMiYkFVX3lxTFBB",
            googleNewsArticleId("https://news.google.com/rss/articles/CBMiYkFVX3lxTFBB?oc=5"),
        )
        assertNull(googleNewsArticleId("https://example.com/x"))
    }

    @Test
    fun `batch execute answer yields all decoded urls in order`() {
        val body = """)]}'

            [["wrb.fr","Fbv4je","[\"garturlres\",\"https://x.com/ScienceMagazine/status/2133639687965466953\",1]",null,null,null,""],["wrb.fr","Fbv4je","[\"garturlres\",\"https:\/\/x.com\/AnthropicAI\/status\/2133613477864284239\",1]",null,null,null,""],["wrb.fr","Fbv4je","[\"garturlres\",\"https://news.google.com/rss/articles/x\",1]",null,null,null,""],["di",12]]"""
        assertEquals(
            listOf(
                "https://x.com/ScienceMagazine/status/2133639687965466953",
                "https://x.com/AnthropicAI/status/2133613477864284239",
            ),
            parseBatchExecuteUrls(body),
        )
        assertEquals(
            "https://x.com/ScienceMagazine/status/2133639687965466953",
            parseBatchExecuteUrl(body),
        )
        assertTrue(parseBatchExecuteUrls("no marker").isEmpty())
    }

    @Test
    fun `fxtwitter api url only rewrites the x status host`() {
        assertEquals(
            "https://api.fxtwitter.com/NASA/status/1234567890123456789",
            fxTwitterApiUrl("https://x.com/NASA/status/1234567890123456789"),
        )
        assertEquals("https://example.com/x", fxTwitterApiUrl("https://example.com/x"))
    }
}
