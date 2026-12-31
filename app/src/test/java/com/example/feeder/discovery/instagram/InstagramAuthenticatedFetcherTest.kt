package com.example.feeder.discovery.instagram

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InstagramAuthenticatedFetcherTest {

    private fun jar() = InstagramCookiePolicy.buildJar(
        mapOf(
            ".instagram.com" to "sessionid=s; ds_user_id=1; csrftoken=c",
            "www.instagram.com" to "sessionid=s; ds_user_id=1; csrftoken=c",
            "i.instagram.com" to "sessionid=s; ds_user_id=1; csrftoken=c",
        ),
    )

    private data class CapturedRequest(
        val url: String,
        val method: String,
        val body: String?,
        val headers: Map<String, String>,
    )

    private class FakeExecutor(
        @Volatile var pageUrl: String = "https://www.instagram.com/",
        val onFetch: suspend (String, String, Long) -> InstagramWebResponse,
        val onCapture: suspend (String, String, Long) -> InstagramSearchPageCapture = { _, _, _ ->
            InstagramSearchPageCapture(
                pageUrl = "https://www.instagram.com/explore/search/keyword/?q=x",
            )
        },
    ) : InstagramWebExecutor {
        val fetchedUrls = ArrayList<String>()
        val csrfTokens = ArrayList<String>()
        val capturedRequests = ArrayList<CapturedRequest>()
        var captureCalls = 0
        var currentUrlCalls = 0
        var onCapturedFetch: (suspend (String, Map<String, String>) -> InstagramWebResponse)? = null

        override suspend fun currentUrl(timeoutMs: Long): String {
            currentUrlCalls++
            return pageUrl
        }

        override suspend fun fetchSameOrigin(
            url: String,
            csrfToken: String,
            timeoutMs: Long,
        ): InstagramWebResponse {
            fetchedUrls += url
            csrfTokens += csrfToken
            return onFetch(url, csrfToken, timeoutMs)
        }

        override suspend fun fetchCaptured(
            url: String,
            csrfToken: String,
            method: String,
            body: String?,
            headers: Map<String, String>,
            timeoutMs: Long,
        ): InstagramWebResponse {
            fetchedUrls += url
            csrfTokens += csrfToken
            capturedRequests += CapturedRequest(url, method, body, headers)
            val handler = onCapturedFetch
            return if (handler != null) handler(body ?: "", headers) else onFetch(url, csrfToken, timeoutMs)
        }

        override suspend fun captureSearchPage(
            query: String,
            csrfToken: String,
            timeoutMs: Long,
        ): InstagramSearchPageCapture {
            captureCalls++
            return onCapture(query, csrfToken, timeoutMs)
        }
    }

    private fun reelPayload(code: String, url: String): String = """
        {"status":"ok","users":[],"media":[
          {"code":"$code","media_type":2,"product_type":"clips",
           "video_versions":[{"width":720,"url":"$url"}],
           "caption":{"text":"Caption $code"},"user":{"username":"chef"},
           "play_count":10,"video_duration":9}
        ]}
    """.trimIndent()

    @Test
    fun `skips completely when logged out or expired without calling transport`() = runBlocking {
        for (state in listOf(
            InstagramSessionState.LOGGED_OUT,
            InstagramSessionState.EXPIRED_OR_CHALLENGED,
        )) {
            var expired = 0
            val executor = FakeExecutor(onFetch = { _, _, _ ->
                error("must not fetch")
            })
            val fetcher = InstagramAuthenticatedFetcher(
                sessionState = { state },
                cookieJar = { jar() },
                onExpired = { expired++ },
                executor = executor,
                pacingDelayMs = 0,
            )
            val result = fetcher.fetch(listOf("cooking"), 5)
            assertTrue(result.isEmpty())
            assertEquals(0, executor.fetchedUrls.size)
            assertEquals(0, executor.currentUrlCalls)
            assertEquals(0, expired)
        }
    }

    @Test
    fun `validate checks cookies only and never probes current_user`() = runBlocking {
        val executor = FakeExecutor(onFetch = { _, _, _ -> error("must not fetch") })
        val fetcher = InstagramAuthenticatedFetcher(
            sessionState = { InstagramSessionState.CONNECTED },
            cookieJar = { jar() },
            onExpired = { error("must not expire") },
            executor = executor,
            pacingDelayMs = 0,
        )
        assertTrue(fetcher.validate())
        assertEquals(0, executor.fetchedUrls.size)
        assertTrue(executor.fetchedUrls.none { it.contains("current_user") })
    }

    @Test
    fun `incomplete cookie jar expires with cookies missing`() = runBlocking {
        val expiredReasons = ArrayList<String>()
        val executor = FakeExecutor(onFetch = { _, _, _ -> error("must not fetch") })
        val fetcher = InstagramAuthenticatedFetcher(
            sessionState = { InstagramSessionState.CONNECTED },
            cookieJar = {
                InstagramCookiePolicy.buildJar(mapOf("www.instagram.com" to "sessionid=only"))
            },
            onExpired = { expiredReasons += it },
            executor = executor,
            pacingDelayMs = 0,
        )
        val result = fetcher.fetch(listOf("cooking"), 5)
        assertTrue(result.isEmpty())
        assertEquals(listOf("COOKIES_MISSING"), expiredReasons)
        assertEquals(0, executor.fetchedUrls.size)
    }

    @Test
    fun `single 401 or 403 is non poisoning but repeated failures expire`() = runBlocking {
        val expiredReasons = ArrayList<String>()
        val executor = FakeExecutor(onFetch = { url, _, _ ->
            InstagramWebResponse(status = 403, finalUrl = url, body = "")
        })
        val fetcher = InstagramAuthenticatedFetcher(
            sessionState = { InstagramSessionState.CONNECTED },
            cookieJar = { jar() },
            onExpired = { expiredReasons += it },
            executor = executor,
            pacingDelayMs = 0,
            authFailureThreshold = 3,
            authFailureWindowMs = 180_000L,
        )
        fetcher.fetch(listOf("cooking"), 5)
        fetcher.fetch(listOf("cooking"), 5)
        assertTrue(expiredReasons.isEmpty())
        val third = fetcher.fetch(listOf("cooking"), 5)
        assertTrue(third.isEmpty())
        assertEquals(listOf("HTTP_403"), expiredReasons)
        assertEquals(3, executor.fetchedUrls.count { it.contains("fbsearch") })
    }

    @Test
    fun `429 does not expire and enters cooldown`() = runBlocking {
        val expiredReasons = ArrayList<String>()
        val executor = FakeExecutor(onFetch = { url, _, _ ->
            InstagramWebResponse(status = 429, finalUrl = url, body = "", retryAfterSec = 60)
        })
        val fetcher = InstagramAuthenticatedFetcher(
            sessionState = { InstagramSessionState.CONNECTED },
            cookieJar = { jar() },
            onExpired = { expiredReasons += it },
            executor = executor,
            pacingDelayMs = 0,
        )
        val first = fetcher.fetch(listOf("cooking"), 5)
        assertTrue(first.isEmpty())
        assertTrue(expiredReasons.isEmpty())
        val second = fetcher.fetch(listOf("cooking"), 5)
        assertTrue(second.isEmpty())
        assertTrue(expiredReasons.isEmpty())
        assertEquals(1, executor.fetchedUrls.size)
    }

    @Test
    fun `explicit login_required and login or challenge redirects expire immediately`() = runBlocking {
        val cases = listOf(
            (InstagramWebResponse(
                200,
                "https://www.instagram.com/challenge/123/",
                "",
            ) to "CHALLENGE_REDIRECT"),
            (InstagramWebResponse(
                200,
                "https://www.instagram.com/accounts/login/",
                "",
            ) to "LOGIN_REDIRECT"),
            (InstagramWebResponse(
                200,
                "https://www.instagram.com/",
                "{\"require_login\":true}",
            ) to "LOGIN_REQUIRED"),
            (InstagramWebResponse(
                200,
                "https://www.instagram.com/api/v1/fbsearch/web/top_serp/",
                "{\"message\":\"login_required\"}",
            ) to "LOGIN_REQUIRED"),
        )
        for ((response, expectedReason) in cases) {
            val expiredReasons = ArrayList<String>()
            val executor = FakeExecutor(onFetch = { _, _, _ -> response })
            val fetcher = InstagramAuthenticatedFetcher(
                sessionState = { InstagramSessionState.CONNECTED },
                cookieJar = { jar() },
                onExpired = { expiredReasons += it },
                executor = executor,
                pacingDelayMs = 0,
            )
            val result = fetcher.fetch(listOf("cooking"), 5)
            assertTrue(result.isEmpty())
            assertEquals(listOf(expectedReason), expiredReasons)
            assertEquals(1, executor.fetchedUrls.size)
        }
    }

    @Test
    fun `login or challenge WebView page expires before search fetch`() = runBlocking {
        for ((pageUrl, expectedReason) in listOf(
            "https://www.instagram.com/accounts/login/" to "LOGIN_REDIRECT",
            "https://www.instagram.com/challenge/999/" to "CHALLENGE_REDIRECT",
        )) {
            val expiredReasons = ArrayList<String>()
            val executor = FakeExecutor(
                pageUrl = pageUrl,
                onFetch = { _, _, _ -> error("must not fetch") },
            )
            val fetcher = InstagramAuthenticatedFetcher(
                sessionState = { InstagramSessionState.CONNECTED },
                cookieJar = { jar() },
                onExpired = { expiredReasons += it },
                executor = executor,
                pacingDelayMs = 0,
            )
            val result = fetcher.fetch(listOf("cooking"), 5)
            assertTrue(result.isEmpty())
            assertEquals(listOf(expectedReason), expiredReasons)
            assertEquals(0, executor.fetchedUrls.size)
        }
    }

    @Test
    fun `connected fetch uses same origin www endpoint and prefers direct mp4`() = runBlocking {
        val executor = FakeExecutor(onFetch = { url, _, _ ->
            val payload = """
                {"status":"ok","media":[
                  {"code":"REEL001","media_type":2,"video_versions":[{"url":"https://cdn.example/one.mp4"}],
                   "caption":{"text":"One"},"user":{"username":"chef"},"play_count":10,"video_duration":9},
                  {"code":"REEL002","media_type":2,"video_url":"https://cdn.example/two.mp4",
                   "caption":{"text":"Two"},"user":{"username":"chef2"}}
                ]}
            """.trimIndent()
            InstagramWebResponse(200, url, payload)
        })
        val fetcher = InstagramAuthenticatedFetcher(
            sessionState = { InstagramSessionState.CONNECTED },
            cookieJar = { jar() },
            onExpired = { error("must not expire") },
            executor = executor,
            pacingDelayMs = 0,
        )
        val items = fetcher.fetch(listOf("cooking"), 2)
        assertEquals(2, items.size)
        assertEquals("https://www.instagram.com/reel/REEL001/", items[0].pageUrl)
        assertEquals("https://cdn.example/one.mp4", items[0].mediaUrl)
        assertEquals("https://cdn.example/two.mp4", items[1].mediaUrl)
        assertEquals(1, executor.fetchedUrls.size)
        val url = executor.fetchedUrls.single()
        assertTrue(url.startsWith("https://www.instagram.com/api/v1/fbsearch/web/top_serp/"))
        assertTrue(url.contains("query=cooking"))
        assertEquals("c", executor.csrfTokens.single())
        assertFalse(executor.fetchedUrls.any { it.contains("i.instagram.com") })
        assertFalse(executor.fetchedUrls.any { it.contains("current_user") })
        assertEquals(0, executor.captureCalls)
    }

    @Test
    fun `primary failure opens real search page and wires discovered endpoint`() = runBlocking {
        val expiredReasons = ArrayList<String>()
        val capturedEndpoint = "https://www.instagram.com/api/v1/fbsearch/web/search/?query=cooking&rank_token=1"
        val capturedPayload = reelPayload("CAPREEL1", "https://cdn.example/cap1.mp4")
        val executor = FakeExecutor(
            onFetch = { url, _, _ ->
                when {
                    url.contains("/api/v1/fbsearch/web/top_serp/") -> InstagramWebResponse(
                        200,
                        url,
                        "{\"status\":\"fail\",\"message\":\"We're sorry, but something went wrong\"}",
                    )
                    url.contains("/api/v1/fbsearch/web/search/") -> {
                        val code = if (url.contains("query=travel")) "CAPREEL2" else "CAPREEL1"
                        InstagramWebResponse(
                            200,
                            url,
                            reelPayload(code, "https://cdn.example/${code.lowercase()}.mp4"),
                        )
                    }
                    else -> InstagramWebResponse(404, url, "")
                }
            },
            onCapture = { _, _, _ ->
                InstagramSearchPageCapture(
                    pageUrl = "https://www.instagram.com/explore/search/keyword/?q=cooking",
                    calls = listOf(
                        InstagramCapturedCall(
                            url = capturedEndpoint,
                            method = "GET",
                            status = 200,
                            finalUrl = capturedEndpoint,
                            body = capturedPayload,
                            topLevelKeys = "status,media",
                        ),
                    ),
                )
            },
        )
        val fetcher = InstagramAuthenticatedFetcher(
            sessionState = { InstagramSessionState.CONNECTED },
            cookieJar = { jar() },
            onExpired = { expiredReasons += it },
            executor = executor,
            pacingDelayMs = 0,
        )
        val items = fetcher.fetch(listOf("cooking", "travel"), 5)
        assertTrue(expiredReasons.isEmpty())
        assertEquals(2, items.size)
        assertEquals("https://www.instagram.com/reel/CAPREEL1/", items[0].pageUrl)
        assertEquals("https://cdn.example/cap1.mp4", items[0].mediaUrl)
        assertEquals("https://www.instagram.com/reel/CAPREEL2/", items[1].pageUrl)
        assertEquals("https://cdn.example/capreel2.mp4", items[1].mediaUrl)
        assertEquals(1, executor.captureCalls)
        assertTrue(executor.fetchedUrls.any { it.contains("query=cooking") })
        assertTrue(executor.fetchedUrls.any { it.contains("/api/v1/fbsearch/web/search/") && it.contains("query=travel") })
    }

    @Test
    fun `discovered graphql POST endpoint is replayed with templated body and safe headers`() = runBlocking {
        val expiredReasons = ArrayList<String>()
        val graphqlUrl = "https://www.instagram.com/api/graphql"
        val capturedBody = "variables=%7B%22query%22%3A%22cooking+tips%22%7D&doc_id=123"
        val executor = FakeExecutor(
            onFetch = { url, _, _ ->
                InstagramWebResponse(
                    404,
                    url,
                    "{\"message\":\"not found\"}",
                )
            },
            onCapture = { _, _, _ ->
                InstagramSearchPageCapture(
                    pageUrl = "https://www.instagram.com/explore/search/keyword/?q=cooking+tips",
                    calls = listOf(
                        InstagramCapturedCall(
                            url = graphqlUrl,
                            method = "POST",
                            status = 200,
                            finalUrl = graphqlUrl,
                            body = reelPayload("CAPREEL1", "https://cdn.example/cap1.mp4"),
                            topLevelKeys = "data,extensions",
                            requestBody = capturedBody,
                            requestHeaders = mapOf(
                                "Content-Type" to "application/x-www-form-urlencoded",
                                "X-FB-LSD" to "lsd-token",
                                "X-FB-Friendly-Name" to "PolarisKeywordSearchExploreRoute",
                                "Cookie" to "sessionid=must-not-be-replayed",
                            ),
                        ),
                    ),
                )
            },
        )
        executor.onCapturedFetch = { body, _ ->
            val code = if (body.contains("travel+tips")) "CAPREEL2" else "CAPREEL1"
            InstagramWebResponse(
                200,
                graphqlUrl,
                reelPayload(code, "https://cdn.example/${code.lowercase()}.mp4"),
            )
        }
        val fetcher = InstagramAuthenticatedFetcher(
            sessionState = { InstagramSessionState.CONNECTED },
            cookieJar = { jar() },
            onExpired = { expiredReasons += it },
            executor = executor,
            pacingDelayMs = 0,
        )
        val items = fetcher.fetch(listOf("cooking tips", "travel tips"), 8)
        assertTrue(expiredReasons.isEmpty())
        assertEquals(2, items.size)
        assertEquals("https://www.instagram.com/reel/CAPREEL1/", items[0].pageUrl)
        assertEquals("https://www.instagram.com/reel/CAPREEL2/", items[1].pageUrl)
        assertEquals(1, executor.captureCalls)
        val replay = executor.capturedRequests.single()
        assertEquals(graphqlUrl, replay.url)
        assertEquals("POST", replay.method)
        assertEquals("variables=%7B%22query%22%3A%22travel+tips%22%7D&doc_id=123", replay.body)
        assertEquals("lsd-token", replay.headers["X-FB-LSD"])
        assertEquals("PolarisKeywordSearchExploreRoute", replay.headers["X-FB-Friendly-Name"])
        assertFalse(replay.headers.containsKey("Cookie"))
    }

    @Test
    fun `rotated graphql doc_id returning 200 data null recaptures endpoint automatically`() = runBlocking {
        val expiredReasons = ArrayList<String>()
        val graphqlUrl = "https://www.instagram.com/api/graphql"
        var captureCount = 0
        val executor = FakeExecutor(
            onFetch = { url, _, _ -> InstagramWebResponse(404, url, "{\"message\":\"nf\"}") },
            onCapture = { query, _, _ ->
                captureCount++
                val docId = if (captureCount == 1) "111" else "222"
                val code = if (captureCount == 1) "OLDREEL" else "NEWREEL"
                InstagramSearchPageCapture(
                    pageUrl = "https://www.instagram.com/explore/search/keyword/?q=$query",
                    calls = listOf(
                        InstagramCapturedCall(
                            url = graphqlUrl,
                            method = "POST",
                            status = 200,
                            finalUrl = graphqlUrl,
                            body = reelPayload(code, "https://cdn.example/${code.lowercase()}.mp4"),
                            topLevelKeys = "data,extensions",
                            requestBody = "variables=%7B%22query%22%3A%22$query%22%7D&doc_id=$docId",
                            requestHeaders = mapOf("Content-Type" to "application/x-www-form-urlencoded"),
                        ),
                    ),
                )
            },
        )
        executor.onCapturedFetch = { body, _ ->
            if (body.contains("doc_id=111")) {
                // Rotated doc_id commonly returns HTTP 200 with data:null + errors.
                InstagramWebResponse(200, graphqlUrl, "{\"data\":null,\"errors\":[{\"message\":\"doc_id rotated\"}]}")
            } else {
                val code = if (body.contains("nature")) "NATUREREEL" else "TRAVELREEL"
                InstagramWebResponse(200, graphqlUrl, reelPayload(code, "https://cdn.example/${code.lowercase()}.mp4"))
            }
        }
        val fetcher = InstagramAuthenticatedFetcher(
            sessionState = { InstagramSessionState.CONNECTED },
            cookieJar = { jar() },
            onExpired = { expiredReasons += it },
            executor = executor,
            pacingDelayMs = 0,
        )
        val items = fetcher.fetch(listOf("cooking tips", "travel tips", "nature tips"), 8)
        assertTrue(expiredReasons.isEmpty())
        assertEquals(2, executor.captureCalls)
        val bodies = executor.capturedRequests.map { it.body.orEmpty() }
        assertTrue(bodies.any { it.contains("doc_id=111") })
        assertTrue(bodies.any { it.contains("doc_id=222") })
        // First capture result + recaptured endpoint results are all kept;
        // the stale endpoint is never replayed after invalidation.
        assertTrue(items.any { it.pageUrl.contains("OLDREEL") })
        assertTrue(items.any { it.pageUrl.contains("NATUREREEL") })
    }

    @Test
    fun `fresh login epoch resets repeated auth failure gate`() = runBlocking {
        val expiredReasons = ArrayList<String>()
        var epoch = 0L
        val executor = FakeExecutor(onFetch = { url, _, _ ->
            InstagramWebResponse(401, url, "")
        })
        val fetcher = InstagramAuthenticatedFetcher(
            sessionState = { InstagramSessionState.CONNECTED },
            cookieJar = { jar() },
            onExpired = { expiredReasons += it },
            executor = executor,
            pacingDelayMs = 0,
            sessionEpoch = { epoch },
            authFailureThreshold = 3,
        )
        fetcher.fetch(listOf("cooking"), 5)
        fetcher.fetch(listOf("cooking"), 5)
        assertTrue(expiredReasons.isEmpty())
        epoch = 1L
        fetcher.fetch(listOf("cooking"), 5)
        assertTrue(expiredReasons.isEmpty())
        fetcher.fetch(listOf("cooking"), 5)
        assertTrue(expiredReasons.isEmpty())
        fetcher.fetch(listOf("cooking"), 5)
        assertEquals(listOf("HTTP_401"), expiredReasons)
    }
}
