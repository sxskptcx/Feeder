package com.example.feeder.discovery

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

class DiscoveryHttpTest {

    private lateinit var server: ServerSocket
    private val accepted = CountDownLatch(1)
    private val stop = AtomicBoolean(false)
    private lateinit var serverThread: Thread

    @Before
    fun clearCache() {
        DiscoveryHttpCache.clear()
    }

    @After
    fun tearDown() {
        stop.set(true)
        try {
            server.close()
        } catch (_: Exception) {
        }
        try {
            serverThread.join(500)
        } catch (_: Exception) {
        }
    }

    private fun startServer(handler: (Socket) -> Unit): Int {
        server = ServerSocket(0)
        serverThread = Thread {
            try {
                while (!stop.get()) {
                    val socket = server.accept()
                    accepted.countDown()
                    Thread {
                        try {
                            handler(socket)
                        } catch (_: Exception) {
                        } finally {
                            try {
                                socket.close()
                            } catch (_: Exception) {
                            }
                        }
                    }.apply { isDaemon = true }.start()
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }
        return server.localPort
    }

    private fun readRequest(socket: Socket): String {
        val input = socket.getInputStream().bufferedReader()
        val headers = StringBuilder()
        while (true) {
            val line = input.readLine() ?: break
            headers.append(line).append('\n')
            if (line.isEmpty()) break
        }
        return headers.toString()
    }

    @Test
    fun returnsSuccessfulBodyAndCachesIt() = runBlocking {
        val hits = java.util.concurrent.atomic.AtomicInteger(0)
        val port = startServer { socket ->
            readRequest(socket)
            hits.incrementAndGet()
            val body = """{"ok":true}"""
            socket.getOutputStream().write(
                "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                    .toByteArray(),
            )
            socket.getOutputStream().flush()
        }
        val url = "http://127.0.0.1:$port/a"
        assertEquals("""{"ok":true}""", httpGetString(url))
        assertEquals("""{"ok":true}""", httpGetString(url))
        assertEquals(1, hits.get())
    }

    @Test
    fun healthyRequestsReuseOneKeepAliveConnection() = runBlocking {
        val connections = java.util.concurrent.atomic.AtomicInteger(0)
        val requests = java.util.concurrent.atomic.AtomicInteger(0)
        val port = startServer { socket ->
            connections.incrementAndGet()
            socket.soTimeout = 2_000
            while (requests.get() < 3) {
                val request = readRequest(socket)
                if (request.isBlank()) break
                val index = requests.incrementAndGet()
                val body = "ok-$index"
                socket.getOutputStream().write(
                    ("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\n" +
                        "Connection: keep-alive\r\n\r\n$body").toByteArray(),
                )
                socket.getOutputStream().flush()
            }
        }
        assertEquals("ok-1", httpGetString("http://127.0.0.1:$port/one"))
        assertEquals("ok-2", httpGetString("http://127.0.0.1:$port/two"))
        assertEquals("ok-3", httpGetString("http://127.0.0.1:$port/three"))
        assertEquals(3, requests.get())
        assertEquals("healthy keep-alive requests should share one socket", 1, connections.get())
    }

    @Test
    fun http429IsAStatusErrorDistinctFromTimeout() = runBlocking {
        val port = startServer { socket ->
            readRequest(socket)
            socket.getOutputStream().write(
                "HTTP/1.1 429 Too Many Requests\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .toByteArray(),
            )
            socket.getOutputStream().flush()
        }
        try {
            httpGetString("http://127.0.0.1:$port/limited")
            fail("expected HttpStatusException")
        } catch (error: HttpStatusException) {
            assertEquals(429, error.status)
            assertTrue(error.isHttpThrottle())
            assertFalse(error.isHttpTimeout())
            assertFalse(error.message!!.contains("HTTP 429").not())
        }
    }

    @Test
    fun readTimeoutIsReportedAsTimeoutNotHttpStatus() = runBlocking {
        val port = startServer { socket ->
            readRequest(socket)
            Thread.sleep(2_000)
            try {
                socket.getOutputStream().write(
                    "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray(),
                )
            } catch (_: Exception) {
            }
        }
        try {
            httpGetString(
                "http://127.0.0.1:$port/slow",
                connectTimeoutMs = 1_000,
                readTimeoutMs = 200,
            )
            fail("expected timeout")
        } catch (error: Exception) {
            assertTrue("got $error", error is IOException)
            assertTrue("got $error", error.isHttpTimeout())
            assertFalse(error.isHttpThrottle())
        }
    }

    @Test
    fun cancellationDisconnectsAndReturnsPromptly() = runBlocking {
        val port = startServer { socket ->
            readRequest(socket)
            // Keep the connection open far beyond the test cancellation.
            try {
                Thread.sleep(8_000)
            } catch (_: InterruptedException) {
            }
        }
        val started = System.currentTimeMillis()
        val job = async {
            try {
                httpGetString(
                    "http://127.0.0.1:$port/hang",
                    connectTimeoutMs = 5_000,
                    readTimeoutMs = 10_000,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            }
        }
        kotlinx.coroutines.withTimeout(2_000L) {
            while (accepted.count > 0L) delay(10)
        }
        delay(100)
        job.cancelAndJoin()
        val elapsed = System.currentTimeMillis() - started
        assertTrue("cancellation took ${elapsed}ms", elapsed < 2_000L)
        assertTrue(job.isCancelled)
    }

    @Test
    fun headLocationAndPostFormAreCancellableSuspendFunctions() = runBlocking {
        val port = startServer { socket ->
            val request = readRequest(socket)
            if (request.startsWith("HEAD")) {
                socket.getOutputStream().write(
                    "HTTP/1.1 302 Found\r\nLocation: https://example.com/target\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        .toByteArray(),
                )
            } else {
                val body = "posted-ok"
                socket.getOutputStream().write(
                    "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                        .toByteArray(),
                )
            }
            socket.getOutputStream().flush()
        }
        assertEquals(
            "https://example.com/target",
            httpHeadLocation("http://127.0.0.1:$port/go", referer = "https://search.example/"),
        )
        assertEquals(
            "posted-ok",
            httpPostForm("http://127.0.0.1:$port/form", form = "f.req=abc"),
        )
    }
}
