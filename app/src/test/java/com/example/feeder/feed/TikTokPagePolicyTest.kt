package com.example.feeder.feed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TikTokPagePolicyTest {

    // A trimmed real page shape: the hydration JSON with escaped slashes,
    // nested objects and a brace + quote inside the caption.
    private val page = """
        <html><body><script id="__UNIVERSAL_DATA_FOR_REHYDRATION__" type="application/json">
        {"__DEFAULT_SCOPE__":{"webapp.video-detail":{"itemInfo":{"itemStruct":{"id":"7521886381203918135",
        "desc":"Line one } with a brace\nline two",
        "author":{"uniqueId":"twinsauce","nickname":"Twin Sauce"},
        "stats":{"playCount":1234,"diggCount":56},
        "video":{"duration":15.5,
        "playAddr":"https:\u002F\u002Fv16-webapp-prime.tiktok.com\u002Fvideo\u002Ftos\u002Fabc?a=1&bt=2",
        "downloadAddr":"https:\u002F\u002Fv16-webapp-prime.tiktok.com\u002Fvideo\u002Ftos\u002Fdef"}}}}}}
        </script></body></html>
    """.trimIndent()

    @Test
    fun parsesPlayAddrAndMetadata() {
        val parsed = TikTokPagePolicy.parseVideoPage(page)
        assertEquals(
            "https://v16-webapp-prime.tiktok.com/video/tos/abc?a=1&bt=2",
            parsed?.playUrl,
        )
        assertEquals("Line one } with a brace", parsed?.title)
        assertEquals("Twin Sauce", parsed?.creator)
        assertEquals(15, parsed?.durationSec)
        assertEquals(1234L, parsed?.viewCount)
        assertEquals(56L, parsed?.likeCount)
        assertTrue(parsed?.description?.contains("line two") == true)
    }

    @Test
    fun fallsBackToDownloadAddrAndUniqueId() {
        val html = """
            {"itemStruct":{"desc":"x","author":{"uniqueId":"someone"},
            "video":{"downloadAddr":"https:\u002F\u002Fcdn.example\u002Fv.mp4"}}}
        """.trimIndent()
        val parsed = TikTokPagePolicy.parseVideoPage(html)
        assertEquals("https://cdn.example/v.mp4", parsed?.playUrl)
        assertEquals("someone", parsed?.creator)
        assertEquals(0, parsed?.durationSec)
    }

    @Test
    fun rejectsPagesWithoutAUsableVideo() {
        assertNull(TikTokPagePolicy.parseVideoPage(""))
        assertNull(TikTokPagePolicy.parseVideoPage("<html>nothing here</html>"))
        assertNull(
            TikTokPagePolicy.parseVideoPage("""{"itemStruct":{"video":{"playAddr":"not a url"}}}"""),
        )
        assertNull(TikTokPagePolicy.parseVideoPage("""{"itemStruct":{"desc":"no video"}}"""))
        // Truncated object: no closing brace within the input.
        assertNull(TikTokPagePolicy.parseVideoPage("""{"itemStruct":{"video":{"playAddr":"https://a.b/c"""))
        // Not JSON at all.
        assertNull(TikTokPagePolicy.parseVideoPage("""{"itemStruct":{garbage}"""))
    }

    @Test
    fun repairsHostileValues() {
        val html = """
            {"itemStruct":{"desc":42,"author":{"nickname":["x"]},
            "stats":{"playCount":-9,"diggCount":"many"},
            "video":{"duration":-5,"playAddr":"https://cdn.example/v.mp4"}}}
        """.trimIndent()
        val parsed = TikTokPagePolicy.parseVideoPage(html)
        assertEquals("https://cdn.example/v.mp4", parsed?.playUrl)
        assertEquals(0, parsed?.durationSec)
        assertEquals(0L, parsed?.viewCount)
        assertEquals(0L, parsed?.likeCount)
        assertEquals("", parsed?.creator)
    }

    @Test
    fun itemStructExtractionIsBounded() {
        assertNull(TikTokPagePolicy.itemStructJson("x".repeat(TikTokPagePolicy.MAX_HTML_CHARS + 1)))
        // An unterminated object inside a huge input is bounded too.
        val huge = """{"itemStruct":{"a":"""" + "b".repeat(TikTokPagePolicy.MAX_ITEM_CHARS)
        assertNull(TikTokPagePolicy.itemStructJson(huge))
        // Escaped quotes inside strings never end the object early.
        val nested = """{"itemStruct":{"desc":"say \"}\" now","video":{"playAddr":"https://a.b/c"}}}"""
        val json = TikTokPagePolicy.itemStructJson(nested)
        assertEquals(
            """{"desc":"say \"}\" now","video":{"playAddr":"https://a.b/c"}}""",
            json,
        )
        assertEquals(
            "https://a.b/c",
            TikTokPagePolicy.parseVideoPage(nested)?.playUrl,
        )
    }
}
