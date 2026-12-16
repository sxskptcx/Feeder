package com.example.feeder.ai

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger

/**
 * The real download protocol against a real local HTTP server: redirects,
 * error status, truncation, overrun, cancellation and checksum rejection.
 * No Android, no network access outside 127.0.0.1.
 */
class ModelDownloaderTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var server: HttpServer
    private lateinit var baseUrl: String
    private val downloader = ModelFileDownloader(connectTimeoutMs = 5_000, readTimeoutMs = 5_000)

    private val payload = ByteArray(256 * 1024 + 37) { (it % 251).toByte() }
    private val payloadSha = sha256(payload)

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        serve("/ok") { exchange -> send(exchange, 200, payload) }
        serve("/no-length") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { it.write(payload) }
        }
        serve("/empty") { exchange -> send(exchange, 200, ByteArray(0)) }
        serve("/error") { exchange -> send(exchange, 404, "not found".toByteArray()) }
        serve("/server-error") { exchange -> send(exchange, 500, ByteArray(3)) }
        serve("/redirect") { exchange ->
            exchange.responseHeaders.add("Location", "/ok")
            exchange.sendResponseHeaders(302, -1)
        }
        serve("/loop") { exchange ->
            exchange.responseHeaders.add("Location", "/loop")
            exchange.sendResponseHeaders(302, -1)
        }
        serve("/truncated") { exchange ->
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { it.write(payload, 0, payload.size / 2) }
        }
        serve("/overrun") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { it.write(payload) }
        }
        serve("/slow") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { output ->
                repeat(64) {
                    output.write(ByteArray(16 * 1024) { index -> (index % 251).toByte() })
                    output.flush()
                }
            }
        }
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    private fun serve(path: String, handler: (HttpExchange) -> Unit) {
        server.createContext(path) { exchange ->
            try {
                handler(exchange)
            } catch (_: IOException) {
                // The client may abort mid-body (overrun/cancel tests).
            } finally {
                exchange.close()
            }
        }
    }

    private fun send(exchange: HttpExchange, code: Int, body: ByteArray) {
        exchange.sendResponseHeaders(code, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    private fun targetDir(): File = temp.newFolder()

    @Test
    fun `fetch verifies and commit installs the file`() {
        val dir = targetDir()
        var lastRead = -1L
        var lastTotal = -1L
        val pending = downloader.fetch(
            url = "$baseUrl/ok",
            targetDir = dir,
            fileName = "model.bin",
            expectedSha256 = payloadSha,
            expectedSizeBytes = payload.size.toLong(),
            onProgress = { read, total ->
                lastRead = read
                lastTotal = total
            },
        )
        assertTrue(pending.partFile.isFile)
        assertFalse(pending.targetFile.exists())
        assertEquals(payload.size.toLong(), pending.sizeBytes)
        assertEquals(payloadSha, pending.sha256)
        assertEquals(payload.size.toLong(), lastRead)
        assertEquals(payload.size.toLong(), lastTotal)

        pending.commit()
        assertFalse(pending.partFile.exists())
        assertTrue(pending.targetFile.isFile)
        assertTrue(payload.contentEquals(pending.targetFile.readBytes()))
    }

    @Test
    fun `discard removes the temp file and leaves the target untouched`() {
        val dir = targetDir()
        val pending = downloader.fetch(
            url = "$baseUrl/ok",
            targetDir = dir,
            fileName = "model.bin",
            expectedSha256 = payloadSha,
        )
        pending.discard()
        assertFalse(pending.partFile.exists())
        assertFalse(pending.targetFile.exists())
    }

    @Test
    fun `commit atomically replaces an existing file`() {
        val dir = targetDir()
        val target = File(dir, "model.bin")
        target.writeText("old model")
        val pending = downloader.fetch(
            url = "$baseUrl/ok",
            targetDir = dir,
            fileName = "model.bin",
            expectedSha256 = payloadSha,
            expectedSizeBytes = payload.size.toLong(),
        )
        assertEquals("old model", target.readText())
        pending.commit()
        assertTrue(payload.contentEquals(target.readBytes()))
    }

    @Test
    fun `checksum mismatch deletes the temp file and keeps the old model`() {
        val dir = targetDir()
        val target = File(dir, "model.bin")
        target.writeText("working model")
        val error = assertThrows(ModelDownloadException::class.java) {
            downloader.fetch(
                url = "$baseUrl/ok",
                targetDir = dir,
                fileName = "model.bin",
                expectedSha256 = "b".repeat(64),
                expectedSizeBytes = payload.size.toLong(),
            )
        }
        assertEquals(ModelDownloadReason.CHECKSUM_MISMATCH, error.reason)
        assertFalse(File(dir, "model.bin.part").exists())
        assertEquals("working model", target.readText())
    }

    @Test
    fun `announced content length mismatch fails before writing`() {
        val dir = targetDir()
        val error = assertThrows(ModelDownloadException::class.java) {
            downloader.fetch(
                url = "$baseUrl/ok",
                targetDir = dir,
                fileName = "model.bin",
                expectedSha256 = payloadSha,
                expectedSizeBytes = payload.size + 1L,
            )
        }
        assertEquals(ModelDownloadReason.SIZE_MISMATCH, error.reason)
        assertFalse(File(dir, "model.bin.part").exists())
    }

    @Test
    fun `truncated response fails with a size mismatch and no temp file`() {
        val dir = targetDir()
        val error = assertThrows(ModelDownloadException::class.java) {
            downloader.fetch(
                url = "$baseUrl/truncated",
                targetDir = dir,
                fileName = "model.bin",
                expectedSha256 = payloadSha,
                expectedSizeBytes = payload.size.toLong(),
            )
        }
        assertEquals(ModelDownloadReason.SIZE_MISMATCH, error.reason)
        assertFalse(File(dir, "model.bin.part").exists())
    }

    @Test
    fun `overrun body is aborted at the expected size`() {
        val dir = targetDir()
        val error = assertThrows(ModelDownloadException::class.java) {
            downloader.fetch(
                url = "$baseUrl/overrun",
                targetDir = dir,
                fileName = "model.bin",
                expectedSha256 = payloadSha,
                expectedSizeBytes = 1024,
            )
        }
        assertEquals(ModelDownloadReason.SIZE_MISMATCH, error.reason)
        assertFalse(File(dir, "model.bin.part").exists())
    }

    @Test
    fun `http error status fails`() {
        val dir = targetDir()
        for (path in listOf("/error", "/server-error")) {
            val error = assertThrows(ModelDownloadException::class.java) {
                downloader.fetch(
                    url = "$baseUrl$path",
                    targetDir = dir,
                    fileName = "model.bin",
                    expectedSha256 = payloadSha,
                )
            }
            assertEquals(ModelDownloadReason.HTTP_ERROR, error.reason)
        }
    }

    @Test
    fun `redirects are followed`() {
        val dir = targetDir()
        val pending = downloader.fetch(
            url = "$baseUrl/redirect",
            targetDir = dir,
            fileName = "model.bin",
            expectedSha256 = payloadSha,
            expectedSizeBytes = payload.size.toLong(),
        )
        assertEquals(payload.size.toLong(), pending.sizeBytes)
        pending.discard()
    }

    @Test
    fun `redirect loop fails`() {
        val dir = targetDir()
        val error = assertThrows(ModelDownloadException::class.java) {
            downloader.fetch(
                url = "$baseUrl/loop",
                targetDir = dir,
                fileName = "model.bin",
                expectedSha256 = payloadSha,
            )
        }
        assertEquals(ModelDownloadReason.HTTP_ERROR, error.reason)
    }

    @Test
    fun `cancellation removes the partial file`() {
        val dir = targetDir()
        val checks = AtomicInteger(0)
        assertThrows(CancellationException::class.java) {
            downloader.fetch(
                url = "$baseUrl/slow",
                targetDir = dir,
                fileName = "model.bin",
                expectedSha256 = payloadSha,
                isCancelled = { checks.incrementAndGet() > 2 },
            )
        }
        assertFalse(File(dir, "model.bin.part").exists())
    }

    @Test
    fun `chunked response without content length succeeds`() {
        val dir = targetDir()
        val pending = downloader.fetch(
            url = "$baseUrl/no-length",
            targetDir = dir,
            fileName = "model.bin",
            expectedSha256 = payloadSha,
            expectedSizeBytes = payload.size.toLong(),
        )
        assertEquals(payload.size.toLong(), pending.sizeBytes)
        pending.discard()
    }

    @Test
    fun `empty body fails when a size is expected`() {
        val dir = targetDir()
        val error = assertThrows(ModelDownloadException::class.java) {
            downloader.fetch(
                url = "$baseUrl/empty",
                targetDir = dir,
                fileName = "model.bin",
                expectedSha256 = payloadSha,
                expectedSizeBytes = 10,
            )
        }
        assertEquals(ModelDownloadReason.SIZE_MISMATCH, error.reason)
    }

    @Test
    fun `invalid inputs fail before any network access`() {
        val dir = targetDir()
        assertEquals(
            ModelDownloadReason.INVALID_CHECKSUM,
            assertThrows(ModelDownloadException::class.java) {
                downloader.fetch("$baseUrl/ok", dir, "model.bin", "nope")
            }.reason,
        )
        assertEquals(
            ModelDownloadReason.UNSAFE_FILE,
            assertThrows(ModelDownloadException::class.java) {
                downloader.fetch("$baseUrl/ok", dir, "../model.bin", payloadSha)
            }.reason,
        )
        assertEquals(
            ModelDownloadReason.INVALID_URL,
            assertThrows(ModelDownloadException::class.java) {
                downloader.fetch("ftp://example.com/model.bin", dir, "model.bin", payloadSha)
            }.reason,
        )
        assertEquals(
            ModelDownloadReason.INVALID_URL,
            assertThrows(ModelDownloadException::class.java) {
                downloader.fetch("not a url", dir, "model.bin", payloadSha)
            }.reason,
        )
        assertEquals(
            ModelDownloadReason.INVALID_SIZE,
            assertThrows(ModelDownloadException::class.java) {
                downloader.fetch("$baseUrl/ok", dir, "model.bin", payloadSha, expectedSizeBytes = -1)
            }.reason,
        )
    }

    @Test
    fun `verifyFile distinguishes missing size and checksum mismatches`() {
        val dir = targetDir()
        val file = File(dir, "model.bin")
        assertEquals(VerifyResult.Missing, downloader.verifyFile(file, payloadSha))

        file.writeBytes(payload)
        assertEquals(
            VerifyResult.Ok,
            downloader.verifyFile(file, payloadSha.uppercase(), payload.size.toLong()),
        )
        assertEquals(
            VerifyResult.SizeMismatch(payload.size.toLong(), payload.size + 5L),
            downloader.verifyFile(file, payloadSha, payload.size + 5L),
        )
        val mismatch = downloader.verifyFile(file, "c".repeat(64), payload.size.toLong())
        assertTrue(mismatch is VerifyResult.ChecksumMismatch)
        assertTrue(downloader.verifyFile(file, "bad") is VerifyResult.Failed)
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
