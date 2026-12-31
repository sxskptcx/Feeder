package com.example.feeder.discovery.instagram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InstagramCookiePolicyTest {

    private fun jar() = InstagramCookiePolicy.buildJar(
        mapOf(
            ".instagram.com" to "sessionid=SECRET_SESSION; ds_user_id=12345; csrftoken=SECRET_CSRF; mid=abc",
            "www.instagram.com" to "sessionid=SECRET_SESSION; ds_user_id=12345; csrftoken=SECRET_CSRF",
            "i.instagram.com" to "sessionid=SECRET_SESSION; ds_user_id=12345; csrftoken=SECRET_CSRF",
        ),
    )

    @Test
    fun `cookie header parsing keeps equals in values and ignores blanks`() {
        val parsed = InstagramCookiePolicy.parseCookieHeader(
            " a=1; bad; b=x=y ; empty=; c=\"quoted\" ",
        )
        assertEquals("1", parsed["a"])
        assertEquals("x=y", parsed["b"])
        assertEquals("quoted", parsed["c"])
        assertFalse(parsed.containsKey("empty"))
        assertFalse(parsed.containsKey("bad"))
    }

    @Test
    fun `jar captures essential cookies and domain map`() {
        val built = jar()
        assertTrue(InstagramCookiePolicy.isComplete(built))
        assertEquals("SECRET_SESSION", built.essential["sessionid"])
        assertEquals("12345", built.essential["ds_user_id"])
        assertEquals("SECRET_CSRF", built.essential["csrftoken"])
        assertEquals(setOf(".instagram.com", "www.instagram.com", "i.instagram.com"), built.domainCookies.keys)
        assertTrue(InstagramCookiePolicy.cookieHeader(built, "i.instagram.com").contains("sessionid=SECRET_SESSION"))
    }

    @Test
    fun `incomplete jar is not complete`() {
        val missing = InstagramCookiePolicy.buildJar(mapOf("www.instagram.com" to "sessionid=only"))
        assertFalse(InstagramCookiePolicy.isComplete(missing))
    }

    @Test
    fun `netscape cookie file has header LF endings and fields`() {
        val content = InstagramCookiePolicy.netscapeCookieFile(jar(), expiresEpochSec = 1_900_000_000L)
        assertTrue(content.startsWith("# Netscape HTTP Cookie File\n"))
        assertFalse(content.contains("\r"))
        assertTrue(content.endsWith("\n"))
        val lines = content.trimEnd('\n').split('\n')
        assertTrue(lines.size >= 4)
        val session = lines.first { it.contains("\tsessionid\t") }
        val fields = session.split('\t')
        assertEquals(7, fields.size)
        assertEquals(".instagram.com", fields[0])
        assertEquals("TRUE", fields[1])
        assertEquals("/", fields[2])
        assertEquals("TRUE", fields[3])
        assertEquals("1900000000", fields[4])
        assertEquals("sessionid", fields[5])
        assertEquals("SECRET_SESSION", fields[6])
        assertTrue(lines.any { it.startsWith("i.instagram.com\t") })
        assertTrue(lines.any { it.startsWith("www.instagram.com\t") })
    }

    @Test
    fun `only explicit auth markers redirects expire and 401 403 429 alone do not`() {
        assertNull(InstagramCookiePolicy.explicitAuthFailureReason(401, "https://www.instagram.com/", ""))
        assertNull(InstagramCookiePolicy.explicitAuthFailureReason(403, "https://www.instagram.com/api/v1/fbsearch/web/top_serp/", ""))
        assertNull(InstagramCookiePolicy.explicitAuthFailureReason(429, "https://www.instagram.com/", ""))
        assertNull(InstagramCookiePolicy.explicitAuthFailureReason(500, "https://www.instagram.com/", ""))
        assertEquals(
            "CHALLENGE_REDIRECT",
            InstagramCookiePolicy.explicitAuthFailureReason(200, "https://www.instagram.com/challenge/123/", ""),
        )
        assertEquals(
            "LOGIN_REDIRECT",
            InstagramCookiePolicy.explicitAuthFailureReason(200, "https://www.instagram.com/accounts/login/", ""),
        )
        assertEquals(
            "LOGIN_REQUIRED",
            InstagramCookiePolicy.explicitAuthFailureReason(200, "https://www.instagram.com/", "{\"require_login\":true}"),
        )
        assertEquals(
            "LOGIN_REQUIRED",
            InstagramCookiePolicy.explicitAuthFailureReason(200, "https://www.instagram.com/", "{\"message\":\"login_required\"}"),
        )
        assertNull(InstagramCookiePolicy.explicitAuthFailureReason(200, "https://www.instagram.com/", "{\"items\":[]}"))
        assertTrue(InstagramCookiePolicy.isRepeatedAuthFailureStatus(401))
        assertTrue(InstagramCookiePolicy.isRepeatedAuthFailureStatus(403))
        assertFalse(InstagramCookiePolicy.isRepeatedAuthFailureStatus(429))
        assertFalse(InstagramCookiePolicy.isRepeatedAuthFailureStatus(200))
    }

    @Test
    fun `same origin and login challenge url guards`() {
        assertTrue(InstagramCookiePolicy.isSameOriginInstagramUrl("https://www.instagram.com/api/v1/fbsearch/web/top_serp/?query=x"))
        assertFalse(InstagramCookiePolicy.isSameOriginInstagramUrl("https://i.instagram.com/api/v1/fbsearch/top_serp/"))
        assertFalse(InstagramCookiePolicy.isSameOriginInstagramUrl("http://www.instagram.com/"))
        assertTrue(InstagramCookiePolicy.isLoginOrChallengeUrl("https://www.instagram.com/accounts/login/?next=/"))
        assertTrue(InstagramCookiePolicy.isLoginOrChallengeUrl("https://www.instagram.com/challenge/123/"))
        assertFalse(InstagramCookiePolicy.isLoginOrChallengeUrl("https://www.instagram.com/"))
    }

    @Test
    fun `web search payload parses reels with direct video_versions mp4`() {
        val payload = """
            {"status":"ok","users":[{"username":"x"}],"hashtags":[],"media":[
              {"code":"WEBREEL1","media_type":2,"product_type":"clips",
               "video_versions":[{"width":720,"height":1280,"url":"https://cdn.example/web.mp4"}],
               "caption":{"text":"Web reel caption"},
               "user":{"username":"webreel"},
               "play_count":120,"like_count":9,"video_duration":8.2,"taken_at":1767225600,
               "image_versions2":{"candidates":[{"url":"https://cdn.example/thumb.jpg"}]}},
              {"code":"WEBIMG1","media_type":1,"product_type":"feed",
               "image_versions2":{"candidates":[{"url":"https://cdn.example/img.jpg"}]}}
            ]}
        """.trimIndent()
        val items = InstagramCookiePolicy.parseWebSearchItems(payload, "cooking", 5)
        assertEquals(1, items.size)
        val item = items.single()
        assertEquals("https://www.instagram.com/reel/WEBREEL1/", item.pageUrl)
        assertEquals("https://cdn.example/web.mp4", item.mediaUrl)
        assertEquals("webreel", item.creator)
        assertEquals("Web reel caption", item.title)
        assertEquals("cooking", item.discoveryQuery)
        val keys = InstagramCookiePolicy.topLevelJsonKeys(payload)
        assertTrue(keys.contains("status"))
        assertTrue(keys.contains("media"))
        assertFalse(InstagramCookiePolicy.needsSearchPageFallback(200, payload))
    }

    @Test
    fun `web search fallback triggers on failed or changed shape only`() {
        assertFalse(
            InstagramCookiePolicy.needsSearchPageFallback(
                200,
                "{\"status\":\"ok\",\"media\":[]}",
            ),
        )
        assertTrue(
            InstagramCookiePolicy.needsSearchPageFallback(
                200,
                "{\"status\":\"fail\",\"message\":\"We're sorry, but something went wrong\"}",
            ),
        )
        assertTrue(InstagramCookiePolicy.needsSearchPageFallback(200, "{\"unexpected\":[]}"))
        assertTrue(InstagramCookiePolicy.needsSearchPageFallback(500, "{\"media\":[]}"))
        assertTrue(InstagramCookiePolicy.needsSearchPageFallback(200, "<html>shell</html>"))
    }

    @Test
    fun `sanitized url for logs redacts sensitive query values`() {
        val sanitized = InstagramCookiePolicy.sanitizeUrlForLog(
            "https://www.instagram.com/api/v1/x/?query=cats&sessionid=SECRET&csrf=SECRET2#frag",
        )
        assertTrue(sanitized.contains("query=cats"))
        assertTrue(sanitized.contains("sessionid=REDACTED"))
        assertTrue(sanitized.contains("csrf=REDACTED"))
        assertFalse(sanitized.contains("SECRET"))
        assertFalse(sanitized.contains("frag"))
    }

    @Test
    fun `request body log shape never leaks values`() {
        val form = "variables=%7B%22query%22%3A%22SECRET_QUERY%22%7D&doc_id=123&fb_dtsg=SECRET_TOKEN"
        val shape = InstagramCookiePolicy.describeRequestBodyForLog(form)
        assertTrue(shape.contains("variables"))
        assertTrue(shape.contains("doc_id"))
        assertFalse(shape.contains("SECRET_QUERY"))
        assertFalse(shape.contains("SECRET_TOKEN"))
        val json = InstagramCookiePolicy.describeRequestBodyForLog(
            "{\"query\":\"SECRET_QUERY\",\"doc_id\":\"123\"}",
        )
        assertTrue(json.contains("query"))
        assertTrue(json.contains("doc_id"))
        assertFalse(json.contains("SECRET_QUERY"))
    }

    @Test
    fun `auth failure gate requires repeated failures within window and resets`() {
        val gate = InstagramAuthFailureGate(threshold = 3, windowMs = 180_000L)
        assertFalse(gate.recordFailure(1_000L))
        assertFalse(gate.recordFailure(2_000L))
        assertTrue(gate.recordFailure(3_000L))
        gate.reset()
        assertFalse(gate.recordFailure(4_000L))
        assertFalse(gate.recordFailure(200_000L)) // outside window -> fresh count 1
        assertFalse(gate.recordFailure(205_000L))
        assertTrue(gate.recordFailure(210_000L))
    }

    @Test
    fun `should fetch only when connected`() {
        assertTrue(InstagramCookiePolicy.shouldFetch(InstagramSessionState.CONNECTED))
        assertFalse(InstagramCookiePolicy.shouldFetch(InstagramSessionState.LOGGED_OUT))
        assertFalse(InstagramCookiePolicy.shouldFetch(InstagramSessionState.EXPIRED_OR_CHALLENGED))
    }

    @Test
    fun `top serp payload parses video reel with direct mp4 and metadata`() {
        val payload = """
            {"users":[{"username":"x"}],"media":[{"code":"ABC123xyz","media_type":2,
            "product_type":"clips","video_versions":[{"width":720,"url":"https://cdn.example/v.mp4"}],
            "caption":{"text":"Reel caption line"},
            "user":{"username":"creator1"},"play_count":4200,"like_count":77,
            "video_duration":12.5,"taken_at":1767225600,
            "image_versions2":{"candidates":[{"url":"https://cdn.example/thumb.jpg"}]}}]}
        """.trimIndent()
        val items = InstagramCookiePolicy.parseItemsFromPayload(payload, "cooking", 5)
        assertEquals(1, items.size)
        val item = items.single()
        assertEquals("https://www.instagram.com/reel/ABC123xyz/", item.pageUrl)
        assertEquals("https://cdn.example/v.mp4", item.mediaUrl)
        assertEquals("creator1", item.creator)
        assertEquals("Reel caption line", item.title)
        assertEquals(12, item.durationSec)
        assertEquals(4200L, item.viewCount)
        assertEquals(77L, item.likeCount)
        assertEquals("cooking", item.discoveryQuery)
        assertEquals(1767225600000L, item.publishedAt)
    }

    @Test
    fun `data sjs HTML payload parses embedded media and skips images`() {
        val html = """
            <html><body>
            <script type="application/json" data-sjs>{"data":{"items":[
              {"code":"REEL777","media_type":2,"video_url":"https://cdn.example/r.mp4","user":{"username":"u"},"caption":{"text":"Hi"}},
              {"code":"IMG888","media_type":1,"image_versions2":{"candidates":[{"url":"https://cdn.example/i.jpg"}]}}
            ]}}</script>
            </body></html>
        """.trimIndent()
        val items = InstagramCookiePolicy.parseItemsFromPayload(html, "reels", 10)
        assertEquals(1, items.size)
        assertEquals("https://www.instagram.com/reel/REEL777/", items.single().pageUrl)
        assertEquals("u", items.single().creator)
    }

    @Test
    fun `redacted names never include values`() {
        val names = InstagramCookiePolicy.redactedNames(jar())
        assertTrue(names.contains("sessionid"))
        assertFalse(names.contains("SECRET_SESSION"))
    }
}
