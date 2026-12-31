package com.example.feeder.discovery.instagram

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InstagramShapeAndRecoveryTest {

    private fun jar() = InstagramCookiePolicy.buildJar(
        mapOf(
            ".instagram.com" to "sessionid=s; ds_user_id=1; csrftoken=c",
            "www.instagram.com" to "sessionid=s; ds_user_id=1; csrftoken=c",
        ),
    )

    private class FakeExecutor(
        var onFetch: suspend (String) -> InstagramWebResponse = { url ->
            InstagramWebResponse(404, url, "")
        },
        var onCapture: suspend (String) -> InstagramSearchPageCapture = { q ->
            InstagramSearchPageCapture(pageUrl = "https://www.instagram.com/explore/search/keyword/?q=$q")
        },
    ) : InstagramWebExecutor {
        val fetches = ArrayList<String>()
        val captured = ArrayList<String>()
        var captures = 0
        var currentUrls = 0
        override suspend fun currentUrl(timeoutMs: Long): String {
            currentUrls++
            return "https://www.instagram.com/"
        }
        override suspend fun fetchSameOrigin(url: String, csrfToken: String, timeoutMs: Long): InstagramWebResponse {
            fetches += url
            return onFetch(url)
        }
        override suspend fun fetchCaptured(
            url: String,
            csrfToken: String,
            method: String,
            body: String?,
            headers: Map<String, String>,
            timeoutMs: Long,
        ): InstagramWebResponse {
            fetches += url
            captured += body.orEmpty()
            return onFetch(url)
        }
        override suspend fun captureSearchPage(query: String, csrfToken: String, timeoutMs: Long): InstagramSearchPageCapture {
            captures++
            return onCapture(query)
        }
    }

    @Test
    fun `graphql relay connection shape with nested media and inherited code parses`() {
        val payload = """
            {"data":{"xdt_api__v1__fbsearch__topsearch__connection":{"edges":[
              {"cursor":"c1","node":{"code":"REELRELAY1","media":{"media_type":2,"product_type":"clips",
                "video_versions":[{"url":"https://cdn.example/reel.mp4","width":720}],
                "caption":{"text":"Relay caption"},"user":{"username":"relayuser"},
                "play_count":55,"video_duration":12}}},
              {"cursor":"c2","node":{"media":{"code":"REELNEST1","media_type":"2","is_video":true,
                "caption":{"text":"Nested code"},"owner":{"username":"owner2"}}}}
            ]}},"extensions":{"is_final":true}}
        """.trimIndent()
        val items = InstagramCookiePolicy.parseWebSearchItems(payload, "nature", 10)
        assertEquals(2, items.size)
        assertTrue(items.any { it.pageUrl == "https://www.instagram.com/reel/REELNEST1/" })
        assertTrue(items.any { it.pageUrl == "https://www.instagram.com/reel/REELRELAY1/" })
        assertEquals("https://cdn.example/reel.mp4", items[0].mediaUrl)
        assertEquals(55L, items[0].viewCount)
        assertEquals(12, items[0].durationSec)
    }

    @Test
    fun `shape summary reports structure without leaking captions usernames or urls`() {
        val secret = "SECRET_CAPTION"
        val user = "secret_username_123"
        val payload = """
            {"data":{"xdt_api__v1__fbsearch__topsearch__connection":{"edges":[
              {"cursor":"c1","node":{"media":{"code":"REELNEST1","media_type":2,
                "video_versions":[{"url":"https://cdn.example/secret-url.mp4"}],
                "caption":{"text":"$secret"},"user":{"username":"$user"}}}}
            ]}},"extensions":{"is_final":true}}
        """.trimIndent()
        val shape = InstagramCookiePolicy.describePayloadShape(payload)
        assertTrue(shape.contains("objects="))
        assertTrue(shape.contains("videoLike=1"))
        assertTrue(shape.contains("paths=data.xdt_api__v1__fbsearch__topsearch__connection.edges[].node.media"))
        assertFalse(shape.contains(secret))
        assertFalse(shape.contains(user))
        assertFalse(shape.contains("secret-url"))
    }

    @Test
    fun `stale doc id debug hook invalidates recaptures and keeps session connected`() = runBlocking {
        val expired = ArrayList<String>()
        val realEndpoint = "https://www.instagram.com/api/graphql"
        val realBody = "variables=%7B%22query%22%3A%22nature%22%7D&doc_id=real222"
        val realPayload = """
            {"data":{"xdt_api__v1__fbsearch__results":{"edges":[{"node":{"media":{
              "code":"REALREEL1","media_type":2,"product_type":"clips",
              "video_versions":[{"url":"https://cdn.example/real.mp4"}],
              "caption":{"text":"Real"}}}}]}}}
        """.trimIndent()
        val executor = FakeExecutor(
            onFetch = { url ->
                if (url == realEndpoint) {
                    InstagramWebResponse(200, url, realPayload)
                } else {
                    InstagramWebResponse(404, url, "")
                }
            },
            onCapture = { q ->
                InstagramSearchPageCapture(
                    pageUrl = "https://www.instagram.com/explore/search/keyword/?q=$q",
                    calls = listOf(
                        InstagramCapturedCall(
                            url = realEndpoint,
                            method = "POST",
                            status = 200,
                            finalUrl = realEndpoint,
                            body = realPayload,
                            topLevelKeys = "data,extensions",
                            requestBody = realBody,
                            requestHeaders = mapOf("Content-Type" to "application/x-www-form-urlencoded"),
                        ),
                    ),
                )
            },
        )
        var arm = true
        val fetcher = InstagramAuthenticatedFetcher(
            sessionState = { InstagramSessionState.CONNECTED },
            cookieJar = { jar() },
            onExpired = { expired += it },
            executor = executor,
            pacingDelayMs = 0,
            debugStaleEndpointOnce = { if (arm) { arm = false; true } else false },
        )
        val direct = InstagramCookiePolicy.parseWebSearchItems(realPayload, "nature", 9)
        assertEquals("direct parse", 1, direct.size)
        val items = fetcher.fetch(listOf("nature", "cooking"), 9)
        assertTrue(expired.isEmpty())
        assertEquals(1, executor.captures)
        assertEquals(1, items.size)
        assertTrue(items[0].pageUrl.contains("REALREEL1"))
        assertTrue(items[0].mediaUrl == "https://cdn.example/real.mp4")
        // The synthetic stale request was never sent to the real executor; the
        // captured real endpoint was replayed subsequently.
        assertTrue(executor.captured.any { it.contains("doc_id=real222") })
    }

    @Test
    fun `logged out and expired sessions make zero executor calls including validate`() = runBlocking {
        for (state in listOf(
            InstagramSessionState.LOGGED_OUT,
            InstagramSessionState.EXPIRED_OR_CHALLENGED,
        )) {
            val executor = FakeExecutor()
            val fetcher = InstagramAuthenticatedFetcher(
                sessionState = { state },
                cookieJar = { jar() },
                onExpired = { error("unexpected expiry") },
                executor = executor,
                pacingDelayMs = 0,
            )
            assertFalse(fetcher.validate())
            assertTrue(fetcher.fetch(listOf("nature"), 9).isEmpty())
            assertEquals(0, executor.fetches.size)
            assertEquals(0, executor.captures)
            assertEquals(0, executor.currentUrls)
        }
    }

    @Test
    fun `caps queries requests and items while honoring configured pacing constant`() = runBlocking {
        assertEquals(800L, InstagramAuthenticatedFetcher.DEFAULT_PACING_DELAY_MS)
        var clock = 1_000L
        val executor = FakeExecutor(onFetch = { url ->
            val term = url.substringAfter("query=").substringBefore("&")
            val n = (term.length % 3) + 1
            val media = (1..n).joinToString(",") {
                """{"code":"REEL${url.hashCode().toUInt().toString(36).take(4)}${it}","media_type":2,"video_versions":[{"url":"https://cdn.example/$it.mp4"}],"caption":{"text":"c"},"user":{"username":"u"}}"""
            }
            val key = url.hashCode().toUInt().toString(36)
            InstagramWebResponse(
                200,
                url,
                """{"status":"ok","media":[$media]}""",
            )
        })
        val fetcher = InstagramAuthenticatedFetcher(
            sessionState = { InstagramSessionState.CONNECTED },
            cookieJar = { jar() },
            onExpired = { error("must not expire") },
            executor = executor,
            pacingDelayMs = 10L,
            clockMs = { clock },
        )
        val items = fetcher.fetch(listOf("nature", "cooking", "music", "travel", "sport"), 100)
        assertTrue(items.size <= InstagramAuthenticatedFetcher.MAX_ITEMS_PER_FETCH)
        assertTrue(executor.fetches.size <= InstagramAuthenticatedFetcher.MAX_REQUESTS_PER_RUN)
        val distinctQueries = executor.fetches.map { it.substringAfter("query=").substringBefore("&") }.distinct()
        assertTrue(distinctQueries.size <= InstagramAuthenticatedFetcher.MAX_QUERIES_PER_FETCH)
    }

    @Test
    fun `429 sets bounded cooldown reported by remaining accessor`() = runBlocking {
        var clock = 10_000L
        val executor = FakeExecutor(onFetch = { url ->
            InstagramWebResponse(429, url, "", retryAfterSec = 60)
        })
        val fetcher = InstagramAuthenticatedFetcher(
            sessionState = { InstagramSessionState.CONNECTED },
            cookieJar = { jar() },
            onExpired = { error("429 must not expire") },
            executor = executor,
            pacingDelayMs = 0,
            clockMs = { clock },
        )
        assertTrue(fetcher.fetch(listOf("nature"), 9).isEmpty())
        assertTrue(fetcher.cooldownRemainingMs(clock) in 30_000L..60_000L)
        clock += 60_001L
        assertEquals(0L, fetcher.cooldownRemainingMs(clock))
    }
}
