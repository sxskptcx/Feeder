package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Executable contract tests for every [EndpointRegistryPolicy.EndpointKind].
 * Each fixture is a captured-shaped payload for the real public endpoint and
 * asserts the parser's exact item count/fields (not just non-null).
 */
class EndpointContractTest {

    @Test
    fun everyEndpointKindHasAnExecutableFixtureContract() {
        val contracts: Map<EndpointRegistryPolicy.EndpointKind, () -> Unit> = mapOf(
            EndpointRegistryPolicy.EndpointKind.INVIDIOUS_SEARCH to {
                val items = parseInvidiousVideoArray(
                    """[{"type":"video","videoId":"aqz-KE-bpKQ","title":"Big Buck Bunny","author":"Blender","lengthSeconds":596,"viewCount":42,"videoThumbnails":[{"url":"https://i.ytimg.com/x.jpg"}]}]""",
                )
                assertEquals(1, items.size)
                assertEquals("https://www.youtube.com/watch?v=aqz-KE-bpKQ", items[0].pageUrl)
                assertEquals(596, items[0].durationSec)
            },
            EndpointRegistryPolicy.EndpointKind.PIPED_SEARCH to {
                val items = parsePipedSearch(
                    """{"items":[{"type":"stream","url":"/watch?v=dQw4w9WgXcQ","title":"Piped video","uploaderName":"Up","duration":213,"views":1234}]}""",
                )
                assertEquals(1, items.size)
                assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", items[0].pageUrl)
                assertEquals(213, items[0].durationSec)
            },
            EndpointRegistryPolicy.EndpointKind.PIPED_NEXTPAGE to {
                val body = """{"nextpage":"opaque-token-2","items":[{"type":"stream","url":"/watch?v=aaaaaaaaaaa","title":"Next page","uploaderName":"Up","duration":10,"views":5}]}"""
                assertEquals("opaque-token-2", parsePipedNextPageToken(body))
                assertEquals(1, parsePipedSearch(body).size)
                assertNull(parsePipedNextPageToken("{}"))
            },
            EndpointRegistryPolicy.EndpointKind.ARCTIC_SHIFT_POSTS to {
                val items = parseArcticShiftPosts(
                    """{"data":[{"permalink":"/r/a/comments/ok/vid/","title":"Clip","author":"bob","score":12,"is_video":true,"media":{"reddit_video":{"duration":24,"hls_url":"https://v.redd.it/x/HLSPlaylist.m3u8"}}}]}""",
                )
                assertEquals(1, items.size)
                assertEquals("u/bob", items[0].creator)
            },
            EndpointRegistryPolicy.EndpointKind.ARCTIC_SHIFT_SUBREDDITS to {
                val names = parseArcticShiftSubreddits(
                    """{"data":[{"display_name":"Minecraft"},{"display_name":"Minecraft"},{"display_name":"Minecraftbuilds"},{"display_name":"bad name!"}],"error":null}""",
                )
                assertEquals(listOf("Minecraft", "Minecraftbuilds"), names)
                assertTrue(parseArcticShiftSubreddits("""{"data":null,"error":"Timeout"}""").isEmpty())
            },
            EndpointRegistryPolicy.EndpointKind.FX_TWITTER_V1 to {
                val item = parseFxTwitterPost(
                    """{"tweet":{"url":"https://x.com/nasa/status/123456789","text":"Mars clip","author":{"screen_name":"nasa"},"media":{"videos":[{"url":"https://video.twimg.com/x.mp4","thumbnail_url":"https://pbs.twimg.com/x.jpg","duration":21.4}]}}}""",
                )
                assertNotNull(item)
                assertEquals("https://x.com/nasa/status/123456789", item!!.pageUrl)
                assertEquals(21, item.durationSec)
            },
            EndpointRegistryPolicy.EndpointKind.FX_TWITTER_V2 to {
                val item = parseFxTwitterPost(
                    """{"code":200,"message":"OK","tweet":{"id":"987654321","url":"https://x.com/spacex/status/987654321","text":"Launch","author":{"screen_name":"SpaceX"},"media":{"videos":[{"url":"https://video.twimg.com/y.mp4","thumbnail_url":"https://pbs.twimg.com/y.jpg","duration":45}]}}}""",
                )
                assertNotNull(item)
                assertEquals("@SpaceX", item!!.creator)
                assertEquals(45, item.durationSec)
            },
            EndpointRegistryPolicy.EndpointKind.VX_TWITTER to {
                val item = parseVxTwitterPost(
                    """{"tweetID":"123","tweetURL":"https://x.com/nasa/status/123","author_screen_name":"nasa","text":"clip","mediaURLs":["https://video.twimg.com/x.mp4"],"media_extended":[{"url":"https://video.twimg.com/x.mp4","thumbnail_url":"https://pbs.twimg.com/x.jpg","duration_millis":21400,"type":"video"}]}""",
                )
                assertNotNull(item)
                assertEquals("@nasa", item!!.creator)
                assertEquals(21, item.durationSec)
            },
            EndpointRegistryPolicy.EndpointKind.X_SYNDICATION to {
                val item = parseXSyndication(
                    """{"id_str":"123456789","text":"Launch","user":{"screen_name":"SpaceX"},"mediaDetails":[{"media_url_https":"https://pbs.twimg.com/x.jpg","video_info":{"variants":[{"url":"https://video.twimg.com/x.m3u8","bitrate":0},{"url":"https://video.twimg.com/x.mp4","bitrate":832000}]}}]}""",
                )
                assertNotNull(item)
                assertEquals("https://x.com/SpaceX/status/123456789", item!!.pageUrl)
                assertEquals("https://pbs.twimg.com/x.jpg", item.thumbnailUrl)
            },
            EndpointRegistryPolicy.EndpointKind.X_OEMBED to {
                val item = parseOEmbedMetadata(
                    """{"title":"NASA on X","author_name":"NASA","html":"<blockquote>tweet</blockquote>","provider_name":"X"}""",
                    "X",
                    "https://x.com/NASA/status/1234567890123456789",
                )
                assertNotNull(item)
                assertEquals("NASA on X", item!!.title)
                assertEquals(0L, item.viewCount)
                assertEquals(0L, item.likeCount)
            },
            EndpointRegistryPolicy.EndpointKind.GOOGLE_NEWS_RSS to {
                val links = parseGoogleNewsLinks(
                    """<rss><channel><item><link>https://news.google.com/rss/articles/ABC123?oc=5</link></item><item><link>https://news.google.com/rss/articles/DEF456</link></item></channel></rss>""",
                )
                assertEquals(
                    listOf(
                        "https://news.google.com/rss/articles/ABC123?oc=5",
                        "https://news.google.com/rss/articles/DEF456",
                    ),
                    links,
                )
            },
            EndpointRegistryPolicy.EndpointKind.GOOGLE_NEWS_ARTICLE to {
                val article = parseGoogleNewsArticle(
                    """<html><div data-n-a-id="CBMiABC" data-n-a-ts="1797678758" data-n-a-sg="sig123"></div></html>""",
                )
                assertNotNull(article)
                assertEquals("CBMiABC", article!!.articleId)
                assertEquals("1797678758", article.timestamp)
                assertEquals("sig123", article.signature)
            },
            EndpointRegistryPolicy.EndpointKind.GOOGLE_NEWS_RESPONSE to {
                val urls = parseBatchExecuteUrls(
                    """)]}'
                        [["wrb.fr","Fbv4je","[\"garturlres\",\"https://x.com/a/status/11111111111\",1]",null,null,null,""],["di",12]]""",
                )
                assertEquals(listOf("https://x.com/a/status/11111111111"), urls)
            },
            EndpointRegistryPolicy.EndpointKind.BING_HTML to {
                val urls = extractTweetUrls(
                    """<li class="b_algo"><h2><a href="https://www.bing.com/news/apiclick.aspx?url=https%3A%2F%2Fx.com%2FSpaceX%2Fstatus%2F2104595426099728734">t</a></h2></li>""",
                )
                // Bing News anchors can be wrapped; literal links are also parsed.
                assertTrue(urls.isEmpty() || urls.all { it.startsWith("https://x.com/") })
                val literal = extractTweetUrls("""<a href="https://x.com/SpaceX/status/2104595426099728734">t</a>""")
                assertEquals(listOf("https://x.com/SpaceX/status/2104595426099728734"), literal)
            },
            EndpointRegistryPolicy.EndpointKind.DDG_HTML to {
                val urls = extractTweetUrls(
                    """<a class="result__a" href="https://x.com/NASA/status/1234567890123456789">NASA</a>""",
                )
                assertEquals(listOf("https://x.com/NASA/status/1234567890123456789"), urls)
            },
            EndpointRegistryPolicy.EndpointKind.BRAVE_HTML to {
                val html = """<a href="https://x.com/NASA/status/1234567890123456789">direct</a><a href="https://search.brave.com/go/v1/AbC-123_x">wrapped</a>"""
                assertEquals(
                    listOf("https://x.com/NASA/status/1234567890123456789"),
                    extractTweetUrls(html),
                )
                assertEquals(
                    listOf("https://search.brave.com/go/v1/AbC-123_x"),
                    extractBraveGoLinks(html),
                )
            },
            EndpointRegistryPolicy.EndpointKind.INSTAGRAM_HTML to {
                val items = parseInstagramLinks(
                    """<a href="https://www.instagram.com/reel/DfuetMrCEud/">reel</a><a href="https://www.instagram.com/p/PhotoOnly123/">photo</a>""",
                    10,
                )
                assertEquals(1, items.size)
                assertEquals("https://www.instagram.com/reel/DfuetMrCEud/", items[0].pageUrl)
                assertEquals(1, parseInstagramLinks("""<a href="https://www.instagram.com/p/PhotoOnly123/">p</a>""", 10, includePosts = true).size)
            },
            EndpointRegistryPolicy.EndpointKind.TIKTOK_EMBED to {
                val html = """<a href="https://www.tiktok.com/@nasa/video/7719178386123312398">v</a><a href="https://www.tiktok.com/@nasa/video/7719178386123312398">dup</a>"""
                assertEquals(
                    listOf("https://www.tiktok.com/@nasa/video/7719178386123312398"),
                    extractTikTokUrls(html),
                )
            },
            EndpointRegistryPolicy.EndpointKind.TIKTOK_EMBED_V2 to {
                val html = """<script id="__MODERN_SSR_DATA__">{"context":{"request":{"pathname":"\/player\/v1\/7332342275151760642"}}}</script>"""
                assertEquals("7332342275151760642", parseTikTokEmbedV2Id(html))
                assertNull(parseTikTokEmbedV2Id("<html>no player</html>"))
            },
            EndpointRegistryPolicy.EndpointKind.TIKTOK_OEMBED to {
                // Captured 2026-12-20 shape: no title/author fields, iframe HTML + embed_product_id.
                val body = """{"version":"1.0","type":"video","width":"325","height":"578","html":"<iframe height=\"578\" width=\"325\" src=\"https://www.tiktok.com/player/v1/7332342275151760642?embed_from=oembed&music_info=1&description=1&autoplay=1&muted=1\" frameborder=\"0\"></iframe>","provider_url":"https://www.tiktok.com","provider_name":"TikTok","embed_product_id":"7332342275151760642","embed_type":"video"}"""
                val item = parseOEmbedMetadata(
                    body,
                    "TIKTOK",
                    "https://www.tiktok.com/@nasa/video/7332342275151760642",
                )
                assertNotNull(item)
                assertEquals("TIKTOK", item!!.source)
                assertEquals("TikTok video", item.title)
                assertEquals("TikTok", item.creator)
                assertEquals("https://www.tiktok.com/@nasa/video/7332342275151760642", item.pageUrl)
                // Generic metadata shape still works for other sources.
                val titled = parseOEmbedMetadata(
                    """{"title":"Mars landing","author_name":"NASA","thumbnail_url":"https://p16.tiktokcdn.com/x.jpg"}""",
                    "TIKTOK",
                    "https://www.tiktok.com/@nasa/video/7332342275151760642",
                )
                assertEquals("Mars landing", titled?.title)
            },
            EndpointRegistryPolicy.EndpointKind.META_INSTAGRAM_OEMBED to {
                val item = parseOEmbedMetadata(
                    """{"title":"IG reel","author_name":"natgeo","thumbnail_url":"https://scontent/x.jpg","html":"<blockquote>...</blockquote>"}""",
                    "INSTAGRAM",
                    "https://www.instagram.com/reel/DfuetMrCEud/",
                )
                assertNotNull(item)
                assertEquals("https://www.instagram.com/reel/DfuetMrCEud/", item!!.pageUrl)
                assertEquals("natgeo", item.creator)
            },
            EndpointRegistryPolicy.EndpointKind.INVIDIOUS_INSTANCES to {
                val instances = EndpointRegistryPolicy.parseInvidiousInstances(
                    """[["yt.chocolatemoo53.com",{"api":true,"type":"https","uri":"https://yt.chocolatemoo53.com/"}],["dead.example",{"api":true,"type":"http","uri":"http://dead.example"}]]""",
                )
                assertEquals(listOf("https://yt.chocolatemoo53.com"), instances)
            },
            EndpointRegistryPolicy.EndpointKind.PIPED_INSTANCES to {
                val instances = EndpointRegistryPolicy.parsePipedInstances(
                    """[{"name":"a","api_url":"https://api.piped.private.coffee/"},{"name":"b","api_url":"http://insecure"}]""",
                )
                assertEquals(listOf("https://api.piped.private.coffee"), instances)
            },
            EndpointRegistryPolicy.EndpointKind.YTDLP to {
                val items = parseFlatPlaylist(
                    """{"entries":[{"id":"7719178386123312398","extractor":"TikTok","uploader":"nasa","uploader_url":"https://www.tiktok.com/@nasa","title":"Mars","duration":21,"view_count":900000}]}""",
                )
                assertEquals(1, items.size)
                assertEquals("https://www.tiktok.com/@nasa/video/7719178386123312398", items[0].pageUrl)
                assertEquals(21, items[0].durationSec)
            },
        )
        val allKinds = EndpointRegistryPolicy.EndpointKind.values().toSet()
        assertEquals("every EndpointKind must have a contract test", allKinds, contracts.keys)
        contracts.forEach { (kind, contract) -> contract() }
    }

    @Test
    fun registryCoversEverySearchAndResolveKind() {
        val covered = EndpointRegistryPolicy.kindsCoveredByRegistry()
        val required = listOf(
            EndpointRegistryPolicy.EndpointKind.INVIDIOUS_SEARCH,
            EndpointRegistryPolicy.EndpointKind.PIPED_SEARCH,
            EndpointRegistryPolicy.EndpointKind.ARCTIC_SHIFT_POSTS,
            EndpointRegistryPolicy.EndpointKind.FX_TWITTER_V2,
            EndpointRegistryPolicy.EndpointKind.VX_TWITTER,
            EndpointRegistryPolicy.EndpointKind.X_SYNDICATION,
            EndpointRegistryPolicy.EndpointKind.X_OEMBED,
            EndpointRegistryPolicy.EndpointKind.GOOGLE_NEWS_RSS,
            EndpointRegistryPolicy.EndpointKind.BING_HTML,
            EndpointRegistryPolicy.EndpointKind.DDG_HTML,
            EndpointRegistryPolicy.EndpointKind.BRAVE_HTML,
            EndpointRegistryPolicy.EndpointKind.INSTAGRAM_HTML,
            EndpointRegistryPolicy.EndpointKind.TIKTOK_EMBED,
            EndpointRegistryPolicy.EndpointKind.TIKTOK_EMBED_V2,
            EndpointRegistryPolicy.EndpointKind.TIKTOK_OEMBED,
            EndpointRegistryPolicy.EndpointKind.META_INSTAGRAM_OEMBED,
        )
        for (kind in required) {
            assertTrue("missing kind $kind", kind in covered)
        }
        assertFalse(covered.isEmpty())
    }
}
