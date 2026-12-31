package com.example.feeder.graph.sync

import com.example.feeder.graph.EntityGraphCore
import com.example.feeder.graph.JdbcSqlDriver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private fun Socket.respond(
    status: Int,
    reason: String,
    headers: Map<String, String> = emptyMap(),
    body: String = "",
) {
    val bytes = body.toByteArray(Charsets.UTF_8)
    val head = buildString {
        append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
        if (headers.keys.none { it.equals("Content-Length", ignoreCase = true) }) {
            append("Content-Length: ").append(bytes.size).append("\r\n")
        }
        if (headers.keys.none { it.equals("Connection", ignoreCase = true) }) {
            append("Connection: close\r\n")
        }
        for ((name, value) in headers) {
            append(name).append(": ").append(value).append("\r\n")
        }
        append("\r\n")
    }
    val out = getOutputStream()
    out.write(head.toByteArray(Charsets.UTF_8))
    if (bytes.isNotEmpty()) out.write(bytes)
    out.flush()
}

class EntityHttpClientTest {

    private class FakeTime(startMs: Long = 0L) {
        var nowMs: Long = startMs
        val sleeps = ArrayList<Long>()
        val clock = RateClock { nowMs }
        val sleeper = RateSleeper { ms ->
            sleeps += ms
            nowMs += ms
        }
    }

    private data class TestRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private class TestHttpServer(
        private val handler: (TestRequest, Socket) -> Unit,
    ) : AutoCloseable {
        private val server = ServerSocket(0)
        private val running = AtomicBoolean(true)
        val requests: MutableList<TestRequest> = Collections.synchronizedList(ArrayList())
        private val acceptThread = Thread {
            while (running.get()) {
                val socket = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                Thread {
                    try {
                        val request = readRequest(socket)
                        requests.add(request)
                        handler(request, socket)
                    } catch (_: Exception) {
                    } finally {
                        try {
                            socket.close()
                        } catch (_: Exception) {
                        }
                    }
                }.apply { isDaemon = true }.start()
            }
        }.apply {
            isDaemon = true
            start()
        }

        val baseUrl: String
            get() = "http://127.0.0.1:${server.localPort}"

        override fun close() {
            running.set(false)
            try {
                server.close()
            } catch (_: Exception) {
            }
        }

        private fun readRequest(socket: Socket): TestRequest {
            val input = socket.getInputStream().bufferedReader(Charsets.UTF_8)
            val requestLine = input.readLine() ?: error("empty request")
            val parts = requestLine.split(" ")
            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = input.readLine() ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
            }
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            val body = if (length > 0) {
                val chars = CharArray(length)
                var read = 0
                while (read < length) {
                    val n = input.read(chars, read, length - read)
                    if (n < 0) break
                    read += n
                }
                String(chars, 0, read)
            } else {
                ""
            }
            return TestRequest(
                method = parts.getOrElse(0) { "" },
                path = parts.getOrElse(1) { "" },
                headers = headers,
                body = body,
            )
        }

    }

    private class TestEnv(
        startMs: Long = 1_800_000_000_000L,
    ) : AutoCloseable {
        val driver = JdbcSqlDriver.inMemory()
        val core = EntityGraphCore(driver).also { it.initialize() }
        val time = FakeTime(startMs)
        val limiter = HostRateLimiter(core, time.clock, time.sleeper)

        override fun close() = driver.close()
    }

    private inline fun <T> withEnv(block: (TestEnv) -> T): T =
        TestEnv().use { env -> block(env) }

    private fun TestEnv.client(policy: EntityHttpPolicy = EntityHttpPolicy()): EntityHttpClient =
        EntityHttpClient(limiter, policy, time.clock)

    @Test
    fun `sends contactable user-agent accepts text javascript json and carries metadata`() = runBlocking {
        withEnv { env ->
            val body = "{\"resultCount\":2,\"results\":[]}"
            TestHttpServer { _, socket ->
                socket.respond(
                    200,
                    "OK",
                    headers = mapOf(
                        "Content-Type" to "text/javascript; charset=utf-8",
                        "ETag" to "\"v1\"",
                        "Last-Modified" to "Mon, 28 Dec 2026 12:00:00 GMT",
                    ),
                    body = body,
                )
            }.use { server ->
                val url = "${server.baseUrl}/search?term=radiohead&entity=album"
                val result = env.client().getJson(url, bucket = EntityRatePolicies.ITUNES)
                assertTrue("expected success, got $result", result is EntityHttpResult.Success)
                val success = result as EntityHttpResult.Success
                assertEquals(200, success.status)
                assertEquals(body, success.body)
                assertEquals("\"v1\"", success.etag)
                assertEquals("Mon, 28 Dec 2026 12:00:00 GMT", success.lastModified)
                assertEquals("text/javascript; charset=utf-8", success.contentType)
                assertEquals(url, success.finalUrl)
                assertEquals(0L, success.retryAfterMs)

                val request = server.requests.single()
                assertEquals(com.example.feeder.discovery.FEEDER_HTTP_USER_AGENT, request.headers["user-agent"])
                val accept = request.headers["accept"].orEmpty()
                assertTrue("Accept must include text/javascript: $accept", accept.contains("text/javascript"))
                assertTrue("Accept must include application/json: $accept", accept.contains("application/json"))
            }
        }
    }

    @Test
    fun `postJson sends json body content type and parses response`() = runBlocking {
        withEnv { env ->
            val requestBody = "{\"query\":\"query { Page { media { id } } }\",\"variables\":{\"page\":1}}"
            val responseBody = "{\"data\":{\"Page\":{\"media\":[]}}}"
            TestHttpServer { request, socket ->
                if (request.method == "POST" &&
                    request.path == "/graphql" &&
                    request.headers["content-type"]?.startsWith("application/json") == true &&
                    request.body == requestBody
                ) {
                    socket.respond(
                        200,
                        "OK",
                        headers = mapOf("Content-Type" to "application/json"),
                        body = responseBody,
                    )
                } else {
                    socket.respond(400, "Bad Request", body = "unexpected request")
                }
            }.use { server ->
                val url = "${server.baseUrl}/graphql"
                val result = env.client().postJson(
                    url = url,
                    jsonBody = requestBody,
                    bucket = EntityRatePolicies.ANILIST,
                )
                assertTrue("expected POST success, got $result", result is EntityHttpResult.Success)
                val success = result as EntityHttpResult.Success
                assertEquals(200, success.status)
                assertEquals(responseBody, success.body)
                assertEquals(url, success.finalUrl)

                val request = server.requests.single()
                assertEquals("POST", request.method)
                assertEquals("/graphql", request.path)
                assertEquals("application/json; charset=UTF-8", request.headers["content-type"])
                assertEquals(requestBody, request.body)
                val accept = request.headers["accept"].orEmpty()
                assertTrue("Accept must include application/json: $accept", accept.contains("application/json"))
            }
        }
    }

    @Test
    fun `conditional get sends validators and returns NotModified on 304`() = runBlocking {
        withEnv { env ->
            TestHttpServer { request, socket ->
                if (request.headers["if-none-match"] == "\"abc\"" &&
                    request.headers["if-modified-since"] == "Mon, 28 Dec 2026 12:00:00 GMT"
                ) {
                    socket.respond(
                        304,
                        "Not Modified",
                        headers = mapOf(
                            "ETag" to "\"abc\"",
                            "Last-Modified" to "Mon, 28 Dec 2026 12:00:00 GMT",
                            "Content-Type" to "application/json",
                        ),
                    )
                } else {
                    socket.respond(400, "Bad Request", body = "missing conditional headers")
                }
            }.use { server ->
                val url = "${server.baseUrl}/wiki/Radiohead"
                val result = env.client().getJson(
                    url = url,
                    bucket = EntityRatePolicies.WIKIPEDIA,
                    ifNoneMatch = "\"abc\"",
                    ifModifiedSince = "Mon, 28 Dec 2026 12:00:00 GMT",
                )
                assertTrue("expected NotModified, got $result", result is EntityHttpResult.NotModified)
                val notModified = result as EntityHttpResult.NotModified
                assertEquals(304, notModified.status)
                assertEquals("\"abc\"", notModified.etag)
                assertEquals("Mon, 28 Dec 2026 12:00:00 GMT", notModified.lastModified)
                assertEquals("application/json", notModified.contentType)
                assertEquals(url, notModified.finalUrl)
                assertEquals("", notModified.body)
                assertEquals(1, server.requests.size)
            }
        }
    }

    @Test
    fun `follows 307 redirect with sane cap and reports final URL`() = runBlocking {
        withEnv { env ->
            TestHttpServer { request, socket ->
                when {
                    request.path == "/start" -> socket.respond(
                        307,
                        "Temporary Redirect",
                        headers = mapOf("Location" to "/standings/2026-12-27"),
                    )
                    request.path == "/standings/2026-12-27" -> socket.respond(
                        200,
                        "OK",
                        headers = mapOf(
                            "Content-Type" to "application/json",
                            "ETag" to "W/\"final\"",
                        ),
                        body = "{\"standings\":[]}",
                    )
                    request.path == "/loop" -> socket.respond(
                        307,
                        "Temporary Redirect",
                        headers = mapOf("Location" to "/loop"),
                    )
                    else -> socket.respond(404, "Not Found", body = "nope")
                }
            }.use { server ->
                val client = env.client()
                val redirectResult = client.getJson(
                    "${server.baseUrl}/start",
                    bucket = EntityRatePolicies.NHL,
                )
                assertTrue("expected redirect success, got $redirectResult", redirectResult is EntityHttpResult.Success)
                val success = redirectResult as EntityHttpResult.Success
                assertEquals(200, success.status)
                assertEquals("${server.baseUrl}/standings/2026-12-27", success.finalUrl)
                assertEquals("W/\"final\"", success.etag)

                val loopResult = client.getJson(
                    "${server.baseUrl}/loop",
                    bucket = EntityRatePolicies.NHL,
                    maxRedirects = 2,
                )
                assertTrue("expected redirect cap failure, got $loopResult", loopResult is EntityHttpResult.Failure)
                val failure = loopResult as EntityHttpResult.Failure
                assertEquals(307, failure.status)
                assertTrue("error=${failure.error}", failure.error.contains("Too many redirects"))
                assertEquals(1, failure.attempts)
            }
        }
    }

    @Test
    fun `429 retry honours Retry-After and persists cooldown`() = runBlocking {
        withEnv { env ->
            val attempts = java.util.concurrent.atomic.AtomicInteger(0)
            TestHttpServer { _, socket ->
                if (attempts.incrementAndGet() == 1) {
                    socket.respond(
                        429,
                        "Too Many Requests",
                        headers = mapOf("Retry-After" to "1"),
                        body = "rate limited",
                    )
                } else {
                    socket.respond(
                        200,
                        "OK",
                        headers = mapOf("Content-Type" to "application/json"),
                        body = "{\"ok\":true}",
                    )
                }
            }.use { server ->
                val policy = EntityHttpPolicy(
                    retryPolicy = RetryPolicy(
                        maxAttempts = 2,
                        baseDelayMs = 100L,
                        maxDelayMs = 500L,
                        jitter = { _, _ -> 0L },
                    ),
                )
                val client = env.client(policy)
                val url = "${server.baseUrl}/first"
                val result = client.getJson(url, bucket = EntityRatePolicies.TVMAZE)
                assertTrue("expected retry success, got $result", result is EntityHttpResult.Success)
                assertEquals(2, server.requests.size)
                assertEquals(listOf(1_000L), env.time.sleeps)
                assertEquals(
                    env.time.nowMs,
                    env.core.loadQuota("tvmaze", HostRateLimiter.WINDOW_BACKOFF)?.resetAt,
                )
            }
        }
    }

    @Test
    fun `503 retries use bounded exponential backoff and fail after exhaustion`() = runBlocking {
        withEnv { env ->
            val hugeHtml = "<html><body>" + "A".repeat(4_000) + "</body></html>"
            TestHttpServer { _, socket ->
                socket.respond(
                    503,
                    "Service Unavailable",
                    headers = mapOf("Content-Type" to "text/html"),
                    body = hugeHtml,
                )
            }.use { server ->
                val policy = EntityHttpPolicy(
                    retryPolicy = RetryPolicy(
                        maxAttempts = 3,
                        baseDelayMs = 2_000L,
                        maxDelayMs = 8_000L,
                        jitter = { _, _ -> 0L },
                    ),
                )
                val client = env.client(policy)
                val result = client.getJson(
                    "${server.baseUrl}/busy",
                    bucket = EntityRatePolicies.TVMAZE,
                )
                assertTrue("expected failure, got $result", result is EntityHttpResult.Failure)
                val failure = result as EntityHttpResult.Failure
                assertEquals(503, failure.status)
                assertEquals(3, failure.attempts)
                assertEquals("", failure.body)
                assertTrue("error too long: ${failure.error.length}", failure.error.length < 240)
                assertFalse(failure.error.contains("<html>"))
                assertEquals(3, server.requests.size)
                assertEquals(listOf(2_000L, 4_000L), env.time.sleeps)
                assertNotNull(env.core.loadQuota("tvmaze", HostRateLimiter.WINDOW_BACKOFF))
            }
        }
    }

    @Test
    fun `retries can be disabled per request`() = runBlocking {
        withEnv { env ->
            val transport = object : EntityHttpTransport {
                var calls = 0
                override suspend fun send(hop: EntityHttpHop): EntityHttpHopResponse {
                    calls += 1
                    return EntityHttpHopResponse(
                        status = 503,
                        body = "",
                        errorSnippet = "busy",
                        contentType = "application/json",
                        etag = null,
                        lastModified = null,
                        retryAfter = "2",
                        location = null,
                        finalUrl = hop.url,
                    )
                }
            }
            val policy = EntityHttpPolicy(
                retryPolicy = RetryPolicy(
                    maxAttempts = 3,
                    baseDelayMs = 100L,
                    maxDelayMs = 500L,
                    jitter = { _, _ -> 0L },
                ),
            )
            val client = EntityHttpClient(env.limiter, policy, env.time.clock, transport)
            val result = client.getJson(
                "https://example.org/disabled",
                bucket = EntityRatePolicies.TVMAZE,
                allowRetries = false,
            )
            assertTrue("expected failure, got $result", result is EntityHttpResult.Failure)
            val failure = result as EntityHttpResult.Failure
            assertEquals(503, failure.status)
            assertEquals(1, failure.attempts)
            assertEquals(1, transport.calls)
            assertEquals(2_000L, failure.retryAfterMs)
            assertTrue(env.time.sleeps.isEmpty())
            assertEquals(
                env.time.nowMs + 2_000L,
                env.core.loadQuota("tvmaze", HostRateLimiter.WINDOW_BACKOFF)?.resetAt,
            )
        }
    }

    @Test
    fun `wikidata sparql timeout does not retry automatically`() = runBlocking {
        withEnv { env ->
            val release = CountDownLatch(1)
            TestHttpServer { _, _ ->
                release.await(5, TimeUnit.SECONDS)
            }.use { server ->
                try {
                    val policy = EntityHttpPolicy(
                        retryPolicy = RetryPolicy(
                            maxAttempts = 3,
                            baseDelayMs = 100L,
                            maxDelayMs = 500L,
                            jitter = { _, _ -> 0L },
                        ),
                    )
                    val client = env.client(policy)
                    val result = client.getJson(
                        "${server.baseUrl}/sparql",
                        bucket = EntityRatePolicies.WIKIDATA_SPARQL,
                        connectTimeoutMs = 1_000,
                        readTimeoutMs = 150,
                    )
                    assertTrue("expected timeout failure, got $result", result is EntityHttpResult.Failure)
                    val failure = result as EntityHttpResult.Failure
                    assertNull(failure.status)
                    assertTrue("error=${failure.error}", failure.error.contains("timed out"))
                    assertEquals(1, failure.attempts)
                    assertTrue(failure.retryable)
                    assertEquals(1, server.requests.size)
                    assertTrue(env.time.sleeps.isEmpty())
                } finally {
                    release.countDown()
                }
            }
        }
    }

    @Test
    fun `response body exceeding cap is rejected without retry`() = runBlocking {
        withEnv { env ->
            TestHttpServer { _, socket ->
                socket.respond(
                    200,
                    "OK",
                    headers = mapOf("Content-Type" to "application/json"),
                    body = "x".repeat(2_048),
                )
            }.use { server ->
                val result = env.client().getJson(
                    "${server.baseUrl}/huge",
                    bucket = EntityRatePolicies.TVMAZE,
                    maxBodyBytes = 64,
                )
                assertTrue("expected size failure, got $result", result is EntityHttpResult.Failure)
                val failure = result as EntityHttpResult.Failure
                assertNull(failure.status)
                assertTrue("error=${failure.error}", failure.error.contains("exceeded 64"))
                assertEquals(1, failure.attempts)
                assertEquals(1, server.requests.size)
                assertTrue(env.time.sleeps.isEmpty())
            }
        }
    }

    @Test
    fun `json response validation accepts json types and rejects html`() = runBlocking {
        withEnv { env ->
            TestHttpServer { request, socket ->
                when (request.path) {
                    "/html" -> socket.respond(
                        200,
                        "OK",
                        headers = mapOf("Content-Type" to "text/html; charset=utf-8"),
                        body = "<html>not an api</html>",
                    )
                    "/json" -> socket.respond(
                        200,
                        "OK",
                        headers = mapOf("Content-Type" to "application/json; charset=utf-8"),
                        body = "{\"ok\":true}",
                    )
                    else -> socket.respond(404, "Not Found")
                }
            }.use { server ->
                val client = env.client()
                val rejected = client.getJson("${server.baseUrl}/html", bucket = "default")
                assertTrue("expected content-type failure, got $rejected", rejected is EntityHttpResult.Failure)
                val failure = rejected as EntityHttpResult.Failure
                assertEquals(200, failure.status)
                assertTrue("error=${failure.error}", failure.error.contains("Unexpected content-type"))

                val raw = client.get("${server.baseUrl}/html", bucket = "default")
                assertTrue("raw body caller should allow html, got $raw", raw is EntityHttpResult.Success)

                val accepted = client.getJson("${server.baseUrl}/json", bucket = "default")
                assertTrue("expected json success, got $accepted", accepted is EntityHttpResult.Success)
            }
        }
    }

    @Test
    fun `cancellation exception is rethrown and never retried`() = runBlocking {
        withEnv { env ->
            val transport = object : EntityHttpTransport {
                var calls = 0
                override suspend fun send(hop: EntityHttpHop): EntityHttpHopResponse {
                    calls += 1
                    throw CancellationException("cancelled by caller")
                }
            }
            val policy = EntityHttpPolicy(
                retryPolicy = RetryPolicy(
                    maxAttempts = 3,
                    baseDelayMs = 100L,
                    maxDelayMs = 500L,
                    jitter = { _, _ -> 0L },
                ),
            )
            val client = EntityHttpClient(env.limiter, policy, env.time.clock, transport)
            try {
                client.getJson("https://example.org/cancel", bucket = EntityRatePolicies.TVMAZE)
                fail("expected CancellationException")
            } catch (cancelled: CancellationException) {
                assertEquals("cancelled by caller", cancelled.message)
            }
            assertEquals(1, transport.calls)
            assertTrue(env.time.sleeps.isEmpty())
        }
    }

    @Test
    fun `socket timeout is treated as retryable network failure when retries enabled`() = runBlocking {
        withEnv { env ->
            val transport = object : EntityHttpTransport {
                var calls = 0
                override suspend fun send(hop: EntityHttpHop): EntityHttpHopResponse {
                    calls += 1
                    throw SocketTimeoutException("Read timed out")
                }
            }
            val policy = EntityHttpPolicy(
                retryPolicy = RetryPolicy(
                    maxAttempts = 2,
                    baseDelayMs = 1_000L,
                    maxDelayMs = 1_000L,
                    jitter = { _, _ -> 0L },
                ),
            )
            val client = EntityHttpClient(env.limiter, policy, env.time.clock, transport)
            val result = client.getJson("https://example.org/slow", bucket = EntityRatePolicies.TVMAZE)
            assertTrue("expected timeout failure, got $result", result is EntityHttpResult.Failure)
            val failure = result as EntityHttpResult.Failure
            assertTrue(failure.error.contains("timed out"))
            assertEquals(2, failure.attempts)
            assertEquals(2, transport.calls)
            assertEquals(listOf(1_000L), env.time.sleeps)
        }
    }
}
